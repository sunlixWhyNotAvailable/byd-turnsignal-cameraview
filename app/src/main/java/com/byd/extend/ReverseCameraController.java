package com.byd.extend;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.Surface;

import org.json.JSONObject;

import java.util.Arrays;
import java.util.ArrayDeque;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

final class ReverseCameraController {
    static final String PREF_ENABLED = "reverse_camera_enabled";
    static final String PREF_EDITOR_SELECTION = "reverse_camera_editor_selection";
    static final String PREF_BACKGROUND_VISIBLE = "reverse_camera_background_visible";
    static final String PREF_WIDGET_VISIBLE = "reverse_camera_widget_visible";
    static final String PREF_CENTRAL_FRONT_INTEGRATED =
            "reverse_camera_front_1_integrated";
    static final boolean DEFAULT_ENABLED = false;
    static final boolean DEFAULT_VISIBLE = true;
    static final boolean DEFAULT_WIDGET_VISIBLE = false;
    static final boolean DEFAULT_FRONT_INTEGRATED = false;
    private static final String PREF_PREFIX = "reverse_camera_";
    private static final String FRONT_PREFIX = "reverse_camera_front_";
    private static final long SURFACE_TIMEOUT_MS = 8_000;
    private static final long FIRST_FRAME_TIMEOUT_MS = 3_000;
    private static final long RETRY_MS = 3_000;

    private final Context context;
    private final Handler handler;
    private final boolean independentRuntime;
    private final SharedPreferences settings;
    private final BiConsumer<String, Object[]> eventSink;
    private final Consumer<Boolean> prioritySink;
    private final CameraShellRecoveryGate shellRecovery = new CameraShellRecoveryGate();
    private final Runnable surfaceTimeout = this::onSurfaceTimeout;
    private final Runnable firstFrameTimeout = () -> fail("first_frame_timeout");
    private final Runnable retry = () -> {
        retryScheduled = false;
        evaluate();
    };
    private CameraHelperMain.HelperBinder helper;
    private ReverseSteeringSample steeringSample = ReverseSteeringSample.UNKNOWN;
    private boolean steeringAttached;
    private long prepareStartedMs;
    private long attachedMs;
    private boolean gearValid;
    private boolean reverse;
    private boolean panoVisible;
    private int pendingAutomaticMode = -1;
    private final DirectionState direction = new DirectionState();
    private final ReverseGearSessionPolicy.State sessionPolicy =
            new ReverseGearSessionPolicy.State();
    private final ReverseGearSessionPolicy.NativeDirection nativeDirection =
            new ReverseGearSessionPolicy.NativeDirection();
    private final long nativeEpoch = SystemClock.elapsedRealtimeNanos();
    private boolean lastOwnSwitching;
    private boolean stopping;
    private boolean retryScheduled;
    private boolean cleanupRetryScheduled;
    private boolean visible;
    private boolean shutdown;
    private boolean runtimeAllowed = true;
    private int requestSequence;
    private int activeRequestId;
    private boolean expectedClusterTarget;
    private boolean clusterUnavailableForRequest;
    private boolean surfaceFallbackRequested;
    private int pendingShellRecoveryRequestId;
    private int[] generations = new int[0];
    private int[] clusterGenerations = new int[0];
    private int[] preparedDisplayTargets = new int[0];
    private int[] outputDisplayTargets = new int[0];
    private int[] outputSourceIndexes = new int[0];
    private int[] outputGenerations = new int[0];
    private Surface[] outputSurfaces = new Surface[0];
    private long outputHelperEpoch;
    private boolean clusterVisible;
    // Pending or acknowledged shows. Failed commands are removed so they can be retried.
    private final SparseArray<int[]> shownGenerations = new SparseArray<>();
    private long cameraShellEpoch;
    private CleanupCloseCoordinator activeCleanup;
    private Runnable cleanupRetryTask;
    private final Runnable cleanupRetry = () -> {
        cleanupRetryScheduled = false;
        Runnable task = cleanupRetryTask;
        cleanupRetryTask = null;
        if (task != null) task.run();
    };

    ReverseCameraController(
            Context context, Handler handler,
            BiConsumer<String, Object[]> eventSink,
            Consumer<Boolean> prioritySink) {
        this.context = context.getApplicationContext();
        this.handler = handler;
        independentRuntime = context instanceof CameraRuntimeContext;
        this.eventSink = eventSink;
        this.prioritySink = prioritySink;
        settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        lastOwnSwitching = switchByGear();
    }

    void attachHelper(CameraHelperMain.HelperBinder value) {
        CameraHelperMain.HelperBinder previous = helper;
        if (previous != null) {
            previous.invalidateReverseOverlayShows(0, "helper_replaced");
        }
        helper = value;
        resetRuntime("helper_attached");
        evaluate();
    }

    void settingsChanged() {
        lastOwnSwitching = switchByGear();
        updateNativeDirection(sessionPolicy.raw, sessionPolicy.gearValid, "settings_changed");
        if (!enabled()) {
            clearGearSample();
            pendingAutomaticMode = -1;
            direction.reset();
            CameraHelperMain.HelperBinder activeHelper = helper;
            if (activeHelper != null) activeHelper.clearReverseSourceDemand();
            stop("disabled", false);
            return;
        }
        updateSessionPolicy(sessionPolicy.raw, sessionPolicy.gearValid, "settings_changed");
        if (activeRequestId != 0 || stopping) {
            stop("settings_changed", false, sessionPolicy.eligible);
        }
        else evaluate();
    }

    void setRuntimeAllowed(boolean allowed) {
        if (runtimeAllowed == allowed) return;
        runtimeAllowed = allowed;
        updateNativeDirection(sessionPolicy.raw, sessionPolicy.gearValid, "vehicle_power");
        if (!allowed) {
            clearGearSample();
            if (helper != null) helper.clearReverseSourceDemand();
            stop("vehicle_power_off", false);
        } else {
            evaluate();
        }
    }

    void gearSwitchingChanged() {
        if (lastOwnSwitching != switchByGear()) {
            sessionPolicy.eligible = false;
            settingsChanged();
        } else {
            updateSessionPolicy(sessionPolicy.raw, sessionPolicy.gearValid, "gear_switch_setting");
            evaluate();
        }
    }

    private void updateNativeDirection(int raw, boolean valid, String source) {
        boolean automatic = ReverseGearSwitching.nativeView(ReverseGearSwitching.read(settings));
        if (nativeDirection.update(!shutdown && runtimeAllowed && enabled() && panoVisible
                && (automatic || nativeDirection.manual && manualNativeAllowed()), automatic, valid, raw))
            reportNativeDirection(source);
    }

    private boolean manualNativeAllowed() {
        return !shutdown && runtimeAllowed && enabled() && panoVisible && !stopping
                && activeRequestId > 0 && (visible || clusterVisible) && sessionPolicy.eligible
                && loadWidgetVisible(settings) && hasAnyFrontIntegration(settings);
    }

    void reportNativeDirection(String source) {
        emit("reverse_native_direction", "source_epoch", nativeEpoch,
                "revision", nativeDirection.revision, "session", nativeDirection.session,
                "active", nativeDirection.active, "target", nativeDirection.pendingTarget(),
                "manual", nativeDirection.manual,
                "gear_raw", sessionPolicy.raw, "gear_switch_mode", ReverseGearSwitching.read(settings),
                "source_event", source);
    }

    private void cancelManualNative(String source) {
        if (nativeDirection.manual && nativeDirection.update(false, false, false, -1))
            reportNativeDirection(source);
    }

    void acknowledgeNativeDirection(long epoch, long revision) {
        if (epoch == nativeEpoch) nativeDirection.acknowledge(revision);
    }

    /**
     * Handles one automatic toggle with the owner epoch captured by the accessibility callback.
     * The epoch is carried through the cached helper and checked again immediately before the
     * shell transaction so an Activity appearing while work is queued cannot be toggled by the
     * runtime fallback.
     */
    void requestSteeringToggle(long ownerEpoch) {
        CameraHelperMain.HelperBinder activeHelper = helper;
        if (shutdown || stopping || activeRequestId <= 0 || !(visible || clusterVisible)
                || activeHelper == null || !enabled() || !sessionPolicy.eligible
                || !loadWidgetVisible(settings) || !hasAnyFrontIntegration(settings)) return;
        if (ownerEpoch < 0) return;
        if (!independentRuntime && !CameraProbeActivity.reverseOwnerStillAbsent(ownerEpoch)) return;
        try {
            activeHelper.toggleReverseSideMode(activeRequestId, ownerEpoch);
            emit("reverse_steering_toggle", "request_id", activeRequestId);
        } catch (Throwable error) {
            // A stale/dead shell is handled by its existing death/recovery path; the key remains
            // consumed and is never retried from the Accessibility callback.
            emit("reverse_steering_toggle_failed", "request_id", activeRequestId,
                    "error", summary(error));
        }
    }

    static boolean hasAnyFrontIntegration(SharedPreferences settings) {
        return loadCentralFrontIntegrated(settings)
                || loadFrontIntegrated(settings, ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX)
                || loadFrontIntegrated(settings, ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX);
    }

    void acceptEvent(String line) {
        if (line == null) return;
        try {
            acceptEvent(new JSONObject(line));
        } catch (Throwable error) {
            emit("reverse_camera_error", "stage", "event_parse",
                    "error", summary(error));
        }
    }

    void acceptEvent(JSONObject event) {
        if (event == null) return;
        try {
            // Gear priority must be settled before the next BSD event on this looper.
            if (android.os.Looper.myLooper() == handler.getLooper()) acceptEventOnMain(event);
            else handler.post(() -> acceptEventOnMain(event));
        } catch (Throwable error) {
            emit("reverse_camera_error", "stage", "event_parse",
                    "error", summary(error));
        }
    }

    void oemVisibility(boolean known, boolean visible, String source) {
        if (shutdown) return;
        panoVisible = known && visible;
        applySourceState(sessionPolicy.raw, sessionPolicy.gearValid, source);
    }

