package com.byd.extend;

import android.os.IBinder;
import android.os.Parcel;

final class CameraShellProtocol {
    static final String SERVICE_NAME = "byd_extend_camera";
    static final String PROCESS_NAME = "bydextend_camera";
    static final String HELPER_CLASS =
            "com.byd.extend.CameraShellMain";
    static final String DESCRIPTOR =
            "com.byd.extend.ICameraShell";
    static final String CALLBACK_DESCRIPTOR =
            "com.byd.extend.ICameraShellCallback";
    static final String LOCK_PATH = "/data/local/tmp/bydextend_camera.lock";
    static final String LOG_PATH = "/data/local/tmp/bydextend_camera.log";
    static final int VERSION = 56;

    static final int TX_PING = IBinder.FIRST_CALL_TRANSACTION;
    static final int TX_REGISTER_CALLBACK = IBinder.FIRST_CALL_TRANSACTION + 1;
    static final int TX_OPEN = IBinder.FIRST_CALL_TRANSACTION + 2;
    static final int TX_CLOSE = IBinder.FIRST_CALL_TRANSACTION + 3;
    static final int TX_SHUTDOWN = IBinder.FIRST_CALL_TRANSACTION + 4;
    static final int TX_OVERLAY_PREPARE = IBinder.FIRST_CALL_TRANSACTION + 5;
    static final int TX_OVERLAY_ACQUIRE_SURFACE = IBinder.FIRST_CALL_TRANSACTION + 6;
    static final int TX_OVERLAY_ARM_FRAME = IBinder.FIRST_CALL_TRANSACTION + 7;
    static final int TX_OVERLAY_SET_VISIBLE = IBinder.FIRST_CALL_TRANSACTION + 8;
    static final int TX_OVERLAY_CLOSE = IBinder.FIRST_CALL_TRANSACTION + 9;
    static final int TX_OVERLAY_SET_WARNING = IBinder.FIRST_CALL_TRANSACTION + 10;
    static final int TX_REVERSE_PREPARE = IBinder.FIRST_CALL_TRANSACTION + 11;
    static final int TX_REVERSE_ACQUIRE_SURFACES = IBinder.FIRST_CALL_TRANSACTION + 12;
    static final int TX_REVERSE_ARM_FRAMES = IBinder.FIRST_CALL_TRANSACTION + 13;
    static final int TX_REVERSE_SET_VISIBLE = IBinder.FIRST_CALL_TRANSACTION + 14;
    static final int TX_REVERSE_CLOSE = IBinder.FIRST_CALL_TRANSACTION + 15;
    static final int TX_UPDATE_VISUALS = IBinder.FIRST_CALL_TRANSACTION + 16;
    /** Updates one Reverse pane mask without rebuilding the host or camera inputs. */
    static final int TX_REVERSE_UPDATE_VISIBILITY = IBinder.FIRST_CALL_TRANSACTION + 17;
    /** Toggles the active Reverse front/rear selector for one current request. */
    static final int TX_REVERSE_TOGGLE_MODE = IBinder.FIRST_CALL_TRANSACTION + 18;
    /** Selects one Reverse front/rear mode for one current request. */
    static final int TX_REVERSE_SET_MODE = IBinder.FIRST_CALL_TRANSACTION + 19;
    static final int TX_CONFIGURE_LOGGING = IBinder.FIRST_CALL_TRANSACTION + 20;
    static final int TX_REVERSE_STEERING = IBinder.FIRST_CALL_TRANSACTION + 21;
    static final int TX_REVERSE_HIDE_BATCH = IBinder.FIRST_CALL_TRANSACTION + 22;
    static final int TX_BLIND_CLOSE_BATCH = IBinder.FIRST_CALL_TRANSACTION + 23;
    static final int TX_PANORAMA_GEOMETRY = IBinder.FIRST_CALL_TRANSACTION + 24;
    static final int CAP_REVERSE_TOGGLE_MODE = 1;
    static final int CB_EVENT = IBinder.FIRST_CALL_TRANSACTION;

    static final int PREPARE_OK = 0;
    static final int PREPARE_RESTART_REQUIRED = 1;
    static final int PREPARE_DEFERRED = 2;

    static final class PrepareRestartRequired extends IllegalStateException {
        final String reason;
        final Object[] diagnosticFields;

        PrepareRestartRequired(String reason) {
            this(reason, new Object[0]);
        }

        PrepareRestartRequired(String reason, Object... diagnosticFields) {
            super("camera host restart required: " + reason);
            this.reason = reason == null || reason.isEmpty() ? "incompatible" : reason;
            this.diagnosticFields = diagnosticFields == null
                    ? new Object[0] : diagnosticFields.clone();
        }
    }

    static final int WARNING_MODE_OFF = 0;
    static final int WARNING_MODE_CONSTANT = 1;
    static final int WARNING_MODE_PULSE = 2;
    static final int WARNING_EDGE_NONE = 0;
    static final int WARNING_EDGE_LEFT = 1;
    static final int WARNING_EDGE_RIGHT = 2;

    private CameraShellProtocol() {}

    static boolean isCallerAllowed(int actualUid, int appUid) {
        return actualUid == appUid || actualUid == 2000;
    }

    static void validateVisualStyle(int cornerRadiusDp, int transparencyPercent) {
        if (cornerRadiusDp < 0 || cornerRadiusDp > 48) {
            throw new IllegalArgumentException("invalid camera corner radius");
        }
        requireTransparencyPercent(transparencyPercent);
    }

    static void validateWarning(
            int cameraId, int requestId, int surfaceGeneration, int edge, int mode) {
        if (!CameraProfile.of(cameraId).rear()) {
            throw new IllegalArgumentException("warning is rear-camera only");
        }
        if (requestId <= 0 || surfaceGeneration <= 0) {
            throw new IllegalArgumentException("invalid warning request identity");
        }
        if (edge == WARNING_EDGE_NONE && mode == WARNING_MODE_OFF) return;
        if ((edge != WARNING_EDGE_LEFT && edge != WARNING_EDGE_RIGHT)
                || (mode != WARNING_MODE_CONSTANT && mode != WARNING_MODE_PULSE)) {
            throw new IllegalArgumentException("invalid warning edge/mode");
        }
    }

    static void validateWarning(int requestId, int surfaceGeneration, int edge, int mode) {
        validateWarning(CameraProfile.REAR_LEFT,
                requestId, surfaceGeneration, edge, mode);
    }

    static final class OverlaySpec {
        // Touchability remains Mirror-only; every configured camera may use this inner frame.
        int borderDp;
        int borderArgb = CameraBorderSettings.DEFAULT_ARGB;
        final int cameraId;
        final int requestId;
        final int target;
        final int width;
        final int height;
        final int x;
        final int y;
        final float cropLeft;
        final float cropTop;
        final float cropWidth;
        final float cropHeight;
        final int cropAspectMode;
        final int rotationDegrees;
        final int rotationMode;
        final int cornerRadiusDp;
        final int bufferQuality;
        final boolean mirrorHorizontally;
        final int transparencyPercent;
        final CameraDewarpConfig dewarp;
        final DirectCameraCrop rawFallbackCrop;

