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
 *   3 KEY     x = Linux key code (BTN_LEFT, KEY_BACK…), arg = 1 down / 0 up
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
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 512));
            // First byte back tells the phone whether this TV can show a pointer at all.
            s.getOutputStream().write(mouse != null ? 1 : 0);
            if (mouse == null) return;
            Log.i(Receiver.TAG, "remote from " + s.getInetAddress().getHostAddress());
            while (true) {
                int type = in.readUnsignedByte(), arg = in.readUnsignedByte();
                int x = in.readShort(), y = in.readShort();
                if (type == 1) mouse.move(x, y);
                else if (type == 2) mouse.scroll(y, x);
                else if (type == 3) mouse.key(x, arg != 0);
            }
        } catch (IOException e) {
            // phone closed the remote, went to sleep or left the Wi-Fi
        } finally {
            if (mouse != null) mouse.releaseAll();
            try { s.close(); } catch (IOException ignored) { }
            synchronized (this) { if (current == s) current = null; }
        }
    }
}
