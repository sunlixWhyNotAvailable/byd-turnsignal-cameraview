package com.byd.extend;

import android.view.KeyEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** Pure classification state for global camera-button bindings. */
final class CameraButtonGesturePolicy {
    static final long TAIL_TIMEOUT_MS = 3_000L;

    static final class Assignment {
        final CameraButtonBindings.Action action;
        final CameraButtonBindings.Binding binding;
        final long contextToken;

        Assignment(CameraButtonBindings.Action action, CameraButtonBindings.Binding binding,
                long contextToken) {
            this.action = action;
            this.binding = binding;
            this.contextToken = contextToken;
        }
    }

    static final class Result {
        boolean consumed;
        CameraButtonBindings.Action learnedAction;
        int learnedKeyCode = CameraButtonBindings.UNASSIGNED;
        final EnumSet<CameraButtonBindings.Action> actions =
                EnumSet.noneOf(CameraButtonBindings.Action.class);
        final List<EnumSet<CameraButtonBindings.Action>> additionalActions = new ArrayList<>();
        final List<List<KeyEvent>> stock = new ArrayList<>();
        final List<SteeringKeyReplay.Part> continuations = new ArrayList<>();
    }

    private final long holdTimeout;
    private final long doubleTimeout;
    private final long tailTimeout;
    private final Map<Integer, ActivePress> presses = new HashMap<>();
    private final Map<Integer, PendingSingle> pendingSingles = new HashMap<>();
    private final Map<Integer, Long> lateNativeTails = new HashMap<>();
    private CameraButtonBindings.Action learningAction;
    private List<SteeringKeyTraining> training = Collections.emptyList();
    private static final java.util.concurrent.atomic.AtomicLong streams = new java.util.concurrent.atomic.AtomicLong();
    private final List<SteeringKeyReplay.Part> cancelledStreams = new ArrayList<>();

    void setTraining(List<SteeringKeyTraining> keys) {
        cancelActions();
        // Consumed UPs must still use the mapping they started with.
        training = keys;
    }

    CameraButtonGesturePolicy(long holdTimeout, long doubleTimeout) {
        this(holdTimeout, doubleTimeout, TAIL_TIMEOUT_MS);
    }

    CameraButtonGesturePolicy(long holdTimeout, long doubleTimeout, long tailTimeout) {
        this.holdTimeout = Math.max(0L, holdTimeout);
        this.doubleTimeout = Math.max(0L, doubleTimeout);
        this.tailTimeout = Math.max(0L, tailTimeout);
    }

    void beginLearning(CameraButtonBindings.Action action) {
        cancelActions();
        learningAction = action;
    }

    boolean isLearning() {
        return learningAction != null;
    }

    CameraButtonBindings.Action learningAction() {
        return learningAction;
    }

    void cancelLearning() {
        learningAction = null;
    }

    /** Drops every possible action while retaining already-consumed physical tails. */
    void cancelActions() {
        pendingSingles.clear();
        for (ActivePress press : presses.values()) {
            if (press.streamId != 0) {
                cancelledStreams.add(new SteeringKeyReplay.Part(press.streamId, Collections.emptyList(), true));
                press.streamId = 0;
                press.events.clear();
            }
            press.assignments.clear();
            press.cancelled = true;
        }
    }

    void bindingsChanged(List<Assignment> current) {
        refresh(current);
    }

    void reset() {
        cancelActions();
        learningAction = null;
        presses.clear();
        pendingSingles.clear();
        lateNativeTails.clear();
    }

    Result takeCancellations() {
        Result result = new Result();
        result.continuations.addAll(cancelledStreams);
        cancelledStreams.clear();
        return result;
    }

