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

    synchronized void move(int dx, int dy) { if (fd >= 0 && (dx != 0 || dy != 0)) report(fd, dx, dy, 0, 0, 0, 0); }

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
