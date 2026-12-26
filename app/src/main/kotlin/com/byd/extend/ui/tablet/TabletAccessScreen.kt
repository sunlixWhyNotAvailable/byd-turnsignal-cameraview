package com.byd.extend.ui.tablet

import com.byd.extend.*
import com.byd.extend.R
import com.byd.extend.ui.*
import com.byd.extend.ui.motion.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.text.DateFormat
import java.util.Date

@Composable
internal fun TabletAccessScreen(p: UiPalette, s: UiStrings) {
    if (LocalGuideFocus.current != null) return GuideTablet(p, s)
    val context = LocalContext.current
    val wallpaper = remember(context) { TabletWallpaperState(context, TabletAccess.prefs) }
    var vinVisible by remember { mutableStateOf(false) }
    val pin = TabletAccess.pin
    val timed = TabletAccess.timed
    val hours = TabletAccess.hours
    var shown by remember { mutableStateOf(false) }
    var setup by remember { mutableStateOf<PinSetup?>(null) }
    val owner = LocalLifecycleOwner.current
    val prompt = TabletAccess.prompt
    var promptWindow by remember { mutableStateOf<Any?>(null) }
    val busy = !TabletAccess.ready
    val focus = LocalFocusManager.current
    fun conceal() {
        vinVisible = false
        shown = false
        setup?.cancel()
        setup = null
    }
    val lifecycle = owner.lifecycle
    val window = (androidx.compose.ui.platform.LocalView.current.rootView.context as? android.app.Activity)?.window
        ?: (context as? android.app.Activity)?.window
    DisposableEffect(window) {
        val secure = android.view.WindowManager.LayoutParams.FLAG_SECURE
        val alreadySecure = (window?.attributes?.flags ?: 0) and secure != 0
        window?.addFlags(secure)
        onDispose { if (!alreadySecure) window?.clearFlags(secure) }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    promptWindow = null
                    conceal()
                }
                Lifecycle.Event.ON_RESUME -> {
                    TabletAccess.checkExpiry()
                    // A dialog window can disappear while its composition survives in the background.
                    promptWindow = Any()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); conceal() }
    }
    val lock = TabletAccess.session
    fun editPin() {
        prompt.clear()
        conceal()
        setup = PinSetup()
    }
    fun beginLock(code: String?) {
        if (busy || TabletAccess.session != null || wallpaper.importing || !TabletSession.validPin(pin)) return
        focus.clearFocus()
        conceal()
        TabletAccess.start(code)
    }
    fun activate() {
        conceal()
        TabletAccess.requested(widget = false)
        if (timed) prompt.prepare(pin) else beginLock(null)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (lock != null) {
            Section(s.resource(R.string.tablet_service), p) {
                Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 390.dp).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Outlined.Lock, null, Modifier.size(36.dp), tint = p.accent)
                    Text(s.resource(R.string.tablet_locked), color = p.text, fontSize = 20.sp)
                    if (lock.until != 0L) {
                        val end = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT,
                            s.locale).format(Date(lock.until))
                        Text(s.resource(R.string.tablet_until, end), color = p.yellow, fontSize = 14.sp)
                    }
                }
            }
        } else {
            Section(s.resource(R.string.tablet_service), p) {
                Text(s.resource(R.string.tablet_conditions),
                    Modifier.fillMaxWidth().background(p.accent.copy(alpha = if (p.dark) .22f else .12f), RoundedCornerShape(8.dp))
                        .border(1.dp, p.yellow.copy(alpha = .55f), RoundedCornerShape(8.dp)).padding(14.dp),
                    color = if (p.dark) p.yellow else p.text, fontSize = 16.sp, lineHeight = 22.sp)
                Segmented(listOf(s.resource(R.string.tablet_safe), s.resource(R.string.tablet_risky)),
                    if (timed) 1 else 0, p, Modifier.fillMaxWidth(), enabled = { !busy }) { TabletAccess.configure(it == 1, hours) }
                Text(s.resource(if (timed) R.string.tablet_risky_hint else R.string.tablet_safe_hint),
                    color = if (timed) p.red else p.yellow, fontSize = 15.sp, lineHeight = 20.sp)
                NumericSetting(s.resource(R.string.tablet_duration), hours.toString(), s.resource(R.string.tablet_hours), p,
                    { TabletAccess.configure(timed, it.toFloat().toInt()) }, range = 1f..24f, slider = true,
                    adjustable = true, wholeNumbersOnly = true, enabled = timed && !busy)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    ActionButton(s.resource(if (pin.isEmpty()) R.string.tablet_set_pin else R.string.tablet_change_pin),
                        colors = p, modifier = Modifier.weight(1f), enabled = !busy, maxLines = 2) { editPin() }
                    ActionButton(s.resource(R.string.tablet_reset_pin), colors = p, modifier = Modifier.weight(1f),
                        destructive = true, enabled = !busy && pin.isNotEmpty(), maxLines = 2) {
                        conceal()
                        TabletAccess.savePin("")
                    }
                    PinDisplay(pin, shown, p, s, Modifier.weight(1.4f), labelled = true) { shown = !shown }
                }
                ActionButton(s.resource(R.string.tablet_start), p, Modifier.fillMaxWidth(), icon = Icons.Outlined.Lock,
                    primary = true, enabled = !busy && !wallpaper.importing && pin.isNotEmpty(), onClick = { activate() })
                if (!busy) setup?.let { draft ->
                    PinSetupDialog(draft, p, s, onCancel = ::conceal) {
                        TabletAccess.savePin(it)
                        conceal()
                    }
                }
                if (promptWindow != null && !prompt.widget) key(promptWindow) {
                    prompt.code?.let { code ->
                        RecoveryCodeDialog(code, p, s, onCancel = prompt::clear, onLock = { beginLock(code) })
                    }
                }
                MotionRecordingWidgetSettingsUi(p, s, lockWidget = true)
                Text(s.resource(R.string.tablet_lock_behavior), color = p.muted, fontSize = 14.sp, lineHeight = 19.sp)
            }
            TabletWallpaperSettings(wallpaper, p, s, enabled = !busy)
            Section(s.resource(R.string.tablet_vin_title), p) {
                VinActions(TabletAccess.vin, vinVisible, p, s, { vinVisible = !vinVisible }) { read ->
                    vinVisible = false
                    TabletAccess.changeVin(read)
                }
            }
        }
    }
}

