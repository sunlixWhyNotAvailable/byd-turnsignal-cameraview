package com.byd.extend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class ClusterFullscreenControllerTest {
    @Test public void endingShowDoesNotReplenishAwakeAttempts() {
        ClusterFullscreenController.Attempts budget = new ClusterFullscreenController.Attempts();
        budget.scope(11, 1, 4, true);
        assertEquals(1, budget.next(false, true));
        budget.startShow();
        assertEquals(1, budget.next(true, true));
        // Ending/cancelling a show leaves the same global session/target eligibility.
        budget.scope(11, 1, 4, true);
        assertEquals(3, budget.next(false, true));
        assertEquals(4, budget.next(false, true));
        assertTrue(budget.finished(false));
        budget.startShow();
        assertFalse(budget.finished(true));
        assertTrue(budget.finished(false));
        budget.scope(12, 1, 4, true);
        assertFalse(budget.finished(false));
        assertEquals(1, budget.next(false, true));
    }
    @Test public void onlyEnabledOrConfiguredClusterModesQualify() {
        ReverseCameraLayout reverseLayout = ReverseCameraLayout.defaults();
        assertFalse(hasTarget(false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, false, reverseLayout));
        assertTrue(hasTarget(true, CameraDisplayTarget.TABLET, CameraDisplayTarget.CLUSTER,
                false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, false, reverseLayout));
        assertTrue(hasTarget(true, CameraDisplayTarget.CLUSTER, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, false, reverseLayout));
        assertTrue(hasTarget(false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                true, CameraDisplayTarget.TABLET, CameraDisplayTarget.CLUSTER,
                false, CameraDisplayTarget.TABLET, false, reverseLayout));
        assertTrue(hasTarget(false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                true, CameraDisplayTarget.CLUSTER, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, false, reverseLayout));
        assertTrue(hasTarget(false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                true, CameraDisplayTarget.CLUSTER, false, reverseLayout));
        reverseLayout = ReverseCameraLayout.withTarget(
                reverseLayout, ReverseCameraLayout.REAR_CAMERA_INDEX,
                CameraDisplayTarget.CLUSTER);
        assertFalse(hasTarget(false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, false, reverseLayout));
        assertTrue(hasTarget(false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, true, reverseLayout));
        assertFalse(hasTarget(false, CameraDisplayTarget.CLUSTER, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, false, ReverseCameraLayout.defaults()));
        assertFalse(hasTarget(false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.CLUSTER, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, false, ReverseCameraLayout.defaults()));
        assertFalse(hasTarget(false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.CLUSTER, false, ReverseCameraLayout.defaults()));
    }

    private static boolean hasTarget(boolean rearEnabled, int rearLeft, int rearRight,
            boolean frontEnabled, int frontLeft, int frontRight,
            boolean mirrorEnabled, int mirrorTarget,
            boolean reverseEnabled, ReverseCameraLayout reverseLayout) {
        return ClusterFullscreenController.clusterTargetMask(
                rearEnabled, rearLeft, rearRight,
                frontEnabled, frontLeft, frontRight,
                mirrorEnabled, mirrorTarget,
                false,
                reverseEnabled && reverseLayout.containsTarget(CameraDisplayTarget.CLUSTER)) != 0;
    }

    @Test public void distanceWidgetOnClusterQualifies() {
        assertTrue(ClusterFullscreenController.clusterTargetMask(
                false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, CameraDisplayTarget.TABLET,
                false, CameraDisplayTarget.TABLET, true, false) != 0);
    }

    @Test public void reverseShowStartExplainsAMissingRequest() {
        assertEquals("switch_off", ClusterFullscreenController.reverseShowReason(false, true, true));
        assertEquals("reverse_disabled", ClusterFullscreenController.reverseShowReason(true, false, false));
        assertEquals("no_cluster_element", ClusterFullscreenController.reverseShowReason(true, true, false));
        assertEquals("request", ClusterFullscreenController.reverseShowReason(true, true, true));
    }

    @Test public void reverseShowRetriesOnlyAfterOneAndThreeSeconds() {
        assertEquals(1_000, ClusterFullscreenController.retryDelay(1, true));
        assertEquals(3_000, ClusterFullscreenController.retryDelay(2, true));
        assertEquals(-1, ClusterFullscreenController.retryDelay(3, true));
        assertEquals(10_000, ClusterFullscreenController.retryDelay(3, false));
        assertEquals(-1, ClusterFullscreenController.retryDelay(4, false));
    }
}
