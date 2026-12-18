package com.byd.extend

import android.app.Application
import android.content.pm.PackageInfo
import android.os.DeadObjectException
import android.os.Handler
import android.os.Looper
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

/** Supply package metadata and failure events to the real session. No renderer or successful IPC. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SrPackageRecoveryTest {
    @Test fun replacementIsReconciledOnceIncludingAfterFailedStartup() {
        val app = RuntimeEnvironment.getApplication()
        val pm = shadowOf(app.packageManager)
        val texture = android.graphics.SurfaceTexture(false)
        val surface = Surface(texture)
        val errors = mutableListOf<Exception>()
        var reconciles = 0
        val session = SrSession(app, Handler(Looper.getMainLooper()), { _, _, _ -> },
            { _, cause -> errors.add(cause) }, { reconciles++ })
        fun field(name: String) = SrSession::class.java.getDeclaredField(name).apply { isAccessible = true }
        fun install(stamp: Long) {
            pm.installPackage(PackageInfo().apply {
                packageName = SrWire.SR
                longVersionCode = 103
                lastUpdateTime = stamp
            })
        }
        fun drain() {
            val latch = CountDownLatch(1)
            (field("worker").get(session) as Handler).post { latch.countDown() }
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun attempt(id: Long) {
            field("target").set(session, SrSession.Target(id, surface, SrSceneSettings()))
            field("epoch").setLong(session, id)
            field("stage").setInt(session, SrWire.ERROR)
            (field("recovery").get(session) as SrRecovery).demand(id)
            val stamp = SrSession::class.java.getDeclaredMethod("installedPackage")
                .apply { isAccessible = true }.invoke(session)
            field("installation").set(session, stamp)
        }
        try {
            install(100)
            attempt(101)
            session.refreshPackage()
            drain()
            assertEquals(0, reconciles)
            install(200)
            session.refreshPackage()
            session.refreshPackage()
            drain()
            assertEquals(1, reconciles)
            assertNull(field("target").get(session))
            session.refreshPackage()
            drain()
            assertEquals(1, reconciles)
            assertTrue(errors.toString(), errors.isEmpty())

            val failure = SrSession::class.java.getDeclaredMethod("failure",
                Long::class.javaPrimitiveType, String::class.java, Exception::class.java, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            attempt(201)
            field("stage").setInt(session, SrWire.LOADING)
            val death = DeadObjectException("frame")
            failure.invoke(session, 201L, "frame", death, false)
            failure.invoke(session, 201L, "death", DeadObjectException("late"), false)
            drain()
            assertSame(death, errors.first())
            assertEquals(2, reconciles)
            attempt(201)
            field("stage").setInt(session, SrWire.LOADING)
            failure.invoke(session, 201L, "attach", DeadObjectException("repeat"), true)
            drain()
            assertEquals(SrWire.ERROR, field("stage").getInt(session))
            assertEquals(2, reconciles)
            session.hide(true)
            install(300)
            session.refreshPackage()
            drain()
            assertEquals(2, reconciles)
        } finally {
            session.shutdown()
            surface.release()
            texture.release()
        }
    }
}
