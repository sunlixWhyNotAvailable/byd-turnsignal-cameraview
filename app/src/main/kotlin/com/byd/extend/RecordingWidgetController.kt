package com.byd.extend

import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.*
import android.view.*
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Retained by the shell runtime; no Activity, camera acquisition or wake command ownership. */
internal class RecordingWidgetController(private val context: CameraRuntimeContext,
    private val main: Handler, private val event: java.util.function.BiConsumer<String, Array<Any>>) {
    private val resources get() = windowContext.resources
    private var widgetSettings = MotionRecordingWidgetSettings()
    private var mode = RecordingWidgetMode.Off
    private var powerOn = false
    private var editing = false
    private var stopped = false
    private val writes = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var displayManager: DisplayManager? = null
    private var observingDisplay = false
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = render()
        override fun onDisplayRemoved(id: Int) = render()
        override fun onDisplayChanged(id: Int) = render()
    }
    private fun dispatch(action: () -> Unit) { main.post { if (!stopped) action() } }
    fun settingsChanged() = dispatch {
        val next = RecordingWidgetStore.read(context.settings)
        widgetSettings = if (dragging) next.copy(x = widgetSettings.x, y = widgetSettings.y) else next
        mode = RecordingWidgetMode.read(context.settings.getInt(RecordingWidgetStore.MODE, 0))
        render()
    }
    fun power(on: Boolean) = dispatch { if (powerOn != on) { powerOn = on; render() } }
    private var tabletHidden = false
    fun tabletHidden(value: Boolean) = dispatch { tabletHidden = value; render() }
    fun editor(open: Boolean) = dispatch { editing = open; render() }
    fun appVisibility(visible: Boolean) = dispatch {
        if (!visible) editing = false
        if (visible && widgetSettings.hidden) {
            widgetSettings = widgetSettings.copy(hidden = false)
            persist(Bundle().apply { putBoolean("record_widget_hidden", false) })
        }
        render()
    }
    private fun persist(changes: Bundle) {
        // Keep unacknowledged gesture state in the surviving replica; only the provider confirms disk persistence.
        CameraRuntimePreferences.apply(context.settings, changes)
        writes.execute {
            try {
                val result = CameraModeClient(context).widget(changes)
                    ?: throw IllegalStateException("Widget update not acknowledged")
                val acknowledged = Bundle()
                changes.keySet().forEach { key -> when (val value = result.get(key)) {
                    is Boolean -> acknowledged.putBoolean(key, value)
                    is Float -> acknowledged.putFloat(key, value)
                    else -> error("Invalid widget persistence acknowledgement: $key")
                } }
                dispatch { context.settings.acknowledge(acknowledged); settingsChanged() }
            } catch (failure: Exception) { failure("persist_widget", failure) }
        }
    }
    private fun move(next: MotionRecordingWidgetSettings) { widgetSettings = next }
    private fun savePosition() = persist(Bundle().apply {
        putFloat("record_widget_x", widgetSettings.x); putFloat("record_widget_y", widgetSettings.y)
    })
    private fun hide() {
        widgetSettings = widgetSettings.copy(hidden = true)
        persist(Bundle().apply { putBoolean("record_widget_hidden", true) })
        android.widget.Toast.makeText(context, strings().getString(R.string.motion_record_widget_hidden), android.widget.Toast.LENGTH_LONG).show()
        render()
    }
    private fun select(next: RecordingWidgetMode) {
        if (next == mode) return
        writes.execute {
            try {
                val result = CameraModeClient(context).setWidgetRecordingMode(next.stored)
                dispatch { mode = RecordingWidgetMode.read(result.getInt("recordingMode")); render() }
            } catch (error: Exception) {
                failure("select_mode", error)
                val message = if (error is CameraModeClient.ModeException && error.code() == "permission_required")
                    R.string.motion_record_permission_denied else R.string.motion_save_error
                main.post { android.widget.Toast.makeText(context, strings().getString(message), android.widget.Toast.LENGTH_LONG).show() }
            }
        }
    }
    private fun failure(operation: String, error: Throwable) {
        event.accept("recording_widget_error", arrayOf("operation", operation, "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error)))
    }
    private fun hideWindows() {
        cancelGesture(); closeMenu(immediate = true)
        if (attached) { remove(anchor, "hide_anchor"); attached = false }
    }
    fun shutdown() { main.post {
        if (stopped) return@post
        stopped = true
        try {
            if (displayReady) hideWindows()
            if (::windows.isInitialized) windows.close()
        }
        finally {
            try { ClusterDisplayLifecycle.unlisten(displayManager, displayListener, "recording_widget", event) }
            finally { writes.shutdown() }
        }
    } }
    private lateinit var windows: RecordingWidgetWindows
    private lateinit var metrics: WindowManager
    private lateinit var windowContext: Context
    private lateinit var anchor: RecordingModeCircle
    private lateinit var menuContent: RecordingWidgetMenuView
    private var menuAttached = false
    private var attached = false
    private var dragging = false
    private var held = false
    private var gestureActive = false
    private var downX = 0f
    private var downY = 0f
    private var previousX = 0f
    private var previousY = 0f
    private var screenWidth = 1f
    private var screenHeight = 1f
    private val anchorParams = params()
    private val menuParams = params()
    private val hold = Runnable { if (gestureActive && !dragging) { held = true; closeMenu(immediate = true); hide() } }
    private inline fun checkDisplay(operation: String, action: () -> Boolean): Boolean = try {
        action()
    } catch (error: RuntimeException) {
        failure(operation, error)
        false
    } catch (error: LinkageError) {
        failure(operation, error)
        false
    }

    private val displayReady = checkDisplay("prepare_display") {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val displayContext = if (display == null) context else context.createDisplayContext(display)
        windowContext = if (Build.VERSION.SDK_INT >= 30)
            displayContext.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null) else displayContext
        metrics = windowContext.getSystemService(WindowManager::class.java)
        windows = RecordingWidgetWindows(context, event)
        anchor = RecordingModeCircle(windowContext).apply {
            isClickable = true; isLongClickable = true
            isSoundEffectsEnabled = false; isHapticFeedbackEnabled = false
            setOnClickListener { toggleMenu() }
            setOnLongClickListener { closeMenu(immediate = true); hide(); true }
        }
        menuContent = RecordingWidgetMenuView(windowContext, closed = {
            if (menuAttached) { remove(menuContent, "menu_close"); menuAttached = false }
        }) { next -> closeMenu(); select(next) }
        installTouch()
        true
    }
    private fun strings() = AppLanguage.localizedContext(context, AppLanguage.read(context.settings)).resources
    private fun dp(value: Float) = (value * resources.displayMetrics.density).roundToInt()
    private fun params() = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.LEFT }

    private fun bounds() {
        val density = resources.displayMetrics.density
        if (Build.VERSION.SDK_INT >= 30) {
            val maximum = metrics.maximumWindowMetrics
            val insets = maximum.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            windows.insetX = insets.left + maximum.bounds.left
            windows.insetY = insets.top + maximum.bounds.top
            screenWidth = (maximum.bounds.width() - insets.left - insets.right) / density
            screenHeight = (maximum.bounds.height() - insets.top - insets.bottom) / density
        } else {
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            this.metrics.defaultDisplay.getMetrics(metrics)
            screenWidth = metrics.widthPixels / density
            screenHeight = metrics.heightPixels / density
        }
    }

    private fun render() {
        if (!displayReady || stopped) return
        val widget = widgetSettings
        val needed = widget.enabled && powerOn
        if (needed != observingDisplay) {
            if (needed) displayManager = ClusterDisplayLifecycle.listen(context, displayListener, main, "recording_widget", event)
            else {
                ClusterDisplayLifecycle.unlisten(displayManager, displayListener, "recording_widget", event)
                displayManager = null
            }
            observingDisplay = needed
        }
        val visible = needed && !tabletHidden && !widget.hidden && !editing && CameraRuntimeContext.overlayAllowed(context) &&
            checkDisplay("read_display") {
                context.getSystemService(PowerManager::class.java).isInteractive &&
                    context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON
            }
        if (!visible) {
            cancelGesture()
            closeMenu(immediate = true)
            if (attached) { remove(anchor, "hide_anchor"); attached = false }
            if (!widget.enabled || widget.hidden || !CameraRuntimeContext.overlayAllowed(context)) hideWindows()
            return
        }
        try {
            bounds()
            val layout = widgetLayout()
            anchor.bind(widget, mode)
            anchor.contentDescription = strings().getString(R.string.motion_record_widget) + ": " + strings().getString(mode.title)
            anchorParams.width = dp(minOf(widget.size.toFloat(), screenWidth, screenHeight))
            anchorParams.height = anchorParams.width
            anchorParams.x = dp(layout.anchorX)
            anchorParams.y = dp(layout.anchorY)
            anchorParams.alpha = 1f - widget.transparency / 100f
            if (attached) windows.updateViewLayout(anchor, anchorParams)
            else { windows.addView(anchor, anchorParams); attached = true }
            if (menuAttached) updateMenu()
        } catch (failure: RuntimeException) {
            failure("widget_render_failed", failure)
            hideWindows()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installTouch() {
        anchor.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelGesture()
                    menuContent.touchStarted()
                    gestureActive = true
                    downX = event.rawX; downY = event.rawY; previousX = downX; previousY = downY
                    main.postDelayed(hold, 1000)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!gestureActive) return@setOnTouchListener true
                    if (!held && !dragging && hypot(event.rawX - downX, event.rawY - downY) > ViewConfiguration.get(context).scaledTouchSlop) {
                        dragging = true; main.removeCallbacks(hold); closeMenu(immediate = true)
                    }
                    if (dragging && !held) {
                        val density = resources.displayMetrics.density
                        val layout = widgetLayout()
                        val widget = widgetSettings.copy(
                            x = if (screenWidth > layout.anchorSize) layout.anchorX / (screenWidth - layout.anchorSize) else 0f,
                            y = if (screenHeight > layout.anchorSize) layout.anchorY / (screenHeight - layout.anchorSize) else 0f)
                        move(widget.drag((event.rawX - previousX) / density,
                            (event.rawY - previousY) / density, screenWidth - widget.size, screenHeight - widget.size))
                        previousX = event.rawX; previousY = event.rawY
                        render()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(hold)
                    if (gestureActive) {
                        if (dragging) savePosition()
                        else if (!held) toggleMenu()
                    }
                    cancelGesture()
                }
                MotionEvent.ACTION_CANCEL -> { if (dragging) savePosition(); cancelGesture(); menuContent.touchFinished() }
            }
            true
        }
    }

    private fun cancelGesture() { main.removeCallbacks(hold); dragging = false; held = false; gestureActive = false }

    private fun toggleMenu() { if (menuContent.expanded) closeMenu() else openMenu() }

    private fun widgetLayout(): MotionRecordingWidgetLayout {
        val titles = RecordingWidgetMode.entries.map { strings().getString(it.title) }
        return menuContent.measureGeometry(widgetSettings, titles, screenWidth, screenHeight)
    }

    private fun updateMenu() {
        val titles = RecordingWidgetMode.entries.map { strings().getString(it.title) }
        val layout = menuContent.bind(widgetSettings, mode, titles, screenWidth, screenHeight)
        menuParams.width = dp(layout.menuWidth).coerceAtLeast(1)
        menuParams.height = dp(layout.menuHeight).coerceAtLeast(1)
        menuParams.x = dp(layout.menuX); menuParams.y = dp(layout.menuY)
        menuParams.alpha = 1f - widgetSettings.transparency / 100f
        if (menuAttached) windows.updateViewLayout(menuContent, menuParams)
        else { windows.addView(menuContent, menuParams); menuAttached = true }
    }

    private fun openMenu() {
        if (!attached) return
        try {
            updateMenu()
            menuContent.expand()
        } catch (failure: RuntimeException) {
            failure("widget_menu_open_failed", failure)
            closeMenu(immediate = true)
        }
    }

    private fun closeMenu(immediate: Boolean = false) {
        menuContent.collapse(immediate)
    }

    private fun remove(view: View, operation: String) {
        try { windows.hideView(view) } catch (failure: RuntimeException) { failure(operation, failure) }
    }

}