    private void acceptEventOnMain(JSONObject event) {
        try {
            String kind = event.optString("kind");
            if ("reverse_steering_state".equals(kind)) {
                steeringSample = ReverseSteeringSample.fromEvent(event);
                if (!shutdown && !stopping && steeringAttached && activeRequestId > 0 && helper != null)
                    helper.updateReverseSteering(activeRequestId, steeringSample);
                return;
            } else if ("reverse_gear_state".equals(kind)) {
                gearValid = event.optBoolean("valid", false)
                        && event.optBoolean("listener_ok", false);
                reverse = gearValid && event.optBoolean("reverse", false);
                applySourceState(event.optInt("raw", -1), gearValid, "gear_state");
            } else if ("reverse_overlay_selector".equals(kind)) {
                int requestId = event.optInt("request_id", -1);
                if (activeRequestId > 0 && requestId == activeRequestId) {
                    String mode = event.optString("mode", "");
                    int selected = "front".equals(mode) ? ReverseGearSessionPolicy.MODE_FRONT
                            : "rear".equals(mode) ? ReverseGearSessionPolicy.MODE_REAR : -1;
                    if (selected >= 0) direction.accept(selected,
                            event.optBoolean("automatic", false),
                            "blocked".equals(event.optString("state", "")));
                    // Both the selector tap and bound-button toggle arrive here once.
                    if (selected >= 0 && !event.optBoolean("automatic", false)
                            && !"blocked".equals(event.optString("state", "")) && manualNativeAllowed()) {
                        nativeDirection.selectManual(selected, sessionPolicy.gearValid, sessionPolicy.raw);
                        reportNativeDirection("manual_selector");
                    }
                }
            } else if ("reverse_gear_listener".equals(kind)
                    && !event.optBoolean("listener_ok", false)) {
                gearValid = false;
                reverse = false;
                applySourceState(-1, false, "gear_listener_unavailable");
            } else if ("helper_death".equals(kind)
                    || "helper_ping_failed".equals(kind)) {
                steeringSample = ReverseSteeringSample.UNKNOWN;
                boolean preserveDirection = sessionPolicy.eligible
                        || direction.hasRetryMode();
                ReverseGearSessionPolicy.Gear previousGear = sessionPolicy.gear;
                gearValid = false;
                reverse = false;
                ReverseGearSessionPolicy.update(
                        sessionPolicy, followsPanorama(), false, -1, panoVisible);
                updateNativeDirection(-1, false, "gear_helper_unavailable");
                sessionPolicy.gear = previousGear;
                stop("gear_helper_unavailable", false, preserveDirection);
            } else if ("camera_opened".equals(kind)
                    && "reverse".equals(event.optString("camera_owner"))) {
                cameraOpened(event.optInt("request_id", -1));
            } else if ("camera_error".equals(kind)
                    && "reverse".equals(event.optString("camera_owner"))) {
                int requestId = event.optInt("request_id", -1);
                if (matchesCameraOpenEvent(activeRequestId, requestId)) {
                    fail("camera_open_error");
                }
            } else if ("reverse_overlay_first_frames".equals(kind)) {
                framesReady(event.optInt("request_id", -1),
                        event.optInt("display_target", CameraDisplayTarget.TABLET));
            } else if ("reverse_overlay_target".equals(kind)
                    && "active".equals(event.optString("state"))) {
                updateSurfaceTargetActivity(
                        event.optLong("camera_shell_epoch", 0),
                        event.optInt("request_id", -1),
                        event.optInt("display_target", CameraDisplayTarget.TABLET),
                        event.optInt("camera_index", -1),
                        event.optInt("surface_generation", -1),
                        event.optBoolean("active", false));
            } else if ("reverse_overlay_surface".equals(kind)
                    && "destroyed".equals(event.optString("state"))) {
                int requestId = event.optInt("request_id", -1);
                int displayTarget = event.optInt(
                        "display_target", CameraDisplayTarget.TABLET);
                if (displayTarget == CameraDisplayTarget.TABLET
                        && matchesCameraOpenEvent(activeRequestId, requestId)) {
                    fail("surface_destroyed");
                }
            } else if ("reverse_overlay_error".equals(kind)) {
                int requestId = event.optInt("request_id", -1);
                String stage = event.optString("stage");
                if ("selector_show".equals(stage) || "selector_hide".equals(stage)) {
                    if (activeRequestId > 0 && requestId == activeRequestId && !stopping && !shutdown
                            && loadWidgetVisible(settings) && direction.returnRearOnSelectorLoss(
                                    gearValid, reverse, event.optBoolean("lost_front_selector"))) {
                        requestAutomaticMode(ReverseGearSessionPolicy.MODE_REAR, "selector_lost");
                    }
                    return;
                }
                int displayTarget = event.optInt(
                        "display_target", CameraDisplayTarget.TABLET);
                if (displayTarget == CameraDisplayTarget.TABLET
                        && matchesCameraOpenEvent(activeRequestId, requestId)) {
                    fail("overlay_error");
                }
            } else if ("reverse_overlay_display_unavailable".equals(kind)) {
                if (event.optInt("request_id", -1) == activeRequestId
                        && event.optInt("display_target", -1)
                                == CameraDisplayTarget.CLUSTER) {
                    clusterUnavailableForRequest = true;
                    forgetCluster();
                }
            } else if ("camera_shell_attached".equals(kind)) {
                long epoch = event.optLong("camera_shell_epoch", 0);
                cameraShellAttached(epoch);
            } else if ("camera_shell_died".equals(kind)) {
                long epoch = event.optLong("camera_shell_epoch", 0);
                if (!TurnSignalController.isCurrentCameraShellEpoch(
                        cameraShellEpoch, epoch) || !shellRecovery.isNewDeath(epoch)) return;
                int invalidatedRequestId = activeRequestId;
                if (invalidatedRequestId == 0 && activeCleanup != null) {
                    invalidatedRequestId = activeCleanup.requestId;
                }
                if (invalidatedRequestId == 0) {
                    invalidatedRequestId = pendingShellRecoveryRequestId;
                }
                emit("reverse_camera_output_invalidated",
                        "request_id", invalidatedRequestId,
                        "generations", Arrays.toString(generations),
                        "reason", "camera_shell_died");
                boolean pending = shellRecovery.onDeath(epoch, recoveryWanted());
                resetAfterShellDeath(pending
                        || (enabled() && !gearValid && direction.hasRetryMode()));
                if (pending) pendingShellRecoveryRequestId = invalidatedRequestId;
                else finishShellRecovery(invalidatedRequestId,
                        "camera_shell_recovery_cancelled");
                emit("reverse_camera_epoch_recovery",
                        "camera_shell_epoch", epoch,
                        "state", pending ? "pending" : "cancelled");
            } else if ("camera_shell_recovery_failed".equals(kind)) {
                if (shellRecovery.pending()) {
                    shellRecovery.clear();
                    finishShellRecovery(pendingShellRecoveryRequestId,
                            "camera_shell_recovery_failed");
                    emit("reverse_camera_epoch_recovery", "state", "failed");
                }
            }
        } catch (Throwable error) {
            emit("reverse_camera_error", "stage", "event_parse",
                    "error", summary(error));
        }
    }

    private void clearGearSample() {
        gearValid = reverse = sessionPolicy.eligible = sessionPolicy.gearValid = false;
        sessionPolicy.raw = -1;
        sessionPolicy.gear = ReverseGearSessionPolicy.Gear.UNKNOWN;
        steeringSample = ReverseSteeringSample.UNKNOWN;
    }

    private void applySourceState(int raw, boolean valid, String source) {
        if (!enabled() && activeRequestId == 0 && !stopping) return;
        updateSessionPolicy(raw, valid, source);
        evaluate();
    }

    private void updateSessionPolicy(int raw, boolean valid, String source) {
        boolean switching = switchByGear();
        ReverseGearSessionPolicy.Gear previousGear = sessionPolicy.gear;
        direction.rememberForTelemetryLoss(sessionPolicy.eligible, valid);
        ReverseGearSessionPolicy.Decision decision = ReverseGearSessionPolicy.update(
                sessionPolicy, followsPanorama(), valid, raw, panoVisible);
        if (!valid && direction.hasRetryMode()) sessionPolicy.gear = previousGear;
        gearValid = sessionPolicy.gearValid;
        reverse = gearValid && sessionPolicy.gear == ReverseGearSessionPolicy.Gear.REVERSE;
        updateNativeDirection(raw, gearValid, source);
        emit("reverse_camera_decision", "gear_valid", gearValid,
                "reverse", reverse, "pano_visible", panoVisible,
                "switch_by_gear", switching, "eligible", decision.eligible,
                "started", decision.started, "stopped", decision.stopped,
                "gear_edge", decision.gearEdge, "gear", decision.gear.name(),
                "gear_raw", sessionPolicy.raw, "source_event", source);
        if (!enabled()) {
            sessionPolicy.eligible = false;
            pendingAutomaticMode = -1;
            direction.reset();
            return;
        }
        if (!switching) pendingAutomaticMode = -1;
        if (gearValid && previousGear != decision.gear) direction.clearManualOrigin();
        if (valid && !decision.eligible) {
            pendingAutomaticMode = -1;
            direction.reset();
        }
        if (switching && decision.hasTarget()) {
            if (direction.acceptGearTarget(decision.targetMode, decision.gearEdge)) {
                pendingAutomaticMode = decision.targetMode;
                if (switching) requestAutomaticMode(decision.targetMode, source);
            }
        }
    }

    void shutdown() {
        shutdown = true;
        updateNativeDirection(-1, false, "shutdown");
        CameraHelperMain.HelperBinder activeHelper = helper;
        if (activeHelper != null) {
            activeHelper.invalidateReverseOverlayShows(0, "controller_shutdown");
        }
        if (activeHelper != null) activeHelper.clearReverseSourceDemand();
        cancelTimers();
        clearCleanupRetry();
        shellRecovery.clear();
        pendingShellRecoveryRequestId = 0;
        gearValid = false;
        reverse = false;
        panoVisible = false;
        sessionPolicy.eligible = false;
        sessionPolicy.panoVisible = false;
        sessionPolicy.gearValid = false;
        sessionPolicy.raw = -1;
        sessionPolicy.gear = ReverseGearSessionPolicy.Gear.UNKNOWN;
        pendingAutomaticMode = -1;
        activeRequestId = 0;
        direction.reset();
        generations = new int[0];
        clearOutputState();
        visible = false;
        stopping = false;
        activeCleanup = null;
        prioritySink.accept(false);
        helper = null;
        emit("reverse_camera_runtime_reset", "reason", "service_shutdown");
    }

    private void evaluate() {
        if (shutdown) return;
        if (!enabled() || !sessionPolicy.eligible || helper == null) {
            String reason;
            if (!enabled()) reason = "disabled";
            else if (!followsPanorama() && !gearValid) reason = "invalid_gear";
            else if (!followsPanorama() && !reverse) reason = "not_reverse";
            else if (helper == null) reason = "helper_unavailable";
            else reason = "session_ineligible";
            boolean preserveDirection = enabled() && !gearValid
                    && direction.hasRetryMode();
            stop(reason, false, preserveDirection);
            return;
        }
        if (stopping || activeRequestId != 0 || retryScheduled) return;
        start();
    }

    private void start() {
        CameraHelperMain.HelperBinder activeHelper = helper;
        if (activeHelper == null) return;
        activeHelper.invalidateReverseOverlayShows(0, "request_replaced");
        int requestId = nextRequestId();
        pendingShellRecoveryRequestId = 0;
        activeRequestId = requestId;
        generations = new int[0];
        clearOutputState();
        visible = false;
        direction.resetRequest();
        emit("reverse_camera_start", "request_id", requestId);
        ClusterFullscreenController cluster = ClusterFullscreenController.of(context);
        if (cluster != null && hasVisibleTarget(settings, CameraDisplayTarget.CLUSTER))
            cluster.prepare(this, true);
        prioritySink.accept(true);
        CameraShellProtocol.ReverseOverlaySpec spec = buildOverlaySpec(context, settings, requestId);
        spec.initialMode = spec.initialModeFor(direction.modeAfterTargetsReady(pendingAutomaticMode));
        direction.acceptInitial(spec.initialMode, pendingAutomaticMode);
        prepareStartedMs = SystemClock.elapsedRealtime();
        expectedClusterTarget = spec.layout.containsTarget(CameraDisplayTarget.CLUSTER);
        clusterUnavailableForRequest = false;
        surfaceFallbackRequested = false;
        activeHelper.prepareReverseOverlayWindow(
                spec, this::surfacesAvailable, () -> overlayPrepared(requestId));
    }

    private void onSurfaceTimeout() {
        if (activeRequestId <= 0 || stopping) return;
        CameraHelperMain.HelperBinder activeHelper = helper;
        if (expectedClusterTarget && !clusterUnavailableForRequest
                && !surfaceFallbackRequested && activeHelper != null) {
            surfaceFallbackRequested = true;
            handler.postDelayed(surfaceTimeout, SURFACE_TIMEOUT_MS);
            emit("reverse_camera_surface_fallback", "request_id", activeRequestId,
                    "display_target", CameraDisplayTarget.CLUSTER,
                    "timeout_ms", SURFACE_TIMEOUT_MS);
            activeHelper.acquireReverseSurfacesForFallback(activeRequestId);
            return;
        }
        fail("surface_timeout");
    }

