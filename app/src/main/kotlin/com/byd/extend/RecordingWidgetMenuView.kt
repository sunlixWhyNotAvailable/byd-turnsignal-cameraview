package com.byd.extend

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** The expanded content is measured once and retained beneath the stationary anchor window. */
internal class RecordingWidgetMenuView(context: Context,
    private val closed: () -> Unit = {},
    private val select: (RecordingWidgetMode) -> Unit) : FrameLayout(context) {
    private data class Content(val settings: MotionRecordingWidgetSettings, val mode: RecordingWidgetMode,
        val titles: List<String>, val layout: MotionRecordingWidgetLayout, val scaledDensity: Float,
        val screenWidth: Float, val screenHeight: Float)
    private data class TextMeasurement(val titles: List<String>, val density: Float, val scaledDensity: Float,
        val width: Float, val height: Float)
    private var content: Content? = null
    private var measuredText: TextMeasurement? = null
    private val textMeasure = TextView(context).apply {
        textSize = 16f
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outline = Path()
    private val anchorHole = Path()
    private var animation: ValueAnimator? = null
    private val timer = Handler(Looper.getMainLooper())
    private val autoCollapse = Runnable { if (expanded) collapse(false) }
    var progress = 0f
        private set
    var expanded = false
        private set
    val geometry get() = content?.layout
    private val density get() = resources.displayMetrics.density
    private fun dp(value: Float) = (value * density).roundToInt()

    init { setWillNotDraw(false); isSoundEffectsEnabled = false; isHapticFeedbackEnabled = false }

    fun measureGeometry(settings: MotionRecordingWidgetSettings, titles: List<String>,
        screenWidth: Float, screenHeight: Float): MotionRecordingWidgetLayout {
        var measured = measuredText
        if (measured == null || measured.titles != titles || measured.density != density ||
            measured.scaledDensity != resources.displayMetrics.scaledDensity) {
            textMeasure.textSize = 16f
            textMeasure.setSingleLine(true)
            var measuredWidth = 0
            var measuredHeight = 0
            // Fallback fonts can make the regular label wider than its bold counterpart.
            for (style in listOf(Typeface.NORMAL, Typeface.BOLD)) for (title in titles) {
                textMeasure.setTypeface(Typeface.DEFAULT, style)
                textMeasure.text = title
                textMeasure.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
                measuredWidth = maxOf(measuredWidth, textMeasure.measuredWidth)
                measuredHeight = maxOf(measuredHeight, textMeasure.measuredHeight)
            }
            measured = TextMeasurement(titles.toList(), density, resources.displayMetrics.scaledDensity,
                ceil(measuredWidth / density), ceil(measuredHeight / density))
            measuredText = measured
        }
        return motionRecordingWidgetLayout(settings, screenWidth, screenHeight, measured.width, measured.height)
    }

    fun bind(settings: MotionRecordingWidgetSettings, mode: RecordingWidgetMode, titles: List<String>,
        screenWidth: Float, screenHeight: Float): MotionRecordingWidgetLayout {
        content?.let {
            if (it.settings == settings && it.mode == mode && it.titles == titles &&
                it.scaledDensity == resources.displayMetrics.scaledDensity &&
                it.screenWidth == screenWidth && it.screenHeight == screenHeight) return it.layout
        }
        val layout = measureGeometry(settings, titles, screenWidth, screenHeight)
        val next = Content(settings, mode, titles.toList(), layout, resources.displayMetrics.scaledDensity,
            screenWidth, screenHeight)
        if (next == content) return layout
        content = next
        removeAllViews()
        val color = if (Color.luminance(settings.background) > .5f) Color.BLACK else Color.WHITE
        fun row(value: RecordingWidgetMode, top: Float, height: Float, current: Boolean) {
            val row = FrameLayout(context).apply {
                isSoundEffectsEnabled = false; isHapticFeedbackEnabled = false
                contentDescription = titles[value.ordinal]
                isSelected = current
                setOnClickListener { select(value) }
                isEnabled = expanded
            }
            val label = TextView(context).apply {
                text = titles[value.ordinal]; textSize = 16f; setTextColor(color)
                setTypeface(Typeface.DEFAULT, if (current) Typeface.BOLD else Typeface.NORMAL)
                gravity = Gravity.CENTER_VERTICAL or if (layout.labelsFirst) Gravity.RIGHT else Gravity.LEFT
                setSingleLine(true); ellipsize = TextUtils.TruncateAt.END
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            row.addView(label, LayoutParams(dp(layout.labelWidth), dp(height)).apply {
                leftMargin = dp(layout.labelX - layout.menuX)
            })
            if (!current) {
                val iconSize = minOf(28f, layout.anchorSize)
                val icon = RecordingModeCircle(context).apply {
                    bind(settings, value); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                row.addView(icon, LayoutParams(dp(iconSize), dp(iconSize)).apply {
                    leftMargin = dp(layout.anchorX - layout.menuX + (layout.anchorSize - iconSize) / 2)
                    topMargin = dp((height - iconSize) / 2)
                })
            }
            addView(row, LayoutParams(dp(layout.menuWidth), dp(height)).apply {
                topMargin = dp(top - layout.menuY)
            })
        }
        row(mode, layout.currentY, layout.currentHeight, true)
        motionRecordingAlternatives(mode).forEachIndexed { index, alternative ->
            row(alternative, layout.alternativeY(index), layout.rowHeight, false)
        }
        updateFlow(progress)
        return layout
    }

    fun expand() {
        if (expanded) return
        expanded = true
        for (i in 0 until childCount) getChildAt(i).isEnabled = true
        animateTo(1f)
        scheduleCollapse()
    }

    fun collapse(immediate: Boolean, finished: () -> Unit = closed) {
        timer.removeCallbacks(autoCollapse)
        expanded = false
        for (i in 0 until childCount) getChildAt(i).isEnabled = false
        if (immediate) {
            animation?.cancel(); animation = null; updateFlow(0f); finished()
        } else animateTo(0f, finished)
    }

    private fun scheduleCollapse() {
        timer.removeCallbacks(autoCollapse)
        if (expanded) timer.postDelayed(autoCollapse, 5_000)
    }

    fun outsideTouch() { if (expanded) collapse(false) }
    fun touchStarted() { timer.removeCallbacks(autoCollapse) }
    fun touchFinished() { scheduleCollapse() }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            outsideTouch()
            return false
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (!containsVisiblePoint(event.x / density, event.y / density)) {
                outsideTouch()
                return false
            }
            touchStarted()
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
            scheduleCollapse()
        return handled
    }

    private fun containsVisiblePoint(x: Float, y: Float): Boolean {
        val layout = geometry ?: return false
        val shape = motionRecordingFlowBounds(layout, progress)
        val absoluteX = x + layout.menuX
        val absoluteY = y + layout.menuY
        if (absoluteX < shape.left || absoluteX > shape.right || absoluteY < shape.top || absoluteY > shape.bottom)
            return false
        val radius = minOf(shape.radius, (shape.right - shape.left) / 2, (shape.bottom - shape.top) / 2)
        val centerX = absoluteX.coerceIn(shape.left + radius, shape.right - radius)
        val centerY = absoluteY.coerceIn(shape.top + radius, shape.bottom - radius)
        val dx = absoluteX - centerX
        val dy = absoluteY - centerY
        return dx * dx + dy * dy <= radius * radius
    }

    private fun animateTo(target: Float, finished: (() -> Unit)? = null) {
        animation?.cancel()
        if (progress == target) { animation = null; finished?.invoke(); return }
        animation = ValueAnimator.ofFloat(progress, target).apply {
            duration = (180 * abs(target - progress)).toLong().coerceAtLeast(1)
            interpolator = DecelerateInterpolator()
            addUpdateListener { updateFlow(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) { if (!cancelled) finished?.invoke() }
            })
            start()
        }
    }

    private fun updateFlow(value: Float) {
        progress = value
        val layout = geometry ?: return
        val bounds = motionRecordingFlowBounds(layout, value)
        clipBounds = Rect(dp(bounds.left - layout.menuX), dp(bounds.top - layout.menuY),
            dp(bounds.right - layout.menuX), dp(bounds.bottom - layout.menuY))
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val value = content ?: return
        val layout = value.layout
        val shape = motionRecordingFlowBounds(layout, progress)
        val border = minOf(value.settings.borderWidth.toFloat(), layout.anchorSize * .375f) * density
        val rect = RectF((shape.left - layout.menuX) * density + border / 2,
            (shape.top - layout.menuY) * density + border / 2,
            (shape.right - layout.menuX) * density - border / 2,
            (shape.bottom - layout.menuY) * density - border / 2)
        val radius = (shape.radius * density - border / 2).coerceAtLeast(0f)
        outline.reset(); outline.addRoundRect(rect, radius, radius, Path.Direction.CW)
        anchorHole.reset()
        anchorHole.addCircle((layout.anchorX - layout.menuX + layout.anchorSize / 2) * density,
            (layout.anchorY - layout.menuY + layout.anchorSize / 2) * density,
            layout.anchorSize * density / 2, Path.Direction.CW)
        canvas.save()
        // The upper anchor draws its own circle: avoid applying transparency twice underneath it.
        canvas.clipOutPath(anchorHole)
        paint.style = Paint.Style.FILL; paint.color = value.settings.background
        canvas.drawPath(outline, paint)
        canvas.save(); canvas.clipPath(outline)
        paint.color = 0x332F86F6
        canvas.drawRect(0f, (layout.currentY - layout.menuY) * density, layout.menuWidth * density,
            (layout.currentY - layout.menuY + layout.currentHeight) * density, paint)
        canvas.restore()
        if (border > 0) {
            paint.style = Paint.Style.STROKE; paint.strokeWidth = border; paint.color = value.settings.borderColor
            canvas.drawPath(outline, paint)
        }
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        timer.removeCallbacks(autoCollapse)
        animation?.cancel(); animation = null; expanded = false; updateFlow(0f)
        super.onDetachedFromWindow()
    }
}