    Result onKey(KeyEvent event, long now, List<Assignment> current, boolean helperReady,
            boolean observing) {
        int rawKey = event.getKeyCode();
        int action = event.getAction();
        int repeats = event.getRepeatCount();
        boolean cancelled = event.isCanceled();
        long downTime = event.getDownTime();
        long eventTime = event.getEventTime();
        Result result = takeCancellations();
        refresh(current);
        SteeringKeyTraining learnedProfile = SteeringKeyTraining.find(training, rawKey);
        int key = physicalKey(rawKey);
        CameraButtonBindings.Press nativeGesture = nativeGesture(rawKey, learnedProfile);
        // A remap during a press must not release the UP of a DOWN we already consumed.
        if (action == KeyEvent.ACTION_UP || repeats > 0) {
            for (Map.Entry<Integer, ActivePress> entry : presses.entrySet()) {
                ActivePress active = entry.getValue();
                if (active.ownsTail(rawKey, downTime, event.getDeviceId())) {
                    key = entry.getKey();
                    nativeGesture = active.nativeInput != null
                            && active.nativeInput.getKeyCode() == rawKey ? active.nativeGesture : null;
                    break;
                }
            }
        }
        ActivePress liveTail = presses.get(key);
        if (liveTail != null && action == KeyEvent.ACTION_DOWN && repeats > 0
                && liveTail.ownsTail(rawKey, downTime, event.getDeviceId())) liveTail.lastSeen = now;
        expireLostPress(key, now);
        ActivePress press = presses.get(key);
        Long lateNativeTail = lateNativeTails.get(key);
        if (lateNativeTail != null && eventTime > lateNativeTail) {
            lateNativeTails.remove(key);
            lateNativeTail = null;
        }

        if (learningAction != null) {
            if (rawKey == KeyEvent.KEYCODE_BACK && press == null) return result;
            result.consumed = true;
            if (lateNativeTail != null) {
                if (nativeGesture != null) {
                    if (action == KeyEvent.ACTION_UP) lateNativeTails.remove(key);
                    return result;
                }
                if (cancelled || action != KeyEvent.ACTION_DOWN || repeats != 0) return result;
                lateNativeTails.remove(key);
            }
            if (press != null) {
                boolean freshAfterLostTail = press.expiredTimerHold
                        && action == KeyEvent.ACTION_DOWN && repeats == 0
                        && press.downTime != downTime;
                if (freshAfterLostTail) {
                    presses.remove(key);
                    press = null;
                } else {
                    if (action == KeyEvent.ACTION_DOWN) {
                        press.lastSeen = now;
                        if (nativeGesture != null) {
                            press.nativeDown = true;
                            press.nativeSeen = true;
                        } else if (press.downTime == downTime) {
                            press.ordinaryDown = true;
                        }
                    } else if (action == KeyEvent.ACTION_UP) {
                        if (nativeGesture != null) {
                            press.nativeDown = false;
                        } else if (press.downTime == downTime) {
                            press.ordinaryDown = false;
                            boolean held = press.timerHeld || (eventTime >= press.downAt
                                    && eventTime - press.downAt >= holdTimeout);
                            if (held && !press.nativeSeen
                                    && hasNativeLongAlias(key)) {
                                lateNativeTails.put(key, eventTime + doubleTimeout);
                            }
                        }
                        if (!press.ordinaryDown && !press.nativeDown) presses.remove(key);
                    }
                    return result;
                }
            }
            if (!cancelled && action == KeyEvent.ACTION_DOWN && repeats == 0) {
                CameraButtonBindings.Action learned = learningAction;
                learningAction = null;
                result.learnedAction = learned;
                result.learnedKeyCode = key;
                ActivePress tail = press == null || press.downTime != downTime
                        ? new ActivePress(downTime, eventTime, now, false,
                                nativeGesture == null, nativeGesture != null,
                                new EnumMap<>(CameraButtonBindings.Action.class))
                        : press;
                tail.cancelled = true;
                if (nativeGesture == null) tail.append(event);
                else {
                    tail.nativeInput = new KeyEvent(event);
                    tail.nativeGesture = nativeGesture;
                }
                presses.put(key, tail);
            }
            return result;
        }

        EnumMap<CameraButtonBindings.Action, Assignment> assigned = assignmentsFor(key, current);
        boolean nativeAlias = nativeGesture != null;
        if (assigned.isEmpty() && press == null
                && pendingSingles.get(key) == null
                && !(nativeAlias && lateNativeTail != null)) return result;
        if (press == null && lateNativeTail == null) {
            if (action != KeyEvent.ACTION_DOWN || repeats != 0 || cancelled || observing
                    || event.getDeviceId() < 0 || !SteeringKeyTraining.validCode(rawKey)) return result;
            if (nativeAlias && !has(assigned, nativeGesture)
                    && pendingSingles.get(key) == null) return result;
            if (!nativeAlias && learnedProfile != null
                    && !has(assigned, CameraButtonBindings.Press.Single)
                    && !recognizesDouble(assigned, learnedProfile)
                    && !recognizesHold(assigned, learnedProfile)
                    && !hasSeparateGesture(assigned, learnedProfile)) return result;
            boolean needsReplay = !has(assigned, CameraButtonBindings.Press.Single)
                    || learnedProfile != null || has(assigned, CameraButtonBindings.Press.Double)
                    || has(assigned, CameraButtonBindings.Press.Hold);
            if (needsReplay && !helperReady) return result;
        }
        result.consumed = true;
        if (press != null && (repeats > 0 || action == KeyEvent.ACTION_UP)
                && !press.ownsTail(rawKey, downTime, event.getDeviceId())
                && !(nativeAlias && lateNativeTail != null)) {
            result.consumed = false;
            return result;
        }
        if (nativeAlias) {
            onNativeLong(key, action, repeats, cancelled, downTime, eventTime, now,
                    assigned, result, nativeGesture, event);
            return result;
        }
        if (cancelled) {
            if (press != null) press.flushStream(result, true);
            pendingSingles.remove(key);
            if (action == KeyEvent.ACTION_UP && press != null
                    && press.downTime == downTime) {
                press.ordinaryDown = false;
                if (!press.nativeDown) presses.remove(key);
            } else if (press != null) {
                press.cancelled = true;
                press.assignments.clear();
            }
            return result;
        }

        if (action == KeyEvent.ACTION_DOWN) {
            if (repeats != 0) {
                if (press != null && press.ownsTail(rawKey, downTime, event.getDeviceId())) {
                    press.lastSeen = now;
                    press.append(event);
                    press.flushStream(result, false);
                }
                if (press == null) {
                    ActivePress tail = new ActivePress(downTime, eventTime, now, false,
                            true, false, new EnumMap<>(CameraButtonBindings.Action.class));
                    tail.cancelled = true;
                    presses.put(key, tail);
                }
                return result;
            }
            if (press != null && press.expiredTimerHold) {
                press.flushStream(result, true);
                presses.remove(key);
                press = null;
                if (assigned.isEmpty()) return result;
            }
            if (press != null && !press.ordinaryDown && press.nativeDown) {
                result.consumed = false;
                return result;
            }
            if (press != null) {
                press.lastSeen = now;
                press.ordinaryDown = true;
                return result;
            }
            lateNativeTails.remove(key);
            PendingSingle first = pendingSingles.remove(key);
            boolean paired = first != null && eventTime >= first.upAt
                    && eventTime - first.upAt <= doubleTimeout
                    && first.deviceId == event.getDeviceId();
            boolean second = paired && recognizesDouble(assigned, learnedProfile);
            boolean waitForNativeDouble = paired && first.prior == null
                    && hasNativeDouble(assigned, learnedProfile);
            if (first != null && !second && !waitForNativeDouble) first.finish(result);
            EnumMap<CameraButtonBindings.Action, Assignment> candidates =
                    second ? first.assignments : assigned;
            press = new ActivePress(downTime, eventTime, now, second,
                    true, false, new EnumMap<>(candidates));
            press.first = second || waitForNativeDouble ? first : null;
            press.acceptTimedHold = learnedProfile == null
                    || learnedProfile.holdCode <= 0 || learnedProfile.holdCode == rawKey;
            press.waitForDouble = recognizesDouble(candidates, learnedProfile)
                    || hasSeparateGesture(candidates, learnedProfile)
                    || (learnedProfile == null && hasNativeLongAlias(key)
                            && has(candidates, CameraButtonBindings.Press.Hold));
            press.append(event);
            presses.put(key, press);
        } else if (action == KeyEvent.ACTION_UP && press != null && press.ordinaryDown
                && press.downTime == downTime) {
            press.ordinaryDown = false;
            press.append(event);
            if (!press.nativeDown) presses.remove(key);
            if (press.cancelled) return result;
            if (press.held) {
                if (press.timerHeld && !press.nativeSeen && hasNativeLongAlias(key)) {
                    lateNativeTails.put(key, eventTime + doubleTimeout);
                }
                if (!press.executed && !press.nativeDown) press.replay(result);
            } else if (press.acceptTimedHold && eventTime >= press.downAt
                    && eventTime - press.downAt >= holdTimeout) {
                press.held = true;
                press.timerHeld = true;
                if (press.first != null) press.first.finish(result);
                if (hasNativeLongAlias(key)) {
                    lateNativeTails.put(key, eventTime + doubleTimeout);
                }
                press.executed = emit(press.assignments, CameraButtonBindings.Press.Hold, result);
                if (!press.executed) press.replay(result);
            } else if (press.second) {
                if (!emit(press.assignments, CameraButtonBindings.Press.Double, result)) {
                    press.first.finish(result);
                    press.replay(result);
                }
            } else {
                PendingSingle single = new PendingSingle(eventTime, press.assignments,
                        press.events, press.first);
                if (press.waitForDouble) pendingSingles.put(key, single);
                else single.finish(result);
            }
        }
        if (press != null) press.flushStream(result, !press.ordinaryDown && !press.nativeDown);
        return result;
    }

