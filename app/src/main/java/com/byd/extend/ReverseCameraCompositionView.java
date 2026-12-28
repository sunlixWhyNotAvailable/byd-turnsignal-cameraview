package com.byd.extend;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;

import java.util.Arrays;
import java.util.List;

final class ReverseCameraCompositionView extends FrameLayout {
    private static final String TAG = "ReverseCameraView";
    static final int SOURCE_WIDTH = 1920;
    static final int SOURCE_HEIGHT = 1300;
    private static final int DEFAULT_CORNER_RADIUS_DP = 8;

    static void collectConfiguredMeshRequests(Context context,
            android.content.SharedPreferences settings,
            List<CameraMeshCache.Request> requests) {
        if (context == null || settings == null || requests == null)
            throw new IllegalArgumentException("mesh preparation inputs are required");
        CameraShellProtocol.ReverseOverlaySpec spec =
                ReverseCameraController.buildOverlaySpec(context, settings, 1);
        ReverseCameraLayout frontLayout = withCentralAndSideCalibration(
                spec.layout, spec.frontLayout);
        ReverseCameraLayout frontRawLayout = withCentralAndSideCalibration(
                spec.rawFallbackLayout, spec.frontRawFallbackLayout);
        appendMeshRequest(context, requests, spec.layout, spec.rawFallbackLayout,
                spec.rearDewarp, ReverseCameraLayout.REAR_CAMERA_INDEX,
                spec.bufferQuality);
        appendMeshRequest(context, requests, spec.layout, spec.rawFallbackLayout,
                spec.leftDewarp, ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX,
                spec.bufferQuality);
        appendMeshRequest(context, requests, spec.layout, spec.rawFallbackLayout,
                spec.rightDewarp, ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX,
                spec.bufferQuality);
        if (spec.frontLeftIntegrated) {
            appendMeshRequest(context, requests, frontLayout,
                    frontRawLayout, spec.frontLeftDewarp,
                    ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX, spec.bufferQuality);
        }
        if (spec.frontRightIntegrated) {
            appendMeshRequest(context, requests, frontLayout,
                    frontRawLayout, spec.frontRightDewarp,
                    ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX, spec.bufferQuality);
        }
        if (spec.centralFrontIntegrated) {
            appendMeshRequest(context, requests, frontLayout,
                    frontRawLayout, spec.centralFrontDewarp,
                    ReverseCameraLayout.REAR_CAMERA_INDEX, spec.bufferQuality);
        }
    }

    private static void appendMeshRequest(Context context,
            List<CameraMeshCache.Request> requests,
            ReverseCameraLayout layout, ReverseCameraLayout rawLayout,
            CameraDewarpConfig config, int cameraIndex, int quality) {
        int target = layout.targetFor(cameraIndex);
        Display display = CameraDisplayTarget.resolve(context, target);
        if (display == null) return;
        DisplayMetrics metrics = new DisplayMetrics();
        display.getRealMetrics(metrics);
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return;
        ReverseCameraLayout.PixelRect pane = ReverseCameraLayout.project(
                layout.rectFor(cameraIndex, target), metrics.widthPixels, metrics.heightPixels);
        if (pane.width <= 0 || pane.height <= 0) return;
        ReverseCameraLayout.Rect rawCrop = rawLayout.pane(cameraIndex).sourceCrop;
        DirectCameraCrop crop = outputCrop(layout, rawLayout, config, cameraIndex);
        ReverseCameraLayout.Pane calibrated = layout.pane(cameraIndex);
        int sourceIndex = cameraIndex == ReverseCameraLayout.REAR_CAMERA_INDEX
                && config.lens == CameraDewarpConfig.LENS_FRONT ? 4 : cameraIndex;
        ReverseCameraLayout.PixelRect fitted = fittedTextureBounds(
                config.enabled ? calibrated.sourceCrop : rawCrop,
                pane.width, pane.height, calibrated.rotationDegrees, calibrated.displayMode, sourceIndex);
        int[] size = BlindSpotCameraView.paneBoundedBufferSize(
                fitted.width, fitted.height, quality, crop,
                PanoramaViewSizes.width(sourceIndex), PanoramaViewSizes.height(sourceIndex));
        if (size[0] <= 0 || size[1] <= 0) return;
        CameraMeshCache.Request request = CameraMeshPreparation.request(
                config, rawCrop.left, rawCrop.top, rawCrop.width, rawCrop.height,
                size[0], size[1]);
        if (request != null) requests.add(request);
    }

    static DirectCameraCrop outputCrop(ReverseCameraLayout layout, ReverseCameraLayout raw,
            CameraDewarpConfig config, int cameraIndex) {
        ReverseCameraLayout.Pane pane = layout.pane(cameraIndex);
        ReverseCameraLayout.Rect crop = config.enabled ? pane.sourceCrop : raw.pane(cameraIndex).sourceCrop;
        return DirectCameraCrop.requireUiGeometry(crop.left, crop.top, crop.width, crop.height,
                pane.rotationDegrees, cameraRotationMode(pane.displayMode));
    }

    private static int cameraRotationMode(int displayMode) {
        return displayMode == ReverseCameraLayout.DISPLAY_MODE_FILL ? CameraRotation.MODE_FILL
                : displayMode == ReverseCameraLayout.DISPLAY_MODE_STRETCH
                ? CameraRotation.MODE_ALIGNED : CameraRotation.MODE_FIT;
    }

    /** Resolves the same configured/raw crop and transient steering shift as a live pane. */
    static ReverseCameraLayout.Rect effectiveSourceCrop(
            ReverseCameraLayout calibrated, ReverseCameraLayout rawFallback,
            CameraDewarpConfig config, int cameraIndex, boolean rawFallbackActive,
            boolean steeringShiftEnabled, float steeringAngleDegrees,
            float steeringMinimumDegrees, float steeringMaximumDegrees) {
        ReverseCameraLayout.Pane value = calibrated.pane(cameraIndex);
        ReverseCameraLayout.Rect rawCrop = rawFallback.pane(cameraIndex).sourceCrop;
        ReverseCameraLayout.Rect sourceCrop = config.enabled && !rawFallbackActive
                ? value.sourceCrop : rawCrop;
        return steeringShiftEnabled
                ? ReverseSteeringShift.apply(sourceCrop, steeringAngleDegrees,
                        steeringMinimumDegrees, steeringMaximumDegrees,
                        value.mirrorHorizontally)
                : sourceCrop;
    }

    /** Returns the real TextureView bounds selected by the live pane transform. */
    static ReverseCameraLayout.PixelRect fittedTextureBounds(
            ReverseCameraLayout.Rect sourceCrop, int targetWidth, int targetHeight,
            int rotationDegrees, int displayMode) {
        return fittedTextureBounds(sourceCrop, targetWidth, targetHeight, rotationDegrees, displayMode, -1);
    }

    private static ReverseCameraLayout.PixelRect fittedTextureBounds(ReverseCameraLayout.Rect sourceCrop,
            int targetWidth, int targetHeight, int rotationDegrees, int displayMode, int index) {
        int mode = ReverseCameraLayout.normalizeDisplayMode(displayMode);
        return mode == ReverseCameraLayout.DISPLAY_MODE_FIT
                ? ReverseCameraLayout.fitSourceCrop(sourceCrop, targetWidth, targetHeight,
                        PanoramaViewSizes.width(index), PanoramaViewSizes.height(index), CameraRotation.clamp(rotationDegrees))
                : new ReverseCameraLayout.PixelRect(0, 0, targetWidth, targetHeight);
    }

    interface Callback {
        default void onReverseStage(String stage, int sourceIndex, int generation) {}
        void onReverseSurfacesReady(int[] generations);
        void onReverseFramesReady(int requestId, int[] generations);
        void onReverseSurfaceLost(int cameraIndex, int generation);
        default void onReverseOutputSetChanged(int displayTarget, int[] sourceIndexes) {}
        default void onReverseFrameGateBlocked(
                int requestId, String reason, int source, int expectedGeneration,
                int actualGeneration) {}
        default void onReverseDewarpStats(
                int cameraIndex, CameraDewarpRenderer.Stats stats) {}
        default void onReverseDewarpEvent(
                int cameraIndex, CameraDewarpRenderer.Event event) {}
        /** Reports the transient RAW fallback for a live pane without changing preferences. */
        default void onReverseDewarpFallbackChanged(
                int cameraIndex, boolean frontSource, boolean active) {}
        /** Requests the existing persistent fan-out target to pause/resume. */
        default void onReverseTargetActive(
                int sourceIndex, int generation, boolean active) {}
    }

    private final View backgroundPane;
    private final ReverseSideSelectorView sideSelector;
    private String selectorLanguage;
    private final PaneView[] panes = new PaneView[3];
    private PaneView centralFrontPane;
    private TextureView previewBase;
    private View previewBaseCover;
    private Surface previewBaseSurface;
    private StockAvmOutput previewBaseOutput;
    private final BlindSpotCameraView.InputGeneration previewBaseInputGeneration =
            new BlindSpotCameraView.InputGeneration();
    private int previewBaseGeneration;
    private int previewBaseViewportWidth;
    private int previewBaseViewportHeight;
    private boolean previewBaseAwaitingLayout = true;
    private boolean previewBaseGeometryReady;
    private Callback callback;
    private ReverseCameraLayout model = ReverseCameraLayout.defaults();
    private ReverseCameraLayout rawFallbackModel = ReverseCameraLayout.defaults();
    private ReverseCameraLayout frontModel = ReverseCameraLayout.defaults();
    private ReverseCameraLayout frontRawFallbackModel = ReverseCameraLayout.defaults();
    private CameraDewarpConfig rearDewarp = CameraDewarpConfig.disabled(
            CameraDewarpConfig.LENS_REAR);
    private CameraDewarpConfig leftDewarp = CameraDewarpConfig.disabled(
            CameraDewarpConfig.LENS_LEFT);
    private CameraDewarpConfig rightDewarp = CameraDewarpConfig.disabled(
            CameraDewarpConfig.LENS_RIGHT);
    private CameraDewarpConfig frontLeftDewarp = CameraDewarpConfig.disabled(
            CameraDewarpConfig.LENS_LEFT);
    private CameraDewarpConfig frontRightDewarp = CameraDewarpConfig.disabled(
            CameraDewarpConfig.LENS_RIGHT);
    private CameraDewarpConfig centralFrontDewarp = CameraDewarpConfig.disabled(
            CameraDewarpConfig.LENS_FRONT);
    private boolean frontLeftIntegrated;
    private boolean frontRightIntegrated;
    private boolean centralFrontIntegrated;
    private boolean centralFrontSourceEnabled;
    private boolean centralFrontFrameReady;
    private boolean centralFrontDiscardNextFrame;
    private boolean centralFrontSurfaceRecoveryPending;
    private boolean centralFrontDisplayed;
    private float steeringAngleDegrees = Float.NaN;
    private float steeringMinimumDegrees = Float.NaN;
    private float steeringMaximumDegrees = Float.NaN;
    private boolean rearSteeringShiftEnabled;
    private boolean frontSteeringShiftEnabled;
    private boolean widgetVisible;
    private boolean widgetAvailable = true;
    private int sideMode = ReverseSideSelectorView.MODE_REAR;
    private Handover handover;
    private int cornerRadiusDp = DEFAULT_CORNER_RADIUS_DP;
    private final FrameBarrier frameBarrier = new FrameBarrier();
    private int paneBufferViewportWidth;
    private int paneBufferViewportHeight;
    private int automaticBufferQuality = CameraBufferQuality.ORIGINAL;
    private int visibilityMask = ReverseCameraLayout.VISIBILITY_ALL;
    private int displayTarget = CameraDisplayTarget.TABLET;
    private boolean forceDewarpPipeline;
    private boolean fusedOutput = true;
    private int[] borderDp = new int[CameraShellProtocol.ReverseOverlaySpec.BORDER_COUNT];
    private int[] borderArgb = defaultBorderColors();

    private long baseSourceSize;
    private final Runnable baseSizeChanged = () -> post(() -> {
        long size = PanoramaViewSizes.measured(0);
        if (baseSourceSize == size) return;
        baseSourceSize = size;
        previewBaseGeometryReady = false;
        ensurePreviewBaseGeometry();
    });

    ReverseCameraCompositionView(Context context) {
        this(context, null);
    }

