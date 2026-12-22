package com.byd.extend

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import androidx.activity.ComponentDialog
import androidx.compose.ui.platform.ComposeView
import com.byd.extend.ui.tablet.TabletLockScreen
import com.byd.extend.ui.tablet.TabletWallpaperState

/** The service owns only the status bar strip. Its window token dies with the service. */
internal class TabletStatusStrip(private val owner: AccessibilityService) {
    private var strip: View? = null
    private val windows get() = owner.getSystemService(WindowManager::class.java)

    fun show(height: Int) {
        if (height <= 0) { hide(); return }
        if (strip?.layoutParams?.height == height) return
        val params = LayoutParams(LayoutParams.MATCH_PARENT, height, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.OPAQUE).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
        }
        val current = strip
        if (current != null) windows.updateViewLayout(current, params)
        else {
            val view = View(owner).apply {
                setBackgroundColor(android.graphics.Color.BLACK)
                isClickable = true
                isSoundEffectsEnabled = false
            }
            windows.addView(view, params)
            strip = view
        }
    }

    fun hide() {
        val current = strip ?: return
        try { windows.removeViewImmediate(current) }
        catch (error: RuntimeException) { TabletAccess.failure("remove status strip", error) }
        if (current.parent == null) strip = null
    }
}

internal class TabletWindows(private val app: android.app.Application) {
    private val main = Handler(Looper.getMainLooper())
    private val display get() = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
    private fun windowContext(display: Display): Context {
        val base = app.createDisplayContext(display)
        return if (Build.VERSION.SDK_INT >= 30) base.createWindowContext(LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            else base
    }

    private var circle: TabletLockWidget? = null
    private var cover: ComponentDialog? = null
    private var visibility: OemCameraVisibilityRuntime? = null
    private var owner: WeatherRefreshAccessibilityService? = null
    // Legacy blind panes are warm WMS overlays at the same level as the cover.
    private val cameras = mutableSetOf<AppBlindWindow>()

    fun legacyCamera(window: AppBlindWindow, shown: Boolean) {
        val changed = if (shown) cameras.add(window) else cameras.remove(window)
        if (changed) visibility?.reportStatus()
    }

    fun widget(enabled: Boolean) {
        val display = display
        if (!enabled || display == null || display.state != Display.STATE_ON || !Settings.canDrawOverlays(app)) {
            circle?.hide()
            return
        }
        try {
            val context = windowContext(display)
            val windows = context.getSystemService(WindowManager::class.java)
            val widget = circle ?: TabletLockWidget(context, windows,
                LayoutParams(1, 1, LayoutParams.TYPE_APPLICATION_OVERLAY,
                    LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT)
                    .apply { gravity = Gravity.TOP or Gravity.START }).also { circle = it }
            val metrics = context.resources.displayMetrics
            widget.show(metrics.widthPixels / metrics.density, metrics.heightPixels / metrics.density, TabletAccess.strings())
        } catch (error: RuntimeException) {
            TabletAccess.failure("show lock widget", error)
            circle?.hide()
        }
    }

    fun show(service: WeatherRefreshAccessibilityService, lock: TabletSession,
        submit: (String, Boolean) -> Boolean?, failed: () -> Unit) {
        if (owner === service && visibility != null) return
        dismiss()
        owner = service
        // This receiver must also work before the camera helper has reconnected.
        visibility = OemCameraVisibilityRuntime(app, main, { known, pano, _ ->
            if (owner === service && TabletAccess.session === lock) {
                TabletAccess.checkExpiry()
                if (TabletAccess.session !== lock) return@OemCameraVisibilityRuntime
                if (known && pano || cameras.isNotEmpty()) hideCover()
                else if (cover == null) open(service, lock, submit, failed)
            }
        }, { kind, fields ->
            if (fields.contains("error")) AvasRecoveryJournal.event(app, kind, *fields)
        }).also { it.start() }
    }

    @Suppress("DEPRECATION")
    private fun open(service: WeatherRefreshAccessibilityService, lock: TabletSession,
        submit: (String, Boolean) -> Boolean?, failed: () -> Unit) {
        try {
            val context = windowContext(checkNotNull(display))
            val dialog = ComponentDialog(context, android.R.style.Theme_Material_NoActionBar)
            dialog.setCancelable(false)
            val window = checkNotNull(dialog.window)
            window.setType(LayoutParams.TYPE_APPLICATION_OVERLAY)
            window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
            window.addFlags(LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false)
                window.attributes = window.attributes.apply { setFitInsetsTypes(0) }
            }
            window.setLayout(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            val wallpaper = TabletWallpaperState(app, TabletAccess.prefs)
            val strings = TabletAccess.strings()
            val colors = TabletAccess.palette()
            val content = ComposeView(dialog.context)
            content.setContent { TabletLockScreen(lock, wallpaper, colors, strings, submit) }
            window.decorView.setOnApplyWindowInsetsListener { view, insets ->
                if (cover === dialog) try {
                    val top = if (Build.VERSION.SDK_INT >= 30)
                        insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
                    else insets.stableInsetTop
                    service.tabletStrip.show(top)
                } catch (error: RuntimeException) {
                    TabletAccess.failure("attach status strip", error)
                    main.post { if (cover === dialog) failed() }
                }
                view.onApplyWindowInsets(insets)
            }
            dialog.setContentView(content)
            cover = dialog
            dialog.show()
            window.decorView.requestApplyInsets()
        } catch (error: RuntimeException) {
            TabletAccess.failure("show lock screen", error)
            failed()
        }
    }

    private fun hideCover() {
        owner?.tabletStrip?.hide()
        val old = cover
        cover = null
        try { old?.dismiss() }
        catch (error: RuntimeException) { TabletAccess.failure("dismiss lock screen", error) }
    }

    fun dismiss() {
        visibility?.stopForTeardown()
        visibility = null
        hideCover()
        owner = null
    }
}
