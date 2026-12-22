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
