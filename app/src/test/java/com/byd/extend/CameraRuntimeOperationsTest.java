package com.byd.extend;

import static org.junit.Assert.*;

import java.util.HashSet;
import java.util.Set;
import org.junit.Test;

public final class CameraRuntimeOperationsTest {
    @Test public void sharedTransactionOperationsHaveDistinctWireCodes() {
        int[] operations = {
                CameraRuntimeHost.ATTACH, CameraRuntimeHost.SETTINGS,
                CameraRuntimeHost.VISIBILITY, CameraRuntimeHost.PREVIEW,
                CameraRuntimeHost.TOGGLE_REVERSE, CameraRuntimeHost.ACK_SETTINGS,
                CameraRuntimeHost.STOP, CameraRuntimeHost.STATUS, CameraRuntimeHost.DETACH,
                CameraRuntimeHost.PANO, CameraRuntimeHost.POWER, CameraRuntimeHost.NAV_VOLUME,
                CameraRuntimeHost.MOTION_ATTACH, CameraRuntimeHost.MOTION_DETACH,
                CameraRuntimeHost.MOTION_AUTHORIZE, CameraRuntimeHost.MOTION_RECORD_ATTACH,
                CameraRuntimeHost.MOTION_RECORD_DETACH, CameraRuntimeHost.MOTION_OWN_WAKE,
                CameraRuntimeHost.MOTION_END_WAKE, CameraRuntimeHost.MOTION_BIND_WORKER,
                CameraRuntimeHost.MOTION_UNBIND_WORKER, CameraRuntimeHost.MOTION_SOURCE_FRAME,
                CameraRuntimeHost.MOTION_LAYOUT, CameraRuntimeHost.VIEW_ATTACH,
                CameraRuntimeHost.VIEW_DETACH, CameraRuntimeHost.VIEW_REGISTER_HELPER,
                CameraRuntimeHost.VIEW_UPDATE_OUTPUT, CameraRuntimeHost.VIEW_MARK_CHANNEL_UNAVAILABLE,
                CameraRuntimeHost.VIEW_UPDATE_CABIN_MIRROR, CameraRuntimeHost.UPDATE_DISPLAY_STATE,
                CameraRuntimeHost.NATIVE_DIRECTION_ACK, CameraRuntimeHost.DISTANCE_PREVIEW,
                CameraRuntimeHost.DISTANCE_TOGGLE, CameraRuntimeHost.FLUSH_DIAGNOSTICS,
                CameraRuntimeHost.REFRESH_OEM_PACKAGE
        };
        Set<Integer> assigned = new HashSet<>();
        for (int operation : operations) {
            assertTrue("duplicate camera runtime operation " + operation, assigned.add(operation));
        }
        assertEquals(34, MotionDetectorProtocol.CAMERA_LAYOUT);
        assertEquals(CameraRuntimeHost.MOTION_LAYOUT, MotionDetectorProtocol.CAMERA_LAYOUT);
        assertEquals(35, CameraRuntimeHost.REFRESH_OEM_PACKAGE);
    }
}
