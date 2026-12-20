package com.byd.extend;

import android.media.AudioAttributes;
import android.media.AudioManager;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/** Resolve once in the audio helper. The same numeric stream can be NAV or MUTE across releases. */
final class AvasNavStream {
    interface Log { void event(String kind, Object... fields); }

    private static final int LEGACY_NAV = 15;
    private final int stream;
    final int flags;

    private AvasNavStream(int stream, int flags) {
        this.stream = stream;
        this.flags = flags;
    }

    static AvasNavStream resolve(Log log) {
        Class<?> system = null;
        try {
            system = Class.forName("android.media.AudioSystem");
        } catch (ClassNotFoundException | LinkageError | SecurityException error) {
            log.event("avas_nav_lookup_failed", "operation", "android.media.AudioSystem",
                    "error", android.util.Log.getStackTraceString(error));
        }
        return resolve(AudioManager.class, system, AudioAttributes.class, log);
    }

    static AvasNavStream resolve(Class<?> manager, Class<?> system, Class<?> attributes, Log log) {
        int managerNav = read(manager, "STREAM_NAVI", log);
        int systemNav = read(system, "STREAM_NAVI", log);
        int managerMute = read(manager, "STREAM_MUTE", log);
        int systemMute = read(system, "STREAM_MUTE", log);
        int flags = Math.max(0, read(attributes, "FLAG_NAVI_UE", log))
                | Math.max(0, read(attributes, "FLAG_NAVI_GAODE_VEHICLE", log));
        if (flags == 0) flags = 0xc000;

        int stream;
        String source;
        String reason = "oem";
        if (managerNav >= 0 && managerNav != managerMute && managerNav != systemMute) {
            stream = managerNav;
            source = "AudioManager";
        } else if (systemNav >= 0 && systemNav != managerMute && systemNav != systemMute) {
            stream = systemNav;
            source = "AudioSystem";
        } else {
            stream = managerMute == LEGACY_NAV || systemMute == LEGACY_NAV ? -1 : LEGACY_NAV;
            source = stream < 0 ? "blocked" : "fallback";
            reason = stream < 0 ? "fallback_is_mute"
                    : managerNav < 0 && systemNav < 0 ? "nav_unavailable" : "nav_is_mute";
        }
        log.event("avas_nav_stream", "nav", stream, "nav_source", source, "reason", reason,
                "manager_nav", managerNav, "manager_mute", managerMute,
                "system_nav", systemNav, "system_mute", systemMute, "nav_flags", flags);
        return new AvasNavStream(stream, flags);
    }

    private static int read(Class<?> type, String name, Log log) {
        if (type == null) return -1;
        try {
            Field field = type.getField(name);
            if (!Modifier.isStatic(field.getModifiers()) || field.getType() != int.class)
                throw new IllegalStateException("Invalid OEM audio constant " + field);
            int value = field.getInt(null);
            if (value < 0) throw new IllegalStateException("Invalid " + field + "=" + value);
            return value;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            log.event("avas_nav_lookup_failed", "operation", type.getName() + "." + name,
                    "error", android.util.Log.getStackTraceString(error));
            return -1;
        }
    }

    boolean available() { return stream >= 0; }

    int require() {
        if (!available()) throw new IllegalStateException("OEM NAV unavailable: stream 15 is MUTE");
        return stream;
    }

    // Earlier releases saved only stream 15 under the unsuffixed keys.
    String savedKey(String key) { return require() == LEGACY_NAV ? key : key + "_" + stream; }
}
