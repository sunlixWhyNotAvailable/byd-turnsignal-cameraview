package com.byd.extend.ui.distance

import android.os.Bundle
import androidx.compose.material.icons.Icons
import androidx.compose.ui.draw.alpha
import com.byd.extend.ui.icons.FileDownload
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.byd.extend.*
import com.byd.extend.R
import com.byd.extend.sr.SrWire
import com.byd.extend.ui.*
import org.json.JSONObject

private val sceneSaver = Saver<SrSceneSettings, String>(
    save = { it.encode().toString() }, restore = { SrSceneSettings.decode(JSONObject(it)) })

@Composable
internal fun SrSceneDialog(
    settings: DistanceWidgetSettings, radius: Float, palette: UiPalette,
    strings: UiStrings, ready: Boolean, onManage: () -> Unit, onDismiss: () -> Unit, onSave: (SrSceneSettings) -> Unit,
) {
    var busy by remember(ready) { mutableStateOf(false) }
    val editable = ready && !busy
    var draft by rememberSaveable(settings.target, stateSaver = sceneSaver) { mutableStateOf(settings.sr) }
    var reset by rememberSaveable { mutableIntStateOf(0) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize(.95f)) {
            Column(Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(10.dp)).padding(16.dp)) {
                Text(strings.distanceText(R.string.distance_sr_settings), color = palette.text,
                    fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
                Row(Modifier.fillMaxWidth().weight(1f).padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(Modifier.weight(.35f).fillMaxHeight().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DistanceActionButton(strings.distanceText(R.string.adas_installation),
                            Icons.Outlined.FileDownload, palette, Modifier.fillMaxWidth(), primary = true,
                            maxLines = 2, onClick = onManage)
                        SrGroup(strings.distanceText(R.string.distance_car_choose), palette, ready)
                        ChoiceField(strings.distanceText(R.string.distance_car_model), SrCar.entries.map { it.name },
                            draft.model.ordinal, { draft = draft.withModel(SrCar.entries[it]) }, palette, enabled = editable)
                        val paints = draft.model.paints
                        ChoiceField(strings.distanceText(R.string.distance_car_color), paints.map { strings.distanceText(it.label) },
                            paints.indexOf(draft.paint), { draft = draft.copy(paint = paints[it]) }, palette, enabled = editable)
                        SrGroup(strings.distanceText(R.string.distance_sr_theme), palette, ready)
                        ChoiceField("", SrTheme.entries.map { strings.distanceText(it.label) }, draft.theme.ordinal,
                            { draft = draft.copy(theme = SrTheme.entries[it]) }, palette, enabled = editable)
                        Row(Modifier.fillMaxWidth().alpha(if (ready) 1f else .5f), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(strings.distanceText(R.string.distance_sr_background), color = palette.text,
                                fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Segmented(SrBackground.entries.map { strings.distanceText(it.label) },
                                draft.background.ordinal, palette, Modifier.weight(1f), enabled = { editable }) {
                                draft = draft.copy(background = SrBackground.entries[it])
                            }
                        }
                        key(reset) {
                            SrGroup(strings.distanceText(R.string.distance_sr_framing), palette, ready)
                            SrSlider(strings.distanceText(R.string.distance_sr_width), draft.width, 1..100, palette, ready) {
                                draft = draft.copy(width = it)
                            }
                            SrSlider(strings.distanceText(R.string.distance_sr_height), draft.height, 1..100, palette, ready) {
                                draft = draft.copy(height = it)
                            }
                            SrSlider(strings.distanceText(R.string.distance_sr_zoom), draft.zoom, 20..200, palette, ready) {
                                draft = draft.copy(zoom = it)
                            }
                            SrSlider(strings.distanceText(R.string.position_horizontal), draft.panX, -100..100, palette, ready) {
                                draft = draft.copy(panX = it)
                            }
                            SrSlider(strings.distanceText(R.string.position_vertical), draft.verticalPan, -100..100, palette, ready) {
                                draft = draft.withVerticalPan(it)
                            }
                            SrGroup(strings.distanceText(R.string.distance_widget_zones), palette, ready)
                            SrSlider(strings.distanceText(R.string.distance_sr_offset), draft.offset, 0..100, palette, ready) {
                                draft = draft.copy(offset = it)
                            }
                            SrSlider(strings.distanceText(R.string.distance_sr_stroke), draft.strokeDp, SrSceneSettings.STROKE_DP, palette, ready, "dp") {
                                draft = draft.copy(strokeDp = it)
                            }
                        }
                    }
                    Column(Modifier.weight(.65f).fillMaxHeight().clip(RoundedCornerShape(8.dp))
                        .background(palette.panelAlt).padding(8.dp)) {
                        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            if (!ready) {
                                AdasRequiredMessage(palette, strings, onManage)
                                return@BoxWithConstraints
                            }
                            val aspect = SrSceneSettings.ASPECT
                            val w = minOf(maxWidth.value, maxHeight.value * aspect)
                            SrLiveView(settings.withScene(draft), radius, Modifier.size(w.dp, (w / aspect).dp),
                                1f, palette, strings, onManage, editing = true) { busy = it }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    DistanceActionButton(strings.distanceText(R.string.distance_sr_reset), palette = palette,
                        modifier = Modifier.weight(.35f), maxLines = 2, enabled = editable) {
                        draft = SrSceneSettings()
                        reset++
                    }
                    DistanceActionButton(strings.distanceText(R.string.calls_save), palette = palette, primary = true,
                        modifier = Modifier.weight(.325f), enabled = editable) { onSave(draft) }
                    DistanceActionButton(strings.distanceText(R.string.update_dialog_close), palette = palette,
                        modifier = Modifier.weight(.325f), onClick = onDismiss)
                }
            }
        }
    }
}

@Composable
private fun SrGroup(title: String, palette: UiPalette, enabled: Boolean) {
    Text(title.uppercase(), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.muted,
        modifier = Modifier.fillMaxWidth().alpha(if (enabled) 1f else .5f).background(palette.panelAlt, RoundedCornerShape(5.dp)).padding(8.dp))
}

@Composable
private fun SrSlider(title: String, value: Int, range: IntRange, palette: UiPalette,
                     enabled: Boolean, unit: String = "%", change: (Int) -> Unit) {
    Column(Modifier.alpha(if (enabled) 1f else .5f)) {
        Text(title, color = palette.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        NumericSetting(title, value.toString(), unit, palette,
            { it.toFloatOrNull()?.let { number -> change(number.toInt().coerceIn(range)) } },
            range = range.first.toFloat()..range.last.toFloat(), adjustable = true, slider = true,
            enabled = enabled, showLabel = false, inputWidth = 54.dp, compactSuffix = true)
    }
}

@Composable
internal fun SrLiveView(settings: DistanceWidgetSettings, radius: Float, modifier: Modifier, scale: Float,
    palette: UiPalette, strings: UiStrings, onManage: () -> Unit, editing: Boolean = false, onBusy: (Boolean) -> Unit = {}) {
    val status = DistanceWidgetUiFeed.scene
    var widget by remember { mutableStateOf<SrWidgetSurface?>(null) }
    var state by remember { mutableIntStateOf(SrWire.LOADING) }
    val busy = status.vehicleOn && (state == SrWire.LOADING || state == SrWire.HIDDEN)
    LaunchedEffect(busy) { onBusy(busy) }
    LaunchedEffect(status, widget) {
        val active = widget ?: return@LaunchedEffect
        if (status.target == active.ticket && status.target > 0 && status.stage > 0) active.updateStage(status.stage, status.epoch)
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        AndroidView(factory = { context ->
            SrWidgetSurface(context, editing).also { view ->
                widget = view
                view.target = { id, surface, sr ->
                    DistanceWidgetUiFeed.previewTarget(Bundle().apply {
                        putLong("target", id)
                        putParcelable("surface", surface)
                        if (surface != null) putBinder(SrWire.DETACH_ACK, view.textureOwner)
                        putString("settings", sr.encode().toString())
                    })
                }
                view.stalled = { id, token, message -> DistanceWidgetUiFeed.previewTarget(Bundle().apply {
                    putLong("target", id)
                    putLong("epoch", token)
                    putString("stall", message)
                }) }
                view.presented = { id, token, count, stamp -> DistanceWidgetUiFeed.previewTarget(Bundle().apply {
                    putLong("target", id)
                    putLong("epoch", token)
                    putLong("presented", count)
                    putLong("stamp", stamp)
                }) }
                view.status = { state = it }
            }
        }, modifier = Modifier.fillMaxSize(), update = { it.configure(settings, radius, scale) })
        if (!status.vehicleOn || state != SrWire.READY) {
            Column(Modifier.fillMaxSize().background(Color(0xff11151b)), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (status.target == widget?.ticket && status.vehicleOn && status.cause == "install") {
                    AdasRequiredMessage(palette, strings, onManage)
                    return@Column
                }
                if (busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                Text(strings.distanceText(when {
                    !status.vehicleOn -> R.string.distance_sr_power
                    busy -> R.string.distance_sr_reloading
                    else -> R.string.distance_sr_ended
                }), fontSize = 14.sp, color = Color.White)
                if (status.vehicleOn && state == SrWire.ERROR) {
                    DistanceActionButton(strings.distanceText(R.string.distance_sr_retry), palette = palette) { widget?.request() }
                }
            }
        }
    }
}
