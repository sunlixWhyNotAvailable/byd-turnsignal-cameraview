package com.byd.extend

import com.byd.extend.DistanceAdasSource.Demand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DistanceDemandTest {
    @Test fun manualHidingAndAppPagesPauseOnlyTheMeasurements() {
        for (format in DistanceDisplayFormat.values()) {
            val widget = DistanceWidgetSettings(enabled = true, format = format)
            val hidden = widget.copy(hiddenByButton = true)
            assertEquals(Demand.LIVE, widget.distanceDemand(true, false, false))
            assertEquals(Demand.PAUSED, hidden.distanceDemand(true, false, false))
            assertEquals(Demand.PAUSED, widget.distanceDemand(true, true, false))
            assertEquals(Demand.LIVE, hidden.distanceDemand(true, true, true))
            assertEquals(Demand.PAUSED, hidden.distanceDemand(true, true, false))
            assertEquals(Demand.OFF, widget.distanceDemand(false, true, true))
            assertEquals(Demand.OFF, hidden.distanceDemand(false, false, false))
        }
    }

    @Test fun editorCanMeasureWithWidgetDisabledAndReleasesOnExit() {
        val disabled = DistanceWidgetSettings(enabled = false)
        assertEquals(Demand.LIVE, disabled.distanceDemand(true, true, true))
        assertEquals(Demand.OFF, disabled.distanceDemand(true, true, false))
        assertEquals(Demand.OFF, disabled.distanceDemand(true, false, true))
    }

    @Test fun noObstacleStillListensForTheNextObject() {
        val widget = DistanceWidgetSettings(enabled = true, tabletSr = true, format = DistanceDisplayFormat.Obstacles)
        assertFalse(widget.visible(true, true, List(8) { null }))
        assertEquals(Demand.LIVE, widget.distanceDemand(true, false, false))
        assertTrue(widget.visible(true, true, List(8) { if (it == 5) 25.0 else null }))
    }
}
