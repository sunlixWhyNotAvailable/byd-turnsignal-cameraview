package com.byd.extend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class CameraOverlayPriorityPolicyTest {
    @Test public void objectsClearIndependentlyAndReturnCancelsOnlyOwnDeadline() {
        BlindObjectHold left = new BlindObjectHold();
        BlindObjectHold right = new BlindObjectHold();
        assertTrue(left.update(true, true, 1, 2, 0));
        assertTrue(right.update(true, true, 1, 2, 0));
        assertTrue(right.update(true, true, 2, 2, 50));
        assertTrue(left.update(true, true, 0, 2, 100));
        assertTrue(left.update(true, true, 0, 2, 1100));
        assertTrue(right.update(true, true, 1, 2, 1100));
        assertEquals(2100, left.nextDeadline());
        assertEquals(0, right.nextDeadline());
        assertTrue(left.update(true, true, 1, 2, 2000));
        assertEquals(0, left.nextDeadline());
        assertTrue(right.update(true, true, 1, 2, 3100));
        assertTrue(right.update(true, true, 0, 2, 3200));
        assertEquals(5200, right.nextDeadline());
        assertFalse(left.update(true, true, 0, 0, 3300));
        assertTrue(right.update(true, true, 0, 2, 5199));
        assertFalse(right.update(true, true, 0, 2, 5200));
    }

    @Test public void presenceAloneDoesNotRaiseTheWarningOrChangeTheLegacyTurnFilter() {
        int pulse = CameraShellProtocol.WARNING_MODE_PULSE;
        assertEquals(CameraShellProtocol.WARNING_EDGE_NONE,
                BlindSpotOverlayController.warningEdge(pulse, true, 2, true, 1, true, 2));
        assertEquals(CameraShellProtocol.WARNING_EDGE_RIGHT,
                BlindSpotOverlayController.warningEdge(pulse, true, 4, true, 1, true, 2));
        assertEquals(0, BlindSpotOverlayController.desiredCameraMask(true, 2, 20, 0,
                true, 0, 30, false, 0, 0, false, 0, false, 0, true, true, 1, true, 2));
    }

    @Test public void unknownOrBlockedObjectCannotArmOrReviveAHold() {
        BlindObjectHold side = new BlindObjectHold();
        assertFalse(side.update(true, false, 2, 5, 0));
        assertFalse(side.update(true, true, 3, 5, 0));
        assertTrue(side.update(true, true, 2, 5, 1));
        assertFalse(side.update(true, true, -1, 5, 2));
        assertFalse(side.update(true, true, 0, 5, 3));
        assertTrue(side.update(true, true, 2, 5, 4));
        assertTrue(side.update(true, true, 0, 5, 5));
        assertEquals(5005, side.nextDeadline());
        assertFalse(side.update(false, true, 0, 5, 6));
        assertFalse(side.update(true, true, 0, 5, 7));
    }

    @Test public void turnSignalCanOutlastAnObjectAndKeepsItsOwnShortHold() {
        int left = CameraProfile.of(CameraProfile.REAR_LEFT).bit();
        int turn = BlindSpotOverlayController.desiredCameraMask(true, 2, 20, 0,
                true, 0, 30, false, 0, 0, false, 0, false, 0, false, true, 0, true, 0);
        assertEquals(left, turn);
        assertEquals(0, BlindSpotOverlayController.desiredCameraMask(true, 2, 20, 0,
                true, 0, 30, false, 0, 0, false, 0, false, 0, true, true, 0, true, 2));
        assertEquals(left, BlindSpotOverlayController.desiredCameraMask(true, 2, 20, 0,
                true, 0, 30, false, 0, 0, false, 0, false, 0, true, false, -1, true, 0));
        BlindCameraHold shortTurn = new BlindCameraHold();
        BlindObjectHold object = new BlindObjectHold();
        assertTrue(object.update(true, true, 2, 2, 0));
        assertTrue(object.update(true, true, 0, 2, 100));
        shortTurn.acceptEnd(200, 2, 2, turn, 200);
        assertFalse(object.update(true, true, 0, 2, 2100));
        assertEquals(left, shortTurn.retainedMask(1, 0, left, 2100));
        assertEquals(0, shortTurn.retainedMask(1, 0, left, 3200));
    }

    @Test public void reversePriorityBlocksBlindSpotAndTracksBothEdges() {
        boolean blocked = BlindSpotOverlayController.isHardBlocked(
                false, false, true);
        assertTrue(blocked);
        assertEquals(1, BlindSpotOverlayController.hardBlockEdge(false, blocked));
        assertEquals(-1, BlindSpotOverlayController.hardBlockEdge(blocked, false));
        assertFalse(BlindSpotOverlayController.isHardBlocked(false, false, false));
    }

    @Test public void parkingCoexistenceOnlyOverridesReversePriority() {
        assertTrue(ParkingCameraController.isHardBlocked(false, false, true, false));
        assertFalse(ParkingCameraController.isHardBlocked(false, false, true, true));
        assertTrue(ParkingCameraController.isHardBlocked(true, false, true, true));
    }
}
