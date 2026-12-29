package com.byd.extend

import android.app.Application
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Parcel
import android.view.TextureView
import android.widget.FrameLayout
import com.byd.extend.sr.SrWire
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SrViewportTest {
    // Observe the actual call to the consumer. No renderer status or Binder reply is simulated.
    private class ObservedTexture : SurfaceTexture(0) {
        val changes = mutableListOf<Pair<Int, Int>>()
        var releases = 0
        override fun release() { releases++; super.release() }
        var writer: Thread? = null
        override fun setDefaultBufferSize(width: Int, height: Int) {
            super.setDefaultBufferSize(width, height)
            writer = Thread.currentThread()
            changes += width to height
        }
    }

    @Test fun closingEditorWaitsOnlyForItsOwnAttachmentsAndNeverReleasesTheReopenedView() {
        val view = SrWidgetSurface(RuntimeEnvironment.getApplication(), editing = true)
        val first = ObservedTexture()
        view.onSurfaceTextureAvailable(first, 360, 200)
        val old = view.textureOwner
        assertTrue(SrTextureOwner.update(old, 10, true))
        assertTrue(SrTextureOwner.update(old, 11, true))
        assertFalse(view.onSurfaceTextureDestroyed(first))
        assertFalse(SrTextureOwner.update(old, 12, true))
        val second = ObservedTexture()
        view.onSurfaceTextureAvailable(second, 360, 200)
        val owner = view.textureOwner
        assertTrue(SrTextureOwner.update(owner, 12, true))
        assertFalse(SrTextureOwner.update(old, 12, false))
        assertTrue(SrTextureOwner.update(old, 10, false))
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        assertEquals(0, first.releases)
        assertTrue(SrTextureOwner.update(old, 11, false))
        main.idle()
        assertEquals(1, first.releases)
        assertEquals(0, second.releases)
        assertFalse(view.onSurfaceTextureDestroyed(second))
        main.idleFor(SrWire.STALL_MS.toLong(), TimeUnit.MILLISECONDS)
        assertEquals(1, second.releases)
        SrTextureOwner.update(owner, 12, false)
        main.idle()
        assertEquals(1, first.releases)
        assertEquals(1, second.releases)
        val legacy = ObservedTexture()
        view.onSurfaceTextureAvailable(legacy, 360, 200)
        assertTrue(view.onSurfaceTextureDestroyed(legacy))
        assertEquals(0, legacy.releases)
        legacy.release()
    }

    @Test fun floatingBufferIsSizedOnItsOwnerBeforeReadyAndRecheckedOnEachAttachment() {
        val thread = HandlerThread("distance-test").apply { start() }
        val owner = Handler(thread.looper)
        fun <T> onOwner(block: () -> T): T {
            val action = FutureTask { block() }
            assertTrue(owner.post(action))
            return action.get(5, TimeUnit.SECONDS)
        }
        val buffer = ObservedTexture()
        val config = DistanceWidgetSettings().selectSr(true).copy(
            tabletScene = SrSceneSettings(width = 40, height = 45, zoom = 140, panY = -30))
        lateinit var target: SrSession.Target
        val view = onOwner {
            SrWidgetSurface(RuntimeEnvironment.getApplication(), floating = true).apply {
                layout(0, 0, 384, 243)
                configure(config, 0f, 1f)
                this.target = { id, surface, scene ->
                    if (surface != null) target = SrSession.Target(id, surface, scene, this)
                }
                onSurfaceTextureAvailable(buffer, 384, 243)
            }
        }
        try {
            val first = target
            assertEquals(384 to 243, buffer.changes.last())
            assertTrue(first.prepareBuffer(owner, true) { true })
            assertSame(thread, buffer.writer)
            assertEquals(384 to 243, buffer.changes.last())
            onOwner {
                val texture = view.getChildAt(0) as TextureView
                assertFalse(texture.getTransform(Matrix()).isIdentity)
                view.useProjection(true)
                assertTrue(texture.getTransform(Matrix()).isIdentity)
            }
            // The same Surface can be attached after PARK or after replacing SR with a legacy APK.
            assertTrue(first.prepareBuffer(owner, false) { true })
            assertEquals(1920 to 1080, buffer.changes.last())
            onOwner { view.onSurfaceTextureSizeChanged(buffer, 384, 243) }
            assertEquals(1920 to 1080, buffer.changes.last())
            assertTrue(first.prepareBuffer(owner, true) { true })
            assertEquals(384 to 243, buffer.changes.last())
            onOwner {
                android.os.SystemClock.sleep(1)
                view.onSurfaceTextureSizeChanged(buffer, 415, 281)
            }
            val resized = target
            val calls = buffer.changes.size
            assertFalse(first.prepareBuffer(owner, false) { true })
            assertFalse(resized.prepareBuffer(owner, false) { false })
            assertEquals(calls, buffer.changes.size)
            assertTrue(resized.prepareBuffer(owner, true) { true })
            assertEquals(415 to 281, buffer.changes.last())
            val stale = ObservedTexture()
            try {
                onOwner {
                    view.onSurfaceTextureSizeChanged(stale, 12, 34)
                    view.onSurfaceTextureUpdated(stale)
                    view.onSurfaceTextureDestroyed(stale)
                    assertEquals(resized.id, view.ticket)
                    assertEquals(415, view.viewport!!.width)
                    assertEquals(281, view.viewport!!.height)
                }
            } finally { stale.release() }
            assertTrue(resized.prepareBuffer(owner, true) { true })
            onOwner { view.onSurfaceTextureDestroyed(buffer) }
            assertFalse(resized.prepareBuffer(owner, false) { true })
        } finally {
            onOwner { if (view.ticket != 0L) view.onSurfaceTextureDestroyed(buffer) }
            buffer.release()
            thread.quitSafely()
        }
    }

    @Test fun lightingRoundTripsSeparatelyFromAnUnchangedContourAndRespectsStoredDraft() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        val saved = DistanceWidgetSettings(holdAfterObstacle = true, holdSeconds = 4,
            tabletScene = SrSceneSettings(theme = SrTheme.Dusk, background = SrBackground.Light, strokeDp = 24)).selectSr(true)
        DistanceWidgetStore.save(context, saved)
        DistanceWidgetStore.savePreset(prefs)
        val contour = SrWire.Contour()
        val geometry = FloatArray(0)
        contour.accepted(11, 1, 30, 24, geometry, 1000)
        for (choice in SrTheme.entries) {
            val draft = saved.sr.copy(theme = choice)
            assertEquals(SrWire.Contour.SKIP, contour.plan(11, 30, draft.strokeDp, geometry, 1100, 900, true))
            val packet = SrWire.lighting(11, draft.theme.name)
            val parcel = Parcel.obtain()
            try {
                parcel.writeBundle(packet)
                parcel.setDataPosition(0)
                val decoded = parcel.readBundle()!!
                SrWire.check(decoded)
                assertEquals(11L, decoded.getLong("epoch"))
                assertEquals(choice.name, decoded.getString(SrWire.THEME_MODE))
                assertFalse(decoded.containsKey(SrWire.LIGHT_BACKGROUND))
                assertFalse(decoded.containsKey("samples"))
            } finally { parcel.recycle() }
            assertEquals(saved, DistanceWidgetStore.read(prefs))
        }
        DistanceWidgetStore.applyPreset(context, true)
        assertEquals(SrTheme.Automatic, DistanceWidgetStore.read(prefs).sr.theme)
        assertEquals(SrBackground.Dark, DistanceWidgetStore.read(prefs).sr.background)
        DistanceWidgetStore.applyPreset(context, false)
        assertEquals(saved, DistanceWidgetStore.read(prefs))
    }

    @Test fun lightFallsBackOnOlderRenderersAndReturningToDarkNeedsAFreshEngine() {
        val dark = SrSceneSettings()
        val light = dark.copy(background = SrBackground.Light)
        assertNull(light.restartReasonFrom(dark))
        assertEquals("restore_unset_status", dark.restartReasonFrom(light))
        assertNull(dark.restartReasonFrom(dark))
        assertNull(light.copy(theme = SrTheme.Night, zoom = 144, strokeDp = 8).restartReasonFrom(light))
        assertEquals("model", light.withModel(SrCar.SK24).restartReasonFrom(light))
        assertEquals("paint", light.copy(paint = SrPaint.Black).restartReasonFrom(light))
        for (supportsLight in listOf(false, true)) {
            val legacy = SrWire.attachment(42, dark.theme.name, false, supportsLight)
            assertFalse(legacy.containsKey(SrWire.LIGHT_BACKGROUND))
            assertFalse(legacy.getBoolean(SrWire.LIGHT_BACKGROUND))
        }
        val legacyLight = SrWire.attachment(42, light.theme.name, true, false)
        assertFalse(legacyLight.containsKey(SrWire.LIGHT_BACKGROUND))
        assertEquals(light.theme.name, legacyLight.getString(SrWire.THEME_MODE))
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(SrWire.attachment(42, light.theme.name, true, true))
            parcel.setDataPosition(0)
            val data = parcel.readBundle()!!
            SrWire.check(data)
            assertEquals(42L, data.getLong("epoch"))
            assertEquals(light.theme.name, data.getString(SrWire.THEME_MODE))
            assertTrue(data.getBoolean(SrWire.LIGHT_BACKGROUND))
        } finally { parcel.recycle() }
    }

    @Test fun attachParcelMapsOriginalIviPixelsToActualFloatingBounds() {
        for ((dw, dh) in listOf(1920 to 1080, 2560 to 1600, 1341 to 727)) {
            for (sr in listOf(SrSceneSettings(),
                SrSceneSettings(width = 39, height = 72, zoom = 127, panX = 18, panY = -32),
                SrSceneSettings(width = 82, height = 67, zoom = 62, panX = -13, panY = 26),
                SrSceneSettings(width = 1, height = 1, zoom = 200, panX = -100, panY = 100))) {
                val cfg = DistanceWidgetSettings(tabletScene = sr).selectSr(true)
                val actual = cfg.placement(cfg.profile.copy(sizePercent = 43), dw.toFloat(), dh.toFloat())
                val w = actual.width.roundToInt()
                val h = actual.height.roundToInt()
                val old = sr.viewport(w.toFloat(), h.toFloat(), false)
                val attach = SrWire.lighting(11, sr.theme.name)
                sr.viewportRequest(w, h).put(attach)
                val parcel = Parcel.obtain()
                val v = try {
                    parcel.writeBundle(attach)
                    parcel.setDataPosition(0)
                    val decoded = parcel.readBundle()!!
                    SrWire.check(decoded)
                    assertEquals(sr.theme.name, decoded.getString(SrWire.THEME_MODE))
                    SrWire.Viewport.read(decoded)!!
                } finally { parcel.recycle() }
                assertEquals(w, v.width)
                assertEquals(h, v.height)
                for (u in listOf(0f, .15f, .5f, 1f)) for (y in listOf(0f, .68f, 1f)) {
                    val xPx = w * (1f + (2f*u-1f)*v.scaleX() + v.shiftX()) / 2f
                    val yPx = h * (1f - (1f-2f*y)*v.scaleY() - v.shiftY()) / 2f
                    assertEquals(old.x + u*old.width, xPx, .002f)
                    assertEquals(old.y + y*old.height, yPx, .002f)
                }
            }
        }
        assertNull(SrWire.Viewport.read(SrWire.identify(2)))
        assertThrows(IllegalArgumentException::class.java) {
            SrWire.Viewport.read(Bundle().apply { putIntArray(SrWire.VIEWPORT, intArrayOf(128, 72)) })
        }
        assertThrows(IllegalArgumentException::class.java) { SrSceneSettings().viewportRequest(0, 240) }
    }

    @Test fun changesResizeOnlyFloatingProjectionAndNeverApplyZoomTwice() {
        val ctx = RuntimeEnvironment.getApplication()
        val base = DistanceWidgetSettings().selectSr(true).copy(
            tabletScene = SrSceneSettings(width = 61, height = 83, zoom = 120, panX = 16, panY = -4))
        for (role in listOf("floating", "editor", "position")) {
            val floating = role == "floating"
            val view = SrWidgetSurface(ctx, editing = role == "editor", floating = floating)
            view.layoutParams = FrameLayout.LayoutParams(377, 284)
            view.layout(0, 0, 377, 284)
            view.configure(base, 0f, 1f)
            val texture = view.getChildAt(0) as TextureView
            val buffer = ObservedTexture()
            try {
                view.onSurfaceTextureAvailable(buffer, 377, 284)
                assertEquals(if (floating) 377 to 284 else 1920 to 1080, buffer.changes.last())
                val first = view.ticket
                assertTrue(first > 0)
                assertEquals(floating, view.viewport != null)
                assertFalse(texture.getTransform(Matrix()).isIdentity)
                view.useProjection(true)
                assertEquals(floating, texture.getTransform(Matrix()).isIdentity)
                val moved = base.withScene(base.sr.copy(panY = 52))
                android.os.SystemClock.sleep(1)
                view.configure(moved, 0f, 1f)
                val updated = view.ticket
                assertEquals(floating, updated != first)
                if (floating) assertEquals(52, view.viewport!!.panY)
                val published = mutableListOf<SrSceneSettings>()
                view.target = { _, surface, scene -> if (surface != null) published += scene }
                for (theme in SrTheme.entries) {
                    val next = moved.sr.copy(strokeDp = 24, theme = theme)
                    view.configure(moved.withScene(next), 0f, 1f)
                    assertEquals(updated, view.ticket)
                    assertEquals(next, published.last())
                    view.configure(moved.withScene(next), 0f, 1f)
                }
                assertEquals(SrTheme.entries.size, published.size)
                view.configure(moved, 0f, 1f)
                assertEquals(moved.sr, published.last())
                assertEquals(updated, view.ticket)
                val originalAlpha = view.alpha
                val light = moved.withScene(moved.sr.copy(background = SrBackground.Light))
                android.os.SystemClock.sleep(1)
                view.configure(light, 0f, 1f)
                val lightTicket = view.ticket
                assertNotEquals(updated, lightTicket)
                assertEquals(light.sr, published.last())
                assertEquals(originalAlpha, view.alpha, 0f)
                view.configure(light.withScene(light.sr.copy(theme = SrTheme.Night)), 0f, 1f)
                assertEquals(lightTicket, view.ticket)
                android.os.SystemClock.sleep(1)
                view.configure(moved, 0f, 1f)
                val restored = view.ticket
                assertNotEquals(lightTicket, restored)
                assertEquals(moved.sr, published.last())
                view.onSurfaceTextureSizeChanged(buffer, 377, 284)
                assertEquals(restored, view.ticket)
                android.os.SystemClock.sleep(1)
                view.onSurfaceTextureSizeChanged(buffer, 412, 306)
                assertEquals(if (floating) 412 to 306 else 1920 to 1080, buffer.changes.last())
                assertEquals(floating, restored != view.ticket)
                if (floating) {
                    assertEquals(412, view.viewport!!.width)
                    assertEquals(306, view.viewport!!.height)
                }
                view.useProjection(false)
                assertFalse(texture.getTransform(Matrix()).isIdentity)
                android.os.SystemClock.sleep(1)
                val beforeModel = view.ticket
                view.layoutParams = FrameLayout.LayoutParams(412, 306)
                val model = moved.sr.withModel(SrCar.SK24).copy(theme = SrTheme.Night)
                view.configure(moved.withScene(model), 0f, 1f)
                assertNotEquals(beforeModel, view.ticket)
                assertEquals(model, published.last())
            } finally {
                view.onSurfaceTextureDestroyed(buffer)
                buffer.release()
            }
        }
    }
}
