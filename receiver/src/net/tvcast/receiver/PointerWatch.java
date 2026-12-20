package net.tvcast.receiver;

import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the system knows and apps normally do not: where the mouse pointer is, and which view has
 * focus. Read from the system's own dumps, which need permissions granted once over adb:
 * {@code pm grant net.tvcast.receiver android.permission.DUMP} (pointer: edge scrolling) and
 * {@code appops set net.tvcast.receiver GET_USAGE_STATS allow} (focus: the one-click fix).
 * Without them these return null and the remote simply works without those two extras.
 */
final class PointerWatch {
    // Per command: the input dump needs DUMP, the activity dump also needs usage access.
    private static final java.util.Set<String> denied = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    static boolean available() { return !denied.contains("input"); }

    static boolean focusAvailable() { return !denied.contains("activity"); }

    /** Pointer position in screen pixels, from the last mouse event the system dispatched. */
    static float[] pointer() {
        // Only the dispatcher's RecentQueue (oldest first): window queues further down hold stale events.
        String last = null;
        boolean recent = false;
        for (String l : run("dumpsys", "input")) {
            if (l.contains("RecentQueue:")) { recent = true; continue; }
            if (recent && !l.startsWith("    ")) break;
            if (recent && l.contains("MotionEvent(") && l.contains("source=0x00002002")) last = l;
        }
        if (last == null) return null;
        Matcher m = Pattern.compile("pointers=\\[0: \\(([-0-9.]+), ([-0-9.]+)\\)").matcher(last);
        return m.find() ? new float[] { Float.parseFloat(m.group(1)), Float.parseFloat(m.group(2)) } : null;
    }

    /** The focused view of the resumed activity: id ("Class{hash}"), activity and screen rect. */
    static final class Focus {
        final String id, activity;
        final int l, t, r, b;
        Focus(String id, String activity, int l, int t, int r, int b) {
            this.id = id; this.activity = activity; this.l = l; this.t = t; this.r = r; this.b = b;
        }
        boolean contains(float x, float y, int slack) { return x >= l - slack && x <= r + slack && y >= t - slack && y <= b + slack; }
    }

    private static final Pattern VIEW = Pattern.compile("^(\\s*)([\\w.$]+\\{[0-9a-f]+) [VIG.][F.]\\S* (\\S{8}) (-?\\d+),(-?\\d+)-(-?\\d+),(-?\\d+)");

    static Focus focus() {
        String activity = null, resumed = null;
        Focus found = null, inResumed = null;
        // Absolute left/top of the ancestors, by indentation depth.
        ArrayList<int[]> stack = new ArrayList<>();
        for (String l : run("dumpsys", "activity", "top")) {
            if (l.startsWith("  ACTIVITY ")) {
                if (resumed != null && inResumed == null) inResumed = found;
                activity = l.trim().split(" ")[1];
                found = null;
                stack.clear();
                continue;
            }
            if (l.contains("mResumed=true")) resumed = activity;
            Matcher m = VIEW.matcher(l);
            if (!m.find()) continue;
            int depth = m.group(1).length();
            while (!stack.isEmpty() && stack.get(stack.size() - 1)[0] >= depth) stack.remove(stack.size() - 1);
            int px = stack.isEmpty() ? 0 : stack.get(stack.size() - 1)[1], py = stack.isEmpty() ? 0 : stack.get(stack.size() - 1)[2];
            int x0 = px + Integer.parseInt(m.group(4)), y0 = py + Integer.parseInt(m.group(5));
            int x1 = px + Integer.parseInt(m.group(6)), y1 = py + Integer.parseInt(m.group(7));
            stack.add(new int[] { depth, x0, y0 });
            if (m.group(3).charAt(1) == 'F') found = new Focus(m.group(2) + "}", activity, x0, y0, x1, y1);
        }
        if (inResumed == null && resumed != null && resumed.equals(activity)) inResumed = found;
        return inResumed;
    }

    private static ArrayList<String> run(String... cmd) {
        ArrayList<String> out = new ArrayList<>();
        String key = cmd[1];
        if (denied.contains(key)) return out;
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()), 1 << 16)) {
                String l;
                while ((l = r.readLine()) != null) {
                    if (out.isEmpty() && l.startsWith("Permission Denial")) {
                        denied.add(key);
                        Log.i(Receiver.TAG, "dumpsys " + key + " refused, feature off: " + l);
                    }
                    out.add(l);
                }
            }
            p.waitFor();
        } catch (Exception e) {
            Log.w(Receiver.TAG, "dumpsys", e);
        }
        return denied.contains(key) ? new ArrayList<>() : out;
    }
}
