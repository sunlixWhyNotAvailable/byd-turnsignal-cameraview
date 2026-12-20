package com.byd.extend

import com.byd.extend.ui.Operation
import com.byd.extend.ui.SensorIds
import com.byd.extend.ui.Sheet
import com.byd.extend.ui.TpmsCheck
import com.byd.extend.ui.TpmsLocal
import com.byd.extend.ui.TpmsStore
import com.byd.extend.ui.WheelSet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32])
class TpmsIntegrationTest {
    private val he = "62F19448450014ADF00051E0"
    private val k1 = "62F1944B31001196F0000105"
    private val wheels = listOf("1A82B501", "1A82B502", "1A82B503", "1A82B504")

    @Test fun decodesPaddedWheelRepliesAndSeparatesGatewayErrorsFromIds() {
        // Vehicle reply layouts, with the sensor IDs replaced for privacy.
        val frame = TpmsData.frame("223305", TpmsData.bytes("0A07280E0101016233051A82B5010000FC00CC01005555"))
        assertEquals(wheels[0], TpmsData.slot(0, frame.getString("uds")))
        assertEquals(wheels[1], TpmsData.slot(1, "6233061A82B50200000B01080000"))
        assertThrows(IllegalArgumentException::class.java) { TpmsData.slot(3, frame.getString("uds")) }
        val off = TpmsData.frame("223308", TpmsData.bytes("0A072810010103223308058A0107200322330855555555"))
        assertEquals("gateway_status", off.getString("kind"))
        assertEquals(3, off.getInt("oem_result"))
        assertThrows(IllegalStateException::class.java) {
            TpmsData.frame("223308", TpmsData.bytes("0A072903010101623308"))
        }
    }

    @Test fun ordinaryJournalKeepsKnownAndUnknownModuleRevisions() {
        val file = RuntimeEnvironment.getApplication().cacheDir.resolve("tpms.jsonl")
        val previous = DiagnosticLogPolicy.extended()
        val log = AsyncServiceLog({ file }, 0L)
        try {
            DiagnosticLogPolicy.configure(false)
            val sink = TpmsHost.LogEvent { kind, fields ->
                log.appendRaw(DiagnosticEvent("shell_helper", kind, *fields).line())
            }
            val profiles = mapOf(he to "HE", "62F1944B31001482F00046EA" to "K1_SONG_PLUS_EV_2025",
                "62F194484900124DF00045E0" to "HI_SEA_LION_06_EV", "62F1944B31001482F00046EB" to "UNKNOWN")
            profiles.keys.forEach { TpmsHost.reportIdentity(sink, "session", "read", it) }
            val flushed = CountDownLatch(1)
            log.flush { flushed.countDown() }
            assertTrue(flushed.await(5, TimeUnit.SECONDS))
            val events = file.readLines().map { JSONObject(it) }
            assertEquals(profiles.keys.toList(), events.map { it.getString("f194") })
            for (event in events) {
                val expected = profiles.getValue(event.getString("f194"))
                assertEquals("tpms_identity", event.getString("kind"))
                assertEquals(expected, event.getString("profile"))
                assertEquals(expected != "UNKNOWN", event.getBoolean("compatible"))
            }
        } finally {
            log.close()
            DiagnosticLogPolicy.configure(previous)
        }
    }

    @Test fun acceptsOnlyExactK1AndHiRevisionsForRegistrationAndRecovery() {
        val target = SensorIds(wheels).swap(0, 1).draft
        val partial = target.take(1) + wheels.drop(1)
        for (ecu in listOf(
            k1, "62F1944B3100131BF00051E0", "62F1944B31001482F00046EA",
            "62F1944B31011393019A0423", "62F1944B310011E7F0001104",
            "62F194484900139FF00046E0", "62F194484900124DF00045E0"
        )) {
            val local = TpmsLocal().reconcile(ecu, wheels)
            val pending = local.prepare(wheels, Sheet.Write(Operation.Install, SensorIds(target)))
            val saved = TpmsLocal.decode(pending.encode())
            TpmsClient.Plan(saved.block, wheels, target, null)
            TpmsClient.Plan(saved.block, partial, wheels, target)
            assertEquals(target, saved.reconcile(ecu, target).baseline)
            val other = ecu.dropLast(2) + "FF"
            assertThrows(IllegalArgumentException::class.java) {
                TpmsClient.Plan(other, wheels, target, null)
            }
            assertThrows(IllegalStateException::class.java) {
                TpmsData.validatePlan(other, partial, other, partial, wheels, target)
            }
        }
    }

