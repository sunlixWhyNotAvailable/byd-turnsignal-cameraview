package com.byd.extend;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.provider.Settings;
import android.view.Display;
import android.view.Surface;
import android.widget.Toast;
import org.json.JSONObject;
import java.util.Arrays;
import java.util.function.BiConsumer;

/** Desired-state owner for one mirror-camera consumer; it never owns the shared producer. */
final class RearviewMirrorController {
    static final long PREPARE_TIMEOUT_MS = 30_000;
    static final long SURFACE_TIMEOUT_MS = 8_000;
    static final long FIRST_FRAME_TIMEOUT_MS = 3_000;
    static final long DEFERRED_PREPARE_RETRY_MS = 1_000;

    static final class Readiness {
        static final int IDLE = 0;
        static final int PREPARING = 1;
        static final int SURFACE = 2;
        static final int FIRST_FRAME = 3;
        static final int VISIBLE = 4;

        private int requestId;
        private int phase = IDLE;
        private boolean retryUsed;
        private boolean cycleBlocked;

        void begin(int request) {
            requestId = request;
            phase = PREPARING;
        }

        boolean prepared(int request) {
            if (!current(request, PREPARING)) return false;
            phase = SURFACE;
            return true;
        }

        boolean surfaceAttached(int request) {
            if (request != requestId || phase != PREPARING && phase != SURFACE) return false;
            phase = FIRST_FRAME;
            return true;
        }

        boolean firstFrame(int request) {
            if (!current(request, FIRST_FRAME)) return false;
            phase = VISIBLE;
            return true;
        }

        boolean current(int request, int expectedPhase) {
            return request > 0 && request == requestId && phase == expectedPhase;
        }

        boolean claimRetry(boolean retryable) {
            if (!retryable) return false;
            if (retryUsed) {
                cycleBlocked = true;
                return false;
            }
            retryUsed = true;
            return true;
        }

        void failure(boolean reconcile) {
            if (retryUsed && !reconcile) cycleBlocked = true;
        }

        boolean blocked() {
            return cycleBlocked;
        }

        void freshCycle() {
            retryUsed = false;
            cycleBlocked = false;
        }

        void clear() {
            requestId = 0;
            phase = IDLE;
        }
    }