    private void requestAutomaticMode(int mode, String source) {
        if (mode < ReverseGearSessionPolicy.MODE_REAR
                || mode > ReverseGearSessionPolicy.MODE_FRONT) return;
        CameraHelperMain.HelperBinder activeHelper = helper;
        if (activeRequestId <= 0 || stopping || activeHelper == null
                || !isValidGenerationSet(generations)) return;
        if (!direction.shouldRequest(mode)) {
            emit("reverse_camera_direction", "state", "already_selected",
                    "request_id", activeRequestId, "mode", modeName(mode),
                    "source_event", source);
            pendingAutomaticMode = -1;
            direction.clearRetryMode();
            return;
        }
        try {
            if (!activeHelper.setReverseSideMode(activeRequestId, mode)) return;
            direction.requested(mode);
            emit("reverse_camera_direction", "state", "requested",
                    "request_id", activeRequestId, "mode", modeName(mode),
                    "source_event", source);
            pendingAutomaticMode = -1;
            direction.clearRetryMode();
        } catch (Throwable error) {
            emit("reverse_camera_direction", "state", "failed",
                    "request_id", activeRequestId, "mode", modeName(mode),
                    "source_event", source, "error", summary(error));
        }
    }

    private void applyPendingAutomaticMode(CameraHelperMain.HelperBinder activeHelper) {
        int mode = direction.modeAfterTargetsReady(pendingAutomaticMode);
        if (mode < 0) return;
        requestAutomaticMode(mode, pendingAutomaticMode >= 0
                ? "session_start" : "technical_restart");
    }

    private static String modeName(int mode) {
        return mode == ReverseGearSessionPolicy.MODE_FRONT ? "front" : "rear";
    }

    /** One-way selector callbacks acknowledge queued automatic commands in shell order. */
    static final class DirectionState {
        private int confirmedMode = ReverseGearSessionPolicy.MODE_REAR;
        private boolean manualFront;
        private int retryMode = -1;
        private boolean retryManualFront;
        private final ArrayDeque<Integer> outstanding = new ArrayDeque<>();

        int effectiveMode() {
            return outstanding.isEmpty() ? confirmedMode : outstanding.peekLast();
        }

        boolean shouldRequest(int mode) { return effectiveMode() != mode; }

        boolean returnRearOnSelectorLoss(boolean valid, boolean reverse, boolean lost) {
            return valid && reverse && lost && manualFront && effectiveMode() == ReverseGearSessionPolicy.MODE_FRONT;
        }

        boolean hasRetryMode() { return retryMode >= 0; }

        void requested(int mode) { outstanding.addLast(mode); }

        void rememberForRetry() {
            if (retryMode < 0) {
                retryMode = effectiveMode();
                retryManualFront = manualFront && retryMode == ReverseGearSessionPolicy.MODE_FRONT;
            }
            resetRequest();
        }

        void acceptInitial(int mode, int pendingMode) {
            accept(mode, true, false);
            manualFront = retryManualFront && mode == retryMode && !isMode(pendingMode);
            if (mode != retryMode || isMode(pendingMode)) clearRetryMode();
        }

        boolean rememberForTelemetryLoss(boolean sessionWasEligible, boolean valid) {
            if (valid || !sessionWasEligible) return false;
            rememberForRetry();
            return true;
        }

        int modeAfterTargetsReady(int pendingMode) {
            return isMode(pendingMode) ? pendingMode : retryMode;
        }

        boolean acceptGearTarget(int mode, boolean gearEdge) {
            if (!isMode(mode) || (retryMode >= 0 && !gearEdge)) return false;
            clearRetryMode();
            if (gearEdge) clearManualOrigin();
            return true;
        }

        void clearManualOrigin() { manualFront = retryManualFront = false; }

        void clearRetryMode() {
            retryMode = -1;
            retryManualFront = false;
        }

        private static boolean isMode(int mode) {
            return mode == ReverseGearSessionPolicy.MODE_REAR
                    || mode == ReverseGearSessionPolicy.MODE_FRONT;
        }

        void accept(int mode, boolean automatic, boolean blocked) {
            if (automatic && !outstanding.isEmpty() && outstanding.peekFirst() == mode) {
                outstanding.removeFirst();
            }
            if (!automatic) clearRetryMode();
            if (!blocked) {
                if (!automatic || mode != confirmedMode) manualFront = !automatic && mode == ReverseGearSessionPolicy.MODE_FRONT;
                confirmedMode = mode;
            }
        }

        void reset() {
            resetRequest();
            clearRetryMode();
        }

        void resetRequest() {
            manualFront = false;
            outstanding.clear();
            confirmedMode = ReverseGearSessionPolicy.MODE_REAR;
        }
    }

    private void cameraShellAttached(long epoch) {
        if (epoch <= cameraShellEpoch) return;
        cameraShellEpoch = epoch;
        boolean pending = shellRecovery.pending();
        boolean recover = shellRecovery.claim(epoch, recoveryWanted());
        if (!pending) return;
        emit("reverse_camera_epoch_recovery",
                "camera_shell_epoch", epoch,
                "state", recover ? "attempt" : "cancelled");
        if (recover) {
            pendingShellRecoveryRequestId = 0;
            evaluate();
        } else {
            finishShellRecovery(pendingShellRecoveryRequestId,
                    "camera_shell_recovery_cancelled");
        }
    }

    private boolean recoveryWanted() {
        return !shutdown && enabled() && sessionPolicy.eligible && helper != null;
    }

    private void resetAfterShellDeath(boolean preserveDirection) {
        cancelManualNative("shell_lost");
        CameraHelperMain.HelperBinder activeHelper = helper;
        if (activeHelper != null) {
            activeHelper.invalidateReverseOverlayShows(activeRequestId, "helper_lost");
        }
        cancelTimers();
        clearCleanupRetry();
        if (preserveDirection) direction.rememberForRetry();
        else direction.reset();
        activeRequestId = 0;
        generations = new int[0];
        clearOutputState();
        visible = false;
        stopping = false;
        activeCleanup = null;
        prioritySink.accept(false);
        emit("reverse_camera_runtime_reset", "reason", "camera_shell_died");
    }

    private void finishShellRecovery(int requestId, String reason) {
        pendingShellRecoveryRequestId = 0;
        if (requestId > 0) {
            emit("reverse_camera_stopped", "request_id", requestId, "reason", reason);
        }
    }

    static CameraShellProtocol.ReverseOverlaySpec buildOverlaySpec(
            Context context, SharedPreferences settings, int requestId) {
        ReverseCameraLayout frontLayout = loadFrontLayout(settings);
        ReverseCameraLayout frontRawLayout = loadFrontRawLayout(settings);
        CameraShellProtocol.ReverseOverlaySpec result =
                new CameraShellProtocol.ReverseOverlaySpec(
                requestId, loadLayout(settings), loadRawLayout(settings),
                BlindSpotOverlayController.readCornerRadius(settings),
                CameraDewarpConfig.loadForReverse(
                        settings, ReverseCameraLayout.REAR_CAMERA_INDEX),
                CameraDewarpConfig.loadForReverse(
                        settings, ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX),
                CameraDewarpConfig.loadForReverse(
                        settings, ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX),
                CameraBufferQuality.load(settings),
                loadVisibilityMask(settings),
                BlindSpotOverlayController.readTransparencyPercent(settings),
                frontLayout, frontRawLayout,
                CameraDewarpConfig.loadForReverseFront(
                        settings, ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX),
                CameraDewarpConfig.loadForReverseFront(
                        settings, ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX),
                loadFrontIntegrated(
                        settings, ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX),
                loadFrontIntegrated(
                        settings, ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX),
                CameraDewarpConfig.loadForReverseFront(
                        settings, ReverseCameraLayout.REAR_CAMERA_INDEX),
                loadCentralFrontIntegrated(settings),
                loadWidgetVisible(settings),
                switchByGear(settings),
                ReverseGuidanceSettings.isDirectionGuidelinesEnabled(settings, false),
                ReverseGuidanceSettings.isDirectionGuidelinesEnabled(settings, true),
                ReverseGuidanceSettings.isCameraShiftWithSteeringEnabled(settings, false),
                ReverseGuidanceSettings.isCameraShiftWithSteeringEnabled(settings, true));
        loadBorders(settings, result);
        Context localized = AppLanguage.localizedContext(context, AppLanguage.read(settings));
        result.setSelectorLabels(localized.getString(R.string.runtime_reverse_selector_front),
                localized.getString(R.string.runtime_reverse_selector_rear));
        return result;
    }

    static void applyBorders(
            SharedPreferences settings, ReverseCameraCompositionView view) {
        if (view == null) return;
        CameraShellProtocol.ReverseOverlaySpec spec = borderSpec(settings);
        view.setBorders(spec.borderDp, spec.borderArgb);
    }

    static void applyBorders(
            SharedPreferences settings, ReverseCameraEditorView view, boolean front) {
        if (view == null) return;
        CameraShellProtocol.ReverseOverlaySpec spec = borderSpec(settings);
        view.setBorders(spec.borderDp, spec.borderArgb, front);
    }

    private static CameraShellProtocol.ReverseOverlaySpec borderSpec(
            SharedPreferences settings) {
        CameraShellProtocol.ReverseOverlaySpec result =
                new CameraShellProtocol.ReverseOverlaySpec(1, ReverseCameraLayout.defaults());
        loadBorders(settings, result);
        return result;
    }

    private static void loadBorders(
            SharedPreferences settings, CameraShellProtocol.ReverseOverlaySpec spec) {
        setBorder(spec, CameraShellProtocol.ReverseOverlaySpec.BORDER_BACKGROUND,
                CameraBorderSettings.forReverseElement(
                        settings, ReverseCameraLayout.BACKGROUND_PANE_ID));
        setBorder(spec, CameraShellProtocol.ReverseOverlaySpec.BORDER_WIDGET,
                CameraBorderSettings.forReverseElement(
                        settings, ReverseCameraLayout.WIDGET_PANE_ID));
        for (int cameraIndex = ReverseCameraLayout.REAR_CAMERA_INDEX;
                cameraIndex <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX; cameraIndex++) {
            setBorder(spec, CameraShellProtocol.ReverseOverlaySpec.borderIndex(cameraIndex, false),
                    CameraBorderSettings.forReverse(settings, cameraIndex, false));
            setBorder(spec, CameraShellProtocol.ReverseOverlaySpec.borderIndex(cameraIndex, true),
                    CameraBorderSettings.forReverse(settings, cameraIndex, true));
        }
    }

    private static void setBorder(CameraShellProtocol.ReverseOverlaySpec spec, int index,
            CameraBorderSettings.Border border) {
        spec.setBorder(index, border.borderDp, border.borderArgb);
    }

    private void overlayPrepared(int requestId) {
        if (requestId != activeRequestId || stopping) return;
        handler.removeCallbacks(surfaceTimeout);
        handler.postDelayed(surfaceTimeout, SURFACE_TIMEOUT_MS);
    }

