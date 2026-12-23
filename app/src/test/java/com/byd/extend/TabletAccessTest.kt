package com.byd.extend

import com.byd.extend.ui.tablet.PinSetup
import com.byd.extend.ui.tablet.UnlockEntry
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class TabletAccessTest {
    private val pin = "0012"
    private val code = "00345678"

    @Test fun manualActivationOnlyNeedsPinServiceOverlayAndReadyStorage() {
        assertNull(tabletLockRefusal(true, false, pin, true, true))
        assertEquals(R.string.tablet_storage_error, tabletLockRefusal(false, false, pin, true, true))
        assertEquals(R.string.tablet_no_pin, tabletLockRefusal(true, false, "", true, true))
        assertEquals(R.string.tablet_not_ready, tabletLockRefusal(true, false, pin, false, true))
        assertEquals(R.string.tablet_overlay_denied, tabletLockRefusal(true, false, pin, true, false))
        assertEquals(R.string.tablet_locked, tabletLockRefusal(true, true, pin, true, true))
    }

    @Test fun widgetShareReturnsToSameDraftUnlessClosed() {
        val prompt = TabletLockPrompt()
        prompt.widget = true
        prompt.prepare(pin)
        val first = prompt.code!!
        var returned = 0
        prompt.sharing = true
        prompt.shareFinished = { returned++ }
        prompt.finishShare()
        assertTrue(prompt.widget)
        assertEquals(first, prompt.code)
        assertEquals(1, returned)
        prompt.shareFinished = { returned++ }
        prompt.clear()
        prompt.finishShare()
        assertEquals(1, returned)
        assertFalse(prompt.widget)
        assertNull(prompt.code)
    }

    @Test fun stripNeedsActualAttachedCoverageAtTheTopOfTheWholeDisplay() {
        assertTrue(TabletStatusStrip.covers(true, 0, 0, 1920, 84, 1920, 84))
        assertFalse(TabletStatusStrip.covers(false, 0, 0, 1920, 84, 1920, 84))
        assertFalse(TabletStatusStrip.covers(true, 0, 1, 1920, 84, 1920, 84))
        assertFalse(TabletStatusStrip.covers(true, 0, 0, 1920, 83, 1920, 84))
        assertFalse(TabletStatusStrip.covers(true, 0, 0, 1919, 84, 1920, 84))
        assertFalse(TabletStatusStrip.covers(true, 0, 0, 1920, 84, 1920, 0))
    }

    @Test fun tabletCoverTakesPrecedenceOverOpenPreviewButNeverOverVehiclePower() {
        assertTrue(CameraRuntimeHost.suspendOverlays(true, true, false))
        assertFalse(CameraRuntimeHost.suspendOverlays(true, true, true))
        assertFalse(CameraRuntimeHost.suspendOverlays(true, false, true))
        assertTrue(CameraRuntimeHost.suspendOverlays(false, true, true))
        assertTrue(CameraRuntimeHost.suspendOverlays(false, false, true))
    }

    @Test fun safeSessionCannotSurviveDisconnectOrRestartAndNeedsARealPowerCycle() {
        val lock = TabletSession.start(1, null, null)
        assertTrue(lock.endsOnDisconnect())
        assertFalse(lock.endsOnPower(false, true))
        assertFalse(lock.endsOnPower(true, false))
        assertFalse(lock.endsOnPower(true, true))
        assertFalse(lock.endsOnPower(false, false))
        assertTrue(lock.endsOnPower(true, false))
        assertTrue(lock.verify(pin, pin, false, 2))
        assertFalse(lock.verify(code, pin, true, 2))
        assertEquals(pin to null, TabletSession.decode(TabletSession.encode(pin, lock)))
    }

    @Test fun failedAttemptsAndOriginalDeadlineSurviveRestartWithRecoveryDuringPause() {
        var now = 1234L
        var lock = TabletSession.start(now, 3, code)
        val until = now + 3 * 3600_000
        assertFalse(lock.endsOnDisconnect())
        assertFalse(lock.endsOnPower(true, true))
        assertFalse(lock.endsOnPower(true, false))
        for (count in 1..14) {
            assertTrue(lock.canSubmit(false, now))
            assertFalse(lock.verify("1111", pin, false, now))
            val restored = TabletSession.decode(TabletSession.encode(pin, lock))
            assertEquals(pin, restored.first)
            lock = restored.second!!
            assertEquals(until, lock.until)
            assertEquals(count, lock.attempts.failures)
            val pause = when (count) { 5 -> 30; 8 -> 300; 11, 14 -> 1800; else -> 0 }
            assertEquals(pause.toLong(), lock.attempts.secondsLeft(now))
            if (pause > 0) {
                assertFalse(lock.verify(pin, pin, false, now + pause * 1000 - 1))
                assertFalse(lock.verify("87654321", pin, true, now))
                assertEquals(count, lock.attempts.failures)
                assertTrue(lock.verify(code, pin, true, now))
                now += pause * 1000
            }
        }
        assertTrue(lock.verify(pin, pin, false, until - 1))
        assertFalse(lock.verify(code, pin, true, until))
        assertTrue(lock.expired(until))
        assertNull(TabletSession.decode(TabletSession.encode(pin, null)).second)
        assertFalse(TabletSession.start(now, 24, "88776655").verify(code, pin, true, now))
    }

    @Test fun setupRequiresTwoMatchingNumericEntriesAndKeypadClearsOnIdle() {
        val setup = PinSetup()
        val entry = UnlockEntry(0)
        fun type(text: String) = text.forEach { entry.digit(it, 123) }
        assertFalse(TabletSession.validPin("123"))
        assertFalse(TabletSession.validPin("123456789"))
        assertFalse(TabletSession.validPin("123４"))
        type(pin)
        assertNull(setup.submit(entry))
        assertTrue(setup.confirming)
        type("0013")
        assertNull(setup.submit(entry))
        assertTrue(entry.wrong)
        type(pin)
        assertEquals(pin, setup.submit(entry))
        type("4567")
        assertFalse(entry.expire(10122))
        assertTrue(entry.expire(10123))
        assertEquals("", entry.digits)
    }

    @Test fun pendingRecoveryCodeIsReusedUntilCancelled() {
        val prompt = TabletLockPrompt()
        prompt.prepare(pin)
        val first = prompt.code!!
        assertTrue(TabletSession.validCode(first))
        prompt.prepare(pin)
        assertEquals(first, prompt.code)
        prompt.clear()
        assertNull(prompt.code)
    }

    @Test fun vinIsExplicitUniqueAndNotEchoedByFailures() {
        val vin = "L1234567890123456"
        assertEquals(vin, TabletVin.parse("  $vin\n", false))
        assertEquals(vin, TabletVin.parse("Other: A1234567890123456\nVIN = $vin\nVIN: $vin", true))
        assertEquals(vin, TabletVin.parse("VIN:\n$vin", true))
        assertEquals(vin, TabletVin.parse("VIN\n=\t$vin", true))
        assertEquals(vin, TabletVin.parse("Other: none\r\n  VIN $vin  \r\n", true))
        assertEquals(vin, TabletVin.parse("\tVIN\t$vin\nVIN=$vin", true))
        for (input in listOf("VIN\n$vin", "prefix VIN $vin", "VIN $vin extra", "VIN $vin\nVIN:\tB1234567890123456",
                "OtherVIN $vin", "VIN\tI1234567890123456", "unrelated $vin", "VIN: I1234567890123456", "VIN: $vin\nVIN: B1234567890123456",
                "VIN: ${vin}A")) {
            val error = assertThrows(IOException::class.java) { TabletVin.parse(input, true) }
            assertFalse(error.toString().contains(vin))
        }
        val denied = assertThrows(SecurityException::class.java) {
            TabletVin.parse("Permission Denial: VIN: $vin", true)
        }
        assertFalse(denied.toString().contains(vin))
    }
}
