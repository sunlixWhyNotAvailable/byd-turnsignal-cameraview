package com.byd.extend;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A replacement can keep a session alive while preparing, but cannot trigger a switch. */
final class ClusterSession {
    static final int NONE = 0, FULL = 4;
    private static final int SHOW = ClusterProjection.SHOW, PARTIAL = ClusterProjection.PARTIAL,
            END = ClusterProjection.END;
    private final Map<Object, Boolean> layers = new ConcurrentHashMap<>();
    final boolean alternative, restore;
    int initial;
    int acquired;
    boolean attempted;
    /** BYD HUD: "already full" leaves the mode to HUD, "taken" makes Extend release HUD's projection. */
    boolean kept, taken;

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

    int begin(boolean serviceAvailable, int container) {
        if (attempted || !visible()) return NONE;
        attempted = true;
        return start(serviceAvailable, container);
    }

    private int start(boolean serviceAvailable, int container) {
        if (container == SHOW) return NONE; // HUD already shows the whole display
        // 16 replaces 17, while the stock full mode may stay hidden under it.
        if (container == PARTIAL || acquired == PARTIAL) return serviceAvailable ? SHOW : FULL;
        if (initial == FULL) return NONE;
        return alternative && serviceAvailable ? SHOW : FULL;
    }

    /** A late HUD command may cover the mode Extend has already selected. */
    int again(boolean serviceAvailable, int container, int nativeMode) {
        if (taken || !visible()) return NONE;
        if (nativeMode != NONE) initial = nativeMode;
        if (container == SHOW) {
            if (acquired == SHOW) acquired = NONE; // it belongs to HUD now
            return NONE;
        }
        if (container == NONE && acquired == SHOW) return SHOW;
        if (container == NONE && acquired == FULL)
            return nativeMode != NONE && nativeMode != FULL ? FULL : NONE;
        return start(serviceAvailable, container);
    }

    boolean fallback(int operation, boolean indeterminate) {
        return operation == SHOW && !indeterminate && visible() && acquired != SHOW;
    }

    boolean projection() { return taken || acquired == SHOW || acquired == PARTIAL; }

    /** While HUD needs the display it restores its own mode, so Extend only removes its projection. */
    int[] end(int need, int method, int current) {
        if (need == NONE) return finish(current);
        if (kept || acquired == SHOW && need >= 3 && method == DashboardLink.METHOD_CONTAINER)
            return new int[0];
        return projection() ? new int[]{END} : new int[0];
    }

    int[] finish(int current) {
        boolean own = projection();
        if (!own && acquired != FULL) return new int[0];
        // Never take over another confirmed selection. The stock mode can remain
        // unchanged underneath an AutoContainer projection.
        boolean changed = current != NONE && current != FULL && current != initial;
        if (changed) return own ? new int[]{END} : new int[0];
        // LauncherMap applies an accepted mode later, so a readback equal to initial can still be old.
        if (!restore || initial == NONE || initial == FULL)
            return own ? new int[]{END} : new int[0];
        if (initial == 2) return own ? new int[]{END, 1, 2} : new int[]{1, 2};
        return own ? new int[]{END, initial} : new int[]{initial};
    }

    /** Only one command is likely to get through at vehicle OFF. A lone 1 would lose the TBT card. */
    int[] atPowerOff(int current) {
        int[] steps = finish(current);
        if (steps.length < 2) return steps;
        return new int[]{steps[projection() ? 0 : steps.length - 1]};
    }
}
