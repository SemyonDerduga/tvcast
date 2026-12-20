package net.tvcast.phone;

import android.os.SystemClock;
import android.util.Log;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayDeque;

/**
 * Sends mouse input to the TV app's remote port (7879). Motion is accumulated and flushed in one
 * message as soon as the socket is free, so a slow Wi-Fi moment never builds a queue of old moves:
 * the pointer jumps to where it should be instead of replaying the past.
 */
final class RemoteLink {
    static final int PORT = 7879;
    static final int BTN_LEFT = 0x110, BTN_RIGHT = 0x111, KEY_BACK = 158, KEY_HOMEPAGE = 172,
            KEY_VOLUMEUP = 115, KEY_VOLUMEDOWN = 114, KEY_PLAYPAUSE = 164,
            KEY_UP = 103, KEY_DOWN = 108, KEY_LEFT = 105, KEY_RIGHT = 106, KEY_SELECT = 353;

    interface Listener { void onState(int state); }
    static final int CONNECTING = 0, READY = 1, UNSUPPORTED = 2, OFFLINE = 3;

    private final String host;
    private final Listener listener;
    private final Object lock = new Object();
    private float dx, dy;                       // pixels not sent yet (sub-pixel remainder kept)
    private int scrollV, scrollH;
    private final ArrayDeque<int[]> keys = new ArrayDeque<>();
    private volatile boolean running = true;
    private volatile int state = CONNECTING;
    private Thread thread;
    private Socket socket;

    RemoteLink(String host, Listener listener) {
        this.host = host;
        this.listener = listener;
        thread = new Thread(this::run, "tvcast-remote");
        thread.start();
    }

    int state() { return state; }

    void move(float x, float y) {
        synchronized (lock) { dx += x; dy += y; lock.notify(); }
    }

    void scroll(int v, int h) {
        synchronized (lock) { scrollV += v; scrollH += h; lock.notify(); }
    }

    void key(int code, boolean down) {
        synchronized (lock) { keys.add(new int[] { code, down ? 1 : 0 }); lock.notify(); }
    }

    void click(int code) { key(code, true); key(code, false); }

    void close() {
        running = false;
        synchronized (lock) { lock.notify(); }
        Socket s = socket;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
    }

    private void set(int s) {
        if (state == s) return;
        state = s;
        listener.onState(s);
    }

    private void run() {
        while (running) {
            try (Socket s = new Socket()) {
                socket = s;
                s.setTcpNoDelay(true);
                s.connect(new InetSocketAddress(host, PORT), 2500);
                InputStream in = s.getInputStream();
                s.setSoTimeout(3000);
                int ok = in.read();
                if (ok != 1) { set(ok == 0 ? UNSUPPORTED : OFFLINE); sleep(ok == 0 ? 10000 : 1500); continue; }
                s.setSoTimeout(0);
                synchronized (lock) { dx = dy = 0; scrollV = scrollH = 0; keys.clear(); }
                set(READY);
                pump(new DataOutputStream(s.getOutputStream()));
            } catch (IOException e) {
                Log.i("tvcast", "remote link: " + e);
            }
            if (!running) break;
            set(OFFLINE);
            sleep(1200);
            if (running) set(CONNECTING);
        }
    }

    private void pump(DataOutputStream out) throws IOException {
        byte[] buf = new byte[6 * 64];
        long lastSend = SystemClock.uptimeMillis();
        while (running) {
            int n = 0;
            synchronized (lock) {
                while (running && Math.abs(dx) < 1 && Math.abs(dy) < 1 && scrollV == 0 && scrollH == 0 && keys.isEmpty()) {
                    long idle = SystemClock.uptimeMillis() - lastSend;
                    if (idle >= 2000) break;
                    try { lock.wait(2000 - idle); } catch (InterruptedException e) { return; }
                }
                int ix = clamp((int) dx), iy = clamp((int) dy);
                if (ix != 0 || iy != 0) { n = put(buf, n, 1, 0, ix, iy); dx -= ix; dy -= iy; }
                if (scrollV != 0 || scrollH != 0) { n = put(buf, n, 2, 0, scrollH, scrollV); scrollV = scrollH = 0; }
                while (!keys.isEmpty() && n < buf.length - 6) { int[] k = keys.poll(); n = put(buf, n, 3, k[1], k[0], 0); }
                if (n == 0) n = put(buf, n, 4, 0, 0, 0);   // ping: notices a TV that went away
            }
            out.write(buf, 0, n);
            out.flush();
            lastSend = SystemClock.uptimeMillis();
        }
    }

    private static int clamp(int v) { return Math.max(-30000, Math.min(30000, v)); }

    private static int put(byte[] b, int i, int type, int arg, int x, int y) {
        b[i] = (byte) type; b[i + 1] = (byte) arg;
        b[i + 2] = (byte) (x >> 8); b[i + 3] = (byte) x;
        b[i + 4] = (byte) (y >> 8); b[i + 5] = (byte) y;
        return i + 6;
    }

    private void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { } }
}
