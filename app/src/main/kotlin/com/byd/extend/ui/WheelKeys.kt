package com.byd.extend.ui

import android.content.SharedPreferences
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.byd.extend.R
import com.byd.extend.SteeringKeyTraining
import com.byd.extend.WeatherRefreshAccessibilityService
import java.util.function.Consumer

internal val LocalWheelKeys = staticCompositionLocalOf<WheelKeys?> { null }
internal data class WheelTrainingRequest(val expected: Int? = null)

internal class WheelKeys(private val preferences: SharedPreferences) {
    var keys by mutableStateOf(SteeringKeyTraining.load(preferences))
        private set
    var request by mutableStateOf<WheelTrainingRequest?>(null)
    var reminder by mutableStateOf<Int?>(null)
    var deleting by mutableStateOf<SteeringKeyTraining?>(null)

    fun reload() { keys = SteeringKeyTraining.load(preferences) }

    fun assigned(code: Int) {
        if (SteeringKeyTraining.validCode(code) && SteeringKeyTraining.find(keys, code) == null) {
            reminder = code
        }
    }

    fun save(key: SteeringKeyTraining): Boolean {
        if (!SteeringKeyTraining.save(preferences, key)) return false
        reload()
        return true
    }

    fun remove(key: SteeringKeyTraining) {
        SteeringKeyTraining.remove(preferences, key.shortCode)
        reload()
    }
}

private val oemNames by lazy {
    KeyEvent::class.java.fields.filter {
        it.name.startsWith("KEYCODE_AUTO_") && it.type == Int::class.javaPrimitiveType &&
            java.lang.reflect.Modifier.isStatic(it.modifiers)
    }.mapNotNull { field -> runCatching { field.getInt(null) to field.name }.getOrNull() }
        .groupBy({ it.first }, { it.second })
}

private fun nativeName(code: Int, strings: UiStrings): String {
    val platform = KeyEvent.keyCodeToString(code)
    val aliases = oemNames[code].orEmpty()
    val name = if (aliases.isEmpty() || platform in aliases) platform else aliases.singleOrNull()
        ?: return strings.resource(R.string.wheel_unknown)
    return when (name) {
        "KEYCODE_VOLUME_MUTE", "KEYCODE_AUTO_VOLUME_MUTE" -> strings.resource(R.string.wheel_mute)
        "KEYCODE_MUTE" -> strings.resource(R.string.wheel_mic_mute)
        "KEYCODE_AUTO_MEDIA_VOICE", "KEYCODE_VOICE_ASSIST" -> strings.resource(R.string.voice_control)
        else -> if (name.startsWith("KEYCODE_") && name != "KEYCODE_UNKNOWN")
            name.removePrefix("KEYCODE_").removePrefix("AUTO_").replace('_', ' ')
        else strings.resource(R.string.wheel_unknown)
    }
}

private fun description(code: Int, strings: UiStrings) =
    strings.resource(R.string.wheel_name_code, nativeName(code, strings), code)

@Composable
internal fun FormScope.WheelKeySettings(keys: WheelKeys?, colors: UiPalette, strings: UiStrings): FormScope =
    FormSection(strings.resource(R.string.wheel_keys), colors, key = "wheel-keys") {
        if (keys == null && LocalGuideFocus.current == null) return@FormSection this
        row("learn") {
            ActionButton(strings.resource(R.string.wheel_remember), colors,
                icon = Icons.Outlined.Add, primary = true) { keys?.request = WheelTrainingRequest() }
        }
        if (keys == null || keys.keys.isEmpty()) row("empty") {
            Text(strings.resource(R.string.wheel_empty), color = colors.muted, fontSize = 14.sp)
        }
        if (keys == null) return@FormSection this
        keys.keys.forEach { key ->
            row("button-${key.shortCode}") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(description(key.shortCode, strings), color = colors.text, fontWeight = FontWeight.SemiBold)
                        if (key.alias.isNotBlank()) Text(key.alias, color = colors.text)
                        for ((label, code) in listOf(R.string.calls_press_double to key.doubleCode,
                            R.string.calls_press_hold to key.holdCode)) {
                            if (code > 0) Text("${strings.resource(label)} · ${description(code, strings)}",
                                color = colors.muted, fontSize = 13.sp)
                        }
                    }
                    androidx.compose.material3.IconButton(onClick = {
                        keys.request = WheelTrainingRequest(key.shortCode)
                    }) {
                        androidx.compose.material3.Icon(Icons.Outlined.Edit,
                            strings.resource(R.string.motion_edit), tint = colors.accent)
                    }
                    androidx.compose.material3.IconButton(onClick = { keys.deleting = key }) {
                        androidx.compose.material3.Icon(Icons.Outlined.Delete,
                            strings.resource(R.string.motion_delete), tint = colors.red)
                    }
                }
            }
        }
        this
    }