    private void surfacesAvailable(TurnSignalController.ReverseSurfaces value) {
        if (value == null || value.requestId != activeRequestId || stopping) {
            if (value != null) release(value.surfaces);
            return;
        }
        CameraHelperMain.HelperBinder activeHelper = helper;
        if (activeHelper != null) {
            int[] nextTabletGenerations = generationsForDisplay(
                    CameraDisplayTarget.TABLET, value.displayTargets, value.generations);
            int[] nextClusterGenerations = generationsForDisplay(
                    CameraDisplayTarget.CLUSTER, value.displayTargets, value.generations);
            if (!Arrays.equals(generations, nextTabletGenerations)) {
                activeHelper.invalidateReverseOverlayShow(
                        activeRequestId, CameraDisplayTarget.TABLET, "surface_replaced");
            }
            if (!Arrays.equals(clusterGenerations, nextClusterGenerations)) {
                activeHelper.invalidateReverseOverlayShow(
                        activeRequestId, CameraDisplayTarget.CLUSTER, "surface_replaced");
            }
        }
        handler.removeCallbacks(surfaceTimeout);
        preparedDisplayTargets = value.preparedDisplayTargets.clone();
        if (!hasPreparedDisplayTarget(CameraDisplayTarget.CLUSTER, preparedDisplayTargets))
            forgetCluster();
        outputDisplayTargets = value.displayTargets.clone();
        outputSourceIndexes = value.sourceIndexes.clone();
        outputGenerations = value.generations.clone();
        outputSurfaces = value.surfaces;
        outputHelperEpoch = value.helperEpoch;
        generations = generationsForDisplay(
                CameraDisplayTarget.TABLET, value.displayTargets, value.generations);
        clusterGenerations = generationsForDisplay(
                CameraDisplayTarget.CLUSTER, value.displayTargets, value.generations);
        if (!hasPreparedDisplayTarget(
                    CameraDisplayTarget.TABLET, preparedDisplayTargets)
                || !isValidGenerationSet(generations)
                || outputDisplayTargets.length != outputSourceIndexes.length
                || outputSourceIndexes.length != outputGenerations.length
                || outputGenerations.length != outputSurfaces.length) {
            release(value.surfaces);
            clearOutputState();
            fail("tablet_surfaces_unavailable");
            return;
        }
        if (activeHelper == null) {
            release(value.surfaces);
            fail("helper_unavailable");
            return;
        }
        long attachStarted = SystemClock.elapsedRealtime();
        emit("reverse_camera_timing", "stage", "attach", "state", "start",
                "request_id", activeRequestId, "started_ms", attachStarted);
        boolean attachCallCompleted = false;
        try {
            if (value.surfaces.length > 0) {
                activeHelper.openReverseCamera(
                        value.surfaces, value.sourceIndexes, activeRequestId,
                        initialTargetActivity(value));
            }
            steeringAttached = true;
            attachedMs = SystemClock.elapsedRealtime();
            if (DiagnosticLogPolicy.extended()) emit("reverse_phase_detail", "stage", "surfaces_attached",
                    "request_id", activeRequestId, "prepare_to_surfaces_ms", attachStarted - prepareStartedMs,
                    "attach_ms", attachedMs - attachStarted, "mode", modeName(direction.effectiveMode()));
            activeHelper.updateReverseSteering(activeRequestId, steeringSample);
            applyPendingAutomaticMode(activeHelper);
            attachCallCompleted = true;
        } catch (Throwable error) {
            emit("reverse_camera_error", "stage", "open_surfaces",
                    "error", summary(error));
            fail("open_surfaces");
            return;
        } finally {
            emit("reverse_camera_timing", "stage", "attach", "state", "end",
                    "request_id", value.requestId, "started_ms", attachStarted,
                    "duration_ms", SystemClock.elapsedRealtime() - attachStarted,
                    "call_completed", attachCallCompleted);
        }
        if (value.surfaces.length == 0) cameraOpened(activeRequestId);
        emit("reverse_camera_surfaces", "request_id", activeRequestId,
                "generations", Arrays.toString(generations));
    }

    private boolean[] initialTargetActivity(TurnSignalController.ReverseSurfaces surfaces) {
        boolean[] activity = new boolean[surfaces.surfaces.length];
        int visibilityMask = loadVisibilityMask(settings);
        for (int i = 0; i < surfaces.surfaces.length; i++) {
            Surface surface = surfaces.surfaces[i];
            if (surface == null) continue;
            int sourceIndex = surfaces.sourceIndexes[i];
            int displayTarget = surfaces.displayTargets[i];
            activity[i] = initiallyActive(sourceIndex, displayTarget, visibilityMask,
                    direction.effectiveMode());
        }
        return activity;
    }

    static boolean initiallyActive(int source, int display, int mask, int mode) {
        // Keep the rear pane live through the first-frame barrier as in applyModel().
        return CameraDisplayTarget.isValid(display) && (source == 4
                ? mode == ReverseGearSessionPolicy.MODE_FRONT
                    && ReverseCameraLayout.isVisible(mask, ReverseCameraLayout.REAR_CAMERA_INDEX)
                : source >= 0 && source < 4 && ReverseCameraLayout.isVisible(mask, source));
    }

    private void updateSurfaceTargetActivity(
            long eventShellEpoch, int requestId, int displayTarget,
            int sourceIndex, int generation, boolean active) {
        if (!matchesCameraOpenEvent(activeRequestId, requestId)) {
            emitTargetIgnored("stale_request", requestId,
                    displayTarget, sourceIndex, generation, -1, eventShellEpoch);
            return;
        }
        if (!matchesCameraShellEventEpoch(cameraShellEpoch, eventShellEpoch)) {
            emitTargetIgnored("stale_shell_epoch", requestId,
                    displayTarget, sourceIndex, generation, -1, eventShellEpoch);
            return;
        }
        CameraHelperMain.HelperBinder activeHelper = helper;
        if (stopping || activeHelper == null || outputSurfaces == null) {
            emitTargetIgnored("target_unavailable", requestId,
                    displayTarget, sourceIndex, generation, -1, eventShellEpoch);
            return;
        }
        for (int index = 0; index < outputSurfaces.length; index++) {
            if (outputDisplayTargets[index] != displayTarget
                    || outputSourceIndexes[index] != sourceIndex) continue;
            if (!matchesReverseTarget(requestId, activeRequestId,
                    displayTarget, outputDisplayTargets[index],
                    sourceIndex, outputSourceIndexes[index],
                    generation, outputGenerations[index])) {
                emitTargetIgnored("stale_surface_generation",
                        requestId, displayTarget, sourceIndex, generation,
                        outputGenerations[index], eventShellEpoch);
                return;
            }
            try {
                activeHelper.setReverseTargetActive(outputSurfaces[index], active);
                emit("reverse_camera_target_applied", "request_id", requestId,
                        "display_target", displayTarget,
                        "camera_index", sourceIndex,
                        "surface_generation", generation,
                        "camera_shell_epoch", eventShellEpoch,
                        "active_camera_shell_epoch", cameraShellEpoch,
                        "active", active);
            } catch (Throwable error) {
                emit("reverse_camera_error", "stage", "set_target_active",
                        "request_id", requestId,
                        "display_target", displayTarget,
                        "camera_index", sourceIndex,
                        "surface_generation", generation,
                        "camera_shell_epoch", eventShellEpoch,
                        "active_camera_shell_epoch", cameraShellEpoch,
                        "active", active,
                        "error", summary(error));
            }
            return;
        }
        emitTargetIgnored("target_not_in_request", requestId,
                displayTarget, sourceIndex, generation, -1, eventShellEpoch);
    }

    private void emitTargetIgnored(
            String reason, int requestId, int displayTarget,
            int sourceIndex, int generation, int expectedGeneration, long eventShellEpoch) {
        emit("reverse_camera_target_ignored", "reason", reason,
                "request_id", requestId, "active_request_id", activeRequestId,
                "display_target", displayTarget, "camera_index", sourceIndex,
                "surface_generation", generation,
                "expected_surface_generation", expectedGeneration,
                "camera_shell_epoch", eventShellEpoch,
                "active_camera_shell_epoch", cameraShellEpoch);
    }

    static boolean matchesReverseTarget(
            int eventRequestId, int activeRequestId,
            int eventDisplayTarget, int activeDisplayTarget,
            int eventSourceIndex, int activeSourceIndex,
            int eventGeneration, int activeGeneration) {
        return matchesCameraOpenEvent(activeRequestId, eventRequestId)
                && eventDisplayTarget == activeDisplayTarget
                && eventSourceIndex == activeSourceIndex
                && eventGeneration == activeGeneration;
    }

    static boolean matchesCameraShellEventEpoch(long activeEpoch, long eventEpoch) {
        return eventEpoch == 0
                || TurnSignalController.isCurrentCameraShellEpoch(activeEpoch, eventEpoch);
    }

    private void cameraOpened(int requestId) {
        if (!matchesCameraOpenEvent(activeRequestId, requestId)
                || !hasPreparedDisplayTarget(
                        CameraDisplayTarget.TABLET, preparedDisplayTargets)
                || !isValidGenerationSet(generations) || stopping || helper == null) return;
        handler.removeCallbacks(firstFrameTimeout);
        handler.postDelayed(firstFrameTimeout, FIRST_FRAME_TIMEOUT_MS);
        helper.armReverseOverlayFrames(
                activeRequestId, CameraDisplayTarget.TABLET, generations);
        if (hasPreparedDisplayTarget(
                CameraDisplayTarget.CLUSTER, preparedDisplayTargets)) {
            helper.armReverseOverlayFrames(
                    activeRequestId, CameraDisplayTarget.CLUSTER, clusterGenerations);
            handler.postDelayed(() -> {
                if (activeRequestId == requestId && !clusterVisible) forgetCluster();
            }, FIRST_FRAME_TIMEOUT_MS);
        }
        emit("reverse_camera_waiting_frames", "request_id", activeRequestId,
                "timeout_ms", FIRST_FRAME_TIMEOUT_MS);
    }

    private void framesReady(int requestId, int displayTarget) {
        if (DiagnosticLogPolicy.extended() && requestId == activeRequestId && steeringAttached && !stopping) {
            long now = SystemClock.elapsedRealtime();
            emit("reverse_phase_detail", "stage", "first_frames", "request_id", requestId,
                    "display_target", displayTarget, "attach_to_frames_ms", now - attachedMs,
                    "prepare_to_frames_ms", now - prepareStartedMs);
        }
        int[] targetGenerations = generationsForTarget(displayTarget);
        if (requestId != activeRequestId
                || !hasPreparedDisplayTarget(displayTarget, preparedDisplayTargets)
                || !isValidGenerationSet(targetGenerations)
                || stopping || helper == null) return;
        if (Arrays.equals(shownGenerations.get(displayTarget), targetGenerations)) {
            if (displayTarget == CameraDisplayTarget.TABLET && visible) {
                handler.removeCallbacks(firstFrameTimeout);
            }
            return;
        }
        int[] showing = targetGenerations.clone();
        shownGenerations.put(displayTarget, showing);
        try {
            helper.setReverseOverlayVisible(
                    requestId, displayTarget, showing, true, outputHelperEpoch, success -> {
                        if (activeRequestId != requestId || stopping
                                || shownGenerations.get(displayTarget) != showing
                                || !Arrays.equals(generationsForTarget(displayTarget), showing)) return;
                        if (!success) {
                            shownGenerations.remove(displayTarget);
                            if (displayTarget == CameraDisplayTarget.CLUSTER) forgetCluster();
                            return;
                        }
                        if (displayTarget == CameraDisplayTarget.TABLET) {
                            handler.removeCallbacks(firstFrameTimeout);
                            visible = true;
                        } else {
                            clusterVisible = true;
                            ClusterFullscreenController cluster = ClusterFullscreenController.of(context);
                            if (cluster != null && hasVisibleTarget(settings, displayTarget)) {
                                cluster.prepare(this, true);
                                cluster.shown(this);
                            }
                        }
                        emit("reverse_camera_visible", "request_id", requestId,
                                "display_target", displayTarget,
                                "generations", Arrays.toString(showing));
                    });
        } catch (Throwable error) {
            shownGenerations.remove(displayTarget);
            emit("reverse_camera_error", "stage", "queue_show", "request_id", requestId,
                    "display_target", displayTarget, "error", summary(error));
        }
    }

