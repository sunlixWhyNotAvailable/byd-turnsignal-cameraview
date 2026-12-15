package com.byd.extend

import android.app.Application
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Parcel
import android.view.TextureView
import android.widget.FrameLayout
import com.byd.extend.sr.SrWire
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SrViewportTest {
    @Test fun attachParcelMapsOriginalIviPixelsToActualFloatingBounds() {
        for ((dw, dh) in listOf(1920 to 1080, 2560 to 1600, 1341 to 727)) {
            for (sr in listOf(SrSceneSettings(),
                SrSceneSettings(width = 39, height = 72, zoom = 127, panX = 18, panY = -32),
                SrSceneSettings(width = 82, height = 67, zoom = 62, panX = -13, panY = 26),
                SrSceneSettings(width = 1, height = 1, zoom = 200, panX = -100, panY = 100))) {
                val cfg = DistanceWidgetSettings(sr = sr).selectSr(true)
                val actual = cfg.placement(cfg.profile.copy(sizePercent = 43), dw.toFloat(), dh.toFloat())
                val w = actual.width.roundToInt()
                val h = actual.height.roundToInt()
                val old = sr.viewport(w.toFloat(), h.toFloat(), false)
                val attach = SrWire.identify(11)
                sr.viewportRequest(w, h).put(attach)
                val parcel = Parcel.obtain()
                val v = try {
                    parcel.writeBundle(attach)
                    parcel.setDataPosition(0)
                    val decoded = parcel.readBundle()!!
                    SrWire.check(decoded)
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
            sr = SrSceneSettings(width = 61, height = 83, zoom = 120, panX = 16, panY = -4))
        for (role in listOf("floating", "editor", "position")) {
            val floating = role == "floating"
            val view = SrWidgetSurface(ctx, editing = role == "editor", floating = floating)
            view.layoutParams = FrameLayout.LayoutParams(377, 284)
            view.layout(0, 0, 377, 284)
            view.configure(base, 0f, 1f)
            val texture = view.getChildAt(0) as TextureView
            val buffer = SurfaceTexture(0)
            try {
                view.onSurfaceTextureAvailable(buffer, 377, 284)
                val first = view.ticket
                assertTrue(first > 0)
                assertEquals(floating, view.viewport != null)
                assertFalse(texture.getTransform(Matrix()).isIdentity)
                view.useProjection(true)
                assertEquals(floating, texture.getTransform(Matrix()).isIdentity)
                val moved = base.copy(sr = base.sr.copy(panY = 52))
                android.os.SystemClock.sleep(1)
                view.configure(moved, 0f, 1f)
                val updated = view.ticket
                assertEquals(floating, updated != first)
                if (floating) assertEquals(52, view.viewport!!.panY)
                view.configure(moved.copy(sr = moved.sr.copy(strokeDp = 8)), 0f, 1f)
                assertEquals(updated, view.ticket)
                view.onSurfaceTextureSizeChanged(buffer, 377, 284)
                assertEquals(updated, view.ticket)
                android.os.SystemClock.sleep(1)
                view.onSurfaceTextureSizeChanged(buffer, 412, 306)
                assertEquals(floating, updated != view.ticket)
                if (floating) {
                    assertEquals(412, view.viewport!!.width)
                    assertEquals(306, view.viewport!!.height)
                }
                view.useProjection(false)
                assertFalse(texture.getTransform(Matrix()).isIdentity)
            } finally {
                view.onSurfaceTextureDestroyed(buffer)
                buffer.release()
            }
        }
    }
}
