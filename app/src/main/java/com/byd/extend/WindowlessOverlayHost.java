package com.byd.extend;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.PixelFormat;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.Display;
import android.view.SurfaceControl;
import android.view.SurfaceControlViewHost;
import android.view.View;
import android.view.WindowManager;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** The shell's trusted, non-touchable display surface. */
@SuppressLint({
        "BlockedPrivateApi", "SoonBlockedPrivateApi", "DiscouragedPrivateApi",
        "PrivateApi", "NewApi"
})
final class WindowlessOverlayHost extends CameraOverlayHost {
    private static final AtomicLong NEXT_HOST_ID = new AtomicLong(1L);

    private final Context context;
    private final int layer;
    private final Display display;
    private final long hostId;
    private final String overlayType;
    private final int cameraId;
    private final BiConsumer<String, Object[]> eventSink;
    private SurfaceControlViewHost host;
    private SurfaceControlViewHost.SurfacePackage surfacePackage;
    private SurfaceControl root;
    private View attachedView;
    private WindowManager.LayoutParams windowLayout;
    private int width;
    private int height;
    private String trustedApi;
    private int diagnosticRequestId;
    private String diagnosticSurfaceGeneration = "";
    private ClusterAttachmentCore<SurfaceControl> clusterAttachment;

    WindowlessOverlayHost(
            Context context, Display display, int layer,
            String overlayType, int cameraId, BiConsumer<String, Object[]> eventSink) {
        if (context == null || display == null) {
            throw new IllegalArgumentException("context and display are required");
        }
        if (overlayType == null || overlayType.isEmpty()) {
            throw new IllegalArgumentException("overlay type is required");
        }
        this.context = context;
        this.display = display;
        this.layer = layer;
        this.hostId = NEXT_HOST_ID.getAndIncrement();
        this.overlayType = overlayType;
        this.cameraId = cameraId;
        this.eventSink = eventSink;
    }

    void setDiagnosticState(int requestId, String surfaceGeneration) {
        diagnosticRequestId = requestId;
        diagnosticSurfaceGeneration = surfaceGeneration == null ? "" : surfaceGeneration;
    }

