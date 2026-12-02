package com.byd.extend;

import android.content.Context;
import android.os.Binder;
import android.os.DeadObjectException;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import java.util.Arrays;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Serial remote routes. App Binder calls never run on the camera-shell UI thread. */
final class LegacyBlindWindowPeer {
    private final CameraModeClient client;
    private final int appUid;
    private final Handler handler;
    private final Consumer<String> forward;
    private final BiConsumer<String, Object[]> events;
    private final int[] requests = new int[CameraOverlayProfile.BLIND_COUNT];
    private IBinder endpoint;
    private volatile IBinder callback;
    private final java.util.concurrent.ExecutorService remote =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "app-blind-window"));
    private final java.util.concurrent.atomic.AtomicLongArray revisions =
            new java.util.concurrent.atomic.AtomicLongArray(CameraOverlayProfile.BLIND_COUNT);

    long revision(int id) { return id >= 0 && id < requests.length ? revisions.get(id) : 0; }
    void cancel(int id) { if (id >= 0 && id < requests.length) revisions.incrementAndGet(id); }
    void cancelAll() { for (int id = 0; id < requests.length; id++) cancel(id); }

    <T> T call(java.util.concurrent.Callable<T> operation) throws Exception {
        if (android.os.Looper.myLooper() == handler.getLooper())
            throw new IllegalStateException("app-window Binder call on camera main thread");
        // onTransact authenticated the caller before entering this worker. Work executes
        // as the camera-shell process, not with a borrowed app Binder identity.
        try { return remote.submit(operation).get(); }
        catch (java.util.concurrent.ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new IllegalStateException(cause);
        }
    }

    void closeAllAsync(String reason) {
        cancelAll();
        remote.execute(() -> {
            try { closeAll(reason); }
            catch (Exception error) { events.accept("camera_app_window_cleanup_failed", new Object[]{
                    "reason", reason, "stack", android.util.Log.getStackTraceString(error)}); }
        });
    }

    ShellCameraOverlay.SurfaceSnapshot acquire(int id, int request, int ownerUid, long revision) throws Exception {
        IBinder peer = route(id);
        if (peer == null) return null;
        if (requests[id] != request || revision != revision(id))
            throw new IllegalStateException("app window request expired");
        TurnSignalController.OverlaySurface copy = TurnSignalController.transactOverlayAcquire(
                peer, id, request, ownerUid);
        if (endpoint != peer || !peer.isBinderAlive() || requests[id] != request || revision != revision(id)
                || copy.requestId != request) {
            copy.surface.release();
            throw new IllegalStateException("app window surface owner/request expired");
        }
        return new ShellCameraOverlay.SurfaceSnapshot(copy.requestId,
                copy.surfaceGeneration, copy.surface, ownerUid, true);
    }

    LegacyBlindWindowPeer(Context context, int appUid, Handler handler, Consumer<String> forward,
            BiConsumer<String, Object[]> events) {
        client = new CameraModeClient(context);
        this.appUid = appUid;
        this.handler = handler;
        this.forward = forward;
        this.events = events;
    }

    static boolean tabletBlind(int id, int target) {
        return id >= 0 && id < CameraOverlayProfile.BLIND_COUNT && target == CameraDisplayTarget.TABLET;
    }

    IBinder route(int id) {
        return id >= 0 && id < requests.length && requests[id] != 0 ? endpoint : null;
    }

    int prepare(CameraShellProtocol.OverlaySpec spec, long revision) throws Exception {
        if (revision != revision(spec.cameraId)) throw new IllegalStateException("app window preparation cancelled");
        if (endpoint == null) connect();
        requests[spec.cameraId] = spec.requestId;
        try {
            int result = TurnSignalController.transactOverlayPrepare(endpoint, spec);
            if (revision != revision(spec.cameraId) || !endpoint.isBinderAlive())
                throw new IllegalStateException("app window preparation owner/request expired");
            return result;
        } catch (Exception failure) {
            try { close(spec.cameraId, "app_window_prepare_failed"); }
            catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    void closeRequest(int id, int request, String reason) throws Exception {
        if (id >= 0 && id < requests.length && requests[id] == request) {
            cancel(id);
            close(id, reason);
        }
    }

    void close(int id, String reason) throws Exception {
        IBinder peer = route(id);
        if (peer == null) return;
        try {
            TurnSignalController.transactOverlayClose(peer, id, reason);
            requests[id] = 0;
        } catch (DeadObjectException gone) {
            died(peer);
        }
    }

    void closeAll(String reason) throws Exception {
        for (int request : requests) {
            if (request == 0) continue;
            try {
                TurnSignalController.transactBlindCloseBatch(endpoint, reason);
                Arrays.fill(requests, 0);
            } catch (DeadObjectException gone) {
                died(endpoint);
            }
            return;
        }
    }

    void visuals(int radius, int transparency) throws Exception {
        if (endpoint != null) TurnSignalController.transactCameraVisuals(endpoint, radius, transparency);
    }

    private void connect() throws Exception {
        Binder listener = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (Binder.getCallingUid() != appUid) throw new SecurityException("blind-window callback UID");
                if (code != CameraShellProtocol.CB_EVENT) return false;
                data.enforceInterface(CameraShellProtocol.CALLBACK_DESCRIPTOR);
                String line = data.readString();
                handler.post(() -> { if (callback == this) forward.accept(line); });
                return true;
            }
        };
        IBinder peer = client.connectBlindWindows(listener);
        peer.linkToDeath(() -> remote.execute(() -> died(peer)), 0);
        endpoint = peer;
        callback = listener;
    }

    private void died(IBinder peer) {
        if (endpoint != peer) return;
        endpoint = null;
        callback = null;
        for (int id = 0; id < requests.length; id++) {
            int request = requests[id];
            requests[id] = 0;
            if (request != 0) events.accept("camera_overlay_surface", new Object[]{
                    "state", "destroyed", "camera_id", id, "request_id", request,
                    "reason", "app_window_owner_died"});
        }
    }
}
