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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise session cleanup with a local owner. No OEM renderer or real provider is started. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SrParkDeathTest {
    @Test fun parkedLightEngineIsReleasedBeforeReturningToDark() {
        val app = RuntimeEnvironment.getApplication()
        val errors = mutableListOf<Exception>()
        val session = SrSession(app, Handler(Looper.getMainLooper()), { _, _, _ -> },
            { _, e -> errors += e })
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
        val owner = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(SrWire.TOKEN)
                val packet = data.readBundle(Surface::class.java.classLoader)!!
                SrWire.check(packet)
                if (code == SrWire.ATTACH) check(packet.getBoolean(SrWire.LIGHT_BACKGROUND))
                if (code == SrWire.RELEASE) (linkField("ended").get(link) as CountDownLatch).countDown()
                calls += code
                reply!!.writeNoException()
                return true
            }
        }
        val texture = SurfaceTexture(false)
        val surface = Surface(texture)
        val dark = SrSceneSettings()
        val light = dark.copy(background = SrBackground.Light)
        fun show(id: Long, scene: SrSceneSettings) {
            session.show(SrSession.Target(id, surface, scene), DistanceFrame.unavailable(0, 0, "test"),
                DistanceWidgetSettings(tabletSr = true, sr = scene))
            drain()
        }
        try {
            linkField("scene").set(link, owner)
            linkField("supportsLightBackground").setBoolean(link, true)
            field("transport").set(session, link)
            field("rendererScene").set(session, dark)
            show(1, light)
            show(1, light.copy(theme = SrTheme.Night))
            session.hide(false)
            drain()
            show(2, light)
            session.hide(false)
            drain()
            assertTrue(errors.toString(), errors.isEmpty())
            assertSame(link, field("transport").get(session))
            assertEquals(listOf(SrWire.ATTACH, SrWire.THEME, SrWire.PARK, SrWire.ATTACH, SrWire.PARK),
                calls.filterNot { it == SrWire.FRAME })
            // A fresh acquire now stops at the missing SR package, after releasing the light owner.
            show(3, dark)
            assertEquals(SrWire.RELEASE, calls.last())
            assertEquals(1, calls.count { it == SrWire.RELEASE })
            assertNull(field("transport").get(session))
            assertNull(field("rendererScene").get(session))
            assertTrue(errors.single() is android.content.pm.PackageManager.NameNotFoundException)
        } finally {
            session.shutdown()
            surface.release()
            texture.release()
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
