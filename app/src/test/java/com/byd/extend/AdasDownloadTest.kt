package com.byd.extend

import android.app.DownloadManager
import android.os.Environment
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class AdasDownloadTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences(AdasDownload.PREFS, 0)
    private val downloads get() = shadowOf(context.getSystemService(DownloadManager::class.java))
    private val ui = MutableStateFlow(AdasUi())
    private val digest = java.security.MessageDigest.getInstance("SHA-256").digest("apk".toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val target = AdasManifest(2, 3, digest, "")
    private val transfer get() = AdasDownload(context, ui)
    private fun restarted() = AdasDownload(context, MutableStateFlow(AdasUi()))
    private val id get() = prefs.getLong("job", -1)
    private val apk get() = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
        checkNotNull(prefs.getString("file", null)))

    @Before fun reset() {
        prefs.edit().clear().commit()
        context.getSharedPreferences("settings", 0).edit().remove(GuardRecovery.KEY_USER_SHUTDOWN).commit()
    }

    @Test fun uninstallReceiptRequiresMissingPackageAndCannotBeReplayed() {
        for (kind in listOf(AdasKind.Compatible, AdasKind.Original, AdasKind.Missing)) {
            val action = AdasAction.Uninstall
            prefs.edit().putString("action", action.name).putString("apply", "receipt").commit()
            if (kind == AdasKind.Missing) restarted().finish(action, AdasIdentity(kind))
            else assertEquals(AdasProblem.Changed, assertThrows(AdasFailure::class.java) {
                restarted().finish(action, AdasIdentity(kind))
            }.problem)
            assertFalse(prefs.contains("action"))
            assertFalse(prefs.contains("apply"))
        }
    }

    private fun complete() {
        apk.writeText("apk")
        shadowOf(downloads.getRequest(id)).status = DownloadManager.STATUS_SUCCESSFUL
    }

    @Test fun backgroundCompletionRetainsVerifiedFileButNotConsentAfterFailedApply() = runBlocking {
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            transfer.acquire(AdasAction.Update, "old", target)
        }
        assertEquals(AdasStep.Download, ui.value.step)
        val original = id
        assertTrue(transfer.ownsCompletion(original))
        assertFalse(transfer.ownsCompletion(original + 1))
        complete() // No Activity or dialog is present.
        assertEquals(apk, result.await())
        assertTrue(transfer.cached)
        prefs.edit().putString("apply", "receipt").commit()
        assertFalse(transfer.ownsCompletion(original))
        assertFalse(restarted().cancelOnShutdown())
        assertEquals("receipt", prefs.getString("apply", null))
        transfer.forgetAction()
        assertFalse(transfer.ownsCompletion(original))
        assertFalse(prefs.contains("apply"))
        assertFalse(prefs.contains("action"))
        val retry = restarted()
        assertFalse(retry.cancelOnShutdown())
        val reused = retry.acquire(AdasAction.Update, "old", target)
        assertEquals(original, id)
        assertEquals(1, downloads.requestCount)
        assertEquals(apk, reused)
        assertEquals("apk", reused!!.readText())
        retry.finish(AdasAction.Update, AdasIdentity(AdasKind.Compatible))
        assertFalse(reused.exists())
        assertEquals(0, downloads.requestCount)
    }

    @Test fun cancelWinsAgainstCompletedDownloadBeforeHandoff() = runBlocking {
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            transfer.acquire(AdasAction.Install, "", target)
        }
        complete()
        val file = apk
        val cancelledJob = id
        transfer.cancel()
        assertFalse(transfer.ownsCompletion(cancelledJob))
        assertNull(result.await())
        assertEquals(AdasStep.Cancelled, ui.value.step)
        assertFalse(ui.value.busy)
        assertFalse(file.exists())
        assertFalse(prefs.contains("action"))
        assertEquals(0, downloads.requestCount)
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            transfer.acquire(AdasAction.Install, "", target)
        }
        assertFalse(transfer.ownsCompletion(cancelledJob))
        complete()
        assertEquals(apk, next.await())
        transfer.cancel()
        assertTrue(transfer.cached)
        assertFalse(transfer.cancelOnShutdown())
        assertFalse(transfer.consumeCancellation())
        transfer.discard("applied")
    }

    @Test fun validJobSurvivesRestartAndCorruptBytesCannotBeReused() = runBlocking {
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            transfer.acquire(AdasAction.Install, "", target)
        }
        val original = id
        pending.cancel()
        pending.join()
        complete()
        val restored = restarted()
        assertTrue(restored.ownsCompletion(original))
        val accepted = checkNotNull(restored.acquire(AdasAction.Install, "", target))
        assertEquals(original, id)
        restored.finish(AdasAction.Recover, AdasIdentity(AdasKind.Original))
        assertTrue(restored.cached)
        assertFalse(prefs.contains("action"))
        accepted.writeText("")
        assertFalse(restored.active(target))
        accepted.writeText("bad")
        assertTrue(restored.active(target)) // Same length still requires a fresh digest check.
        try {
            restored.acquire(AdasAction.Install, "", target)
            fail("Modified file passed verification")
        } catch (error: AdasFailure) {
            assertEquals(AdasProblem.Verification, error.problem)
        }
        assertFalse(accepted.exists())
        assertFalse(restored.cached)
        assertEquals(0, downloads.requestCount)
    }

    @Test fun cancelledJobCannotResumeAfterProcessLoss() = runBlocking {
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            transfer.acquire(AdasAction.Update, "old", target)
        }
        transfer.cancel()
        pending.cancel()
        pending.join()
        val restored = restarted()
        assertFalse(restored.ownsCompletion(id))
        assertTrue(restored.consumeCancellation())
        assertFalse(prefs.contains("action"))
        assertEquals(0, downloads.requestCount)
    }

    @Test fun shutdownStopsOnlyOurJobEvenWithoutAnObserver() = runBlocking {
        val manager = context.getSystemService(DownloadManager::class.java)
        val other = manager.enqueue(DownloadManager.Request(android.net.Uri.parse("https://example.org/other")))
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            transfer.acquire(AdasAction.Install, "", target)
        }
        pending.cancel()
        pending.join()
        val own = id
        val partial = apk.apply { writeText("ap") }
        assertTrue(restarted().cancelOnShutdown())
        assertEquals(1, downloads.requestCount)
        assertNotNull(downloads.getRequest(other))
        assertFalse(restarted().ownsCompletion(own))
        assertTrue(restarted().consumeCancellation())
        assertFalse(partial.exists())
        assertFalse(prefs.contains("job"))
        manager.remove(other)
        Unit
    }

    @Test fun shutdownBeforeEnqueueOrAtCompletionCannotAuthorizeApply() = runBlocking {
        val settings = context.getSharedPreferences("settings", 0)
        settings.edit().putBoolean(GuardRecovery.KEY_USER_SHUTDOWN, true).commit()
        assertNull(transfer.acquire(AdasAction.Install, "", target))
        assertEquals(0, downloads.requestCount)
        settings.edit().remove(GuardRecovery.KEY_USER_SHUTDOWN).commit()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            transfer.acquire(AdasAction.Update, "old", target)
        }
        complete()
        val own = id
        assertTrue(transfer.cancelOnShutdown())
        assertFalse(transfer.ownsCompletion(own))
        assertNull(pending.await())
        assertEquals(AdasStep.Cancelled, ui.value.step)
        assertEquals(0, downloads.requestCount)
    }
}
