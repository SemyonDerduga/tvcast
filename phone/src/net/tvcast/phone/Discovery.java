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
    private boolean resolving;

    Discovery(Context ctx) {
        nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        lock = wm.createMulticastLock("tvcast");
        lock.setReferenceCounted(false);
    }

    void start(final Callback cb) {
        stop();
        lock.acquire();
        listener = new NsdManager.DiscoveryListener() {
            public void onStartDiscoveryFailed(String t, int e) { Log.w(TAG, "discovery failed " + e); }
            public void onStopDiscoveryFailed(String t, int e) { }
            public void onDiscoveryStarted(String t) { }
            public void onDiscoveryStopped(String t) { }
            public void onServiceLost(NsdServiceInfo i) { }
            public void onServiceFound(NsdServiceInfo i) {
                if (resolving) return;
                resolving = true;
                nsd.resolveService(i, new NsdManager.ResolveListener() {
                    public void onResolveFailed(NsdServiceInfo s, int e) { resolving = false; }
                    public void onServiceResolved(NsdServiceInfo s) {
                        resolving = false;
                        InetAddress a = s.getHost();
                        if (a == null || !(a instanceof Inet4Address)) return;
                        final String name = s.getServiceName(), host = a.getHostAddress();
                        main.post(() -> cb.onFound(name, host));
                    }
                });
            }
        };
        try {
            nsd.discoverServices("_tvcast._tcp", NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (Exception e) {
            Log.w(TAG, "discover", e);
            listener = null;
        }
    }

    void stop() {
        if (listener != null) {
            try { nsd.stopServiceDiscovery(listener); } catch (Exception ignored) { }
            listener = null;
        }
        if (lock.isHeld()) lock.release();
    }
}
