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

/** Camera-shell main-thread routes for the app-owned tablet windows. */
final class LegacyBlindWindowPeer {
    private final CameraModeClient client;
    private final int appUid;
    private final Handler handler;
    private final Consumer<String> forward;
    private final BiConsumer<String, Object[]> events;
    private final int[] requests = new int[CameraOverlayProfile.BLIND_COUNT];
    private IBinder endpoint;
    private IBinder callback;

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

    int prepare(CameraShellProtocol.OverlaySpec spec) throws Exception {
        if (endpoint == null) connect();
        requests[spec.cameraId] = spec.requestId;
        try {
            return TurnSignalController.transactOverlayPrepare(endpoint, spec);
        } catch (Exception failure) {
            try { close(spec.cameraId, "app_window_prepare_failed"); }
            catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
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
        peer.linkToDeath(() -> handler.post(() -> died(peer)), 0);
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
