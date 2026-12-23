package com.byd.extend;

import android.content.Context;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import java.util.function.BooleanSupplier;

/** App-side endpoint. Only the Android-registered app can bind LauncherMap. */
final class ClusterLauncherClient {
    static final String REPLY = "com.byd.extend.IClusterRequest";
    static final int CURRENT = 1, RESULT = 2, DISPATCH = 3;
    private final Context context;
    private final BooleanSupplier attached;
    private final ClusterFullscreenController.Events events;
    private volatile CancellationSignal active;
    private long lastRequest;

    ClusterLauncherClient(Context context, BooleanSupplier attached, ClusterFullscreenController.Events events) {
        this.context = context;
        this.attached = attached;
        this.events = events;
    }

    synchronized void cancel() {
        if (active != null) active.cancel();
        active = null;
    }

    synchronized void receive(Bundle data) {
        long session = data.getLong("session"), request = data.getLong("request");
        int operation = data.getInt("operation");
        IBinder reply = data.getBinder("reply");
        if (session <= 0 || request <= 0 || operation < 1 || operation > 4 || reply == null)
            throw new IllegalArgumentException("invalid LauncherMap request");
        if (data.getBoolean("cancel")) {
            if (request == lastRequest) cancel();
            return;
        }
        if (!attached.getAsBoolean() || request <= lastRequest) return;
        cancel();
        lastRequest = request;
        CancellationSignal signal = active = new CancellationSignal();
        new Thread(() -> {
            long[] timings = new long[2];
            BooleanSupplier current = () -> attached.getAsBoolean() && signal == active
                    && exchange(reply, session, request, CURRENT, null, timings);
            BooleanSupplier dispatch = () -> attached.getAsBoolean() && signal == active
                    && exchange(reply, session, request, DISPATCH, null, timings);
            ClusterFullscreenProtocol.Result result = ClusterFullscreenProtocol.dispatch(
                    context, operation, current, dispatch, signal, timings);
            if (!result.succeeded() && !"cancelled".equals(result.error))
                events.log("cluster_launcher_error", "session", session, "request", request,
                        "operation", operation, "state", result.state(), "error", result.error);
            if (signal == active && attached.getAsBoolean())
                exchange(reply, session, request, RESULT, result, timings);
        }, "cluster-launcher").start();
    }

    private boolean exchange(IBinder owner, long session, long request, int code,
            ClusterFullscreenProtocol.Result result, long[] timings) {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(REPLY);
            data.writeLong(session);
            data.writeLong(request);
            if (result != null) {
                data.writeString(result.error);
                data.writeInt(result.indeterminate ? 1 : 0);
                data.writeLong(timings[0]);
                data.writeLong(timings[1]);
            }
            if (!owner.transact(code, data, reply, 0))
                throw new RemoteException("cluster request not handled");
            reply.readException();
            return reply.readInt() == 1;
        } catch (RemoteException | RuntimeException error) {
            events.log("cluster_launcher_ipc_error", "session", session, "request", request,
                    "operation", result == null ? "check_current" : "send_result",
                    "error", ClusterFullscreenProtocol.stackTrace(error));
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
