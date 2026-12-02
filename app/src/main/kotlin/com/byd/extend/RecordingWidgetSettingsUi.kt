package com.byd.extend

import com.byd.extend.ui.*
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun MotionRecordingWidgetSettingsUi(palette: UiPalette, strings: UiStrings) {
    val context = LocalContext.current
    val preferences = remember { context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE) }
    var widget by remember { mutableStateOf(RecordingWidgetStore.read(preferences)) }
    DisposableEffect(preferences) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> widget = RecordingWidgetStore.read(preferences) }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    var edit by rememberSaveable { mutableStateOf(false) }
    var permission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        permission = Settings.canDrawOverlays(context)
        RecordingWidgetStore.refresh(context)
    }
    fun requestPermission() {
        try {
            launcher.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
        } catch (failure: RuntimeException) {
            com.byd.extend.remote.CameraViewingDiagnostics.initializeApp(context)
            com.byd.extend.remote.CameraViewingDiagnostics.failure("widget_overlay_permission_open_failed", "shared", failure)
            android.widget.Toast.makeText(context, strings.resource(R.string.motion_record_widget_error), android.widget.Toast.LENGTH_LONG).show()
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                SwitchLine(strings.resource(R.string.motion_record_widget), strings.resource(R.string.motion_record_widget_hint),
                    widget.enabled, { enabled ->
                        if (RecordingWidgetStore.save(context, widget.copy(enabled = enabled)) &&
                            enabled && !Settings.canDrawOverlays(context)) requestPermission()
                    }, palette)
            }
            ActionButton(strings.resource(R.string.motion_record_widget_appearance), colors = palette,
                modifier = Modifier.width(190.dp)) { edit = true }
        }
        if (widget.enabled && !permission) ActionButton(strings.resource(R.string.motion_record_widget_permission),
            colors = palette, onClick = ::requestPermission)
    }
    if (edit) RecordingWidgetAppearance(palette, strings) { edit = false }
}

@Composable
private fun RecordingWidgetAppearance(palette: UiPalette, strings: UiStrings, onClose: () -> Unit) {
    val context = LocalContext.current
    var state by remember { mutableStateOf(RecordingWidgetStore.read(context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE))) }
    var picking by remember { mutableIntStateOf(-1) }
    DisposableEffect(context) {
        CameraHelperService.recordingWidgetEditor(context, true)
        onDispose { CameraHelperService.recordingWidgetEditor(context, false) }
    }
    fun update(next: MotionRecordingWidgetSettings) { state = next }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val focus = LocalFocusManager.current
        Column(Modifier.width(860.dp).heightIn(max = 620.dp).background(palette.surface, RoundedCornerShape(8.dp))
            .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp)).padding(18.dp)) {
            Text(strings.resource(R.string.motion_record_widget_appearance), color = palette.text,
                fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Row(Modifier.weight(1f, fill = false).heightIn(min = 280.dp).padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    RecordingWidgetNumber(strings.resource(R.string.motion_record_widget_size), state.size, 24f..160f,
                        "dp", palette) { update(state.copy(size = it)) }
                    RecordingWidgetNumber(strings.resource(R.string.motion_record_widget_transparency), state.transparency,
                        0f..100f, "%", palette) { update(state.copy(transparency = it)) }
                    RecordingWidgetNumber(strings.resource(R.string.mirror_border_width), state.borderWidth, 0f..16f,
                        "dp", palette) { update(state.copy(borderWidth = it)) }
                    RecordingColorLine(palette, strings, state.borderColor,
                        strings.resource(R.string.mirror_border_color)) { picking = 3 }
                    RecordingColorLine(palette, strings, state.background,
                        strings.resource(R.string.motion_record_widget_background)) { picking = 0 }
                    RecordingColorLine(palette, strings, state.alwaysColor,
                        strings.resource(R.string.motion_record_widget_always_color)) { picking = 1 }
                    RecordingColorLine(palette, strings, state.onceColor,
                        strings.resource(R.string.motion_record_widget_once_color)) { picking = 2 }
                    Text(strings.resource(R.string.motion_record_widget_gestures), color = palette.muted, fontSize = 13.sp)
                }
                BoxWithConstraints(Modifier.width(220.dp).fillMaxHeight()
                    .background(palette.background, RoundedCornerShape(8.dp)).padding(12.dp)) {
                    val sampleScale = minOf(1f, ((maxHeight - 104.dp) / 3 / 160.dp).coerceAtLeast(.1f))
                    val sampleSize = state.size.dp * sampleScale
                    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(strings.resource(R.string.motion_show), color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        RecordingWidgetMode.entries.forEach { mode ->
                            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)) {
                                AndroidView(factory = { RecordingModeCircle(it) }, update = {
                                    it.bind(state, mode, sampleScale); it.alpha = 1f - state.transparency / 100f
                                    it.contentDescription = strings.resource(mode.title)
                                }, modifier = Modifier.size(sampleSize))
                                Text(strings.resource(mode.title), color = palette.text, fontSize = 14.sp)
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionButton(strings.resource(R.string.calls_save), colors = palette, primary = true,
                    modifier = Modifier.weight(1f)) {
                    focus.clearFocus()
                    if (RecordingWidgetStore.save(context, state)) onClose()
                }
                ActionButton(strings.resource(R.string.motion_close), colors = palette,
                    modifier = Modifier.weight(1f), onClick = onClose)
            }
        }
    }
    if (picking >= 0) {
        val colors = listOf(state.background, state.alwaysColor, state.onceColor, state.borderColor)
        val titles = listOf(R.string.motion_record_widget_background, R.string.motion_record_widget_always_color,
            R.string.motion_record_widget_once_color, R.string.mirror_border_color)
        MirrorBorderColorPicker(palette, strings, colors[picking], onDismiss = { picking = -1 }, onSelect = { color ->
            update(when (picking) { 0 -> state.copy(background = color); 1 -> state.copy(alwaysColor = color)
                2 -> state.copy(onceColor = color); else -> state.copy(borderColor = color) })
            picking = -1
        }, title = strings.resource(titles[picking]))
    }
}

@Composable
private fun RecordingWidgetNumber(title: String, value: Int, range: ClosedFloatingPointRange<Float>,
    suffix: String, palette: UiPalette, onChange: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        NumericSetting(title, value.toString(), suffix, palette, { onChange(it.toFloat().toInt()) },
            range = range, slider = true, adjustable = true, showLabel = false,
            inputWidth = 64.dp)
    }
}

@Composable
private fun RecordingColorLine(palette: UiPalette, strings: UiStrings, color: Int, title: String, onPick: () -> Unit) =
    MirrorBorderColorLine(palette, strings, color, onPick, title)
