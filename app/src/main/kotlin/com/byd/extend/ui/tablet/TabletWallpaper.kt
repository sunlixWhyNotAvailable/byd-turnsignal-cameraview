package com.byd.extend.ui.tablet

import com.byd.extend.*
import com.byd.extend.R
import com.byd.extend.ui.*
import com.byd.extend.ui.motion.*

import android.content.ActivityNotFoundException
import android.content.SharedPreferences
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime
import java.time.format.DateTimeFormatter

internal enum class WallpaperSource { Standard, Library, Custom }

internal data class TabletWallpaper(
    val source: WallpaperSource = WallpaperSource.Standard,
    val templateId: String? = null,
    val imageOnly: Boolean = false,
    val custom: String? = null,
) {
    fun resolve(templates: List<MotionTemplate>): MotionTemplate? = when (source) {
        WallpaperSource.Standard -> null
        WallpaperSource.Library -> templates.find { it.id == templateId }?.let {
            if (imageOnly) it.copy(texts = emptyList()) else it
        }
        WallpaperSource.Custom -> custom?.let { MotionTemplate("wallpaper", background = it, fill = true, texts = emptyList()) }
    }
}

// Read Motion's library by reference. Only the lock screen owns its custom import.
internal class TabletWallpaperState(context: android.content.Context, private val prefs: SharedPreferences) {
    val store = MotionTemplateStore(context)
    val customStore = MotionTemplateStore(context, forTablet = true)
    private val local = customStore.read()
    private val library = store.read()
    val templates = MotionTemplate.bases() + library.saved
    var choice by mutableStateOf(TabletWallpaper(
        WallpaperSource.entries.find { it.name == prefs.getString("wallpaper_source", null) } ?: WallpaperSource.Standard,
        prefs.getString("wallpaper_template", null), prefs.getBoolean("wallpaper_image_only", false),
        prefs.getString("wallpaper_custom", null)))
        private set
    var importing by mutableStateOf(false)
        private set

    fun select(next: TabletWallpaper) {
        prefs.edit().putString("wallpaper_source", next.source.name)
            .putString("wallpaper_template", next.templateId).putBoolean("wallpaper_image_only", next.imageOnly)
            .putString("wallpaper_custom", next.custom).apply()
        choice = next
    }

    suspend fun import(uri: Uri) {
        if (importing) return
        importing = true
        var pending: String? = null
        try {
            val old = choice.custom
            val file = withContext(Dispatchers.IO) { customStore.import(uri).also { pending = it } }
            select(choice.copy(source = WallpaperSource.Custom, custom = file))
            pending = null
            if (old != null) customStore.discardUnused(old, local)
        } finally {
            // A tab change can cancel delivery after the picker has already copied the image.
            pending?.let { customStore.discardUnused(it, local) }
            importing = false
        }
    }
}

@Composable
internal fun TabletWallpaperSettings(state: TabletWallpaperState, p: UiPalette, s: UiStrings, enabled: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var browsing by remember { mutableStateOf(false) }
    val choice = state.choice
    val available = enabled && !state.importing
    fun report(error: Exception) {
        TabletAccess.failure("Lock wallpaper import", error)
        Toast.makeText(context, s.resource(R.string.motion_import_error), Toast.LENGTH_LONG).show()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try { state.import(uri) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { report(error) }
        }
    }
    fun pick() {
        try { picker.launch(arrayOf("image/png", "image/jpeg", "image/webp")) }
        catch (error: ActivityNotFoundException) { report(error) }
    }
    Section(s.resource(R.string.tablet_wallpaper), p) {
        Segmented(listOf(R.string.tablet_standard, R.string.tablet_library, R.string.tablet_custom).map { s.resource(it) },
            choice.source.ordinal, p, Modifier.fillMaxWidth(), enabled = { available }) { index ->
            when (val source = WallpaperSource.entries[index]) {
                WallpaperSource.Standard -> state.select(choice.copy(source = source))
                WallpaperSource.Library -> browsing = true
                WallpaperSource.Custom -> if (choice.custom == null) pick() else state.select(choice.copy(source = source))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val selected = choice.resolve(state.templates)
                val label = when (choice.source) {
                    WallpaperSource.Library -> selected?.let { templateName(it, s) } ?: s.resource(R.string.tablet_standard)
                    WallpaperSource.Custom -> s.resource(R.string.motion_import_hint)
                    WallpaperSource.Standard -> s.resource(R.string.tablet_standard_hint)
                }
                Text(label, fontSize = 15.sp, color = p.text)
                when (choice.source) {
                    WallpaperSource.Library -> ActionButton(s.resource(R.string.tablet_choose), p, Modifier.fillMaxWidth(), enabled = available) { browsing = true }
                    WallpaperSource.Custom -> ActionButton(s.resource(if (state.importing) R.string.motion_importing else R.string.motion_import),
                        p, Modifier.fillMaxWidth(), enabled = available, onClick = ::pick)
                    WallpaperSource.Standard -> Unit
                }
                Text(s.resource(R.string.tablet_tap_hint), fontSize = 13.sp, color = p.muted)
            }
            Box(Modifier.fillMaxWidth(.36f).aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(8.dp))) { TabletBackdrop(state, s) }
        }
    }
    if (browsing) WallpaperLibrary(state, p, s) { browsing = false }
}

