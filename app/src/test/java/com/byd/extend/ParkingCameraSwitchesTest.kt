package com.byd.extend

import android.app.Application
import com.byd.extend.ui.BydExtendUiAction
import com.byd.extend.ui.CommandId
import com.byd.extend.ui.ParkingView
import com.byd.extend.ui.ProductionUiController
import com.byd.extend.ui.RootTab
import com.byd.extend.ui.ToggleId
import com.byd.extend.ui.ToggleTarget
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ParkingCameraSwitchesTest {
    @Test fun individualAndBulkSwitchesSurviveTabReopen() {
        val activity = Robolectric.buildActivity(CameraProbeActivity::class.java).create()
        try {
            val ui = ReflectionHelpers.getField<ProductionUiController>(activity.get(), "productionUi")
            fun clickSwitch() {
                val view = ui.state.parking.selectedView
                val checked = ui.state.parking.views[view]?.enabled ?: false
                ui.dispatch(BydExtendUiAction.Toggle(ToggleTarget.Parking(ToggleId.ParkingView, view), !checked))
            }
            fun checkSwitches(expected: Set<ParkingView>) {
                for (camera in ParkingView.entries) {
                    val checked = ui.state.parking.views[camera]?.enabled ?: false
                    assertEquals(camera.name, camera in expected, checked)
                }
            }
            fun reopen() {
                ui.dispatch(BydExtendUiAction.Navigate(RootTab.Settings))
                assertEquals(RootTab.Settings, ui.state.activeTab)
                ui.dispatch(BydExtendUiAction.Navigate(RootTab.Parking))
                assertEquals(RootTab.Parking, ui.state.activeTab)
            }

            reopen()
            checkSwitches(emptySet())
            val view = ui.state.parking.selectedView
            clickSwitch()
            checkSwitches(setOf(view))
            reopen()
            checkSwitches(setOf(view))
            clickSwitch()
            checkSwitches(emptySet())

            ui.dispatch(BydExtendUiAction.Run(CommandId.EnableAllParking))
            checkSwitches(ParkingView.entries.toSet())
            reopen()
            checkSwitches(ParkingView.entries.toSet())
            ui.dispatch(BydExtendUiAction.Run(CommandId.DisableAllParking))
            checkSwitches(emptySet())
            reopen()
            checkSwitches(emptySet())
        } finally {
            activity.destroy()
        }
    }
}
