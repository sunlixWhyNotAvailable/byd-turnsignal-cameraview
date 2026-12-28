package com.byd.extend;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Point;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;

import java.util.Arrays;
import java.util.function.BiConsumer;

final class ShellReverseCameraOverlay implements ReverseCameraCompositionView.Callback {
    private static final String WINDOW_TITLE = "BYD trusted reverse cameras";
    private static final long VISUAL_PRESS_BEFORE_ACTION_MS = 90L;

    private final Context context;
    private final BiConsumer<String, Object[]> eventSink;
    private final int displayTarget;
    private final ReverseVisibilityFence visibilityFence;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private CameraOverlayHost windowless;
    private CameraOverlayHost frontControl;
    private CameraOverlayHost rearControl;
    private View frontControlView;
    private View rearControlView;
    private Throwable selectorAttachFailure;
    private ReverseCameraCompositionView root;
    private BiConsumer<Integer, Integer> modeRequest;
    private float imageAlpha = 1.0f;
    private int requestId;
    private int activeDisplayId = -1;
    private int[] surfaceGenerations = new int[0];
    private int[] legacyAttachedSources;
    private boolean centralFrontSourceEnabled;
    private int completedFrameRequestId;
    private boolean visible;
    private boolean active;
    private boolean closing;
    private boolean blockedRevealReported;
    private boolean widgetVisible;
    private boolean widgetAvailable;
    private boolean frontIntegrationAvailable;
    private long selectorActionGeneration;
    private Runnable pendingSelectorAction;
    private ReverseSteeringSample steeringSample = ReverseSteeringSample.UNKNOWN;
    private boolean rearSteeringShift = true;
    private boolean frontSteeringShift = true;
    private final Runnable steeringExpired = this::applySteering;
    private long[] armedTiming;
    private long submittedNs;
    private long traceRevision;
    private String lastStage;
    private int lastSource;

    ShellReverseCameraOverlay(
            Context context, int displayTarget, ReverseVisibilityFence visibilityFence,
            BiConsumer<String, Object[]> eventSink) {
        if (!CameraDisplayTarget.isValid(displayTarget)) {
            throw new IllegalArgumentException("invalid Reverse display target");
        }
        this.context = context;
        this.displayTarget = displayTarget;
        this.visibilityFence = visibilityFence;
        this.eventSink = eventSink;
    }

