package com.byd.extend

import android.hardware.display.DisplayManager
import android.view.Display
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/** Uses the same shell surface/input attachment and legacy fallback as retained camera controls. */
internal class RecordingWidgetWindows(private val context: CameraRuntimeContext,
    private val events: java.util.function.BiConsumer<String, Array<Any>>) {
    private val hosts = java.util.IdentityHashMap<View, CameraOverlayHost>()
    private val failedAttachments = java.util.IdentityHashMap<View, Exception>()
    var insetX = 0
    var insetY = 0
    fun addView(view: View, layout: WindowManager.LayoutParams) {
        failedAttachments[view]?.let { throw IllegalStateException("Recording widget attachment previously failed", it) }
        if (hosts.containsKey(view)) { updateViewLayout(view, layout); return }
        check(view.parent == null) { "Recording widget view already belongs to another window" }
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: error("Recording widget display unavailable")
        val layer = Int.MAX_VALUE - when (view) { is RecordingModeCircle -> 1; is TextView -> 2; else -> 3 }
        val host = CameraOverlayHost.create(context, display, layer, "recording_widget", -1, events)
        hosts[view] = host
        var hostAttached = false
        try {
            host.attach(view, layout.width, layout.height, layout.x + insetX, layout.y + insetY, "BYD Extend recording widget", true, true)
            if (view is RecordingWidgetMenuView && host is WindowlessOverlayHost) {
                host.watchOutsideTouches { error ->
                    failedAttachments[view] = error
                    events.accept("recording_widget_error", arrayOf("operation", "outside_input",
                        "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error)))
                    view.collapse(true)
                }
            }
            hostAttached = true
            host.setVisible(true, layout.alpha)
        } catch (failure: Exception) {
            if (host is WindowlessOverlayHost && !hostAttached) failedAttachments[view] = failure
            try { hideOrRemove(host) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            if (host is LegacyCameraOverlayHost && view.parent == null) hosts.remove(view)
            throw IllegalStateException("Recording widget surface attachment failed", failure)
        }
    }
    fun updateViewLayout(view: View, layout: WindowManager.LayoutParams) {
        failedAttachments[view]?.let { throw IllegalStateException("Recording widget attachment previously failed", it) }
        val host = hosts[view] ?: error("Recording widget window not attached")
        try {
            when (host) {
                is WindowlessOverlayHost -> {
                    host.relayout(layout.width, layout.height)
                    host.setPosition(layout.x + insetX, layout.y + insetY)
                }
                is LegacyCameraOverlayHost -> host.setBounds(layout.x + insetX, layout.y + insetY, layout.width, layout.height)
            }
            host.setVisible(true, layout.alpha)
        } catch (failure: Exception) { throw IllegalStateException("Recording widget surface update failed", failure) }
    }
    fun hideView(view: View) {
        val host = hosts[view] ?: return
        try {
            hideOrRemove(host)
            if (host is LegacyCameraOverlayHost) hosts.remove(view)
        }
        catch (failure: Exception) { throw IllegalStateException("Recording widget surface release failed", failure) }
    }
    private fun hideOrRemove(host: CameraOverlayHost) {
        if (host is LegacyCameraOverlayHost) host.remove() else host.quiesce()
    }
    fun close() {
        hosts.keys.toList().forEach { view ->
            try { hideView(view) } catch (failure: Exception) {
                events.accept("recording_widget_cleanup_error", arrayOf("error", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure)))
            }
        }
    }
}
