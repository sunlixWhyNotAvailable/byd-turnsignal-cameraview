package com.byd.extend.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import com.byd.extend.remote.CameraViewingDiagnostics

/** Resolved off the UI thread for the lifetime of a single visible task list. */
internal class TaskPackages(context: Context) {
    val own = TaskApp(context.applicationInfo.uid, context.packageName, "BYD Extend", false)
    private val manager = context.packageManager
    private val known = mutableMapOf<Int, List<TaskApp>>()
    private val icons = mutableMapOf<String, ImageBitmap>()

    @Suppress("DEPRECATION")
    @Synchronized
    fun lookup(uid: Int): List<TaskApp> = known.getOrPut(uid) {
        try {
            manager.getPackagesForUid(uid).orEmpty().mapNotNull { pkg ->
                val info = manager.getApplicationInfo(pkg, 0)
                if (info.uid != uid) return@mapNotNull null
                TaskApp(uid, pkg, info.loadLabel(manager).toString(),
                    info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
            }
        } catch (error: Exception) {
            CameraViewingDiagnostics.failure("packages_for_uid_$uid", "task_monitor", error)
            emptyList()
        }
    }

    fun icon(pkg: String): ImageBitmap? = synchronized(icons) {
        icons[pkg] ?: try {
            manager.getApplicationIcon(pkg).toBitmap(64, 64).asImageBitmap().also { icons[pkg] = it }
        } catch (error: Exception) {
            CameraViewingDiagnostics.failure("application_icon_$pkg", "task_monitor", error)
            null
        }
    }
}
