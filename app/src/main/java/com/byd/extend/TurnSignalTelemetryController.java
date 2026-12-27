package com.byd.extend;

import android.util.Log;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** Serialized callback-first state machine for the guard's four fixed telemetry signals. */
final class TurnSignalTelemetryController implements AutoCloseable {
    static final long CALLBACK_GET_MS = 750;
    static final long CALLBACK_GET_DEADLINE_MS = 1_250;
    static final long FALLBACK_GET_MS = 50;
    static final long FALLBACK_GET_DEADLINE_MS = 250;
    static final long SUBSCRIBE_RETRY_MS = 1_000;

    static final int STALK_DEVICE = 1004;
    static final int STALK_FID = 321912876;
    static final int STEERING_DEVICE = 1001;
    static final int STEERING_FID = 300941320;
    static final int BLINK_DEVICE = 1004;
    static final int BLINK_FID = 950009900;
    static final int SPEED_DEVICE = 1013;
    static final int SPEED_FID = -1807745016;
    // Quiet NaN raw bits: invalid for both float signals and outside both integer enums.
    static final int MISSING = 0x7fc00000;
    static final int LIVE_STALK = 1;
    static final int LIVE_STEERING = 1 << 1;
    static final int LIVE_BLINK = 1 << 2;
    static final int LIVE_SPEED = 1 << 3;
    static final long UNKNOWN_METRIC_MS = -1;

    interface Clock { long now(); }
    interface Dispatcher { void execute(Runnable task); }
    interface DiagnosticSink { void onDiagnostic(String event, Object... fields); }
    interface Transport {
        Subscription subscribe(Listener listener) throws Exception;
        Snapshot read();
        default void setDiagnosticSink(DiagnosticSink sink) {}
    }
    interface Subscription { void close(); }
    interface Listener {
        void onValue(int device, int fid, int value, long receivedMs);
        void onError(String reason, long receivedMs);
    }
    interface Sink {
        void onSnapshot(Snapshot snapshot, Source source, int liveMask,
                boolean conflict, long observedMs);
        void onMode(boolean subscribed, boolean seeded, String reason);
        default void onDiagnostic(String event, Object... fields) {}
    }
    enum Source { INITIAL, CALLBACK, RECONCILE, FALLBACK, RECOVERY_SEED }

    static final class Metrics {
        final long getAgeMs;
        final long readDurationMs;
        final long callbackDispatchAgeMs;

        Metrics(long getAgeMs, long readDurationMs, long callbackDispatchAgeMs) {
            this.getAgeMs = getAgeMs;
            this.readDurationMs = readDurationMs;
            this.callbackDispatchAgeMs = callbackDispatchAgeMs;
        }
    }

    static final class Snapshot {
        final int stalk;
        final int steering;
        final int blink;
        final int speed;
        Snapshot(int stalk, int steering, int blink, int speed) {
            this.stalk = stalk;
            this.steering = steering;
            this.blink = blink;
            this.speed = speed;
        }
        boolean valid() {
            return validStalk(stalk) && validSteering(steering)
                    && validBlink(blink) && validSpeed(speed);
        }
    }

    private final Clock clock;
    private final Dispatcher dispatcher;
    private final Transport transport;
    private final Sink sink;
    private final Map<String, String> lastDiagnostics = new HashMap<>();
    private final TurnSignalTelemetryHistory history = new TurnSignalTelemetryHistory();
    private final TurnSignalReconciliation reconciliation = new TurnSignalReconciliation();
    private final TurnSignalReconciliation expiredEdge = new TurnSignalReconciliation();
    private long nextCallbackReadAt;
    private long manualSampleAt;
    private volatile ArrivalState arrivals = new ArrivalState();
    private volatile long generation;
    private Subscription subscription;
    private boolean active;
    private boolean subscribed;
    private boolean seeded;
    private int stalk = MISSING;
    private int steering = MISSING;
    private int blink = MISSING;
    private int speed = MISSING;
    private long lastGetAt = Long.MIN_VALUE;
    private long lastReadAttemptAt = Long.MIN_VALUE;
    private volatile long lastReadDurationMs = UNKNOWN_METRIC_MS;
    private volatile long lastCallbackDispatchAgeMs = UNKNOWN_METRIC_MS;
    private long lastSubscribeAttempt = Long.MIN_VALUE;
    private boolean fallbackReadsWorking;
    private boolean recoveryFallbackPending;
    private boolean freshnessFailureReported;

