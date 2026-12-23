package com.byd.extend.ui.tablet

import com.byd.extend.*
import com.byd.extend.R
import com.byd.extend.ui.*
import com.byd.extend.ui.motion.*
import com.byd.extend.ui.icons.Visibility

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// Each opening owns a fresh entry. PINs never go into saved instance state.
internal class UnlockEntry(now: Long) {
    var deadline by mutableLongStateOf(now + 10_000L)
        private set
    var digits by mutableStateOf("")
        private set
    var wrong by mutableStateOf(false)
        private set

    fun touch(now: Long) { deadline = now + 10_000L }
    fun expire(now: Long): Boolean {
        if (now < deadline) return false
        clear()
        return true
    }
    fun digit(value: Char, now: Long) {
        touch(now)
        if (value in '0'..'9' && digits.length < 8) digits += value
        wrong = false
    }
    fun erase(now: Long) { touch(now); digits = digits.dropLast(1); wrong = false }
    fun clear(incorrect: Boolean = false) { digits = ""; wrong = incorrect }
}

internal class PinSetup {
    private var first by mutableStateOf("")
    val confirming get() = first.isNotEmpty()

    fun submit(entry: UnlockEntry): String? {
        val value = entry.digits
        if (!TabletSession.validPin(value)) return null
        if (!confirming) {
            first = value
            entry.clear()
            return null
        }
        if (value != first) {
            entry.clear(incorrect = true)
            return null
        }
        entry.clear()
        first = ""
        return value
    }

    fun cancel() { first = "" }
}

@Composable
internal fun RevealIcon(shown: Boolean, description: String, color: Color) {
    Icon(Icons.Outlined.Visibility, description, tint = color, modifier = Modifier.drawBehind {
        if (shown) drawLine(color, androidx.compose.ui.geometry.Offset(size.width * .12f, size.height * .12f),
            androidx.compose.ui.geometry.Offset(size.width * .88f, size.height * .88f), strokeWidth = 2.dp.toPx())
    })
}

@Composable
internal fun PinDisplay(pin: String, shown: Boolean, p: UiPalette, s: UiStrings, modifier: Modifier,
    labelled: Boolean = false, toggle: () -> Unit) {
    Row(modifier.height(46.dp).background(p.field, RoundedCornerShape(7.dp))
        .border(1.dp, p.borderStrong, RoundedCornerShape(7.dp)).padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val digits = if (shown) pin else "•".repeat(pin.length)
        Text((if (labelled) "PIN: " else "") + digits, Modifier.weight(1f), color = p.text,
            fontFamily = FontFamily.Monospace, fontSize = if (labelled) 16.sp else 22.sp,
            textAlign = if (labelled) TextAlign.Start else TextAlign.Center, maxLines = 1)
        val enabled = !labelled || pin.isNotEmpty()
        IconButton(onClick = toggle, enabled = enabled) {
            RevealIcon(shown, s.resource(if (shown) R.string.tablet_hide_pin else R.string.tablet_show_pin),
                if (enabled) p.accent else p.muted)
        }
    }
}

@Composable
internal fun PinSetupDialog(draft: PinSetup, p: UiPalette, s: UiStrings,
    onCancel: () -> Unit, onSave: (String) -> Unit) {
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn)) {
        PinSetupContent(draft, p, s, onCancel, onSave)
    }
}

@Composable
internal fun PinSetupContent(draft: PinSetup, p: UiPalette, s: UiStrings,
    onCancel: () -> Unit, onSave: (String) -> Unit) {
    key(draft, draft.confirming) {
        val entry = remember { UnlockEntry(SystemClock.elapsedRealtime()) }
        DisposableEffect(entry) { onDispose { entry.clear() } }
        PinPad(entry, p, s, if (draft.confirming) R.string.tablet_repeat else R.string.tablet_pin,
            onCancel, setting = true) { draft.submit(entry)?.let(onSave) }
    }
}

