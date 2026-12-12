package com.byd.extend.ui.motion

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MotionTemplateTest {
    @Test fun resizeAfterReopeningAtBothEdgesStaysInsideTheCanvas() {
        for (width in listOf(.2f, .21f, 1f)) {
            val block = MotionText(width = width).placed(1f, 0f)
            val template = MotionTemplate("saved", background = "lens", texts = listOf(block))
            val raw = MotionTemplateCodec.write(MotionTemplates().save(template), null)
            val reopened = MotionTemplateCodec.read(raw) { _, error -> throw error }.active().texts.single()
            for (left in listOf(true, false)) for (delta in listOf(-1f, 0f, 1f)) {
                val resized = reopened.resized(left, delta)
                assertTrue(resized.width >= .2f && resized.x >= 0f && resized.x + resized.width <= 1f)
            }
        }
    }

    @Test fun unreadableRowsLeaveGoodRowsVisibleAndBlockReplacement() {
        val library = MotionTemplates().save(MotionTemplate("saved", background = "iris"))
        val json = JSONObject(MotionTemplateCodec.write(library, null))
        json.getJSONArray("saved").getJSONObject(0).put("future", 42)
        val raw = json.toString()
        val loaded = MotionTemplateCodec.read(raw) { _, error -> throw error }
        val next = JSONObject(MotionTemplateCodec.write(loaded.copy(activeId = "base:lens"), raw))
        assertEquals(42, next.getJSONArray("saved").getJSONObject(0).getInt("future"))
        json.getJSONArray("saved").put(JSONObject())
        val errors = mutableListOf<Exception>()
        val damaged = MotionTemplateCodec.read(json.toString()) { _, error -> errors.add(error) }
        assertEquals(1, errors.size)
        assertEquals("saved", damaged.active().id)
        assertThrows(IllegalStateException::class.java) {
            MotionTemplateCodec.write(damaged.save(MotionTemplate("new", background = "owl")), json.toString())
        }
        assertFalse(MotionTemplateCodec.read(null) { _, error -> throw error }.readOnly)
        assertTrue(MotionTemplateCodec.read("{") { _, error -> errors.add(error) }.readOnly)
    }
}