    TurnSignalTelemetryController(
            Clock clock, Dispatcher dispatcher, Transport transport, Sink sink) {
        this.clock = clock;
        this.dispatcher = dispatcher;
        this.transport = transport;
        this.sink = sink;
        transport.setDiagnosticSink(this::reportDiagnostic);
    }

    void start() {
        if (active) return;
        active = true;
        history.clear();
        lastDiagnostics.clear();
        freshnessFailureReported = false;
        resetBaseline();
        trySubscribe("start");
        readAndApply(subscribed ? Source.INITIAL : Source.FALLBACK);
    }

    synchronized void resetDiagnostics() {
        lastDiagnostics.clear();
    }

    void tick() {
        if (!active) return;
        long now = clock.now();
        expireReconciliation(now);
        // A failed seed and resubscription share a deadline. Give the next tick to GET.
        if (recoveryFallbackPending) {
            recoveryFallbackPending = false;
            readAndApply(Source.FALLBACK);
            if (!fallbackReadsWorking) lastSubscribeAttempt = clock.now();
            return;
        }
        if (!subscribed && elapsed(now, lastSubscribeAttempt) >= SUBSCRIBE_RETRY_MS) {
            trySubscribe("retry");
            if (subscribed) {
                readAndApply(Source.RECOVERY_SEED);
                recoveryFallbackPending = active && !subscribed;
                return;
            }
        }
        if (subscribed ? now >= nextCallbackReadAt : elapsed(now, lastReadAttemptAt)
                >= (fallbackReadsWorking ? FALLBACK_GET_MS : SUBSCRIBE_RETRY_MS)) {
            readAndApply(subscribed ? Source.RECONCILE : Source.FALLBACK);
        }
    }

    static long nextCallbackRead(long due, long finished) {
        // Skip missed slots. Never run catch-up reads in a loop.
        return due + (Math.max(0, finished - due) / CALLBACK_GET_MS + 1) * CALLBACK_GET_MS;
    }

    void reseed() {
        if (!active) return;
        resetBaseline();
        readAndApply(subscribed ? Source.INITIAL : Source.FALLBACK);
    }

    boolean subscriptionHealthy() { return subscribed && seeded; }

    boolean reconciliationPending() { return reconciliation.pending(); }

    long manualSampleAt() { return seeded ? manualSampleAt : 0; }

    boolean controlPending() {
        ArrivalState pending = arrivals;
        return reconciliation.pending() || pending.stalk.get() != pending.appliedStalk
                || pending.blink.get() != pending.appliedBlink;
    }

    TurnSignalTelemetryHistory.Operation beginOperation(String name, long queued) {
        TurnSignalTelemetryHistory.Operation result = history.started(name, queued, clock.now(), android.os.Debug.threadCpuTimeNanos());
        result.trace = CriticalOperationTrace.begin(name, this::reportDiagnostic, "queued_ms", queued);
        return result;
    }

    void endOperation(TurnSignalTelemetryHistory.Operation operation) {
        history.finished(operation, clock.now(), android.os.Debug.threadCpuTimeNanos());
        CriticalOperationTrace.end(operation.trace);
        if ("GET".equals(operation.name) && getTiming.enabled()) {
            Object[] report = getTiming.recordContext(clock.now(), new Object[]{"due_ms", operation.queued, "started_ms", operation.started},
                    operation.finished-operation.started, operation.started-operation.queued, operation.cpuNs/1000);
            if (report != null) reportDiagnostic("telemetry_get_metrics", report);
        }
    }

    String confirmationEvidence() {
        long now = clock.now();
        return DiagnosticLogPolicy.extended() ? history.snapshot(now, metrics(now).getAgeMs)
                : history.blinkEvidence(now);
    }

    private final DiagnosticTimingWindow applyTiming = new DiagnosticTimingWindow("apply_us", "cpu_us", "receipt_age_ms");
    private final DiagnosticTimingWindow getTiming = new DiagnosticTimingWindow("get_ms", "queue_ms", "cpu_us");
    private void publishSnapshot(Snapshot snapshot, Source source, int liveMask, boolean conflict, long observedMs) {
        boolean measured = applyTiming.enabled();
        long start = measured ? System.nanoTime() : 0, cpu = measured ? android.os.Debug.threadCpuTimeNanos() : 0;
        CriticalOperationTrace.phase("telemetry_apply_snapshot");
        try { sink.onSnapshot(snapshot, source, liveMask, conflict, observedMs); }
        finally { if (measured) {
            Object[] report = applyTiming.recordContext(clock.now(), new Object[]{"source", source.name(), "observed_ms", observedMs},
                    (System.nanoTime()-start)/1000, (android.os.Debug.threadCpuTimeNanos()-cpu)/1000, clock.now()-observedMs);
            if (report != null) reportDiagnostic("telemetry_apply_metrics", report);
        } }
    }