        OverlaySpec(
                int requestId, int target, int width, int height, int x, int y,
                float cropLeft, float cropTop, float cropWidth, float cropHeight,
                int cropAspectMode) {
            this(CameraProfile.REAR_LEFT, requestId, target, width, height, x, y,
                    cropLeft, cropTop, cropWidth, cropHeight, cropAspectMode,
                    CameraRotation.DEFAULT_DEGREES, CameraRotation.MODE_FIT,
                    8, CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_LEFT));
        }

        OverlaySpec(
                int cameraId, int requestId, int target, int width, int height, int x, int y,
                float cropLeft, float cropTop, float cropWidth, float cropHeight,
                int cropAspectMode, int cornerRadiusDp) {
            this(cameraId, requestId, target, width, height, x, y,
                    cropLeft, cropTop, cropWidth, cropHeight, cropAspectMode,
                    CameraRotation.DEFAULT_DEGREES, CameraRotation.MODE_FIT, cornerRadiusDp,
                    CameraDewarpConfig.disabled(
                    lensForOverlayId(cameraId)));
        }

        OverlaySpec(
                int cameraId, int requestId, int target, int width, int height, int x, int y,
                float cropLeft, float cropTop, float cropWidth, float cropHeight,
                int cropAspectMode, int rotationDegrees, int cornerRadiusDp) {
            this(cameraId, requestId, target, width, height, x, y,
                    cropLeft, cropTop, cropWidth, cropHeight, cropAspectMode,
                    rotationDegrees, CameraRotation.MODE_FIT, cornerRadiusDp,
                    CameraDewarpConfig.disabled(
                    lensForOverlayId(cameraId)));
        }

        OverlaySpec(
                int cameraId, int requestId, int target, int width, int height, int x, int y,
                float cropLeft, float cropTop, float cropWidth, float cropHeight,
                int cropAspectMode, int rotationDegrees, int cornerRadiusDp,
                CameraDewarpConfig dewarp) {
            this(cameraId, requestId, target, width, height, x, y,
                    cropLeft, cropTop, cropWidth, cropHeight, cropAspectMode,
                    rotationDegrees, CameraRotation.MODE_FIT, cornerRadiusDp, dewarp);
        }

        OverlaySpec(
                int cameraId, int requestId, int target, int width, int height, int x, int y,
                float cropLeft, float cropTop, float cropWidth, float cropHeight,
                int cropAspectMode, int rotationDegrees, int rotationMode,
                int cornerRadiusDp, CameraDewarpConfig dewarp) {
            this(cameraId, requestId, target, width, height, x, y,
                    cropLeft, cropTop, cropWidth, cropHeight, cropAspectMode,
                    rotationDegrees, rotationMode, cornerRadiusDp, dewarp,
                    DirectCameraCrop.of(cropLeft, cropTop, cropWidth, cropHeight,
                            cropAspectMode, rotationDegrees, rotationMode));
        }

        OverlaySpec(
                int cameraId, int requestId, int target, int width, int height, int x, int y,
                float cropLeft, float cropTop, float cropWidth, float cropHeight,
                int cropAspectMode, int rotationDegrees, int rotationMode,
                int cornerRadiusDp, CameraDewarpConfig dewarp,
                DirectCameraCrop rawFallbackCrop) {
            this(cameraId, requestId, target, width, height, x, y,
                    cropLeft, cropTop, cropWidth, cropHeight, cropAspectMode,
                    rotationDegrees, rotationMode, cornerRadiusDp, dewarp,
                    rawFallbackCrop, CameraBufferQuality.DEFAULT);
        }

        OverlaySpec(
                int cameraId, int requestId, int target, int width, int height, int x, int y,
                float cropLeft, float cropTop, float cropWidth, float cropHeight,
                int cropAspectMode, int rotationDegrees, int rotationMode,
                int cornerRadiusDp, CameraDewarpConfig dewarp,
                DirectCameraCrop rawFallbackCrop, int bufferQuality) {
            this(cameraId, requestId, target, width, height, x, y,
                    cropLeft, cropTop, cropWidth, cropHeight, cropAspectMode,
                    rotationDegrees, rotationMode, cornerRadiusDp, dewarp,
                    rawFallbackCrop, bufferQuality, false, 0);
        }

        OverlaySpec(
                int cameraId, int requestId, int target, int width, int height, int x, int y,
                float cropLeft, float cropTop, float cropWidth, float cropHeight,
                int cropAspectMode, int rotationDegrees, int rotationMode,
                int cornerRadiusDp, CameraDewarpConfig dewarp,
                DirectCameraCrop rawFallbackCrop, int bufferQuality,
                boolean mirrorHorizontally) {
            this(cameraId, requestId, target, width, height, x, y,
                    cropLeft, cropTop, cropWidth, cropHeight, cropAspectMode,
                    rotationDegrees, rotationMode, cornerRadiusDp, dewarp,
                    rawFallbackCrop, bufferQuality, mirrorHorizontally, 0);
        }

        OverlaySpec(
                int cameraId, int requestId, int target, int width, int height, int x, int y,
                float cropLeft, float cropTop, float cropWidth, float cropHeight,
                int cropAspectMode, int rotationDegrees, int rotationMode,
                int cornerRadiusDp, CameraDewarpConfig dewarp,
                DirectCameraCrop rawFallbackCrop, int bufferQuality,
                boolean mirrorHorizontally, int transparencyPercent) {
            this.cameraId = cameraId;
            this.requestId = requestId;
            this.target = target;
            this.width = width;
            this.height = height;
            this.x = x;
            this.y = y;
            this.cropLeft = cropLeft;
            this.cropTop = cropTop;
            this.cropWidth = cropWidth;
            this.cropHeight = cropHeight;
            this.cropAspectMode = cropAspectMode;
            this.rotationDegrees = rotationDegrees;
            this.rotationMode = rotationMode;
            this.cornerRadiusDp = cornerRadiusDp;
            this.bufferQuality = bufferQuality;
            this.dewarp = dewarp == null
                    ? CameraDewarpConfig.disabled(
                    lensForOverlayId(cameraId))
                    : dewarp;
            if (rawFallbackCrop == null) {
                throw new IllegalArgumentException("raw fallback crop is required");
            }
            this.mirrorHorizontally = mirrorHorizontally;
            this.transparencyPercent = requireTransparencyPercent(transparencyPercent);
            this.rawFallbackCrop = rawFallbackCrop.withMirrorHorizontally(mirrorHorizontally);
        }

        void writeToParcel(Parcel parcel) {
            parcel.writeInt(cameraId);
            parcel.writeInt(requestId);
            parcel.writeInt(target);
            parcel.writeInt(width);
            parcel.writeInt(height);
            parcel.writeInt(x);
            parcel.writeInt(y);
            parcel.writeFloat(cropLeft);
            parcel.writeFloat(cropTop);
            parcel.writeFloat(cropWidth);
            parcel.writeFloat(cropHeight);
            parcel.writeInt(cropAspectMode);
            parcel.writeInt(rotationDegrees);
            parcel.writeInt(rotationMode);
            parcel.writeInt(cornerRadiusDp);
            writeDewarp(parcel, dewarp);
            writeCrop(parcel, rawFallbackCrop);
            parcel.writeInt(bufferQuality);
            parcel.writeInt(mirrorHorizontally ? 1 : 0);
            parcel.writeInt(transparencyPercent);
            parcel.writeInt(borderDp);
            parcel.writeInt(borderArgb);
        }

