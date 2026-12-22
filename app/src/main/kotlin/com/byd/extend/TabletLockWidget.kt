package com.byd.extend

import com.byd.extend.ui.UiStrings
import com.byd.extend.ui.tablet.LockConfirmation

import android.annotation.SuppressLint
import android.graphics.drawable.ColorDrawable
import androidx.activity.ComponentDialog
import androidx.compose.ui.platform.ComposeView
import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Toast
import kotlin.math.hypot
import kotlin.math.roundToInt

@SuppressLint("ClickableViewAccessibility")
internal class TabletLockWidget(
    private val context: Context, private val windows: WindowManager, private val params: WindowManager.LayoutParams
) {
    private val view = RecordingModeCircle(context)
    private var dialog: ComponentDialog? = null
    private var attached = false
    private var position = TabletAccess.widget
    private var screenWidth = 0f
    private var screenHeight = 0f
    private val density get() = context.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    init {
        var startX = 0f
        var startY = 0f
        var dragging = false
        var origin = position
        view.isSoundEffectsEnabled = false
        view.setOnClickListener { confirm() }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    dragging = false
                    origin = position
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (hypot(dx, dy) > slop) dragging = true
                    if (dragging) {
                        position = origin.drag(dx / density, dy / density, screenWidth - origin.size, screenHeight - origin.size)
                        try { place() } catch (failure: RuntimeException) {
                            TabletAccess.failure("Move lock widget", failure)
                            hide()
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) TabletAccess.savePosition(position)
                    else if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                    dragging = false
                }
            }
            true
        }
    }

    fun show(width: Float, height: Float, strings: UiStrings) {
        screenWidth = width
        screenHeight = height
        position = TabletAccess.widget
        view.bindLock(position, TabletAccess.iconColor)
        view.contentDescription = strings.resource(R.string.tablet_widget)
        place()
    }

    private fun place() {
        val layout = motionRecordingWidgetLayout(position, screenWidth, screenHeight)
        params.width = (layout.anchorSize * density).roundToInt()
        params.height = params.width
        params.x = (layout.anchorX * density).roundToInt()
        params.y = (layout.anchorY * density).roundToInt()
        params.alpha = 1f - position.transparency / 100f
        if (attached) windows.updateViewLayout(view, params)
        else { windows.addView(view, params); attached = true }
    }

    private fun confirm() {
        if (dialog != null || !attached || TabletAccess.session != null) return
        val s = TabletAccess.strings()
        val action = if (TabletAccess.pin.isEmpty()) TabletAccess.Request.SetPin else TabletAccess.Request.Lock
        val palette = TabletAccess.palette()
        try {
            val prompt = ComponentDialog(context, android.R.style.Theme_Material_Dialog_NoActionBar)
            prompt.window!!.apply {
                setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
                setDimAmount(if (palette.dark) .48f else .32f)
                setLayout(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT)
            }
            prompt.setCanceledOnTouchOutside(true)
            // Finish after Compose dispatches the tap, outside the pointer callback.
            fun respond(yes: Boolean) {
                view.post {
                    if (dialog !== prompt || !prompt.isShowing) return@post
                    prompt.dismiss()
                    if (yes && attached && TabletAccess.session == null) openSettings(action, s)
                }
            }
            prompt.setContentView(ComposeView(prompt.context).apply {
                setContent {
                    LockConfirmation(palette, s, action == TabletAccess.Request.SetPin,
                        onNo = { respond(false) }, onYes = { respond(true) })
                }
            })
            prompt.setOnDismissListener { if (dialog === prompt) dialog = null }
            prompt.show()
            dialog = prompt
        } catch (error: RuntimeException) {
            TabletAccess.failure("Show lock confirmation", error)
            Toast.makeText(context, s.resource(R.string.tablet_widget_error), Toast.LENGTH_LONG).show()
        }
    }

    private fun openSettings(action: TabletAccess.Request, s: UiStrings) {
        try {
            TabletAccess.openFromWidget(context, action)
        } catch (error: RuntimeException) {
            TabletAccess.failure("Open Extend from lock widget", error)
            Toast.makeText(context, s.resource(R.string.tablet_widget_error), Toast.LENGTH_LONG).show()
        }
    }

    fun hide() {
        try { dialog?.dismiss() } catch (error: RuntimeException) {
            TabletAccess.failure("Dismiss lock confirmation", error)
        }
        dialog = null
        if (!attached) return
        try { windows.removeViewImmediate(view) } catch (error: RuntimeException) {
            TabletAccess.failure("Remove lock widget", error)
        }
        attached = false
    }
}
