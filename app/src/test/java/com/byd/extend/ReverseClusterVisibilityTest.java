package com.byd.extend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;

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
    @Test public void onlyAttachRequestedProducersAndKeepTabletSelectorAcrossReuse() {
        Context context = RuntimeEnvironment.getApplication();
        ReverseCameraCompositionView tablet = new ReverseCameraCompositionView(context);
        ReverseCameraCompositionView cluster = new ReverseCameraCompositionView(context);
        cluster.setDisplayTarget(CameraDisplayTarget.CLUSTER);
        ReverseCameraLayout layout = ReverseCameraLayout.defaults();
        for (int side : new int[]{ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX,
                ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX})
            layout = ReverseCameraLayout.withTarget(layout, side, CameraDisplayTarget.CLUSTER);
        CameraDewarpConfig left = CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_LEFT);
        CameraDewarpConfig right = CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_RIGHT);
        int sides = ReverseCameraLayout.visibilityBitForPane(ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX)
                | ReverseCameraLayout.visibilityBitForPane(ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX);
        CameraShellProtocol.ReverseOverlaySpec split = new CameraShellProtocol.ReverseOverlaySpec(
                1, layout, layout, 8, CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_REAR),
                left, right, CameraBufferQuality.DEFAULT, sides, 0, layout, layout, left, right,
                true, true, CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_FRONT), false, true);
        tablet.applyOverlayConfiguration(split, false);
        cluster.applyOverlayConfiguration(split, false);
        assertEquals(0, count(tablet, SurfaceView.class));
        assertEquals(1, count(tablet, ReverseSideSelectorView.class));
        assertTrue(tablet.surfacesReady());
        assertEquals(2, count(cluster, SurfaceView.class));
        assertFalse(cluster.surfacesReady());
        tablet.applyOverlayConfiguration(new CameraShellProtocol.ReverseOverlaySpec(
                2, ReverseCameraLayout.defaults()), false);
        assertEquals(3, count(tablet, SurfaceView.class));
        assertFalse(tablet.surfacesReady());
        tablet.applyOverlayConfiguration(split, false);
        assertEquals(0, count(tablet, SurfaceView.class));
    }

    private static int count(View view, Class<? extends View> type) {
        int count = type.isInstance(view) && view.getVisibility() == View.VISIBLE ? 1 : 0;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) count += count(group.getChildAt(i), type);
        }
        return count;
    }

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
