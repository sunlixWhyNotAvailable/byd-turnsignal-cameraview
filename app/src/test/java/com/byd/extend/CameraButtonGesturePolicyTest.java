package com.byd.extend;

import android.view.KeyEvent;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = android.app.Application.class)
public final class CameraButtonGesturePolicyTest {

    private static final long HOLD = 400L;
    private static final long DOUBLE = 300L;
    private static final int[][] NATIVE_LONG_PAIRS = {
            {294, -1}, {305, 306}, {304, 312}, {88, 303}, {87, 302}, {353, -1}
    };

    @Test
    public void unmatchedPhysicalTapReturnsOnlyAfterDoubleWindow() {
        CameraButtonGesturePolicy policy = policy();
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.MirrorVisibility, 293,
                        CameraButtonBindings.Press.Double, 1));
        KeyEvent down = physical(KeyEvent.ACTION_DOWN, 293, 100, 100, 0);
        KeyEvent up = physical(KeyEvent.ACTION_UP, 293, 100, 130, 0);
        assertTrue(policy.onKey(down, 100, bindings, true, false).consumed);
        assertTrue(policy.onKey(up, 130, bindings, true, false).stock.isEmpty());
        assertTrue(policy.advance(430, bindings).stock.isEmpty());
        CameraButtonGesturePolicy.Result single = policy.advance(431, bindings);
        assertTrue(single.actions.isEmpty());
        assertEquals(1, single.stock.size());
        assertTrue(SteeringKeyReplay.valid(single.stock.get(0)));
        assertEquals(293, single.stock.get(0).get(0).getKeyCode());
        assertEquals(down.getScanCode(), single.stock.get(0).get(0).getScanCode());
        assertEquals(up.getEventTime(), single.stock.get(0).get(1).getEventTime());
        assertTrue(policy.advance(1000, bindings).stock.isEmpty());

        policy.onKey(physical(KeyEvent.ACTION_DOWN, 293, 1100, 1100, 0), 1100, bindings, true, false);
        policy.onKey(physical(KeyEvent.ACTION_UP, 293, 1100, 1140, 0), 1140, bindings, true, false);
        policy.onKey(physical(KeyEvent.ACTION_DOWN, 293, 1250, 1250, 0), 1250, bindings, true, false);
        CameraButtonGesturePolicy.Result doubleTap = policy.onKey(
                physical(KeyEvent.ACTION_UP, 293, 1250, 1280, 0), 1280, bindings, true, false);
        assertEquals(actions(CameraButtonBindings.Action.MirrorVisibility), doubleTap.actions);
        assertTrue(doubleTap.stock.isEmpty());
    }

    @Test
    public void unavailableHelperPassesWholePressAndRecoveryOwnsNextPress() {
        CameraButtonGesturePolicy policy = policy();
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.MirrorVisibility, 293,
                        CameraButtonBindings.Press.Hold, 1));
        assertFalse(policy.onKey(physical(KeyEvent.ACTION_DOWN, 293, 100, 100, 0),
                100, bindings, false, false).consumed);
        assertFalse(policy.onKey(physical(KeyEvent.ACTION_UP, 293, 100, 150, 0),
                150, bindings, true, false).consumed);
        assertTrue(policy.onKey(physical(KeyEvent.ACTION_DOWN, 293, 200, 200, 0),
                200, bindings, true, false).consumed);
        CameraButtonGesturePolicy.Result shortPress = policy.onKey(
                physical(KeyEvent.ACTION_UP, 293, 200, 230, 0), 230, bindings, true, false);
        assertTrue(shortPress.stock.isEmpty());
        shortPress = policy.advance(531, bindings);
        assertTrue(SteeringKeyReplay.valid(shortPress.stock.get(0)));
        assertTrue(shortPress.actions.isEmpty());
    }

    @Test
    public void trainedNativeHoldSurvivesStorageAndOverridesLegacyAliases() {
        android.content.SharedPreferences preferences = RuntimeEnvironment.getApplication()
                .getSharedPreferences("training_test", 0);
        assertTrue(SteeringKeyTraining.save(preferences,
                new SteeringKeyTraining(293, SteeringKeyTraining.SKIP, 309, "Mute")));
        CameraButtonGesturePolicy policy = policy();
        policy.setTraining(SteeringKeyTraining.load(preferences));
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.MirrorVisibility, 293,
                        CameraButtonBindings.Press.Hold, 1));
        CameraButtonGesturePolicy.Result nativeDown = policy.onKey(
                physical(KeyEvent.ACTION_DOWN, 309, 100, 100, 0), 100, bindings, true, false);
        assertEquals(actions(CameraButtonBindings.Action.MirrorVisibility), nativeDown.actions);
        SteeringKeyTraining.remove(preferences, 293);
        policy.setTraining(SteeringKeyTraining.load(preferences));
        assertTrue(policy.onKey(physical(KeyEvent.ACTION_UP, 309, 100, 120, 0),
                120, bindings, true, false).consumed);
        assertFalse(policy.onKey(physical(KeyEvent.ACTION_DOWN, 309, 200, 200, 0),
                200, bindings, true, false).consumed);
        assertTrue(SteeringKeyTraining.load(preferences).isEmpty());
        assertTrue(bindings.get(0).binding.isAssigned());
    }

    @Test
    public void nativeDoubleConsumesItsTwoOrdinaryLegsWithoutRepeatingThem() {
        CameraButtonGesturePolicy policy = policy();
        policy.setTraining(java.util.Collections.singletonList(
                new SteeringKeyTraining(293, 309, -1, "")));
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.MirrorVisibility, 293,
                        CameraButtonBindings.Press.Double, 1));
        down(policy, 293, 100, bindings);
        assertTrue(up(policy, 293, 100, 140, bindings).stock.isEmpty());
        assertTrue(down(policy, 293, 200, bindings).stock.isEmpty());
        assertTrue(up(policy, 293, 200, 230, bindings).stock.isEmpty());
        CameraButtonGesturePolicy.Result triggered = down(policy, 309, 240, bindings);
        assertEquals(actions(CameraButtonBindings.Action.MirrorVisibility), triggered.actions);
        assertTrue(triggered.stock.isEmpty());
        assertTrue(up(policy, 309, 240, 245, bindings).consumed);
        assertTrue(policy.advance(600, bindings).stock.isEmpty());
    }

    private static KeyEvent physical(int action, int code, long down, long time, int repeats) {
        return new KeyEvent(down, time, action, code, repeats, 0, 2, 288, 0,
                android.view.InputDevice.SOURCE_KEYBOARD);
    }

    @Test
    public void singleOnlyBindingWaitsAndReplaysAnUnassignedDouble() {
        CameraButtonGesturePolicy policy = policy();
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.ReverseSource, 42,
                        CameraButtonBindings.Press.Single, 1));
        assertTrue(down(policy, 42, 100, bindings).consumed);
        assertTrue(up(policy, 42, 100, 150, bindings).actions.isEmpty());
        assertTrue(policy.advance(450, bindings).actions.isEmpty());
        assertEquals(actions(CameraButtonBindings.Action.ReverseSource), policy.advance(451, bindings).actions);

        down(policy, 42, 1000, bindings);
        up(policy, 42, 1000, 1050, bindings);
        down(policy, 42, 1350, bindings);
        CameraButtonGesturePolicy.Result result = up(policy, 42, 1350, 1380, bindings);
        assertTrue(result.actions.isEmpty());
        assertSequence(result.stock.get(0),
                physical(KeyEvent.ACTION_DOWN, 42, 1000, 1000, 0),
                physical(KeyEvent.ACTION_UP, 42, 1000, 1050, 0),
                physical(KeyEvent.ACTION_DOWN, 42, 1350, 1350, 0),
                physical(KeyEvent.ACTION_UP, 42, 1350, 1380, 0));
        assertTrue(policy.advance(2000, bindings).actions.isEmpty());
    }

    @Test
    public void doubleAndTripleClassifyOncePerPhysicalKey() {
        CameraButtonGesturePolicy policy = policy();
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.MirrorSource, 42,
                        CameraButtonBindings.Press.Double, 1),
                assignment(CameraButtonBindings.Action.MirrorVisibility, 42,
                        CameraButtonBindings.Press.Double, 1),
                assignment(CameraButtonBindings.Action.ReverseSource, 42,
                        CameraButtonBindings.Press.Single, 1));
        down(policy, 42, 100, bindings); up(policy, 42, 100, 140, bindings);
        down(policy, 42, 200, bindings);
        assertEquals(actions(CameraButtonBindings.Action.MirrorSource,
                        CameraButtonBindings.Action.MirrorVisibility),
                up(policy, 42, 200, 240, bindings).actions);

        down(policy, 42, 300, bindings); up(policy, 42, 300, 340, bindings);
        assertTrue(policy.advance(640, bindings).actions.isEmpty());
        assertEquals(actions(CameraButtonBindings.Action.ReverseSource),
                policy.advance(641, bindings).actions);
    }

    @Test
    public void hazardThanksClassifiesSteeringSingleDoubleAndHold() {
        CameraButtonGesturePolicy singlePolicy = policy();
        List<CameraButtonGesturePolicy.Assignment> singleBinding = assignments(
                assignment(CameraButtonBindings.Action.HazardThanks, 42,
                        CameraButtonBindings.Press.Single, 1));
        down(singlePolicy, 42, 100, singleBinding);
        assertTrue(up(singlePolicy, 42, 100, 150, singleBinding).actions.isEmpty());
        assertEquals(actions(CameraButtonBindings.Action.HazardThanks),
                singlePolicy.advance(451, singleBinding).actions);

        CameraButtonGesturePolicy doublePolicy = policy();
        List<CameraButtonGesturePolicy.Assignment> doubleBinding = assignments(
                assignment(CameraButtonBindings.Action.HazardThanks, 42,
                        CameraButtonBindings.Press.Double, 1));
        down(doublePolicy, 42, 100, doubleBinding);
        up(doublePolicy, 42, 100, 140, doubleBinding);
        down(doublePolicy, 42, 200, doubleBinding);
        assertEquals(actions(CameraButtonBindings.Action.HazardThanks),
                up(doublePolicy, 42, 200, 240, doubleBinding).actions);

        CameraButtonGesturePolicy holdPolicy = policy();
        List<CameraButtonGesturePolicy.Assignment> holdBinding = assignments(
                assignment(CameraButtonBindings.Action.HazardThanks, 42,
                        CameraButtonBindings.Press.Hold, 1));
        down(holdPolicy, 42, 100, holdBinding);
        assertEquals(actions(CameraButtonBindings.Action.HazardThanks),
                holdPolicy.advance(500, holdBinding).actions);
    }

    @Test
    public void timerAndNativeAliasesEmitOneHoldAndNextDownStartsFresh() {
        for (int[] pair : NATIVE_LONG_PAIRS) {
            CameraButtonGesturePolicy policy = policy();
            List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                    assignment(CameraButtonBindings.Action.MirrorSource, pair[0],
                            CameraButtonBindings.Press.Hold, 1));
            down(policy, pair[0], 100, bindings);
            assertEquals(actions(CameraButtonBindings.Action.MirrorSource),
                    policy.advance(500, bindings).actions);
            if (pair[1] >= 0) {
                assertTrue(event(policy, pair[1], KeyEvent.ACTION_DOWN, 0,
                        false, 500, 510, bindings).actions.isEmpty());
                up(policy, pair[0], 100, 550, bindings);
                assertTrue(event(policy, pair[1], KeyEvent.ACTION_UP, 0,
                        false, 500, 560, bindings).actions.isEmpty());
            } else {
                up(policy, pair[0], 100, 550, bindings);
            }

            down(policy, pair[0], 600, bindings);
            assertEquals(actions(CameraButtonBindings.Action.MirrorSource),
                    policy.advance(1000, bindings).actions);
        }
    }

    private static CameraButtonGesturePolicy policy() {
        return new CameraButtonGesturePolicy(HOLD, DOUBLE);
    }

    @Test public void unmatchedLongHoldStreamsLiveTailsBeyondThreeSeconds() {
        CameraButtonGesturePolicy policy = policy();
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.MirrorVisibility, 293, CameraButtonBindings.Press.Double, 1));
        down(policy, 293, 100, bindings);
        CameraButtonGesturePolicy.Result classified = policy.advance(500, bindings);
        assertEquals(1, classified.continuations.size());
        SteeringKeyReplay.Part first = classified.continuations.get(0);
        assertFalse(first.end);
        SteeringKeyReplay.Sequence sequence = new SteeringKeyReplay.Sequence();
        sequence.accept(first.events);
        for (int at = 600; at <= 10600; at += 1000) {
            CameraButtonGesturePolicy.Result repeated = event(policy, 293, KeyEvent.ACTION_DOWN,
                    at / 100, false, 100, at, bindings);
            assertEquals(1, repeated.continuations.size());
            assertEquals(first.id, repeated.continuations.get(0).id);
            sequence.accept(repeated.continuations.get(0).events);
            assertTrue(policy.advance(at + 1, bindings).continuations.isEmpty());
        }
        CameraButtonGesturePolicy.Result released = up(policy, 293, 100, 10700, bindings);
        assertTrue(released.stock.isEmpty());
        assertEquals(1, released.continuations.size());
        assertTrue(released.continuations.get(0).end);
        assertEquals(1, released.continuations.get(0).events.size());
        sequence.accept(released.continuations.get(0).events);
        assertTrue(sequence.complete());
    }

    @Test public void streamedTailRetainsPhysicalIdentityAndCancelsOnReset() {
        CameraButtonGesturePolicy policy = policy();
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.MirrorVisibility, 293, CameraButtonBindings.Press.Double, 1));
        down(policy, 293, 100, bindings);
        SteeringKeyReplay.Part first = policy.advance(500, bindings).continuations.get(0);
        SteeringKeyReplay.Sequence sequence = new SteeringKeyReplay.Sequence();
        sequence.accept(first.events);
        org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> sequence.accept(
                java.util.Collections.singletonList(physical(KeyEvent.ACTION_UP, 293, 200, 600, 0))));
        assertFalse(sequence.complete());
        policy.reset();
        SteeringKeyReplay.Part cancel = policy.takeCancellations().continuations.get(0);
        assertEquals(first.id, cancel.id);
        assertTrue(cancel.end);
        assertTrue(cancel.events.isEmpty());
        assertTrue(policy.takeCancellations().continuations.isEmpty());
    }

    @Test public void trainedSingleDoesNotRunForTheOtherApplicationsDouble() {
        CameraButtonGesturePolicy policy = policy();
        policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, -1, 309, "Star")));
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1));
        KeyEvent[] input = {
                physical(KeyEvent.ACTION_DOWN, 293, 100, 100, 0),
                physical(KeyEvent.ACTION_UP, 293, 100, 140, 0),
                physical(KeyEvent.ACTION_DOWN, 293, 200, 200, 0),
                physical(KeyEvent.ACTION_UP, 293, 200, 230, 0)
        };
        CameraButtonGesturePolicy.Result result = null;
        for (KeyEvent event : input) {
            result = policy.onKey(event, event.getEventTime(), bindings, true, false);
            assertTrue(result.consumed);
            assertTrue(result.actions.isEmpty());
            assertTrue(result.additionalActions.isEmpty());
        }
        assertTrue(result.stock.isEmpty());
        result = policy.advance(531, bindings);
        assertTrue(result.actions.isEmpty());
        assertEquals(1, result.stock.size());
        assertSequence(result.stock.get(0), input);
        assertTrue(policy.advance(1000, bindings).actions.isEmpty());
        down(policy, 293, 1100, bindings);
        assertTrue(up(policy, 293, 1100, 1140, bindings).actions.isEmpty());
        assertEquals(actions(CameraButtonBindings.Action.HazardThanks), policy.advance(1441, bindings).actions);
    }

    @Test public void delayedNativeHoldSuppressesSingleAndPreservesUnassignedInput() {
        for (boolean assigned : new boolean[] { false, true }) {
            CameraButtonGesturePolicy policy = policy();
            policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, -1, 309, "Star")));
            List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                    assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1));
            if (assigned) bindings.add(assignment(CameraButtonBindings.Action.MirrorVisibility, 293,
                    CameraButtonBindings.Press.Hold, 1));
            KeyEvent first = physical(KeyEvent.ACTION_DOWN, 293, 100, 100, 0);
            KeyEvent released = physical(KeyEvent.ACTION_UP, 293, 100, 140, 0);
            assertTrue(policy.onKey(first, 100, bindings, true, false).actions.isEmpty());
            assertTrue(policy.onKey(released, 140, bindings, true, false).actions.isEmpty());
            KeyEvent held = physical(KeyEvent.ACTION_DOWN, 309, 200, 200, 0);
            KeyEvent heldUp = physical(KeyEvent.ACTION_UP, 309, 200, 240, 0);
            CameraButtonGesturePolicy.Result started = policy.onKey(held, 200, bindings, true, false);
            CameraButtonGesturePolicy.Result ended = policy.onKey(heldUp, 240, bindings, true, false);
            assertEquals(assigned ? actions(CameraButtonBindings.Action.MirrorVisibility) : actions(), started.actions);
            assertTrue(ended.actions.isEmpty());
            if (assigned) {
                assertTrue(started.continuations.isEmpty());
                assertTrue(ended.continuations.isEmpty());
                assertTrue(ended.stock.isEmpty());
            } else {
                assertTrue(started.stock.isEmpty());
                assertTrue(started.continuations.isEmpty());
                assertSequence(ended.stock.get(0), first, released, held, heldUp);
            }
            assertTrue(policy.advance(1000, bindings).actions.isEmpty());
            assertTrue(policy.advance(1001, bindings).stock.isEmpty());
        }
    }

    @Test public void unassignedNativeDoubleKeepsItsOrdinaryLegsAndFallbackIsNotSingle() {
        for (boolean nativeEvent : new boolean[] { false, true }) {
            CameraButtonGesturePolicy policy = policy();
            policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, 309, -1, "Star")));
            List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                    assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1));
            List<KeyEvent> input = new ArrayList<>(Arrays.asList(
                    physical(KeyEvent.ACTION_DOWN, 293, 100, 100, 0),
                    physical(KeyEvent.ACTION_UP, 293, 100, 140, 0),
                    physical(KeyEvent.ACTION_DOWN, 293, 200, 200, 0),
                    physical(KeyEvent.ACTION_UP, 293, 200, 230, 0)));
            for (KeyEvent event : input) {
                CameraButtonGesturePolicy.Result result = policy.onKey(event, event.getEventTime(), bindings, true, false);
                assertTrue(result.actions.isEmpty());
                assertTrue(result.stock.isEmpty());
            }
            List<KeyEvent> replay;
            if (nativeEvent) {
                KeyEvent down = physical(KeyEvent.ACTION_DOWN, 309, 240, 240, 0);
                KeyEvent up = physical(KeyEvent.ACTION_UP, 309, 240, 245, 0);
                CameraButtonGesturePolicy.Result head = policy.onKey(down, 240, bindings, true, false);
                CameraButtonGesturePolicy.Result tail = policy.onKey(up, 245, bindings, true, false);
                assertTrue(head.actions.isEmpty());
                assertTrue(tail.actions.isEmpty());
                assertTrue(head.stock.isEmpty());
                assertTrue(head.continuations.isEmpty());
                replay = tail.stock.get(0);
                input.add(down);
                input.add(up);
            } else {
                CameraButtonGesturePolicy.Result fallback = policy.advance(531, bindings);
                assertTrue(fallback.actions.isEmpty());
                replay = fallback.stock.get(0);
            }
            assertSequence(replay, input.toArray(new KeyEvent[0]));
            assertTrue(policy.advance(1000, bindings).actions.isEmpty());
        }
    }

    @Test public void unassignedTimedHoldLeavesTheNativeAliasForOtherApplications() {
        CameraButtonGesturePolicy policy = policy();
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.HazardThanks, 305, CameraButtonBindings.Press.Single, 1));
        down(policy, 305, 100, bindings);
        CameraButtonGesturePolicy.Result held = policy.advance(500, bindings);
        assertTrue(held.actions.isEmpty());
        SteeringKeyReplay.Sequence replay = new SteeringKeyReplay.Sequence();
        replay.accept(held.continuations.get(0).events);
        CameraButtonGesturePolicy.Result released = up(policy, 305, 100, 600, bindings);
        assertTrue(released.actions.isEmpty());
        replay.accept(released.continuations.get(0).events);
        assertTrue(replay.complete());
        assertFalse(down(policy, 306, 610, bindings).consumed);
        assertFalse(up(policy, 306, 610, 650, bindings).consumed);
        assertTrue(policy.advance(1000, bindings).actions.isEmpty());
    }

    @Test public void pendingSingleReplaysAfterItsAssignmentIsRemoved() {
        CameraButtonGesturePolicy policy = policy();
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1));
        down(policy, 293, 100, bindings);
        up(policy, 293, 100, 140, bindings);
        policy.bindingsChanged(assignments());
        CameraButtonGesturePolicy.Result result = policy.advance(441, assignments());
        assertTrue(result.actions.isEmpty());
        assertSequence(result.stock.get(0), physical(KeyEvent.ACTION_DOWN, 293, 100, 100, 0),
                physical(KeyEvent.ACTION_UP, 293, 100, 140, 0));
        assertFalse(policy.onKey(physical(KeyEvent.ACTION_DOWN, 293, 1000, 1000, 0),
                1000, bindings, false, false).consumed);
        assertFalse(policy.onKey(physical(KeyEvent.ACTION_UP, 293, 1000, 1040, 0),
                1040, bindings, true, false).consumed);
    }

    @Test public void tapThenNativeHoldRemainsTwoGesturesInEitherAliasOrdering() {
        for (int doubleCode : new int[] { -1, 309 }) {
            for (boolean beforeUp : new boolean[] { false, true }) {
                for (boolean assignedHold : new boolean[] { false, true }) {
                    CameraButtonGesturePolicy policy = policy();
                    policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, doubleCode, 310, "Star")));
                    List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                            assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1),
                            assignment(CameraButtonBindings.Action.MirrorSource, 293, CameraButtonBindings.Press.Double, 1));
                    if (assignedHold) bindings.add(assignment(CameraButtonBindings.Action.MirrorVisibility, 293,
                            CameraButtonBindings.Press.Hold, 1));
                    down(policy, 293, 100, bindings);
                    assertTrue(up(policy, 293, 100, 140, bindings).actions.isEmpty());
                    assertTrue(down(policy, 293, 200, bindings).actions.isEmpty());
                    if (!beforeUp) assertTrue(up(policy, 293, 200, 230, bindings).actions.isEmpty());
                    long at = beforeUp ? 220 : 240;
                    CameraButtonGesturePolicy.Result held = down(policy, 310, at, bindings);
                    assertEquals(assignedHold ? actions(CameraButtonBindings.Action.HazardThanks,
                            CameraButtonBindings.Action.MirrorVisibility) : actions(CameraButtonBindings.Action.HazardThanks),
                            held.actions);
                    if (beforeUp) assertTrue(up(policy, 293, 200, 230, bindings).actions.isEmpty());
                    CameraButtonGesturePolicy.Result released = up(policy, 310, at, 245, bindings);
                    assertTrue(released.actions.isEmpty());
                    if (!assignedHold) {
                        KeyEvent ordinaryDown = physical(KeyEvent.ACTION_DOWN, 293, 200, 200, 0);
                        KeyEvent ordinaryUp = physical(KeyEvent.ACTION_UP, 293, 200, 230, 0);
                        KeyEvent nativeDown = physical(KeyEvent.ACTION_DOWN, 310, at, at, 0);
                        KeyEvent nativeUp = physical(KeyEvent.ACTION_UP, 310, at, 245, 0);
                        assertSequence(released.stock.get(0), beforeUp
                                ? new KeyEvent[] { ordinaryDown, nativeDown, ordinaryUp, nativeUp }
                                : new KeyEvent[] { ordinaryDown, ordinaryUp, nativeDown, nativeUp });
                    }
                    assertTrue(policy.advance(1000, bindings).actions.isEmpty());
                }
            }
        }
    }

    @Test public void nativeDoubleUsesFirstLegBindingsBeforeAndAfterSecondUp() {
        for (boolean beforeUp : new boolean[] { false, true }) {
            CameraButtonGesturePolicy policy = policy();
            policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, 309, -1, "Star")));
            List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                    assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1));
            down(policy, 293, 100, bindings);
            up(policy, 293, 100, 140, bindings);
            bindings.add(assignment(CameraButtonBindings.Action.MirrorSource, 293, CameraButtonBindings.Press.Double, 1));
            policy.bindingsChanged(bindings);
            down(policy, 293, 200, bindings);
            if (!beforeUp) up(policy, 293, 200, 230, bindings);
            long at = beforeUp ? 220 : 240;
            assertTrue(down(policy, 309, at, bindings).actions.isEmpty());
            if (beforeUp) up(policy, 293, 200, 230, bindings);
            CameraButtonGesturePolicy.Result ended = up(policy, 309, at, 245, bindings);
            assertTrue(ended.actions.isEmpty());
            assertTrue(SteeringKeyReplay.valid(ended.stock.get(0)));
            assertEquals(6, ended.stock.get(0).size());
            assertTrue(policy.advance(1000, bindings).actions.isEmpty());
            assertEquals(actions(CameraButtonBindings.Action.MirrorSource), down(policy, 309, 1100, bindings).actions);
            assertTrue(up(policy, 309, 1100, 1140, bindings).actions.isEmpty());
        }
    }

    @Test public void largeUnassignedDoubleReplaysInValidBoundedFragments() {
        CameraButtonGesturePolicy policy = policy();
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1));
        List<KeyEvent> input = new ArrayList<>();
        CameraButtonGesturePolicy.Result result = null;
        for (long start : new long[] { 100, 200 }) {
            List<KeyEvent> leg = new ArrayList<>();
            leg.add(physical(KeyEvent.ACTION_DOWN, 293, start, start, 0));
            for (int repeat = 1; repeat <= 16; repeat++)
                leg.add(physical(KeyEvent.ACTION_DOWN, 293, start, start + repeat, repeat));
            leg.add(physical(KeyEvent.ACTION_UP, 293, start, start + 40, 0));
            for (KeyEvent event : leg) {
                result = policy.onKey(event, event.getEventTime(), bindings, true, false);
                assertTrue(result.actions.isEmpty());
            }
            input.addAll(leg);
        }
        assertTrue(result.stock.isEmpty());
        SteeringKeyReplay.Sequence sequence = new SteeringKeyReplay.Sequence();
        List<KeyEvent> replay = new ArrayList<>();
        long id = result.continuations.get(0).id;
        for (int i = 0; i < result.continuations.size(); i++) {
            SteeringKeyReplay.Part part = result.continuations.get(i);
            assertEquals(id, part.id);
            assertTrue(part.events.size() <= SteeringKeyReplay.MAX_EVENTS);
            assertEquals(i == result.continuations.size() - 1, part.end);
            sequence.accept(part.events);
            replay.addAll(part.events);
        }
        assertTrue(sequence.complete());
        assertEvents(replay, input.toArray(new KeyEvent[0]));
    }

    @Test public void nativeAliasFromAnotherDeviceDoesNotChangeTheActiveGesture() {
        CameraButtonGesturePolicy policy = policy();
        policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, -1, 309, "Star")));
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1));
        down(policy, 293, 100, bindings);
        assertFalse(policy.onKey(new KeyEvent(110, 110, KeyEvent.ACTION_DOWN, 309, 0, 0, 3, 288, 0,
                android.view.InputDevice.SOURCE_KEYBOARD), 110, bindings, true, false).consumed);
        assertFalse(policy.onKey(new KeyEvent(110, 120, KeyEvent.ACTION_UP, 309, 0, 0, 3, 288, 0,
                android.view.InputDevice.SOURCE_KEYBOARD), 120, bindings, true, false).consumed);
        assertTrue(up(policy, 293, 100, 140, bindings).actions.isEmpty());
        assertFalse(policy.onKey(new KeyEvent(150, 150, KeyEvent.ACTION_DOWN, 309, 0, 0, 3, 288, 0,
                android.view.InputDevice.SOURCE_KEYBOARD), 150, bindings, true, false).consumed);
        assertFalse(policy.onKey(new KeyEvent(150, 160, KeyEvent.ACTION_UP, 309, 0, 0, 3, 288, 0,
                android.view.InputDevice.SOURCE_KEYBOARD), 160, bindings, true, false).consumed);
        assertEquals(actions(CameraButtonBindings.Action.HazardThanks), policy.advance(441, bindings).actions);
    }

    @Test public void lateNativeDoubleKeepsTheResolvedPairAndThirdTapIndependent() {
        for (boolean assigned : new boolean[] { false, true }) {
            CameraButtonGesturePolicy policy = policy();
            policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, 309, -1, "Star")));
            List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                    assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1));
            if (assigned) bindings.add(assignment(CameraButtonBindings.Action.MirrorSource, 293,
                    CameraButtonBindings.Press.Double, 1));
            down(policy, 293, 100, bindings); up(policy, 293, 100, 140, bindings);
            down(policy, 293, 200, bindings); up(policy, 293, 200, 230, bindings);
            CameraButtonGesturePolicy.Result third = down(policy, 293, 240, bindings);
            assertEquals(assigned ? actions(CameraButtonBindings.Action.MirrorSource) : actions(), third.actions);
            if (!assigned) assertTrue(SteeringKeyReplay.valid(third.stock.get(0)));
            CameraButtonGesturePolicy.Result nativeDown = down(policy, 309, 250, bindings);
            assertTrue(nativeDown.consumed);
            assertTrue(nativeDown.actions.isEmpty());
            CameraButtonGesturePolicy.Result nativeUp = up(policy, 309, 250, 255, bindings);
            assertTrue(nativeUp.consumed);
            if (!assigned) assertSequence(nativeUp.stock.get(0), physical(KeyEvent.ACTION_DOWN, 309, 250, 250, 0),
                    physical(KeyEvent.ACTION_UP, 309, 250, 255, 0));
            assertTrue(up(policy, 293, 240, 280, bindings).actions.isEmpty());
            assertEquals(actions(CameraButtonBindings.Action.HazardThanks), policy.advance(581, bindings).actions);
        }
    }

    @Test public void nativeDoubleDeadlineDoesNotSwallowANewGestureButOwnsAcceptedUp() {
        CameraButtonGesturePolicy policy = policy();
        policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, 309, -1, "Star")));
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.MirrorSource, 293, CameraButtonBindings.Press.Double, 1));
        down(policy, 293, 100, bindings); up(policy, 293, 100, 140, bindings);
        down(policy, 293, 200, bindings); up(policy, 293, 200, 230, bindings);
        assertEquals(actions(CameraButtonBindings.Action.MirrorSource), policy.advance(531, bindings).actions);
        assertEquals(actions(CameraButtonBindings.Action.MirrorSource), down(policy, 309, 600, bindings).actions);
        up(policy, 309, 600, 640, bindings);

        down(policy, 293, 1000, bindings); up(policy, 293, 1000, 1040, bindings);
        down(policy, 293, 1100, bindings); up(policy, 293, 1100, 1130, bindings);
        assertEquals(actions(CameraButtonBindings.Action.MirrorSource), down(policy, 293, 1140, bindings).actions);
        assertTrue(down(policy, 309, 1150, bindings).actions.isEmpty());
        up(policy, 293, 1140, 1180, bindings);
        CameraButtonGesturePolicy.Result tail = up(policy, 309, 1150, 1600, bindings);
        assertTrue(tail.consumed);
        assertTrue(tail.actions.isEmpty());
    }

    @Test public void largeNativePrefixKeepsItsFirstRepeatAndFragmentsRemainValid() {
        CameraButtonGesturePolicy policy = policy();
        policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, 309, -1, "Star")));
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1));
        List<KeyEvent> input = new ArrayList<>();
        for (long start : new long[] { 100, 200 }) {
            input.add(physical(KeyEvent.ACTION_DOWN, 293, start, start, 0));
            for (int repeat = 1; repeat <= 16; repeat++)
                input.add(physical(KeyEvent.ACTION_DOWN, 293, start, start + repeat, repeat));
            input.add(physical(KeyEvent.ACTION_UP, 293, start, start + 40, 0));
        }
        input.add(physical(KeyEvent.ACTION_DOWN, 309, 250, 250, 0));
        input.add(physical(KeyEvent.ACTION_DOWN, 309, 250, 260, 1));
        input.add(physical(KeyEvent.ACTION_UP, 309, 250, 270, 0));
        List<KeyEvent> replay = new ArrayList<>();
        SteeringKeyReplay.Sequence sequence = new SteeringKeyReplay.Sequence();
        boolean ended = false;
        for (KeyEvent event : input) {
            CameraButtonGesturePolicy.Result result = policy.onKey(event, event.getEventTime(), bindings, true, false);
            assertTrue(result.actions.isEmpty());
            assertTrue(result.stock.isEmpty());
            for (SteeringKeyReplay.Part part : result.continuations) {
                assertTrue(part.events.size() <= SteeringKeyReplay.MAX_EVENTS);
                sequence.accept(part.events);
                replay.addAll(part.events);
                ended = part.end;
            }
        }
        assertTrue(ended);
        assertTrue(sequence.complete());
        assertEvents(replay, input.toArray(new KeyEvent[0]));
    }

    @Test public void longNativeHoldSequenceUsesContinuationsInsteadOfInvalidStockReplay() {
        CameraButtonGesturePolicy policy = policy();
        policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, -1, 309, "Star")));
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1));
        KeyEvent[] input = {
                physical(KeyEvent.ACTION_DOWN, 293, 100, 100, 0),
                physical(KeyEvent.ACTION_DOWN, 293, 100, 1100, 1),
                physical(KeyEvent.ACTION_DOWN, 293, 100, 2100, 2),
                physical(KeyEvent.ACTION_DOWN, 293, 100, 3100, 3),
                physical(KeyEvent.ACTION_UP, 293, 100, 3200, 0),
                physical(KeyEvent.ACTION_DOWN, 309, 3250, 3250, 0),
                physical(KeyEvent.ACTION_UP, 309, 3250, 3260, 0)
        };
        CameraButtonGesturePolicy.Result result = null;
        for (KeyEvent event : input) {
            result = policy.onKey(event, event.getEventTime(), bindings, true, false);
            assertTrue(result.actions.isEmpty());
            assertTrue(result.stock.isEmpty());
        }
        SteeringKeyReplay.Sequence sequence = new SteeringKeyReplay.Sequence();
        sequence.accept(result.continuations.get(0).events);
        assertTrue(sequence.complete());
        assertTrue(result.continuations.get(0).end);
        assertEvents(result.continuations.get(0).events, input);
    }

    @Test public void adoptedAliasOwnsUpAfterRemappingAndCancellationDropsBufferedReplay() {
        for (boolean assigned : new boolean[] { false, true }) {
            CameraButtonGesturePolicy policy = policy();
            policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, 309, -1, "Star")));
            List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                    assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1));
            if (assigned) bindings.add(assignment(CameraButtonBindings.Action.MirrorSource, 293,
                    CameraButtonBindings.Press.Double, 1));
            down(policy, 293, 100, bindings); up(policy, 293, 100, 140, bindings);
            down(policy, 293, 200, bindings); up(policy, 293, 200, 230, bindings);
            down(policy, 293, 240, bindings);
            assertTrue(down(policy, 309, 250, bindings).consumed);
            policy.setTraining(new ArrayList<>());
            CameraButtonGesturePolicy.Result ended = up(policy, 309, 250, 600, bindings);
            assertTrue(ended.consumed);
            assertTrue(ended.actions.isEmpty());
            assertTrue(ended.stock.isEmpty());
            assertTrue(ended.continuations.isEmpty());
        }
    }

    @Test public void unmatchedLateAliasPassesThroughIfReplayHelperDisappeared() {
        CameraButtonGesturePolicy policy = policy();
        policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, 309, -1, "Star")));
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1));
        down(policy, 293, 100, bindings); up(policy, 293, 100, 140, bindings);
        down(policy, 293, 200, bindings); up(policy, 293, 200, 230, bindings);
        down(policy, 293, 240, bindings);
        assertFalse(policy.onKey(physical(KeyEvent.ACTION_DOWN, 309, 250, 250, 0),
                250, bindings, false, false).consumed);
        assertFalse(policy.onKey(physical(KeyEvent.ACTION_UP, 309, 250, 255, 0),
                255, bindings, true, false).consumed);
    }

    @Test public void cancelledAdoptedAliasDoesNotReplayAnInvalidPhysicalSequence() {
        CameraButtonGesturePolicy policy = policy();
        policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, 309, -1, "Star")));
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.HazardThanks, 293, CameraButtonBindings.Press.Single, 1));
        down(policy, 293, 100, bindings); up(policy, 293, 100, 140, bindings);
        down(policy, 293, 200, bindings); up(policy, 293, 200, 230, bindings);
        down(policy, 293, 240, bindings); down(policy, 309, 250, bindings);
        CameraButtonGesturePolicy.Result ended = event(policy, 309, KeyEvent.ACTION_UP, 0, true, 250, 260, bindings);
        assertTrue(ended.consumed);
        assertTrue(ended.actions.isEmpty());
        assertTrue(ended.stock.isEmpty());
        assertTrue(ended.continuations.isEmpty());
    }

    @Test public void anotherResolvedPairDoesNotReplaceAnAdoptedNativeUp() {
        CameraButtonGesturePolicy policy = policy();
        policy.setTraining(Arrays.asList(new SteeringKeyTraining(293, 309, -1, "Star")));
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.MirrorSource, 293, CameraButtonBindings.Press.Double, 1));
        down(policy, 293, 100, bindings); up(policy, 293, 100, 140, bindings);
        down(policy, 293, 200, bindings); up(policy, 293, 200, 230, bindings);
        down(policy, 293, 240, bindings); down(policy, 309, 250, bindings);
        up(policy, 293, 240, 280, bindings);
        down(policy, 293, 300, bindings); up(policy, 293, 300, 330, bindings);
        assertEquals(actions(CameraButtonBindings.Action.MirrorSource), down(policy, 293, 350, bindings).actions);
        up(policy, 293, 350, 390, bindings);
        CameraButtonGesturePolicy.Result ended = up(policy, 309, 250, 600, bindings);
        assertTrue(ended.consumed);
        assertTrue(ended.actions.isEmpty());
    }

    @Test public void timedHoldCannotReplaceAnAdoptedDoubleAlias() {
        CameraButtonGesturePolicy policy = policy();
        policy.setTraining(Arrays.asList(new SteeringKeyTraining(305, 309, -1, "Star")));
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.MirrorSource, 305, CameraButtonBindings.Press.Double, 1),
                assignment(CameraButtonBindings.Action.MirrorVisibility, 305, CameraButtonBindings.Press.Hold, 1));
        down(policy, 305, 100, bindings); up(policy, 305, 100, 140, bindings);
        down(policy, 305, 200, bindings); up(policy, 305, 200, 230, bindings);
        assertEquals(actions(CameraButtonBindings.Action.MirrorSource), down(policy, 305, 240, bindings).actions);
        assertTrue(down(policy, 309, 250, bindings).consumed);
        assertEquals(actions(CameraButtonBindings.Action.MirrorVisibility), policy.advance(640, bindings).actions);
        assertTrue(up(policy, 305, 240, 700, bindings).consumed);
        CameraButtonGesturePolicy.Result ended = up(policy, 309, 250, 800, bindings);
        assertTrue(ended.consumed);
        assertTrue(ended.actions.isEmpty());
    }

    @Test public void stockAndContinuationInputKeepOneTimelineAndCleanupReleasesNow() {
        KeyEvent down = physical(KeyEvent.ACTION_DOWN, 293, 100, 100, 0);
        KeyEvent up = physical(KeyEvent.ACTION_UP, 293, 100, 140, 0);
        KeyEvent sent = SteeringKeyReplay.input(up, KeyEvent.ACTION_UP, up.getEventTime());
        assertEquals(100, sent.getDownTime());
        assertEquals(140, sent.getEventTime());
        assertEquals(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, sent.getDeviceId());
        assertEquals(up.getSource(), sent.getSource());
        KeyEvent next = physical(KeyEvent.ACTION_DOWN, 309, 250, 250, 0);
        KeyEvent nextSent = SteeringKeyReplay.input(next, KeyEvent.ACTION_DOWN, next.getEventTime());
        assertTrue(nextSent.getEventTime() > sent.getEventTime());
        assertEquals(250, nextSent.getDownTime());
        KeyEvent cleanup = SteeringKeyReplay.input(down, KeyEvent.ACTION_UP, 700);
        assertEquals(KeyEvent.ACTION_UP, cleanup.getAction());
        assertEquals(100, cleanup.getDownTime());
        assertEquals(700, cleanup.getEventTime());
    }

    private static void assertSequence(List<KeyEvent> actual, KeyEvent... expected) {
        assertTrue(SteeringKeyReplay.valid(actual));
        assertEvents(actual, expected);
    }

    private static void assertEvents(List<KeyEvent> actual, KeyEvent... expected) {
        assertEquals(expected.length, actual.size());
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i].getAction(), actual.get(i).getAction());
            assertEquals(expected[i].getKeyCode(), actual.get(i).getKeyCode());
            assertEquals(expected[i].getDownTime(), actual.get(i).getDownTime());
            assertEquals(expected[i].getEventTime(), actual.get(i).getEventTime());
            assertEquals(expected[i].getDeviceId(), actual.get(i).getDeviceId());
            assertEquals(expected[i].getScanCode(), actual.get(i).getScanCode());
            assertEquals(expected[i].getSource(), actual.get(i).getSource());
        }
    }

    private static CameraButtonGesturePolicy.Assignment assignment(
            CameraButtonBindings.Action action, int key,
            CameraButtonBindings.Press press, long token) {
        return new CameraButtonGesturePolicy.Assignment(action,
                new CameraButtonBindings.Binding(key, press), token);
    }

    private static List<CameraButtonGesturePolicy.Assignment> assignments(
            CameraButtonGesturePolicy.Assignment... values) {
        return new ArrayList<>(Arrays.asList(values));
    }

    private static java.util.Set<CameraButtonBindings.Action> actions(
            CameraButtonBindings.Action... values) {
        java.util.EnumSet<CameraButtonBindings.Action> result =
                java.util.EnumSet.noneOf(CameraButtonBindings.Action.class);
        result.addAll(Arrays.asList(values));
        return result;
    }

    private static CameraButtonGesturePolicy.Result down(CameraButtonGesturePolicy policy,
            int key, long time, List<CameraButtonGesturePolicy.Assignment> bindings) {
        return event(policy, key, KeyEvent.ACTION_DOWN, 0, false, time, time, bindings);
    }

    private static CameraButtonGesturePolicy.Result up(CameraButtonGesturePolicy policy,
            int key, long downTime, long eventTime,
            List<CameraButtonGesturePolicy.Assignment> bindings) {
        return event(policy, key, KeyEvent.ACTION_UP, 0,
                false, downTime, eventTime, bindings);
    }

    private static CameraButtonGesturePolicy.Result event(CameraButtonGesturePolicy policy,
            int key, int action, int repeats, boolean cancelled,
            long downTime, long eventTime,
            List<CameraButtonGesturePolicy.Assignment> bindings) {
        return policy.onKey(new KeyEvent(downTime, eventTime, action, key, repeats, 0, 2,
                288, cancelled ? KeyEvent.FLAG_CANCELED : 0, android.view.InputDevice.SOURCE_KEYBOARD),
                eventTime, bindings, true, false);
    }
}
