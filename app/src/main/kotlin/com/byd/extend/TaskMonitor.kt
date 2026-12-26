package com.byd.extend

import android.content.Context
import android.content.SharedPreferences
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import com.byd.extend.remote.CameraViewingDiagnostics
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow

private const val CALLBACK = "com.byd.extend.ITaskSnapshot"
private const val CHUNK = 96

/** One subscription per foreground screen. The app's setting outlives the subscription. */
internal class TaskMonitorHost(context: Context, private val report: (String, String) -> Unit) {
    private val sampler = TaskSampler(context, report)
    private var lastError: String? = null
    private val worker = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "task-monitor") }.apply {
        removeOnCancelPolicy = true
        setKeepAliveTime(10, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }
    private var job: ScheduledFuture<*>? = null
    private var background = false
    @Volatile private var client: IBinder? = null
    private var death: IBinder.DeathRecipient? = null
    private var mode = TaskMode.Stopped

    @Synchronized fun transact(code: Int, data: Parcel, reply: Parcel) {
        check(!worker.isShutdown) { "Task monitor stopped" }
        require(data.dataAvail() >= 4)
        val flag = data.readInt()
        require(flag in 0..1)
        if (code == TurnSignalShellProtocol.TX_TASK_BACKGROUND) {
            require(data.dataAvail() == 0)
            background = flag == 1
            schedule()
        } else {
            val token = requireNotNull(data.readStrongBinder())
            require(data.dataAvail() == 0)
            if (flag == 1) {
                val recipient = IBinder.DeathRecipient { remove(token) }
                token.linkToDeath(recipient, 0)
                unlink()
                client = token
                death = recipient
                schedule()
            } else remove(token)
        }
        reply.writeNoException()
    }

    private fun unlink() {
        death?.let { client?.unlinkToDeath(it, 0) }
        client = null
        death = null
    }

    @Synchronized private fun remove(token: IBinder) {
        if (token != client) return
        unlink()
        schedule()
    }

    private fun schedule() {
        val next = TaskMode.select(client != null, background)
        if (mode == next) return
        mode = next
        sampler.foreground = next == TaskMode.Visible
        job?.cancel(false)
        job = null
        if (next == TaskMode.Stopped) {
            worker.execute { sampler.interrupt() }
            return
        }
        if (next == TaskMode.Background) worker.execute { sampler.resetProcessSamples() }
        job = worker.scheduleWithFixedDelay({
            val token = client
            try {
                val snapshot = sampler.sample(next == TaskMode.Visible)
                if (snapshot != null && token != null && token == client) send(token, snapshot)
                lastError = null
            } catch (error: Exception) {
                val cause = CameraViewingDiagnostics.describe(error)
                if (lastError != cause) report("sample or send task snapshot", cause)
                lastError = cause
                if (error is RemoteException && token != null && !token.isBinderAlive) remove(token)
            }
        }, if (next == TaskMode.Visible) 0L else next.intervalMs, next.intervalMs, TimeUnit.MILLISECONDS)
    }

    @Synchronized fun stop() {
        background = false
        unlink()
        schedule()
    }

    @Synchronized fun close() {
        stop()
        worker.shutdown()
        sampler.close()
    }

    // Bound each one-way Binder transaction, including on devices with hundreds of processes.
    private fun send(token: IBinder, snapshot: TaskSnapshot) {
        var offset = 0
        do {
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(CALLBACK)
                offset = snapshot.writeChunk(data, offset)
                if (!token.transact(IBinder.FIRST_CALL_TRANSACTION, data, null, IBinder.FLAG_ONEWAY))
                    throw RemoteException("Task snapshot rejected")
            } finally { data.recycle() }
        } while (offset < snapshot.processes.size)
    }
}

internal fun TaskSnapshot.writeChunk(data: Parcel, offset: Int): Int {
    data.writeInt(offset)
    if (offset == 0) {
        data.writeInt(cores)
        data.writeInt(totalRam)
        data.writeInt(history.size)
        for (p in history) {
            data.writeLong(p.time)
            data.writeInt(p.cpu)
            data.writeInt(p.ram)
            data.writeInt(p.temperature)
            data.writeInt(if (p.startsLine) 1 else 0)
        }
    }
    val end = minOf(processes.size, offset + CHUNK)
    data.writeInt(end - offset)
    for (i in offset until end) {
        val row = processes[i]
        data.writeInt(row.pid)
        data.writeInt(row.uid)
        data.writeLong(row.start)
        data.writeString(row.name.take(256))
        data.writeString(row.packageName?.take(256))
        data.writeInt(row.cpu)
        data.writeInt(row.ram)
    }
    data.writeInt(if (end == processes.size) 1 else 0)
    return end
}

internal object TaskMonitorLink {
    const val SETTING = "task_monitor_background"
    val attached = MutableStateFlow<IBinder?>(null)

    @JvmStatic fun connect(helper: IBinder, settings: SharedPreferences) {
        attached.value = helper
        configure(helper, settings)
    }

    @JvmStatic fun disconnect(helper: IBinder?) {
        if (helper != null) attached.compareAndSet(helper, null)
    }

    @JvmStatic fun configure(helper: IBinder, settings: SharedPreferences) {
        try {
            request(helper, TurnSignalShellProtocol.TX_TASK_BACKGROUND, settings.getBoolean(SETTING, false))
        } catch (error: Exception) {
            CameraViewingDiagnostics.failure("background", "task_monitor", error)
        }
    }

    fun watch(helper: IBinder, enabled: Boolean, client: IBinder) =
        request(helper, TurnSignalShellProtocol.TX_TASK_WATCH, enabled, client)

    private fun request(helper: IBinder, code: Int, enabled: Boolean, token: IBinder? = null) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR)
            data.writeInt(if (enabled) 1 else 0)
            if (token != null) data.writeStrongBinder(token)
            if (!helper.transact(code, data, reply, 0)) throw RemoteException("Task monitor rejected $code")
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}

internal class TaskReceiver : Binder() {
    val snapshots = Channel<TaskSnapshot>(Channel.CONFLATED)
    private var cores = 0
    private var totalRam = 0
    private var points = emptyList<TaskPoint>()
    private var rows = ArrayList<TaskProcess>()

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != FIRST_CALL_TRANSACTION || getCallingUid() != 2000) return false
        data.enforceInterface(CALLBACK)
        acceptChunk(data)
        return true
    }

    fun acceptChunk(data: Parcel) {
        val offset = data.readInt()
        if (offset == 0) {
            cores = data.readInt()
            totalRam = data.readInt()
            points = List(data.readInt().also { require(it in 1..61) }) {
                TaskPoint(data.readLong(), data.readInt(), data.readInt(), data.readInt(), data.readInt() == 1)
            }
            rows = ArrayList()
        }
        require(offset == rows.size)
        repeat(data.readInt().also { require(it in 0..CHUNK) }) {
            rows.add(TaskProcess(data.readInt(), data.readInt(), data.readLong(),
                requireNotNull(data.readString()), data.readString(), data.readInt(), data.readInt()))
        }
        if (data.readInt() == 1) snapshots.trySend(TaskSnapshot(cores, totalRam, points, rows))
    }
}
