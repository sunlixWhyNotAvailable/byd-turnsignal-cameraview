package com.byd.extend

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.Parcel
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.io.IOException
import java.util.UUID

internal data class AdasUi(
    val installed: AdasIdentity? = null,
    val action: AdasAction? = null,
    val step: AdasStep = AdasStep.Idle,
    val problem: AdasProblem = AdasProblem.None,
    val backup: Boolean = false, val pending: Boolean = false, val progress: Float = 0f,
    val checking: Boolean = false
) {
    val busy get() = step !in listOf(AdasStep.Idle, AdasStep.Done, AdasStep.Error)
    val ready get() = installed?.compatible == true && !busy && !pending
}

/** Application-owned observation. DownloadManager owns the transfer, the guard owns replacement. */
internal object AdasInstaller {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val ui = MutableStateFlow(AdasUi())
    val state = ui.asStateFlow()
    private const val PREFS = "adas_package"

    fun refresh(context: Context) = submit(context, null)
    @JvmStatic fun attached(context: Context) {
        if (context.getSharedPreferences(PREFS, 0).contains("action") || state.value.installed != null)
            refresh(context)
    }

    fun start(context: Context, action: AdasAction) = submit(context, action)

    private fun submit(context: Context, requested: AdasAction?) {
        if (!lock.tryLock()) return
        val app = context.applicationContext
        val expected = state.value.installed
        ui.value = state.value.copy(checking = true)
        scope.launch {
            try {
                run(app, requested, expected)
            } catch (error: Exception) {
                val old = state.value
                val problem = when {
                    error is AdasFailure -> error.problem
                    old.step == AdasStep.Download -> AdasProblem.Download
                    old.step == AdasStep.Verify -> AdasProblem.Verification
                    else -> AdasProblem.Install
                }
                val actual = try { if (AdasPackage.supported()) AdasPackage.installed(app.packageManager)
                    else AdasIdentity(AdasKind.Unknown) }
                    catch (secondary: Exception) { error.addSuppressed(secondary); AdasIdentity(AdasKind.Unknown) }
                CameraHelperService.logAdas(app, "error_${old.step}_$problem", error.stackTraceToString())
                ui.value = old.copy(installed = actual, step = AdasStep.Error, problem = problem)
            } finally {
                ui.value = state.value.copy(checking = false)
                lock.unlock()
            }
        }
    }

