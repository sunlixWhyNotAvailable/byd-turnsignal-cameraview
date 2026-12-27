package com.byd.extend;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import java.util.function.BiConsumer;
import org.json.JSONObject;

/** Event policy for camera destinations; callers own the actual camera lifecycle. */
final class ClusterDisplayLifecycle {
    static final int EVENT_ADDED = 1;
    static final int EVENT_REMOVED = 2;
    static final int EVENT_CHANGED = 3;

    static final int IGNORE = 0;
    static final int WAKE = 1;
    static final int INVALIDATE = 2;
    static final int NOTE_CHANGE = 3;

    static final String UNAVAILABLE_STAGE = "cluster_destination_unavailable";

    private ClusterDisplayLifecycle() {}

    // A display-listener denial must not abort the tablet window owner or the camera host.
    static DisplayManager listen(Context context, DisplayManager.DisplayListener listener, Handler handler,
            String owner, BiConsumer<String, Object[]> events) {
        DisplayManager manager = null;
        try {
            manager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            if (manager == null) throw new IllegalStateException("Display service unavailable");
            manager.registerDisplayListener(listener, handler);
            return manager;
        } catch (RuntimeException | LinkageError failure) {
            if (manager != null) {
                try { manager.unregisterDisplayListener(listener); }
                catch (RuntimeException | LinkageError cleanup) { failure.addSuppressed(cleanup); }
            }
            events.accept("camera_display_listener_error", new Object[]{"owner", owner, "operation", "register",
                    "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure)});
            return null;
        }
    }

    static void unlisten(DisplayManager manager, DisplayManager.DisplayListener listener,
            String owner, BiConsumer<String, Object[]> events) {
        if (manager == null) return;
        try { manager.unregisterDisplayListener(listener); }
        catch (RuntimeException | LinkageError failure) {
            events.accept("camera_display_listener_error", new Object[]{"owner", owner, "operation", "unregister",
                    "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure)});
        }
    }

    static int action(int configuredTarget, int activeDisplayId, int selectedDisplayId,
            int eventDisplayId, int event, boolean eligible) {
        if (!CameraDisplayTarget.isValid(configuredTarget)) return IGNORE;
        if (event == EVENT_REMOVED) {
            return activeDisplayId == eventDisplayId ? INVALIDATE : IGNORE;
        }
        if (event == EVENT_CHANGED && activeDisplayId == eventDisplayId) {
            if (configuredTarget == CameraDisplayTarget.TABLET) return INVALIDATE;
            return eligible ? NOTE_CHANGE : IGNORE;
        }
        if (!eligible) return IGNORE;
        if (activeDisplayId < 0 && selectedDisplayId == eventDisplayId
                && (event == EVENT_ADDED || event == EVENT_CHANGED)) {
            return WAKE;
        }
        return IGNORE;
    }

    static boolean isUnavailableError(JSONObject event) {
        return event != null
                && "camera_overlay_error".equals(event.optString("kind"))
                && UNAVAILABLE_STAGE.equals(event.optString("stage"));
    }

    static boolean matchesUnavailableError(JSONObject event, int cameraId,
            int requestId, int generation) {
        return isUnavailableError(event) && requestId > 0
                && event.optInt("camera_id", -1) == cameraId
                && event.optInt("request_id", -1) == requestId
                && event.optInt("surface_generation", -1) == generation;
    }
}
