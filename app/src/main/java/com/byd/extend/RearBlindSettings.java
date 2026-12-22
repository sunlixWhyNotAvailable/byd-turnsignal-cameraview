package com.byd.extend;

import android.content.SharedPreferences;

public final class RearBlindSettings {
    public static final int OFF = 0, ALWAYS = 1, WITH_OBJECT = 2;
    static final String AUTO = "camera_rear_bsd_auto_enabled";
    static final String HOLD = "camera_rear_bsd_hold_seconds";
    public static final int DEFAULT_HOLD = 1, MAX_HOLD = 5;

    private RearBlindSettings() {}

    // The original switches remain the stored turn mode, including a dormant filter when off.
    static int turnMode(SharedPreferences prefs) {
        if (!prefs.getBoolean(BlindSpotOverlayController.PREF_ENABLED, false)) return OFF;
        return prefs.getBoolean(BlindSpotOverlayController.PREF_REAR_BSD_ONLY, false)
                ? WITH_OBJECT : ALWAYS;
    }

    static boolean autoShow(SharedPreferences prefs) {
        return prefs.getBoolean(AUTO, false) && turnMode(prefs) != WITH_OBJECT;
    }

    static boolean enabled(SharedPreferences prefs) {
        return prefs.getBoolean(BlindSpotOverlayController.PREF_ENABLED, false)
                || prefs.getBoolean(AUTO, false);
    }

    static int holdSeconds(SharedPreferences prefs) {
        return Math.max(0, Math.min(MAX_HOLD, prefs.getInt(HOLD, DEFAULT_HOLD)));
    }

    static void setTurnMode(SharedPreferences prefs, int mode) {
        if (mode < OFF || mode > WITH_OBJECT || mode == WITH_OBJECT && autoShow(prefs)) return;
        prefs.edit().putBoolean(BlindSpotOverlayController.PREF_ENABLED, mode != OFF)
                .putBoolean(BlindSpotOverlayController.PREF_REAR_BSD_ONLY, mode == WITH_OBJECT)
                .apply();
    }

    static void setAutoShow(SharedPreferences prefs, boolean enabled) {
        if (enabled && turnMode(prefs) == WITH_OBJECT) return;
        prefs.edit().putBoolean(AUTO, enabled).apply();
    }
}