    void prepare(CameraShellProtocol.ReverseOverlaySpec spec, long submitted) throws Exception {
        long[] timing = phaseStart();
        // Retain the failed host and its cause; permanent API/access failures must not restart it.
        if (root == null && (frontControl != null || rearControl != null)) {
            CameraOverlayHost retained = frontControl != null ? frontControl : rearControl;
            throw retained.attachFailure("selector_attach_failed", selectorAttachFailure);
        }
        Display display = CameraDisplayTarget.resolve(context, displayTarget);
        if (display == null) {
            throw new IllegalStateException(
                    CameraDisplayTarget.name(displayTarget) + " display unavailable");
        }
        activeDisplayId = display.getDisplayId();
        Point size = new Point();
        display.getRealSize(size);
        spec.validate(size.x, size.y);
        phase("display_validate", spec.requestId, timing);
        centralFrontSourceEnabled = spec.requiresCentralFrontSource();
        widgetVisible = spec.widgetVisible;
        widgetAvailable = spec.widgetVisible;
        frontIntegrationAvailable = spec.frontLeftIntegrated
                || spec.frontRightIntegrated || spec.centralFrontIntegrated;

        if (root != null) {
            // Android 10 collects the producer queues once, when attaching the WMS host.
            if (legacyAttachedSources != null && !Arrays.equals(
                    legacyAttachedSources, ReverseCameraCompositionView.outputSourceIndexesForDisplay(
                            spec.layout, displayTarget, spec.visibilityMask,
                            centralFrontSourceEnabled, spec.centralFrontIntegrated))) {
                quiesce("legacy_outputs_changed");
                throw new CameraShellProtocol.PrepareRestartRequired("legacy_outputs_changed");
            }
            if (!root.dewarpPipelineCompatible(
                    spec.rearDewarp, spec.leftDewarp, spec.rightDewarp,
                    spec.frontLeftDewarp, spec.frontRightDewarp,
                    spec.centralFrontDewarp,
                    spec.frontLeftIntegrated && (spec.widgetVisible || spec.switchByGear),
                    spec.frontRightIntegrated && (spec.widgetVisible || spec.switchByGear),
                    centralFrontSourceEnabled)) {
                quiesce("dewarp_pipeline_changed");
                throw new CameraShellProtocol.PrepareRestartRequired(
                        "dewarp_pipeline_changed");
            } else if (!root.usesPaneGeometry(spec.layout, size.x, size.y)) {
                quiesce("camera_geometry_changed");
                throw new CameraShellProtocol.PrepareRestartRequired(
                        "camera_geometry_changed");
            } else {
                // Capture the compared values once, before quiesce clears the central-front
                // role; otherwise a central-front-only mismatch would lose its diagnostics.
                ReverseCameraCompositionView.PaneBufferMismatch mismatch =
                        root.firstPaneBufferMismatch(
                                spec, size.x, size.y);
                if (mismatch != null) {
                    quiesce("camera_buffer_size_changed");
                    throw new CameraShellProtocol.PrepareRestartRequired(
                            "camera_buffer_size_changed",
                            "source_index", mismatch.sourceIndex,
                            "quality", mismatch.quality,
                            "viewport_width", mismatch.viewportWidth,
                            "viewport_height", mismatch.viewportHeight,
                            "retained_viewport_width", mismatch.retainedViewportWidth,
                            "retained_viewport_height", mismatch.retainedViewportHeight,
                            "pane_width", mismatch.paneWidth,
                            "pane_height", mismatch.paneHeight,
                            "expected_buffer_width", mismatch.expectedBufferWidth,
                            "expected_buffer_height", mismatch.expectedBufferHeight,
                            "actual_buffer_width", mismatch.actualBufferWidth,
                            "actual_buffer_height", mismatch.actualBufferHeight);
                }
            }
        }
        if (requestId != spec.requestId) cancelTrace("superseded");
        requestId = spec.requestId;
        armedTiming = null;
        submittedNs = submitted;
        traceRevision = DiagnosticLogPolicy.revision();
        onReverseStage("prepare_start", 0, 0);
        phase("reuse_checks", requestId, timing);
        rearSteeringShift = spec.rearSteeringShift;
        frontSteeringShift = spec.frontSteeringShift;
        if (spec.rearDirectionGuidelines || spec.frontDirectionGuidelines)
            emit("reverse_guidelines_unavailable", "reason", "guidelines_not_implemented_for_overlay",
                    "request_id", requestId);
        imageAlpha = CameraOverlayHost.alphaForTransparency(spec.transparencyPercent);
        completedFrameRequestId = 0;
        blockedRevealReported = false;
        visible = false;
        if (windowless != null) {
            windowless.setDiagnosticState(requestId, Arrays.toString(surfaceGenerations));
        }
        if (root == null) createWindow(display, size, spec);
        else {
            long[] reuseTiming = phaseStart();
            root.setCallback(this);
            root.applyOverlayConfiguration(spec, centralFrontSourceEnabled);
            phase("apply_configuration", requestId, reuseTiming);
            configureControls(display, size,
                    spec.widgetVisible && spec.layout.targetFor(
                            ReverseCameraLayout.WIDGET_PANE_ID) == displayTarget);
            phase("configure_controls", requestId, reuseTiming);
            windowless.setVisible(false, imageAlpha);
            onReverseStage("window_reused", 0, 0);
            phase("hide_retained_host", requestId, reuseTiming);
        }
        long[] readyTiming = phaseStart();
        active = true;
        steeringSample = ReverseSteeringSample.UNKNOWN;
        applySteering();
        phase("apply_steering", requestId, readyTiming);
        root.setDewarpStatsContext(requestId, surfaceGenerations);
        if (root.surfacesReady()) onReverseSurfacesReady(surfaceGenerations);
        phase("surface_ready_notify", requestId, readyTiming);
        phase("prepare_view", requestId, timing);
        emit("reverse_overlay_prepare", "request_id", requestId,
                "display_target", displayTarget,
                "width", size.x, "height", size.y,
                "rear_dewarp", spec.rearDewarp.enabled,
                "left_dewarp", spec.leftDewarp.enabled,
                "right_dewarp", spec.rightDewarp.enabled,
                "rear_display_mode", spec.layout.rear.displayMode,
                "left_display_mode", spec.layout.rearLeft.displayMode,
                "right_display_mode", spec.layout.rearRight.displayMode,
                "visibility_mask", spec.visibilityMask,
                "widget_visible", spec.widgetVisible,
                "front_left_integrated", spec.frontLeftIntegrated,
                "front_right_integrated", spec.frontRightIntegrated,
                "central_front_integrated", spec.centralFrontIntegrated,
                "central_front_source", centralFrontSourceEnabled);
    }

    SurfaceSnapshot acquireSurfaces(int expectedRequestId) {
        requireRequest(expectedRequestId);
        ReverseCameraCompositionView.SurfaceBundle bundle = root.acquireSurfaces(requestId);
        onReverseSurfacesReady(bundle.generations);
        return new SurfaceSnapshot(
                bundle.requestId, displayTarget, bundle.sourceIndexes,
                bundle.generations, bundle.surfaces);
    }

    void updateSteering(int expectedRequestId, ReverseSteeringSample sample) {
        if (!active || root == null || expectedRequestId != requestId
                || !visibilityFence.permits(expectedRequestId)) return;
        steeringSample = sample;
        applySteering();
    }

