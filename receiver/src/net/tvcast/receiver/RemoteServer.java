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
 *   4 PING    nothing, every 2 s; keeps the connection known to be alive
 * The TV sends single bytes: 1 or 0 on connect (can it show a pointer), 2 when another phone took over.
 * The newest phone wins: a second connection replaces the first. No auth (home network only).
 */
final class RemoteServer {
    static final int PORT = 7879;
    private static RemoteServer instance;
    private Thread thread;
    private Socket current;
    private Highlight highlight;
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

    synchronized void start(android.content.Context c) {
        if (thread != null) return;
        highlight = new Highlight(c);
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
                        if (current != null) {
                            try { current.getOutputStream().write(2); } catch (IOException ignored) { }
                            try { current.close(); } catch (IOException ignored) { }
                        }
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
        EdgeScroller edges = mouse != null ? new EdgeScroller(mouse, highlight) : null;
        EdgeScroller.Before before = null;
        long clickDown = 0;
        float slipX = 0, slipY = 0;     // travel while the button is down
        try {
            // A phone that left the Wi-Fi says nothing: let go of whatever it was holding down.
            s.setSoTimeout(6000);
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 512));
            // First byte back tells the phone whether this TV can show a pointer at all.
            s.getOutputStream().write(mouse != null ? 1 : 0);
            if (mouse == null) return;
            PointerWatch.retry();
            Log.i(Receiver.TAG, "remote from " + s.getInetAddress().getHostAddress());
            while (true) {
                int type = in.readUnsignedByte(), arg = in.readUnsignedByte();
                int x = in.readShort(), y = in.readShort();
                if (type == 1) {
                    // Wi-Fi delivers in bursts. As one step, a burst does not look like a mad dash,
                    // which Android would speed up threefold.
                    long early = mouse.early();
                    if (early > 0) Thread.sleep(early);
                    while (in.available() >= 6) {
                        in.mark(6);
                        if (in.readUnsignedByte() != 1) { in.reset(); break; }
                        in.readUnsignedByte();
                        x += in.readShort(); y += in.readShort();
                    }
                    mouse.move(x, y);
                    edges.moved(x, y);
                    slipX += x; slipY += y;
                } else if (type == 2) {
                    edges.scrolled();
                    mouse.scroll(y, x);
                } else if (type == 3) {
                    boolean down = arg != 0;
                    Log.i(Receiver.TAG, "remote key " + x + (down ? " down" : " up"));
                    if (x == VirtualMouse.BTN_LEFT) {
                        edges.button(down);
                        if (down) {
                            // Remember what was selected: some TV apps only select a tile on the
                            // first click. Usually known already, if the selection has caught up.
                            before = edges.beforeClick();
                            clickDown = android.os.SystemClock.uptimeMillis();
                            slipX = slipY = 0;
                        }
                    } else if (x != VirtualMouse.KEY_VOLUMEUP && x != VirtualMouse.KEY_VOLUMEDOWN && x != VirtualMouse.KEY_MUTE) {
                        edges.arrow();
                    }
                    mouse.key(x, down);
                    if (x == VirtualMouse.BTN_LEFT && !down) {
                        if (before != null && Math.hypot(slipX, slipY) < 24 &&   // a hand slips a little
                                 android.os.SystemClock.uptimeMillis() - clickDown < 400) edges.clicked(before);
                        before = null;
                    }
                }
            }
        } catch (IOException | InterruptedException e) {
            // phone closed the remote, went to sleep or left the Wi-Fi
        } finally {
            if (edges != null) edges.shutdown();
            if (mouse != null) mouse.releaseAll();
            try { s.close(); } catch (IOException ignored) { }
            synchronized (this) { if (current == s) current = null; }
        }
    }
}
