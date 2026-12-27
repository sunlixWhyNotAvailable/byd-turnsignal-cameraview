package com.byd.extend

import android.content.Context
import android.os.Binder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.byd.extend.sr.SrWire
import java.io.File
import java.util.concurrent.Executors
import java.util.function.BiConsumer
import java.util.function.BooleanSupplier
import java.util.function.Consumer

internal enum class AdasRequest {
    Status, Inspect, Prepare, Apply, Recover;
    fun needsManifest(action: AdasAction) = (this == Prepare || this == Apply) && action.needsRelease
}

internal data class AdasReport(
    val id: String = "", val step: AdasStep = AdasStep.Idle, val problem: AdasProblem = AdasProblem.None,
    val backup: Boolean = false, val pending: Boolean = false
) {
    val busy get() = step !in listOf(AdasStep.Idle, AdasStep.Done, AdasStep.Error)
    fun send(reply: Parcel) {
        reply.writeNoException()
        reply.writeString(id)
        reply.writeString(step.name)
        // Keep the original five fields readable by clients without install details.
        reply.writeString(if (problem.installDetail) AdasProblem.Install.name else problem.name)
        reply.writeInt(if (backup) 1 else 0)
        reply.writeInt(if (pending) 1 else 0)
        if (problem.installDetail) reply.writeString(problem.name)
    }

    companion object {
        fun read(reply: Parcel): AdasReport {
            reply.readException()
            val id = requireNotNull(reply.readString())
            val step = AdasStep.valueOf(requireNotNull(reply.readString()))
            val problem = AdasProblem.valueOf(requireNotNull(reply.readString()))
            val backup = reply.readInt() != 0
            val pending = reply.readInt() != 0
            val detail = if (problem == AdasProblem.Install && reply.dataAvail() > 0) {
                val name = reply.readString()
                AdasProblem.entries.firstOrNull { it.installDetail && it.name == name }
            } else null
            return AdasReport(id, step, detail ?: problem, backup, pending)
        }
    }
}

