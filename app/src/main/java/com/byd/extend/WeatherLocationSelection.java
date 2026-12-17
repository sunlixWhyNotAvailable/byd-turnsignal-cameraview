package com.byd.extend;

final class WeatherLocationSelection {
    static final long MAX_AGE_NANOS = 120_000_000_000L;

    private WeatherLocationSelection() {}

    static long maxAgeNanos(boolean mock) {
        return mock ? 30_000_000_000L : MAX_AGE_NANOS;
    }

    static String rejectionReason(long elapsedNanos, long nowNanos, boolean mock) {
        if (elapsedNanos <= 0L) return "invalid_elapsed";
        if (elapsedNanos > nowNanos) return "future_elapsed";
        return nowNanos - elapsedNanos > maxAgeNanos(mock) ? "stale" : null;
    }
}
