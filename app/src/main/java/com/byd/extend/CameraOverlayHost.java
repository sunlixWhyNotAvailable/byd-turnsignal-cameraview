package com.byd.extend;

import android.content.Context;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;
import java.util.function.BiConsumer;

/** Window ownership shared by the platform hosts, without API30 types in its contract. */
abstract class CameraOverlayHost {
    static final int REVERSE_LAYER = Integer.MAX_VALUE - 32;
    static final int REVERSE_CONTROL_LAYER = Integer.MAX_VALUE - 4;

    static CameraOverlayHost create(Context context, Display display, int layer,
            String type, int cameraId, BiConsumer<String, Object[]> events) {
        if (legacyPlatform()) {
            if (android.os.Process.myUid() == context.getApplicationInfo().uid
                    && BuildConfig.APPLICATION_ID.equals(context.getPackageName())
                    && display.getDisplayId() == Display.DEFAULT_DISPLAY && "blind".equals(type))
                return new AppBlindWindow(context, display, layer);
            return new LegacyCameraOverlayHost(context, display, layer, type, cameraId, events);
        }
        return new WindowlessOverlayHost(context, display, layer, type, cameraId, events);
    }

    static boolean legacyPlatform() {
        try {
            Class.forName("android.view.SurfaceControlViewHost", false,
                    CameraOverlayHost.class.getClassLoader());
            return false;
        } catch (ClassNotFoundException missing) {
            return true;
        }
    }

    static int cameraLayer(int id) {
        if (id < 0 || id > 11) throw new IllegalArgumentException("invalid overlay id: " + id);
        return Integer.MAX_VALUE - 16 + id;
    }
    static int mirrorLayer() { return REVERSE_LAYER - 1; }
    static float alphaForTransparency(int percent) {
        if (percent < 0 || percent > 100) throw new IllegalArgumentException("transparency must be 0..100");
        return (100 - percent) / 100f;
    }
    static int windowFlags(boolean touchable) {
        return WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                | (touchable ? 0 : WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
    }
    Exception attachFailure(String operation, Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof LinkageError || cause instanceof SecurityException
                    || cause instanceof ReflectiveOperationException
                    && !(cause instanceof java.lang.reflect.InvocationTargetException))
                return new IllegalStateException(operation, failure);
            if (cause.getCause() == cause) break;
        }
        if (failure instanceof CameraShellProtocol.PrepareRestartRequired) return (Exception) failure;
        CameraShellProtocol.PrepareRestartRequired restart =
                new CameraShellProtocol.PrepareRestartRequired(operation, "error",
                        com.byd.extend.remote.CameraViewingDiagnostics.describe(failure));
        restart.initCause(failure);
        return restart;
    }
    void attach(View view, int width, int height, int x, int y, String title) throws Exception {
        attach(view, width, height, x, y, title, false, false);
    }
    abstract void attach(View view, int width, int height, int x, int y, String title,
            boolean touchable, boolean initiallyHidden) throws Exception;
    abstract void setDiagnosticState(int requestId, String generation);
    abstract void setPosition(int x, int y) throws Exception;
    abstract void setVisible(boolean visible, float alpha) throws Exception;
    boolean setVisible(boolean visible, float alpha, java.util.function.BooleanSupplier mayReveal) throws Exception {
        if (visible && mayReveal != null && !mayReveal.getAsBoolean()) return false;
        setVisible(visible, alpha);
        return true;
    }
    abstract void setStrictVisible(boolean visible, float alpha) throws Exception;
    abstract void quiesce() throws Exception;
    abstract boolean ensureClusterAttachment() throws Exception;
    abstract int width();
    abstract int height();
    abstract int layer();
    abstract String displayName();
    abstract String trustedApi();
}
