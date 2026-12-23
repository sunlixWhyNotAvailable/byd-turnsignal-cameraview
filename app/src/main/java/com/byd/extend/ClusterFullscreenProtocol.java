package com.byd.extend;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.CancellationSignal;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

final class ClusterFullscreenProtocol {
    private static final ComponentName SERVICE = new ComponentName(
            "com.byd.launchermap", "com.autosdk.protocol.service.ProtocolService");
    private static final String SERVICE_ACTION =
            "action.com.autosdk.protocol.ProtocolService";
    private static final String DESCRIPTOR =
            "com.autosdk.protocol.IProtocolAidlInterface";
    private static final int TRANSACTION_SET_PROTOCOL_MODEL = 1;
    private static final int PROTOCOL_INSTRUMENT_NAVIGATION_TYPE = 30011;
    private static final int ACTION_SET = 1;
    private static final long SERVICE_READY_TIMEOUT_MS = 15_000;
    private static final long TRANSACTION_TIMEOUT_MS = 3_000;
    private static final AtomicBoolean TRANSACTION_IN_FLIGHT = new AtomicBoolean();

    static final class Result {
        final String error;
        final boolean retryable, indeterminate;

        Result(String error, boolean retryable, boolean indeterminate) {
            this.error = error;
            this.retryable = retryable;
            this.indeterminate = indeterminate;
        }

        boolean succeeded() { return error.isEmpty(); }
        String state() { return succeeded() ? "success" : indeterminate ? "indeterminate" : "failed"; }
    }

    private ClusterFullscreenProtocol() {}

