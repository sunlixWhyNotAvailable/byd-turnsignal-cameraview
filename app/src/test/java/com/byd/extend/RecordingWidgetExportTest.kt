package com.byd.extend

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipFile

/** Actual preferences, preset codec and ZIP forwarding; no OEM/Binder or network substitutes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class RecordingWidgetExportTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val preferences get() = context.getSharedPreferences("settings", 0)
    private val geometry = CameraSettingsTransfer.GeometryResolver {
        CameraSettingsTransfer.DisplayGeometry(1280, 720, 0, 0, 0)
    }
    private val selected = MotionRecordingWidgetSettings(enabled = true, hidden = true, size = 73,
        transparency = 39, background = 0xFF102030.toInt(), alwaysColor = 0xFFB01234.toInt(),
        onceColor = 0xFFCCAA55.toInt(), borderWidth = 5, borderColor = 0xFFABCDEF.toInt(),
        x = .8234567f, y = .4123456f)

    @Test fun privateTabletRecordsAreNotPartOfMotionPreferencesPresetsOrDiagnosticArchives() {
        persist(preferences, selected)
        val marker = "private-tablet-canary"
        context.getSharedPreferences("tablet_secrets", 0).edit()
            .putString("lock", marker).putString("vin", marker).commit()
        context.getSharedPreferences("tablet_access", 0).edit()
            .putInt("record_widget_size", 29).putString("wallpaper_custom", marker).commit()
        val preset = CameraSettingsTransfer.exportCameraPreset(preferences, geometry)
        assertFalse(preset.contains(marker))
        assertEquals(selected.size, JSONObject(preset).getJSONObject("settings").getInt("record_widget_size"))
        ZipFile(archive(DiagnosticLogExporter.snapshot(context))).use { zip ->
            for (entry in zip.entries()) {
                assertFalse(entry.name.contains("tablet_secrets"))
                assertFalse(zip.getInputStream(entry).bufferedReader().use { it.readText() }.contains(marker))
            }
        }
    }

    @Test fun logSnapshotFreezesCurrentSettingsAndSurvivesArchiveForwardingWithoutAdb() {
        persist(preferences, selected)
        preferences.edit().putString("private_token", "do-not-export").commit()
        val recording = context.getSharedPreferences(MotionConfig.RECORDING_PREFS, 0)
        recording.edit().clear().putInt(MotionRecordingMode.KEY, MotionRecordingMode.ONCE).commit()
        val recordingBefore = recording.all
        val snapshot = DiagnosticLogExporter.snapshot(context)
        persist(preferences, selected.copy(size = 91, x = .1f))

        val original = archive(snapshot)
        val name = "logs/recording-widget-settings.jsonl"
        val bytes = entry(original, name)
        val event = JSONObject(bytes.toString(Charsets.UTF_8))
        assertEquals("recording_widget_settings_snapshot", event.getString("kind"))
        assertTrue(event.getLong("wall_time_ms") > 0)
        assertFalse(event.getString("wall_time").isEmpty())
        assertSettings(selected.encode(), event.getJSONObject("settings"))
        assertFalse(bytes.toString(Charsets.UTF_8).contains("do-not-export"))
        assertEquals(recordingBefore, recording.all)
        assertEquals(91, preferences.getInt("record_widget_size", 0))

        val forwarded = archive(DiagnosticLogExporter.Snapshot(original))
        assertArrayEquals(bytes, entry(forwarded, name))
        val manifest = JSONObject(entry(forwarded, "manifest.json").toString(Charsets.UTF_8))
        val sources = manifest.getJSONArray("sources")
        val evidence = (0 until sources.length()).map { sources.getJSONObject(it) }
            .single { it.getString("entry") == name }
        assertEquals("included", evidence.getString("status"))
        assertEquals(bytes.size.toLong(), evidence.getLong("archived_bytes"))

        val fresh = JSONObject(entry(archive(DiagnosticLogExporter.snapshot(context)), name).toString(Charsets.UTF_8))
        assertEquals(91, fresh.getJSONObject("settings").getInt("record_widget_size"))
    }

    @Test fun presetRoundTripRestoresAppearanceAndPrecisePositionWithoutLocalHideOrRecordingMode() {
        persist(preferences, selected)
        val exported = CameraSettingsTransfer.exportCameraPreset(preferences, geometry)
        val root = JSONObject(exported)
        assertEquals(9, root.getInt("version"))
        val data = root.getJSONObject("settings")
        assertFalse(data.has("record_widget_hidden"))
        assertFalse(data.has(RecordingWidgetStore.MODE))
        assertSettings(RecordingWidgetStore.exportValues(preferences), JSONObject().apply {
            RecordingWidgetStore.transferKeys().forEach { put(it, data.get(it)) }
        })
        val destination = context.getSharedPreferences("imported_widget", 0)
        persist(destination, selected.copy(enabled = false, hidden = false, size = 32, x = .2f))
        val recording = context.getSharedPreferences(MotionConfig.RECORDING_PREFS, 0)
        recording.edit().clear().putInt(MotionRecordingMode.KEY, MotionRecordingMode.ONCE).commit()
        CameraSettingsTransfer.applyCameraPreset(destination, CameraSettingsTransfer.parseCameraPreset(exported), geometry)
        assertEquals(selected.copy(hidden = false), RecordingWidgetStore.read(destination))
        assertTrue(destination.all["record_widget_size"] is Int)
        assertTrue(destination.all["record_widget_x"] is Float)
        assertEquals(MotionRecordingMode.ONCE, recording.getInt(MotionRecordingMode.KEY, -1))
    }

    @Test fun olderAndPartialPresetsPreserveMissingWidgetPreferences() {
        persist(preferences, selected)
        val older = JSONObject(CameraSettingsTransfer.exportCameraPreset(preferences, geometry))
        older.put("version", 8)
        RecordingWidgetStore.transferKeys().forEach { older.getJSONObject("settings").remove(it) }
        CameraSettingsTransfer.applyCameraPreset(preferences,
            CameraSettingsTransfer.parseCameraPreset(older.toString()), geometry)
        assertEquals(selected, RecordingWidgetStore.read(preferences))
        val partial = JSONObject(older.toString()).put("version", 9)
        partial.getJSONObject("settings").put("record_widget_size", 81)
        CameraSettingsTransfer.applyCameraPreset(preferences,
            CameraSettingsTransfer.parseCameraPreset(partial.toString()), geometry)
        assertEquals(selected.copy(size = 81), RecordingWidgetStore.read(preferences))
        val legacy = JSONObject(CameraSettingsTransfer.exportCameraPreset(preferences))
        assertEquals(2, legacy.getInt("version"))
        assertFalse(RecordingWidgetStore.transferKeys().any { legacy.getJSONObject("settings").has(it) })
        CameraSettingsTransfer.applyCameraPreset(preferences,
            CameraSettingsTransfer.parseCameraPreset(legacy.toString()), geometry)
        assertEquals(selected.copy(size = 81), RecordingWidgetStore.read(preferences))
    }

    @Test fun invalidWidgetFieldsAreRejectedBeforeChangingPreferences() {
        persist(preferences, selected)
        val exported = CameraSettingsTransfer.exportCameraPreset(preferences, geometry)
        val before = preferences.all
        for ((key, value) in listOf("record_widget_size" to 161, "record_widget_size" to 23,
            "record_widget_size" to 48.5, "record_widget_transparency" to -1,
            "record_widget_border_width" to 17, "record_widget_x" to 1.0001,
            "record_widget_y" to "0.4", "record_widget_enabled" to 1,
            "record_widget_background" to 2147483648L,
            "record_widget_hidden" to false, RecordingWidgetStore.MODE to 2)) {
            val invalid = JSONObject(exported)
            invalid.getJSONObject("settings").put(key, value)
            assertThrows(IllegalArgumentException::class.java) {
                CameraSettingsTransfer.applyCameraPreset(preferences,
                    CameraSettingsTransfer.parseCameraPreset(invalid.toString()), geometry)
            }
            assertEquals(before, preferences.all)
        }
    }

    private fun persist(target: SharedPreferences, settings: MotionRecordingWidgetSettings) {
        val editor = target.edit()
        settings.encode().forEach { (key, value) -> when (value) {
            is Int -> editor.putInt(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Float -> editor.putFloat(key, value)
        } }
        assertTrue(editor.commit())
    }

    private fun archive(snapshot: DiagnosticLogExporter.Snapshot) = DiagnosticLogExporter.export(
        temporary.newFolder(), snapshot, DiagnosticLogExporter.deviceIdentity(), null, null, 123456789L, null)

    private fun entry(file: File, name: String) = ZipFile(file).use { zip ->
        zip.getInputStream(requireNotNull(zip.getEntry(name))).use { it.readBytes() }
    }

    private fun assertSettings(expected: Map<String, Any>, actual: JSONObject) {
        expected.forEach { (key, value) ->
            if (value is Float) assertEquals(value.toDouble(), actual.getDouble(key), .0000001)
            else assertEquals(value, actual.get(key))
        }
        assertEquals(expected.keys, actual.keys().asSequence().toSet())
    }
}
