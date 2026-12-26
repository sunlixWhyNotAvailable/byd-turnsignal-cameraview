package com.byd.extend

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.database.ContentObserver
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
import android.view.WindowInsetsController
import android.view.Window
import androidx.core.view.doOnPreDraw
import android.os.SystemClock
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

    private var expectedWidth = 0
    private var expectedHeight = 0
    private var lastBounds = ""
    private var report: ((Boolean) -> Unit)? = null

    companion object {
        fun deactivate(view: View): LayoutParams {
            view.visibility = View.GONE
            return (view.layoutParams as LayoutParams).apply {
                alpha = 0f
                flags = flags or LayoutParams.FLAG_NOT_TOUCHABLE
            }
        }

        fun covers(attached: Boolean, left: Int, top: Int, width: Int, height: Int,
            expectedWidth: Int, expectedHeight: Int) = attached && expectedWidth > 0 && expectedHeight > 0 &&
            left <= 0 && top <= 0 && width + left >= expectedWidth && height + top >= expectedHeight
    }

    private fun checkBounds(view: View) {
        if (strip !== view) return
        val xy = IntArray(2)
        view.getLocationOnScreen(xy)
        val attached = view.isAttachedToWindow && view.isShown
        val bounds = "attached=$attached left=${xy[0]} top=${xy[1]} width=${view.width} height=${view.height}" +
            " expected=${expectedWidth}x$expectedHeight"
        if (lastBounds == bounds) return
        lastBounds = bounds
        TabletAccess.event("strip_bounds", bounds)
        report?.invoke(covers(attached, xy[0], xy[1], view.width, view.height, expectedWidth, expectedHeight))
    }

    fun show(width: Int, height: Int, onCoverage: (Boolean) -> Unit) {
        // A full-screen camera can report zero insets without ending the active lock.
        var stripHeight = if (height > 0) height else if (strip?.parent != null) expectedHeight else height
        if (stripHeight <= 0 && width > 0) {
            if (Build.VERSION.SDK_INT >= 30) stripHeight = windows.maximumWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
            if (stripHeight <= 0) {
                val id = owner.resources.getIdentifier("status_bar_height", "dimen", "android")
                if (id != 0) stripHeight = owner.resources.getDimensionPixelSize(id)
            }
        }
        if (stripHeight <= 0 || width <= 0) {
            hide()
            TabletAccess.event("strip_missing_insets", "width=$width height=$height")
            onCoverage(false)
            return
        }
        report = onCoverage
        val current = strip
        if (current?.parent != null && current.visibility == View.VISIBLE &&
            expectedWidth == width && expectedHeight == stripHeight) return
        expectedWidth = width
        expectedHeight = stripHeight
        lastBounds = ""
        val params = LayoutParams(LayoutParams.MATCH_PARENT, stripHeight, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.OPAQUE).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
        }
        if (current?.parent != null) {
            windows.updateViewLayout(current, params)
            current.visibility = View.VISIBLE
            current.doOnPreDraw { checkBounds(current) }
        } else {
            val view = View(owner).apply {
                setBackgroundColor(android.graphics.Color.BLACK)
                isClickable = true
                isSoundEffectsEnabled = false
                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> checkBounds(v) }
                addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) {
                        if (strip === v) {
                            strip = null
                            report?.invoke(false)
                        }
                    }
                })
            }
            windows.addView(view, params)
            strip = view
            view.doOnPreDraw { checkBounds(view) }
        }
    }

    fun hide() {
        report = null
        val current = strip ?: return
        try { windows.removeViewImmediate(current) }
        catch (error: RuntimeException) {
            if (current.parent != null) {
                try {
                    windows.updateViewLayout(current, deactivate(current))
                } catch (fallback: RuntimeException) {
                    error.addSuppressed(fallback)
                }
            }
            TabletAccess.failure("remove status strip", error)
        }
        TabletAccess.event("strip_removed", "detached=${current.parent == null}")
        if (current.parent == null) strip = null
    }
}

