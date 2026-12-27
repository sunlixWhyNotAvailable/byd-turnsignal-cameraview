package com.byd.extend;

import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class CameraRuntimePreferencesTest {
    @Test public void heartbeatAloneDoesNotChangeCameraSettings() {
        Map<String, Object> before = Map.of("service_heartbeat_ms", 1L, "camera_enabled", true);
        assertTrue(CameraRuntimeClient.changes(before, Map.of("camera_enabled", true)).isEmpty());
        assertEquals(Map.of("camera_enabled", false), CameraRuntimeClient.changes(before,
                Map.of("service_heartbeat_ms", 2L, "camera_enabled", false)));
    }

    @Test public void cropAndCalibrationWarmMeshesWithoutCellularOrHeartbeatChanges() {
        assertTrue(CameraMeshPreparation.affectsMesh("direct_crop_left_width"));
        assertTrue(CameraMeshPreparation.affectsMesh("parking_direct_crop_v1_left_height"));
        assertTrue(CameraMeshPreparation.affectsMesh("camera_dewarp_v3_reverse_1_projection"));
        assertFalse(CameraMeshPreparation.affectsMesh(MotionConfig.CELLULAR_MODE_PREF));
        assertFalse(CameraMeshPreparation.affectsMesh("service_heartbeat_ms"));
    }

    @Test public void firstAppSnapshotReplacesShellBootstrapDefaults() {
        CameraRuntimePreferences preferences = new CameraRuntimePreferences();
        preferences.edit().putInt("scale", 100).apply();
        assertTrue(preferences.reconcile(Map.of("scale", 75), true).isEmpty());
        assertEquals(75, preferences.getInt("scale", 0));
    }

    @Test public void laterReattachPreservesActualRuntimeEdits() {
        CameraRuntimePreferences preferences = new CameraRuntimePreferences();
        preferences.reconcile(Map.of("scale", 75), true);
        preferences.edit().putInt("scale", 80).apply();
        assertEquals(80, preferences.reconcile(Map.of("scale", 75), false).get("scale"));
        assertEquals(80, preferences.getInt("scale", 0));
    }
    @Test public void acknowledgementDoesNotClearANewerGestureValue() {
        CameraRuntimePreferences preferences = new CameraRuntimePreferences();
        preferences.edit().putFloat("record_widget_x", .2f).apply();
        preferences.edit().putFloat("record_widget_x", .8f).apply();
        preferences.acknowledge("record_widget_x", .2f);
        assertTrue(preferences.hasPending("record_widget_x"));
        assertEquals(.8f, preferences.getFloat("record_widget_x", 0), .0001f);
        preferences.acknowledge("record_widget_x", .8f);
        assertFalse(preferences.hasPending("record_widget_x"));
    }

    @Test public void snapshotPreservesPendingGestureAndAcceptsOtherFields() {
        CameraRuntimePreferences preferences = new CameraRuntimePreferences();
        preferences.reconcile(Map.of("record_widget_x", .2f, "record_widget_size", 48), true);
        preferences.edit().putFloat("record_widget_x", .8f).apply();
        preferences.mergeSnapshotPreservingPending(Map.of("record_widget_x", .2f, "record_widget_size", 64));
        assertEquals(.8f, preferences.getFloat("record_widget_x", 0), .0001f);
        assertEquals(64, preferences.getInt("record_widget_size", 0));
        assertTrue(preferences.hasPending("record_widget_x"));
        preferences.acknowledge("record_widget_x", .2f);
        assertTrue(preferences.hasPending("record_widget_x"));
        preferences.acknowledge("record_widget_x", .8f);
        preferences.mergeSnapshotPreservingPending(Map.of("record_widget_x", .5f));
        assertEquals(.5f, preferences.getFloat("record_widget_x", 0), .0001f);
    }
}
