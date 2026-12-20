package net.tvcast.receiver;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * The phone-as-a-mouse channel: a separate port from the picture (7878), so using the phone as a
 * remote never interrupts a cast and never opens the cast screen.
 *
 * Wire format: fixed 6-byte messages, big-endian: [type u8][arg u8][x i16][y i16]
 *   1 MOVE    x, y = relative pointer motion in pixels
 *   2 SCROLL  x = horizontal, y = vertical wheel notches (positive = up/right)
 *   3 KEY     x = Linux key code (BTN_LEFT, KEY_BACK, KEY_UP…, KEY_SELECT), arg = 1 down / 0 up
 *   4 PING    nothing; keeps the connection known to be alive
 * The newest phone wins: a second connection replaces the first. No auth (home network only).
 */
final class RemoteServer {
    static final int PORT = 7879;
    private static RemoteServer instance;
    private Thread thread;
    private Socket current;
    // Made once and kept: adding or removing an input device makes Android re-read its
    // configuration, and a device that just appeared drops the first events sent to it.
    // An idle pointer fades away by itself after a few seconds.
    private VirtualMouse mouse;
    private boolean triedMouse;

    private synchronized VirtualMouse mouse() {
        if (!triedMouse) { triedMouse = true; mouse = VirtualMouse.create(); }
        return mouse;
    }

    static synchronized RemoteServer get() {
        if (instance == null) instance = new RemoteServer();
        return instance;
    }

    synchronized void start() {
        if (thread != null) return;
        thread = new Thread(this::serve, "tvcast-remote");
        thread.setDaemon(true);
        thread.start();
    }

    private void serve() {
        // Make the device now, not on the first connection: Android drops the first events sent to
        // an input device that has only just appeared, which used to eat the first tap.
        mouse();
        while (true) {
            try (ServerSocket server = new ServerSocket(PORT)) {
                while (true) {
                    Socket s = server.accept();
                    s.setTcpNoDelay(true);
                    synchronized (this) {
                        if (current != null) try { current.close(); } catch (IOException ignored) { }
                        current = s;
                    }
                    new Thread(() -> session(s), "tvcast-remote-session").start();
                }
            } catch (IOException e) {
                Log.w(Receiver.TAG, "remote server", e);
                try { Thread.sleep(2000); } catch (InterruptedException ie) { return; }
            }
        }
    }

    private void session(Socket s) {
        VirtualMouse mouse = mouse();
        EdgeScroller edges = mouse != null ? new EdgeScroller(mouse) : null;
        PointerWatch.Focus before = null;
        long clickDown = 0;
        boolean movedSinceDown = false;
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 512));
            // First byte back tells the phone whether this TV can show a pointer at all.
            s.getOutputStream().write(mouse != null ? 1 : 0);
            if (mouse == null) return;
            Log.i(Receiver.TAG, "remote from " + s.getInetAddress().getHostAddress());
            while (true) {
                int type = in.readUnsignedByte(), arg = in.readUnsignedByte();
                int x = in.readShort(), y = in.readShort();
                if (type == 1) {
                    mouse.move(x, y);
                    edges.moved(x, y);
                    movedSinceDown = true;
                } else if (type == 2) {
                    edges.stop();
                    mouse.scroll(y, x);
                } else if (type == 3) {
                    edges.stop();
                    boolean down = arg != 0;
                    Log.i(Receiver.TAG, "remote key " + x + (down ? " down" : " up"));
                    if (x == VirtualMouse.BTN_LEFT && down) {
                        // Remember what had focus: some TV apps (the Yandex home screen) only
                        // focus a tile on the first click. See fixFocusOnlyClick.
                        before = PointerWatch.focusAvailable() ? PointerWatch.focus() : null;
                        clickDown = android.os.SystemClock.uptimeMillis();
                        movedSinceDown = false;
                    }
                    mouse.key(x, down);
                    if (x == VirtualMouse.BTN_LEFT && !down && before != null && !movedSinceDown
                            && android.os.SystemClock.uptimeMillis() - clickDown < 400) {
                        final PointerWatch.Focus was = before;
                        edges.executor().schedule(() -> fixFocusOnlyClick(mouse, was), 200, java.util.concurrent.TimeUnit.MILLISECONDS);
                    }
                    if (x == VirtualMouse.BTN_LEFT && !down) before = null;
                }
            }
        } catch (IOException e) {
            // phone closed the remote, went to sleep or left the Wi-Fi
        } finally {
            if (edges != null) edges.shutdown();
            if (mouse != null) mouse.releaseAll();
            try { s.close(); } catch (IOException ignored) { }
            synchronized (this) { if (current == s) current = null; }
        }
    }

    /**
     * A click on a view that wants focus first (focusableInTouchMode) only focuses it; a mouse user
     * then has to click twice. If our click moved focus onto the view under the pointer and the
     * screen stayed, press OK once: that is what the click meant.
     */
    private static void fixFocusOnlyClick(VirtualMouse mouse, PointerWatch.Focus before) {
        PointerWatch.Focus after = PointerWatch.focus();
        float[] p = PointerWatch.pointer();
        if (after == null || p == null || after.id.equals(before.id) || !after.activity.equals(before.activity)) return;
        if (!after.contains(p[0], p[1], 12)) return;
        Log.i(Receiver.TAG, "click only focused " + after.id + ": pressing OK");
        mouse.key(VirtualMouse.KEY_SELECT, true);
        mouse.key(VirtualMouse.KEY_SELECT, false);
    }
}
