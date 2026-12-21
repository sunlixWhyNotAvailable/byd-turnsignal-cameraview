package com.byd.extend

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

/** Under the helper's private shell directory, separate from Extend settings and export cleanup. */
internal class AdasStore(private val root: File, val target: AdasManifest? = null) {
    data class Snapshot(val key: String, val files: List<File>)
    data class Pending(val action: AdasAction, val before: String, val after: String,
                       val incomingRevision: Int? = null)
    private val original = File(root, "original")
    private val journal = File(root, "pending")
    val staged = File(root, "incoming.apk")
    val interrupted get() = journal.exists()
    val hasBackup get() = original.isFile

    private fun atomic(destination: File, write: (FileOutputStream) -> Unit) {
        val temp = File.createTempFile("write-", ".part", root)
        try {
            FileOutputStream(temp).use { out -> write(out); out.fd.sync() }
            Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
        } catch (error: Throwable) {
            try { Files.deleteIfExists(temp.toPath()) } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            throw error
        }
    }

    fun stage(input: InputStream) {
        val release = checkNotNull(target)
        atomic(staged) { out ->
            val buf = ByteArray(256 * 1024)
            var copied = 0L
            while (true) {
                val count = input.read(buf)
                if (count == -1) break
                copied += count
                if (copied > release.bytes) throw IOException("Oversized ADAS input")
                out.write(buf, 0, count)
            }
        }
        AdasPackage.verify(staged, release.bytes, release.digest)
    }