    Result advance(long now, List<Assignment> current) {
        Result result = takeCancellations();
        refresh(current);
        Iterator<Map.Entry<Integer, ActivePress>> active = presses.entrySet().iterator();
        while (active.hasNext()) {
            Map.Entry<Integer, ActivePress> entry = active.next();
            ActivePress press = entry.getValue();
            if (!press.expiredTimerHold && now >= press.lastSeen + tailTimeout) {
                press.flushStream(result, true);
                if (press.timerHeld && press.ordinaryDown) press.expiredTimerHold = true;
                else active.remove();
                continue;
            }
            if (!press.cancelled && !press.held && now >= press.downAt + holdTimeout) {
                if (!press.acceptTimedHold) continue;
                press.held = true;
                press.timerHeld = true;
                if (press.first != null) press.first.finish(result);
                press.executed = emit(press.assignments, CameraButtonBindings.Press.Hold, result);
                if (!press.executed) press.startStream(result);
            }
        }
        Iterator<Map.Entry<Integer, PendingSingle>> pending = pendingSingles.entrySet().iterator();
        while (pending.hasNext()) {
            Map.Entry<Integer, PendingSingle> entry = pending.next();
            PendingSingle single = entry.getValue();
            if (now > single.upAt + doubleTimeout) {
                pending.remove();
                single.finish(result);
            }
        }
        return result;
    }

