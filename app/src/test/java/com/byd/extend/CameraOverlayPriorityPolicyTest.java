package com.byd.extend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class CameraOverlayPriorityPolicyTest {
    @Test public void onlyTheMatchingWindowCanCancelBeforeBinder() {
        int left = CameraProfile.REAR_LEFT;
        TurnSignalController.BlindHide queued = new TurnSignalController.BlindHide(left, 3, 5);
        assertFalse(queued.cancel(CameraProfile.REAR_RIGHT, 3, 5));
        assertFalse(queued.cancel(left, 4, 5));
        assertFalse(queued.cancel(left, 3, 6));
        assertTrue(queued.cancel(left, 3, 5));
        assertFalse(queued.begin());

        TurnSignalController.BlindHide sent = new TurnSignalController.BlindHide(left, 3, 5);
        assertTrue(sent.begin());
        assertFalse(sent.cancel(left, 3, 5));
        assertFalse(sent.begin());
        assertEquals(BlindSpotOverlayController.VISIBILITY_COMPLETION_APPLY,
                BlindSpotOverlayController.visibilityCompletionAction(7, 7, true, false, true, true));
        assertEquals(BlindSpotOverlayController.VISIBILITY_COMPLETION_PAUSE,
                BlindSpotOverlayController.visibilityCompletionAction(7, 7, true, false, false, true));
        assertEquals(BlindSpotOverlayController.VISIBILITY_COMPLETION_STALE,
                BlindSpotOverlayController.visibilityCompletionAction(8, 7, true, false, true, true));
    }

    @Test public void warningDowngradeRetainsObjectUntilClear() {
        BlindObjectHold side = new BlindObjectHold();
        assertTrue(side.update(true, true, 2, 1, 100));
        assertTrue(side.update(true, true, 1, 1, 200));
        assertEquals(0, side.nextDeadline());
        assertTrue(side.update(true, true, 0, 1, 1500));
        assertEquals(2500, side.nextDeadline());
        assertFalse(side.update(true, true, 0, 1, 2500));
    }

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

    @Test public void presenceOpensCameraButOnlyLevelTwoWarns() {
        int pulse = CameraShellProtocol.WARNING_MODE_PULSE;
        assertEquals(CameraShellProtocol.WARNING_EDGE_NONE,
                BlindSpotOverlayController.warningEdge(pulse, true, 2, true, 1, true, 2));
        assertEquals(CameraShellProtocol.WARNING_EDGE_RIGHT,
                BlindSpotOverlayController.warningEdge(pulse, true, 4, true, 1, true, 2));
        for (int direction : new int[]{2, 4}) {
            int side = CameraProfile.of(direction == 2 ? CameraProfile.REAR_LEFT : CameraProfile.REAR_RIGHT).bit();
            for (int level : new int[]{0, 1, 2, 1, 0, -1}) {
                assertEquals(level == 0 ? 0 : side,
                        BlindSpotOverlayController.desiredCameraMask(true, direction, 20, 0,
                            true, 0, 30, false, 0, 0, false, 0, false, 0, true,
                            true, direction == 2 ? level : 2, true, direction == 4 ? level : 2));
            }
        }
        assertEquals(CameraProfile.of(CameraProfile.REAR_RIGHT).bit(),
                BlindSpotOverlayController.desiredCameraMask(true, 2, 20, 145,
                        true, 0, 30, false, 0, 0, false, 0, true, 135, true, true, 0, true, 0));
    }

    @Test public void hazardRetainsIndependentObjectAndHoldWithoutArmingTurn() {
        BlindObjectHold left = new BlindObjectHold();
        BlindObjectHold right = new BlindObjectHold();
        assertTrue(left.update(BlindSpotOverlayController.allowsBsd(true, 2), true, 1, 1, 0));
        boolean hazard = BlindSpotOverlayController.allowsBsd(true, 6);
        assertTrue(left.update(hazard, true, 1, 1, 50));
        assertFalse(right.update(hazard, true, 0, 1, 50));
        assertTrue(right.update(hazard, true, 2, 1, 75));
        assertTrue(left.update(hazard, true, 0, 1, 100));
        assertTrue(left.update(BlindSpotOverlayController.allowsBsd(true, 1), true, 0, 1, 1099));
        assertFalse(left.update(hazard, true, 0, 1, 1100));
        assertFalse(right.update(BlindSpotOverlayController.allowsBsd(false, 6), true, 2, 1, 1100));
        for (int value : new int[]{-1, 0, 3, 5, 7, 8, 9, 10})
            assertFalse(BlindSpotOverlayController.allowsBsd(true, value));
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
