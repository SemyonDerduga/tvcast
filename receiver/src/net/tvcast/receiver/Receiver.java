package net.tvcast.receiver;

import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * The TV side of the mirror: one TCP server, one hardware H.264 decoder rendering straight to
 * the activity's Surface, one low-latency AudioTrack. Nothing is buffered beyond what the
 * decoder and the audio device need, so the delay stays at a few frames.
 *
 * Wire format (big-endian): [type u8][length u32][payload]
 *   1 VIDEO_CONFIG  width u16, height u16, SPS+PPS as Annex-B
 *   2 VIDEO_FRAME   flags u8 (1 = key frame, 2 = repeat of the previous picture: not shown, not measured), pts u64 (us), Annex-B access unit
 *   3 AUDIO_CONFIG  sample rate u32, channels u8 (PCM 16-bit little-endian follows)
 *   4 AUDIO_PCM     interleaved s16le samples
 *   5 VOLUME        volume f32 (0..1), muted u8
 *   6 PING          u64, answered with 7 PONG carrying the same bytes
 *   8 BYE
 *  14 TV_VOLUME     to the sender: the TV's volume f32 0..1, muted u8 (on connect and on change)
 *  15 SET_TV_VOLUME the TV's own volume f32 0..1, muted u8 (shows the TV's volume bar)
 *  16 TILES_CONFIG  w u16, h u16: size of the sharp layer (see TileLayer); resets it
 *  17 TILES         capture wall clock u64 (µs), count u16, then per rect: x, y, w, h u16,
 *                   length u32, zlib-compressed BGRA pixels (exact, row-major)
 *  18 CLEAR         pts u64 of the video frame that shows motion here, count u16, rects x, y, w, h u16
 *  19 TILE_STATS    to the sender: count u32, Σ capture→drawn µs u64, max µs u64 (once a second)
 *  13 TAKEN         to the sender: another device took over the screen; do not reconnect
 */
final class Receiver {
    static final String TAG = "tvcast";
    static final int PORT = 7878;
    private final Nudge nudge = new Nudge();
    private final java.util.concurrent.ConcurrentSkipListSet<Long> repeats = new java.util.concurrent.ConcurrentSkipListSet<>();

    interface Listener {
        void onStatus(String text);
        void onVideoSize(int width, int height);
        /** The sharp layer's size (0, 0: none): the picture's true shape, pixel for pixel. */
        void onLayerSize(int width, int height);
        void onStreaming(boolean streaming);
        void onPeer(String name);
        void onFirstFrame();
    }

    private static Receiver instance;

