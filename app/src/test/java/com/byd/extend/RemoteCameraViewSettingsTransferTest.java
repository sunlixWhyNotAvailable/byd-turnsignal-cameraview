package com.byd.extend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Map;

/** Exercises the real legacy settings import and configuration sanitizer with SharedPreferences. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 33)
public final class RemoteCameraViewSettingsTransferTest {
    @Test public void cellularModesMigrateAndNewCameraOptionsRoundTrip() throws Exception {
        settings.edit().putBoolean(MotionConfig.CELLULAR_PREF, true).commit();
        assertEquals(1, MotionConfig.cellularMode(settings));
        settings.edit().putInt(MotionConfig.CELLULAR_MODE_PREF, 2)
                .putBoolean(MotionConfig.WARNING_WITH_RECORDING, false)
                .putBoolean(MotionConfig.CELLULAR_SCREEN_OFF_PREF, false).commit();
        String encoded = CameraSettingsTransfer.exportCameraPreset(settings);
        Map<String, Object> decoded = CameraSettingsTransfer.parseCameraPreset(encoded);
        settings.edit().clear().commit();
        CameraSettingsTransfer.applyCameraPreset(settings, decoded);
        assertEquals(2, MotionConfig.cellularMode(settings));
        assertFalse(settings.getBoolean(MotionConfig.WARNING_WITH_RECORDING, true));
        assertFalse(settings.getBoolean(MotionConfig.CELLULAR_SCREEN_OFF_PREF, true));
        CameraSettingsTransfer.applyLegacySettings(settings, CameraSettingsTransfer.parseLegacySettings("<map/>"));
        assertEquals(2, MotionConfig.cellularMode(settings));
        assertFalse(settings.getBoolean(MotionConfig.WARNING_WITH_RECORDING, true));
    }

    @Test public void oldCameraAndLegacyPresetsPreserveBothClusterChoices() throws Exception {
        settings.edit().putBoolean(ClusterFullscreenController.PREF_AUTO_ENABLED, false)
                .putBoolean(ClusterFullscreenController.PREF_ALTERNATIVE, true)
                .putBoolean(ClusterFullscreenController.PREF_RESTORE, false)
                .putBoolean(ClusterFullscreenController.PREF_REVERSE_AUTO_SWITCH, true).commit();
        String preset = CameraSettingsTransfer.exportCameraPreset(settings);
        JSONObject oldJson = new JSONObject(preset);
        oldJson.getJSONObject("settings").remove(ClusterFullscreenController.PREF_AUTO_ENABLED);
        oldJson.getJSONObject("settings").remove(ClusterFullscreenController.PREF_REVERSE_AUTO_SWITCH);
        Map<String, Object> old = CameraSettingsTransfer.parseCameraPreset(oldJson.toString());
        CameraSettingsTransfer.applyCameraPreset(settings, old);
        CameraSettingsTransfer.applyLegacySettings(settings, CameraSettingsTransfer.parseLegacySettings("<map/>"));
        assertFalse(settings.getBoolean(ClusterFullscreenController.PREF_AUTO_ENABLED, true));
        assertTrue(settings.getBoolean(ClusterFullscreenController.PREF_REVERSE_AUTO_SWITCH, false));
        oldJson.getJSONObject("settings").put(ClusterFullscreenController.PREF_AUTO_ENABLED, true);
        oldJson.getJSONObject("settings").put(ClusterFullscreenController.PREF_REVERSE_AUTO_SWITCH, false);
        old = CameraSettingsTransfer.parseCameraPreset(oldJson.toString());
        CameraSettingsTransfer.applyCameraPreset(settings, old);
        assertTrue(settings.getBoolean(ClusterFullscreenController.PREF_AUTO_ENABLED, false));
        assertFalse(settings.getBoolean(ClusterFullscreenController.PREF_REVERSE_AUTO_SWITCH, true));
        assertTrue(settings.getBoolean(ClusterFullscreenController.PREF_ALTERNATIVE, false));
        assertFalse(settings.getBoolean(ClusterFullscreenController.PREF_RESTORE, true));
    }
    @Test public void viewingChoicesRoundTripAndOlderImportsPreserveThem() throws Exception {
        CameraSettingsTransfer.applyLegacySettings(settings, CameraSettingsTransfer.parseLegacySettings(
                "<map><int name=\"cameras_viewing_quality\" value=\"2\"/>"
                + "<int name=\"cameras_viewing_initial_view\" value=\"1\"/></map>"));
        JSONObject exported = new JSONObject(CompatibilityBundleExporter.sanitizedPreferences(settings));
        assertEquals(2, exported.getInt(com.byd.extend.remote.ViewerQuality.PREFERENCE_KEY));
        assertEquals(1, exported.getInt(RemoteCameraView.INITIAL_VIEW_PREFERENCE_KEY));
        CameraSettingsTransfer.applyLegacySettings(settings, CameraSettingsTransfer.parseLegacySettings("<map/>"));
        assertEquals(2, settings.getInt(com.byd.extend.remote.ViewerQuality.PREFERENCE_KEY, 0));
        assertEquals(1, settings.getInt(RemoteCameraView.INITIAL_VIEW_PREFERENCE_KEY, 0));
        assertThrows(IllegalArgumentException.class, () -> CameraSettingsTransfer.parseLegacySettings(
                "<map><int name=\"cameras_viewing_initial_view\" value=\"3\"/></map>"));
    }
    @Test public void cellularSettingExportsAndImportsWithoutCopyingTheLocalRetryGeneration() throws Exception {
        assertFalse(new JSONObject(CompatibilityBundleExporter.sanitizedPreferences(settings))
                .getBoolean(MotionConfig.CELLULAR_PREF));
        assertTrue(new JSONObject(CompatibilityBundleExporter.sanitizedPreferences(settings))
                .getBoolean(MotionConfig.CELLULAR_SCREEN_OFF_PREF));
        settings.edit().putLong(MotionConfig.CELLULAR_GENERATION_PREF, 4).commit();
        Map<String, Object> values = CameraSettingsTransfer.parseLegacySettings(
                "<map><boolean name=\"camera_restore_cellular\" value=\"true\"/>"
                + "<long name=\"camera_cellular_generation\" value=\"99\"/>"
                + "<boolean name=\"camera_cellular_screen_off\" value=\"false\"/></map>");
        CameraSettingsTransfer.applyLegacySettings(settings, values);
        assertTrue(settings.getBoolean(MotionConfig.CELLULAR_PREF, false));
        assertEquals(5, settings.getLong(MotionConfig.CELLULAR_GENERATION_PREF, 0));
        assertFalse(settings.getBoolean(MotionConfig.CELLULAR_SCREEN_OFF_PREF, true));
        assertTrue(new JSONObject(CompatibilityBundleExporter.sanitizedPreferences(settings))
                .getBoolean(MotionConfig.CELLULAR_PREF));
        CameraSettingsTransfer.applyLegacySettings(settings, CameraSettingsTransfer.parseLegacySettings("<map/>"));
        assertTrue(settings.getBoolean(MotionConfig.CELLULAR_PREF, false));
        assertEquals(5, settings.getLong(MotionConfig.CELLULAR_GENERATION_PREF, 0));
        assertFalse(settings.getBoolean(MotionConfig.CELLULAR_SCREEN_OFF_PREF, true));
        assertFalse(new JSONObject(CompatibilityBundleExporter.sanitizedPreferences(settings))
                .getBoolean(MotionConfig.CELLULAR_SCREEN_OFF_PREF));
    }
    private SharedPreferences settings;

    @Before public void setUp() {
        Context app = RuntimeEnvironment.getApplication();
        settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE);
        settings.edit().clear().commit();
    }

    @Test public void legacyImportRestoresValidMaskAndPreservesItWhenOlderFileOmitsIt() {
        String xml = "<map><int name=\"cameras_viewing_interior\" value=\"3\" />"
                + "<boolean name=\"" + RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY
                + "\" value=\"true\" />"
                + "<boolean name=\"guard_enabled\" value=\"false\" /></map>";
        Map<String, Object> values = CameraSettingsTransfer.parseLegacySettings(xml);
        CameraSettingsTransfer.applyLegacySettings(settings, values);
        assertEquals(RemoteCameraView.BOTH,
                RuntimeEnvironment.getApplication().getSharedPreferences("settings", Context.MODE_PRIVATE)
                        .getInt(RemoteCameraView.PREFERENCE_KEY, RemoteCameraView.NONE));
        assertTrue(settings.getBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY, false));
        assertFalse(settings.getBoolean("guard_enabled", true));

        Map<String, Object> olderValues = CameraSettingsTransfer.parseLegacySettings(
                "<map><boolean name=\"guard_enabled\" value=\"true\" /></map>");
        CameraSettingsTransfer.applyLegacySettings(settings, olderValues);
        assertEquals(RemoteCameraView.BOTH,
                RuntimeEnvironment.getApplication().getSharedPreferences("settings", Context.MODE_PRIVATE)
                        .getInt(RemoteCameraView.PREFERENCE_KEY, RemoteCameraView.NONE));
        assertTrue(settings.getBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY, false));
    }

    @Test public void legacyImportRejectsMasksOutsideTheFourChoices() {
        for (int invalid : new int[]{-1, 4}) {
            String xml = "<map><int name=\"cameras_viewing_interior\" value=\"" + invalid + "\" /></map>";
            assertThrows(IllegalArgumentException.class,
                    () -> CameraSettingsTransfer.parseLegacySettings(xml));
        }
    }

    @Test public void legacyImportRestoresHazardThanksAndOldFilesGetSafeDefaults() {
        String xml = "<map><boolean name=\"hazard_thanks_enabled\" value=\"true\" />"
                + "<int name=\"hazard_thanks_flashes\" value=\"3\" />"
                + "<int name=\"hazard_thanks_steering_key_code\" value=\"305\" />"
                + "<string name=\"hazard_thanks_steering_press\">Double</string>"
                + "<string name=\"hazard_thanks_steering_press_android\">Hold</string>"
                + "<string name=\"hazard_thanks_steering_source\">Sos</string></map>";
        CameraSettingsTransfer.applyLegacySettings(settings,
                CameraSettingsTransfer.parseLegacySettings(xml));
        assertTrue(HazardThanksSettings.enabled(settings));
        assertEquals(3, HazardThanksSettings.flashes(settings));
        assertEquals(new CameraButtonBindings.Binding(CameraButtonBindings.Source.Sos,
                        CameraButtonBindings.Press.Double),
                CameraButtonBindings.load(settings, CameraButtonBindings.Action.HazardThanks));
        assertEquals(new CameraButtonBindings.Binding(305, CameraButtonBindings.Press.Hold),
                CameraButtonBindings.loadForSource(settings,
                        CameraButtonBindings.Action.HazardThanks,
                        CameraButtonBindings.Source.AndroidKey));

        Map<String, Object> olderValues = CameraSettingsTransfer.parseLegacySettings(
                "<map><boolean name=\"guard_enabled\" value=\"true\" /></map>");
        CameraSettingsTransfer.applyLegacySettings(settings, olderValues);
        assertFalse(HazardThanksSettings.enabled(settings));
        assertEquals(2, HazardThanksSettings.flashes(settings));
        assertEquals(new CameraButtonBindings.Binding(CameraButtonBindings.UNASSIGNED,
                        CameraButtonBindings.Press.Single),
                CameraButtonBindings.load(settings, CameraButtonBindings.Action.HazardThanks));
    }

    @Test public void legacyImportValidatesHazardThanksSettingsAndBindings() {
        assertThrows(IllegalArgumentException.class, () -> CameraSettingsTransfer.parseLegacySettings(
                "<map><int name=\"hazard_thanks_flashes\" value=\"4\" /></map>"));
        assertThrows(IllegalArgumentException.class, () -> CameraSettingsTransfer.parseLegacySettings(
                "<map><string name=\"hazard_thanks_steering_source\">Sos</string>"
                        + "<string name=\"hazard_thanks_steering_press\">Hold</string></map>"));
    }

    @Test public void configurationExportIncludesTheDefaultMaskWhenUnset() throws Exception {
        JSONObject configuration = new JSONObject(CompatibilityBundleExporter.sanitizedPreferences(settings));
        assertEquals(RemoteCameraView.NONE, configuration.getInt(RemoteCameraView.PREFERENCE_KEY));
        assertFalse(configuration.getBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY));
        JSONObject preset = new JSONObject(CameraSettingsTransfer.exportCameraPreset(
                RuntimeEnvironment.getApplication(), settings));
        assertFalse(preset.getJSONObject("settings")
                .getBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY));
    }

    @Test public void configurationExportIncludesHazardThanksButCameraPresetDoesNot() throws Exception {
        settings.edit().putInt(RemoteCameraView.PREFERENCE_KEY, RemoteCameraView.BOTH)
                .putBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY, true)
                .putString("cameras_viewing_token", "private-token")
                .putBoolean(HazardThanksSettings.ENABLED, true)
                .putInt(HazardThanksSettings.FLASH_COUNT, 3)
                .putInt(CameraButtonBindings.HAZARD_THANKS_KEY_CODE, 305)
                .putString(CameraButtonBindings.HAZARD_THANKS_PRESS,
                        CameraButtonBindings.Press.Double.name())
                .putString(CameraButtonBindings.HAZARD_THANKS_PRESS + "_android",
                        CameraButtonBindings.Press.Hold.name())
                .putString(CameraButtonBindings.HAZARD_THANKS_SOURCE,
                        CameraButtonBindings.Source.Sos.name()).commit();

        JSONObject configuration = new JSONObject(CompatibilityBundleExporter.sanitizedPreferences(settings));
        assertEquals(RemoteCameraView.BOTH, configuration.getInt(RemoteCameraView.PREFERENCE_KEY));
        assertTrue(configuration.getBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY));
        assertTrue(configuration.getBoolean(HazardThanksSettings.ENABLED));
        assertEquals(3, configuration.getInt(HazardThanksSettings.FLASH_COUNT));
        assertEquals(305, configuration.getInt(CameraButtonBindings.HAZARD_THANKS_KEY_CODE));
        assertEquals("Double", configuration.getString(CameraButtonBindings.HAZARD_THANKS_PRESS));
        assertEquals("Hold", configuration.getString(
                CameraButtonBindings.HAZARD_THANKS_PRESS + "_android"));
        assertEquals("Sos", configuration.getString(CameraButtonBindings.HAZARD_THANKS_SOURCE));
        assertFalse(configuration.has("cameras_viewing_token"));

        JSONObject preset = new JSONObject(CameraSettingsTransfer.exportCameraPreset(settings));
        assertFalse(preset.getJSONObject("settings").has(RemoteCameraView.PREFERENCE_KEY));
        assertFalse(preset.getJSONObject("settings").has(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY));
        assertFalse(preset.getJSONObject("settings").has(HazardThanksSettings.ENABLED));
        assertFalse(preset.getJSONObject("settings").has(HazardThanksSettings.FLASH_COUNT));
        assertFalse(preset.getJSONObject("settings").has(CameraButtonBindings.HAZARD_THANKS_SOURCE));
    }

    @Test public void assigningPhysicalCamerasSurvivesPresetsAndHelperReconnect() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        CameraChannelBindings.assign(settings, 4, 3);
        CameraChannelBindings assigned = CameraChannelBindings.load(settings);
        assertEquals(3, assigned.physical(4));
        assertEquals(4, assigned.physical(3));

        JSONObject preset = new JSONObject(CameraSettingsTransfer.exportCameraPreset(app, settings));
        assertFalse(preset.getJSONObject("settings").has(CameraChannelBindings.KEY));
        preset.getJSONObject("settings").put(CameraChannelBindings.KEY, "4321");
        CameraSettingsTransfer.applyCameraPreset(settings, CameraSettingsTransfer.parseCameraPreset(preset.toString()));
        assertEquals(assigned, CameraChannelBindings.load(settings));

        CameraRuntimePreferences replica = new CameraRuntimePreferences();
        replica.reconcile(CameraRuntimePreferences.snapshot(settings), true);
        assertEquals(assigned, CameraChannelBindings.load(replica));
        CameraChannelBindings.assign(settings, 2, 1);
        replica.updateFromClient(CameraRuntimePreferences.snapshot(settings));
        assertEquals(CameraChannelBindings.load(settings), CameraChannelBindings.load(replica));
    }

    @Test public void currentPresetTransfersCabinMirrorAndOldPresetPreservesIt() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        settings.edit().putBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY, true).commit();
        JSONObject exported = new JSONObject(CameraSettingsTransfer.exportCameraPreset(app, settings));
        assertTrue(exported.getJSONObject("settings")
                .getBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY));
        settings.edit().putBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY, false).commit();
        CameraSettingsTransfer.applyCameraPreset(settings,
                CameraSettingsTransfer.parseCameraPreset(exported.toString()));
        assertTrue(settings.getBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY, false));

        JSONObject old = new JSONObject(exported.toString()).put("version", 6);
        old.getJSONObject("settings").remove(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY);
        settings.edit().putBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY, true).commit();
        CameraSettingsTransfer.applyCameraPreset(settings,
                CameraSettingsTransfer.parseCameraPreset(old.toString()));
        assertTrue(settings.getBoolean(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY, false));
    }
}
