package net.tvcast.receiver;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

/**
 * Full-screen receiver. Idle: a calm animated backdrop with one instruction. Streaming: the Mac's
 * picture, faded in on its first frame. When the Mac stops, the TV returns to what it was showing.
 */
public class ScreenActivity extends Activity implements Receiver.Listener, SurfaceHolder.Callback {
    static volatile boolean resumed;

    private FrameLayout root;
    private SurfaceView video;
    private TileLayer tileLayer;
    private FrameLayout idle;
    private TextView status, toast;
    private View dot;
    private Ambient ambient;
    private Glyph glyph;
    private View center, pill, qr;
    private TextView title, hint;

    // Apple-like curves: a fast start that settles softly, and a gentle in-out for loops.
    static final Interpolator OUT = new PathInterpolator(0.16f, 1f, 0.3f, 1f);
    static final Interpolator IN_OUT = new PathInterpolator(0.45f, 0f, 0.2f, 1f);
    private int videoW = 16, videoH = 9, layerW, layerH;
    private boolean auto;
    private boolean streaming;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        auto = getIntent().getBooleanExtra("auto", false);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        video = new SurfaceView(this);
        // Some TV video planes retain the last picture even under an opaque idle view.
        // Only keep a Surface while a sender is connected.
        video.setVisibility(View.INVISIBLE);
        // One size for good: the picture is only scaled when its shape changes. Resizing the surface
        // while the decoder draws into it (a phone being turned) sometimes left Android 9 with the
        // new position and the old size: a tiny picture, or none.
        video.getHolder().setFixedSize(1920, 1080);
        video.getHolder().addCallback(this);
        root.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        tileLayer = new TileLayer(this);
        root.addView(tileLayer, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        root.addView(buildIdle(), new FrameLayout.LayoutParams(-1, -1));
        root.addView(buildToast());
        root.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> fitVideo());
        setContentView(root);
        hideSystemUi();