    ReverseCameraCompositionView(Context context, ReverseSideSelectorView.ShellFontLoader shellFonts) {
        super(context);
        PanoramaViewSizes.listen(baseSizeChanged);
        setBackgroundColor(Color.TRANSPARENT);
        setClipChildren(true);
        backgroundPane = new DirectCameraBackdrop(context);
        backgroundPane.setBackgroundColor(Color.BLACK);
        addView(backgroundPane, new FrameLayout.LayoutParams(1, 1));
        panes[0] = addPane(ReverseCameraLayout.REAR_CAMERA_INDEX);
        panes[1] = addPane(ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX);
        panes[2] = addPane(ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX);
        sideSelector = new ReverseSideSelectorView(context, shellFonts);
        sideSelector.setListener(this::setSideMode);
        addView(sideSelector, new FrameLayout.LayoutParams(1, 1));
        sideSelector.setZ(5.0f);
        addOnLayoutChangeListener((view, left, top, right, bottom,
                oldLeft, oldTop, oldRight, oldBottom) -> {
            if (left != oldLeft || top != oldTop
                    || right != oldRight || bottom != oldBottom) applyModel();
        });
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        int width = getMeasuredWidth();
        int height = getMeasuredHeight();
        if (width <= 0 || height <= 0) return;
        applyModel(width, height);
        // applyModel updates the projected child LayoutParams.  Measure once more so
        // SurfaceTexture children are created with those bounds instead of the 1x1
        // constructor placeholders.
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    @Override
    protected void onLayout(
            boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (displayTarget == CameraDisplayTarget.TABLET) previewBaseAwaitingLayout = false;
        ensurePreviewBaseGeometry();
        // Frames can become ready while the first native measure still has 1x1
        // children.  Re-check after every layout pass; FrameBarrier keeps the
        // pending readiness one-shot and no request/re-arm is performed here.
        maybeReportFrames();
    }

    void setCallback(Callback value) {
        if (value == null && handover != null) handover.abandon(true);
        callback = value;
    }

    void setDisplayTarget(int value) {
        if (!CameraDisplayTarget.isValid(value)) {
            throw new IllegalArgumentException("invalid Reverse display target");
        }
        if (displayTarget == value) return;
        int[] previousSources = outputSourceIndexes();
        displayTarget = value;
        if (value == CameraDisplayTarget.TABLET) {
            previewBaseAwaitingLayout = true;
            previewBaseGeometryReady = false;
            previewBaseViewportWidth = 0;
            previewBaseViewportHeight = 0;
            if (previewBase != null) previewBase.requestLayout();
        }
        applyModel();
        if (Arrays.equals(previousSources, outputSourceIndexes())) {
            clearFrames();
            notifySurfacesReady();
        } else {
            finishOutputSetUpdate(previousSources);
        }
    }

    int displayTarget() {
        return displayTarget;
    }

    int[] previewSourceIndexes() {
        return outputSourceIndexes().clone();
    }

    boolean previewBaseRequired() {
        return previewBase != null && displayTarget == CameraDisplayTarget.TABLET;
    }

    static boolean shouldAttachPreviewBase(int displayTarget, int directSourceCount) {
        return displayTarget == CameraDisplayTarget.TABLET;
    }

    void enablePreviewBase() {
        if (previewBase != null) return;
        previewBase = new TextureView(getContext());
        previewBase.setOpaque(true);
        previewBase.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(
                    SurfaceTexture texture, int width, int height) {
                if (displayTarget == CameraDisplayTarget.TABLET) ensurePreviewBaseGeometry();
            }

            @Override
            public void onSurfaceTextureSizeChanged(
                    SurfaceTexture texture, int width, int height) {
                if (displayTarget == CameraDisplayTarget.TABLET) ensurePreviewBaseGeometry();
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
                int lostGeneration = previewBaseGeneration;
                boolean required = previewBaseRequired();
                if (previewBaseOutput != null) previewBaseOutput.retire();
                previewBaseOutput = null;
                previewBaseSurface = null;
                previewBaseViewportWidth = 0;
                previewBaseViewportHeight = 0;
                previewBaseGeometryReady = false;
                if (required) {
                    clearFrames();
                    if (callback != null) {
                        callback.onReverseSurfaceLost(0, lostGeneration);
                    }
                }
                return !StockAvmOutput.retainOnDestroy(texture);
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture texture) {
                if (previewBaseRequired()) {
                    acceptFrame(
                            FrameBarrier.SOURCE_BASE, previewBaseInputGeneration.frame());
                }
            }
        });
        addView(previewBase, 0, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        previewBaseCover = new View(getContext());
        previewBaseCover.setBackgroundColor(Color.BLACK);
        addView(previewBaseCover, 1, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        previewBase.setZ(-2.0f);
        previewBaseCover.setZ(-1.0f);
        notifySurfacesReady();
    }

    void setCornerRadiusDp(int value) {
        cornerRadiusDp = Math.max(0, Math.min(48, value));
        for (PaneView pane : panes) pane.setCornerRadiusDp(cornerRadiusDp);
        if (centralFrontPane != null) centralFrontPane.setCornerRadiusDp(cornerRadiusDp);
        applyBorders();
    }

    void setBorders(int[] widthsDp, int[] colorsArgb) {
        int count = CameraShellProtocol.ReverseOverlaySpec.BORDER_COUNT;
        if (widthsDp == null || colorsArgb == null
                || widthsDp.length != count || colorsArgb.length != count) {
            throw new IllegalArgumentException("reverse borders required");
        }
        for (int index = 0; index < count; index++) {
            CameraShellProtocol.validateBorder(widthsDp[index], colorsArgb[index]);
        }
        borderDp = widthsDp.clone();
        borderArgb = colorsArgb.clone();
        applyBorders();
    }

    void setForceDewarpPipeline(boolean value) {
        forceDewarpPipeline = value;
        for (PaneView pane : panes) pane.texture.setForceDewarpPipeline(value);
        if (centralFrontPane != null) {
            centralFrontPane.texture.setForceDewarpPipeline(value);
        }
    }

    void setFusedOutput(boolean value) {
        fusedOutput = value;
        for (PaneView pane : panes) pane.texture.setFusedOutput(value);
        if (centralFrontPane != null) centralFrontPane.texture.setFusedOutput(value);
    }

    void setDewarpPipelineRequirements(
            CameraDewarpConfig rear, CameraDewarpConfig left, CameraDewarpConfig right,
            CameraDewarpConfig frontLeft, CameraDewarpConfig frontRight,
            boolean integrateFrontLeft, boolean integrateFrontRight) {
        setDewarpPipelineRequirements(rear, left, right, frontLeft, frontRight,
                CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_FRONT),
                integrateFrontLeft, integrateFrontRight, false);
    }

    void setDewarpPipelineRequirements(
            CameraDewarpConfig rear, CameraDewarpConfig left, CameraDewarpConfig right,
            CameraDewarpConfig frontLeft, CameraDewarpConfig frontRight,
            CameraDewarpConfig nextCentralFrontDewarp,
            boolean integrateFrontLeft, boolean integrateFrontRight,
            boolean centralFrontSource) {
        if (centralFrontSource) ensureCentralFrontPane();
        panes[0].texture.setForceDewarpPipeline(rear.usesGpu());
        panes[1].texture.setForceDewarpPipeline(
                left.usesGpu() || (integrateFrontLeft && frontLeft.usesGpu()));
        panes[2].texture.setForceDewarpPipeline(
                right.usesGpu() || (integrateFrontRight && frontRight.usesGpu()));
        if (centralFrontPane != null) {
            centralFrontPane.texture.setForceDewarpPipeline(
                    forceDewarpPipeline || (nextCentralFrontDewarp != null
                            && nextCentralFrontDewarp.usesGpu()));
        }
    }

    void setAutomaticBufferQuality(int quality) {
        CameraBufferQuality.scalePercent(quality);
        automaticBufferQuality = quality;
        for (PaneView pane : panes) pane.texture.setAutomaticBufferQuality(quality);
        if (centralFrontPane != null) {
            centralFrontPane.texture.setAutomaticBufferQuality(quality);
        }
    }

    private boolean applyingOverlayConfiguration;

    /** Configure a retained overlay without publishing intermediate geometry or source sets. */
    void applyOverlayConfiguration(CameraShellProtocol.ReverseOverlaySpec spec,
            boolean centralFrontEnabled) {
        int[] previousSources = outputSourceIndexes();
        applyingOverlayConfiguration = true;
        try {
            selectorLanguage = null;
            sideSelector.setLabels(spec.frontSelectorLabel, spec.rearSelectorLabel);
            setCornerRadiusDp(spec.cornerRadiusDp);
            setBorders(spec.borderDp, spec.borderArgb);
            applyDewarpConfigs(spec.rearDewarp, spec.leftDewarp, spec.rightDewarp,
                    spec.centralFrontDewarp);
            applyRawFallbackLayout(spec.rawFallbackLayout);
            applyLayout(spec.layout);
            configureIntegratedFront(spec.frontLayout, spec.frontRawFallbackLayout,
                    spec.frontLeftDewarp, spec.frontRightDewarp, spec.centralFrontDewarp,
                    spec.frontLeftIntegrated, spec.frontRightIntegrated,
                    spec.centralFrontIntegrated, centralFrontEnabled, spec.widgetVisible);
            setCentralFrontSourceEnabled(centralFrontEnabled);
            applyVisibility(spec.visibilityMask);
            // No published frame for this request yet. Configure both new and retained views
            // before sizing direct buffers, without staging a transition from the old session.
            if (handover != null) handover.abandon(false);
            sideMode = spec.initialMode;
            sideSelector.setMode(sideMode);
            // Alpha alone leaves SurfaceView and the legacy host's producer queue alive.
            for (PaneView pane : panes) pane.attachOutput(isOutputSource(pane.sourceIndex));
            if (centralFrontPane != null) centralFrontPane.attachOutput(isOutputSource(4));
        } finally {
            applyingOverlayConfiguration = false;
        }
        applyActiveDewarpConfigs();
        applyModel();
        finishOutputSetUpdate(previousSources);
    }

    void setLanguage(String language) {
        String normalized = AppLanguage.normalize(language);
        if (normalized.equals(selectorLanguage)) return;
        Context localized = AppLanguage.localizedContext(getContext(), normalized);
        sideSelector.setLabels(localized.getString(R.string.runtime_reverse_selector_front),
                localized.getString(R.string.runtime_reverse_selector_rear));
        selectorLanguage = normalized;
    }

    void labelSelectorControl(View control, int mode) {
        control.setContentDescription(sideSelector.labelForMode(mode));
    }

    void applyDewarpConfigs(
            CameraDewarpConfig rear,
            CameraDewarpConfig left,
            CameraDewarpConfig right) {
        applyDewarpConfigs(rear, left, right, null);
    }

    void applyDewarpConfigs(
            CameraDewarpConfig rear,
            CameraDewarpConfig left,
            CameraDewarpConfig right,
            CameraDewarpConfig nextCentralFrontDewarp) {
        rearDewarp = rear;
        leftDewarp = left;
        rightDewarp = right;
        if (nextCentralFrontDewarp != null) {
            centralFrontDewarp = nextCentralFrontDewarp;
        }
        applyActiveDewarpConfigs();
        applyModel();
    }