    long nextDeadline() {
        long next = Long.MAX_VALUE;
        for (ActivePress press : presses.values()) {
            if (!press.expiredTimerHold) next = Math.min(next, press.lastSeen + tailTimeout);
            if (!press.cancelled && !press.held && press.acceptTimedHold) {
                next = Math.min(next, press.downAt + holdTimeout);
            }
        }
        for (PendingSingle single : pendingSingles.values()) {
            next = Math.min(next, single.upAt + doubleTimeout + 1L);
        }
        return next;
    }

    private void onNativeLong(int key, int action, int repeats, boolean cancelled,
            long downTime, long eventTime, long now,
            EnumMap<CameraButtonBindings.Action, Assignment> assigned, Result result,
            CameraButtonBindings.Press nativeGesture, KeyEvent event) {
        Long lateUntil = lateNativeTails.get(key);
        if (lateUntil != null) {
            if (eventTime <= lateUntil) {
                if (action == KeyEvent.ACTION_UP) lateNativeTails.remove(key);
                return;
            }
            lateNativeTails.remove(key);
        }
        ActivePress press = presses.get(key);
        if (press != null && press.expiredTimerHold && action == KeyEvent.ACTION_UP) {
            presses.remove(key);
            return;
        }
        if (cancelled) {
            if (press != null) press.flushStream(result, true);
            if (press != null && (action == KeyEvent.ACTION_DOWN || press.nativeDown)) {
                press.cancelled = true;
                press.assignments.clear();
                if (action == KeyEvent.ACTION_UP) {
                    press.nativeDown = false;
                    if (!press.ordinaryDown) presses.remove(key);
                }
            }
            return;
        }
        if (action == KeyEvent.ACTION_DOWN) {
            if (press != null) press.lastSeen = now;
            if (repeats != 0) {
                if (press != null) { press.append(event); press.flushStream(result, false); }
                return;
            }
            if (press == null) {
                PendingSingle first = pendingSingles.remove(key);
                if (first != null && (eventTime < first.upAt
                        || eventTime - first.upAt > doubleTimeout
                        || first.deviceId != event.getDeviceId())) {
                    first.finish(result);
                }
                press = new ActivePress(downTime, eventTime, now, false,
                        false, true, assigned);
                presses.put(key, press);
            } else {
                press.nativeDown = true;
            }
            press.nativeSeen = true;
            press.nativeGesture = nativeGesture;
            press.nativeInput = new KeyEvent(event);
            press.append(event);
            if (!press.cancelled && !press.held) {
                if (nativeGesture == CameraButtonBindings.Press.Hold && press.first != null) {
                    press.first.finish(result);
                }
                press.held = true;
                press.executed = emit(press.assignments, nativeGesture, result);
                if (!press.executed) press.startStream(result);
            }
        } else if (action == KeyEvent.ACTION_UP && press != null && press.nativeDown
                && press.ownsTail(event.getKeyCode(), downTime, event.getDeviceId())) {
            press.append(event);
            press.nativeDown = false;
            if (!press.ordinaryDown) {
                presses.remove(key);
                if (!press.cancelled && !press.executed) press.replay(result);
            }
        }
        if (press != null) press.flushStream(result, !press.ordinaryDown && !press.nativeDown);
    }