    private void expireReconciliation(long now) {
        if (!reconciliation.expired(now, dataFresh(now))) return;
        if ((reconciliation.mask() & LIVE_STALK) != 0) stalk = reconciliation.stalk();
        if ((reconciliation.mask() & LIVE_BLINK) != 0) blink = reconciliation.blink();
        reportDiagnostic("turn_telemetry_reconcile_expired", "pending_mask", reconciliation.mask(),
                "deadline_ms", reconciliation.deadline(), "diagnostic_snapshot", history.snapshot(now, metrics(now).getAgeMs));
        expiredEdge.rememberExpiry(reconciliation);
        reconciliation.clear();
        publishSnapshot(snapshot(), Source.RECONCILE, 0, true, now);
    }

    boolean dataFresh(long now) {
        return seeded && lastGetAt != Long.MIN_VALUE
                && elapsed(now, lastGetAt) <= (subscribed
                        ? CALLBACK_GET_DEADLINE_MS : FALLBACK_GET_DEADLINE_MS);
    }

    Metrics metrics(long now) {
        return new Metrics(lastGetAt == Long.MIN_VALUE
                        ? UNKNOWN_METRIC_MS : elapsed(now, lastGetAt),
                lastReadDurationMs, lastCallbackDispatchAgeMs);
    }

    void reportFreshnessFailure(long now) {
        if (!active || !seeded || dataFresh(now) || freshnessFailureReported) return;
        freshnessFailureReported = true;
        reportDiagnostic("turn_telemetry_freshness_failure",
                "operation", "GET_FRESHNESS", "reason", "successful_get_too_old",
                "get_age_ms", metrics(now).getAgeMs,
                "deadline_ms", subscribed ? CALLBACK_GET_DEADLINE_MS : FALLBACK_GET_DEADLINE_MS,
                "diagnostic_snapshot", history.snapshot(now, metrics(now).getAgeMs));
    }

    private void trySubscribe(String reason) {
        lastSubscribeAttempt = clock.now();
        long listenerGeneration = ++generation;
        ArrivalState listenerArrivals = new ArrivalState();
        arrivals = listenerArrivals;
        try {
            Subscription next = transport.subscribe(new Listener() {
                @Override public void onValue(int device, int fid, int value, long receivedMs) {
                    if (listenerGeneration != generation || listenerArrivals != arrivals) return;
                    AtomicLong arrival = listenerArrivals.forSignal(device, fid);
                    if (arrival == null) return;
                    long sequence = arrival.incrementAndGet();
                    history.received(device, fid, value, receivedMs, listenerGeneration, sequence);
                    safeDispatch(() -> applyCallback(listenerGeneration, listenerArrivals,
                            device, fid, value, receivedMs, sequence),
                            "CALLBACK", device, fid, receivedMs, sequence);
                }
                @Override public void onError(String error, long receivedMs) {
                    safeDispatch(() -> subscriptionFailed(listenerGeneration, error, receivedMs),
                            "CALLBACK_ERROR", -1, -1, receivedMs, -1);
                }
            });
            if (!active || listenerGeneration != generation) {
                next.close();
                return;
            }
            closeSubscription();
            subscription = next;
            subscribed = true;
            resetBaseline();
            sink.onMode(true, false, reason);
        } catch (Exception failure) {
            subscribed = false;
            reportFailure("turn_telemetry_subscribe_error", "SUBSCRIBE", -1, -1,
                    "fixed_fids=1004:321912876,1004:950009900,1001:300941320,1013:-1807745016",
                    failure);
            sink.onMode(false, seeded, failure.toString());
        }
    }

