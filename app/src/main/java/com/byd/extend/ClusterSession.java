package com.byd.extend;

import java.util.HashMap;
import java.util.Map;

/** A replacement can keep a session alive while preparing, but cannot trigger a switch. */
final class ClusterSession {
    static final int NONE = 0, FULL = 4;
    private final Map<Object, Boolean> layers = new HashMap<>();
    final boolean alternative, restore;
    int initial;
    int acquired;
    boolean attempted;

    ClusterSession(boolean alternative, boolean restore) {
        this.alternative = alternative;
        this.restore = restore;
    }

    static boolean eligible(boolean general, boolean reverseOnly, boolean reverse) {
        return general || (reverseOnly && reverse);
    }

    void prepare(Object key) { layers.putIfAbsent(key, false); }
    boolean tracks(Object key) { return layers.containsKey(key); }
    boolean shown(Object key) { return Boolean.FALSE.equals(layers.replace(key, true)); }
    boolean remove(Object key) { return layers.remove(key) != null; }
    boolean empty() { return layers.isEmpty(); }
    void clear() { layers.clear(); }
    boolean visible() { return layers.containsValue(true); }

    int begin(boolean serviceAvailable) {
        if (attempted || !visible()) return NONE;
        attempted = true;
        if (initial == FULL) return NONE;
        return alternative && serviceAvailable ? ClusterProjection.SHOW : FULL;
    }

    boolean fallback(int operation, boolean indeterminate) {
        return operation == ClusterProjection.SHOW && !indeterminate && visible();
    }

    int[] finish(int current) {
        boolean own = acquired == ClusterProjection.SHOW;
        if (!own && acquired != FULL) return new int[0];
        // Never take over another confirmed selection. The stock mode can remain
        // unchanged underneath an AutoContainer projection.
        boolean changed = current != NONE && current != FULL && current != initial;
        if (changed) return own ? new int[]{ClusterProjection.END} : new int[0];
        // LauncherMap applies an accepted mode later, so a readback equal to initial can still be old.
        if (!restore || initial == NONE || initial == FULL)
            return own ? new int[]{ClusterProjection.END} : new int[0];
        if (initial == 2) return own ? new int[]{ClusterProjection.END, 1, 2} : new int[]{1, 2};
        return own ? new int[]{ClusterProjection.END, initial} : new int[]{initial};
    }

    /** Only one command is likely to get through at vehicle OFF. A lone 1 would lose the TBT card. */
    int[] atPowerOff(int current) {
        int[] steps = finish(current);
        if (steps.length < 2) return steps;
        return new int[]{steps[acquired == ClusterProjection.SHOW ? 0 : steps.length - 1]};
    }
}
