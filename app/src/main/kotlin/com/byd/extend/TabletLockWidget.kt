package com.byd.extend

import com.byd.extend.ui.UiStrings
import com.byd.extend.ui.tablet.LockConfirmation
import com.byd.extend.ui.tablet.PinSetup
import com.byd.extend.ui.tablet.PinSetupContent
import com.byd.extend.ui.tablet.RecoveryCodePanel
import com.byd.extend.ui.tablet.recoveryChooser
import android.content.Intent
import androidx.compose.runtime.*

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
        val draft = TabletAccess.prompt
        if (draft.widget && draft.code != null && !draft.sharing && dialog == null) confirm()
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
        val draft = TabletAccess.prompt
        if (draft.sharing) return
        val palette = TabletAccess.palette()
        try {
            val prompt = ComponentDialog(context, android.R.style.Theme_Material_Dialog_NoActionBar)
            prompt.window!!.apply {
                setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
                setDimAmount(if (palette.dark) .48f else .32f)
                setLayout(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT)
            }
            prompt.setCanceledOnTouchOutside(true)
            fun close() {
                view.post { if (dialog === prompt) prompt.dismiss() }
            }
            fun lock(code: String?) {
                view.post {
                    if (dialog !== prompt || !attached || !prompt.isShowing) return@post
                    TabletAccess.start(code, fromWidget = true)
                    if (code == null) close()
                }
            }
            prompt.setContentView(ComposeView(prompt.context).apply {
                setContent {
                    var setup by remember { mutableStateOf<PinSetup?>(null) }
                    val pinSetup = setup
                    val code = draft.code
                    when {
                        pinSetup != null -> PinSetupContent(pinSetup, palette, s, ::close) {
                            if (TabletAccess.savePin(it)) {
                                draft.widget = true
                                setup = null
                            }
                        }
                        code != null -> RecoveryCodePanel(code, palette, s, ::close, { lock(code) }) {
                            draft.sharing = true
                            draft.shareFinished = {
                                if (attached && draft.code == code) {
                                    if (dialog === prompt) prompt.show() else confirm()
                                }
                            }
                            prompt.hide()
                            try {
                                context.startActivity(Intent(context, TabletShareActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            } catch (error: RuntimeException) {
                                draft.finishShare()
                                throw error
                            }
                        }
                        else -> LockConfirmation(palette, s, TabletAccess.pin.isEmpty(), ::close) {
                            if (TabletAccess.pin.isEmpty()) setup = PinSetup()
                            else {
                                TabletAccess.requested(widget = true)
                                if (TabletAccess.timed) draft.prepare(TabletAccess.pin) else lock(null)
                            }
                        }
                    }
                }
            })
            prompt.setOnDismissListener {
                if (dialog === prompt) {
                    dialog = null
                    if (draft.widget) draft.clear()
                }
            }
            draft.widget = true
            prompt.show()
            dialog = prompt
        } catch (error: RuntimeException) {
            draft.widget = false
            TabletAccess.failure("Show lock confirmation", error)
            Toast.makeText(context, s.resource(R.string.tablet_widget_error), Toast.LENGTH_LONG).show()
        }
    }

    fun hide() {
        val draft = TabletAccess.prompt
        if (draft.widget && !draft.sharing) draft.clear()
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

// Only the system chooser needs an Activity result. Never put the draft in this Activity's intent.
internal class TabletShareActivity : android.app.Activity() {
    override fun onCreate(state: android.os.Bundle?) {
        super.onCreate(state)
        val prompt = TabletAccess.prompt
        val code = prompt.code
        if (!prompt.widget || !prompt.sharing || code == null) {
            finish()
            return
        }
        if (state != null) return
        try {
            startActivityForResult(recoveryChooser(code, TabletAccess.strings().resource(R.string.share)), 1)
        } catch (error: RuntimeException) {
            TabletAccess.failure("launch recovery chooser", error)
            TabletAccess.notice(R.string.tablet_code_share_error)
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        finish()
    }

    override fun onDestroy() {
        if (isFinishing) TabletAccess.prompt.finishShare()
        super.onDestroy()
    }
}
