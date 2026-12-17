package com.byd.extend;

import java.util.LinkedHashMap;
import java.util.Map;

/** Select Android fixes by measurement time, independent of callback order and wall-clock changes. */
final class WeatherLocationSources {
    static final class Fix {
        final String provider;
        final boolean mock;
        final double latitude, longitude;
        final float accuracy;
        final long elapsedNanos, utcMs;

        Fix(String provider, boolean mock, double latitude, double longitude,
                float accuracy, long elapsedNanos, long utcMs) {
            this.provider = provider;
            this.mock = mock;
            this.latitude = latitude;
            this.longitude = longitude;
            this.accuracy = accuracy;
            this.elapsedNanos = elapsedNanos;
            this.utcMs = utcMs;
        }

        boolean usable(long nowNanos) {
            return Double.isFinite(latitude) && Math.abs(latitude) <= 90
                    && Double.isFinite(longitude) && Math.abs(longitude) <= 180
                    && WeatherLocationSelection.rejectionReason(elapsedNanos, nowNanos, mock) == null;
        }
    }

    static final class Selection {
        final Fix fix;
        final String source, reason;
        final long revision, nextCheckMs;

        Selection(Fix fix, String reason, long revision, long nextCheckMs) {
            this.fix = fix;
            this.source = sourceOf(fix);
            this.reason = reason;
            this.revision = revision;
            this.nextCheckMs = nextCheckMs;
        }
    }

    private final Map<String, Fix> fixes = new LinkedHashMap<>();
    private String selectedSource = "none";
    private long revision;

    boolean accept(Fix incoming, long nowNanos) {
        if (!incoming.usable(nowNanos)) return false;
        // The passive listener and getLastKnownLocation can repeat an earlier provider reading.
        Fix previous = fixes.get(incoming.provider);
        if (previous != null && previous.elapsedNanos >= incoming.elapsedNanos) return false;
        fixes.put(incoming.provider, incoming);
        return true;
    }

    void remove(String provider) { fixes.remove(provider); }

    void clear() {
        fixes.clear();
        selectedSource = "none";
        revision++;
    }

    Fix[] fixes() { return fixes.values().toArray(new Fix[0]); }

    Selection select(long nowNanos) {
        Fix primary = null, fallback = null;
        for (Fix fix : fixes.values()) {
            if (!fix.usable(nowNanos)) continue;
            if (fix.mock || "gps".equals(fix.provider)) {
                if (primary == null || fix.elapsedNanos > primary.elapsedNanos) primary = fix;
            } else if (fallback == null || fix.elapsedNanos > fallback.elapsedNanos) {
                fallback = fix;
            }
        }
        Fix chosen = primary != null ? primary : fallback;
        String source = sourceOf(chosen);
        if (!source.equals(selectedSource)) { selectedSource = source; revision++; }
        long next = chosen == null ? Long.MAX_VALUE
                : (chosen.elapsedNanos + WeatherLocationSelection.maxAgeNanos(chosen.mock)) / 1_000_000L + 1;
        String reason = chosen == null ? "no_fresh_position"
                : primary == null ? "network_fallback" : "android_" + source;
        return new Selection(chosen, reason, revision, next);
    }

    private static String sourceOf(Fix fix) {
        return fix == null ? "none" : fix.mock ? "mock" : "gps".equals(fix.provider) ? "gps" : "network";
    }
}
