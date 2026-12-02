package com.byd.extend;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Replays only complete physical key sequences through the Android input service. */
final class SteeringKeyReplay {
    static final int MAX_EVENTS = 32;
    static final long MAX_DURATION = CameraButtonGesturePolicy.TAIL_TIMEOUT_MS;
    static final long MAX_QUEUE_AGE = 1_000L;

    private SteeringKeyReplay() {}

    static final class Part {
        final long id;
        final List<KeyEvent> events;
        final boolean end;
        Part(long id, List<KeyEvent> events, boolean end) {
            this.id = id; this.events = events; this.end = end;
        }
    }

    /** Validates the same physical DOWN/UP identity across bounded, live fragments. */
    static final class Sequence {
        private final Map<Integer, KeyEvent> down = new LinkedHashMap<>();
        private KeyEvent first;
        private long previous;

        void accept(List<KeyEvent> events) {
            if (events == null || events.size() > MAX_EVENTS) throw new IllegalArgumentException("invalid fragment size");
            Map<Integer, KeyEvent> next = new LinkedHashMap<>(down);
            KeyEvent origin = first;
            long at = previous;
            for (KeyEvent event : events) {
                if (origin == null) origin = event;
                if (event == null || event.getDeviceId() < 0 || event.getDeviceId() != origin.getDeviceId()
                        || !event.isFromSource(InputDevice.SOURCE_CLASS_BUTTON)
                        || !SteeringKeyTraining.validCode(event.getKeyCode()) || event.getScanCode() < 0
                        || event.isCanceled() || event.getEventTime() < at
                        || event.getDownTime() < origin.getDownTime() || event.getDownTime() > event.getEventTime())
                    throw new IllegalArgumentException("invalid physical steering fragment");
                KeyEvent held = next.get(event.getKeyCode());
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    if (held != null) throw new IllegalArgumentException("duplicate steering DOWN");
                    next.put(event.getKeyCode(), event);
                } else {
                    if (held == null || held.getDownTime() != event.getDownTime()
                            || held.getScanCode() != event.getScanCode() || held.getSource() != event.getSource())
                        throw new IllegalArgumentException("unmatched physical steering tail");
                    if (event.getAction() == KeyEvent.ACTION_UP) next.remove(event.getKeyCode());
                    else if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() < 1)
                        throw new IllegalArgumentException("invalid steering repeat");
                }
                at = event.getEventTime();
            }
            first = origin; previous = at; down.clear(); down.putAll(next);
        }
        boolean complete() { return down.isEmpty(); }
    }

    /** Owned by the existing steering replay executor; never sleeps through a long hold. */
    static final class Streams {
        private final Map<Long, Live> active = new LinkedHashMap<>();

        void accept(Part part, long queuedAt, java.util.function.BooleanSupplier attached) throws Throwable {
            if (android.os.Process.myUid() != 2000) throw new SecurityException("expected shell UID");
            Live live = active.get(part.id);
            try {
                if (!attached.getAsBoolean() || SystemClock.uptimeMillis() - queuedAt > MAX_QUEUE_AGE)
                    throw new IllegalStateException("steering continuation owner detached or queue expired");
                if (live == null) {
                    if (part.events.isEmpty() && part.end) return;
                    live = new Live();
                    active.put(part.id, live);
                }
                live.sequence.accept(part.events);
                live.lastSeen = queuedAt;
                for (KeyEvent event : part.events) {
                    if (!attached.getAsBoolean()) throw new IllegalStateException("steering controller detached");
                    if (event.getAction() == KeyEvent.ACTION_DOWN) live.down.put(event.getKeyCode(), event);
                    live.send(event, event.getAction());
                    if (event.getAction() == KeyEvent.ACTION_UP) live.down.remove(event.getKeyCode());
                }
                if (part.end) {
                    live.release();
                    active.remove(part.id);
                }
            } catch (Throwable primary) {
                if (live != null) {
                    try { live.release(); active.remove(part.id); }
                    catch (Throwable cleanup) { primary.addSuppressed(cleanup); }
                }
                throw primary;
            }
        }

        void releaseAll() throws Throwable {
            Throwable failure = null;
            for (Long id : new java.util.ArrayList<>(active.keySet())) {
                try { active.get(id).release(); active.remove(id); }
                catch (Throwable error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
            }
            if (failure != null) throw failure;
        }

        long nextExpiry() {
            long next = Long.MAX_VALUE;
            for (Live live : active.values()) next = Math.min(next, live.lastSeen + MAX_DURATION);
            return next;
        }

        void expire(long now) throws Throwable {
            Throwable failure = null;
            for (Long id : new java.util.ArrayList<>(active.keySet())) {
                Live live = active.get(id);
                if (now < live.lastSeen + MAX_DURATION) continue;
                try { live.release(); active.remove(id); }
                catch (Throwable error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
            }
            if (failure != null) throw failure;
        }
    }

    private static final class Live {
        final Sequence sequence = new Sequence();
        final Map<Integer, KeyEvent> down = new LinkedHashMap<>();
        final Object manager;
        final Method inject;
        long lastSeen;
        Live() throws Throwable {
            Class<?> type = Class.forName("android.hardware.input.InputManager");
            manager = invoke(type.getMethod("getInstance"), null);
            inject = type.getMethod("injectInputEvent", InputEvent.class, int.class);
        }
        void send(KeyEvent event, int action) throws Throwable {
            // Preserve the physical down time across fragments; the virtual-device marker
            // is registered by Accessibility before this authenticated request is sent.
            transmit(manager, inject, event, event, event.getEventTime(), action);
        }
        void release() throws Throwable {
            Throwable failure = null;
            for (KeyEvent event : new java.util.ArrayList<>(down.values())) {
                try { send(event, KeyEvent.ACTION_UP); down.remove(event.getKeyCode()); }
                catch (Throwable error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
            }
            if (failure != null) throw failure;
        }
    }

    static boolean valid(List<KeyEvent> events) {
        if (events == null || events.size() < 2 || events.size() > MAX_EVENTS) return false;
        KeyEvent first = events.get(0);
        if (first == null || first.getAction() != KeyEvent.ACTION_DOWN) return false;
        Map<Integer, KeyEvent> down = new LinkedHashMap<>();
        long previous = first.getEventTime();
        for (KeyEvent event : events) {
            if (event == null || event.getDeviceId() < 0
                    || event.getDeviceId() != first.getDeviceId()
                    || !event.isFromSource(InputDevice.SOURCE_CLASS_BUTTON)
                    || !SteeringKeyTraining.validCode(event.getKeyCode())
                    || event.getScanCode() < 0 || event.isCanceled()
                    || event.getEventTime() < previous
                    || event.getEventTime() - first.getEventTime() > MAX_DURATION
                    || event.getDownTime() < first.getDownTime()
                    || event.getDownTime() > event.getEventTime()) return false;
            previous = event.getEventTime();
            KeyEvent start = down.get(event.getKeyCode());
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                if (start != null) return false;
                down.put(event.getKeyCode(), event);
            } else {
                if (start == null || start.getDownTime() != event.getDownTime()
                        || start.getSource() != event.getSource()
                        || start.getScanCode() != event.getScanCode()) return false;
                if (event.getAction() == KeyEvent.ACTION_UP) down.remove(event.getKeyCode());
                else if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() < 1)
                    return false;
            }
        }
        return down.isEmpty();
    }

    static long shiftedDownTime(KeyEvent event, KeyEvent first, long replayStart) {
        return replayStart + (event.getDownTime() - first.getEventTime());
    }

    static void replay(List<KeyEvent> events, long replayStart,
            java.util.function.BooleanSupplier controllerAttached) throws Throwable {
        if (android.os.Process.myUid() != 2000) throw new SecurityException("expected shell UID");
        if (SystemClock.uptimeMillis() - replayStart > MAX_QUEUE_AGE) {
            throw new IllegalStateException("steering replay expired before execution");
        }
        Class<?> inputType = Class.forName("android.hardware.input.InputManager");
        Object inputManager = invoke(inputType.getMethod("getInstance"), null);
        Method inject = inputType.getMethod("injectInputEvent", InputEvent.class, int.class);
        KeyEvent first = events.get(0);
        Map<Integer, KeyEvent> down = new LinkedHashMap<>();
        Throwable failure = null;
        try {
            long started = SystemClock.uptimeMillis();
            for (KeyEvent event : events) {
                long offset = event.getEventTime() - first.getEventTime();
                long remaining = started + offset - SystemClock.uptimeMillis();
                if (remaining > 0) Thread.sleep(remaining);
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (!controllerAttached.getAsBoolean()) {
                    throw new IllegalStateException("steering replay controller detached");
                }
                if (event.getAction() == KeyEvent.ACTION_UP) down.remove(event.getKeyCode());
                else down.put(event.getKeyCode(), event);
                transmit(inputManager, inject, event, first, replayStart, event.getAction());
            }
        } catch (Throwable error) {
            failure = error;
            throw error;
        } finally {
            for (KeyEvent event : down.values()) {
                try {
                    transmit(inputManager, inject, event, first, replayStart, KeyEvent.ACTION_UP);
                } catch (Throwable releaseError) {
                    if (failure != null) failure.addSuppressed(releaseError);
                    else throw releaseError;
                }
            }
        }
    }

    private static void transmit(Object manager, Method inject, KeyEvent captured, KeyEvent first,
            long replayStart, int action) throws Throwable {
        int repeats = action == KeyEvent.ACTION_DOWN ? captured.getRepeatCount() : 0;
        int flags = repeats > 0 && captured.isLongPress() ? KeyEvent.FLAG_LONG_PRESS : 0;
        KeyEvent event = new KeyEvent(shiftedDownTime(captured, first, replayStart),
                SystemClock.uptimeMillis(), action, captured.getKeyCode(), repeats,
                captured.getMetaState(), KeyCharacterMap.VIRTUAL_KEYBOARD,
                captured.getScanCode(), flags, captured.getSource());
        if (!Boolean.TRUE.equals(invoke(inject, manager, event, 2))) {
            throw new IllegalStateException("input service rejected "
                    + (action == KeyEvent.ACTION_DOWN ? "DOWN" : "UP")
                    + " for key " + captured.getKeyCode());
        }
    }

    private static Object invoke(Method method, Object target, Object... arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException error) {
            throw error.getCause() == null ? error : error.getCause();
        }
    }

}
