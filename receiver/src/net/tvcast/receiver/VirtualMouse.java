package net.tvcast.receiver;

import android.util.Log;

/**
 * A mouse that exists only in software: created through /dev/uinput, so Android shows its own
 * pointer and apps get ordinary mouse clicks and wheel scrolls, exactly as from a USB mouse.
 * Works on this TV because its firmware leaves /dev/uinput open to apps.
 */
final class VirtualMouse {
    static final int BTN_LEFT = 0x110, BTN_RIGHT = 0x111, BTN_MIDDLE = 0x112;
    static final int KEY_BACK = 158, KEY_HOMEPAGE = 172, KEY_VOLUMEUP = 115, KEY_VOLUMEDOWN = 114,
            KEY_MUTE = 113, KEY_PLAYPAUSE = 164,
            KEY_UP = 103, KEY_DOWN = 108, KEY_LEFT = 105, KEY_RIGHT = 106, KEY_SELECT = 353;
    static final int[] ALLOWED = { BTN_LEFT, BTN_RIGHT, BTN_MIDDLE, KEY_BACK, KEY_HOMEPAGE,
            KEY_VOLUMEUP, KEY_VOLUMEDOWN, KEY_MUTE, KEY_PLAYPAUSE,
            KEY_UP, KEY_DOWN, KEY_LEFT, KEY_RIGHT, KEY_SELECT };

    private static boolean loaded;
    static {
        try { System.loadLibrary("vmouse"); loaded = true; }
        catch (Throwable t) { Log.w(Receiver.TAG, "no vmouse library", t); }
    }

    private static native int open();
    private static native void close(int fd);
    private static native int report(int fd, int dx, int dy, int wheel, int hwheel, int key, int down);
    private static native int scrollAt(int fd, int dx, int dy, int wheel, int hwheel);

    private int fd = -1;
    private final boolean[] held = new boolean[ALLOWED.length];

    /** Creates the device; returns null and logs why if this TV does not allow it. */
    static VirtualMouse create() {
        if (!loaded) return null;
        int fd = open();
        if (fd < 0) { Log.w(Receiver.TAG, "uinput open failed, errno " + -fd); return null; }
        VirtualMouse m = new VirtualMouse();
        m.fd = fd;
        return m;
    }

    // The motion of the last HORIZON ms, to know how fast the pointer is going.
    private static final long HORIZON = 60_000_000L;
    private final long[] at = new long[64];
    private final float[] len = new float[64];
    private int n;
    private long last;
    private float restX, restY;
    private static final android.util.DisplayMetrics DM = android.content.res.Resources.getSystem().getDisplayMetrics();
    private static final int W = Math.max(DM.widthPixels, DM.heightPixels), H = Math.min(DM.widthPixels, DM.heightPixels);
    private float px = -1, py;      // where the pointer should be by our own count; -1 unknown

    /** The system told where the pointer really is. */
    synchronized void at(float x, float y) { px = x; py = y; }

    synchronized float[] position() { return px < 0 ? null : new float[] { px, py }; }

    /**
     * Moves by exactly this many pixels. Android speeds a mouse up by itself: ×1 below 500 px/s,
     * rising to ×3 at 3000 (its fixed VelocityControl), which on top of the phone's own curve threw
     * the pointer past its mark on every swing. So we send less, by just as much as it will add.
     */
    synchronized void move(int dx, int dy) {
        if (fd < 0 || (dx == 0 && dy == 0)) return;
        if (px >= 0) { px = Math.max(0, Math.min(W - 1, px + dx)); py = Math.max(0, Math.min(H - 1, py + dy)); }
        long now = System.nanoTime();
        // After a pause Android forgets the speed and leaves the first step alone. So do we.
        if (now - last > 40_000_000L) java.util.Arrays.fill(at, 0);
        last = now;
        int slot = n++ % at.length, oldest = slot;
        at[slot] = now;
        len[slot] = (float) Math.hypot(dx, dy);
        float sum = 0;
        for (int i = 0; i < at.length; i++) if (at[i] != 0 && now - at[i] <= HORIZON) {
            sum += len[i];
            if (at[i] < at[oldest]) oldest = i;
        }
        // The oldest report opens the window, its own length came before it.
        float v = oldest == slot ? 0 : (sum - len[oldest]) / Math.max(0.005f, (now - at[oldest]) / 1e9f);
        float k = 1;
        if (v > 500) {
            // Android: out = in * (1 + 2 * (in - 500) / 2500). Solved for in.
            float in = v >= 9000 ? v / 3 : (float) ((-0.6 + Math.sqrt(0.36 + 0.0032 * v)) / 0.0016);
            k = in / v;
        }
        float x = dx * k + restX, y = dy * k + restY;
        int ix = Math.round(x), iy = Math.round(y);
        restX = x - ix; restY = y - iy;
        if (ix != 0 || iy != 0) report(fd, ix, iy, 0, 0, 0, 0);
    }

    /** How long to wait before the next move, in ms: steps closer together would look like a mad dash. */
    synchronized long early() { return Math.max(0, 7 - (System.nanoTime() - last) / 1_000_000L); }

    synchronized void scroll(int v, int h) { if (fd >= 0 && (v != 0 || h != 0)) report(fd, 0, 0, v, h, 0, 0); }

    /**
     * Scrolls as if the pointer stood (dx, dy) further in, then puts it straight back. Used at the
     * screen edge: the edge pixel is often a side menu, while the list to scroll lies just inside.
     * The return trip overshoots on purpose; the screen border stops the pointer where it was.
     */
    synchronized void scrollFrom(int dx, int dy, int v, int h) {
        if (fd >= 0) scrollAt(fd, dx, dy, v, h);
    }

    synchronized void key(int code, boolean down) {
        if (fd < 0) return;
        for (int i = 0; i < ALLOWED.length; i++) if (ALLOWED[i] == code) {
            held[i] = down;
            report(fd, 0, 0, 0, 0, code, down ? 1 : 0);
            return;
        }
    }

    /** Lets go of anything still pressed (the phone vanished mid-drag). */
    synchronized void releaseAll() {
        if (fd < 0) return;
        for (int i = 0; i < ALLOWED.length; i++) if (held[i]) { held[i] = false; report(fd, 0, 0, 0, 0, ALLOWED[i], 0); }
    }
}