    private void fail(String reason) {
        if (activeRequestId == 0 || stopping) return;
        emit("reverse_camera_error", "stage", reason, "request_id", activeRequestId);
        stop(reason, true);
    }

    private void stop(String reason, boolean retryAfter) {
        stop(reason, retryAfter, retryAfter);
    }

    private void stop(String reason, boolean retryAfter, boolean preserveDirection) {
        long stopStarted = DiagnosticLogPolicy.extended() ? SystemClock.elapsedRealtime() : 0;
        long metricsRevision = DiagnosticLogPolicy.revision();
        cancelManualNative("stop:" + reason);
        if (stopping) return;
        cancelTimers();
        int closingRequestId = activeRequestId;
        CameraHelperMain.HelperBinder activeHelper = helper;
        if (closingRequestId > 0 && activeHelper != null) {
            activeHelper.invalidateReverseOverlayShows(closingRequestId, "stop:" + reason);
        }
        int[] closingGenerations = generations;
        int[] closingClusterGenerations = clusterGenerations;
        int[] closingDisplayTargets = preparedDisplayTargets;
        boolean waitForCluster = clusterVisible && !retryAfter && runtimeAllowed
                && ("not_reverse".equals(reason) || "session_ineligible".equals(reason)
                    || "disabled".equals(reason) || "settings_changed".equals(reason));
        shownGenerations.clear();
        if (preserveDirection) direction.rememberForRetry();
        else direction.reset();
        activeRequestId = 0;
        generations = new int[0];
        visible = false;
        clusterVisible = false;
        if (closingRequestId == 0) {
            prioritySink.accept(false);
            if (retryAfter) scheduleRetry(reason);
            return;
        }
        stopping = true;
        CleanupCloseCoordinator cleanup = new CleanupCloseCoordinator(
                closingRequestId,
                candidate -> !shutdown && stopping && activeCleanup == candidate,
                requestId -> {
                    long start = DiagnosticLogPolicy.extended() ? SystemClock.elapsedRealtime() : 0;
                    try { return activeHelper == null || activeHelper.closeReverseCamera(reason, requestId); }
                    finally { stopPhase("camera_cleanup", requestId, start, metricsRevision); }
                },
                closed -> {
                    long start = DiagnosticLogPolicy.extended() ? SystemClock.elapsedRealtime() : 0;
                    Consumer<Boolean> complete = value -> {
                        stopPhase("window_cleanup", closingRequestId, start, metricsRevision);
                        closed.accept(value);
                    };
                    if (activeHelper == null) complete.accept(true);
                    else activeHelper.closeReverseOverlayWindow(closingRequestId, reason, complete);
                },
                this::scheduleCleanupRetry,
                this::clearCleanupRetry,
                cameraClosed -> emit("reverse_camera_cleanup_retry",
                        "request_id", closingRequestId,
                        "reason", reason, "camera_closed", cameraClosed,
                        "delay_ms", RETRY_MS),
                error -> emit("reverse_camera_error", "stage", "close_camera",
                        "request_id", closingRequestId, "error", summary(error)),
                error -> emit("reverse_camera_error", "stage", "queue_close",
                        "error", summary(error)),
                state -> {
                    stopPhase("stop_complete", closingRequestId, stopStarted, metricsRevision);
                    finishStop(reason, retryAfter, state);
                });
        activeCleanup = cleanup;
        ClusterFullscreenController cluster = ClusterFullscreenController.of(context);
        if (activeHelper == null) { forgetCluster(); cleanup.startCameraThenWindow(); return; }
        if (waitForCluster && cluster != null && cluster.controls(this)) {
            // Tablet visibility is independent of the instrument return deadline.
            if (hasPreparedDisplayTarget(CameraDisplayTarget.TABLET, closingDisplayTargets)) {
                java.util.ArrayList<Surface> tabletSurfaces = new java.util.ArrayList<>();
                for (int i = 0; i < outputSurfaces.length; i++)
                    if (outputDisplayTargets[i] == CameraDisplayTarget.TABLET) tabletSurfaces.add(outputSurfaces[i]);
                activeHelper.hideReverseOverlays(closingRequestId, outputHelperEpoch, tabletSurfaces.toArray(new Surface[0]),
                        closingGenerations, null, hidden -> cleanup.tabletHideFailed = !hidden);
            }
            cluster.remove(this, () -> {
                if (activeCleanup == cleanup && !shutdown)
                    submitHide(activeHelper, cleanup, closingRequestId, null, closingClusterGenerations,
                            stopStarted, metricsRevision);
            });
            return;
        }
        forgetCluster();
        submitHide(activeHelper, cleanup, closingRequestId,
                hasPreparedDisplayTarget(CameraDisplayTarget.TABLET, closingDisplayTargets) ? closingGenerations : null,
                hasPreparedDisplayTarget(CameraDisplayTarget.CLUSTER, closingDisplayTargets) ? closingClusterGenerations : null,
                stopStarted, metricsRevision);
    }

    private void submitHide(CameraHelperMain.HelperBinder activeHelper, CleanupCloseCoordinator cleanup,
            int closingRequestId, int[] tablet, int[] cluster, long stopStarted, long metricsRevision) {
        try {
            stopPhase("hide_pre_submit", closingRequestId, stopStarted, metricsRevision);
            long started = ClusterFullscreenController.hideStart();
            activeHelper.hideReverseOverlays(closingRequestId, outputHelperEpoch, outputSurfaces, tablet, cluster,
                    hidden -> {
                        ClusterFullscreenController controller = ClusterFullscreenController.of(context);
                        if (controller != null && cluster != null) controller.hidden("reverse", started, hidden);
                        if (hidden && !cleanup.tabletHideFailed) cleanup.startCameraThenWindow();
                        else cleanup.startWindowThenCamera();
                    });
        } catch (Throwable error) {
            emit("reverse_camera_error", "stage", "queue_hide_batch", "request_id", closingRequestId, "error", summary(error));
            cleanup.startWindowThenCamera();
        }
    }

    private void stopPhase(String stage, int requestId, long start, long revision) {
        if (start != 0 && DiagnosticLogPolicy.extended() && revision == DiagnosticLogPolicy.revision())
            emit("reverse_phase_detail", "stage", stage, "request_id", requestId,
                    "started_ms", start, "elapsed_ms", SystemClock.elapsedRealtime() - start);
    }

    private void finishStop(
            String reason, boolean retryAfter, CleanupCloseCoordinator state) {
        if (shutdown || activeCleanup != state) return;
        activeCleanup = null;
        stopping = false;
        clearOutputState();
        prioritySink.accept(false);
        emit("reverse_camera_stopped", "request_id", state.requestId,
                "reason", reason);
        if (retryAfter) scheduleRetry(reason);
        else evaluate();
    }

    private void scheduleCleanupRetry(Runnable task) {
        cleanupRetryTask = task;
        if (cleanupRetryScheduled) return;
        cleanupRetryScheduled = true;
        handler.postDelayed(cleanupRetry, RETRY_MS);
    }

    private void clearCleanupRetry() {
        if (cleanupRetryScheduled) handler.removeCallbacks(cleanupRetry);
        cleanupRetryScheduled = false;
        cleanupRetryTask = null;
    }

    private void scheduleRetry(String reason) {
        if (!enabled() || !sessionPolicy.eligible || helper == null || retryScheduled) return;
        retryScheduled = true;
        handler.postDelayed(retry, RETRY_MS);
        emit("reverse_camera_retry", "reason", reason, "delay_ms", RETRY_MS);
    }

    private void cancelTimers() {
        handler.removeCallbacks(surfaceTimeout);
        handler.removeCallbacks(firstFrameTimeout);
        if (retryScheduled) handler.removeCallbacks(retry);
        retryScheduled = false;
    }

    private void resetRuntime(String reason) {
        cancelManualNative("reset:" + reason);
        steeringSample = ReverseSteeringSample.UNKNOWN;
        cancelTimers();
        clearCleanupRetry();
        activeRequestId = 0;
        direction.resetRequest();
        pendingShellRecoveryRequestId = 0;
        generations = new int[0];
        clearOutputState();
        visible = false;
        stopping = false;
        activeCleanup = null;
        prioritySink.accept(false);
        emit("reverse_camera_runtime_reset", "reason", reason);
    }

    private boolean enabled() {
        return runtimeAllowed && settings.getBoolean(PREF_ENABLED, DEFAULT_ENABLED);
    }

    private boolean switchByGear() {
        return switchByGear(settings);
    }

    static boolean switchByGear(SharedPreferences settings) {
        return ReverseGearSwitching.own(ReverseGearSwitching.read(settings), hasAnyFrontIntegration(settings));
    }

    private boolean followsPanorama() {
        return ReverseGearSwitching.followsPanorama(ReverseGearSwitching.read(settings),
                hasAnyFrontIntegration(settings));
    }

    private int nextRequestId() {
        requestSequence = requestSequence == Integer.MAX_VALUE ? 1 : requestSequence + 1;
        return requestSequence;
    }

    static boolean matchesCameraOpenEvent(int activeRequestId, int eventRequestId) {
        return activeRequestId > 0 && eventRequestId == activeRequestId;
    }

    interface CameraCloser {
        boolean close(int requestId) throws Throwable;
    }

    interface WindowCloser {
        void close(Consumer<Boolean> callback) throws Throwable;
    }

    static final class CleanupCloseCoordinator {
        final int requestId;
        // Split hide results arrive in order on the same handler from reverseHideWorker.
        private boolean tabletHideFailed;
        private final Predicate<CleanupCloseCoordinator> current;
        private final CameraCloser cameraCloser;
        private final WindowCloser windowCloser;
        private final Consumer<Runnable> retryScheduler;
        private final Runnable retryCanceller;
        private final Consumer<Boolean> retrySink;
        private final Consumer<Throwable> cameraErrorSink;
        private final Consumer<Throwable> windowErrorSink;
        private final Consumer<CleanupCloseCoordinator> finishedSink;
        private boolean cameraClosed;
        private int closeAttempts;
        private boolean finished;

        CleanupCloseCoordinator(
                int requestId,
                Predicate<CleanupCloseCoordinator> current,
                CameraCloser cameraCloser,
                WindowCloser windowCloser,
                Consumer<Runnable> retryScheduler,
                Runnable retryCanceller,
                Consumer<Boolean> retrySink,
                Consumer<Throwable> cameraErrorSink,
                Consumer<Throwable> windowErrorSink,
                Consumer<CleanupCloseCoordinator> finishedSink) {
            this.requestId = requestId;
            this.current = current;
            this.cameraCloser = cameraCloser;
            this.windowCloser = windowCloser;
            this.retryScheduler = retryScheduler;
            this.retryCanceller = retryCanceller;
            this.retrySink = retrySink;
            this.cameraErrorSink = cameraErrorSink;
            this.windowErrorSink = windowErrorSink;
            this.finishedSink = finishedSink;
        }

        void startCameraThenWindow() {
            if (!isCurrent()) return;
            attemptCameraClose();
            closeWindow(true);
        }

        void startWindowThenCamera() {
            closeWindow(false);
        }

        private void closeWindow(boolean cameraAttemptedThisPass) {
            if (!isCurrent()) return;
            try {
                windowCloser.close(success ->
                        windowClosed(success, cameraAttemptedThisPass));
            } catch (Throwable error) {
                windowErrorSink.accept(error);
                windowClosed(false, cameraAttemptedThisPass);
            }
        }

        private void windowClosed(boolean success, boolean cameraAttemptedThisPass) {
            if (!isCurrent()) return;
            if (!success) {
                scheduleRetry();
                return;
            }
            retryCanceller.run();
            if (!cameraClosed && !cameraAttemptedThisPass) attemptCameraClose();
            if (!cameraClosed) {
                scheduleRetry();
                return;
            }
            finished = true;
            finishedSink.accept(this);
        }

