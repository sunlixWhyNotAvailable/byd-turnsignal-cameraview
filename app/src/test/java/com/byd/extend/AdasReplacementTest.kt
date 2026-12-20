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
    private val mod = AdasIdentity(AdasKind.Current, 103, AdasPackage.REVISION, token = "current")
    private val absent = AdasIdentity(AdasKind.Missing)
    private val assets by lazy { temp.newFolder("device") }
    private val incoming by lazy { temp.newFile("verified.apk").apply { writeText(mod.token) } }
    private val store by lazy { AdasStore(temp.newFolder("guard"), incoming.length(), AdasPackage.hash(incoming)) }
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
        override fun current() = current
        override fun files() = assets.listFiles()!!.sortedBy { it.name }
        override fun inspect(file: File) = listOf(stock, older, mod).single { it.token == file.readText() }
        override fun preflight(current: AdasIdentity, action: AdasAction) {
            if (!helperAvailable) throw AdasFailure(AdasProblem.Adb, "helper stopped")
        }
        override fun pause() { events += "pause" }
        override fun resume() { events += "resume" }
        override fun remove(expected: AdasIdentity) {
            assertEquals(expected, current)
            assertTrue(store.interrupted)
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
        fun kind(signature: String = "extend", providers: Boolean = true, version: Long = 103,
                 revision: Int = AdasPackage.REVISION, protocol: Int = SrWire.VERSION) =
            AdasPackage.classify(signature, "extend", providers, version, revision, protocol)
        assertEquals(AdasKind.Original, kind(AdasPackage.OEM, false, 72))
        assertEquals(AdasKind.Original, kind(AdasPackage.OEM, false))
        assertEquals(AdasKind.Legacy, kind(revision = 0, protocol = 0))
        assertEquals(AdasKind.Current, kind())
        val r1 = AdasIdentity(kind(revision = 1), 103, 1)
        assertTrue(AdasUi(installed = r1).ready)
        assertTrue(r1.allows(AdasAction.Update, false))
        assertFalse(AdasUi(installed = older).ready)
        assertFalse(AdasUi(installed = AdasIdentity(kind(revision = 1, protocol = 1), 103, 1)).ready)
        assertEquals(AdasKind.Newer, kind(revision = AdasPackage.REVISION + 1))
        assertEquals(AdasKind.Unknown, kind("third party"))
        assertEquals(AdasKind.Unknown, kind(providers = false))
        assertEquals(AdasKind.Unknown, kind(protocol = 1))
        assertFalse(AdasIdentity(AdasKind.Newer).allows(AdasAction.Update, true))
        assertFalse(stock.copy(protected = true).allows(AdasAction.Install, true))
        assertFalse(AdasIdentity(AdasKind.Unknown).allows(AdasAction.Restore, true))
        assertTrue(AdasUi(mod).ready)
        assertFalse(AdasUi(mod, pending = true).ready)
        assertFalse(AdasUi(older).ready)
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
        val transaction = AdasStore(dir, incoming.length(), AdasPackage.hash(incoming))
        transaction.begin(AdasStore.Pending(AdasAction.Update, "", AdasStore.INCOMING))
        val updated = AdasStore(dir)
        AdasReplacement(phone, updated) {}.run(AdasAction.Recover, absent) {}
        assertFalse(updated.interrupted)
        assertEquals(listOf("pause", "resume"), events)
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