    private void applyCallback(long listenerGeneration, ArrivalState listenerArrivals,
            int device, int fid, int value, long receivedMs, long sequence) {
        long appliedAt = clock.now();
        if (!active || !subscribed || listenerGeneration != generation
                || listenerArrivals != arrivals) {
            history.processed(device, fid, listenerGeneration, sequence, appliedAt, "obsolete");
            return;
        }
        long dispatchAge = elapsed(appliedAt, receivedMs);
        lastCallbackDispatchAgeMs = dispatchAge;
        if (!validSignal(device, fid, value)) {
            history.processed(device, fid, listenerGeneration, sequence, appliedAt, "invalid");
            reportInvalidSignal("turn_telemetry_invalid_callback", "CALLBACK",
                    device, fid, value, dispatchAge);
            enterFallback("invalid_callback");
            return;
        }
        if (!listenerArrivals.applyIfNewer(device, fid, sequence)) {
            history.processed(device, fid, listenerGeneration, sequence, appliedAt, "out_of_order");
            return;
        }
        expireReconciliation(appliedAt);
        int mask = liveMask(device, fid);
        long deadline = expiredEdge.takeLateMatch(mask, value, receivedMs);
        if (deadline != 0) {
            reportDiagnostic("turn_telemetry_late_confirmation", "device", device, "fid", fid,
                    "value", value, "deadline_ms", deadline, "received_t_ms", receivedMs,
                    "arrival_delta_ms", receivedMs - deadline, "callback_dispatch_age_ms", dispatchAge);
        }
        history.processed(device, fid, listenerGeneration, sequence, appliedAt, "applied");
        set(device, fid, value);
        boolean wasPending = reconciliation.pending();
        reconciliation.callback(mask, value);
        if (device == BLINK_DEVICE && fid == BLINK_FID && value != 1 && value != 2 && value != 4)
            reconciliation.clear(); // Hazard/fault handling must not wait for an ordinary edge.
        if (wasPending && !reconciliation.pending())
            reportDiagnostic("turn_telemetry_reconcile_settled", "device", device, "fid", fid,
                    "callback_dispatch_age_ms", dispatchAge, "received_t_ms", receivedMs);
        Snapshot snapshot = snapshot();
        if (!snapshot.valid()) return;
        boolean first = !seeded;
        seeded = true;
        CriticalOperationTrace.phase("telemetry_apply_snapshot");
        publishSnapshot(snapshot, first ? Source.INITIAL : Source.CALLBACK,
                first ? 0 : liveMask(device, fid), false, receivedMs);
        if (first) sink.onMode(true, true, "valid_callback_seed");
    }

    private void subscriptionFailed(long listenerGeneration, String reason, long receivedMs) {
        if (!active || listenerGeneration != generation) return;
        long dispatchAge = elapsed(clock.now(), receivedMs);
        lastCallbackDispatchAgeMs = dispatchAge;
        reportDiagnostic("turn_telemetry_listener_error",
                "operation", "CALLBACK_ERROR", "device", -1, "fid", -1,
                "fixed_fids", "1004:321912876,1004:950009900,1001:300941320,1013:-1807745016",
                "reason", reason, "received_t_ms", receivedMs,
                "callback_dispatch_age_ms", dispatchAge);
        enterFallback(reason + " at " + receivedMs);
    }

    private void enterFallback(String reason) {
        generation++;
        arrivals = new ArrivalState();
        closeSubscription();
        subscribed = false;
        lastSubscribeAttempt = clock.now();
        lastReadAttemptAt = Long.MIN_VALUE;
        fallbackReadsWorking = false;
        resetBaseline();
        sink.onMode(false, false, reason);
    }