        private void attemptCameraClose() {
            closeAttempts++;
            try {
                cameraClosed |= cameraCloser.close(requestId);
            } catch (Throwable error) {
                cameraErrorSink.accept(error);
            }
        }

        private void scheduleRetry() {
            retrySink.accept(cameraClosed);
            retryScheduler.accept(() -> closeWindow(false));
        }

        private boolean isCurrent() {
            return !finished && current.test(this);
        }

        int closeAttempts() {
            return closeAttempts;
        }

        boolean cameraClosed() {
            return cameraClosed;
        }
    }

    private void emit(String kind, Object... fields) {
        eventSink.accept(kind, fields);
    }

    static void saveEditorSelection(SharedPreferences settings, int selected) {
        if (!isEditorSelection(selected)) {
            throw new IllegalArgumentException("invalid reverse editor selection");
        }
        try {
            if (settings.getInt(PREF_EDITOR_SELECTION, Integer.MIN_VALUE) == selected) return;
        } catch (RuntimeException ignored) {
            // Replace a malformed stored value with the explicit user selection.
        }
        settings.edit().putInt(PREF_EDITOR_SELECTION, selected).apply();
    }

    private static boolean isEditorSelection(int selected) {
        return selected == ReverseCameraLayout.WIDGET_PANE_ID
                || selected == ReverseCameraLayout.BACKGROUND_PANE_ID
                || (selected >= ReverseCameraLayout.REAR_CAMERA_INDEX
                && selected <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX);
    }

    static ReverseCameraLayout loadLayout(SharedPreferences settings) {
        ReverseCameraLayout layout = readLayout(settings);
        for (ReverseCameraLayout.Pane pane : layout.panes()) {
            CameraDewarpConfig dewarp = CameraDewarpConfig.loadForReverse(
                    settings, pane.cameraIndex);
            if (!dewarp.enabled) continue;
            layout = ReverseCameraLayout.withPane(layout, pane.cameraIndex,
                    pane.destination, loadCorrectedSourceCrop(
                            settings, pane.cameraIndex,
                            ReverseCameraLayout.centeredSourceCrop(pane.sourceCrop)),
                    pane.rotationDegrees);
        }
        return layout;
    }

    static ReverseCameraLayout loadRawLayout(SharedPreferences settings) {
        return readLayout(settings);
    }

    static ReverseCameraLayout loadFrontLayout(SharedPreferences settings) {
        ReverseCameraLayout layout = loadFrontRawLayout(settings);
        for (int cameraIndex : frontCameraIndexes()) {
            CameraDewarpConfig dewarp = CameraDewarpConfig.loadForReverseFront(
                    settings, cameraIndex);
            if (!dewarp.enabled) continue;
            ReverseCameraLayout.Pane pane = layout.pane(cameraIndex);
            layout = ReverseCameraLayout.withPane(layout, cameraIndex,
                    pane.destination, loadFrontCorrectedSourceCrop(settings, cameraIndex),
                    pane.rotationDegrees);
        }
        return layout;
    }

    static ReverseCameraLayout loadFrontRawLayout(SharedPreferences settings) {
        ReverseCameraLayout layout = readLayout(settings);
        try {
            for (int cameraIndex : frontCameraIndexes()) {
                ReverseCameraLayout.Pane shared = layout.pane(cameraIndex);
                DirectCameraCrop fallback = defaultFrontCrop(cameraIndex);
                String prefix = frontPanePrefix(cameraIndex);
                ReverseCameraLayout.Rect crop = loadFrontSourceCrop(
                        settings, cameraIndex, false, rect(fallback));
                int rotation = CameraRotation.clamp(settings.getInt(
                        prefix + "rotation_degrees", fallback.rotationDegrees));
                int displayMode = readFrontDisplayMode(settings, cameraIndex);
                boolean mirror = loadMirror(settings, prefix + "mirror",
                        fallback.mirrorHorizontally);
                layout = ReverseCameraLayout.withPane(layout, cameraIndex,
                        shared.destination, crop, rotation);
                layout = ReverseCameraLayout.withDisplayMode(
                        layout, cameraIndex, displayMode);
                layout = ReverseCameraLayout.withMirrorHorizontally(
                        layout, cameraIndex, mirror);
            }
            return layout;
        } catch (RuntimeException invalidPreference) {
            return defaultFrontLayout(layout);
        }
    }

    static void saveFrontSourceCrop(
            SharedPreferences settings, int cameraIndex,
            ReverseCameraLayout.Rect crop, boolean corrected) {
        SharedPreferences.Editor editor = settings.edit();
        writeFrontSourceCrop(editor, cameraIndex, crop, corrected);
        editor.apply();
    }

    static ReverseCameraLayout.Rect loadFrontCorrectedSourceCrop(
            SharedPreferences settings, int cameraIndex) {
        return loadFrontSourceCrop(settings, cameraIndex, true,
                rect(CameraDefaults.reverseFrontCorrected(cameraIndex)));
    }

    static void saveFrontPaneTransform(
            SharedPreferences settings, int cameraIndex,
            int rotationDegrees, int displayMode, boolean mirror) {
        String prefix = frontPanePrefix(cameraIndex);
        settings.edit()
                .putInt(prefix + "rotation_degrees", CameraRotation.clamp(rotationDegrees))
                .putInt(prefix + "display_mode",
                        ReverseCameraLayout.normalizeDisplayMode(displayMode))
                .putBoolean(prefix + "mirror", mirror)
                .apply();
    }

    static void saveRearPaneTransform(
            SharedPreferences settings, int cameraIndex,
            int rotationDegrees, int displayMode, boolean mirror) {
        settings.edit()
                .putInt(PREF_PREFIX + cameraIndex + "_rotation_degrees",
                        CameraRotation.clamp(rotationDegrees))
                .putInt(displayModeKey(cameraIndex),
                        ReverseCameraLayout.normalizeDisplayMode(displayMode))
                .putBoolean(mirrorKey(cameraIndex), mirror)
                .apply();
    }

    private static ReverseCameraLayout readLayout(SharedPreferences settings) {
        try {
            ReverseCameraLayout layout = ReverseCameraLayout.defaults();
            ReverseCameraLayout.Rect defaultBackground = layout.background;
            layout = ReverseCameraLayout.withBackground(layout,
                    ReverseCameraLayout.destination(
                            settings.getFloat(PREF_PREFIX + "background_left",
                                    defaultBackground.left),
                            settings.getFloat(PREF_PREFIX + "background_top",
                                    defaultBackground.top),
                            settings.getFloat(PREF_PREFIX + "background_width",
                                    defaultBackground.width),
                            settings.getFloat(PREF_PREFIX + "background_height",
                                    defaultBackground.height)));
            ReverseCameraLayout.Rect defaultWidget = layout.widget;
            layout = ReverseCameraLayout.withWidget(layout,
                    ReverseCameraLayout.widgetDestination(
                            settings.getFloat(PREF_PREFIX + "widget_left",
                                    defaultWidget.left),
                            settings.getFloat(PREF_PREFIX + "widget_top",
                                    defaultWidget.top),
                            settings.getFloat(PREF_PREFIX + "widget_width",
                                    defaultWidget.width),
                            settings.getFloat(PREF_PREFIX + "widget_height",
                                    defaultWidget.height)));
            for (ReverseCameraLayout.Pane pane : layout.panes()) {
                String prefix = PREF_PREFIX + pane.cameraIndex + "_";
                ReverseCameraLayout.Rect destination = ReverseCameraLayout.destination(
                        settings.getFloat(prefix + "left", pane.destination.left),
                        settings.getFloat(prefix + "top", pane.destination.top),
                        settings.getFloat(prefix + "width", pane.destination.width),
                        settings.getFloat(prefix + "height", pane.destination.height));
                ReverseCameraLayout.Rect crop = loadSourceCrop(
                        settings, pane.cameraIndex, pane.sourceCrop);
                int rotationDegrees = CameraRotation.clamp(settings.getInt(
                        prefix + "rotation_degrees", pane.rotationDegrees));
                boolean mirror = loadMirror(settings, mirrorKey(pane.cameraIndex),
                        pane.mirrorHorizontally);
                layout = ReverseCameraLayout.withPane(
                        layout, pane.cameraIndex, destination, crop, rotationDegrees);
                layout = ReverseCameraLayout.withDisplayMode(
                        layout, pane.cameraIndex, readDisplayMode(settings, pane.cameraIndex));
                layout = ReverseCameraLayout.withMirrorHorizontally(
                        layout, pane.cameraIndex, mirror);
            }
            for (int z = 0; z < 3; z++) {
                int cameraIndex = settings.getInt(PREF_PREFIX + "z_" + z, z + 1);
                layout = ReverseCameraLayout.bringToFront(layout, cameraIndex);
            }
            for (int paneId : compositionPaneIds()) {
                try {
                int target = settings.getInt(displayTargetKey(paneId), CameraDisplayTarget.TABLET);
                if (!CameraDisplayTarget.isValid(target)) target = CameraDisplayTarget.TABLET;
                ReverseCameraLayout.Rect clusterDefault = layout.rectFor(
                        paneId, CameraDisplayTarget.CLUSTER);
                String prefix = clusterGeometryPrefix(paneId);
                ReverseCameraLayout.Rect cluster = paneId == ReverseCameraLayout.WIDGET_PANE_ID
                        ? ReverseCameraLayout.widgetDestination(
                                settings.getFloat(prefix + "left", clusterDefault.left),
                                settings.getFloat(prefix + "top", clusterDefault.top),
                                settings.getFloat(prefix + "width", clusterDefault.width),
                                settings.getFloat(prefix + "height", clusterDefault.height))
                        : ReverseCameraLayout.destination(
                                settings.getFloat(prefix + "left", clusterDefault.left),
                                settings.getFloat(prefix + "top", clusterDefault.top),
                                settings.getFloat(prefix + "width", clusterDefault.width),
                                settings.getFloat(prefix + "height", clusterDefault.height));
                layout = ReverseCameraLayout.withRect(
                        layout, paneId, CameraDisplayTarget.CLUSTER, cluster);
                layout = ReverseCameraLayout.withTarget(layout, paneId, target);
                } catch (RuntimeException invalidClusterPlacement) {
                    // New metadata must not discard the user's existing Tablet composition.
                }
            }
            try {
            int[] clusterZOrders = new int[3];
            boolean[] seen = new boolean[3];
            for (int z = 0; z < 3; z++) {
                int cameraIndex = settings.getInt(PREF_PREFIX + "cluster_z_" + z, z + 1);
                if (cameraIndex < ReverseCameraLayout.REAR_CAMERA_INDEX
                        || cameraIndex > ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX
                        || seen[cameraIndex - ReverseCameraLayout.REAR_CAMERA_INDEX]) {
                    throw new IllegalArgumentException("invalid Cluster layer order");
                }
                seen[cameraIndex - ReverseCameraLayout.REAR_CAMERA_INDEX] = true;
                clusterZOrders[cameraIndex - ReverseCameraLayout.REAR_CAMERA_INDEX] = z;
            }
            layout = ReverseCameraLayout.withClusterZOrders(layout, clusterZOrders);
            } catch (RuntimeException invalidClusterOrder) {
                // Keep default Cluster order without resetting either display's geometry.
            }
            return layout;
        } catch (Throwable ignored) {
            return ReverseCameraLayout.defaults();
        }
    }

