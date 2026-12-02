package com.byd.extend;

import android.content.SharedPreferences;

/** Selected recording mode; eligibility and camera readiness remain separate. */
public final class MotionRecordingMode {
    public static final int OFF = 0, ONCE = 1, ALWAYS = 2;
    public static final String KEY = "recordingMode", REVISION = "recordingRevision";
    private MotionRecordingMode() { }

    public static int validate(int mode) {
        if (mode < OFF || mode > ALWAYS) throw new IllegalArgumentException("invalid recording mode: " + mode);
        return mode;
    }

    public static synchronized int read(SharedPreferences preferences) {
        if (preferences.contains(KEY)) return validate(preferences.getInt(KEY, OFF));
        int migrated = preferences.getBoolean("enabled", false) ? ALWAYS : OFF;
        if (!preferences.edit().putInt(KEY, migrated).putLong(REVISION, 0).commit())
            throw new IllegalStateException("recording mode migration was not persisted");
        return migrated;
    }

    public static synchronized boolean save(SharedPreferences preferences, int mode) {
        validate(mode);
        if (read(preferences) == mode) return false;
        // A new app-data installation must not reuse a consumed revision kept by the shell.
        long revision = java.util.UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
        if (!preferences.edit().putInt(KEY, mode).putLong(REVISION, revision)
                .putBoolean("enabled", mode != OFF).commit())
            throw new IllegalStateException("recording mode was not persisted");
        return true;
    }

    public static synchronized boolean complete(SharedPreferences preferences, long revision) {
        if (read(preferences) != ONCE || preferences.getLong(REVISION, 0) != revision) return false;
        if (!preferences.edit().putInt(KEY, OFF).putBoolean("enabled", false).commit())
            throw new IllegalStateException("one-time recording completion was not persisted");
        return true;
    }
}
