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
    private Handler video;
    private Video enc;
    private Link link;
    private Thread audioThread;
    private volatile boolean stopping;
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
        stopping = false;
        tvName = intent.getStringExtra("name");
        final String host = intent.getStringExtra("host");
        final boolean withAudio = intent.getBooleanExtra("audio", true);
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(intent.getIntExtra("code", 0), (Intent) intent.getParcelableExtra("data"));
        if (projection == null) { fail("Android не дал доступ к экрану"); return START_NOT_STICKY; }
        videoThread = new HandlerThread("tvcast-video", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        videoThread.start();
        video = new Handler(videoThread.getLooper());
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { main.post(() -> shutdown()); }
        }, video);
        state = CONNECTING;
        message = "Подключаюсь…";
        announce();
        new Thread(() -> {
            try {
                Link l = new Link(host);
                link = l;
                l.hello(deviceName());
                l.volume(1f); // the TV's own remote sets the loudness
                video.post(this::startVideo);
                if (withAudio && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    audioThread = new Thread(this::audioLoop, "tvcast-audio");
                    audioThread.start();
                }
                state = STREAMING;
                message = "";
                announce();
                l.readLoop(); // returns when the link closes
            } catch (IOException e) {
                Log.w(TAG, "link", e);
                if (!stopping) fail(state == CONNECTING ? "Телевизор не отвечает. Он включён и в этой же сети?" : "Связь с телевизором потеряна");
            }
        }, "tvcast-link").start();
        return START_NOT_STICKY;
    }

    private void fail(String text) {
        main.post(() -> { message = text; shutdown(); });
    }

    private void shutdown() { shutdown(true); }

    private void shutdown(boolean stopService) {
        stopping = true;
        final Link l = link; link = null;
        if (l != null) new Thread(l::close).start();
        if (rotation != null) {
            ((DisplayManager) getSystemService(DISPLAY_SERVICE)).unregisterDisplayListener(rotation);
            rotation = null;
        }
        final Video v = enc; enc = null;
        final VirtualDisplay d = display; display = null;
        final MediaProjection p = projection; projection = null;
        final HandlerThread vt = videoThread; videoThread = null; video = null;
        Runnable release = () -> {
            if (d != null) d.release();
            if (v != null) v.release();
            if (p != null) p.stop();
            if (vt != null) vt.quitSafely();
        };
        if (vt != null) new Handler(vt.getLooper()).post(release); else release.run();
        if (audioThread != null) { audioThread.interrupt(); audioThread = null; }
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
    private void startVideo() {
        if (stopping || projection == null) return;
        int[] t = targetSize();
        if (enc != null && enc.width == t[0] && enc.height == t[1]) return;
        Video old = enc;
        try {
            enc = new Video(t[0], t[1]);
        } catch (Exception e) {
            Log.e(TAG, "encoder", e);
            fail("Кодировщик телефона не запустился");
            return;
        }
        if (display == null) {
            display = projection.createVirtualDisplay("tvcast", t[0], t[1], t[2],
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, enc.surface, null, video);
            rotation = new DisplayManager.DisplayListener() {
                public void onDisplayAdded(int id) { }
                public void onDisplayRemoved(int id) { }
                public void onDisplayChanged(int id) { if (id == Display.DEFAULT_DISPLAY) startVideo(); }
            };
            ((DisplayManager) getSystemService(DISPLAY_SERVICE)).registerDisplayListener(rotation, video);
        } else {
            display.resize(t[0], t[1], t[2]);
            display.setSurface(enc.surface);
        }
        if (old != null) old.release();
    }

    /** One hardware encoder fed by a Surface, with its own thread pulling frames out of it. */
    private final class Video {
        final int width, height;
        final MediaCodec codec;
        final Surface surface;
        private final Thread thread;
        private volatile boolean done;

        Video(int w, int h) throws IOException {
            width = w; height = h;
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, w * h > 1_000_000 ? 10_000_000 : 6_000_000);
            f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
            f.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, 60f);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10); // the TV asks for key frames when it needs them
            f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);      // B-frames would add a frame of delay
            // Baseline = CAVLC, which lets the TV push each frame out of its decoder at once.
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41);
            // Fallback for encoders that ignore Baseline: on a still screen, resend the picture so
            // the TV (which then cannot nudge its decoder) still catches up within 100 ms.
            f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);          // real time
            f.setInteger("low-latency", 1);                      // KEY_LOW_LATENCY on Android 11+
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = codec.createInputSurface();
            codec.start();
            thread = new Thread(this::drain, "tvcast-encoder");
            thread.setPriority(Thread.MAX_PRIORITY);
            thread.start();
        }

        void requestKey() {
            try {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                codec.setParameters(b);
            } catch (Exception ignored) { }
        }

        private void drain() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int frames = 0;
            long since = System.nanoTime();
            while (!done) {
                int idx;
                try { idx = codec.dequeueOutputBuffer(info, 50_000); } catch (Exception e) { break; }
                Link l = link;
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat f = codec.getOutputFormat();
                    ByteBuffer sps = f.getByteBuffer("csd-0"), pps = f.getByteBuffer("csd-1");
                    if (l != null && sps != null && pps != null) l.config(width, height, sps, pps);
                } else if (idx >= 0) {
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (!config && info.size > 0 && l != null) {
                        ByteBuffer out = codec.getOutputBuffer(idx);
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        // Surface timestamps are System.nanoTime() based: turn them into wall-clock µs.
                        long capturedUs = System.currentTimeMillis() * 1000 - (System.nanoTime() / 1000 - info.presentationTimeUs);
                        out.position(info.offset).limit(info.offset + info.size);
                        if (l.frame(key, capturedUs, out)) frames++;
                        else requestKey(); // the link was busy and a frame was skipped: resync
                    }
                    try { codec.releaseOutputBuffer(idx, false); } catch (Exception e) { break; }
                }
                long now = System.nanoTime();
                if (now - since >= 1_000_000_000L) {
                    fps = frames; frames = 0; since = now;
                    if (l != null) l.ping();
                    announce();
                }
            }
        }

        void release() {
            done = true;
            try { thread.join(500); } catch (InterruptedException ignored) { }
            try { codec.stop(); } catch (Exception ignored) { }
            codec.release();
            surface.release();
        }
    }

    // ---------------------------------------------------------------- audio

    private void audioLoop() {
        AudioRecord rec = null;
        try {
            MediaProjection p = projection;
            if (p == null) return;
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
            Link l = link;
            if (l != null) l.audioConfig(48000, 2);
            byte[] buf = new byte[1920]; // 10 ms
            while (!stopping && !Thread.currentThread().isInterrupted()) {
                int n = rec.read(buf, 0, buf.length);
                if (n <= 0) continue;
                l = link;
                if (l == null) break;
                l.audio(buf, n);
            }
        } catch (Exception e) {
            Log.w(TAG, "audio", e);
        } finally {
            if (rec != null) { try { rec.stop(); } catch (Exception ignored) { } rec.release(); }
        }
    }

    // ---------------------------------------------------------------- link

    /**
     * The TCP link. A writer thread sends messages in order; video waits at most two frames deep
     * (older frames are dropped and the encoder resyncs), so a slow moment on Wi-Fi never turns
     * into a growing delay.
     */
    private final class Link {
        private final Socket socket;
        private final OutputStream out;
        private final DataInputStream in;
        private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        private final AtomicInteger pendingVideo = new AtomicInteger();
        private final Thread writer;
        private double bestRtt = 1e9, offsetUs;

        Link(String host) throws IOException {
            socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.setSendBufferSize(96 << 10);
            socket.setTrafficClass(0xB8); // DSCP EF: Wi-Fi gives it the voice/video queue
            socket.connect(new InetSocketAddress(host, PORT), 3000);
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
        }

        boolean frame(boolean key, long capturedUs, ByteBuffer data) {
            if (!key && pendingVideo.get() >= 2) return false;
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
            }
        }

        void readLoop() throws IOException {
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
                    case 13: // another device took over the TV
                        fail("Телевизор переключился на другое устройство");
                        stopping = true;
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
