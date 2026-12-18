package com.byd.extend

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SrDistanceTest {
    @Test fun defaultsUseTheApprovedGeometryAndFourGreenBorders() {
        val settings = DistanceWidgetSettings()
        assertFalse(settings.enabled)
        assertEquals(DistanceTarget.Tablet, settings.target)
        assertFalse(settings.tabletSr || settings.clusterSr)
        assertFalse(settings.showDistance)
        assertEquals(DistanceDisplayFormat.Obstacles, settings.format)
        assertEquals(3000L, settings.holdMs)
        assertEquals(listOf(25, 50, 75, 100), settings.zones.map { it.endCm })
        val green = 0xff54d898.toInt()
        val diagram = DistanceWidgetProfile(50, 30, 2, green, 0f, 56.243168f, 80)
        val cluster = DistanceWidgetProfile(75, 0, 2, green, 50f, 65f, 100)
        assertEquals(diagram, settings.profile)
        assertEquals(diagram.copy(x = 1.25f, backgroundPercent = 100), settings.selectSr(true).profile)
        assertEquals(cluster, settings.cluster)
        assertEquals(cluster, settings.clusterSrProfile)
        assertEquals(SrSceneSettings(SrCar.UKED, SrPaint.White, 40, 45, 140, 0, -30, 0, 18,
            SrTheme.Automatic, SrBackground.Dark), settings.sr)
        assertEquals(settings, DistanceWidgetSettings.decode(settings.encode()))
    }

    @Test fun changingOneModeOrStyleKeepsTheOtherDisplayAndScene() {
        val tablet = DistanceWidgetSettings().selectSr(true)
        val cluster = tablet.copy(target = DistanceTarget.Cluster)
        assertFalse(cluster.usesSr)
        val diagram = cluster.withProfile(cluster.profile.copy(x = 28f, backgroundPercent = 73))
        val scene = diagram.selectSr(true)
        val changed = scene.withProfile(scene.profile.copy(x = 15.125f, y = 32f, sizePercent = 42,
            transparency = 13, borderDp = 8, borderColor = 0xff889900.toInt())).withScene(scene.sr.copy(zoom = 125))
        assertEquals(diagram.profile, changed.diagramProfile)
        assertEquals(diagram.profile, changed.selectSr(false).profile)
        val back = changed.copy(target = DistanceTarget.Tablet)
        assertTrue(back.usesSr)
        assertEquals(tablet.profile, back.profile)
        assertEquals(tablet.tablet, back.selectSr(false).profile)
        val loaded = DistanceWidgetSettings.decode(back.selectSr(false).encode()).copy(target = DistanceTarget.Cluster)
        assertTrue(loaded.usesSr)
        assertFalse(loaded.tabletSr)
        assertEquals(changed.profile, loaded.profile)
        assertEquals(tablet.sr, back.sr)
        assertEquals(125, loaded.sr.zoom)
        assertEquals(changed.sr, loaded.sr)
    }

    @Test fun oldSharedValuesInitializeEveryProfileAndSubsequentEditsStayLocal() {
        val old = JSONObject(DistanceWidgetSettings().encode()).apply {
            remove("clusterScene")
            remove("clusterCarModel")
            remove("clusterCarColor")
            put("carModel", "sk24")
            put("carColor", "black")
            getJSONObject("sr").put("zoom", 125)
            put("format", "Always")
            for (key in listOf("tablet", "cluster", "srProfile", "clusterSrProfile")) getJSONObject(key).remove("format")
        }
        val original = DistanceWidgetSettings.decode(old.toString())
        for (target in DistanceTarget.entries) for (sr in listOf(false, true)) {
            val cfg = original.copy(target = target).selectSr(sr)
            assertEquals(DistanceDisplayFormat.Always, cfg.format)
            assertEquals("sk24", cfg.carModel)
            assertEquals(125, cfg.sr.zoom)
            val edited = cfg.withProfile(cfg.profile.copy(format = DistanceDisplayFormat.Obstacles))
            val loaded = DistanceWidgetSettings.decode(edited.encode())
            assertEquals(DistanceDisplayFormat.Obstacles, loaded.format)
            assertEquals(DistanceDisplayFormat.Always, loaded.selectSr(!sr).format)
            val other = DistanceTarget.entries.single { it != target }
            assertEquals(DistanceDisplayFormat.Always, loaded.copy(target = other).selectSr(sr).format)
        }
        val cluster = original.copy(target = DistanceTarget.Cluster).withCar("uke", "white")
        val roundTrip = DistanceWidgetSettings.decode(cluster.encode())
        assertEquals("uke", roundTrip.carModel)
        assertEquals("sk24", roundTrip.copy(target = DistanceTarget.Tablet).carModel)
    }

    @Test fun savedProfilesMatchingOldDefaultsAreNotMigrated() {
        val old = DistanceWidgetSettings(tabletSr = true, holdAfterObstacle = false,
            tablet = DistanceWidgetSettings().tablet.copy(y = 56f), cluster = DistanceWidgetProfile(),
            srProfile = DistanceWidgetProfile(sizePercent = 50, x = 0f, y = 56f, transparency = 30,
                borderColor = 0xff54d898.toInt()),
            tabletScene = SrSceneSettings(width = 100, height = 100, zoom = 100, panY = 0, offset = 30, strokeDp = 3))
        val data = JSONObject(old.encode()).apply { remove("clusterSr"); remove("clusterSrProfile") }
        val loaded = DistanceWidgetSettings.decode(data.toString())
        assertEquals(old, loaded)
        val cluster = loaded.copy(target = DistanceTarget.Cluster)
        assertEquals(old.cluster, cluster.profile)
        assertEquals(DistanceWidgetSettings().clusterSrProfile, cluster.selectSr(true).profile)
        assertEquals(old, DistanceWidgetSettings.decode(loaded.encode()))
    }

    @Test fun panIsPositiveUpAndDoesNotMoveTheCrop() {
        val centered = SrSceneSettings().withVerticalPan(0)
        assertEquals(30, SrSceneSettings().verticalPan)
        val origin = centered.scene(1920f, 1080f)
        for (step in listOf(-100, -1, 0, 1, 100)) {
            val moved = centered.withVerticalPan(step).copy(panX = step)
            assertEquals(step, moved.verticalPan)
            assertEquals(-step, moved.viewportRequest(384, 243).panY)
            val image = moved.scene(1920f, 1080f)
            assertEquals(origin.x + 9.6f * step, image.x, .001f)
            assertEquals(origin.y - 5.4f * step, image.y, .001f)
            assertEquals(centered.crop(1920f, 1080f), moved.crop(1920f, 1080f))
        }
    }

    @Test fun editorKeepsFullFrameAndWidgetShowsExactlyTheCenteredCutout() {
        val full = DistanceWidgetFrame(0f, 0f, 960f, 540f)
        val defaults = DistanceWidgetSettings().selectSr(true)
        for (w in listOf(100, 50)) for (h in listOf(100, 50)) {
            val sr = defaults.sr.copy(width = w, height = h, zoom = 100, panY = 0)
            val crop = sr.crop(full.width, full.height)
            assertEquals(if (w == 100) 0f else 240f, crop.x, .001f)
            assertEquals(if (h == 100) 0f else 135f, crop.y, .001f)
            assertEquals(if (w == 100) 960f else 480f, crop.width, .001f)
            assertEquals(if (h == 100) 540f else 270f, crop.height, .001f)
            val actual = defaults.withScene(sr).placement(defaults.profile, 1920f, 1080f)
            assertEquals(crop.width, actual.width, .001f)
            assertEquals(crop.height, actual.height, .001f)
            assertEquals(full, sr.viewport(full.width, full.height, true))
            for (config in listOf(sr, sr.copy(zoom = 135, panX = -12, panY = 8))) {
                val editor = config.viewport(full.width, full.height, true)
                val window = config.viewport(crop.width, crop.height, false)
                assertEquals(editor.copy(x = editor.x - crop.x, y = editor.y - crop.y), window)
            }
        }
    }

    @Test fun timestampsMustAdvanceWithinOneAttachment() {
        val frames = SrFrameProgress()
        assertFalse(frames.advance(0))
        assertTrue(frames.advance(70))
        assertFalse(frames.advance(70))
        assertFalse(frames.advance(50))
        assertEquals(1L, frames.count)
        assertTrue(frames.advance(71))
        assertEquals(2L, frames.count)
        frames.reset()
        assertEquals(0L, frames.last)
        assertTrue(frames.advance(10))
        assertEquals(1L, frames.count)
    }

    @Test fun preSrProfilesStillInheritTabletStyleAndKeepTheFullFrame() {
        val old = DistanceWidgetSettings(srProfile = null,
            tabletScene = SrSceneSettings(width = 100, height = 100, zoom = 100, panY = 0, offset = 30, strokeDp = 3),
            tablet = DistanceWidgetProfile(sizePercent = 22, transparency = 41,
            borderDp = 7, borderColor = 0xff776634.toInt(), x = 17.37f, y = 84f, backgroundPercent = 71))
        val legacy = JSONObject(old.encode()).apply {
            remove("sr"); remove("tabletSr"); remove("clusterSr"); remove("clusterSrProfile")
        }
        val loaded = DistanceWidgetSettings.decode(legacy.toString())
        assertEquals(old, loaded)
        val edited = loaded.withProfile(loaded.profile.copy(format = DistanceDisplayFormat.Always, borderDp = 2))
        assertEquals(loaded.selectSr(true).profile, DistanceWidgetSettings.decode(edited.encode()).selectSr(true).profile)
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
        val cropped = sr.withScene(sr.sr.copy(width = 40, height = 50))
        assertEquals(DistanceWidgetFrame(1536f, 810f, 384f, 270f), cropped.placement(profile, 1920f, 1080f))
        assertEquals(sr.sr.scene(1920f, 1080f), cropped.sr.scene(1920f, 1080f))
        assertEquals(cropped.placement(profile, 1920f, 1080f),
            cropped.withScene(cropped.sr.copy(panX = 50, zoom = 170)).placement(profile, 1920f, 1080f))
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
