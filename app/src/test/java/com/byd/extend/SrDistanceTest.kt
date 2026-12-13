package com.byd.extend

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SrDistanceTest {
    @Test fun legacyAndFirstSelectionKeepThreeIndependentProfiles() {
        val old = DistanceWidgetSettings(tablet = DistanceWidgetProfile(sizePercent = 22, transparency = 41,
            borderDp = 7, borderColor = 0xff776634.toInt(), x = 17.37f, y = 84f, backgroundPercent = 71))
        val legacy = JSONObject(old.encode()).apply { remove("sr"); remove("tabletSr") }
        val loaded = DistanceWidgetSettings.decode(legacy.toString())
        assertEquals(old, loaded)
        val sr = loaded.selectSr(true)
        assertEquals(old.tablet.copy(sizePercent = 50, backgroundPercent = 100), sr.profile)
        assertEquals(DistanceWidgetFrame(0f, 0f, 1920f, 1080f), sr.sr.scene(1920f, 1080f))
        assertEquals(sr.sr.scene(1920f, 1080f), sr.sr.crop(1920f, 1080f))
        val changed = sr.withProfile(sr.profile.copy(x = 51.1234f, sizePercent = 35))
        val cluster = changed.copy(target = DistanceTarget.Cluster)
        assertFalse(cluster.usesSr)
        assertEquals(old.cluster, cluster.profile)
        val roundTrip = DistanceWidgetSettings.decode(cluster.encode()).copy(target = DistanceTarget.Tablet)
        assertTrue(roundTrip.usesSr)
        assertEquals(changed, roundTrip)
        assertEquals(old.tablet, roundTrip.selectSr(false).profile)
        val diagram = roundTrip.selectSr(false).withProfile(old.tablet.copy(x = 60f))
        assertEquals(changed.profile, diagram.selectSr(true).profile)
        assertTrue(old.copy(enabled = true, hiddenByButton = true).applyPreset(sr).hiddenByButton)
    }

    @Test fun cropAffectsOnlyTheBoundsAndPanDoesNotChangePosition() {
        val sr = DistanceWidgetSettings().selectSr(true)
        val profile = sr.profile.copy(x = 100f, y = 100f)
        val cropped = sr.copy(sr = sr.sr.copy(width = 40, height = 50))
        assertEquals(DistanceWidgetFrame(1536f, 810f, 384f, 270f), cropped.placement(profile, 1920f, 1080f))
        assertEquals(sr.sr.scene(1920f, 1080f), cropped.sr.scene(1920f, 1080f))
        assertEquals(cropped.placement(profile, 1920f, 1080f),
            cropped.copy(sr = cropped.sr.copy(panX = 50, zoom = 170)).placement(profile, 1920f, 1080f))
        for (car in SrCar.entries) for (paint in car.paints) {
            val selected = sr.sr.copy(model = car, paint = paint)
            assertEquals(selected, SrSceneSettings.decode(selected.encode()))
        }
        assertEquals(SrPaint.White, sr.sr.copy(paint = SrPaint.Beige).withModel(SrCar.SK24).paint)
        assertEquals(SrPaint.Original, SrSceneSettings.decode(JSONObject().put("white", false)).paint)
    }

    @Test fun projectedStripsUseTheSameCoverageAndFreshColorsWithRealRadarPriority() {
        val time = 1500L
        val settings = DistanceWidgetSettings(showDistance = true).selectSr(true)
        val radar = ParkingRadarState().apply {
            begin(0, 1); registered(0, 1); callback(0x99000062.toInt(), 65, time, 1)
        }
        val sources = DistanceSources().apply {
            adas(DistanceFrame(5, time, true, "ready", DoubleArray(8) { 81.0 }))
            radar(radar.snapshot())
        }
        val mesh = SrDistanceMesh()
        val frame = sources.frame(time)
        val strip = mesh.samples(frame, settings, time).toList().chunked(6)
        assertEquals(8, strip.count { it[5] >= 2f })
        assertTrue(strip.any { it[5] == 67f })
        assertTrue(strip.any { it[5] == 83f })
        val label = strip.first { it[5] == 67f }
        assertEquals(0.65f, label[1], .00001f)
        assertEquals(((settings.zoneAt(65.0)!!.color shr 16) and 255) / 255f, label[2], .00001f)
        val expired = mesh.samples(frame.at(time+500), settings, time+500).toList().chunked(6)
        assertTrue(expired.any { it[5] == 67f })
        assertFalse(expired.any { it[5] == 83f })
        val noNumbers = settings.copy(showDistance = false)
        assertTrue(mesh.samples(frame.at(time+500), noNumbers, time+500).toList().chunked(6).all { it[5] < 2f })
    }

    @Test fun partialContourFromActualModelRetainsBothEndpoints() {
        val settings = distanceFixtureSettings.selectSr(true)
        val model = DistanceAdasMeasurements()
        val frame = model.accept(listOf(AdasDistanceModel.Obstacle(7, 2, 432.75, -.75, 10.0, 10.0, 0.0)), 1, 1000)
        val readings = frame.distances().map { cm -> settings.zoneAt(cm)?.let { DistanceReading(cm, it.color) } }
        val spans = DistanceWidgetContour.spans(readings, frame)
        val mesh = SrDistanceMesh()
        val points = mesh.samples(frame, settings, 1000).toList().chunked(6)
        assertTrue(spans.isNotEmpty())
        assertEquals(spans.size, points.count { it[5] == 0f })
        assertEquals(spans.first().start, points.first()[0], .0001f)
        assertEquals(spans.last().end, points.last()[0], .0001f)
        assertEquals(0, mesh.samples(frame.at(1500), settings, 1500).size)
    }
}