    private void refresh(List<Assignment> current) {
        for (ActivePress press : presses.values()) {
            retainCurrent(press.assignments, current);
            if (press.first != null) press.first.retain(current);
        }
        Iterator<PendingSingle> pending = pendingSingles.values().iterator();
        while (pending.hasNext()) {
            PendingSingle single = pending.next();
            single.retain(current);
            if (single.assignments.isEmpty() && single.events.isEmpty()) pending.remove();
        }
    }

    private static void retainCurrent(
            EnumMap<CameraButtonBindings.Action, Assignment> values,
            List<Assignment> current) {
        Iterator<Map.Entry<CameraButtonBindings.Action, Assignment>> iterator =
                values.entrySet().iterator();
        while (iterator.hasNext()) {
            Assignment old = iterator.next().getValue();
            Assignment replacement = find(current, old.action);
            if (replacement == null || replacement.contextToken != old.contextToken
                    || !replacement.binding.equals(old.binding)) iterator.remove();
        }
    }

    private EnumMap<CameraButtonBindings.Action, Assignment> assignmentsFor(
            int key, List<Assignment> values) {
        EnumMap<CameraButtonBindings.Action, Assignment> result =
                new EnumMap<>(CameraButtonBindings.Action.class);
        if (values == null) return result;
        for (Assignment value : values) {
            if (value != null && value.binding != null && value.binding.isAssigned()
                    && physicalKey(value.binding.keyCode) == key) {
                result.put(value.action, value);
            }
        }
        return result;
    }