    void configureIntegratedFront(
            ReverseCameraLayout nextFrontModel,
            ReverseCameraLayout nextFrontRawFallbackModel,
            CameraDewarpConfig nextFrontLeftDewarp,
            CameraDewarpConfig nextFrontRightDewarp,
            boolean nextFrontLeftIntegrated,
            boolean nextFrontRightIntegrated,
            boolean nextWidgetVisible) {
        configureIntegratedFront(nextFrontModel, nextFrontRawFallbackModel,
                nextFrontLeftDewarp, nextFrontRightDewarp,
                CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_FRONT),
                nextFrontLeftIntegrated, nextFrontRightIntegrated,
                false, false, nextWidgetVisible);
    }

    void configureIntegratedFront(
            ReverseCameraLayout nextFrontModel,
            ReverseCameraLayout nextFrontRawFallbackModel,
            CameraDewarpConfig nextFrontLeftDewarp,
            CameraDewarpConfig nextFrontRightDewarp,
            CameraDewarpConfig nextCentralFrontDewarp,
            boolean nextFrontLeftIntegrated,
            boolean nextFrontRightIntegrated,
            boolean nextCentralFrontIntegrated,
            boolean nextCentralFrontSourceEnabled,
            boolean nextWidgetVisible) {
        if (nextFrontModel == null || nextFrontRawFallbackModel == null
                || nextFrontLeftDewarp == null || nextFrontRightDewarp == null) {
            throw new IllegalArgumentException("reverse front configuration is required");
        }
        int[] previousSources = outputSourceIndexes();
        frontModel = withCentralAndSideCalibration(model, nextFrontModel);
        frontRawFallbackModel = withCentralAndSideCalibration(
                rawFallbackModel, nextFrontRawFallbackModel);
        frontLeftDewarp = nextFrontLeftDewarp;
        frontRightDewarp = nextFrontRightDewarp;
        centralFrontDewarp = nextCentralFrontDewarp == null
                ? CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_FRONT)
                : nextCentralFrontDewarp;
        frontLeftIntegrated = nextFrontLeftIntegrated;
        frontRightIntegrated = nextFrontRightIntegrated;
        centralFrontIntegrated = nextCentralFrontIntegrated;
        centralFrontSourceEnabled = nextCentralFrontSourceEnabled;
        if (centralFrontSourceEnabled) ensureCentralFrontPane();
        widgetVisible = nextWidgetVisible;
        widgetAvailable = true;
        sideMode = ReverseSideSelectorView.MODE_REAR;
        sideSelector.setMode(sideMode);
        applyActiveDewarpConfigs();
        applyModel();
        finishOutputSetUpdate(previousSources);
    }

    void setCentralFrontSourceEnabled(boolean enabled) {
        int[] previousSources = outputSourceIndexes();
        centralFrontSourceEnabled = enabled;
        if (!enabled) centralFrontSurfaceRecoveryPending = false;
        if (enabled) ensureCentralFrontPane();
        resetCentralFrontFreshness();
        applyModel();
        finishOutputSetUpdate(previousSources);
    }

    /**
     * Sets transient steering crop state. The caller supplies bounds from the active OEM model;
     * a non-finite, stale, or out-of-bounds angle restores the saved crop. Steering travel
     * compensates for horizontal mirroring before this pane applies its mirror/rotation transform.
     */
    void setSteeringShift(
            float angleDegrees, float minimumDegrees, float maximumDegrees,
            boolean rearEnabled, boolean frontEnabled) {
        boolean validBounds = ReverseSteeringShift.hasValidBounds(
                minimumDegrees, maximumDegrees);
        float nextAngle = validBounds && ReverseSteeringShift.isValidAngle(
                angleDegrees, minimumDegrees, maximumDegrees)
                ? angleDegrees : Float.NaN;
        float nextMinimum = validBounds ? minimumDegrees : Float.NaN;
        float nextMaximum = validBounds ? maximumDegrees : Float.NaN;
        if (Float.floatToIntBits(steeringAngleDegrees) == Float.floatToIntBits(nextAngle)
                && Float.floatToIntBits(steeringMinimumDegrees)
                == Float.floatToIntBits(nextMinimum)
                && Float.floatToIntBits(steeringMaximumDegrees)
                == Float.floatToIntBits(nextMaximum)
                && rearSteeringShiftEnabled == rearEnabled
                && frontSteeringShiftEnabled == frontEnabled) return;
        steeringAngleDegrees = nextAngle;
        steeringMinimumDegrees = nextMinimum;
        steeringMaximumDegrees = nextMaximum;
        rearSteeringShiftEnabled = rearEnabled;
        frontSteeringShiftEnabled = frontEnabled;
        applyActiveSteeringTransform();
    }

    void setWidgetAvailable(boolean available) {
        // Controls may live on the other display or be hidden for automatic gear selection.
        // The direction belongs to the whole Reverse session.
        widgetAvailable = available;
        applyModel();
    }

    /** Updates the persisted widget visibility without resetting the selected front/rear side. */
    void setWidgetVisible(boolean visible) {
        widgetVisible = visible;
        applyModel();
    }

    void setSideMode(int mode) {
        setSideModes(mode, new ReverseCameraCompositionView[]{this});
    }

    static void setSideModes(int mode, ReverseCameraCompositionView[] roots) {
        if (mode != ReverseSideSelectorView.MODE_REAR
                && mode != ReverseSideSelectorView.MODE_FRONT) {
            throw new IllegalArgumentException("invalid reverse side mode");
        }
        boolean changed = false;
        boolean displayed = false;
        boolean direct = android.os.Build.VERSION.SDK_INT >= 29;
        for (ReverseCameraCompositionView root : roots) {
            changed |= root.sideMode() != mode;
            direct &= root.fusedOutput;
            for (PaneView pane : root.panes) displayed |= pane.frameFresh;
            displayed |= root.centralFrontPane != null && root.centralFrontPane.frameFresh
                    || root.handover != null && root.handover.staged;
        }
        if (!changed) return;
        for (ReverseCameraCompositionView root : roots)
            if (root.handover != null) root.handover.abandon(false);
        if (displayed && direct) {
            Handover next = new Handover(roots, mode);
            for (ReverseCameraCompositionView root : roots) {
                root.handover = next;
                root.sideSelector.setMode(mode);
            }
            next.stage();
        } else {
            for (ReverseCameraCompositionView root : roots) root.applySideMode(mode);
        }
    }

    private void applySideMode(int mode) {
        sideMode = mode;
        if (sideSelector.mode() != mode) sideSelector.setMode(mode);
        applyActiveDewarpConfigs();
        applyModel();
    }

    /** One commit covers all changed panes, including roots on different displays. */
    private static final class Handover {
        final ReverseCameraCompositionView[] roots;
        final java.util.ArrayList<BlindSpotCameraView> outputs = new java.util.ArrayList<>();
        final java.util.ArrayList<PaneView> required = new java.util.ArrayList<>();
        final int mode;
        boolean active = true;
        boolean staged;
        Handover(ReverseCameraCompositionView[] roots, int mode) {
            this.roots = roots;
            this.mode = mode;
            for (ReverseCameraCompositionView root : roots) {
                boolean front = mode == ReverseSideSelectorView.MODE_FRONT
                        && root.centralFrontIntegrated && root.centralFrontSourceEnabled
                        && root.centralFrontPane != null;
                for (PaneView pane : root.panes) {
                    if (!isPaneEligibleOnDisplay(root.model, pane.cameraIndex,
                            root.displayTarget, root.visibilityMask)) continue;
                    outputs.add(pane.texture);
                    if (pane.cameraIndex != ReverseCameraLayout.REAR_CAMERA_INDEX || !front)
                        required.add(pane);
                }
                if (root.centralFrontPane != null && isPaneEligibleOnDisplay(root.model,
                        ReverseCameraLayout.REAR_CAMERA_INDEX, root.displayTarget, root.visibilityMask)) {
                    outputs.add(root.centralFrontPane.texture);
                    if (front) required.add(root.centralFrontPane);
                }
            }
        }
        void stage() {
            if (!active || staged) return;
            for (PaneView pane : required) if (!pane.texture.canStageHandover()) return;
            outputs.removeIf(output -> !output.canStageHandover());
            staged = true;
            for (ReverseCameraCompositionView root : roots) {
                for (PaneView pane : root.panes) pane.stagingLayout = true;
                if (root.centralFrontPane != null) root.centralFrontPane.stagingLayout = true;
            }
            for (BlindSpotCameraView output : outputs) output.beginHandover(this::tryCommit);
            for (ReverseCameraCompositionView root : roots) root.applySideMode(mode);
            submit();
        }
        void submit() {
            if (!active || !staged) return;
            for (BlindSpotCameraView output : outputs) output.submitHandover();
            tryCommit();
        }
        void tryCommit() {
            if (!active || !staged) return;
            for (PaneView pane : required) if (!pane.frameFresh || !pane.texture.handoverReady()) return;
            active = false;
            for (ReverseCameraCompositionView root : roots) {
                root.handover = null;
                for (PaneView pane : root.panes) pane.stagingLayout = false;
                if (root.centralFrontPane != null) root.centralFrontPane.stagingLayout = false;
                root.applyModel();
            }
            BlindSpotCameraView.commitHandovers(outputs.toArray(new BlindSpotCameraView[0]));
        }
        void abandon(boolean reset) {
            active = false;
            for (ReverseCameraCompositionView root : roots) if (root.handover == this) {
                root.handover = null;
                for (PaneView pane : root.panes) pane.stagingLayout = false;
                if (root.centralFrontPane != null) root.centralFrontPane.stagingLayout = false;
                if (reset) {
                    for (PaneView pane : root.panes) { pane.frameFresh = false; pane.setAlpha(0f); }
                    if (root.centralFrontPane != null) {
                        root.centralFrontPane.frameFresh = false; root.centralFrontPane.setAlpha(0f);
                    }
                }
            }
            if (reset) BlindSpotCameraView.commitHandovers(outputs.toArray(new BlindSpotCameraView[0]));
        }
    }

    int sideMode() {
        return handover == null ? sideMode : handover.mode;
    }

    void setSelectorPressed(int mode, boolean pressed) {
        if (mode != ReverseSideSelectorView.MODE_REAR
                && mode != ReverseSideSelectorView.MODE_FRONT) {
            throw new IllegalArgumentException("invalid reverse selector mode");
        }
        sideSelector.setExternalPressedMode(pressed ? mode : -1);
    }

    /** Cancels a latched selector press when its window host is hidden or detached. */
    void cancelPendingSelectorPress() {
        sideSelector.cancelPendingPress();
    }

    ReverseCameraLayout.PixelRect selectorButtonBounds(
            int mode, int viewportWidth, int viewportHeight) {
        ReverseCameraLayout.PixelRect widget = ReverseCameraLayout.project(
                model.rectFor(ReverseCameraLayout.WIDGET_PANE_ID, displayTarget),
                viewportWidth, viewportHeight);
        float[] button = ReverseSideSelectorView.normalizedButtonRect(mode);
        int left = widget.left + Math.round(button[0] * widget.width);
        int top = widget.top + Math.round(button[1] * widget.height);
        int right = widget.left + Math.round(button[2] * widget.width);
        int bottom = widget.top + Math.round(button[3] * widget.height);
        return new ReverseCameraLayout.PixelRect(
                left, top, Math.max(1, right - left), Math.max(1, bottom - top));
    }

    void applyVisibility(int mask) {
        int[] previousSources = outputSourceIndexes();
        boolean centerWasVisible = ReverseCameraLayout.isVisible(
                visibilityMask, ReverseCameraLayout.REAR_CAMERA_INDEX);
        visibilityMask = ReverseCameraLayout.requireVisibilityMask(mask);
        boolean centerNowVisible = ReverseCameraLayout.isVisible(
                visibilityMask, ReverseCameraLayout.REAR_CAMERA_INDEX);
        if (!centerWasVisible && centerNowVisible
                && sideMode == ReverseSideSelectorView.MODE_FRONT
                && centralFrontSourceEnabled && centralFrontIntegrated) {
            resetCentralFrontFreshness();
            finishOutputSetUpdate(previousSources);
            return;
        }
        applyEffectiveVisibility();
        finishOutputSetUpdate(previousSources);
    }

    void setDewarpStatsContext(int requestId, int[] generations) {
        int[] sources = outputSourceIndexes();
        if (generations == null || generations.length != sources.length) return;
        for (int index = 0; index < sources.length; index++) {
            PaneView pane = paneForSource(sources[index]);
            if (pane != null) pane.texture.setDewarpStatsContext(requestId, generations[index]);
        }
    }

    boolean dewarpPipelineCompatible(
            CameraDewarpConfig rear,
            CameraDewarpConfig left,
            CameraDewarpConfig right,
            CameraDewarpConfig frontLeft,
            CameraDewarpConfig frontRight,
            boolean integrateFrontLeft,
            boolean integrateFrontRight) {
        for (int i = 0; i < panes.length; i++) {
            boolean needsGpu = i == 0 ? rear.usesGpu()
                    : i == 1 ? left.usesGpu() || (integrateFrontLeft && frontLeft.usesGpu())
                    : right.usesGpu() || (integrateFrontRight && frontRight.usesGpu());
            if (panes[i].texture.usesDewarpPipeline() != needsGpu) return false;
        }
        return true;
    }

    boolean dewarpPipelineCompatible(
            CameraDewarpConfig rear,
            CameraDewarpConfig left,
            CameraDewarpConfig right,
            CameraDewarpConfig frontLeft,
            CameraDewarpConfig frontRight,
            CameraDewarpConfig nextCentralFrontDewarp,
            boolean integrateFrontLeft,
            boolean integrateFrontRight,
            boolean nextCentralFrontSource) {
        if (!dewarpPipelineCompatible(rear, left, right, frontLeft, frontRight,
                integrateFrontLeft, integrateFrontRight)) return false;
        if (!nextCentralFrontSource) return true;
        return centralFrontPane != null
                && centralFrontPane.texture.usesDewarpPipeline()
                == (forceDewarpPipeline || nextCentralFrontDewarp.usesGpu());
    }

    void applyLayout(ReverseCameraLayout value) {
        if (value == null) throw new IllegalArgumentException("reverse layout is required");
        int[] previousSources = outputSourceIndexes();
        model = value;
        frontModel = withCentralAndSideCalibration(model, frontModel);
        applyModel();
        finishOutputSetUpdate(previousSources);
    }

    void applyRawFallbackLayout(ReverseCameraLayout value) {
        if (value == null) throw new IllegalArgumentException("raw fallback layout is required");
        rawFallbackModel = value;
        frontRawFallbackModel = withCentralAndSideCalibration(
                rawFallbackModel, frontRawFallbackModel);
        applyModel();
    }

    void setPaneBoundedBuffers(int viewportWidth, int viewportHeight,
            CameraShellProtocol.ReverseOverlaySpec spec) {
        int quality = spec.bufferQuality;
        int[][] bounds = paneBounds(model, viewportWidth, viewportHeight, displayTarget);
        for (int i = 0; i < panes.length; i++) {
            panes[i].texture.setPaneBoundedBuffer(
                    bounds[i][0], bounds[i][1], quality);
        }
        if (centralFrontPane != null) {
            centralFrontPane.texture.setPaneBoundedBuffer(
                    bounds[0][0], bounds[0][1], quality);
        }
        paneBufferViewportWidth = viewportWidth;
        paneBufferViewportHeight = viewportHeight;
        applyModel(viewportWidth, viewportHeight);
    }

    boolean usesPaneGeometry(
            ReverseCameraLayout layout, int viewportWidth, int viewportHeight) {
        return samePaneGeometry(
                model, paneBufferViewportWidth, paneBufferViewportHeight,
                layout, viewportWidth, viewportHeight, displayTarget);
    }

    /** Returns the first retained pane-buffer comparison that does not match the requested spec. */
    PaneBufferMismatch firstPaneBufferMismatch(
            CameraShellProtocol.ReverseOverlaySpec spec, int viewportWidth, int viewportHeight) {
        ReverseCameraLayout layout = spec.layout;
        int quality = spec.bufferQuality;
        int[][] bounds = paneBounds(layout, viewportWidth, viewportHeight, displayTarget);
        for (int i = 0; i < panes.length; i++) {
            int expectedWidth = bounds[i][0];
            int expectedHeight = bounds[i][1];
            int[] expected = panes[i].texture.captureForPane(
                    expectedWidth, expectedHeight, quality);
            int actualWidth = panes[i].texture.cameraCaptureWidth();
            int actualHeight = panes[i].texture.cameraCaptureHeight();
            if (!panes[i].texture.usesPaneBoundedBuffer(
                    expectedWidth, expectedHeight, quality)) {
                return new PaneBufferMismatch(
                        panes[i].sourceIndex, viewportWidth, viewportHeight,
                        paneBufferViewportWidth, paneBufferViewportHeight,
                        expectedWidth, expectedHeight, expected[0], expected[1],
                        actualWidth, actualHeight, quality);
            }
        }
        if (centralFrontSourceEnabled && centralFrontPane != null) {
            int expectedWidth = bounds[0][0];
            int expectedHeight = bounds[0][1];
            int[] expected = centralFrontPane.texture.captureForPane(
                    expectedWidth, expectedHeight, quality);
            int actualWidth = centralFrontPane.texture.cameraCaptureWidth();
            int actualHeight = centralFrontPane.texture.cameraCaptureHeight();
            if (!centralFrontPane.texture.usesPaneBoundedBuffer(
                    expectedWidth, expectedHeight, quality)) {
                return new PaneBufferMismatch(
                        centralFrontPane.sourceIndex, viewportWidth, viewportHeight,
                        paneBufferViewportWidth, paneBufferViewportHeight,
                        expectedWidth, expectedHeight, expected[0], expected[1],
                        actualWidth, actualHeight, quality);
            }
        }
        return null;
    }

    static final class PaneBufferMismatch {
        final int sourceIndex;
        final int viewportWidth;
        final int viewportHeight;
        final int retainedViewportWidth;
        final int retainedViewportHeight;
        final int paneWidth;
        final int paneHeight;
        final int expectedBufferWidth;
        final int expectedBufferHeight;
        final int actualBufferWidth;
        final int actualBufferHeight;
        final int quality;

        PaneBufferMismatch(
                int sourceIndex, int viewportWidth, int viewportHeight,
                int retainedViewportWidth, int retainedViewportHeight,
                int paneWidth, int paneHeight,
                int expectedBufferWidth, int expectedBufferHeight,
                int actualBufferWidth, int actualBufferHeight, int quality) {
            this.sourceIndex = sourceIndex;
            this.viewportWidth = viewportWidth;
            this.viewportHeight = viewportHeight;
            this.retainedViewportWidth = retainedViewportWidth;
            this.retainedViewportHeight = retainedViewportHeight;
            this.paneWidth = paneWidth;
            this.paneHeight = paneHeight;
            this.expectedBufferWidth = expectedBufferWidth;
            this.expectedBufferHeight = expectedBufferHeight;
            this.actualBufferWidth = actualBufferWidth;
            this.actualBufferHeight = actualBufferHeight;
            this.quality = quality;
        }
    }

    static int[][] paneBounds(
            ReverseCameraLayout layout, int viewportWidth, int viewportHeight) {
        return paneBounds(layout, viewportWidth, viewportHeight, CameraDisplayTarget.TABLET);
    }

    static int[][] paneBounds(ReverseCameraLayout layout, int viewportWidth,
            int viewportHeight, int target) {
        if (layout == null) throw new IllegalArgumentException("reverse layout is required");
        ReverseCameraLayout.Pane[] values = layout.panes();
        int[][] result = new int[values.length][2];
        for (int i = 0; i < values.length; i++) {
            ReverseCameraLayout.PixelRect rect = ReverseCameraLayout.project(
                    layout.rectFor(values[i].cameraIndex, target), viewportWidth, viewportHeight);
            result[i][0] = Math.max(1, rect.width);
            result[i][1] = Math.max(1, rect.height);
        }
        return result;
    }

    static boolean samePaneGeometry(
            ReverseCameraLayout current, int currentViewportWidth, int currentViewportHeight,
            ReverseCameraLayout next, int nextViewportWidth, int nextViewportHeight) {
        return samePaneGeometry(current, currentViewportWidth, currentViewportHeight,
                next, nextViewportWidth, nextViewportHeight, CameraDisplayTarget.TABLET);
    }

    static boolean samePaneGeometry(
            ReverseCameraLayout current, int currentViewportWidth, int currentViewportHeight,
            ReverseCameraLayout next, int nextViewportWidth, int nextViewportHeight,
            int target) {
        if (currentViewportWidth != nextViewportWidth
                || currentViewportHeight != nextViewportHeight) return false;
        int[][] currentBounds = paneBounds(
                current, currentViewportWidth, currentViewportHeight, target);
        int[][] nextBounds = paneBounds(next, nextViewportWidth, nextViewportHeight, target);
        if (currentBounds.length != nextBounds.length) return false;
        for (int i = 0; i < currentBounds.length; i++) {
            if (currentBounds[i][0] != nextBounds[i][0]
                    || currentBounds[i][1] != nextBounds[i][1]) return false;
        }
        return true;
    }

    boolean editorUsesRawFallback(int cameraIndex) {
        return paneForCamera(cameraIndex).texture.usesRawFallback();
    }

    private PaneView paneForCamera(int cameraIndex) {
        // During Front calibration the logical center pane (index 1) is backed
        // by the independent physical pano_h index 4 source.  Route editor
        // mirror surfaces to that source so LIVE/raw/corrected previews never
        // accidentally bind to the Rear producer.
        if (cameraIndex == ReverseCameraLayout.REAR_CAMERA_INDEX
                && sideMode == ReverseSideSelectorView.MODE_FRONT
                && centralFrontSourceEnabled && centralFrontPane != null) {
            return centralFrontPane;
        }
        for (PaneView pane : panes) {
            if (pane.cameraIndex == cameraIndex) return pane;
        }
        throw new IllegalArgumentException("unsupported reverse camera index: " + cameraIndex);
    }

    boolean surfacesReady() {
        for (int sourceIndex : outputSourceIndexes()) {
            PaneView pane = paneForSource(sourceIndex);
            if (pane == null || pane.surface == null || !pane.surface.isValid()) return false;
        }
        return true;
    }

    boolean previewSurfacesReady() {
        if (!surfacesReady()) return false;
        return displayTarget != CameraDisplayTarget.TABLET
                || previewBaseSurface != null && previewBaseSurface.isValid()
                && previewBaseGeometryMatches();
    }

    void legacyWindowShown() {
        if (callback != null) callback.onReverseStage("shown", 0, 0);
    }

    boolean legacyPresentationReady() {
        for (PaneView pane : panes)
            if (pane.targetActive && !pane.texture.legacyPresentationReady()) return false;
        return centralFrontPane == null || !centralFrontPane.targetActive
                || centralFrontPane.texture.legacyPresentationReady();
    }

    boolean centralFrontSurfaceRecoveryPending() {
        return centralFrontSurfaceRecoveryPending;
    }

    void retirePreviewInputs() {
        clearFrames();
        if (previewBaseOutput != null) previewBaseOutput.retire();
        previewBaseOutput = null;
        previewBaseSurface = null;
        previewBaseViewportWidth = 0;
        previewBaseViewportHeight = 0;
        previewBaseGeometryReady = false;
        for (PaneView pane : panes) {
            pane.texture.retireCameraInput();
            pane.surface = null;
        }
        if (centralFrontPane != null) {
            centralFrontPane.texture.retireCameraInput();
            centralFrontPane.surface = null;
            centralFrontFrameReady = false;
        }
    }

    void ensurePreviewInputs() {
        if (displayTarget == CameraDisplayTarget.TABLET) ensurePreviewBaseGeometry();
        for (PaneView pane : panes) pane.texture.ensureCameraInput();
        if (centralFrontSourceEnabled && centralFrontPane != null) {
            centralFrontPane.texture.ensureCameraInput();
        }
        notifySurfacesReady();
    }

    SurfaceBundle acquireSurfaces(int requestId) {
        if (requestId <= 0 || !surfacesReady()) {
            throw new IllegalStateException("reverse Surfaces unavailable");
        }
        int[] sourceIndexes = outputSourceIndexes();
        Surface[] surfaces = new Surface[sourceIndexes.length];
        int[] generations = new int[sourceIndexes.length];
        for (int i = 0; i < sourceIndexes.length; i++) {
            PaneView pane = paneForSource(sourceIndexes[i]);
            surfaces[i] = pane.surface;
            generations[i] = pane.generation;
            if (sourceIndexes[i] == 4) centralFrontSurfaceRecoveryPending = false;
        }
        return new SurfaceBundle(requestId, sourceIndexes, generations, surfaces);
    }

    SurfaceBundle acquirePreviewSurfaces(int requestId) {
        if (requestId <= 0 || !previewSurfacesReady()) {
            throw new IllegalStateException("reverse preview Surfaces unavailable");
        }
        SurfaceBundle direct = acquireSurfaces(requestId);
        boolean includeBase = shouldAttachPreviewBase(displayTarget, direct.sourceIndexes.length);
        if (includeBase && (previewBaseSurface == null || !previewBaseSurface.isValid()
                || !previewBaseGeometryMatches())) {
            throw new IllegalStateException("reverse preview base Surface unavailable");
        }
        int[] frameGenerations = includeBase
                ? new int[direct.generations.length + 1] : direct.generations.clone();
        if (includeBase) {
            frameGenerations[0] = previewBaseGeneration;
            System.arraycopy(direct.generations, 0, frameGenerations, 1,
                    direct.generations.length);
        }
        return new SurfaceBundle(requestId, direct.sourceIndexes, direct.generations,
                frameGenerations, direct.surfaces,
                includeBase ? previewBaseSurface : null);
    }

    void armPreviewFrames(int requestId, int[] expectedGenerations) {
        int[] sourceIndexes = outputSourceIndexes();
        boolean includeBase = shouldAttachPreviewBase(displayTarget, sourceIndexes.length);
        int offset = includeBase ? 1 : 0;
        if (requestId <= 0 || expectedGenerations == null
                || expectedGenerations.length != sourceIndexes.length + offset
                || includeBase && (expectedGenerations[0] != previewBaseGeneration
                || previewBaseSurface == null || !previewBaseSurface.isValid()
                || !previewBaseGeometryMatches())) {
            throw new IllegalStateException("stale reverse preview input");
        }
        int[] directGenerations = new int[sourceIndexes.length];
        int requiredCount = 0;
        for (int i = 0; i < sourceIndexes.length; i++) {
            int source = sourceIndexes[i];
            PaneView pane = paneForSource(source);
            directGenerations[i] = expectedGenerations[i + offset];
            if (pane == null || directGenerations[i] != pane.generation
                    || pane.surface == null || !pane.surface.isValid()) {
                throw new IllegalStateException("stale reverse Surface");
            }
            if (source != 4) requiredCount++;
        }
        resetCentralFrontFreshness();
        resetPaneFreshness();
        setAllCovers(View.VISIBLE);
        // With no direct output the panorama itself must produce a fresh frame.
        frameBarrier.arm(requestId,
                includeBase ? expectedGenerations[0] : 0,
                sourceIndexes, directGenerations, requiredCount, sourceIndexes.length == 0);
        applyEffectiveVisibility();
    }

    /** Keeps the stock background covered for this preview request after a scoped failure. */
    void markPreviewBackgroundUnavailable(int requestId) {
        if (!frameBarrier.markBaseUnavailable(requestId)) return;
        if (previewBaseCover != null) previewBaseCover.setVisibility(View.VISIBLE);
    }

    void armFrames(int requestId, int[] expectedGenerations) {
        int[] sourceIndexes = outputSourceIndexes();
        if (requestId <= 0 || expectedGenerations == null
                || expectedGenerations.length != sourceIndexes.length) {
            throw new IllegalArgumentException("invalid reverse frame identity");
        }
        int requiredCount = 0;
        for (int i = 0; i < sourceIndexes.length; i++) {
            PaneView pane = paneForSource(sourceIndexes[i]);
            if (pane == null || expectedGenerations[i] != pane.generation
                    || pane.surface == null || !pane.surface.isValid()) {
                throw new IllegalStateException("stale reverse Surface");
            }
            if (sourceIndexes[i] != 4) requiredCount++;
        }
        int baseGeneration = 0;
        if (previewBaseRequired()) {
            if (previewBaseSurface == null || !previewBaseSurface.isValid()) {
                throw new IllegalStateException("stale reverse preview base Surface");
            }
            baseGeneration = previewBaseGeneration;
        }
        resetCentralFrontFreshness();
        resetPaneFreshness();
        setAllCovers(View.VISIBLE);
        frameBarrier.arm(requestId, baseGeneration, sourceIndexes, expectedGenerations,
                requiredCount, true);
        applyEffectiveVisibility();
        maybeReportFrames();
    }

    void clearFrames() {
        frameBarrier.clear();
        resetPaneFreshness();
        resetCentralFrontFreshness();
        setAllCovers(View.VISIBLE);
    }

    boolean framesReady(int requestId, int[] expectedGenerations) {
        return frameBarrier.readyEventRecorded(
                requestId, frameBarrierBaseGeneration(),
                expectedGenerations);
    }

    private PaneView addPane(int cameraIndex) {
        return addPane(cameraIndex, cameraIndex,
                CameraDewarpConfig.lensForReverseCamera(cameraIndex));
    }

    private PaneView addPane(int cameraIndex, int sourceIndex, int dewarpLens) {
        PaneView pane = new PaneView(getContext(), cameraIndex, sourceIndex, dewarpLens);
        pane.texture.setDewarpStatsSink(stats -> {
            if (callback != null) callback.onReverseDewarpStats(sourceIndex, stats);
        });
        pane.texture.setDewarpEventSink(event -> {
            if (callback != null) callback.onReverseDewarpEvent(sourceIndex, event);
        });
        pane.texture.setCallback(new BlindSpotCameraView.Callback() {
            @Override public void onCameraOutputStage(String stage, int generation) {
                if (callback != null) callback.onReverseStage(stage, sourceIndex, generation);
            }

            @Override
            public void onCameraSurfaceAvailable(
                    BlindSpotCameraView view, Surface surface, int width, int height) {
                onCameraSurfaceAvailable(view, surface, width, height,
                        view.cameraInputGeneration());
            }

            @Override
            public void onCameraSurfaceAvailable(
                    BlindSpotCameraView view, Surface surface, int width, int height,
                    int inputGeneration) {
                boolean optionalRecovery = sourceIndex == 4
                        && centralFrontSurfaceRecoveryPending;
                pane.surface = surface;
                pane.generation = inputGeneration;
                if (callback != null) callback.onReverseStage("output_ready", sourceIndex, inputGeneration);
                pane.targetActive = false;
                pane.frameFresh = false;
                pane.discardNextFrame = true;
                if (sourceIndex == 4) {
                    resetCentralFrontFreshness();
                    if (optionalRecovery) {
                        // Keep the already-revealed Rear composition alive.
                        // The replacement Surface is acquired on the next full
                        // reverse request, where it receives a new identity.
                        applyModel();
                        return;
                    }
                }
                if (isOutputSource(sourceIndex)) clearFrames();
                applyModel();
                if (isOutputSource(sourceIndex)) notifySurfacesReady();
                if (handover != null) handover.stage();
            }

            @Override
            public void onCameraSurfaceSizeChanged(
                    BlindSpotCameraView view, Surface surface, int width, int height) {
                applyModel();
            }

            @Override
            public void onCameraSurfaceDestroyed(BlindSpotCameraView view) {
                int lostGeneration = pane.generation;
                pane.surface = null;
                pane.targetActive = false;
                pane.frameFresh = false;
                pane.discardNextFrame = true;
                boolean outputSource = isOutputSource(sourceIndex);
                if (sourceIndex == 4 && outputSource && centralFrontSourceEnabled
                        && frameBarrier.revealed()) {
                    if (handover != null) handover.abandon(true);
                    centralFrontSurfaceRecoveryPending = true;
                    resetCentralFrontFreshness();
                    applyModel();
                    if (callback != null) {
                        callback.onReverseSurfaceLost(sourceIndex, lostGeneration);
                    }
                    return;
                }
                if (outputSource) clearFrames();
                if (outputSource && callback != null) {
                    callback.onReverseSurfaceLost(sourceIndex, lostGeneration);
                }
            }

            @Override
            public void onCameraFrameUpdated(BlindSpotCameraView view) {
                onCameraFrameUpdated(view, view.cameraInputGeneration());
            }

            @Override
            public void onCameraFrameUpdated(
                    BlindSpotCameraView view, int inputGeneration) {
                if (!pane.targetActive) return;
                boolean generationMatches = inputGeneration == pane.generation;
                boolean fresh = generationMatches && !pane.discardNextFrame;
                if (fresh && !pane.frameFresh && callback != null && frameBarrier.requestId() > 0)
                    callback.onReverseStage("first_frame", sourceIndex, inputGeneration);
                if (generationMatches) pane.discardNextFrame = false;
                if (sourceIndex == 4) {
                    if (generationMatches) {
                        if (centralFrontDiscardNextFrame) {
                            centralFrontDiscardNextFrame = false;
                        } else {
                            boolean wasReady = centralFrontFrameReady && pane.frameFresh;
                            centralFrontFrameReady = true;
                            pane.frameFresh = fresh;
                            pane.cover.setVisibility(View.GONE);
                            if (wasReady != (centralFrontFrameReady && pane.frameFresh)) {
                                applyEffectiveVisibility();
                            }
                        }
                    }
                } else if (fresh) {
                    boolean becameReady = !pane.frameFresh;
                    pane.frameFresh = true;
                    pane.cover.setVisibility(View.GONE);
                    if (becameReady) applyEffectiveVisibility();
                }
                acceptFrame(sourceIndex,
                        previewBase == null ? pane.generation : inputGeneration);
                if (handover != null) handover.tryCommit();
            }

            @Override
            public void onDewarpFallbackChanged(BlindSpotCameraView view) {
                applyModel();
                if (callback != null) {
                    callback.onReverseDewarpFallbackChanged(
                            cameraIndex, pane.frontCalibration, view.usesRawFallback());
                }
            }

        });
        addView(pane, new FrameLayout.LayoutParams(1, 1));
        return pane;
    }

    private void notifySurfacesReady() {
        if (applyingOverlayConfiguration) return;
        boolean ready = previewBase == null ? surfacesReady() : previewSurfacesReady();
        if (callback != null && ready) {
            callback.onReverseSurfacesReady(currentGenerations());
        }
    }

    private FrameBarrier.FrameResult acceptFrame(int source, int generation) {
        int requestId = frameBarrier.requestId();
        FrameBarrier.FrameResult result = frameBarrier.frame(requestId, source, generation);
        if (result == FrameBarrier.FrameResult.BLOCKED_GUARD
                || result == FrameBarrier.FrameResult.BLOCKED_STALE) {
            String reason = result == FrameBarrier.FrameResult.BLOCKED_GUARD
                    ? "post_arm_guard" : "stale_identity";
            int expected = frameBarrier.expectedGeneration(source);
            Log.w(TAG, "reverse frame blocked: request=" + requestId
                    + " source=" + source + " reason=" + reason
                    + " expected=" + expected + " actual=" + generation);
            if (callback != null) {
                callback.onReverseFrameGateBlocked(
                        requestId, reason, source, expected, generation);
            }
        }
        if (result == FrameBarrier.FrameResult.READY) maybeReportFrames();
        if (source == FrameBarrier.SOURCE_BASE
                && (result == FrameBarrier.FrameResult.ACCEPTED
                || result == FrameBarrier.FrameResult.READY)
                && previewBaseCover != null) {
            previewBaseCover.setVisibility(View.GONE);
        }
        return result;
    }

    private void maybeReportFrames() {
        if (!primaryRendererBoundsReady()) return;
        int requestId = frameBarrier.requestId();
        int[] directGenerations = currentBarrierGenerations();
        int baseGeneration = frameBarrierBaseGeneration();
        if (!frameBarrier.readyPending(requestId, baseGeneration, directGenerations)
                || callback == null) return;
        int[] generations = currentGenerations();
        callback.onReverseFramesReady(requestId, generations);
        if (!frameBarrier.recordReadyEvent(requestId, baseGeneration, directGenerations)
                || !frameBarrier.reveal(
                        requestId, baseGeneration, directGenerations)) return;
        setDirectCovers(View.GONE);
        applyEffectiveVisibility();
    }

    private int frameBarrierBaseGeneration() {
        return frameBarrier.expectedGeneration(FrameBarrier.SOURCE_BASE);
    }

    /**
     * The three primary panes are required by FrameBarrier before reveal.  Check their
     * laid-out renderer bounds, not camera buffer dimensions; source 4 is an optional
     * central-front identity and may intentionally remain hidden at 1x1.
     */
    private boolean primaryRendererBoundsReady() {
        if (getWidth() <= 1 || getHeight() <= 1) return false;
        for (int sourceIndex : frameBarrier.directSourceIndexes()) {
            PaneView pane = paneForSource(sourceIndex);
            if (pane == null) return false;
            if (!laidOutBoundsMatch(pane) || !laidOutBoundsMatch(pane.texture)) return false;
        }
        return true;
    }

    private static boolean laidOutBoundsMatch(View view) {
        if (view == null || view.getWidth() <= 0 || view.getHeight() <= 0) return false;
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) view.getLayoutParams();
        return params != null && params.width > 0 && params.height > 0
                && params.width == view.getWidth() && params.height == view.getHeight();
    }

    private void setAllCovers(int visibility) {
        setDirectCovers(visibility);
        if (previewBaseCover != null) {
            previewBaseCover.setVisibility(displayTarget == CameraDisplayTarget.TABLET
                    ? visibility : View.INVISIBLE);
        }
    }

    private void setDirectCovers(int visibility) {
        for (PaneView pane : panes) pane.cover.setVisibility(visibility);
        if (centralFrontPane != null) centralFrontPane.cover.setVisibility(visibility);
    }

    private int[] currentGenerations() {
        int[] direct = currentOutputGenerations();
        if (!previewBaseRequired()) return direct;
        int[] values = new int[direct.length + 1];
        values[0] = previewBaseGeneration;
        System.arraycopy(direct, 0, values, 1, direct.length);
        return values;
    }

    private int[] currentOutputGenerations() {
        int[] sources = outputSourceIndexes();
        int[] values = new int[sources.length];
        for (int index = 0; index < sources.length; index++) {
            PaneView pane = paneForSource(sources[index]);
            values[index] = pane == null ? 0 : pane.generation;
        }
        return values;
    }

    private int[] currentBarrierGenerations() {
        int[] sources = frameBarrier.directSourceIndexes();
        int[] values = new int[sources.length];
        for (int index = 0; index < sources.length; index++) {
            PaneView pane = paneForSource(sources[index]);
            values[index] = pane == null ? 0 : pane.generation;
        }
        return values;
    }

    private int[] outputSourceIndexes() {
        return outputSourceIndexesForDisplay(
                model, displayTarget, visibilityMask,
                centralFrontSourceEnabled, centralFrontIntegrated);
    }

    private void finishOutputSetUpdate(int[] previousSources) {
        if (applyingOverlayConfiguration) return;
        int[] currentSources = outputSourceIndexes();
        if (Arrays.equals(previousSources, currentSources)) return;
        clearFrames();
        if (callback != null) {
            callback.onReverseOutputSetChanged(displayTarget, currentSources.clone());
        }
        notifySurfacesReady();
    }

    /** Sources this production display group actually needs for its visible composition. */
    static int[] outputSourceIndexesForDisplay(
            ReverseCameraLayout layout, int displayTarget, int visibilityMask,
            boolean centralFrontSourceEnabled, boolean centralFrontIntegrated) {
        if (layout == null || !CameraDisplayTarget.isValid(displayTarget)) {
            throw new IllegalArgumentException("Reverse display output requires a layout and target");
        }
        ReverseCameraLayout.requireVisibilityMask(visibilityMask);
        int count = 0;
        for (int cameraIndex = ReverseCameraLayout.REAR_CAMERA_INDEX;
                cameraIndex <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX; cameraIndex++) {
            if (isPaneEligibleOnDisplay(layout, cameraIndex, displayTarget, visibilityMask)) count++;
        }
        boolean includeCentral = centralFrontSourceEnabled && centralFrontIntegrated
                && isPaneEligibleOnDisplay(layout, ReverseCameraLayout.REAR_CAMERA_INDEX,
                        displayTarget, visibilityMask);
        if (includeCentral) count++;
        int[] result = new int[count];
        int offset = 0;
        for (int cameraIndex = ReverseCameraLayout.REAR_CAMERA_INDEX;
                cameraIndex <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX; cameraIndex++) {
            if (isPaneEligibleOnDisplay(layout, cameraIndex, displayTarget, visibilityMask)) {
                result[offset++] = cameraIndex;
            }
        }
        if (includeCentral) result[offset] = 4;
        return result;
    }

    static boolean isPaneEligibleOnDisplay(
            ReverseCameraLayout layout, int cameraIndex,
            int displayTarget, int visibilityMask) {
        return layout != null && CameraDisplayTarget.isValid(displayTarget)
                && layout.targetFor(cameraIndex) == displayTarget
                && ReverseCameraLayout.isVisible(visibilityMask, cameraIndex);
    }

    static boolean shouldActivatePane(
            ReverseCameraLayout layout, int cameraIndex, int displayTarget,
            int visibilityMask, boolean preReveal, boolean otherwiseActive) {
        return isPaneEligibleOnDisplay(layout, cameraIndex, displayTarget, visibilityMask)
                && (preReveal || otherwiseActive);
    }

    private boolean isOutputSource(int sourceIndex) {
        for (int outputSourceIndex : outputSourceIndexes()) {
            if (outputSourceIndex == sourceIndex) return true;
        }
        return false;
    }

    private PaneView paneForSource(int sourceIndex) {
        if (sourceIndex == 4) return centralFrontPane;
        return sourceIndex >= 1 && sourceIndex <= panes.length
                ? panes[sourceIndex - 1] : null;
    }

    private void ensurePreviewBaseGeometry() {
        if (displayTarget != CameraDisplayTarget.TABLET || previewBase == null
                || previewBaseAwaitingLayout) return;
        int width = previewBase.getWidth();
        int height = previewBase.getHeight();
        if (width <= 1 || height <= 1 || !previewBase.isAvailable()) return;
        SurfaceTexture texture = previewBase.getSurfaceTexture();
        if (texture == null) return;
        boolean changed = !previewBaseGeometryReady
                || previewBaseViewportWidth != width || previewBaseViewportHeight != height;
        if (changed) configurePreviewBaseBuffer(texture, width, height);
        if (!previewBaseGeometryReady) return;
        if (previewBaseSurface == null) {
            previewBaseOutput = new StockAvmOutput(previewBase, width, height);
            previewBaseSurface = previewBaseOutput.surface;
            previewBaseGeneration = previewBaseInputGeneration.next();
            clearFrames();
            notifySurfacesReady();
        } else if (changed) {
            notifySurfacesReady();
        }
    }

    private void configurePreviewBaseBuffer(
            SurfaceTexture texture, int width, int height) {
        if (width <= 1 || height <= 1) {
            previewBaseGeometryReady = false;
            return;
        }
        if (previewBaseOutput == null || !previewBaseOutput.refreshGeometry()) {
            int[] size = CameraBufferQuality.bufferSizeForPane(
                    width, height, PanoramaViewSizes.width(0), PanoramaViewSizes.height(0),
                    automaticBufferQuality);
            texture.setDefaultBufferSize(size[0], size[1]);
        }
        previewBaseViewportWidth = width;
        previewBaseViewportHeight = height;
        previewBaseGeometryReady = true;
    }

    private boolean previewBaseGeometryMatches() {
        return previewBase != null && !previewBaseAwaitingLayout
                && previewBaseGeometryReady
                && previewBase.getWidth() == previewBaseViewportWidth
                && previewBase.getHeight() == previewBaseViewportHeight;
    }

    static final class FrameBarrier {
        static final int SOURCE_BASE = 0;
        private static final int SOURCE_COUNT = 5;

        enum FrameResult {
            IGNORED,
            BLOCKED_GUARD,
            BLOCKED_STALE,
            ACCEPTED,
            READY
        }

        private final int[] generations = new int[SOURCE_COUNT];
        private final boolean[] discardNext = new boolean[SOURCE_COUNT];
        private final boolean[] fresh = new boolean[SOURCE_COUNT];
        private final boolean[] requiredDirectSource = new boolean[SOURCE_COUNT];
        private final int[] directSourceIndexes = new int[SOURCE_COUNT - 1];
        private int requestId;
        private boolean readyPending;
        private boolean readyEventRecorded;
        private boolean revealed;
        private boolean requireBase;
        private boolean baseUnavailable;
        private boolean guardDiagnosticReported;
        private boolean staleDiagnosticReported;
        private int directCount = SOURCE_COUNT - 1;
        private int requiredDirectCount = SOURCE_COUNT - 1;

        void arm(int nextRequestId, int baseGeneration, int[] directGenerations) {
            arm(nextRequestId, baseGeneration, directGenerations,
                    directGenerations == null ? 0 : directGenerations.length);
        }

        void arm(
                int nextRequestId, int baseGeneration, int[] directGenerations,
                int nextRequiredDirectCount) {
            arm(nextRequestId, baseGeneration, directGenerations,
                    nextRequiredDirectCount, true);
        }

        void arm(
                int nextRequestId, int baseGeneration, int[] directGenerations,
                int nextRequiredDirectCount, boolean nextRequireBase) {
            if (directGenerations == null) {
                throw new IllegalArgumentException("invalid reverse frame identity");
            }
            int[] sourceIndexes = new int[directGenerations.length];
            for (int index = 0; index < sourceIndexes.length; index++) {
                sourceIndexes[index] = index + 1;
            }
            arm(nextRequestId, baseGeneration, sourceIndexes, directGenerations,
                    nextRequiredDirectCount, nextRequireBase);
        }

        void arm(
                int nextRequestId, int baseGeneration, int[] sourceIndexes,
                int[] directGenerations, int nextRequiredDirectCount,
                boolean nextRequireBase) {
            if (nextRequestId <= 0 || baseGeneration < 0 || directGenerations == null
                    || sourceIndexes == null || sourceIndexes.length != directGenerations.length
                    || directGenerations.length > SOURCE_COUNT - 1
                    || nextRequiredDirectCount < 0
                    || nextRequiredDirectCount > directGenerations.length) {
                throw new IllegalArgumentException("invalid reverse frame identity");
            }
            requestId = nextRequestId;
            directCount = directGenerations.length;
            requiredDirectCount = nextRequiredDirectCount;
            Arrays.fill(generations, 0);
            Arrays.fill(requiredDirectSource, false);
            Arrays.fill(directSourceIndexes, 0);
            generations[SOURCE_BASE] = baseGeneration;
            requireBase = nextRequireBase && baseGeneration != 0;
            baseUnavailable = false;
            fresh[SOURCE_BASE] = baseGeneration == 0;
            discardNext[SOURCE_BASE] = baseGeneration != 0;
            for (int i = 0; i < directGenerations.length; i++) {
                int source = sourceIndexes[i];
                if (source <= SOURCE_BASE || source >= SOURCE_COUNT
                        || directGenerations[i] <= 0 || generations[source] != 0) {
                    throw new IllegalArgumentException("invalid reverse Surface generation");
                }
                generations[source] = directGenerations[i];
                directSourceIndexes[i] = source;
                requiredDirectSource[source] = i < nextRequiredDirectCount;
                fresh[source] = false;
                discardNext[source] = true;
            }
            for (int source = 1; source < SOURCE_COUNT; source++) {
                if (generations[source] == 0) {
                    discardNext[source] = false;
                    fresh[source] = true;
                }
            }
            readyPending = allFresh();
            readyEventRecorded = false;
            revealed = false;
            guardDiagnosticReported = false;
            staleDiagnosticReported = false;
        }

        void clear() {
            requestId = 0;
            readyPending = false;
            readyEventRecorded = false;
            revealed = false;
            guardDiagnosticReported = false;
            staleDiagnosticReported = false;
            for (int i = 0; i < SOURCE_COUNT; i++) {
                generations[i] = 0;
                discardNext[i] = false;
                fresh[i] = false;
            }
            directCount = SOURCE_COUNT - 1;
            requiredDirectCount = SOURCE_COUNT - 1;
            Arrays.fill(requiredDirectSource, false);
            Arrays.fill(directSourceIndexes, 0);
            requireBase = true;
            baseUnavailable = false;
        }

        int requestId() {
            return requestId;
        }

        int expectedGeneration(int source) {
            return validSource(source) ? generations[source] : 0;
        }

        int[] directSourceIndexes() {
            return Arrays.copyOf(directSourceIndexes, directCount);
        }

        boolean markBaseUnavailable(int expectedRequestId) {
            if (expectedRequestId <= 0 || expectedRequestId != requestId || requireBase) {
                return false;
            }
            baseUnavailable = true;
            fresh[SOURCE_BASE] = generations[SOURCE_BASE] == 0;
            discardNext[SOURCE_BASE] = generations[SOURCE_BASE] != 0;
            return true;
        }

        FrameResult frame(int frameRequestId, int source, int generation) {
            if (requestId <= 0 || !validSource(source)) return FrameResult.IGNORED;
            if (frameRequestId != requestId || generations[source] <= 0
                    || generation != generations[source]) {
                if (staleDiagnosticReported) return FrameResult.IGNORED;
                staleDiagnosticReported = true;
                return FrameResult.BLOCKED_STALE;
            }
            if (source == SOURCE_BASE && baseUnavailable) return FrameResult.IGNORED;
            if (readyPending && (requireBase || source != SOURCE_BASE || fresh[SOURCE_BASE])) {
                return FrameResult.IGNORED;
            }
            if (discardNext[source]) {
                discardNext[source] = false;
                if (guardDiagnosticReported) return FrameResult.IGNORED;
                guardDiagnosticReported = true;
                return FrameResult.BLOCKED_GUARD;
            }
            fresh[source] = true;
            if (readyPending) return FrameResult.ACCEPTED;
            if (!allFresh()) return FrameResult.ACCEPTED;
            readyPending = true;
            return FrameResult.READY;
        }

        boolean readyPending(int expectedRequestId, int baseGeneration, int[] directGenerations) {
            return readyPending && matches(expectedRequestId, baseGeneration, directGenerations);
        }

        boolean recordReadyEvent(
                int expectedRequestId, int baseGeneration, int[] directGenerations) {
            if (!readyPending(expectedRequestId, baseGeneration, directGenerations)
                    || readyEventRecorded) return false;
            readyEventRecorded = true;
            return true;
        }

        boolean readyEventRecorded(
                int expectedRequestId, int baseGeneration, int[] directGenerations) {
            return readyEventRecorded
                    && matches(expectedRequestId, baseGeneration, directGenerations);
        }

        boolean reveal(int expectedRequestId, int baseGeneration, int[] directGenerations) {
            if (!readyEventRecorded(expectedRequestId, baseGeneration, directGenerations)
                    || revealed) return false;
            revealed = true;
            return true;
        }

        boolean revealed() {
            return revealed;
        }

        private boolean allFresh() {
            if (requireBase && !fresh[SOURCE_BASE]) return false;
            for (int source = 1; source < SOURCE_COUNT; source++) {
                if (requiredDirectSource[source] && !fresh[source]) return false;
            }
            return true;
        }

        private boolean matches(
                int expectedRequestId, int baseGeneration, int[] directGenerations) {
            if (expectedRequestId != requestId || baseGeneration != generations[SOURCE_BASE]
                    || directGenerations == null
                    || directGenerations.length != directCount) return false;
            for (int i = 0; i < directGenerations.length; i++) {
                int source = directSourceIndexes[i];
                if (source <= 0 || source >= SOURCE_COUNT
                        || directGenerations[i] != generations[source]) return false;
            }
            return true;
        }

        private static boolean validSource(int source) {
            return source >= 0 && source < SOURCE_COUNT;
        }
    }

    private void applyModel() {
        applyModel(getWidth(), getHeight());
    }

    private void applyModel(int width, int height) {
        if (applyingOverlayConfiguration) return;
        applyEffectiveVisibility();
        if (handover == null) applyBorders();
        for (PaneView pane : panes) {
            boolean frontSource = effectiveSourceIsFront(pane.sourceIndex, sideMode,
                    frontLeftIntegrated, frontRightIntegrated);
            ReverseCameraLayout centerRawFallback = frontSource
                    ? frontRawFallbackModel : rawFallbackModel;
            ReverseCameraLayout.Rect rawCrop =
                    centerRawFallback.pane(pane.cameraIndex).sourceCrop;
            pane.texture.applyDewarpSourceRoi(
                    rawCrop.left, rawCrop.top, rawCrop.width, rawCrop.height);
        }
        if (width <= 0 || height <= 0) return;
        ReverseCameraLayout.PixelRect backgroundRect = ReverseCameraLayout.project(
                model.rectFor(ReverseCameraLayout.BACKGROUND_PANE_ID, displayTarget),
                width, height);
        applyFrameBounds(backgroundPane, backgroundRect);
        backgroundPane.setZ(0.0f);
        ReverseCameraLayout.PixelRect widgetRect = ReverseCameraLayout.project(
                model.rectFor(ReverseCameraLayout.WIDGET_PANE_ID, displayTarget),
                width, height);
        applyFrameBounds(sideSelector, widgetRect);
        sideSelector.setZ(5.0f);
        boolean centralFrontActive = usesCentralFrontSource();
        for (PaneView pane : panes) {
            boolean frontSource = effectiveSourceIsFront(pane.sourceIndex, sideMode,
                    frontLeftIntegrated, frontRightIntegrated);
            ReverseCameraLayout centerFallback = frontSource ? frontModel : model;
            ReverseCameraLayout centerRawFallback = frontSource
                    ? frontRawFallbackModel : rawFallbackModel;
            ReverseCameraLayout.Pane value = centerFallback.pane(pane.cameraIndex);
            ReverseCameraLayout.Rect rawCrop =
                    centerRawFallback.pane(pane.cameraIndex).sourceCrop;
            ReverseCameraLayout.Rect sourceCrop = sourceCropFor(
                    pane, centerFallback, centerRawFallback,
                    pane.cameraIndex == ReverseCameraLayout.REAR_CAMERA_INDEX
                            && !centralFrontActive
                            && rearSteeringShiftEnabled);
            ReverseCameraLayout.PixelRect baseRect = ReverseCameraLayout.project(
                    centerFallback.rectFor(pane.cameraIndex, displayTarget), width, height);
            if (handover == null) applyFrameBounds(pane, baseRect);
            pane.setZ(1.0f + model.zOrderFor(pane.cameraIndex, displayTarget));
            pane.applyTransform(sourceCrop, value.rotationDegrees, value.displayMode,
                    value.mirrorHorizontally, baseRect.width, baseRect.height);
        }
        if (centralFrontPane != null) {
            ReverseCameraLayout.Pane centerValue = frontModel.pane(
                    ReverseCameraLayout.REAR_CAMERA_INDEX);
            ReverseCameraLayout.Rect centerRawCrop = frontRawFallbackModel.pane(
                    ReverseCameraLayout.REAR_CAMERA_INDEX).sourceCrop;
            centralFrontPane.texture.applyDewarpSourceRoi(
                    centerRawCrop.left, centerRawCrop.top,
                    centerRawCrop.width, centerRawCrop.height);
            ReverseCameraLayout.Rect centerSourceCrop = sourceCropFor(
                    centralFrontPane, frontModel, frontRawFallbackModel,
                    centralFrontActive
                            && frontSteeringShiftEnabled);
            ReverseCameraLayout.PixelRect centerRect = ReverseCameraLayout.project(
                    frontModel.rectFor(ReverseCameraLayout.REAR_CAMERA_INDEX,
                            displayTarget), width, height);
            if (handover == null) applyFrameBounds(centralFrontPane, centerRect);
            centralFrontPane.setZ(1.1f + model.zOrderFor(
                    ReverseCameraLayout.REAR_CAMERA_INDEX, displayTarget));
            centralFrontPane.applyTransform(centerSourceCrop, centerValue.rotationDegrees,
                    centerValue.displayMode, centerValue.mirrorHorizontally,
                    centerRect.width, centerRect.height);
        }
    }

    /** Updates only the active central texture matrix; angle callbacks do not reapply the layout. */
    private void applyActiveSteeringTransform() {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) return;
        if (!usesCentralFrontSource()) {
            applyCentralSteeringTransform(
                    panes[0], model, rawFallbackModel, rearSteeringShiftEnabled, width, height);
        } else {
            applyCentralSteeringTransform(centralFrontPane, frontModel,
                    frontRawFallbackModel, frontSteeringShiftEnabled, width, height);
        }
    }

    private boolean usesCentralFrontSource() {
        return ReverseSteeringShift.usesCentralFrontSource(
                sideMode == ReverseSideSelectorView.MODE_FRONT,
                centralFrontIntegrated && centralFrontPane != null,
                centralFrontSourceEnabled);
    }

    private void applyCentralSteeringTransform(
            PaneView pane, ReverseCameraLayout calibrated,
            ReverseCameraLayout rawFallback, boolean shiftEnabled, int width, int height) {
        ReverseCameraLayout.Pane value = calibrated.pane(
                ReverseCameraLayout.REAR_CAMERA_INDEX);
        ReverseCameraLayout.Rect sourceCrop = sourceCropFor(
                pane, calibrated, rawFallback, shiftEnabled);
        ReverseCameraLayout.PixelRect bounds = ReverseCameraLayout.project(
                calibrated.rectFor(ReverseCameraLayout.REAR_CAMERA_INDEX, displayTarget),
                width, height);
        pane.applyTransform(sourceCrop, value.rotationDegrees, value.displayMode,
                value.mirrorHorizontally, bounds.width, bounds.height);
    }

    private ReverseCameraLayout.Rect sourceCropFor(
            PaneView pane, ReverseCameraLayout calibrated,
            ReverseCameraLayout rawFallback, boolean shiftEnabled) {
        return effectiveSourceCrop(calibrated, rawFallback, pane.dewarpConfig,
                pane.cameraIndex, pane.texture.usesRawFallback(), shiftEnabled,
                steeringAngleDegrees, steeringMinimumDegrees, steeringMaximumDegrees);
    }

    /** Applies projected bounds only when they differ, avoiding retained layout churn. */
    private static boolean applyFrameBounds(View view, ReverseCameraLayout.PixelRect rect) {
        if (view == null || rect == null) return false;
        int width = Math.max(1, rect.width);
        int height = Math.max(1, rect.height);
        FrameLayout.LayoutParams params =
                (FrameLayout.LayoutParams) view.getLayoutParams();
        if (params != null && params.width == width && params.height == height
                && params.leftMargin == rect.left && params.topMargin == rect.top) return false;
        if (params == null) params = new FrameLayout.LayoutParams(width, height);
        params.width = width;
        params.height = height;
        params.leftMargin = rect.left;
        params.topMargin = rect.top;
        view.setLayoutParams(params);
        return true;
    }

    private void applyActiveDewarpConfigs() {
        if (applyingOverlayConfiguration) return;
        applyPaneDewarpConfig(panes[0], rearDewarp);
        applyPaneDewarpConfig(panes[1], sideMode == ReverseSideSelectorView.MODE_FRONT
                && frontLeftIntegrated
                ? frontLeftDewarp : leftDewarp);
        applyPaneDewarpConfig(panes[2], sideMode == ReverseSideSelectorView.MODE_FRONT
                && frontRightIntegrated
                ? frontRightDewarp : rightDewarp);
        if (centralFrontPane != null) {
            applyPaneDewarpConfig(centralFrontPane, centralFrontDewarp);
        }
    }

    private void applyBorders() {
        if (applyingOverlayConfiguration) return;
        applyBorder(backgroundPane, CameraShellProtocol.ReverseOverlaySpec.BORDER_BACKGROUND, 0);
        applyBorder(sideSelector, CameraShellProtocol.ReverseOverlaySpec.BORDER_WIDGET,
                cornerRadiusDp);
        for (PaneView pane : panes) {
            boolean front = effectiveSourceIsFront(pane.sourceIndex, sideMode,
                    frontLeftIntegrated, frontRightIntegrated);
            int index = CameraShellProtocol.ReverseOverlaySpec.borderIndex(
                    pane.cameraIndex, front);
            pane.setBorder(borderDp[index], borderArgb[index]);
        }
        if (centralFrontPane != null) {
            int index = CameraShellProtocol.ReverseOverlaySpec.BORDER_FRONT;
            centralFrontPane.setBorder(borderDp[index], borderArgb[index]);
        }
    }

    private void applyBorder(View view, int index, int radiusDp) {
        GradientDrawable frame = new GradientDrawable();
        frame.setColor(Color.TRANSPARENT);
        frame.setCornerRadius(dp(radiusDp));
        if (borderDp[index] > 0) {
            frame.setStroke(Math.round(dp(borderDp[index])), borderArgb[index]);
        }
        view.setForeground(frame);
    }

    private static int[] defaultBorderColors() {
        int[] result = new int[CameraShellProtocol.ReverseOverlaySpec.BORDER_COUNT];
        java.util.Arrays.fill(result, CameraBorderSettings.DEFAULT_ARGB);
        return result;
    }

    private float dp(int value) {
        return value * getResources().getDisplayMetrics().density;
    }

    static boolean fallbackSourceIsFront(int sourceIndex, int sideMode) {
        return sourceIndex == 4 || (sideMode == ReverseSideSelectorView.MODE_FRONT
                && (sourceIndex == ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX
                || sourceIndex == ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX));
    }

    static boolean effectiveSourceIsFront(int sourceIndex, int sideMode,
            boolean frontLeftIntegrated, boolean frontRightIntegrated) {
        if (!fallbackSourceIsFront(sourceIndex, sideMode)) return false;
        if (sourceIndex == ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX) {
            return frontLeftIntegrated;
        }
        if (sourceIndex == ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX) {
            return frontRightIntegrated;
        }
        return true;
    }

    private void applyPaneDewarpConfig(PaneView pane, CameraDewarpConfig value) {
        boolean previousFront = pane.frontCalibration;
        pane.frontCalibration = effectiveSourceIsFront(pane.sourceIndex, sideMode,
                frontLeftIntegrated, frontRightIntegrated);
        boolean sourceChanged = previousFront != pane.frontCalibration;
        if (sourceChanged && callback != null) {
            callback.onReverseDewarpFallbackChanged(pane.cameraIndex, previousFront, false);
        }
        // Capture the role before applying config; renderer request-token checks reject old events.
        pane.applyDewarpConfig(value);
        if (sourceChanged && callback != null) {
            callback.onReverseDewarpFallbackChanged(
                    pane.cameraIndex, pane.frontCalibration, pane.texture.usesRawFallback());
        }
    }

    private void applyEffectiveVisibility() {
        if (applyingOverlayConfiguration) return;
        boolean tablet = displayTarget == CameraDisplayTarget.TABLET;
        if (previewBase != null) {
            previewBase.setVisibility(tablet ? View.VISIBLE : View.INVISIBLE);
        }
        if (!tablet && previewBaseCover != null) {
            previewBaseCover.setVisibility(View.INVISIBLE);
        } else if (tablet && !previewBaseRequired() && previewBaseCover != null) {
            previewBaseCover.setVisibility(View.VISIBLE);
        }
        boolean backgroundVisible = model.targetFor(
                ReverseCameraLayout.BACKGROUND_PANE_ID) == displayTarget
                && ReverseCameraLayout.isVisible(
                        visibilityMask, ReverseCameraLayout.BACKGROUND_PANE_ID);
        backgroundPane.setAlpha(backgroundVisible ? 1.0f : 0.0f);
        boolean centerVisible = isPaneEligibleOnDisplay(
                model, ReverseCameraLayout.REAR_CAMERA_INDEX, displayTarget, visibilityMask);
        boolean centralFrontAvailable = centerVisible
                && centralFrontIntegrated && centralFrontSourceEnabled
                && centralFrontPane != null;
        boolean centralFrontRequested = centralFrontAvailable
                && sideMode == ReverseSideSelectorView.MODE_FRONT;
        boolean centralFrontVisible = centralFrontAvailable && selectCentralFront(
                centralFrontRequested, centralFrontDisplayed,
                centralFrontFrameReady && centralFrontPane.frameFresh, panes[0].frameFresh);
        centralFrontDisplayed = centralFrontVisible;
        boolean front = sideMode == ReverseSideSelectorView.MODE_FRONT;
        boolean leftEligible = isPaneEligibleOnDisplay(
                model, ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX, displayTarget, visibilityMask);
        boolean rightEligible = isPaneEligibleOnDisplay(
                model, ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX, displayTarget, visibilityMask);
        boolean preReveal = frameBarrier.requestId() > 0 && !frameBarrier.revealed();
        setPaneTargetActive(panes[0], shouldActivatePane(
                model, ReverseCameraLayout.REAR_CAMERA_INDEX, displayTarget, visibilityMask,
                preReveal, !centralFrontRequested || !centralFrontVisible));
        setPaneTargetActive(panes[1], shouldActivatePane(
                model, ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX, displayTarget,
                visibilityMask, preReveal, true));
        setPaneTargetActive(panes[2], shouldActivatePane(
                model, ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX, displayTarget,
                visibilityMask, preReveal, true));
        if (centralFrontPane != null) {
            setPaneTargetActive(centralFrontPane, centralFrontRequested || centralFrontVisible);
        }
        panes[0].setAlpha(centerVisible && !centralFrontVisible && panes[0].frameFresh
                ? 1.0f : 0.0f);
        if (centralFrontPane != null) {
            centralFrontPane.setAlpha(centralFrontVisible ? 1.0f : 0.0f);
        }
        BlindSpotCameraView.syncDirectVisibility(panes[0].texture,
                centralFrontPane == null ? null : centralFrontPane.texture);
        panes[1].setAlpha(leftEligible && panes[1].frameFresh ? 1.0f : 0.0f);
        panes[2].setAlpha(rightEligible && panes[2].frameFresh ? 1.0f : 0.0f);
        sideSelector.setEffectiveVisibility(
                leftEligible, rightEligible, front ? centralFrontVisible : centerVisible);
        sideSelector.setVisibility(widgetVisible && widgetAvailable
                && model.targetFor(ReverseCameraLayout.WIDGET_PANE_ID) == displayTarget
                ? View.VISIBLE : View.GONE);
    }

    /** Keep the live outgoing source until the requested source passes its existing fresh-frame gate. */
    static boolean selectCentralFront(
            boolean requestFront, boolean showingFront, boolean frontReady, boolean rearReady) {
        return frontReady && (requestFront || showingFront && !rearReady);
    }

    private void setPaneTargetActive(PaneView pane, boolean active) {
        if (pane == null) return;
        if (pane.targetActive == active) return;
        pane.targetActive = active;
        pane.frameFresh = false;
        pane.discardNextFrame = true;
        pane.cover.setVisibility(View.VISIBLE);
        if (pane.surface != null && pane.surface.isValid() && callback != null) {
            callback.onReverseTargetActive(pane.sourceIndex, pane.generation, active);
        }
    }

    private void resetPaneFreshness() {
        if (handover != null && handover.staged) handover.abandon(true);
        centralFrontDisplayed = false;
        for (PaneView pane : panes) {
            pane.frameFresh = false;
            pane.discardNextFrame = true;
            pane.cover.setVisibility(View.VISIBLE);
        }
        if (centralFrontPane != null) {
            centralFrontPane.frameFresh = false;
            centralFrontPane.discardNextFrame = true;
            centralFrontPane.cover.setVisibility(View.VISIBLE);
        }
    }

    private PaneView ensureCentralFrontPane() {
        if (centralFrontPane != null) return centralFrontPane;
        centralFrontPane = addPane(
                ReverseCameraLayout.REAR_CAMERA_INDEX,
                4, CameraDewarpConfig.LENS_FRONT);
        centralFrontPane.texture.setAutomaticBufferQuality(automaticBufferQuality);
        centralFrontPane.texture.setForceDewarpPipeline(forceDewarpPipeline);
        centralFrontPane.texture.setFusedOutput(fusedOutput);
        centralFrontPane.setCornerRadiusDp(cornerRadiusDp);
        centralFrontPane.setAlpha(0.0f);
        applyModel();
        return centralFrontPane;
    }

    private void resetCentralFrontFreshness() {
        centralFrontFrameReady = false;
        centralFrontDiscardNextFrame = centralFrontSourceEnabled;
        applyEffectiveVisibility();
    }

    private static ReverseCameraLayout withCentralAndSideCalibration(
            ReverseCameraLayout shared, ReverseCameraLayout calibration) {
        ReverseCameraLayout result = ReverseCameraLayout.withSideCalibration(
                shared, calibration);
        ReverseCameraLayout.Pane calibrated = calibration.pane(
                ReverseCameraLayout.REAR_CAMERA_INDEX);
        ReverseCameraLayout.Pane target = result.pane(
                ReverseCameraLayout.REAR_CAMERA_INDEX);
        result = ReverseCameraLayout.withPane(result,
                ReverseCameraLayout.REAR_CAMERA_INDEX, target.destination,
                calibrated.sourceCrop, calibrated.rotationDegrees);
        result = ReverseCameraLayout.withDisplayMode(result,
                ReverseCameraLayout.REAR_CAMERA_INDEX, calibrated.displayMode);
        return ReverseCameraLayout.withMirrorHorizontally(result,
                ReverseCameraLayout.REAR_CAMERA_INDEX, calibrated.mirrorHorizontally);
    }

    static final class SurfaceBundle {
        final int requestId;
        final int[] sourceIndexes;
        /** Direct source generations, in sourceIndexes order. */
        final int[] generations;
        /** Frame identity, with the optional Tablet panorama generation prepended. */
        final int[] frameGenerations;
        final Surface[] surfaces;
        final Surface panoramaSurface;

        SurfaceBundle(
                int requestId, int[] sourceIndexes, int[] generations, Surface[] surfaces) {
            this(requestId, sourceIndexes, generations, generations.clone(), surfaces, null);
        }

        SurfaceBundle(
                int requestId, int[] sourceIndexes, int[] generations,
                int[] frameGenerations, Surface[] surfaces, Surface panoramaSurface) {
            this.requestId = requestId;
            this.sourceIndexes = sourceIndexes;
            this.generations = generations;
            this.frameGenerations = frameGenerations;
            this.surfaces = surfaces;
            this.panoramaSurface = panoramaSurface;
        }
    }

    private static final class PaneView extends FrameLayout {
        final int cameraIndex;
        final int sourceIndex;
        final BlindSpotCameraView texture;
        final CropMaskView cropMask;
        final View cover;
        CameraDewarpConfig dewarpConfig;
        boolean frontCalibration;
        Surface surface;
        int generation;
        boolean targetActive;
        boolean frameFresh;
        boolean stagingLayout;
        boolean discardNextFrame = true;
        ReverseCameraLayout.Rect crop = ReverseCameraLayout.sourceCrop(0, 0, 1, 1);
        int rotationDegrees;
        int displayMode = ReverseCameraLayout.DEFAULT_DISPLAY_MODE;
        boolean mirrorHorizontally = true;
        int cornerRadiusDp = DEFAULT_CORNER_RADIUS_DP;

        PaneView(Context context, int cameraIndex, int sourceIndex, int dewarpLens) {
            super(context);
            this.cameraIndex = cameraIndex;
            this.sourceIndex = sourceIndex;
            frontCalibration = fallbackSourceIsFront(sourceIndex, ReverseSideSelectorView.MODE_REAR);
            dewarpConfig = CameraDewarpConfig.disabled(
                    dewarpLens);
            setClipChildren(true);
            setClipToOutline(true);
            setOutlineProvider(ViewOutlineProvider.BACKGROUND);
            GradientDrawable background = new GradientDrawable();
            background.setColor(Color.BLACK);
            background.setCornerRadius(dp(context, DEFAULT_CORNER_RADIUS_DP));
            setBackground(background);

            texture = new BlindSpotCameraView(context);
            texture.setOpaque(true);
            texture.setExternalTransform(true);
            texture.bindPanoramaIndex(sourceIndex, () -> applyTransform(crop, rotationDegrees, displayMode, mirrorHorizontally));
            addView(texture, new FrameLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            cropMask = new CropMaskView(context);
            addView(cropMask, new FrameLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            cover = new View(context);
            cover.setBackgroundColor(Color.BLACK);
            addView(cover, new FrameLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            addOnLayoutChangeListener((view, left, top, right, bottom,
                    oldLeft, oldTop, oldRight, oldBottom) ->
                    applyTransform(crop, rotationDegrees, displayMode, mirrorHorizontally));
        }

        void attachOutput(boolean needed) {
            if (needed == (texture.getParent() == this)) return;
            if (needed) addView(texture, 0);
            else removeView(texture);
        }

        void applyDewarpConfig(CameraDewarpConfig value) {
            if (value == null) throw new IllegalArgumentException("dewarp config is required");
            dewarpConfig = value;
            texture.applyDewarpConfig(value);
        }

        void applyTransform(
                ReverseCameraLayout.Rect value, int degrees, int nextDisplayMode,
                boolean mirror) {
            applyTransform(value, degrees, nextDisplayMode, mirror, getWidth(), getHeight());
        }

        void applyTransform(
                ReverseCameraLayout.Rect value, int degrees, int nextDisplayMode,
                boolean mirror, int targetWidth, int targetHeight) {
            crop = value;
            rotationDegrees = CameraRotation.clamp(degrees);
            displayMode = ReverseCameraLayout.normalizeDisplayMode(nextDisplayMode);
            mirrorHorizontally = mirror;
            int width = targetWidth;
            int height = targetHeight;
            if (width <= 0 || height <= 0) return;

            int safeMode = ReverseCameraLayout.normalizeDisplayMode(nextDisplayMode);
            ReverseCameraLayout.PixelRect fitted = fittedTextureBounds(
                    value, width, height, rotationDegrees, safeMode, sourceIndex);
            FrameLayout.LayoutParams textureParams =
                    (FrameLayout.LayoutParams) texture.getLayoutParams();
            if (!stagingLayout && (textureParams.width != fitted.width || textureParams.height != fitted.height
                    || textureParams.leftMargin != fitted.left
                    || textureParams.topMargin != fitted.top)) {
                textureParams.width = fitted.width;
                textureParams.height = fitted.height;
                textureParams.leftMargin = fitted.left;
                textureParams.topMargin = fitted.top;
                texture.setLayoutParams(textureParams);
            }
            Matrix transform = new Matrix();
            int cameraMode = cameraRotationMode(safeMode);
            texture.setOutputCrop(DirectCameraCrop.requireUiGeometry(
                    value.left, value.top, value.width, value.height, rotationDegrees, cameraMode),
                    fitted.width, fitted.height);
            RectF destination = new RectF(0, 0, fitted.width, fitted.height);
            CameraRotation.setSourceCropTransformForInput(
                    transform, value.left, value.top, value.width, value.height,
                    destination, rotationDegrees, cameraMode,
                    texture.sourceWidth(), texture.sourceHeight(), fitted.width, fitted.height,
                    mirrorHorizontally);
            float[] transformed = CameraRotation.transformedCropCornersForInput(
                    value.left, value.top, value.width, value.height,
                    destination, rotationDegrees, cameraMode,
                    texture.sourceWidth(), texture.sourceHeight(), fitted.width, fitted.height,
                    mirrorHorizontally);
            for (int i = 0; i + 1 < transformed.length; i += 2) {
                transformed[i] += fitted.left;
                transformed[i + 1] += fitted.top;
            }
            if (!stagingLayout) cropMask.setCrop(transformed);
            texture.setRotation(0.0f);
            texture.setScaleX(1.0f);
            texture.setScaleY(1.0f);
            texture.setTransform(transform, fitted.width, fitted.height);
        }

        void setCornerRadiusDp(int value) {
            cornerRadiusDp = value;
            GradientDrawable background = new GradientDrawable();
            background.setColor(Color.BLACK);
            background.setCornerRadius(dp(getContext(), value));
            setBackground(background);
            invalidateOutline();
        }

        void setBorder(int widthDp, int colorArgb) {
            CameraShellProtocol.validateBorder(widthDp, colorArgb);
            GradientDrawable frame = new GradientDrawable();
            frame.setColor(Color.TRANSPARENT);
            frame.setCornerRadius(dp(getContext(), cornerRadiusDp));
            if (widthDp > 0) {
                frame.setStroke(Math.round(dp(getContext(), widthDp)), colorArgb);
            }
            setForeground(frame);
        }

        private static float dp(Context context, int value) {
            return value * context.getResources().getDisplayMetrics().density;
        }
    }

}
