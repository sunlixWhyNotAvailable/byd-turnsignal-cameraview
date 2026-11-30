package com.byd.extend;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 33)
public final class ReverseClusterVisibilityTest {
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
