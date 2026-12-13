package com.byd.extend

import android.content.Context
import android.content.pm.PackageManager
import android.os.*
import android.view.Surface
import com.byd.extend.sr.SrWire

/** Called on the distance handler. Provider acquisition, renderer changes and mesh projection
 * run on a separate queue, with at most one pending measurement. */
internal class SrSession(
    private val shell: Context,
    private val handler: Handler,
    private val state: (Long, Int, String) -> Unit,
    private val report: (String, Exception) -> Unit,
) {
    data class Target(val id: Long, val surface: Surface, val settings: SrSceneSettings)
    private data class Sample(val epoch: Long, val frame: DistanceFrame, val settings: DistanceWidgetSettings)
    private val thread = HandlerThread("distance-sr").apply { start() }
    private val worker = Handler(thread.looper)
    private val motion = SrDistanceMesh()
    private var transport: SrTransport? = null
    private var model: Pair<SrCar, SrPaint>? = null
    private var parked = false
    private var target: Target? = null
    private var stage = SrWire.HIDDEN
    private var detail = ""
    private var sequence = 0L
    @Volatile private var epoch = 0L
    private var sample: Sample? = null
    private val queue = LatestValueDispatcher<Sample>(worker::post) { value, _ ->
        sample = value
        worker.removeCallbacks(animation)
        draw()
    }
    private val animation = Runnable { draw() }
    private val timeout = Runnable {
        fail(IllegalStateException("SR startup exceeded ${SrWire.START_MS} ms. Last operation $detail"))
    }

    fun show(next: Target, frame: DistanceFrame, settings: DistanceWidgetSettings) {
        if (target?.id != next.id) start(next)
        if (stage != SrWire.ERROR) queue.offer(Sample(epoch, frame, settings.copy(sr = next.settings)))
    }

    private fun start(next: Target) {
        target = next
        val ticket = ++sequence
        epoch = ticket
        stage = SrWire.LOADING
        detail = "acquire SR ${next.settings.model}/${next.settings.paint}"
        state(next.id, stage, detail)
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, SrWire.START_MS.toLong())
        if (Build.VERSION.SDK_INT < 32) {
            fail(UnsupportedOperationException("SR103 requires API 32, actual=${Build.VERSION.SDK_INT}"))
            return
        }
        queue.control {
            clearMotion()
            if (epoch != ticket) return@control
            try {
                val appearance = next.settings.model to next.settings.paint
                if (model != appearance) retire()
                model = appearance
                val link = transport ?: SrTransport(shell, ::receive).also { transport = it }
                if (epoch == ticket) link.attach(ticket, next.settings, next.surface) { ticket == epoch }
                parked = false
            } catch (e: Exception) { failure(ticket, "acquire or attach", e) }
        }
    }

    private fun receive(ticket: Long, value: Int, message: String) {
        handler.post {
            val active = target ?: return@post
            if (epoch != ticket || stage == SrWire.ERROR) return@post
            detail = message
            when (value) {
                SrWire.READY -> {
                    handler.removeCallbacks(timeout)
                    stage = value
                    state(active.id, stage, message)
                }
                SrWire.ERROR -> fail(IllegalStateException(message))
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
            if (epoch == value.epoch) transport?.frame(epoch, value.settings.sr, data, expiry)
            if (motion.active(now)) worker.postDelayed(animation, DistanceContourMotion.FRAME_INTERVAL_MS)
            else if (effective.adasValid && effective.radarAvailable)
                worker.postDelayed(animation, (expiry - now).coerceAtLeast(1))
        } catch (e: Exception) { failure(value.epoch, "distance samples", e) }
    }

    private fun failure(ticket: Long, operation: String, e: Exception) {
        handler.post {
            if (ticket == epoch && target != null) fail(e)
            else report("sr_retired_$operation", e)
        }
    }

    fun stalled(id: Long, reason: String) {
        if (target?.id == id) fail(IllegalStateException(reason))
    }

    private fun fail(e: Exception) {
        if (stage == SrWire.ERROR) return
        val active = target ?: return
        stage = SrWire.ERROR
        handler.removeCallbacks(timeout)
        report("sr $detail", e)
        state(active.id, stage, if (e is PackageManager.NameNotFoundException ||
            e is UnsupportedOperationException || e.message?.contains("Expected signed SR provider") == true) "install" else "ended")
        queue.control { clearMotion(); retire() }
    }

    private fun clearMotion() {
        worker.removeCallbacks(animation)
        motion.clear()
        sample = null
    }

    private fun retire() {
        val old = transport
        transport = null
        model = null
        if (Build.VERSION.SDK_INT >= 32) try { old?.close() }
        catch (e: Exception) { handler.post { report("sr_cleanup", e) } }
    }

    private var suspended = true
    fun hide(release: Boolean) {
        if (target == null && (!release || suspended)) return
        handler.removeCallbacks(timeout)
        target = null
        epoch = ++sequence
        suspended = release
        stage = SrWire.HIDDEN
        queue.control {
            clearMotion()
            if (release) retire()
            else if (Build.VERSION.SDK_INT >= 32 && !parked) try {
                transport?.park()
                parked = true
            } catch (e: Exception) {
                handler.post { report("sr_park", e) }
                retire()
            }
        }
    }

    fun shutdown() {
        hide(true)
        worker.post { retire(); thread.quitSafely() }
    }
}
