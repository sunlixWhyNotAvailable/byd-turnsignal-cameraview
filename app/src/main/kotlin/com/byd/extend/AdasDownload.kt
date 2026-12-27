package com.byd.extend

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.IOException
import java.util.UUID

/** The downloaded bytes outlive a failed Apply. Only a pending action authorizes automatic handoff. */
internal class AdasDownload(
    private val context: Context, private val ui: MutableStateFlow<AdasUi>
) {
    private val prefs = context.getSharedPreferences(PREFS, 0)
    private val manager get() = context.getSystemService(DownloadManager::class.java)
    private val job get() = prefs.getLong("job", -1)
    private val directory get() = checkNotNull(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS))
    private val cancelled get() = prefs.getBoolean("cancelled", false)
    private val digest get() = prefs.getString("catalogue", null)
    private val file: File? get() = prefs.getString("file", null)?.let {
        require(Regex("adas-[a-f0-9-]{36}\\.apk").matches(it))
        File(directory, it)
    }

    val cached get() = prefs.getBoolean("verified", false) && file?.length() == prefs.getLong("bytes", -1)
    val cachedDigest get() = if (cached) digest else null
    fun active(target: AdasManifest) = job >= 0 && digest == target.digest && !cancelled &&
        (!prefs.getBoolean("verified", false) || file?.length() == target.bytes)
    fun ownsCompletion(id: Long) = id >= 0 && id == job && prefs.contains("action") && !prefs.contains("apply") && !cancelled

    fun resumeTarget(): AdasManifest {
        val pm = context.packageManager
        val saved = prefs.getString("manifest", null)
        // Pre-manifest jobs only retained the SHA-256. Never migrate consent to a different file.
        val target = if (saved != null) AdasManifest.verify(saved, AdasPackage.manifestKey(pm))
            else AdasManifest.fetch(pm)
        if (target.digest != digest)
            throw AdasFailure(AdasProblem.Changed, "Different signed ADAS release for job=$job")
        return target
    }

    // Only the brief handoff from Download to Verify races the UI. No disk I/O or Binder call under this lock.
    fun cancel() = synchronized(ui) {
        if (ui.value.step == AdasStep.Download && !cancelled) {
            prefs.edit().putBoolean("cancelled", true).apply()
            ui.value = ui.value.copy(cancelling = true)
        }
    }

    // Called on the service runtime thread. An active enqueue also checks the shutdown
    // flag after persisting its ID, before its first DownloadManager query.
    fun cancelOnShutdown(): Boolean {
        val id = synchronized(ui) {
            if (prefs.contains("apply") || prefs.getBoolean("verified", false) ||
                ui.value.step == AdasStep.Verify) return false
            val current = job
            if (current < 0 && ui.value.step != AdasStep.Download) return false
            prefs.edit().putBoolean("cancelled", true).apply()
            ui.value = ui.value.copy(cancelling = true)
            current
        }
        // Flush the cancellation before the service exits, outside the UI lock.
        if (!prefs.edit().commit()) log("receipt_cleanup_failed", "Cannot persist cancellation of job=$id")
        if (id >= 0) try { manager.remove(id) }
        catch (error: Exception) { log("download_stop_failed", "job=$id ${error.stackTraceToString()}") }
        return true
    }

    fun consumeCancellation(): Boolean {
        if (!cancelled) return false
        discard("cancelled")
        ui.value = ui.value.copy(step = AdasStep.Cancelled, action = null, problem = AdasProblem.None,
            progress = 0f, cancelling = false, cachedDigest = null)
        return true
    }

    fun forgetAction() {
        if (!prefs.edit().remove("action").remove("apply").remove("token").commit())
            log("receipt_cleanup_failed", "Cannot forget ADAS operation")
    }

    fun finish(action: AdasAction?, installed: AdasIdentity) {
        if (action == AdasAction.Uninstall) {
            forgetAction()
            if (installed.kind != AdasKind.Missing)
                throw AdasFailure(AdasProblem.Changed, "ADAS still visible after uninstall: ${installed.kind} r${installed.revision}")
            return
        }
        if (action == AdasAction.Recover && !installed.compatible) forgetAction()
        else discard("applied")
    }

    fun discard(reason: String) {
        val id = job
        try {
            if (id >= 0) manager.remove(id)
            file?.let { if (it.exists() && !it.delete()) throw IOException("Cannot remove ADAS file ${it.name}") }
            log("download_$reason", "job=$id")
        } catch (error: Exception) {
            log("download_cleanup_failed", "job=$id reason=$reason ${error.stackTraceToString()}")
            if (cancelled) return // Keep the ID and reject late completion until cleanup succeeds.
        }
        if (!prefs.edit().clear().commit()) log("receipt_cleanup_failed", "Cannot clear ADAS transfer state")
        ui.value = ui.value.copy(cachedDigest = null)
    }

    suspend fun acquire(action: AdasAction, token: String, target: AdasManifest): File? {
        if (consumeCancellation()) return null
        val bytes = target.bytes
        if (job >= 0 && !active(target)) discard("obsolete_or_missing")
        val receipt = prefs.edit().putString("action", action.name).putString("token", token)
            .putString("catalogue", target.digest).putString("manifest", target.document).putLong("bytes", bytes)
        if (job < 0) {
            if (directory.usableSpace < bytes)
                throw AdasFailure(AdasProblem.Space, "Insufficient space in $directory")
            ui.value = ui.value.copy(step = AdasStep.Download)
            if (GuardRecovery.isUserShutdownActive(context)) cancel()
            if (consumeCancellation()) return null
            val name = "adas-${UUID.randomUUID()}.apk"
            val id = manager.enqueue(DownloadManager.Request(Uri.parse(target.url))
                .setTitle("BYD Extend — ADAS").setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, name))
            if (!receipt.putLong("job", id).putString("file", name).commit()) {
                discard("untracked")
                throw IOException("Cannot persist ADAS download $id")
            }
            log("download_started", "job=$id action=$action revision=${target.revision} bytes=$bytes")
        } else {
            check(receipt.commit())
        }
        val apk = checkNotNull(file)
        if (!cached) {
            ui.value = ui.value.copy(step = AdasStep.Download)
            val id = job
            while (!cancelled) {
                if (GuardRecovery.isUserShutdownActive(context)) {
                    cancel()
                    break
                }
                val done = manager.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
                    if (cancelled) return@use true
                    if (cursor == null || !cursor.moveToFirst()) {
                        if (apk.length() == bytes) return@use true
                        discard("missing")
                        throw IOException("Missing ADAS download $id")
                    }
                    val size = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    if (status == DownloadManager.STATUS_FAILED || size > bytes) {
                        val reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                        discard("failed")
                        throw IOException("ADAS download $id status=$status reason=$reason bytes=$size")
                    }
                    synchronized(ui) {
                        ui.value = ui.value.copy(progress = (size.toFloat() / bytes).coerceIn(0f, 1f))
                    }
                    status == DownloadManager.STATUS_SUCCESSFUL
                }
                if (done) break
                delay(500)
            }
            if (GuardRecovery.isUserShutdownActive(context)) cancel()
        } else log("download_reused", "job=$job")
        synchronized(ui) {
            if (!cancelled) ui.value = ui.value.copy(step = AdasStep.Verify)
        }
        if (consumeCancellation()) return null
        try {
            AdasPackage.verify(apk, bytes, target.digest)
        } catch (error: AdasFailure) {
            if (error.problem == AdasProblem.Verification) discard("invalid")
            throw error
        }
        check(prefs.edit().putBoolean("verified", true).commit())
        ui.value = ui.value.copy(cachedDigest = target.digest)
        log("download_verified", "job=$job bytes=${apk.length()}")
        return apk
    }

    private fun log(stage: String, detail: String) = CameraHelperService.logAdas(context, stage, detail)

    companion object { const val PREFS = "adas_package" }
}