@Composable
internal fun TabletLockScreen(lock: TabletSession, wallpaper: TabletWallpaperState,
    p: UiPalette, s: UiStrings, onSubmit: (String, Boolean) -> Boolean?) {
    var entry by remember(lock) { mutableStateOf<UnlockEntry?>(null) }
    fun open() { if (entry == null) entry = UnlockEntry(SystemClock.elapsedRealtime()) }
    fun close() { entry?.clear(); entry = null }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) close()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); close() }
    }
    androidx.activity.compose.BackHandler { close() }
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        LockBackground(wallpaper, s, entry)
        if (entry == null) {
            val title = s.resource(R.string.tablet_unlock)
            Box(Modifier.matchParentSize().clickable(interactionSource = remember { MutableInteractionSource() },
                indication = null, onClickLabel = title, onClick = ::open).safeDrawingPadding().padding(24.dp)) {
                Row(Modifier.align(Alignment.BottomStart).height(52.dp).clip(RoundedCornerShape(26.dp))
                    .background(Color(0xE617263A)).border(1.dp, Color(0x889CCBFF), RoundedCornerShape(26.dp))
                    .clickable(role = Role.Button, onClick = ::open).padding(horizontal = 22.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Lock, null, tint = Color(0xFFA9D5FF))
                    Text(title, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        } else {
            Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { close() } })
            entry?.let { current ->
                DisposableEffect(current, current.deadline) {
                    val timer = android.os.Handler(android.os.Looper.getMainLooper())
                    val expire = Runnable {
                        if (current === entry && current.expire(SystemClock.elapsedRealtime())) entry = null
                    }
                    timer.postDelayed(expire, (current.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                    onDispose { timer.removeCallbacks(expire) }
                }
                var recovering by remember(current) { mutableStateOf(false) }
                PinPad(current, p, s, if (recovering) R.string.tablet_recovery else R.string.tablet_enter_pin,
                    ::close, attempts = if (recovering) null else lock.attempts,
                    recovery = recovering, switchMode = if (!lock.canRecover) null else ({
                        current.clear()
                        current.touch(SystemClock.elapsedRealtime())
                        recovering = !recovering
                    })) {
                    if (!lock.canSubmit(recovering, System.currentTimeMillis())) return@PinPad
                    when (onSubmit(current.digits, recovering)) {
                        true -> close()
                        false -> current.clear(incorrect = lock.canSubmit(recovering, System.currentTimeMillis()))
                        null -> current.clear() // A storage error was reported separately.
                    }
                }
            }
        }
    }
}

@Composable
private fun LockBackground(wallpaper: TabletWallpaperState, s: UiStrings, entry: UnlockEntry?) {
    // Capture only the artwork, never the PIN pad or the device screen.
    val layer = rememberGraphicsLayer()
    val fade = remember { Animatable(0f) }
    var blurred by remember { mutableStateOf<Pair<UnlockEntry, ImageBitmap>?>(null) }
    LaunchedEffect(entry) {
        if (entry == null) {
            if (fade.value > 0f) fade.animateTo(0f, tween(150))
            blurred = null
        } else {
            fade.snapTo(0f)
            blurred = null
            try {
                val image = layer.toImageBitmap().asAndroidBitmap()
                blurred = entry to withContext(Dispatchers.Default) { softened(image).asImageBitmap() }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { TabletAccess.failure("Blur lock screen art", error) }
            fade.animateTo(1f, tween(180))
        }
    }
    Box(Modifier.fillMaxSize().clearAndSetSemantics { }.drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
    }) { TabletBackdrop(wallpaper, s) }
    blurred?.takeIf { entry == null || it.first === entry }?.let {
        Image(it.second, null, Modifier.fillMaxSize().graphicsLayer { alpha = fade.value }, contentScale = ContentScale.FillBounds)
    }
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = fade.value }.background(Color(0x75000000)))
}

// One small, opaque blur per opening, including on Android versions before RenderEffect.
private fun softened(image: Bitmap): Bitmap {
    val w = minOf(144, image.width)
    val h = (image.height * w / image.width).coerceAtLeast(1)
    val small = Bitmap.createScaledBitmap(image, w, h, true).copy(Bitmap.Config.ARGB_8888, true)
    val pixels = IntArray(w * h)
    small.getPixels(pixels, 0, w, 0, 0, w, h)
    small.setPixels(blurWallpaper(pixels, w, h), 0, w, 0, 0, w, h)
    return small
}

internal fun blurWallpaper(pixels: IntArray, w: Int, h: Int): IntArray {
    val result = IntArray(pixels.size)
    for (y in 0 until h) for (x in 0 until w) {
        var r = 0; var g = 0; var b = 0
        for (dy in -2..2) for (dx in -2..2) {
            val rgb = pixels[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)]
            r += rgb ushr 16 and 255
            g += rgb ushr 8 and 255
            b += rgb and 255
        }
        result[y * w + x] = 0xff000000.toInt() or ((r / 25) shl 16) or ((g / 25) shl 8) or (b / 25)
    }
    return result
}

