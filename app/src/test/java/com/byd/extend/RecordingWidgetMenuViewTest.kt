package com.byd.extend

import android.app.Activity
import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import java.io.File
import java.time.Duration
import java.util.Locale
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer

/** Real text measurement, Canvas, taps and animation. No shell hosts, Binder or OEM replies. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w960dp-h600dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecordingWidgetMenuViewTest {
    @Test fun localizedTextFitsAndTappingCurrentOrAlternativeReturnsItsActualMode() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            for (locale in listOf("uk", "en", "ru", "zh-CN")) for (size in listOf(24, 48, 160))
            for (right in listOf(false, true)) {
                val configuration = Configuration(activity.resources.configuration).apply {
                    setLocale(Locale.forLanguageTag(locale)); fontScale = 1.3f
                }
                val context = activity.createConfigurationContext(configuration)
                var selected: RecordingWidgetMode? = null
                val menu = RecordingWidgetMenuView(context) { selected = it }
                val settings = MotionRecordingWidgetSettings(size = size, borderWidth = 4,
                    x = if (right) .85f else .15f, y = .4f)
                val titles = RecordingWidgetMode.entries.map { context.getString(it.title) }
                val layout = menu.bind(settings, RecordingWidgetMode.Once, titles, 960f, 480f)
                val stage = FrameLayout(activity)
                activity.setContentView(stage)
                stage.addView(menu, FrameLayout.LayoutParams(layout.menuWidth.roundToInt(), layout.menuHeight.roundToInt()))
                menu.expand(); idle(250)
                measure(menu, layout.menuWidth.roundToInt(), layout.menuHeight.roundToInt())
                for (i in 0 until menu.childCount) {
                    val row = menu.getChildAt(i) as FrameLayout
                    val text = row.getChildAt(0) as TextView
                    assertEquals("$locale/$size row=$i right=$right label=${text.text} measured=${text.paint.measureText(text.text.toString())} width=${text.width} layout=$layout density=${context.resources.displayMetrics}", 0, text.layout.getEllipsisCount(0))
                    assertTrue(text.height >= text.paint.fontMetricsInt.bottom - text.paint.fontMetricsInt.top)
                    assertTrue(text.left >= layout.contentInset - 1)
                    assertTrue(text.right <= menu.width - layout.contentInset + 1)
                }
                tap(menu, layout.labelX - layout.menuX + layout.labelWidth / 2,
                    layout.currentY - layout.menuY + layout.currentHeight / 2)
                assertEquals(RecordingWidgetMode.Once, selected)
                tap(menu, layout.labelX - layout.menuX + layout.labelWidth / 2,
                    layout.alternativeY(0) - layout.menuY + layout.rowHeight / 2)
                assertEquals(RecordingWidgetMode.Off, selected)
                menu.collapse(true) {}
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun repeatedBindAndExpandDoNotRestartTransitionAndReversalStartsAtCurrentPosition() {
        // Advance input time explicitly; Robolectric otherwise auto-advances each requested vsync.
        ShadowChoreographer.setPaused(true)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val menu = RecordingWidgetMenuView(activity) {}
        val settings = MotionRecordingWidgetSettings(size = 24, x = .8f)
        val titles = RecordingWidgetMode.entries.map { activity.getString(it.title) }
        try {
            activity.setContentView(menu)
            val layout = menu.bind(settings, RecordingWidgetMode.Once, titles, 960f, 480f)
            measure(menu, layout.menuWidth.roundToInt(), layout.menuHeight.roundToInt())
            menu.expand(); idle(80)
            val before = menu.progress
            assertTrue("progress=$before enabled=${android.animation.ValueAnimator.areAnimatorsEnabled()}", before > 0f && before < 1f)
            repeat(5) { menu.bind(settings, RecordingWidgetMode.Once, titles, 960f, 480f); menu.expand() }
            assertEquals(before, menu.progress, .0001f)
            idle(130)
            assertEquals(1f, menu.progress, .0001f)
            var closed = false
            menu.collapse(false) { closed = true }; idle(50)
            val closing = menu.progress
            assertTrue(closing > 0f && closing < 1f)
            menu.bind(settings.copy(borderWidth = 5), RecordingWidgetMode.Always, titles, 960f, 480f)
            assertEquals(closing, menu.progress, .0001f)
            menu.expand()
            assertEquals(closing, menu.progress, .0001f)
            idle(200)
            assertFalse(closed)
            assertEquals(1f, menu.progress, .0001f)
            menu.collapse(true) { closed = true }
            idle(300)
            assertTrue(closed)
            assertEquals(0f, menu.progress, .0001f)
            assertFalse(menu.expanded)
        } finally { controller.pause().stop().destroy(); ShadowChoreographer.setPaused(false) }
    }

    @Test fun expandedCurrentCircleKeepsItsBorderAndDotAndProducesInspectableNativeRenders() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        try {
            for (mode in RecordingWidgetMode.entries) for (right in listOf(false, true)) {
                val context = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                    setLocale(Locale.forLanguageTag("uk"))
                })
                val settings = MotionRecordingWidgetSettings(size = 24, borderWidth = 2,
                    borderColor = Color.WHITE, x = if (right) .85f else .15f, y = .25f)
                val menu = RecordingWidgetMenuView(context) {}
                val layout = menu.bind(settings, mode, RecordingWidgetMode.entries.map { context.getString(it.title) }, 960f, 480f)
                val stage = FrameLayout(activity)
                activity.setContentView(stage)
                stage.addView(menu, FrameLayout.LayoutParams(layout.menuWidth.roundToInt(), layout.menuHeight.roundToInt()))
                val anchor = RecordingModeCircle(context).apply { bind(settings, mode) }
                val x = (layout.anchorX - layout.menuX).roundToInt()
                val y = (layout.anchorY - layout.menuY).roundToInt()
                stage.addView(anchor, FrameLayout.LayoutParams(24, 24).apply { leftMargin = x; topMargin = y })
                menu.expand(); idle(240)
                measure(stage, layout.menuWidth.roundToInt(), layout.menuHeight.roundToInt())
                val bitmap = Bitmap.createBitmap(stage.width, stage.height, Bitmap.Config.ARGB_8888)
                stage.draw(Canvas(bitmap))
                assertEquals(Color.WHITE, bitmap.getPixel(x + 12, y + 1))
                assertEquals(settings.color(mode) ?: settings.background, bitmap.getPixel(x + 12, y + 12))
                val output = File("build/reports/recording-widget/${mode.name}-${if (right) "right" else "left"}.png")
                output.parentFile!!.mkdirs()
                output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle(); menu.collapse(true) {}
            }
        } finally { controller.pause().stop().destroy() }
    }

    private fun idle(ms: Long) {
        var remaining = ms
        while (remaining > 0) {
            val step = minOf(16L, remaining)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(step))
            remaining -= step
        }
    }
    private fun measure(view: View, width: Int, height: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }
    private fun tap(view: View, x: Float, y: Float) {
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, time, action, x, y, 0)
            try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        idle(20)
    }
}
