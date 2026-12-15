package com.byd.extend

import org.junit.Assert.*
import org.junit.Test

class SrRecoveryTest {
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
        policy.presented()
        assertTrue(policy.lost())
    }
}