    private void readAndApply(Source source) {
        ArrivalState before = arrivals;
        long[] sequence = before.snapshot();
        Snapshot old = snapshot();
        long readStartedAt = clock.now();
        long due = source == Source.RECONCILE ? nextCallbackReadAt
                : source == Source.FALLBACK && lastReadAttemptAt != Long.MIN_VALUE
                    ? lastReadAttemptAt + (fallbackReadsWorking ? FALLBACK_GET_MS : SUBSCRIBE_RETRY_MS)
                    : readStartedAt;
        history.getStarted(due, readStartedAt);
        reportFreshnessFailure(readStartedAt);
        Snapshot read;
        TurnSignalTelemetryHistory.Operation getOperation = beginOperation("GET", due);
        try {
            read = transport.read();
        } catch (RuntimeException failure) {
            long failedAt = clock.now();
            lastReadAttemptAt = failedAt;
            if (subscribed) nextCallbackReadAt = nextCallbackRead(due, failedAt);
            lastReadDurationMs = elapsed(failedAt, readStartedAt);
            history.getFinished(failedAt, "exception:" + failure.getClass().getName());
            reportFailure("turn_telemetry_get_error", "GET", -1, -1,
                    "phase=controller_transport fixed_fids="
                            + "1004:321912876,1004:950009900,1001:300941320,1013:-1807745016",
                    failure,
                    "read_duration_ms", lastReadDurationMs,
                    "diagnostic_snapshot", history.snapshot(failedAt, metrics(failedAt).getAgeMs));
            throw failure;
        } finally {
            endOperation(getOperation);
        }
        long now = clock.now();
        long readDuration = elapsed(now, readStartedAt);
        lastReadDurationMs = readDuration;
        history.getBlink(read.blink);
        history.getFinished(now, "stalk=" + read.stalk + ",steering_raw=" + read.steering
                + ",blink=" + read.blink + ",speed_raw=" + read.speed);
        if (!active || before != arrivals) return;
        lastReadAttemptAt = now;
        if (subscribed) nextCallbackReadAt = nextCallbackRead(due, now);
        long readDeadline = subscribed ? CALLBACK_GET_DEADLINE_MS : FALLBACK_GET_DEADLINE_MS;
        if (readDuration > readDeadline) {
            reportDiagnostic("turn_telemetry_get_error",
                    "operation", "GET", "phase", "duration",
                    "device", -1, "fid", -1,
                    "fixed_fids", "1004:321912876,1004:950009900,1001:300941320,1013:-1807745016",
                    "read_duration_ms", readDuration, "deadline_ms", readDeadline,
                    "last_successful_get_age_ms", lastGetAt == Long.MIN_VALUE
                            ? UNKNOWN_METRIC_MS : elapsed(now, lastGetAt),
                    "diagnostic_snapshot", history.snapshot(now, metrics(now).getAgeMs));
            if (subscribed) {
                enterFallback("get_duration_" + readDuration + "ms");
                lastReadAttemptAt = now;
            }
            else {
                fallbackReadsWorking = false;
                resetBaseline();
                sink.onMode(false, false, "fallback_get_duration_" + readDuration + "ms");
            }
            return;
        }
        long previousGetAge = lastGetAt == Long.MIN_VALUE
                ? UNKNOWN_METRIC_MS : elapsed(now, lastGetAt);
        lastGetAt = now;
        freshnessFailureReported = false;
        boolean[] apply = before.unchanged(sequence);
        if (!validStalk(read.stalk)) {
            reportInvalidGet("stalk", STALK_DEVICE, STALK_FID,
                    read.stalk, apply[0], previousGetAge);
        }
        if (!validSteering(read.steering)) {
            reportInvalidGet("steering", STEERING_DEVICE, STEERING_FID,
                    read.steering, apply[1], previousGetAge);
        }
        if (!validBlink(read.blink)) {
            reportInvalidGet("blink", BLINK_DEVICE, BLINK_FID,
                    read.blink, apply[2], previousGetAge);
        }
        if (!validSpeed(read.speed)) {
            reportInvalidGet("speed", SPEED_DEVICE, SPEED_FID,
                    read.speed, apply[3], previousGetAge);
        }
        boolean reconcileControls = seeded && source == Source.RECONCILE;
        boolean unsafeBlink = apply[2] && read.blink != 1 && read.blink != 2 && read.blink != 4;
        if (apply[0] && (!reconcileControls || unsafeBlink)) stalk = read.stalk;
        if (apply[1]) steering = read.steering;
        if (apply[2] && (!reconcileControls || unsafeBlink)) blink = read.blink;
        if (apply[3]) speed = read.speed;
        Snapshot combined = snapshot();
        boolean invalidApplied = (apply[0] && !validStalk(read.stalk))
                || (apply[1] && !validSteering(read.steering))
                || (apply[2] && !validBlink(read.blink))
                || (apply[3] && !validSpeed(read.speed));
        if (invalidApplied) {
            if (subscribed) {
                enterFallback("invalid_get");
                lastReadAttemptAt = now;
            } else {
                fallbackReadsWorking = false;
                resetBaseline();
                sink.onMode(false, false, "invalid_fallback_get");
            }
            return;
        }
        if (!combined.valid()) {
            if (!all(apply)) return; // A queued newer callback will complete the state.
            if (subscribed) {
                enterFallback("invalid_get");
                lastReadAttemptAt = now;
            }
            else {
                fallbackReadsWorking = false;
                resetBaseline();
                sink.onMode(false, false, "invalid_fallback_get");
            }
            return;
        }
        // An unrelated callback cannot refresh the GET or replace its blink observation.
        manualSampleAt = apply[0] && apply[2] ? readStartedAt : 0;
        boolean controlMismatch = seeded && source == Source.RECONCILE
                && ((apply[0] && read.stalk != old.stalk)
                        || (apply[2] && read.blink != old.blink));
        if (controlMismatch) {
            expiredEdge.clear();
            reportReconciliationConflict(old, read, apply, previousGetAge, readDuration);
        }
        if (!unsafeBlink && (controlMismatch || reconciliation.pending())) {
            reconciliation.expect(
                    (apply[0] && (read.stalk != old.stalk || (reconciliation.mask() & LIVE_STALK) != 0) ? LIVE_STALK : 0)
                            | (apply[2] && (read.blink != old.blink || (reconciliation.mask() & LIVE_BLINK) != 0) ? LIVE_BLINK : 0),
                    read.stalk, read.blink, now, lastGetAt + CALLBACK_GET_DEADLINE_MS);
        }
        if (unsafeBlink) reconciliation.clear();
        if (seeded && !all(apply)) {
            // The raced field belongs to its newer callback. Only non-racing stalk/blink changes
            // make control history ambiguous; numeric steering/speed updates remain state only.
            if (controlMismatch) publishSnapshot(combined, Source.RECONCILE, 0, unsafeBlink, now);
            return;
        }
        boolean conflict = controlMismatch && unsafeBlink;
        boolean first = !seeded;
        seeded = true;
        if (!subscribed) fallbackReadsWorking = true;
        Source delivered = first
                ? (subscribed ? source : Source.INITIAL)
                : source;
        publishSnapshot(combined, delivered, 0, conflict, now);
        if (first) sink.onMode(subscribed, subscribed, "valid_get_seed");
    }

