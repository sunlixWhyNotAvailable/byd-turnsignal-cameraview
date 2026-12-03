package com.byd.extend

import org.junit.Assert.*
import org.junit.Test

class RecordingWidgetGeometryTest {
    @Test fun settingsRoundTripRetainsDragHideAndAppearance() {
        val settings = MotionRecordingWidgetSettings(enabled = true, hidden = true, size = 72,
            transparency = 36, background = 0xFF010203.toInt(), alwaysColor = 0xFF123456.toInt(),
            onceColor = 0xFF654321.toInt(), borderWidth = 3, borderColor = 0xFFABCDEF.toInt(), x = .83f, y = .91f)
        assertEquals(settings, MotionRecordingWidgetSettings.read(settings.encode()))
        val moved = settings.drag(40f, -20f, 800f, 400f)
        assertEquals(.88f, moved.x, .0001f)
        assertEquals(.86f, moved.y, .0001f)
        assertTrue(moved.hidden)
        assertNull(settings.color(RecordingWidgetMode.Off))
        assertEquals(settings.alwaysColor, settings.color(RecordingWidgetMode.Always))
        assertEquals(settings.onceColor, settings.color(RecordingWidgetMode.Once))
        assertEquals(0, MotionRecordingWidgetSettings.read(mapOf("record_widget_x" to .6f)).borderWidth)
    }

    @Test fun expansionKeepsCircleInPlaceAndMenuInsideEveryEdge() {
        for (size in listOf(24, 48, 160)) for (border in listOf(0, 16))
        for (x in listOf(0f, .5f, 1f)) for (y in listOf(0f, .5f, 1f)) {
            val settings = MotionRecordingWidgetSettings(size = size, borderWidth = border, x = x, y = y)
            val layout = motionRecordingWidgetLayout(settings, 960f, 480f, 110f, 23f)
            assertEquals(x * (960 - settings.size), layout.anchorX, .0001f)
            assertEquals(y * (480 - settings.size), layout.anchorY, .0001f)
            assertTrue(layout.menuX >= 0 && layout.menuX + layout.menuWidth <= 960)
            assertTrue(layout.menuY >= 0 && layout.menuY + layout.menuHeight <= 480)
            assertTrue(layout.currentY <= layout.anchorY)
            assertTrue(layout.currentY + layout.currentHeight >= layout.anchorY + settings.size)
            assertTrue(layout.currentHeight >= 48f)
            assertTrue(layout.rowHeight >= 48f)
            assertEquals(110f, layout.labelWidth, .0001f)
            assertTrue(layout.menuWidth < 240f || size == 160)
            assertTrue(layout.labelX >= layout.menuX + layout.contentInset)
            assertTrue(layout.labelX + layout.labelWidth <= layout.menuX + layout.menuWidth - layout.contentInset + .0001f)
            assertEquals(x > .5f, layout.labelsFirst)
            assertEquals(layout.labelsFirst, layout.labelX < layout.anchorX)
            val collapsed = motionRecordingFlowBounds(layout, 0f)
            assertEquals(layout.anchorX, collapsed.left, .0001f)
            assertEquals(layout.anchorY, collapsed.top, .0001f)
            assertEquals(layout.anchorSize, collapsed.right - collapsed.left, .0001f)
            var previous = collapsed
            for (progress in listOf(.1f, .3f, .6f, 1f)) {
                val frame = motionRecordingFlowBounds(layout, progress)
                assertTrue(frame.left <= previous.left && frame.top <= previous.top)
                assertTrue(frame.right >= previous.right && frame.bottom >= previous.bottom)
                assertTrue(frame.left <= layout.anchorX && frame.right >= layout.anchorX + layout.anchorSize)
                assertTrue(frame.top <= layout.anchorY && frame.bottom >= layout.anchorY + layout.anchorSize)
                previous = frame
            }
            assertEquals(layout.menuX, previous.left, .0001f)
            assertEquals(layout.menuX + layout.menuWidth, previous.right, .0001f)
        }
    }

    @Test fun currentModeStaysAtAnchorWhileOnlyOtherModesAreOffered() {
        for (mode in RecordingWidgetMode.entries) {
            val alternatives = motionRecordingAlternatives(mode)
            assertFalse(alternatives.contains(mode))
            assertEquals(RecordingWidgetMode.entries.toSet(), (alternatives + mode).toSet())
        }
    }
}