@Composable
private fun WheelDialog(title: String, colors: UiPalette, dismiss: () -> Unit,
    body: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = RoundedCornerShape(10.dp)
        Column(Modifier.padding(16.dp).widthIn(max = 560.dp).fillMaxWidth().clip(shape)
            .background(colors.surface).border(1.dp, colors.border, shape)
            .verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, color = colors.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            body()
        }
    }
}

@Composable
internal fun WheelKeyDialogs(keys: WheelKeys, colors: UiPalette, strings: UiStrings, openSettings: () -> Unit) {
    keys.reminder?.let { code ->
        WheelDialog(strings.resource(R.string.wheel_assigned), colors, { keys.reminder = null }) {
            Text(strings.resource(R.string.wheel_advice), color = colors.text)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionButton(strings.resource(R.string.wheel_train), colors, Modifier.weight(1f), primary = true) {
                    keys.reminder = null
                    openSettings()
                    keys.request = WheelTrainingRequest(code)
                }
                ActionButton(strings.resource(R.string.wheel_later), colors, Modifier.weight(1f)) { keys.reminder = null }
            }
        }
    }
    keys.deleting?.let { key ->
        WheelDialog(strings.resource(R.string.wheel_remove), colors, { keys.deleting = null }) {
            Text(description(key.shortCode, strings), color = colors.text)
            Text(strings.resource(R.string.wheel_remove_hint), color = colors.muted)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionButton(strings.resource(R.string.motion_delete), colors, Modifier.weight(1f), destructive = true) {
                    keys.remove(key)
                    keys.deleting = null
                }
                ActionButton(strings.resource(R.string.cancel), colors, Modifier.weight(1f)) { keys.deleting = null }
            }
        }
    }
    keys.request?.let { request -> key(request) { WheelTrainingDialog(request, keys, colors, strings) } }
}