@Composable
private fun PinPad(entry: UnlockEntry, p: UiPalette, s: UiStrings, title: Int,
    close: () -> Unit, setting: Boolean = false, busy: Boolean = false,
    attempts: PinAttempts? = null, recovery: Boolean = false, switchMode: (() -> Unit)? = null, submit: () -> Unit) {
    var shown by remember(entry) { mutableStateOf(false) }
    var seconds by remember(attempts) { mutableLongStateOf(attempts?.secondsLeft(System.currentTimeMillis()) ?: 0L) }
    if (attempts != null && seconds > 0L) {
        LaunchedEffect(attempts) {
            while (seconds > 0L) {
                delay((attempts.blockedUntil - System.currentTimeMillis()).coerceIn(1L, 1000L))
                seconds = attempts.secondsLeft(System.currentTimeMillis())
            }
        }
    }
    val blocked = seconds > 0L
    val shape = RoundedCornerShape(18.dp)
    BoxWithConstraints(Modifier.safeDrawingPadding().padding(10.dp), contentAlignment = Alignment.Center) {
        val compact = maxHeight < (if (switchMode != null) 560.dp else if (setting) 416.dp else 488.dp)
        val gap = if (compact) 5.dp else 10.dp
        val keyHeight = if (compact) 42.dp else 54.dp
        Column(Modifier.widthIn(max = 342.dp).fillMaxWidth().clip(shape).background(p.surface)
            .border(1.dp, p.borderStrong, shape)
            .pointerInput(entry) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.pressed }) entry.touch(SystemClock.elapsedRealtime())
                    }
                }
            }
            .verticalScroll(rememberScrollState()).padding(if (compact) 10.dp else 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(gap)) {
            Text(s.resource(title), color = p.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            if (attempts != null) {
                val duration = if (blocked) attempts.currentPauseSeconds else attempts.nextPauseSeconds
                val pause = if (duration < 60) s.resource(R.string.tablet_pause_seconds, duration)
                    else s.resource(R.string.tablet_pause_minutes, duration / 60)
                Text(if (blocked) s.resource(R.string.tablet_pin_blocked, pause)
                    else s.resource(R.string.tablet_pin_attempts, attempts.remaining, pause),
                    color = if (blocked) p.red else if (attempts.remaining == 1) p.yellow else p.muted,
                    fontSize = 14.sp, lineHeight = 18.sp, textAlign = TextAlign.Center)
            }
            if (recovery) Text(s.resource(R.string.tablet_recovery_reset), color = p.yellow, fontSize = 14.sp)
            if (setting) {
                PinDisplay(entry.digits, shown, p, s, Modifier.fillMaxWidth()) { shown = !shown }
                if (entry.wrong) Text(s.resource(R.string.tablet_mismatch), color = p.red, fontSize = 14.sp)
            } else Box(Modifier.fillMaxWidth().height(if (compact) 32.dp else 42.dp)
                .background(p.field, RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
                if (blocked) Text("%02d:%02d".format(java.util.Locale.ROOT, seconds / 60, seconds % 60),
                    color = p.red, fontFamily = FontFamily.Monospace, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                else if (entry.wrong) Text(s.resource(if (recovery) R.string.tablet_bad_code else R.string.tablet_wrong),
                    fontSize = 14.sp, color = p.red)
                else Text("•".repeat(entry.digits.length), color = p.text, fontSize = 24.sp, letterSpacing = 5.sp)
            }
            for (row in listOf("123", "456", "789", "x0<")) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    row.forEach { key ->
                        if (setting && key == 'x') {
                            Spacer(Modifier.weight(1f))
                            return@forEach
                        }
                        val disabled = blocked && key != 'x'
                        Box(Modifier.weight(1f).height(keyHeight).clip(RoundedCornerShape(9.dp))
                            .background(if (disabled) p.disabled else p.panelAlt)
                            .clickable(enabled = (!busy && !disabled) || key == 'x', role = Role.Button) {
                                when (key) {
                                    'x' -> close()
                                    '<' -> entry.erase(SystemClock.elapsedRealtime())
                                    else -> entry.digit(key, SystemClock.elapsedRealtime())
                                }
                            }, contentAlignment = Alignment.Center) {
                            when (key) {
                                'x' -> Icon(Icons.Outlined.Close, s.resource(R.string.cancel), tint = p.muted)
                                '<' -> Icon(Icons.AutoMirrored.Outlined.ArrowBack, s.resource(R.string.tablet_backspace),
                                    tint = if (disabled) p.muted else p.text)
                                else -> Text(key.toString(), color = if (disabled) p.muted else p.text, fontSize = 22.sp)
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                if (setting) ActionButton(s.resource(R.string.cancel), colors = p, modifier = Modifier.weight(1f),
                    height = keyHeight, onClick = close)
                ActionButton(if (setting) s.resource(android.R.string.ok) else s.resource(R.string.tablet_unlock),
                    p, Modifier.weight(1f), icon = if (setting) null else Icons.Outlined.Lock,
                    height = keyHeight, primary = true, enabled = !busy && !blocked &&
                        (if (recovery) TabletSession.validCode(entry.digits) else TabletSession.validPin(entry.digits))) {
                    entry.touch(SystemClock.elapsedRealtime())
                    submit()
                }
            }
            if (switchMode != null) ActionButton(s.resource(if (recovery) R.string.tablet_enter_pin else R.string.tablet_forgot),
                colors = p, modifier = Modifier.fillMaxWidth(), height = 40.dp, enabled = !busy, onClick = switchMode)
        }
    }
}
