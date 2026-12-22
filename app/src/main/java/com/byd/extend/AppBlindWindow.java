package com.byd.extend;

import android.content.Context;
import android.graphics.PixelFormat;
import android.provider.Settings;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/** A warm tablet pane owned by Extend. WMS enforces protected-window visibility. */
final class AppBlindWindow extends CameraOverlayHost {
    private final Context context;
    private final Display display;
    private final int layer;
    private final WindowManager manager;
    private WindowManager.LayoutParams layout;
    private View root;
    private int x;
    private boolean shown;

    AppBlindWindow(Context context, Display display, int layer) {
        this.context = context;
        this.display = display;
        this.layer = layer;
        manager = context.getSystemService(WindowManager.class);
    }

    @Override void attach(View view, int width, int height, int x, int y, String title,
            boolean touchable, boolean initiallyHidden) {
        if (!Settings.canDrawOverlays(context))
            throw new SecurityException("Extend lacks permission to show blind-spot windows");
        this.x = x;
        layout = new WindowManager.LayoutParams(width, height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                windowFlags(false) | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT);
        layout.gravity = Gravity.TOP | Gravity.LEFT;
        // Keep the SurfaceView attached and the hidden window outside the touchable display.
        layout.x = hiddenX();
        layout.y = y;
        layout.alpha = 0;
        layout.windowAnimations = 0;
        layout.setTitle(title);
        manager.addView(view, layout);
        root = view;
    }

    private int hiddenX() {
        return -context.getResources().getDisplayMetrics().widthPixels - layout.width;
    }

    @Override void setVisible(boolean visible, float alpha) {
        shown = visible;
        layout.x = visible ? x : hiddenX();
        layout.alpha = visible ? alpha : 0;
        manager.updateViewLayout(root, layout);
        TabletAccess.legacyCamera(this, visible && alpha > 0);
    }

    @Override void setPosition(int x, int y) {
        this.x = x;
        layout.y = y;
        layout.x = shown ? x : hiddenX();
        manager.updateViewLayout(root, layout);
    }

    void remove() {
        try { if (root != null && root.getParent() != null) manager.removeViewImmediate(root); }
        finally {
            if (root != null && root.getParent() == null) {
                root = null;
                TabletAccess.legacyCamera(this, false);
            }
        }
    }

    boolean attached() { return root != null; }

    @Override void quiesce() { setVisible(false, 0); }
    @Override void setStrictVisible(boolean visible, float alpha) { setVisible(visible, alpha); }
    @Override void setDiagnosticState(int requestId, String generation) {}
    @Override boolean ensureClusterAttachment() { return false; }
    @Override int width() { return layout.width; }
    @Override int height() { return layout.height; }
    @Override int layer() { return layer; }
    @Override String displayName() { return display.getName(); }
    @Override String trustedApi() { return "app_wms_application_overlay"; }
}
