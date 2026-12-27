package com.byd.extend

import android.app.Application
import android.content.pm.PackageInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.byd.extend.DistanceAdasSource.Demand.*
import com.byd.extend.sr.SrWire
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowProcess
import java.time.Duration

/** Controlled package and lifecycle inputs. No OEM call or Binder result is simulated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class DistanceAdasSourceTest {
    private val app = RuntimeEnvironment.getApplication()
    private val sources = DistanceSources()
    private val events = mutableListOf<String>()
    private val source = DistanceAdasSource(app, Handler(Looper.getMainLooper()), sources::adas) { kind, _ -> events.add(kind) }
    private val uid = android.os.Process.myUid()
    private val extended = DiagnosticLogPolicy.extended()
    @After fun close() {
        source.setDemand(OFF)
        ShadowProcess.setUid(uid)
        DiagnosticLogPolicy.configure(extended)
    }

    @Test fun missingPackageIsRememberedAcrossEditorAndPowerUntilPackageNotification() {
        ShadowProcess.setUid(2000)
        val now = SystemClock.elapsedRealtime()
        val radar = ParkingRadarState().apply {
            begin(0, 1); registered(0, 1)
            assertTrue(callback(0x99000062.toInt(), 65, now, 1))
        }
        sources.radar(radar.snapshot())
        source.setDemand(LIVE)
        assertFalse(source.refreshPackage())
        source.setDemand(PAUSED)
        sources.pauseAdas()
        source.setDemand(LIVE)
        assertEquals("package_missing", sources.adas().status)
        assertEquals("radar_only", sources.frame(now).status)
        assertEquals(65.0, sources.frame(now).distances()[0], 0.0)
        source.setDemand(OFF)
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = SrWire.SR })
        source.setDemand(LIVE)
        assertEquals("package_missing", sources.adas().status)
        assertEquals(1, events.count { it == "distance_source_package_missing" })
        assertFalse(events.contains("distance_source_error"))
        assertTrue(source.refreshPackage())
        assertFalse(events.contains("distance_source_error"))
        // Only renewed demand attempts SDK initialization. The package has no OEM SDK.
        source.setDemand(LIVE)
        assertTrue(events.contains("distance_source_error"))
        assertEquals("radar_only", sources.frame(now).status)
    }

    private fun field(name: String) = DistanceAdasSource::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun method(name: String, type: Class<*>) =
        DistanceAdasSource::class.java.getDeclaredMethod(name, type).apply { isAccessible = true }

    @Test fun externalRemovalRetiresTheLoaderAndDoesNotRetryMissingPackage() {
        field("loader").set(source, javaClass.classLoader)
        assertTrue(source.refreshPackage())
        assertNull(field("loader").get(source))
        source.setDemand(LIVE)
        source.setDemand(OFF)
        source.setDemand(PAUSED)
        source.setDemand(LIVE)
        assertFalse(source.refreshPackage())
        assertEquals("package_missing", sources.adas().status)
        assertEquals(1, events.count { it == "distance_source_package_missing" })
        assertFalse(events.contains("distance_source_error"))
    }

    @Test fun zeroTrafficIsReportedOnlyWhileExtendedAndStopsOnClose() {
        val looper = shadowOf(Looper.getMainLooper())
        fun count() = events.count { it == "distance_source_packets" }
        fun begin() {
            DiagnosticLogPolicy.configure(true)
            field("traffic").set(source, DistanceAdasTraffic(1))
            method("reportTraffic", String::class.java).invoke(source, "start")
        }
        begin()
        looper.idleFor(Duration.ofSeconds(5))
        assertEquals(2, count())
        DiagnosticLogPolicy.configure(false)
        source.loggingChanged()
        looper.idleFor(Duration.ofSeconds(6))
        assertEquals(2, count())
        begin()
        source.close()
        looper.idleFor(Duration.ofSeconds(6))
        assertEquals(4, count())
    }

    @Test fun dataSubscriptionReplacesDisconnectionAndRespectsPause() {
        val data = field("DATA").getLong(null)
        val status = method("status", java.lang.Boolean.TYPE)
        val accepted = method("subscriptionAccepted", java.lang.Long.TYPE)
        field("demand").set(source, LIVE)
        status.invoke(source, false)
        assertEquals("service_disconnected", sources.adas().status)
        accepted.invoke(source, field("AVAILABLE").getLong(null))
        assertEquals("service_disconnected", sources.adas().status)
        field("started").setBoolean(source, true)
        accepted.invoke(source, data)
        assertEquals("waiting_first_packet", sources.adas().status)
        assertFalse(sources.adas().valid)
        accepted.invoke(source, data)
        assertEquals(1, events.count { it == "distance_source_waiting" })
        source.setDemand(PAUSED)
        status.invoke(source, false)
        field("started").setBoolean(source, true)
        accepted.invoke(source, data)
        assertEquals("paused", sources.adas().status)
        source.setDemand(LIVE)
        assertEquals("waiting_first_packet", sources.adas().status)
        method("availability", java.lang.Long.TYPE).invoke(source, field("UNAVAILABLE").getLong(null))
        assertEquals("service_unavailable", sources.adas().status)
        accepted.invoke(source, data)
        assertEquals("waiting_first_packet", sources.adas().status)
    }
}