    private static boolean all(boolean[] values) {
        for (boolean value : values) if (!value) return false;
        return true;
    }

    private Snapshot snapshot() { return new Snapshot(stalk, steering, blink, speed); }

    private void set(int device, int fid, int value) {
        if (device == STALK_DEVICE && fid == STALK_FID) stalk = value;
        else if (device == STEERING_DEVICE && fid == STEERING_FID) steering = value;
        else if (device == BLINK_DEVICE && fid == BLINK_FID) blink = value;
        else if (device == SPEED_DEVICE && fid == SPEED_FID) speed = value;
    }

    private void resetBaseline() {
        recoveryFallbackPending = false;
        reconciliation.clear();
        expiredEdge.clear();
        seeded = false;
        manualSampleAt = 0;
        lastGetAt = Long.MIN_VALUE;
        resetBaselineValues();
    }

    private void resetBaselineValues() {
        stalk = MISSING;
        steering = MISSING;
        blink = MISSING;
        speed = MISSING;
    }

    private void closeSubscription() {
        Subscription old = subscription;
        subscription = null;
        if (old != null) old.close();
    }

    private final DiagnosticTimingWindow dispatchTiming = new DiagnosticTimingWindow("work_ms", "queue_ms", "cpu_us");

    private void safeDispatch(Runnable task, String operation,
            int device, int fid, long receivedMs, long sequence) {
        try { dispatcher.execute(() -> {
            TurnSignalTelemetryHistory.Operation work = beginOperation(operation, receivedMs);
            CriticalOperationTrace trace = CriticalOperationTrace.begin(operation, this::reportDiagnostic,
                    "device", device, "fid", fid, "sequence", sequence, "received_ms", receivedMs);
            try { task.run(); } finally {
                CriticalOperationTrace.end(trace); endOperation(work);
                if (dispatchTiming.enabled()) {
                    Object[] report = dispatchTiming.recordContext(clock.now(), new Object[]{"fid", fid,
                            "sequence", sequence, "received_ms", receivedMs, "started_ms", work.started},
                            work.finished-work.started, work.started-receivedMs, work.cpuNs/1000);
                    if (report != null) reportDiagnostic("telemetry_dispatch_metrics", report);
                }
            }
        }); }
        catch (RuntimeException failure) {
            long dispatchAge = elapsed(clock.now(), receivedMs);
            lastCallbackDispatchAgeMs = dispatchAge;
            reportFailure("turn_telemetry_dispatch_error", operation, device, fid,
                    "phase=dispatcher", failure, "callback_dispatch_age_ms", dispatchAge);
        }
    }

    private void reportInvalidSignal(
            String event, String operation, int device, int fid, int rawValue, long dispatchAge) {
        reportDiagnostic(event, "operation", operation, "device", device, "fid", fid,
                "field", fid == STALK_FID ? "stalk" : fid == STEERING_FID ? "steering"
                        : fid == BLINK_FID ? "blink" : fid == SPEED_FID ? "speed" : "unknown",
                "reason", invalidReason(fid, rawValue),
                "raw_value", rawValue, "value", decodedValue(device, fid, rawValue),
                "callback_dispatch_age_ms", dispatchAge,
                "diagnostic_snapshot", history.snapshot(clock.now(), metrics(clock.now()).getAgeMs));
    }

