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
    var insetX = 0
    var insetY = 0
    fun addView(view: View, layout: WindowManager.LayoutParams) {
        check(!hosts.containsKey(view)) { "Recording widget window already attached" }
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: error("Recording widget display unavailable")
        val layer = Int.MAX_VALUE - when (view) { is RecordingModeCircle -> 1; is TextView -> 2; else -> 3 }
        val host = CameraOverlayHost.create(context, display, layer, "recording_widget", -1, events)
        try {
            host.attach(view, layout.width, layout.height, layout.x + insetX, layout.y + insetY, "BYD Extend recording widget", true, true)
            host.setVisible(true, layout.alpha)
            hosts[view] = host
        } catch (failure: Exception) {
            try { release(host) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw IllegalStateException("Recording widget surface attachment failed", failure)
        }
    }
    fun updateViewLayout(view: View, layout: WindowManager.LayoutParams) {
        val host = hosts[view] ?: error("Recording widget window not attached")
        try {
            if (host.width() != layout.width || host.height() != layout.height) {
                removeViewImmediate(view); addView(view, layout)
            } else {
                host.setPosition(layout.x + insetX, layout.y + insetY)
                host.setVisible(true, layout.alpha)
            }
        } catch (failure: Exception) { throw IllegalStateException("Recording widget surface update failed", failure) }
    }
    fun removeViewImmediate(view: View) {
        val host = hosts[view] ?: return
        try { release(host); hosts.remove(view) }
        catch (failure: Exception) { throw IllegalStateException("Recording widget surface release failed", failure) }
    }
    private fun release(host: CameraOverlayHost) {
        if (host is LegacyCameraOverlayHost) host.remove() else host.quiesce()
    }
    fun close() {
        hosts.keys.toList().forEach { view ->
            try { removeViewImmediate(view) } catch (failure: Exception) {
                events.accept("recording_widget_cleanup_error", arrayOf("error", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure)))
            }
        }
    }
}
