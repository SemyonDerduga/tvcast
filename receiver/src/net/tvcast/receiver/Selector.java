package net.tvcast.receiver;

import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * Makes the TV behave like an LG with its Magic Remote: the selection runs after the pointer, so a
 * click lands on something already selected, and rows slide at the edges of the screen.
 *
 * TV apps are written for arrow keys: many react to a mouse only if the item under it is already
 * selected, and some ignore the wheel. So we read what is on screen (PointerWatch) and walk the
 * selection to the pointer the way a person with an ordinary remote would, with arrow presses.
 * Apps that draw everything themselves (web pages, Compose, YouTube) show no items here; there it
 * stays a plain mouse.
 *
 * All calls block for a screen dump and must come from one background thread.
 */
final class Selector {
    private static final int NEAR = 45;     // px
    private static final Pattern NOT_ITEMS = Pattern.compile("EditText|WebView|SurfaceView|TextureView|ComposeView|PlayerView|SeekBar|ProgressBar|TimeBar");
    /** There even an arrow or the wheel does something: seeks, or changes the volume. */
    private static final Pattern PLAYER = Pattern.compile("SurfaceView|TextureView|PlayerView|SeekBar|ProgressBar|TimeBar");
    private final VirtualMouse mouse;
    private final int w, h;
    private PointerWatch.Item goal;         // the item we are walking to
    private PointerWatch.Screen then;       // what the screen was like when we last pressed for it
    private int tries, legs;
    private String lastFrom;
    private String lastLook;                // what the edge scrolling saw last, and how many times
    private int same;
    private volatile long arrives;                   // uptime by which the TV has obeyed our presses

    /** Milliseconds until the presses already sent have been obeyed: looking earlier sends too many. */
    long walking() { return Math.max(0, arrives - android.os.SystemClock.uptimeMillis()); }

    private final Highlight frame;
    private final boolean framing;
    private volatile boolean outdated = true;   // what we saw last may be gone: no frame until the next look
    private volatile boolean bringing;          // on the way to an item that was clicked

    Selector(VirtualMouse mouse, Highlight frame, int w, int h) { this.mouse = mouse; this.frame = frame; framing = frame.available(); this.w = w; this.h = h; }

    /** Can we draw our own frame? Then the TV's selection stays put until a click needs it. */
    boolean framing() { return framing; }

    /** The person pressed something: the page may be another one now. */
    void outdate() { outdated = true; }

    /** Looks what is on screen, moves nothing. */
    void glance() {
        PointerWatch.Screen s = PointerWatch.screen();
        seen = s;
        seenAt = android.os.SystemClock.uptimeMillis();
        selected = s == null ? null : s.focused;
        outdated = false;
    }

    /** Puts the frame around the item at this point, as far as we know. At once: no looking. */
    void point(float x, float y) {
        if (bringing) return;
        PointerWatch.Screen s = seen;
        if (outdated || s == null || PointerWatch.covered()) { frame.hide(); return; }
        PointerWatch.Item i = near(s, x, y), f = s.focused;
        // Not where the TV's own selection is, nor in a side menu, whose items are far wider than they look.
        if (i == null || ours(i) || i.shifted || opensOnFocus(i) || f != null && f.id.equals(i.id)) { frame.hide(); return; }
        if (i.art != null) frame.show(i.id, i.art[0], i.art[1], i.art[2], i.art[3]);
        else frame.show(i.id, i.l, i.t, i.r, i.b);
    }

    /** A tile, or a button of the big banner, on the Yandex home page. */
    private static boolean tile(PointerWatch.Item i) {
        return i.activity.startsWith("com.yandex.tv.home/") && (i.id.contains("Card") && i.list != null || i.id.contains("yandex.div."));
    }

    private static PointerWatch.Item find(PointerWatch.Screen s, String id) {
        if (s != null) for (PointerWatch.Item i : s.items) if (i.id.equals(id)) return i;
        return null;
    }

