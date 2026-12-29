package com.byd.extend

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.widget.FrameLayout
import android.view.Surface
import android.view.View
import com.byd.extend.DistanceAdasSource.Demand
import com.byd.extend.sr.SrWire
import org.json.JSONArray
import org.json.JSONObject
import java.util.function.BiConsumer
import java.util.function.Consumer
import kotlin.math.roundToInt

/** Screen coordinates belong to the window for SR, to the child for the full-screen diagram. */
internal data class DistanceLayer(val x: Int, val y: Int, val width: Int, val height: Int)

internal fun DistanceWidgetFrame.layer(displayWidth: Int, displayHeight: Int, compact: Boolean) =
    if (compact) DistanceLayer(x.roundToInt(), y.roundToInt(), width.roundToInt(), height.roundToInt())
    else DistanceLayer(0, 0, displayWidth, displayHeight)

// "Obstacles" still needs live measurements to discover the next obstacle.
internal fun DistanceWidgetSettings.distanceDemand(powerOn: Boolean, appVisible: Boolean, preview: Boolean) = when {
    !powerOn -> Demand.OFF
    appVisible && preview -> Demand.LIVE
    !enabled -> Demand.OFF
    hiddenByButton || appVisible -> Demand.PAUSED
    else -> Demand.LIVE
}

/** The deadline belongs to the visible window, never to a measurement or a renderer. */
internal class DistanceVisibility {
    var deadline = 0L
        private set

    fun cancel() { deadline = 0L }

    fun hiddenReason(now: Long, settings: DistanceWidgetSettings, frame: DistanceFrame,
                     requestedPowerOn: Boolean, powerOn: Boolean, appVisible: Boolean,
                     overlayFailure: Boolean, visible: Boolean): String? {
        val reason = when {
            !requestedPowerOn -> "power_requested_off"
            appVisible -> "app_visible"
            overlayFailure -> "overlay_error"
            !settings.enabled -> "disabled"
            settings.hiddenByButton -> "hidden_by_button"
            !powerOn -> "power_off"
            !frame.fresh(now) -> "source_unavailable_or_stale"
            settings.format == DistanceDisplayFormat.Always || settings.visible(powerOn, true, frame.distances().asList()) -> null
            else -> "outside_zones"
        }
        if (reason == "outside_zones" && visible && settings.holdMs > 0) {
            if (deadline == 0L) deadline = now + settings.holdMs
            if (now < deadline) return null
        }
        cancel()
        return reason
    }
}

internal fun SrSession?.hideForOverlay(release: Boolean, reason: String = "overlay_hidden") {
    // During a package change only the acknowledged RELEASE can consume the result.
    if (this == null || AdasHost.replacing) return
    if (!release && reason == "source_unavailable_or_stale" && holdLoadingOverlay()) return
    hide(release, reason = reason)
}

