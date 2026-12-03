package com.byd.extend

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.os.*
import android.provider.Settings
import android.util.Log
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Retained by the shell runtime; no Activity, camera acquisition or wake command ownership. */
internal class RecordingWidgetController(private val context: CameraRuntimeContext,
    private val main: Handler, private val event: java.util.function.BiConsumer<String, Array<Any>>) {
    private val resources get() = context.resources
    private var widgetSettings = MotionRecordingWidgetSettings()
    private var mode = RecordingWidgetMode.Off
    private var powerOn = false
    private var editing = false
    private var stopped = false
    private val writes = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val displayManager = context.getSystemService(DisplayManager::class.java)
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
        try { hideWindows(); windows.close() }
        finally {
            try { displayManager.unregisterDisplayListener(displayListener) }
            finally { writes.shutdown() }
        }
    } }
    private lateinit var windows: RecordingWidgetWindows
    private lateinit var metrics: WindowManager
    private lateinit var windowContext: Context
    private lateinit var anchor: RecordingModeCircle
    private lateinit var menuContent: LinearLayout
    private lateinit var caption: TextView
    private var menu: LinearLayout? = null
    private var currentLabel: TextView? = null
    private var flowLayout: MotionRecordingWidgetLayout? = null
    private var flowProgress = 0f
    private var attached = false
    private var expanded = false
    private var animation: ValueAnimator? = null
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
    private val labelParams = params()
    private val hold = Runnable { if (gestureActive && !dragging) { held = true; closeMenu(immediate = true); hide() } }
    init {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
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
        menuContent = LinearLayout(windowContext).apply { orientation = LinearLayout.VERTICAL }
        caption = TextView(windowContext).apply {
            isSoundEffectsEnabled = false; isHapticFeedbackEnabled = false
            setOnClickListener { closeMenu() }
        }
        installTouch()
        displayManager.registerDisplayListener(displayListener, main)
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
        val widget = widgetSettings
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val visible = powerOn && !stopped && widget.enabled && !widget.hidden && !editing && CameraRuntimeContext.overlayAllowed(context)
            && context.getSystemService(PowerManager::class.java).isInteractive && display?.state == Display.STATE_ON
        if (!visible) {
            cancelGesture()
            closeMenu(immediate = true)
            if (attached) { remove(anchor, "hide_anchor"); attached = false }
            if (!widget.enabled || widget.hidden || !CameraRuntimeContext.overlayAllowed(context)) hideWindows()
            return
        }
        try {
            bounds()
            val layout = motionRecordingWidgetLayout(widget, screenWidth, screenHeight)
            anchor.bind(widget, mode)
            anchor.contentDescription = strings().getString(R.string.motion_record_widget) + ": " + strings().getString(mode.title)
            anchorParams.width = dp(minOf(widget.size.toFloat(), screenWidth, screenHeight))
            anchorParams.height = anchorParams.width
            anchorParams.x = dp(layout.anchorX)
            anchorParams.y = dp(layout.anchorY)
            anchorParams.alpha = 1f - widget.transparency / 100f
            if (attached) windows.updateViewLayout(anchor, anchorParams)
            else { windows.addView(anchor, anchorParams); attached = true }
            if (expanded) { closeMenu(immediate = true); openMenu() }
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
                        val widget = widgetSettings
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
                MotionEvent.ACTION_CANCEL -> { if (dragging) savePosition(); cancelGesture() }
            }
            true
        }
    }

    private fun cancelGesture() { main.removeCallbacks(hold); dragging = false; held = false; gestureActive = false }

    private fun toggleMenu() { if (expanded) closeMenu() else openMenu() }

    private fun openMenu() {
        if (!attached) return
        closeMenu(immediate = true)
        val widget = widgetSettings
        val textColor = if (Color.luminance(widget.background) > .5f) Color.BLACK else Color.WHITE
        var layout = motionRecordingWidgetLayout(widget, screenWidth, screenHeight)
        val list = menuContent.apply { removeAllViews() }
        motionRecordingAlternatives(mode).forEach { mode ->
            val row = LinearLayout(windowContext).apply {
                gravity = Gravity.CENTER_VERTICAL
                isSoundEffectsEnabled = false; isHapticFeedbackEnabled = false
                contentDescription = strings().getString(mode.title)
                setOnClickListener { closeMenu(); select(mode) }
            }
            val label = TextView(windowContext).apply { text = strings().getString(mode.title); setTextColor(textColor); textSize = 16f }
            val icon = RecordingModeCircle(windowContext).apply { bind(widget, mode); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            val iconSize = minOf(28f, layout.anchorSize)
            val iconParams = LinearLayout.LayoutParams(dp(iconSize), dp(iconSize)).apply {
                val margin = dp((layout.anchorSize - iconSize) / 2)
                marginStart = margin; marginEnd = margin
            }
            if (layout.labelsFirst) {
                label.setPadding(dp(12f), 0, dp(8f), 0)
                row.addView(label, LinearLayout.LayoutParams(0, -2, 1f)); row.addView(icon, iconParams)
            } else {
                label.setPadding(dp(8f), 0, dp(12f), 0)
                row.addView(icon, iconParams)
                row.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            }
            list.addView(row, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val label = caption.apply {
            text = strings().getString(mode.title)
            textSize = 16f; setTextColor(textColor)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            isSelected = true
            isEnabled = true
            gravity = Gravity.CENTER_VERTICAL or if (layout.labelsFirst) Gravity.RIGHT else Gravity.LEFT
            setPadding(dp(10f), 0, dp(10f), 0)
        }
        labelParams.width = dp(layout.labelWidth).coerceAtLeast(1)
        labelParams.height = anchorParams.height
        labelParams.x = if (layout.labelsFirst) anchorParams.x - labelParams.width else anchorParams.x + anchorParams.width
        labelParams.y = anchorParams.y
        menuParams.width = anchorParams.width + labelParams.width; menuParams.height = dp(layout.menuHeight)
        menuParams.x = if (layout.labelsFirst) labelParams.x else anchorParams.x
        menuParams.y = if (layout.upward) anchorParams.y - menuParams.height else anchorParams.y + anchorParams.height
        menuParams.alpha = 1f - widget.transparency / 100f
        labelParams.alpha = menuParams.alpha
        val density = resources.displayMetrics.density
        layout = layout.copy(anchorX = anchorParams.x / density, anchorY = anchorParams.y / density,
            anchorSize = anchorParams.width / density, labelX = labelParams.x / density,
            labelWidth = labelParams.width / density, menuX = menuParams.x / density, menuY = menuParams.y / density,
            menuWidth = menuParams.width / density, menuHeight = menuParams.height / density)
        flowLayout = layout
        fun backdrop(x: Int, y: Int) = RecordingFlowBackground(widget, layout, density, x, y) { flowProgress }
        anchor.background = backdrop(anchorParams.x, anchorParams.y)
        anchor.flowing = true
        list.background = backdrop(menuParams.x, menuParams.y)
        label.background = backdrop(labelParams.x, labelParams.y)
        flowProgress = 0f
        list.clipBounds = Rect(0, 0, 0, 0)
        label.clipBounds = Rect(0, 0, 0, 0)
        try {
            windows.addView(list, menuParams)
            menu = list
            windows.addView(label, labelParams)
            currentLabel = label
            expanded = true
            animateMenu(0f, 1f)
        } catch (failure: RuntimeException) {
            failure("widget_menu_open_failed", failure)
            closeMenu(immediate = true)
        }
    }

    private fun updateFlow(progress: Float) {
        flowProgress = progress
        val layout = flowLayout ?: return
        val bounds = motionRecordingFlowBounds(layout, progress)
        fun clip(view: View?, params: WindowManager.LayoutParams) {
            view ?: return
            view.clipBounds = Rect((dp(bounds.left) - params.x).coerceIn(0, params.width),
                (dp(bounds.top) - params.y).coerceIn(0, params.height),
                (dp(bounds.right) - params.x).coerceIn(0, params.width),
                (dp(bounds.bottom) - params.y).coerceIn(0, params.height))
            view.invalidate()
        }
        clip(menu, menuParams); clip(currentLabel, labelParams)
        anchor.invalidate()
    }

    private fun animateMenu(from: Float, to: Float, finished: (() -> Unit)? = null) {
        animation?.cancel()
        updateFlow(from)
        animation = ValueAnimator.ofFloat(from, to).apply {
            duration = 180; interpolator = DecelerateInterpolator()
            addUpdateListener { updateFlow(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) { if (!cancelled) finished?.invoke() }
            })
            start()
        }
    }

    private fun closeMenu(immediate: Boolean = false) {
        expanded = false
        val view = menu
        animation?.cancel()
        fun detach() {
            view?.let { remove(it, "menu_close") }; menu = null
            currentLabel?.let { remove(it, "current_label_close") }; currentLabel = null
            flowLayout = null; flowProgress = 0f
            anchor.background = null; anchor.flowing = false; anchor.invalidate()
        }
        if (immediate || view == null) detach()
        else {
            for (i in 0 until view.childCount) view.getChildAt(i).isEnabled = false
            currentLabel?.isEnabled = false
            animateMenu(flowProgress, 0f, ::detach)
        }
    }

    private fun remove(view: View, operation: String) {
        try { windows.hideView(view) } catch (failure: RuntimeException) { failure(operation, failure) }
    }

    companion object { private const val TAG = "RecordingWidget" }
}

internal class RecordingModeCircle(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var settings = MotionRecordingWidgetSettings()
    private var mode = RecordingWidgetMode.Off
    private var borderScale = 1f
    var flowing = false
    fun bind(value: MotionRecordingWidgetSettings, selected: RecordingWidgetMode, previewScale: Float = 1f) {
        settings = value; mode = selected; borderScale = previewScale; invalidate()
    }
    override fun onDraw(canvas: Canvas) {
        val radius = minOf(width, height) / 2f
        val border = (settings.borderWidth * resources.displayMetrics.density * borderScale).coerceAtMost(radius * .75f)
        paint.style = Paint.Style.FILL
        if (!flowing) {
            paint.color = settings.background
            canvas.drawCircle(width / 2f, height / 2f, radius, paint)
            if (border > 0) {
                paint.style = Paint.Style.STROKE; paint.strokeWidth = border; paint.color = settings.borderColor
                canvas.drawCircle(width / 2f, height / 2f, radius - border / 2, paint)
                paint.style = Paint.Style.FILL
            }
        }
        settings.color(mode)?.let { paint.color = it; canvas.drawCircle(width / 2f, height / 2f, (radius - border) * .62f, paint) }
    }
}

/** Each adjacent window paints its part of the same expanding outline. */
private class RecordingFlowBackground(private val settings: MotionRecordingWidgetSettings,
    private val layout: MotionRecordingWidgetLayout, private val density: Float,
    private val originX: Int, private val originY: Int, private val progress: () -> Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun draw(canvas: Canvas) {
        val shape = motionRecordingFlowBounds(layout, progress())
        val border = (settings.borderWidth * density).coerceAtMost(layout.anchorSize * density * .375f)
        val rect = RectF(shape.left * density + border / 2, shape.top * density + border / 2,
            shape.right * density - border / 2, shape.bottom * density - border / 2)
        val radius = (shape.radius * density - border / 2).coerceAtLeast(0f)
        val path = Path().apply { addRoundRect(rect, radius, radius, Path.Direction.CW) }
        canvas.save(); canvas.translate(-originX.toFloat(), -originY.toFloat())
        paint.style = Paint.Style.FILL; paint.color = settings.background
        canvas.drawPath(path, paint)
        canvas.save(); canvas.clipPath(path)
        paint.color = 0x332F86F6
        canvas.drawRect(layout.menuX * density, layout.anchorY * density,
            (layout.menuX + layout.menuWidth) * density, (layout.anchorY + layout.anchorSize) * density, paint)
        canvas.restore()
        if (border > 0) {
            paint.style = Paint.Style.STROKE; paint.strokeWidth = border; paint.color = settings.borderColor
            canvas.drawPath(path, paint)
        }
        canvas.restore()
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { paint.colorFilter = colorFilter }
    @Suppress("OVERRIDE_DEPRECATION") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