internal class TabletWindows(private val app: android.app.Application) {
    private companion object {
        const val SHADE_VISIBLE = "expand_view_visible"
        const val SHADE_TIMEOUT_MS = 8_000L
    }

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

    private var paused = false
    private var covered: Boolean? = null
    private var controlsBars: Boolean? = null
    private var warned = false
    private var removeControlsListener: (() -> Unit)? = null

    private fun checkShade() {
        if (cover == null) return
        // Insets ownership can change while the independent strip still blocks every swipe.
        if (covered == false && !warned) {
            warned = true
            TabletAccess.event("shade_unavailable", "coverage=$covered control=$controlsBars")
            TabletAccess.notice(R.string.tablet_shade_warning)
        } else if (covered == true) warned = false
    }

    @androidx.annotation.RequiresApi(30)
    private fun watchControls(dialog: ComponentDialog) {
        if (removeControlsListener != null) return
        val controller = checkNotNull(dialog.window!!.insetsController)
        controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        val listener = WindowInsetsController.OnControllableInsetsChangedListener { _, types ->
            if (cover === dialog) {
                val owned = types and WindowInsets.Type.statusBars() != 0
                if (controlsBars != owned) {
                    controlsBars = owned
                    TabletAccess.event("status_control", "controlled=$owned")
                    dialog.window!!.decorView.postOnAnimation { if (cover === dialog) checkShade() }
                }
            }
        }
        controller.addOnControllableInsetsChangedListener(listener)
        removeControlsListener = { controller.removeOnControllableInsetsChangedListener(listener) }
    }

    private var shade: ContentObserver? = null

    private fun shadeVisible() = Settings.System.getInt(app.contentResolver, SHADE_VISIBLE, 0) == 1