    private static Assignment find(List<Assignment> values, CameraButtonBindings.Action action) {
        if (values == null) return null;
        for (Assignment value : values) {
            if (value != null && value.action == action) return value;
        }
        return null;
    }

    private static boolean emit(EnumMap<CameraButtonBindings.Action, Assignment> assignments,
            CameraButtonBindings.Press press, Result result) {
        EnumSet<CameraButtonBindings.Action> actions = EnumSet.noneOf(CameraButtonBindings.Action.class);
        for (Assignment assignment : assignments.values()) {
            if (assignment.binding.press == press) actions.add(assignment.action);
        }
        if (!Collections.disjoint(result.actions, actions)) result.additionalActions.add(actions);
        else result.actions.addAll(actions);
        return !actions.isEmpty();
    }

    private int physicalKey(int rawCode) {
        SteeringKeyTraining profile = SteeringKeyTraining.find(training, rawCode);
        if (profile != null) return profile.shortCode;
        int canonical = canonicalKeyCode(rawCode);
        return SteeringKeyTraining.find(training, canonical) == null ? canonical : rawCode;
    }

    private CameraButtonBindings.Press nativeGesture(int code, SteeringKeyTraining profile) {
        if (profile != null) {
            if (code != profile.shortCode && code == profile.holdCode) return CameraButtonBindings.Press.Hold;
            if (code != profile.shortCode && code == profile.doubleCode) return CameraButtonBindings.Press.Double;
        } else if (isNativeLongAlias(code) && physicalKey(code) != code) {
            return CameraButtonBindings.Press.Hold;
        }
        return null;
    }

    private static boolean has(EnumMap<CameraButtonBindings.Action, Assignment> assigned,
            CameraButtonBindings.Press press) {
        for (Assignment item : assigned.values()) if (item.binding.press == press) return true;
        return false;
    }

    private static boolean recognizesDouble(EnumMap<CameraButtonBindings.Action, Assignment> assigned,
            SteeringKeyTraining profile) {
        return has(assigned, CameraButtonBindings.Press.Double)
                && (profile == null || profile.doubleCode <= 0 || profile.doubleCode == profile.shortCode);
    }

    private static boolean recognizesHold(EnumMap<CameraButtonBindings.Action, Assignment> assigned,
            SteeringKeyTraining profile) {
        return has(assigned, CameraButtonBindings.Press.Hold)
                && (profile == null || profile.holdCode <= 0 || profile.holdCode == profile.shortCode);
    }

    private static boolean hasSeparateGesture(EnumMap<CameraButtonBindings.Action, Assignment> assigned,
            SteeringKeyTraining profile) {
        return hasNativeDouble(assigned, profile) || (profile != null
                && has(assigned, CameraButtonBindings.Press.Hold) && profile.holdCode > 0
                && profile.holdCode != profile.shortCode);
    }

    private static boolean hasNativeDouble(EnumMap<CameraButtonBindings.Action, Assignment> assigned,
            SteeringKeyTraining profile) {
        return profile != null && has(assigned, CameraButtonBindings.Press.Double)
                && profile.doubleCode > 0 && profile.doubleCode != profile.shortCode;
    }

    private void expireLostPress(int key, long now) {
        ActivePress press = presses.get(key);
        if (press == null || press.expiredTimerHold || now < press.lastSeen + tailTimeout) return;
        if (press.timerHeld && press.ordinaryDown) press.expiredTimerHold = true;
        else presses.remove(key);
    }

    static int canonicalKeyCode(int keyCode) {
        if (keyCode == 303) return 88;
        if (keyCode == 302) return 87;
        if (keyCode == 306) return 305;
        if (keyCode == 312) return 304;
        return keyCode;
    }

    static boolean isNativeLongAlias(int keyCode) {
        return keyCode == 303 || keyCode == 302 || keyCode == 306 || keyCode == 312;
    }

