package com.byd.extend;

import android.content.Context;
import android.graphics.Outline;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Build;
import com.byd.extend.remote.CameraViewingDiagnostics;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewParent;
import java.lang.reflect.Method;

/** View-owned composition layer; its buffer queue survives view removal until the producer detaches. */
@android.annotation.TargetApi(29) // BlindSpotCameraView selects this implementation only on API29+.
final class DirectCameraSurface extends SurfaceView implements SurfaceHolder.Callback {
    interface Listener {
        void available();
        void resized();
        void destroyed();
    }

    static final class Output {
        final SurfaceControl layer;
        final Surface surface;
        int width, height;
        int loggedWidth = -1, loggedHeight = -1, loggedBufferWidth, loggedBufferHeight;
        final Rect loggedClip = new Rect();
        float loggedRadius = -1f;
        Output alternate;
        SurfaceControl retainedRoot;
        Output(SurfaceControl layer, Surface surface, int width, int height) {
            this.layer = layer; this.surface = surface; this.width = width; this.height = height;
        }
        void hide() {
            try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
                transaction.setVisibility(layer, false).reparent(layer, null).apply();
            }
            if (alternate != null) alternate.hide();
        }
        void release() {
            if (alternate != null) alternate.release();
            surface.release(); layer.release();
            if (retainedRoot != null) retainedRoot.release();
        }
    }

    private final Listener listener;
    private final Outline outline = new Outline();
    private final Rect clip = new Rect();
    private final int[] surfaceLocation = new int[2];
    private final int[] clipLocation = new int[2];
    private Output current;
    private SurfaceControl viewport;
    private boolean available;
    private boolean presentationSuspended;
    private boolean staging;
    private int displayedSlot;
    private int stagedSlot;
    private float retainedAlpha;
    private Method setMatrix;
    private Method setWindowCrop;
    private Method setCornerRadius;
    private final android.view.ViewTreeObserver.OnPreDrawListener sync = () -> {
        updateLayer(); return true;
    };

    DirectCameraSurface(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        getHolder().setFormat(PixelFormat.TRANSPARENT);
        getHolder().addCallback(this);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    boolean available() { return available; }

    int stageOutput() {
        if (current == null || viewport == null && current.retainedRoot == null)
            throw new IllegalStateException("camera output unavailable");
        if (current.alternate == null) {
            SurfaceControl layer = null;
            Surface surface = null;
            try {
                layer = new SurfaceControl.Builder().setName("byd-camera-staged")
                        .setParent(viewport != null ? viewport : current.retainedRoot).setBufferSize(current.width, current.height)
                        .setFormat(PixelFormat.RGBA_8888).setOpaque(opaqueOutput()).build();
                surface = Surface.class.getConstructor().newInstance();
                Surface.class.getMethod("copyFrom", SurfaceControl.class).invoke(surface, layer);
                current.alternate = new Output(layer, surface, current.width, current.height);
            } catch (ReflectiveOperationException | RuntimeException failure) {
                if (surface != null) surface.release();
                if (layer != null) layer.release();
                throw new IllegalStateException("staged camera layer creation failed", failure);
            }
        }
        if (!staging) retainedAlpha = viewAlpha();
        staging = true;
        stagedSlot = 1 - displayedSlot;
        updateLayer();
        return stagedSlot;
    }

    Surface alternateSurface() { return current.alternate.surface; }

    void resizeStagedOutput(int width, int height) {
        if (!staging) throw new IllegalStateException("camera resize requires a staged output");
        Output output = stagedSlot == 0 ? current : current.alternate;
        if (output.width == width && output.height == height) return;
        try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
            transaction.setBufferSize(output.layer, width, height).apply();
        }
        output.width = width;
        output.height = height;
    }

    static void commitStages(DirectCameraSurface... views) {
        try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
            for (DirectCameraSurface view : views) if (view != null) {
                if (view.staging) {
                    view.displayedSlot = view.stagedSlot;
                    view.staging = false;
                }
                view.updateLayer(transaction);
            }
            transaction.apply();
        }
    }

    Output createOutput(int width, int height, boolean allowDetached) {
        if ((!available && !allowDetached) || current != null) throw new IllegalStateException("camera layer unavailable");
        SurfaceControl layer = null;
        SurfaceControl retainedRoot = null;
        Surface surface = null;
        try {
            if (allowDetached) {
                SurfaceControl.Builder builder = new SurfaceControl.Builder().setName("byd-camera-retained");
                SurfaceControl.Builder.class.getMethod("setContainerLayer").invoke(builder);
                retainedRoot = builder.build();
            }
            SurfaceControl parent = available && !presentationSuspended ? surfaceControl() : null;
            layer = new SurfaceControl.Builder().setName("byd-camera-direct")
                    .setParent(parent != null ? parent : retainedRoot).setBufferSize(width, height)
                    .setFormat(PixelFormat.RGBA_8888).setOpaque(opaqueOutput()).build();
            surface = Surface.class.getConstructor().newInstance();
            Surface.class.getMethod("copyFrom", SurfaceControl.class).invoke(surface, layer);
            setMatrix = SurfaceControl.Transaction.class.getMethod("setMatrix",
                    SurfaceControl.class, float.class, float.class, float.class, float.class);
            setWindowCrop = SurfaceControl.Transaction.class.getMethod("setWindowCrop",
                    SurfaceControl.class, Rect.class);
            setCornerRadius = SurfaceControl.Transaction.class.getMethod("setCornerRadius",
                    SurfaceControl.class, float.class);
            viewport = parent;
            current = new Output(layer, surface, width, height);
            current.retainedRoot = retainedRoot;
            updateLayer();
            return current;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            current = null;
            viewport = null;
            if (surface != null) surface.release();
            if (layer != null) layer.release();
            if (retainedRoot != null) retainedRoot.release();
            throw new IllegalStateException("direct camera layer creation failed", failure);
        }
    }

    Output retireOutput() {
        Output previous = current;
        current = null;
        viewport = null;
        staging = false;
        displayedSlot = 0;
        if (previous != null) previous.hide();
        return previous;
    }

    void suspendPresentation() {
        presentationSuspended = true;
        if (current != null) {
            // Keep hidden buffers in SF's traversal: Android 10 does not drain detached layers.
            try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
                transaction.setVisibility(current.layer, false).reparent(current.layer, current.retainedRoot);
                if (current.alternate != null) transaction.setVisibility(current.alternate.layer, false)
                        .reparent(current.alternate.layer, current.retainedRoot);
                transaction.apply();
            }
        }
        viewport = null;
    }

    private SurfaceControl surfaceControl() throws ReflectiveOperationException {
        return (SurfaceControl) SurfaceView.class.getMethod("getSurfaceControl").invoke(this);
    }

    void resumePresentation() {
        presentationSuspended = false;
        if (available) attachRetainedOutput();
    }

    private void attachRetainedOutput() {
        if (current == null || presentationSuspended) return;
        try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
            viewport = surfaceControl();
            transaction.reparent(current.layer, viewport);
            if (current.alternate != null) transaction.reparent(current.alternate.layer, viewport);
            transaction.apply();
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("retained camera layer attachment failed", failure);
        }
    }

    private void updateLayer() {
        syncLayers(this, null);
    }

    static void syncLayers(DirectCameraSurface first, DirectCameraSurface second) {
        if (first == null && second == null) return;
        try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
            if (first != null) first.updateLayer(transaction);
            if (second != null) second.updateLayer(transaction);
            transaction.apply();
        }
    }

    private void updateLayer(SurfaceControl.Transaction transaction) {
        Output output = current;
        if (output == null || !output.layer.isValid() || viewport == null || !viewport.isValid()
                || getWidth() == 0 || getHeight() == 0) return;
        float alpha = staging ? retainedAlpha : viewAlpha();
        for (View view = this; view != null;) {
            if (view.getVisibility() != VISIBLE) alpha = 0f;
            ViewParent parent = view.getParent();
            view = parent instanceof View ? (View) parent : null;
        }
        try {
            float radius = viewportClip();
            setWindowCrop.invoke(transaction, viewport, clip);
            setCornerRadius.invoke(transaction, viewport, radius);
            updateOutput(transaction, output, displayedSlot == 0 ? alpha : 0f, radius);
            if (output.alternate != null)
                updateOutput(transaction, output.alternate, displayedSlot == 1 ? alpha : 0f, radius);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("direct camera transform failed", failure);
        }
    }

    private float viewAlpha() {
        float alpha = 1f;
        for (View view = this; view != null;) {
            alpha *= view.getAlpha();
            if (view.getVisibility() != VISIBLE) alpha = 0f;
            ViewParent parent = view.getParent();
            view = parent instanceof View ? (View) parent : null;
        }
        return alpha;
    }

    private static boolean opaqueOutput() {
        // Android 10's opaque rounded-layer optimization can create a negative scissor after scaling.
        return Build.VERSION.SDK_INT != 29;
    }

    private void updateOutput(SurfaceControl.Transaction transaction, Output output, float alpha, float radius)
            throws ReflectiveOperationException {
            // Arbitrary rotation belongs in GLES: app-UID SurfaceFlinger rejects it, and
            // shell-UID rotated child layers cannot be clipped to a rectangular ancestor.
            setMatrix.invoke(transaction, output.layer, (float) getWidth() / output.width,
                    0f, 0f, (float) getHeight() / output.height);
            transaction.setVisibility(output.layer, true)
                    .setLayer(output.layer, 1).setAlpha(output.layer, alpha);
            if (Build.VERSION.SDK_INT == 29 && (output.loggedWidth != getWidth()
                    || output.loggedHeight != getHeight() || output.loggedBufferWidth != output.width
                    || output.loggedBufferHeight != output.height || output.loggedRadius != radius
                    || !output.loggedClip.equals(clip))) {
                output.loggedWidth = getWidth(); output.loggedHeight = getHeight();
                output.loggedBufferWidth = output.width; output.loggedBufferHeight = output.height;
                output.loggedRadius = radius; output.loggedClip.set(clip);
                if (android.os.Process.myUid() != 2000) CameraViewingDiagnostics.initializeApp(getContext());
                CameraViewingDiagnostics.detail("direct_layer_geometry", "camera",
                        "layer=" + output.layer + " uid=" + android.os.Process.myUid()
                        + " pid=" + android.os.Process.myPid()
                        + " elapsed_ms=" + android.os.SystemClock.elapsedRealtime()
                        + " buffer=" + output.width + "x" + output.height
                        + " view=" + getWidth() + "x" + getHeight() + " crop=" + clip
                        + " radius=" + radius + " alpha=" + alpha
                        + " opaque=false android10_scissor_workaround=true");
            }
    }

    /** Native children do not inherit View outlines; mirror the enclosing pane's rounded bounds. */
    private float viewportClip() {
        clip.set(0, 0, getWidth(), getHeight());
        getLocationInWindow(surfaceLocation);
        for (ViewParent parent = getParent(); parent instanceof View;) {
            View view = (View) parent;
            if (view.getClipToOutline() && view.getOutlineProvider() != null) {
                outline.setEmpty();
                view.getOutlineProvider().getOutline(view, outline);
                if (outline.getRect(clip)) {
                    view.getLocationInWindow(clipLocation);
                    clip.offset(clipLocation[0] - surfaceLocation[0],
                            clipLocation[1] - surfaceLocation[1]);
                    return Math.max(0f, outline.getRadius());
                }
            }
            parent = view.getParent();
        }
        clip.set(0, 0, getWidth(), getHeight());
        return 0f;
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getViewTreeObserver().addOnPreDrawListener(sync);
    }

    @Override protected void onDetachedFromWindow() {
        getViewTreeObserver().removeOnPreDrawListener(sync);
        super.onDetachedFromWindow();
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        available = true;
        attachRetainedOutput();
        listener.available();
    }
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        updateLayer(); listener.resized();
    }
    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        available = false;
        viewport = null;
        listener.destroyed();
    }
}
