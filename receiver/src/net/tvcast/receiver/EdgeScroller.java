package net.tvcast.receiver;

import android.content.res.Resources;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * What the TV does as the phone's pointer moves, in the manner of LG's Magic Remote: the selection
 * runs after the pointer (Selector does the walking), and resting on an edge of the screen slides
 * the row or page under it that way, faster the longer you stay. Moving back inward stops it.
 *
 * A hand is never still, so nothing here may react to a tremble: after the person used the arrows,
 * or the selection was moved, the pointer has to travel a little before it matters again. And
 * nothing may press a key while the person is pressing something: every key press of ours is
 * checked against `gen`, which any input of theirs changes.
 */
final class EdgeScroller {
    private static final int NONE = 0, LEFT = 1, RIGHT = 2, UP = 3, DOWN = 4;
    private static final int EDGE = 12;         // px: "at the edge" without pushing into it
    private static final int INWARD = 20;       // px back into the screen that stop the scrolling
    private static final long REST = 8000;      // ms without a move until the frame goes
    private static final int DELIBERATE = 45;   // px of travel that are not a tremble
    private final VirtualMouse mouse;
    private final Selector selector;            // on ex only, but for its volatile fields
    private final int w, h;
    private final ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tvcast-edge");
        t.setDaemon(true);
        return t;
    });
    private volatile int gen;                   // changes with every input that outdates our plans
    // Guarded by this.
    private ScheduledFuture<?> check, chase, tick, again;
    private int edge = NONE;
    private boolean held, arrows;               // a button is down; the arrows were used last
    private float allX, allY;                   // the same, however slow
    private float netX, netY;                   // travel since the arrows were used
    private float goneX = 1000, goneY;          // travel since we last moved the selection
    private float sinceX, sinceY;               // travel since the last look on the way
    private long lastMove;
    private long since, movedAt;
    private float inward, along, atX, atY;
    private boolean over;                       // at an edge, but nothing more to scroll there
    private int stuck;

    private final Highlight frame;

    EdgeScroller(VirtualMouse mouse, Highlight frame) {
        this.frame = frame;
        this.mouse = mouse;
        android.util.DisplayMetrics dm = Resources.getSystem().getDisplayMetrics();
        w = Math.max(dm.widthPixels, dm.heightPixels);
        h = Math.min(dm.widthPixels, dm.heightPixels);
        selector = new Selector(mouse, frame, w, h);
    }

    Selector selector() { return selector; }

    void shutdown() { drop(); frame.hide(); ex.shutdownNow(); }

    /** The person pressed something: whatever we were about to do is off. */
    synchronized void drop() {
        gen++;
        edge = NONE;
        for (ScheduledFuture<?> f : new ScheduledFuture<?>[] { check, chase, tick, again }) if (f != null) f.cancel(false);
        check = chase = tick = again = null;
    }

    /** An arrow or OK: from now on the arrows decide what is selected, until the pointer really moves. */
    synchronized void arrow() { drop(); selector.outdate(); frame.hide(); arrows = true; netX = netY = allX = allY = 0; selector.selected = null; }

    synchronized void button(boolean down) {
        drop();
        held = down;
        goneX = goneY = 0;
        if (down) { frame.press(); return; }
        // The frame may be around something that is gone.
        selector.outdate();
        if (selector.framing()) lookAgain(700);
    }

    synchronized void moved(int dx, int dy) {
        // A sinking hand is no travel either: what counts is the last few hundred ms.
        long t = SystemClock.uptimeMillis();
        float keep = (float) Math.exp((lastMove - t) / 400.0);
        lastMove = t;
        goneX = goneX * keep + dx; goneY = goneY * keep + dy;
        netX *= keep; netY *= keep;
        sinceX += dx; sinceY += dy;
        if (held) return;                       // a drag: the list follows the pointer by itself
        if (arrows) {
            netX += dx; netY += dy;
            allX += dx; allY += dy;
            if (Math.hypot(netX, netY) < DELIBERATE && Math.hypot(allX, allY) < 150) return;   // or slow aiming
            arrows = false;
        }
        if (edge != NONE) {
            float in = edge == LEFT ? dx : edge == RIGHT ? -dx : edge == UP ? dy : -dy;
            inward = Math.max(0, inward + in);
            along += edge == LEFT || edge == RIGHT ? dy : dx;
            // Keeps scrolling. Or it had come to an end, and the pointer slides on to another row.
            if (inward <= INWARD && !(over && Math.abs(along) > DELIBERATE)) return;
            edge = NONE;
            gen++;
            if (tick != null) { tick.cancel(false); tick = null; }
        }
        if (!PointerWatch.available()) return;
        movedAt = SystemClock.uptimeMillis();
        final boolean framing = PointerWatch.focusAvailable() && selector.framing();
        if (framing) {
            float[] now = mouse.position();
            if (now != null) selector.point(now[0], now[1]);
        }
        // Pushing on against an edge is no reason to wait for the hand to stop.
        float[] p = mouse.position();
        boolean pending = check != null && !check.isDone();
        if (!pending || p == null || edgeAt(p[0], p[1]) == NONE) {
            if (check != null) check.cancel(false);
            final int g = gen;
            check = ex.schedule(() -> look(g), 110, TimeUnit.MILLISECONDS);
        }
        // While the pointer flies the selection runs after it, from where we reckon it is.
        // Not for every tremble: each look costs the app on screen a few ms.
        if ((chase == null || chase.isDone()) && Math.hypot(sinceX, sinceY) >= 15) {
            sinceX = sinceY = 0;
            final int g = gen;
            chase = ex.schedule(() -> {
                float[] q = mouse.position();
                if (g == gen && framing) { look(g, false); return; }
                if (g == gen && q != null && selector.walking() == 0 && selector.follow(q[0], q[1], travelled(), () -> g == gen)) rested();
            }, 90, TimeUnit.MILLISECONDS);
        }
    }

    /** Has the pointer really travelled since we last moved the selection? Not just trembled. */
    private synchronized boolean travelled() { return Math.hypot(goneX, goneY) >= DELIBERATE; }

    private synchronized void rested() { goneX = goneY = 0; }

    private int edgeAt(float x, float y) {
        return x <= EDGE ? LEFT : x >= w - 1 - EDGE ? RIGHT : y <= EDGE ? UP : y >= h - 1 - EDGE ? DOWN : NONE;
    }

    /** The pointer has come to rest, or is being pushed against an edge. */
    private void look(int g) {
        long asked = SystemClock.uptimeMillis();
        float[] p = PointerWatch.pointer();
        synchronized (this) {
            if (g != gen) return;
            // Moved while we were looking: that position is old, our own count is better.
            // Null if other events have pushed the last motion out of the system's short memory.
            if (p == null || movedAt >= asked) p = mouse.position();
            else mouse.at(p[0], p[1]);
            if (p == null) return;
            int e = edgeAt(p[0], p[1]);
            if (e != NONE) {
                edge = e;
                atX = p[0]; atY = p[1];
                inward = along = 0;
                over = false;
                stuck = 0;
                selector.startEdge();
                selector.outdate();
                frame.hide();
                since = SystemClock.uptimeMillis();
                tick = ex.schedule(() -> step(g), 220, TimeUnit.MILLISECONDS);
                Log.i(Receiver.TAG, "edge scroll " + e + " at " + p[0] + "," + p[1]);
                return;
            }
        }
        settle(p[0], p[1], g, SystemClock.uptimeMillis());
    }

    /** Brings the selection all the way to a pointer at rest. */
    /**
     * Sees what is on screen, for the frame.
     * @param still the pointer rests: the page may have changed under it, or a dialog come up
     */
    private void look(int g, boolean still) {
        if (g != gen) return;
        if (still) PointerWatch.pointer();
        selector.glance();
        synchronized (this) {
            // Something was pressed, or the phone left, while we were looking: that view is old already.
            // Nor any frame while the row slides at an edge.
            if (g != gen || edge != NONE) { selector.outdate(); return; }
            float[] p = mouse.position();
            if (p == null || SystemClock.uptimeMillis() - movedAt > REST) { frame.hide(); return; }
            selector.point(p[0], p[1]);
            lookAgain(1000);
        }
    }

    private synchronized void lookAgain(long ms) {
        if (again != null) again.cancel(false);
        final int g = gen;
        again = ex.schedule(() -> look(g, true), ms, TimeUnit.MILLISECONDS);
    }

    /** The phone scrolled: everything is elsewhere now. */
    synchronized void scrolled() { drop(); selector.outdate(); frame.hide(); }

    private void settle(float x, float y, int g, long at) {
        if (PointerWatch.focusAvailable() && selector.framing()) { look(g, false); return; }
        synchronized (this) { if (g != gen || movedAt > at) return; }
        long wait = selector.walking();
        if (wait == 0) {
            if (!selector.follow(x, y, travelled(), () -> g == gen)) return;
            rested();
        }
        ex.schedule(() -> settle(x, y, g, at), Math.max(wait, selector.walking()), TimeUnit.MILLISECONDS);
    }

    private synchronized void giveUp(int g) { if (g == gen) { over = true; along = 0; } }

    private void step(int g) {
        int e;
        long held;
        synchronized (this) {
            if (g != gen || edge == NONE) return;
            e = edge;
            held = SystemClock.uptimeMillis() - since;
        }
        // The pointer may have slid along the edge, to another row.
        float[] p = mouse.position();
        if (p != null) { atX = p[0]; atY = p[1]; }
        if (held > 60_000) { giveUp(g); return; }          // the phone was put down, and the row has no end
        // Lists made for arrow keys often ignore the wheel: there the selection moves instead.
        int moved = selector.step(e == LEFT ? VirtualMouse.KEY_LEFT : e == RIGHT ? VirtualMouse.KEY_RIGHT
                : e == UP ? VirtualMouse.KEY_UP : VirtualMouse.KEY_DOWN, atX, atY, () -> g == gen);
        // Nothing further that way, or the list is still loading its next items: look a few more
        // times, then leave it, or a pointer parked in a corner would keep the TV busy all evening.
        if (moved == 0 && ++stuck > 4) { giveUp(g); return; }
        if (moved > 0) stuck = 0;
        if (moved < 0) {
            if (held > 20_000) { giveUp(g); return; }
            if (g != gen) return;
            wheel(e);
        }
        // Slow at first, then faster: 320 ms between steps, down to 110 ms after ~2 s.
        // A whole row at a time (up, down) needs longer to be seen.
        long next = moved > 0 && (e == UP || e == DOWN) ? Math.max(320, 600 - held / 8)
                : Math.max(moved > 0 ? 150 : 110, 320 - held / 10);
        synchronized (this) {
            if (g == gen && edge == e) tick = ex.schedule(() -> step(g), next, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * A click just went out: see that it did what it was meant to. Later, when the TV has obeyed it
     * and any arrows sent before it.
     */
    void clicked(Before b) {
        float[] p = mouse.position();
        final int g = gen;
        // By then the one thread that looks has the answer.
        ex.schedule(() -> {
            if (b.screen == null || g != gen) return;
            float[] at = p, now = mouse.position(), real = PointerWatch.pointer();
            // The real position, where our own count has not been checked lately.
            if (real != null && (at == null || now != null && now[0] == at[0] && now[1] == at[1])) at = real;
            if (at != null) clicked(b.screen, at, g, false);
        }, 180, TimeUnit.MILLISECONDS);
    }

    private void clicked(PointerWatch.Screen before, float[] p, int g, boolean waited) {
        if (g != gen) return;
        int what = selector.clicked(p[0], p[1], before, waited, () -> g == gen);
        Log.i(Receiver.TAG, "click " + (int) p[0] + "," + (int) p[1] + ": " + selector.verdict + " -> " + what);
        if (what == Selector.WAIT && !waited) ex.schedule(() -> clicked(before, p, g, true), 220, TimeUnit.MILLISECONDS);    // a busy TV
    }

    /** What the screen was like just before a click. A busy app may tell only after the click. */
    static final class Before {
        private volatile PointerWatch.Screen screen;
        private volatile long asked, clicked;
    }

    /**
     * Asks what the screen is like, just before a click. The front app has to answer for itself, and
     * a busy one can take seconds: the click does not wait for it longer than this. The answer still
     * counts when it comes later, as the app gets to the question before it gets to the click.
     */
    Before beforeClick() {
        Before b = new Before();
        java.util.concurrent.Future<?> f = ex.submit(() -> {
            PointerWatch.Screen old = selector.lastLook();
            b.asked = SystemClock.uptimeMillis();
            PointerWatch.Screen s = selector.beforeClick();
            b.screen = b.clicked == 0 || b.asked < b.clicked ? s : old;
        });
        try { f.get(380, TimeUnit.MILLISECONDS); } catch (Exception e) { /* later, then */ }
        b.clicked = SystemClock.uptimeMillis();
        return b;
    }

    private void wheel(int e) {
        // Scroll from a little inside the edge (see VirtualMouse.scrollFrom), one wheel notch.
        // 360 px clears side menus (Zona's is 160, Yandex's opened one ~300).
        if (e == LEFT) mouse.scrollFrom(360, 0, 0, -1);
        else if (e == RIGHT) mouse.scrollFrom(-360, 0, 0, 1);
        else if (e == UP) mouse.scrollFrom(0, 160, 1, 0);
        else mouse.scrollFrom(0, -160, -1, 0);
    }
}
