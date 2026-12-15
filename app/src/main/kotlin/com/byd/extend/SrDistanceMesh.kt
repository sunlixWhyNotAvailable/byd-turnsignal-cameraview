package com.byd.extend

import kotlin.math.roundToInt

/** Six floats per sample. 0 starts a strip, 1 continues it, 2 + raw cm draws a label. */
internal class SrDistanceMesh {
    private val motion = DistanceContourMotion()
    private data class Sample(val t: Float, val cm: Float, val color: Int)

    private var input: DistanceFrame? = null
    private var zones: List<DistanceZone>? = null
    private var readings = emptyList<DistanceReading?>()
    private var savedReadings = emptyList<DistanceReading?>()
    private var savedSpans = emptyList<DistanceContourSpan>()
    private val labelPositions = FloatArray(8)
    private var savedMaximum = 0
    private var savedLabels = false
    private var cached: FloatArray? = null

    fun clear() {
        input = null
        zones = null
        cached = null
        motion.clear()
    }
    fun active(now: Long) = motion.active(now)
    fun samples(frame: DistanceFrame, settings: DistanceWidgetSettings, now: Long): FloatArray {
        // An animation tick reuses its immutable input. A new measurement must
        // still update ownership, continuity and expiry even when it looks identical.
        val current = frame.at(now)
        if (!current.fresh(now)) {
            clear()
            return FloatArray(0)
        }
        if (current !== input || settings.zones != zones) {
            readings = current.distances().map { cm -> settings.zoneAt(cm)?.let { DistanceReading(cm, it.color) } }
            motion.accept(current, readings, now)
            input = current
            zones = settings.zones
        }
        val maximum = settings.zones.last().endCm
        val displayed = motion.readingsAt(now)
        val spans = motion.spansAt(now)
        val moving = motion.active(now)
        val previous = cached
        if (!moving && previous != null && savedMaximum == maximum && savedLabels == settings.showDistance &&
            savedReadings == displayed && savedSpans == spans && (!savedLabels || readings.indices.all {
                readings[it] == null || motion.labelPosition(it) == labelPositions[it]
            })) return previous

        val strips = DistanceWidgetContour.project(displayed, spans, ::Sample)
        val labels = if (settings.showDistance) readings.count { it != null } else 0
        val data = FloatArray(6 * (strips.sumOf { it.size } + labels))
        var i = 0
        fun append(position: Float, cm: Float, color: Int, flag: Float) {
            data[i++] = position
            data[i++] = cm / maximum
            data[i++] = ((color ushr 16) and 255) / 255f
            data[i++] = ((color ushr 8) and 255) / 255f
            data[i++] = (color and 255) / 255f
            data[i++] = flag
        }
        strips.forEach { strip -> strip.forEachIndexed { index, point ->
            append(point.t, point.cm, point.color, if (index == 0) 0f else 1f)
        } }
        if (settings.showDistance) readings.forEachIndexed { sector, reading ->
            if (reading != null) {
                labelPositions[sector] = motion.labelPosition(sector)
                append(labelPositions[sector], reading.cm.toFloat(), reading.color, 2f + reading.cm.roundToInt())
            }
        }
        // Never reuse an intermediate animation step as the final strip.
        cached = if (moving) null else data
        savedReadings = displayed
        savedSpans = spans
        savedLabels = settings.showDistance
        savedMaximum = maximum
        return data
    }
}
