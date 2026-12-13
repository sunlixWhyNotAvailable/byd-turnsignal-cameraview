package com.byd.extend

import kotlin.math.roundToInt

/** Six floats per sample. 0 starts a strip, 1 continues it, 2 + raw cm draws a label. */
internal class SrDistanceMesh {
    private val motion = DistanceContourMotion()
    private data class Sample(val t: Float, val cm: Float, val color: Int)

    fun clear() = motion.clear()
    fun active(now: Long) = motion.active(now)
    fun samples(frame: DistanceFrame, settings: DistanceWidgetSettings, now: Long): FloatArray {
        val readings = frame.distances().map { cm -> settings.zoneAt(cm)?.let { DistanceReading(cm, it.color) } }
        motion.accept(frame, readings, now)
        val strips = DistanceWidgetContour.project(motion.readingsAt(now), motion.spansAt(now), ::Sample)
        val labels = if (settings.showDistance) readings.count { it != null } else 0
        val data = FloatArray(6 * (strips.sumOf { it.size } + labels))
        var i = 0
        fun append(position: Float, cm: Float, color: Int, flag: Float) {
            data[i++] = position
            data[i++] = cm / settings.zones.last().endCm
            data[i++] = ((color ushr 16) and 255) / 255f
            data[i++] = ((color ushr 8) and 255) / 255f
            data[i++] = (color and 255) / 255f
            data[i++] = flag
        }
        strips.forEach { strip -> strip.forEachIndexed { index, point ->
            append(point.t, point.cm, point.color, if (index == 0) 0f else 1f)
        } }
        if (settings.showDistance) readings.forEachIndexed { sector, reading ->
            if (reading != null) append(motion.labelPosition(sector), reading.cm.toFloat(), reading.color,
                2f + reading.cm.roundToInt())
        }
        return data
    }
}