    private void applySteering() {
        mainHandler.removeCallbacks(steeringExpired);
        if (!active || root == null) return;
        long now = SystemClock.elapsedRealtime();
        float angle = steeringSample.freshAngle(now);
        root.setSteeringShift(angle, steeringSample.minimumDegrees,
                steeringSample.maximumDegrees, rearSteeringShift, frontSteeringShift);
        if (Float.isFinite(angle)) {
            mainHandler.postDelayed(steeringExpired,
                    Math.max(1L, steeringSample.observedMs + ReverseSteeringSample.MAX_AGE_MS + 1L - now));
        }
    }

    void armFrames(int expectedRequestId, int[] expectedGenerations) {
        requireRequest(expectedRequestId);
        armedTiming = phaseStart();
        root.armFrames(expectedRequestId, expectedGenerations);
        completedFrameRequestId = 0;
        blockedRevealReported = false;
        emit("reverse_overlay_frame", "state", "armed",
                "request_id", requestId,
                "display_target", displayTarget,
                "surface_generations", Arrays.toString(expectedGenerations));
    }

    void setVisible(int expectedRequestId, int[] expectedGenerations, boolean nextVisible) {
        requireRequest(expectedRequestId);
        if (!Arrays.equals(expectedGenerations, surfaceGenerations))
            throw new IllegalStateException("stale reverse Surface generations");
        if (nextVisible) {
            if (!visibilityFence.permits(expectedRequestId)) return;
            if (!root.framesReady(expectedRequestId, expectedGenerations)
                    || completedFrameRequestId != expectedRequestId) {
                if (!blockedRevealReported) {
                    blockedRevealReported = true;
                    emit("reverse_overlay_frame", "state", "reveal_blocked",
                            "request_id", requestId,
                            "display_target", displayTarget,
                            "surface_generations", Arrays.toString(expectedGenerations));
                }
                throw new IllegalStateException("reverse first frames not confirmed");
            }
        }
        try {
            if (!nextVisible) setControlsVisible(false);
            if (!windowless.setVisible(nextVisible, imageAlpha,
                    nextVisible ? () -> visibilityFence.permits(expectedRequestId) : null)) return;
            if (nextVisible && visibilityFence.permits(expectedRequestId)) {
                try {
                    setControlsVisible(true);
                } catch (Throwable controlError) {
                    disableControls("show", controlError);
                }
            }
        } catch (Exception error) {
            throw new IllegalStateException("reverse visibility update failed", error);
        }
        visible = nextVisible;
        if (nextVisible && !(windowless instanceof LegacyCameraOverlayHost))
            onReverseStage("shown", 0, 0);
        emit("reverse_overlay_visibility", "visible", nextVisible,
                "request_id", requestId,
                "display_target", displayTarget,
                "surface_generations", Arrays.toString(expectedGenerations));
    }

    void hideRequest(int expectedRequestId, int[] expectedGenerations) {
        if (!isOpenForRequest(expectedRequestId)) return;
        if (!Arrays.equals(expectedGenerations, surfaceGenerations))
            throw new IllegalStateException("stale reverse hide Surface generations");
        setVisible(expectedRequestId, expectedGenerations, false);
        cancelTrace("hide_request");
    }

    void updateVisuals(int cornerRadiusDp, int transparencyPercent) {
        CameraShellProtocol.validateVisualStyle(cornerRadiusDp, transparencyPercent);
        imageAlpha = CameraOverlayHost.alphaForTransparency(transparencyPercent);
        if (root == null || windowless == null) return;
        root.setCornerRadiusDp(cornerRadiusDp);
        try {
            int expectedRequestId = requestId;
            windowless.setVisible(visible, imageAlpha,
                    visible ? () -> visibilityFence.permits(expectedRequestId) : null);
        } catch (Exception error) {
            throw new IllegalStateException("reverse visual update failed", error);
        }
    }

    /** Applies one persisted pane mask without replacing the Reverse host or input surfaces. */
    void updateVisibility(
            int expectedRequestId, int[] expectedGenerations,
            int visibilityMask, boolean widgetVisible) {
        requireRequest(expectedRequestId);
        if (expectedGenerations == null
                || !Arrays.equals(expectedGenerations, surfaceGenerations)) {
            throw new IllegalStateException("stale reverse Surface generations");
        }
        ReverseCameraLayout.requireVisibilityMask(visibilityMask);
        root.applyVisibility(visibilityMask);
        root.setWidgetVisible(widgetVisible);
        this.widgetVisible = widgetVisible;
        this.widgetAvailable = widgetVisible && frontControl != null && rearControl != null;
        if (!widgetVisible) {
            setControlsVisible(false);
        } else if (visible && visibilityFence.permits(expectedRequestId)) {
            setControlsVisible(true);
        }
        emit("reverse_overlay_visibility_mask", "request_id", requestId,
                "display_target", displayTarget,
                "surface_generations", Arrays.toString(surfaceGenerations),
                "visibility_mask", visibilityMask,
                "widget_visible", widgetVisible);
    }

