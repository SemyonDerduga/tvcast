package net.tvcast.receiver;

import android.content.res.Resources;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * LG-style edge scrolling: rest the pointer on the left or right edge of the screen and the list
 * under it slides slowly that way, speeding up the longer you stay; top and bottom scroll the
 * page. Moving back inward stops it at once.
 *
 * Android does not tell apps where the pointer is, so after each stop of the pointer we ask the
 * system (PointerWatch); while scrolling, the phone's raw motion tells whether it left the edge.
 */
final class EdgeScroller {
    private static final int NONE = 0, LEFT = 1, RIGHT = 2, UP = 3, DOWN = 4;
    private final VirtualMouse mouse;
    private final ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tvcast-edge");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> check, tick;
    private int edge = NONE;
    private long since;
    private float inward;      // raw phone motion back into the screen since scrolling began

    EdgeScroller(VirtualMouse mouse) { this.mouse = mouse; }

    ScheduledExecutorService executor() { return ex; }

    /** Every pointer move: keep scrolling only while it presses into (or slides along) the edge. */
    synchronized void moved(int dx, int dy) {
        if (edge != NONE) {
            float in = edge == LEFT ? dx : edge == RIGHT ? -dx : edge == UP ? dy : -dy;
            inward = Math.max(0, inward + in);
            if (inward > 4) stop();
        }
        if (!PointerWatch.available()) return;
        if (check != null) check.cancel(false);
        check = ex.schedule(this::look, 110, TimeUnit.MILLISECONDS);
    }

    synchronized void stop() {
        edge = NONE;
        if (tick != null) { tick.cancel(false); tick = null; }
    }

    void shutdown() { stop(); ex.shutdownNow(); }

    private void look() {
        float[] p = PointerWatch.pointer();
        if (p == null) return;
        android.util.DisplayMetrics dm = Resources.getSystem().getDisplayMetrics();
        int w = Math.max(dm.widthPixels, dm.heightPixels), h = Math.min(dm.widthPixels, dm.heightPixels);
        int e = p[0] <= 1 ? LEFT : p[0] >= w - 2 ? RIGHT : p[1] <= 1 ? UP : p[1] >= h - 2 ? DOWN : NONE;
        synchronized (this) {
            if (e == NONE) { stop(); return; }
            if (e == edge) return;
            stop();
            edge = e;
            inward = 0;
            since = SystemClock.uptimeMillis();
            Log.i(Receiver.TAG, "edge scroll " + e + " at " + p[0] + "," + p[1]);
            tick = ex.schedule(this::step, 220, TimeUnit.MILLISECONDS);
        }
    }

    private void step() {
        int e;
        long held;
        synchronized (this) {
            if (edge == NONE) return;
            e = edge;
            held = SystemClock.uptimeMillis() - since;
        }
        // Scroll from a little inside the edge (see VirtualMouse.scrollFrom), one wheel notch.
        // 360 px clears side menus (Zona's is 160, Yandex's opened one ~300).
        if (e == LEFT) mouse.scrollFrom(360, 0, 0, -1);
        else if (e == RIGHT) mouse.scrollFrom(-360, 0, 0, 1);
        else if (e == UP) mouse.scrollFrom(0, 160, 1, 0);
        else mouse.scrollFrom(0, -160, -1, 0);
        // Slow at first, then faster: 320 ms between notches, down to 110 ms after ~2 s.
        long next = Math.max(110, 320 - held / 10);
        synchronized (this) {
            if (edge == e) tick = ex.schedule(this::step, next, TimeUnit.MILLISECONDS);
        }
    }
}
