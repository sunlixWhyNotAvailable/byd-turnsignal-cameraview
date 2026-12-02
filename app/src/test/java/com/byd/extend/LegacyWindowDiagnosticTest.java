package com.byd.extend;

import org.junit.Test;
import static org.junit.Assert.*;

public class LegacyWindowDiagnosticTest {
    @Test public void titlesAreNotCommandFailures() {
        assertFalse(LegacyOverlayProtection.commandDiagnostic(
                "WINDOW MANAGER WINDOWS\n  Window #0 Window{123 app/Permission Denial dialog}:\n"
                + "    mAttrs=... title=DUMP TIMEOUT\n"));
        assertTrue(LegacyOverlayProtection.commandDiagnostic(
                "Permission Denial: can't dump WindowManager from pid=42\n"));
        assertTrue(LegacyOverlayProtection.commandDiagnostic(
                "*** SERVICE 'window' DUMP TIMEOUT (1000ms) EXPIRED ***\n"));
    }
}