    static synchronized Receiver get(Context ctx) {
        if (instance == null) instance = new Receiver(ctx.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private volatile TileLayer tiles;
    private final java.util.zip.Inflater inflater = new java.util.zip.Inflater();
    private final java.util.concurrent.ExecutorService sendExec = java.util.concurrent.Executors.newSingleThreadExecutor();

    void setTiles(TileLayer t) {
        tiles = t;
        if (t != null) t.sink = (n, sum, max) -> sendExec.execute(() -> {
            OutputStream out = outStream;
            if (out == null) return;
            ByteBuffer b = ByteBuffer.allocate(5 + 20);
            b.put((byte) 19).putInt(20).putInt(n).putLong(sum).putLong(max);
            try { synchronized (out) { out.write(b.array()); out.flush(); } } catch (IOException ignored) { }
        });
    }

    private void onTilesConfig(byte[] b, int len) {
        TileLayer t = tiles;
        if (t == null || len < 4) return;
        ByteBuffer bb = ByteBuffer.wrap(b, 0, len);
        int w = bb.getShort() & 0xffff, h = bb.getShort() & 0xffff;
        t.configure(w, h);
        Listener l = listener;
        if (l != null) l.onLayerSize(w, h);
    }

    /** Unpacks exact pixels here (network thread), then hands them to the UI thread to draw. */
    private void onTiles(byte[] b, int len) throws java.util.zip.DataFormatException {
        TileLayer t = tiles;
        if (t == null) return;
        ByteBuffer bb = ByteBuffer.wrap(b, 0, len);
        long pts = bb.getLong();
        int n = bb.getShort() & 0xffff;
        int[] rects = new int[n * 4];
        ByteBuffer[] pixels = new ByteBuffer[n];
        for (int k = 0; k < n; k++) {
            int x = bb.getShort() & 0xffff, y = bb.getShort() & 0xffff, w = bb.getShort() & 0xffff, h = bb.getShort() & 0xffff;
            int zlen = bb.getInt();
            int need = w * h * 4;
            byte[] raw = new byte[need];
            inflater.reset();
            inflater.setInput(b, bb.position(), zlen);
            int got = 0;
            while (got < need) {
                int r = inflater.inflate(raw, got, need - got);
                if (r == 0 && (inflater.finished() || inflater.needsInput())) break;
                got += r;
            }
            bb.position(bb.position() + zlen);
            if (got < need) continue;
            rects[4 * k] = x; rects[4 * k + 1] = y; rects[4 * k + 2] = w; rects[4 * k + 3] = h;
            pixels[k] = ByteBuffer.wrap(raw);   // BGRA, uploaded as is (the shader swizzles)
        }
        t.put(pts, rects, pixels);
    }

    private void onClear(byte[] b, int len) {
        TileLayer t = tiles;
        if (t == null) return;
        ByteBuffer bb = ByteBuffer.wrap(b, 0, len);
        long pts = bb.getLong();
        int n = bb.getShort() & 0xffff;
        int[] r = new int[n * 4];
        for (int k = 0; k < r.length; k++) r[k] = bb.getShort() & 0xffff;
        t.clearAt(pts, r);
    }
    private Thread serverThread;
    private volatile Listener listener;
    private volatile Surface surface;
    private final Object surfaceLock = new Object();
    private NsdManager.RegistrationListener nsdListener;

    // Per-connection state, only touched by the connection thread (and the drain thread).
    private MediaCodec decoder;
    private byte[] csd;
    private int videoW, videoH;
    private Thread drainThread;
    private AudioOut audio;
    private float volume = 1f;
    private volatile OutputStream outStream;
    private DataInputStream inStream;
    private boolean needKey = true;
    private long lastRecover;
    private volatile boolean firstFrame;
    private long lastKeyRequest;
    /** Frames handed to the decoder and not yet out, by capture time (decode order = output order). */
    private final java.util.concurrent.ConcurrentSkipListMap<Long, Long> queuedAt = new java.util.concurrent.ConcurrentSkipListMap<>();
    private long statCount, statE2E, statDecode, statMax, statSince;
    private boolean muted;

    private Receiver(Context ctx) { this.ctx = ctx; }

    void setListener(Listener l) { listener = l; }

    void setSurface(Surface s) {
        synchronized (surfaceLock) {
            surface = s;
            surfaceLock.notifyAll();
        }
    }

    synchronized void start() {
        if (serverThread != null && serverThread.isAlive()) return;
        serverThread = new Thread(this::serve, "tvcast-server");
        serverThread.start();
        registerNsd();
    }

    private void status(String s) {
        Log.i(TAG, s);
        Listener l = listener;
        if (l != null) l.onStatus(s);
    }

    /** The name the Mac shows: the TV's own device name, else its model. */
    String tvName() {
        try {
            String n = android.provider.Settings.Global.getString(ctx.getContentResolver(), "device_name");
            if (n != null && !n.trim().isEmpty()) return n.trim();
        } catch (Exception ignored) { }
        return android.os.Build.MODEL;
    }

    private void wakeScreen() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            @SuppressWarnings("deprecation")
            android.os.PowerManager.WakeLock wl = pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "tvcast:wake");
            wl.acquire(3000);
        } catch (Exception e) { Log.w(TAG, "wake", e); }
    }

    private void registerNsd() {
        try {
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName(tvName());
            info.setServiceType("_tvcast._tcp");
            info.setPort(PORT);
            NsdManager nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
            nsdListener = new NsdManager.RegistrationListener() {
                public void onRegistrationFailed(NsdServiceInfo i, int e) { Log.w(TAG, "nsd failed " + e); }
                public void onUnregistrationFailed(NsdServiceInfo i, int e) { }
                public void onServiceRegistered(NsdServiceInfo i) { Log.i(TAG, "nsd " + i.getServiceName()); }
                public void onServiceUnregistered(NsdServiceInfo i) { }
            };
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, nsdListener);
        } catch (Exception e) {
            Log.w(TAG, "nsd", e);
        }
    }

    private volatile Socket current;
    private volatile Thread sessionThread;

    private void serve() {
        while (true) {
            try (ServerSocket server = new ServerSocket(PORT)) {
                server.setReuseAddress(true);
                status("Жду подключения…");
                while (true) {
                    final Socket s = server.accept();
                    // The newest sender wins (as with AirPlay): end the current session first.
                    Socket prev = current;
                    Thread prevThread = sessionThread;
                    if (prev != null) {
                        // Tell the old sender it was replaced, so it stops instead of reconnecting.
                        try { OutputStream o = prev.getOutputStream(); synchronized (o) { o.write(new byte[]{13, 0, 0, 0, 0}); o.flush(); } }
                        catch (IOException ignored) { }
                        try { prev.close(); } catch (IOException ignored) { }
                    }
                    if (prevThread != null) try { prevThread.join(3000); } catch (InterruptedException ignored) { }
                    current = s;
                    sessionThread = new Thread(() -> {
                        handle(s);
                        if (current == s) { current = null; status("Жду подключения…"); }
                    }, "tvcast-session");
                    sessionThread.start();
                }
            } catch (IOException e) {
                Log.w(TAG, "server", e);
                try { Thread.sleep(1000); } catch (InterruptedException ignored) { }
            }
        }
    }

    private void handle(Socket s) {
        Listener l = listener;
        try {
            s.setTcpNoDelay(true);
            s.setReceiveBufferSize(256 << 10);
            // Bring the screen to the front whatever the TV is showing (Home, another app, or nothing).
            wakeScreen();
            firstFrame = false;
            Intent i = new Intent(ctx, ScreenActivity.class);
            // "auto": the TV was showing something else, so go back to it when the Mac stops.
            i.putExtra("auto", !ScreenActivity.resumed);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            ctx.startActivity(i);
            for (int k = 0; k < 30 && listener == null; k++) Thread.sleep(100);
            Listener cur = listener;
            if (cur != null) cur.onStreaming(true);
            status("Подключено");
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 18));
            OutputStream out = s.getOutputStream();
            outStream = out;
            inStream = in;
            lastSetIndex = -1;
            reportTvVolume(true);   // the sender adopts the TV's current level
            watchTvVolume(true);
            needKey = true;
            byte[] buf = new byte[1 << 20];
            while (true) {
                int type = in.readUnsignedByte();
                int len = in.readInt();
                if (len < 0 || len > (64 << 20)) throw new IOException("bad length " + len);
                if (len > buf.length) buf = new byte[len];
                in.readFully(buf, 0, len);
                switch (type) {
                    case 1: onVideoConfig(buf, len, false); break;
                    case 11: onVideoConfig(buf, len, true); break;
                    case 2: onVideoFrame(buf, len); break;
                    case 3: onAudioConfig(buf, len); break;
                    case 4: if (audio != null) audio.write(buf, len); break;
                    case 5: onVolume(buf, len); break;
                    case 15: onTvVolume(buf, len); break;
                    case 16: onTilesConfig(buf, len); break;
                    case 17: onTiles(buf, len); break;
                    case 18: onClear(buf, len); break;
                    case 6: {
                        byte[] pong = new byte[5 + len + 8];
                        pong[0] = 7;
                        ByteBuffer.wrap(pong, 1, 4).putInt(len + 8);
                        System.arraycopy(buf, 0, pong, 5, len);
                        ByteBuffer.wrap(pong, 5 + len, 8).putLong(wallUs());
                        synchronized (out) { out.write(pong); out.flush(); }
                        break;
                    }
                    case 12: {
                        Listener cur2 = listener;
                        if (cur2 != null) cur2.onPeer(new String(buf, 0, len, "UTF-8"));
                        break;
                    }
                    case 8: throw new EOFException("bye");
                    default: break;
                }
            }
        } catch (EOFException e) {
            Log.i(TAG, "session ended");
        } catch (Exception e) {
            Log.w(TAG, "session", e);
        } finally {
            try { s.close(); } catch (IOException ignored) { }
            if (current == s || current == null) watchTvVolume(false);
            releaseDecoder();
            if (audio != null) { audio.release(); audio = null; }
            csd = null;
            TileLayer tl = tiles;
            if (tl != null) tl.reset();
            Listener ll = listener;
            if (ll != null) ll.onLayerSize(0, 0);
            Listener cur = listener;
            if (cur != null) cur.onStreaming(false);
        }
    }

    private boolean hevc;

    private void onVideoConfig(byte[] b, int len, boolean isHevc) {
        ByteBuffer bb = ByteBuffer.wrap(b, 0, len);
        int w = bb.getShort() & 0xffff, h = bb.getShort() & 0xffff;
        byte[] newCsd = new byte[len - 4];
        System.arraycopy(b, 4, newCsd, 0, newCsd.length);
        if (decoder != null && w == videoW && h == videoH && isHevc == hevc && java.util.Arrays.equals(newCsd, csd)) return;
        releaseDecoder();
        videoW = w; videoH = h; csd = newCsd; hevc = isHevc;
        Listener l = listener;
        if (l != null) l.onVideoSize(w, h);
        startDecoder();
    }

    private void startDecoder() {
        Surface surf;
        synchronized (surfaceLock) {
            long until = System.currentTimeMillis() + 5000;
            while (surface == null && System.currentTimeMillis() < until) {
                try { surfaceLock.wait(200); } catch (InterruptedException ignored) { }
            }
            surf = surface;
        }
        if (surf == null) { status("Нет экрана для видео"); return; }
        try {
            String mime = hevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
            MediaFormat f = MediaFormat.createVideoFormat(mime, videoW, videoH);
            // The decoder paces itself by the frame rate it believes in, and with no rate in the
            // stream it "guesses" and holds pictures back. So we state 60 fps both here and in the
            // SPS, and also declare that frames are never reordered (see Sps).
            byte[] cfg = hevc ? csd : Sps.lowLatency(csd);
            int[] split = hevc ? null : splitCsd(cfg);
            if (hevc) {
                f.setByteBuffer("csd-0", ByteBuffer.wrap(cfg));
            } else if (split != null) {
                f.setByteBuffer("csd-0", ByteBuffer.wrap(cfg, 0, split[0]));
                f.setByteBuffer("csd-1", ByteBuffer.wrap(cfg, split[0], cfg.length - split[0]));
            }
            f.setInteger(MediaFormat.KEY_FRAME_RATE, Sps.FPS);
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, Sps.FPS);
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);
            f.setInteger("low-latency", 1);                 // KEY_LOW_LATENCY on Android 11+
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 << 20);
            nudge.configure(csd);
            Log.i(TAG, "decoder: sps rewritten=" + (cfg != csd) + ", nudge=" + nudge.ready());
            MediaCodec c = MediaCodec.createDecoderByType(mime);
            c.configure(f, surf, null, 0);
            c.start();
            decoder = c;
            drainThread = new Thread(() -> drain(c), "tvcast-drain");
            drainThread.start();
            status("Показываю " + videoW + "×" + videoH + (hevc ? " HEVC" : " H.264"));
        } catch (Exception e) {
            Log.e(TAG, "decoder", e);
            status("Ошибка декодера: " + e.getMessage());
            decoder = null;
        }
    }

    /** Returns the offset where the second NAL (PPS) starts inside an Annex-B SPS+PPS blob. */
    private static int[] splitCsd(byte[] d) {
        for (int i = 4; i + 3 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1) return new int[]{i};
        }
        return null;
    }

    private void onVideoFrame(byte[] b, int len) {
        MediaCodec c = decoder;
        int flags = b[0];
        boolean key = (flags & 1) != 0;
        if (c == null) {
            needKey = true;
            if (csd != null) recoverDecoder("no decoder");
            if ((c = decoder) == null) return;
        }
        // Never let a queue build up: if more data is already waiting behind this frame, this frame
        // is stale. Skip to the next key frame (and ask the Mac for one right away).
        int waiting = 0;
        try { waiting = inStream.available(); } catch (IOException ignored) { }
        if (!key && waiting > (96 << 10)) needKey = true;
        if (needKey && !(key && waiting < (96 << 10))) { requestKey(); return; }
        needKey = false;
        long pts = ByteBuffer.wrap(b, 1, 8).getLong();
        try {
            int idx = c.dequeueInputBuffer(20000);
            if (idx < 0) { needKey = true; requestKey(); return; } // decoder is behind: drop, resync on a key frame
            ByteBuffer ib = c.getInputBuffer(idx);
            ib.clear();
            ib.put(b, 9, len - 9);
            if ((flags & 2) != 0) repeats.add(pts); // a nudge that pushes the previous picture out
            else queuedAt.put(pts, System.nanoTime());
            c.queueInputBuffer(idx, 0, len - 9, pts, (flags & 1) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            // Right behind it, a 12-byte "nothing changed" frame: the decoder only lets a picture
            // out once the next one starts, so this gets the real one onto the screen at once.
            if ((flags & 2) == 0 && nudge.ready()) {
                nudge.observe(b, 9, len - 9);
                byte[] z = nudge.build();
                int zi = z == null ? -1 : c.dequeueInputBuffer(0);
                if (zi >= 0) {
                    ByteBuffer zb = c.getInputBuffer(zi);
                    zb.clear();
                    zb.put(z);
                    repeats.add(pts + 1);
                    c.queueInputBuffer(zi, 0, z.length, pts + 1, 0);
                }
            }
        } catch (IllegalStateException e) {
            // The decoder is in the error state: on this TV the single hardware decoder is taken
            // away when another app (a player left running in the background) grabs it. It never
            // comes back by itself, so build a new one and resync on a key frame.
            recoverDecoder("decoder lost: " + e);
        } catch (Exception e) {
            Log.w(TAG, "queue", e);
        }
    }

    private void recoverDecoder(String why) {
        long now = System.currentTimeMillis();
        if (now - lastRecover < 1000) return;
        lastRecover = now;
        Log.w(TAG, "restarting decoder (" + why + ")");
        releaseDecoder();
        needKey = true;
        startDecoder();
        requestKey();
    }

    private void drain(MediaCodec c) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (decoder == c) {
            try {
                int idx = c.dequeueOutputBuffer(info, 10000);
                if (idx >= 0) {
                    // Render now, ignoring timestamps: lowest possible delay. The screen takes one
                    // frame per refresh, so if newer frames are already inside the decoder, skip
                    // showing this one: otherwise a backlog would never drain.
                    // Frames the decoder silently dropped would otherwise stay counted forever.
                    long pts = info.presentationTimeUs;
                    if (repeats.remove(pts)) {
                        // The nudge frame: same picture as the one already on screen.
                        c.releaseOutputBuffer(idx, false);
                        if (repeats.size() > 64) repeats.clear();
                        continue;
                    }
                    queuedAt.headMap(pts).clear();
                    boolean behind = queuedAt.size() > 3; // this frame + more than 2 newer ones
                    // Show it at the next refresh. (Passing just "true" would hand SurfaceFlinger the
                    // Mac's wall-clock stamp, which it rejects as implausible.)
                    if (behind) c.releaseOutputBuffer(idx, false);
                    else c.releaseOutputBuffer(idx, System.nanoTime());
                    if (!behind && !firstFrame) {
                        firstFrame = true;
                        Listener fl = listener;
                        if (fl != null) fl.onFirstFrame();
                    }
                    stat(pts);
                    TileLayer tl = tiles;
                    if (tl != null) tl.videoShown(pts);
                }
            } catch (Exception e) {
                break;
            }
        }
    }

    private void requestKey() {
        long now = System.currentTimeMillis();
        if (now - lastKeyRequest < 300) return;
        lastKeyRequest = now;
        OutputStream out = outStream;
        if (out == null) return;
        try { synchronized (out) { out.write(new byte[]{10, 0, 0, 0, 0}); out.flush(); } } catch (IOException ignored) { }
    }

    static String sysprop(String k) {
        try { return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, k); }
        catch (Exception e) { return ""; }
    }

    static long wallUs() { return System.currentTimeMillis() * 1000L; }

    /** Every second, tell the Mac how long frames took from capture to screen (and inside the decoder). */
    private void stat(long pts) {
        long now = wallUs();
        Long q = queuedAt.remove(pts);
        long e2e = now - pts;
        statCount++;
        statE2E += e2e;
        if (e2e > statMax) statMax = e2e;
        if (q != null) statDecode += (System.nanoTime() - q) / 1000;
        if (statSince == 0) statSince = now;
        if (now - statSince < 1_000_000) return;
        OutputStream out = outStream;
        if (out != null) {
            ByteBuffer b = ByteBuffer.allocate(5 + 28);
            b.put((byte) 9).putInt(28).putInt((int) statCount).putLong(statE2E).putLong(statDecode).putLong(statMax);
            try { synchronized (out) { out.write(b.array()); out.flush(); } } catch (IOException ignored) { }
        }
        statCount = statE2E = statDecode = statMax = 0;
        statSince = now;
    }

    private void releaseDecoder() {
        MediaCodec c = decoder;
        decoder = null;
        if (drainThread != null) {
            try { drainThread.join(500); } catch (InterruptedException ignored) { }
            drainThread = null;
        }
        if (c != null) {
            try { c.stop(); } catch (Exception ignored) { }
            try { c.release(); } catch (Exception ignored) { }
        }
    }

    private void onAudioConfig(byte[] b, int len) {
        ByteBuffer bb = ByteBuffer.wrap(b, 0, len);
        int rate = bb.getInt();
        int channels = bb.get() & 0xff;
        if (audio != null) audio.release();
        audio = new AudioOut(rate, channels);
        audio.setVolume(muted ? 0f : volume);
    }

    // ---- The TV's own volume, shared with the sender (as AirPlay does)

    private android.media.AudioManager am() { return (android.media.AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE); }
    private volatile int lastSetIndex = -1;
    private volatile boolean lastSetMuted;
    private android.content.BroadcastReceiver volumeWatcher;
    private final java.util.concurrent.ExecutorService volumeExec = java.util.concurrent.Executors.newSingleThreadExecutor();

    /** The volume the TV plays at when not muted (getStreamVolume says 0 while muted). */
    private static int audibleIndex(android.media.AudioManager am) {
        try {
            return (Integer) android.media.AudioManager.class.getMethod("getLastAudibleStreamVolume", int.class)
                    .invoke(am, android.media.AudioManager.STREAM_MUSIC);
        } catch (Exception e) {
            return am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
        }
    }

    private void onTvVolume(byte[] b, int len) {
        if (len < 5) return;
        ByteBuffer bb = ByteBuffer.wrap(b, 0, len);
        float v = Math.max(0f, Math.min(1f, bb.getFloat()));
        boolean m = bb.get() != 0;
        android.media.AudioManager am = am();
        int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        int idx = Math.round(v * max);
        lastSetIndex = idx;
        lastSetMuted = m;
        if (audio != null) audio.setVolume(1f); // loudness comes from the TV itself now
        int flags = android.media.AudioManager.FLAG_SHOW_UI;
        boolean wasMuted = am.isStreamMute(android.media.AudioManager.STREAM_MUSIC);
        // Level first (it would also unmute), then the mute state the Mac asked for.
        if ((wasMuted ? audibleIndex(am) : am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)) != idx)
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, idx, flags);
        if (am.isStreamMute(android.media.AudioManager.STREAM_MUSIC) != m)
            am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                    m ? android.media.AudioManager.ADJUST_MUTE : android.media.AudioManager.ADJUST_UNMUTE, flags);
    }

    /** Tells the sender the TV's volume. Skips the echo of a change the sender itself just made. */
    private void reportTvVolume(boolean force) {
        OutputStream out = outStream;
        if (out == null) return;
        android.media.AudioManager am = am();
        boolean m = am.isStreamMute(android.media.AudioManager.STREAM_MUSIC);
        int idx = m ? audibleIndex(am) : am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
        if (!force && idx == lastSetIndex && m == lastSetMuted) return;
        lastSetIndex = idx;
        lastSetMuted = m;
        float v = idx / (float) am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        ByteBuffer msg = ByteBuffer.allocate(10);
        msg.put((byte) 14).putInt(5).putFloat(v).put((byte) (m ? 1 : 0));
        try { synchronized (out) { out.write(msg.array()); out.flush(); } } catch (IOException ignored) { }
    }

    private synchronized void watchTvVolume(boolean on) {
        if (on && volumeWatcher == null) {
            volumeWatcher = new android.content.BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    int stream = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
                    if (stream == android.media.AudioManager.STREAM_MUSIC || stream == -1)
                        volumeExec.execute(() -> reportTvVolume(false)); // never touch the network on the main thread
                }
            };
            android.content.IntentFilter f = new android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION");
            f.addAction("android.media.STREAM_MUTE_CHANGED_ACTION");
            ctx.registerReceiver(volumeWatcher, f);
        } else if (!on && volumeWatcher != null) {
            try { ctx.unregisterReceiver(volumeWatcher); } catch (Exception ignored) { }
            volumeWatcher = null;
        }
    }

    private void onVolume(byte[] b, int len) {
        ByteBuffer bb = ByteBuffer.wrap(b, 0, len);
        volume = Math.max(0f, Math.min(1f, bb.getFloat()));
        muted = bb.get() != 0;
        if (audio != null) audio.setVolume(muted ? 0f : volume);
    }

    /** Low-latency PCM output with a bounded queue: old audio is dropped, never allowed to pile up. */
    static final class AudioOut {
        private final AudioTrack track;
        private final ArrayBlockingQueue<byte[]> q = new ArrayBlockingQueue<>(64);
        private final Thread t;
        private volatile boolean running = true;
        private final int maxQueuedBytes;

        AudioOut(int rate, int channels) {
            int chMask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            int min = AudioTrack.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(rate).setChannelMask(chMask)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(min)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            maxQueuedBytes = rate * channels * 2 * 60 / 1000; // keep at most ~60 ms waiting
            track.play();
            t = new Thread(this::loop, "tvcast-audio");
            t.setPriority(Thread.MAX_PRIORITY);
            t.start();
            Log.i(TAG, "audio " + rate + "Hz x" + channels + " minBuf=" + min);
        }

        void write(byte[] b, int len) {
            byte[] copy = new byte[len];
            System.arraycopy(b, 0, copy, 0, len);
            if (!q.offer(copy)) { q.poll(); q.offer(copy); }
        }

        void setVolume(float v) { try { track.setVolume(v); } catch (Exception ignored) { } }

        private void loop() {
            int queued;
            while (running) {
                try {
                    byte[] b = q.take();
                    if (b.length == 0) break;
                    // If the network delivered a burst, skip the oldest audio to stay current.
                    queued = 0;
                    for (byte[] x : q) queued += x.length;
                    if (queued > maxQueuedBytes) continue;
                    track.write(b, 0, b.length);
                } catch (InterruptedException e) {
                    break;
                } catch (Exception e) {
                    Log.w(TAG, "audio", e);
                }
            }
        }

        void release() {
            running = false;
            q.clear();
            q.offer(new byte[0]);
            try { t.join(300); } catch (InterruptedException ignored) { }
            try { track.stop(); } catch (Exception ignored) { }
            track.release();
        }
    }
}