    static void saveCompositionLayout(
            SharedPreferences settings, ReverseCameraLayout layout) {
        SharedPreferences.Editor editor = settings.edit();
        putRect(editor, PREF_PREFIX + "background_", layout.background);
        putRect(editor, PREF_PREFIX + "widget_", layout.widget);
        for (ReverseCameraLayout.Pane pane : layout.panes()) {
            putRect(editor, PREF_PREFIX + pane.cameraIndex + "_", pane.destination);
            editor.putInt(PREF_PREFIX + "z_" + pane.zOrder, pane.cameraIndex);
        }
        putCompositionDisplayState(editor, layout);
        editor.apply();
    }

    static void saveElementTarget(
            SharedPreferences settings, int paneId, int target) {
        if (!CameraDisplayTarget.isValid(target)) {
            throw new IllegalArgumentException("invalid reverse display target");
        }
        // Validate the element before writing a preference key.
        ReverseCameraLayout.defaults().targetFor(paneId);
        settings.edit().putInt(displayTargetKey(paneId), target).apply();
    }

    /** Resets only the selected composition element's geometry and (for cameras) layer order. */
    static void resetSelectedLayout(SharedPreferences settings, String element) {
        resetSelectedLayout(settings, element, CameraDisplayTarget.TABLET);
    }

    static void resetSelectedLayout(
            SharedPreferences settings, String element, int target) {
        if (settings == null) throw new IllegalArgumentException("settings are required");
        if (element == null) throw new IllegalArgumentException("composition element is required");
        if (!CameraDisplayTarget.isValid(target)) {
            throw new IllegalArgumentException("invalid reverse display target");
        }
        int paneId = compositionPaneId(element);
        if (target == CameraDisplayTarget.CLUSTER) {
            SharedPreferences.Editor clusterEditor = settings.edit();
            putRect(clusterEditor, clusterGeometryPrefix(paneId),
                    resetCompositionRect(paneId, target));
            if (paneId >= ReverseCameraLayout.REAR_CAMERA_INDEX
                    && paneId <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX) {
                ReverseCameraLayout current = loadRawLayout(settings);
                current = ReverseCameraLayout.resetLayer(current, paneId, target);
                for (int cameraIndex = ReverseCameraLayout.REAR_CAMERA_INDEX;
                        cameraIndex <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX;
                        cameraIndex++) {
                    clusterEditor.putInt(PREF_PREFIX + "cluster_z_"
                            + current.zOrderFor(cameraIndex, target), cameraIndex);
                }
            }
            clusterEditor.apply();
            return;
        }
        SharedPreferences.Editor editor = settings.edit();
        if (paneId == ReverseCameraLayout.BACKGROUND_PANE_ID) {
            putRect(editor, PREF_PREFIX + "background_", resetCompositionRect(paneId, target));
        } else if (paneId == ReverseCameraLayout.WIDGET_PANE_ID) {
            putRect(editor, PREF_PREFIX + "widget_", resetCompositionRect(paneId, target));
        } else {
            int cameraIndex = paneId;
            ReverseCameraLayout current = loadLayout(settings);
            ReverseCameraLayout next = ReverseCameraLayout.withPane(
                    current, cameraIndex, resetCompositionRect(paneId, target),
                    current.pane(cameraIndex).sourceCrop);
            next = ReverseCameraLayout.resetLayer(next, cameraIndex, target);
            ReverseCameraLayout.Pane selected = next.pane(cameraIndex);
            putRect(editor, PREF_PREFIX + cameraIndex + "_", selected.destination);
            for (ReverseCameraLayout.Pane pane : next.panes()) {
                editor.putInt(PREF_PREFIX + "z_" + pane.zOrder, pane.cameraIndex);
            }
        }
        editor.apply();
    }

    private static ReverseCameraLayout.Rect resetCompositionRect(int paneId, int target) {
        if (paneId == ReverseCameraLayout.BACKGROUND_PANE_ID) {
            return CameraFactoryDefaults.reverseBackground(target);
        }
        if (paneId == ReverseCameraLayout.WIDGET_PANE_ID) {
            return CameraFactoryDefaults.reverseWidget(target);
        }
        return CameraFactoryDefaults.reverseDestination(paneId, target);
    }

    /** True when a composition element the user left visible is placed on {@code target}. */
    static boolean hasVisibleTarget(SharedPreferences settings, int target) {
        ReverseCameraLayout layout = loadRawLayout(settings);
        for (int paneId : compositionPaneIds()) {
            boolean visible = paneId == ReverseCameraLayout.WIDGET_PANE_ID
                    ? loadWidgetVisible(settings) : loadVisibility(settings, paneId);
            if (visible && layout.targetFor(paneId) == target) return true;
        }
        return false;
    }

    private static int[] compositionPaneIds() {
        return new int[]{ReverseCameraLayout.BACKGROUND_PANE_ID,
                ReverseCameraLayout.WIDGET_PANE_ID,
                ReverseCameraLayout.REAR_CAMERA_INDEX,
                ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX,
                ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX};
    }

    private static int compositionPaneId(String element) {
        if ("Background".equals(element)) return ReverseCameraLayout.BACKGROUND_PANE_ID;
        if ("Widget".equals(element)) return ReverseCameraLayout.WIDGET_PANE_ID;
        if ("Rear".equals(element)) return ReverseCameraLayout.REAR_CAMERA_INDEX;
        if ("RearLeft".equals(element)) return ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX;
        if ("RearRight".equals(element)) return ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX;
        throw new IllegalArgumentException("unsupported composition element: " + element);
    }

    static String displayTargetKey(int paneId) {
        return PREF_PREFIX + "element_" + paneId + "_display_target";
    }

    static String clusterGeometryPrefix(int paneId) {
        return PREF_PREFIX + "element_" + paneId + "_cluster_";
    }

    static void putCompositionElementState(
            SharedPreferences.Editor editor, int paneId, int target,
            ReverseCameraLayout.Rect clusterRect) {
        if (editor == null || !CameraDisplayTarget.isValid(target) || clusterRect == null) {
            throw new IllegalArgumentException("invalid Reverse element display state");
        }
        ReverseCameraLayout.defaults().targetFor(paneId);
        editor.putInt(displayTargetKey(paneId), target);
        putRect(editor, clusterGeometryPrefix(paneId), clusterRect);
    }

    private static void putCompositionDisplayState(
            SharedPreferences.Editor editor, ReverseCameraLayout layout) {
        for (int paneId : compositionPaneIds()) {
            putCompositionElementState(editor, paneId, layout.targetFor(paneId),
                    layout.rectFor(paneId, CameraDisplayTarget.CLUSTER));
        }
        for (int cameraIndex = ReverseCameraLayout.REAR_CAMERA_INDEX;
                cameraIndex <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX; cameraIndex++) {
            editor.putInt(PREF_PREFIX + "cluster_z_"
                    + layout.zOrderFor(cameraIndex, CameraDisplayTarget.CLUSTER), cameraIndex);
        }
    }

    private static void putRect(
            SharedPreferences.Editor editor, String prefix, ReverseCameraLayout.Rect rect) {
        editor.putFloat(prefix + "left", rect.left)
                .putFloat(prefix + "top", rect.top)
                .putFloat(prefix + "width", rect.width)
                .putFloat(prefix + "height", rect.height);
    }

    static ReverseCameraLayout.Rect defaultCorrectedSourceCrop(int cameraIndex) {
        switch (cameraIndex) {
            case ReverseCameraLayout.REAR_CAMERA_INDEX:
                return ReverseCameraLayout.sourceCrop(0.0f, 0.0f, 1.0f, 1.0f);
            case ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX:
                return ReverseCameraLayout.sourceCrop(
                        0.32222223f, 0.19213617f, 0.4346469f, 0.5828638f);
            case ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX:
                return ReverseCameraLayout.sourceCrop(
                        0.24313086f, 0.19213617f, 0.4346469f, 0.5828638f);
            default:
                throw new IllegalArgumentException("unsupported reverse camera index: "
                        + cameraIndex);
        }
    }

    private static ReverseCameraLayout.Rect loadSourceCrop(
            SharedPreferences settings, int cameraIndex,
            ReverseCameraLayout.Rect fallback) {
        return loadActiveSourceCrop(settings, cameraIndex, false,
                settings.getFloat(sourceCropKey(cameraIndex, "left", false), fallback.left),
                settings.getFloat(sourceCropKey(cameraIndex, "top", false), fallback.top),
                settings.getFloat(sourceCropKey(cameraIndex, "width", false), fallback.width),
                settings.getFloat(sourceCropKey(cameraIndex, "height", false), fallback.height));
    }

    private static void writeSourceCrop(
            SharedPreferences.Editor editor, int cameraIndex,
            ReverseCameraLayout.Rect crop) {
        writeSourceCrop(editor, cameraIndex, crop, false);
    }

    static ReverseCameraLayout.Rect loadCorrectedSourceCrop(
            SharedPreferences settings, int cameraIndex,
            ReverseCameraLayout.Rect fallback) {
        String prefix = correctedSourceCropPrefix(cameraIndex);
        if (!settings.contains(prefix + "left")) {
            boolean hasRaw = settings.contains(sourceCropKey(cameraIndex, "left", false))
                    || settings.contains(sourceCropKey(cameraIndex, "top", false))
                    || settings.contains(sourceCropKey(cameraIndex, "width", false))
                    || settings.contains(sourceCropKey(cameraIndex, "height", false));
            return hasRaw ? fallback : defaultCorrectedSourceCrop(cameraIndex);
        }
        return loadActiveSourceCrop(settings, cameraIndex, true,
                settings.getFloat(prefix + "left", fallback.left),
                settings.getFloat(prefix + "top", fallback.top),
                settings.getFloat(prefix + "width", fallback.width),
                settings.getFloat(prefix + "height", fallback.height));
    }

    private static ReverseCameraLayout.Rect loadActiveSourceCrop(
            SharedPreferences settings, int cameraIndex, boolean corrected,
            float left, float top, float width, float height) {
        boolean migrate = SourceCropPolicy.needsMigration(width, height);
        float[] geometry = migrate
                ? SourceCropPolicy.migrate(left, top, width, height)
                : new float[]{left, top, width, height};
        ReverseCameraLayout.Rect crop = ReverseCameraLayout.sourceCrop(
                geometry[0], geometry[1], geometry[2], geometry[3]);
        return crop;
    }

    static void saveSourceCrop(SharedPreferences settings, int cameraIndex,
            ReverseCameraLayout.Rect crop, boolean corrected) {
        SharedPreferences.Editor editor = settings.edit();
        writeSourceCrop(editor, cameraIndex, crop, corrected);
        editor.apply();
    }

    static void writeSourceCrop(
            SharedPreferences.Editor editor, int cameraIndex,
            ReverseCameraLayout.Rect crop, boolean corrected) {
        String prefix = corrected ? correctedSourceCropPrefix(cameraIndex) : null;
        editor.putFloat(corrected ? prefix + "left"
                        : sourceCropKey(cameraIndex, "left", false), crop.left)
                .putFloat(corrected ? prefix + "top"
                        : sourceCropKey(cameraIndex, "top", false), crop.top)
                .putFloat(corrected ? prefix + "width"
                        : sourceCropKey(cameraIndex, "width", false), crop.width)
                .putFloat(corrected ? prefix + "height"
                        : sourceCropKey(cameraIndex, "height", false), crop.height);
    }

    private static String correctedSourceCropPrefix(int cameraIndex) {
        CameraDewarpConfig.lensForReverseCamera(cameraIndex);
        return PREF_PREFIX + cameraIndex + "_corrected_v3_crop_";
    }

    static String sourceCropKey(int cameraIndex, String field, boolean dewarped) {
        CameraDewarpConfig.lensForReverseCamera(cameraIndex);
        if (!"left".equals(field) && !"top".equals(field)
                && !"width".equals(field) && !"height".equals(field)) {
            throw new IllegalArgumentException("invalid reverse crop field");
        }
        return PREF_PREFIX + cameraIndex + "_"
                + (dewarped ? "dewarp_v2_crop_" : "crop_") + field;
    }