    fun save(sources: List<File>, stock: Boolean): Snapshot {
        require(sources.isNotEmpty())
        val prefix = if (stock) "stock-" else "previous-"
        // A reusable backup must fit even when there is no space for another full copy.
        if (root.listFiles()?.any { it.name.startsWith(prefix) && File(it, "0.apk").length() == sources.first().length() } == true) {
            val base = AdasPackage.hash(sources.first())
            if (File(root, prefix + base).isDirectory) {
                val existing = open(prefix + base)
                val checks = listOf(base) + sources.drop(1).map(AdasPackage::hash)
                check(matches(existing, checks)) { "Existing ADAS backup differs from source" }
                return existing
            }
        }
        val temp = Files.createTempDirectory(root.toPath(), "copy-").toFile()
        try {
            val checks = sources.mapIndexed { i, source ->
                val target = File(temp, "$i.apk")
                val bytes = source.length()
                val hash = FileOutputStream(target).use { out ->
                    val result = AdasPackage.hashWhileCopying(source, out)
                    out.fd.sync()
                    result
                }
                AdasPackage.verify(target, bytes, hash)
                hash
            }
            val key = prefix + checks.first()
            val dir = File(root, key)
            FileOutputStream(File(temp, "hashes")).use { out ->
                out.write(checks.joinToString("\n").toByteArray())
                out.fd.sync()
            }
            Files.move(temp.toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return Snapshot(key, sources.indices.map { File(dir, "$it.apk") })
        } catch (error: Throwable) {
            try {
                if (temp.exists() && !temp.deleteRecursively()) throw IOException("Incomplete ADAS snapshot cleanup failed")
            } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            throw error
        }
    }

    fun rememberOriginal(snapshot: Snapshot) {
        require(snapshot.key.startsWith("stock-"))
        atomic(original) { it.write(snapshot.key.toByteArray()) }
    }

    private fun originalKey(): String = original.readText().also { require(it.matches(Regex("stock-[a-f0-9]{64}"))) }
    fun stock(): Snapshot = open(originalKey())

    // Size estimation must not hash the entire backup or stand in for verification in stock().
    fun stockSize(): Long {
        val dir = File(root, originalKey())
        return hashes(dir).indices.sumOf { File(dir, "$it.apk").length() }
    }

    private fun hashes(dir: File): List<String> {
        val hashes = File(dir, "hashes").readLines()
        if (hashes.isEmpty() || !dir.name.endsWith(hashes.first()) ||
            hashes.any { !it.matches(Regex("[a-f0-9]{64}")) } ||
            dir.listFiles()?.count { it.extension == "apk" } != hashes.size)
            throw AdasFailure(AdasProblem.Backup, "Incomplete ADAS snapshot inventory: ${dir.name}")
        return hashes
    }

    fun open(key: String): Snapshot {
        require(key.matches(Regex("(stock|previous)-[a-f0-9]{64}")))
        val dir = File(root, key)
        val hashes = hashes(dir)
        return Snapshot(key, hashes.mapIndexed { i, hash ->
            val file = File(dir, "$i.apk")
            if (!file.isFile || AdasPackage.hash(file) != hash)
                throw AdasFailure(AdasProblem.Backup, "Invalid ADAS snapshot $key split $i")
            file
        })
    }

    fun matches(snapshot: Snapshot, hashes: List<String>): Boolean {
        val expected = if (snapshot.key == INCOMING) listOf(checkNotNull(target).digest)
            else hashes(File(root, snapshot.key))
        return hashes.isNotEmpty() && hashes.size == expected.size && hashes.first() == expected.first() &&
            hashes.drop(1).sorted() == expected.drop(1).sorted()
    }

    fun begin(pending: Pending) {
        check(!interrupted) { "Unresolved ADAS replacement" }
        atomic(journal) { file ->
            Properties().apply {
                setProperty("action", pending.action.name)
                setProperty("before", pending.before)
                setProperty("after", pending.after)
                if (pending.after == INCOMING) {
                    val release = checkNotNull(target)
                    setProperty("revision", release.revision.toString())
                    setProperty("bytes", release.bytes.toString())
                    setProperty("digest", release.digest)
                }
            }.store(file, null)
        }
    }

    fun pending(): Pending {
        val props = Properties().apply { journal.inputStream().use { load(it) } }
        val after = props.getProperty("after")
        val revision = when {
            after != INCOMING -> null
            listOf("revision", "bytes", "digest").none { props.containsKey(it) } -> 1
            else -> props.getProperty("revision")?.toIntOrNull()?.takeIf { it > 0 }
        }
        return Pending(AdasAction.valueOf(props.getProperty("action")), props.getProperty("before"), after, revision)
    }

    // Recovery only checks the installed APK. Never install a file based on journal metadata.
    fun verifyCompletedInstall(actual: AdasIdentity, file: File?, hashes: List<String>) {
        val props = Properties().apply { journal.inputStream().use { load(it) } }
        // r1 was the only catalogue shipped before the journal recorded its target.
        val legacy = listOf("revision", "bytes", "digest").none { props.containsKey(it) }
        val revision = if (legacy) 1 else props.getProperty("revision")?.toIntOrNull()
        val size = if (legacy) 849861537L else props.getProperty("bytes")?.toLongOrNull()
        val expected = if (legacy) "0178dfadbc116c7a51dd37dd01c7fe9f6801f024742a48de35e45aca23db334d"
            else props.getProperty("digest")
        if (file == null || !actual.compatible || actual.revision != revision || file.length() != size ||
            hashes.size != 1 || hashes.single() != expected)
            throw AdasFailure(AdasProblem.Verification, "ADAS recovery readback mismatch for revision=$revision, actual=$actual")
    }

    fun finish() { Files.deleteIfExists(journal.toPath()) }

    fun cleanup() {
        if (interrupted) return
        Files.deleteIfExists(staged.toPath())
        root.listFiles()?.filter {
            it.name.matches(Regex("previous-[0-9a-f]{64}|copy-[0-9]+|write-[0-9]+\\.part"))
        }?.forEach {
            if (Files.isSymbolicLink(it.toPath()) || !it.deleteRecursively())
                throw IOException("Cannot clean ADAS temporary file ${it.name}")
        }
    }

    companion object { const val INCOMING = "incoming" }
}
