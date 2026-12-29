package com.byd.extend

import org.junit.Assert.*
import org.junit.Test

class SrRecoveryTest {
    @Test fun unsupportedDisplayUsesDiagramAndPreservesBothChoicesOnSave() {
        val original = DistanceWidgetSettings(tabletSr = true, clusterSr = true)
        for (target in DistanceTarget.entries) {
            val effective = original.copy(target = target, srAvailable = false)
            assertFalse(effective.usesSr)
            assertEquals(effective.diagramProfile, effective.profile)
            assertEquals(original.copy(target = target), DistanceWidgetSettings.decode(effective.encode()))
        }
    }

    @Test fun oneColdAttemptUntilPresentationOrNewTarget() {
        val policy = SrRecovery()
        assertFalse(policy.lost(0))
        policy.demand(7)
        assertTrue(policy.lost(1))
        policy.demand(7)
        assertFalse(policy.lost(2))
        policy.presented()
        assertTrue(policy.lost(3))
        policy.demand(8)
        assertTrue(policy.lost(4))
        policy.replaced()
        assertFalse(policy.lost(5))
        policy.hidden()
        assertFalse(policy.lost(6))
        policy.demand(8)
        assertTrue(policy.lost(7))
        policy.presented()
        assertTrue(policy.lost(8))
    }

    @Test fun telemetryAndServiceHaveIndependentWindowsInsideOnePresentationDeadline() {
        val policy = SrRecovery()
        policy.demand(7)
        val start = policy.begin(0)
        assertEquals(16_500L, start.publisherDeadline(1_500))
        // Vehicle trace: retry at +10577 ms, am accepted at +17442, foreground at +19894.
        assertTrue(policy.lost(10_577))
        policy.demand(7)
        val retry = policy.begin(10_577)
        assertSame(start, retry)
        assertEquals(24_442L, retry.serviceDeadline(17_442))
        assertTrue(retry.serviceDeadline(17_442) > 19_894)
        assertEquals(30_000L, retry.publisherDeadline(16_000))
        assertEquals(30_000L, retry.serviceDeadline(27_000))
        assertEquals(0L, retry.remaining(30_001))
        policy.presented()
        assertEquals(62_000L, policy.begin(32_000).deadline)
        assertFalse(policy.lost(62_000))
    }
}
