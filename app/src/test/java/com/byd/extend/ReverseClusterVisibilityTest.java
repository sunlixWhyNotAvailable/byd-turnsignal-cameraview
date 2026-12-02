package com.byd.extend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 33)
public final class ReverseClusterVisibilityTest {
    @Test public void distanceDecodeFailuresKeepTheirStackAndDistinctValidationCause() throws Exception {
        SharedPreferences settings = RuntimeEnvironment.getApplication()
                .getSharedPreferences("cluster-distance-diagnostic", Context.MODE_PRIVATE);
        settings.edit().clear().commit();
        List<String> errors = new ArrayList<>();
        ClusterFullscreenController controller = new ClusterFullscreenController(
                RuntimeEnvironment.getApplication(), settings, new Handler(Looper.getMainLooper()),
                (kind, fields) -> {
                    if (!"cluster_fullscreen_error".equals(kind)) return;
                    for (int i = 0; i + 1 < fields.length; i += 2)
                        if ("error".equals(fields[i])) errors.add((String) fields[i + 1]);
                });
        try {
            for (int changedZone : new int[]{1, 0}) {
                JSONObject config = new JSONObject(new DistanceWidgetSettings().encode());
                config.getJSONArray("zones").getJSONObject(changedZone)
                        .put("id", changedZone == 1 ? 0 : 5);
                settings.edit().putString(DistanceWidgetStore.CONFIG, config.toString()).commit();
                for (int repeat = 0; repeat < 2; repeat++) controller.settingsChanged();
            }
            assertEquals(2, errors.size());
            for (String diagnostic : errors) {
                assertTrue(diagnostic.contains("IllegalArgumentException: Failed requirement."));
                assertTrue(diagnostic.contains("DistanceWidgetSettings.kt:"));
                assertTrue(diagnostic.contains("ClusterFullscreenController.distanceOnCluster"));
            }
            assertFalse(errors.get(0).equals(errors.get(1)));
            // A valid configuration must not prevent later parser errors from being logged.
            settings.edit().remove(DistanceWidgetStore.CONFIG).commit();
            controller.settingsChanged();
            settings.edit().putString(DistanceWidgetStore.CONFIG, "{").commit();
            controller.settingsChanged();
            assertEquals(3, errors.size());
            assertTrue(errors.get(2).contains("org.json.JSONException"));
        } finally { controller.shutdown(); }
    }

    @Test public void onlyVisibleElementsOnTheClusterCount() {
        SharedPreferences settings = RuntimeEnvironment.getApplication()
                .getSharedPreferences("reverse-cluster", Context.MODE_PRIVATE);
        settings.edit().clear().commit();
        int cluster = CameraDisplayTarget.CLUSTER;
        assertFalse(ReverseCameraController.hasVisibleTarget(settings, cluster));

        ReverseCameraController.saveElementTarget(
                settings, ReverseCameraLayout.REAR_CAMERA_INDEX, cluster);
        assertTrue(ReverseCameraController.hasVisibleTarget(settings, cluster));
        ReverseCameraController.saveVisibility(
                settings, ReverseCameraLayout.REAR_CAMERA_INDEX, false);
        assertFalse(ReverseCameraController.hasVisibleTarget(settings, cluster));

        ReverseCameraController.saveElementTarget(
                settings, ReverseCameraLayout.WIDGET_PANE_ID, cluster);
        ReverseCameraController.saveWidgetVisible(settings, true);
        assertTrue(ReverseCameraController.hasVisibleTarget(settings, cluster));
        ReverseCameraController.saveWidgetVisible(settings, false);
        assertFalse(ReverseCameraController.hasVisibleTarget(settings, cluster));
    }
}
