package com.byd.extend

import android.app.Application
import android.os.DeadObjectException
import android.os.Handler
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise session cleanup from a death notification. This does not emulate a successful Binder open. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SrParkDeathTest {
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
