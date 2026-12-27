package com.byd.extend

import java.io.File
import java.io.IOException

internal enum class AdasStep {
    Idle, Preflight, Download, Verify, Backup, Snapshot, VerifyBackup, Remove, Install, Restore, Check, Rollback, Done, Error, Cancelled
}

/** All mutating calls are scoped to com.byd.sr. Only the authenticated helper implements this port. */
internal interface AdasDevice {
    fun current(): AdasIdentity
    fun files(): List<File>
    fun inspect(file: File): AdasIdentity
    fun preflight(current: AdasIdentity, action: AdasAction)
    fun pause()
    fun resume()
    fun remove(expected: AdasIdentity)
    fun install(snapshot: AdasStore.Snapshot, replace: Boolean)
}

/** Persist both sides of replacements. Never infer removal from an ADB timeout. */
internal class AdasReplacement(
    private val device: AdasDevice, private val store: AdasStore, private val stage: (AdasStep) -> Unit
) {
    var acceptedExternalRevision: Int? = null
        private set

    fun run(action: AdasAction, expected: AdasIdentity, prepareCandidate: () -> Unit) {
        if (action == AdasAction.Recover) {
            if (!store.interrupted) return
            paused { recover(store.pending(), expected) }
            return
        }
        check(!store.interrupted) { "Previous ADAS transaction not reconciled" }
        stage(AdasStep.Preflight)
        checkIdentity(expected)
        if (!expected.allows(action, store.hasBackup, store.target))
            throw AdasFailure(AdasProblem.Changed, "Invalid $action for $expected")
        if (action == AdasAction.Uninstall) {
            // One Package Manager operation. There is no replacement to roll back or replay.
            paused {
                device.preflight(expected, action)
                checkIdentity(expected)
                stage(AdasStep.Remove)
                device.remove(expected)
                stage(AdasStep.Check)
                checkIdentity(AdasIdentity(AdasKind.Missing))
            }
            return
        }
        device.preflight(expected, action)
        val destination = if (action == AdasAction.Restore) {
            stage(AdasStep.VerifyBackup)
            store.stock().also { requireSnapshot(it) }
        } else {
            stage(AdasStep.Verify)
            prepareCandidate()
            val incoming = AdasStore.Snapshot(AdasStore.INCOMING, listOf(store.staged))
            requireSnapshot(incoming)
            incoming
        }
        val previous = if (expected.kind == AdasKind.Missing) null else {
            stage(if (expected.kind == AdasKind.Original) AdasStep.Backup else AdasStep.Snapshot)
            checkIdentity(expected)
            store.save(device.files(), expected.kind == AdasKind.Original).also { saved ->
                val verified = requireSnapshot(saved)
                if (expected.kind != verified.kind || expected.version != verified.version || expected.revision != verified.revision)
                    throw AdasFailure(AdasProblem.Changed, "ADAS snapshot differs from installed package")
                checkIdentity(expected)
                if (expected.kind == AdasKind.Original) store.rememberOriginal(saved)
            }
        }
        paused {
            val entry = AdasStore.Pending(action, previous?.key.orEmpty(), destination.key)
            device.preflight(expected, action)
            checkIdentity(expected)
            store.begin(entry)
            try {
                if (previous != null && action != AdasAction.Update) {
                    stage(AdasStep.Remove)
                    device.remove(expected)
                    checkIdentity(AdasIdentity(AdasKind.Missing))
                }
                stage(if (action == AdasAction.Restore) AdasStep.Restore else AdasStep.Install)
                device.install(destination, action == AdasAction.Update)
                stage(AdasStep.Check)
                requireInstalled(destination)
                store.finish()
            } catch (primary: Throwable) {
                try { recover(entry) } catch (secondary: Throwable) { primary.addSuppressed(secondary) }
                throw primary
            }
        }
    }

    private fun paused(work: () -> Unit) {
        var failure: Throwable? = null
        try {
            try { device.pause() }
            catch (error: Exception) {
                throw AdasFailure(AdasProblem.ScenePause, "Could not pause SR before ADAS replacement", error)
            }
            work()
        } catch (primary: Throwable) {
            failure = primary
            throw primary
        } finally {
            try { device.resume() } catch (cleanup: Throwable) {
                if (failure == null) throw cleanup else failure.addSuppressed(cleanup)
            }
        }
    }

    private fun checkIdentity(expected: AdasIdentity) {
        val now = device.current()
        if (now != expected) throw AdasFailure(AdasProblem.Changed, "ADAS changed from $expected to $now")
    }

    private fun requireSnapshot(snapshot: AdasStore.Snapshot): AdasIdentity {
        val actual = device.inspect(snapshot.files.first())
        val valid = when {
            snapshot.key == AdasStore.INCOMING -> store.target?.matches(actual) == true
            snapshot.key.startsWith("stock-") -> actual.kind == AdasKind.Original
            else -> actual.compatible || actual.kind == AdasKind.Legacy
        }
        if (!valid) throw AdasFailure(AdasProblem.Verification, "Unexpected ADAS archive $actual for ${snapshot.key}")
        return actual
    }

    private fun requireInstalled(snapshot: AdasStore.Snapshot, hashes: List<String>? = null) {
        val current = device.current()
        val target = requireSnapshot(snapshot)
        if (current.kind != target.kind || current.version != target.version || current.revision != target.revision ||
            !store.matches(snapshot, hashes ?: device.files().map(AdasPackage::hash)))
            throw IOException("Package Manager readback mismatch: expected=$target actual=$current")
    }

    private fun recover(entry: AdasStore.Pending, inspected: AdasIdentity? = null) {
        stage(AdasStep.Rollback)
        val actual = device.current()
        if (inspected != null && actual != inspected)
            throw AdasFailure(AdasProblem.Changed, "ADAS changed before transaction recovery")
        var external = false
        if (actual.kind != AdasKind.Missing) {
            // A late success or a rejected removal/update can already be safe. Never delete
            // an installed package on replay, even if its package name looks familiar.
            val files = device.files()
            val hashes = files.map(AdasPackage::hash)
            val previous = entry.before.takeIf { it.isNotEmpty() }?.let(store::open)
            when {
                previous != null && store.matches(previous, hashes) -> requireInstalled(previous, hashes)
                // Only on a later inspection. A different signed revision may have been installed
                // manually. Never waive the exact byte check for either side of the transaction.
                inspected != null && actual.compatible && !actual.protected &&
                    (entry.incomingRevision != null && actual.revision != entry.incomingRevision ||
                        entry.action == AdasAction.Restore && entry.after.startsWith("stock-") &&
                            requireSnapshot(store.open(entry.after)).kind == AdasKind.Original) &&
                    (previous == null || actual.revision != requireSnapshot(previous).revision) -> {
                    device.preflight(actual, AdasAction.Recover)
                    val archive = device.inspect(files.single())
                    if (!archive.compatible || archive.version != actual.version || archive.revision != actual.revision)
                        throw AdasFailure(AdasProblem.Verification, "External SR archive differs from installed revision")
                    external = true
                }
                entry.after == AdasStore.INCOMING -> store.verifyCompletedInstall(actual, files.singleOrNull(), hashes)
                else -> requireInstalled(store.open(entry.after), hashes)
            }
            checkIdentity(actual)
        } else if (entry.before.isNotEmpty()) {
            val rollback = store.open(entry.before)
            requireSnapshot(rollback)
            checkIdentity(actual)
            device.preflight(actual, AdasAction.Recover)
            device.install(rollback, false)
            requireInstalled(rollback)
        }
        store.finish()
        if (external) acceptedExternalRevision = actual.revision
    }
}