        static OverlaySpec readFromParcel(Parcel parcel) {
            int cameraId = parcel.readInt();
            int requestId = parcel.readInt();
            int target = parcel.readInt();
            int width = parcel.readInt();
            int height = parcel.readInt();
            int x = parcel.readInt();
            int y = parcel.readInt();
            float cropLeft = parcel.readFloat();
            float cropTop = parcel.readFloat();
            float cropWidth = parcel.readFloat();
            float cropHeight = parcel.readFloat();
            int cropAspectMode = parcel.readInt();
            int rotationDegrees = parcel.readInt();
            int rotationMode = parcel.readInt();
            int cornerRadiusDp = parcel.readInt();
            CameraDewarpConfig dewarp = readDewarp(parcel);
            DirectCameraCrop rawFallbackCrop = readCrop(parcel);
            int bufferQuality = parcel.readInt();
            boolean mirrorHorizontally = readBoolean(parcel);
            int transparencyPercent = parcel.readInt();
            OverlaySpec result = new OverlaySpec(
                    cameraId, requestId, target, width, height, x, y,
                    cropLeft, cropTop, cropWidth, cropHeight, cropAspectMode,
                    rotationDegrees, rotationMode, cornerRadiusDp, dewarp,
                    rawFallbackCrop, bufferQuality, mirrorHorizontally, transparencyPercent);
            result.borderDp = parcel.readInt();
            result.borderArgb = parcel.readInt();
            return result;
        }

        void validate(int displayWidth, int displayHeight) {
            CameraOverlayProfile profile = CameraOverlayProfile.of(cameraId);
            validateBorder(borderDp, borderArgb);
            if (requestId <= 0) throw new IllegalArgumentException("invalid request id");
            if (!CameraDisplayTarget.isValid(target)) {
                throw new IllegalArgumentException("invalid display target");
            }
            if (profile.parking() && target != CameraDisplayTarget.TABLET) {
                throw new IllegalArgumentException("parking overlay must target tablet");
            }
            if (width <= 0 || height <= 0 || x < 0 || y < 0
                    || width > displayWidth || height > displayHeight
                    || x > displayWidth - width || y > displayHeight - height) {
                throw new IllegalArgumentException("overlay geometry outside display");
            }
            SourceCropPolicy.requireValid(
                    cropLeft, cropTop, cropWidth, cropHeight);
            if (cropAspectMode < DirectCameraCrop.ASPECT_FOUR_THREE
                    || cropAspectMode > DirectCameraCrop.ASPECT_FREE) {
                throw new IllegalArgumentException("invalid crop aspect mode");
            }
            if (!CameraRotation.isValid(rotationDegrees)) {
                throw new IllegalArgumentException("invalid camera rotation");
            }
            if (!CameraRotation.isValidMode(rotationMode)) {
                throw new IllegalArgumentException("invalid camera rotation mode");
            }
            if (cornerRadiusDp < 0 || cornerRadiusDp > 48) {
                throw new IllegalArgumentException("invalid corner radius");
            }
            if (!CameraBufferQuality.isValid(bufferQuality)) {
                throw new IllegalArgumentException("invalid camera buffer quality");
            }
            requireTransparencyPercent(transparencyPercent);
            if (!validOverlayLens(profile.id, dewarp.lens)) {
                throw new IllegalArgumentException("dewarp lens does not match camera");
            }
            validateCrop(rawFallbackCrop);
        }

        DirectCameraCrop crop() {
            return DirectCameraCrop.of(
                    cropLeft, cropTop, cropWidth, cropHeight,
                    cropAspectMode, rotationDegrees, rotationMode)
                    .withMirrorHorizontally(mirrorHorizontally);
        }

        private static boolean finite(float value) {
            return !Float.isNaN(value) && !Float.isInfinite(value);
        }