@Composable
private fun WallpaperLibrary(state: TabletWallpaperState, p: UiPalette, s: UiStrings, close: () -> Unit) {
    val choice = state.choice
    var selected by remember { mutableStateOf(state.templates.find { it.id == choice.templateId } ?: state.templates.first()) }
    var imageOnly by remember { mutableStateOf(choice.imageOnly) }
    MotionModal(s.resource(R.string.tablet_choose), p, close) {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(.65f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.templates.forEachIndexed { index, item ->
                    if (index == 0 || state.templates[index - 1].isBase != item.isBase) {
                        Text(s.resource(if (item.isBase) R.string.motion_bases else R.string.motion_saved),
                            color = p.muted, fontSize = 14.sp)
                    }
                    ActionButton(templateName(item, s), colors = p, modifier = Modifier.fillMaxWidth(),
                        primary = selected.id == item.id, height = 54.dp, maxLines = 2) { selected = item }
                }
            }
            Column(Modifier.weight(1.35f)) {
                Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black)) {
                    MotionTemplateCanvas(if (imageOnly) selected.copy(texts = emptyList()) else selected, state.store,
                        s, Modifier.fillMaxSize(), fallback = { StandardBackdrop() })
                }
                SwitchLine(s.resource(R.string.tablet_image_only), "", imageOnly, { imageOnly = it }, p)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionButton(s.resource(R.string.motion_use), colors = p, modifier = Modifier.weight(1f), primary = true) {
                state.select(choice.copy(source = WallpaperSource.Library, templateId = selected.id, imageOnly = imageOnly))
                close()
            }
            ActionButton(s.resource(R.string.motion_close), colors = p, modifier = Modifier.weight(1f), onClick = close)
        }
    }
}

@Composable
internal fun TabletBackdrop(state: TabletWallpaperState, s: UiStrings) {
    val template = state.choice.resolve(state.templates)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (template == null) StandardBackdrop()
        else MotionTemplateCanvas(template,
            if (state.choice.source == WallpaperSource.Custom) state.customStore else state.store,
            s, Modifier.fillMaxSize(), fallback = { StandardBackdrop() })
    }
}

@Composable
private fun StandardBackdrop() {
    val format = remember { DateTimeFormatter.ofPattern("HH:mm") }
    val clock by produceState(LocalTime.now().format(format)) {
        while (true) {
            value = LocalTime.now().format(format)
            delay(60_000L - System.currentTimeMillis() % 60_000L)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Brush.radialGradient(
        listOf(Color(0xFF142C46), Color(0xFF070D15)))), contentAlignment = Alignment.Center) {
        val unit = minOf(maxWidth / 6, maxHeight / 5, 100.dp)
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(unit * .16f)) {
            Icon(Icons.Outlined.Lock, null, tint = Color(0xFFA9D5FF), modifier = Modifier.size(unit * .54f))
            Text(clock, color = Color.White, fontSize = unit.value.sp, fontWeight = FontWeight.Light)
        }
    }
}
