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
        assertEquals(3, MotionRecordingWidgetSettings.read(mapOf("record_widget_x" to .6f)).borderWidth)
    }

    @Test fun ownerAppearanceDefaultsDoNotReplaceSavedValuesOrInitialPosition() {
        val defaults = MotionRecordingWidgetSettings.read(emptyMap<String, Any>())
        assertEquals(32, defaults.size)
        assertEquals(40, defaults.transparency)
        assertEquals(3, defaults.borderWidth)
        assertEquals(0xFFFFFFFF.toInt(), defaults.borderColor)
        assertEquals(.025f, defaults.x, .00001f)
        assertEquals(.12f, defaults.y, .00001f)
        val saved = MotionRecordingWidgetSettings(size = 76, transparency = 7, borderWidth = 0,
            borderColor = 0xFF010203.toInt(), x = .4f, y = .7f)
        assertEquals(saved, MotionRecordingWidgetSettings.read(saved.encode()))
    }

    @Test fun expansionKeepsCircleInPlaceAndMenuInsideEveryEdge() {
        for (size in listOf(24, 32, 48, 160)) for (border in listOf(0, 3, 16))
        for (x in listOf(0f, .5f, 1f)) for (y in listOf(0f, .5f, 1f)) {
            val settings = MotionRecordingWidgetSettings(size = size, borderWidth = border, x = x, y = y)
            val layout = motionRecordingWidgetLayout(settings, 960f, 480f, 110f, 23f)
            if (x == .5f) assertEquals(x * (960 - settings.size), layout.anchorX, .0001f)
            if (y == .5f) assertEquals(y * (480 - settings.size), layout.anchorY, .0001f)
            assertTrue(layout.menuX >= 0 && layout.menuX + layout.menuWidth <= 960)
            assertTrue(layout.menuY >= 0 && layout.menuY + layout.menuHeight <= 480)
            assertTrue(layout.currentY <= layout.anchorY)
            assertTrue(layout.currentY + layout.currentHeight >= layout.anchorY + settings.size)
            assertTrue(layout.currentHeight >= settings.size)
            assertTrue(layout.currentHeight >= 23f)
            assertEquals(layout.anchorY + settings.size / 2, layout.currentY + layout.currentHeight / 2, .0001f)
            assertTrue(layout.anchorX > layout.menuX)
            assertTrue(layout.anchorX + settings.size < layout.menuX + layout.menuWidth)
            assertTrue(layout.anchorY > layout.menuY)
            assertTrue(layout.anchorY + settings.size < layout.menuY + layout.menuHeight)
            val rows = (listOf(layout.currentY to layout.currentHeight) +
                (0..1).map { layout.alternativeY(it) to layout.rowHeight }).sortedBy { it.first }
            val centers = rows.map { (top, height) -> top + height / 2 }
            assertEquals("size=$size border=$border x=$x y=$y",
                centers[1] - centers[0], centers[2] - centers[1], .0001f)
            assertTrue(layout.rowHeight >= 23f)
            if (size <= 48) assertTrue(layout.rowHeight >= 48f)
            rows.zipWithNext().forEach { (first, second) ->
                assertTrue(first.first + first.second <= second.first + .0001f)
            }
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

    @Test fun compactOwnerMenuKeepsSmallOuterVerticalMarginsAtEveryCorner() {
        for (x in listOf(0f, 1f)) for (y in listOf(0f, 1f)) {
            val settings = MotionRecordingWidgetSettings(x = x, y = y)
            val layout = motionRecordingWidgetLayout(settings, 1280f, 604f, 100f, 20f)
            assertTrue(layout.menuHeight < 150f)
            val first = minOf(layout.currentY, layout.alternativeY(0))
            val last = maxOf(layout.currentY + layout.currentHeight,
                layout.alternativeY(1) + layout.rowHeight)
            assertTrue(first - layout.menuY in 3f..6f)
            assertTrue(layout.menuY + layout.menuHeight - last in 3f..6f)
            assertTrue(layout.anchorX - layout.menuX >= 11f)
            assertTrue(layout.menuX + layout.menuWidth - layout.anchorX - settings.size >= 11f)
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
