package com.byd.extend

import android.app.Application
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class MailConditionsTest {
    @Test fun guideOfferIsFreshOnlyAfterAcknowledgingTheBackgroundReminder() {
        val prefs = org.robolectric.RuntimeEnvironment.getApplication()
            .getSharedPreferences("reminder", Context.MODE_PRIVATE)
        val fresh = InstallationReminder(prefs, InstallationReminder.identity(123, 123))
        assertFalse(fresh.offerGuide())
        fresh.acknowledge()
        assertTrue(fresh.offerGuide())
        fresh.markGuideOffered()
        assertFalse(InstallationReminder(prefs, "123:123").offerGuide())
        prefs.edit().clear().commit()
        val upgrade = InstallationReminder(prefs, "123:456")
        upgrade.acknowledge()
        assertFalse(upgrade.offerGuide())
    }

    @Test fun androidStorePreservesConsentAndPendingDeliveryWithoutExposingItToSettings() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val db = AndroidMailSql(app)
        val store = MailStore(db)
        val id = java.util.UUID.randomUUID().toString()
        store.register(id, "sealed", "binding", "name", "")
        val initial = store.account()!!
        assertFalse(initial.banner)
        assertTrue(initial.news)
        assertTrue(store.registering(initial))
        store.registered(MailServerState(1, true, true, false))
        store.banner(true)
        val letter = MailIncoming("57", 500, "Example", "Body", false)
        assertEquals(1, store.acceptPage(store.account()!!, listOf(letter), "cursor"))
        val restored = MailStore(AndroidMailSql(app))
        assertEquals(listOf("57"), restored.ackIds())
        assertEquals(1, restored.pendingBanner().size)
        assertTrue(restored.setRead(setOf(restored.visible().single().id), true))
        assertTrue(restored.pendingBanner().isEmpty())
        assertTrue(restored.pendingReads().isEmpty())
        restored.acknowledged(listOf("57"))
        assertEquals(listOf("57"), restored.pendingReads())
        restored.consent(false)
        assertTrue(restored.pendingReads().isEmpty())
        assertFalse(restored.firstControl()!!.active)
        assertEquals("Body", restored.visible().single().body)
        assertTrue(app.noBackupFilesDir.resolve("developer-mail.db").isFile)
        assertFalse(app.getSharedPreferences("settings", Context.MODE_PRIVATE).all.values.contains(id))
    }

    @Test fun reverseDefersFromPreparationThroughStopEvenOnReattachAndAcrossDisplays() {
        val gate = MailConditions()
        fun show() = gate.canShow(false, false)
        gate.running = true
        gate.display = true
        assertFalse(show())
        gate.reverseEvent("reverse_camera_state", 0)
        assertTrue(show())
        gate.reverseEvent("reverse_camera_start", 1)
        assertFalse(show())
        assertTrue(gate.exchange)
        gate.reverseEvent("reverse_camera_start", 2)
        gate.reverseEvent("reverse_camera_stopped", 1)
        assertFalse(show())
        gate.reverseEvent("detached", -1)
        gate.reverseEvent("reverse_camera_stopped", 2)
        assertFalse(show())
        gate.reverseEvent("reverse_camera_state", 2)
        assertFalse(show())
        gate.reverseEvent("reverse_camera_stopped", 2)
        assertFalse(gate.canShow(true, false))
        assertFalse(gate.canShow(false, true))
        assertTrue(show())
        gate.display = false
        assertFalse(gate.exchange)
        gate.display = true
        gate.running = false
        assertFalse(gate.exchange)
    }
}
