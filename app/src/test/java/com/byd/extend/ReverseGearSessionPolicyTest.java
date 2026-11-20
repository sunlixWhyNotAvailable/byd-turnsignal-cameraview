package com.byd.extend;

import static org.junit.Assert.*;
import org.junit.Test;

public final class ReverseGearSessionPolicyTest {
    @Test public void nativeReadErrorsCannotActivateReverseAndValidReverseNeedsNoPano() {
        // Includes BYDAutoManager's actual policy-denied sentinel on the supplied DiLink3 framework.
        for (int raw : new int[]{-2147482648, -10011, -1, 0, 5}) {
            assertFalse(ReverseGearRuntime.isValidRaw(raw));
            assertEquals(ReverseGearSessionPolicy.Gear.UNKNOWN, ReverseGearSessionPolicy.gearForRaw(raw));
            assertFalse(ReverseGearRuntime.isReverseRaw(false, raw));
            assertFalse(ReverseGearSessionPolicy.sessionEligible(true, false, raw, false));
        }
        for (int raw : new int[]{1, 2, 3, 4}) assertTrue(ReverseGearRuntime.isValidRaw(raw));
        assertTrue(ReverseGearRuntime.isReverseRaw(true, 2));
        assertFalse(ReverseGearRuntime.isReverseRaw(false, 2));
        assertTrue(ReverseGearSessionPolicy.sessionEligible(true, true, 2, false));
        assertTrue(ReverseGearSessionPolicy.sessionEligible(false, true, 2, false));
    }
}
