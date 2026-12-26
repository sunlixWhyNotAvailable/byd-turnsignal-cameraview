package com.byd.extend

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import android.system.Os
import com.byd.extend.remote.CameraViewingDiagnostics
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Runs only in bydextend_helper. The slow PSS pass never runs on the CPU sampling thread. */
internal class TaskSampler(context: Context, private val report: (String, String) -> Unit) {
    private val manager by lazy { checkNotNull(context.getSystemService(ActivityManager::class.java)) }
    @Volatile var foreground = false
    private val history = TaskHistory()
    private var previous: CpuTicks? = null
    private var previousProcesses = emptyMap<Int, ProcessTicks>()
    private var cores = 0
    private var totalRam = NO_READING
    private var sensors: List<File>? = null
    private val errors = ConcurrentHashMap<String, String>()
    private val memoryWorker = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "tasks-pss") }.apply {
        setKeepAliveTime(15, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
        removeOnCancelPolicy = true
    }
    private var memoryJob: Future<Map<Int, Memory>>? = null
    private var memory = emptyMap<Int, Memory>()
    private var nextMemory = 0L

    private data class Memory(val start: Long, val kib: Int)

    private fun failure(operation: String, error: Exception) {
        val key = error.javaClass.name + ":" + error.message
        if (errors.put(operation, key) != key) report(operation, CameraViewingDiagnostics.describe(error))
    }

    private inline fun <T> read(operation: String, block: () -> T): T? = try {
        block().also { errors.remove(operation) }
    } catch (e: Exception) {
        failure(operation, e)
        null
    }

    fun resetProcessSamples() {
        previousProcesses = emptyMap()
        memoryJob?.cancel(true)
        memoryJob = null
        memory = emptyMap()
        nextMemory = 0
    }

    fun interrupt() {
        resetProcessSamples()
        previous = null
        history.interrupt()
    }

    fun close() { memoryWorker.shutdownNow() }

    fun sample(visible: Boolean): TaskSnapshot? {
        val now = SystemClock.elapsedRealtime()
        val uptime = SystemClock.uptimeMillis()
        val current = read("read /proc/stat") {
            File("/proc/stat").bufferedReader().use { reader ->
                val ticks = CpuTicks.parse(reader.readLine() ?: throw IOException("Missing CPU counters"))
                cores = reader.lineSequence().takeWhile { it.startsWith("cpu") }.count()
                ticks
            }
        }
        val cpu = current?.busySince(previous) ?: NO_READING
        val delta = if (previous == null || current == null) 0 else current.total - previous!!.total
        previous = current
        val ram = read("read /proc/meminfo") {
            val info = File("/proc/meminfo").useLines { lines ->
                lines.take(3).associate { it.substringBefore(':') to it.substringAfter(':').trim() }
            }
            fun kib(name: String) = info.getValue(name).removeSuffix(" kB").trim().toInt()
            totalRam = kib("MemTotal")
            val available = kib("MemAvailable")
            require(totalRam > 0 && available in 0..totalRam) { "Invalid memory counters" }
            totalRam - available
        }
        val files = sensors ?: read("find CPU thermal zones") {
            findCpuSensors().also {
                sensors = it
                if (it.isEmpty()) throw IOException("No CPU thermal zone")
            }
        }.orEmpty()
        val temperature = files.mapNotNull { file ->
            read("read ${file.path}") {
                val raw = file.readText().trim().toInt()
                require(raw in 1000..150_000) { "Invalid CPU temperature in millidegrees: $raw" }
                (raw / 1000.0).roundToInt()
            }
        }.maxOrNull()
        history.add(now, uptime, cpu, ram ?: NO_READING, temperature ?: NO_READING)
        if (!visible || !foreground) return null
        val points = history.snapshot()
        // Do not publish a pre-sleep PSS cache or span a gap with process CPU deltas.
        if (points.last().startsLine) resetProcessSamples()
        val rows = read("enumerate processes") {
            processes(delta, now)
        } ?: run {
            previousProcesses = emptyMap()
            emptyList()
        }
        return TaskSnapshot(cores, totalRam, points, rows)
    }

    private fun findCpuSensors(): List<File> {
        val zones = File("/sys/class/thermal").listFiles() ?: throw IOException("Cannot list thermal zones")
        return zones.filter { it.name.startsWith("thermal_zone") }.mapNotNull { zone ->
            val type = read("read ${zone.name}/type") { File(zone, "type").readText().trim().lowercase() }
            if (type != null && CPU_SENSOR.matches(type)) File(zone, "temp") else null
        }
    }

    private fun ticks(pid: Int) = ProcessTicks.parse(File("/proc/$pid/stat").readText())

    private fun processes(delta: Long, now: Long): List<TaskProcess> {
        val apps = read("running app processes") {
            manager.runningAppProcesses?.associateBy { it.pid } ?: throw IOException("Missing Android process list")
        }.orEmpty()
        memoryJob?.takeIf { it.isDone }?.let { job ->
            memory = read("collect PSS result") { job.get() }.orEmpty()
            memoryJob = null
        }
        val next = mutableMapOf<Int, ProcessTicks>()
        val rows = ArrayList<TaskProcess>()
        val pids = apps.keys.toMutableSet()
        read("list /proc") {
            val entries = File("/proc").list() ?: throw IOException("Cannot list /proc")
            entries.mapNotNullTo(pids) { it.toIntOrNull() }
        }
        errors.keys.removeIf { it.startsWith("read process ") && it.substringAfterLast(' ').toIntOrNull() !in pids }
        for (pid in pids) {
            if (!foreground) return emptyList()
            val app = apps[pid]
            try {
                val counters = ticks(pid)
                val name = app?.processName ?: commandName(pid)
                if (name.isEmpty()) continue
                val uid = app?.uid ?: Os.stat("/proc/$pid").st_uid
                val pkg = app?.pkgList?.singleOrNull() ?: app?.pkgList?.firstOrNull { it == name.substringBefore(':') }
                next[pid] = counters
                rows.add(TaskProcess(pid, uid, counters.start, name, pkg,
                    counters.shareSince(previousProcesses[pid], delta),
                    memory[pid]?.takeIf { it.start == counters.start }?.kib ?: NO_READING))
                errors.remove("read process $pid")
            } catch (e: Exception) {
                // Processes may exit between directory enumeration and the individual reads.
                if (app == null && !File("/proc/$pid").exists()) continue
                failure("read process $pid", e)
                if (app != null) rows.add(TaskProcess(pid, app.uid, 0, app.processName,
                    app.pkgList?.singleOrNull(), NO_READING, NO_READING))
            }
        }
        previousProcesses = next
        if (foreground && now >= nextMemory && memoryJob == null && rows.isNotEmpty()) {
            nextMemory = now + 10_000
            memoryJob = memoryWorker.submit<Map<Int, Memory>> { readMemory(rows) }
        }
        return rows
    }

    private fun readMemory(rows: List<TaskProcess>): Map<Int, Memory> {
        val result = mutableMapOf<Int, Memory>()
        var failed = false
        for (batch in rows.filter { it.start > 0 }.chunked(32)) {
            if (!foreground || Thread.currentThread().isInterrupted) return emptyMap()
            val infos = try {
                manager.getProcessMemoryInfo(batch.map { it.pid }.toIntArray())
            } catch (e: Exception) {
                failure("getProcessMemoryInfo", e)
                failed = true
                if (e is SecurityException) break
                continue
            }
            batch.forEachIndexed { index, row ->
                if (!foreground || Thread.currentThread().isInterrupted) return emptyMap()
                val kib = infos.getOrNull(index)?.totalPss ?: 0
                if (kib <= 0) return@forEachIndexed
                try {
                    if (ticks(row.pid).start == row.start) result[row.pid] = Memory(row.start, kib)
                } catch (e: Exception) {
                    if (File("/proc/${row.pid}").exists()) failure("read process ${row.pid}", e)
                }
            }
        }
        if (!failed) {
            if (result.isEmpty()) failure("getProcessMemoryInfo", IOException("No positive PSS values"))
            else errors.remove("getProcessMemoryInfo")
        }
        return result
    }

    private fun commandName(pid: Int): String {
        val bytes = ByteArray(256)
        val n = File("/proc/$pid/cmdline").inputStream().use { it.read(bytes) }
        if (n <= 0) return ""
        val end = bytes.indexOf(0).takeIf { it >= 0 } ?: n
        return String(bytes, 0, end, Charsets.UTF_8).substringBefore(' ').substringAfterLast('/')
    }

    companion object {
        private val CPU_SENSOR = Regex("cpu[0-9]*([_-](thermal|therm|temp|big|little|usr|[0-9]+))*")
    }
}