    /** Brings the TV's selection to the item that was clicked, wherever it slides meanwhile, and presses OK. */
    private int open(PointerWatch.Item target, PointerWatch.Screen s, BooleanSupplier valid) {
        bringing = true;
        frame.hide();
        try {
            String last = null;
            for (int leg = 0, stuck = 0; leg < 12; leg++) {
                if (leg > 0) {
                    try { Thread.sleep(walking() + 10); } catch (InterruptedException e) { return DONE; }
                    PointerWatch.pointer();
                    s = PointerWatch.screen();
                    seen = s;
                    seenAt = android.os.SystemClock.uptimeMillis();
                }
                PointerWatch.Item to = find(s, target.id), from = s == null ? null : s.focused;
                // Another page, a dialog, or the person went on to something else: not our business any more.
                if (to == null || from == null || PointerWatch.covered() || !valid.getAsBoolean()
                        || !from.activity.equals(target.activity)) return DONE;
                if (from.id.equals(to.id)) {
                    android.util.Log.i(Receiver.TAG, "pressing OK for a click on " + to.id);
                    press(VirtualMouse.KEY_SELECT, 1, valid);
                    return DONE;
                }
                stuck = from.id.equals(last) ? stuck + 1 : 0;
                last = from.id;
                if (stuck > 3 || !toward(s, from, to, valid)) return DONE;
            }
            return DONE;
        } finally {
            bringing = false;
            outdated = true;
            selected = null;
        }
    }

    /** One stretch of the way from one item to another, by arrow keys. */
    private boolean toward(PointerWatch.Screen s, PointerWatch.Item from, PointerWatch.Item to, BooleanSupplier valid) {
        if (opensOnFocus(from)) {
            // Out of a side menu only sideways: up and down would switch its sections.
            return to.l >= from.r && press(VirtualMouse.KEY_RIGHT, 1, valid);
        }
        if (to.sameList(from) ? to.besides(from) : to.level(from)) {
            boolean right = to.l > from.l;
            int n = 1;
            if (to.sameList(from)) for (PointerWatch.Item i : s.items)
                if (i.sameList(from) && i.depth == to.depth && i.besides(from) && (right ? i.l > from.l && i.l < to.l : i.l < from.l && i.l > to.l)) n++;
            return press(right ? VirtualMouse.KEY_RIGHT : VirtualMouse.KEY_LEFT, Math.min(n, 12), valid);
        }
        return press(to.t + to.b > from.t + from.b ? VirtualMouse.KEY_DOWN : VirtualMouse.KEY_UP, 1, valid);
    }

    /** What is selected now, as far as we know; null if unknown. Read by the remote's thread too. */
    volatile PointerWatch.Item selected;
    volatile PointerWatch.Screen seen;  // the last look
    private volatile long seenAt;

    /** The last look; without what was selected if a press of ours may have changed that since. */
    PointerWatch.Screen lastLook() {
        PointerWatch.Screen s = seen;
        if (s == null || pressed < seenAt) return s;
        PointerWatch.Screen was = new PointerWatch.Screen();
        was.items.addAll(s.items);
        return was;
    }

