package com.byd.extend;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class WeatherLocationSelectionTest {
    @Test public void automaticChangesShareOneDeadlineAndManualAndFirstFixSkipIt() {
        WeatherRuntime.SourceWindow window = new WeatherRuntime.SourceWindow();
        assertEquals(0, window.change(100, true, false));
        assertEquals(1500, window.change(200, true, false));
        assertEquals(900, window.change(800, false, false));
        assertEquals(100, window.change(1600, true, false));
        assertEquals(0, window.change(1700, true, false));
        window.finish();
        assertEquals(1500, window.change(1800, true, false));
        assertEquals(0, window.change(2000, true, true));
        assertFalse(window.waiting());
        window.reset();
        assertEquals(0, window.change(2500, true, false));
    }

    @Test public void vehiclePowerSuspendsUnknownAndOffAndDeduplicatesOn() {
        WeatherPowerState power = new WeatherPowerState();
        assertFalse(power.allowsRequests());
        assertFalse(power.update(false, false));
        assertTrue(power.update(true, true));
        assertFalse(power.allowsRequests());
        assertTrue(power.update(true, false));
        assertTrue(power.allowsRequests());
        assertFalse(power.update(true, false));
        assertTrue(power.update(false, false));
        assertFalse(power.allowsRequests());
        assertTrue(power.update(true, false));
        assertTrue(power.allowsRequests());
    }

    @Test public void suspendedPowerCannotScheduleOrAcceptAnOlderRequestGeneration() {
        WeatherPowerState power = new WeatherPowerState();
        assertFalse(WeatherRuntime.canScheduleNormal(true, power.allowsRequests(), false, false, false));
        power.update(true, false);
        assertTrue(WeatherRuntime.canScheduleNormal(true, power.allowsRequests(), false, false, false));
        assertFalse(WeatherRuntime.canScheduleNormal(true, power.allowsRequests(), true, false, false));
        assertFalse(WeatherRuntime.canScheduleNormal(true, power.allowsRequests(), false, true, false));
        power.update(true, true);
        assertFalse(WeatherRuntime.canScheduleNormal(true, power.allowsRequests(), false, false, false));
        assertFalse(WeatherRuntime.ownsGeneration(4, 5));
        assertTrue(WeatherRuntime.ownsGeneration(5, 5));
    }

    @Test
    public void acquisitionDeadlineIsNotExtendedByRepeatedChecks() {
        WeatherLocationAttempt attempt = new WeatherLocationAttempt();
        attempt.start(1_000L);
        assertEquals(60_000L, attempt.remaining(1_000L));
        attempt.start(30_000L);
        assertEquals(31_000L, attempt.remaining(30_000L));
        assertEquals(1L, attempt.remaining(60_999L));
        assertEquals(0L, attempt.remaining(61_000L));
        assertEquals(0L, attempt.remaining(400_000L));
        assertEquals(60_000L, attempt.duration(61_000L));
    }

    @Test
    public void finishingOrCancellingAcquisitionAllowsAFreshAttempt() {
        WeatherLocationAttempt attempt = new WeatherLocationAttempt();
        attempt.start(0L);
        assertEquals(0L, attempt.remaining(60_000L));
        attempt.clear();
        assertEquals(0L, attempt.duration(360_000L));
        attempt.start(360_000L);
        assertEquals(60_000L, attempt.remaining(360_000L));
        attempt.clear();
        attempt.start(361_000L);
        assertEquals(59_999L, attempt.remaining(361_001L));
    }

    @Test
    public void selectsFreshKyivOverOlderNativeLimaFix() {
        long nowNanos = 16_193_272_020_801L;

        WeatherLocationSources sources = new WeatherLocationSources();
        sources.accept(new WeatherLocationSources.Fix("gps", false,
                -12, -77, 5, 12_676_503_367_663L, 1), nowNanos);
        sources.accept(new WeatherLocationSources.Fix("network", false,
                50, 30, 100, 16_193_271_020_801L, 1), nowNanos);
        assertEquals("network", sources.select(nowNanos).source);
    }

    @Test
    public void acceptsInclusiveAgeBoundaryAndRejectsOneNanosecondOlder() {
        long nowNanos = WeatherLocationSelection.MAX_AGE_NANOS + 10L;

        assertNull(WeatherLocationSelection.rejectionReason(
                nowNanos - WeatherLocationSelection.MAX_AGE_NANOS, nowNanos, false));
        assertEquals("stale", WeatherLocationSelection.rejectionReason(
                nowNanos - WeatherLocationSelection.MAX_AGE_NANOS - 1L, nowNanos, false));
    }

    @Test
    public void rejectsUnavailableInvalidFutureAndExpiredTimestamps() {
        long nowNanos = WeatherLocationSelection.MAX_AGE_NANOS + 10L;

        assertEquals("invalid_elapsed", WeatherLocationSelection.rejectionReason(0L, nowNanos, false));
        assertEquals("invalid_elapsed", WeatherLocationSelection.rejectionReason(-1L, nowNanos, false));
        assertEquals("future_elapsed", WeatherLocationSelection.rejectionReason(nowNanos + 1L,
                nowNanos, false));
        assertEquals("stale", WeatherLocationSelection.rejectionReason(
                nowNanos - WeatherLocationSelection.MAX_AGE_NANOS - 1L, nowNanos, false));
    }

}
