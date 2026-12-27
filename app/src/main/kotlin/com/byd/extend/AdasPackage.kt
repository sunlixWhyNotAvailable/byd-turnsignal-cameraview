package com.byd.extend

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.byd.extend.sr.SrWire
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.PublicKey
import java.security.cert.CertificateFactory
import java.util.Properties
import java.util.zip.ZipFile

internal enum class AdasKind { Missing, Original, Legacy, Compatible, Unknown }
internal enum class AdasAction {
    Install, Update, Restore, Recover, Uninstall;
    val needsRelease get() = this == Install || this == Update
}
internal enum class AdasProblem(val installDetail: Boolean = false) {
    None, Unsupported, Protected, Unknown, Adb, Space, Download, Verification,
    Backup, Changed, Install, Interrupted, NoBackup,
    InstallOption(true), InstallConflict(true), InstallDowngrade(true), InstallRestricted(true),
    InstallInvalid(true), InstallIncompatible(true), ScenePause(true)
}
internal class AdasFailure(val problem: AdasProblem, message: String, cause: Throwable? = null) :
    IOException(message, cause)

internal data class AdasIdentity(
    val kind: AdasKind, val version: Long = 0, val revision: Int = 0,
    val token: String = "", val installedBytes: Long? = null, val versionName: String? = null,
    val system: Boolean = false, val updatedSystem: Boolean = false,
    val user: Int = 0, val sharedUid: Boolean = false, val unknownReason: String? = null
) {
    private val protectionReason get() = when {
        updatedSystem -> "updated_system_app"
        system -> "system_app"
        user != 0 -> "non_owner_user"
        sharedUid -> "shared_uid"
        else -> null
    }
    val protected get() = protectionReason != null
    val blockReason get() = protectionReason ?: unknownReason ?: if (kind == AdasKind.Unknown) "unknown_package" else "none"

    fun inspectionFields(): Array<Any> {
        if (kind == AdasKind.Missing) return arrayOf("stage", "identity", "package_type", kind.name)
        return arrayOf(
            "stage", "identity", "package_type", kind.name, "version_code", version,
            "version_name", versionName.orEmpty(), "revision", revision,
            "system", system, "updated_system_app", updatedSystem, "user", user, "shared_uid", sharedUid,
            "protected", protected, "block_reason", blockReason, "unknown_reason", unknownReason ?: "none"
        )
    }

    // A catalogue update alone never retires a signed renderer speaking our protocol.
    val compatible get() = kind == AdasKind.Compatible
    fun allows(action: AdasAction, backup: Boolean, target: AdasManifest? = null) = !protected && when (action) {
        AdasAction.Install -> kind == AdasKind.Original || kind == AdasKind.Missing
        AdasAction.Update -> (compatible || kind == AdasKind.Legacy) && target != null && revision < target.revision
        AdasAction.Restore -> backup && (compatible || kind == AdasKind.Legacy || kind == AdasKind.Missing)
        AdasAction.Uninstall -> compatible || kind == AdasKind.Legacy
        AdasAction.Recover -> false // journal only
    }
}

/** Installed compatibility is local. The signed catalogue only decides which revision can be installed. */
internal object AdasPackage {
    const val OEM = "efe3ca8ada0d10c655c3df9910ad2ebc121a47d9a6358434eb24074309933efc"
    private const val FLAGS = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_PROVIDERS
    private const val MARKER = "assets/byd-extend-adas.properties"

    fun supported() = Build.VERSION.SDK_INT >= 32 && "arm64-v8a" in Build.SUPPORTED_ABIS

    fun classify(signer: String, extend: String, providers: Boolean, version: Long, revision: Int,
                 protocol: Int): AdasIdentity {
        fun unknown(reason: String) = AdasIdentity(AdasKind.Unknown, version, revision, unknownReason = reason)
        val kind = when {
            signer == OEM -> AdasKind.Original
            signer != extend -> return unknown("unrecognized_signer")
            !providers -> return unknown("required_providers_unavailable")
            version != 103L -> return unknown("unsupported_version")
            revision == 0 -> AdasKind.Legacy
            revision < 0 -> return unknown("invalid_revision")
            protocol != SrWire.VERSION -> return unknown("unsupported_protocol")
            else -> AdasKind.Compatible
        }
        return AdasIdentity(kind, version, revision)
    }

