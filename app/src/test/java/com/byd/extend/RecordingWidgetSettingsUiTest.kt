package com.byd.extend

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.byd.extend.ui.*
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** Real Compose editing and app preferences. Does not emulate helper, permissions or WindowManager replies. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w1024dp-h600dp-land")
class RecordingWidgetSettingsUiTest {
    @Test fun closeAndBackDiscardWhileSaveCommitsTheFocusedDraftAndPreservesPosition() {
        val activityController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = activityController.get()
        val settings = activity.getSharedPreferences("settings", 0)
        settings.edit().clear().putFloat("record_widget_x", .73f)
            .putFloat("record_widget_y", .46f).putBoolean("record_widget_hidden", true).commit()
        val recording = activity.getSharedPreferences(MotionConfig.RECORDING_PREFS, 0)
        recording.edit().clear().putInt(MotionRecordingMode.KEY, MotionRecordingMode.ONCE).commit()
        val strings = UiStrings(UiLanguage.English, activity)
        try {
            activity.setContent { MotionRecordingWidgetSettingsUi(palette(UiTheme.Dark), strings) }
            settle()
            repeat(3) { step ->
                click(strings.resource(R.string.motion_record_widget_appearance))
                settle()
                val field = nodes().single { it.config.getOrNull(SemanticsProperties.ContentDescription)
                    ?.contains(strings.resource(R.string.motion_record_widget_size)) == true &&
                    it.config.getOrNull(SemanticsActions.SetText) != null }
                assertTrue(field.config[SemanticsActions.RequestFocus].action!!.invoke())
                settle()
                assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("80")))
                settle()
                assertEquals(48, RecordingWidgetStore.read(settings).size)
                when (step) {
                    0 -> click(strings.resource(R.string.motion_close))
                    1 -> (ShadowDialog.getShownDialogs().last { it.isShowing } as ComponentDialog)
                        .onBackPressedDispatcher.onBackPressed()
                    else -> click(strings.resource(R.string.calls_save))
                }
                settle()
                assertEquals(if (step == 2) 80 else 48, RecordingWidgetStore.read(settings).size)
                assertEquals(.73f, RecordingWidgetStore.read(settings).x, .0001f)
                assertEquals(.46f, RecordingWidgetStore.read(settings).y, .0001f)
                assertTrue(RecordingWidgetStore.read(settings).hidden)
                assertEquals(MotionRecordingMode.ONCE, MotionRecordingMode.read(recording))
            }
        } finally { activityController.pause().stop().destroy(); settle() }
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
