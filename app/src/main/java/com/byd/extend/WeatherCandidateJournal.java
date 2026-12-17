package com.byd.extend;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BiConsumer;

final class WeatherCandidateJournal {
    private record Candidate(String provider, boolean mock, double latitude, double longitude,
            float accuracy, long elapsedNanos, long utcMs, boolean selected) {}

    private Set<Candidate> previous = Collections.emptySet();
    private long loggingRevision;

    void clear() { previous = Collections.emptySet(); }

    void write(WeatherLocationSources.Fix[] candidates,
            WeatherLocationSources.Fix selected, long nowNanos, long revision, BiConsumer<String, Object[]> events) {
        if (loggingRevision != revision) {
            clear();
            loggingRevision = revision;
        }
        Set<Candidate> current = new HashSet<>();
        for (WeatherLocationSources.Fix fix : candidates) {
            Candidate sample = new Candidate(fix.provider, fix.mock, fix.latitude, fix.longitude,
                    fix.accuracy, fix.elapsedNanos, fix.utcMs, selected == fix);
            current.add(sample);
            if (previous.contains(sample)) continue;
            events.accept("weather_location_candidate", new Object[]{"channel", fix.provider, "provider", fix.provider,
                    "mock", fix.mock, "latitude", fix.latitude, "longitude", fix.longitude,
                    "accuracy_m", fix.accuracy, "elapsed_ms", fix.elapsedNanos / 1_000_000L, "utc_ms", fix.utcMs,
                    "age_ms", (nowNanos - fix.elapsedNanos) / 1_000_000L, "selected", selected == fix});
        }
        previous = current;
    }
}
