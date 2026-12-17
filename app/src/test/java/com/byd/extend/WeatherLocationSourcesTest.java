package com.byd.extend;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.*;

public final class WeatherLocationSourcesTest {
    private static final long SECOND = 1_000_000_000L;
    private static final long NOW = 200 * SECOND;
    private final WeatherLocationSources sources = new WeatherLocationSources();

    private static WeatherLocationSources.Fix fix(String provider, boolean mock, long time) {
        return new WeatherLocationSources.Fix(provider, mock, 50, 30, 5, time, 1);
    }

    @Test public void switchesImmediatelyBothWaysEvenWithinOneMillisecond() {
        WeatherLocationSources.Fix gps = new WeatherLocationSources.Fix(
                "gps", false, -12, -77, 1, NOW, 1_000_000);
        WeatherLocationSources.Fix mock = new WeatherLocationSources.Fix(
                "gps", true, 50, 30, Float.NaN, NOW + 1, 1);
        WeatherLocationSources.Fix restored = new WeatherLocationSources.Fix(
                "gps", false, 50, 31, 500, NOW + 2, 0);

        assertTrue(sources.accept(gps, NOW));
        WeatherLocationSources.Selection first = sources.select(NOW);
        assertEquals("gps", first.source);
        assertTrue(sources.accept(mock, NOW + 1));
        WeatherLocationSources.Selection second = sources.select(NOW + 1);
        assertEquals("mock", second.source);
        assertSame(mock, second.fix);
        assertEquals(first.revision + 1, second.revision);
        assertTrue(sources.accept(restored, NOW + 2));
        WeatherLocationSources.Selection third = sources.select(NOW + 2);
        assertSame(restored, third.fix);
        assertEquals("gps", third.source);
        assertEquals(second.revision + 1, third.revision);
    }

    @Test public void passiveDuplicatesAndLateCachesCannotReverseTheLatestFix() {
        WeatherLocationSources.Fix gps = fix("gps", false, NOW);
        WeatherLocationSources.Fix mock = fix("gps", true, NOW + SECOND);
        sources.accept(mock, NOW + SECOND);
        assertFalse(sources.accept(gps, NOW + SECOND));
        assertFalse(sources.accept(fix("gps", true, NOW + SECOND), NOW + 2 * SECOND));
        assertSame(mock, sources.select(NOW + 2 * SECOND).fix);
        WeatherLocationSources.Fix restored = fix("gps", false, NOW + 3 * SECOND);
        sources.accept(restored, NOW + 3 * SECOND);
        assertFalse(sources.accept(mock, NOW + 4 * SECOND));
        assertSame(restored, sources.select(NOW + 4 * SECOND).fix);
        assertEquals(1, sources.fixes().length);
    }

    @Test public void expiredMockCannotResurrectThePreviousGpsReadingOrRenewItself() {
        sources.accept(fix("gps", false, NOW - SECOND), NOW);
        WeatherLocationSources.Fix mock = fix("gps", true, NOW);
        sources.accept(mock, NOW);
        long limit = NOW + 30 * SECOND;
        assertEquals(limit / 1_000_000L + 1, sources.select(NOW).nextCheckMs);
        assertSame(mock, sources.select(limit).fix);
        assertFalse(sources.accept(mock, limit + 1));
        assertEquals("none", sources.select(limit + 1).source);
        assertEquals(Long.MAX_VALUE, sources.select(limit + 1).nextCheckMs);
        sources.accept(fix("gps", true, limit + 2), limit + 2);
        assertEquals("mock", sources.select(limit + 2).source);
    }

    @Test public void sameSourceUpdatesDoNotTriggerAnotherRefreshAndStopClearsHistory() {
        sources.accept(fix("gps", true, NOW), NOW);
        long revision = sources.select(NOW).revision;
        sources.accept(fix("gps", true, NOW + SECOND), NOW + SECOND);
        assertEquals(revision, sources.select(NOW + SECOND).revision);
        sources.clear();
        assertEquals("none", sources.select(NOW + SECOND).source);
        assertEquals(0, sources.fixes().length);
    }

    @Test public void networkIsFallbackAndAndroidMockCanArriveThroughAnotherProvider() {
        sources.accept(fix("network", false, NOW), NOW);
        assertEquals("network", sources.select(NOW).source);
        sources.accept(fix("gps", false, NOW - SECOND), NOW);
        assertEquals("gps", sources.select(NOW).source);
        sources.accept(fix("fused", true, NOW + 1), NOW + 1);
        assertEquals("mock", sources.select(NOW + 1).source);
        sources.accept(fix("gps", false, NOW + 2), NOW + 2);
        assertEquals("gps", sources.select(NOW + 2).source);
        sources.remove("fused");
        sources.remove("gps");
        assertEquals("network", sources.select(NOW + 2).source);
        assertEquals("network", sources.select(NOW + 120 * SECOND).source);
        assertEquals("none", sources.select(NOW + 120 * SECOND + 1).source);
    }

    @Test public void invalidFixDoesNotReplaceUsableDataOrBecomeValidLater() {
        for (boolean mock : new boolean[]{false, true}) {
            WeatherLocationSources.Fix good = fix("gps", mock, NOW);
            sources.accept(good, NOW);
            assertFalse(sources.accept(fix("gps", !mock, NOW + SECOND), NOW));
            for (double bad : new double[]{Double.NaN, Double.POSITIVE_INFINITY, 90.1}) {
                assertFalse(sources.accept(new WeatherLocationSources.Fix(
                        "gps", !mock, bad, 30, 5, NOW + 1, 1), NOW + 1));
            }
            assertFalse(sources.accept(new WeatherLocationSources.Fix(
                    "gps", !mock, 50, -181, 5, NOW + 1, 1), NOW + 1));
            assertSame(good, sources.select(NOW + SECOND).fix);
            sources.clear();
        }
    }

    @Test public void candidateJournalRecordsSelectionExpiryAndLoggingRestartWithoutDuplicates() {
        WeatherCandidateJournal journal = new WeatherCandidateJournal();
        List<List<Object>> rows = new ArrayList<>();
        sources.accept(fix("gps", true, NOW), NOW);
        for (long offset : new long[]{0, 1, 30 * SECOND + 1, 30 * SECOND + 2}) {
            long now = NOW + offset;
            journal.write(sources.fixes(), sources.select(now).fix, now,
                    offset == 30 * SECOND + 2 ? 2 : 1, (kind, fields) -> rows.add(Arrays.asList(fields)));
        }
        assertEquals(3, rows.size());
        assertEquals(true, rows.get(0).get(rows.get(0).indexOf("mock") + 1));
        assertEquals(true, rows.get(0).get(rows.get(0).indexOf("selected") + 1));
        assertEquals(false, rows.get(1).get(rows.get(1).indexOf("selected") + 1));
        assertEquals(rows.get(1), rows.get(2));
    }
}
