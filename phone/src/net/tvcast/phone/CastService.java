package net.tvcast.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mirrors the phone to the TV: the screen goes through the hardware H.264 encoder straight from a
 * Surface (no copies), apps' sound through Android's playback capture, both over one TCP link in
 * the same format the Mac uses. Runs as a foreground service, as Android requires for capture.
 */
public final class CastService extends Service {
    static final String TAG = "tvcast";
    static final int PORT = 7878;

    // State the UI and the Quick Settings tile read. Changed on any thread, announced on main.
    static final int IDLE = 0, CONNECTING = 1, STREAMING = 2;
    static volatile int state = IDLE;
    static volatile String message = "";
    static volatile String tvName = "";
    static volatile double latencyMs = -1;
    static volatile int fps = 0;
    static Runnable listener;
    private static final Handler main = new Handler(Looper.getMainLooper());

    static void announce() {
        main.post(() -> { if (listener != null) listener.run(); });
        CastTile.refresh();
    }

    private MediaProjection projection;
    private VirtualDisplay display;
    private HandlerThread videoThread;
    private volatile Handler video;
    private volatile Video enc;
    private volatile Link link;
    private Thread audioThread;
    /** Which cast this is. Threads of an earlier one notice the change and leave this one alone. */
    private volatile int session;
    private DisplayManager.DisplayListener rotation;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || "stop".equals(intent.getAction())) {
            message = "";
            shutdown();
            return START_NOT_STICKY;
        }
        if (state != IDLE) shutdown(false);
        final int me = ++session;
        tvName = intent.getStringExtra("name");
        final String host = intent.getStringExtra("host");
        final boolean withAudio = intent.getBooleanExtra("audio", true);
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(intent.getIntExtra("code", 0), (Intent) intent.getParcelableExtra("data"));
        if (projection == null) { fail(me, "Android не дал доступ к экрану"); return START_NOT_STICKY; }
        videoThread = new HandlerThread("tvcast-video", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        videoThread.start();
        video = new Handler(videoThread.getLooper());
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { main.post(() -> { if (session == me) shutdown(); }); }
        }, video);
        state = CONNECTING;
        message = "Подключаюсь…";
        announce();
        final MediaProjection proj = projection;
        final Handler vh = video;
        new Thread(() -> {
            try {
                Link l = new Link(host);
                main.post(() -> {
                    if (session != me) { new Thread(l::close).start(); return; } // stopped while connecting
                    link = l;
                    l.hello(deviceName());
                    l.volume(1f); // the TV's own remote sets the loudness
                    vh.post(() -> startVideo(me));
                    if (withAudio && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        audioThread = new Thread(() -> audioLoop(proj, l), "tvcast-audio");
                        audioThread.start();
                    }
                    // Without it the Wi-Fi chip dozes off between frames. The low-latency kind works
                    // only while this very app is on screen, before Android 14 there is a better one.
                    wifi = ((android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE))
                            .createWifiLock(Build.VERSION.SDK_INT >= 34 ? android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                                    : android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tvcast");
                    wifi.setReferenceCounted(false);
                    wifi.acquire();
                    state = STREAMING;
                    message = "";
                    announce();
                });
                l.readLoop(me); // returns when the link closes
            } catch (IOException e) {
                Log.w(TAG, "link", e);
                fail(me, state == CONNECTING ? "Телевизор не отвечает. Он включён и в этой же сети?" : "Связь с телевизором потеряна");
            }
        }, "tvcast-link").start();
        return START_NOT_STICKY;
    }

    private void fail(int who, String text) {
        main.post(() -> { if (session == who) { message = text; shutdown(); } });
    }

    private void shutdown() { shutdown(true); }

    private void shutdown(boolean stopService) {
        session++;
        final Link l = link; link = null;
        if (l != null) new Thread(l::close).start();
        if (rotation != null) {
            ((DisplayManager) getSystemService(DISPLAY_SERVICE)).unregisterDisplayListener(rotation);
            rotation = null;
        }
        final Video v; final VirtualDisplay d; final MediaProjection p;
        synchronized (videoLock) {      // startVideo may be halfway through
            v = enc; enc = null;
            d = display; display = null;
            p = projection; projection = null;
        }
        final HandlerThread vt = videoThread; videoThread = null; video = null;
        Runnable release = () -> {
            if (d != null) d.release();
            if (v != null) v.release();
            if (p != null) p.stop();
            if (vt != null) vt.quitSafely();
        };
        if (vt != null) new Handler(vt.getLooper()).post(release); else release.run();
        if (audioThread != null) { audioThread.interrupt(); audioThread = null; }
        if (wifi != null) { wifi.release(); wifi = null; }
        state = IDLE; latencyMs = -1; fps = 0;
        announce();
        if (stopService) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); }
    }

    @Override public void onDestroy() { if (state != IDLE) shutdown(false); super.onDestroy(); }

    // ---------------------------------------------------------------- video

    /** Frame size: the phone's screen shrunk to fit the TV's 1920×1080, sides a multiple of 16. */
    private int[] targetSize() {
        Display d = ((DisplayManager) getSystemService(DISPLAY_SERVICE)).getDisplay(Display.DEFAULT_DISPLAY);
        DisplayMetrics m = new DisplayMetrics();
        d.getRealMetrics(m);
        double s = Math.min(1.0, Math.min(1920.0 / m.widthPixels, 1080.0 / m.heightPixels));
        int w = Math.max(16, (int) (m.widthPixels * s) / 16 * 16);
        int h = Math.max(16, (int) (m.heightPixels * s) / 16 * 16);
        return new int[]{w, h, Math.max(120, (int) (m.densityDpi * s))};
    }

    /** On the video thread. (Re)creates the encoder for the current orientation. */
    private void startVideo(int me) {
        if (session != me || projection == null) return;
        int[] t = targetSize();
        if (enc != null && enc.width == t[0] && enc.height == t[1]) return;
        Video old = enc, fresh;
        if (old != null) old.retired = true; // its last frames must not land after the new stream's start
        try {
            fresh = new Video(t[0], t[1], me);
        } catch (Exception e) {
            Log.e(TAG, "encoder", e);
            fail(me, "Кодировщик телефона не запустился");
            return;
        }
        RuntimeException refused = null;
        synchronized (videoLock) {
            if (session == me && projection != null) try {
                enc = fresh;
                if (display == null) {
                    display = projection.createVirtualDisplay("tvcast", t[0], t[1], t[2],
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, fresh.surface, null, video);
                    final Handler h = video;
                    main.post(() -> watchRotation(me, h));
                } else {
                    display.resize(t[0], t[1], t[2]);
                    display.setSurface(fresh.surface);
                }
                fresh = null;
            } catch (RuntimeException e) {      // the permission was withdrawn this very moment
                refused = e;
                enc = old;
            }
        }
        if (refused != null) { Log.w(TAG, "display", refused); fail(me, "Android не дал доступ к экрану"); }
        if (fresh != null) { fresh.release(); return; } // stopped while the encoder was starting
        if (old != null) old.release();
    }

    private final Object videoLock = new Object();
    private android.net.wifi.WifiManager.WifiLock wifi;     // main thread

    private void watchRotation(int me, Handler h) {
        if (session != me || h == null || rotation != null) return;
        rotation = new DisplayManager.DisplayListener() {
            public void onDisplayAdded(int id) { }
            public void onDisplayRemoved(int id) { }
            public void onDisplayChanged(int id) { if (id == Display.DEFAULT_DISPLAY) startVideo(me); }
        };
        ((DisplayManager) getSystemService(DISPLAY_SERVICE)).registerDisplayListener(rotation, h);
        h.post(() -> startVideo(me));   // turned in the meantime?
    }

    private int encoderFailures;
    private long encoderFailedAt;

    /** On the video thread: Android took the encoder away (a camera app, say) or it broke. Start over. */
    private void encoderLost(Video v, int me) {
        if (session != me || enc != v) return;
        long now = System.nanoTime() / 1_000_000;
        encoderFailures = now - encoderFailedAt > 10_000 ? 1 : encoderFailures + 1;
        encoderFailedAt = now;
        if (encoderFailures > 3) { fail(me, "Кодировщик телефона остановился"); return; }
        Handler h = video;
        synchronized (videoLock) {
            if (session != me || enc != v || h == null) return;
            enc = null;
            if (display != null) display.setSurface(null);
        }
        v.release();        // first: there may be only one encoder to have
        h.postDelayed(() -> startVideo(me), encoderFailures * 200L);
    }

    /** One hardware encoder fed by a Surface, with its own thread pulling frames out of it. */
    private final class Video {
        final int width, height;
        final MediaCodec codec;
        final Surface surface;
        private final Thread thread;
        private final int me;
        private volatile boolean done, retired, paused;
        private boolean keyWanted;
        private long keyAskedAt;

        Video(int w, int h, int session) throws IOException {
            width = w; height = h; me = session;
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            MediaCodecInfo.CodecCapabilities caps = codec.getCodecInfo().getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
            // Generous: it is a home network, and too few bits show up as blocks on a big screen.
            f.setInteger(MediaFormat.KEY_BIT_RATE, caps.getVideoCapabilities().getBitrateRange()
                    .clamp(w * h > 1_000_000 ? 24_000_000 : 14_000_000));
            // And a floor under the quality of every block, as on the Mac, where the phone can do it.
            if (Build.VERSION.SDK_INT >= 31 && caps.isFeatureSupported("qp-bounds")) f.setInteger("video-qp-max", 30);
            f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
            f.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, 60f);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10); // the TV asks for key frames when it needs them
            f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);      // B-frames would add a frame of delay
            // Baseline = CAVLC, which lets the TV push each frame out of its decoder at once.
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42); // 1080p at 60
            // Fallback for encoders that ignore Baseline: on a still screen, resend the picture so
            // the TV (which then cannot nudge its decoder) still catches up within 100 ms.
            f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);          // real time
            f.setInteger("low-latency", 1);                      // KEY_LOW_LATENCY on Android 11+
            Surface in = null;
            try {
                try {
                    codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                } catch (Exception e) {
                    // A picky encoder: let it choose profile, level and quality by itself.
                    Log.w(TAG, "encoder refused the full setup", e);
                    codec.reset();
                    for (String k : new String[]{MediaFormat.KEY_PROFILE, MediaFormat.KEY_LEVEL, "video-qp-max"}) if (f.containsKey(k)) f.removeKey(k);
                    codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                }
                in = codec.createInputSurface();
                codec.start();
            } catch (RuntimeException e) {
                codec.release();
                if (in != null) in.release();
                throw e;
            }
            surface = in;
            thread = new Thread(this::drain, "tvcast-encoder");
            thread.setPriority(Thread.MAX_PRIORITY);
            thread.start();
        }

        /** Any thread. Answered by the next frame; see keepAsking for a still screen. */
        synchronized void requestKey() {
            if (paused) { paused = false; attach(true); }
            if (keyWanted) return;
            keyWanted = true;
            askForKey();
        }

        /** The TV does not show the picture now: stop drawing and encoding it, to spare the battery. */
        synchronized void pause() {
            if (paused || retired) return;
            paused = true;
            attach(false);
        }

        /** Detaches the screen from the encoder, and attaches it (again), which draws it once more. */
        private void attach(boolean on) {
            Handler h = video;
            if (h != null) h.post(() -> {
                synchronized (videoLock) {
                    if (enc != this || display == null) return;
                    display.setSurface(null);
                    if (on) display.setSurface(surface);
                }
            });
        }

        private void askForKey() {
            keyAskedAt = System.nanoTime();
            try {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                codec.setParameters(b);
            } catch (Exception ignored) { }
        }

        /**
         * On a still screen Android stops feeding the encoder, so a key frame asked for never comes:
         * re-attaching the surface makes it draw the screen once more.
         */
        private synchronized void keepAsking() {
            if (paused || !keyWanted || System.nanoTime() - keyAskedAt < 250_000_000L) return;
            askForKey();
            attach(true);
        }

        private void drain() {
            try {
                drainLoop();
            } catch (Exception e) {
                if (done) return;
                Log.w(TAG, "encoder lost", e);
                Handler h = video;
                if (h != null) h.post(() -> encoderLost(this, me));
            }
        }

        private void drainLoop() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int frames = 0;
            long since = System.nanoTime();
            while (!done) {
                int idx = codec.dequeueOutputBuffer(info, 50_000);
                Link l = retired ? null : link;
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat f = codec.getOutputFormat();
                    ByteBuffer sps = f.getByteBuffer("csd-0"), pps = f.getByteBuffer("csd-1");
                    if (l != null && sps != null && pps != null) l.config(width, height, sps, pps);
                } else if (idx >= 0) {
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (!config && info.size > 0 && l != null) {
                        ByteBuffer out = codec.getOutputBuffer(idx);
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        if (key) synchronized (this) { keyWanted = false; }
                        // Surface timestamps are System.nanoTime() based: turn them into wall-clock µs.
                        long capturedUs = System.currentTimeMillis() * 1000 - (System.nanoTime() / 1000 - info.presentationTimeUs);
                        out.position(info.offset).limit(info.offset + info.size);
                        if (l.frame(key, capturedUs, out)) frames++;
                    }
                    codec.releaseOutputBuffer(idx, false);
                }
                // A frame was skipped: resync, but only once the network can take a key frame again.
                if (l != null && !paused && l.readyForKey()) requestKey();
                keepAsking();
                long now = System.nanoTime();
                if (now - since >= 1_000_000_000L) {
                    if (!retired) fps = frames;
                    frames = 0; since = now;
                    if (l != null) l.ping();
                    announce();
                }
            }
        }

        void release() {
            done = true;
            if (Thread.currentThread() != thread) try { thread.join(500); } catch (InterruptedException ignored) { }
            try { codec.stop(); } catch (Exception ignored) { }
            codec.release();
            surface.release();
        }
    }

    // ---------------------------------------------------------------- audio

    private void audioLoop(MediaProjection p, Link l) {
        AudioRecord rec = null;
        try {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(p)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
            int min = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            rec = new AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(Math.max(min, 7680))
                    .setAudioPlaybackCaptureConfig(cfg).build();
            rec.startRecording();
            l.audioConfig(48000, 2);
            byte[] buf = new byte[1920]; // 10 ms
            int silent = 0;
            while (link == l && !Thread.currentThread().isInterrupted()) {
                int n = rec.read(buf, 0, buf.length);
                if (n < 0) break;
                if (n == 0) continue;
                // Nothing is playing: after a second of pure silence stop sending it, and let the radio rest.
                boolean quiet = true;
                for (int i = 0; i < n && quiet; i++) quiet = buf[i] == 0;
                silent = quiet ? silent + 1 : 0;
                if (silent <= 100) l.audio(buf, n);
            }
        } catch (Exception e) {
            Log.w(TAG, "audio", e);
        } finally {
            if (rec != null) { try { rec.stop(); } catch (Exception ignored) { } rec.release(); }
        }
    }

    // ---------------------------------------------------------------- link

    /**
     * The TCP link. A writer thread sends messages in order; video waits at most two frames deep.
     * When the network is behind, frames are skipped, and nothing but a key frame may follow a
     * skipped one (the TV would build on a picture it never got, and show blocks).
     */
    private final class Link {
        private final Socket socket;
        private final OutputStream out;
        private final DataInputStream in;
        private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        private final AtomicInteger pendingVideo = new AtomicInteger();
        private final Thread writer;
        private double bestRtt = 1e9, offsetUs;
        private boolean awaitingKey;    // encoder thread only

        Link(String host) throws IOException {
            socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.setSendBufferSize(192 << 10);
            socket.setTrafficClass(0xB8); // DSCP EF: Wi-Fi gives it the voice/video queue
            try {
                socket.connect(new InetSocketAddress(host, PORT), 3000);
            } catch (IOException e) {
                socket.close();
                throw e;
            }
            // The TV answers a ping every second; it may be busy opening its screen for a few.
            socket.setSoTimeout(12000);
            out = socket.getOutputStream();
            in = new DataInputStream(socket.getInputStream());
            writer = new Thread(this::writeLoop, "tvcast-writer");
            writer.setPriority(Thread.MAX_PRIORITY);
            writer.start();
        }

        private byte[] message(int type, int len) {
            byte[] m = new byte[5 + len];
            m[0] = (byte) type;
            ByteBuffer.wrap(m, 1, 4).putInt(len);
            return m;
        }

        void hello(String name) {
            byte[] n = name.getBytes(StandardCharsets.UTF_8);
            byte[] m = message(12, n.length);
            System.arraycopy(n, 0, m, 5, n.length);
            queue.add(m);
        }

        void volume(float v) {
            byte[] m = message(5, 5);
            ByteBuffer.wrap(m, 5, 5).putFloat(v).put((byte) 0);
            queue.add(m);
        }

        void config(int w, int h, ByteBuffer sps, ByteBuffer pps) {
            byte[] m = message(1, 4 + sps.remaining() + pps.remaining());
            ByteBuffer.wrap(m, 5, m.length - 5).putShort((short) w).putShort((short) h).put(sps.duplicate()).put(pps.duplicate());
            queue.add(m);
            awaitingKey = true;
        }

        /** Something was skipped, and there is room again for the key frame that repairs it. */
        boolean readyForKey() { return awaitingKey && pendingVideo.get() < 2; }

        boolean frame(boolean key, long capturedUs, ByteBuffer data) {
            if (pendingVideo.get() >= 2) { awaitingKey = true; return false; }
            if (awaitingKey && !key) return false;
            awaitingKey = false;
            byte[] m = message(2, 9 + data.remaining());
            m[5] = (byte) (key ? 1 : 0);
            ByteBuffer.wrap(m, 6, 8).putLong(capturedUs);
            data.get(m, 14, data.remaining());
            pendingVideo.incrementAndGet();
            queue.add(m);
            return true;
        }

        void audioConfig(int rate, int channels) {
            byte[] m = message(3, 5);
            ByteBuffer.wrap(m, 5, 5).putInt(rate).put((byte) channels);
            queue.add(m);
        }

        void audio(byte[] pcm, int n) {
            if (queue.size() > 24) return; // never let sound fall behind the picture
            byte[] m = message(4, n);
            System.arraycopy(pcm, 0, m, 5, n);
            queue.add(m);
        }

        void ping() {
            byte[] m = message(6, 8);
            ByteBuffer.wrap(m, 5, 8).putLong(System.nanoTime());
            queue.add(m);
        }

        private void writeLoop() {
            try {
                while (true) {
                    byte[] m = queue.take();
                    if (m.length == 0) break;
                    out.write(m);
                    if (m[0] == 2) pendingVideo.decrementAndGet();
                }
            } catch (Exception ignored) {
                try { socket.close(); } catch (IOException e) { }   // wakes the reader, which reports it
            }
        }

        void readLoop(int me) throws IOException {
            byte[] buf = new byte[64];
            while (true) {
                int type = in.readUnsignedByte();
                int len = in.readInt();
                if (len < 0 || len > 1 << 20) throw new IOException("bad length");
                if (len > buf.length) buf = new byte[len];
                in.readFully(buf, 0, len);
                ByteBuffer b = ByteBuffer.wrap(buf, 0, len);
                switch (type) {
                    case 7: // PONG: our nanoTime, then the TV's wall clock
                        if (len == 16) {
                            double rtt = (System.nanoTime() - b.getLong()) / 1e6;
                            if (rtt <= bestRtt * 1.5) {
                                bestRtt = Math.min(bestRtt, rtt);
                                offsetUs = b.getLong() - (System.currentTimeMillis() * 1000.0 - rtt * 500);
                            }
                        }
                        break;
                    case 9: // STATS
                        if (len == 28) {
                            int n = b.getInt();
                            if (n > 0) latencyMs = (b.getLong() / (double) n - offsetUs) / 1000;
                        }
                        break;
                    case 10: { // the TV needs a key frame
                        Video v = enc;
                        if (v != null) v.requestKey();
                        break;
                    }
                    case 20: { // the picture is not on the TV's screen: the next key request ends this
                        Video v = enc;
                        if (v != null) v.pause();
                        break;
                    }
                    case 13: // another device took over the TV
                        fail(me, "Телевизор переключился на другое устройство");
                        return;
                    default:
                        break;
                }
            }
        }

        void close() {
            queue.add(message(8, 0)); // BYE, after whatever is already queued
            queue.add(new byte[0]);   // then the writer stops
            try { writer.join(500); } catch (InterruptedException ignored) { }
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    // ---------------------------------------------------------------- misc

    private String deviceName() {
        String n = Settings.Global.getString(getContentResolver(), "device_name");
        if (n == null || n.isEmpty()) n = Build.MODEL;
        return n;
    }

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("cast", "Трансляция", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, CastService.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(this, 2,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "cast")
                .setSmallIcon(R.drawable.tile)
                .setContentTitle("Экран на телевизоре")
                .setContentText(tvName == null ? "" : tvName)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.tile), "Остановить", stop).build())
                .build();
    }

    static void stop(Context ctx) {
        ctx.startService(new Intent(ctx, CastService.class).setAction("stop"));
    }
}
