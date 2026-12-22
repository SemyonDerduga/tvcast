package net.tvcast.phone;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;

/** One screen, one button: find the TV on this Wi-Fi and show the phone on it. */
public final class MainActivity extends Activity {
    static final int BG = 0xFF07070B, CARD = 0xFF15151C, ACCENT = 0xFF6D4AFF, MUTED = 0x99FFFFFF;

    private SharedPreferences prefs;
    private Discovery discovery;
    private final Handler main = new Handler(Looper.getMainLooper());
    private String tvName, tvHost;
    private boolean tvSeenNow, searchTimedOut, startWhenReady;

    private TextView tvTitle, tvStatus, hint;
    private View dot;
    private CastButton button;
    private Switch audio;

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        prefs = getSharedPreferences("tv", MODE_PRIVATE);
        tvName = prefs.getString("name", null);
        tvHost = prefs.getString("host", null);
        discovery = new Discovery(this);
        setContentView(build());
        handle(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        handle(i);
    }

    private void handle(Intent i) {
        String host = i.getStringExtra("host"); // for testing: adb shell am start ... --es host 1.2.3.4
        if (host != null) { tvHost = host; tvName = i.hasExtra("name") ? i.getStringExtra("name") : "Телевизор"; tvSeenNow = true; }
        if (i.getBooleanExtra("start", false)) startWhenReady = true;
        render();
        maybeAutoStart();
    }

    @Override
    protected void onResume() {
        super.onResume();
        CastService.listener = this::render;
        searchTimedOut = false;
        discovery.start((name, host) -> {
            tvName = name; tvHost = host; tvSeenNow = true;
            prefs.edit().putString("name", name).putString("host", host).apply();
            render();
            maybeAutoStart();
        });
        main.postDelayed(() -> { searchTimedOut = true; render(); }, 6000);
        render();
    }

    @Override
    protected void onPause() {
        super.onPause();
        CastService.listener = null;
        discovery.stop();
        main.removeCallbacksAndMessages(null);
    }

    // ---------------------------------------------------------------- actions

    private void onButton() {
        button.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
        if (CastService.state != CastService.IDLE) { CastService.stop(this); return; }
        if (tvHost == null) { discovery.stop(); onResume(); return; }
        begin();
    }

    private void maybeAutoStart() {
        if (startWhenReady && tvHost != null && CastService.state == CastService.IDLE) {
            startWhenReady = false;
            begin();
        }
    }