    private fun digest(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    fun hash(file: File): String = hashWhileCopying(file, null)

    fun hashWhileCopying(file: File, copy: java.io.OutputStream?): String {
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(256 * 1024).use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                sha.update(buffer, 0, count)
                copy?.write(buffer, 0, count)
            }
        }
        return digest(sha.digest())
    }

    fun verify(file: File, bytes: Long, expected: String) {
        if (!file.isFile || file.length() != bytes || hash(file) != expected)
            throw AdasFailure(AdasProblem.Verification, "ADAS length/digest mismatch: ${file.name}, bytes=${file.length()}")
    }

    private fun certificate(info: PackageInfo): ByteArray {
        if (Build.VERSION.SDK_INT < 32) throw AdasFailure(AdasProblem.Unsupported, "ADAS requires SDK 32+")
        return info.signingInfo?.apkContentsSigners?.singleOrNull()?.toByteArray()
            ?: throw AdasFailure(AdasProblem.Unknown, "Missing or multiple signers for ${info.packageName}")
    }

    private fun signer(info: PackageInfo) = digest(MessageDigest.getInstance("SHA-256").digest(certificate(info)))

    fun manifestKey(pm: PackageManager): PublicKey {
        val app = pm.getPackageInfo(SrWire.APP, PackageManager.GET_SIGNING_CERTIFICATES)
        return CertificateFactory.getInstance("X.509").generateCertificate(certificate(app).inputStream()).publicKey
    }

    fun archive(pm: PackageManager, file: File): AdasIdentity {
        val info = pm.getPackageArchiveInfo(file.absolutePath, FLAGS)
            ?: throw AdasFailure(AdasProblem.Verification, "PackageManager rejected ${file.name}")
        return identify(pm, info, file)
    }

    fun installed(pm: PackageManager): AdasIdentity {
        val info = try { pm.getPackageInfo(SrWire.SR, FLAGS) }
        catch (_: PackageManager.NameNotFoundException) { return AdasIdentity(AdasKind.Missing) }
        val app = requireNotNull(info.applicationInfo)
        val identity = identify(pm, info, File(app.sourceDir))
        val sizes = (listOf(app.sourceDir) + app.splitSourceDirs.orEmpty()).map { File(it).length() }
        return identity.copy(token = "${app.uid}:${info.lastUpdateTime}:${app.sourceDir}", versionName = info.versionName,
            system = app.flags and ApplicationInfo.FLAG_SYSTEM != 0,
            updatedSystem = app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0,
            user = app.uid / 100000, sharedUid = info.sharedUserId != null,
            installedBytes = sizes.takeIf { parts -> parts.all { it > 0 } }?.sum())
    }

    private fun identify(pm: PackageManager, info: PackageInfo, file: File): AdasIdentity {
        if (Build.VERSION.SDK_INT < 32) throw AdasFailure(AdasProblem.Unsupported, "ADAS requires SDK 32+")
        if (info.packageName != SrWire.SR) throw AdasFailure(AdasProblem.Verification, "Unexpected ADAS package ${info.packageName}")
        val key = signer(info)
        val extend = signer(pm.getPackageInfo(SrWire.APP, PackageManager.GET_SIGNING_CERTIFICATES))
        val authorities = info.providers.orEmpty().filter { it.exported && it.enabled && it.packageName == SrWire.SR }
            .map { it.authority }
        val providers = SrWire.AUTH in authorities && "com.byd.sr.telemetry" in authorities
        val marker = Properties()
        if (key == extend && providers) ZipFile(file).use { zip ->
            zip.getEntry(MARKER)?.let { entry ->
                require(entry.size in 1..256) { "Bad ADAS revision marker size" }
                zip.getInputStream(entry).use { marker.load(it) }
            }
        }
        val revision = marker.getProperty("revision", "0").toInt()
        val protocol = marker.getProperty("protocol", "0").toInt()
        val version = info.longVersionCode
        return classify(key, extend, providers, version, revision, protocol)
    }
}
