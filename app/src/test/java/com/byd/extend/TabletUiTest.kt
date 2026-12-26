package com.byd.extend

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import com.byd.extend.ui.tablet.*
import com.byd.extend.ui.*
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config



@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w1024dp-h600dp-land")
class TabletUiTest {
    private fun hasText(label: String) = nodes().any { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
    }

    @Test fun changingModeInOpenTabUpdatesTheActivationCallback() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        setAccessState("ready", false)
        TabletAccess.initialize(app)
        awaitStorage()
        setAccessState("pin", "0012")
        TabletAccess.configure(false, 3)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val s = TabletAccess.strings()
        try {
            controller.get().setContent { TabletAccessScreen(palette(UiTheme.Dark), s) }
            settle()
            click(s.resource(R.string.tablet_risky))
            settle()
            click(s.resource(R.string.tablet_start))
            settle()
            val code = TabletAccess.prompt.code
            assertNotNull("The current timed mode must prepare a recovery code", code)
            assertTrue(hasText(code!!))
            click(s.resource(R.string.cancel))
            settle()
            click(s.resource(R.string.tablet_safe))
            settle()
            click(s.resource(R.string.tablet_start))
            settle()
            // No service is connected: assert the real refusal instead of inventing a successful lock.
            assertNull(TabletAccess.prompt.code)
            assertNull(TabletAccess.session)
        } finally { controller.pause().stop().destroy(); settle() }
    }

    @Test fun panoramaKeepsTheStatusStripAndDoesNotWarnForTemporaryInsetsOwnership() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        setAccessState("ready", false)
        TabletAccess.initialize(app)
        awaitStorage()
        val service = Robolectric.buildService(WeatherRefreshAccessibilityService::class.java).get()
        val lock = TabletSession.start(System.currentTimeMillis(), null, null)
        setAccessState("session", lock)
        val windows = TabletWindows(app)
        val property = Class.forName("android.os.SystemProperties")
        val previous = property.getMethod("get", String::class.java).invoke(null, OemCameraVisibilityRuntime.STARTUP_PROPERTY)
        val setProperty = property.getMethod("set", String::class.java, String::class.java)
        setProperty.invoke(null, OemCameraVisibilityRuntime.STARTUP_PROPERTY, "1")
        try {
            windows.show(service, lock, { _, _ -> false }) { fail("Cover creation failed") }
            settle()
            assertSame(lock, TabletAccess.session)
            val dialog = TabletWindows::class.java.getDeclaredField("cover").apply { isAccessible = true }
                .get(windows) as androidx.activity.ComponentDialog
            val decor = dialog.window!!.decorView
            val stripField = TabletStatusStrip::class.java.getDeclaredField("strip").apply { isAccessible = true }
            val strip = stripField.get(service.tabletStrip) as View
            assertNotNull(strip.parent)
            assertEquals(0f, dialog.window!!.attributes.alpha, 0f)
            val insets = android.view.WindowInsets.Builder()
                .setInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars(), android.graphics.Insets.of(0, 84, 0, 0))
                .build()
            decor.dispatchApplyWindowInsets(insets)
            settle()
            decor.dispatchApplyWindowInsets(android.view.WindowInsets.Builder().build())
            settle()
            assertSame(strip, stripField.get(service.tabletStrip))
            assertNotNull(strip.parent)
            assertEquals(84, strip.layoutParams.height)
            fun pano(shown: Boolean) {
                app.sendBroadcast(android.content.Intent(OemCameraVisibilityRuntime.ACTION_PANO)
                    .putExtra(OemCameraVisibilityRuntime.EXTRA_PANO_STATE, if (shown) 1 else 0))
                settle()
            }
            pano(false)
            pano(true)
            assertSame(strip, stripField.get(service.tabletStrip))
            assertNotNull(strip.parent)
            assertEquals(0f, dialog.window!!.attributes.alpha, 0f)
            assertTrue(dialog.window!!.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
            pano(false)
            assertSame(strip, stripField.get(service.tabletStrip))
            assertEquals(1f, dialog.window!!.attributes.alpha, 0f)
            for ((field, value) in listOf("covered" to true, "controlsBars" to false))
                TabletWindows::class.java.getDeclaredField(field).apply { isAccessible = true }.set(windows, value)
            org.robolectric.shadows.ShadowToast.reset()
            val check = TabletWindows::class.java.getDeclaredMethod("checkShade").apply { isAccessible = true }
            check.invoke(windows)
            assertEquals(0, org.robolectric.shadows.ShadowToast.shownToastCount())
            TabletWindows::class.java.getDeclaredField("covered").apply { isAccessible = true }.set(windows, false)
            check.invoke(windows)
            assertEquals(TabletAccess.strings().resource(R.string.tablet_shade_warning),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        } finally {
            windows.dismiss()
            setProperty.invoke(null, OemCameraVisibilityRuntime.STARTUP_PROPERTY, previous)
            setAccessState("session", null)
            settle()
            assertNull(TabletStatusStrip::class.java.getDeclaredField("strip").apply { isAccessible = true }.get(service.tabletStrip))
        }
    }

    @Test fun openShadeIsClosedOnlyDuringTheLockAndWarnsWhenItStays() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        setAccessState("ready", false)
        TabletAccess.initialize(app)
        awaitStorage()
        val service = Robolectric.buildService(WeatherRefreshAccessibilityService::class.java).get()
        val lock = TabletSession.start(System.currentTimeMillis(), null, null)
        setAccessState("session", lock)
        val windows = TabletWindows(app)
        val toasts = { org.robolectric.shadows.ShadowToast.shownToastCount() }
        fun shade(visible: Boolean) =
            android.provider.Settings.System.putInt(app.contentResolver, "expand_view_visible", if (visible) 1 else 0)
        fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        val journal = java.io.File(app.getExternalFilesDir(null), "captures/" + AvasRecoveryJournal.FILE_NAME)
        fun attempts() = journal.readLines().map { org.json.JSONObject(it) }
            .filter { it.optString("stage") == "tablet_shade_close" }.map { it.getLong("uptime_ms") }
        try {
            shade(true)
            pass(50) // Already open before registration, with no further change notification.
            windows.show(service, lock, { _, _ -> false }) { fail("Cover creation failed") }
            settle()
            org.robolectric.shadows.ShadowToast.reset()
            assertEquals(1, attempts().size)
            pass(500)
            assertEquals(500L, attempts()[1] - attempts()[0])
            shade(false)
            pass(600)
            assertEquals(2, attempts().size)
            // Closed after the first or second request, then opened again: every opening starts over.
            repeat(4) {
                shade(true)
                pass(600)
                shade(false)
                pass(100)
            }
            pass(3_000)
            assertEquals(0, toasts())
            val previous = attempts().size
            shade(true)
            pass(4_000)
            val uri = android.provider.Settings.System.getUriFor("expand_view_visible")
            app.contentResolver.notifyChange(uri, null)
            pass(3_999)
            assertEquals(0, toasts())
            assertEquals(16, attempts().size - previous)
            pass(1)
            assertEquals(1, toasts())
            assertEquals(TabletAccess.strings().resource(R.string.tablet_shade_warning),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
            app.contentResolver.notifyChange(uri, null)
            pass(600)
            assertEquals(16, attempts().size - previous)
            shade(false)
            pass(50)
            shade(true)
            pass(100)
            assertEquals(17, attempts().size - previous)
            windows.dismiss()
            pass(8_500)
            shade(false)
            pass(50)
            shade(true)
            pass(8_500)
            assertEquals(17, attempts().size - previous)
            assertEquals(1, toasts())
            windows.show(service, lock, { _, _ -> false }) { fail("Cover restoration failed") }
            settle()
            assertEquals(18, attempts().size - previous)
        } finally {
            windows.dismiss()
            shade(false)
            setAccessState("session", null)
            settle()
        }
    }

    private fun setAccessState(name: String, value: Any?) {
        val field = TabletAccess::class.java.getDeclaredField(name + "$" + "delegate").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(null) as androidx.compose.runtime.MutableState<Any?>).value = value
    }

    private fun awaitStorage() {
        repeat(50) {
            settle()
            if (TabletAccess.ready) return
            Thread.sleep(10)
        }
        assertTrue("Initial storage read must finish before arranging a lock", TabletAccess.ready)
    }

    @Test fun stripLeftAttachedAfterRemovalFailureBecomesInvisibleAndPassesTouches() {
        val strip = View(org.robolectric.RuntimeEnvironment.getApplication())
        val previous = android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        strip.layoutParams = android.view.WindowManager.LayoutParams().apply { flags = previous }
        val inactive = TabletStatusStrip.deactivate(strip)
        assertEquals(View.GONE, strip.visibility)
        assertEquals(0f, inactive.alpha, 0f)
        assertEquals(previous or android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, inactive.flags)
    }

    @Test fun floatingWidgetKeepsSetupInSecureOverlayAndCanReopenAfterCancel() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        TabletAccess.initialize(app)
        val s = TabletAccess.strings()
        val params = android.view.WindowManager.LayoutParams(1, 1,
            android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, 0, android.graphics.PixelFormat.TRANSLUCENT)
        val widget = TabletLockWidget(app, app.getSystemService(android.view.WindowManager::class.java), params)
        try {
            widget.show(1024f, 600f, s)
            settle()
            val circle = WindowInspector.getGlobalWindowViews().filterIsInstance<RecordingModeCircle>().single()
            repeat(2) { step ->
                circle.performClick()
                settle()
                assertTrue(hasText(s.resource(R.string.tablet_confirm_setup)))
                val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
                val flags = dialog.window!!.attributes
                assertEquals(android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags.type)
                assertTrue(flags.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
                if (step == 0) click(s.resource(R.string.tablet_no)) else {
                    click(s.resource(R.string.tablet_yes))
                    settle()
                    assertTrue(hasText(s.resource(R.string.tablet_pin)))
                    click(s.resource(R.string.cancel))
                }
                settle()
                assertFalse(TabletAccess.prompt.widget)
                assertNull(shadowOf(app).nextStartedActivity)
            }
        } finally { widget.hide(); settle() }
    }

    @Test fun setupShowsConfirmationAndAllowsOnlyTheMatchingPin() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val strings = UiStrings(UiLanguage.English, activity)
        val setup = PinSetup()
        var saved = ""
        try {
            activity.setContent { PinSetupDialog(setup, palette(UiTheme.Dark), strings, setup::cancel) { saved = it } }
            settle()
            for (digits in listOf("0012", "0013", "0012")) {
                assertEquals("", saved)
                digits.forEach { click(it.toString()); settle() }
                click(strings.resource(android.R.string.ok))
                settle()
                if (saved.isEmpty()) assertTrue(hasText(strings.resource(R.string.tablet_repeat)))
            }
            assertEquals("0012", saved)
        } finally { controller.pause().stop().destroy(); settle() }
    }

    @Test fun pausedPinStillAllowsRecoveryAndInactivityRemovesTheKeypad() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val strings = UiStrings(UiLanguage.English, activity)
        val lock = TabletSession.start(System.currentTimeMillis(), 3, "00123456")
        repeat(5) { lock.verify("1234", "1235", false, System.currentTimeMillis()) }
        val art = TabletWallpaperState(activity, activity.getSharedPreferences("tablet_access", 0))
        try {
            activity.setContent { TabletLockScreen(lock, art, palette(UiTheme.Dark), strings) { digits, recovery ->
                lock.verify(digits, "1235", recovery, System.currentTimeMillis())
            } }
            settle()
            click(strings.resource(R.string.tablet_unlock))
            settle()
            click(strings.resource(R.string.tablet_forgot))
            settle()
            assertTrue(hasText(strings.resource(R.string.tablet_recovery)))
            click("2")
            settle()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
            settle()
            assertFalse(hasText(strings.resource(R.string.tablet_recovery)))
            assertTrue(hasText(strings.resource(R.string.tablet_unlock)))
            assertEquals(5, lock.attempts.failures)
        } finally { controller.pause().stop().destroy(); settle() }
    }

    @Test fun recoveryDraftSurvivesBackgroundAndFreshActivityUntilExplicitCancel() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        TabletAccess.initialize(app)
        val strings = UiStrings(UiLanguage.English, app)
        TabletAccess.prompt.prepare("0012")
        val code = TabletAccess.prompt.code!!
        repeat(2) { index ->
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            val activity = controller.get()
            try {
                activity.setContent { TabletAccessScreen(palette(UiTheme.Dark), strings) }
                settle()
                assertTrue(hasText(code))
                controller.pause().stop()
                settle()
                assertFalse(hasText(code))
                controller.restart().start().resume().visible()
                settle()
                assertTrue(hasText(code))
                if (index == 1) {
                    click(strings.resource(R.string.cancel))
                    settle()
                    assertNull(TabletAccess.prompt.code)
                    assertFalse(hasText(code))
                }
            } finally { controller.pause().stop().destroy(); settle() }
        }
    }

    @Test fun fourLanguagesHaveTranslatedStringsAndFormatArguments() {
        val labels = UiLanguage.entries.map { language ->
            val strings = UiStrings(language, org.robolectric.RuntimeEnvironment.getApplication())
            assertTrue(strings.resource(R.string.tablet_pin_attempts, 5, "30").contains("30"))
            assertTrue(strings.resource(R.string.tablet_confirm_timed, 23).contains("23"))
            strings.resource(R.string.tablet_title)
        }
        assertEquals(4, labels.toSet().size)
    }

    private fun click(label: String) {
        val node = nodes().single { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true &&
            it.config.getOrNull(SemanticsActions.OnClick) != null }
        assertTrue(node.config[SemanticsActions.OnClick].action!!.invoke())
    }
    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
    private fun nodes() = WindowInspector.getGlobalWindowViews().flatMap { roots(it) }
        .flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }
    private fun roots(view: View): List<ViewRootForTest> {
        if (view is ViewRootForTest) return listOf(view)
        if (view !is ViewGroup) return emptyList()
        return (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
    }
}
