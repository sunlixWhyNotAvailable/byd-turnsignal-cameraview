package com.byd.extend

import com.byd.extend.sr.SrWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SrDeliveryTest {
    @Test fun reuseStableStripsButNeverFreezeAnimationLabelsOrFreshness() {
        fun measured(cm: Double, time: Long, id: Int = 7): DistanceFrame {
            val distance = DoubleArray(8) { if (it == 0) cm else Double.NaN }
            return DistanceFrame(1, time, true, "ready", distance, listOf(DistanceObject(id, 1, 1L, distance)))
        }
        val settings = DistanceWidgetSettings(showDistance = true)
        val mesh = SrDistanceMesh()
        val first = measured(20.0, 1000)
        val strip = mesh.samples(first, settings, 1000)
        assertTrue(strip.isNotEmpty())
        assertTrue(mesh.samples(first, settings, 1050) === strip)
        assertTrue(mesh.samples(measured(20.0, 1200), settings, 1200) === strip)
        val next = measured(40.0, 1250)
        val start = mesh.samples(next, settings, 1250)
        val middle = mesh.samples(next, settings, 1300)
        val end = mesh.samples(next, settings, 1350)
        assertTrue(start[1] < middle[1] && middle[1] < end[1])
        assertEquals(42f, middle.last(), 0f)
        assertTrue(mesh.samples(next, settings, 1400) === end)
        assertTrue(end.contentEquals(SrDistanceMesh().samples(next, settings, 1400)))
        val recolored = settings.copy(zones = settings.zones.map { it.copy(color = 0xff114499.toInt()) })
        assertFalse(mesh.samples(next, recolored, 1410).contentEquals(end))
        assertTrue(mesh.samples(next, recolored.copy(showDistance = false), 1420).size == end.size - 6)
        assertTrue(mesh.samples(next, settings, 1750).isEmpty())
        val returned = mesh.samples(measured(20.0, 1800), settings, 1800)
        assertTrue(returned !== strip && returned.contentEquals(strip))
        assertTrue(mesh.samples(measured(20.0, 1820, 9), settings, 1820) === returned)
        val replaced = mesh.samples(measured(50.0, 1830, 7), settings, 1830)
        assertFalse(mesh.active(1830))
        assertEquals(0.5f, replaced[1], 0f)
    }

    @Test fun measuredViewportUsesOneScreenOffsetAndDiagramRestoresFullLayer() {
        val sr = DistanceWidgetSettings(
            tabletSr = true, srProfile = DistanceWidgetProfile(sizePercent = 50, x = 100f, y = 100f),
            tabletScene = SrSceneSettings(width = 40, height = 45, zoom = 140, panY = -30)
        )
        fun place(settings: DistanceWidgetSettings): DistanceLayer =
            settings.placement(settings.profile, 1920f, 1080f).layer(1920, 1080, settings.usesSr)
        assertEquals(DistanceLayer(1536, 837, 384, 243), place(sr))
        assertEquals(DistanceLayer(0, 0, 384, 243), place(sr.copy(srProfile = sr.profile.copy(x = 0f, y = 0f))))
        assertEquals(DistanceLayer(1440, 837, 480, 243), place(sr.withScene(sr.sr.copy(width = 50))))
        assertEquals(DistanceLayer(0, 0, 1920, 1080), place(sr.selectSr(false)))
        assertEquals(DistanceLayer(0, 0, 1920, 1080), place(sr.copy(target = DistanceTarget.Cluster)))
        val wide = sr.copy(target = DistanceTarget.Cluster).selectSr(true)
        fun onCluster(value: DistanceWidgetSettings) =
            value.placement(value.profile, 1920f, 720f).layer(1920, 720, value.usesSr)
        assertEquals(DistanceLayer(768, 310, 384, 243), onCluster(wide))
        assertEquals(DistanceLayer(1536, 477, 384, 243), onCluster(wide.withProfile(wide.profile.copy(x = 100f, y = 100f))))
        assertEquals(DistanceLayer(0, 0, 1920, 720), onCluster(wide.selectSr(false)))
    }

    @Test fun identicalContourOnlyRenewsItsOriginalExpiryOnACapablePeer() {
        val stream = SrWire.Contour()
        val samples = floatArrayOf(0.1f, 0.25f, 1f, 0f, 0f, 2f + 32)
        fun plan(epoch: Long = 11L, offset: Int = 0, stroke: Int = 3, data: FloatArray = samples.copyOf(),
                 expiry: Long = 1500L, now: Long = 1200L, capable: Boolean = true) =
            stream.plan(epoch, offset, stroke, data, expiry, now, capable)
        assertEquals(SrWire.Contour.FULL, plan())
        stream.accepted(11, 1, 0, 3, samples, 1500)
        assertEquals(SrWire.Contour.SKIP, plan())
        assertEquals(SrWire.Contour.RENEW, plan(expiry = 1510))
        assertEquals(SrWire.Contour.FULL, plan(expiry = 1510, capable = false))
        assertEquals(SrWire.Contour.FULL, plan(expiry = 1600, now = 1500))
        assertEquals(SrWire.Contour.FULL, plan(expiry = 1200))
        assertTrue(stream.canRenew(11, 1, 1499))
        assertFalse(stream.canRenew(11, 1, 1500))
        assertFalse(stream.canRenew(11, 2, 1200))
        assertFalse(stream.canRenew(12, 1, 1200))
        assertEquals(SrWire.Contour.FULL, plan(epoch = 12))
        assertEquals(SrWire.Contour.FULL, plan(offset = 1))
        assertEquals(SrWire.Contour.FULL, plan(stroke = 4))
        for (index in samples.indices) {
            assertEquals(SrWire.Contour.FULL, plan(data = samples.copyOf().apply { this[index] += 1f }))
        }
        assertEquals(SrWire.Contour.FULL, plan(data = floatArrayOf()))
        stream.accepted(11, 2, 0, 3, floatArrayOf(), Long.MAX_VALUE)
        assertFalse(stream.canRenew(11, 2, 1200))
        assertEquals(SrWire.Contour.SKIP, plan(data = floatArrayOf(), expiry = 1600))
        assertEquals(SrWire.Contour.FULL, plan())
        stream.accepted(11, 3, 0, 3, samples, Long.MAX_VALUE)
        assertEquals(SrWire.Contour.RENEW, plan())
        stream.reset()
        assertEquals(SrWire.Contour.FULL, plan())
        assertFalse(stream.canRenew(11, 3, 1200))
    }
}
