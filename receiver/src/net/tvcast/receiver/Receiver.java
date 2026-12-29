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
 *  12 HELLO         always first: the sender's name; a zero byte at its end marks an automatic
 *                   reconnection, which may neither push another sender aside nor wake the TV
 *  13 TAKEN         to the sender: another device took over the screen; do not reconnect.
 *                   With a byte 1: the TV has been turned off
 *  20 HIDDEN        to the sender: the picture is not on screen now, no need to send any. Ends with
 *                   the next KEY_REQUEST (10)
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
        t.awaitReady();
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
    private volatile MediaCodec decoder;
    // Which appearance of the video surface the decoder draws to. Counted, because Android hands out
    // the same Surface object again after it was destroyed and re-created.
    private int decoderSurfaceNo;
    private volatile int surfaceNo;
    private byte[] csd;
    private volatile int videoW, videoH;
    private Thread drainThread;
    private AudioOut audio;
    private float volume = 1f;
    private volatile OutputStream outStream;
    private volatile boolean live;          // a sender is connected
    private volatile boolean needKey = true;
    private long lastRecover;
    private volatile boolean firstFrame;
    private volatile boolean smooth;
    private long lastKeyRequest;
    private final java.util.concurrent.ScheduledExecutorService keyTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean keyTimerSet = new java.util.concurrent.atomic.AtomicBoolean();
    /** Frames handed to the decoder and not yet out, by capture time (decode order = output order). */
    private final java.util.concurrent.ConcurrentSkipListMap<Long, Long> queuedAt = new java.util.concurrent.ConcurrentSkipListMap<>();
    private long statCount, statE2E, statDecode, statMax, statSince;
    private boolean muted;

    private Receiver(Context ctx) {
        this.ctx = ctx;
        smooth = ctx.getSharedPreferences("playback", 0).getBoolean("smooth", false);
    }

    boolean smoothVideo() { return smooth; }

    void toggleSmooth() {
        smooth = !smooth;
        ctx.getSharedPreferences("playback", 0).edit().putBoolean("smooth", smooth).apply();
    }

    /** The screen (re)opened. During a cast it is told so at once: the callbacks it missed don't repeat. */
    void setListener(Listener l) {
        listener = l;
        if (!live) return;
        l.onStreaming(true);
        if (videoW > 0) l.onVideoSize(videoW, videoH);
    }

    /** The screen closed. A newer one may have registered already: that one stays. */
    void dropListener(Listener l, TileLayer t) {
        if (listener == l) listener = null;
        if (tiles == t) tiles = null;
    }

    void setSurface(Surface s) {
        synchronized (surfaceLock) {
            surface = s;
            surfaceNo++;
            surfaceLock.notifyAll();
        }
        // The screen came back mid-cast: the decoder is rebuilt for it by the next key frame.
        if (live) { needKey = true; keyTimer.execute(this::requestKey); }
    }

    void dropSurface(Surface s) {
        synchronized (surfaceLock) { if (surface == s) surface = null; }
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
    private String currentName;             // guarded by takeover
    private boolean endedHidden;            // session threads, one after another
    private Thread sessionThread;
    private final Object takeover = new Object();

    private void serve() {
        while (true) {
            try (ServerSocket server = new ServerSocket()) {
                server.setReuseAddress(true);
                // Set here, not on the accepted socket, so it is in force from the first packet. Small
                // on purpose: what waits here is delay. A sender that sees it full skips pictures.
                server.setReceiveBufferSize(128 << 10);
                server.bind(new java.net.InetSocketAddress(PORT));
                status("Жду подключения…");
                while (true) {
                    final Socket s = server.accept();
                    new Thread(() -> admit(s), "tvcast-session").start();
                }
            } catch (IOException e) {
                Log.w(TAG, "server", e);
                try { Thread.sleep(1000); } catch (InterruptedException ignored) { }
            }
        }
    }

    /** Lets a sender in once it has introduced itself: a mere port probe must not end a cast. */
    private void admit(Socket s) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        DataInputStream in;
        boolean retry;
        String name;
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(5000);
            in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 64 << 10));
            if (in.readUnsignedByte() != 12) throw new IOException("no hello");
            int len = in.readInt();
            if (len < 0 || len > 4096) throw new IOException("bad hello");
            byte[] b = new byte[len];
            in.readFully(b);
            retry = len > 0 && b[len - 1] == 0;
            name = new String(b, 0, retry ? len - 1 : len, "UTF-8");
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) { }
            return;
        }
        synchronized (takeover) {
            // The newest sender wins (as with AirPlay): end the current session first.
            Socket prev = current;
            if (retry) {
                // Nobody pressed anything: the sender is only trying to get back to where it was.
                boolean off = !((android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE)).isInteractive();
                // By name too: a Mac that went from cable to Wi-Fi comes back from another address.
                boolean other = prev != null && !prev.getInetAddress().equals(s.getInetAddress()) && !name.equals(currentName);
                if (off || other) {
                    Log.i(TAG, "reconnection refused: " + (other ? "another sender" : "the TV is off"));
                    try {
                        s.getOutputStream().write(other ? new byte[]{13, 0, 0, 0, 0} : new byte[]{13, 0, 0, 0, 1, 1});
                        s.shutdownOutput();
                        s.setSoTimeout(1000);
                        while (in.read() >= 0) { }      // closing with unread data would discard the answer
                    } catch (IOException ignored) { }
                    try { s.close(); } catch (IOException ignored) { }
                    return;
                }
            }
            if (prev != null) {
                // Tell the old sender it was replaced, so it stops instead of reconnecting.
                final Socket p = prev;
                Thread bye = new Thread(() -> {
                    try { OutputStream o = p.getOutputStream(); synchronized (o) { o.write(new byte[]{13, 0, 0, 0, 0}); o.flush(); } }
                    catch (IOException ignored) { }
                });
                bye.start();        // it may have stopped reading: never wait for it for long
                try { bye.join(300); } catch (InterruptedException ignored) { }
                try { prev.close(); } catch (IOException ignored) { }
            }
            // Its decoder and sound must be gone before ours start: there is one of each.
            if (sessionThread != null) try { sessionThread.join(8000); } catch (InterruptedException ignored) { }
            current = s;
            currentName = name;
            sessionThread = Thread.currentThread();
        }
        handle(s, in, name, retry && endedHidden);
        if (current == s) { current = null; status("Жду подключения…"); }
    }

    private void handle(Socket s, DataInputStream in, String name, boolean behind) {
        android.net.wifi.WifiManager.WifiLock wifi = null;
        try {
            // Senders ping every second; one that has gone silent has left the network.
            s.setSoTimeout(15000);
            // Keeps the Wi-Fi chip from dozing between frames.
            android.net.wifi.WifiManager wm = ctx.getSystemService(android.net.wifi.WifiManager.class);
            if (wm != null) {
                int mode = android.os.Build.VERSION.SDK_INT >= 29
                        ? android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifi = wm.createWifiLock(mode, "tvcast");
                wifi.acquire();
            }
            // Bring the screen to the front whatever the TV is showing (Home, another app, or nothing).
            firstFrame = false;
            // Unless the viewer had left the cast for something else before the link broke.
            if (!behind) {
            wakeScreen();
            Intent i = new Intent(ctx, ScreenActivity.class);
            // "auto": the TV was showing something else, so go back to it when the Mac stops.
            i.putExtra("auto", !ScreenActivity.resumed);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            ctx.startActivity(i);
            for (int k = 0; k < 30 && listener == null; k++) Thread.sleep(100);
            }
            hidden = behind;
            shown = false;
            hiddenSaid = 0;
            int asleep = 0;
            OutputStream out = s.getOutputStream();
            outStream = out;
            needKey = true;
            live = true;
            Listener cur = listener;
            if (cur != null) { cur.onStreaming(true); cur.onPeer(name); }
            Log.i(TAG, "Подключено");
            lastSetIndex = -1;
            reportTvVolume(true);   // the sender adopts the TV's current level
            watchTvVolume(true);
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
                        // Turned off by its remote: that ends the cast, or the Mac would stay without sound.
                        boolean on = ((android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE)).isInteractive();
                        asleep = on ? 0 : asleep + 1;
                        if (asleep >= 4) {
                            synchronized (out) { out.write(new byte[]{13, 0, 0, 0, 1, 1}); out.flush(); }
                            throw new EOFException("the TV is off");
                        }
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
            endedHidden = hidden || shown && surface == null;
            live = false;
            outStream = null;
            if (wifi != null && wifi.isHeld()) wifi.release();
            watchTvVolume(false);
            releaseDecoder();
            if (audio != null) { audio.release(); audio = null; }
            csd = null;
            videoW = videoH = 0;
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
        // Off screen: the key frame that comes with the screen starts the decoder. No waiting here,
        // the sound comes through this thread too.
        if (surface == null && hidden) return;
        startDecoder();
    }

    private boolean closed() { Socket s = current; return s == null || s.isClosed(); }

    private void startDecoder() {
        Surface surf;
        synchronized (surfaceLock) {
            long until = System.currentTimeMillis() + 5000;
            while (surface == null && !shown && System.currentTimeMillis() < until && !closed()) {
                try { surfaceLock.wait(200); } catch (InterruptedException ignored) { }
            }
            surf = surface;
            decoderSurfaceNo = surfaceNo;
        }
        if (surf == null && shown) return;      // left the screen: see onVideoConfig
        if (surf == null) { status("Нет экрана для видео"); return; }
        firstFrame = false;     // whoever shows this picture first lifts the waiting screen
        MediaCodec c = null;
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
            c = MediaCodec.createDecoderByType(mime);
            // On the Xiaomi Stick 4K the extra AVC pictures saturate the hardware at 1080p60.
            boolean stick4k = "MiTV-AYFR0".equals(android.os.Build.MODEL) && c.getName().startsWith("OMX.amlogic.");
            nudge.configure(csd, !stick4k && !hevc);
            Log.i(TAG, "decoder " + c.getName() + ": sps rewritten=" + (cfg != csd) + ", nudge=" + nudge.ready());
            c.configure(f, surf, null, 0);
            c.start();
            decoder = c;
            shown = true;
            final MediaCodec dc = c;
            drainThread = new Thread(() -> drain(dc), "tvcast-drain");
            drainThread.start();
            status("Показываю " + videoW + "×" + videoH + (hevc ? " HEVC" : " H.264"));
        } catch (Exception e) {
            Log.e(TAG, "decoder", e);
            status("Ошибка декодера: " + e.getMessage());
            decoder = null;
            // It may hold the TV's only hardware decoder: left to the garbage collector it would
            // block the next attempt.
            if (c != null) try { c.release(); } catch (Exception ignored) { }
        }
    }

    /** Returns the offset where the second NAL (PPS) starts inside an Annex-B SPS+PPS blob. */
    private static int[] splitCsd(byte[] d) {
        for (int i = 4; i + 3 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1) return new int[]{i};
        }
        return null;
    }

    // Session thread only.
    private boolean hidden;         // the screen is gone, or was when last looked
    private boolean shown;          // this session has had a picture on screen
    private long hiddenSaid;

    private void onVideoFrame(byte[] b, int len) {
        MediaCodec c = decoder;
        int flags = b[0];
        boolean key = (flags & 1) != 0;
        if (surface == null) {
            // Home or Back during a cast: only the sound goes on, and the decoder is free for others.
            needKey = true;
            if (c != null) releaseDecoder();
            OutputStream out = outStream;
            hidden = true;
            long now = android.os.SystemClock.uptimeMillis();
            // Again if pictures still come: the sender may have started afresh (a phone turned round).
            if (out != null && now - hiddenSaid > 1000) {
                hiddenSaid = now;
                try { synchronized (out) { out.write(new byte[]{20, 0, 0, 0, 0}); out.flush(); } } catch (IOException ignored) { }
                // The screen came back at this very moment: its request must come after this message.
                if (surface != null) { synchronized (this) { lastKeyRequest = 0; } requestKey(); }
            }
            return;
        }
        hidden = false;
        if (c == null || surfaceNo != decoderSurfaceNo) {
            needKey = true;
            if (csd != null) recoverDecoder(c == null ? "no decoder" : "new surface");
            if ((c = decoder) == null || surfaceNo != decoderSurfaceNo) { requestKey(); return; }
        }
        // A frame is never thrown away for being late: that would break the chain of references and
        // need a key frame, many times bigger. Senders skip pictures before encoding them instead.
        if (needKey && !key) { requestKey(); return; }
        needKey = false;
        long pts = ByteBuffer.wrap(b, 1, 8).getLong();
        try {
            // While the decoder is busy just wait: the sender notices and slows down.
            int idx = -1;
            for (int k = 0; k < 25 && idx < 0; k++) idx = c.dequeueInputBuffer(20000);
            if (idx < 0) { recoverDecoder("decoder stuck"); requestKey(); return; }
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
            requestKey();
        } catch (Exception e) {
            Log.w(TAG, "queue", e);
            needKey = true;     // this frame never reached the decoder; the next ones build on it
            requestKey();
        }
    }

    private void recoverDecoder(String why) {
        long now = System.currentTimeMillis();
        needKey = true;
        if (now - lastRecover < 1000) return;
        lastRecover = now;
        Log.w(TAG, "restarting decoder (" + why + ")");
        releaseDecoder();
        startDecoder();
    }

    private void drain(MediaCodec c) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long lastRendered = 0;
        long offset = Long.MAX_VALUE;
        while (decoder == c) {
            try {
                int idx = c.dequeueOutputBuffer(info, 50000);
                if (idx >= 0) {
                    // Render now, ignoring timestamps: lowest possible delay. The screen takes one
                    // frame per refresh, so if newer frames are already inside the decoder, skip
                    // showing this one: otherwise a backlog would never drain.
                    // Frames the decoder silently dropped would otherwise stay counted forever.
                    long pts = info.presentationTimeUs;
                    if (repeats.remove(pts)) {
                        // The nudge frame: same picture as the one already on screen.
                        c.releaseOutputBuffer(idx, false);
                        if (repeats.size() > 64) repeats.headSet(pts).clear();
                        continue;
                    }
                    queuedAt.headMap(pts).clear();
                    long now = System.nanoTime();
                    // Convert the sender's clock to local monotonic time using the earliest
                    // arrival. Keep presentation timestamps evenly spaced across Wi-Fi bursts.
                    long target = now;
                    if (smooth) {
                        long sample = now - pts * 1000L;
                        if (sample < offset || sample - offset > 500_000_000L) offset = sample;
                        target = pts * 1000L + offset + 90_000_000L;
                    } else {
                        offset = Long.MAX_VALUE;
                    }
                    // A decoder can have a permanent pipeline of three or more frames. Never
                    // discard every output just because the next pictures are already queued.
                    boolean behind = target <= now && queuedAt.size() > 3 && now - lastRendered < 15_000_000L;
                    // Pass a monotonic timestamp. Passing "true" uses the sender's wall clock.
                    if (behind) c.releaseOutputBuffer(idx, false);
                    else {
                        c.releaseOutputBuffer(idx, Math.max(now, target));
                        lastRendered = now;
                    }
                    if (!behind && !firstFrame) {
                        firstFrame = true;
                        Listener fl = listener;
                        if (fl != null) fl.onFirstFrame();
                    }
                    stat(pts, behind ? 0 : Math.max(0, target - now) / 1000);
                    TileLayer tl = tiles;
                    if (tl != null) tl.videoShown(pts);
                }
            } catch (Exception e) {
                // Taken away while the screen stands still: no frame would come to notice it.
                if (decoder == c) { needKey = true; requestKey(); }
                break;
            }
        }
    }

    /**
     * Asks the sender for a key frame, and again every second until one gets decoded: on a still
     * screen nothing else would ever come to repair the picture.
     */
    private synchronized void requestKey() {
        OutputStream out = outStream;
        if (out == null) return;
        long now = System.currentTimeMillis();
        boolean tooSoon = now - lastKeyRequest < 300;
        if (keyTimerSet.compareAndSet(false, true)) keyTimer.schedule(() -> {
            keyTimerSet.set(false);
            if (needKey && live && surface != null) requestKey();
        }, tooSoon ? 300 : 1000, java.util.concurrent.TimeUnit.MILLISECONDS);
        if (tooSoon) return;
        lastKeyRequest = now;
        try { synchronized (out) { out.write(new byte[]{10, 0, 0, 0, 0}); out.flush(); } } catch (IOException ignored) { }
    }

    static String sysprop(String k) {
        try { return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, k); }
        catch (Exception e) { return ""; }
    }

    static long wallUs() { return System.currentTimeMillis() * 1000L; }

    /** Every second, tell the Mac how long frames took from capture to screen (and inside the decoder). */
    private void stat(long pts, long pendingUs) {
        long now = wallUs();
        Long q = queuedAt.remove(pts);
        long e2e = now - pts + pendingUs;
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
        queuedAt.clear();
        repeats.clear();
        // A new decoder can belong to a different sender with a different wall clock.
        statCount = statE2E = statDecode = statMax = statSince = 0;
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
            int queued, least = Integer.MAX_VALUE;
            long since = System.nanoTime();
            while (running) {
                try {
                    byte[] b = q.take();
                    if (b.length == 0) break;
                    // If the network delivered a burst, skip the oldest audio to stay current.
                    queued = 0;
                    for (byte[] x : q) queued += x.length;
                    if (queued > maxQueuedBytes) continue;
                    // Sound comes in as fast as it goes out, so what one burst left waiting would
                    // stay for good, and the sound late with it. Never below 20 ms for 2 s: spare.
                    least = Math.min(least, queued);
                    long now = System.nanoTime();
                    if (now - since > 2_000_000_000L) {
                        boolean spare = least > maxQueuedBytes / 3;
                        since = now; least = Integer.MAX_VALUE;
                        if (spare) continue;
                    }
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
