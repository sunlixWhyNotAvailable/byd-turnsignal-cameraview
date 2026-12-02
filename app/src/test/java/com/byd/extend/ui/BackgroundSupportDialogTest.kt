package com.byd.extend.ui

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import com.byd.extend.R
import java.time.Duration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** Exercises the actual Compose dialogs; no Activity authorization or OEM result is substituted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w1024dp-h480dp-land")
class BackgroundSupportDialogTest {
    @Test fun closingSupportReturnsToUnacknowledgedReminderAcrossRepeatedOpenings() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val actions = mutableListOf<BydExtendUiAction>()
        val reminder = DialogUiState(
            DialogKind.Background, "Background work", "Check background permissions",
            managed = true, confirmLabel = "Open", dismissLabel = "Got it",
        )
        val strings = UiStrings(UiLanguage.English, activity)
        try {
            activity.setContent {
                BydExtendApp(BydExtendUiState(dialog = reminder), actions::add, cameraHost = {})
            }
            settle()
            repeat(3) { attempt ->
                val supportAction = textNode(strings.resource(R.string.background_support_action))
                assertTrue(supportAction.config[SemanticsActions.OnClick].action!!.invoke())
                settle()
                assertTrue(hasTag("support-dialog"))
                assertFalse(hasText(reminder.message))
                assertTrue("Opening support must not acknowledge or advance startup", actions.isEmpty())

                if (attempt == 1) {
                    val dialog = ShadowDialog.getShownDialogs().last { it.isShowing }
                    (dialog as ComponentDialog).onBackPressedDispatcher.onBackPressed()
                } else if (attempt == 2) {
                    val dialog = ShadowDialog.getShownDialogs().last { it.isShowing }
                    val time = SystemClock.uptimeMillis()
                    val outside = MotionEvent.obtain(time, time, MotionEvent.ACTION_OUTSIDE, -10f, -10f, 0)
                    try {
                        assertTrue(dialog.onTouchEvent(outside))
                    } finally {
                        outside.recycle()
                    }
                } else {
                    val close = nodes().single {
                        it.config.getOrNull(SemanticsProperties.TestTag) == "support-close"
                    }
                    assertTrue(close.config[SemanticsActions.OnClick].action!!.invoke())
                }
                settle()
                assertFalse(hasTag("support-dialog"))
                assertTrue(hasText(reminder.message))
                assertTrue("Closing support must retain the reminder", actions.isEmpty())
            }
            assertTrue(textNode("Got it").config[SemanticsActions.OnClick].action!!.invoke())
            assertTrue(actions.single() == BydExtendUiAction.Run(CommandId.DismissDialog))
        } finally {
            controller.pause().stop().destroy()
            settle()
        }
    }

    @Test fun headerSupportStillOpensAndClosesWithoutRuntimeDialogActions() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val actions = mutableListOf<BydExtendUiAction>()
        try {
            controller.get().setContent {
                BydExtendApp(BydExtendUiState(), actions::add, cameraHost = {})
            }
            settle()
            val headerAction = nodes().single {
                it.config.getOrNull(SemanticsProperties.TestTag) == "support-button"
            }
            assertTrue(headerAction.config[SemanticsActions.OnClick].action!!.invoke())
            settle()
            assertTrue(hasTag("support-dialog"))
            val close = nodes().single {
                it.config.getOrNull(SemanticsProperties.TestTag) == "support-close"
            }
            assertTrue(close.config[SemanticsActions.OnClick].action!!.invoke())
            settle()
            assertFalse(hasTag("support-dialog"))
            assertTrue(actions.isEmpty())
        } finally {
            controller.pause().stop().destroy()
            settle()
        }
    }

    private fun settle() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
    }

    private fun hasTag(tag: String) = nodes().any {
        it.config.getOrNull(SemanticsProperties.TestTag) == tag
    }

    private fun hasText(text: String) = nodes().any { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
    }

    private fun textNode(text: String): SemanticsNode = nodes().single { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true &&
            node.config.getOrNull(SemanticsActions.OnClick) != null
    }

    private fun nodes(): List<SemanticsNode> = WindowInspector.getGlobalWindowViews()
        .flatMap { roots(it) }.flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }

    private fun roots(view: View): List<ViewRootForTest> {
        if (view is ViewRootForTest) return listOf(view)
        if (view !is ViewGroup) return emptyList()
        return (0 until view.childCount).flatMap { roots(view.getChildAt(it)) }
    }
}