    private final Context context;
    private final SharedPreferences preferences;
    private final Handler handler;
    private final BiConsumer<String, Object[]> eventSink;
    private final CameraShellRecoveryGate recovery = new CameraShellRecoveryGate();
    private final Readiness readiness = new Readiness();
    private final Runnable deferredPrepareRetry = this::evaluate;
    private DisplayManager displays;
    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {
            displayEvent(ClusterDisplayLifecycle.EVENT_ADDED, id);
        }
        @Override public void onDisplayRemoved(int id) {
            displayEvent(ClusterDisplayLifecycle.EVENT_REMOVED, id);
        }
        @Override public void onDisplayChanged(int id) {
            displayEvent(ClusterDisplayLifecycle.EVENT_CHANGED, id);
        }
    };
    private CameraHelperMain.HelperBinder helper;
    private boolean appVisible = true;
    private boolean oemKnown;
    private boolean oemVisible;
    private boolean runtimeAllowed;
    private boolean shutdown;
    private boolean stopping;
    private boolean reconcileAfterStop;
    private int sequence;
    private int requestId;
    private int requestTarget;
    private int requestCameraIndex = RearviewMirrorSettings.REAR_CAMERA_INDEX;
    private int requestDisplayId = -1;
    private Object[] requestConfiguration;
    private int generation;
    private boolean clusterChangePending;
    private Surface target;
    private Runnable deadline;
    private long shellEpoch;

    RearviewMirrorController(Context context, Handler handler,
            BiConsumer<String, Object[]> eventSink) {
        this.context = context.getApplicationContext();
        this.handler = handler;
        this.eventSink = eventSink;
        preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    private boolean observingDisplay;

    private void observeDisplay() {
        boolean needed = !shutdown && (requestId != 0 || stopping
                || runtimeAllowed && RearviewMirrorSettings.enabled(preferences));
        if (observingDisplay == needed) return;
        if (needed) displays = ClusterDisplayLifecycle.listen(context, displayListener, handler, "mirror", eventSink);
        else {
            ClusterDisplayLifecycle.unlisten(displays, displayListener, "mirror", eventSink);
            displays = null;
        }
        observingDisplay = needed;
    }

    void attachHelper(CameraHelperMain.HelperBinder value) {
        if (helper == value) return;
        if (helper != null) {
            CameraHelperMain.HelperBinder previous = helper;
            stop("helper_changed", false);
            previous.setMirrorSourceDemand(false, false);
        }
        helper = value;
        freshCycle();
        evaluate();
    }

    void setRuntimeAllowed(boolean allowed) {
        if (runtimeAllowed != allowed) freshCycle();
        runtimeAllowed = allowed;
        evaluate();
    }

    void appVisibility(boolean visible) {
        if (appVisible != visible) freshCycle();
        appVisible = visible;
        if (visible && RearviewMirrorSettings.shouldRestoreOnAppOpen(
                RearviewMirrorSettings.hidden(preferences),
                RearviewMirrorSettings.hiddenByButton(preferences),
                RearviewMirrorSettings.returnOnAppOpen(preferences))) {
            RearviewMirrorSettings.setHidden(preferences, false);
        }
        evaluate();
    }

    void settingsChanged() {
        freshCycle();
        if (RearviewMirrorSettings.hidden(preferences)) hiddenByDriver();
        if (requestId != 0 && (!wanted()
                || !Arrays.equals(requestConfiguration, runtimeConfiguration()))) {
            stop("settings_changed", wanted());
        } else evaluate();
    }

    private void hiddenByDriver() {
        ClusterFullscreenController cluster = ClusterFullscreenController.of(context);
        if (cluster != null) cluster.revoke(ClusterFullscreenController.MIRROR);
    }

    void oemVisibility(boolean known, boolean visible) {
        if (oemKnown != known || oemVisible != (known && visible)) freshCycle();
        oemKnown = known;
        oemVisible = known && visible;
        evaluate();
    }

    static boolean shouldShow(boolean enabled, boolean manuallyHidden, boolean appVisible,
            boolean oemKnown, boolean oemVisible, boolean runtimeAllowed,
            boolean permission, boolean shutdown) {
        return shouldShow(enabled, manuallyHidden, appVisible, oemKnown, oemVisible,
                true, CameraDisplayTarget.TABLET, runtimeAllowed, permission, shutdown);
    }

    static boolean shouldShow(boolean enabled, boolean manuallyHidden, boolean appVisible,
            boolean oemKnown, boolean oemVisible, boolean suppressWhilePanorama,
            int target, boolean runtimeAllowed, boolean permission, boolean shutdown) {
        return enabled && !manuallyHidden && !appVisible
                && (target == CameraDisplayTarget.CLUSTER
                        || !suppressWhilePanorama || oemKnown && !oemVisible)
                && runtimeAllowed && permission && !shutdown;
    }

    private boolean wantedWithoutDisplay() {
        return shouldShow(RearviewMirrorSettings.enabled(preferences),
                RearviewMirrorSettings.hidden(preferences), appVisible, oemKnown, oemVisible,
                RearviewMirrorSettings.suppressWhilePanorama(preferences),
                RearviewMirrorSettings.target(preferences),
                runtimeAllowed, CameraRuntimeContext.overlayAllowed(context), shutdown)
                && !GuardRecovery.isUserShutdownActive(context)
                && !LegacySettingsImporter.blocksRuntime(context);
    }

    private boolean wanted() {
        return wantedWithoutDisplay()
                && CameraDisplayTarget.resolve(
                        context, RearviewMirrorSettings.target(preferences)) != null;
    }

    private void displayEvent(int event, int displayId) {
        CameraRuntimeContext.reportDisplayPower(context, displayId);
        int configuredTarget = RearviewMirrorSettings.target(preferences);
        Display selected = CameraDisplayTarget.resolve(context, configuredTarget);
        int action = ClusterDisplayLifecycle.action(configuredTarget,
                requestId > 0 ? requestDisplayId : -1,
                selected == null ? -1 : selected.getDisplayId(), displayId, event,
                helper != null && wantedWithoutDisplay());
        if (action == ClusterDisplayLifecycle.INVALIDATE) {
            freshCycle();
            String destination = CameraDisplayTarget.name(configuredTarget);
            String change = event == ClusterDisplayLifecycle.EVENT_CHANGED
                    ? "changed" : "removed";
            stop(destination + "_display_" + change, true);
        } else if (action == ClusterDisplayLifecycle.WAKE) {
            freshCycle();
            evaluate();
        } else if (action == ClusterDisplayLifecycle.NOTE_CHANGE) {
            freshCycle();
            clusterChangePending = true;
        }
    }

    private void evaluate() {
        observeDisplay();
        boolean visibleDemand = wanted() && helper != null;
        if (!visibleDemand) {
            if (helper != null) helper.setMirrorSourceDemand(false, false);
            readiness.freshCycle();
            stop("not_visible", false);
            return;
        }
        if (readiness.blocked()) {
            helper.setMirrorSourceDemand(false, false);
            return;
        }
        helper.setMirrorSourceDemand(true,
                RearviewMirrorSettings.frontIntegrated(preferences));
        if (stopping) {
            reconcileAfterStop = true;
            return;
        }
        if (requestId != 0 || recovery.pending()) return;
        requestId = ++sequence;
        readiness.begin(requestId);
        generation = 0;
        int expected = requestId;
        try {
            RearviewMirrorSettings.Settings settings =
                    new RearviewMirrorSettings(preferences).load();
            requestCameraIndex = settings.activeFront()
                    ? RearviewMirrorSettings.FRONT_CAMERA_INDEX
                    : RearviewMirrorSettings.REAR_CAMERA_INDEX;
            requestConfiguration = runtimeConfiguration(settings);
            CameraShellProtocol.OverlaySpec spec = buildSpec(expected, settings.activeFront());
            requestTarget = spec.target;
            ClusterFullscreenController cluster = ClusterFullscreenController.of(context);
            if (requestTarget == CameraDisplayTarget.CLUSTER && cluster != null)
                cluster.prepare(this, false, ClusterFullscreenController.MIRROR);
            Display display = CameraDisplayTarget.resolve(context, spec.target);
            requestDisplayId = display == null ? -1 : display.getDisplayId();
            clusterChangePending = false;
            scheduleDeadline(expected, Readiness.PREPARING,
                    PREPARE_TIMEOUT_MS, "prepare_timeout", false);
            helper.prepareOverlayWindow(spec,
                    surface -> handler.post(() -> acceptSurface(expected, surface)),
                    result -> {
                        if (requestId != expected) return;
                        if (result == CameraShellProtocol.PREPARE_DEFERRED) {
                            if (cluster != null) cluster.remove(this, null);
                            cancelDeadline();
                            requestId = 0;
                            generation = 0;
                            readiness.clear();
                            emit("mirror_prepare_deferred", "request_id", expected,
                                    "reason", "reverse_priority");
                            handler.removeCallbacks(deferredPrepareRetry);
                            handler.postDelayed(deferredPrepareRetry,
                                    DEFERRED_PREPARE_RETRY_MS);
                        } else if (result == CameraShellProtocol.PREPARE_OK) {
                            prepared(expected);
                        } else {
                            emit("mirror_error", "stage", "prepare_result",
                                    "request_id", expected, "result", result);
                            fail("prepare_result", false);
                        }
                    });
            emit("mirror_prepare", "request_id", expected, "target", spec.target);
        } catch (Throwable error) {
            emit("mirror_error", "stage", "prepare", "error", error.toString());
            fail("prepare", false);
        }
    }

    private void prepared(int expected) {
        if (!readiness.prepared(expected)) return;
        scheduleDeadline(expected, Readiness.SURFACE,
                SURFACE_TIMEOUT_MS, "surface_timeout", true);
        emit("mirror_stage", "stage", "surface_wait", "request_id", expected);
    }

    private CameraShellProtocol.OverlaySpec buildSpec(int id, boolean front) {
        int displayTarget = RearviewMirrorSettings.target(preferences);
        int[] size = CameraDisplayTarget.displaySize(context, displayTarget);
        return buildMeshPreparationSpec(
                preferences, id, front, displayTarget, size[0], size[1]);
    }

    static CameraShellProtocol.OverlaySpec buildMeshPreparationSpec(
            android.content.SharedPreferences preferences, int id, boolean front,
            int displayTarget, int displayWidth, int displayHeight) {
        int[] rect = RearviewMirrorSettings.placement(preferences, displayTarget)
                .toPixelRect(displayWidth, displayHeight);
        DirectCameraCrop raw = RearviewMirrorSettings.raw(preferences, front);
        CameraDewarpConfig dewarp = RearviewMirrorSettings.dewarp(preferences, front);
        DirectCameraCrop crop = dewarp.enabled
                ? RearviewMirrorSettings.corrected(preferences, front) : raw;
        CameraShellProtocol.OverlaySpec result = new CameraShellProtocol.OverlaySpec(
                CameraOverlayProfile.MIRROR_ID, id, displayTarget,
                rect[2], rect[3], rect[0], rect[1],
                crop.left, crop.top, crop.width, crop.height, crop.aspectMode,
                crop.rotationDegrees, crop.rotationMode,
                BlindSpotOverlayController.readCornerRadius(preferences), dewarp, raw,
                CameraBufferQuality.load(preferences), crop.mirrorHorizontally, 0);
        CameraBorderSettings.Border border = CameraBorderSettings.forMirror(preferences, front);
        result.borderDp = border.borderDp;
        result.borderArgb = border.borderArgb;
        return result;
    }

    private Object[] runtimeConfiguration() {
        return runtimeConfiguration(new RearviewMirrorSettings(preferences).load());
    }

    private Object[] runtimeConfiguration(RearviewMirrorSettings.Settings settings) {
        RearviewMirrorSettings.Calibration calibration =
                settings.calibration(settings.activeFront());
        CameraBorderSettings.Border border =
                CameraBorderSettings.forMirror(preferences, settings.activeFront());
        return new Object[]{settings.activeFront(), settings.target, settings.placement,
                calibration.raw, calibration.corrected, calibration.enabled,
                calibration.fovDegrees, calibration.projection, calibration.mirrored,
                calibration.strengthPercent, calibration.preciseFovDegrees,
                calibration.rotationDegrees, calibration.rotationMode,
                border.borderDp, border.borderArgb,
                BlindSpotOverlayController.readCornerRadius(preferences),
                CameraBufferQuality.load(preferences)};
    }

    private void acceptSurface(int expected, TurnSignalController.OverlaySurface surface) {
        if (expected != requestId || !wanted() || helper == null
                || surface.requestId != expected || surface.cameraId != CameraOverlayProfile.MIRROR_ID
                || !readiness.surfaceAttached(expected)) {
            surface.surface.release();
            if (expected == requestId && !wanted() && helper != null) {
                helper.setMirrorSourceDemand(false, false);
            }
            return;
        }
        generation = surface.surfaceGeneration;
        target = surface.surface;
        try {
            String result = helper.openMirrorCamera(
                    surface.surface, requestCameraIndex, expected);
            if (!"camera_opened".equals(new JSONObject(result).optString("kind"))) {
                target = null; // The rejected attach has already released its input handle.
                fail("consumer_open", false);
                return;
            }
            scheduleDeadline(expected, Readiness.FIRST_FRAME,
                    FIRST_FRAME_TIMEOUT_MS, "first_frame_timeout", true);
            helper.armOverlayFirstFrame(OverlayFrameArm.create(
                    CameraOverlayProfile.MIRROR_ID, expected, generation, 1));
            emit("mirror_stage", "stage", "first_frame_wait", "request_id", expected,
                    "surface_generation", generation);
        } catch (Throwable error) {
            emit("mirror_error", "stage", "consumer_open", "error", error.toString());
            fail("consumer_open", false);
        }
    }

    void acceptEvent(String line) {
        if (shutdown || line == null) return;
        try {
            acceptEvent(new JSONObject(line));
        } catch (Exception error) {
            emit("mirror_error", "stage", "event", "error", error.toString());
        }
    }

    void acceptEvent(JSONObject event) {
        if (shutdown || event == null) return;
        try {
            String kind = event.optString("kind");
            if ("camera_shell_died".equals(kind)) {
                long epoch = event.optLong("camera_shell_epoch", 0);
                if (!TurnSignalController.isCurrentCameraShellEpoch(shellEpoch, epoch)
                        || !recovery.isNewDeath(epoch)) return;
                recovery.onDeath(epoch, wanted());
                if (helper != null) helper.setMirrorSourceDemand(false, false);
                stop("camera_shell_died", false);
            } else if ("camera_shell_attached".equals(kind)) {
                shellEpoch = event.optLong("camera_shell_epoch", shellEpoch);
                if (recovery.claim(shellEpoch, wanted())) evaluate();
            } else if ("camera_shell_recovery_failed".equals(kind)) {
                recovery.clear();
                if (helper != null) helper.setMirrorSourceDemand(false, false);
                stop("camera_shell_recovery_failed", false);
            } else if (ClusterDisplayLifecycle.isUnavailableError(event)) {
                if (ClusterDisplayLifecycle.matchesUnavailableError(event,
                        CameraOverlayProfile.MIRROR_ID, requestId, generation)) {
                    boolean reconcile = clusterChangePending;
                    fail(ClusterDisplayLifecycle.UNAVAILABLE_STAGE, reconcile);
                }
            } else if (matchesPrepareError(event, requestId)) {
                fail("prepare", false);
            } else if (matchesManualHideEvent(event, requestId, generation)) {
                String language = AppLanguage.read(preferences);
                RearviewMirrorSettings.setHidden(preferences, true);
                hiddenByDriver();
                try {
                    stop("manual_hide", false);
                } finally {
                    Context localized = AppLanguage.localizedContext(context, language);
                    Toast.makeText(localized, localized.getString(R.string.mirror_hidden),
                            Toast.LENGTH_LONG).show();
                }
            } else if (matchesFrameEvent(event, requestId, generation)) {
                if ("camera_overlay_first_frame".equals(kind) && event.optInt("frame_arm_epoch") == 1) {
                    if (readiness.firstFrame(requestId) && wanted() && helper != null) {
                        cancelDeadline();
                        int showing = requestId;
                        helper.setOverlayWindowVisible(CameraOverlayProfile.MIRROR_ID,
                                requestId, generation, true, success -> {
                                    if (requestId != showing) return;
                                    if (!success) { fail("show_window", false); return; }
                                    ClusterFullscreenController cluster = ClusterFullscreenController.of(context);
                                    if (requestTarget == CameraDisplayTarget.CLUSTER && cluster != null)
                                        cluster.shown(this);
                                });
                    }
                } else if ("mirror_position_committed".equals(kind)) {
                    if (event.optInt("target", requestTarget) != requestTarget) return;
                    CameraPlacement placement = CameraPlacement.fromPixelRect(
                            event.getInt("x"), event.getInt("y"), event.getInt("width"),
                            event.getInt("height"), event.getInt("display_width"),
                            event.getInt("display_height")).roundedTenths();
                    RearviewMirrorSettings.writePlacement(preferences, requestTarget,
                            placement.x, placement.y, placement.width, placement.height);
                } else if ("camera_overlay_surface".equals(kind)
                        && "destroyed".equals(event.optString("state"))) {
                    fail("surface_destroyed", false);
                } else if ("camera_overlay_error".equals(kind)) fail("camera_error", false);
            } else if (("camera_overlay_error".equals(kind)
                    && event.optInt("camera_id", -1) == CameraOverlayProfile.MIRROR_ID
                    || "camera_error".equals(kind)
                    && CameraHelperMain.CAMERA_OWNER_MIRROR.equals(event.optString("camera_owner")))
                    && requestId > 0 && event.optInt("request_id", -1) == requestId) {
                String stage = event.optString("stage");
                boolean wake = CameraHelperMain.VEHICLE_WAKE_RECOVERY.equals(stage);
                boolean retry = wake || CameraHelperMain.NATIVE_SOURCE_RECOVERY.equals(stage)
                        && readiness.claimRetry(true);
                if (wake) freshCycle();
                fail(CameraHelperMain.isSourceRecovery(stage) ? stage : "camera_error", retry);
            }
        } catch (Exception error) {
            emit("mirror_error", "stage", "event", "error", error.toString());
        }
    }

    static boolean matchesFrameEvent(JSONObject event, int request, int generation) {
        return request > 0 && generation > 0
                && event.optInt("camera_id", -1) == CameraOverlayProfile.MIRROR_ID
                && event.optInt("request_id", -1) == request
                && event.optInt("surface_generation", -1) == generation;
    }

    static boolean matchesManualHideEvent(JSONObject event, int request, int generation) {
        return "mirror_hidden_by_gesture".equals(event.optString("kind"))
                && matchesFrameEvent(event, request, generation);
    }

    static boolean matchesPrepareError(JSONObject event, int request) {
        return request > 0 && "camera_overlay_error".equals(event.optString("kind"))
                && "prepare".equals(event.optString("stage"))
                && event.optInt("camera_id", -1) == CameraOverlayProfile.MIRROR_ID
                && event.optInt("request_id", -1) == request;
    }

    private void scheduleDeadline(int expected, int phase, long delay,
            String reason, boolean retryable) {
        cancelDeadline();
        deadline = () -> {
            if (!readiness.current(expected, phase)) return;
            boolean retry = readiness.claimRetry(retryable);
            if (retry) {
                emit("mirror_recovery", "stage", reason, "request_id", expected,
                        "attempt", 1);
            }
            fail(reason, retry);
        };
        handler.postDelayed(deadline, delay);
    }

    private void cancelDeadline() {
        if (deadline != null) handler.removeCallbacks(deadline);
        deadline = null;
    }

    private void freshCycle() {
        handler.removeCallbacks(deferredPrepareRetry);
        readiness.freshCycle();
    }

    private void fail(String reason, boolean reconcile) {
        if (requestId == 0) return;
        readiness.failure(reconcile);
        emit("mirror_error", "stage", reason, "request_id", requestId);
        if (helper != null) helper.setMirrorSourceDemand(false, false);
        stop(reason, reconcile);
    }

    private void stop(String reason, boolean reconcile) {
        cancelDeadline();
        if (!reconcile) reconcileAfterStop = false;
        if (requestId == 0 || stopping) return;
        int closing = requestId;
        int closingGeneration = generation;
        ClusterFullscreenController cluster = requestTarget == CameraDisplayTarget.CLUSTER
                ? ClusterFullscreenController.of(context) : null;
        requestId = 0;
        requestTarget = CameraDisplayTarget.TABLET;
        requestCameraIndex = RearviewMirrorSettings.REAR_CAMERA_INDEX;
        requestDisplayId = -1;
        requestConfiguration = null;
        generation = 0;
        readiness.clear();
        clusterChangePending = false;
        target = null;
        CameraHelperMain.HelperBinder closingHelper = helper;
        if (closingHelper == null) {
            if (cluster != null) cluster.remove(this, null);
            return;
        }
        if (!wanted() || shutdown) closingHelper.setMirrorSourceDemand(false, false);
        stopping = true;
        reconcileAfterStop = reconcile;
        Runnable finish = () -> {
            try {
                closingHelper.closeMirrorCamera(reason, closing);
            } catch (RuntimeException failure) {
                emit("mirror_error", "stage", "detach", "request_id", closing,
                        "error", failure.toString());
            } finally {
                try {
                    closingHelper.closeOverlayWindow(CameraOverlayProfile.MIRROR_ID, reason);
                } catch (RuntimeException failure) {
                    emit("mirror_error", "stage", "close_window", "request_id", closing,
                            "error", failure.toString());
                } finally {
                    stopping = false;
                    observeDisplay();
                }
            }
            boolean shouldReconcile = reconcileAfterStop;
            reconcileAfterStop = false;
            if (shouldReconcile && !shutdown) evaluate();
        };
        Runnable hide = () -> {
            if (closingGeneration > 0) {
                long started = ClusterFullscreenController.hideStart();
                closingHelper.setOverlayWindowVisible(CameraOverlayProfile.MIRROR_ID,
                        closing, closingGeneration, false, hidden -> {
                            if (cluster != null) cluster.hidden("mirror", started, hidden);
                            handler.post(finish);
                        });
            } else finish.run();
        };
        if (cluster != null && !shutdown && runtimeAllowed && closingGeneration > 0
                && ("manual_hide".equals(reason) || "not_visible".equals(reason)
                    || "settings_changed".equals(reason))) cluster.remove(this, hide);
        else {
            if (cluster != null) cluster.remove(this, null);
            hide.run();
        }
    }

    void shutdown() {
        shutdown = true;
        runtimeAllowed = false;
        recovery.clear();
        readiness.freshCycle();
        if (helper != null) helper.setMirrorSourceDemand(false, false);
        observeDisplay();
        stop("shutdown", false);
    }

    private void emit(String kind, Object... fields) { eventSink.accept(kind, fields); }
}