    void close(String reason) {
        cancelTrace(reason);
        ReverseCameraCompositionView activeRoot = root;
        if (activeRoot == null || !active) return;
        quiesce(reason);
    }

    /** Handles one already-gated steering-button press without reopening or replacing the shell. */
    void setModeRequest(BiConsumer<Integer, Integer> request) { modeRequest = request; }

    ReverseCameraCompositionView rootForMode(int expectedRequestId, int mode) {
        return isOpenForRequest(expectedRequestId)
                && (mode != ReverseSideSelectorView.MODE_FRONT || frontIntegrationAvailable) ? root : null;
    }

    boolean toggleSideMode(int expectedRequestId) {
        requireRequest(expectedRequestId);
        if (!active || !visible || closing
                || !widgetVisible || !widgetAvailable || !frontIntegrationAvailable) return false;
        int next = root.sideMode() == ReverseSideSelectorView.MODE_FRONT
                ? ReverseSideSelectorView.MODE_REAR : ReverseSideSelectorView.MODE_FRONT;
        scheduleSelectorAction(next);
        return true;
    }

    /** Applies an automatic gear-selected mode without requiring the selector widget to exist. */
    void setSideMode(int expectedRequestId, int mode) {
        requireRequest(expectedRequestId);
        if (!active || closing) return;
        if (mode != ReverseSideSelectorView.MODE_REAR
                && mode != ReverseSideSelectorView.MODE_FRONT) {
            throw new IllegalArgumentException("invalid reverse side mode");
        }
        if (mode == ReverseSideSelectorView.MODE_FRONT && !frontIntegrationAvailable) {
            emit("reverse_overlay_selector", "request_id", requestId,
                    "mode", "front", "automatic", true,
                    "state", "blocked", "reason", "front_integration_unavailable");
            return;
        }
        if (root.sideMode() == mode) {
            emit("reverse_overlay_selector", "request_id", requestId,
                    "mode", mode == ReverseSideSelectorView.MODE_FRONT ? "front" : "rear",
                    "automatic", true, "state", "already_selected");
            return;
        }
        if (modeRequest == null) root.setSideMode(mode);
        else modeRequest.accept(requestId, mode);
        emit("reverse_overlay_selector", "request_id", requestId,
                "mode", mode == ReverseSideSelectorView.MODE_FRONT ? "front" : "rear",
                "automatic", true, "state", "changed");
    }

    boolean isOpenForRequest(int expectedRequestId) {
        return root != null && active && !closing && requestId == expectedRequestId;
    }

    void notifySurfacesReadyForAcquire(int expectedRequestId) {
        if (!isOpenForRequest(expectedRequestId) || !root.surfacesReady()) return;
        emit("reverse_overlay_surface", "state", "ready",
                "request_id", requestId,
                "display_target", displayTarget,
                "surface_generations", Arrays.toString(surfaceGenerations));
    }

    private void quiesce(String reason) {
        cancelTrace(reason);
        mainHandler.removeCallbacks(steeringExpired);
        steeringSample = ReverseSteeringSample.UNKNOWN;
        ReverseCameraCompositionView activeRoot = root;
        if (activeRoot == null || !active) return;
        CameraOverlayHost activeHost = windowless;
        activeRoot.setCallback(null);
        closing = true;
        try {
            cancelPendingSelectorAction();
            setControlsVisible(false);
            if (activeHost != null) {
                activeHost.quiesce();
            }
            active = false;
            emit("reverse_overlay_window", "state", "removed", "reason", safe(reason),
                    "reusable", true);
        } catch (Throwable error) {
            emit("reverse_overlay_error", "stage", "remove_window",
                    "error", summary(error));
            closing = false;
            throw new IllegalStateException("reverse window removal failed", error);
        } finally {
            visible = false;
            requestId = 0;
            completedFrameRequestId = 0;
            centralFrontSourceEnabled = false;
            widgetVisible = false;
            widgetAvailable = false;
            frontIntegrationAvailable = false;
            closing = false;
            blockedRevealReported = false;
        }
    }

    boolean isOpen() {
        return root != null && active;
    }

    boolean surfacesReady() {
        return root != null && root.surfacesReady();
    }

    void onClusterDisplayChanged(int displayId, boolean removed) {
        if (displayTarget != CameraDisplayTarget.CLUSTER || !active
                || activeDisplayId != displayId) return;
        try {
            Display current = removed ? null
                    : CameraDisplayTarget.resolve(context, CameraDisplayTarget.CLUSTER);
            if (current == null || current.getDisplayId() != activeDisplayId) {
                throw new IllegalStateException("cluster display unavailable or replaced");
            }
            if (windowless == null) throw new IllegalStateException("cluster host unavailable");
            windowless.ensureClusterAttachment();
        } catch (Throwable error) {
            int failedRequest = requestId;
            close("cluster_destination_unavailable");
            emit("reverse_overlay_display_unavailable",
                    "request_id", failedRequest,
                    "display_target", displayTarget,
                    "display_id", displayId,
                    "error", summary(error));
        }
    }

