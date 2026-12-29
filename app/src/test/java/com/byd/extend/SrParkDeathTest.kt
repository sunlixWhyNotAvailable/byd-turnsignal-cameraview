package com.byd.extend

import android.app.Application
import android.graphics.SurfaceTexture
import android.os.Binder
import android.os.DeadObjectException
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.view.Surface
import com.byd.extend.sr.SrWire
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDisplayManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise session cleanup with a local owner. No OEM renderer or real provider is started. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SrParkDeathTest {
    @Test fun interruptedFirstAttachmentReusesOpenOwnerAndReportsRejectedRelease() {
        val app = RuntimeEnvironment.getApplication()
        val pm = shadowOf(app.packageManager)
        pm.installPackage(android.content.pm.PackageInfo().apply {
            packageName = SrWire.SR
            longVersionCode = 103
            lastUpdateTime = 251
        })
        val session = SrSession(app, Handler(Looper.getMainLooper()), { _, _, _ -> }, { _, _ -> })
        val link = SrTransport(app, { _, _, _ -> fail() }, { _, _ -> fail() })
        fun field(name: String) = SrSession::class.java.getDeclaredField(name).apply { isAccessible = true }
        val stamp = SrSession::class.java.getDeclaredMethod("installedPackage").apply { isAccessible = true }.invoke(session)
        val calls = java.util.concurrent.LinkedBlockingQueue<Int>()
        val owner = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                calls.offer(code)
                return false // Observe the real transaction order and force errors, never fake a successful reply.
            }
        }
        val texture = SurfaceTexture(false)
        val surface = Surface(texture)
        try {
            SrTransport::class.java.getDeclaredField("scene").apply { isAccessible = true }.set(link, owner)
            field("transport").set(session, link)
            field("installation").set(session, stamp)
            link.attach(1L, SrSceneSettings(), surface, null, { false }) { false }
            assertTrue(calls.isEmpty())
            val lease = SrTextureOwner()
            SrTransport::class.java.getDeclaredField("supportsDetach").apply { isAccessible = true }.setBoolean(link, true)
            session.show(SrSession.Target(2, surface, SrSceneSettings(), textureOwner = lease),
                DistanceFrame.unavailable(0, 0, "test"), DistanceWidgetSettings(tabletSr = true))
            assertEquals(SrWire.ATTACH, calls.poll(5, TimeUnit.SECONDS))
            val settled = CountDownLatch(1)
            (field("worker").get(session) as Handler).post { settled.countDown() }
            assertTrue(settled.await(5, TimeUnit.SECONDS))
            assertFalse(SrTextureOwner.update(lease, session.attachment, true))
            val released = java.util.concurrent.CompletableFuture<Exception?>()
            val replacing = AdasHost::class.java.getDeclaredField("replacing").apply { isAccessible = true }
            replacing.setBoolean(null, true)
            try {
                session.hideForOverlay(false)
                session.hideForOverlay(true) // An overlay error must not consume the first failed RELEASE.
                session.hide(true, onRelease = { released.complete(it) })
            } finally { replacing.setBoolean(null, false) }
            val failure = released.get(6, TimeUnit.SECONDS)
            assertTrue(failure?.message.orEmpty().contains("SR rejected transaction ${SrWire.RELEASE}"))
            val second = java.util.concurrent.CompletableFuture<Exception?>()
            session.hide(true, onRelease = { second.complete(it) })
            assertTrue(second.get(3, TimeUnit.SECONDS)?.message.orEmpty().contains("still retiring"))
            assertEquals(1, calls.count { it == SrWire.RELEASE })
        } finally {
            session.shutdown()
            surface.release()
            texture.release()
        }
    }

    @Test fun tabletAndClusterShareOneEngineUntilReturningFromParkedLightToDark() {
        val app = RuntimeEnvironment.getApplication()
        val errors = mutableListOf<Exception>()
        val states = mutableListOf<Pair<Long, Int>>()
        val cancelled = mutableListOf<Map<String, Any>>()
        val session = SrSession(app, Handler(Looper.getMainLooper()), { id, stage, _ -> states += id to stage },
            { _, e -> errors += e }, event = { kind, fields ->
                assertEquals("distance_sr_start_cancelled", kind)
                cancelled += fields.asList().chunked(2).associate { it[0] as String to it[1] }
            })
        val link = SrTransport(app, { _, _, _ -> fail() }, { _, _ -> fail() })
        fun field(name: String) = SrSession::class.java.getDeclaredField(name).apply { isAccessible = true }
        fun linkField(name: String) = SrTransport::class.java.getDeclaredField(name).apply { isAccessible = true }
        val worker = field("worker").get(session) as Handler
        fun drain() {
            val done = CountDownLatch(1)
            worker.post { done.countDown() }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
        }
        val calls = mutableListOf<Int>()
        val tabletOwner = SrTextureOwner()
        val detachRequests = mutableListOf<Long>()
        val owner = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(SrWire.TOKEN)
                val packet = data.readBundle(Surface::class.java.classLoader)!!
                SrWire.check(packet)
                if (code == SrWire.ATTACH) check(packet.getBoolean(SrWire.LIGHT_BACKGROUND))
                if (packet.getBoolean(SrWire.DETACH_ACK)) detachRequests += packet.getLong("epoch")
                if (code == SrWire.RELEASE) (linkField("ended").get(link) as CountDownLatch).countDown()
                calls += code
                reply!!.writeNoException()
                return true
            }
        }
        val texture = SurfaceTexture(false)
        val surface = Surface(texture)
        val clusterTexture = SurfaceTexture(false)
        val clusterSurface = Surface(clusterTexture)
        val dark = SrSceneSettings()
        val light = dark.copy(background = SrBackground.Light)
        fun show(id: Long, scene: SrSceneSettings, display: DistanceTarget = DistanceTarget.Tablet) {
            val output = if (display == DistanceTarget.Cluster) clusterSurface else surface
            session.show(SrSession.Target(id, output, scene, displayId = display.ordinal,
                textureOwner = tabletOwner.takeIf { display == DistanceTarget.Tablet }), DistanceFrame.unavailable(0, 0, "test"),
                DistanceWidgetSettings(target = display, tabletSr = true, clusterSr = true).withScene(scene))
            drain()
        }
        val receive = SrSession::class.java.getDeclaredMethod("receive", Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, String::class.java).apply { isAccessible = true }
        fun ready(epoch: Long) {
            receive.invoke(session, epoch, SrWire.READY, "test")
            shadowOf(Looper.getMainLooper()).idle()
        }
        try {
            linkField("scene").set(link, owner)
            linkField("supportsLightBackground").setBoolean(link, true)
            linkField("supportsDetach").setBoolean(link, true)
            linkField("uid").setInt(link, Binder.getCallingUid())
            field("transport").set(session, link)
            field("rendererScene").set(session, dark)
            show(1, light)
            show(1, light.copy(theme = SrTheme.Night))
            val first = session.attachment
            ready(first)
            assertTrue(session.presented(1, first, 2, 10))
            show(2, light, DistanceTarget.Cluster)
            val second = session.attachment
            assertNotEquals(first, second)
            assertEquals(listOf(first), detachRequests)
            // The tablet is no longer current. Its completion still has to reach its owner.
            assertFalse(SrTextureOwner.update(tabletOwner, first, true))
            val done = Parcel.obtain()
            try {
                done.writeInterfaceToken(SrWire.TOKEN)
                done.writeLong(first)
                done.writeInt(SrWire.DETACHED)
                done.writeString("detached")
                assertTrue((linkField("callback").get(link) as Binder).transact(SrWire.STATUS, done, null, Binder.FLAG_ONEWAY))
            } finally { done.recycle() }
            assertFalse(SrTextureOwner.update(tabletOwner, first, false))
            linkField("supportsDetach").setBoolean(link, false)
            assertEquals(listOf(1L to SrWire.HIDDEN, 2L to SrWire.LOADING), states.takeLast(2))
            ready(first)
            session.stalled(1, first, "stale tablet")
            assertFalse(session.presented(1, first, 3, 11))
            assertFalse(session.presented(2, second, 2, 12))
            ready(second)
            assertFalse(session.presented(2, second, 1, 12))
            assertTrue(session.presented(2, second, 2, 13))
            assertSame(link, field("transport").get(session))
            session.hide(false)
            drain()
            assertFalse(session.presented(2, second, 3, 14))
            show(2, light, DistanceTarget.Cluster)
            val resumed = session.attachment
            ready(second)
            assertFalse(session.presented(2, resumed, 2, 15))
            ready(resumed)
            assertFalse(session.presented(2, second, 2, 16))
            assertTrue(session.presented(2, resumed, 2, 17))
            show(1, light)
            assertFalse(session.presented(1, first, 2, 18))
            ready(session.attachment)
            assertTrue(session.presented(1, session.attachment, 2, 19))
            session.hide(false)
            drain()
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(listOf(first), detachRequests)
            assertSame(link, field("transport").get(session))
            assertEquals(listOf(SrWire.ATTACH, SrWire.THEME, SrWire.ATTACH, SrWire.PARK,
                SrWire.ATTACH, SrWire.ATTACH, SrWire.PARK),
                calls.filterNot { it == SrWire.FRAME })
            assertTrue(cancelled.isEmpty())
            show(2, light, DistanceTarget.Cluster)
            val loading = session.attachment
            session.hideForOverlay(false, "source_unavailable_or_stale")
            shadowOf(Looper.getMainLooper()).idleFor(13, TimeUnit.MILLISECONDS)
            show(2, light, DistanceTarget.Cluster)
            shadowOf(Looper.getMainLooper()).idleFor(DistanceFrame.STALE_MS, TimeUnit.MILLISECONDS)
            assertEquals(loading, session.attachment)
            assertTrue(cancelled.isEmpty())
            session.hideForOverlay(false, "source_unavailable_or_stale")
            session.hideForOverlay(false, "outside_zones")
            session.hideForOverlay(false, "outside_zones")
            drain()
            assertEquals(loading, cancelled.single()["epoch"])
            assertEquals("outside_zones", cancelled.single()["reason"])
            assertEquals("loading", cancelled.single()["stage"])
            assertEquals(0, cancelled.single()["frames"])
            show(2, light, DistanceTarget.Cluster)
            val warming = session.attachment
            ready(warming)
            assertFalse(session.presented(2, loading, 2, 20))
            assertFalse(session.presented(2, warming, 1, 21))
            session.hideForOverlay(false, "source_unavailable_or_stale")
            drain()
            assertEquals(2, cancelled.size)
            assertEquals(warming, cancelled.last()["epoch"])
            assertEquals(DistanceTarget.Cluster.ordinal, cancelled.last()["display_id"])
            assertEquals("source_unavailable_or_stale", cancelled.last()["reason"])
            assertEquals("model_ready", cancelled.last()["stage"])
            assertEquals(1, cancelled.last()["frames"])
            show(2, light, DistanceTarget.Cluster)
            val expired = session.attachment
            session.hideForOverlay(false, "source_unavailable_or_stale")
            shadowOf(Looper.getMainLooper()).idleFor(DistanceFrame.STALE_MS - 1, TimeUnit.MILLISECONDS)
            session.hideForOverlay(false, "source_unavailable_or_stale")
            assertEquals(expired, session.attachment)
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MILLISECONDS)
            drain()
            assertEquals(3, cancelled.size)
            assertEquals(expired, cancelled.last()["epoch"])
            assertEquals("source_unavailable_or_stale", cancelled.last()["reason"])
            // A fresh acquire now stops at the missing SR package, after releasing the light owner.
            show(3, dark)
            assertEquals(SrWire.RELEASE, calls.last())
            assertEquals(1, calls.count { it == SrWire.RELEASE })
            assertNull(field("transport").get(session))
            assertNull(field("rendererScene").get(session))
            assertTrue(errors.single() is android.content.pm.PackageManager.NameNotFoundException)
            session.hide(false)
            assertEquals(3, cancelled.size)
        } finally {
            session.shutdown()
            surface.release()
            texture.release()
            clusterSurface.release()
            clusterTexture.release()
        }
    }

    @Test fun missingClusterNeverResolvesToTabletAndReappearanceUsesItsNewGeometry() {
        val app = RuntimeEnvironment.getApplication()
        val settings = DistanceWidgetSettings(target = DistanceTarget.Cluster, clusterSr = true)
        assertNotNull(DistanceDisplayGeometry.read(app, DistanceTarget.Tablet))
        for (width in listOf(1920, 2240)) {
            assertNull(DistanceDisplayGeometry.read(app, settings.target))
            val id = ShadowDisplayManager.addDisplay("w${width}dp-h720dp-land-mdpi", "XDJAScreenProjection_1")
            try {
                assertEquals(id, CameraDisplayTarget.resolve(app, settings.target.ordinal).displayId)
                assertEquals(width to 720, DistanceDisplayGeometry.read(app, settings.target))
            } finally { ShadowDisplayManager.removeDisplay(id) }
            assertNull(CameraDisplayTarget.resolve(app, settings.target.ordinal))
            assertTrue(DistanceWidgetSettings.decode(settings.encode()).usesSr)
        }
    }

    @Test fun hiddenDeathClearsOnlyItsOwnLinkAndReadyModelWithoutOpeningAnother() {
        val context = RuntimeEnvironment.getApplication()
        val logs = mutableListOf<Exception>()
        val session = SrSession(context, Handler(Looper.getMainLooper()),
            { _, _, _ -> fail("a hidden session has no visible target") }, { _, cause -> logs.add(cause) })
        fun field(name: String) = SrSession::class.java.getDeclaredField(name).apply { isAccessible = true }
        val worker = field("worker").get(session) as Handler
        val callback = SrSession::class.java.getDeclaredMethod(
            "disconnected", SrTransport::class.java, Long::class.javaPrimitiveType
        ).apply { isAccessible = true }
        fun notifyDeath(link: SrTransport) {
            callback.invoke(session, link, 7L)
            val drained = CountDownLatch(1)
            worker.post { drained.countDown() }
            assertTrue(drained.await(5, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun link() = SrTransport(context, { _, _, _ -> fail() }, { _, _ -> fail() })
        try {
            val current = link()
            val appearance = DistanceWidgetSettings().sr.let { it.model to it.paint }
            field("transport").set(session, current)
            field("readyModel").set(session, appearance)
            field("parked").setBoolean(session, true)
            notifyDeath(link())
            assertSame(current, field("transport").get(session))
            assertEquals(appearance, field("readyModel").get(session))
            assertTrue(logs.isEmpty())
            notifyDeath(current)
            assertNull(field("transport").get(session))
            assertNull(field("readyModel").get(session))
            assertFalse(field("parked").getBoolean(session))
            assertTrue(logs.single() is DeadObjectException)
            notifyDeath(current)
            assertEquals(1, logs.size)
        } finally {
            session.shutdown()
        }
    }
}
