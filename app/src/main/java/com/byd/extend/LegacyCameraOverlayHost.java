package com.byd.extend;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.PixelFormat;
import android.os.Process;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Gravity;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import java.lang.reflect.Method;
import java.util.function.BiConsumer;
import com.byd.extend.remote.CameraViewingDiagnostics;

/** WMS owns display attachment and input on Android10; the camera helper retains the view. */
@SuppressWarnings("deprecation")
final class LegacyCameraOverlayHost extends CameraOverlayHost {
    private final Context context;
    private final Display display;
    private final int layer;
    private final String type;
    private final int cameraId;
    private final BiConsumer<String, Object[]> events;
    private WindowManager manager;
    private WindowManager.LayoutParams layout;
    private View view;
    private boolean acceptsTouches;
    private int requestId;
    private String generation = "";
    private int appOpMode = -1;
    private final Handler owner = new Handler(Looper.myLooper());
    private final java.util.List<BlindSpotCameraView> previews = new java.util.ArrayList<>();
    private boolean requestedVisible, protectedDialog, protectionChecked;
    private float requestedAlpha = 1f;
    private long protectionRevision, requestedProtectionRevision;

    LegacyCameraOverlayHost(Context context, Display display, int layer, String type,
            int cameraId, BiConsumer<String, Object[]> events) {
        if (context == null || display == null) throw new IllegalArgumentException("context/display missing");
        this.context = context;
        this.display = display;
        this.layer = layer;
        this.type = type;
        this.cameraId = cameraId;
        this.events = events;
    }

    @Override void attach(View value, int width, int height, int x, int y, String title,
            boolean touchable, boolean initiallyHidden) throws Exception {
        if (view != null || value == null || width <= 0 || height <= 0)
            throw new IllegalStateException("invalid legacy window attach");
        try {
            if (Process.myUid() != 2000 || !"com.android.shell".equals(context.getPackageName()))
                throw new SecurityException("legacy camera window requires real shell identity");
            if (context.checkSelfPermission("android.permission.INTERNAL_SYSTEM_WINDOW")
                    != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("shell lacks INTERNAL_SYSTEM_WINDOW");
            android.app.AppOpsManager ops = context.getSystemService(android.app.AppOpsManager.class);
            if (ops == null) throw new IllegalStateException("shell window AppOps service unavailable");
            appOpMode = ops.checkOpNoThrow(android.app.AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                    Process.myUid(), context.getPackageName());
            if (appOpMode != android.app.AppOpsManager.MODE_ALLOWED
                    && appOpMode != android.app.AppOpsManager.MODE_DEFAULT)
                throw new SecurityException("shell SYSTEM_ALERT_WINDOW AppOp denies visibility: " + appOpMode);
            manager = (WindowManager) context.createDisplayContext(display).getSystemService(Context.WINDOW_SERVICE);
            if (manager == null) throw new IllegalStateException("display WindowManager unavailable");
            layout = new WindowManager.LayoutParams(width, height,
                    WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
                    windowFlags(touchable) | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            acceptsTouches = touchable;
            if (value instanceof RecordingWidgetMenuView)
                layout.flags |= WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
            layout.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            layout.packageName = context.getPackageName();
            layout.gravity = Gravity.TOP | Gravity.LEFT;
            layout.x = x;
            layout.y = y;
            layout.alpha = 0f;
            layout.windowAnimations = 0;
            layout.setTitle(title);
            view = value;
            // Layout before hiding: detached producer buffers still need the exact pane geometry.
            value.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            value.layout(0, 0, width, height);
            collectPreviews(value);
            for (BlindSpotCameraView preview : previews) preview.prepareLegacyWindow(this::frameReady);
            value.setVisibility(View.GONE);
            manager.addView(value, layout);
            LegacyOverlayProtection.add(this);
            event("attached", null);
        } catch (Throwable failure) {
            LegacyOverlayProtection.remove(this);
            for (BlindSpotCameraView preview : previews) try { preview.retireCameraInput(); }
            catch (Throwable cleanup) { failure.addSuppressed(cleanup); }
            if (view != null && view.getParent() != null) try { manager.removeViewImmediate(view); }
            catch (Throwable cleanup) { failure.addSuppressed(cleanup); }
            view = null;
            event("attach_failed", failure);
            throw attachFailure("legacy_overlay_attach_failed", failure);
        }
    }

    @Override void setDiagnosticState(int id, String value) { requestId = id; generation = value; }
    @Override void setPosition(int x, int y) throws Exception {
        requireAttached();
        layout.x = x; layout.y = y;
        manager.updateViewLayout(view, layout);
        applyLayer();
    }
    @Override void setVisible(boolean visible, float alpha) throws Exception {
        setVisible(visible, alpha, null);
    }

    private java.util.function.BooleanSupplier mayReveal;

    @Override boolean setVisible(boolean visible, float alpha, java.util.function.BooleanSupplier guard)
            throws Exception {
        requireAttached();
        if (visible && guard != null && !guard.getAsBoolean()) return false;
        if (!Float.isFinite(alpha) || alpha < 0 || alpha > 1) throw new IllegalArgumentException("alpha");
        boolean starting = visible && !requestedVisible;
        requestedVisible = visible;
        requestedAlpha = alpha;
        mayReveal = visible ? guard : null;
        if (starting) {
            protectionChecked = false;
            requestedProtectionRevision = LegacyOverlayProtection.requestCheck();
        }
        applyVisibility();
        return true;
    }

    private void applyVisibility() throws Exception {
        if (view == null) return;
        boolean show = requestedVisible && protectionChecked && !protectedDialog
                && (mayReveal == null || mayReveal.getAsBoolean());
        for (BlindSpotCameraView preview : previews) preview.setLegacyPresentationHidden(!show);
        view.setVisibility(show ? View.VISIBLE : View.GONE);
        boolean ready = show;
        if (view instanceof ReverseCameraCompositionView)
            ready &= ((ReverseCameraCompositionView) view).legacyPresentationReady();
        else for (BlindSpotCameraView preview : previews) ready &= preview.legacyPresentationReady();
        layout.alpha = ready ? requestedAlpha : 0;
        if (ready && acceptsTouches) layout.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        else layout.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        manager.updateViewLayout(view, layout);
        if (show) applyLayer();
        if (ready && view instanceof ReverseCameraCompositionView)
            ((ReverseCameraCompositionView) view).legacyWindowShown();
    }

    private void collectPreviews(View root) {
        if (root instanceof BlindSpotCameraView) previews.add((BlindSpotCameraView) root);
        else if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) collectPreviews(group.getChildAt(i));
        }
    }