    @Override
    public void onReverseSurfacesReady(int[] generations) {
        if (root == null) return;
        onReverseStage("surfaces_ready", 0, 0);
        surfaceGenerations = generations.clone();
        if (windowless != null) {
            windowless.setDiagnosticState(requestId, Arrays.toString(surfaceGenerations));
        }
        root.setDewarpStatsContext(requestId, surfaceGenerations);
        emit("reverse_overlay_surface", "state", "ready",
                "request_id", requestId,
                "display_target", displayTarget,
                "surface_generations", Arrays.toString(surfaceGenerations));
    }

    @Override
    public void onReverseFramesReady(int frameRequestId, int[] generations) {
        if (frameRequestId != requestId || !Arrays.equals(generations, surfaceGenerations)) return;
        if (armedTiming != null && DiagnosticLogPolicy.extended()
                && armedTiming[2] == DiagnosticLogPolicy.revision()) {
            emit("reverse_phase_detail", "stage", "first_frames_wait", "request_id", requestId,
                    "display_target", displayTarget,
                    "wait_us", (android.os.SystemClock.elapsedRealtimeNanos() - armedTiming[0]) / 1000);
        }
        armedTiming = null;
        completedFrameRequestId = frameRequestId;
        onReverseStage("frames_ready", 0, 0);
        emit("reverse_overlay_first_frames", "request_id", requestId,
                "display_target", displayTarget,
                "surface_generations", Arrays.toString(generations));
    }

    @Override
    public void onReverseTargetActive(int sourceIndex, int generation, boolean active) {
        emit("reverse_overlay_target", "state", "active",
                "request_id", requestId,
                "display_target", displayTarget,
                "camera_index", sourceIndex,
                "surface_generation", generation,
                "active", active);
    }

    @Override
    public void onReverseFrameGateBlocked(
            int frameRequestId, String reason, int source, int expectedGeneration,
            int actualGeneration) {
        emit("reverse_overlay_frame", "state", "frame_blocked",
                "request_id", frameRequestId, "reason", reason,
                "source", source, "expected_generation", expectedGeneration,
                "actual_generation", actualGeneration);
    }

    @Override
    public void onReverseSurfaceLost(int cameraIndex, int generation) {
        if (cameraIndex == 4 && centralFrontSourceEnabled) {
            emit("reverse_overlay_surface", "state", "optional_destroyed",
                    "request_id", requestId, "display_target", displayTarget,
                    "camera_index", cameraIndex,
                    "surface_generation", generation);
            return;
        }
        visible = false;
        completedFrameRequestId = 0;
        if (!closing && windowless != null && root != null) {
            try {
                setControlsVisible(false);
                windowless.setVisible(false, imageAlpha);
            } catch (Exception error) {
                emit("reverse_overlay_error", "stage", "hide_surface_lost",
                        "request_id", requestId, "error", summary(error));
            }
        }
        emit("reverse_overlay_surface", "state", "destroyed",
                "request_id", requestId, "display_target", displayTarget,
                "camera_index", cameraIndex,
                "surface_generation", generation);
    }

    @Override
    public void onReverseDewarpStats(
            int cameraIndex, CameraDewarpRenderer.Stats stats) {
        if (!DiagnosticLogPolicy.extended()) return;
        int generation = cameraIndex >= 1 && cameraIndex <= surfaceGenerations.length
                ? surfaceGenerations[cameraIndex - 1] : 0;
        if (stats.requestId != requestId || stats.contextGeneration != generation) return;
        emit("camera_dewarp_stats",
                CameraDewarpStatsEvent.shellReverse(cameraIndex, stats));
    }

    @Override
    public void onReverseDewarpEvent(
            int cameraIndex, CameraDewarpRenderer.Event event) {
        int generation = cameraIndex >= 1 && cameraIndex <= surfaceGenerations.length
                ? surfaceGenerations[cameraIndex - 1] : 0;
        emit(event.kind,
                "camera_owner", CameraHelperMain.CAMERA_OWNER_REVERSE,
                "camera_index", cameraIndex,
                "request_id", requestId,
                "surface_generation", generation,
                "lens", event.lens,
                "enabled", event.enabled,
                "fov_degrees", event.fovDegrees,
                "projection", CameraDewarpConfig.projectionLabel(event.projection),
                "strength_selected", event.selectedStrength, "strength_effective", event.effectiveStrength,
                "horizontal_fov_precise", event.horizontalFov, "diagonal_fov", event.diagonalFov,
                "mesh_vertices", event.vertexCount,
                "generation_ms", event.generationMs,
                "error", event.error);
        if (CameraDewarpRenderer.isFatalEventKind(event.kind)) {
            hideFailedRenderer();
            emit("reverse_overlay_error", "stage", event.kind,
                    "request_id", requestId,
                    "camera_index", cameraIndex,
                    "surface_generation", generation,
                    "error", event.error);
        }
    }