@Composable
private fun WheelTrainingDialog(request: WheelTrainingRequest, keys: WheelKeys, colors: UiPalette, strings: UiStrings) {
    val context = LocalContext.current
    var step by remember { mutableIntStateOf(0) }
    var short by remember { mutableIntStateOf(SteeringKeyTraining.SKIP) }
    var double by remember { mutableIntStateOf(SteeringKeyTraining.SKIP) }
    var hold by remember { mutableIntStateOf(SteeringKeyTraining.SKIP) }
    var device by remember { mutableIntStateOf(-1) }
    var alias by remember { mutableStateOf("") }
    var conflict by remember { mutableStateOf(false) }
    var candidate by remember(step) { mutableStateOf<KeyEvent?>(null) }
    var wrongKey by remember(step) { mutableStateOf(false) }
    var connected by remember { mutableStateOf(WeatherRefreshAccessibilityService.isConnected()) }
    DisposableEffect(Unit) {
        val listener = WeatherRefreshAccessibilityService.ConnectionListener { connected = it }
        WeatherRefreshAccessibilityService.addConnectionListener(listener)
        onDispose { WeatherRefreshAccessibilityService.removeConnectionListener(listener) }
    }
    if (step < 3) {
        DisposableEffect(step) {
            var down: KeyEvent? = null
            var longReported = false
            var lastUp: Long? = null
            val observer = Consumer<KeyEvent> { event ->
                val code = event.keyCode
                if (!SteeringKeyTraining.validCode(code) || (step > 0 && event.deviceId != device)) {
                    return@Consumer
                }
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    down = KeyEvent(event)
                    longReported = event.isLongPress
                } else if (down?.keyCode == code && down?.downTime == event.downTime && !event.isCanceled) {
                    longReported = longReported || event.isLongPress ||
                        event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()
                    if (event.action == KeyEvent.ACTION_UP) {
                        down = null
                        when (step) {
                            0 -> {
                                wrongKey = request.expected != null && request.expected != code
                                candidate = KeyEvent(event).takeIf { !longReported && !wrongKey }
                            }
                            1 -> {
                                val paired = lastUp?.let {
                                    event.downTime - it in 0..WeatherRefreshAccessibilityService.steeringMultiPressTimeout().toLong()
                                } == true
                                if (!longReported && (code != short || paired)) candidate = KeyEvent(event)
                                lastUp = event.eventTime.takeIf { code == short && !longReported }
                            }
                            2 -> if (longReported || code != short) candidate = KeyEvent(event)
                        }
                    }
                }
            }
            WeatherRefreshAccessibilityService.observeWheelKeys(context, observer)
            onDispose { WeatherRefreshAccessibilityService.stopObservingWheelKeys(observer) }
        }
    }
    val titles = listOf(R.string.wheel_short, R.string.calls_press_double, R.string.calls_press_hold, R.string.wheel_alias)
    WheelDialog(strings.resource(titles[step]), colors, { keys.request = null }) {
        if (step < 3) {
            Text(strings.resource(listOf(R.string.wheel_do_short, R.string.wheel_do_double,
                R.string.wheel_do_hold)[step]), color = colors.text)
            if (!connected) Text(strings.resource(R.string.wheel_access), color = colors.muted)
            if (step > 0) Text(strings.resource(R.string.wheel_optional), color = colors.muted, fontSize = 14.sp)
            if (wrongKey) Text(strings.resource(R.string.wheel_wrong, request.expected!!), color = colors.red)
            candidate?.let { Text(description(it.keyCode, strings), color = colors.accent, fontWeight = FontWeight.SemiBold) }
        } else {
            Text(description(short, strings), color = colors.text)
            OutlinedTextField(value = alias, onValueChange = { alias = it.take(SteeringKeyTraining.MAX_NAME) },
                singleLine = true, label = { Text(strings.resource(R.string.wheel_alias)) },
                modifier = Modifier.fillMaxWidth(), textStyle = TextStyle(color = colors.text))
            if (conflict) Text(strings.resource(R.string.wheel_conflict), color = colors.red)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton(strings.resource(if (step == 3) R.string.calls_save else R.string.wheel_next),
                colors, Modifier.weight(1f), primary = true, enabled = step == 3 || candidate != null) {
                when (step) {
                    0 -> candidate?.let {
                        short = it.keyCode
                        device = it.deviceId
                        alias = keys.keys.find { key -> key.shortCode == short }?.alias.orEmpty()
                        step++
                    }
                    1 -> candidate?.let { double = it.keyCode; step++ }
                    2 -> candidate?.let { hold = it.keyCode; step++ }
                    3 -> {
                        val valid = runCatching { SteeringKeyTraining(short, double, hold, alias.trim()) }.getOrNull()
                        if (valid != null && keys.save(valid)) keys.request = null else conflict = true
                    }
                }
            }
            if (step == 1 || step == 2) ActionButton(strings.resource(R.string.wheel_skip),
                colors, Modifier.weight(1f)) { step++ }
            ActionButton(strings.resource(R.string.cancel), colors, Modifier.weight(1f)) { keys.request = null }
        }
    }
}
