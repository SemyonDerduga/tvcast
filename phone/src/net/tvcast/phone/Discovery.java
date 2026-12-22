package net.tvcast.phone;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.net.Inet4Address;
import java.net.InetAddress;

/** Finds the TV's receiver on the local network (Bonjour/NSD service "_tvcast._tcp"). */
final class Discovery {
    interface Callback { void onFound(String name, String host); }

    private static final String TAG = "tvcast";
    private final NsdManager nsd;
    private final WifiManager.MulticastLock lock;
    private final Handler main = new Handler(Looper.getMainLooper());
    private NsdManager.DiscoveryListener listener;
    // Main thread only. Android resolves one service at a time and announces each only once, so the
    // ones found meanwhile wait here. `run` tells late answers of a stopped search from current ones.
    private final java.util.ArrayDeque<NsdServiceInfo> found = new java.util.ArrayDeque<>();
    private boolean resolving;
    private int run;

    Discovery(Context ctx) {
        nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        lock = wm.createMulticastLock("tvcast");
        lock.setReferenceCounted(false);
    }

    /** Main thread. */
    void start(final Callback cb) {
        stop();
        final int me = run;
        lock.acquire();
        listener = new NsdManager.DiscoveryListener() {
            public void onStartDiscoveryFailed(String t, int e) { Log.w(TAG, "discovery failed " + e); }
            public void onStopDiscoveryFailed(String t, int e) { }
            public void onDiscoveryStarted(String t) { }
            public void onDiscoveryStopped(String t) { }
            public void onServiceLost(NsdServiceInfo i) { }
            public void onServiceFound(NsdServiceInfo i) {
                main.post(() -> { if (run == me) { found.add(i); next(me, cb, 3); } });
            }
        };
        try {
            nsd.discoverServices("_tvcast._tcp", NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (Exception e) {
            Log.w(TAG, "discover", e);
            listener = null;
        }
    }

    private void next(int me, Callback cb, int tries) {
        if (run != me || resolving || found.isEmpty()) return;
        resolving = true;
        nsd.resolveService(found.peek(), new NsdManager.ResolveListener() {
            public void onResolveFailed(NsdServiceInfo s, int e) {
                main.postDelayed(() -> {
                    if (run != me) return;
                    resolving = false;
                    if (tries <= 1) found.poll();
                    next(me, cb, tries <= 1 ? 3 : tries - 1);
                }, 400);
            }
            public void onServiceResolved(NsdServiceInfo s) {
                InetAddress a = s.getHost();
                main.post(() -> {
                    if (run != me) return;
                    resolving = false;
                    found.poll();
                    if (a instanceof Inet4Address) cb.onFound(s.getServiceName(), a.getHostAddress());
                    if (run == me) next(me, cb, 3);
                });
            }
        });
    }

    void stop() {
        run++;
        found.clear();
        resolving = false;
        if (listener != null) {
            try { nsd.stopServiceDiscovery(listener); } catch (Exception ignored) { }
            listener = null;
        }
        if (lock.isHeld()) lock.release();
    }
}
