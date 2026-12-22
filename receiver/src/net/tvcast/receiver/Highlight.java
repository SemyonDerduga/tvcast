package net.tvcast.receiver;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;

/**
 * A frame around whatever is under the pointer, drawn over the TV's own picture. TV apps move their
 * selection only by arrow keys, one item after another; this jumps to the item at once.
 *
 * Needs "draw over other apps", granted once over adb:
 * {@code appops set net.tvcast.receiver SYSTEM_ALERT_WINDOW allow}. Without it available() is false.
 * Any thread may call; the window exists only while it is in use.
 */
final class Highlight {
    private static final int OUT = 7, WIDTH = 5, ROUND = 26;    // px at 1080p
    private final Context ctx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile String shown;          // what it is around; null when hidden
    // Main thread only.
    private Frame view;
    private final Runnable remove = this::remove;

    Highlight(Context c) { ctx = c.getApplicationContext(); }

    boolean available() { return Settings.canDrawOverlays(ctx); }

    /** Puts the frame around this rectangle; id tells one item from another. */
    void show(String id, int l, int t, int r, int b) {
        String key = id + l + "," + t + "," + r + "," + b;
        if (key.equals(shown)) return;
        shown = key;
        ui.post(() -> {
            if (!key.equals(shown)) return;     // already past it
            ui.removeCallbacks(remove);
            if (view == null && !add()) return;
            view.go(l - OUT, t - OUT, r + OUT, b + OUT);
        });
    }

    void hide() {
        if (shown == null) return;
        shown = null;
        ui.post(() -> {
            if (shown != null || view == null) return;
            view.fade(0, 120);
            ui.removeCallbacks(remove);
            ui.postDelayed(remove, 5000);       // a full-screen window costs memory this TV is short of
        });
    }

    /** The answer to a click, long before the app gives one. */
    void press() {
        if (shown != null) ui.post(() -> { if (view != null) view.flash(); });
    }

    private boolean add() {
        try {
            WindowManager.LayoutParams p = new WindowManager.LayoutParams(-1, -1,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT);
            p.setTitle("tvcast frame");
            Frame f = new Frame(ctx);
            ((WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE)).addView(f, p);
            view = f;
            return true;
        } catch (RuntimeException e) {
            Log.w(Receiver.TAG, "frame", e);
            return false;
        }
    }

    private void remove() {
        if (view == null) return;
        try { ((WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE)).removeViewImmediate(view); }
        catch (RuntimeException e) { Log.w(Receiver.TAG, "frame", e); }
        view = null;
    }

    private static final class Frame extends View {
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG), glow = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF at = new RectF(), from = new RectF(), to = new RectF(), draw = new RectF();
        private float alpha, light;
        private ValueAnimator move, fade, flash;

        Frame(Context c) {
            super(c);
            line.setStyle(Paint.Style.STROKE); line.setStrokeWidth(WIDTH); line.setColor(0xFFFFFFFF);
            glow.setStyle(Paint.Style.STROKE); glow.setStrokeWidth(WIDTH * 3); glow.setColor(0xFFFFFFFF);
            fill.setColor(0xFFFFFFFF);
        }

        void go(float l, float t, float r, float b) {
            to.set(l, t, r, b);
            if (move != null) move.cancel();
            if (alpha < 0.05f) at.set(to);
            else {
                // So short that it reads as a jump, but the eye can tell where it went.
                from.set(at);
                move = ValueAnimator.ofFloat(0, 1).setDuration(70);
                move.setInterpolator(new DecelerateInterpolator());
                move.addUpdateListener(a -> {
                    float k = (float) a.getAnimatedValue();
                    at.set(from.left + (to.left - from.left) * k, from.top + (to.top - from.top) * k,
                            from.right + (to.right - from.right) * k, from.bottom + (to.bottom - from.bottom) * k);
                    invalidate();
                });
                move.start();
            }
            fade(1, 60);
            invalidate();
        }

        void fade(float a, long ms) {
            if (fade != null) fade.cancel();
            fade = ValueAnimator.ofFloat(alpha, a).setDuration(ms);
            fade.addUpdateListener(v -> { alpha = (float) v.getAnimatedValue(); invalidate(); });
            fade.start();
        }

        void flash() {
            if (flash != null) flash.cancel();
            flash = ValueAnimator.ofFloat(1, 0).setDuration(380);
            flash.addUpdateListener(v -> { light = (float) v.getAnimatedValue(); invalidate(); });
            flash.start();
        }

        @Override protected void onDraw(Canvas c) {
            if (alpha <= 0) return;
            draw.set(at);
            if (light > 0) {
                fill.setAlpha((int) (90 * light * alpha));
                c.drawRoundRect(draw, ROUND, ROUND, fill);
            }
            glow.setAlpha((int) (46 * alpha));
            c.drawRoundRect(draw, ROUND, ROUND, glow);
            line.setAlpha((int) (255 * alpha));
            c.drawRoundRect(draw, ROUND, ROUND, line);
        }
    }
}
