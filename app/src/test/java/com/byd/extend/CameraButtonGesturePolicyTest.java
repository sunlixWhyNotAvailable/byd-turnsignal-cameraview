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
    public void singleOnlyBindingDoesNotWaitForAnUnassignedDouble() {
        CameraButtonGesturePolicy policy = policy();
        List<CameraButtonGesturePolicy.Assignment> bindings = assignments(
                assignment(CameraButtonBindings.Action.ReverseSource, 42,
                        CameraButtonBindings.Press.Single, 1));
        assertTrue(down(policy, 42, 100, bindings).consumed);
        assertEquals(actions(CameraButtonBindings.Action.ReverseSource),
                up(policy, 42, 100, 150, bindings).actions);
        assertTrue(policy.advance(451, bindings).actions.isEmpty());

        down(policy, 42, 1000, bindings);
        up(policy, 42, 1000, 1050, bindings);
        down(policy, 42, 1350, bindings);
        CameraButtonGesturePolicy.Result result = up(policy, 42, 1350, 1380, bindings);
        assertEquals(actions(CameraButtonBindings.Action.ReverseSource), result.actions);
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
        assertEquals(actions(CameraButtonBindings.Action.HazardThanks),
                up(singlePolicy, 42, 100, 150, singleBinding).actions);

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
