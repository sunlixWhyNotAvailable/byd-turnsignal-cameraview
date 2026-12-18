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
    private val context: Context, private val ui: MutableStateFlow<AdasUi>,
    private val bytes: Long = AdasPackage.SIZE, private val digest: String = AdasPackage.HASH
) {
    private val prefs = context.getSharedPreferences(PREFS, 0)
    private val manager get() = context.getSystemService(DownloadManager::class.java)
    private val job get() = prefs.getLong("job", -1)
    private val directory get() = checkNotNull(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS))
    private val cancelled get() = prefs.getBoolean("cancelled", false)
    private val sameCatalogue get() = prefs.getString("catalogue", null) == digest
    private val file: File? get() = prefs.getString("file", null)?.let {
        require(Regex("adas-[a-f0-9-]{36}\\.apk").matches(it))
        File(directory, it)
    }

    val cached get() = sameCatalogue && prefs.getBoolean("verified", false) && file?.length() == bytes
    val active get() = job >= 0 && sameCatalogue && !cancelled
    fun ownsCompletion(id: Long) = id >= 0 && id == job && prefs.contains("action") && !prefs.contains("apply") && !cancelled

    // Only the brief handoff from Download to Verify races the UI. No disk I/O or Binder call under this lock.
    fun cancel() = synchronized(ui) {
        if (ui.value.step == AdasStep.Download && !cancelled) {
            prefs.edit().putBoolean("cancelled", true).apply()
            ui.value = ui.value.copy(cancelling = true)
        }
    }

    fun consumeCancellation(): Boolean {
        if (!cancelled) return false
        discard("cancelled")
        ui.value = ui.value.copy(step = AdasStep.Cancelled, action = null, problem = AdasProblem.None,
            progress = 0f, cancelling = false, cached = false)
        return true
    }

    fun forgetAction() {
        if (!prefs.edit().remove("action").remove("apply").remove("token").commit())
            log("receipt_cleanup_failed", "Cannot forget ADAS operation")
    }

    fun finish(action: AdasAction?, installed: AdasIdentity) {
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
        }
        if (!prefs.edit().clear().commit()) log("receipt_cleanup_failed", "Cannot clear ADAS transfer state")
        ui.value = ui.value.copy(cached = false)
    }

    suspend fun acquire(action: AdasAction, token: String): File? {
        if (consumeCancellation()) return null
        if (job >= 0 && (!sameCatalogue || prefs.getBoolean("verified", false) && !cached))
            discard("obsolete_or_missing")
        if (job < 0) {
            if (directory.usableSpace < bytes)
                throw AdasFailure(AdasProblem.Space, "Insufficient space in $directory")
            val name = "adas-${UUID.randomUUID()}.apk"
            val id = manager.enqueue(DownloadManager.Request(Uri.parse(AdasPackage.URL))
                .setTitle("BYD Extend — ADAS").setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, name))
            if (!prefs.edit().putLong("job", id).putString("file", name).putString("action", action.name)
                    .putString("token", token).putString("catalogue", digest).commit()) {
                discard("untracked")
                throw IOException("Cannot persist ADAS download $id")
            }
            log("download_started", "job=$id action=$action")
        } else {
            check(prefs.edit().putString("action", action.name).putString("token", token).commit())
        }
        val apk = checkNotNull(file)
        if (!cached) {
            ui.value = ui.value.copy(step = AdasStep.Download)
            val id = job
            while (!cancelled) {
                if (GuardRecovery.isUserShutdownActive(context)) throw IOException("ADAS shutdown during download $id")
                val done = manager.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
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
        } else log("download_reused", "job=$job")
        synchronized(ui) {
            if (!cancelled) ui.value = ui.value.copy(step = AdasStep.Verify)
        }
        if (consumeCancellation()) return null
        try {
            AdasPackage.verify(apk, bytes, digest)
        } catch (error: AdasFailure) {
            if (error.problem == AdasProblem.Verification) discard("invalid")
            throw error
        }
        check(prefs.edit().putBoolean("verified", true).commit())
        ui.value = ui.value.copy(cached = true)
        log("download_verified", "job=$job bytes=${apk.length()}")
        return apk
    }

    private fun log(stage: String, detail: String) = CameraHelperService.logAdas(context, stage, detail)

    companion object { const val PREFS = "adas_package" }
}
