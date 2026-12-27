package com.byd.extend

import com.byd.extend.sr.SrWire
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class AdasReplacementTest {
    @get:Rule val temp = TemporaryFolder()

    private val stock = AdasIdentity(AdasKind.Original, 72, token = "stock")
    private val older = AdasIdentity(AdasKind.Legacy, 103, token = "older")
    private val mod = AdasIdentity(AdasKind.Compatible, 103, 2, token = "current")
    private val newer = mod.copy(revision = 3, token = "manual")
    private val absent = AdasIdentity(AdasKind.Missing)
    private val assets by lazy { temp.newFolder("device") }
    private val incoming by lazy { temp.newFile("verified.apk").apply { writeText(mod.token) } }
    private val target by lazy { AdasManifest(mod.revision, incoming.length(), AdasPackage.hash(incoming), "") }
    private val store by lazy { AdasStore(temp.newFolder("guard"), target) }
    private val events = mutableListOf<String>()
    private var helperAvailable = true
    private var failures = 0
    private var current = stock

    @Test fun snapshotCanBeReusedButACorruptCopyIsNeverAccepted() {
        val input = temp.newFile("archive.apk").apply { writeBytes(ByteArray(300000) { it.toByte() }) }
        val saved = store.save(listOf(input), false)
        org.junit.Assert.assertEquals("previous-" + AdasPackage.hash(input), saved.key)
        org.junit.Assert.assertArrayEquals(input.readBytes(), saved.files.single().readBytes())
        org.junit.Assert.assertEquals(saved, store.save(listOf(input), false))
        saved.files.single().writeBytes(ByteArray(300000))
        org.junit.Assert.assertThrows(AdasFailure::class.java) { store.save(listOf(input), false) }
    }

    private fun setup(packageId: AdasIdentity = stock) {
        current = packageId
        if (current == absent) return
        File(assets, "base.apk").writeText(current.token)
        if (current == stock) File(assets, "split.apk").writeText("language")
    }

    private val phone = object : AdasDevice {
        private var prepared: AdasAction? = null
        override fun current() = current
        override fun files() = assets.listFiles()!!.sortedBy { it.name }
        override fun inspect(file: File) = listOf(stock, older, mod, newer).single { it.token == file.readText() }
        override fun preflight(current: AdasIdentity, action: AdasAction) {
            if (!helperAvailable) throw AdasFailure(AdasProblem.Adb, "helper stopped")
            prepared = action
        }
        override fun pause() { events += "pause" }
        override fun resume() { events += "resume" }
        override fun remove(expected: AdasIdentity) {
            assertEquals(expected, current)
            assertEquals(prepared != AdasAction.Uninstall, store.interrupted)
            if (current == stock) assertEquals(2, store.stock().files.size)
            events += "remove"
            files().forEach { it.delete() }
            current = absent
        }
        override fun install(snapshot: AdasStore.Snapshot, replace: Boolean) {
            assertTrue(store.interrupted)
            assertEquals(replace, current != absent)
            events += if (replace) "replace" else "install"
            if (failures > 0) throw IOException("pm failure " + failures--)
            current = inspect(snapshot.files.first())
            snapshot.files.forEachIndexed { index, file ->
                file.copyTo(File(assets, if (index == 0) "base.apk" else "split.apk"), overwrite = true)
            }
        }
    }

    private fun stage() = incoming.inputStream().use(store::stage)
    private fun change(action: AdasAction, prepare: () -> Unit = ::stage) {
        try {
            AdasReplacement(phone, store) { events += it.name }.run(action, current, prepare)
        } finally { store.cleanup() }
    }

    @Test fun classifyBySignerProvidersProtocolAndRevision() {
        fun identify(signature: String = "extend", providers: Boolean = true, version: Long = 103,
                     revision: Int = target.revision, protocol: Int = SrWire.VERSION) =
            AdasPackage.classify(signature, "extend", providers, version, revision, protocol)
        assertEquals(AdasKind.Original, identify(AdasPackage.OEM, false, 72).kind)
        assertEquals(AdasKind.Original, identify(AdasPackage.OEM, false).kind)
        assertEquals(AdasKind.Legacy, identify(revision = 0, protocol = 0).kind)
        assertTrue(target.matches(identify()))
        assertFalse(identify().allows(AdasAction.Update, true, target))
        val r1 = identify(revision = 1)
        assertTrue(AdasUi(installed = r1).ready)
        assertTrue(r1.allows(AdasAction.Update, false, target))
        assertFalse(r1.allows(AdasAction.Update, false))
        assertFalse(target.matches(r1))
        assertFalse(AdasUi(installed = older).ready)
        val newer = identify(revision = target.revision + 1)
        assertTrue(newer.compatible)
        assertFalse(newer.allows(AdasAction.Update, true, target))
        assertFalse(target.matches(newer))
        for ((identity, reason) in listOf(
            identify("third party") to "unrecognized_signer",
            identify(providers = false) to "required_providers_unavailable",
            identify(version = 72) to "unsupported_version",
            identify(revision = -1) to "invalid_revision",
            identify(revision = 1, protocol = 1) to "unsupported_protocol"
        )) {
            assertEquals(AdasKind.Unknown, identity.kind)
            assertEquals(reason, identity.blockReason)
            assertFalse(AdasUi(installed = identity).ready)
            assertFalse(identity.allows(AdasAction.Restore, true))
            assertFalse(identity.allows(AdasAction.Uninstall, true))
        }
        assertTrue(AdasUi(mod).ready)
        assertFalse(AdasUi(mod, pending = true).ready)
        assertFalse(AdasUi(older).ready)
    }

    @Test fun ordinaryJournalExplainsProtectedPackagesWithoutLoggingTheInstallationToken() {
        val file = temp.newFile("helper-service-adas.jsonl")
        val previous = DiagnosticLogPolicy.extended()
        DiagnosticLogPolicy.configure(false)
        val log = AsyncServiceLog({ file }, 0)
        try {
            val cases = listOf(
                stock to "none", stock.copy(system = true) to "system_app",
                stock.copy(updatedSystem = true) to "updated_system_app",
                stock.copy(user = 10) to "non_owner_user", stock.copy(sharedUid = true) to "shared_uid"
            )
            (cases.map { it.first } + listOf(mod, absent)).forEachIndexed { i, identity ->
                log.appendLifecycle("adas_package", i.toLong(), *identity.inspectionFields())
            }
            val done = java.util.concurrent.CountDownLatch(1)
            log.flush(done::countDown)
            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val rows = file.readLines().map { org.json.JSONObject(it) }
            assertEquals(cases.size + 2, rows.size)
            cases.forEachIndexed { i, (identity, reason) ->
                val row = rows[i]
                assertEquals("Original", row.getString("package_type"))
                assertEquals(72L, row.getLong("version_code"))
                assertEquals(reason, row.getString("block_reason"))
                assertEquals(reason == "none", identity.allows(AdasAction.Install, false))
                assertEquals(reason != "none", row.getBoolean("protected"))
                assertEquals(identity.system, row.getBoolean("system"))
                assertEquals(identity.updatedSystem, row.getBoolean("updated_system_app"))
                assertEquals(identity.sharedUid, row.getBoolean("shared_uid"))
                assertEquals(identity.user, row.getInt("user"))
                assertFalse(row.has("token"))
            }
            assertEquals(mod.revision, rows[cases.size].getInt("revision"))
            assertEquals("Missing", rows.last().getString("package_type"))
            assertFalse(rows.last().has("version_code"))
        } finally { log.close(); DiagnosticLogPolicy.configure(previous) }
    }

    @Test fun originalAndSplitsSurviveInstallAndOfflineRestore() {
        setup()
        change(AdasAction.Install)
        assertEquals(mod, current)
        assertTrue(events.indexOf("Verify") < events.indexOf("Backup"))
        assertTrue(events.indexOf("Backup") < events.indexOf("remove"))
        assertEquals("resume", events.last())
        val key = store.stock().key
        change(AdasAction.Restore) { fail("offline restore must not download") }
        assertEquals(stock, current)
        assertEquals(listOf("stock", "language"), phone.files().map { it.readText() })
        assertEquals(key, store.stock().key)
        assertFalse(store.interrupted)
        assertFalse(store.staged.exists())
    }

    @Test fun updateAndCleanInstallDoNotInventOriginal() {
        setup(older)
        change(AdasAction.Update)
        assertEquals(mod, current)
        assertTrue("replace" in events)
        assertFalse("remove" in events)
        assertFalse(store.hasBackup)
        assertFalse(current.allows(AdasAction.Restore, false))
        phone.files().forEach { it.delete() }
        setup(absent)
        change(AdasAction.Install)
        assertEquals(mod, current)
        assertFalse(store.hasBackup)
    }

    @Test fun uninstallDoesNotNeedABackupCatalogueOrStagedApk() {
        for (pkg in listOf(older, mod, newer)) {
            setup(pkg)
            events.clear()
            val offline = AdasStore(temp.newFolder())
            AdasReplacement(phone, offline) { events += it.name }.run(AdasAction.Uninstall, pkg) {
                fail("Uninstall must not prepare an APK")
            }
            assertEquals(absent, current)
            assertEquals(listOf("Preflight", "pause", "Remove", "remove", "Check", "resume"), events)
            assertFalse(offline.hasBackup)
            assertFalse(offline.interrupted)
        }
    }

    @Test fun uninstallKeepsTheStockBackupForExplicitOfflineRestore() {
        setup()
        change(AdasAction.Install)
        val backup = store.stock()
        events.clear()
        change(AdasAction.Uninstall)
        assertEquals(absent, current)
        assertFalse("install" in events)
        assertEquals(backup, store.stock())
        assertTrue(current.allows(AdasAction.Restore, store.hasBackup))
        change(AdasAction.Restore) { fail("Offline restore must not download") }
        assertEquals(stock, current)
        assertEquals(listOf("stock", "language"), phone.files().map { it.readText() })
        assertEquals(1, events.count { it == "remove" })
    }

    @Test fun uninstallRejectsProtectedOriginalMissingAndStaleTargets() {
        for (pkg in listOf(stock, absent, mod.copy(system = true), mod.copy(updatedSystem = true),
            mod.copy(sharedUid = true), mod.copy(user = 10), mod.copy(kind = AdasKind.Unknown))) {
            assertFalse(pkg.allows(AdasAction.Uninstall, true))
            current = pkg
            assertThrows(AdasFailure::class.java) { change(AdasAction.Uninstall) }
        }
        setup(mod)
        val swapped = object : AdasDevice by phone {
            override fun pause() { current = newer }
        }
        assertThrows(AdasFailure::class.java) {
            AdasReplacement(swapped, store) {}.run(AdasAction.Uninstall, mod) {}
        }
        assertEquals(newer, current)
        assertEquals("resume", events.last())
        assertFalse("remove" in events)
    }

    @Test fun uninstallChecksAbsenceAndKeepsThePrimaryFailureWithoutReplaying() {
        setup(mod)
        val unchanged = object : AdasDevice by phone {
            override fun remove(expected: AdasIdentity) { events += "request" }
        }
        val mismatch = assertThrows(AdasFailure::class.java) {
            AdasReplacement(unchanged, store) {}.run(AdasAction.Uninstall, mod) {}
        }
        assertEquals(AdasProblem.Changed, mismatch.problem)
        assertEquals(listOf("pause", "request", "resume"), events)
        val interrupted = object : AdasDevice by phone {
            override fun remove(expected: AdasIdentity) {
                phone.remove(expected)
                throw IOException("lost PM response")
            }
            override fun resume() { throw IOException("resume failed") }
        }
        val error = assertThrows(IOException::class.java) {
            AdasReplacement(interrupted, store) {}.run(AdasAction.Uninstall, mod) {}
        }
        assertEquals("lost PM response", error.message)
        assertEquals("resume failed", error.suppressed.single().message)
        change(AdasAction.Recover)
        assertEquals(absent, current)
        assertEquals(1, events.count { it == "remove" })
    }

    @Test fun failedUpdateNeverDeletesAndKeepsOriginal() {
        setup()
        val backup = store.save(phone.files(), true)
        store.rememberOriginal(backup)
        phone.files().forEach { it.delete() }
        setup(older)
        failures = 1
        assertThrows(IOException::class.java) { change(AdasAction.Update) }
        assertEquals(older, current)
        assertFalse("remove" in events)
        assertFalse(store.interrupted)
        assertEquals(backup, store.stock())
    }

    @Test fun rejectCorruptDownloadsAndChangesBeforeRemoval() {
        setup()
        assertThrows(AdasFailure::class.java) { change(AdasAction.Install) { store.stage("damaged".byteInputStream()) } }
        assertThrows(AdasFailure::class.java) { change(AdasAction.Install) { stage(); helperAvailable = false } }
        helperAvailable = true
        assertThrows(AdasFailure::class.java) {
            change(AdasAction.Install) { stage(); current = stock.copy(token = "new firmware") }
        }
        assertFalse(store.interrupted)
        assertFalse("remove" in events)
    }

    @Test fun corruptSplitPreventsRestoreBeforeRemoval() {
        setup()
        change(AdasAction.Install)
        events.clear()
        store.stock().files.last().writeText("bad split")
        assertThrows(AdasFailure::class.java) { change(AdasAction.Restore) }
        assertEquals(mod, current)
        assertFalse("remove" in events)
    }

    @Test fun truncatedSplitInventoryDoesNotAuthorizeRemoval() {
        setup()
        change(AdasAction.Install)
        events.clear()
        val parts = store.stock().files
        assertEquals(parts.sumOf { it.length() }, store.stockSize())
        val inventory = File(parts.first().parentFile, "hashes")
        inventory.writeText(inventory.readLines().first())
        assertThrows(AdasFailure::class.java) { change(AdasAction.Restore) }
        assertEquals(mod, current)
        assertFalse("remove" in events)
    }

    @Test fun rollbackIsVerifiedAndKeepsPrimaryError() {
        setup()
        failures = 1
        val error = assertThrows(IOException::class.java) { change(AdasAction.Install) }
        assertEquals("pm failure 1", error.message)
        assertEquals(stock, current)
        assertFalse(store.interrupted)
        assertEquals("resume", events.last())
    }

    @Test fun failedRollbackSurvivesRestartAndRecoveryDoesNotRemoveAgain() {
        setup()
        failures = 2
        val error = assertThrows(IOException::class.java) { change(AdasAction.Install) }
        assertEquals("pm failure 2", error.message)
        assertEquals("pm failure 1", error.suppressed.single().message)
        assertEquals(absent, current)
        assertTrue(store.interrupted)
        helperAvailable = false
        assertThrows(AdasFailure::class.java) { change(AdasAction.Recover) }
        assertTrue(store.interrupted)
        helperAvailable = true
        change(AdasAction.Recover)
        assertEquals(stock, current)
        assertFalse(store.interrupted)
        assertEquals(1, events.count { it == "remove" })
    }

    @Test fun interruptedLateSuccessIsAcceptedOnlyOnExactReadback() {
        setup()
        val before = store.save(phone.files(), true)
        stage()
        store.begin(AdasStore.Pending(AdasAction.Install, before.key, AdasStore.INCOMING))
        phone.files().forEach { it.delete() }
        setup(mod)
        phone.files().first().writeText("alien")
        assertThrows(IOException::class.java) { change(AdasAction.Recover) }
        assertTrue(store.interrupted)
        setup(mod)
        change(AdasAction.Recover)
        assertFalse(store.interrupted)
        assertEquals(mod, current)
        assertFalse("remove" in events)
    }

    @Test fun lateSuccessIsCheckedAgainstTheTransactionEvenAfterTheCatalogueChanges() {
        val dir = temp.newFolder("pending-install")
        setup(mod)
        val transaction = AdasStore(dir, target)
        transaction.begin(AdasStore.Pending(AdasAction.Update, "", AdasStore.INCOMING))
        val updated = AdasStore(dir)
        AdasReplacement(phone, updated) {}.run(AdasAction.Recover, current) {}
        assertFalse(updated.interrupted)
        assertEquals(listOf("pause", "resume"), events)
    }

    @Test fun externalRevisionClosesPendingWithoutReplayingInstallOrLosingStock() {
        setup()
        val backup = store.save(phone.files(), true)
        store.rememberOriginal(backup)
        store.begin(AdasStore.Pending(AdasAction.Install, backup.key, AdasStore.INCOMING))
        phone.files().forEach { it.delete() }
        for (foreign in listOf(newer.copy(system = true), newer.copy(kind = AdasKind.Unknown))) {
            setup(foreign)
            assertThrows(AdasFailure::class.java) { change(AdasAction.Recover) }
            assertTrue(store.interrupted)
        }
        setup(newer)
        val changing = object : AdasDevice by phone {
            override fun inspect(file: File): AdasIdentity {
                if (file.parentFile == assets) current = newer.copy(token = "changed")
                return phone.inspect(file)
            }
        }
        assertThrows(AdasFailure::class.java) {
            AdasReplacement(changing, store) {}.run(AdasAction.Recover, newer) {}
        }
        assertTrue(store.interrupted)
        setup(newer)
        val recovery = AdasReplacement(phone, store) {}
        recovery.run(AdasAction.Recover, current) { fail("must remain offline") }
        store.cleanup()
        assertEquals(3, recovery.acceptedExternalRevision)
        assertFalse(store.interrupted)
        assertEquals(backup, store.stock())
        assertEquals(newer, current)
        assertTrue(events.none { it in listOf("remove", "install", "replace") })
    }

    @Test fun pauseFailurePreservesCauseAndResumesBeforeAnyPackageChange() {
        val timeout = java.util.concurrent.TimeoutException("SR pause")
        val stalled = object : AdasDevice by phone {
            override fun pause() { throw timeout }
        }
        for (initial in listOf(absent, older, stock)) {
            setup(initial)
            val error = assertThrows(AdasFailure::class.java) {
                val action = if (initial == older) AdasAction.Update else AdasAction.Install
                AdasReplacement(stalled, store) { events += it.name }.run(action, initial, ::stage)
            }
            assertEquals(AdasProblem.ScenePause, error.problem)
            assertSame(timeout, error.cause)
            assertEquals("resume", events.last())
            assertFalse(store.interrupted)
            assertEquals(initial, current)
            store.cleanup()
        }
        assertTrue(events.none { it in listOf("remove", "install", "replace") })
    }

    @Test fun failedRestorationReturnsTheWorkingModification() {
        setup()
        change(AdasAction.Install)
        failures = 1
        assertThrows(IOException::class.java) { change(AdasAction.Restore) }
        assertEquals(mod, current)
        assertEquals(2, store.stock().files.size)
        assertFalse(store.interrupted)
    }
}