    static Result dispatch(Context context, int operation, BooleanSupplier current,
            BooleanSupplier dispatch, CancellationSignal cancellation, long[] timings) {
        if (operation < 1 || operation > 4) throw new IllegalArgumentException("navigation operation " + operation);
        long start = android.os.SystemClock.elapsedRealtime();
        CountDownLatch connected = new CountDownLatch(1);
        AtomicReference<IBinder> binder = new AtomicReference<>();
        ServiceConnection connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                binder.set(service);
                connected.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                binder.set(null);
                connected.countDown();
            }
        };
        boolean bindAttempted = false;
        boolean submitted = false;
        try {
            cancellation.setOnCancelListener(connected::countDown);
            if (cancellation.isCanceled() || !current.getAsBoolean())
                return new Result("cancelled", false, false);
            if (TRANSACTION_IN_FLIGHT.get())
                return new Result("previous transaction still in flight", false, true);
            Intent intent = new Intent(SERVICE_ACTION).setComponent(SERVICE);
            bindAttempted = true;
            boolean bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE);
            if (!bound) return bindFailure(context, intent);
            long serviceDeadlineNanos = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(SERVICE_READY_TIMEOUT_MS);
            if (!await(connected, serviceDeadlineNanos)) {
                return new Result("service readiness timeout after "
                        + SERVICE_READY_TIMEOUT_MS + "ms", true, false);
            }
            if (cancellation.isCanceled() || !current.getAsBoolean())
                return new Result("cancelled", false, false);
            timings[0] = android.os.SystemClock.elapsedRealtime() - start;
            IBinder service = binder.get();
            if (service == null) return new Result("service disconnected", true, false);
            if (cancellation.isCanceled() || !current.getAsBoolean())
                return new Result("cancelled", false, false);
            if (!TRANSACTION_IN_FLIGHT.compareAndSet(false, true))
                return new Result("previous transaction still in flight", false, true);
            CountDownLatch transacted = new CountDownLatch(1);
            AtomicReference<Result> result = new AtomicReference<>();
            long transactionDeadlineNanos = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(TRANSACTION_TIMEOUT_MS);
            try {
                new Thread(() -> {
                    try {
                        if (cancellation.isCanceled() || !dispatch.getAsBoolean()) {
                            result.set(new Result("cancelled", false, false));
                        } else {
                            timings[1] = android.os.SystemClock.elapsedRealtime();
                            result.set(transact(service, context.getPackageName(), operation));
                        }
                    } catch (RuntimeException error) {
                        result.set(new Result(stackTrace(error), false, true));
                    } finally {
                        TRANSACTION_IN_FLIGHT.set(false);
                        transacted.countDown();
                    }
                }, "BydExtendCameraProtocol30011").start();
                submitted = true;
            } catch (RuntimeException | Error error) {
                TRANSACTION_IN_FLIGHT.set(false);
                throw error;
            }
            if (!await(transacted, transactionDeadlineNanos)) {
                return new Result("transaction outcome indeterminate after "
                        + TRANSACTION_TIMEOUT_MS + "ms",
                        false, true);
            }
            return result.get();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new Result(stackTrace(error), false, submitted);
        } catch (RuntimeException error) {
            return new Result("cluster fullscreen dispatch failed:\n"
                    + stackTrace(error), false, submitted);
        } finally {
            cancellation.setOnCancelListener(null);
            if (bindAttempted) {
                try {
                    context.unbindService(connection);
                } catch (RuntimeException error) {
                    com.byd.extend.remote.CameraViewingDiagnostics.failure(
                            "cluster_fullscreen_unbind_secondary", "shared", error);
                }
            }
        }
    }

    /** Explains a refused bind; only an unexplained refusal stays retryable. */
    private static Result bindFailure(Context context, Intent intent) {
        try {
            PackageManager packages = context.getPackageManager();
            int state;
            try {
                state = packages.getApplicationEnabledSetting(SERVICE.getPackageName());
            } catch (IllegalArgumentException missing) {
                return classifyBindFailure(false, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, false);
            }
            return classifyBindFailure(true, state, packages.resolveService(intent, 0) != null);
        } catch (RuntimeException probe) {
            return new Result("bind rejected: cause_unknown; probe failed:\n" + stackTrace(probe),
                    true, false);
        }
    }

    static Result classifyBindFailure(boolean installed, int enabledState, boolean resolvable) {
        if (!installed) {
            return new Result("bind rejected: package_not_installed " + SERVICE.getPackageName(),
                    false, false);
        }
        if (enabledState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                || enabledState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                || enabledState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED) {
            return new Result("bind rejected: package_disabled state=" + enabledState, false, false);
        }
        if (!resolvable) {
            return new Result("bind rejected: service_not_resolvable state=" + enabledState,
                    false, false);
        }
        return new Result("bind rejected: bind_returned_false state=" + enabledState
                + " resolvable=true", true, false);
    }

    private static boolean await(CountDownLatch latch, long deadlineNanos)
            throws InterruptedException {
        long remaining = deadlineNanos - System.nanoTime();
        return remaining > 0 && latch.await(remaining, TimeUnit.NANOSECONDS);
    }

    private static Result transact(IBinder binder, String packageName, int operation) {
        Parcel request = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            request.writeInterfaceToken(DESCRIPTOR);
            request.writeInt(1);
            writeProtocolModel(request, packageName, operation);
            if (!binder.transact(TRANSACTION_SET_PROTOCOL_MODEL, request, reply, 0)) {
                return new Result("30011 transaction rejected", false, false);
            }
            reply.readException();
            return new Result("", false, false);
        } catch (Exception error) {
            return new Result("30011 transaction failed:\n" + stackTrace(error), false, true);
        } finally {
            reply.recycle();
            request.recycle();
        }
    }

    static void writeProtocolModel(Parcel parcel, String packageName, int operation) {
        parcel.writeInt(PROTOCOL_INSTRUMENT_NAVIGATION_TYPE);
        parcel.writeLong(System.currentTimeMillis());
        parcel.writeInt(0);
        parcel.writeString("0");
        parcel.writeString(packageName);
        parcel.writeString("");
        parcel.writeInt(ACTION_SET);
        parcel.writeInt(operation);
        parcel.writeString("");
        parcel.writeString("");
        parcel.writeInt(0);
        parcel.writeString(null);
        parcel.writeString(null);
        parcel.writeString("");
        parcel.writeString(null);
        parcel.writeString(null);
        parcel.writeInt(1);
        parcel.writeInt(0);
        parcel.writeInt(0);
        parcel.writeInt(1);
    }

    static String stackTrace(Throwable error) {
        StringWriter trace = new StringWriter();
        error.printStackTrace(new PrintWriter(trace));
        return trace.toString();
    }

}