    private void hideFailedRenderer() {
        visible = false;
        completedFrameRequestId = 0;
        if (root == null || windowless == null) return;
        try {
            setControlsVisible(false);
            windowless.setVisible(false, imageAlpha);
        } catch (Throwable error) {
            emit("reverse_overlay_error", "stage", "hide_failed_renderer",
                    "request_id", requestId, "error", summary(error));
        }
    }

    private void createWindow(
            Display display, Point size, CameraShellProtocol.ReverseOverlaySpec spec)
            throws Exception {
        long[] timing = phaseStart();
        Context windowContext = context.createDisplayContext(display);

        ReverseCameraCompositionView nextRoot = new ReverseCameraCompositionView(windowContext,
                CameraShellMain.usesSelectorOutlines() ? CameraShellMain::initializeSystemFontsForShell : null);
        nextRoot.setDisplayTarget(displayTarget);
        nextRoot.setCallback(this);
        nextRoot.setDewarpPipelineRequirements(
                spec.rearDewarp, spec.leftDewarp, spec.rightDewarp,
                spec.frontLeftDewarp, spec.frontRightDewarp,
                spec.centralFrontDewarp,
                spec.frontLeftIntegrated && (spec.widgetVisible || spec.switchByGear),
                spec.frontRightIntegrated && (spec.widgetVisible || spec.switchByGear),
                centralFrontSourceEnabled);
        nextRoot.applyOverlayConfiguration(spec, centralFrontSourceEnabled);
        nextRoot.setPaneBoundedBuffers(size.x, size.y, spec);
        root = nextRoot;
        phase("construct_configure_buffers", requestId, timing);
        CameraOverlayHost nextHost = CameraOverlayHost.create(
                windowContext, display, CameraOverlayHost.REVERSE_LAYER,
                "reverse", -1, eventSink);
        windowless = nextHost;
        nextHost.setDiagnosticState(requestId, Arrays.toString(surfaceGenerations));
        try {
            nextHost.attach(nextRoot, size.x, size.y, 0, 0, WINDOW_TITLE);
            legacyAttachedSources = nextHost instanceof LegacyCameraOverlayHost
                    ? nextRoot.previewSourceIndexes() : null;
            onReverseStage("window_attached", 0, 0);
            phase("windowless_attach_layout", requestId, timing);
            configureControls(display, size,
                    spec.widgetVisible && spec.layout.targetFor(
                            ReverseCameraLayout.WIDGET_PANE_ID) == displayTarget);
            phase("selector_controls", requestId, timing);
        } catch (Throwable error) {
            releaseControlsQuietly();
            windowless = null;
            root = null;
            try {
                nextHost.quiesce();
            } catch (Throwable cleanup) { error.addSuppressed(cleanup); }
            cancelTrace("reverse_attach_failed");
            throw nextHost.attachFailure("reverse_attach_failed", error);
        }
        emit("reverse_overlay_window", "state", "added",
                "request_id", requestId, "display_target", displayTarget,
                "width", size.x, "height", size.y,
                "layer", nextHost.layer(), "alpha", 0.0f,
                "trusted_api", nextHost.trustedApi(),
                "transparency_percent", spec.transparencyPercent);
    }

    @Override public void onReverseStage(String stage, int sourceIndex, int generation) {
        if (submittedNs == 0 || !DiagnosticLogPolicy.extended()
                || traceRevision != DiagnosticLogPolicy.revision()) return;
        if ("first_frame".equals(stage) && armedTiming == null) return;
        emit("reverse_phase_detail", "request_id", requestId, "stage", stage,
                "source_index", sourceIndex, "generation", generation,
                "elapsed_us", (SystemClock.elapsedRealtimeNanos() - submittedNs) / 1000);
        lastStage = stage;
        lastSource = sourceIndex;
        if ("shown".equals(stage)) submittedNs = 0;
    }

    private void cancelTrace(String reason) {
        if (submittedNs != 0 && DiagnosticLogPolicy.extended()
                && traceRevision == DiagnosticLogPolicy.revision()) {
            emit("reverse_phase_detail", "request_id", requestId, "stage", "cancelled",
                    "last_stage", lastStage, "source_index", lastSource, "reason", safe(reason),
                    "elapsed_us", (SystemClock.elapsedRealtimeNanos() - submittedNs) / 1000);
        }
        submittedNs = 0;
    }

    private static long[] phaseStart() {
        return DiagnosticLogPolicy.extended() ? new long[]{android.os.SystemClock.elapsedRealtimeNanos(),
                android.os.Debug.threadCpuTimeNanos(), DiagnosticLogPolicy.revision()} : null;
    }

