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
    /** True after the pointer moved (gyro or trackpad), false after an arrow: decides what OK does. */
    private boolean pointerMode = true;
    // Gyro motion sent in the last ~100 ms, to take back the jolt of a finger landing on the glass.
    private final float[] histX = new float[64], histY = new float[64];
    private final long[] histT = new long[64];
    private int histN;
    private long lastGyroNs;

    private TextView title, status;
    private View dot;
    private Pad pad;
    private long resumedAt;
    private volatile long activeAt;
    /** A phone left on the sofa may go to sleep. */
    private final Runnable idleCheck = new Runnable() {
        @Override public void run() {
            boolean idle = SystemClock.uptimeMillis() - activeAt > 180_000;
            if (idle) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            getWindow().getDecorView().postDelayed(this, 10_000);
        }
    };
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
        resumedAt = activeAt = SystemClock.uptimeMillis();
        getWindow().getDecorView().post(idleCheck);
        connect();
        discovery.start(this::found);
        listenToSensors();
        if (wifi == null) {
            wifi = ((android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE))
                    .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "tvcast");
            wifi.setReferenceCounted(false);
        }
        wifi.acquire();     // no dozing between moves: the pointer answers at once
        render();
    }

    private void found(String name, String host) {
        boolean changed = !host.equals(tvHost);
        if (changed && link != null && link.state() == RemoteLink.READY) return; // another TV in the house
        if (changed && tvHost != null && !name.equals(tvName)) {
            // Another TV, and ours has not answered yet: give it time.
            long wait = resumedAt + 8000 - SystemClock.uptimeMillis();
            if (wait > 0) {
                final long r = resumedAt;
                getWindow().getDecorView().postDelayed(() -> { if (r == resumedAt && !isFinishing()) found(name, host); }, wait);
                return;
            }
        }
        tvName = name; tvHost = host;
        prefs.edit().putString("name", name).putString("host", host).apply();
        if (changed || link == null) connect();
        render();
    }

    @Override
    protected void onPause() {
        resumedAt = 0;
        getWindow().getDecorView().removeCallbacks(idleCheck);
        super.onPause();
        discovery.stop();
        sensors.unregisterListener(this);
        if (wifi != null) wifi.release();
        if (link != null) { link.close(); link = null; }
        main.removeCallbacksAndMessages(null);
    }

    private android.net.wifi.WifiManager.WifiLock wifi;

    /** The gyroscope runs only while it steers. 125 readings a second: twice the TV's refresh rate. */
    private void listenToSensors() {
        sensors.unregisterListener(this);
        lastGyroNs = 0;
        if (!gyroOn || gyro == null) return;
        gain = gainFor(prefs.getInt("speed", 50));
        sensors.registerListener(this, gyro, 8000);
        if (gravitySensor != null) sensors.registerListener(this, gravitySensor, SensorManager.SENSOR_DELAY_GAME);
    }

    private void connect() {
        if (link != null) { link.close(); link = null; }
        if (tvHost == null) return;
        link = new RemoteLink(tvHost, s -> main.post(this::render));
    }

    // ---------------------------------------------------------------- gyroscope

    /** Pixels per radian of turn at the default speed: about 40° sweeps a 1920-pixel screen. */
    private static float gainFor(int speed) { return 1500f * (float) Math.pow(2, (speed - 50) / 25f); }
    private float gain = 1500f;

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
        if (SystemClock.uptimeMillis() < gyroPausedUntil || pad.steadying()) return;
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
        float g = gain;
        float mx = -sx2 * g * dt, my = -sy2 * g * dt;
        if (!pad.letGo(mx, my)) return;
        link.move(mx, my);
        int i = histN++ % histX.length;
        histX[i] = mx; histY[i] = my; histT[i] = SystemClock.uptimeMillis();
        pointed(mx, my);
        if (Math.abs(mx) + Math.abs(my) > 1.5f) activeAt = SystemClock.uptimeMillis();     // pointing, not lying about
    }

    private float netX, netY, allX, allY;
    private long netAt;

    /** After the arrows, OK means the arrows' item until the pointer really moves: a hand trembles. */
    private void pointed(float dx, float dy) {
        if (pointerMode) return;
        // Mostly the last few hundred ms count: a hand also sinks slowly. But slow aiming gets there too.
        long t = SystemClock.uptimeMillis();
        float keep = (float) Math.exp((netAt - t) / 400.0);
        netAt = t;
        netX = netX * keep + dx; netY = netY * keep + dy;
        allX += dx; allY += dy;
        if (Math.hypot(netX, netY) >= 45 || Math.hypot(allX, allY) >= 150) pointerMode = true;
    }

    private void arrowsUsed() { pointerMode = false; netX = netY = allX = allY = 0; }

    /** No drift when the hand is still; small turns are slow and precise, quick swings fly. */
    private static float shape(float w) {
        float a = Math.abs(w);
        final float dead = 0.025f;  // rad/s: below this the hand is still and the gyro just hums
        if (a < dead) return 0;
        float v = a - dead;
        float boost = 0.55f + Math.min(v / 1.5f, 1f) * 1.35f;  // 0.55x when slow → 1.9x on a swing
        return Math.copySign(v * boost, w);
    }

    @Override public void onAccuracyChanged(Sensor s, int a) { }

    /** Sends back the gyro motion of the last 90 ms: the hand twitches just before a tap lands. */
    private void undoJolt() {
        if (link == null) return;
        long now = SystemClock.uptimeMillis();
        float ux = 0, uy = 0;
        for (int k = 0; k < histX.length; k++) if (histT[k] != 0 && now - histT[k] <= 90) { ux += histX[k]; uy += histY[k]; histT[k] = 0; }
        // Not more than a jolt: motion pushed into the screen's border had no effect to take back.
        float len = (float) Math.hypot(ux, uy), k = len > 30 ? 30 / len : 1;
        if (len >= 1) link.move(-ux * k, -uy * k);
    }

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
        else if (st == RemoteLink.TAKEN) { sub = "Пульт у другого телефона. Коснитесь, чтобы забрать"; c = 0xFFFF9F0A; }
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
            listenToSensors();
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
            public void onProgressChanged(SeekBar s, int p, boolean u) { if (u) { prefs.edit().putInt("speed", p).apply(); gain = gainFor(p); } }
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
        // Volume repeats from here: a key held on the TV would run on by itself if the Wi-Fi stalled.
        final boolean volume = code == RemoteLink.KEY_VOLUMEUP || code == RemoteLink.KEY_VOLUMEDOWN;
        final Runnable[] again = new Runnable[1];
        again[0] = () -> { if (link != null) link.click(code); g.postDelayed(again[0], 110); };
        g.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { }
            @Override public void onViewDetachedFromWindow(View v) { v.removeCallbacks(again[0]); }
        });
        g.setOnTouchListener((v, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start();
                activeAt = SystemClock.uptimeMillis();
                if (volume) { if (link != null) link.click(code); v.postDelayed(again[0], 420); }
                else if (link != null) link.key(code, true);
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                v.animate().scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(new android.view.animation.OvershootInterpolator(2.4f)).start();
                if (volume) v.removeCallbacks(again[0]);
                else if (link != null) link.key(code, false);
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
     * The big touch surface. In the middle, a ring of arrows with OK, like a TV remote's D-pad:
     * tap an arrow to step, hold it to repeat. OK clicks where the pointer is if the pointer was
     * moved last, and presses the TV's OK if the arrows were used last (as on LG remotes).
     * Anywhere, a slide is a trackpad (even one that starts on an arrow), two fingers scroll, a
     * two-finger tap is a right click, and a tap outside the ring clicks. Press and hold (outside
     * the ring, or OK) holds the TV's button down: then turn the phone or slide to drag, as with
     * the wheel of an LG remote. The gyroscope rests only for the moment a tap takes and while the
     * finger is sliding, and the little jolt just before the finger landed is taken back, so a tap
     * never knocks the pointer away.
     */
    final class Pad extends View {
        static final int HOLD = 380;    // ms: shorter is a tap
        static final int FREE = 0, OK = 1, UP = 2, RIGHT = 3, DOWN = 4, LEFT = 5;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF r = new RectF();
        private boolean live, down, moved, dragging, twoFinger, repeating, lifted;
        private int zone = FREE;
        private float lx, ly, sx, sy, scrollAcc;
        private int heldKey;
        private float ripple = 0, rx, ry;
        private float zonePress = 0;
        private ValueAnimator rippleAnim, pressAnim;
        private final Runnable hold = () -> {
            if (!down || moved || twoFinger || link == null) return;
            if (zone == FREE || zone == OK) {
                dragging = true;
                gripX = gripY = 0; gripped = true;
                heldKey = zone == FREE || pointerMode ? RemoteLink.BTN_LEFT : RemoteLink.KEY_SELECT;
                link.key(heldKey, true);
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                invalidate();
            } else {
                repeating = true;
                this.repeat.run();
            }
        };
        private final Runnable repeat = new Runnable() {
            @Override public void run() {
                if (!down || moved || !repeating || link == null || zone == FREE || zone == OK) return;
                link.click(keyOf(zone));
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                postDelayed(this, 110);
            }
        };

        Pad(Context c) {
            super(c);
            hint.setColor(0x80FFFFFF);
            hint.setTextAlign(Paint.Align.CENTER);
            hint.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
            label.setTextAlign(Paint.Align.CENTER);
            label.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        }

        private long slidAt;
        private boolean gripped;
        private float gripX, gripY;

        /** A tap may be in progress, or the finger is steering: the gyroscope must not. */
        boolean steadying() {
            return down && (moved ? SystemClock.uptimeMillis() - slidAt < 150 : !dragging && !repeating);
        }

        /** Holding still is a long press: the hand's tremble must not turn it into a drag. */
        boolean letGo(float mx, float my) {
            if (!down || !gripped) return true;
            gripX += mx; gripY += my;
            if (Math.hypot(gripX, gripY) < 24) return false;
            gripped = false;
            return true;
        }

        void setLive(boolean l) { if (live != l) { live = l; invalidate(); } }

        private float ringR() { return Math.min(getWidth() * 0.36f, getHeight() * 0.3f); }
        private float okR() { return ringR() * 0.38f; }
        private float cx() { return getWidth() / 2f; }
        private float cy() { return getHeight() * 0.46f; }

        private int zoneAt(float x, float y) {
            float dx = x - cx(), dy = y - cy(), d = (float) Math.hypot(dx, dy);
            if (d > ringR()) return FREE;
            if (d < okR()) return OK;
            if (Math.abs(dx) > Math.abs(dy)) return dx > 0 ? RIGHT : LEFT;
            return dy > 0 ? DOWN : UP;
        }

        private int keyOf(int z) {
            return z == UP ? RemoteLink.KEY_UP : z == DOWN ? RemoteLink.KEY_DOWN : z == LEFT ? RemoteLink.KEY_LEFT
                    : z == RIGHT ? RemoteLink.KEY_RIGHT : RemoteLink.KEY_SELECT;
        }

        private void animatePress(float to) {
            if (pressAnim != null) pressAnim.cancel();
            pressAnim = ValueAnimator.ofFloat(zonePress, to);
            pressAnim.setDuration(to > 0 ? 90 : 260);
            pressAnim.addUpdateListener(a -> { zonePress = (float) a.getAnimatedValue(); invalidate(); });
            pressAnim.start();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            // Generous: a thumb tapping a hand-held phone rolls a few millimetres, most of all in
            // the first moment, and a tap taken for a slide is a click that never happened.
            float slop = dp(e.getEventTime() - e.getDownTime() < 180 ? 24 : 14);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    activeAt = SystemClock.uptimeMillis();
                    down = true; moved = false; dragging = false; twoFinger = false; repeating = false; lifted = false;
                    lx = sx = e.getX(); ly = sy = e.getY(); scrollAcc = 0;
                    zone = zoneAt(sx, sy);
                    undoJolt();
                    if (link != null) link.takeBack();
                    if (zone != FREE) { animatePress(1f); performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); }
                    gripped = false; slidAt = 0;
                    postDelayed(hold, HOLD);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    twoFinger = true;
                    removeCallbacks(hold);
                    removeCallbacks(repeat);
                    if (repeating) { repeating = false; arrowsUsed(); moved = true; }   // a palm: not a two-finger tap
                    if (zone != FREE) { zone = FREE; animatePress(0f); }
                    lifted = false;
                    lx = avgX(e); ly = avgY(e);
                    return true;
                case MotionEvent.ACTION_POINTER_UP:
                    // One finger of two has left: the other one's position is not a movement.
                    lifted = true;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (lifted) return true;
                    float x = twoFinger ? avgX(e) : e.getX(), y = twoFinger ? avgY(e) : e.getY();
                    if (!moved && !repeating && Math.hypot(e.getX() - sx, e.getY() - sy) > slop) {
                        moved = true;
                        removeCallbacks(hold);
                        if (zone != FREE) animatePress(0f);
                    }
                    float ddx = x - lx, ddy = y - ly;
                    lx = x; ly = y;
                    if (dragging && Math.hypot(ddx, ddy) > dp(0.7f)) gripped = false;
                    if (!moved || link == null) return true;
                    if (Math.hypot(ddx, ddy) > dp(0.7f)) slidAt = SystemClock.uptimeMillis();
                    if (twoFinger) {
                        // A wheel notch per ~22dp of two-finger travel, natural direction like a Mac.
                        scrollAcc += ddy / dp(22);
                        int n = (int) scrollAcc;
                        if (n != 0) { link.scroll(n, 0); scrollAcc -= n; }
                    } else {
                        float k = 2.2f * (1 + Math.min((float) Math.hypot(ddx, ddy) / dp(10), 2f));
                        float d = getResources().getDisplayMetrics().density;
                        link.move(ddx * k / d, ddy * k / d);
                        pointed(ddx * k / d, ddy * k / d);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    removeCallbacks(hold);
                    removeCallbacks(repeat);
                    boolean tap = !moved && !dragging && !repeating && e.getActionMasked() == MotionEvent.ACTION_UP;
                    if (dragging && link != null) link.key(heldKey, false);
                    if (tap && link != null) {
                        if (twoFinger) {
                            link.click(RemoteLink.BTN_RIGHT);
                        } else if (zone == FREE) {
                            link.click(RemoteLink.BTN_LEFT);
                            showRipple(e.getX(), e.getY());
                        } else if (zone == OK) {
                            // LG style: click where the pointer is, unless the arrows were used last.
                            link.click(pointerMode ? RemoteLink.BTN_LEFT : RemoteLink.KEY_SELECT);
                        } else {
                            link.click(keyOf(zone));
                            arrowsUsed();
                        }
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    }
                    if (repeating) arrowsUsed();
                    if (zone != FREE) animatePress(0f);
                    down = false; dragging = false; repeating = false;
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
            p.setColor(down && zone == FREE ? 0xFF1B1B24 : CARD);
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

            // D-pad ring
            float ccx = cx(), ccy = cy(), R = ringR(), ok = okR();
            p.setColor(0x12FFFFFF);
            c.drawCircle(ccx, ccy, R, p);
            if (zone != FREE && zonePress > 0) {
                p.setColor(Color.argb((int) (70 * zonePress), 0x6D, 0x4A, 0xFF));
                if (zone == OK) c.drawCircle(ccx, ccy, ok, p);
                else {
                    float start = zone == RIGHT ? -45 : zone == DOWN ? 45 : zone == LEFT ? 135 : 225;
                    r.set(ccx - R, ccy - R, ccx + R, ccy + R);
                    c.drawArc(r, start, 90, true, p);
                }
            }
            p.setColor(zone == OK && zonePress > 0 ? 0xFF2A2440 : 0xFF23232D);
            c.drawCircle(ccx, ccy, ok * (1 - 0.06f * (zone == OK ? zonePress : 0)), p);
            label.setTextSize(ok * 0.42f);
            label.setColor(Color.WHITE);
            c.drawText("OK", ccx, ccy + ok * 0.15f, label);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(dp(2.6f));
            float a = (R + ok) / 2, s = R * 0.09f;
            for (int z = UP; z <= LEFT; z++) {
                float ang = (float) Math.toRadians((z - UP) * 90 - 90);
                float ax = ccx + a * (float) Math.cos(ang), ay = ccy + a * (float) Math.sin(ang);
                float ux = (float) Math.cos(ang), uy = (float) Math.sin(ang);   // points outward
                float vx = -uy, vy = ux;                                         // across
                p.setColor(zone == z && zonePress > 0 ? Color.WHITE : 0xB3FFFFFF);
                path.reset();
                path.moveTo(ax - ux * s * 0.5f + vx * s, ay - uy * s * 0.5f + vy * s);
                path.lineTo(ax + ux * s * 0.5f, ay + uy * s * 0.5f);
                path.lineTo(ax - ux * s * 0.5f - vx * s, ay - uy * s * 0.5f - vy * s);
                c.drawPath(path, p);
            }
            p.setStyle(Paint.Style.FILL);

            hint.setTextSize(dp(13));
            hint.setColor(live ? 0x80FFFFFF : 0x40FFFFFF);
            String l1 = gyroOn ? "Наводите телефоном или водите пальцем" : "Водите пальцем, как по тачпаду";
            String l2 = "Нажатие — клик · двумя пальцами — прокрутка";
            float by = Math.max(ccy + R + dp(34), h - dp(46));
            c.drawText(l1, w / 2, by, hint);
            c.drawText(l2, w / 2, by + dp(20), hint);
        }
    }
}