    /**
     * Over an app that hides the status bar, the system hands the second top swipe from our strip
     * to the bar, whatever window lies above it. The BYD shade reports itself in this setting.
     */
    private fun watchShade() {
        val observer = object : ContentObserver(main) {
            private var deadline = 0L

            override fun onChange(selfChange: Boolean) {
                checkState(1)
            }

            fun checkState(attempt: Int) {
                if (shade !== this) return
                val visible = try { shadeVisible() } catch (error: RuntimeException) {
                    main.removeCallbacksAndMessages(this)
                    deadline = 0L
                    TabletAccess.failure("read status shade", error)
                    TabletAccess.notice(R.string.tablet_shade_warning)
                    return
                }
                if (!visible) {
                    if (deadline != 0L) {
                        main.removeCallbacksAndMessages(this)
                        deadline = 0L
                        TabletAccess.event("shade_closed")
                    }
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (attempt == 1) {
                    if (deadline != 0L) return // Repeated visible notifications share one deadline.
                    deadline = now + SHADE_TIMEOUT_MS
                }
                if (now >= deadline) {
                    TabletAccess.event("shade_stays_open")
                    TabletAccess.notice(R.string.tablet_shade_warning)
                    return
                }
                closeShade(attempt)
                // SystemUI may ignore collapse while opening. Allow the closing animation to finish.
                val delay = (deadline - SystemClock.elapsedRealtime()).coerceIn(0L, 500L)
                main.postAtTime({ checkState(attempt + 1) }, this, SystemClock.uptimeMillis() + delay)
            }
        }
        app.contentResolver.registerContentObserver(Settings.System.getUriFor(SHADE_VISIBLE), false, observer)
        shade = observer
        observer.checkState(1)
    }

    private fun closeShade(attempt: Int) {
        TabletAccess.event("shade_close", "attempt=$attempt camera=$paused control=$controlsBars")
        try {
            // The accessibility action covers only the stock Android panel, not the BYD shade.
            val bar = checkNotNull(app.getSystemService("statusbar"))
            bar.javaClass.getMethod("collapsePanels").invoke(bar)
        } catch (error: Exception) {
            TabletAccess.failure("close status shade", error)
        }
    }

    private fun releaseStrip() {
        try { removeControlsListener?.invoke() }
        catch (error: RuntimeException) { TabletAccess.failure("release lock bar listener", error) }
        removeControlsListener = null
        owner?.tabletStrip?.hide()
        controlsBars = null
        covered = null
    }

    private fun applyCoverState(window: Window) {
        // The OEM Activity can be below an app overlay. Keep the surface warm but transparent and inert.
        window.attributes = window.attributes.apply {
            val passThrough = LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE
            flags = if (paused) flags or passThrough else flags and passThrough.inv()
            alpha = if (paused) 0f else 1f
        }
    }

    @Suppress("DEPRECATION")
    private fun presented(dialog: ComponentDialog, started: Long) {
        val decor = dialog.window!!.decorView
        try {
            if (Build.VERSION.SDK_INT >= 30) watchControls(dialog)
            else decor.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        } catch (error: RuntimeException) {
            TabletAccess.failure("set lock system bars behavior", error)
            controlsBars = false
        }
        decor.requestApplyInsets()
        decor.doOnPreDraw {
            if (cover !== dialog || paused) return@doOnPreDraw
            TabletAccess.event("cover_shown", "attached=${decor.isAttachedToWindow} size=${decor.width}x${decor.height}")
            if (DiagnosticLogPolicy.extended()) TabletAccess.event("cover_timing",
                "to_draw_ms=${SystemClock.elapsedRealtime() - started}")
            checkShade()
        }
        decor.invalidate()
    }

    fun show(service: WeatherRefreshAccessibilityService, lock: TabletSession,
        submit: (String, Boolean) -> Boolean?, failed: () -> Unit) {
        if (owner === service && visibility != null) return
        dismiss()
        owner = service
        // This receiver must also work before the camera helper has reconnected.
        val runtime = OemCameraVisibilityRuntime(app, main, { known, pano, source ->
            if (owner === service && TabletAccess.session === lock) {
                TabletAccess.checkExpiry()
                if (TabletAccess.session !== lock) return@OemCameraVisibilityRuntime
                val pause = known && pano || cameras.isNotEmpty()
                val dialog = cover
                if (dialog == null || paused != pause) {
                    val started = SystemClock.elapsedRealtime()
                    paused = pause
                    if (pause) {
                        TabletAccess.event("camera_pause", "pano=$pano legacy=${cameras.isNotEmpty()} source=$source")
                    } else if (dialog != null) TabletAccess.event("camera_resume", "source=$source")
                    if (dialog == null) open(service, lock, submit, failed, started)
                    else try {
                        applyCoverState(checkNotNull(dialog.window))
                        if (!paused) presented(dialog, started)
                    } catch (error: RuntimeException) {
                        TabletAccess.failure("switch lock camera priority", error)
                        failed()
                    }
                }
            }
        }, { kind, fields ->
            if (fields.contains("error")) AvasRecoveryJournal.event(app, kind, *fields)
        })
        visibility = runtime
        runtime.start()
    }

    @Suppress("DEPRECATION")
    private fun open(service: WeatherRefreshAccessibilityService, lock: TabletSession,
        submit: (String, Boolean) -> Boolean?, failed: () -> Unit, started: Long) {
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
            applyCoverState(window)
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
                    val size = android.graphics.Point()
                    display?.getRealSize(size)
                    service.tabletStrip.show(size.x, top) { ok ->
                        if (cover === dialog) {
                            covered = ok
                            checkShade()
                        }
                    }
                } catch (error: RuntimeException) {
                    TabletAccess.failure("attach status strip", error)
                    covered = false
                    checkShade()
                }
                view.onApplyWindowInsets(insets)
            }
            dialog.setContentView(content)
            cover = dialog
            dialog.show()
            watchShade()
            presented(dialog, started)
        } catch (error: RuntimeException) {
            TabletAccess.failure("show lock screen", error)
            failed()
        }
    }

    private fun hideCover() {
        shade?.let {
            shade = null
            main.removeCallbacksAndMessages(it)
            try { app.contentResolver.unregisterContentObserver(it) }
            catch (error: RuntimeException) { TabletAccess.failure("unregister status shade observer", error) }
        }
        releaseStrip()
        warned = false
        paused = false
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