@Composable
private fun GuideTablet(p: UiPalette, s: UiStrings) {
    LazyForm(Modifier.fillMaxSize(), LocalPrimaryLazyList.current) {
        FormSection(s.resource(R.string.tablet_service), p, key = "lock") {
            val timed = LocalGuideFocus.current?.step?.example == GuideExample.Timed
            row("mode") {
                Segmented(listOf(s.resource(R.string.tablet_safe), s.resource(R.string.tablet_risky)), if (timed) 1 else 0, p,
                    Modifier.fillMaxWidth()) {}
                Text(s.resource(if (timed) R.string.tablet_risky_hint else R.string.tablet_safe_hint), color = p.yellow, fontSize = 15.sp, lineHeight = 20.sp)
            }
            row("duration") {
                NumericSetting(s.resource(R.string.tablet_duration), "3", s.resource(R.string.tablet_hours), p, {},
                    range = 1f..24f, enabled = timed)
            }
            row("pin") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionButton(s.resource(R.string.tablet_set_pin), colors = p, modifier = Modifier.weight(1f)) {}
                    ActionButton(s.resource(R.string.tablet_reset_pin), colors = p, modifier = Modifier.weight(1f),
                        enabled = false) {}
                    PinDisplay("", false, p, s, Modifier.weight(1.4f), labelled = true) {}
                }
            }
            row("start") {
                ActionButton(s.resource(R.string.tablet_start), p, Modifier.fillMaxWidth(), icon = Icons.Outlined.Lock,
                    primary = true, enabled = false) {}
            }
            row("widget") { MotionRecordingWidgetSettingsUi(p, s, lockWidget = true) }
        }
        FormSection(s.resource(R.string.tablet_wallpaper), p, key = "wallpaper") {
            row("source") {
                Segmented(listOf(R.string.tablet_standard, R.string.tablet_library, R.string.tablet_custom)
                    .map { s.resource(it) }, 0, p, Modifier.fillMaxWidth()) {}
                Text(s.resource(R.string.tablet_standard_hint), color = p.muted)
            }
        }
        FormSection(s.resource(R.string.tablet_vin_title), p, key = "vin") {
            row("read") { VinActions("", false, p, s, {}, {}) }
        }
    }
}

@Composable
private fun VinActions(vin: String, shown: Boolean, p: UiPalette, s: UiStrings, toggle: () -> Unit, change: (Boolean) -> Unit) {
    val present = vin.isNotEmpty()
    val enabled = !TabletAccess.vinBusy
    val field: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier.height(48.dp).background(p.field, RoundedCornerShape(7.dp))
            .border(1.dp, p.borderStrong, RoundedCornerShape(7.dp)).padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("VIN: " + if (shown) vin else "•".repeat(vin.length), Modifier.weight(1f), color = p.text, fontSize = 16.sp, fontFamily = FontFamily.Monospace)
            IconButton(onClick = toggle, enabled = enabled && present) {
                RevealIcon(shown, s.resource(if (shown) R.string.tablet_hide_vin else R.string.tablet_show_vin),
                    if (present) p.accent else p.muted)
            }
        }
    }
    val buttons: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionButton(s.resource(R.string.tablet_read_vin), colors = p, modifier = Modifier.weight(1f),
                primary = true, enabled = enabled && !present) { change(true) }
            ActionButton(s.resource(R.string.tablet_remove_vin), colors = p, modifier = Modifier.weight(1f),
                destructive = true, enabled = enabled && present) { change(false) }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 640.dp) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            field(Modifier.weight(1f))
            buttons(Modifier.width(304.dp))
        } else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            field(Modifier.fillMaxWidth())
            buttons(Modifier.fillMaxWidth())
        }
    }
}