/** Owned by the existing shell helper; Activity death only ends the live preview. */
class DistanceWidgetController internal constructor(
    private val context: CameraRuntimeContext,
    private val identity: Context,
    private val handler: Handler,
    private val event: BiConsumer<String, Array<Any>>,
    private val previewSink: Consumer<Bundle>,
    private val radarDemand: Consumer<Boolean>,
) {
    private var settings = DistanceWidgetSettings()
    private var frame = DistanceFrame.unavailable(0, 0, "inactive")
    private var powerOn = false
    @Volatile private var requestedPowerOn = false
    private var appVisible = false
    private var tabletHidden = false
    fun tabletHidden(value: Boolean) = dispatch {
        tabletHidden = value
        reconcile()
    }
    private var preview = false
    private var overlayFailure = false
    private var stopped = false
    private var demand = Demand.OFF
    private val visibility = DistanceVisibility()
    private val expireHold = Runnable { if (!stopped) render() }
    private val sources = DistanceSources()
    private val radarPackets = LatestValueDispatcher<ParkingRadarState.Snapshot>(handler::post) { snapshot, _ ->
        if (!stopped && demand != Demand.OFF) {
            // Radar reports changes only. Keep the last state, including invalidations, during a pause.
            sources.radar(snapshot)
            if (demand == Demand.LIVE) publishFrame()
        }
    }
    private val diagnosticSampler = DistanceDiagnosticSampler()
    private val publishTiming = DiagnosticTimingWindow("work_us", "cpu_us", "view_us", "preview_us", "diagnostic_submit_us")
    private val pendingDiagnostic = Runnable { if (!stopped) publishDiagnostic() }
    private val prepareWindow = Runnable { prepareHost() }
    private var prepareQueued = false
    private var displayManager: android.hardware.display.DisplayManager? = null
    private var displayCached = false
    private var cachedTarget: DistanceTarget? = null
    private var cachedDisplay: android.view.Display? = null
    private val cachedMetrics = android.util.DisplayMetrics()
    private val displayListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = displayChanged()
        override fun onDisplayRemoved(id: Int) {
            if (cachedDisplay?.displayId == id && editor == null) session.hideForOverlay(false, "display_removed")
            displayChanged()
        }
        override fun onDisplayChanged(id: Int) = displayChanged()
    }
    private data class Host(val displayId: Int, val overlay: CameraOverlayHost,
        val view: DistanceWidgetView, val width: Int, val height: Int,
        val timing: DiagnosticTimingWindow, val animationTiming: DiagnosticTimingWindow,
        var layer: DistanceLayer,
        var generation: Long = -1, var visible: Boolean = false,
        var clusterActive: Boolean = false, var pendingHide: Any? = null,
        var preparedSettings: DistanceWidgetSettings? = null,
        var scene: SrWidgetSurface? = null,
        var output: SrSession.Target? = null, var ready: Boolean = false)
    private val hosts = mutableMapOf<Triple<Int, Int, Int>, Host>()
    private var session: SrSession? = null
    private var editor: SrSession.Target? = null
    private var editorState = SrWire.HIDDEN
    private var editorEpoch = 0L
    private var editorCause = ""
    private var reportedFailure = false
    private var waitingForConditions = false
    private fun renderer() = session ?: SrSession(identity, handler, ::sceneState, ::failure,
        reconcile = { if (!stopped) render() }, event = event).also { session = it }

    fun refreshSrPackage() = dispatch {
        if (!AdasHost.replacing) {
            if (source.refreshPackage()) {
                sources.pauseAdas()
                reconcile()
            }
            session?.refreshPackage()
        }
    }

    // Called by the ADAS worker, never from the distance or renderer thread.
    fun packageChanging(paused: Boolean) {
        val done = java.util.concurrent.CompletableFuture<Unit>()
        check(handler.post {
            try {
                if (stopped) done.complete(Unit)
                else if (paused) {
                    source.releasePackage()
                    sources.pauseAdas()
                    publishFrame()
                    val active = session
                    if (active == null) done.complete(Unit)
                    else active.hide(true, reason = "adas_install", onRelease = { failure ->
                        if (failure == null) done.complete(Unit) else done.completeExceptionally(failure)
                    })
                } else {
                    reconcile()
                    done.complete(Unit)
                }
            } catch (error: Throwable) { done.completeExceptionally(error) }
        }) { "Distance handler stopped during ADAS change" }
        done.get(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    fun scenePreview(bundle: Bundle, surface: Surface?) {
        val id = bundle.getLong("target")
        val old = editor
        if (bundle.containsKey("stall")) {
            surface?.release()
            session?.stalled(id, bundle.getLong("epoch"), bundle.getString("stall").orEmpty())
            return
        }
        if (bundle.containsKey("presented")) {
            surface?.release()
            if (old?.id == id) presented(id, bundle.getLong("epoch"), bundle.getLong("presented"), bundle.getLong("stamp"))
            return
        }
        if (surface == null && old?.id != id) return
        if (surface != null && (!preview || !appVisible || stopped)) { surface.release(); return }
        try {
            editor = if (surface != null) {
                val scene = SrSceneSettings.decode(JSONObject(bundle.getString("settings")!!))
                if (old?.id == id) {
                    // A slider update can arrive while the renderer is still acquiring the original Surface.
                    surface.release()
                    old.copy(settings = scene)
                } else SrSession.Target(id, surface, scene, textureOwner = bundle.getBinder(SrWire.DETACH_ACK))
            } else null
        } catch (e: Exception) {
            surface?.release()
            failure("sr_preview", e)
            return
        }
        if (old?.id != id || surface == null) {
            editorState = SrWire.HIDDEN
            editorCause = ""
        }
        if (old?.id != id || surface == null) old?.surface?.release()
        render()
        publishPreview()
    }

    private fun closeEditor() {
        editor?.surface?.release()
        editor = null
        editorState = SrWire.HIDDEN
    }

    private fun sceneOutput(id: Long): Array<Any> {
        val host = hosts.values.firstOrNull { it.output?.id == id }
        val viewport = host?.output?.viewport
        return arrayOf("target", id, "epoch", session?.attachment ?: 0L,
            "display_id", host?.displayId ?: "editor",
            "surface_width", viewport?.width ?: SrWire.WIDTH, "surface_height", viewport?.height ?: SrWire.HEIGHT)
    }

    private fun presented(id: Long, token: Long, count: Long, stamp: Long) {
        if (session?.presented(id, token, count, stamp) != true) return
        hosts.values.firstOrNull { it.output?.id == id }?.ready = true
        reportedFailure = false
        event.accept("distance_sr_ready", arrayOf(*sceneOutput(id), "frames", count, "timestamp", stamp,
            "native_crop", session?.projected == true))
    }

    private fun sceneState(id: Long, stage: Int, info: String) {
        if (stopped) return
        if (stage == SrWire.LOADING || stage == SrWire.READY) {
            val name = if (stage == SrWire.LOADING) "distance_sr_start" else "distance_sr_model_ready"
            event.accept(name, arrayOf(*sceneOutput(id), "evidence", info))
        }
        if (editor?.id == id) {
            editorState = stage
            editorEpoch = session?.attachment ?: 0L
            editorCause = if (stage == SrWire.ERROR) info else ""
            publishPreview()
        } else {
            if (stage == SrWire.ERROR && !reportedFailure) {
                reportedFailure = true
                event.accept("distance_sr_hidden", arrayOf(*sceneOutput(id), "reason", info))
            }
            hosts.values.firstOrNull { it.output?.id == id }?.scene?.let { view ->
                if (stage == SrWire.READY) view.useProjection(session?.projected == true)
                view.updateStage(stage, session?.attachment ?: 0L)
            }
        }
    }

    private fun prepareScene(host: Host, bounds: FrameLayout.LayoutParams) {
        val root = host.view.parent as FrameLayout
        host.view.visibility = if (settings.usesSr) View.GONE else View.VISIBLE
        if (!settings.usesSr) {
            host.scene?.let(root::removeView)
            host.scene = null
            host.output = null
            host.ready = false
            return
        }
        val widget = host.scene ?: SrWidgetSurface(context, floating = true).also { widget ->
            host.scene = widget
            widget.target = target@{ id, surface, scene ->
                if (host.scene !== widget || (surface == null && host.output?.id != id)) return@target
                if (host.output?.id != id || surface == null) host.ready = false
                host.output = surface?.let { SrSession.Target(id, it, scene, widget, host.displayId) }
                handler.post { if (!stopped) render() }
            }
            widget.status = status@{ stage ->
                if (host.scene !== widget) return@status
                // Only presented() can confirm a frame for the active session and attachment.
                if (stage != SrWire.READY) host.ready = false
                handler.post { if (!stopped) render() }
            }
            widget.stalled = { id, token, message -> session?.stalled(id, token, message) }
            widget.presented = ::presented
            root.addView(widget, FrameLayout.LayoutParams(bounds))
        }
        widget.layoutParams = FrameLayout.LayoutParams(bounds)
        widget.configure(settings, BlindSpotOverlayController.readCornerRadius(context.settings).toFloat(), 1f)
    }

    private val source = DistanceAdasSource(identity, handler, { next ->
        if (demand == Demand.LIVE && !stopped) { sources.adas(next); publishFrame() }
    }, event)

    private fun dispatch(action: () -> Unit) {
        if (android.os.Looper.myLooper() == handler.looper) { if (!stopped) action() }
        else handler.post { if (!stopped) action() }
    }
    private fun displayChanged() {
        displayCached = false; overlayFailure = false
        if (!stopped) { schedulePreparation(); render() }
    }

    fun settingsChanged() = dispatch {
        val previous = settings
        try { settings = DistanceWidgetStore.forDisplay(context.settings); overlayFailure = false }
        catch (error: Exception) {
            failure("settings", error)
            // Reject invalid configuration without replacing the last accepted settings.
            return@dispatch
        }
        source.setCalibration(settings.adasFrontOffsetCm, settings.adasRearOffsetCm,
            settings.adasLeftOffsetCm, settings.adasRightOffsetCm)
        event.accept("distance_settings", arrayOf("enabled", settings.enabled, "target", settings.target.name,
            "format", settings.format.name, "zones", settings.zones.size))
        if (settings != previous) settingsDiagnostic()
        reconcile()
    }
    fun power(on: Boolean) {
        requestedPowerOn = on
        if (on) dispatch {
            if (!powerOn) displayCached = false
            powerOn = requestedPowerOn; reportedFailure = false; reconcile()
        }
        else source.control { if (!stopped) { powerOn = requestedPowerOn; reconcile() } }
    }
    fun visibility(visible: Boolean) = dispatch {
        appVisible = visible
        if (!visible) { preview = false; closeEditor() }
        reconcile()
    }
    fun preview(value: Boolean) = dispatch {
        preview = value && appVisible
        if (!preview) closeEditor()
        reconcile(); publishPreview()
    }
    fun loggingChanged() = dispatch {
        source.loggingChanged()
        session?.loggingChanged()
        settingsDiagnostic()
        if (demand == Demand.LIVE) publishFrame()
    }
    @JvmName("radarSnapshot")
    internal fun radarSnapshot(snapshot: ParkingRadarState.Snapshot) { radarPackets.offer(snapshot) }
    fun toggle() = dispatch {
        if (!settings.enabled) return@dispatch
        val cluster = context.cluster
        // HUD's mode may cover the widget: the first press brings it up instead of hiding it.
        if (!settings.hiddenByButton && cluster?.claim(ClusterFullscreenController.DISTANCE) == true) {
            event.accept("distance_button", arrayOf("hidden", false, "waiting", waitingForConditions, "display", "claimed"))
            return@dispatch
        }
        context.settings.edit().putBoolean(DistanceWidgetStore.HIDDEN, !settings.hiddenByButton).apply()
        settings = DistanceWidgetStore.forDisplay(context.settings)
        settingsDiagnostic()
        if (settings.hiddenByButton) cluster?.revoke(ClusterFullscreenController.DISTANCE)
        else cluster?.button(ClusterFullscreenController.DISTANCE)
        reconcile()
        event.accept("distance_button", arrayOf("hidden", settings.hiddenByButton,
            "waiting", waitingForConditions))
    }
    private fun reconcile() {
        if (!settings.enabled && editor == null && !preview && displayManager != null) {
            displayManager?.unregisterDisplayListener(displayListener)
            displayManager = null
            displayCached = false
            cachedDisplay = null
        }
        schedulePreparation()
        val next = settings.distanceDemand(powerOn, appVisible || tabletHidden, preview && !tabletHidden)
        if (demand != next) {
            val previous = demand
            demand = next
            if (next == Demand.OFF || previous == Demand.OFF) {
                radarPackets.clear()
                if (next == Demand.OFF) sources.clear()
                radarDemand.accept(next != Demand.OFF)
            }
            if (next == Demand.PAUSED) sources.pauseAdas()
        }
        source.setDemand(if (AdasHost.replacing) Demand.OFF else next)
        publishFrame()
    }
    private fun publishFrame() {
        val measure = publishTiming.enabled()
        val start = if (measure) SystemClock.elapsedRealtimeNanos() else 0L
        val cpu = if (measure) android.os.Debug.threadCpuTimeNanos() else 0L
        val now = SystemClock.elapsedRealtime()
        frame = if (demand == Demand.LIVE) sources.frame(now) else DistanceFrame.unavailable(frame.generation, now, "inactive")
        render()
        val rendered = if (measure) SystemClock.elapsedRealtimeNanos() else 0L
        if (appVisible && preview) publishPreview()
        val published = if (measure) SystemClock.elapsedRealtimeNanos() else 0L
        publishDiagnostic()
        if (measure) publishTiming.record(SystemClock.elapsedRealtime(),
            (SystemClock.elapsedRealtimeNanos() - start) / 1000,
            (android.os.Debug.threadCpuTimeNanos() - cpu) / 1000,
            (rendered - start) / 1000, (published - rendered) / 1000,
            (SystemClock.elapsedRealtimeNanos() - published) / 1000)?.let {
                event.accept("distance_publish_metrics", it)
            }
    }
    private fun publishDiagnostic() {
        handler.removeCallbacks(pendingDiagnostic)
        when (val delay = diagnosticSampler.delay(SystemClock.elapsedRealtime(), frame, sources.adas(), sources.radar())) {
            -1L -> Unit
            0L -> event.accept("distance_sources_detail", sources.diagnostic(frame))
            else -> if (demand == Demand.LIVE) handler.postDelayed(pendingDiagnostic, delay)
        }
    }
    private fun publishPreview() {
        previewSink.accept(DistanceFrameCodec.encode(frame).apply {
            putBoolean("vehicleOn", powerOn && requestedPowerOn)
            putLong("srTarget", editor?.id ?: 0)
            putInt("srState", editorState)
            putLong("srEpoch", editorEpoch)
            putString("srCause", editorCause)
        })
    }
    private fun schedulePreparation() {
        if (!stopped && requestedPowerOn && powerOn && settings.enabled && !overlayFailure && !prepareQueued) {
            prepareQueued = handler.post(prepareWindow)
        }
    }
    private fun prepareHost() {
        prepareQueued = false
        if (stopped || !requestedPowerOn || !powerOn || !settings.enabled || overlayFailure) return
        try {
            if (!displayCached || cachedTarget != settings.target) {
                if (displayManager == null) {
                    displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
                    displayManager!!.registerDisplayListener(displayListener, handler)
                }
                cachedDisplay = CameraDisplayTarget.resolve(context, settings.target.ordinal)?.takeIf {
                    it.getRealMetrics(cachedMetrics)
                    cachedMetrics.widthPixels > 0 && cachedMetrics.heightPixels > 0
                }
                cachedTarget = settings.target; displayCached = true
            }
            val display = cachedDisplay ?: run {
                // Keep the selected display. The display listener will retry when it returns.
                if (editor == null) session.hideForOverlay(!settings.usesSr, "display_unavailable")
                return
            }
            val key = Triple(display.displayId, cachedMetrics.widthPixels, cachedMetrics.heightPixels)
            val bounds = settings.placement(settings.profile, key.second.toFloat(), key.third.toFloat())
            val layer = bounds.layer(key.second, key.third, settings.usesSr)
            val host = hosts.getOrPut(key) {
                val root = FrameLayout(context)
                val view = DistanceWidgetView(context); root.addView(view)
                val timing = DiagnosticTimingWindow("draw_us", "draw_cpu_us", "frame_age_ms")
                val animationTiming = DiagnosticTimingWindow("work_us", "cpu_us", "retarget")
                view.animationTiming = { micros, cpu, retarget ->
                    animationTiming.record(SystemClock.elapsedRealtime(), micros, cpu, retarget)?.let { report ->
                        event.accept("distance_animation_metrics", arrayOf<Any>(*report, "display", display.displayId))
                    }
                }
                view.drawTiming = { micros, cpu, age ->
                    timing.record(SystemClock.elapsedRealtime(), micros, cpu, age)?.let { report ->
                        event.accept("distance_render_metrics", arrayOf<Any>(*report,
                            "display", display.displayId, "width", view.width, "height", view.height))
                    }
                }
                // Android 10 has no SurfaceControlViewHost; create() falls back to a legacy shell window.
                val overlay = CameraOverlayHost.create(context, display, CameraOverlayHost.mirrorLayer()-1,
                    "distance", -1, event)
                if (!requestedPowerOn || stopped) return
                val initial = if (overlay is WindowlessOverlayHost) layer else DistanceLayer(0, 0, key.second, key.third)
                overlay.attach(root, initial.width, initial.height, initial.x, initial.y, "BYD Extend distance", false, true)
                Host(display.displayId, overlay, view, key.second, key.third, timing, animationTiming, initial)
            }
            val child = bounds.layer(key.second, key.third, true)
            val overlay = host.overlay
            if (overlay is WindowlessOverlayHost && layer != host.layer) {
                if (layer.width != host.layer.width || layer.height != host.layer.height)
                    overlay.relayout(layer.width, layer.height)
                if (layer.x != host.layer.x || layer.y != host.layer.y)
                    overlay.setPosition(layer.x, layer.y)
                host.layer = layer
            } else if (overlay is LegacyCameraOverlayHost) {
                // Android 10: a WMS window obscures system dialogs over its whole frame.
                overlay.setBounds(child.x, child.y, child.width, child.height)
                host.layer = child
            }
            host.view.layoutParams = FrameLayout.LayoutParams(child.width, child.height).apply {
                leftMargin = child.x - host.layer.x
                topMargin = child.y - host.layer.y
            }
            prepareScene(host, host.view.layoutParams as FrameLayout.LayoutParams)
            // Load fonts/art on the owner thread before a telemetry callback needs to show this host.
            if (host.preparedSettings != settings || host.generation != frame.generation)
                flushHostTiming(host, "prepare_update")
            host.generation = frame.generation
            if (!settings.usesSr) host.view.update(settings, BlindSpotOverlayController.readCornerRadius(context.settings).toFloat(),
                if (host.visible) frame.at(SystemClock.elapsedRealtime()) else DistanceFrame.unavailable(frame.generation, 0, "preparing"))
            host.preparedSettings = settings
            render()
        } catch (error: Exception) { overlayError("prepare", error) }
    }
    private fun forgetCluster(host: Host) {
        if (host.clusterActive || host.pendingHide != null) context.cluster?.remove(host.view, null)
        host.pendingHide = null
        host.view.firstVisibleDraw = null
        host.clusterActive = false
    }

    private fun hideHost(host: Host, reason: String) {
        host.view.stopAnimation()
        val cluster = context.cluster
        fun hide() {
            val started = ClusterFullscreenController.hideStart()
            host.overlay.setStrictVisible(false, 0f)
            if (host.preparedSettings?.target == DistanceTarget.Cluster) cluster?.hidden("distance", started, true)
            host.visible = false
            flushHostTiming(host, "hidden")
            visibilityDiagnostic(host, reason)
        }
        if (cluster != null && (host.clusterActive || host.pendingHide != null) &&
            (reason == "outside_zones" || reason == "hidden_by_button" || reason == "app_visible" || reason == "disabled")) {
            if (host.pendingHide != null) return
            val token = Any()
            host.pendingHide = token
            host.clusterActive = false
            host.view.firstVisibleDraw = null
            cluster.remove(host.view) {
                handler.post {
                    if (host.pendingHide === token && !stopped) {
                        host.pendingHide = null
                        try {
                            hide()
                            if (host.output != null) render()
                        } catch (error: Exception) { overlayError("hide", error) }
                    }
                }
            }
        } else {
            forgetCluster(host)
            hide()
        }
    }

    private fun render() {
        val now = SystemClock.elapsedRealtime()
        frame = frame.at(now)
        val previousDeadline = visibility.deadline
        val changing = settings.usesSr && AdasHost.replacing
        val hideReason = if (changing) "adas_install" else visibility.hiddenReason(now, settings, frame, requestedPowerOn, powerOn,
            appVisible || tabletHidden, overlayFailure, settings.holdMs > 0 && displayCached && hosts.values.any {
                it.visible && it.preparedSettings == settings && (!settings.usesSr || it.ready && it.output != null)
            })
        if (visibility.deadline != previousDeadline) {
            handler.removeCallbacks(expireHold)
            if (visibility.deadline > now) handler.postDelayed(expireHold, visibility.deadline - now)
        }
        val show = hideReason == null
        waitingForConditions = !show && !changing && hideReason != "overlay_error"
        try {
            val display = if (show && displayCached && cachedTarget == settings.target) cachedDisplay else null
            val metrics = cachedMetrics
            val hostKey = display?.let { Triple(it.displayId, metrics.widthPixels, metrics.heightPixels) }
            hosts.forEach { (key, host) -> if (host.visible && (!show || key != hostKey)) {
                hideHost(host, hideReason ?: "display_changed")
            } }
            if (hideReason != null) {
                // Keep SR active until the cluster layer is actually hidden.
                if (hosts.values.any { it.pendingHide != null && it.output != null }) return
                val currentEditor = editor
                if (!changing && !tabletHidden && appVisible && preview && currentEditor != null && requestedPowerOn && powerOn && settings.usesSr) {
                    renderer().show(currentEditor, frame, settings)
                } else session.hideForOverlay(!requestedPowerOn || !powerOn || !settings.usesSr ||
                    (!preview && (!settings.enabled || settings.hiddenByButton)) || overlayFailure, hideReason)
                return
            }
            val host = hosts[hostKey]
            if (host == null || host.preparedSettings != settings) {
                if (!displayCached || display != null) schedulePreparation()
                return
            }
            if (host.generation != frame.generation) {
                flushHostTiming(host, "generation_changed"); host.generation = frame.generation
            }
            if (settings.usesSr) {
                // prepareScene changes layout before TextureView delivers the new buffer size.
                // Do not reattach the previous crop when returning from the editor in that gap.
                val bounds = host.view.layoutParams
                val target = host.output?.takeIf {
                    it.viewport?.width == bounds.width && it.viewport.height == bounds.height &&
                        it.settings == settings.sr
                }
                if (target != null) renderer().show(target, frame, settings)
                else session.hideForOverlay(false, if (host.output == null) "surface_unavailable" else "viewport_changed")
                if (!host.ready || target == null) {
                    if (host.visible) hideHost(host, "scene_not_ready")
                    return
                }
            } else {
                session.hideForOverlay(true, "diagram_selected")
                host.view.update(settings, BlindSpotOverlayController.readCornerRadius(context.settings).toFloat(), frame)
            }
            if (!requestedPowerOn || !frame.at(SystemClock.elapsedRealtime()).fresh(SystemClock.elapsedRealtime())) {
                cancelHold()
                host.view.stopAnimation()
                flushHostTiming(host, "late_visibility_check")
                if (host.visible) {
                    forgetCluster(host)
                    host.overlay.setStrictVisible(false, 0f); host.visible = false
                    visibilityDiagnostic(host, if (!requestedPowerOn) "power_requested_off" else "source_expired_during_update")
                }
                return
            }
            host.pendingHide = null
            val cluster = context.cluster
            if (!host.clusterActive && settings.target == DistanceTarget.Cluster && cluster != null) {
                host.clusterActive = true
                cluster.prepare(host.view, false,
                    if (settings.format == DistanceDisplayFormat.Always) ClusterFullscreenController.DISTANCE else null)
                if (!settings.usesSr) {
                    host.view.firstVisibleDraw = { cluster.shown(host.view) }
                    host.view.invalidate()
                }
                if (settings.usesSr) {
                    host.overlay.setStrictVisible(true, 1f)
                    host.visible = true
                    visibilityDiagnostic(host, "eligible")
                    cluster.shown(host.view)
                }
            }
            if (!host.visible) {
                host.overlay.setStrictVisible(true, 1f); host.visible = true
                visibilityDiagnostic(host, "eligible")
            }
        } catch (error: Exception) {
            overlayError("overlay", error)
        }
    }
    private fun flushHostTiming(host: Host, reason: String) {
        val now = SystemClock.elapsedRealtime()
        host.timing.flush(now)?.let {
            event.accept("distance_render_metrics", arrayOf<Any>(*it, "display", host.displayId,
                "width", host.view.width, "height", host.view.height, "generation", host.generation,
                "flush_reason", reason))
        }
        host.animationTiming.flush(now)?.let {
            event.accept("distance_animation_metrics", arrayOf<Any>(*it, "display", host.displayId,
                "generation", host.generation, "flush_reason", reason))
        }
    }
    private fun cancelHold() {
        visibility.cancel()
        handler.removeCallbacks(expireHold)
    }
    private fun visibilityDiagnostic(host: Host, reason: String) {
        if (!DiagnosticLogPolicy.extended()) return
        val now = SystemClock.elapsedRealtime()
        val distances = frame.distances()
        event.accept("distance_visibility_detail", arrayOf(
            "display", host.displayId, "visible", host.visible, "reason", reason,
            "frame_status", frame.status, "generation", frame.generation,
            "frame_received_ms", frame.receivedAt, "frame_age_ms", now - frame.receivedAt,
            "adas_received_ms", frame.adasReceivedAt, "adas_age_ms", now - frame.adasReceivedAt,
            "last_view_age_ms", now - host.view.sourceReceivedAt,
            "frame_fresh", frame.fresh(now), "radar_available", frame.radarAvailable, "radar_mask", frame.radarMask,
            "distances_cm", JSONArray(distances.map { if (it.isFinite()) it else JSONObject.NULL }),
            "nearest_cm", (distances.filter(Double::isFinite).minOrNull() ?: JSONObject.NULL),
            "threshold_cm", (settings.zones.maxOfOrNull { it.endCm } ?: JSONObject.NULL),
            "requested_power_on", requestedPowerOn, "power_on", powerOn, "app_visible", appVisible,
            "overlay_failure", overlayFailure, "enabled", settings.enabled,
            "hidden_by_button", settings.hiddenByButton, "format", settings.format.name,
            "target", settings.target.name))
    }
    private fun settingsDiagnostic() {
        if (!DiagnosticLogPolicy.extended()) return
        event.accept("distance_settings_detail", arrayOf("enabled", settings.enabled,
            "hidden_by_button", settings.hiddenByButton, "target", settings.target.name,
            "format", settings.format.name,
            "hold_after_obstacle", settings.holdAfterObstacle, "hold_seconds", settings.holdSeconds,
            "sr_theme", settings.sr.theme.name, "sr_background", settings.sr.background.name,
            "sr_stroke_dp", settings.sr.strokeDp,
            "adas_front_offset_cm", settings.adasFrontOffsetCm, "adas_rear_offset_cm", settings.adasRearOffsetCm,
            "adas_left_offset_cm", settings.adasLeftOffsetCm, "adas_right_offset_cm", settings.adasRightOffsetCm,
            "adas_front_cm", AdasDistanceModel.CENTER_X + AdasDistanceModel.LENGTH / 2 - settings.adasFrontOffsetCm,
            "adas_rear_cm", AdasDistanceModel.CENTER_X - AdasDistanceModel.LENGTH / 2 + settings.adasRearOffsetCm,
            "adas_left_cm", AdasDistanceModel.CENTER_Y + AdasDistanceModel.WIDTH / 2 - settings.adasLeftOffsetCm,
            "adas_right_cm", AdasDistanceModel.CENTER_Y - AdasDistanceModel.WIDTH / 2 + settings.adasRightOffsetCm,
            "zones", JSONArray(settings.zones.map {
                JSONObject().put("id", it.id).put("end_cm", it.endCm).put("color_argb", it.color)
            })))
    }
    private fun overlayError(operation: String, error: Exception) {
        cancelHold()
        overlayFailure = true; failure(operation, error)
        session.hideForOverlay(true, "overlay_error")
        hosts.values.forEach { host ->
            forgetCluster(host)
            host.view.stopAnimation()
            flushHostTiming(host, "overlay_error")
            try {
                host.overlay.quiesce()
                if (host.visible) { host.visible = false; visibilityDiagnostic(host, "overlay_error") }
            }
            catch (cleanup: Exception) { failure("overlay_cleanup", cleanup) }
        }
    }
    private fun failure(operation: String, error: Exception) {
        event.accept("distance_widget_error", arrayOf("operation", operation, "error", error.toString(), "stack", error.stackTraceToString()))
    }
    fun shutdown() {
        requestedPowerOn = false
        source.control {
            if (stopped) return@control
            stopped = true
            cancelHold()
            closeEditor()
            session?.shutdown()
            handler.removeCallbacks(pendingDiagnostic)
            handler.removeCallbacks(prepareWindow); prepareQueued = false
            demand = Demand.OFF; radarPackets.clear(); sources.clear()
            radarDemand.accept(false)
            source.setDemand(Demand.OFF)
            displayManager?.unregisterDisplayListener(displayListener)
            hosts.values.forEach {
                forgetCluster(it)
                it.view.stopAnimation()
                flushHostTiming(it, "shutdown")
                try {
                    it.overlay.quiesce()
                    if (it.visible) { it.visible = false; visibilityDiagnostic(it, "shutdown") }
                } catch(error: Exception) { failure("cleanup",error) }
                // Android 10 WMS window would outlive this looper and keep obscuring system dialogs;
                // remove it even if hiding failed.
                try { (it.overlay as? LegacyCameraOverlayHost)?.remove() }
                catch(error: Exception) { failure("cleanup_remove", error) }
            }
        }
    }
}