    private void phase(String stage, int request, long[] start) {
        if (start == null || !DiagnosticLogPolicy.extended() || start[2] != DiagnosticLogPolicy.revision()) return;
        long now = android.os.SystemClock.elapsedRealtimeNanos(), cpu = android.os.Debug.threadCpuTimeNanos();
        emit("reverse_phase_detail", "stage", stage, "request_id", request, "display_target", displayTarget,
                "run_us", (now - start[0]) / 1000, "cpu_us", (cpu - start[1]) / 1000);
        start[0] = android.os.SystemClock.elapsedRealtimeNanos();
        start[1] = android.os.Debug.threadCpuTimeNanos();
    }

    private void configureControls(Display display, Point size, boolean enabled)
            throws Exception {
        if (root == null) return;
        widgetAvailable = enabled;
        root.setWidgetAvailable(enabled);
        if (!enabled) {
            setControlsVisible(false);
            return;
        }
        if (frontControl != null && rearControl != null) {
            root.labelSelectorControl(frontControlView, ReverseSideSelectorView.MODE_FRONT);
            root.labelSelectorControl(rearControlView, ReverseSideSelectorView.MODE_REAR);
            long[] timing = phaseStart();
            try {
                ReverseCameraLayout.PixelRect frontBounds = root.selectorButtonBounds(
                        ReverseSideSelectorView.MODE_FRONT, size.x, size.y);
                ReverseCameraLayout.PixelRect rearBounds = root.selectorButtonBounds(
                        ReverseSideSelectorView.MODE_REAR, size.x, size.y);
                phase("selector_bounds", requestId, timing);
                frontControl.setPosition(frontBounds.left, frontBounds.top);
                phase("selector_front_position", requestId, timing);
                rearControl.setPosition(rearBounds.left, rearBounds.top);
                phase("selector_rear_position", requestId, timing);
            } catch (Throwable error) {
                emit("reverse_overlay_error", "stage", "selector_reposition",
                        "request_id", requestId, "error", StockAvmShellProtocol.diagnostic(error));
            }
            return;
        }
        Context windowContext = context.createDisplayContext(display);
        CameraOverlayHost nextFront = null;
        CameraOverlayHost nextRear = null;
        try {
            ReverseCameraLayout.PixelRect frontBounds = root.selectorButtonBounds(
                    ReverseSideSelectorView.MODE_FRONT, size.x, size.y);
            ReverseCameraLayout.PixelRect rearBounds = root.selectorButtonBounds(
                    ReverseSideSelectorView.MODE_REAR, size.x, size.y);
            nextFront = createControlHost(
                    windowContext, display, frontBounds,
                    ReverseSideSelectorView.MODE_FRONT, "BYD reverse front selector");
            frontControl = nextFront;
            nextRear = createControlHost(
                    windowContext, display, rearBounds,
                    ReverseSideSelectorView.MODE_REAR, "BYD reverse rear selector");
            rearControl = nextRear;
        } catch (Throwable error) {
            quiesceHost(nextFront);
            quiesceHost(nextRear);
            emit("reverse_overlay_error", "stage", "selector_attach",
                    "request_id", requestId, "error", summary(error));
            selectorAttachFailure = error;
            throw windowless.attachFailure("selector_attach_failed", error);
        }
    }

