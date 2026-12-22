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
 * {@code pm grant net.tvcast.receiver android.permission.DUMP} (pointer, edge scrolling) and
 * {@code appops set net.tvcast.receiver GET_USAGE_STATS allow} (what is selected and where: the selection that follows the pointer).
 * Without them these return null and the remote simply works without those two extras.
 */
final class PointerWatch {
    // Per command: the input dump needs DUMP, the activity dump also needs usage access.
    private static final java.util.Set<String> denied = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /** Permissions may have been granted since. */
    static void retry() { denied.clear(); }

    static boolean available() { return !denied.contains("input"); }

    static boolean focusAvailable() { return !denied.contains("activity"); }

    private static final Pattern FRAME = Pattern.compile("frame=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]");
    private static volatile boolean covered;

    /**
     * A dialog or the on-screen keyboard was in front when pointer() last looked: the arrows go to
     * it, while screen() still describes the page behind.
     */
    static boolean covered() { return covered; }

    /** Pointer position in screen pixels, from the last mouse event the system dispatched. */
    static float[] pointer() {
        // Only the dispatcher's RecentQueue (oldest first): window queues further down hold stale events.
        String last = null;
        boolean recent = false;
        boolean over = false;
        android.util.DisplayMetrics dm = android.content.res.Resources.getSystem().getDisplayMetrics();
        for (String l : run("input")) {
            if (l.contains("at time of last ANR")) break;     // an old snapshot follows, windows and all
            // "0: name='Window{…}', …, visible=true, …, hasFocus=true, …, frame=[0,0][1920,1080], …"
            if (l.contains("name='Window{") && l.contains("visible=true")) {
                if (l.contains("InputMethod")) over = true;
                boolean focus = l.contains("hasFocus=true");
                if (focus && l.contains("type=0x") && !l.contains("type=0x00000001,")) over = true;    // not an app's main window
                Matcher f = focus ? FRAME.matcher(l) : null;
                if (f != null && f.find() && (Integer.parseInt(f.group(3)) - Integer.parseInt(f.group(1)) < dm.widthPixels * 9 / 10
                        || Integer.parseInt(f.group(4)) - Integer.parseInt(f.group(2)) < dm.heightPixels * 9 / 10)) over = true;
            }
            if (l.contains("RecentQueue:")) { recent = true; continue; }
            if (recent && !l.startsWith("    ")) break;
            if (recent && l.contains("MotionEvent(") && l.contains("source=0x00002002")) last = l;
        }
        covered = over;
        if (last == null) return null;
        Matcher m = Pattern.compile("pointers=\\[0: \\(([-0-9.]+), ([-0-9.]+)\\)").matcher(last);
        return m.find() ? new float[] { Float.parseFloat(m.group(1)), Float.parseFloat(m.group(2)) } : null;
    }

    /** Something on screen that can be selected, in screen pixels. */
    static final class Item {
        final String id, activity;
        final int l, t, r, b;
        final boolean focused;
        final Item list;            // the scrolling list it sits in, or null
        final boolean isList;
        final int depth;
        int[] art;                  // the picture of a tile, without its caption: l, t, r, b; or null
        final boolean shifted;      // inside a scroll view, whose offset the dump leaves out: may be elsewhere
        Item(String id, String activity, int l, int t, int r, int b, boolean focused, Item list, boolean isList, int depth, boolean shifted) {
            this.id = id; this.activity = activity; this.l = l; this.t = t; this.r = r; this.b = b;
            this.focused = focused; this.list = list; this.isList = isList; this.depth = depth; this.shifted = shifted;
        }
        boolean contains(float x, float y, int slack) { return x >= l - slack && x <= r + slack && y >= t - slack && y <= b + slack; }
        boolean holds(Item o) { return l <= o.l && t <= o.t && r >= o.r && b >= o.b; }
        boolean besides(Item o) { return Math.min(b, o.b) - Math.max(t, o.t) > Math.min(b - t, o.b - o.t) / 2; }
        /** Beside each other by both their heights: a button overlapping a taller tile's top is above it. */
        boolean level(Item o) { return Math.min(b, o.b) - Math.max(t, o.t) > Math.max(b - t, o.b - o.t) / 2; }
        boolean sameList(Item o) { return list != null && o.list != null && list.id.equals(o.list.id); }
    }