internal class RecordingModeCircle(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var settings = MotionRecordingWidgetSettings()
    private var mode = RecordingWidgetMode.Off
    private var lockColor: Int? = null
    fun bindLock(value: MotionRecordingWidgetSettings, icon: Int, scale: Float = 1f) {
        bind(value, RecordingWidgetMode.Off, scale)
        lockColor = icon
    }
    private var borderScale = 1f
    fun bind(value: MotionRecordingWidgetSettings, selected: RecordingWidgetMode, previewScale: Float = 1f) {
        lockColor = null
        settings = value; mode = selected; borderScale = previewScale; invalidate()
    }
    override fun onDraw(canvas: Canvas) {
        val radius = minOf(width, height) / 2f
        val border = (settings.borderWidth * resources.displayMetrics.density * borderScale).coerceAtMost(radius * .75f)
        paint.style = Paint.Style.FILL
        paint.color = settings.background
        canvas.drawCircle(width / 2f, height / 2f, radius, paint)
        if (border > 0) {
            paint.style = Paint.Style.STROKE; paint.strokeWidth = border; paint.color = settings.borderColor
            canvas.drawCircle(width / 2f, height / 2f, radius - border / 2, paint)
            paint.style = Paint.Style.FILL
        }
        settings.color(mode)?.let { paint.color = it; canvas.drawCircle(width / 2f, height / 2f, (radius - border) * .62f, paint) }
        lockColor?.let { color ->
            val unit = (radius - border) / 24f
            canvas.save()
            canvas.translate(width / 2f, height / 2f)
            canvas.scale(unit, unit)
            paint.color = color
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            canvas.drawArc(-6f, -13f, 6f, -1f, 180f, 180f, false, paint)
            canvas.drawLine(-6f, -7f, -6f, -2f, paint)
            canvas.drawLine(6f, -7f, 6f, -2f, paint)
            paint.style = Paint.Style.FILL
            canvas.drawRoundRect(-10f, -4f, 10f, 13f, 3f, 3f, paint)
            paint.color = settings.background
            canvas.drawCircle(0f, 4f, 2.5f, paint)
            canvas.restore()
        }
    }
}