    private void reportInvalidGet(
            String field, int device, int fid, int rawValue,
            boolean applied, long previousGetAge) {
        reportDiagnostic("turn_telemetry_invalid_get",
                "operation", "GET", "field", field, "device", device, "fid", fid,
                "reason", invalidReason(fid, rawValue),
                "raw_value", rawValue, "value", decodedValue(device, fid, rawValue),
                "applied", applied, "last_successful_get_age_ms", previousGetAge,
                "read_duration_ms", lastReadDurationMs,
                "callback_dispatch_age_ms", lastCallbackDispatchAgeMs,
                "diagnostic_snapshot", history.snapshot(clock.now(), previousGetAge));
    }

    private void reportReconciliationConflict(
            Snapshot old, Snapshot read, boolean[] apply,
            long previousGetAge, long readDuration) {
        StringBuilder changed = new StringBuilder();
        if (apply[0] && read.stalk != old.stalk) changed.append("stalk,");
        if (apply[2] && read.blink != old.blink) changed.append("blink,");
        StringBuilder racing = new StringBuilder();
        appendIf(racing, !apply[0], "stalk");
        appendIf(racing, !apply[1], "steering");
        appendIf(racing, !apply[2], "blink");
        appendIf(racing, !apply[3], "speed");
        if (changed.length() > 0) changed.setLength(changed.length() - 1);
        reportDiagnostic("turn_telemetry_reconcile_conflict",
                "operation", "GET_RECONCILE",
                "device", STALK_DEVICE, "fid", STALK_FID,
                "other_device", BLINK_DEVICE, "other_fid", BLINK_FID,
                "old_stalk", old.stalk, "get_stalk", read.stalk,
                "old_blink", old.blink, "get_blink", read.blink,
                "changed_fields", changed.toString(),
                "ignored_racing_fields", racing.toString(),
                "last_successful_get_age_ms", previousGetAge,
                "read_duration_ms", readDuration,
                "callback_dispatch_age_ms", lastCallbackDispatchAgeMs,
                "diagnostic_snapshot", history.snapshot(clock.now(), previousGetAge));
    }

    private static void appendIf(StringBuilder values, boolean include, String field) {
        if (include) values.append(field).append(',');
    }

    private void reportFailure(String event, String operation, int device, int fid,
            String detail, Throwable failure, Object... extraFields) {
        Object[] fields = new Object[14 + extraFields.length];
        int index = 0;
        index = put(fields, index, "operation", operation);
        index = put(fields, index, "device", device);
        index = put(fields, index, "fid", fid);
        index = put(fields, index, "detail", detail);
        index = put(fields, index, "exception_class", failure.getClass().getName());
        index = put(fields, index, "exception_message",
                failure.getMessage() == null ? "" : failure.getMessage());
        index = put(fields, index, "stack_trace", stackTrace(failure));
        System.arraycopy(extraFields, 0, fields, index, extraFields.length);
        reportDiagnostic(event, fields);
    }

    private synchronized void reportDiagnostic(String event, Object... fields) {
        String operation = String.valueOf(field(fields, "operation"));
        String key = event + '|' + operation + '|' + field(fields, "device")
                + '|' + field(fields, "fid");
        StringBuilder signature = new StringBuilder();
        for (int index = 0; index + 1 < fields.length; index += 2) {
            String name = String.valueOf(fields[index]);
            if ("last_successful_get_age_ms".equals(name)
                    || "get_age_ms".equals(name)
                    || "read_duration_ms".equals(name)
                    || "callback_dispatch_age_ms".equals(name)
                    || "diagnostic_snapshot".equals(name)
                    || "received_t_ms".equals(name)) continue;
            signature.append(name).append('=').append(fields[index + 1]).append(';');
        }
        String previous = lastDiagnostics.put(key, signature.toString());
        if (signature.toString().equals(previous)
                && !"turn_telemetry_reconcile_conflict".equals(event)
                && !"turn_telemetry_freshness_failure".equals(event)) return;
        try { sink.onDiagnostic(event, fields); }
        catch (RuntimeException failure) {
            Log.e("TurnTelemetry", "diagnostic_sink_error event=" + event
                    + " operation=" + operation + " device=" + field(fields, "device")
                    + " fid=" + field(fields, "fid") + " diagnostic="
                    + Arrays.toString(fields), failure);
        }
    }

    private static Object field(Object[] fields, String name) {
        for (int index = 0; index + 1 < fields.length; index += 2) {
            if (name.equals(fields[index])) return fields[index + 1];
        }
        return "unknown";
    }

    private static int put(Object[] fields, int index, Object name, Object value) {
        fields[index] = name;
        fields[index + 1] = value;
        return index + 2;
    }

