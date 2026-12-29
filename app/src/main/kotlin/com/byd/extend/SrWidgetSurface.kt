package com.byd.extend

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.*
import android.widget.FrameLayout
import com.byd.extend.sr.SrWire
import kotlin.math.min

/** One attachment only. Require a new buffer after model validation even on a reused texture. */
internal class SrFrameProgress {
    var last = 0L
        private set
    var count = 0L
        private set
    fun reset() { last = 0L; count = 0L }
    fun advance(stamp: Long): Boolean {
        if (stamp <= last) return false
        last = stamp
        count++
        return true
    }
}

/** Only the floating window requests a native crop. Both in-app previews keep their live transforms. */
internal class SrWidgetSurface @JvmOverloads constructor(context: Context, private val editing: Boolean = false,
    private val floating: Boolean = false) :
    FrameLayout(context), TextureView.SurfaceTextureListener {
    private val texture = TextureView(context)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xba000000.toInt() }
    private val mask = Path()
    private val guide = RectF()
    private var corner = 0f
    private var radius = 0f
    private var scene = SrSceneSettings()
    private var output: Surface? = null
    private var consumer: SurfaceTexture? = null
    lateinit var textureOwner: SrTextureOwner
        private set
    private var bufferWidth = 0
    private var bufferHeight = 0
    private var nativeBuffer = false
    private var projected = false
    private val black = Paint().apply { color = Color.BLACK }
    private val outside = Path()
    val viewport: SrWire.Viewport?
        get() = if (floating && output != null) scene.viewportRequest(bufferWidth, bufferHeight) else null

    fun useProjection(enabled: Boolean) {
        if (projected == enabled || !floating) return
        projected = enabled
        transform()
        invalidate()
    }

    // Grit queries the consumer default while registering the Surface, before it can report READY.
    fun prepareBuffer(id: Long, surface: Surface, nativeCrop: Boolean): Boolean {
        val buffer = consumer ?: return false
        if (!floating || ticket != id || output !== surface) return false
        nativeBuffer = nativeCrop
        setBufferSize(buffer)
        return true
    }

    private fun setBufferSize(buffer: SurfaceTexture) {
        if (nativeBuffer) buffer.setDefaultBufferSize(bufferWidth, bufferHeight)
        else buffer.setDefaultBufferSize(SrWire.WIDTH, SrWire.HEIGHT)
    }
    private var stage = SrWire.HIDDEN
    private val frames = SrFrameProgress()
    private var attachment = 0L
    private var lastFrame = 0L
    private var style: DistanceWidgetProfile? = null
    private var pixels = 0f
    private var waiting = false
    var ticket = 0L
        private set
    var target: (Long, Surface?, SrSceneSettings) -> Unit = { _, _, _ -> }
    var status: (Int) -> Unit = {}
    var stalled: (Long, Long, String) -> Unit = { _, _, _ -> }
    var presented: (Long, Long, Long, Long) -> Unit = { _, _, _, _ -> }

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
        val reload = scene.model != newScene.model || scene.paint != newScene.paint ||
            scene.background != newScene.background ||
            (floating && scene.projectionDiffers(newScene))
        val changed = newScene != scene
        scene = newScene
        val density = resources.displayMetrics.density * displayScale
        if (!changed && style == settings.profile && density == pixels && radius == corner * density) return
        style = settings.profile
        pixels = density
        radius = corner * density
        paint.strokeWidth = if (editing) density else settings.profile.borderDp * density
        paint.color = if (editing) Color.WHITE else settings.profile.borderColor
        alpha = if (editing) 1f else 1f - settings.profile.transparency / 100f
        invalidateOutline()
        transform()
        invalidate()
        if (output != null && changed) {
            // A size change publishes the new target in onSurfaceTextureSizeChanged.
            if (floating && layoutParams != null &&
                (layoutParams.width != bufferWidth || layoutParams.height != bufferHeight)) return
            if (reload) request() else target(ticket, output, scene)
        }
    }

    private fun transform() {
        if (width == 0 || height == 0) return
        val image = scene.viewport(width.toFloat(), height.toFloat(), editing)
        outside.reset()
        if (projected) {
            // Pixel-for-pixel projection. Mask areas beyond the original image after zoom-out/pan.
            texture.setTransform(null)
            if (image.x > 0f || image.y > 0f || image.x + image.width < width || image.y + image.height < height) {
                outside.fillType = Path.FillType.EVEN_ODD
                outside.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
                outside.addRect(image.x, image.y, image.x + image.width, image.y + image.height, Path.Direction.CW)
            }
            return
        }
        if (editing) {
            val crop = scene.crop(width.toFloat(), height.toFloat())
            guide.set(crop.x, crop.y, crop.x + crop.width, crop.y + crop.height)
            corner = min(radius, min(crop.width, crop.height) / 2f)
            mask.reset()
            mask.fillType = Path.FillType.EVEN_ODD
            mask.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            mask.addRoundRect(guide, corner, corner, Path.Direction.CW)
        }
        texture.setTransform(Matrix().apply {
            setScale(image.width / width, image.height / height)
            postTranslate(image.x, image.y)
        })
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        transform()
    }
    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (editing) {
            canvas.drawPath(mask, shade)
            canvas.drawRoundRect(guide, corner, corner, paint)
            return
        }
        if (!outside.isEmpty) canvas.drawPath(outside, black)
        if (paint.strokeWidth <= 0f) return
        val half = min(paint.strokeWidth, min(width, height).toFloat()) * .5f
        val r = (radius - half).coerceAtLeast(0f)
        canvas.drawRoundRect(half, half, width - half, height - half, r, r, paint)
    }

    override fun onSurfaceTextureAvailable(buffer: SurfaceTexture, width: Int, height: Int) {
        textureOwner = SrTextureOwner()
        consumer = buffer
        nativeBuffer = floating
        bufferWidth = width
        bufferHeight = height
        setBufferSize(buffer)
        output = Surface(buffer)
        transform()
        request()
    }
    override fun onSurfaceTextureSizeChanged(buffer: SurfaceTexture, w: Int, h: Int) {
        if (buffer !== consumer) return
        val resized = bufferWidth != w || bufferHeight != h
        bufferWidth = w
        bufferHeight = h
        setBufferSize(buffer)
        transform()
        if (floating && resized) request()
    }
    override fun onSurfaceTextureDestroyed(buffer: SurfaceTexture): Boolean {
        if (buffer !== consumer) return true
        removeCallbacks(checkFrames)
        consumer = null
        val release = textureOwner.close(buffer, output)
        target(ticket, null, scene)
        output = null
        stage = SrWire.HIDDEN
        ticket = 0
        return release
    }
    fun request() {
        if (output == null) return
        ticket = SystemClock.elapsedRealtimeNanos()
        frames.reset()
        updateStage(SrWire.LOADING)
        target(ticket, output, scene)
    }
    fun updateStage(value: Int, token: Long = 0L) {
        if (stage == value && attachment == token) return
        removeCallbacks(checkFrames)
        if (attachment != token) {
            attachment = token
            frames.reset()
            if (value == SrWire.READY) status(SrWire.LOADING)
        }
        stage = value
        waiting = value == SrWire.READY
        if (!waiting) {
            frames.reset()
            // Keep the consumer drawing while its parent overlay is hidden or covered by the loading panel.
            texture.alpha = 1f
            status(value)
        }
    }
    override fun onSurfaceTextureUpdated(buffer: SurfaceTexture) {
        if (stage != SrWire.LOADING && stage != SrWire.READY) return
        if (consumer !== buffer || texture.surfaceTexture !== buffer || !frames.advance(buffer.timestamp)) return
        if (frames.count == 1L && attachment > 0) presented(ticket, attachment, frames.count, frames.last)
        if (stage != SrWire.READY) return
        lastFrame = SystemClock.elapsedRealtime()
        if (waiting && frames.count >= 2) {
            waiting = false
            texture.alpha = 1f
            status(SrWire.READY)
            presented(ticket, attachment, frames.count, frames.last)
            postDelayed(checkFrames, SrWire.STALL_MS.toLong())
        }
    }
    private val checkFrames = object : Runnable {
        override fun run() {
            if (stage != SrWire.READY) return
            val left = lastFrame + SrWire.STALL_MS - SystemClock.elapsedRealtime()
            if (left > 0) postDelayed(this, left)
            else {
                val evidence = "No advancing sr_ivi timestamp for ${SrWire.STALL_MS} ms, " +
                    "frames=${frames.count} last=${frames.last} waiting=$waiting"
                updateStage(SrWire.ERROR, attachment)
                stalled(ticket, attachment, evidence)
            }
        }
    }
}
