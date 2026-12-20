package com.byd.extend

import android.content.pm.PackageManager
import android.os.Process
import com.byd.extend.sr.SrWire
import java.io.File
import java.io.IOException

// With -S and no path Android reads stdin. A trailing "-" is parsed as an option on API 32.
internal fun AdasStore.Snapshot.installArgs(replace: Boolean) = arrayOf(
    if (files.size == 1) "install" else "install-create", if (replace) "-r" else "-R",
    "--user", "0", "-S", files.sumOf { it.length() }.toString()
)

/** Only recognized Package Manager failures reach the UI. The helper keeps the full diagnostic. */
internal fun adasInstallProblem(output: String): AdasProblem {
    val code = Regex("""\bINSTALL_(?:FAILED|PARSE_FAILED)_[A-Z0-9_]+\b""").find(output)?.value
    return when (code) {
        "INSTALL_FAILED_INSUFFICIENT_STORAGE" -> AdasProblem.Space
        "INSTALL_FAILED_UPDATE_INCOMPATIBLE" -> AdasProblem.InstallConflict
        "INSTALL_FAILED_VERSION_DOWNGRADE" -> AdasProblem.InstallDowngrade
        "INSTALL_FAILED_USER_RESTRICTED" -> AdasProblem.InstallRestricted
        "INSTALL_FAILED_INVALID_APK" -> AdasProblem.InstallInvalid
        "INSTALL_FAILED_NO_MATCHING_ABIS", "INSTALL_FAILED_OLDER_SDK",
        "INSTALL_FAILED_NEWER_SDK", "INSTALL_FAILED_MISSING_FEATURE" -> AdasProblem.InstallIncompatible
        else -> when {
            code?.startsWith("INSTALL_PARSE_FAILED_") == true -> AdasProblem.InstallInvalid
            output.contains("IllegalArgumentException: Unknown option ") ||
                output.startsWith("Error: Unknown option ") -> AdasProblem.InstallOption
            else -> AdasProblem.Install
        }
    }
}

/** Runs on the existing helper worker (shell UID 2000), never on the incoming Binder thread. */
internal class AdasDeviceInstaller(
    private val pm: PackageManager, private val root: File,
    private val pauseDistance: (Boolean) -> Unit, private val stopping: () -> Boolean
) : AdasDevice {
    override fun current(): AdasIdentity = AdasPackage.installed(pm)
    override fun inspect(file: File) = AdasPackage.archive(pm, file)
    override fun files(): List<File> {
        val app = pm.getApplicationInfo(SrWire.SR, 0)
        return (listOf(app.sourceDir) + app.splitSourceDirs.orEmpty()).map { path ->
            File(path).also { check(it.isFile && it.canRead()) { "Unreadable installed ADAS APK $path" } }
        }
    }

    override fun preflight(current: AdasIdentity, action: AdasAction) {
        check(!stopping() && Process.myUid() == 2000) { "ADAS requires a running shell helper" }
        if (!AdasPackage.supported()) throw AdasFailure(AdasProblem.Unsupported, "ADAS requires SDK 32+ and arm64-v8a")
        if (current.protected || current.kind == AdasKind.Unknown)
            throw AdasFailure(AdasProblem.Protected, "Protected or unrecognized ADAS: block_reason=${current.blockReason} $current")
        // Removing a package for one user is not sufficient to change a signer.
        val users = command("list", "users")
        val ids = Regex("UserInfo\\{(\\d+):").findAll(users).map { it.groupValues[1].toInt() }.toList()
        if (0 !in ids) throw IOException("Cannot identify Android owner in package user list")
        for (id in ids) {
            val listed = command("list", "packages", "-u", "--user", id.toString(), SrWire.SR)
            if (listed.lineSequence().any { it.trim() == "package:" + SrWire.SR } &&
                (id != 0 || current.kind == AdasKind.Missing)) {
                val reason = if (id != 0) "registered_for_other_user" else "owner_registration_not_visible"
                throw AdasFailure(AdasProblem.Protected, "ADAS listed by pm -u: user=$id block_reason=$reason")
            }
        }
    }

    fun checkSpace(current: AdasIdentity, action: AdasAction, backup: Long, beforeDownload: Boolean) {
        val previous = if (current.kind == AdasKind.Missing) 0L else files().sumOf { it.length() }
        // DownloadManager, shell staging, rollback image and Android install may coexist.
        val incoming = if (action == AdasAction.Restore) 0L else AdasPackage.SIZE
        val needed = previous + incoming * (if (beforeDownload) 2 else 1) +
            maxOf(previous, incoming, backup) + 64L * 1024 * 1024
        if (root.usableSpace < needed) throw AdasFailure(AdasProblem.Space, "ADAS needs $needed bytes, available=${root.usableSpace}")
    }

    override fun pause() = pauseDistance(true)
    override fun resume() = pauseDistance(false)

    override fun remove(expected: AdasIdentity) {
        check(!stopping() && current() == expected && !expected.protected && expected.kind !in
            setOf(AdasKind.Missing, AdasKind.Unknown)) { "ADAS removal target changed" }
        success("uninstall", "--versionCode", expected.version.toString(), SrWire.SR)
    }

    override fun install(snapshot: AdasStore.Snapshot, replace: Boolean) {
        val files = snapshot.files
        val args = snapshot.installArgs(replace)
        if (files.size == 1) {
            success(*args, input = files.single())
            return
        }
        // Split packages must commit as a single PackageInstaller session.
        val response = success(*args)
        val session = Regex("\\[(\\d+)]").find(response)?.groupValues?.get(1)
            ?: throw IOException("Invalid install-create response: $response")
        try {
            files.forEachIndexed { i, file ->
                success("install-write", "-S", file.length().toString(), session,
                    if (i == 0) "base.apk" else "split_$i.apk", "-", input = file)
            }
            success("install-commit", session)
        } catch (primary: Throwable) {
            try { success("install-abandon", session) } catch (secondary: Throwable) { primary.addSuppressed(secondary) }
            throw primary
        }
    }

    private fun success(vararg args: String, input: File? = null): String {
        val output = command(*args, input = input)
        if (!output.startsWith("Success")) {
            val message = "ADAS ${args.first()} rejected: $output"
            if (args.first().startsWith("install")) throw AdasFailure(adasInstallProblem(output), message)
            throw IOException(message)
        }
        return output
    }

    private fun command(vararg args: String, input: File? = null): String {
        val command = ProcessBuilder(listOf("/system/bin/cmd", "package") + args).redirectErrorStream(true)
        if (input != null) command.redirectInput(input)
        val process = command.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        val code = process.waitFor()
        if (code != 0 || output.startsWith("Error") || output.startsWith("Failure")) {
            val detail = if (args.last() == "users")
                output.replace(Regex("UserInfo\\{(\\d+):.*?}"), "UserInfo{$1:<redacted>}") else output
            val message = "ADAS pm ${args.first()} exit=$code: $detail"
            if (args.first().startsWith("install")) throw AdasFailure(adasInstallProblem(detail), message)
            throw IOException(message)
        }
        return output
    }
}