/** The existing guard authenticates the transaction. No Binder-supplied paths or program names. */
class AdasHost {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "adas-package") }
    @Volatile private var report = AdasReport()

    @Synchronized fun stop() = worker.shutdown()
    fun awaitStopped() = TurnSignalShellMain.awaitTermination(worker)

    @Synchronized
    fun transact(data: Parcel, reply: Parcel, system: Context, appUid: Int, camera: Consumer<Boolean>,
                 stopping: BooleanSupplier, event: BiConsumer<String, Array<Any>>) {
        check(Binder.getCallingUid() == appUid && appUid / 100000 == 0 && Process.myUid() == 2000)
        check(AdasPackage.supported()) { "ADAS requires Android 12L and ARM64" }
        val request = AdasRequest.valueOf(requireNotNull(data.readString()))
        if (request == AdasRequest.Status) {
            require(data.dataAvail() == 0)
            report.send(reply)
            return
        }
        val id = requireNotNull(data.readString())
        require(id.matches(Regex("[a-f0-9-]{36}")))
        val action = AdasAction.valueOf(requireNotNull(data.readString()))
        val token = requireNotNull(data.readString())
        require(token.length < 2048 && (request == AdasRequest.Recover) == (action == AdasAction.Recover))
        val fd = if (request == AdasRequest.Apply && action.needsRelease)
            ParcelFileDescriptor.CREATOR.createFromParcel(data) else null
        try {
            val document = if (request.needsManifest(action)) requireNotNull(data.readString()).also {
                require(it.length in 1..AdasManifest.MAX_BYTES)
            } else null
            check(data.dataAvail() == 0 && !stopping.asBoolean)
            if (report.busy || report.id == id) {
                fd?.close()
                report.send(reply)
                return
            }
            report = report.copy(id = id, step = AdasStep.Preflight, problem = AdasProblem.None)
            worker.execute {
                val start = SystemClock.elapsedRealtime()
                var store: AdasStore? = null
                var failure: Throwable? = null
                var primaryStep = AdasStep.Preflight
                fun log(message: String, error: Throwable? = null) {
                    event.accept("adas_package", arrayOf("ref", id, "action", action.name, "request", request.name,
                        "stage", message, "elapsed_ms", SystemClock.elapsedRealtime() - start,
                        "stack", error?.stackTraceToString().orEmpty()))
                }
                fun stage(value: AdasStep) {
                    // Recovery during Apply must not relabel the exception that triggered it.
                    if (value != AdasStep.Rollback || request == AdasRequest.Recover) primaryStep = value
                    report = report.copy(step = value)
                    log(value.name)
                }
                try {
                    fd.use {
                        val shell = TurnSignalShellMain.shellContext(system)
                        val pm = shell.packageManager
                        check(Process.myUid() == 2000 && shell.packageName == "com.android.shell" &&
                            pm.getApplicationInfo(SrWire.APP, 0).uid == appUid)
                        val root = File("/data/local/tmp/bydextend-adas")
                        if (!root.exists()) Os.mkdir(root.path, 448) // 0700
                        val stat = Os.lstat(root.path)
                        check(stat.st_uid == 2000 && OsConstants.S_ISDIR(stat.st_mode) &&
                            stat.st_mode and 63 == 0) { "Unsafe ADAS recovery directory" }
                        val target = document?.let { AdasManifest.verify(it, AdasPackage.manifestKey(pm)) }
                        val disk = AdasStore(root, target)
                        store = disk
                        val device = AdasDeviceInstaller(pm, root, { paused ->
                            replacing = paused
                            camera.accept(paused)
                        }, { stopping.asBoolean })
                        when (request) {
                            AdasRequest.Inspect -> Unit
                            AdasRequest.Recover -> {
                                val current = device.current()
                                if (current.token != token)
                                    throw AdasFailure(AdasProblem.Changed, "ADAS changed since recovery inspection")
                                val recovery = AdasReplacement(device, disk, ::stage)
                                recovery.run(AdasAction.Recover, current) {}
                                recovery.acceptedExternalRevision?.let { log("external_revision_accepted_r$it") }
                            }
                            else -> {
                                val current = device.current()
                                if (disk.interrupted) throw AdasFailure(AdasProblem.Interrupted, "ADAS recovery pending")
                                if (current.token != token)
                                    throw AdasFailure(AdasProblem.Changed, "ADAS target changed before $action: block_reason=target_changed")
                                val hasBackup = disk.hasBackup
                                if (!current.allows(action, hasBackup, target)) {
                                    val reason = when {
                                        current.protected || current.kind == AdasKind.Unknown -> current.blockReason
                                        action == AdasAction.Restore && !hasBackup -> "no_backup"
                                        else -> "action_not_allowed"
                                    }
                                    throw AdasFailure(AdasProblem.Changed,
                                        "ADAS refused $action for ${current.kind} v${current.version} r${current.revision}: block_reason=$reason")
                                }
                                if (request == AdasRequest.Prepare) device.preflight(current, action)
                                val backup = if (action == AdasAction.Restore) {
                                    stage(AdasStep.VerifyBackup)
                                    disk.stockSize()
                                } else 0L
                                if (action != AdasAction.Uninstall)
                                    device.checkSpace(current, target?.bytes ?: 0L, backup, request == AdasRequest.Prepare)
                                if (request == AdasRequest.Apply) {
                                    AdasReplacement(device, disk, ::stage).run(action, current) {
                                        val source = requireNotNull(fd)
                                        check(source.statSize == requireNotNull(target).bytes &&
                                            OsConstants.S_ISREG(Os.fstat(source.fileDescriptor).st_mode))
                                        ParcelFileDescriptor.AutoCloseInputStream(source).use(disk::stage)
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    failure = e
                    log(if (e is AdasFailure && e.problem == AdasProblem.ScenePause)
                        "failed_ScenePause" else "failed_$primaryStep", e)
                    if (request == AdasRequest.Apply && report.step == AdasStep.Rollback) {
                        log(if (store?.interrupted == false) "rollback_verified" else "rollback_pending")
                    }
                } finally {
                    val disk = store
                    if (disk != null) try { disk.cleanup() }
                    catch (cleanup: Throwable) { log("cleanup_failed", cleanup) }
                    val problem = when {
                        failure == null -> AdasProblem.None
                        failure is AdasFailure -> failure.problem
                        primaryStep in listOf(AdasStep.Backup, AdasStep.Snapshot, AdasStep.VerifyBackup) -> AdasProblem.Backup
                        primaryStep == AdasStep.Verify -> AdasProblem.Verification
                        else -> AdasProblem.Install
                    }
                    if (request != AdasRequest.Inspect) log("finished_$problem")
                    report = AdasReport(id, if (failure == null) AdasStep.Done else AdasStep.Error,
                        problem, disk?.hasBackup == true, disk?.interrupted == true)
                }
            }
        } catch (e: Throwable) {
            fd?.close()
            throw e
        }
        report.send(reply)
    }

    companion object {
        @Volatile var replacing = false
            private set
    }
}
