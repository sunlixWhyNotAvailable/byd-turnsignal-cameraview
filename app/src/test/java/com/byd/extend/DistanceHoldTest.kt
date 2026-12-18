package com.byd.extend

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DistanceHoldTest {
    private val widget = DistanceWidgetSettings(enabled = true, holdAfterObstacle = true, showDistance = true)
    private val gate = DistanceVisibility()

    private fun input(at: Long, cm: Double = Double.NaN) =
        DistanceFrame(1, at, true, "ready", DoubleArray(8) { if (it == 0) cm else Double.NaN })

    private fun reason(now: Long, cfg: DistanceWidgetSettings = widget, frame: DistanceFrame = input(now),
                       visible: Boolean = true, on: Boolean = true, requested: Boolean = true,
                       app: Boolean = false, error: Boolean = false) =
        gate.hiddenReason(now, cfg, frame.at(now), requested, on, app, error, visible)

    @Test fun onlyAnAlreadyShownObstacleWindowCanHoldAndRepeatedClearFramesDoNotExtendIt() {
        for (seconds in listOf(1, 3, 5)) for (cfg in listOf(widget, widget.selectSr(true),
            widget.copy(target = DistanceTarget.Cluster))) {
            val settings = cfg.copy(holdSeconds = seconds)
            assertEquals("outside_zones", reason(0, settings, visible = false))
            assertNull(reason(20, settings, input(20, 60.0), visible = false))
            assertNull(reason(30, settings, input(30, 101.0)))
            val until = 30L + seconds * 1000L
            assertEquals(until, gate.deadline)
            for (now in 31L until until step 100L) assertNull(reason(now, settings))
            assertNull(reason(until - 1, settings))
            assertEquals(until, gate.deadline)
            assertEquals("outside_zones", reason(until, settings))
            assertEquals(0L, gate.deadline)
        }
    }

    @Test fun newObstacleCancelsExpiryAndClearRemovesMeshAndNumbersImmediately() {
        val mesh = SrDistanceMesh()
        val occupied = input(0, 31.0)
        assertNull(reason(0, frame = occupied))
        assertTrue(mesh.samples(occupied, widget, 0).isNotEmpty())
        val clear = input(80)
        assertNull(reason(80, frame = clear))
        assertEquals(3080L, gate.deadline)
        assertTrue(mesh.samples(clear, widget, 80).isEmpty())
        assertFalse(mesh.active(80))
        assertNull(reason(300, frame = input(300, 0.0)))
        assertEquals(0L, gate.deadline)
        assertNull(reason(450))
        assertEquals(3450L, gate.deadline)
        assertNull(reason(3080))
        assertEquals(3450L, gate.deadline)
    }

    @Test fun lostEligibilityAndExpiredDataBypassTheDeadline() {
        val checks = listOf<() -> String?>(
            { reason(110, on = false) }, { reason(110, requested = false) },
            { reason(110, error = true) }, { reason(110, app = true) },
            { reason(110, widget.copy(enabled = false)) }, { reason(110, widget.toggleVisibility()) },
            { reason(110, widget.copy(holdAfterObstacle = false)) }, { reason(110, visible = false) },
            { reason(110, frame = DistanceFrame.unavailable(1, 110, "error")) },
            { reason(600, frame = input(100)) })
        for (stop in checks) {
            assertNull(reason(100))
            assertEquals(3100L, gate.deadline)
            assertNotNull(stop())
            assertEquals(0L, gate.deadline)
        }
        assertNull(reason(100))
        assertNull(reason(110, widget.withProfile(widget.profile.copy(format = DistanceDisplayFormat.Always))))
        assertEquals(0L, gate.deadline)
    }

    @Test fun radarOnlyClearExpiresEvenWhenNoPacketArrivesAndNewRadarCancelsIt() {
        val sources = DistanceSources()
        val radar = ParkingRadarState()
        radar.begin(0, 1)
        radar.registered(0, 1)
        val fid = 0x99000062.toInt()
        fun radarAt(now: Long, cm: Int): DistanceFrame {
            assertTrue(radar.callback(fid, cm, now, 1))
            sources.radar(radar.snapshot())
            return sources.frame(now)
        }
        sources.adas(input(0, 30.0))
        val clear = radarAt(10, 120)
        assertNull(reason(10, frame = clear))
        assertEquals(3010L, gate.deadline)
        assertFalse(clear.at(500).adasValid)
        assertNull(reason(500, frame = clear))
        assertEquals("outside_zones", reason(3010, frame = clear))
        assertNull(reason(3020, frame = radarAt(3020, 120)))
        assertNull(reason(3060, frame = radarAt(3060, 23)))
        assertEquals(0L, gate.deadline)
    }

    @Test fun oldAndNewPresetsKeepProfilesAndManualVisibility() {
        val defaults = DistanceWidgetSettings()
        val old = JSONObject(defaults.encode())
        old.remove("holdAfterObstacle")
        old.remove("holdSeconds")
        val sr = old.getJSONObject("sr")
        sr.remove("theme")
        sr.remove("background")
        sr.put("strokeDp", 12)
        val loaded = DistanceWidgetSettings.decode(old.toString())
        assertFalse(loaded.holdAfterObstacle)
        assertEquals(3, loaded.holdSeconds)
        assertEquals(SrTheme.Automatic, loaded.sr.theme)
        assertEquals(SrBackground.Dark, loaded.sr.background)
        assertEquals(12, loaded.sr.strokeDp)
        assertEquals(18, defaults.sr.strokeDp)
        sr.put("theme", "unknown").put("background", "unknown").put("strokeDp", 99)
        old.put("holdSeconds", 0)
        assertEquals(1, DistanceWidgetSettings.decode(old.toString()).holdSeconds)
        assertEquals(SrSceneSettings(strokeDp = 24), SrSceneSettings.decode(sr))
        for (mode in SrTheme.entries) for (background in SrBackground.entries) {
            val preset = widget.selectSr(true).copy(tabletScene = SrSceneSettings(theme = mode, background = background, strokeDp = 24),
                holdSeconds = 5, cluster = defaults.cluster.copy(sizePercent = 36))
            val decoded = DistanceWidgetSettings.decode(preset.encode())
            assertEquals(preset, decoded)
            assertEquals(preset.copy(enabled = false, hiddenByButton = true),
                defaults.toggleVisibility().applyPreset(decoded))
        }
    }
}
