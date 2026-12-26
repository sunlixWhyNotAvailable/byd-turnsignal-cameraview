package com.byd.extend;

import android.content.Context;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Bounded app-side reconciliation for the shell recovery singleton. */
final class AvasRecoveryDaemonController implements AutoCloseable {
    private static final long READY_TIMEOUT_MS = 3_000L;
    private static final long READY_INTERVAL_MS = 100L;
    private static final long FAILURE_BACKOFF_MS = 30_000L;

    private final Context context;
    private final BiConsumer<String, Object[]> events;
    private final Consumer<Boolean> ownershipChanged;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "avas-recovery-control"));
    private final String apkIdentity;
    private final WifiPolicyRecovery wifiPolicy;
    private long retryAfterMs;
    private boolean transportFailureBackoff;
    private boolean closed;
    private long desiredGeneration;
    private boolean desiredRequired;
    private boolean desiredRecovery;
    private boolean desiredRecording;
    private boolean desiredWifi;
    private volatile boolean ownsRecovery;
    private final String controlPrefix = java.util.UUID.randomUUID().toString();
    private long controlSequence;
    private IBinder lastControlledDaemon;
    private String lastControlState = "";
    private int heartbeatPid;
    private long heartbeatGeneration;
    private long heartbeatLogRevision;

    AvasRecoveryDaemonController(Context context, BiConsumer<String, Object[]> events,
            Consumer<Boolean> ownershipChanged) {
        this.context = context.getApplicationContext();
        this.events = events;
        this.ownershipChanged = ownershipChanged;
        apkIdentity = currentApkIdentity(this.context);
        wifiPolicy = new WifiPolicyRecovery(this.context, this::emit);
    }

    synchronized void reconcile(boolean required, String reason) {
        reconcile(required, false, reason);
    }

    synchronized void authenticatedTransportRestored() {
        if (closed) return;
        worker.execute(() -> {
            if (!transportFailureBackoff) return;
            transportFailureBackoff = false;
            retryAfterMs = 0;
            emit("avas_recovery_daemon_backoff_cleared", "reason", "authenticated_transport_restored");
        });
    }

    synchronized void reconcile(boolean recovery, boolean recording, String reason) {
        reconcile(recovery, recording, false, reason);
    }

    synchronized String reconcile(boolean recovery, boolean recording, boolean keepWifi, String reason) {
        if (closed) return "";
        boolean required = recovery || recording || keepWifi;
        boolean changed = desiredGeneration == 0 || desiredRequired != required || desiredRecovery != recovery
                || desiredRecording != recording || desiredWifi != keepWifi;
        if (changed) {
            desiredRequired = required;
            desiredRecovery = recovery;
            desiredRecording = recording;
            desiredWifi = keepWifi;
            desiredGeneration++;
        }
        long generation = desiredGeneration;
        AvasRecoveryDaemonProtocol.Control request = new AvasRecoveryDaemonProtocol.Control(
                controlPrefix + ":" + ++controlSequence, reason, generation);
        if (changed) {
            android.content.SharedPreferences settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
            emit("avas_recovery_daemon_requested", "control_id", request.id, "generation", generation,
                    "reason", reason, "recovery", recovery, "recording_requested", recording, "keep_wifi", keepWifi,
                    "recording_preference", settings.getBoolean(ContinuousLogcatRecorder.PREF_ENABLED, false),
                    "recording_gate", CameraHelperService.logcatRecordingGate(context, settings));
        }
        worker.execute(() -> {
            try {
                reconcileOnWorker(required, recovery, recording, keepWifi, request);
            } finally {
                // Policy restoration remains necessary even when the daemon is no longer needed.
                if (isCurrent(required, generation)
                        && !LegacySettingsImporter.blocksRuntime(context)) wifiPolicy.reconcile();
            }
        });
        return request.id;
    }

    private void reconcileOnWorker(boolean required, boolean recovery, boolean recording, boolean keepWifi,
            AvasRecoveryDaemonProtocol.Control request) {
        String reason = request.reason;
        long generation = request.generation;
        if (!isCurrent(required, generation)) return;
        DaemonPing current = ping(resolve());
        boolean healthy = current.healthy(apkIdentity);
        setOwnsRecovery(recovery && healthy);
        if (!required || !healthy) heartbeatPid = 0;
        if (!required) {
            retryAfterMs = 0L;
            transportFailureBackoff = false;
            if (current.binder != null) control(current.binder, false, true, false, false, request);
            emit("avas_recovery_daemon_reconcile", "required", false,
                    "reason", reason, "pid", current.pid, "status", current.error,
                    "recording_requested", recording, "control_id", request.id, "generation", generation);
            return;
        }
        if (healthy) {
            retryAfterMs = 0L;
            transportFailureBackoff = false;
            if (!isCurrent(required, generation)) return;
            if (!control(current.binder, recovery, false, recording, keepWifi, request)) return;
            reportReady(current.pid, recording, request);
            return;
        }
        if (current.binder != null) control(current.binder, false, true, false, false,
                new AvasRecoveryDaemonProtocol.Control(request.id, "replace_daemon:" + reason, generation));
        if (!isCurrent(true, generation)) return;
        long now = SystemClock.elapsedRealtime();
        if (now < retryAfterMs) {
            emit("avas_recovery_daemon_deferred", "reason", reason,
                    "remaining_ms", retryAfterMs - now, "status", current.error);
            return;
        }
        HelperStartupDiagnostics startup = new HelperStartupDiagnostics(
                HelperStartupDiagnostics.Helper.KEEPALIVE, request.id);
        LocalAdbClient.Result launch = LocalAdbClient.executeAuthorized(
                context, HelperLinks.protect(HelperRegistration.KEEPALIVE, launchCommand(context.getApplicationInfo().sourceDir,
                        android.os.Process.myUid(), apkIdentity, recovery, recording, keepWifi, request)), this::emit);
        HelperLinks.launched(HelperRegistration.KEEPALIVE, launch);
        if (!isCurrent(true, generation)) {
            DaemonPing staleLaunch = ping(resolve());
            if (staleLaunch.binder != null) control(staleLaunch.binder, false, true, false, false,
                    new AvasRecoveryDaemonProtocol.Control(request.id, "superseded_launch:" + reason, generation));
            setOwnsRecovery(false);
            String cancellation = readinessCancellationReason(generation);
            if (cancellation != null) emitReadinessCancelled(cancellation);
            return;
        }
        if (!shouldAwaitReadiness(launch)) {
            retryAfterMs = now + FAILURE_BACKOFF_MS;
            transportFailureBackoff = launch.transportFailed();
            emit("avas_recovery_daemon_launch", "ok", false,
                    "control_id", request.id, "reason", reason, "generation", generation,
                    "authorization_required", launch.authorizationRequired,
                    "error", launch.error, "output", launch.output,
                    "transport_failure", transportFailureBackoff,
                    "error_stack", launch.cause == null ? "" : android.util.Log.getStackTraceString(launch.cause));
            inspectDaemon(startup, apkIdentity);
            startup.failed(context, "shell_launch", launch, null);
            return;
        }
        DaemonPing started;
        boolean[] cancellationReported = {false};
        try {
            started = awaitReadiness(launch, apkIdentity, () -> inspectDaemon(startup, apkIdentity),
                    SystemClock::elapsedRealtime, Thread::sleep,
                    () -> readinessCancellationReason(generation), cancellationReason -> {
                        cancellationReported[0] = true;
                        emitReadinessCancelled(cancellationReason);
                    });
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            emitReadinessCancelled("interrupted");
            return;
        }
        if (started != null) {
            if (!mayAcceptReadiness(generation)) {
                reportReadinessCancellation(generation, cancellationReported[0]);
                return;
            }
            retryAfterMs = 0L;
            control(started.binder, recovery, false, recording, keepWifi, request);
            transportFailureBackoff = false;
            setOwnsRecovery(recovery);
            if (launch.commandReadTimeout) {
                emit("avas_recovery_daemon_launch", "ok", true,
                        "control_id", request.id, "reason", reason, "generation", generation,
                        "pid", started.pid, "output", launch.output,
                        "command_read_timeout", launch.error);
            } else {
                emit("avas_recovery_daemon_launch", "ok", true,
                        "control_id", request.id, "reason", reason, "generation", generation,
                        "pid", started.pid, "output", launch.output);
            }
            return;
        }
        if (!mayAcceptReadiness(generation)) {
            reportReadinessCancellation(generation, cancellationReported[0]);
            return;
        }
        retryAfterMs = SystemClock.elapsedRealtime() + FAILURE_BACKOFF_MS;
        transportFailureBackoff = false;
        emit("avas_recovery_daemon_launch", "ok", false,
                "control_id", request.id, "reason", reason, "generation", generation,
                "error", "readiness_timeout", "output", launch.output);
        startup.failed(context, "binder_readiness", launch, null);
    }

    static boolean shouldAwaitReadiness(LocalAdbClient.Result launch) {
        return launch.ok || launch.commandReadTimeout || HelperRegistration.started(launch);
    }

    static DaemonPing awaitReadiness(LocalAdbClient.Result launch, String expectedIdentity,
            Supplier<DaemonPing> probe, LongSupplier elapsedRealtime,
            DaemonReadinessSleeper sleeper, Supplier<String> cancellationReason,
            Consumer<String> onCancelled)
            throws InterruptedException {
        if (!shouldAwaitReadiness(launch)) return null;
        long deadline = elapsedRealtime.getAsLong() + READY_TIMEOUT_MS;
        do {
            if (reportCancellation(cancellationReason, onCancelled)) return null;
            DaemonPing current = probe.get();
            if (current.healthy(expectedIdentity)) {
                return reportCancellation(cancellationReason, onCancelled) ? null : current;
            }
            if (reportCancellation(cancellationReason, onCancelled)) return null;
            sleeper.sleep(READY_INTERVAL_MS);
        } while (elapsedRealtime.getAsLong() < deadline);
        return null;
    }

    private static boolean reportCancellation(
            Supplier<String> cancellationReason, Consumer<String> onCancelled) {
        String reason = cancellationReason.get();
        if (reason == null || reason.isEmpty()) return false;
        onCancelled.accept(reason);
        return true;
    }

    private boolean mayAcceptReadiness(long generation) {
        synchronized (this) {
            return !closed && desiredRequired && desiredGeneration == generation;
        }
    }

    private String readinessCancellationReason(long generation) {
        synchronized (this) {
            return readinessCancellationReason(
                    closed, desiredRequired, desiredGeneration == generation);
        }
    }

    static String readinessCancellationReason(
            boolean stopped, boolean required, boolean currentGeneration) {
        if (stopped) return "stopped";
        if (!required) return "not_required";
        return currentGeneration ? null : "superseded";
    }

    private void reportReadinessCancellation(long generation, boolean alreadyReported) {
        if (alreadyReported) return;
        String reason = readinessCancellationReason(generation);
        if (reason != null) emitReadinessCancelled(reason);
    }

    private void emitReadinessCancelled(String reason) {
        emit("avas_recovery_daemon_readiness_cancelled", "reason", reason);
    }

    @FunctionalInterface
    interface DaemonReadinessSleeper {
        void sleep(long millis) throws InterruptedException;
    }

    boolean ownsRecovery() {
        return ownsRecovery;
    }

    private synchronized boolean isCurrent(boolean required, long generation) {
        return desiredRequired == required && desiredGeneration == generation;
    }

    private void setOwnsRecovery(boolean owns) {
        if (ownsRecovery == owns) return;
        ownsRecovery = owns;
        if (ownershipChanged != null) ownershipChanged.accept(owns);
    }

    // Only filter the two journals, never the heartbeat sent to the daemon.
    void reportReady(int pid, boolean recording, AvasRecoveryDaemonProtocol.Control request) {
        if ("service_not_ready".equals(request.reason)) heartbeatPid = 0;
        if ("service_heartbeat".equals(request.reason) && !DiagnosticLogPolicy.extended()) {
            long revision = DiagnosticLogPolicy.revision();
            if (heartbeatPid == pid && heartbeatGeneration == request.generation
                    && heartbeatLogRevision == revision) return;
            heartbeatPid = pid;
            heartbeatGeneration = request.generation;
            heartbeatLogRevision = revision;
        }
        emit("avas_recovery_daemon_reconcile", "required", true,
                "reason", request.reason, "pid", pid, "status", "ready",
                "recording_requested", recording, "control_id", request.id, "generation", request.generation);
    }

    private boolean control(IBinder binder, boolean enabled, boolean shutdown,
            boolean recording, boolean keepWifi, AvasRecoveryDaemonProtocol.Control request) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        String state = enabled + "/" + shutdown + "/" + recording + "/" + keepWifi;
        boolean changed = !binder.equals(lastControlledDaemon) || !state.equals(lastControlState);
        if (changed) {
            heartbeatPid = 0;
            emitControl("requested", request, enabled, shutdown, recording, keepWifi);
        }
        try {
            data.writeInterfaceToken(AvasRecoveryDaemonProtocol.DESCRIPTOR);
            int transaction = shutdown ? AvasRecoveryDaemonProtocol.TX_SHUTDOWN
                    : AvasRecoveryDaemonProtocol.TX_SET_ENABLED;
            if (!shutdown) {
                data.writeInt(enabled ? 1 : 0);
                data.writeInt(recording ? 1 : 0);
                data.writeInt(keepWifi ? 1 : 0);
            }
            request.writeTo(data);
            if (!binder.transact(transaction, data, reply, 0)) {
                throw new IllegalStateException("daemon transaction rejected");
            }
            reply.readException();
            lastControlledDaemon = binder;
            lastControlState = state;
            if (changed) emitControl("acknowledged", request, enabled, shutdown, recording, keepWifi);
            return true;
        } catch (Throwable failure) {
            lastControlState = "";
            heartbeatPid = 0;
            emit("avas_recovery_daemon_control_failed", "shutdown", shutdown,
                    "enabled", enabled, "recording_requested", recording, "keep_wifi", keepWifi,
                    "control_id", request.id, "reason", request.reason, "generation", request.generation,
                    "error", summary(failure),
                    "error_stack", android.util.Log.getStackTraceString(failure));
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void emitControl(String phase, AvasRecoveryDaemonProtocol.Control request,
            boolean enabled, boolean shutdown, boolean recording, boolean keepWifi) {
        emit("avas_recovery_daemon_control", "phase", phase, "control_id", request.id,
                "generation", request.generation, "reason", request.reason, "recovery", enabled,
                "shutdown", shutdown, "recording_requested", recording, "keep_wifi", keepWifi);
    }

    private DaemonPing inspectDaemon(HelperStartupDiagnostics startup, String identity) {
        try {
            DaemonPing result = ping(lookupDaemon());
            startup.ping = (result.error.isEmpty() ? (result.healthy(identity) ? "ready" : "identity_mismatch")
                    : result.error) + " pid=" + result.pid + " apk_matches=" + identity.equals(result.identity);
            return result;
        } catch (Exception lookup) {
            startup.ping = "lookup_failed: " + HelperStartupDiagnostics.describe(lookup);
            return DaemonPing.failed(startup.ping);
        }
    }

    private DaemonPing ping(IBinder binder) {
        if (binder == null) return DaemonPing.failed("unavailable");
        if (!binder.isBinderAlive()) return DaemonPing.failed("binder_dead");
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AvasRecoveryDaemonProtocol.DESCRIPTOR);
            if (!binder.transact(AvasRecoveryDaemonProtocol.TX_PING, data, reply, 0)) {
                return DaemonPing.failed("ping_rejected");
            }
            reply.readException();
            int version = reply.readInt();
            int pid = reply.readInt();
            String identity = reply.readString();
            if (version != AvasRecoveryDaemonProtocol.VERSION) {
                return new DaemonPing(binder, pid, identity, "protocol_mismatch received=" + version);
            }
            return new DaemonPing(binder, pid, identity, "");
        } catch (Throwable failure) {
            return DaemonPing.failed("ping_failed: " + HelperStartupDiagnostics.describe(failure));
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static IBinder lookupDaemon() throws Exception {
        return HelperLinks.find(HelperRegistration.KEEPALIVE);
    }

    private static IBinder resolve() {
        try {
            return lookupDaemon();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Fixed diagnostic operation; never stops recovery or launches a player. Worker only. */
    static int clearContinuousLogcat(Context context) throws Exception {
        IBinder binder = resolve();
        if (binder != null && binder.isBinderAlive()) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(AvasRecoveryDaemonProtocol.DESCRIPTOR);
                new AvasRecoveryDaemonProtocol.Control(java.util.UUID.randomUUID().toString(),
                        "user_logcat_clear", -1L).writeTo(data);
                if (!binder.transact(AvasRecoveryDaemonProtocol.TX_CLEAR_LOGCAT, data, reply, 0)) {
                    throw new IllegalStateException("Active daemon does not support Logcat Clear");
                }
                reply.readException();
                return reply.readInt();
            } finally {
                data.recycle();
                reply.recycle();
            }
        }
        // Automation can be OFF. A one-shot shell invocation owns the same singleton lock
        // before clearing; it neither starts recovery nor races an emerging live writer.
        String command = "CLASSPATH=" + shellQuote(context.getApplicationInfo().sourceDir)
                + " app_process /system/bin " + AvasRecoveryDaemonProtocol.MAIN_CLASS + " "
                + android.os.Process.myUid() + " " + shellQuote(currentApkIdentity(context))
                + " --clear-logcat";
        LocalAdbClient.Result result = LocalAdbClient.executeAuthorized(context, command,
                (kind, fields) -> AvasRecoveryJournal.event(context, kind, fields));
        if (!result.ok) throw new IllegalStateException("Logcat Clear failed: " + result.error);
        for (String line : result.output.split("\\r?\\n")) {
            if (line.matches("CLEARED [0-9]+")) return Integer.parseInt(line.substring(8));
        }
        throw new IllegalStateException("Logcat Clear did not acknowledge completion");
    }

    static String currentApkIdentity(Context context) {
        try {
            long update = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).lastUpdateTime;
            return context.getApplicationInfo().sourceDir + ":" + update;
        } catch (Throwable ignored) {
            return context.getApplicationInfo().sourceDir + ":unknown";
        }
    }

    static String launchCommand(String apkPath, int appUid, String identity) {
        return launchCommand(apkPath, appUid, identity, true, false);
    }

    static String launchCommand(String apkPath, int appUid, String identity,
            boolean recovery, boolean recording) {
        return launchCommand(apkPath, appUid, identity, recovery, recording, false);
    }

    static String launchCommand(String apkPath, int appUid, String identity,
            boolean recovery, boolean recording, boolean keepWifi) {
        return launchCommand(apkPath, appUid, identity, recovery, recording, keepWifi,
                AvasRecoveryDaemonProtocol.Control.unknown());
    }

    static String launchCommand(String apkPath, int appUid, String identity,
            boolean recovery, boolean recording, boolean keepWifi, AvasRecoveryDaemonProtocol.Control request) {
        String apk = shellQuote(apkPath);
        String quotedIdentity = shellQuote(identity);
        String process = AvasRecoveryDaemonProtocol.PROCESS_NAME;
        return "for pid in $(pidof " + process
                + " 2>/dev/null); do kill \"$pid\" 2>/dev/null || true; done; "
                + "wait_count=0; while [ -n \"$(pidof " + process + " 2>/dev/null)\" ] "
                + "&& [ \"$wait_count\" -lt 30 ]; do sleep 0.1; "
                + "wait_count=$((wait_count + 1)); done; "
                + "if [ -n \"$(pidof " + process + " 2>/dev/null)\" ]; then "
                + "echo daemon_stop_timeout; false; else "
                + "rm -f " + AvasRecoveryDaemonProtocol.LOCK_PATH + "; "
                + ": >" + AvasRecoveryDaemonProtocol.BOOT_LOG_PATH + "; "
                + "trap '' HUP; CLASSPATH=" + apk
                + " setsid app_process /system/bin --nice-name=" + process + " "
                + AvasRecoveryDaemonProtocol.MAIN_CLASS + " " + appUid + " " + quotedIdentity
                + " " + (recovery ? "1" : "0") + " " + (recording ? "1" : "0")
                + " " + (keepWifi ? "1" : "0")
                + " " + shellQuote(request.id) + " " + shellQuote(request.reason) + " " + request.generation
                + " </dev/null >>" + AvasRecoveryDaemonProtocol.BOOT_LOG_PATH + " 2>&1 & "
                + HelperStartupDiagnostics.Helper.KEEPALIVE.registrationCheck() + "; fi";
    }

    private static String shellQuote(String value) {
        return "'" + String.valueOf(value).replace("'", "'\\''") + "'";
    }

    private void emit(String kind, Object... fields) {
        AvasRecoveryJournal.event(context, kind, fields);
        if (events != null) events.accept(kind, fields == null ? new Object[0] : fields);
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        if (!desiredRequired) {
            AvasRecoveryDaemonProtocol.Control request = new AvasRecoveryDaemonProtocol.Control(
                    controlPrefix + ":" + ++controlSequence, "controller_close", desiredGeneration);
            worker.execute(() -> {
                DaemonPing current = ping(resolve());
                if (current.binder != null) control(current.binder, false, true, false, false, request);
                setOwnsRecovery(false);
            });
        }
        worker.shutdown();
    }

    static final class DaemonPing {
        final IBinder binder;
        final int pid;
        final String identity;
        final String error;

        DaemonPing(IBinder binder, int pid, String identity, String error) {
            this.binder = binder;
            this.pid = pid;
            this.identity = identity == null ? "" : identity;
            this.error = error;
        }

        static DaemonPing failed(String error) {
            return new DaemonPing(null, -1, "", error);
        }

        boolean healthy(String expectedIdentity) {
            return binder != null && pid > 0 && error.isEmpty() && identity.equals(expectedIdentity);
        }
    }

    private static String summary(Throwable error) {
        String message = error == null ? "unknown" : error.getMessage();
        return error == null ? "unknown" : error.getClass().getSimpleName()
                + (message == null || message.isEmpty() ? "" : ": " + message);
    }
}