    private suspend fun run(context: Context, requested: AdasAction?, expected: AdasIdentity?) {
        val prefs = context.getSharedPreferences(PREFS, 0)
        val pm = context.packageManager
        if (!AdasPackage.supported()) throw AdasFailure(AdasProblem.Unsupported, "ADAS requires SDK 32+ ARM64")
        val actual = AdasPackage.installed(pm)
        val previous = state.value
        val saved = prefs.getString("action", null)?.let(AdasAction::valueOf)
        if (requested != null && actual != expected)
            throw AdasFailure(AdasProblem.Changed, "ADAS target changed since confirmation")
        if (actual != previous.installed) ui.value = AdasUi(actual, checking = true)
        val prior = transact(AdasRequest.Status)
        val active = if (prior.busy) waitFor(prior) else prior
        val result = call(AdasRequest.Inspect)
        ui.value = state.value.copy(backup = result.backup, pending = result.pending,
            installed = AdasPackage.installed(pm))
        if (result.pending && requested != AdasAction.Recover && saved == null) {
            throw AdasFailure(AdasProblem.Interrupted, "Pending ADAS transaction requires recovery")
        }
        val handedOff = prefs.getString("apply", null)
        if (handedOff != null && !result.pending) {
            // The guard may have completed while the app was gone. Never send Apply twice.
            clear(context)
            if (active.id == handedOff && active.problem != AdasProblem.None) failed(active)
            if (active.id != handedOff) throw AdasFailure(AdasProblem.Interrupted, "Guard lost ADAS receipt $handedOff")
            ui.value = state.value.copy(step = AdasStep.Done, action = saved, problem = AdasProblem.None)
            return
        }
        val action = if (result.pending) AdasAction.Recover else saved ?: requested
        if (action == null || action == AdasAction.Recover && !result.pending) {
            ui.value = state.value.copy(step = AdasStep.Idle, problem = AdasProblem.None, action = null)
            return
        }
        ui.value = state.value.copy(action = action, step = AdasStep.Preflight, problem = AdasProblem.None,
            progress = 0f, checking = false)
        val token = actual.token
        var sent = false
        try {
            if (action != AdasAction.Recover && saved != null &&
                (prefs.getString("token", null) != token || prefs.getString("catalogue", null) != AdasPackage.HASH))
                throw AdasFailure(AdasProblem.Changed, "Interrupted download has a different target or catalogue")
            authorize(context)
            if (action != AdasAction.Recover && saved == null) call(AdasRequest.Prepare, action, token)
            val file = if (action == AdasAction.Install || action == AdasAction.Update) {
                ui.value = state.value.copy(step = AdasStep.Download)
                val apk = download(context, action, token)
                ui.value = state.value.copy(step = AdasStep.Verify)
                AdasPackage.verify(apk)
                if (AdasPackage.archive(pm, apk).kind != AdasKind.Current)
                    throw AdasFailure(AdasProblem.Verification, "Unexpected ADAS archive identity")
                authorize(context)
                apk
            } else null
            val id = UUID.randomUUID().toString()
            val request = if (action == AdasAction.Recover) AdasRequest.Recover else AdasRequest.Apply
            file?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }.use { fd ->
                check(prefs.edit().putString("action", action.name).putString("apply", id).commit())
                sent = true
                val outcome = call(request, action, token, fd, id)
                ui.value = AdasUi(AdasPackage.installed(pm), action, AdasStep.Done, backup = outcome.backup)
                sent = false
            }
        } finally {
            if (!state.value.pending && (!sent || state.value.step == AdasStep.Error)) clear(context)
        }
    }

    private fun authorize(context: Context) {
        if (GuardRecovery.isUserShutdownActive(context)) throw AdasFailure(AdasProblem.Adb, "Extend was shut down")
        val check = LocalAdbClient.executeAuthorized(context, "echo BYD_EXTEND_ADB_CHECK") { event, details ->
            CameraHelperService.logAdas(context, event, details.contentToString())
        }
        if (!check.ok || check.output.trim() != "BYD_EXTEND_ADB_CHECK")
            throw AdasFailure(AdasProblem.Adb, "ADAS authorization failed: ${check.exitCode} ${check.error}", check.cause)
    }

    private fun clear(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, 0)
        val job = prefs.getLong("job", -1)
        try {
            if (job >= 0) context.getSystemService(DownloadManager::class.java).remove(job)
        } catch (error: Exception) { CameraHelperService.logAdas(context, "download_cleanup_failed", error.stackTraceToString()) }
        try {
            check(prefs.edit().clear().commit()) { "Cannot clear ADAS transfer state" }
        } catch (error: Exception) { CameraHelperService.logAdas(context, "receipt_cleanup_failed", error.stackTraceToString()) }
    }

    private suspend fun download(context: Context, action: AdasAction, token: String): File {
        val prefs = context.getSharedPreferences(PREFS, 0)
        val downloads = context.getSystemService(DownloadManager::class.java)
        val directory = checkNotNull(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS))
        var job = prefs.getLong("job", -1)
        val name = prefs.getString("file", null) ?: "adas-${UUID.randomUUID()}.apk"
        require(Regex("adas-[a-f0-9-]{36}\\.apk").matches(name))
        if (job < 0) {
            if (directory.usableSpace < AdasPackage.SIZE) throw AdasFailure(AdasProblem.Space, "Insufficient space in $directory")
            job = downloads.enqueue(DownloadManager.Request(Uri.parse(AdasPackage.URL))
                .setTitle("BYD Extend — ADAS").setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, name))
            if (!prefs.edit().putLong("job", job).putString("file", name).putString("action", action.name)
                    .putString("token", token).putString("catalogue", AdasPackage.HASH).commit()) {
                val error = IOException("Cannot persist ADAS download $job")
                try { downloads.remove(job) } catch (secondary: Exception) { error.addSuppressed(secondary) }
                throw error
            }
        }
        while (true) {
            if (GuardRecovery.isUserShutdownActive(context)) throw IOException("ADAS download stopped by shutdown")
            downloads.query(DownloadManager.Query().setFilterById(job)).use { cursor ->
                if (cursor == null || !cursor.moveToFirst()) throw IOException("Missing ADAS download $job")
                val size = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                if (size > AdasPackage.SIZE) throw IOException("Oversize ADAS download $job: $size")
                val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                if (status == DownloadManager.STATUS_FAILED)
                    throw IOException("ADAS download $job failed: " + cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)))
                if (status == DownloadManager.STATUS_SUCCESSFUL) return File(directory, name)
                ui.value = state.value.copy(progress = (size.toFloat() / AdasPackage.SIZE).coerceIn(0f, 1f))
            }
            delay(500)
        }
    }

    private fun failed(result: AdasReport): Nothing =
        throw AdasFailure(result.problem, "ADAS helper failed, reference=${result.id}")

    private suspend fun call(request: AdasRequest, action: AdasAction = AdasAction.Install, token: String = "",
                             fd: ParcelFileDescriptor? = null, id: String = UUID.randomUUID().toString()): AdasReport {
        val response = transact(request, id, action, token, fd)
        if (response.id != id) throw AdasFailure(AdasProblem.Changed, "ADAS guard busy: ${response.id}")
        val result = waitFor(response, request != AdasRequest.Inspect)
        if (result.problem != AdasProblem.None) failed(result)
        return result
    }

    private suspend fun waitFor(response: AdasReport, publish: Boolean = true): AdasReport {
        var report = response
        while (report.busy) {
            if (publish) ui.value = state.value.copy(step = report.step)
            delay(if (publish) 250L else 80L)
            report = transact(AdasRequest.Status)
            if (report.id != response.id) throw AdasFailure(AdasProblem.Interrupted, "Lost ADAS operation ${response.id}")
        }
        if (publish) ui.value = state.value.copy(backup = report.backup, pending = report.pending,
            step = if (report.step == AdasStep.Error) AdasStep.Error else state.value.step)
        return report
    }

    private fun transact(request: AdasRequest, id: String = "", action: AdasAction = AdasAction.Install,
                         token: String = "", fd: ParcelFileDescriptor? = null): AdasReport {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            val guard = TurnSignalController.probeGuard()
            if (!guard.healthy()) throw IOException("ADAS guard: ${guard.error}")
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR)
            data.writeString(request.name)
            if (request != AdasRequest.Status) {
                data.writeString(id)
                data.writeString(action.name)
                data.writeString(token)
                fd?.writeToParcel(data, 0)
            }
            if (!guard.binder.transact(TurnSignalShellProtocol.TX_ADAS_PACKAGE, data, reply, 0))
                throw IOException("ADAS transaction rejected")
            reply.readException()
            return AdasReport(requireNotNull(reply.readString()), AdasStep.valueOf(requireNotNull(reply.readString())),
                AdasProblem.valueOf(requireNotNull(reply.readString())), reply.readInt() != 0, reply.readInt() != 0)
        } catch (error: Exception) { throw AdasFailure(AdasProblem.Adb, "ADAS helper $request ref=$id", error) }
        finally { reply.recycle(); data.recycle() }
    }
}