    void attach(
            View view, int nextWidth, int nextHeight, int x, int y, String title,
            boolean touchable, boolean initiallyHidden) throws Exception {
        if (view == null || nextWidth <= 0 || nextHeight <= 0) {
            throw new IllegalArgumentException("valid view and size are required");
        }
        if (host != null) throw new IllegalStateException("overlay host already attached");
        long attachStart = SystemClock.elapsedRealtimeNanos();
        emitLifecycle("attach_start", attachStart, view, null, null, null);
        SurfaceControlViewHost nextHost = null;
        SurfaceControlViewHost.SurfacePackage nextPackage = null;
        SurfaceControl nextRoot = null;
        try {
            exemptHiddenApis();
            nextHost = new SurfaceControlViewHost(context, display, (IBinder) null);
            WindowManager.LayoutParams layout = new WindowManager.LayoutParams(
                    nextWidth,
                    nextHeight,
                    WindowManager.LayoutParams.TYPE_APPLICATION,
                    windowFlags(touchable),
                    PixelFormat.RGBA_8888);
            layout.alpha = 1.0f;
            layout.windowAnimations = 0;
            layout.setTitle(title == null ? "BYD trusted camera" : title);
            trustedApi = setTrustedOverlay(layout);
            setView(nextHost, view, layout);
            emitLifecycle("view_set", attachStart, view, null, null, nextHost);
            nextPackage = nextHost.getSurfacePackage();
            if (nextPackage == null) {
                throw new IllegalStateException("surface package unavailable");
            }
            emitLifecycle("package_acquired", attachStart, view, null, nextPackage, nextHost);
            nextRoot = getSurfaceControl(nextPackage);
            if (nextRoot == null || !nextRoot.isValid()) {
                throw new IllegalStateException("root surface unavailable");
            }
            ClusterAttachmentCore<SurfaceControl> nextClusterAttachment = null;
            if (isClusterDisplay(display)) {
                nextClusterAttachment = new ClusterAttachmentCore<>(
                        display.getDisplayId(), nextRoot, new AndroidClusterBackend());
                long clusterStart = SystemClock.elapsedRealtimeNanos();
                emitLifecycle("cluster_attachment_start", clusterStart, view, nextRoot,
                        nextPackage, nextHost);
                try {
                    boolean changed = nextClusterAttachment.ensure();
                    emitLifecycle("cluster_attachment_complete", clusterStart, view, nextRoot,
                            nextPackage, nextHost, null, "changed", changed);
                } catch (Throwable error) {
                    emitLifecycle("cluster_attachment_error", clusterStart, view, nextRoot,
                            nextPackage, nextHost, error, "acquisition_stage",
                            nextClusterAttachment.stage());
                    throw asException(error);
                }
            }
            try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
                // Android 12's occlusion check needs native descendants trusted, not only WindowInfo.
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    SurfaceControl.Transaction.class.getMethod("setTrustedOverlay",
                            SurfaceControl.class, boolean.class).invoke(transaction, nextRoot, true);
                }
                if (nextClusterAttachment == null) {
                    setLayerStack(transaction, nextRoot, displayLayerStack(display));
                }
                transaction.setLayer(nextRoot, layer);
                setPosition(transaction, nextRoot, x, y);
                transaction.setAlpha(nextRoot, 0.0f);
                transaction.setVisibility(nextRoot, !initiallyHidden);
                transaction.apply();
            }
            host = nextHost;
            surfacePackage = nextPackage;
            root = nextRoot;
            clusterAttachment = nextClusterAttachment;
            attachedView = view;
            windowLayout = layout;
            width = nextWidth;
            height = nextHeight;
            emitLifecycle("root_attached", attachStart, view, nextRoot, nextPackage, nextHost);
        } catch (Throwable error) {
            // Retain the partial ViewRoot with its owner; its finalizer cannot safely
            // detach a view whose input pipeline was never initialized.
            host = nextHost;
            surfacePackage = nextPackage;
            root = nextRoot;
            attachedView = view;
            emitLifecycle("attach_error", attachStart, view, nextRoot, nextPackage, nextHost, error);
            // An incomplete attach is terminal for this shell attempt.  Do not destroy a
            // partially-created ViewRoot here; the controller's bounded shell restart owns
            // reclamation and the process boundary avoids the firmware's unsafe HWUI teardown.
            throw asException(error);
        }
    }

    void relayout(int nextWidth, int nextHeight) throws Exception {
        requireAttached();
        if (nextWidth <= 0 || nextHeight <= 0) throw new IllegalArgumentException("valid size is required");
        if (nextWidth == width && nextHeight == height) return;
        WindowManager.LayoutParams next = new WindowManager.LayoutParams();
        next.copyFrom(windowLayout);
        next.width = nextWidth;
        next.height = nextHeight;
        // The width/height overload replaces the touch/trusted-overlay flags with defaults.
        SurfaceControlViewHost.class.getMethod("relayout", WindowManager.LayoutParams.class)
                .invoke(host, next);
        windowLayout = next;
        width = nextWidth;
        height = nextHeight;
    }

    void watchOutsideTouches(java.util.function.Consumer<Exception> failure) throws Exception {
        requireAttached();
        RecordingWidgetOutsideInput.install(context, host, attachedView, display.getDisplayId(), failure);
    }

    void setPosition(int x, int y) throws Exception {
        requireAttached();
        try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
            setPosition(transaction, root, x, y);
            transaction.apply();
        }
    }

    void setVisible(boolean visible, float visibleAlpha) throws Exception {
        setVisible(visible, visibleAlpha, null);
    }

    boolean setVisible(boolean visible, float visibleAlpha, BooleanSupplier mayReveal) throws Exception {
        requireAttached();
        if (!Float.isFinite(visibleAlpha) || visibleAlpha < 0.0f || visibleAlpha > 1.0f) {
            throw new IllegalArgumentException("visible alpha must be 0..1");
        }
        if (visible) ensureClusterAttachment();
        long visibilityStart = SystemClock.elapsedRealtimeNanos();
        try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
            transaction.setVisibility(root, true);
            transaction.setAlpha(root, visible ? visibleAlpha : 0.0f);
            if (visible && mayReveal != null && !mayReveal.getAsBoolean()) return false;
            transaction.apply();
        }
        emitLifecycle("visibility", visibilityStart, attachedView, root, surfacePackage, host,
                null, "visible", visible);
        return true;
    }

    void setStrictVisible(boolean visible, float visibleAlpha) throws Exception {
        requireAttached();
        if (!Float.isFinite(visibleAlpha) || visibleAlpha < 0.0f || visibleAlpha > 1.0f) {
            throw new IllegalArgumentException("visible alpha must be 0..1");
        }
        if (visible) ensureClusterAttachment();
        long visibilityStart = SystemClock.elapsedRealtimeNanos();
        try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
            transaction.setVisibility(root, visible);
            transaction.setAlpha(root, visible ? visibleAlpha : 0.0f);
            transaction.apply();
        }
        emitLifecycle("strict_visibility", visibilityStart, attachedView, root,
                surfacePackage, host, null, "visible", visible);
    }

    /**
     * Hides this process-scoped host while retaining the ViewRoot/SVCH/package for reuse.
     *
     * The vehicle firmware can render a pending RenderNode after host destruction.  Normal
     * camera close therefore must never call SurfaceControlViewHost.release(), remove the root,
     * release the SurfacePackage, or mark ViewRootImpl stopped.  The owning shell process is the
     * only terminal reclamation boundary; Android reclaims these objects when that process dies.
     */
    synchronized void quiesce() throws Exception {
        long start = SystemClock.elapsedRealtimeNanos();
        emitLifecycle("quiesce_start", start, attachedView, root, surfacePackage, host);
        if (root != null) {
            try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
                transaction.setVisibility(root, false);
                transaction.setAlpha(root, 0.0f);
                transaction.apply();
                emitLifecycle("strict_visibility", start, attachedView, root,
                        surfacePackage, host, null, "visible", false);
            }
        }
        emitLifecycle("quiesce_complete", start, attachedView, root, surfacePackage, host);
    }

    int width() {
        return width;
    }

    int height() {
        return height;
    }

    String displayName() {
        return display.getName();
    }

    int layer() {
        return layer;
    }

    String trustedApi() {
        return trustedApi;
    }

    /** Ensures this cluster host is below the current OEM-forwarded WMS display root. */
    boolean ensureClusterAttachment() throws Exception {
        requireAttached();
        if (clusterAttachment == null) return false;
        long start = SystemClock.elapsedRealtimeNanos();
        emitLifecycle("cluster_attachment_start", start, attachedView, root,
                surfacePackage, host);
        try {
            boolean changed = clusterAttachment.ensure();
            emitLifecycle("cluster_attachment_complete", start, attachedView, root,
                    surfacePackage, host, null, "changed", changed);
            return changed;
        } catch (Throwable error) {
            emitLifecycle("cluster_attachment_error", start, attachedView, root,
                    surfacePackage, host, error, "acquisition_stage",
                    clusterAttachment.stage());
            throw asException(error);
        }
    }

    private void requireAttached() {
        if (root == null) throw new IllegalStateException("overlay host unavailable");
    }

    private void emitLifecycle(
            String stage, long startNanos, View view, SurfaceControl surface,
            SurfaceControlViewHost.SurfacePackage packageValue,
            SurfaceControlViewHost hostValue, Throwable error, Object... extraFields) {
        if (eventSink == null) return;
        if (!DiagnosticLogPolicy.extended() && error == null) return;
        long durationMs = startNanos <= 0L ? 0L
                : Math.max(0L, (SystemClock.elapsedRealtimeNanos() - startNanos) / 1_000_000L);
        Object[] fields = new Object[]{
                "stage", stage,
                "host_id", hostId,
                "overlay_type", overlayType,
                "camera_id", cameraId,
                "request_id", diagnosticRequestId,
                "surface_generation", diagnosticSurfaceGeneration,
                "root_id", identity(surface),
                "surface_id", identity(surface),
                "surface_package_id", identity(packageValue),
                "root_valid", surface != null && surface.isValid(),
                "view_attached", view != null && view.isAttachedToWindow(),
                "display_id", display.getDisplayId(),
                "display_name", display.getName(),
                "layer", layer,
                "thread", Thread.currentThread().getName(),
                "stage_duration_ms", durationMs,
                "error", error == null ? "" : summary(error)
        };
        if (extraFields.length == 0) {
            try {
                eventSink.accept(error == null ? "windowless_host_lifecycle" : "windowless_host_failed", fields);
            } catch (Throwable ignored) {}
            return;
        }
        Object[] expanded = new Object[fields.length + extraFields.length];
        System.arraycopy(fields, 0, expanded, 0, fields.length);
        System.arraycopy(extraFields, 0, expanded, fields.length, extraFields.length);
        try {
            eventSink.accept(error == null ? "windowless_host_lifecycle" : "windowless_host_failed", expanded);
        } catch (Throwable ignored) {}
    }

    private void emitLifecycle(
            String stage, long startNanos, View view, SurfaceControl surface,
            SurfaceControlViewHost.SurfacePackage packageValue,
            SurfaceControlViewHost hostValue) {
        emitLifecycle(stage, startNanos, view, surface, packageValue, hostValue, null);
    }

    private static int identity(Object value) {
        return value == null ? 0 : System.identityHashCode(value);
    }

    private static String summary(Throwable error) {
        return com.byd.extend.remote.CameraViewingDiagnostics.describe(error);
    }

    private static String setTrustedOverlay(WindowManager.LayoutParams layout) throws Exception {
        try {
            Method method = WindowManager.LayoutParams.class
                    .getDeclaredMethod("setTrustedOverlay");
            method.setAccessible(true);
            method.invoke(layout);
            return "method";
        } catch (Throwable methodError) {
            Field field = WindowManager.LayoutParams.class.getField("privateFlags");
            field.setInt(layout, field.getInt(layout) | 0x20000000);
            return "field";
        }
    }

    private static void setView(
            SurfaceControlViewHost host, View view, WindowManager.LayoutParams layout)
            throws Exception {
        Method method = SurfaceControlViewHost.class.getDeclaredMethod(
                "setView", View.class, WindowManager.LayoutParams.class);
        method.setAccessible(true);
        method.invoke(host, view, layout);
    }

    private static SurfaceControl getSurfaceControl(
            SurfaceControlViewHost.SurfacePackage surfacePackage) throws Exception {
        Method method = SurfaceControlViewHost.SurfacePackage.class.getDeclaredMethod(
                "getSurfaceControl");
        method.setAccessible(true);
        return (SurfaceControl) method.invoke(surfacePackage);
    }

    private static int displayLayerStack(Display display) {
        try {
            Method method = Display.class.getDeclaredMethod("getLayerStack");
            method.setAccessible(true);
            return (Integer) method.invoke(display);
        } catch (Throwable ignored) {
            return display.getDisplayId();
        }
    }

    private static boolean isClusterDisplay(Display display) {
        return display.getDisplayId() > 0
                && CameraDisplayTarget.clusterNameRank(display.getName()) != Integer.MAX_VALUE;
    }

    interface ClusterAttachmentBackend<S> {
        S acquireRoot(int displayId) throws Exception;
        boolean isValid(S surface);
        boolean isSameSurface(S first, S second) throws Exception;
        void reparent(S child, S parent) throws Exception;
        void release(S surface);
    }

    static final class ClusterAttachmentCore<S> {
        private final int displayId;
        private final S child;
        private final ClusterAttachmentBackend<S> backend;
        private S parent;
        private String stage = "idle";

        ClusterAttachmentCore(int displayId, S child, ClusterAttachmentBackend<S> backend) {
            if (displayId <= 0 || child == null || backend == null) {
                throw new IllegalArgumentException("positive display, child, and backend required");
            }
            this.displayId = displayId;
            this.child = child;
            this.backend = backend;
        }

        boolean ensure() throws Exception {
            if (!backend.isValid(child)) {
                stage = "validate_child";
                throw new IllegalStateException("cluster child surface unavailable");
            }
            stage = "acquire_root";
            S candidate = null;
            try {
                candidate = backend.acquireRoot(displayId);
                stage = "validate_root";
                if (candidate == null || !backend.isValid(candidate)) {
                    throw new IllegalStateException("cluster WMS root unavailable");
                }
                stage = "compare_root";
                if (parent != null && backend.isSameSurface(candidate, parent)) {
                    S redundant = candidate;
                    candidate = null;
                    backend.release(redundant);
                    stage = "ready";
                    return false;
                }
                stage = "reparent_child";
                backend.reparent(child, candidate);
                S previous = parent;
                parent = candidate;
                candidate = null;
                if (previous != null) backend.release(previous);
                stage = "ready";
                return true;
            } finally {
                if (candidate != null) backend.release(candidate);
            }
        }

        String stage() {
            return stage;
        }
    }

    private static final class AndroidClusterBackend
            implements ClusterAttachmentBackend<SurfaceControl> {
        @Override
        public SurfaceControl acquireRoot(int displayId) throws Exception {
            Constructor<SurfaceControl> constructor = SurfaceControl.class.getDeclaredConstructor();
            constructor.setAccessible(true);
            SurfaceControl result = constructor.newInstance();
            try {
                Class<?> global = Class.forName("android.view.WindowManagerGlobal");
                Method getService = global.getDeclaredMethod("getWindowManagerService");
                getService.setAccessible(true);
                Object service = getService.invoke(null);
                Class<?> windowManager = Class.forName("android.view.IWindowManager");
                Method mirrorDisplay = windowManager.getDeclaredMethod(
                        "mirrorDisplay", int.class, SurfaceControl.class);
                mirrorDisplay.setAccessible(true);
                Object success = mirrorDisplay.invoke(service, -displayId, result);
                if (!(success instanceof Boolean) || !((Boolean) success)) {
                    throw new IllegalStateException("mirrorDisplay rejected cluster display "
                            + displayId);
                }
                return result;
            } catch (Throwable error) {
                result.release();
                throw asException(unwrapInvocation(error));
            }
        }

        @Override
        public boolean isValid(SurfaceControl surface) {
            return surface != null && surface.isValid();
        }

        @Override
        public boolean isSameSurface(SurfaceControl first, SurfaceControl second)
                throws Exception {
            Method method = SurfaceControl.class.getDeclaredMethod(
                    "isSameSurface", SurfaceControl.class);
            method.setAccessible(true);
            return (Boolean) method.invoke(first, second);
        }

        @Override
        public void reparent(SurfaceControl child, SurfaceControl parent) {
            try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
                transaction.reparent(child, parent);
                transaction.apply();
            }
        }

        @Override
        public void release(SurfaceControl surface) {
            if (surface != null) surface.release();
        }
    }

    private static void setLayerStack(
            SurfaceControl.Transaction transaction, SurfaceControl surface, int layerStack)
            throws Exception {
        Method method = SurfaceControl.Transaction.class.getDeclaredMethod(
                "setLayerStack", SurfaceControl.class, int.class);
        method.setAccessible(true);
        method.invoke(transaction, surface, layerStack);
    }

    private static void setPosition(
            SurfaceControl.Transaction transaction, SurfaceControl surface, float x, float y)
            throws Exception {
        Method method = SurfaceControl.Transaction.class.getDeclaredMethod(
                "setPosition", SurfaceControl.class, float.class, float.class);
        method.setAccessible(true);
        method.invoke(transaction, surface, x, y);
    }

    private static void exemptHiddenApis() throws Exception {
        Class<?> type = Class.forName("dalvik.system.VMRuntime");
        Method getRuntime = type.getDeclaredMethod("getRuntime");
        Method setExemptions = type.getDeclaredMethod(
                "setHiddenApiExemptions", String[].class);
        Object runtime = getRuntime.invoke(null);
        setExemptions.invoke(runtime,
                (Object) new String[]{
                        "Landroid/app/", "Landroid/hardware/", "Landroid/view/",
                        "Landroid/os/SystemProperties;"});
    }

    private static Exception asException(Throwable error) {
        if (error instanceof Exception) return (Exception) error;
        return new RuntimeException(error);
    }

    private static Throwable unwrapInvocation(Throwable error) {
        return error instanceof InvocationTargetException
                && ((InvocationTargetException) error).getCause() != null
                ? ((InvocationTargetException) error).getCause() : error;
    }

}
