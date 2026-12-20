package com.byd.extend;

import android.content.Context;
import android.content.pm.ProviderInfo;
import android.hardware.display.DisplayManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Surface;

import org.json.JSONObject;

import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class CameraShellMain {
    private static final long LOG_FLUSH_DELAY_MS = 250;

    private CameraShellMain() {}

    static Map<String, Object> eventFieldMap(Object... fields) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (int i = 0; i + 1 < fields.length; i += 2) {
            values.put(String.valueOf(fields[i]), fields[i + 1]);
        }
        return values;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException(
                "usage: CameraShellMain <appUid> <versionCode>");
        int appUid = Integer.parseInt(args[0]);
        int versionCode = Integer.parseInt(args[1]);
        startupStage("lock_begin");
        OwnerLock owner = OwnerLock.acquire();
        if (owner == null) return;
        try {
            startupStage("context_begin");
            prepareMainLooperForShell();
            Context context = TurnSignalShellMain.shellContext(systemContext());
            startupStage("context_ready_provider_begin");
            try (AvasShellSettings.ProviderHandle settings = prepareSettings(context)) {
                startupStage("provider_ready");
                int blastAdapter = Settings.Global.getInt(
                        context.getContentResolver(), "use_blast_adapter_sv", 1);
                startupStage("fonts_begin");
                initializeSystemFontsForShell();
                startupStage("fonts_ready_windows_begin");
                Handler handler = new Handler(Looper.getMainLooper());
                ShellBinder binder = new ShellBinder(context, handler, appUid, versionCode);
                startupStage("windows_ready_binder_begin");
                binder.attachInterface(null, CameraShellProtocol.DESCRIPTOR);
                try {
                    Class<?> serviceManager = Class.forName("android.os.ServiceManager");
                    Method addService = serviceManager.getMethod(
                            "addService", String.class, IBinder.class);
                    addService.invoke(null, CameraShellProtocol.SERVICE_NAME, binder);
                    startupStage("binder_registered");
                    System.out.println("READY pid=" + Process.myPid()
                            + " protocol=" + CameraShellProtocol.VERSION
                            + " build=" + versionCode
                            + " settings_package=" + context.getPackageName()
                            + " shell_uid=" + Process.myUid()
                            + " blast_adapter=" + blastAdapter);
                    DiagnosticLogPolicy.flushOutput();
                    Looper.loop();
                } finally {
                    binder.closeAll("process_exit");
                }
            }
        } finally {
            DiagnosticLogPolicy.flushOutput();
            owner.close();
        }
    }

    static void startupStage(String stage) {
        System.err.println("camera_startup stage=" + stage + " elapsed_ms=" + SystemClock.elapsedRealtime()
                + " pid=" + Process.myPid() + " uid=" + Process.myUid() + " build=" + BuildConfig.VERSION_CODE);
        System.err.flush();
    }

    private static AvasShellSettings.ProviderHandle prepareSettings(Context context)
            throws Exception {
        Class<?> threadType = Class.forName("android.app.ActivityThread");
        Object thread = threadType.getMethod("currentActivityThread").invoke(null);
        Class<?> holderType = Class.forName("android.app.ContentProviderHolder");
        Method install = threadType.getDeclaredMethod("installProvider",
                Context.class, holderType, ProviderInfo.class,
                boolean.class, boolean.class, boolean.class);
        install.setAccessible(true);
        Object activityManager = Class.forName("android.app.ActivityManager")
                .getMethod("getService").invoke(null);
        Class<?> managerType = Class.forName("android.app.IActivityManager");
        Method remove = managerType.getMethod(
                "removeContentProviderExternal", String.class, IBinder.class);
        IBinder token = new Binder();
        Object holder = managerType.getMethod("getContentProviderExternal",
                String.class, int.class, IBinder.class, String.class)
                .invoke(activityManager, "settings", 0, token, "byd-extend-camera");
        if (holder == null) throw new IllegalStateException("SettingsProvider unavailable");
        AvasShellSettings.ProviderHandle handle =
                new AvasShellSettings.ProviderHandle(activityManager, remove, token);
        try {
            if (holderType.getField("provider").get(holder) == null) {
                throw new IllegalStateException("SettingsProvider unavailable");
            }
            // Framework reads, also in display contexts, reuse this external provider.
            // noReleaseNeeded=true: its lifetime belongs to our token, not an app connection.
            Object installed = install.invoke(thread, context, holder,
                    holderType.getField("info").get(holder), false, true, true);
            if (installed == null) throw new IllegalStateException("SettingsProvider not installed");
            return handle;
        } catch (Exception | Error failure) {
            try {
                handle.close();
            } catch (Exception cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    static final class ShellBinder extends Binder {
        private final Handler handler;
        private final int appUid;
        private final int versionCode;
        private final ShellCameraOverlay[] overlays;
        private final ShellReverseCameraOverlay[] reverseOverlays;
        private final int windowOwnerPid;
        private final LegacyBlindWindowPeer appWindows;
        private final ReverseVisibilityFence reverseVisibility = new ReverseVisibilityFence();
        private final Runnable processTerminator;
        private final DisplayManager displayManager;
        private final DisplayManager.DisplayListener displayListener =
                new DisplayManager.DisplayListener() {
                    @Override public void onDisplayAdded(int displayId) {
                        clusterDisplayChanged(displayId, false);
                    }
                    @Override public void onDisplayChanged(int displayId) {
                        clusterDisplayChanged(displayId, false);
                    }
                    @Override public void onDisplayRemoved(int displayId) {
                        clusterDisplayChanged(displayId, true);
                    }
                };
        private volatile IBinder callback;
        private boolean stdoutFlushScheduled;
        private boolean processTerminationRequested;
        private boolean reversePrepareInProgress;
        private int preparingReverseRequestId;
        private final LatestValueDispatcher<Runnable> steering;
        private boolean preparingReverseClusterExpected;
        private int deferredReverseSurfaceReadyRequestId;

        ShellBinder(Context context, Handler handler, int appUid, int versionCode) {
            this(context, handler, appUid, versionCode, CameraShellMain::terminateProcess);
        }

        ShellBinder(
                Context context, Handler handler, int appUid, int versionCode,
                Runnable processTerminator) {
            this(context, handler, appUid, versionCode, processTerminator, 0);
        }

        static ShellBinder appWindows(Context context, int cameraShellPid, IBinder events)
                throws RemoteException {
            ShellBinder windows = new ShellBinder(context, new Handler(Looper.getMainLooper()),
                    Process.myUid(), BuildConfig.VERSION_CODE, null, cameraShellPid);
            windows.registerCallback(events);
            return windows;
        }

        private ShellBinder(Context context, Handler handler, int appUid, int versionCode,
                Runnable processTerminator, int windowOwnerPid) {
            if (windowOwnerPid == 0 && processTerminator == null) {
                throw new IllegalArgumentException("process terminator is null");
            }
            this.handler = handler;
            this.appUid = appUid;
            this.versionCode = versionCode;
            this.processTerminator = processTerminator;
            this.windowOwnerPid = windowOwnerPid;
            overlays = new ShellCameraOverlay[windowOwnerPid == 0
                    ? CameraOverlayProfile.COUNT : CameraOverlayProfile.BLIND_COUNT];
            for (int id = 0; id < overlays.length; id++)
                overlays[id] = new ShellCameraOverlay(context, id, this::emit);
            appWindows = windowOwnerPid == 0 && android.os.Build.VERSION.SDK_INT == 29
                    && CameraOverlayHost.legacyPlatform()
                    ? new LegacyBlindWindowPeer(context, appUid, handler, this::forwardEvent, this::emit)
                    : null;
            reverseOverlays = new ShellReverseCameraOverlay[windowOwnerPid == 0 ? 2 : 0];
            steering = new LatestValueDispatcher<>(action -> {
                if (!handler.post(action)) throw new IllegalStateException("camera main looper stopped");
            }, (action, ticket) -> { action.run(); });
            if (windowOwnerPid != 0) {
                displayManager = null;
                return;
            }
            reverseOverlays[CameraDisplayTarget.TABLET] = new ShellReverseCameraOverlay(
                    context, CameraDisplayTarget.TABLET, reverseVisibility, this::emit);
            reverseOverlays[CameraDisplayTarget.CLUSTER] = new ShellReverseCameraOverlay(
                    context, CameraDisplayTarget.CLUSTER, reverseVisibility, this::emit);
            for (ShellReverseCameraOverlay output : reverseOverlays) output.setModeRequest(this::setReverseSideMode);
            displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            if (displayManager != null) displayManager.registerDisplayListener(displayListener, handler);
        }

        private void clusterDisplayChanged(int displayId, boolean removed) {
            for (ShellCameraOverlay overlay : overlays) {
                overlay.onClusterDisplayChanged(displayId, removed);
            }
            reverseOverlays[CameraDisplayTarget.CLUSTER]
                    .onClusterDisplayChanged(displayId, removed);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (windowOwnerPid != 0 && (Binder.getCallingUid() != 2000
                    || Binder.getCallingPid() != windowOwnerPid
                    || !isAppWindowCommand(code))) {
                if (reply != null) reply.writeException(new SecurityException("blind-window caller or operation denied"));
                return true;
            }
            if (!CameraShellProtocol.isCallerAllowed(Binder.getCallingUid(), appUid)) {
                if (reply != null) reply.writeException(new SecurityException("caller uid denied"));
                return true;
            }
            // Framework diagnostics, like descriptor queries, carry no application token.
            if (code == IBinder.INTERFACE_TRANSACTION || code == IBinder.DUMP_TRANSACTION)
                return super.onTransact(code, data, reply, flags);
            try {
                data.enforceInterface(CameraShellProtocol.DESCRIPTOR);
                if (code == CameraShellProtocol.TX_PANORAMA_GEOMETRY) {
                    long[] sizes = new long[5];
                    for (int i = 0; i < sizes.length; i++) sizes[i] = data.readLong();
                    PanoramaViewSizes.replace(sizes);
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_CONFIGURE_LOGGING) {
                    int enabled = data.readInt();
                    if (enabled != 0 && enabled != 1) throw new IllegalArgumentException("invalid logging flag");
                    DiagnosticLogPolicy.configure(enabled == 1);
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_PING) {
                    reply.writeNoException();
                    reply.writeInt(CameraShellProtocol.VERSION);
                    reply.writeInt(versionCode);
                    reply.writeInt(Process.myPid());
                    reply.writeInt(CameraShellProtocol.CAP_REVERSE_TOGGLE_MODE);
                    return true;
                }
                if (code == CameraShellProtocol.TX_REGISTER_CALLBACK) {
                    registerCallback(data.readStrongBinder());
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_OPEN) {
                    throw new IllegalStateException("stock AVM is isolated in bydextend_avm");
                }
                if (code == CameraShellProtocol.TX_CLOSE) {
                    throw new IllegalStateException("stock AVM is isolated in bydextend_avm");
                }
                if (code == CameraShellProtocol.TX_SHUTDOWN) {
                    try {
                        if (appWindows != null) appWindows.cancelAll();
                        if (appWindows != null) appWindows.call(() -> {
                            appWindows.closeAll("controller_shutdown"); return null;
                        });
                        runOnMain(false, () -> {
                            closeAll("controller_shutdown");
                            emit("camera_shell_shutdown", "reason", "controller_request");
                            return null;
                        });
                        reply.writeNoException();
                    } finally {
                        queueProcessTermination();
                    }
                    return true;
                }
                if (code == CameraShellProtocol.TX_OVERLAY_PREPARE) {
                    CameraShellProtocol.OverlaySpec spec =
                            CameraShellProtocol.OverlaySpec.readFromParcel(data);
                    int prepareResult;
                    try {
                        boolean appOwned = appWindows != null
                                && LegacyBlindWindowPeer.tabletBlind(spec.cameraId, spec.target);
                        long windowRevision = appWindows == null ? 0 : appWindows.revision(spec.cameraId);
                        if (appWindows != null && !appOwned) appWindows.cancel(spec.cameraId);
                        if (appWindows != null && !appOwned) appWindows.call(() -> {
                            appWindows.close(spec.cameraId, "window_owner_changed"); return null;
                        });
                        prepareResult = runOnMain(() -> {
                            if (isReverseOverlayOpen()
                                    && !overlayAllowedWhileReverseActive(spec.cameraId)) {
                                return CameraShellProtocol.PREPARE_DEFERRED;
                            }
                            boolean tabletBlind = LegacyBlindWindowPeer.tabletBlind(spec.cameraId, spec.target);
                            if (windowOwnerPid != 0 && !tabletBlind)
                                throw new IllegalArgumentException("only tablet blind windows are supported");
                            if (appWindows != null && tabletBlind) {
                                overlay(spec.cameraId).close("window_owner_changed");
                                return CameraShellProtocol.PREPARE_OK;
                            }
                            overlay(spec.cameraId).prepare(spec);
                            return CameraShellProtocol.PREPARE_OK;
                        });
                        if (appOwned && prepareResult == CameraShellProtocol.PREPARE_OK) {
                            prepareResult = appWindows.call(() -> appWindows.prepare(spec, windowRevision));
                            boolean stillAllowed = runOnMain(() -> !isReverseOverlayOpen()
                                    || overlayAllowedWhileReverseActive(spec.cameraId));
                            if (!stillAllowed) {
                                appWindows.call(() -> { appWindows.closeRequest(spec.cameraId, spec.requestId,
                                        "reverse_priority"); return null; });
                                prepareResult = CameraShellProtocol.PREPARE_DEFERRED;
                            }
                        }
                        if (prepareResult == CameraShellProtocol.PREPARE_DEFERRED) {
                            emit("camera_shell_prepare_deferred",
                                    "camera_id", spec.cameraId,
                                    "request_id", spec.requestId,
                                    "reason", "reverse_priority");
                        }
                    } catch (CameraShellProtocol.PrepareRestartRequired restart) {
                        prepareResult = CameraShellProtocol.PREPARE_RESTART_REQUIRED;
                        emit("camera_shell_prepare_restart_required",
                                "camera_id", spec.cameraId,
                                "request_id", spec.requestId,
                                "reason", restart.reason);
                    }
                    reply.writeNoException();
                    reply.writeInt(prepareResult);
                    return true;
                }
                if (code == CameraShellProtocol.TX_OVERLAY_ACQUIRE_SURFACE) {
                    int cameraId = data.readInt();
                    int requestId = data.readInt();
                    long windowRevision = appWindows == null ? 0 : appWindows.revision(cameraId);
                    ShellCameraOverlay.SurfaceSnapshot snapshot = appWindows == null ? null
                            : appWindows.call(() -> appWindows.acquire(cameraId, requestId, appUid, windowRevision));
                    if (snapshot == null) snapshot = runOnMain(() -> overlay(cameraId).acquireSurface(requestId));
                    try {
                        reply.writeNoException();
                        reply.writeInt(cameraId);
                        reply.writeInt(snapshot.requestId);
                        reply.writeInt(snapshot.surfaceGeneration);
                        reply.writeInt(snapshot.ownerUid);
                        CameraGpuOutput.writeSurface(reply, snapshot.surface);
                    } finally {
                        if (snapshot.parceledCopy) snapshot.surface.release();
                    }
                    return true;
                }
                if (code == CameraShellProtocol.TX_OVERLAY_ARM_FRAME) {
                    OverlayFrameArm arm = OverlayFrameArm.fromWireFields(
                            data.readInt(), data.readInt(), data.readInt(), data.readInt());
                    if (!routeApp(arm.cameraId, peer -> TurnSignalController.transactOverlayFrame(peer, arm))) runOnMain(() -> {
                        overlay(arm.cameraId).armFirstFrame(arm);
                        return null;
                    });
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_OVERLAY_SET_VISIBLE) {
                    int cameraId = data.readInt();
                    int requestId = data.readInt();
                    int surfaceGeneration = data.readInt();
                    boolean visible = data.readInt() != 0;
                    if (!routeApp(cameraId, peer -> TurnSignalController.transactOverlayVisibility(
                            peer, cameraId, requestId, surfaceGeneration, visible))) runOnMain(visible, () -> {
                        overlay(cameraId).setVisible(requestId, surfaceGeneration, visible);
                        return null;
                    });
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_OVERLAY_CLOSE) {
                    int cameraId = data.readInt();
                    String reason = data.readString();
                    if (appWindows != null) appWindows.cancel(cameraId);
                    if (appWindows != null) appWindows.call(() -> { appWindows.close(cameraId, reason); return null; });
                    runOnMain(false, () -> {
                        overlay(cameraId).close(reason);
                        return null;
                    });
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_OVERLAY_SET_WARNING) {
                    int cameraId = data.readInt();
                    int requestId = data.readInt();
                    int surfaceGeneration = data.readInt();
                    int edge = data.readInt();
                    int mode = data.readInt();
                    CameraShellProtocol.validateWarning(
                            cameraId, requestId, surfaceGeneration, edge, mode);
                    if (!routeApp(cameraId, peer -> TurnSignalController.transactOverlayWarning(
                            peer, cameraId, requestId, surfaceGeneration, edge, mode))) runOnMain(() -> {
                        overlay(cameraId).setWarning(requestId, surfaceGeneration, edge, mode);
                        return null;
                    });
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_BLIND_CLOSE_BATCH) {
                    String reason = data.readString();
                    runOnMain("close_blind_batch", 0, -1, () -> {
                        closeOverlays(reason, CameraOverlayProfile.BLIND_COUNT);
                        return null;
                    });
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_REVERSE_PREPARE) {
                    CameraShellProtocol.ReverseOverlaySpec spec =
                            CameraShellProtocol.ReverseOverlaySpec.readFromParcel(data);
                    reverseVisibility.prepare(spec.requestId);
                    long submitted = DiagnosticLogPolicy.extended() ? SystemClock.elapsedRealtimeNanos() : 0;
                    int prepareResult;
                    try {
                        runOnMain("prepare", spec.requestId, -1, () -> {
                            deferredReverseSurfaceReadyRequestId = 0;
                            reversePrepareInProgress = true;
                            preparingReverseRequestId = spec.requestId;
                            preparingReverseClusterExpected =
                                    spec.layout.containsTarget(CameraDisplayTarget.CLUSTER);
                            try {
                                closeOverlays("reverse_priority", CameraOverlayProfile.BLIND_COUNT);
                                reverseOverlay(CameraDisplayTarget.TABLET).prepare(spec, submitted);
                                ShellReverseCameraOverlay cluster =
                                        reverseOverlay(CameraDisplayTarget.CLUSTER);
                                if (spec.layout.containsTarget(CameraDisplayTarget.CLUSTER)) {
                                    try {
                                        cluster.prepare(spec, submitted);
                                    } catch (Throwable clusterError) {
                                        cluster.close("cluster_prepare_unavailable");
                                        if (clusterError instanceof CameraShellProtocol.PrepareRestartRequired) {
                                            throw (CameraShellProtocol.PrepareRestartRequired) clusterError;
                                        }
                                        emit("reverse_overlay_display_unavailable",
                                                "request_id", spec.requestId,
                                                "display_target", CameraDisplayTarget.CLUSTER,
                                                "error", summary(clusterError));
                                    }
                                } else {
                                    cluster.close("composition_empty");
                                }
                                return null;
                            } finally {
                                reversePrepareInProgress = false;
                                preparingReverseRequestId = 0;
                                preparingReverseClusterExpected = false;
                            }
                        });
                        prepareResult = CameraShellProtocol.PREPARE_OK;
                        releaseDeferredReverseTabletReady(spec.requestId);
                    } catch (CameraShellProtocol.PrepareRestartRequired restart) {
                        prepareResult = CameraShellProtocol.PREPARE_RESTART_REQUIRED;
                        Object[] fields = new Object[4 + restart.diagnosticFields.length];
                        fields[0] = "request_id";
                        fields[1] = spec.requestId;
                        fields[2] = "reason";
                        fields[3] = restart.reason;
                        System.arraycopy(
                                restart.diagnosticFields, 0, fields, 4,
                                restart.diagnosticFields.length);
                        emit("camera_shell_reverse_prepare_restart_required", fields);
                    }
                    reply.writeNoException();
                    reply.writeInt(prepareResult);
                    return true;
                }
                if (code == CameraShellProtocol.TX_REVERSE_ACQUIRE_SURFACES) {
                    int requestId = data.readInt();
                    boolean forceTabletFallback = data.readInt() != 0;
                    ReverseSurfaceBundle snapshot = runOnMain(
                            "acquire", requestId, -1,
                            () -> acquireReverseSurfaceBundle(requestId, forceTabletFallback));
                    reply.writeNoException();
                    reply.writeInt(snapshot.requestId);
                    reply.writeInt(snapshot.preparedDisplayTargets.length);
                    int offset = 0;
                    for (int displayTarget : snapshot.preparedDisplayTargets) {
                        int count = 0;
                        while (offset + count < snapshot.displayTargets.length
                                && snapshot.displayTargets[offset + count] == displayTarget) {
                            count++;
                        }
                        reply.writeInt(displayTarget);
                        reply.writeInt(count);
                        for (int index = offset; index < offset + count; index++) {
                            reply.writeInt(snapshot.sourceIndexes[index]);
                            reply.writeInt(snapshot.generations[index]);
                        }
                        for (int index = offset; index < offset + count; index++) {
                            CameraGpuOutput.writeSurface(reply, snapshot.surfaces[index]);
                        }
                        offset += count;
                    }
                    return true;
                }
                if (code == CameraShellProtocol.TX_REVERSE_ARM_FRAMES) {
                    int requestId = data.readInt();
                    int displayTarget = readReverseDisplayTarget(data);
                    int[] generations = readReverseGenerations(data);
                    runOnMain("arm", requestId, displayTarget, () -> {
                        reverseOverlay(displayTarget).armFrames(requestId, generations);
                        return null;
                    });
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_REVERSE_HIDE_BATCH) {
                    int requestId = data.readInt();
                    long epoch = data.readLong();
                    int count = data.readInt();
                    if (requestId <= 0 || epoch <= 0 || count < 0 || count > 2)
                        throw new IllegalArgumentException("invalid reverse batch identity");
                    int[] targets = new int[count]; int[][] generations = new int[count][];
                    for (int i = 0; i < count; i++) {
                        targets[i] = readReverseDisplayTarget(data); generations[i] = readReverseGenerations(data);
                        if (i > 0 && targets[0] == targets[i]) throw new IllegalArgumentException("duplicate reverse target");
                    }
                    reverseVisibility.cancel(requestId);
                    runOnMain("hide_batch", requestId, -1, () -> {
                        Throwable primary = null;
                        for (int i = 0; i < count; i++) {
                            long start = SystemClock.elapsedRealtime();
                            try { reverseOverlay(targets[i]).hideRequest(requestId, generations[i]); }
                            catch (Throwable failure) {
                                if (primary == null) primary = failure; else primary.addSuppressed(failure);
                            } finally {
                                if (DiagnosticLogPolicy.extended()) emit("reverse_phase_detail", "stage", "hide_display",
                                        "request_id", requestId, "camera_shell_epoch", epoch,
                                        "display_target", targets[i], "run_ms", SystemClock.elapsedRealtime()-start);
                            }
                        }
                        if (primary != null) throw new IllegalStateException("reverse batch hide failed", primary);
                        return null;
                    });
                    reply.writeNoException(); return true;
                }
                if (code == CameraShellProtocol.TX_REVERSE_SET_VISIBLE) {
                    int requestId = data.readInt();
                    int displayTarget = readReverseDisplayTarget(data);
                    int[] generations = readReverseGenerations(data);
                    boolean visible = data.readInt() != 0;
                    runOnMain(visible ? "show" : "hide", requestId, displayTarget, () -> {
                        reverseOverlay(displayTarget).setVisible(
                                requestId, generations, visible);
                        return null;
                    });
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_REVERSE_UPDATE_VISIBILITY) {
                    int requestId = data.readInt();
                    int displayTarget = readReverseDisplayTarget(data);
                    int[] generations = readReverseGenerations(data);
                    int visibilityMask = data.readInt();
                    boolean widgetVisible = data.readInt() != 0;
                    runOnMain(() -> {
                        reverseOverlay(displayTarget).updateVisibility(
                                requestId, generations, visibilityMask, widgetVisible);
                        return null;
                    });
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_REVERSE_TOGGLE_MODE) {
                    int requestId = data.readInt();
                    if (requestId <= 0) {
                        throw new IllegalArgumentException("invalid reverse request id");
                    }
                    runOnMain(() -> {
                        for (ShellReverseCameraOverlay output : reverseOverlays) {
                            if (output.isOpen() && output.toggleSideMode(requestId)) break;
                        }
                        return null;
                    });
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_REVERSE_SET_MODE) {
                    int requestId = data.readInt();
                    int mode = data.readInt();
                    if (requestId <= 0 || (mode != ReverseSideSelectorView.MODE_REAR
                            && mode != ReverseSideSelectorView.MODE_FRONT)) {
                        throw new IllegalArgumentException("invalid reverse direction request");
                    }
                    runOnMain(() -> {
                        for (ShellReverseCameraOverlay output : reverseOverlays) {
                            if (output.isOpen()) output.setSideMode(requestId, mode);
                        }
                        return null;
                    });
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_REVERSE_STEERING) {
                    int requestId = data.readInt();
                    if (requestId <= 0) throw new IllegalArgumentException("invalid reverse request id");
                    ReverseSteeringSample sample = new ReverseSteeringSample(
                            data.readFloat(), data.readFloat(), data.readFloat(), data.readLong());
                    IBinder owner = callback;
                    steering.offer(() -> {
                        if (owner == null || owner != callback) return;
                        try {
                            // The overlay rechecks its request fence and sample age on the UI thread.
                            for (ShellReverseCameraOverlay output : reverseOverlays)
                                output.updateSteering(requestId, sample);
                        } catch (RuntimeException error) {
                            emit("reverse_steering_unavailable", "stage", "apply", "request_id", requestId,
                                    "error", summary(error), "stack", Log.getStackTraceString(error));
                        }
                    });
                    if (reply != null) reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_REVERSE_CLOSE) {
                    String reason = data.readString();
                    runOnMain(false, () -> {
                        closeReverseOverlays(reason);
                        return null;
                    });
                    reply.writeNoException();
                    return true;
                }
                if (code == CameraShellProtocol.TX_UPDATE_VISUALS) {
                    int cornerRadiusDp = data.readInt();
                    int transparencyPercent = data.readInt();
                    CameraShellProtocol.validateVisualStyle(
                            cornerRadiusDp, transparencyPercent);
                    Throwable[] failure = new Throwable[1];
                        try {
                            if (appWindows != null) appWindows.call(() -> {
                                appWindows.visuals(cornerRadiusDp, transparencyPercent); return null;
                            });
                        } catch (Exception error) {
                            failure[0] = error;
                        }
                    runOnMain(() -> {
                        for (ShellCameraOverlay overlay : overlays) {
                            try {
                                overlay.updateVisuals(cornerRadiusDp, transparencyPercent);
                            } catch (Throwable error) {
                                if (failure[0] == null) failure[0] = error;
                            }
                        }
                        for (ShellReverseCameraOverlay output : reverseOverlays) {
                            try {
                                output.updateVisuals(cornerRadiusDp, transparencyPercent);
                            } catch (Throwable error) {
                                if (failure[0] == null) failure[0] = error;
                            }
                        }
                        if (failure[0] != null) throw new IllegalStateException(
                                summary(failure[0]), failure[0]);
                        return null;
                    });
                    reply.writeNoException();
                    return true;
                }
                return false;
            } catch (Throwable error) {
                if (reply != null) reply.writeException(new IllegalStateException(summary(error)));
                emit("camera_shell_transaction_error", "code", code, "error", summary(error),
                        "stack", Log.getStackTraceString(error));
                return true;
            }
        }

        private interface PeerCommand { void run(IBinder peer) throws Exception; }

        private boolean routeApp(int id, PeerCommand command) throws Exception {
            if (appWindows == null) return false;
            return appWindows.call(() -> {
                IBinder peer = appWindows.route(id);
                if (peer == null) return false;
                command.run(peer);
                return true;
            });
        }

        private static boolean isAppWindowCommand(int code) {
            return code >= CameraShellProtocol.TX_OVERLAY_PREPARE
                    && code <= CameraShellProtocol.TX_OVERLAY_SET_WARNING
                    || code == CameraShellProtocol.TX_BLIND_CLOSE_BATCH
                    || code == CameraShellProtocol.TX_UPDATE_VISUALS;
        }

        private void closeAll(String reason) {
            if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
            Throwable failure = null;
            try {
                closeOverlays(reason);
            } catch (Throwable error) {
                failure = error;
            }
            for (ShellReverseCameraOverlay output : reverseOverlays) {
                try {
                    output.close(reason);
                } catch (Throwable error) {
                    if (failure == null) failure = error;
                }
            }
            if (failure != null) throw new IllegalStateException(summary(failure), failure);
        }

        private static int[] readReverseGenerations(Parcel data) {
            int count = data.readInt();
            if (count < 0 || count > 4) {
                throw new IllegalArgumentException(
                        "zero to four reverse generations required");
            }
            int[] values = new int[count];
            for (int i = 0; i < count; i++) {
                values[i] = data.readInt();
                if (values[i] <= 0) {
                    throw new IllegalArgumentException("invalid reverse Surface generation");
                }
            }
            return values;
        }

        private static int readReverseDisplayTarget(Parcel data) {
            int target = data.readInt();
            if (!CameraDisplayTarget.isValid(target)) {
                throw new IllegalArgumentException("invalid Reverse display target");
            }
            return target;
        }

        private boolean isReverseOverlayOpen() {
            for (ShellReverseCameraOverlay output : reverseOverlays) {
                if (output.isOpen()) return true;
            }
            return false;
        }

        private ShellReverseCameraOverlay reverseOverlay(int displayTarget) {
            if (!CameraDisplayTarget.isValid(displayTarget)) {
                throw new IllegalArgumentException("invalid Reverse display target");
            }
            return reverseOverlays[displayTarget];
        }

        private void closeReverseOverlays(String reason) {
            Throwable failure = null;
            for (ShellReverseCameraOverlay output : reverseOverlays) {
                try {
                    output.close(reason);
                } catch (Throwable error) {
                    if (failure == null) failure = error;
                }
            }
            if (failure != null) throw new IllegalStateException(summary(failure), failure);
        }

        private ReverseSurfaceBundle acquireReverseSurfaceBundle(
                int requestId, boolean forceTabletFallback) {
            ShellReverseCameraOverlay.SurfaceSnapshot tablet =
                    reverseOverlay(CameraDisplayTarget.TABLET).acquireSurfaces(requestId);
            ShellReverseCameraOverlay.SurfaceSnapshot cluster = null;
            ShellReverseCameraOverlay clusterOutput = reverseOverlay(CameraDisplayTarget.CLUSTER);
            if (clusterOutput.isOpen()) {
                try {
                    if (clusterOutput.surfacesReady()) {
                        cluster = clusterOutput.acquireSurfaces(requestId);
                    } else if (forceTabletFallback) {
                        clusterOutput.close("cluster_surface_timeout");
                        emit("reverse_overlay_display_unavailable",
                                "request_id", requestId,
                                "display_target", CameraDisplayTarget.CLUSTER,
                                "reason", "surface_timeout");
                    } else {
                        emit("reverse_overlay_display_unavailable",
                                "request_id", requestId,
                                "display_target", CameraDisplayTarget.CLUSTER,
                                "reason", "surfaces_not_ready");
                    }
                } catch (Throwable clusterError) {
                    clusterOutput.close("cluster_surface_unavailable");
                    emit("reverse_overlay_display_unavailable",
                            "request_id", requestId,
                            "display_target", CameraDisplayTarget.CLUSTER,
                            "error", summary(clusterError));
                }
            }
            int clusterCount = cluster == null ? 0 : cluster.surfaces.length;
            int count = tablet.surfaces.length + clusterCount;
            int[] preparedDisplayTargets = cluster == null
                    ? new int[]{CameraDisplayTarget.TABLET}
                    : new int[]{CameraDisplayTarget.TABLET, CameraDisplayTarget.CLUSTER};
            int[] targets = new int[count];
            int[] sourceIndexes = new int[count];
            int[] generations = new int[count];
            Surface[] surfaces = new Surface[count];
            appendReverseSurfaces(tablet, targets, sourceIndexes, generations, surfaces, 0);
            if (cluster != null) {
                appendReverseSurfaces(
                        cluster, targets, sourceIndexes, generations, surfaces,
                        tablet.surfaces.length);
            }
            return new ReverseSurfaceBundle(requestId, preparedDisplayTargets, targets, sourceIndexes,
                    generations, surfaces);
        }

        private static void appendReverseSurfaces(
                ShellReverseCameraOverlay.SurfaceSnapshot snapshot,
                int[] targets, int[] sourceIndexes, int[] generations,
                Surface[] surfaces, int offset) {
            for (int index = 0; index < snapshot.surfaces.length; index++) {
                targets[offset + index] = snapshot.displayTarget;
                sourceIndexes[offset + index] = snapshot.sourceIndexes[index];
                generations[offset + index] = snapshot.generations[index];
                surfaces[offset + index] = snapshot.surfaces[index];
            }
        }

        private void setReverseSideMode(int requestId, int mode) {
            java.util.ArrayList<ReverseCameraCompositionView> roots = new java.util.ArrayList<>();
            for (ShellReverseCameraOverlay output : reverseOverlays) {
                ReverseCameraCompositionView root = output.rootForMode(requestId, mode);
                if (root != null) roots.add(root);
            }
            ReverseCameraCompositionView.setSideModes(mode, roots.toArray(new ReverseCameraCompositionView[0]));
        }

        private boolean deferReverseSurfaceReady(String kind, Object[] fields) {
            if (!"reverse_overlay_surface".equals(kind)) return false;
            // Acquire after both opened display roots have produced their Surface inputs.
            Map<String, Object> values = eventFieldMap(fields);
            if (!(values.get("request_id") instanceof Number)
                    || !(values.get("display_target") instanceof Number)
                    || !"ready".equals(values.get("state"))) return false;
            int requestId = ((Number) values.get("request_id")).intValue();
            int displayTarget = ((Number) values.get("display_target")).intValue();
            if (!CameraDisplayTarget.isValid(displayTarget)) return true;
            ShellReverseCameraOverlay cluster = reverseOverlay(CameraDisplayTarget.CLUSTER);
            if (displayTarget == CameraDisplayTarget.CLUSTER && !cluster.isOpenForRequest(requestId)) {
                return true;
            }
            ShellReverseCameraOverlay tablet = reverseOverlay(CameraDisplayTarget.TABLET);
            boolean preparing = reversePrepareInProgress
                    && preparingReverseRequestId == requestId;
            boolean clusterExpected = cluster.isOpenForRequest(requestId)
                    || preparing && preparingReverseClusterExpected;
            boolean tabletReady = tablet.isOpenForRequest(requestId) && tablet.surfacesReady();
            boolean clusterReady = !clusterExpected
                    || cluster.isOpenForRequest(requestId) && cluster.surfacesReady();
            if (shouldDeferReverseSurfaceReady(
                    preparing, clusterExpected, tabletReady, clusterReady)) {
                deferredReverseSurfaceReadyRequestId = requestId;
                return true;
            }
            if (deferredReverseSurfaceReadyRequestId == requestId) {
                deferredReverseSurfaceReadyRequestId = 0;
            }
            return false;
        }

        static boolean shouldDeferReverseSurfaceReady(
                boolean preparing, boolean clusterExpected,
                boolean tabletReady, boolean clusterReady) {
            return preparing || clusterExpected && (!tabletReady || !clusterReady);
        }

        private boolean isClusterUnavailableForDeferredReverse(String kind, Object[] fields) {
            if (!"reverse_overlay_display_unavailable".equals(kind)) return false;
            Map<String, Object> values = eventFieldMap(fields);
            return values.get("request_id") instanceof Number
                    && values.get("display_target") instanceof Number
                    && ((Number) values.get("request_id")).intValue()
                            == deferredReverseSurfaceReadyRequestId
                    && ((Number) values.get("display_target")).intValue()
                            == CameraDisplayTarget.CLUSTER;
        }

        private void releaseDeferredReverseTabletReady(int requestId) {
            handler.post(() -> {
                if (deferredReverseSurfaceReadyRequestId != requestId) return;
                ShellReverseCameraOverlay cluster = reverseOverlay(CameraDisplayTarget.CLUSTER);
                ShellReverseCameraOverlay tablet = reverseOverlay(CameraDisplayTarget.TABLET);
                boolean preparing = reversePrepareInProgress
                        && preparingReverseRequestId == requestId;
                boolean clusterExpected = cluster.isOpenForRequest(requestId);
                boolean tabletReady = tablet.isOpenForRequest(requestId) && tablet.surfacesReady();
                boolean clusterReady = !clusterExpected || cluster.surfacesReady();
                if (shouldDeferReverseSurfaceReady(
                        preparing, clusterExpected, tabletReady, clusterReady)) return;
                deferredReverseSurfaceReadyRequestId = 0;
                tablet.notifySurfacesReadyForAcquire(requestId);
            });
        }

        private ShellCameraOverlay overlay(int cameraId) {
            if (cameraId < 0 || cameraId >= overlays.length)
                throw new IllegalArgumentException("invalid overlay camera ID " + cameraId);
            return overlays[cameraId];
        }

        private void closeOverlays(String reason) {
            closeOverlays(reason, overlays.length);
        }

        private void closeOverlays(String reason, int count) {
            Throwable failure = null;
            try {
                if (appWindows != null) appWindows.closeAllAsync(reason);
            } catch (Exception error) {
                failure = error;
            }
            for (int i = 0; i < count; i++) {
                try {
                    overlays[i].close(reason);
                } catch (Throwable error) {
                    IllegalStateException detail = new IllegalStateException(
                            "close overlay " + i + ": " + reason, error);
                    if (failure == null) failure = detail;
                    else failure.addSuppressed(detail);
                }
            }
            if (failure != null) throw new IllegalStateException(summary(failure), failure);
        }

        static boolean overlayAllowedWhileReverseActive(int cameraId) {
            CameraOverlayProfile.of(cameraId);
            return CameraOverlayProfile.isParking(cameraId)
                    || CameraOverlayProfile.isMirror(cameraId);
        }

        private <T> T runOnMain(java.util.concurrent.Callable<T> callable) throws Exception {
            return runOnMain(true, callable);
        }

        private <T> T runOnMain(boolean cancellable, java.util.concurrent.Callable<T> callable) throws Exception {
            if (Looper.myLooper() == handler.getLooper()) {
                if (windowOwnerPid == 0) return callable.call();
                // A nested synchronous Binder call can arrive directly on the app UI thread.
                long identity = Binder.clearCallingIdentity();
                try { return callable.call(); }
                finally { Binder.restoreCallingIdentity(identity); }
            }
            CameraRuntimeTask<T> task = new CameraRuntimeTask<>(0, "window", cancellable ? TimeUnit.SECONDS.toNanos(5) : 0L, () -> {
                if (windowOwnerPid != 0) {
                    IBinder owner = callback;
                    if (owner == null || !owner.isBinderAlive())
                        throw new IllegalStateException("blind-window owner disconnected");
                }
                return callable.call();
            });
            if (!handler.post(task)) {
                throw new IllegalStateException("camera main handler rejected task");
            }
            try {
                return task.get(5, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException | InterruptedException error) {
                if (cancellable && task.cancelQueued()) handler.removeCallbacks(task);
                if (error instanceof InterruptedException) Thread.currentThread().interrupt();
                throw error;
            } catch (java.util.concurrent.ExecutionException error) {
                Throwable cause = error.getCause();
                if (cause instanceof Exception) throw (Exception) cause;
                if (cause instanceof Error) throw (Error) cause;
                throw error;
            }
        }

        private <T> T runOnMain(String stage, int requestId, int target,
                java.util.concurrent.Callable<T> callable) throws Exception {
            boolean cancellable = !stage.startsWith("hide") && !stage.startsWith("close");
            if (!DiagnosticLogPolicy.extended()) return runOnMain(cancellable, callable);
            long revision = DiagnosticLogPolicy.revision();
            long queued = SystemClock.elapsedRealtimeNanos();
            return runOnMain(cancellable, () -> {
                long started = SystemClock.elapsedRealtimeNanos();
                long cpu = android.os.Debug.threadCpuTimeNanos();
                try { return callable.call(); }
                finally {
                    if (DiagnosticLogPolicy.extended() && revision == DiagnosticLogPolicy.revision())
                        emit("reverse_phase_detail", "stage", stage, "request_id", requestId,
                                "display_target", target, "main_queue_us", (started - queued) / 1000,
                                "run_us", (SystemClock.elapsedRealtimeNanos() - started) / 1000,
                                "cpu_us", (android.os.Debug.threadCpuTimeNanos() - cpu) / 1000);
                }
            });
        }

        private synchronized void registerCallback(IBinder value) throws RemoteException {
            if (value == null) throw new IllegalArgumentException("callback is null");
            steering.clear();
            callback = value;
            value.linkToDeath(() -> handler.post(() -> callbackDied(value)), 0);
            if (windowOwnerPid == 0) emit("camera_shell_callback_registered", "shell_uid", Process.myUid());
        }

        private synchronized void callbackDied(IBinder value) {
            if (callback != value) return;
            steering.clear();
            callback = null;
            try {
                closeAll("controller_died");
            } catch (RuntimeException error) {
                if (windowOwnerPid == 0) throw error;
                Log.e("BlindWindow", "dispose windows after camera shell death", error);
            } finally {
                if (windowOwnerPid == 0) terminateProcessOnce();
                else diagnosticEvents.close();
            }
        }

        private void queueProcessTermination() {
            boolean posted = false;
            try {
                posted = handler.post(this::terminateProcessOnce);
            } finally {
                if (!posted) terminateProcessOnce();
            }
        }

        private void terminateProcessOnce() {
            synchronized (this) {
                if (processTerminationRequested) return;
                processTerminationRequested = true;
            }
            Runnable finish = () -> diagnosticEvents.flush(() -> DiagnosticLogPolicy.flushOutput(processTerminator));
            if (!handler.post(finish)) finish.run();
        }

        private void emit(String kind, Object... fields) {
            if (deferReverseSurfaceReady(kind, fields)) return;
            boolean releaseDeferredTablet = isClusterUnavailableForDeferredReverse(kind, fields);
            if (releaseDeferredTablet) {
                Object requestValue = eventFieldMap(fields).get("request_id");
                if (requestValue instanceof Number) {
                    releaseDeferredReverseTabletReady(((Number) requestValue).intValue());
                }
            }
            if (!DiagnosticLogPolicy.shouldProduce(kind)) return;
            DiagnosticEvent event = new DiagnosticEvent("camera_shell_helper", kind, fields);
            if (DiagnosticLogPolicy.diagnosticOnly(kind)) diagnosticEvents.appendEvent(event);
            else handler.post(() -> forwardEvent(event.line()));
        }

        private final AsyncServiceLog diagnosticEvents = new AsyncServiceLog(this::forwardEvent, null);
        private void forwardEvent(String line) {
            String kind = DiagnosticLogPolicy.kind(line);
            if (windowOwnerPid == 0 && DiagnosticLogPolicy.shouldPersist(kind)) {
                DiagnosticLogPolicy.print(line);
                scheduleStdoutFlush();
            }
            IBinder target;
            synchronized (this) {
                target = callback;
            }
            if (target == null) return;
            Parcel parcel = Parcel.obtain();
            try {
                parcel.writeInterfaceToken(CameraShellProtocol.CALLBACK_DESCRIPTOR);
                parcel.writeString(line);
                target.transact(CameraShellProtocol.CB_EVENT,
                        parcel, null, IBinder.FLAG_ONEWAY);
            } catch (Throwable error) {
                handler.post(() -> callbackDied(target));
            } finally {
                parcel.recycle();
            }
        }

        private static final class ReverseSurfaceBundle {
            final int requestId;
            final int[] preparedDisplayTargets;
            final int[] displayTargets;
            final int[] sourceIndexes;
            final int[] generations;
            final Surface[] surfaces;

            ReverseSurfaceBundle(
                    int requestId, int[] preparedDisplayTargets,
                    int[] displayTargets, int[] sourceIndexes,
                    int[] generations, Surface[] surfaces) {
                this.requestId = requestId;
                this.preparedDisplayTargets = preparedDisplayTargets;
                this.displayTargets = displayTargets;
                this.sourceIndexes = sourceIndexes;
                this.generations = generations;
                this.surfaces = surfaces;
            }
        }

        private void scheduleStdoutFlush() {
            synchronized (this) {
                if (stdoutFlushScheduled) return;
                stdoutFlushScheduled = true;
            }
            if (!handler.postDelayed(() -> {
                synchronized (ShellBinder.this) {
                    stdoutFlushScheduled = false;
                }
                DiagnosticLogPolicy.flushOutput();
            }, LOG_FLUSH_DELAY_MS)) {
                synchronized (this) {
                    stdoutFlushScheduled = false;
                }
                DiagnosticLogPolicy.flushOutput();
            }
        }
    }

    private static Context systemContext() throws Exception {
        Class<?> type = Class.forName("android.app.ActivityThread");
        Object thread = type.getMethod("currentActivityThread").invoke(null);
        if (thread == null) thread = type.getMethod("systemMain").invoke(null);
        Context context = (Context) type.getMethod("getSystemContext").invoke(thread);
        if (context == null) throw new IllegalStateException("system context unavailable");
        return context;
    }

    static Looper prepareMainLooperForShell() {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        return Looper.getMainLooper();
    }

    static void initializeSystemFontsForShell() throws Exception {
        String operation = "Class.forName(android.graphics.Typeface)";
        try {
            Class<?> typeface = Class.forName("android.graphics.Typeface");
            Method getSystemFontMap;
            try {
                operation = "Typeface.getSystemFontMap";
                getSystemFontMap = typeface.getMethod("getSystemFontMap");
            } catch (NoSuchMethodException missingGetter) {
                logShellEvent("camera_shell_font_path_selected",
                        "Typeface.getSystemFontMap", "legacy_static/method_absent", null);
                operation = "Typeface.DEFAULT";
                if (typeface.getField("DEFAULT").get(null) == null)
                    throw new IllegalStateException("Typeface.DEFAULT is null");
                operation = "Typeface.NORMAL";
                int normal = typeface.getField("NORMAL").getInt(null);
                operation = "Typeface.create(sans-serif, NORMAL)";
                Object sansSerif = typeface.getMethod("create", String.class, int.class)
                        .invoke(null, "sans-serif", normal);
                if (sansSerif == null)
                    throw new IllegalStateException(
                            "Typeface.create(sans-serif, NORMAL) returned null");
                return;
            }
            logShellEvent("camera_shell_font_path_selected",
                    "Typeface.getSystemFontMap", "modern_system_font_map", null);
            operation = "Typeface.getSystemFontMap";
            Object current = getSystemFontMap.invoke(null);
            if (current instanceof Map && !((Map<?, ?>) current).isEmpty()) return;
            operation = "Typeface.loadPreinstalledSystemFontMap";
            typeface.getMethod("loadPreinstalledSystemFontMap").invoke(null);
        } catch (Exception | Error failure) {
            logShellEvent("camera_shell_font_init_failed", operation, null, failure);
            throw failure;
        }
    }

    private static void logShellEvent(
            String kind, String operation, String reason, Throwable error) {
        try {
            Map<String, Object> fields = eventFieldMap(
                    "kind", kind, "source", "camera_shell", "operation", operation);
            if (reason != null) fields.put("reason", reason);
            if (error != null) {
                fields.put("error_type", error.getClass().getName());
                fields.put("error_message", error.getMessage());
                StringWriter stackTrace = new StringWriter();
                PrintWriter writer = new PrintWriter(stackTrace);
                error.printStackTrace(writer);
                writer.flush();
                fields.put("error", stackTrace.toString());
            }
            DiagnosticLogPolicy.print(new JSONObject(fields).toString());
            DiagnosticLogPolicy.flushOutput();
        } catch (Throwable loggingFailure) {
            if (error != null && loggingFailure != error) error.addSuppressed(loggingFailure);
        }
    }

    private static void terminateProcess() {
        DiagnosticLogPolicy.flushOutput(() -> Process.killProcess(Process.myPid()));
    }

    private static String summary(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null
                && current instanceof java.lang.reflect.InvocationTargetException) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return current.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    private static final class OwnerLock {
        private final RandomAccessFile file;
        private final FileChannel channel;
        private final FileLock lock;

        private OwnerLock(RandomAccessFile file, FileChannel channel, FileLock lock) {
            this.file = file;
            this.channel = channel;
            this.lock = lock;
        }

        static OwnerLock acquire() throws Exception {
            RandomAccessFile file = new RandomAccessFile(CameraShellProtocol.LOCK_PATH, "rw");
            FileChannel channel = file.getChannel();
            FileLock lock = channel.tryLock();
            if (lock == null) {
                channel.close();
                file.close();
                return null;
            }
            return new OwnerLock(file, channel, lock);
        }

        void close() {
            try { lock.release(); } catch (Throwable ignored) {}
            try { channel.close(); } catch (Throwable ignored) {}
            try { file.close(); } catch (Throwable ignored) {}
        }
    }
}
