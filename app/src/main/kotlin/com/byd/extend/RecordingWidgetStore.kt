package com.byd.extend

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle

/** Appearance belongs to app preferences. The helper may write only position and manual hiding. */
internal object RecordingWidgetStore {
    const val MODE = "record_widget_mode"
    private val presetKeys = MotionRecordingWidgetSettings().encode().keys - "record_widget_hidden"
    @JvmStatic fun transferKeys(): Set<String> = presetKeys
    @JvmStatic fun exportValues(preferences: SharedPreferences): Map<String, Any> =
        read(preferences).encode().filterKeys { it in presetKeys }

    @JvmStatic fun validateSnapshot(snapshot: Bundle) {
        val expected = MotionRecordingWidgetSettings().encode() + (MODE to 0)
        require(snapshot.keySet() == expected.keys) { "Invalid recording widget snapshot keys" }
        expected.forEach { (key, value) ->
            require(value.javaClass.isInstance(snapshot.get(key))) { "Invalid recording widget snapshot type: $key" }
        }
        MotionRecordingMode.validate(snapshot.getInt(MODE))
    }
    fun refresh(context: Context) = CameraHelperService.recordingWidgetSettingsChanged(context)
    @JvmStatic fun read(preferences: SharedPreferences) = MotionRecordingWidgetSettings.read(preferences.all)

    fun save(context: Context, requested: MotionRecordingWidgetSettings): Boolean = try {
        val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val current = read(preferences)
        val values = requested.copy(x = current.x, y = current.y, hidden = current.hidden).encode()
        check(CameraRuntimePreferences.apply(preferences, bundle(values))) { "Recording widget appearance was not persisted" }
        notifyRuntime(context)
        refresh(context)
        true
    } catch (failure: Exception) {
        com.byd.extend.remote.CameraViewingDiagnostics.initializeApp(context)
        com.byd.extend.remote.CameraViewingDiagnostics.failure("recording_widget_save", "shared", failure)
        android.widget.Toast.makeText(context, AppLanguage.localizedContext(context,
            AppLanguage.read(context.getSharedPreferences("settings", 0))).getString(R.string.motion_save_error),
            android.widget.Toast.LENGTH_LONG).show()
        false
    }

    @JvmStatic fun notifyRuntime(context: Context) {
        val data = android.os.Parcel.obtain()
        val reply = android.os.Parcel.obtain()
        try {
            val helper = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                .invoke(null, TurnSignalShellProtocol.SERVICE_NAME) as? android.os.IBinder ?: return
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR)
            data.writeBundle(provider(context, null))
            check(helper.transact(TurnSignalShellProtocol.TX_RECORDING_WIDGET_REFRESH, data, reply, 0)) { "Widget update rejected" }
            reply.readException()
        } catch (failure: Exception) {
            com.byd.extend.remote.CameraViewingDiagnostics.initializeApp(context)
            com.byd.extend.remote.CameraViewingDiagnostics.failure("recording_widget_notify", "shared", failure)
        } finally { data.recycle(); reply.recycle() }
    }

    @JvmStatic fun provider(context: Context, changes: Bundle?): Bundle {
        val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (changes != null) {
            for (key in changes.keySet()) {
                val value = changes.get(key)
                require((key == "record_widget_hidden" && value is Boolean) ||
                    (key == "record_widget_x" || key == "record_widget_y") && value is Float && value.isFinite() && value in 0f..1f) {
                    "Invalid recording widget position/hidden update: $key"
                }
            }
            check(CameraRuntimePreferences.apply(preferences, changes)) { "Recording widget position was not persisted" }
        }
        val result = bundle(read(preferences).encode())
        result.putInt(MODE, MotionRecordingMode.read(context.getSharedPreferences(MotionConfig.RECORDING_PREFS, Context.MODE_PRIVATE)))
        return result
    }

    private fun bundle(values: Map<String, Any>) = Bundle().apply {
        values.forEach { (key, value) -> when(value) {
            is Int -> putInt(key, value)
            is Boolean -> putBoolean(key, value)
            is Float -> putFloat(key, value)
        } }
    }
}