    @Test fun rejectsChangedStateInvalidTargetsAndUnverifiedPark() {
        val next = SensorIds(wheels).swap(0, 1).draft
        for (ecu in listOf(he, he.dropLast(1) + "1", k1))
            TpmsData.validatePlan(ecu, wheels, ecu, wheels, next, null)
        for (ecu in listOf(k1.dropLast(1) + "6", he.replace("F0", "F1")))
            assertThrows(IllegalStateException::class.java) {
                TpmsData.validatePlan(ecu, wheels, ecu, wheels, next, null)
            }
        assertThrows(IllegalStateException::class.java) {
            TpmsData.validatePlan(k1, wheels, he, wheels, next, null)
        }
        assertThrows(IllegalStateException::class.java) {
            TpmsData.validatePlan(he, wheels.reversed(), he, wheels, next, null)
        }
        for (id in listOf("00000000", "FFFFFFFF", "00G00000", "111", wheels[1]))
            assertThrows(IllegalArgumentException::class.java) {
                TpmsClient.Plan(he, wheels, listOf(id) + wheels.drop(1), null)
            }
        assertTrue(TpmsTelemetry.powered(2) && TpmsTelemetry.parked(1) && TpmsTelemetry.stopped(0f))
        assertFalse(TpmsTelemetry.powered(0))
        for (value in 1..4) assertTrue(TpmsTelemetry.powered(value))
        assertThrows(java.io.IOException::class.java) { TpmsTelemetry.powered(5) }
        for (gear in 2..4) assertFalse(TpmsTelemetry.parked(gear))
        assertFalse(TpmsTelemetry.stopped(0.01f))
        assertThrows(java.io.IOException::class.java) { TpmsTelemetry.stopped(Float.NaN) }
        assertThrows(java.io.IOException::class.java) { TpmsTelemetry.powered(-1) }
        assertThrows(java.io.IOException::class.java) { TpmsTelemetry.parked(-1) }
        val ready = TpmsCheck(TpmsClient.Problem.NONE, 1000L)
        assertEquals(TpmsClient.Problem.NONE, ready.current(1500L))
        assertEquals(TpmsClient.Problem.TELEMETRY_UNAVAILABLE, ready.current(2000L))
    }

    @Test fun tracksSensorDestinationsFromTheLastReadAcrossEditsAndSwaps() {
        val initial = SensorIds(wheels)
        val edited = initial.edit(1, TpmsData.id("0000000a"))
        assertNull(edited.exchangeTarget(1, "0000000A"))
        assertNull(edited.exchangeTarget(3, wheels[1]))
        val other = requireNotNull(edited.exchangeTarget(3, "0000000A"))
        assertEquals(1, other)
        assertEquals(wheels[3], edited.draft[3])
        val confirmed = edited.swap(3, other)
        assertEquals(listOf(wheels[0], wheels[3], wheels[2], "0000000A"), confirmed.draft)
        assertEquals(mapOf(3 to 1), confirmed.movements())
        val pair = initial.swap(0, 3)
        assertEquals(mapOf(0 to 3, 3 to 0), pair.movements())
        assertTrue(pair.swap(3, 0).movements().isEmpty())
        val rotation = pair.swap(3, 2).swap(2, 1)
        assertEquals(mapOf(0 to 1, 1 to 2, 2 to 3, 3 to 0), rotation.movements())
        assertEquals(mapOf(1 to 2, 2 to 3, 3 to 0), rotation.edit(1, "0000000A").movements())
        assertTrue(rotation.applyDraft().movements().isEmpty())
        assertTrue(rotation.restore().movements().isEmpty())
    }

