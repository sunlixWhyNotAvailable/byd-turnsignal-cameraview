package com.byd.extend.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Density
import com.byd.extend.DeveloperMailbox
import com.byd.extend.ui.motion.MotionArchiveState
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w1280dp-h720dp-land")
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class GuideScreenTest {
    @Test fun allTopicsHaveRealTargetsAndIndependentDemonstrationState() = tour(UiLanguage.Ukrainian)

    @Test @Config(qualifiers = "w1024dp-h480dp-land")
    fun smallDisplayKeepsTheMainTargetVisible() = tour(UiLanguage.English, compact = true)

    private fun tour(language: UiLanguage, compact: Boolean = false) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        lateinit var root: androidx.compose.ui.platform.ViewRootForTest
        val strings = UiStrings(language, activity)
        val colors = palette(UiTheme.Dark)
        val steps = guideCatalog { strings.resource(it) }
        val archive = MotionArchiveState.get(activity)
        val session = RuntimeUiSession.Session(RuntimeUiSelections.from(BydExtendUiState()))
        val focus = mutableStateOf(GuideFocus(steps.first(), ScrollState(0), ScrollState(0)))
        val missed = mutableListOf<String>()
        try {
            activity.setContent {
                root = androidx.compose.ui.platform.LocalView.current as androidx.compose.ui.platform.ViewRootForTest
                androidx.compose.foundation.layout.Box {
                    GuideBackdrop(focus.value, DeveloperMailbox, strings, colors) { step ->
                        GuideScreen(step, language, UiTheme.Dark, strings, colors, archive, session)
                    }
                    GuideOverlay(GuideTour(steps, steps.indexOf(focus.value.step)), focus.value, strings, colors, {}, {}, {})
                }
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
            steps.forEachIndexed { index, step ->
                val prev = focus.value
                val sameTab = step.tab == prev.step.tab
                val form = if (sameTab && step.category == prev.step.category && step.motionTab == prev.step.motionTab)
                    prev.form else ScrollState(0)
                val current = GuideFocus(step, form, if (sameTab) prev.sidebar else ScrollState(0))
                focus.value = current
                try {
                    val looper = shadowOf(Looper.getMainLooper())
                    looper.idleFor(Duration.ofMillis(350))
                    // Robolectric does not submit the animated scroll to a hardware renderer.
                    root.measureAndLayoutForTest()
                    looper.idleFor(Duration.ofMillis(32))
                } catch (e: Throwable) { throw AssertionError("step ${index+1} ${step.target}", e) }
                val expected = if (compact) listOf(step.target) else current.anchors.filter { it != "section" || step.tab == RootTab.Signals || step.tab == RootTab.Settings }
                if (step.target == "task-table") {
                    val header = current.bounds.getValue(step.target)
                    assertTrue(header.width > activity.resources.displayMetrics.widthPixels / 2)
                    assertEquals(40f * activity.resources.displayMetrics.density, header.height, 1f)
                }
                val missing = expected.filterNot { current.bounds.containsKey(it) }
                if (missing.isNotEmpty()) missed += "${index+1} $missing, form=${form.value}/${form.maxValue} side=${current.sidebar.value} areas=${missing.map { current.full[it] }}"
            }
            assertTrue(missed.joinToString("\n"), missed.isEmpty())
            assertTrue(DeveloperMailbox.letters.isEmpty())
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        }
    }

    @Test fun guideUsesLocalTitlesInAllLanguagesAndOnlyScrollsWhenNecessary() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        UiLanguage.entries.forEach { language ->
            val strings = UiStrings(language, app)
            val steps = guideCatalog { strings.resource(it) }
            assertEquals(132, steps.size)
            assertEquals(3, steps.count { it.target == "profile:profile-enabled" })
            assertEquals(steps.size, steps.distinctBy { it.topicKey }.size)
            assertTrue(steps.all { it.title.isNotBlank() && it.explanation.isNotBlank() })
            assertTrue(steps.matching(steps[16].title).contains(steps[16]))
            assertTrue(GuideTour(listOf(steps.last())).singleTopic)
            assertFalse(GuideFocus(steps[2], ScrollState(0), ScrollState(0)).anchors.contains("section"))
        }
        val view = Rect(0f, 0f, 100f, 200f)
        val a = Rect(0f, 60f, 40f, 100f)
        val b = Rect(0f, 110f, 40f, 210f)
        assertEquals(0f, guideScrollDelta(view, a))
        assertEquals(10f, guideScrollDelta(view, b))
        assertEquals(1, guideFrames(listOf(a, b), Density(1f)).size)
        assertTrue(guidePanelOverlaps(a, listOf(a), null))
        assertFalse(guidePanelOverlaps(a, listOf(b), null))
        assertTrue(guideRightSpace(a, emptyList(), 100) > 0)
    }
}
