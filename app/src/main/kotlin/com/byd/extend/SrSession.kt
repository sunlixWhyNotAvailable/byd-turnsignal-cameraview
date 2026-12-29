package com.byd.extend

import android.content.Context
import android.content.pm.PackageManager
import android.os.*
import android.view.Surface
import com.byd.extend.sr.SrWire
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.function.BiConsumer

/** Called on the distance handler. Provider acquisition, renderer changes and mesh projection
 * run on a separate queue, with at most one pending measurement. */
internal class SrSession(
    private val shell: Context,
    private val handler: Handler,
    private val state: (Long, Int, String) -> Unit,
    private val report: (String, Exception) -> Unit,
    private val reconcile: () -> Unit = {},
    private val event: BiConsumer<String, Array<Any>>? = null,
) {
    data class Target(val id: Long, val surface: Surface, val settings: SrSceneSettings,
        private val widget: SrWidgetSurface? = null, val displayId: Int? = null,
        val textureOwner: IBinder? = widget?.textureOwner) {
        val viewport = widget?.viewport

        // Called by the SR worker after capability negotiation. Only the worker waits.
        fun prepareBuffer(owner: Handler, nativeCrop: Boolean, current: () -> Boolean): Boolean {
            val view = widget ?: return current()
            val prepare = FutureTask {
                current() && view.prepareBuffer(id, surface, nativeCrop)
            }
            check(owner.post(prepare)) { "SR buffer owner stopped for target=$id" }
            try {
                return prepare.get(SrWire.START_MS.toLong(), TimeUnit.MILLISECONDS) && current()
            } finally {
                prepare.cancel(false)
            }
        }
    }
    private data class Sample(val epoch: Long, val frame: DistanceFrame, val settings: DistanceWidgetSettings)
    private val thread = HandlerThread("distance-sr").apply { start() }
    private val worker = Handler(thread.looper)
    private val motion = SrDistanceMesh()
    private var transport: SrTransport? = null
    private var retiringRenderer: IBinder? = null // SR worker only
    private var rendererScene: SrSceneSettings? = null // worker only, survives PARK
    @Volatile private var attachReason = "cold"
    private var parked = false
    private var installation: String? = null // SR worker only
    private val recovery = SrRecovery()
    private var target: Target? = null
    @Volatile private var stage = SrWire.HIDDEN
    private var detail = ""
    private var startedAt = 0L
    private var readyModel: Pair<SrCar, SrPaint>? = null
    private var budgetMs = SrWire.START_MS
    // The UI can replay the same Surface ticket after a helper replacement in this boot.
    private var sequence = SystemClock.elapsedRealtimeNanos()
    @Volatile private var epoch = 0L
    val attachment: Long get() = epoch
    @Volatile private var projectedEpoch = -1L
    val projected: Boolean get() = projectedEpoch == epoch
    private var firstBuffer = 0L
    private var presentationConfirmed = false
    private var sample: Sample? = null
    private val queue = LatestValueDispatcher<Sample>(worker::post) { value, _ ->
        sample = value
        worker.removeCallbacks(animation)
        draw()
    }
    private val animation = Runnable { draw() }
    private val timeout = Runnable {
        fail(IllegalStateException("SR startup exceeded $budgetMs ms, epoch=$epoch target=${target?.id} " +
            "elapsed=${SystemClock.elapsedRealtime() - startedAt}ms firstBuffer=$firstBuffer. Last operation $detail"))
    }
    private var waitingForSource = false
    private val staleTimeout = Runnable { hide(false, reason = "source_unavailable_or_stale") }

    // The overlay is already hidden. Keep only the in-flight launch across one short data gap.
    fun holdLoadingOverlay(): Boolean {
        val active = target ?: return false
        if (stage != SrWire.LOADING || active.displayId == null || !active.surface.isValid) return false
        if (!waitingForSource) waitingForSource = handler.postDelayed(staleTimeout, DistanceFrame.STALE_MS)
        return waitingForSource
    }

    private fun cancelSourceWait() {
        if (!waitingForSource) return
        handler.removeCallbacks(staleTimeout)
        waitingForSource = false
    }

    fun show(next: Target, frame: DistanceFrame, settings: DistanceWidgetSettings) {
        cancelSourceWait()
        if (target?.id != next.id) {
            recovery.demand(next.id)
            start(next)
        } else target = next
        if (stage != SrWire.ERROR) queue.offer(Sample(epoch, frame, settings.withScene(next.settings)))
    }

    private fun start(next: Target) {
        // A direct display switch keeps the renderer, but ends the old texture's frame watch.
        reportCancelledStart("target_changed")
        target?.let { state(it.id, SrWire.HIDDEN, "") }
        target = next
        suspended = false
        val ticket = ++sequence
        epoch = ticket
        stage = SrWire.LOADING
        val startup = recovery.begin(SystemClock.elapsedRealtime())
        startedAt = startup.started
        firstBuffer = 0L
        presentationConfirmed = false
        val appearance = next.settings.model to next.settings.paint
        if (readyModel != appearance) readyModel = null
        budgetMs = if (readyModel == null) SrWire.START_MS else SrWire.RESUME_MS
        detail = "acquire SR ${next.settings.model}/${next.settings.paint} background=${next.settings.background}"
        state(next.id, stage, detail)
        handler.removeCallbacks(timeout)
        val remaining = startup.remaining(SystemClock.elapsedRealtime())
        if (remaining == 0L) {
            timeout.run()
            return
        }
        handler.postDelayed(timeout, minOf(budgetMs.toLong(), remaining))
        if (Build.VERSION.SDK_INT < 32) {
            fail(UnsupportedOperationException("SR103 requires API 32, actual=${Build.VERSION.SDK_INT}"))
            return
        }
        queue.control {
            clearMotion()
            if (epoch != ticket) return@control
            try {
                val restart = next.settings.restartReasonFrom(rendererScene)
                attachReason = restart ?: when {
                    parked -> "resume"
                    rendererScene?.background != next.settings.background -> "enter_driving"
                    else -> "reattach"
                }
                // A cancelled first Surface can leave an open owner with no ATTACH yet.
                if (restart != null && transport != null &&
                    (rendererScene != null || transport?.alive != true || installation != installedPackage())) retire()
                val previous = transport
                if (previous != null && !previous.alive) {
                    attachReason = "renderer_death"
                    reportRetired(ticket, DeadObjectException("SR renderer unavailable before reattachment"))
                    retire()
                }
                try {
                    attach(ticket, next, startup)
                } catch (death: DeadObjectException) {
                    // A parked process can disappear between isBinderAlive and transact.
                    if (!parked || transport !== previous || previous == null || previous.alive) throw death
                    attachReason = "renderer_death"
                    reportRetired(ticket, death)
                    retire()
                    attach(ticket, next, startup)
                }
                parked = false
            } catch (e: Exception) { failure(ticket, "acquire or attach", e, retryable = true) }
        }
    }

    @androidx.annotation.RequiresApi(32)
    private fun attach(ticket: Long, next: Target, startup: SrStartup) {
        if (epoch != ticket) return
        if (transport == null) {
            installation = installedPackage()
            check(retiringRenderer?.isBinderAlive != true) { "Previous SR renderer is still retiring" }
            retiringRenderer = null
        }
        val link = transport ?: SrTransport(shell, ::receive, ::disconnected, report, event, startup).also {
            transport = it
            handler.post {
                if (epoch == ticket && stage == SrWire.LOADING && budgetMs != SrWire.START_MS) {
                    readyModel = null
                    budgetMs = SrWire.START_MS
                    handler.removeCallbacks(timeout)
                    handler.postDelayed(timeout, startup.remaining(SystemClock.elapsedRealtime()))
                }
            }
        }
        link.attach(ticket, next.settings, next.surface, next.viewport,
            cancelled = { ticket != epoch || stage != SrWire.LOADING }, textureOwner = next.textureOwner) { nativeCrop ->
            val ready = next.prepareBuffer(handler, nativeCrop) { ticket == epoch && stage == SrWire.LOADING }
            if (ready) {
                // Record the request before transact, even if its reply is lost or superseded.
                rendererScene = next.settings
                projectedEpoch = if (nativeCrop) ticket else -1L
            }
            ready
        }
    }

    @Suppress("DEPRECATION")
    private fun installedPackage(): String {
        val info = shell.packageManager.getPackageInfo(SrWire.SR, 0)
        return "${info.lastUpdateTime}/${info.applicationInfo?.sourceDir}"
    }

    // Called on package installation and app reattachment, never on the frame path.
    fun refreshPackage() {
        val ticket = epoch
        if (target == null || Build.VERSION.SDK_INT < 32) return
        worker.post {
            if (ticket != epoch) return@post
            try {
                val installed = installedPackage()
                if (installed != installation) handler.post {
                    if (ticket == epoch && target != null) {
                        recovery.replaced()
                        restart()
                    }
                }
            } catch (e: Exception) { handler.post {
                if (ticket == epoch && target != null) fail(e, "package check")
                else report("sr_package_check", e)
            } }
        }
    }

    private fun restart() {
        // Invalidate callbacks before scheduling teardown. The controller rechecks live demand,
        // power, stale data and the current Surface before it can issue a fresh attachment.
        hide(true, restarting = true)
        reconcile()
    }

    private fun reportRetired(ticket: Long, error: Exception) {
        handler.post {
            if (target == null || ticket == epoch) readyModel = null
            report("sr_renderer_retired epoch=$ticket", error)
        }
    }

    // Serialize link death with attach/release. An old callback must never retire a replacement.
    private fun disconnected(dead: SrTransport, ticket: Long) {
        worker.post {
            if (transport !== dead) return@post
            val cause = DeadObjectException("SR renderer binder died epoch=$ticket")
            retire()
            failure(ticket, "renderer death", cause)
        }
    }

    private fun receive(ticket: Long, value: Int, message: String) {
        handler.post {
            val active = target ?: return@post
            if (epoch != ticket || stage == SrWire.ERROR) return@post
            detail = "attach=$attachReason $message"
            when (value) {
                SrWire.READY -> {
                    stage = value
                    state(active.id, stage, detail)
                }
                SrWire.ERROR -> fail(IllegalStateException(message), "renderer")
            }
        }
    }

    private fun draw() {
        val value = sample ?: return
        if (value.epoch != epoch || Build.VERSION.SDK_INT < 32) return
        try {
            val now = SystemClock.elapsedRealtime()
            val effective = value.frame.at(now)
            val data = if (effective.fresh(now)) motion.samples(effective, value.settings, now)
                else FloatArray(0).also { motion.clear() }
            val expiry = if (effective.adasValid) effective.adasReceivedAt + DistanceFrame.STALE_MS else Long.MAX_VALUE
            if (epoch == value.epoch) transport?.frame(value.epoch, value.settings.sr, data, expiry)
            if (motion.active(now)) worker.postDelayed(animation, DistanceContourMotion.FRAME_INTERVAL_MS)
            else if (effective.adasValid && effective.radarAvailable)
                worker.postDelayed(animation, (expiry - now).coerceAtLeast(1))
        } catch (e: Exception) { failure(value.epoch, "distance samples", e) }
    }

    private fun failure(ticket: Long, operation: String, e: Exception, retryable: Boolean = false) {
        handler.post {
            if (ticket == epoch && target != null && stage != SrWire.ERROR) {
                if (e is DeadObjectException && recovery.lost(SystemClock.elapsedRealtime())) {
                    report("sr_active_$operation epoch=$ticket", e)
                    restart()
                } else fail(e, operation, retryable)
            }
            else {
                if (target == null && e is DeadObjectException) readyModel = null
                report("sr_retired_$operation epoch=$ticket", e)
            }
        }
    }

    fun presented(id: Long, token: Long, count: Long, stamp: Long): Boolean {
        val active = target ?: return false
        if (active.id != id || token != epoch || stamp <= 0 || count <= 0 || stage == SrWire.ERROR) return false
        if (count == 1L) firstBuffer = stamp
        if (count < 2 || stage != SrWire.READY) return false
        presentationConfirmed = true
        handler.removeCallbacks(timeout)
        recovery.presented()
        readyModel = active.settings.model to active.settings.paint
        return true
    }

    fun stalled(id: Long, token: Long, reason: String) {
        if (target?.id == id && token == epoch) fail(IllegalStateException(reason), "frame stall")
    }

    private fun fail(e: Exception, operation: String = "startup", retryable: Boolean = true) {
        if (stage == SrWire.ERROR) return
        val active = target ?: return
        stage = SrWire.ERROR
        readyModel = null
        handler.removeCallbacks(timeout)
        report("sr $operation $detail", e)
        val install = e is PackageManager.NameNotFoundException || e is UnsupportedOperationException ||
            e.message?.contains("Expected signed SR provider") == true
        val ticket = epoch
        queue.control { clearMotion(); retire() }
        val retryDelay = 1000L
        if (!install && retryable && e !is SecurityException && e !is IllegalArgumentException &&
            recovery.lost(SystemClock.elapsedRealtime() + retryDelay)) {
            state(active.id, SrWire.LOADING, "retry")
            handler.postDelayed({
                if (ticket == epoch && stage == SrWire.ERROR && target?.surface === active.surface &&
                    active.surface.isValid) restart()
            }, retryDelay)
        } else state(active.id, stage, if (install) "install" else "ended")
    }

    private fun clearMotion() {
        worker.removeCallbacks(animation)
        motion.clear()
        sample = null
    }

    private fun retire(): Exception? {
        val old = transport
        transport = null
        rendererScene = null
        parked = false
        if (Build.VERSION.SDK_INT >= 32) try { old?.close() }
        catch (e: Exception) {
            handler.post { report("sr_cleanup", e) }
            return e
        }
        finally { if (old != null) retiringRenderer = old.pendingRelease }
        return null
    }

    private var suspended = true
    fun loggingChanged() {
        if (target == null || Build.VERSION.SDK_INT < 32) return
        val ticket = epoch
        worker.post {
            try { if (ticket == epoch) transport?.loggingChanged(ticket) }
            catch (e: Exception) { handler.post { report("sr_logging epoch=$ticket", e) } }
        }
    }

    private fun reportCancelledStart(reason: String) {
        val active = target ?: return
        if (presentationConfirmed || stage == SrWire.ERROR || stage == SrWire.HIDDEN) return
        event?.accept("distance_sr_start_cancelled", arrayOf(
            "target", active.id, "display_id", active.displayId ?: "editor", "epoch", epoch,
            "reason", reason, "elapsed_ms", SystemClock.elapsedRealtime() - startedAt,
            "stage", if (stage == SrWire.READY) "model_ready" else "loading",
            "frames", if (firstBuffer > 0) 1 else 0))
    }

    fun hide(release: Boolean, restarting: Boolean = false, reason: String = "hidden",
             onRelease: ((Exception?) -> Unit)? = null) {
        cancelSourceWait()
        if (!restarting) recovery.hidden()
        if (target == null && (!release || suspended) && onRelease == null) return
        handler.removeCallbacks(timeout)
        if (release) readyModel = null
        val hidden = target
        if (!restarting) reportCancelledStart(reason)
        target = null
        epoch = ++sequence
        suspended = release
        stage = SrWire.HIDDEN
        if (hidden != null) state(hidden.id, stage, "")
        queue.control {
            clearMotion()
            if (release) {
                val failure = retire()
                onRelease?.invoke(failure ?: if (retiringRenderer?.isBinderAlive == true)
                    IllegalStateException("Previous SR renderer is still retiring") else null)
            }
            else if (Build.VERSION.SDK_INT >= 32 && !parked) try {
                transport?.park()
                parked = true
            } catch (e: Exception) {
                handler.post { readyModel = null; report("sr_park", e) }
                retire()
            }
        }
    }

    fun shutdown() {
        hide(true, reason = "shutdown")
        worker.post { retire(); thread.quitSafely() }
    }
}
