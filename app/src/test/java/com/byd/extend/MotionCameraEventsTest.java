package com.byd.extend;

import org.junit.Test;
import static org.junit.Assert.*;

public class MotionCameraEventsTest {
    @Test public void recoveryCanFinishOnlyAfterDisabledMotionReleasesItsOwnDemandAndResources() {
        assertTrue(MotionDetectorProtocol.canFinishCameraRecovery(false, false, "camera_recovering"));
        assertTrue(MotionDetectorProtocol.canFinishCameraRecovery(false, false, "charge_blocked"));
        assertFalse(MotionDetectorProtocol.canFinishCameraRecovery(true, false, "camera_recovering"));
        assertFalse(MotionDetectorProtocol.canFinishCameraRecovery(false, true, "camera_recovering"));
        for (String terminal : new String[]{"error", "stopping", "suspended", "idle"})
            assertFalse(MotionDetectorProtocol.canFinishCameraRecovery(false, false, terminal));
    }
    @Test public void idleSourceClosureIsHarmlessOnlyWithoutMotionDemandOrResources() {
        assertTrue(MotionDetectorProtocol.isIdleProducerClose("camera_producer_closed", "source_demand_idle", false));
        assertFalse(MotionDetectorProtocol.isIdleProducerClose("camera_producer_closed", "source_demand_idle", true));
        assertFalse(MotionDetectorProtocol.isIdleProducerClose("camera_producer_closed", "oem_failure", false));
        assertFalse(MotionDetectorProtocol.isIdleProducerClose("camera_error", "source_demand_idle", false));
    }
    @Test public void onlyCurrentRecordingFailureOrSharedProducerClosureAffectsMotion() {
        assertFalse(MotionDetectorProtocol.isMotionCameraLoss("camera_error", "activity", 12, 12));
        assertFalse(MotionDetectorProtocol.isMotionCameraLoss("camera_error", "overlay", 12, 12));
        assertFalse(MotionDetectorProtocol.isMotionCameraLoss("camera_error", "motion_preview_rear", 12, 12));
        assertFalse(MotionDetectorProtocol.isMotionCameraLoss("camera_error", "motion_recording", 11, 12));
        assertFalse(MotionDetectorProtocol.isMotionCameraLoss("camera_error", "motion_recording", 12, 0));
        assertTrue(MotionDetectorProtocol.isMotionCameraLoss("camera_error", "motion_recording", 12, 12));
        assertTrue(MotionDetectorProtocol.isMotionCameraLoss("camera_producer_closed", "", 0, 0));
        assertFalse(MotionDetectorProtocol.isMotionCameraLoss("camera_closed", "activity", 12, 12));
    }
}