        startForegroundService(new Intent(this, ListenService.class));
        Receiver r = Receiver.get(this);
        r.setListener(this);
        r.setTiles(tileLayer);
        r.start();
        onStatus("");
        entrance();
    }

    /** First appearance: the mark, then the words, rise into place one after another. */
    private void entrance() {
        View[] parts = {glyph, title, hint, pill, qr};
        for (int i = 0; i < parts.length; i++) {
            View v = parts[i];
            v.setAlpha(0f);
            v.setTranslationY(dp(i >= 3 ? 16 : 26));
            if (i == 0) { v.setScaleX(0.86f); v.setScaleY(0.86f); }
            v.animate().alpha(1f).translationY(0).scaleX(1f).scaleY(1f)
                    .setStartDelay(120 + i * 70L).setDuration(i == 0 ? 900 : 700).setInterpolator(OUT).withLayer().start();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra("auto", false)) auto = true;
    }

    @Override protected void onResume() { super.onResume(); resumed = true; hideSystemUi(); if (!streaming) { ambient.start(); glyph.start(); } }
    @Override protected void onPause() { super.onPause(); resumed = false; ambient.stop(); glyph.stop(); }

    @Override public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER || keyCode == android.view.KeyEvent.KEYCODE_ENTER) {
            if (event.getRepeatCount() == 0) {
                Receiver.get(this).toggleSmooth();
                showToast(playbackMode());
                if (!streaming) onStatus("");
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        Receiver.get(this).dropListener(this, tileLayer);
        tileLayer.destroy();
        super.onDestroy();
    }

    // ---------- layout ----------

    private float dp(float v) { return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    private TextView text(float sp, int color, String family) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create(family, Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);
        return t;
    }

    private View buildIdle() {
        idle = new FrameLayout(this);
        // Opaque, so the window's visible area is the whole screen: with a video surface in the
        // window Android otherwise sizes it from the children's unscaled bounds and crops it.
        idle.setBackgroundColor(0xFF06060A);
        ambient = new Ambient(this);
        // The light fields are blurry by nature: they are drawn at a quarter of the resolution
        // into their own GPU layer, which the GPU stretches to the screen as one quad.
        ambient.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        ambient.setPivotX(0); ambient.setPivotY(0);
        idle.addView(ambient, new FrameLayout.LayoutParams(Ambient.FW, Ambient.FH));
        idle.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> {
            ambient.setScaleX((r - l) / (float) Ambient.FW); ambient.setScaleY((bt - t) / (float) Ambient.FH);
        });

        LinearLayout center = new LinearLayout(this);
        this.center = center;
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        glyph = new Glyph(this);
        center.addView(glyph, new LinearLayout.LayoutParams((int) dp(200), (int) dp(150)));

        title = text(44, Color.WHITE, "sans-serif-medium");
        title.setLetterSpacing(-0.01f);
        title.setText("Трансляция");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = (int) dp(12);
        center.addView(title, lp);

        hint = text(19, 0x99FFFFFF, "sans-serif");
        hint.setText("Mac: значок телевизора в строке меню\nТелефон: приложение «На телевизор»");
        hint.setLineSpacing(dp(6), 1f);
        hint.setGravity(Gravity.CENTER);
        lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = (int) dp(14);
        center.addView(hint, lp);
        idle.addView(center, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        // Status pill at the bottom: "● Готов к приёму · <TV> · <IP>"
        LinearLayout pill = new LinearLayout(this);
        this.pill = pill;
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        int ph = (int) dp(16), pv = (int) dp(9);
        pill.setPadding(ph, pv, ph + (int) dp(2), pv);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(100));
        bg.setColor(0x1FFFFFFF);
        bg.setStroke((int) dp(1), 0x14FFFFFF);
        pill.setBackground(bg);
        dot = new View(this);
        GradientDrawable dg = new GradientDrawable();
        dg.setShape(GradientDrawable.OVAL);
        dg.setColor(0xFF34C759);
        dot.setBackground(dg);
        pill.addView(dot, new LinearLayout.LayoutParams((int) dp(8), (int) dp(8)));
        status = text(14, 0xCCFFFFFF, "sans-serif-medium");
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-2, -2);
        sl.leftMargin = (int) dp(10);
        pill.addView(status, sl);
        FrameLayout.LayoutParams pl = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        pl.bottomMargin = (int) dp(40);
        idle.addView(pill, pl);

        qr = buildQr();
        FrameLayout.LayoutParams ql = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL | Gravity.RIGHT);
        ql.rightMargin = (int) dp(48);
        idle.addView(qr, ql);
        return idle;
    }

    /**
     * The phone app's download link (releases/latest/download/tvcast-phone.apk on GitHub) as a QR
     * code: one hex number per row, made with macOS's CIQRCodeGenerator.
     */
    private static final int QR_SIZE = 37;
    private static final String[] QR = {
            "1fc837a87f", "105b059f41", "174e52c65d", "175a187e5d", "1745e3e55d", "1054fcc741",
            "1fd555557f", "1a3a100", "1f7d697eaa", "d1033b50e", "8cf00cfad", "188655f3ba",
            "2661d4fdd", "1c3defe1e6", "ee4f10a77", "d05a3c7b9", "d596a5edd", "1b1432e126",
            "4f04c2f7", "d2a55b4c1", "197a080fdf", "151def2522", "370f54b97", "90984d7f1",
            "59485edf", "16001fa58e", "16f729c613", "13aa6383c1", "15ce3a5bf4", "11df2b10",
            "1fdcf85f5b", "104da5c513", "17556a7ffd", "175817e7df", "175720492b", "105253c3a1",
            "1fda0e5ca7",
    };

    private View buildQr() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        // Whole pixels per module, and the quiet border of four modules the standard asks for.
        int cell = Math.max(2, Math.round(dp(4))), side = (QR_SIZE + 8) * cell;
        Bitmap b = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        c.drawRoundRect(0, 0, side, side, dp(14), dp(14), p);
        p.setAntiAlias(false);
        p.setColor(0xFF06060A);
        for (int y = 0; y < QR_SIZE; y++) {
            long row = Long.parseLong(QR[y], 16);
            for (int x = 0; x < QR_SIZE; x++) {
                if ((row >> (QR_SIZE - 1 - x) & 1) == 0) continue;
                int l = (x + 4) * cell, t = (y + 4) * cell;
                c.drawRect(l, t, l + cell, t + cell, p);
            }
        }
        ImageView code = new ImageView(this);
        code.setImageBitmap(b);
        code.setContentDescription("QR-код: скачать приложение для Android");
        box.addView(code, new LinearLayout.LayoutParams(side, side));
        TextView label = text(15, 0xCCFFFFFF, "sans-serif-medium");
        label.setText("Приложение для Android");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = (int) dp(14);
        box.addView(label, lp);
        TextView sub = text(13, 0x99FFFFFF, "sans-serif");
        sub.setText("Наведите камеру телефона");
        lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = (int) dp(6);
        box.addView(sub, lp);
        return box;
    }

    private View buildToast() {
        toast = text(17, Color.WHITE, "sans-serif-medium");
        int h = (int) dp(22), v = (int) dp(12);
        toast.setPadding(h, v, h, v);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(100));
        bg.setColor(0xD91C1C1E);
        bg.setStroke((int) dp(1), 0x1FFFFFFF);
        toast.setBackground(bg);
        toast.setAlpha(0f);
        toast.setTranslationY(-dp(20));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = (int) dp(32);
        toast.setLayoutParams(lp);
        return toast;
    }

    private void showToast(String msg) {
        toast.setText(msg);
        toast.animate().cancel();
        toast.setScaleX(0.92f); toast.setScaleY(0.92f);
        toast.animate().alpha(1f).translationY(0).scaleX(1f).scaleY(1f).setStartDelay(0).setDuration(520).setInterpolator(OUT)
                .withEndAction(() -> toast.animate().alpha(0f).translationY(-dp(14)).scaleX(0.96f).scaleY(0.96f)
                        .setStartDelay(2000).setDuration(380).setInterpolator(IN_OUT).start())
                .withLayer().start();
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private static String ip() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.getName().startsWith("tun")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return "нет сети";
    }

    // ---------- receiver callbacks ----------

    private String playbackMode() {
        return Receiver.get(this).smoothVideo() ? "Плавное видео" : "Минимальная задержка";
    }

    @Override
    public void onStatus(String text) {
        runOnUiThread(() -> {
            if (streaming) {
                // Keep the peer's name while connecting, and surface decoder errors on the idle screen.
                if (!text.isEmpty()) status.setText(text);
                return;
            }
            status.setText("Готов к приёму · " + Receiver.get(this).tvName() + " · " + ip()
                    + "   |   ОК · " + playbackMode());
        });
    }

    @Override
    public void onPeer(String name) {
        runOnUiThread(() -> {
            showToast(name + " подключён");
            glyph.setConnecting(true);
            status.setText("Подключается " + name + "…");
        });
    }

    @Override
    public void onVideoSize(int w, int h) {
        runOnUiThread(() -> { videoW = w; videoH = h; fitVideo(); });
    }

    @Override
    public void onLayerSize(int w, int h) {
        runOnUiThread(() -> { layerW = w; layerH = h; fitVideo(); });
    }

    @Override
    public void onFirstFrame() {
        runOnUiThread(() -> {
            // Reveal: the waiting screen flies past the viewer and dissolves into the picture.
            idle.animate().cancel();
            idle.animate().alpha(0f).scaleX(1.12f).scaleY(1.12f).setDuration(460).setInterpolator(OUT).withLayer()
                    .withEndAction(() -> { idle.setVisibility(View.GONE); ambient.stop(); glyph.setConnecting(false); }).start();
        });
    }

    @Override
    public void onStreaming(boolean on) {
        runOnUiThread(() -> {
            streaming = on;
            video.setVisibility(on ? View.VISIBLE : View.INVISIBLE);
            hideSystemUi();
            if (on) return;
            glyph.setConnecting(false);
            onStatus("");
            idle.setVisibility(View.VISIBLE);
            idle.animate().cancel();
            idle.setScaleX(1f);
            idle.setScaleY(1f);
            idle.setAlpha(1f);
            if (resumed) ambient.start();
            if (auto) {
                // The Mac stopped: return to whatever the TV was showing before.
                // Not if another cast has taken its place by then: that one inherits the promise.
                root.postDelayed(() -> { if (!streaming && auto) { auto = false; moveTaskToBack(true); } }, 900);
            }
        });
    }

    /** Letterbox the picture so a 16:10 Mac screen is not stretched on the 16:9 TV. */
    private void fitVideo() {
        int W = root.getWidth(), H = root.getHeight();
        if (W == 0 || H == 0) return;
        // The picture's shape comes from the sharp layer when there is one: it is the Mac's screen
        // pixel for pixel, while the video's size is rounded to multiples of 16. The video is
        // stretched by that rounding (a fraction of a percent) so both line up exactly.
        int pw = layerW > 0 ? layerW : videoW, ph = layerW > 0 ? layerH : videoH;
        if (pw <= 0 || ph <= 0) return;
        int w = W, h = (int) ((long) W * ph / pw);
        if (h > H) { h = H; w = (int) ((long) H * pw / ph); }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) video.getLayoutParams();
        if (lp.width != w || lp.height != h) {
            lp.width = w; lp.height = h; lp.gravity = Gravity.CENTER;
            video.setLayoutParams(lp);
            // The sharp layer covers exactly the picture.
            tileLayer.setLayoutParams(new FrameLayout.LayoutParams(w, h, Gravity.CENTER));
        }
    }

    @Override public void surfaceCreated(SurfaceHolder h) { Receiver.get(this).setSurface(h.getSurface()); }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }
    @Override public void surfaceDestroyed(SurfaceHolder h) { Receiver.get(this).dropSurface(h.getSurface()); }

    // ---------- drawing ----------
    // Everything below is drawn from bitmaps or a few strokes per frame, so a 32-bit TV GPU keeps
    // a steady 60 fps. Nothing is allocated while animating.

    /**
     * Soft light fields drifting over near-black. Each field is a small pre-rendered radial
     * gradient, scaled up by the GPU: one textured quad per field per frame.
     */
    static final class Ambient extends View {
        private final Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Bitmap[] blobs;
        private final float[][] orbit = {  // x, y, rx, ry, period s, phase, size
                {0.28f, 0.34f, 0.16f, 0.12f, 31f, 0f, 1.05f},
                {0.74f, 0.64f, 0.15f, 0.13f, 39f, 2f, 0.95f},
                {0.56f, 0.20f, 0.20f, 0.09f, 47f, 4f, 0.85f},
                {0.18f, 0.80f, 0.10f, 0.08f, 53f, 1f, 0.75f}};
        private final android.graphics.Matrix m = new android.graphics.Matrix();
        private final android.graphics.RectF dst = new android.graphics.RectF();
        private boolean running;
        private final long t0 = SystemClock.uptimeMillis();
        static final int FW = 480, FH = 270;

        Ambient(Context c) {
            super(c);
            int[] colors = {0x2F6BFF, 0x7A4DFF, 0x0FB5C9, 0xB14DFF};
            blobs = new Bitmap[colors.length];
            for (int i = 0; i < colors.length; i++) blobs[i] = blob(colors[i]);
        }

        private static Bitmap blob(int rgb) {
            int n = 128;
            Bitmap b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
            Paint g = new Paint(Paint.ANTI_ALIAS_FLAG);
            g.setShader(new RadialGradient(n / 2f, n / 2f, n / 2f,
                    new int[]{rgb | 0x66000000, rgb | 0x30000000, rgb | 0x0C000000, 0},
                    new float[]{0f, 0.35f, 0.7f, 1f}, Shader.TileMode.CLAMP));
            new Canvas(b).drawRect(0, 0, n, n, g);
            return b;
        }

        void start() { if (!running) { running = true; postInvalidateOnAnimation(); } }
        void stop() { running = false; }

        @Override
        protected void onDraw(Canvas c) {
            int w = FW, h = FH;
            c.drawColor(0xFF06060A);
            float t = (SystemClock.uptimeMillis() - t0) / 1000f;
            float base = Math.max(w, h) * 1.1f;
            for (int i = 0; i < blobs.length; i++) {
                float[] o = orbit[i];
                double a = (t / o[4]) * Math.PI * 2 + o[5];
                float cx = w * (o[0] + o[2] * (float) Math.cos(a));
                float cy = h * (o[1] + o[3] * (float) Math.sin(a * 1.3));
                float r = base * o[6] * (1f + 0.06f * (float) Math.sin(a * 0.7)) / 2f;   // slow breathing
                dst.set(cx - r, cy - r, cx + r, cy + r);
                c.drawBitmap(blobs[i], null, dst, p);
            }
            if (running) postInvalidateOnAnimation();
        }
    }

    /**
     * A TV with a broadcast mark. Waves leave the dot and fade as they grow, like a signal
     * looking for a sender; while connecting they come quicker and brighter.
     */
    static final class Glyph extends View {
        private final Paint s = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint solid = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private boolean running = true;
        private float speed = 1f, targetSpeed = 1f, phase;
        private long last = SystemClock.uptimeMillis();
        /** The dot sits low on the screen (inner edges at 7 and 69), so whole waves fit above it. */
        private static final float DOT_Y = 58f;

        Glyph(Context c) {
            super(c);
            s.setStyle(Paint.Style.STROKE);
            s.setStrokeCap(Paint.Cap.ROUND);
            s.setStrokeJoin(Paint.Join.ROUND);
            s.setColor(Color.WHITE);
            fill.setColor(0x1FFFFFFF);
            solid.setColor(Color.WHITE);
            glow.setColor(0xFF8FA8FF);
        }

        void start() { if (!running) { running = true; last = SystemClock.uptimeMillis(); postInvalidateOnAnimation(); } }
        void stop() { running = false; }
        void setConnecting(boolean on) { targetSpeed = on ? 2.6f : 1f; }

        @Override
        protected void onDraw(Canvas c) {
            long now = SystemClock.uptimeMillis();
            float dt = Math.min(0.05f, (now - last) / 1000f);
            last = now;
            speed += (targetSpeed - speed) * Math.min(1f, dt * 4f);      // ease between calm and busy
            phase = (phase + dt * speed / 2.4f) % 1f;                    // one wave every 2.4 s at rest

            // The mark is centred in a 200x150 box; u maps the 132-unit design onto it.
            float u = getWidth() / 200f;
            c.save();
            c.translate(34 * u, 27 * u);
            s.setStrokeWidth(4.5f * u);
            s.setAlpha(255);
            r.set(8 * u, 4 * u, 124 * u, 72 * u);
            c.drawRoundRect(r, 10 * u, 10 * u, fill);
            c.drawRoundRect(r, 10 * u, 10 * u, s);
            c.drawLine(46 * u, 88 * u, 86 * u, 88 * u, s);
            c.drawLine(66 * u, 72 * u, 66 * u, 88 * u, s);

            // Expanding waves, clipped to the screen of the TV.
            c.save();
            c.clipRect(r.left + 3 * u, r.top + 3 * u, r.right - 3 * u, r.bottom - 3 * u);
            s.setStrokeWidth(3.6f * u);
            for (int k = 0; k < 3; k++) {
                float f = (phase + k / 3f) % 1f;                         // 0 -> 1 as the wave grows
                float rad = (10 + f * 38) * u;                           // peaks at y 10: inside the screen
                float e = f * f * (3 - 2 * f);
                s.setAlpha((int) (235 * (1 - e) * Math.min(1f, f * 6f)));
                r.set(66 * u - rad, DOT_Y * u - rad, 66 * u + rad, DOT_Y * u + rad);
                c.drawArc(r, 205, 130, false, s);
            }
            c.restore();
            float beat = 0.5f + 0.5f * (float) Math.cos(phase * Math.PI * 2);
            glow.setAlpha((int) (60 + 90 * beat * (speed / 2.6f)));
            c.drawCircle(66 * u, DOT_Y * u, (6f + 3f * beat) * u, glow);
            c.drawCircle(66 * u, DOT_Y * u, 3.6f * u, solid);
            c.restore();
            if (running) postInvalidateOnAnimation();
        }
    }
}