        private static void validateCrop(DirectCameraCrop crop) {
            SourceCropPolicy.requireValid(
                    crop.left, crop.top, crop.width, crop.height);
            if (crop.aspectMode < DirectCameraCrop.ASPECT_FOUR_THREE
                    || crop.aspectMode > DirectCameraCrop.ASPECT_FREE
                    || !CameraRotation.isValid(crop.rotationDegrees)
                    || !CameraRotation.isValidMode(crop.rotationMode)) {
                throw new IllegalArgumentException("invalid raw fallback crop");
            }
        }
    }

    static final class ReverseOverlaySpec {
        static final int BORDER_BACKGROUND = 0;
        static final int BORDER_WIDGET = 1;
        static final int BORDER_REAR = 2;
        static final int BORDER_LEFT = 3;
        static final int BORDER_RIGHT = 4;
        static final int BORDER_FRONT = 5;
        static final int BORDER_FRONT_LEFT = 6;
        static final int BORDER_FRONT_RIGHT = 7;
        static final int BORDER_COUNT = 8;

        final int[] borderDp = new int[BORDER_COUNT];
        final int[] borderArgb = defaultBorderColors();
        final int requestId;
        final ReverseCameraLayout layout;
        final ReverseCameraLayout rawFallbackLayout;
        final int cornerRadiusDp;
        final int bufferQuality;
        final int visibilityMask;
        final int transparencyPercent;
        final CameraDewarpConfig rearDewarp;
        final CameraDewarpConfig leftDewarp;
        final CameraDewarpConfig rightDewarp;
        final ReverseCameraLayout frontLayout;
        final ReverseCameraLayout frontRawFallbackLayout;
        final CameraDewarpConfig frontLeftDewarp;
        final CameraDewarpConfig frontRightDewarp;
        final boolean frontLeftIntegrated;
        final boolean frontRightIntegrated;
        final CameraDewarpConfig centralFrontDewarp;
        final boolean centralFrontIntegrated;
        final boolean widgetVisible;
        /** Enables automatic Front selection without making the selector widget visible. */
        final boolean switchByGear;
        final boolean rearDirectionGuidelines;
        final boolean frontDirectionGuidelines;
        final boolean rearSteeringShift;
        final boolean frontSteeringShift;
        int initialMode = ReverseGearSessionPolicy.MODE_REAR;
        String frontSelectorLabel = "Front";
        String rearSelectorLabel = "Rear";

        ReverseOverlaySpec(int requestId, ReverseCameraLayout layout) {
            this(requestId, layout, 8,
                    CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_REAR),
                    CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_LEFT),
                    CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_RIGHT));
        }

        ReverseOverlaySpec(int requestId, ReverseCameraLayout layout, int cornerRadiusDp) {
            this(requestId, layout, cornerRadiusDp,
                    CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_REAR),
                    CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_LEFT),
                    CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_RIGHT));
        }

        ReverseOverlaySpec(
                int requestId, ReverseCameraLayout layout, int cornerRadiusDp,
                CameraDewarpConfig rearDewarp,
                CameraDewarpConfig leftDewarp,
                CameraDewarpConfig rightDewarp) {
            this(requestId, layout, layout, cornerRadiusDp,
                    rearDewarp, leftDewarp, rightDewarp);
        }

        ReverseOverlaySpec(
                int requestId, ReverseCameraLayout layout,
                ReverseCameraLayout rawFallbackLayout, int cornerRadiusDp,
                CameraDewarpConfig rearDewarp,
                CameraDewarpConfig leftDewarp,
                CameraDewarpConfig rightDewarp) {
            this(requestId, layout, rawFallbackLayout, cornerRadiusDp,
                    rearDewarp, leftDewarp, rightDewarp,
                    CameraBufferQuality.DEFAULT);
        }

        ReverseOverlaySpec(
                int requestId, ReverseCameraLayout layout,
                ReverseCameraLayout rawFallbackLayout, int cornerRadiusDp,
                CameraDewarpConfig rearDewarp,
                CameraDewarpConfig leftDewarp,
                CameraDewarpConfig rightDewarp,
                int bufferQuality) {
            this(requestId, layout, rawFallbackLayout, cornerRadiusDp,
                    rearDewarp, leftDewarp, rightDewarp,
                    bufferQuality, ReverseCameraLayout.VISIBILITY_ALL);
        }

        ReverseOverlaySpec(
                int requestId, ReverseCameraLayout layout,
                ReverseCameraLayout rawFallbackLayout, int cornerRadiusDp,
                CameraDewarpConfig rearDewarp,
                CameraDewarpConfig leftDewarp,
                CameraDewarpConfig rightDewarp,
                int bufferQuality, int visibilityMask) {
            this(requestId, layout, rawFallbackLayout, cornerRadiusDp,
                    rearDewarp, leftDewarp, rightDewarp,
                    bufferQuality, visibilityMask, 0);
        }

        ReverseOverlaySpec(
                int requestId, ReverseCameraLayout layout,
                ReverseCameraLayout rawFallbackLayout, int cornerRadiusDp,
                CameraDewarpConfig rearDewarp,
                CameraDewarpConfig leftDewarp,
                CameraDewarpConfig rightDewarp,
                int bufferQuality, int visibilityMask, int transparencyPercent) {
            this(requestId, layout, rawFallbackLayout, cornerRadiusDp,
                    rearDewarp, leftDewarp, rightDewarp,
                    bufferQuality, visibilityMask, transparencyPercent,
                    layout, rawFallbackLayout,
                    CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_LEFT),
                    CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_RIGHT),
                    false, false,
                    CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_FRONT),
                    false, false);
        }

        ReverseOverlaySpec(
                int requestId, ReverseCameraLayout layout,
                ReverseCameraLayout rawFallbackLayout, int cornerRadiusDp,
                CameraDewarpConfig rearDewarp,
                CameraDewarpConfig leftDewarp,
                CameraDewarpConfig rightDewarp,
                int bufferQuality, int visibilityMask, int transparencyPercent,
                ReverseCameraLayout frontLayout,
                ReverseCameraLayout frontRawFallbackLayout,
                CameraDewarpConfig frontLeftDewarp,
                CameraDewarpConfig frontRightDewarp,
                boolean frontLeftIntegrated, boolean frontRightIntegrated,
                CameraDewarpConfig centralFrontDewarp,
                boolean centralFrontIntegrated,
                boolean widgetVisible) {
            this(requestId, layout, rawFallbackLayout, cornerRadiusDp,
                    rearDewarp, leftDewarp, rightDewarp, bufferQuality, visibilityMask,
                    transparencyPercent, frontLayout, frontRawFallbackLayout,
                    frontLeftDewarp, frontRightDewarp, frontLeftIntegrated,
                    frontRightIntegrated, centralFrontDewarp, centralFrontIntegrated,
                    widgetVisible, false);
        }

        ReverseOverlaySpec(
                int requestId, ReverseCameraLayout layout,
                ReverseCameraLayout rawFallbackLayout, int cornerRadiusDp,
                CameraDewarpConfig rearDewarp,
                CameraDewarpConfig leftDewarp,
                CameraDewarpConfig rightDewarp,
                int bufferQuality, int visibilityMask, int transparencyPercent,
                ReverseCameraLayout frontLayout,
                ReverseCameraLayout frontRawFallbackLayout,
                CameraDewarpConfig frontLeftDewarp,
                CameraDewarpConfig frontRightDewarp,
                boolean frontLeftIntegrated, boolean frontRightIntegrated,
                CameraDewarpConfig centralFrontDewarp,
                boolean centralFrontIntegrated,
                boolean widgetVisible,
                boolean switchByGear) {
            this(requestId, layout, rawFallbackLayout, cornerRadiusDp,
                    rearDewarp, leftDewarp, rightDewarp, bufferQuality, visibilityMask,
                    transparencyPercent, frontLayout, frontRawFallbackLayout,
                    frontLeftDewarp, frontRightDewarp, frontLeftIntegrated,
                    frontRightIntegrated, centralFrontDewarp, centralFrontIntegrated,
                    widgetVisible, switchByGear, true, true, true, true);
        }

        ReverseOverlaySpec(
                int requestId, ReverseCameraLayout layout,
                ReverseCameraLayout rawFallbackLayout, int cornerRadiusDp,
                CameraDewarpConfig rearDewarp, CameraDewarpConfig leftDewarp,
                CameraDewarpConfig rightDewarp, int bufferQuality, int visibilityMask,
                int transparencyPercent, ReverseCameraLayout frontLayout,
                ReverseCameraLayout frontRawFallbackLayout,
                CameraDewarpConfig frontLeftDewarp, CameraDewarpConfig frontRightDewarp,
                boolean frontLeftIntegrated, boolean frontRightIntegrated,
                CameraDewarpConfig centralFrontDewarp, boolean centralFrontIntegrated,
                boolean widgetVisible, boolean switchByGear,
                boolean rearDirectionGuidelines, boolean frontDirectionGuidelines,
                boolean rearSteeringShift, boolean frontSteeringShift) {
            if (layout == null) throw new IllegalArgumentException("reverse layout required");
            if (rawFallbackLayout == null) {
                throw new IllegalArgumentException("reverse raw fallback layout required");
            }
            if (frontLayout == null || frontRawFallbackLayout == null) {
                throw new IllegalArgumentException("reverse front layout required");
            }
            this.requestId = requestId;
            this.layout = layout;
            this.rawFallbackLayout = rawFallbackLayout;
            this.cornerRadiusDp = cornerRadiusDp;
            this.bufferQuality = bufferQuality;
            this.visibilityMask = ReverseCameraLayout.requireVisibilityMask(visibilityMask);
            this.transparencyPercent = requireTransparencyPercent(transparencyPercent);
            this.rearDewarp = rearDewarp == null
                    ? CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_REAR) : rearDewarp;
            this.leftDewarp = leftDewarp == null
                    ? CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_LEFT) : leftDewarp;
            this.rightDewarp = rightDewarp == null
                    ? CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_RIGHT) : rightDewarp;
            this.frontLayout = frontLayout;
            this.frontRawFallbackLayout = frontRawFallbackLayout;
            this.frontLeftDewarp = frontLeftDewarp == null
                    ? CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_LEFT)
                    : frontLeftDewarp;
            this.frontRightDewarp = frontRightDewarp == null
                    ? CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_RIGHT)
                    : frontRightDewarp;
            this.frontLeftIntegrated = frontLeftIntegrated;
            this.frontRightIntegrated = frontRightIntegrated;
            this.centralFrontDewarp = centralFrontDewarp == null
                    ? CameraDewarpConfig.disabled(CameraDewarpConfig.LENS_FRONT)
                    : centralFrontDewarp;
            this.centralFrontIntegrated = centralFrontIntegrated;
            this.widgetVisible = widgetVisible;
            this.switchByGear = switchByGear;
            this.rearDirectionGuidelines = rearDirectionGuidelines;
            this.frontDirectionGuidelines = frontDirectionGuidelines;
            this.rearSteeringShift = rearSteeringShift;
            this.frontSteeringShift = frontSteeringShift;
        }

        void writeToParcel(Parcel parcel) {
            parcel.writeInt(requestId);
            writeRect(parcel, layout.background);
            parcel.writeInt(cornerRadiusDp);
            writeDewarp(parcel, rearDewarp);
            writeDewarp(parcel, leftDewarp);
            writeDewarp(parcel, rightDewarp);
            for (ReverseCameraLayout.Pane pane : rawFallbackLayout.panes()) {
                writeRect(parcel, pane.sourceCrop);
                parcel.writeInt(pane.mirrorHorizontally ? 1 : 0);
            }
            for (ReverseCameraLayout.Pane pane : layout.panes()) {
                parcel.writeInt(pane.cameraIndex);
                writeRect(parcel, pane.destination);
                writeRect(parcel, pane.sourceCrop);
                parcel.writeInt(pane.rotationDegrees);
                parcel.writeInt(pane.displayMode);
                parcel.writeInt(pane.zOrder);
                parcel.writeInt(pane.mirrorHorizontally ? 1 : 0);
            }
            for (int paneId : compositionPaneIds()) {
                parcel.writeInt(paneId);
                parcel.writeInt(layout.targetFor(paneId));
                writeRect(parcel, layout.rectFor(paneId, CameraDisplayTarget.CLUSTER));
            }
            for (int cameraIndex = ReverseCameraLayout.REAR_CAMERA_INDEX;
                    cameraIndex <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX;
                    cameraIndex++) {
                parcel.writeInt(cameraIndex);
                parcel.writeInt(layout.zOrderFor(cameraIndex, CameraDisplayTarget.CLUSTER));
            }
            parcel.writeInt(bufferQuality);
            parcel.writeInt(visibilityMask);
            parcel.writeInt(transparencyPercent);
            writeRect(parcel, layout.widget);
            parcel.writeInt(widgetVisible ? 1 : 0);
            parcel.writeInt(frontLeftIntegrated ? 1 : 0);
            parcel.writeInt(frontRightIntegrated ? 1 : 0);
            parcel.writeInt(centralFrontIntegrated ? 1 : 0);
            parcel.writeInt(switchByGear ? 1 : 0);
            parcel.writeInt(rearDirectionGuidelines ? 1 : 0);
            parcel.writeInt(frontDirectionGuidelines ? 1 : 0);
            parcel.writeInt(rearSteeringShift ? 1 : 0);
            parcel.writeInt(frontSteeringShift ? 1 : 0);
            writeDewarp(parcel, frontLeftDewarp);
            writeDewarp(parcel, frontRightDewarp);
            writeDewarp(parcel, centralFrontDewarp);
            for (int cameraIndex = ReverseCameraLayout.REAR_CAMERA_INDEX;
                    cameraIndex <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX;
                    cameraIndex++) {
                ReverseCameraLayout.Pane raw = frontRawFallbackLayout.pane(cameraIndex);
                ReverseCameraLayout.Pane pane = frontLayout.pane(cameraIndex);
                writeRect(parcel, raw.sourceCrop);
                parcel.writeInt(raw.mirrorHorizontally ? 1 : 0);
                writeRect(parcel, pane.sourceCrop);
                parcel.writeInt(pane.rotationDegrees);
                parcel.writeInt(pane.displayMode);
                parcel.writeInt(pane.mirrorHorizontally ? 1 : 0);
            }
            for (int index = 0; index < BORDER_COUNT; index++) {
                parcel.writeInt(borderDp[index]);
                parcel.writeInt(borderArgb[index]);
            }
            parcel.writeString(frontSelectorLabel);
            parcel.writeString(rearSelectorLabel);
            parcel.writeInt(initialMode);
        }

        static ReverseOverlaySpec readFromParcel(Parcel parcel) {
            int requestId = parcel.readInt();
            ReverseCameraLayout layout = ReverseCameraLayout.defaults();
            float[] background = readRect(parcel);
            validateRect(background, ReverseCameraLayout.MIN_DESTINATION_SIZE);
            layout = ReverseCameraLayout.withBackground(layout,
                    ReverseCameraLayout.destination(background[0], background[1],
                            background[2], background[3]));
            int cornerRadiusDp = parcel.readInt();
            CameraDewarpConfig rearDewarp = readDewarp(parcel);
            CameraDewarpConfig leftDewarp = readDewarp(parcel);
            CameraDewarpConfig rightDewarp = readDewarp(parcel);
            ReverseCameraLayout.Rect[] rawCrops = new ReverseCameraLayout.Rect[3];
            boolean[] rawMirrors = new boolean[3];
            for (int i = 0; i < rawCrops.length; i++) {
                float[] crop = readRect(parcel);
                validateSourceRect(crop);
                rawCrops[i] = ReverseCameraLayout.sourceCrop(
                        crop[0], crop[1], crop[2], crop[3]);
                rawMirrors[i] = readBoolean(parcel);
            }
            int[] indexes = new int[3];
            int[] zOrders = new int[3];
            for (int i = 0; i < indexes.length; i++) {
                int cameraIndex = parcel.readInt();
                int expectedIndex = i + 1;
                if (cameraIndex != expectedIndex) {
                    throw new IllegalArgumentException("invalid reverse camera mapping");
                }
                float[] destination = readRect(parcel);
                float[] crop = readRect(parcel);
                int rotationDegrees = parcel.readInt();
                int displayMode = parcel.readInt();
                int zOrder = parcel.readInt();
                boolean mirrorHorizontally = readBoolean(parcel);
                validateRect(destination, ReverseCameraLayout.MIN_DESTINATION_SIZE);
                validateSourceRect(crop);
                if (zOrder < 0 || zOrder > 2) {
                    throw new IllegalArgumentException("invalid reverse z-order");
                }
                if (!CameraRotation.isValid(rotationDegrees)) {
                    throw new IllegalArgumentException("invalid reverse rotation");
                }
                if (!ReverseCameraLayout.isValidDisplayMode(displayMode)) {
                    throw new IllegalArgumentException("invalid reverse display mode");
                }
                layout = ReverseCameraLayout.withPane(layout, cameraIndex,
                        ReverseCameraLayout.destination(destination[0], destination[1],
                                destination[2], destination[3]),
                        ReverseCameraLayout.sourceCrop(crop[0], crop[1],
                                crop[2], crop[3]), rotationDegrees);
                layout = ReverseCameraLayout.withDisplayMode(
                        layout, cameraIndex, displayMode);
                layout = ReverseCameraLayout.withMirrorHorizontally(
                        layout, cameraIndex, mirrorHorizontally);
                indexes[i] = cameraIndex;
                zOrders[i] = zOrder;
            }
            if (zOrders[0] == zOrders[1] || zOrders[0] == zOrders[2]
                    || zOrders[1] == zOrders[2]) {
                throw new IllegalArgumentException("duplicate reverse z-order");
            }
            for (int z = 0; z < 3; z++) {
                for (int i = 0; i < indexes.length; i++) {
                    if (zOrders[i] == z) {
                        layout = ReverseCameraLayout.bringToFront(layout, indexes[i]);
                        break;
                    }
                }
            }
            for (int paneId : compositionPaneIds()) {
                if (parcel.readInt() != paneId) {
                    throw new IllegalArgumentException("invalid Reverse display element mapping");
                }
                int target = parcel.readInt();
                if (!CameraDisplayTarget.isValid(target)) {
                    throw new IllegalArgumentException("invalid Reverse display target");
                }
                float[] cluster = readRect(parcel);
                if (paneId == ReverseCameraLayout.WIDGET_PANE_ID) {
                    validateWidgetRect(cluster);
                    layout = ReverseCameraLayout.withRect(layout, paneId,
                            CameraDisplayTarget.CLUSTER,
                            ReverseCameraLayout.widgetDestination(
                                    cluster[0], cluster[1], cluster[2], cluster[3]));
                } else {
                    validateRect(cluster, ReverseCameraLayout.MIN_DESTINATION_SIZE);
                    layout = ReverseCameraLayout.withRect(layout, paneId,
                            CameraDisplayTarget.CLUSTER,
                            ReverseCameraLayout.destination(
                                    cluster[0], cluster[1], cluster[2], cluster[3]));
                }
                layout = ReverseCameraLayout.withTarget(layout, paneId, target);
            }
            int[] clusterZOrders = new int[3];
            for (int cameraIndex = ReverseCameraLayout.REAR_CAMERA_INDEX;
                    cameraIndex <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX;
                    cameraIndex++) {
                if (parcel.readInt() != cameraIndex) {
                    throw new IllegalArgumentException("invalid Cluster z-order mapping");
                }
                clusterZOrders[cameraIndex - ReverseCameraLayout.REAR_CAMERA_INDEX] =
                        parcel.readInt();
            }
            layout = ReverseCameraLayout.withClusterZOrders(layout, clusterZOrders);
            ReverseCameraLayout rawFallbackLayout = layout;
            for (int i = 0; i < rawCrops.length; i++) {
                ReverseCameraLayout.Pane pane = layout.pane(i + 1);
                rawFallbackLayout = ReverseCameraLayout.withPane(
                        rawFallbackLayout, pane.cameraIndex, pane.destination,
                        rawCrops[i], pane.rotationDegrees);
                rawFallbackLayout = ReverseCameraLayout.withMirrorHorizontally(
                        rawFallbackLayout, pane.cameraIndex, rawMirrors[i]);
            }
            int bufferQuality = parcel.readInt();
            int visibilityMask = parcel.readInt();
            int transparencyPercent = parcel.readInt();
            float[] widget = readRect(parcel);
            validateWidgetRect(widget);
            layout = ReverseCameraLayout.withWidget(layout,
                    ReverseCameraLayout.widgetDestination(
                            widget[0], widget[1], widget[2], widget[3]));
            rawFallbackLayout = ReverseCameraLayout.withWidget(
                    rawFallbackLayout, layout.widget);
            boolean widgetVisible = readBoolean(parcel);
            boolean frontLeftIntegrated = readBoolean(parcel);
            boolean frontRightIntegrated = readBoolean(parcel);
            boolean centralFrontIntegrated = readBoolean(parcel);
            boolean switchByGear = readBoolean(parcel);
            boolean rearDirectionGuidelines = readBoolean(parcel);
            boolean frontDirectionGuidelines = readBoolean(parcel);
            boolean rearSteeringShift = readBoolean(parcel);
            boolean frontSteeringShift = readBoolean(parcel);
            CameraDewarpConfig frontLeftDewarp = readDewarp(parcel);
            CameraDewarpConfig frontRightDewarp = readDewarp(parcel);
            CameraDewarpConfig centralFrontDewarp = readDewarp(parcel);
            ReverseCameraLayout frontLayout = layout;
            ReverseCameraLayout frontRawFallbackLayout = rawFallbackLayout;
            for (int cameraIndex = ReverseCameraLayout.REAR_CAMERA_INDEX;
                    cameraIndex <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX;
                    cameraIndex++) {
                float[] frontRawCrop = readRect(parcel);
                validateSourceRect(frontRawCrop);
                boolean frontRawMirror = readBoolean(parcel);
                float[] frontCrop = readRect(parcel);
                validateSourceRect(frontCrop);
                int frontRotation = parcel.readInt();
                int frontDisplayMode = parcel.readInt();
                boolean frontMirror = readBoolean(parcel);
                if (!CameraRotation.isValid(frontRotation)
                        || !ReverseCameraLayout.isValidDisplayMode(frontDisplayMode)) {
                    throw new IllegalArgumentException("invalid reverse front transform");
                }
                ReverseCameraLayout.Pane shared = layout.pane(cameraIndex);
                frontRawFallbackLayout = ReverseCameraLayout.withPane(
                        frontRawFallbackLayout, cameraIndex, shared.destination,
                        ReverseCameraLayout.sourceCrop(frontRawCrop[0], frontRawCrop[1],
                                frontRawCrop[2], frontRawCrop[3]), frontRotation);
                frontRawFallbackLayout = ReverseCameraLayout.withDisplayMode(
                        frontRawFallbackLayout, cameraIndex, frontDisplayMode);
                frontRawFallbackLayout = ReverseCameraLayout.withMirrorHorizontally(
                        frontRawFallbackLayout, cameraIndex, frontRawMirror);
                frontLayout = ReverseCameraLayout.withPane(
                        frontLayout, cameraIndex, shared.destination,
                        ReverseCameraLayout.sourceCrop(frontCrop[0], frontCrop[1],
                                frontCrop[2], frontCrop[3]), frontRotation);
                frontLayout = ReverseCameraLayout.withDisplayMode(
                        frontLayout, cameraIndex, frontDisplayMode);
                frontLayout = ReverseCameraLayout.withMirrorHorizontally(
                        frontLayout, cameraIndex, frontMirror);
            }
            ReverseOverlaySpec result = new ReverseOverlaySpec(
                    requestId, layout, rawFallbackLayout, cornerRadiusDp,
                    rearDewarp, leftDewarp, rightDewarp, bufferQuality, visibilityMask,
                    transparencyPercent, frontLayout, frontRawFallbackLayout,
                    frontLeftDewarp, frontRightDewarp,
                    frontLeftIntegrated, frontRightIntegrated,
                    centralFrontDewarp, centralFrontIntegrated, widgetVisible, switchByGear,
                    rearDirectionGuidelines, frontDirectionGuidelines,
                    rearSteeringShift, frontSteeringShift);
            for (int index = 0; index < BORDER_COUNT; index++) {
                result.setBorder(index, parcel.readInt(), parcel.readInt());
            }
            result.setSelectorLabels(parcel.readString(), parcel.readString());
            result.initialMode = parcel.readInt();
            if (result.initialMode != result.initialModeFor(result.initialMode))
                throw new IllegalArgumentException("invalid initial reverse mode");
            return result;
        }

        void validate(int displayWidth, int displayHeight) {
            if (requestId <= 0) throw new IllegalArgumentException("invalid reverse request id");
            if (displayWidth <= 0 || displayHeight <= 0) {
                throw new IllegalArgumentException("invalid reverse display bounds");
            }
            validateModelRect(layout.background, ReverseCameraLayout.MIN_DESTINATION_SIZE);
            validateWidgetRect(new float[]{layout.widget.left, layout.widget.top,
                    layout.widget.width, layout.widget.height});
            for (int paneId : compositionPaneIds()) {
                if (!CameraDisplayTarget.isValid(layout.targetFor(paneId))) {
                    throw new IllegalArgumentException("invalid Reverse display target");
                }
                ReverseCameraLayout.Rect cluster = layout.rectFor(
                        paneId, CameraDisplayTarget.CLUSTER);
                if (paneId == ReverseCameraLayout.WIDGET_PANE_ID) {
                    validateWidgetRect(new float[]{cluster.left, cluster.top,
                            cluster.width, cluster.height});
                } else {
                    validateModelRect(cluster, ReverseCameraLayout.MIN_DESTINATION_SIZE);
                }
            }
            boolean[] clusterZSeen = new boolean[3];
            for (int cameraIndex = ReverseCameraLayout.REAR_CAMERA_INDEX;
                    cameraIndex <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX;
                    cameraIndex++) {
                int zOrder = layout.zOrderFor(cameraIndex, CameraDisplayTarget.CLUSTER);
                if (zOrder < 0 || zOrder >= clusterZSeen.length || clusterZSeen[zOrder]) {
                    throw new IllegalArgumentException("invalid Cluster z-order");
                }
                clusterZSeen[zOrder] = true;
            }
            if (cornerRadiusDp < 0 || cornerRadiusDp > 48) {
                throw new IllegalArgumentException("invalid reverse corner radius");
            }
            if (!CameraBufferQuality.isValid(bufferQuality)) {
                throw new IllegalArgumentException("invalid camera buffer quality");
            }
            requireTransparencyPercent(transparencyPercent);
            for (int index = 0; index < BORDER_COUNT; index++) {
                validateBorder(borderDp[index], borderArgb[index]);
            }
            ReverseCameraLayout.requireVisibilityMask(visibilityMask);
            if (rearDewarp.lens != CameraDewarpConfig.LENS_REAR
                    || leftDewarp.lens != CameraDewarpConfig.LENS_LEFT
                    || rightDewarp.lens != CameraDewarpConfig.LENS_RIGHT
                    || frontLeftDewarp.lens != CameraDewarpConfig.LENS_LEFT
                    || frontRightDewarp.lens != CameraDewarpConfig.LENS_RIGHT
                    || centralFrontDewarp.lens != CameraDewarpConfig.LENS_FRONT) {
                throw new IllegalArgumentException("invalid reverse dewarp lens mapping");
            }
            boolean[] zSeen = new boolean[3];
            int expectedIndex = 1;
            for (ReverseCameraLayout.Pane pane : layout.panes()) {
                if (pane.cameraIndex != expectedIndex++) {
                    throw new IllegalArgumentException("invalid reverse camera mapping");
                }
                validateModelRect(pane.destination, ReverseCameraLayout.MIN_DESTINATION_SIZE);
                validateSourceRect(pane.sourceCrop);
                if (!CameraRotation.isValid(pane.rotationDegrees)) {
                    throw new IllegalArgumentException("invalid reverse rotation");
                }
                if (!ReverseCameraLayout.isValidDisplayMode(pane.displayMode)) {
                    throw new IllegalArgumentException("invalid reverse display mode");
                }
                if (pane.zOrder < 0 || pane.zOrder >= zSeen.length || zSeen[pane.zOrder]) {
                    throw new IllegalArgumentException("invalid reverse z-order");
                }
                zSeen[pane.zOrder] = true;
            }
            int rawIndex = 1;
            for (ReverseCameraLayout.Pane pane : rawFallbackLayout.panes()) {
                if (pane.cameraIndex != rawIndex++) {
                    throw new IllegalArgumentException("invalid reverse raw camera mapping");
                }
                validateSourceRect(pane.sourceCrop);
            }
            validateFrontLayout(frontLayout);
            validateFrontLayout(frontRawFallbackLayout);
        }

        int initialModeFor(int requested) {
            return requested == ReverseGearSessionPolicy.MODE_FRONT
                    && (widgetVisible || switchByGear)
                    && (centralFrontIntegrated || frontLeftIntegrated || frontRightIntegrated)
                    ? ReverseGearSessionPolicy.MODE_FRONT : ReverseGearSessionPolicy.MODE_REAR;
        }

        boolean requiresCentralFrontSource() {
            return centralFrontIntegrated && (widgetVisible || switchByGear);
        }

        void setSelectorLabels(String front, String rear) {
            if (front == null || front.trim().isEmpty() || rear == null || rear.trim().isEmpty()) {
                throw new IllegalArgumentException("reverse selector labels required");
            }
            frontSelectorLabel = front;
            rearSelectorLabel = rear;
        }

        void setBorder(int index, int widthDp, int colorArgb) {
            if (index < 0 || index >= BORDER_COUNT) {
                throw new IllegalArgumentException("invalid reverse border index");
            }
            validateBorder(widthDp, colorArgb);
            borderDp[index] = widthDp;
            borderArgb[index] = colorArgb;
        }

        static int borderIndex(int cameraIndex, boolean front) {
            if (cameraIndex == ReverseCameraLayout.REAR_CAMERA_INDEX) {
                return front ? BORDER_FRONT : BORDER_REAR;
            }
            if (cameraIndex == ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX) {
                return front ? BORDER_FRONT_LEFT : BORDER_LEFT;
            }
            if (cameraIndex == ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX) {
                return front ? BORDER_FRONT_RIGHT : BORDER_RIGHT;
            }
            throw new IllegalArgumentException("invalid reverse camera index");
        }

        private static int[] defaultBorderColors() {
            int[] colors = new int[BORDER_COUNT];
            java.util.Arrays.fill(colors, CameraBorderSettings.DEFAULT_ARGB);
            return colors;
        }

        private static void validateFrontLayout(ReverseCameraLayout value) {
            for (int cameraIndex = ReverseCameraLayout.REAR_CAMERA_INDEX;
                    cameraIndex <= ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX;
                    cameraIndex++) {
                ReverseCameraLayout.Pane pane = value.pane(cameraIndex);
                validateSourceRect(pane.sourceCrop);
                if (!CameraRotation.isValid(pane.rotationDegrees)
                        || !ReverseCameraLayout.isValidDisplayMode(pane.displayMode)) {
                    throw new IllegalArgumentException("invalid reverse front layout");
                }
            }
        }

        private static void writeRect(Parcel parcel, ReverseCameraLayout.Rect rect) {
            parcel.writeFloat(rect.left);
            parcel.writeFloat(rect.top);
            parcel.writeFloat(rect.width);
            parcel.writeFloat(rect.height);
        }

        private static int[] compositionPaneIds() {
            return new int[]{ReverseCameraLayout.BACKGROUND_PANE_ID,
                    ReverseCameraLayout.WIDGET_PANE_ID,
                    ReverseCameraLayout.REAR_CAMERA_INDEX,
                    ReverseCameraLayout.REAR_LEFT_CAMERA_INDEX,
                    ReverseCameraLayout.REAR_RIGHT_CAMERA_INDEX};
        }

        private static float[] readRect(Parcel parcel) {
            return new float[]{parcel.readFloat(), parcel.readFloat(),
                    parcel.readFloat(), parcel.readFloat()};
        }

        private static void validateModelRect(
                ReverseCameraLayout.Rect rect, float minimumSize) {
            validateRect(new float[]{rect.left, rect.top, rect.width, rect.height}, minimumSize);
        }

        private static void validateSourceRect(ReverseCameraLayout.Rect rect) {
            SourceCropPolicy.requireValid(
                    rect.left, rect.top, rect.width, rect.height);
        }

        private static void validateSourceRect(float[] rect) {
            SourceCropPolicy.requireValid(rect[0], rect[1], rect[2], rect[3]);
        }

        private static void validateRect(float[] rect, float minimumSize) {
            for (float value : rect) {
                if (Float.isNaN(value) || Float.isInfinite(value)) {
                    throw new IllegalArgumentException("reverse geometry must be finite");
                }
            }
            if (rect[0] < 0 || rect[1] < 0
                    || rect[2] <= minimumSize - 0.0001f
                    || rect[3] <= minimumSize - 0.0001f
                    || rect[0] + rect[2] > 1.0001f
                    || rect[1] + rect[3] > 1.0001f) {
                throw new IllegalArgumentException("reverse geometry outside canvas");
            }
        }

        private static void validateWidgetRect(float[] rect) {
            validateRect(rect, 0.0f);
            if (rect[2] < ReverseCameraLayout.MIN_WIDGET_WIDTH - 0.0001f
                    || rect[3] < ReverseCameraLayout.MIN_WIDGET_HEIGHT - 0.0001f) {
                throw new IllegalArgumentException("reverse widget geometry outside canvas");
            }
        }
    }

    static void validateBorder(int borderDp, int borderArgb) {
        if (!CameraBorderSettings.valid(borderDp, borderArgb)) {
            throw new IllegalArgumentException("invalid camera border");
        }
    }

    private static void writeDewarp(Parcel parcel, CameraDewarpConfig value) {
        for (int field : encodeDewarp(value)) parcel.writeInt(field);
    }

    private static CameraDewarpConfig readDewarp(Parcel parcel) {
        return decodeDewarp(new int[]{
                parcel.readInt(), parcel.readInt(), parcel.readInt(), parcel.readInt(),
                parcel.readInt(), parcel.readInt()});
    }

    static int[] encodeDewarp(CameraDewarpConfig value) {
        if (value == null) throw new IllegalArgumentException("dewarp config required");
        return new int[]{
                value.lens, value.enabled ? 1 : 0, value.fovDegrees, value.projection,
                value.strengthPercent, Float.floatToIntBits(value.preciseFovDegrees)};
    }

    static CameraDewarpConfig decodeDewarp(int[] wire) {
        if (wire == null || (wire.length != 4 && wire.length != 6)) {
            throw new IllegalArgumentException("invalid dewarp wire record");
        }
        CameraDewarpConfig legacy = decodeDewarp(wire[0], wire[1], wire[2], wire[3]);
        return wire.length == 4 ? legacy : CameraDewarpConfig.of(legacy.lens, legacy.enabled,
                legacy.fovDegrees, legacy.projection, wire[4], Float.intBitsToFloat(wire[5]));
    }

    static CameraDewarpConfig decodeDewarp(
            int lens, int enabled, int fovDegrees, int projection) {
        if (!CameraDewarpConfig.isValidLens(lens)
                || (enabled != 0 && enabled != 1)
                || fovDegrees < CameraDewarpConfig.MIN_FOV_DEGREES
                || fovDegrees > CameraDewarpConfig.MAX_FOV_DEGREES
                || !CameraDewarpConfig.isValidProjection(projection)) {
            throw new IllegalArgumentException("invalid dewarp config");
        }
        return CameraDewarpConfig.of(lens, enabled == 1, fovDegrees, projection);
    }

    private static void writeCrop(Parcel parcel, DirectCameraCrop crop) {
        parcel.writeFloat(crop.left);
        parcel.writeFloat(crop.top);
        parcel.writeFloat(crop.width);
        parcel.writeFloat(crop.height);
        parcel.writeInt(crop.aspectMode);
        parcel.writeInt(crop.rotationDegrees);
        parcel.writeInt(crop.rotationMode);
        parcel.writeInt(crop.mirrorHorizontally ? 1 : 0);
    }

    private static DirectCameraCrop readCrop(Parcel parcel) {
        float left = parcel.readFloat();
        float top = parcel.readFloat();
        float width = parcel.readFloat();
        float height = parcel.readFloat();
        int aspectMode = parcel.readInt();
        int rotationDegrees = parcel.readInt();
        int rotationMode = parcel.readInt();
        boolean mirrorHorizontally = readBoolean(parcel);
        SourceCropPolicy.requireValid(left, top, width, height);
        if (aspectMode < DirectCameraCrop.ASPECT_FOUR_THREE
                || aspectMode > DirectCameraCrop.ASPECT_FREE
                || !CameraRotation.isValid(rotationDegrees)
                || !CameraRotation.isValidMode(rotationMode)) {
            throw new IllegalArgumentException("invalid raw fallback crop");
        }
        return DirectCameraCrop.of(left, top, width, height,
                aspectMode, rotationDegrees, rotationMode)
                .withMirrorHorizontally(mirrorHorizontally);
    }

    private static boolean readBoolean(Parcel parcel) {
        int value = parcel.readInt();
        if (value != 0 && value != 1) {
            throw new IllegalArgumentException("invalid boolean wire value");
        }
        return value == 1;
    }

    static int lensForOverlayId(int cameraId) {
        CameraOverlayProfile profile = CameraOverlayProfile.of(cameraId);
        return profile.lens;
    }

    static boolean validOverlayLens(int cameraId, int lens) {
        return lens == lensForOverlayId(cameraId)
                || CameraOverlayProfile.isMirror(cameraId)
                && lens == CameraDewarpConfig.LENS_FRONT;
    }

    private static int requireTransparencyPercent(int value) {
        if (value < 0 || value > 100) {
            throw new IllegalArgumentException("invalid camera transparency percent");
        }
        return value;
    }
}
