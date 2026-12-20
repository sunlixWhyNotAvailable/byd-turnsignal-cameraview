package com.byd.extend.remote

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import com.byd.extend.DiagnosticLogPolicy
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.FragmentedMp4Muxer
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** A viewer owns this encoder. No files, audio, software fallback or network writes on its drain thread. */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal class CameraHlsEncoder(
    streamId: String,
    qualityMode: Int,
    private val diagnostics: (String, Long, Long, Long, Long) -> Unit,
    selectionReady: (Long, Long) -> Unit,
    private val ready: (CameraHlsEncoder) -> Unit,
    private val failed: (CameraHlsEncoder, Throwable) -> Unit,
) : AutoCloseable {
    val window = FragmentedVideoWindow(streamId, { ready(this) }, selectionReady)
    private val stopped = AtomicBoolean()
    private var codec: MediaCodec? = null
    private var input: Surface? = null
    private var drain: Thread? = null
    private var muxer: FragmentedMp4Muxer? = null
    private var track = -1
    private var firstPts = -1L
    private var lastPts = -1L
    private var previousPts = -1L
    private var frames = 0L
    private var bytes = 0L
    private var lastStatisticsNs = 0L
    private var statisticsBytes = 0L
    private var statisticsRevision = -1L
    private val quality = ViewerQuality(qualityMode)
    @Volatile var requestedBitrate = quality.target()
        private set
    @Volatile var submittedBitrate = 0
        private set
    @Volatile var initialConfiguredBitrate = 0
        private set
    @Volatile var qualityErrorRef: String? = null
        private set

    // The runtime owner serializes these calls with codec start/close; adaptation never owns the camera.
    fun setQuality(mode: Int) {
        if (quality.mode() == mode) return
        quality.reset(mode)
        qualityErrorRef = null
        applyBitrate(quality.target())
    }

    fun feedback(sample: ViewerPlaybackFeedback) {
        if (sample.quality != quality.mode() || qualityErrorRef != null) return
        applyBitrate(quality.sample(android.os.SystemClock.elapsedRealtime(), sample.atMs,
            sample.stalled, sample.advancing, sample.bufferMs, sample.lagMs,
            sample.downloadPressure, sample.throughputBps))
    }

    private fun applyBitrate(target: Int) {
        requestedBitrate = target
        if (target == submittedBitrate || stopped.get() || qualityErrorRef != null) return
        val active = codec ?: return
        try {
            active.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, target) })
            submittedBitrate = target
        } catch (failure: Exception) {
            val reference = java.util.UUID.randomUUID().toString()
            qualityErrorRef = reference
            CameraViewingDiagnostics.failure("hls_bitrate_${target}_$reference", "shared", failure)
        }
    }

    fun start(): Surface {
        check(codec == null)
        val selected = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
            info.isEncoder && info.supportedTypes.any { it.equals("video/avc", true) } &&
                hardware(info) && info.getCapabilitiesForType("video/avc").colorFormats
                    .contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) &&
                info.getCapabilitiesForType("video/avc").encoderCapabilities
                    .isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) &&
                info.getCapabilitiesForType("video/avc").videoCapabilities
                    .areSizeAndRateSupported(WIDTH, HEIGHT, FPS.toDouble())
        } ?: throw IllegalStateException("hardware_h264_cbr_unavailable_${WIDTH}x${HEIGHT}")
        try {
            val encoder = MediaCodec.createByCodecName(selected.name)
            codec = encoder
            val format = MediaFormat.createVideoFormat("video/avc", WIDTH, HEIGHT).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, requestedBitrate)
                // Android 12's VBR quality floor can raise Low's bitrate fivefold.
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            input = surface
            encoder.start()
            submittedBitrate = requestedBitrate
            val configured = encoder.inputFormat
            initialConfiguredBitrate = if (configured.containsKey(MediaFormat.KEY_BIT_RATE))
                configured.getInteger(MediaFormat.KEY_BIT_RATE) else 0
            val configuredMode = if (configured.containsKey(MediaFormat.KEY_BITRATE_MODE))
                configured.getInteger(MediaFormat.KEY_BITRATE_MODE).toString() else "unknown"
            CameraViewingDiagnostics.detail("encoder_configured", "shared",
                "codec=${selected.name} requestedBitrate=$requestedBitrate submittedBitrate=$submittedBitrate " +
                    "initialConfiguredBitrate=$initialConfiguredBitrate requestedBitrateMode=CBR configuredBitrateMode=$configuredMode")
            drain = Thread({ drain(encoder) }, "camera-view-encode").also { it.start() }
            return surface
        } catch (error: Throwable) {
            try { close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            throw error
        }
    }

    private fun drain(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (!stopped.get()) {
                when (val index = encoder.dequeueOutputBuffer(info, 20_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(muxer == null) { "Unexpected H.264 format change" }
                        val output = encoder.outputFormat
                        val csd = listOf("csd-0", "csd-1").mapNotNull { key ->
                            output.getByteBuffer(key)?.duplicate()?.let { data ->
                                ByteArray(data.remaining()).also(data::get)
                            }
                        }
                        check(csd.isNotEmpty()) { "Missing H.264 configuration" }
                        muxer = FragmentedMp4Muxer.Builder(window).setFragmentDurationMs(FRAGMENT_DURATION_MS).build()
                        track = muxer!!.addTrack(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264)
                            .setWidth(WIDTH).setHeight(HEIGHT).setInitializationData(csd).build())
                    }
                    else -> if (index >= 0) {
                        try {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                val output = encoder.getOutputBuffer(index) ?: error("Missing H.264 output")
                                output.position(info.offset); output.limit(info.offset + info.size)
                                val active = muxer ?: error("H.264 payload before format")
                                val firstFrame = firstPts < 0
                                if (firstFrame) firstPts = info.presentationTimeUs
                                val pts = info.presentationTimeUs - firstPts
                                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                                window.sample(info.presentationTimeUs)
                                active.writeSampleData(track, output.slice(),
                                    BufferInfo(pts, info.size, if (key) C.BUFFER_FLAG_KEY_FRAME else 0))
                                previousPts = lastPts
                                lastPts = pts
                                if (firstFrame) diagnostics("first_encoded_frame", 1, info.size.toLong(), 0, 0)
                                if (DiagnosticLogPolicy.extended()) {
                                    val revision = DiagnosticLogPolicy.revision()
                                    if (revision != statisticsRevision) {
                                        statisticsRevision = revision
                                        frames = 0; bytes = 0; lastStatisticsNs = 0; statisticsBytes = 0
                                    }
                                    frames++; bytes += info.size
                                    val now = android.os.SystemClock.elapsedRealtimeNanos()
                                    if (frames == 1L) { lastStatisticsNs = now; statisticsBytes = bytes }
                                    else if (now - lastStatisticsNs >= 10_000_000_000L) {
                                        val elapsedNs = now - lastStatisticsNs
                                        val observedBitrate = ((bytes - statisticsBytes) * 8_000_000_000.0 / elapsedNs).toLong()
                                        diagnostics("encoder_statistics", frames, bytes, elapsedNs / 1_000_000, observedBitrate)
                                        lastStatisticsNs = now
                                        statisticsBytes = bytes
                                    }
                                }
                            }
                        } finally { encoder.releaseOutputBuffer(index, false) }
                    }
                }
            }
        } catch (error: Throwable) { if (!stopped.get()) failed(this, error) }
        finally {
            runCatching {
                muxer?.let { finishMuxer(it, track, lastPts, previousPts) }
            }.onFailure { CameraViewingDiagnostics.failure("hls_muxer_close", "shared", it) }
            muxer = null
        }
    }

    fun select(revision: Long, changed: Boolean) {
        // The synchronous GL update has completed: every later presentation timestamp uses this layout.
        if (changed) window.select(revision, android.os.SystemClock.elapsedRealtimeNanos() / 1_000)
        else window.keepSelection(revision)
        if (changed) requestKeyframe()
    }

    fun mirrorChanged(revision: Long) {
        window.mirrorChanged(revision, android.os.SystemClock.elapsedRealtimeNanos() / 1_000)
        requestKeyframe()
    }

    private fun requestKeyframe() {
        try {
            codec?.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (failure: Exception) {
            // Periodic keyframes still delimit the selection; keep the codec's exact rejection.
            CameraViewingDiagnostics.failure("hls_selection_keyframe", "shared", failure)
        }
    }

    /** Caller detaches its camera Surface before closing the codec. */
    override fun close() {
        stopped.set(true)
        val worker = drain
        if (worker != null && worker !== Thread.currentThread()) worker.join(3_000)
        check(worker == null || worker === Thread.currentThread() || !worker.isAlive) {
            "Video encoder has not finished draining"
        }
        drain = null
        val encoder = codec
        codec = null
        try { encoder?.stop() } finally {
            try { encoder?.release() } finally { input?.release(); input = null; window.clear() }
        }
    }

    companion object {
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val FPS = 15
        // Media3 checks buffered duration before adding the next keyframe; leave room for that frame.
        const val FRAGMENT_DURATION_MS = 500L
        fun finishMuxer(muxer: FragmentedMp4Muxer, track: Int, lastPts: Long, previousPts: Long) {
            var failure: Throwable? = null
            try {
                if (lastPts >= 0) {
                    // A one-frame final fragment has no duration unless Media3 receives an EOS timestamp.
                    val duration = if (previousPts >= 0 && lastPts > previousPts) lastPts - previousPts
                        else 1_000_000L / FPS
                    muxer.writeSampleData(track, ByteBuffer.allocate(0),
                        BufferInfo(lastPts + duration, 0, C.BUFFER_FLAG_END_OF_STREAM))
                }
            } catch (error: Throwable) { failure = error }
            try { muxer.close() } catch (cleanup: Throwable) {
                if (failure == null) failure = cleanup
                else if (failure !== cleanup) failure.addSuppressed(cleanup)
            }
            failure?.let { throw it }
        }

        private fun hardware(info: MediaCodecInfo): Boolean =
            if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated && !info.isSoftwareOnly
            else listOf("OMX.qcom.", "OMX.hisi.", "OMX.Exynos.", "OMX.MTK.")
                .any { info.name.startsWith(it, ignoreCase = true) }
    }
}