    /** What the resumed activity shows: its selectable items in drawing order, and the selected one. */
    static final class Screen {
        final ArrayList<Item> items = new ArrayList<>();
        Item focused;
    }

    private static final Pattern VIEW = Pattern.compile("^(\\s*)([\\w.$]+\\{[0-9a-f]+) ([VIG.])([F.])\\S* (\\S{8}) (-?\\d+),(-?\\d+)-(-?\\d+),(-?\\d+)");
    private static final Pattern LIST = Pattern.compile("RecyclerView|GridView|ListView");

    private static final Pattern SCROLLED = Pattern.compile("ScrollView|ViewPager");

    /** Null when it cannot be read. Takes ~50 ms on the TV this was made for. */
    static Screen screen() {
        String activity = null;
        boolean resumed = false;
        Screen s = null, found = null;
        // The ancestors of the current line, by indentation; null marks an invisible one.
        ArrayList<Item> stack = new ArrayList<>();
        ArrayList<Integer> depths = new ArrayList<>();
        for (String line : run("activity", "top")) {
            if (line.startsWith("  ACTIVITY ")) {
                if (resumed && s != null) found = s;
                activity = line.trim().split(" ")[1];
                resumed = false;
                s = new Screen();
                stack.clear(); depths.clear();
                continue;
            }
            if (s == null) continue;
            if (line.contains("mResumed=true")) resumed = true;
            Matcher m = VIEW.matcher(line);
            if (!m.find()) continue;
            int depth = m.group(1).length();
            while (!depths.isEmpty() && depths.get(depths.size() - 1) >= depth) { depths.remove(depths.size() - 1); stack.remove(stack.size() - 1); }
            Item up = stack.isEmpty() ? null : stack.get(stack.size() - 1);
            depths.add(depth);
            if (!m.group(3).equals("V") || (!stack.isEmpty() && up == null)) { stack.add(null); continue; }
            int px = up == null ? 0 : up.l, py = up == null ? 0 : up.t;
            String id = m.group(2) + "}";
            // The Yandex launcher draws the row under its big banner lower than it lays it out, which
            // the dump does not tell: the only row that rests here (at 1080p; others at 78 and 838).
            if (py == 0 && m.group(7).equals("424") && m.group(9).equals("838") && id.contains("RowContainerView") && activity.startsWith("com.yandex.tv.home/")) py = 125;
            Item it = new Item(id, activity, px + Integer.parseInt(m.group(6)), py + Integer.parseInt(m.group(7)),
                    px + Integer.parseInt(m.group(8)), py + Integer.parseInt(m.group(9)), m.group(5).charAt(1) == 'F',
                    up == null ? null : up.isList ? up : up.list, LIST.matcher(id).find(), depth,
                    up != null && (up.shifted || SCROLLED.matcher(up.id).find()));
            stack.add(it);
            if (up != null && up.art == null && line.contains(":id/card_image}")) up.art = new int[] { it.l, it.t, it.r, it.b };
            if (m.group(4).equals("F")) s.items.add(it);
            if (it.focused) s.focused = it;
        }
        return resumed ? s : found;
    }

    /** Asks a system service for its dump directly: starting a dumpsys process costs as much again. */
    private static ArrayList<String> run(String service, String... args) {
        ArrayList<String> out = new ArrayList<>();
        if (denied.contains(service)) return out;
        try {
            android.os.IBinder b = (android.os.IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, service);
            android.os.ParcelFileDescriptor[] pipe = android.os.ParcelFileDescriptor.createPipe();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    new android.os.ParcelFileDescriptor.AutoCloseInputStream(pipe[0])), 1 << 16)) {
                try { b.dumpAsync(pipe[1].getFileDescriptor(), args); } finally { pipe[1].close(); }
                String l;
                while ((l = r.readLine()) != null) {
                    if (out.isEmpty() && l.startsWith("Permission Denial")) {
                        denied.add(service);
                        Log.i(Receiver.TAG, service + " dump refused, feature off: " + l);
                        return new ArrayList<>();
                    }
                    out.add(l);
                }
            }
        } catch (Exception e) {
            Log.w(Receiver.TAG, service + " dump", e);
        }
        return out;
    }
}
