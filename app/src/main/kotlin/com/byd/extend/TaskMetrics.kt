package com.byd.extend

import kotlin.math.roundToInt

// CPU is in tenths of a percent of the entire device. Memory stays in KiB until display.
internal const val NO_READING = -1
internal data class TaskPoint(val time: Long, val cpu: Int, val ram: Int, val temperature: Int,
                              val startsLine: Boolean)
internal data class TaskProcess(val pid: Int, val uid: Int, val start: Long, val name: String,
                                val packageName: String?, val cpu: Int, val ram: Int) {
    val extendHelper get() = uid == 2000 && name in extendHelpers
}
private val extendHelpers = setOf(TurnSignalShellProtocol.PROCESS_NAME, CameraShellProtocol.PROCESS_NAME,
    MotionDetectorProtocol.PROCESS_NAME, CameraViewingShellProtocol.PROCESS_NAME,
    StockAvmShellProtocol.PROCESS_NAME, AvasRecoveryDaemonProtocol.PROCESS_NAME)
internal data class TaskSnapshot(val cores: Int, val totalRam: Int, val history: List<TaskPoint>,
                                 val processes: List<TaskProcess>)

internal data class CpuTicks(val total: Long, val idle: Long) {
    fun busySince(before: CpuTicks?): Int {
        if (before == null || idle < before.idle) return NO_READING
        val delta = total - before.total
        return share(delta - (idle - before.idle), delta)
    }

    companion object {
        fun parse(line: String): CpuTicks {
            val fields = line.split(' ').filter(String::isNotEmpty)
            require(fields.first() == "cpu" && fields.size >= 5) { "Invalid aggregate CPU counters" }
            // guest and guest_nice are already counted in user and nice.
            val ticks = fields.drop(1).take(8).map { it.toLong().also { n -> require(n >= 0) } }
            return CpuTicks(ticks.sum(), ticks[3] + (ticks.getOrNull(4) ?: 0L))
        }

        fun share(ticks: Long, total: Long): Int =
            if (total <= 0 || ticks !in 0..total) NO_READING else (1000.0 * ticks / total).roundToInt()
    }
}

internal data class ProcessTicks(val start: Long, val used: Long) {
    fun shareSince(before: ProcessTicks?, delta: Long): Int =
        if (before?.start != start) NO_READING else CpuTicks.share(used - before.used, delta)

    companion object {
        fun parse(stat: String): ProcessTicks {
            // A Linux comm can itself contain spaces and closing parentheses.
            val fields = stat.substringAfterLast(") ", "").split(' ', limit = 21)
            require(fields.size >= 20) { "Incomplete process counters" }
            return ProcessTicks(fields[19].toLong(), fields[11].toLong() + fields[12].toLong())
        }
    }
}

internal class TaskHistory {
    private val points = ArrayDeque<TaskPoint>()
    private var lastUptime = 0L
    private var interrupted = true

    fun interrupt() { interrupted = true }

    fun add(now: Long, uptime: Long, cpu: Int, ram: Int, temperature: Int) {
        val last = points.lastOrNull()
        val slept = last != null && now - last.time - (uptime - lastUptime) > 1000
        lastUptime = uptime
        while (points.isNotEmpty() && now - points.first().time > 60_000) points.removeFirst()
        val gap = interrupted || slept
        // A rapid tab change must not produce an unbounded series of samples.
        val replace = last != null && now - last.time < 1000
        if (replace) points.removeLast()
        points.addLast(TaskPoint(now, if (gap) NO_READING else cpu, ram, temperature,
            gap || (replace && last.startsLine)))
        interrupted = false
    }

    fun snapshot() = points.toList()
}

internal enum class TaskMode(val intervalMs: Long) {
    Stopped(0), Background(5000), Visible(2000);

    companion object {
        fun select(visible: Boolean, background: Boolean) = when {
            visible -> Visible
            background -> Background
            else -> Stopped
        }
    }
}