    @Test fun restoresConfirmedSetAfterBatchEditEvenWhenThePresetIsRemoved() {
        val start = TpmsLocal().reconcile(he, wheels)
        val winter = wheels.reversed()
        val preset = start.copy(sets = start.sets + WheelSet(2, "Winter tyres", winter))
        val installing = preset.prepare(wheels, Sheet.Write(Operation.Install, SensorIds(winter)))
        assertEquals(wheels, installing.baseline)
        val installed = installing.reconcile(he, winter).copy(sets = emptyList())
        val edits = SensorIds(winter).swap(0, 1).swap(2, 3).edit(1, TpmsData.id("0000000a"))
        assertEquals(winter, edits.car)
        val batch = installed.prepare(winter, Sheet.Write(Operation.Apply, edits.applyDraft()))
        val result = batch.reconcile(he, edits.draft)
        assertEquals("0000000A", edits.draft[1])
        assertNull(result.pending)
        assertEquals(winter, SensorIds(edits.draft, result.baseline).restore().car)
        assertEquals(wheels, result.reconcile(k1, wheels).baseline)
    }

    @Test fun interruptedSwapSurvivesRestartWithoutAllowingUnrelatedDuplicateIds() {
        val target = SensorIds(wheels).swap(0, 1).swap(2, 3).draft
        val pending = TpmsLocal().reconcile(he, wheels).prepare(wheels, Sheet.Write(Operation.Install, SensorIds(target)))
        val local = TpmsLocal.decode(pending.encode())
        for (n in 1..3) {
            val interrupted = target.take(n) + wheels.drop(n)
            assertTrue(SensorIds(interrupted).movements().isEmpty())
            assertEquals(local, local.reconcile(he, interrupted))
            assertFalse(local.conflict(he, interrupted))
            assertFalse(TpmsData.partial(wheels, target, interrupted, n - 2))
            assertTrue(TpmsData.partial(wheels, target, interrupted, n - 1))
            TpmsClient.Plan(he, interrupted, wheels, target)
            val undo = local.prepare(interrupted, Sheet.Write(Operation.Recover, SensorIds(wheels)))
            val reopened = TpmsLocal.decode(undo.encode()).reconcile(he, interrupted)
            assertEquals(target, local.pending?.expectedIds)
            assertEquals(wheels, reopened.pending?.expectedIds)
            assertEquals(target, reopened.pending?.target)
            assertNull(reopened.reconcile(he, wheels).pending)
        }
        assertThrows(IllegalStateException::class.java) { TpmsClient.Plan(he, wheels.reversed(), wheels, target) }
        assertThrows(IllegalArgumentException::class.java) {
            TpmsClient.Plan(he, target.take(1) + wheels.drop(1), wheels, null)
        }
        assertEquals(local, local.reconcile(k1, target))
        val external = wheels.reversed()
        assertFalse(local.conflict(k1, external))
        assertThrows(IllegalArgumentException::class.java) { local.acceptCurrent(he, external, wheels) }
        val accepted = local.acceptCurrent(he, external, external)
        assertEquals(local.copy(pending = null, baseline = external), TpmsLocal.decode(accepted.encode()))
        assertEquals(wheels, local.reconcile(he, wheels).baseline)
        assertNull(local.reconcile(he, wheels).pending)
        assertEquals(target, local.reconcile(he, target).baseline)
    }

    @Test fun cameraTransferAndDiagnosticPreferencesAreIndependentOfPrivateStore() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("tpms-isolation", 0)
        val preset = CameraSettingsTransfer.exportCameraPreset(prefs)
        val diagnostics = CompatibilityBundleExporter.sanitizedPreferences(prefs)
        val data = TpmsLocal().reconcile(k1, wheels).copy(sets = listOf(WheelSet(3, "Local", wheels)))
            .prepare(wheels, Sheet.Write(Operation.Install, SensorIds(wheels.reversed())))
        TpmsStore(app.noBackupFilesDir).save(data)
        assertEquals(preset, CameraSettingsTransfer.exportCameraPreset(prefs))
        assertEquals(diagnostics, CompatibilityBundleExporter.sanitizedPreferences(prefs))
        CameraSettingsTransfer.applyCameraPreset(prefs, CameraSettingsTransfer.parseCameraPreset(preset))
        assertEquals(data, TpmsStore(app.noBackupFilesDir).load())
    }
}
