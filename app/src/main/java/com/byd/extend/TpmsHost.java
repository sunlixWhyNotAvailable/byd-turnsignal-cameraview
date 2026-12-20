package com.byd.extend;

import android.content.Context;
import android.os.Binder;
import android.os.Parcel;
import android.os.Process;
import android.util.Log;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.LinkedBlockingQueue;
import static com.byd.extend.TpmsClient.*;
import static com.byd.extend.TurnSignalShellProtocol.*;

/** One diagnostic session at a time. Only the authenticated app can inspect its results. */
final class TpmsHost {
    interface LogEvent { void emit(String kind, Object... fields); }
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(1), r -> new Thread(r, "tpms-session"));
    private String owner;
    private volatile Result state;
    private String checkOwner;
    private volatile Result checkState;

    synchronized void transact(int code, Parcel data, Parcel reply, Context system, int appUid, LogEvent log) {
        if (Binder.getCallingUid() != appUid) throw new SecurityException("TPMS caller");
        if (worker.isShutdown() && code != TX_TPMS_STATUS) throw new IllegalStateException("TPMS retiring");
        if (data.dataAvail() > 2048) throw new IllegalArgumentException("TPMS request too large");
        String ref = data.readString();
        if (ref == null || !ref.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("Invalid TPMS reference");
        Plan plan = code == TX_TPMS_WRITE || code == TX_TPMS_RESTORE
                ? Plan.read(data, code == TX_TPMS_RESTORE) : null;
        if (data.dataAvail() != 0) throw new IllegalArgumentException("Unexpected TPMS data");
        if (code == TX_TPMS_CHECK_VEHICLE) {
            // Keep readiness separate: a check must never consume a diagnostic result.
            if (ref.equals(checkOwner)) {
                checkState.send(reply);
            } else if ((checkState != null && checkState.phase != Phase.DONE)
                    || (state != null && state.phase != Phase.DONE)) {
                Result.progress(Phase.BUSY, -1).send(reply);
            } else {
                checkOwner = ref;
                checkState = Result.progress(Phase.CHECKING, -1);
                try {
                    worker.execute(() -> checkVehicle(ref, log));
                } catch (RuntimeException failure) {
                    checkState = interrupted();
                    throw failure;
                }
                checkState.send(reply);
            }
        } else if (code == TX_TPMS_STATUS && ref.equals(checkOwner)) {
            checkState.send(reply);
        } else if (ref.equals(owner)) {
            state.send(reply);
        } else if (state != null && state.phase != Phase.DONE) {
            Result.progress(Phase.BUSY, -1).send(reply);
        } else if (code == TX_TPMS_STATUS) {
            interrupted().send(reply);
        } else {
            owner = ref;
            state = Result.progress(plan == null ? Phase.READING : Phase.CHECKING, -1);
            try {
                worker.execute(() -> run(system, appUid, plan, ref, log));
            } catch (RuntimeException error) {
                state = interrupted();
                throw error;
            }
            state.send(reply);
        }
    }

    private static Result interrupted() {
        return new Result(Phase.DONE, Problem.INTERRUPTED, "", Collections.emptyList(), -1, false);
    }

    private static void requireWorker() {
        if (Process.myUid() != 2000 || Binder.getCallingUid() != Process.myUid())
            throw new SecurityException("Unexpected TPMS worker identity uid=" + Process.myUid());
    }

    private void checkVehicle(String ref, LogEvent log) {
        Problem result;
        try {
            requireWorker();
            result = TpmsTelemetry.check(log, ref, "preflight");
        } catch (Throwable failure) {
            report(log, ref, "preflight", failure);
            result = Problem.TELEMETRY_UNAVAILABLE;
        }
        checkState = new Result(Phase.DONE, result, "", Collections.emptyList(), -1, false);
    }

    private void run(Context system, int appUid, Plan plan, String ref, LogEvent log) {
        Result result;
        try {
            requireWorker();
            Context shell = system.createPackageContext("com.android.shell", 0);
            log.emit("tpms_begin", "reference", ref, "operation", plan == null ? "read" : "change",
                    "app_uid", appUid, "uid", Process.myUid(), "pid", Process.myPid(),
                    "user", Process.myUserHandle().toString(), "package", shell.getPackageName());
            result = new TpmsJob(this, appUid, plan, ref, log).run(shell);
        } catch (Throwable failure) {
            report(log, ref, "session", failure);
            result = plan == null
                    ? new Result(Phase.DONE, Problem.READ_FAILED, "", Collections.emptyList(), -1, false)
                    : interrupted();
        }
        state = result;
        log.emit("tpms_end", "reference", ref, "result", result.problem.name(), "slot", result.slot,
                "write_attempted", result.writeAttempted, "positions", result.ids.size());
    }

    static final class FidFailure extends java.io.IOException {
        final int fid;
        FidFailure(int fid, String operation, Throwable cause) {
            super(operation, cause);
            this.fid = fid;
        }
    }

    static void reportIdentity(LogEvent log, String ref, String operation, String f194) {
        String profile = TpmsData.profile(f194);
        log.emit("tpms_identity", "reference", ref, "operation", operation, "f194", f194,
                "profile", profile == null ? "UNKNOWN" : profile, "compatible", profile != null);
    }

    static void report(LogEvent log, String ref, String operation, Throwable failure) {
        java.io.StringWriter text = new java.io.StringWriter();
        failure.printStackTrace(new java.io.PrintWriter(text));
        String safe = text.toString().replaceAll("(?i)[0-9a-f]{8,}", "[redacted]");
        Log.e("Tpms", operation + " " + ref + " " + safe);
        Throwable source = failure;
        for (int i = 0; i < 16 && !(source instanceof FidFailure) && source.getCause() != null; i++)
            source = source.getCause();
        log.emit("tpms_error", "reference", ref, "operation", operation,
                "fid", source instanceof FidFailure ? ((FidFailure) source).fid : null, "cause", safe);
    }

    void progress(Phase phase, int slot) { state = Result.progress(phase, slot); }
    synchronized void stop() { worker.shutdown(); }

    // Never interrupt a diagnostic session between writes, default-session exit and readback.
    void awaitStopped() {
        stop();
        boolean interrupted = false;
        while (!worker.isTerminated()) {
            try { worker.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS); }
            catch (InterruptedException ignored) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
