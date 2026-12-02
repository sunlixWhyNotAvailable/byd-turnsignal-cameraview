package com.byd.extend

import android.app.Application
import android.os.Bundle
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercises actual typed intake and preferences, below the untested Binder caller boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class RecordingWidgetStoreTest {
    @Test fun positionIntakeCannotWriteAppearanceOrOtherPreferences() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("settings", 0)
        preferences.edit().clear().putInt("record_widget_size", 76).putString("unrelated", "retained").commit()
        context.getSharedPreferences(MotionConfig.RECORDING_PREFS, 0).edit().clear()
            .putInt(MotionRecordingMode.KEY, MotionRecordingMode.ONCE).commit()
        assertThrows(IllegalArgumentException::class.java) {
            RecordingWidgetStore.provider(context, Bundle().apply { putInt("record_widget_size", 20) })
        }
        assertThrows(IllegalArgumentException::class.java) {
            RecordingWidgetStore.provider(context, Bundle().apply { putFloat("record_widget_x", Float.NaN) })
        }
        val result = RecordingWidgetStore.provider(context, Bundle().apply {
            putFloat("record_widget_x", .8f); putBoolean("record_widget_hidden", true)
        })
        assertEquals(.8f, RecordingWidgetStore.read(preferences).x, .0001f)
        assertTrue(RecordingWidgetStore.read(preferences).hidden)
        assertEquals(76, RecordingWidgetStore.read(preferences).size)
        assertEquals("retained", preferences.getString("unrelated", null))
        assertEquals(MotionRecordingMode.ONCE, result.getInt(RecordingWidgetStore.MODE))
        RecordingWidgetStore.validateSnapshot(result)
        result.putInt("other_setting", 1)
        assertThrows(IllegalArgumentException::class.java) { RecordingWidgetStore.validateSnapshot(result) }
    }
}