    /** What the screen was like just before a click. Looks now (~50 ms) only if we do not know. */
    PointerWatch.Screen beforeClick() {
        PointerWatch.Screen s = seen;
        PointerWatch.Item f = selected;
        selected = null;            // the click may change it
        long since = android.os.SystemClock.uptimeMillis() - pressed;
        midWalk = since < 300;
        // Old news: the ordinary remote may have been used since.
        if (s == null || f == null || android.os.SystemClock.uptimeMillis() - seenAt > 1500) {
            // Arrows still on their way go before the click: look at what they lead to.
            long wait = walking();
            if (wait > 0) try { Thread.sleep(Math.min(wait, 200)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            PointerWatch.pointer();
            return PointerWatch.covered() ? null : PointerWatch.screen();
        }
        if (PointerWatch.covered()) return null;    // the click is for the dialog, not the page behind
        PointerWatch.Screen was = new PointerWatch.Screen();
        was.items.addAll(s.items);
        was.focused = f;
        return was;
    }

    /**
     * One leg of the walk to the item at this point.
     * @param fresh the pointer has really travelled since the selection was last moved
     * @param valid asked before every key press: false once the person did something else
     * @return true if keys were pressed, and another call should see where they led
     */
    boolean follow(float x, float y, boolean fresh, BooleanSupplier valid) {
        if (PointerWatch.covered()) return false;
        PointerWatch.Screen s = PointerWatch.screen();
        PointerWatch.Item from = s == null ? null : s.focused;
        seen = s;
        seenAt = android.os.SystemClock.uptimeMillis();
        selected = from;
        if (from == null || ours(from) || from.shifted || NOT_ITEMS.matcher(from.id).find() || from.r - from.l > 1400) return false;
        PointerWatch.Item to = near(s, x, y);
        if (to == null || to.shifted || to.holds(from) || from.holds(to) || cutOff(to, x) || to.id.equals(from.id) || opensOnFocus(to)) return false;
        if (fresh) tries = legs = 0;
        // The page slid under a resting pointer: leave it, or it would run on by itself.
        else if (goal != null && !to.id.equals(goal.id) && slid(to)) return false;
        // Presses can get lost: go on for as long as they get us anywhere.
        if (!from.id.equals(lastFrom)) tries = 0;
        lastFrom = from.id;
        if (++tries > 4 || ++legs > 12) return false;
        // A dialog or the keyboard would get the presses: is there one?
        PointerWatch.pointer();
        if (PointerWatch.covered()) return false;
        goal = to;
        then = s;
        selected = null;            // until we have seen it there
        boolean sideways = to.sameList(from) ? to.besides(from) : to.level(from), right = to.l > from.l;
        // Turn round at once if the pointer has meanwhile gone back past the item.
        return toward(s, from, to, !sideways ? valid : () -> {
            float[] p = mouse.position();
            return valid.getAsBoolean() && (p == null || (right ? p[0] > to.l - 60 : p[0] < to.r + 60));
        });
    }

    /** Was this item elsewhere when we last pressed a key? (Tiles in a row shift a little as they grow.) */
    private boolean slid(PointerWatch.Item to) {
        for (PointerWatch.Item i : then.items) if (i.id.equals(to.id))
            return Math.abs(i.l + i.r - to.l - to.r) / 2 > 70 || Math.abs(i.t + i.b - to.t - to.b) / 2 > 30;
        return true;
    }

    /**
     * Presses a key so many times, no faster than TV apps take them: the Yandex launcher ignores a
     * press that comes less than ~100 ms after the last (at 0 ms apart 1 of 5 worked, at 130 all).
     * @return true if at least one press went out
     */
    private boolean press(int key, int times, BooleanSupplier valid) {
        for (int k = 0; k < times; k++) {
            long wait = pressed + PACE - android.os.SystemClock.uptimeMillis();
            if (wait > 0) try { Thread.sleep(wait); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return k > 0; }
            if (!valid.getAsBoolean()) return k > 0;
            mouse.key(key, true);
            mouse.key(key, false);
            pressed = android.os.SystemClock.uptimeMillis();
            arrives = pressed + 90;
        }
        return true;
    }

    private static final long PACE = 115;
    private volatile long pressed;
    private volatile boolean midWalk;       // a press of ours was on its way when the click came

    private boolean ours(PointerWatch.Item i) { return i.activity.startsWith("net.tvcast.receiver/"); }

    /** The item at a point, also if that is on the caption under a tile or in the gap between two. */
    private PointerWatch.Item near(PointerWatch.Screen s, float x, float y) {
        PointerWatch.Item to = at(s, x, y);
        for (int k = 1; to == null && k < 6; k++) {
            to = at(s, k % 3 == 0 ? x : k % 3 == 1 ? x - 20 : x + 20, k < 3 ? y : y - NEAR);
            if (to != null && to.list == null) to = null;
        }
        return to;
    }

    /** The topmost item at a point; null on backgrounds, lists, whole rows and text fields. */
    private PointerWatch.Item at(PointerWatch.Screen s, float x, float y) {
        boolean under = false;
        for (int k = s.items.size() - 1; k >= 0; k--) {
            PointerWatch.Item i = s.items.get(k);
            if (!i.contains(x, y, 0)) continue;
            // The Yandex home page is a list drawn over its banner, whose buttons show through it.
            if (i.isList && i.activity.startsWith("com.yandex.tv.home/")) { under = true; continue; }
            if (under && !tile(i)) continue;
            return i.isList || i.r - i.l > 1400 || i.r - i.l < 16 || NOT_ITEMS.matcher(i.id).find() ? null : i;
        }
        return null;
    }

    /** Half off the screen or out of its row: selecting it slides everything. The edges are for that. */
    private boolean cutOff(PointerWatch.Item i, float x) {
        // All on screen, only past its row's margin: the row will slide by a bit, not from under the pointer.
        if (i.list != null && i.l >= i.list.l && i.r <= w && i.t >= 0 && i.b <= h && x < i.r - 110) return false;
        return i.l < 0 || i.t < 0 || i.r > w || i.b > h || i.list != null && (i.l < i.list.l || i.r > i.list.r);
    }

    /**
     * Side menus switch the page as soon as an item is selected, so a pointer passing over one
     * would change the page. There only a click counts.
     */
    private static boolean opensOnFocus(PointerWatch.Item i) {
        PointerWatch.Item m = i.list == null ? i : i.list;
        return m.l <= 40 && m.r - m.l < 700 && (i.list == null ? i.l < 40 : m.b - m.t > m.r - m.l);
    }

    /** The pointer has come to an edge. */
    void startEdge() { lastLook = null; same = 0; }

    /**
     * Moves the selection one step towards an edge, which slides the row or page along.
     * @return 1 moved, 0 nothing further that way, -1 not a list (use the wheel)
     */
    int step(int key, float x, float y, BooleanSupplier valid) {
        PointerWatch.pointer();
        if (PointerWatch.covered()) return -1;
        PointerWatch.Screen s = PointerWatch.screen();
        PointerWatch.Item f = s == null ? null : s.focused;
        seen = s;
        seenAt = android.os.SystemClock.uptimeMillis();
        selected = f;
        if (f != null && (ours(f) || PLAYER.matcher(f.id).find())) return 0;
        if (f == null || NOT_ITEMS.matcher(f.id).find() || opensOnFocus(f)) return -1;
        // Did the last step change anything? At the end of a page the arrows do nothing.
        String look = f.id + f.l + "," + f.t;
        if (look.equals(lastLook)) { if (++same > 4) return 0; } else same = 0;
        lastLook = look;
        boolean right = key == VirtualMouse.KEY_RIGHT;
        if (right || key == VirtualMouse.KEY_LEFT) {
            // The pointer rests at the end of another row: go there first.
            if (f.list == null || y < f.t || y > f.b) {
                for (PointerWatch.Item i : s.items) {
                    if (i.list == null || i.isList || y < i.t || y > i.b || (f.list == null ? i.level(f) : i.besides(f)) || opensOnFocus(i) || i.r - i.l > 1400) continue;
                    press(i.t + i.b > f.t + f.b ? VirtualMouse.KEY_DOWN : VirtualMouse.KEY_UP, 1, valid);
                    selected = null;
                    return 1;
                }
            }
            if (f.list == null) return -1;
            boolean more = false;
            for (PointerWatch.Item i : s.items) more |= i.sameList(f) && i.besides(f) && (right ? i.l > f.l : i.l < f.l);
            if (!more) return 0;
        }
        if (f.list == null) return -1;
        press(key, 1, valid);
        selected = null;
        return 1;
    }

    /** Why clicked() decided what it did, for the log. */
    String verdict;

    private static String name(PointerWatch.Item i) { return i == null ? "nothing" : i.id.replaceAll(".*[.$](?=\\w+\\{)", "") + "@" + i.l + "," + i.t; }

    static final int DONE = 0, WAIT = 1;

    /**
     * A click just went to this point. TV apps often only select what was clicked, or ignore a click
     * beside the item (on its caption, in the gap between tiles): then press OK for it.
     * @param waited WAIT was the answer before, and the TV has had its time since
     * @return DONE, or WAIT if nothing has happened yet
     */
    int clicked(float x, float y, PointerWatch.Screen was, boolean waited, BooleanSupplier valid) {
        verdict = "unknown before";
        if (was == null) return DONE;
        PointerWatch.pointer();
        verdict = "covered";
        if (PointerWatch.covered()) return DONE;
        PointerWatch.Screen s = PointerWatch.screen();
        PointerWatch.Item f = s == null ? null : s.focused;
        if (was.focused == null) was.focused = f;       // not known: see what changes from here on
        PointerWatch.Item before = was.focused;
        verdict = s == null ? "no view" : "on " + name(near(s, x, y)) + ", selected " + name(before) + " then " + name(f) + (midWalk ? ", walking" : "");
        if (f == null || ours(f) || f.shifted || before == null || !f.activity.equals(before.activity)) return DONE;
        // Never OK on something the click itself brought up, such as a page's "Install" button.
        PointerWatch.Item there = null;         // where it was when the click came
        for (PointerWatch.Item i : was.items) if (i.id.equals(f.id)) there = i;
        if (there == null) return DONE;
        PointerWatch.Item to = at(s, x, y);
        // The Yandex launcher does not react to a mouse click on a tile at all (6 of 6 opened only on
        // our OK). Its tiles all lead elsewhere: if this one is still selected, nothing has happened.
        boolean launcher = tile(f);
        if (f.id.equals(before.id)) {
            if (f.contains(x, y, 0)) {
                if (!launcher) return DONE;  // the click itself did it
            } else if (to != null) {
                if (opensOnFocus(to) || to.shifted) return DONE;
                if (tile(to)) return open(to, s, valid);
                // Elsewhere never press OK while the selection has not moved: an item may well act on
                // a click without being selected by it, and a switch would flip back.
                return waited ? DONE : WAIT;
            } else {
                // Lists only: beside a player's button, a click on the picture means the picture.
                to = near(s, x, y);
                if (to == null || opensOnFocus(to)) return DONE;
                if (!to.id.equals(f.id)) return open(to, s, valid);
            }
        } else if (!f.contains(x, y, 12) && !there.contains(x, y, 0) && !(near(s, x, y) != null && near(s, x, y).id.equals(f.id))) {
            // The Yandex side menu opens on its current section, whichever one was clicked.
            if (to == null || !to.sameList(f) || !opensOnFocus(to)) {
                // Or it was our own last press that moved the selection, and the click did nothing yet.
                PointerWatch.Item meant = midWalk ? near(s, x, y) : null;
                if (meant == null || meant.shifted || opensOnFocus(meant) || meant.list == null || f.list == null) return DONE;
                return to == null || tile(meant) ? open(meant, s, valid) : waited ? DONE : WAIT;
            }
            for (int round = 0; round < 3 && !f.id.equals(to.id); round++) {
                int n = 1;
                for (PointerWatch.Item i : s.items) if (i.sameList(f) && i.depth == to.depth && i.t > Math.min(f.t, to.t) && i.t < Math.max(f.t, to.t)) n++;
                press(to.t > f.t ? VirtualMouse.KEY_DOWN : VirtualMouse.KEY_UP, Math.min(n, 12), valid);
                try { Thread.sleep(walking()); } catch (InterruptedException e) { return DONE; }
                s = PointerWatch.screen();
                if (s == null || s.focused == null || !valid.getAsBoolean()) return DONE;
                f = s.focused;
            }
            if (!f.id.equals(to.id)) return DONE;       // never OK on another section
        }
        android.util.Log.i(Receiver.TAG, "pressing OK for a click on " + f.id);
        press(VirtualMouse.KEY_SELECT, 1, valid);
        return DONE;
    }
}