    private CameraOverlayHost createControlHost(
            Context windowContext, Display display, ReverseCameraLayout.PixelRect bounds,
            int mode, String title) throws Exception {
        View button = new View(windowContext);
        button.setBackgroundColor(Color.TRANSPARENT);
        button.setClickable(true);
        button.setSoundEffectsEnabled(false);
        root.labelSelectorControl(button, mode);
        button.setOnTouchListener((view, event) -> {
            ReverseCameraCompositionView currentRoot = root;
            if (currentRoot != null) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    cancelPendingSelectorAction();
                    currentRoot.setSelectorPressed(mode, true);
                } else if (action == MotionEvent.ACTION_CANCEL) {
                    cancelPendingSelectorAction();
                    currentRoot.setSelectorPressed(mode, false);
                } else if (action == MotionEvent.ACTION_UP) {
                    // Android may suppress the click after a drag-out; only OnClick re-latches it.
                    currentRoot.setSelectorPressed(mode, false);
                }
            }
            return false;
        });
        button.setOnClickListener(view -> {
            if (root == null) return;
            scheduleSelectorAction(mode);
        });
        CameraOverlayHost host = CameraOverlayHost.create(
                windowContext, display, CameraOverlayHost.REVERSE_CONTROL_LAYER,
                "reverse_selector", mode, eventSink);
        host.setDiagnosticState(requestId, Arrays.toString(surfaceGenerations));
        try {
            host.attach(button, bounds.width, bounds.height, bounds.left, bounds.top,
                    title, true, true);
        } catch (Throwable failure) {
            throw host.attachFailure("selector_attach_failed", failure);
        }
        if (mode == ReverseSideSelectorView.MODE_FRONT) frontControlView = button;
        else rearControlView = button;
        return host;
    }

    private void setControlsVisible(boolean nextVisible) {
        if (!nextVisible && root != null) {
            cancelPendingSelectorAction();
            root.setSelectorPressed(ReverseSideSelectorView.MODE_FRONT, false);
            root.setSelectorPressed(ReverseSideSelectorView.MODE_REAR, false);
        }
        if (frontControl == null || rearControl == null) return;
        try {
            frontControl.setStrictVisible(nextVisible, 1.0f);
            rearControl.setStrictVisible(nextVisible, 1.0f);
        } catch (Throwable error) {
            disableControls(nextVisible ? "show" : "hide", error);
        }
    }

    private void disableControls(String stage, Throwable error) {
        // Only the display owning WIDGET_PANE_ID has controls for this request.
        boolean lostFront = "show".equals(stage) && widgetAvailable && widgetVisible
                && isOpenForRequest(requestId) && visibilityFence.permits(requestId)
                && root.sideMode() == ReverseSideSelectorView.MODE_FRONT;
        widgetAvailable = false;
        if (root != null) root.setWidgetAvailable(false);
        releaseControlsQuietly();
        emit("reverse_overlay_error", "stage", "selector_" + stage,
                "request_id", requestId, "lost_front_selector", lostFront, "error", summary(error));
    }

    private void scheduleSelectorAction(int mode) {
        cancelPendingSelectorAction();
        ReverseCameraCompositionView currentRoot = root;
        if (currentRoot == null || !active || closing) return;
        // Dispatch the actual selector change immediately.  Only the visual press state is held
        // for the BYD-HUD 90 ms feedback window; cancellation/hide still clears it below.
        if (modeRequest == null) currentRoot.setSideMode(mode);
        else modeRequest.accept(requestId, mode);
        emit("reverse_overlay_selector", "request_id", requestId,
                "display_target", displayTarget,
                "mode", mode == ReverseSideSelectorView.MODE_FRONT ? "front" : "rear");
        currentRoot.setSelectorPressed(mode, true);
        final long generation = ++selectorActionGeneration;
        pendingSelectorAction = () -> {
            if (generation != selectorActionGeneration || root == null || !active || closing) return;
            pendingSelectorAction = null;
            root.setSelectorPressed(mode, false);
        };
        mainHandler.postDelayed(pendingSelectorAction, VISUAL_PRESS_BEFORE_ACTION_MS);
    }

    private void cancelPendingSelectorAction() {
        ++selectorActionGeneration;
        if (pendingSelectorAction != null) mainHandler.removeCallbacks(pendingSelectorAction);
        pendingSelectorAction = null;
        if (root != null) {
            root.setSelectorPressed(ReverseSideSelectorView.MODE_FRONT, false);
            root.setSelectorPressed(ReverseSideSelectorView.MODE_REAR, false);
            root.cancelPendingSelectorPress();
        }
    }

    private void releaseControls() {
        cancelPendingSelectorAction();
        CameraOverlayHost activeFront = frontControl;
        CameraOverlayHost activeRear = rearControl;
        quiesceHost(activeFront);
        quiesceHost(activeRear);
    }

    private void releaseControlsQuietly() {
        releaseControls();
    }

    private void quiesceHost(CameraOverlayHost host) {
        if (host == null) return;
        try {
            host.setStrictVisible(false, 1.0f);
        } catch (Throwable ignored) {}
        try {
            host.quiesce();
        } catch (Throwable error) {
            emit("reverse_overlay_error", "stage", "selector_quiesce",
                    "request_id", requestId, "error", summary(error));
        }
    }

    private void requireRequest(int expectedRequestId) {
        if (root == null || expectedRequestId <= 0 || expectedRequestId != requestId) {
            throw new IllegalStateException("stale reverse overlay request");
        }
    }

    private void emit(String kind, Object... fields) {
        for (int index = 0; index + 1 < fields.length; index += 2) {
            if ("display_target".equals(String.valueOf(fields[index]))) {
                eventSink.accept(kind, fields);
                return;
            }
        }
        Object[] targeted = Arrays.copyOf(fields, fields.length + 2);
        targeted[fields.length] = "display_target";
        targeted[fields.length + 1] = displayTarget;
        eventSink.accept(kind, targeted);
    }

    private static String safe(String reason) {
        return reason == null || reason.isEmpty() ? "unknown" : reason;
    }

    private static String summary(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    static final class SurfaceSnapshot {
        final int requestId;
        final int displayTarget;
        final int[] sourceIndexes;
        final int[] generations;
        final Surface[] surfaces;

        SurfaceSnapshot(
                int requestId, int displayTarget, int[] sourceIndexes,
                int[] generations, Surface[] surfaces) {
            this.requestId = requestId;
            this.displayTarget = displayTarget;
            this.sourceIndexes = sourceIndexes;
            this.generations = generations;
            this.surfaces = surfaces;
        }
    }
}
