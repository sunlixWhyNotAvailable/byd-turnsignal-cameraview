package com.byd.extend

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.*
import android.widget.FrameLayout
import com.byd.extend.sr.SrWire
import kotlin.math.min

/** Both preview and overlay consume the same full buffer. Crop and zoom only affect this View. */
internal class SrWidgetSurface(context: Context) : FrameLayout(context), TextureView.SurfaceTextureListener {
    private val texture = TextureView(context)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var radius = 0f
    private var scene = SrSceneSettings()
    private var output: Surface? = null
    private var stage = SrWire.HIDDEN
    private var lastStamp = 0L
    private var firstStamp = 0L
    private var lastFrame = 0L
    private var style: DistanceWidgetProfile? = null
    private var pixels = 0f
    private var waiting = false
    var ticket = 0L
        private set
    var target: (Long, Surface?, SrSceneSettings) -> Unit = { _, _, _ -> }
    var status: (Int) -> Unit = {}
    var stalled: (Long, String) -> Unit = { _, _ -> }

    init {
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, width, height, radius)
            }
        }
        setBackgroundColor(Color.BLACK)
        texture.surfaceTextureListener = this
        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun configure(settings: DistanceWidgetSettings, corner: Float, displayScale: Float) {
        val newScene = settings.sr
        val reload = scene.model != newScene.model || scene.paint != newScene.paint
        val changed = newScene != scene
        scene = newScene
        val density = resources.displayMetrics.density * displayScale
        if (!changed && style == settings.profile && density == pixels && radius == corner * density) return
        style = settings.profile
        pixels = density
        radius = corner * density
        paint.strokeWidth = settings.profile.borderDp * density
        paint.color = settings.profile.borderColor
        alpha = 1f - settings.profile.transparency / 100f
        invalidateOutline()
        transform()
        invalidate()
        if (output != null && changed) {
            if (reload) request() else target(ticket, output, scene)
        }
    }

    private fun transform() {
        if (width == 0 || height == 0) return
        val w = width * 100f / scene.width
        val h = height * 100f / scene.height
        val crop = scene.crop(w, h)
        val image = scene.scene(w, h)
        texture.setTransform(Matrix().apply {
            setScale(image.width / width, image.height / height)
            postTranslate(image.x - crop.x, image.y - crop.y)
        })
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        transform()
    }
    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (paint.strokeWidth <= 0f) return
        val half = min(paint.strokeWidth, min(width, height).toFloat()) * .5f
        val r = (radius - half).coerceAtLeast(0f)
        canvas.drawRoundRect(half, half, width - half, height - half, r, r, paint)
    }

    override fun onSurfaceTextureAvailable(buffer: SurfaceTexture, width: Int, height: Int) {
        buffer.setDefaultBufferSize(SrWire.WIDTH, SrWire.HEIGHT)
        output = Surface(buffer)
        transform()
        request()
    }
    override fun onSurfaceTextureSizeChanged(buffer: SurfaceTexture, w: Int, h: Int) {
        buffer.setDefaultBufferSize(SrWire.WIDTH, SrWire.HEIGHT)
        transform()
    }
    override fun onSurfaceTextureDestroyed(buffer: SurfaceTexture): Boolean {
        removeCallbacks(checkFrames)
        target(ticket, null, scene)
        output?.release()
        output = null
        stage = SrWire.HIDDEN
        ticket = 0
        return true
    }
    fun request() {
        if (output == null) return
        ticket = SystemClock.elapsedRealtimeNanos()
        updateStage(SrWire.LOADING)
        target(ticket, output, scene)
    }
    fun updateStage(value: Int) {
        removeCallbacks(checkFrames)
        stage = value
        waiting = value == SrWire.READY
        if (waiting) {
            firstStamp = 0
            lastStamp = 0
            lastFrame = SystemClock.elapsedRealtime()
            postDelayed(checkFrames, SrWire.STALL_MS.toLong())
        } else {
            // Keep the consumer drawing while its parent overlay is hidden or covered by the loading panel.
            texture.alpha = 1f
            status(value)
        }
    }
    override fun onSurfaceTextureUpdated(buffer: SurfaceTexture) {
        if (stage != SrWire.READY) return
        val stamp = buffer.timestamp
        if (stamp <= lastStamp) return
        lastStamp = stamp
        lastFrame = SystemClock.elapsedRealtime()
        if (firstStamp == 0L) { firstStamp = stamp; return }
        if (waiting) {
            waiting = false
            texture.alpha = 1f
            status(SrWire.READY)
        }
    }
    private val checkFrames = object : Runnable {
        override fun run() {
            if (stage != SrWire.READY) return
            val left = lastFrame + SrWire.STALL_MS - SystemClock.elapsedRealtime()
            if (left > 0) postDelayed(this, left)
            else {
                updateStage(SrWire.ERROR)
                stalled(ticket, "No advancing sr_ivi timestamp for ${SrWire.STALL_MS} ms, last=$lastStamp")
            }
        }
    }
}