    private static boolean hasNativeLongAlias(int keyCode) {
        return keyCode == 88 || keyCode == 87 || keyCode == 305 || keyCode == 304;
    }

    private static final class PendingSingle {
        final long upAt;
        final int deviceId;
        final EnumMap<CameraButtonBindings.Action, Assignment> assignments;
        final List<KeyEvent> events;
        final PendingSingle prior;

        PendingSingle(long upAt,
                EnumMap<CameraButtonBindings.Action, Assignment> assignments, List<KeyEvent> events,
                PendingSingle prior) {
            this.upAt = upAt;
            this.assignments = new EnumMap<>(assignments);
            this.events = events;
            this.deviceId = events.isEmpty() ? 0 : events.get(0).getDeviceId();
            this.prior = prior;
        }

        void finish(Result result) {
            if (prior != null) prior.finish(result);
            if (!emit(assignments, CameraButtonBindings.Press.Single, result) && !events.isEmpty()) {
                result.stock.add(events);
            }
        }

        void retain(List<Assignment> current) {
            retainCurrent(assignments, current);
            if (prior != null) prior.retain(current);
        }
    }

    private static final class ActivePress {
        final long downTime;
        final long downAt;
        final boolean second;
        final EnumMap<CameraButtonBindings.Action, Assignment> assignments;
        long lastSeen;
        boolean ordinaryDown;
        boolean nativeDown;
        boolean held;
        boolean timerHeld;
        boolean nativeSeen;
        boolean expiredTimerHold;
        boolean cancelled;
        boolean executed;
        boolean acceptTimedHold = true;
        boolean waitForDouble = true;
        PendingSingle first;
        KeyEvent nativeInput;
        KeyEvent ordinaryInput;
        long streamId;
        CameraButtonBindings.Press nativeGesture;
        final List<KeyEvent> events = new ArrayList<>();

        void append(KeyEvent event) {
            if (ordinaryInput == null && event.getAction() == KeyEvent.ACTION_DOWN
                    && event.getRepeatCount() == 0 && ordinaryDown && event.getDownTime() == downTime)
                ordinaryInput = new KeyEvent(event);
            if (event.getRepeatCount() == 0 || events.size() < SteeringKeyReplay.MAX_EVENTS - 4) {
                events.add(new KeyEvent(event));
            }
        }

        boolean ownsTail(int code, long time, int device) {
            return (nativeInput != null && nativeInput.getKeyCode() == code
                    && nativeInput.getDownTime() == time && nativeInput.getDeviceId() == device)
                    || (ordinaryInput != null && ordinaryDown && ordinaryInput.getKeyCode() == code
                    && downTime == time && ordinaryInput.getDeviceId() == device);
        }

        void replay(Result result) {
            if (held && streamId == 0 && !events.isEmpty()) streamId = streams.incrementAndGet();
            if (streamId != 0) { flushStream(result, !ordinaryDown && !nativeDown); return; }
            if (!events.isEmpty()) result.stock.add(events);
        }

        void startStream(Result result) {
            if (streamId == 0 && !events.isEmpty()) streamId = streams.incrementAndGet();
            flushStream(result, false);
        }

        void flushStream(Result result, boolean end) {
            if (streamId == 0) return;
            if (end || !events.isEmpty()) result.continuations.add(
                    new SteeringKeyReplay.Part(streamId, new ArrayList<>(events), end));
            events.clear();
            if (end) { streamId = 0; cancelled = true; }
        }

        ActivePress(long downTime, long downAt, long lastSeen, boolean second,
                boolean ordinaryDown, boolean nativeDown,
                EnumMap<CameraButtonBindings.Action, Assignment> assignments) {
            this.downTime = downTime;
            this.downAt = downAt;
            this.lastSeen = lastSeen;
            this.second = second;
            this.ordinaryDown = ordinaryDown;
            this.nativeDown = nativeDown;
            this.assignments = assignments;
        }
    }
}
