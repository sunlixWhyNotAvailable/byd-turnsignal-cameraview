package com.byd.extend;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.Process;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.function.Consumer;

/** Adds outside delivery to this menu's existing input channel, under its actual shell owner. */
@SuppressLint({"BlockedPrivateApi", "SoonBlockedPrivateApi", "DiscouragedPrivateApi", "PrivateApi", "NewApi"})
final class RecordingWidgetOutsideInput implements ViewTreeObserver.OnGlobalLayoutListener {
    private final Object viewRoot;
    private final View view;
    private final int displayId;
    private final Consumer<Exception> failure;
    private final Class<?> handleClass;
    private final Method publish;
    private Object handle;
    private IBinder channelToken;

    static void install(Context context, Object host, View view, int displayId,
            Consumer<Exception> failure) throws Exception {
        if (!(view instanceof RecordingWidgetMenuView))
            throw new IllegalArgumentException("Outside input is restricted to the recording menu");
        if (Process.myUid() != 2000 || !"com.android.shell".equals(context.getPackageName()))
            throw new SecurityException("Recording menu input requires the actual shell identity");
        if (context.checkSelfPermission("android.permission.ACCESS_SURFACE_FLINGER")
                != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("Shell lacks ACCESS_SURFACE_FLINGER for recording menu input");
        RecordingWidgetOutsideInput listener = new RecordingWidgetOutsideInput(host, view, displayId, failure);
        view.getViewTreeObserver().addOnGlobalLayoutListener(listener);
        // setView has scheduled the initial traversal; later layouts restore flags after relayout.
    }

    private RecordingWidgetOutsideInput(Object host, View view, int displayId,
            Consumer<Exception> failure) throws Exception {
        this.viewRoot = field(host, "mViewRoot");
        this.view = view;
        this.displayId = displayId;
        this.failure = failure;
        handleClass = Class.forName("android.view.InputWindowHandle");
        publish = SurfaceControl.Transaction.class.getDeclaredMethod("setInputWindowInfo", SurfaceControl.class, handleClass);
        publish.setAccessible(true);
    }

    @Override public void onGlobalLayout() {
        try {
            SurfaceControl surface = (SurfaceControl) field(viewRoot, "mSurfaceControl");
            if (surface == null || !surface.isValid()) return;
            IBinder token = inputToken(viewRoot);
            if (handle == null || !token.equals(channelToken)) {
                handle = createHandle(field(viewRoot, "mWindow"), token, displayId);
                channelToken = token;
            }
            // WMS filters WATCH_OUTSIDE_TOUCH from embedded windows. Publish only our real channel
            // on its own child Surface, keeping its owner, display, trusted state and cropped bounds.
            try (SurfaceControl.Transaction transaction = new SurfaceControl.Transaction()) {
                publish.invoke(transaction, surface, handle);
                transaction.apply();
            }
        } catch (Throwable error) {
            view.getViewTreeObserver().removeOnGlobalLayoutListener(this);
            failure.accept(new IllegalStateException("Cannot configure recording menu outside input", error));
        }
    }

    static IBinder inputToken(Object viewRoot) throws Exception {
        // Newer ViewRootImpl keeps the channel in its receiver, not in mInputChannel.
        IBinder token = (IBinder) viewRoot.getClass().getMethod("getInputToken").invoke(viewRoot);
        if (token == null) throw new IllegalStateException("Recording menu input token missing");
        return token;
    }

    static Object createHandle(Object window, IBinder token, int displayId) throws Exception {
        if (window == null || token == null || displayId < 0)
            throw new IllegalArgumentException("Recording menu window, input token and display are required");
        Class<?> handleClass = Class.forName("android.view.InputWindowHandle");
        Object result = handleClass.getConstructor(Class.forName("android.view.InputApplicationHandle"), int.class)
                .newInstance(null, displayId);
        handleClass.getField("token").set(result, token);
        handleClass.getField("name").set(result, "Embedded{BYD Extend recording widget menu}");
        handleClass.getField("ownerUid").setInt(result, Process.myUid());
        handleClass.getField("ownerPid").setInt(result, Process.myPid());
        handleClass.getField("layoutParamsType").setInt(result, WindowManager.LayoutParams.TYPE_APPLICATION);
        handleClass.getField("layoutParamsFlags").setInt(result, CameraOverlayHost.windowFlags(true)
                | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH);
        try { handleClass.getField("dispatchingTimeoutMillis").setLong(result, 5_000L); }
        catch (NoSuchFieldException nanosAbi) {
            handleClass.getField("dispatchingTimeoutNanos").setLong(result, 5_000_000_000L);
        }
        Method setWindow;
        try { setWindow = handleClass.getMethod("setWindowToken", Class.forName("android.view.IWindow")); }
        catch (NoSuchMethodException olderAbi) { setWindow = null; }
        if (setWindow != null) setWindow.invoke(result, window);
        handleClass.getMethod("replaceTouchableRegionWithCrop", SurfaceControl.class).invoke(result, (Object) null);
        Field config;
        try { config = handleClass.getField("inputConfig"); }
        catch (NoSuchFieldException legacy) { config = null; }
        if (config != null) {
            Class<?> flags = Class.forName("android.os.InputConfig");
            config.setInt(result, flags.getField("NOT_FOCUSABLE").getInt(null)
                    | flags.getField("TRUSTED_OVERLAY").getInt(null)
                    | flags.getField("WATCH_OUTSIDE_TOUCH").getInt(null));
        } else {
            // Android 11 has no trusted-overlay/occlusion field; its focus booleans default false.
            Field trusted;
            try { trusted = handleClass.getField("trustedOverlay"); }
            catch (NoSuchFieldException olderAbi) { trusted = null; }
            if (trusted != null) trusted.setBoolean(result, true);
        }
        return result;
    }

    private static Object field(Object object, String name) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }
}