    private void begin() {
        CastService.message = "";
        ArrayList<String> ask = new ArrayList<>();
        if (audio.isChecked() && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            ask.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("askedNotif", false)
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ask.add(Manifest.permission.POST_NOTIFICATIONS);
            prefs.edit().putBoolean("askedNotif", true).apply();
        }
        if (!ask.isEmpty()) requestPermissions(ask.toArray(new String[0]), 2);
        else askScreen();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code == 2) askScreen();
    }

    private void askScreen() {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        // Android 14+: ask for the whole screen right away (no "one app" choice to get wrong).
        Intent i = Build.VERSION.SDK_INT >= 34
                ? mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
                : mpm.createScreenCaptureIntent();
        startActivityForResult(i, 1);
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code != 1) return;
        if (result != RESULT_OK || data == null) { CastService.message = "Нужно разрешить показ экрана"; render(); return; }
        Intent s = new Intent(this, CastService.class)
                .putExtra("code", result).putExtra("data", data)
                .putExtra("host", tvHost).putExtra("name", tvName)
                .putExtra("audio", audio.isChecked() && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED);
        startForegroundService(s);
    }

    // ---------------------------------------------------------------- UI

    private void render() {
        int st = CastService.state;
        boolean found = tvHost != null;
        tvTitle.setText(found ? tvName : "Телевизор");
        int dotColor;
        String sub;
        if (st == CastService.STREAMING) { sub = "Показывает этот телефон"; dotColor = 0xFF34C759; }
        else if (st == CastService.CONNECTING) { sub = "Подключаюсь…"; dotColor = 0xFFFF9F0A; }
        else if (found && tvSeenNow) { sub = "Готов"; dotColor = 0xFF34C759; }
        else if (found) { sub = searchTimedOut ? "Не вижу в сети — нажмите, попробую" : "Проверяю…"; dotColor = searchTimedOut ? 0xFFFF9F0A : 0x66FFFFFF; }
        else { sub = searchTimedOut ? "Не найден. Он включён и в этой Wi‑Fi сети?" : "Ищу в этой Wi‑Fi сети…"; dotColor = searchTimedOut ? 0xFFFF9F0A : 0x66FFFFFF; }
        swapText(tvStatus, sub);
        ((GradientDrawable) dot.getBackground()).setColor(dotColor);

        button.setMode(st == CastService.STREAMING ? CastButton.ON : st == CastService.CONNECTING ? CastButton.BUSY
                : found ? CastButton.READY : CastButton.SEARCHING);

        String msg = CastService.message;
        if (msg != null && !msg.isEmpty()) { swapText(hint, msg); hint.setTextColor(0xFFFF9F0A); }
        else if (st == CastService.STREAMING) {
            String t = CastService.fps + " кадр/с";
            if (CastService.latencyMs > 0) t = Math.round(CastService.latencyMs) + " мс задержка  ·  " + t;
            swapText(hint, t); hint.setTextColor(MUTED);
        } else if (found) { swapText(hint, "Нажмите, чтобы показать экран на телевизоре"); hint.setTextColor(MUTED); }
        else { swapText(hint, " "); hint.setTextColor(MUTED); }
        audio.setEnabled(st == CastService.IDLE);
    }

    private TextView text(float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create(bold ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return t;
    }

    private GradientDrawable round(int color, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    private View build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        int pad = (int) dp(22);
        root.setPadding(pad, (int) dp(28), pad, (int) dp(22));
        root.setFitsSystemWindows(true);

        TextView title = text(32, Color.WHITE, true);
        title.setText("На телевизор");
        title.setLetterSpacing(-0.01f);
        root.addView(title);

        // TV card
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(round(CARD, dp(22)));
        card.setPadding((int) dp(16), (int) dp(14), (int) dp(16), (int) dp(14));
        TvIcon icon = new TvIcon(this);
        card.addView(icon, new LinearLayout.LayoutParams((int) dp(48), (int) dp(48)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        tvTitle = text(18, Color.WHITE, true);
        texts.addView(tvTitle);
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        dot = new View(this);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        dot.setBackground(d);
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams((int) dp(8), (int) dp(8));
        dl.rightMargin = (int) dp(7);
        statusRow.addView(dot, dl);
        tvStatus = text(14, MUTED, false);
        statusRow.addView(tvStatus);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-2, -2);
        sl.topMargin = (int) dp(2);
        texts.addView(statusRow, sl);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0, -2, 1);
        tl.leftMargin = (int) dp(14);
        card.addView(texts, tl);
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(-1, -2);
        cl.topMargin = (int) dp(22);
        root.addView(card, cl);

        root.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1));

        button = new CastButton(this);
        button.setOnClickListener(v -> onButton());
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams((int) dp(236), (int) dp(236));
        bl.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(button, bl);

        hint = text(15, MUTED, false);
        hint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(-1, -2);
        hl.topMargin = (int) dp(22);
        root.addView(hint, hl);

        root.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1));

        // Remote row: the phone as the TV's mouse (works with or without casting).
        LinearLayout rem = new LinearLayout(this);
        rem.setGravity(Gravity.CENTER_VERTICAL);
        rem.setBackground(round(CARD, dp(22)));
        rem.setPadding((int) dp(18), (int) dp(14), (int) dp(18), (int) dp(14));
        LinearLayout remt = new LinearLayout(this);
        remt.setOrientation(LinearLayout.VERTICAL);
        TextView r1 = text(16, Color.WHITE, true);
        r1.setText("Использовать как пульт");
        TextView r2 = text(13, MUTED, false);
        r2.setText("Телефон — мышка для телевизора");
        remt.addView(r1);
        remt.addView(r2);
        rem.addView(remt, new LinearLayout.LayoutParams(0, -2, 1));
        TextView chev = text(22, MUTED, false);
        chev.setText("›");
        rem.addView(chev);
        rem.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            Intent i = new Intent(this, RemoteActivity.class);
            if (tvHost != null) i.putExtra("host", tvHost);
            startActivity(i);
        });
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, -2);
        rl.bottomMargin = (int) dp(10);
        root.addView(rem, rl);

        // Sound row
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(round(CARD, dp(22)));
        row.setPadding((int) dp(18), (int) dp(14), (int) dp(14), (int) dp(14));
        LinearLayout rt = new LinearLayout(this);
        rt.setOrientation(LinearLayout.VERTICAL);
        TextView a1 = text(16, Color.WHITE, true);
        a1.setText("Звук на телевизоре");
        TextView a2 = text(13, MUTED, false);
        a2.setText("Видео, музыка и игры звучат из телевизора");
        rt.addView(a1);
        rt.addView(a2);
        row.addView(rt, new LinearLayout.LayoutParams(0, -2, 1));
        audio = new Switch(this);
        audio.setChecked(prefs.getBoolean("audio", true));
        audio.setOnCheckedChangeListener((v, on) -> prefs.edit().putBoolean("audio", on).apply());
        row.addView(audio);
        row.setOnClickListener(v -> { if (audio.isEnabled()) audio.toggle(); });
        root.addView(row, new LinearLayout.LayoutParams(-1, -2));

        TextView tip = text(13, 0x66FFFFFF, false);
        tip.setText("Быстрее всего — кнопка «На телевизор» в шторке: смахните вниз, нажмите ✎ и перетащите её.");
        tip.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(-1, -2);
        pl.topMargin = (int) dp(14);
        root.addView(tip, pl);
        entrance(root);
        return root;
    }

    /** Small rounded violet tile with a TV glyph. */
    static final class TvIcon extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        TvIcon(Context c) { super(c); }
        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            p.setStyle(Paint.Style.FILL);
            p.setColor(ACCENT);
            c.drawRoundRect(new RectF(0, 0, w, h), w * 0.28f, w * 0.28f, p);
            CastButton.drawTv(c, p, w / 2, h / 2, w * 0.5f, Color.WHITE);
        }
    }

    // Apple-like curves: a fast start that settles softly.
    static final android.view.animation.Interpolator OUT = new android.view.animation.PathInterpolator(0.16f, 1f, 0.3f, 1f);

    /** Sets text with a short dissolve when its meaning changes (not for ticking numbers). */
    static void swapText(TextView t, String s) {
        // What it is turning into, if a dissolve is under way: that is what the new text replaces.
        if (s.equals(t.getTag())) return;
        CharSequence old = t.getText();
        if (t.getTag() == null && s.contentEquals(old)) return;
        t.setTag(s);
        boolean ticking = old.toString().replaceAll("[0-9]", "").equals(s.replaceAll("[0-9]", ""));
        t.animate().setListener(null).cancel();
        if (ticking || old.length() == 0 || s.contentEquals(old)) { t.setText(s); t.setAlpha(1f); t.setTranslationY(0); return; }
        t.animate().alpha(0f).translationY(-t.getResources().getDisplayMetrics().density * 4).setDuration(110)
                .setInterpolator(new DecelerateInterpolator()).withEndAction(() -> {
                    t.setText(s);
                    t.setTranslationY(t.getResources().getDisplayMetrics().density * 6);
                    t.animate().alpha(1f).translationY(0).setDuration(320).setInterpolator(OUT).start();
                }).start();
    }

    /** Everything rises into place one after another the first time the screen shows. */
    static void entrance(LinearLayout root) {
        float d = root.getResources().getDisplayMetrics().density;
        for (int i = 0; i < root.getChildCount(); i++) {
            View v = root.getChildAt(i);
            v.setAlpha(0f);
            v.setTranslationY(18 * d);
            v.animate().alpha(1f).translationY(0).setStartDelay(60 + i * 45L).setDuration(620).setInterpolator(OUT).start();
        }
    }

    /** The big round button, Control Center style. States morph into each other, never jump. */
    static final class CastButton extends View {
        static final int SEARCHING = 0, READY = 1, BUSY = 2, ON = 3;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF o = new RectF();
        private int mode = SEARCHING, from = SEARCHING;
        private float morph = 1f;         // 0 = looks like `from`, 1 = looks like `mode`
        private float press = 1f;
        private long burstAt = -1;        // when ON began: one ring of light rolls out
        private ValueAnimator morphAnim, pressAnim;
        private final long born = System.currentTimeMillis();
        private long since = born;        // when this look began (or came back on screen)

        CastButton(Context c) {
            super(c);
            label.setTextAlign(Paint.Align.CENTER);
            label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            setClickable(true);
        }

        void setMode(int m) {
            if (m == mode) return;
            from = mode;
            mode = m;
            since = System.currentTimeMillis();
            if (m == ON) burstAt = System.currentTimeMillis();
            setEnabled(m != BUSY);
            if (morphAnim != null) morphAnim.cancel();
            morphAnim = ValueAnimator.ofFloat(0f, 1f);
            morphAnim.setDuration(480);
            morphAnim.setInterpolator(OUT);
            morphAnim.addUpdateListener(v -> { morph = (float) v.getAnimatedValue(); invalidate(); });
            morphAnim.start();
            if (m == ON || m == READY) performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM);
        }

        @Override protected void onWindowVisibilityChanged(int v) {
            super.onWindowVisibilityChanged(v);
            if (v == VISIBLE) { since = System.currentTimeMillis(); invalidate(); }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (e.getAction() == MotionEvent.ACTION_DOWN) { animatePress(0.92f, false); performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); }
            else if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) animatePress(1f, true);
            return super.onTouchEvent(e);
        }

        /** Presses sink quickly; releases spring back with a little overshoot. */
        private void animatePress(float to, boolean release) {
            if (pressAnim != null) pressAnim.cancel();
            pressAnim = ValueAnimator.ofFloat(press, to);
            pressAnim.setDuration(release ? 520 : 140);
            pressAnim.setInterpolator(release ? new android.view.animation.OvershootInterpolator(2.6f) : new DecelerateInterpolator());
            pressAnim.addUpdateListener(v -> { press = (float) v.getAnimatedValue(); invalidate(); });
            pressAnim.start();
        }

        static void drawTv(Canvas c, Paint p, float cx, float cy, float size, int color) {
            p.setColor(color);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(size * 0.09f);
            p.setStrokeCap(Paint.Cap.ROUND);
            float w = size, h = size * 0.64f, top = cy - size * 0.42f;
            c.drawRoundRect(new RectF(cx - w / 2, top, cx + w / 2, top + h), size * 0.1f, size * 0.1f, p);
            c.drawLine(cx - size * 0.22f, top + h + size * 0.2f, cx + size * 0.22f, top + h + size * 0.2f, p);
            p.setStyle(Paint.Style.FILL);
        }

        private static int fillOf(int m) { return m == READY ? ACCENT : m == ON ? 0xFF1E1A33 : 0xFF1C1C24; }
        private static int glyphOf(int m) { return m == READY ? Color.WHITE : m == ON ? ACCENT : 0x88FFFFFF; }
        private static int labelOf(int m) { return m == READY || m == ON ? Color.WHITE : 0x88FFFFFF; }
        private static String textOf(int m) { return m == READY ? "Показать" : m == ON ? "Остановить" : m == BUSY ? "Подключаюсь" : "Ищу…"; }

        private static int mix(int a, int b, float f) {
            return Color.argb(
                    (int) (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * f),
                    (int) (Color.red(a) + (Color.red(b) - Color.red(a)) * f),
                    (int) (Color.green(a) + (Color.green(b) - Color.green(a)) * f),
                    (int) (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f));
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), cx = w / 2, cy = h / 2;
            float r = Math.min(w, h) / 2 * 0.8f;
            long now = System.currentTimeMillis();
            float t = (now - born) / 1000f;
            float on = mode == ON ? morph : from == ON ? 1 - morph : 0;      // how "on air" it looks
            float fade = Math.max(0, Math.min(1, (6000 - (now - since)) / 1000f));   // rings and halo come to rest
            float spin = (mode == BUSY || mode == SEARCHING ? morph : 0) + (from == BUSY || from == SEARCHING ? 1 - morph : 0);
            c.save();
            c.scale(press, press, cx, cy);

            // Ready: a slow breathing halo invites a tap.
            float ready = mode == READY ? morph : from == READY ? 1 - morph : 0;
            if (ready > 0) {
                float b = 0.5f + 0.5f * fade * (float) Math.sin(t * 2.2f);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.argb((int) (ready * (28 + 30 * b)), 0x6D, 0x4A, 0xFF));
                c.drawCircle(cx, cy, r * (1.06f + 0.05f * b), p);
            }
            // On air: soft rings drift outward, and one bright ring rolls out when it starts.
            if (on > 0) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(r * 0.05f);
                for (int i = 0; i < 2; i++) {
                    float k = ((t * 0.55f) + i * 0.5f) % 1f;
                    p.setColor(Color.argb((int) (110 * (1 - k) * on * fade), 0x6D, 0x4A, 0xFF));
                    c.drawCircle(cx, cy, r * (1.0f + k * 0.24f), p);
                }
                float bk = burstAt < 0 ? 1 : (now - burstAt) / 700f;
                if (bk < 1) {
                    float e = 1 - (1 - bk) * (1 - bk) * (1 - bk);
                    p.setStrokeWidth(r * 0.08f * (1 - bk));
                    p.setColor(Color.argb((int) (200 * (1 - bk)), 0x9D, 0x86, 0xFF));
                    c.drawCircle(cx, cy, r * (1f + 0.45f * e), p);
                }
            }
            p.setStyle(Paint.Style.FILL);
            p.setColor(mix(fillOf(from), fillOf(mode), morph));
            c.drawCircle(cx, cy, r, p);
            if (on > 0) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(r * 0.035f);
                p.setColor(Color.argb((int) (255 * on), 0x6D, 0x4A, 0xFF));
                c.drawCircle(cx, cy, r, p);
            }
            // Busy/searching: an arc that runs around and stretches, like the system spinner.
            if (spin > 0) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(r * 0.035f);
                p.setStrokeCap(Paint.Cap.ROUND);
                int col = mode == BUSY || from == BUSY ? ACCENT : 0x55FFFFFF;
                p.setColor(Color.argb((int) (Color.alpha(col) * spin), Color.red(col), Color.green(col), Color.blue(col)));
                o.set(cx - r, cy - r, cx + r, cy + r);
                float sweep = 30 + 150 * (0.5f + 0.5f * (float) Math.sin(t * 3.1f));
                c.drawArc(o, (t * 320) % 360, sweep, false, p);
            }
            p.setStyle(Paint.Style.FILL);

            drawTv(c, p, cx, cy - r * 0.12f, r * 0.62f, mix(glyphOf(from), glyphOf(mode), morph));
            // The label dissolves from the old word into the new one with a small lift.
            label.setTextSize(r * 0.16f);
            float ly = cy + r * 0.52f;
            if (morph < 1 && !textOf(from).equals(textOf(mode))) {
                int fc = labelOf(from);
                label.setColor(Color.argb((int) (Color.alpha(fc) * (1 - morph)), Color.red(fc), Color.green(fc), Color.blue(fc)));
                c.drawText(textOf(from), cx, ly - r * 0.08f * morph, label);
            }
            int lc = labelOf(mode);
            label.setColor(Color.argb((int) (Color.alpha(lc) * morph), Color.red(lc), Color.green(lc), Color.blue(lc)));
            c.drawText(textOf(mode), cx, ly + r * 0.08f * (1 - morph), label);
            c.restore();
            // Keep moving only while something moves. While casting this screen may be on the TV:
            // endless rings would mean 60 encoded frames a second of an otherwise still picture.
            boolean calm = morph >= 1 && now - since > 6000;
            if (mode == BUSY || mode == SEARCHING || !calm) postInvalidateOnAnimation();
        }
    }
}