    private void frameReady() {
        try { applyVisibility(); }
        catch (Exception failure) { event("resume_failed", failure); }
    }

    void protectionChanged(java.util.Set<Integer> displays, long revision) {
        owner.post(() -> {
            if (view == null || revision < protectionRevision || revision < requestedProtectionRevision
                    || !LegacyOverlayProtection.isCurrent(revision)) return;
            protectionRevision = revision;
            boolean previous = protectedDialog;
            if (displays != null) protectedDialog = displays.contains(display.getDisplayId());
            protectionChecked = displays != null;
            try {
                applyVisibility();
                if (previous != protectedDialog) event(protectedDialog ? "protected_dialog_hidden" : "protected_dialog_closed", null);
            } catch (Exception failure) { event("protection_visibility_failed", failure); }
        });
    }
    @Override void setStrictVisible(boolean visible, float alpha) throws Exception { setVisible(visible, alpha); }
    @Override void quiesce() throws Exception {
        if (view != null) setVisible(false, 0);
    }
    /** Keeps the WMS window (which input checks treat as covering its whole frame) to the content bounds. */
    void setBounds(int x, int y, int width, int height) throws Exception {
        requireAttached();
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("invalid legacy window bounds");
        if (layout.x == x && layout.y == y && layout.width == width && layout.height == height) return;
        layout.x = x; layout.y = y; layout.width = width; layout.height = height;
        manager.updateViewLayout(view, layout);
        applyLayer();
    }
    /** Removes the WMS window; call on the thread that attached it, before its looper quits. */
    void remove() throws Exception {
        if (view == null) return;
        Throwable failure = null;
        try {
            requestedVisible = false;
            for (BlindSpotCameraView preview : previews) {
                try { preview.retireCameraInput(); }
                catch (Throwable cleanup) {
                    if (failure == null) failure = cleanup;
                    else failure.addSuppressed(cleanup);
                }
            }
            try { manager.removeViewImmediate(view); }
            catch (Throwable cleanup) {
                if (failure == null) failure = cleanup;
                else failure.addSuppressed(cleanup);
            }
            if (failure != null) throw attachFailure("legacy_overlay_remove_failed", failure);
            event("removed", null);
        } finally {
            if (view != null && view.getParent() == null) {
                LegacyOverlayProtection.remove(this);
                view = null;
            }
        }
    }
    @Override boolean ensureClusterAttachment() throws Exception {
        requireAttached();
        if (!display.isValid()) throw new IllegalStateException("camera display removed: " + display.getDisplayId());
        applyLayer();
        return false;
    }
    private void requireAttached() {
        if (view == null) throw new IllegalStateException("legacy camera window not attached");
    }
    private void applyLayer() throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 29)
            throw new UnsupportedOperationException("legacy camera layering requires API 29");
        Method getRoot = View.class.getDeclaredMethod("getViewRootImpl");
        getRoot.setAccessible(true);
        Object root = getRoot.invoke(view);
        if (root == null) return;
        SurfaceControl surface = (SurfaceControl) root.getClass().getMethod("getSurfaceControl").invoke(root);
        if (surface == null || !surface.isValid()) return;
        try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
            transaction.setLayer(surface, layer).apply();
        }
    }
    @Override int width() { return layout == null ? 0 : layout.width; }
    @Override int height() { return layout == null ? 0 : layout.height; }
    @Override int layer() { return layer; }
    @Override String displayName() { return display.getName(); }
    @Override String trustedApi() { return "legacy_wms_internal_system_window"; }
    private void event(String stage, Throwable failure) {
        if (events != null) events.accept("legacy_camera_host", new Object[]{
                "stage", stage, "overlay_type", type, "camera_id", cameraId,
                "display_id", display.getDisplayId(), "request_id", requestId,
                "surface_generation", generation, "uid", Process.myUid(), "pid", Process.myPid(),
                "package", context.getPackageName(), "app_op_mode", appOpMode,
                "window_type", WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
                "requested_visible", requestedVisible, "protected_dialog", protectedDialog,
                "error", failure == null ? "" : CameraViewingDiagnostics.describe(failure)});
        if (failure != null) CameraViewingDiagnostics.failure("legacy_camera_host_" + stage, "shared", failure);
    }
}
