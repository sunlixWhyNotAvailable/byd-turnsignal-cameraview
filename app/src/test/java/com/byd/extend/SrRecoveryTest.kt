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
        assertFalse(policy.lost())
        policy.demand(7)
        assertTrue(policy.lost())
        policy.demand(7)
        assertFalse(policy.lost())
        policy.presented()
        assertTrue(policy.lost())
        policy.demand(8)
        assertTrue(policy.lost())
        policy.replaced()
        assertFalse(policy.lost())
        policy.hidden()
        assertFalse(policy.lost())
        policy.demand(8)
        assertTrue(policy.lost())
        policy.presented()
        assertTrue(policy.lost())
    }
}
