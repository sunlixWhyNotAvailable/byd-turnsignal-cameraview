package com.byd.extend

import com.byd.extend.ui.tablet.PinSetup
import com.byd.extend.ui.tablet.UnlockEntry
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TabletAccessTest {
    private val pin = "0012"
    private val code = "00345678"

    @Test fun requiresFreshSpeedAndConfirmedParkFromCurrentCallback() {
        val input = TabletParkingState()
        fun event(source: Long = 10, seq: Int = 3) = JSONObject().put("process_session", source)
            .put("event_sequence", seq).put("valid", true)
        fun gear(source: Long = 10, seq: Int = 3, raw: Int = 1) =
            input.accept("reverse_gear_state", event(source, seq).put("registered", true)
                .put("listener_ok", true).put("raw", raw))
        fun speed(value: Any, valid: Boolean = true, at: Long = 5000) =
            input.accept("vehicle_state", event(seq = 5).put("valid", valid).put("t_ms", at)
                .put("speed_kph", value))
        gear()
        speed(0)
        assertFalse(input.canStart(true, 5000))
        input.accept("shell_callback_registered", event(seq = 1))
        gear()
        assertFalse(input.canStart(true, 5000))
        speed(0.0)
        assertFalse(input.canStart(false, 5000))
        assertTrue(input.canStart(true, 5500))
        assertFalse(input.canStart(true, 5501))
        speed("unknown")
        assertFalse(input.canStart(true, 5000))
        speed(0, valid = false)
        assertFalse(input.canStart(true, 5000))
        speed(0.1)
        assertFalse(input.canStart(true, 5000))
        speed(0, at = 100000)
        assertTrue(input.canStart(true, 100000))
        input.accept("reverse_gear_listener", event().put("listener_ok", false))
        assertFalse(input.canStart(true, 100000))
        gear()
        gear(raw = 2)
        assertFalse(input.canStart(true, 100000))
        input.reset()
        gear()
        speed(0)
        assertFalse(input.canStart(true, 5000))
        input.accept("shell_callback_registered", event(seq = 4))
        speed(0)
        gear(source = 9, seq = 6)
        gear(seq = 3)
        assertFalse(input.canStart(true, 5000))
        gear(seq = 6)
        assertTrue(input.canStart(true, 5000))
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
        val setup = PinSetup(true)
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
        for (input in listOf("unrelated $vin", "VIN: I1234567890123456", "VIN: $vin\nVIN: B1234567890123456",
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