    static String displayModeKey(int cameraIndex) {
        switch (cameraIndex) {
            case ReverseCameraLayout.REAR_CAMERA_INDEX:
            case ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX:
            case ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX:
                return PREF_PREFIX + cameraIndex + "_display_mode";
            default:
                throw new IllegalArgumentException("unsupported reverse camera index: "
                        + cameraIndex);
        }
    }

    static String visibilityKey(int paneId) {
        ReverseCameraLayout.visibilityBitForPane(paneId);
        return paneId == ReverseCameraLayout.BACKGROUND_PANE_ID
                ? PREF_BACKGROUND_VISIBLE
                : PREF_PREFIX + paneId + "_visible";
    }

    static boolean loadVisibility(SharedPreferences settings, int paneId) {
        try {
            return settings.getBoolean(visibilityKey(paneId), DEFAULT_VISIBLE);
        } catch (RuntimeException invalidPreference) {
            return DEFAULT_VISIBLE;
        }
    }

    static String mirrorKey(int cameraIndex) {
        CameraDewarpConfig.lensForReverseCamera(cameraIndex);
        return PREF_PREFIX + cameraIndex + "_mirror";
    }

    static void saveVisibility(SharedPreferences settings, int paneId, boolean visible) {
        settings.edit().putBoolean(visibilityKey(paneId), visible).apply();
    }

    static boolean loadWidgetVisible(SharedPreferences settings) {
        try {
            return settings.getBoolean(PREF_WIDGET_VISIBLE, DEFAULT_WIDGET_VISIBLE);
        } catch (RuntimeException invalidPreference) {
            return DEFAULT_WIDGET_VISIBLE;
        }
    }

    static void saveWidgetVisible(SharedPreferences settings, boolean visible) {
        settings.edit().putBoolean(PREF_WIDGET_VISIBLE, visible).apply();
    }

    static boolean loadFrontIntegrated(SharedPreferences settings, int cameraIndex) {
        try {
            return settings.getBoolean(
                    frontIntegratedKey(cameraIndex), DEFAULT_FRONT_INTEGRATED);
        } catch (RuntimeException invalidPreference) {
            return DEFAULT_FRONT_INTEGRATED;
        }
    }

    static void saveFrontIntegrated(
            SharedPreferences settings, int cameraIndex, boolean integrated) {
        settings.edit().putBoolean(frontIntegratedKey(cameraIndex), integrated).apply();
    }

    static String frontIntegratedKey(int cameraIndex) {
        CameraDewarpConfig.lensForReverseFrontCamera(cameraIndex);
        return frontPanePrefix(cameraIndex) + "integrated";
    }

    static boolean loadCentralFrontIntegrated(SharedPreferences settings) {
        return loadFrontIntegrated(settings, ReverseCameraLayout.REAR_CAMERA_INDEX);
    }

    private static boolean loadMirror(
            SharedPreferences settings, String key, boolean fallback) {
        try {
            return settings.getBoolean(key, fallback);
        } catch (RuntimeException invalidPreference) {
            return fallback;
        }
    }

    static int loadVisibilityMask(SharedPreferences settings) {
        int visibilityMask = 0;
        for (int paneId : new int[]{
                ReverseCameraLayout.BACKGROUND_PANE_ID,
                ReverseCameraLayout.REAR_CAMERA_INDEX,
                ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX,
                ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX}) {
            if (loadVisibility(settings, paneId)) {
                visibilityMask |= ReverseCameraLayout.visibilityBitForPane(paneId);
            }
        }
        return ReverseCameraLayout.requireVisibilityMask(visibilityMask);
    }

    static String paneSettingKey(int cameraIndex, String field) {
        CameraDewarpConfig.lensForReverseCamera(cameraIndex);
        if (!"left".equals(field) && !"top".equals(field)
                && !"width".equals(field) && !"height".equals(field)
                && !"rotation_degrees".equals(field)) {
            throw new IllegalArgumentException("invalid reverse pane field");
        }
        return PREF_PREFIX + cameraIndex + "_" + field;
    }

    private static int readDisplayMode(SharedPreferences settings, int cameraIndex) {
        int fallback = ReverseCameraLayout.defaults().pane(cameraIndex).displayMode;
        try {
            int stored = settings.getInt(displayModeKey(cameraIndex), fallback);
            return ReverseCameraLayout.isValidDisplayMode(stored) ? stored : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static int readFrontDisplayMode(
            SharedPreferences settings, int cameraIndex) {
        int fallback = CameraDefaults.reverseFrontRaw(cameraIndex).rotationMode;
        try {
            int stored = settings.getInt(
                    frontPanePrefix(cameraIndex) + "display_mode", fallback);
            return ReverseCameraLayout.isValidDisplayMode(stored) ? stored : fallback;
        } catch (RuntimeException invalidPreference) {
            return fallback;
        }
    }

    private static ReverseCameraLayout.Rect loadFrontSourceCrop(
            SharedPreferences settings, int cameraIndex, boolean corrected,
            ReverseCameraLayout.Rect fallback) {
        String prefix = frontCropPrefix(cameraIndex, corrected);
        float left = settings.getFloat(prefix + "left", fallback.left);
        float top = settings.getFloat(prefix + "top", fallback.top);
        float width = settings.getFloat(prefix + "width", fallback.width);
        float height = settings.getFloat(prefix + "height", fallback.height);
        boolean migrate = SourceCropPolicy.needsMigration(width, height);
        float[] geometry = migrate
                ? SourceCropPolicy.migrate(left, top, width, height)
                : new float[]{left, top, width, height};
        ReverseCameraLayout.Rect crop = ReverseCameraLayout.sourceCrop(
                geometry[0], geometry[1], geometry[2], geometry[3]);
        return crop;
    }

    static void writeFrontSourceCrop(
            SharedPreferences.Editor editor, int cameraIndex,
            ReverseCameraLayout.Rect crop, boolean corrected) {
        String prefix = frontCropPrefix(cameraIndex, corrected);
        editor.putFloat(prefix + "left", crop.left)
                .putFloat(prefix + "top", crop.top)
                .putFloat(prefix + "width", crop.width)
                .putFloat(prefix + "height", crop.height);
    }

    private static ReverseCameraLayout defaultFrontLayout(ReverseCameraLayout shared) {
        ReverseCameraLayout layout = shared;
        for (int cameraIndex : frontCameraIndexes()) {
            DirectCameraCrop crop = defaultFrontCrop(cameraIndex);
            ReverseCameraLayout.Pane pane = layout.pane(cameraIndex);
            layout = ReverseCameraLayout.withPane(layout, cameraIndex,
                    pane.destination, rect(crop), crop.rotationDegrees);
            layout = ReverseCameraLayout.withDisplayMode(
                    layout, cameraIndex, crop.rotationMode);
            layout = ReverseCameraLayout.withMirrorHorizontally(
                    layout, cameraIndex, crop.mirrorHorizontally);
        }
        return layout;
    }

    static String frontPaneSettingKey(int cameraIndex, String field) {
        CameraDewarpConfig.lensForReverseFrontCamera(cameraIndex);
        if (!"rotation_degrees".equals(field) && !"display_mode".equals(field)
                && !"mirror".equals(field)) {
            throw new IllegalArgumentException("invalid reverse front pane field");
        }
        return frontPanePrefix(cameraIndex) + field;
    }

    private static String frontPanePrefix(int cameraIndex) {
        CameraDewarpConfig.lensForReverseFrontCamera(cameraIndex);
        return FRONT_PREFIX + cameraIndex + "_";
    }

    private static String frontCropPrefix(int cameraIndex, boolean corrected) {
        return frontPanePrefix(cameraIndex) + (corrected ? "corrected_crop_" : "crop_");
    }

    private static DirectCameraCrop defaultFrontCrop(int cameraIndex) {
        return CameraDefaults.reverseFrontRaw(cameraIndex);
    }

    private static ReverseCameraLayout.Rect rect(DirectCameraCrop crop) {
        return ReverseCameraLayout.sourceCrop(crop.left, crop.top, crop.width, crop.height);
    }

    private static int[] frontCameraIndexes() {
        return new int[]{
                ReverseCameraLayout.REAR_CAMERA_INDEX,
                ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX,
                ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX};
    }

    private static boolean isValidGenerationSet(int[] value) {
        return value != null && value.length <= 4;
    }

    /** True only when the shell prepared this display group, even if it owns no camera inputs. */
    static boolean hasPreparedDisplayTarget(int displayTarget, int[] preparedDisplayTargets) {
        if (!CameraDisplayTarget.isValid(displayTarget) || preparedDisplayTargets == null) {
            return false;
        }
        boolean found = false;
        for (int target : preparedDisplayTargets) {
            if (!CameraDisplayTarget.isValid(target) || target == displayTarget && found) {
                return false;
            }
            if (target == displayTarget) found = true;
        }
        return found;
    }

    /** Validates one shell-composed display group, including a legitimate empty group. */
    static boolean isValidOutputGroup(
            int displayTarget, int[] sourceIndexes, int[] outputGenerations) {
        if (!CameraDisplayTarget.isValid(displayTarget) || sourceIndexes == null
                || outputGenerations == null || sourceIndexes.length != outputGenerations.length
                || sourceIndexes.length > 4) return false;
        int previous = 0;
        for (int index = 0; index < sourceIndexes.length; index++) {
            int source = sourceIndexes[index];
            if (source <= previous || source > 4 || outputGenerations[index] <= 0) return false;
            previous = source;
        }
        return true;
    }

    /** Selects one display's real shell outputs; an absent Cluster stays independently empty. */
    static int[] generationsForDisplay(
            int displayTarget, int[] displayTargets, int[] generations) {
        if (!CameraDisplayTarget.isValid(displayTarget)
                || displayTargets == null || generations == null
                || displayTargets.length != generations.length) {
            throw new IllegalArgumentException("reverse display output mapping is invalid");
        }
        int count = 0;
        for (int target : displayTargets) {
            if (!CameraDisplayTarget.isValid(target)) {
                throw new IllegalArgumentException("invalid Reverse output display target");
            }
            if (target == displayTarget) count++;
        }
        if (count > 4) {
            throw new IllegalArgumentException("incomplete Reverse display output group");
        }
        int[] result = new int[count];
        int offset = 0;
        for (int index = 0; index < displayTargets.length; index++) {
            if (displayTargets[index] != displayTarget) continue;
            if (generations[index] <= 0) {
                throw new IllegalArgumentException("invalid Reverse Surface generation");
            }
            result[offset++] = generations[index];
        }
        return result;
    }

    private int[] generationsForTarget(int displayTarget) {
        if (displayTarget == CameraDisplayTarget.TABLET) return generations;
        if (displayTarget == CameraDisplayTarget.CLUSTER) return clusterGenerations;
        return new int[0];
    }

    private void forgetCluster() {
        ClusterFullscreenController cluster = ClusterFullscreenController.of(context);
        if (cluster != null) cluster.remove(this, null);
    }

    private void clearOutputState() {
        forgetCluster();
        steeringAttached = false;
        shownGenerations.clear();
        generations = new int[0];
        clusterGenerations = new int[0];
        preparedDisplayTargets = new int[0];
        outputDisplayTargets = new int[0];
        outputSourceIndexes = new int[0];
        outputGenerations = new int[0];
        outputSurfaces = new Surface[0];
        outputHelperEpoch = 0;
        clusterVisible = false;
    }

    private static void release(Surface[] surfaces) {
        if (surfaces == null) return;
        for (Surface surface : surfaces) if (surface != null) surface.release();
    }

    private static String summary(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }
}