    private static String invalidReason(int fid, int rawValue) {
        if (rawValue == MISSING) return "missing_or_nan";
        if (fid == STALK_FID || fid == BLINK_FID) return "invalid_enum";
        return Float.isFinite(Float.intBitsToFloat(rawValue)) ? "out_of_range" : "non_finite";
    }

    private static Object decodedValue(int device, int fid, int rawValue) {
        if (device == STEERING_DEVICE && fid == STEERING_FID
                || device == SPEED_DEVICE && fid == SPEED_FID) {
            float decoded = Float.intBitsToFloat(rawValue);
            return Float.isFinite(decoded) ? decoded : Float.toString(decoded);
        }
        return rawValue;
    }

    private static String stackTrace(Throwable failure) {
        StringWriter text = new StringWriter();
        failure.printStackTrace(new PrintWriter(text));
        return text.toString();
    }

    private static long elapsed(long now, long then) {
        if (then == Long.MIN_VALUE || now < then) return Long.MAX_VALUE;
        return now - then;
    }

    private static boolean validSignal(int device, int fid, int value) {
        if (device == STALK_DEVICE && fid == STALK_FID) return validStalk(value);
        if (device == STEERING_DEVICE && fid == STEERING_FID) return validSteering(value);
        if (device == BLINK_DEVICE && fid == BLINK_FID) return validBlink(value);
        return device == SPEED_DEVICE && fid == SPEED_FID && validSpeed(value);
    }

    private static int liveMask(int device, int fid) {
        if (device == STALK_DEVICE && fid == STALK_FID) return LIVE_STALK;
        if (device == STEERING_DEVICE && fid == STEERING_FID) return LIVE_STEERING;
        if (device == BLINK_DEVICE && fid == BLINK_FID) return LIVE_BLINK;
        if (device == SPEED_DEVICE && fid == SPEED_FID) return LIVE_SPEED;
        return 0;
    }

    private static boolean validStalk(int value) { return value >= 1 && value <= 5; }
    private static boolean validBlink(int value) { return value >= 1 && value <= 9; }
    private static boolean validSteering(int value) {
        float decoded = Float.intBitsToFloat(value);
        return Float.isFinite(decoded) && decoded >= -780.0f && decoded <= 780.0f;
    }
    private static boolean validSpeed(int value) {
        float decoded = Float.intBitsToFloat(value);
        return Float.isFinite(decoded) && decoded >= 0.0f && decoded <= 350.0f;
    }

    @Override public void close() {
        active = false;
        subscribed = false;
        generation++;
        arrivals = new ArrivalState();
        closeSubscription();
        resetBaseline();
    }

    private static final class ArrivalState {
        final AtomicLong stalk = new AtomicLong();
        final AtomicLong steering = new AtomicLong();
        final AtomicLong blink = new AtomicLong();
        final AtomicLong speed = new AtomicLong();
        long appliedStalk;
        long appliedSteering;
        long appliedBlink;
        long appliedSpeed;

        AtomicLong forSignal(int device, int fid) {
            if (device == STALK_DEVICE && fid == STALK_FID) return stalk;
            if (device == STEERING_DEVICE && fid == STEERING_FID) return steering;
            if (device == BLINK_DEVICE && fid == BLINK_FID) return blink;
            if (device == SPEED_DEVICE && fid == SPEED_FID) return speed;
            return null;
        }
        boolean applyIfNewer(int device, int fid, long sequence) {
            if (device == STALK_DEVICE && fid == STALK_FID) {
                if (sequence <= appliedStalk) return false;
                appliedStalk = sequence;
            } else if (device == STEERING_DEVICE && fid == STEERING_FID) {
                if (sequence <= appliedSteering) return false;
                appliedSteering = sequence;
            } else if (device == BLINK_DEVICE && fid == BLINK_FID) {
                if (sequence <= appliedBlink) return false;
                appliedBlink = sequence;
            } else if (device == SPEED_DEVICE && fid == SPEED_FID) {
                if (sequence <= appliedSpeed) return false;
                appliedSpeed = sequence;
            } else return false;
            return true;
        }
        long[] snapshot() {
            return new long[]{stalk.get(), steering.get(), blink.get(), speed.get()};
        }
        boolean[] unchanged(long[] before) {
            return new boolean[]{before[0] == stalk.get() && before[0] == appliedStalk,
                    before[1] == steering.get() && before[1] == appliedSteering,
                    before[2] == blink.get() && before[2] == appliedBlink,
                    before[3] == speed.get() && before[3] == appliedSpeed};
        }
    }
}
