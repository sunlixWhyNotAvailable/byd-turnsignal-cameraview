package com.byd.extend;

import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.util.Log;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import java.lang.reflect.Method;
import com.byd.extend.remote.CameraViewingDiagnostics;

/** Mirrors the configured black View below SurfaceView holes; owns no input window. */
final class DirectCameraBackdrop extends View {
    private final Rect clip = new Rect();
    private final int[] location = new int[2];
    private SurfaceControl layer;
    private Method setPosition;
    private Method setCrop;
    private Method setRelativeLayer;
    private static volatile boolean rootControlMissing;
    private Method getRootSurfaceControl;
    private Method getViewRoot;
    private boolean failed;
    private final ViewTreeObserver.OnPreDrawListener sync = () -> {
        updateLayer();
        return true;
    };

    DirectCameraBackdrop(Context context) { super(context); }

    private void updateLayer() {
        if (Build.VERSION.SDK_INT < 29 || failed || getWidth() == 0 || getHeight() == 0) return;
        try {
            if (getViewRoot == null) getViewRoot = View.class.getMethod("getViewRootImpl");
            Object viewRoot = getViewRoot.invoke(this);
            if (viewRoot == null) return;
            if (getRootSurfaceControl == null) {
                try {
                    getRootSurfaceControl = viewRoot.getClass().getMethod("getSurfaceControl");
                } catch (NoSuchMethodException missing) {
                    // The black View remains in the layout even without the extra native layer.
                    rootControlMissing = true;
                    getViewTreeObserver().removeOnPreDrawListener(sync);
                    CameraViewingDiagnostics.failure("reverse_backdrop_view_only", "graphics", missing);
                    return;
                }
            }
            SurfaceControl parent = (SurfaceControl) getRootSurfaceControl.invoke(viewRoot);
            if (parent == null || !parent.isValid()) return;
            if (layer == null) {
                SurfaceControl.Builder builder = new SurfaceControl.Builder()
                        .setName("byd-reverse-backdrop").setParent(parent);
                SurfaceControl.Builder.class.getMethod("setColorLayer").invoke(builder);
                layer = builder.build();
                setPosition = SurfaceControl.Transaction.class.getMethod("setPosition",
                        SurfaceControl.class, float.class, float.class);
                setCrop = SurfaceControl.Transaction.class.getMethod("setWindowCrop",
                        SurfaceControl.class, Rect.class);
                setRelativeLayer = SurfaceControl.Transaction.class.getMethod("setRelativeLayer",
                        SurfaceControl.class, SurfaceControl.class, int.class);
                try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
                    SurfaceControl.Transaction.class.getMethod("setColor",
                            SurfaceControl.class, float[].class)
                            .invoke(transaction, layer, new float[]{0f, 0f, 0f});
                    transaction.apply();
                }
                CameraViewingDiagnostics.detail("reverse_backdrop_created", "graphics",
                        "uid=" + android.os.Process.myUid() + " pid=" + android.os.Process.myPid()
                        + " elapsed_ms=" + android.os.SystemClock.elapsedRealtime()
                        + " layer=" + layer + " parent=" + parent
                        + " size=" + getWidth() + "x" + getHeight());
            }
            float alpha = 1f;
            for (View view = this; view != null;) {
                alpha *= view.getAlpha();
                if (view.getVisibility() != VISIBLE) alpha = 0f;
                ViewParent ancestor = view.getParent();
                view = ancestor instanceof View ? (View) ancestor : null;
            }
            boolean visible = getLocalVisibleRect(clip) && alpha > 0f;
            getLocationInWindow(location);
            try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
                // Follow replacement window surfaces; SurfaceView is at -2 relative to this root.
                transaction.reparent(layer, parent);
                setRelativeLayer.invoke(transaction, layer, parent, Integer.MIN_VALUE);
                setPosition.invoke(transaction, layer, (float) location[0], (float) location[1]);
                if (visible) setCrop.invoke(transaction, layer, clip);
                transaction.setAlpha(layer, alpha).setVisibility(layer, visible).apply();
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            failed = true;
            CameraViewingDiagnostics.failure("reverse_backdrop_unavailable", "graphics", error);
            releaseLayer();
            Log.e("ReverseCameraView", "native backdrop unavailable", error);
        }
    }

    @android.annotation.TargetApi(29) // A non-null layer can only be created after updateLayer's API29 guard.
    private void releaseLayer() {
        if (layer == null) return;
        try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
            transaction.setVisibility(layer, false).reparent(layer, null).apply();
            CameraViewingDiagnostics.detail("reverse_backdrop_detached", "graphics",
                    "layer=" + layer + " elapsed_ms=" + android.os.SystemClock.elapsedRealtime());
        } catch (RuntimeException error) {
            CameraViewingDiagnostics.failure("reverse_backdrop_detach", "graphics", error);
            Log.w("ReverseCameraView", "native backdrop detach failed", error);
        } finally {
            layer.release();
            layer = null;
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (android.os.Process.myUid() != 2000) CameraViewingDiagnostics.initializeApp(getContext());
        failed = false;
        if (Build.VERSION.SDK_INT >= 29 && !rootControlMissing)
            getViewTreeObserver().addOnPreDrawListener(sync);
    }

    @Override protected void onDetachedFromWindow() {
        getViewTreeObserver().removeOnPreDrawListener(sync);
        releaseLayer();
        super.onDetachedFromWindow();
    }
}
