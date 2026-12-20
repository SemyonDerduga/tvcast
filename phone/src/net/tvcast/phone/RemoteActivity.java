package net.tvcast.phone;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * The phone as the TV's mouse. Point the phone at the TV and turn it: the TV's own pointer
 * follows (gyroscope, like an air remote). Tap anywhere on the pad to click. Slide one finger
 * to move like a trackpad, two fingers to scroll. The phone's volume keys change the TV's volume.
 */
public final class RemoteActivity extends Activity implements SensorEventListener {
    private static final int BG = MainActivity.BG, CARD = MainActivity.CARD, ACCENT = MainActivity.ACCENT, MUTED = MainActivity.MUTED;

    private SharedPreferences prefs;
    private Discovery discovery;
    private final Handler main = new Handler(Looper.getMainLooper());
    private String tvName, tvHost;
    private RemoteLink link;

    private SensorManager sensors;
    private Sensor gyro, gravitySensor;
    private final float[] gravity = { 0, 0, 9.81f };
    private boolean gyroOn;
    private long gyroPausedUntil;
    private long lastGyroNs;

    private TextView title, status;
    private View dot;
    private Pad pad;
    private TextView modeChip;

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("tv", MODE_PRIVATE);
        tvName = prefs.getString("name", null);
        tvHost = getIntent().hasExtra("host") ? getIntent().getStringExtra("host") : prefs.getString("host", null);
        discovery = new Discovery(this);
        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
        gyro = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        gravitySensor = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY);
        if (gravitySensor == null) gravitySensor = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        gyroOn = gyro != null && prefs.getBoolean("gyro", true);
        setContentView(build());
    }

    @Override
    protected void onResume() {
        super.onResume();
        connect();
        discovery.start((name, host) -> {
            boolean changed = !host.equals(tvHost);
            tvName = name; tvHost = host;
            prefs.edit().putString("name", name).putString("host", host).apply();
            if (changed || link == null) connect();
            render();
        });
        if (gyro != null) {
            sensors.registerListener(this, gyro, SensorManager.SENSOR_DELAY_FASTEST);
            if (gravitySensor != null) sensors.registerListener(this, gravitySensor, SensorManager.SENSOR_DELAY_GAME);
        }
        lastGyroNs = 0;
        render();
    }

    @Override
    protected void onPause() {
        super.onPause();
        discovery.stop();
        sensors.unregisterListener(this);
        if (link != null) { link.close(); link = null; }
        main.removeCallbacksAndMessages(null);
    }

    private void connect() {
        if (link != null) { link.close(); link = null; }
        if (tvHost == null) return;
        link = new RemoteLink(tvHost, s -> main.post(this::render));
    }

    // ---------------------------------------------------------------- gyroscope

    /** Pixels per radian of turn at the default speed: about 40° sweeps a 1920-pixel screen. */
    private float gain() { return 1500f * (float) Math.pow(2, (prefs.getInt("speed", 50) - 50) / 25f); }

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (e.sensor.getType() != Sensor.TYPE_GYROSCOPE) {
            // Low-pass so hand shake does not swing the "which way is up" estimate.
            float k = e.sensor.getType() == Sensor.TYPE_GRAVITY ? 1f : 0.1f;
            for (int i = 0; i < 3; i++) gravity[i] += (e.values[i] - gravity[i]) * k;
            return;
        }
        long prev = lastGyroNs;
        lastGyroNs = e.timestamp;
        if (prev == 0 || !gyroOn || link == null || link.state() != RemoteLink.READY) return;
        if (SystemClock.uptimeMillis() < gyroPausedUntil || pad.touching()) return;
        float dt = Math.min((e.timestamp - prev) / 1e9f, 0.05f);
        float wx = e.values[0], wy = e.values[1], wz = e.values[2];
        float gn = (float) Math.sqrt(gravity[0] * gravity[0] + gravity[1] * gravity[1] + gravity[2] * gravity[2]);
        if (gn < 1) return;
        float gx = gravity[0] / gn, gy = gravity[1] / gn, gz = gravity[2] / gn;
        // Left/right: turning around the vertical, however the phone is held.
        float yaw = wx * gx + wy * gy + wz * gz;
        // Up/down: tilting around the phone's side axis, kept level with the floor.
        float sx = 1 - gx * gx, sy = -gx * gy, sz = -gx * gz;
        float sn = (float) Math.sqrt(sx * sx + sy * sy + sz * sz);
        float pitch = sn < 0.2f ? wx : (wx * sx + wy * sy + wz * sz) / sn;
        float sx2 = shape(yaw), sy2 = shape(pitch);
        if (sx2 == 0 && sy2 == 0) return;
        float g = gain();
        link.move(-sx2 * g * dt, -sy2 * g * dt);
    }

    /** No drift when the hand is still; small turns are slow and precise, quick swings fly. */
    private static float shape(float w) {
        float a = Math.abs(w);
        final float dead = 0.025f;  // rad/s: below this the hand is still and the gyro just hums
        if (a < dead) return 0;
        float v = a - dead;
        float boost = 0.55f + Math.min(v / 1.2f, 1f) * 0.9f;   // 0.55x when slow → 1.45x on a swing
        return Math.copySign(v * boost, w);
    }

    @Override public void onAccuracyChanged(Sensor s, int a) { }

    // ---------------------------------------------------------------- keys

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (link != null && link.state() == RemoteLink.READY) {
            if (code == KeyEvent.KEYCODE_VOLUME_UP) { link.click(RemoteLink.KEY_VOLUMEUP); return true; }
            if (code == KeyEvent.KEYCODE_VOLUME_DOWN) { link.click(RemoteLink.KEY_VOLUMEDOWN); return true; }
        }
        return super.onKeyDown(code, e);
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) return link != null && link.state() == RemoteLink.READY || super.onKeyUp(code, e);
        return super.onKeyUp(code, e);
    }

    // ---------------------------------------------------------------- UI

    private void render() {
        int st = link == null ? -1 : link.state();
        title.setText(tvName != null ? tvName : "Телевизор");
        String sub; int c;
        if (tvHost == null) { sub = "Ищу телевизор в этой Wi‑Fi сети…"; c = 0x66FFFFFF; }
        else if (st == RemoteLink.READY) { sub = "Пульт подключён"; c = 0xFF34C759; }
        else if (st == RemoteLink.UNSUPPORTED) { sub = "Этот телевизор не даёт показать курсор"; c = 0xFFFF453A; }
        else if (st == RemoteLink.OFFLINE) { sub = "Нет связи. Телевизор включён?"; c = 0xFFFF9F0A; }
        else { sub = "Подключаюсь…"; c = 0xFFFF9F0A; }
        MainActivity.swapText(status, sub);
        ((GradientDrawable) dot.getBackground()).setColor(c);
        pad.setLive(st == RemoteLink.READY);
        modeChip.setText(gyro == null ? "Без гироскопа: водите пальцем" : gyroOn ? "Наведение телефоном: вкл" : "Наведение телефоном: выкл");
        modeChip.setTextColor(gyroOn ? Color.WHITE : MUTED);
        ((GradientDrawable) modeChip.getBackground()).setColor(gyroOn ? 0x406D4AFF : 0x14FFFFFF);
    }

    private TextView text(float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(android.graphics.Typeface.create(bold ? "sans-serif-medium" : "sans-serif", android.graphics.Typeface.NORMAL));
        return t;
    }

    private static GradientDrawable round(int color, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    private View build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        int pad16 = (int) dp(18);
        root.setPadding(pad16, (int) dp(20), pad16, (int) dp(18));
        root.setFitsSystemWindows(true);

        // Header: back arrow, TV name, live dot.
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = text(26, Color.WHITE, false);
        back.setText("‹");
        back.setPadding(0, 0, (int) dp(14), (int) dp(4));
        back.setOnClickListener(v -> finish());
        head.addView(back);
        LinearLayout ht = new LinearLayout(this);
        ht.setOrientation(LinearLayout.VERTICAL);
        title = text(20, Color.WHITE, true);
        ht.addView(title);
        LinearLayout sr = new LinearLayout(this);
        sr.setGravity(Gravity.CENTER_VERTICAL);
        dot = new View(this);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        dot.setBackground(d);
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams((int) dp(8), (int) dp(8));
        dl.rightMargin = (int) dp(7);
        sr.addView(dot, dl);
        status = text(14, MUTED, false);
        sr.addView(status);
        ht.addView(sr);
        head.addView(ht, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(head);

        modeChip = text(14, Color.WHITE, true);
        modeChip.setGravity(Gravity.CENTER);
        modeChip.setPadding((int) dp(16), (int) dp(9), (int) dp(16), (int) dp(9));
        modeChip.setBackground(round(0x14FFFFFF, dp(20)));
        modeChip.setOnClickListener(v -> {
            if (gyro == null) return;
            gyroOn = !gyroOn;
            prefs.edit().putBoolean("gyro", gyroOn).apply();
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            render();
        });
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(-2, -2);
        ml.gravity = Gravity.CENTER_HORIZONTAL;
        ml.topMargin = (int) dp(18);
        root.addView(modeChip, ml);

        pad = new Pad(this);
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(-1, 0, 1);
        pl.topMargin = (int) dp(14);
        root.addView(pad, pl);

        // Speed
        LinearLayout sp = new LinearLayout(this);
        sp.setGravity(Gravity.CENTER_VERTICAL);
        sp.setPadding((int) dp(4), (int) dp(10), 0, 0);
        TextView sl = text(14, MUTED, false);
        sl.setText("Скорость");
        sp.addView(sl);
        SeekBar speed = new SeekBar(this);
        speed.setMax(100);
        speed.setProgress(prefs.getInt("speed", 50));
        speed.getProgressDrawable().setTint(ACCENT);
        speed.getThumb().setTint(Color.WHITE);
        speed.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean u) { if (u) prefs.edit().putInt("speed", p).apply(); }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) { }
        });
        sp.addView(speed, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(sp);

        // Buttons
        LinearLayout row = new LinearLayout(this);
        row.setPadding(0, (int) dp(10), 0, 0);
        row.addView(key(Glyph.BACK, RemoteLink.KEY_BACK), keyLp(true));
        row.addView(key(Glyph.HOME, RemoteLink.KEY_HOMEPAGE), keyLp(false));
        row.addView(key(Glyph.PLAY, RemoteLink.KEY_PLAYPAUSE), keyLp(false));
        row.addView(key(Glyph.VOL_DOWN, RemoteLink.KEY_VOLUMEDOWN), keyLp(false));
        row.addView(key(Glyph.VOL_UP, RemoteLink.KEY_VOLUMEUP), keyLp(false));
        root.addView(row);

        MainActivity.entrance(root);
        return root;
    }

    private LinearLayout.LayoutParams keyLp(boolean first) {
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, (int) dp(58), 1);
        if (!first) l.leftMargin = (int) dp(8);
        return l;
    }

    private View key(int glyph, int code) {
        Glyph g = new Glyph(this, glyph);
        g.setBackground(round(CARD, dp(18)));
        g.setOnTouchListener((v, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start();
                if (link != null) link.key(code, true);
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                v.animate().scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(new android.view.animation.OvershootInterpolator(2.4f)).start();
                if (link != null) link.key(code, false);
            }
            return true;
        });
        return g;
    }

    /** Simple line glyphs for the button row, drawn so they match the rest of the app. */
    static final class Glyph extends View {
        static final int BACK = 0, HOME = 1, PLAY = 2, VOL_DOWN = 3, VOL_UP = 4;
        private final int kind;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        Glyph(Context c, int kind) {
            super(c);
            this.kind = kind;
            p.setColor(Color.WHITE);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
        }
        @Override protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, s = Math.min(getWidth(), getHeight()) * 0.2f;
            p.setStrokeWidth(s * 0.22f);
            path.reset();
            switch (kind) {
                case BACK:
                    path.moveTo(cx + s * 0.3f, cy - s * 0.8f); path.lineTo(cx - s * 0.5f, cy); path.lineTo(cx + s * 0.3f, cy + s * 0.8f);
                    break;
                case HOME:
                    path.moveTo(cx - s * 0.85f, cy - s * 0.05f); path.lineTo(cx, cy - s * 0.85f); path.lineTo(cx + s * 0.85f, cy - s * 0.05f);
                    path.moveTo(cx - s * 0.6f, cy - s * 0.25f); path.lineTo(cx - s * 0.6f, cy + s * 0.8f); path.lineTo(cx + s * 0.6f, cy + s * 0.8f); path.lineTo(cx + s * 0.6f, cy - s * 0.25f);
                    break;
                case PLAY:
                    path.moveTo(cx - s * 0.75f, cy - s * 0.7f); path.lineTo(cx - s * 0.05f, cy); path.lineTo(cx - s * 0.75f, cy + s * 0.7f); path.close();
                    path.moveTo(cx + s * 0.35f, cy - s * 0.65f); path.lineTo(cx + s * 0.35f, cy + s * 0.65f);
                    path.moveTo(cx + s * 0.8f, cy - s * 0.65f); path.lineTo(cx + s * 0.8f, cy + s * 0.65f);
                    break;
                default:
                    path.moveTo(cx - s * 0.9f, cy - s * 0.3f); path.lineTo(cx - s * 0.55f, cy - s * 0.3f); path.lineTo(cx - s * 0.05f, cy - s * 0.75f);
                    path.lineTo(cx - s * 0.05f, cy + s * 0.75f); path.lineTo(cx - s * 0.55f, cy + s * 0.3f); path.lineTo(cx - s * 0.9f, cy + s * 0.3f); path.close();
                    path.moveTo(cx + s * 0.35f, cy); path.lineTo(cx + s * 0.95f, cy);
                    if (kind == VOL_UP) { path.moveTo(cx + s * 0.65f, cy - s * 0.3f); path.lineTo(cx + s * 0.65f, cy + s * 0.3f); }
            }
            c.drawPath(path, p);
        }
    }

    /**
     * The big touch surface. Tap = click. One finger slides = trackpad. Two fingers = scroll.
     * Press and hold, then slide = drag (left button held). While a finger is down the
     * gyroscope rests, so the jolt of tapping never knocks the pointer off its target.
     */
    final class Pad extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private boolean live, down, moved, dragging, twoFinger;
        private float lx, ly, sx, sy, scrollAcc;
        private long downAt;
        private float ripple = 0, rx, ry;
        private ValueAnimator rippleAnim;
        private final Runnable hold = () -> {
            if (down && !moved && !twoFinger && link != null) {
                dragging = true;
                link.key(RemoteLink.BTN_LEFT, true);
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                invalidate();
            }
        };

        Pad(Context c) {
            super(c);
            hint.setColor(0x80FFFFFF);
            hint.setTextAlign(Paint.Align.CENTER);
            hint.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
        }

        boolean touching() { return down; }

        void setLive(boolean l) { if (live != l) { live = l; invalidate(); } }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float slop = dp(8);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    down = true; moved = false; dragging = false; twoFinger = false;
                    lx = sx = e.getX(); ly = sy = e.getY(); downAt = SystemClock.uptimeMillis(); scrollAcc = 0;
                    postDelayed(hold, 420);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    twoFinger = true;
                    removeCallbacks(hold);
                    lx = avgX(e); ly = avgY(e);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float x = twoFinger ? avgX(e) : e.getX(), y = twoFinger ? avgY(e) : e.getY();
                    if (!moved && Math.hypot(e.getX() - sx, e.getY() - sy) > slop) { moved = true; removeCallbacks(hold); }
                    float ddx = x - lx, ddy = y - ly;
                    lx = x; ly = y;
                    if (!moved || link == null) return true;
                    if (twoFinger) {
                        // A wheel notch per ~22dp of two-finger travel, natural direction like a Mac.
                        scrollAcc += ddy / dp(22);
                        int n = (int) scrollAcc;
                        if (n != 0) { link.scroll(n, 0); scrollAcc -= n; }
                    } else {
                        float k = 2.2f * (1 + Math.min((float) Math.hypot(ddx, ddy) / dp(10), 2f));
                        link.move(ddx * k / getResources().getDisplayMetrics().density, ddy * k / getResources().getDisplayMetrics().density);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    removeCallbacks(hold);
                    boolean tap = !moved && !dragging && e.getActionMasked() == MotionEvent.ACTION_UP
                            && SystemClock.uptimeMillis() - downAt < 420;
                    if (dragging && link != null) link.key(RemoteLink.BTN_LEFT, false);
                    if (tap && link != null) {
                        link.click(twoFinger ? RemoteLink.BTN_RIGHT : RemoteLink.BTN_LEFT);
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                        showRipple(e.getX(), e.getY());
                    }
                    down = false; dragging = false;
                    gyroPausedUntil = SystemClock.uptimeMillis() + 160;
                    invalidate();
                    return true;
                }
            }
            return true;
        }

        private float avgX(MotionEvent e) { float s = 0; for (int i = 0; i < e.getPointerCount(); i++) s += e.getX(i); return s / e.getPointerCount(); }
        private float avgY(MotionEvent e) { float s = 0; for (int i = 0; i < e.getPointerCount(); i++) s += e.getY(i); return s / e.getPointerCount(); }

        private void showRipple(float x, float y) {
            rx = x; ry = y;
            if (rippleAnim != null) rippleAnim.cancel();
            rippleAnim = ValueAnimator.ofFloat(0f, 1f);
            rippleAnim.setDuration(520);
            rippleAnim.setInterpolator(MainActivity.OUT);
            rippleAnim.addUpdateListener(a -> { ripple = (float) a.getAnimatedValue(); invalidate(); });
            rippleAnim.start();
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            r.set(0, 0, w, h);
            p.setStyle(Paint.Style.FILL);
            p.setColor(down ? 0xFF1B1B24 : CARD);
            c.drawRoundRect(r, dp(28), dp(28), p);
            if (dragging) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(dp(2));
                p.setColor(ACCENT);
                c.drawRoundRect(r, dp(28), dp(28), p);
                p.setStyle(Paint.Style.FILL);
            }
            if (ripple > 0 && ripple < 1) {
                p.setColor(Color.argb((int) (90 * (1 - ripple)), 0x6D, 0x4A, 0xFF));
                c.drawCircle(rx, ry, dp(26) + dp(70) * ripple, p);
            }
            hint.setTextSize(dp(15));
            hint.setColor(live ? 0x80FFFFFF : 0x40FFFFFF);
            String[] lines = gyroOn
                    ? new String[] { "Наведите телефон на телевизор", "и поворачивайте — курсор следует", "", "Нажатие — клик · удержание — перетащить", "двумя пальцами — прокрутка" }
                    : new String[] { "Водите пальцем, как по тачпаду", "", "Нажатие — клик · удержание — перетащить", "двумя пальцами — прокрутка" };
            float lh = dp(22), y0 = h / 2 - (lines.length - 1) * lh / 2 + dp(5);
            for (int i = 0; i < lines.length; i++) c.drawText(lines[i], w / 2, y0 + i * lh, hint);
        }
    }
}
