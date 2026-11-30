package com.byd.extend.ui

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import com.byd.extend.ui.icons.Palette
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import com.byd.extend.CameraButtonBindings
import com.byd.extend.R
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Text
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role

/** Production rearview-mirror editor. All controls dispatch typed backend intents. */
@Composable
internal fun MirrorScreen(
    state: MirrorUiState,
    strings: UiStrings,
    colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit,
    cameraHost: @Composable (CameraHostSlot) -> Unit,
    onPreview: (NumberTarget, String, Long) -> String? = { _, value, _ -> value },
) {
    val profile = CameraProfileId.Mirror
    val sourceAction: (BydExtendUiAction) -> Unit = { onAction(it.forMirrorSource(state.activeFront)) }
    val sourcePreview: (NumberTarget, String, Long) -> String? = { target, value, session ->
        onPreview(target.forMirrorSource(state.activeFront), value, session)
    }
    val sourceIndex = if (state.activeFront) 4 else 1
    ScreenSurface(colors, scroll = false, compact = true) {
        CameraWorkspace(
            pageTab = RootTab.Mirror.pageIndex(),
            section = state.section,
            reverse = false,
            calibrationEnabled = true,
            previewTitle = strings.text("ПЕРЕГЛЯД • ДЗЕРКАЛО ЗАДНЬОГО ВИДУ", "PREVIEW • REARVIEW MIRROR"),
            strings = strings,
            colors = colors,
            onSection = { onAction(BydExtendUiAction.Select(
                SelectionTarget.Simple(SelectionId.CameraSection), it.ordinal)) },
            profileStatus = state.profile.operation.status,
            profileControls = {
                MirrorProfileHeader(state, strings, colors, sourceAction)
            },
            controls = {
                CameraProfileControls(profile, state.profile, state.section, true, strings, colors, sourceAction,
                    onPreview = sourcePreview,
                    identityFor = { it.forMirrorSource(state.activeFront) },
                    parameters = {
                        MirrorParameters(state, strings, colors, onAction)
                    })
            },
            preview = {
                if (state.section != CameraSection.Calibration) {
                    CameraPlacementPreview(profile, sourceIndex, state.profile, colors, cameraHost,
                        onMove = { x, y -> onAction(BydExtendUiAction.MoveProfile(profile, x, y, state.target)) },
                        onResize = { x, y, width, height ->
                            onAction(BydExtendUiAction.SetMirrorGeometry(MirrorGeometryUiState(
                                x = percent(x), y = percent(y), width = percent(width), height = percent(height)), state.target))
                        },
                        editable = state.section == CameraSection.Placement)
                } else {
                    CameraProfilePreview(profile, sourceIndex, state.profile, state.section, strings, colors, sourceAction, cameraHost)
                }
            },
        )
    }
}

@Composable
private fun FormScope.MirrorProfileHeader(
    state: MirrorUiState,
    strings: UiStrings,
    colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit,
): FormScope {
    row("profile-enabled") { SwitchLine(strings.resource(R.string.enable_rearview_mirror),
        strings.text("Окремий віджет камери", "Independent camera widget", "独立摄像头悬浮窗"),
        state.enabled,
        { onAction(BydExtendUiAction.Toggle(ToggleTarget.Simple(ToggleId.MirrorEnabled), it)) },
        colors, pending = state.operation.pending, enabled = state.operation.enabled) }
    row("profile-panorama") { SwitchLine(
        strings.text(
            "Не показувати під час панорамного виду",
            "Do not show while panorama is open",
            "全景视图开启时不显示",
        ), strings.text("Тільки для планшету", "Tablet only", "仅限平板"), state.suppressWhilePanorama,
        { onAction(BydExtendUiAction.Toggle(
            ToggleTarget.Simple(ToggleId.MirrorSuppressWhilePanorama), it)) }, colors,
    ) }
    row("profile-front-integration") { SwitchLine(strings.text("Інтеграція передньої камери", "Front camera integration", "前摄像头集成"),
        "", state.frontIntegrated,
        { onAction(BydExtendUiAction.Toggle(ToggleTarget.Simple(ToggleId.MirrorFrontIntegration), it)) }, colors) }
    if (state.frontIntegrated) row("profile-source") { Segmented(
        listOf(strings.text("Задня", "Rear", "后"), strings.text("Передня", "Front", "前")),
        if (state.activeFront) 1 else 0, colors, Modifier.fillMaxWidth(),
    ) { onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.MirrorSource), it)) } }
    row("profile-presets") { ProfilePresetButtons(CameraProfileId.Mirror, state.presetAvailable,
        state.frontIntegrated && !state.activeFront, strings, colors, onAction) }
    return this
}

@Composable
private fun FormScope.MirrorParameters(
    state: MirrorUiState,
    strings: UiStrings,
    colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit,
): FormScope {
    row("mirror-source-binding") { MirrorBindingRow(strings.text("Перемикання переднього / заднього виду", "Switch front / rear view", "切换前后视角"),
        CameraButtonBindings.Action.MirrorSource, state.sourceBinding, state.frontIntegrated, strings, colors, onAction) }
    row("mirror-visibility-binding") { MirrorBindingRow(strings.text("Показати / приховати віджет", "Show / hide widget", "显示或隐藏悬浮窗"),
        CameraButtonBindings.Action.MirrorVisibility, state.visibilityBinding, true, strings, colors, onAction) {
        SwitchLine(strings.text(
            "Повертати при відкритті застосунку",
            "Restore when opening the app",
            "打开应用时恢复显示",
        ), "", state.returnOnAppOpen, { value ->
            onAction(BydExtendUiAction.Toggle(
                ToggleTarget.Simple(ToggleId.MirrorReturnOnAppOpen), value))
        }, colors)
    } }
    row("mirror-description") { Text(strings.text(
        "Постійний віджет камери поза BYD Extend. Поки застосунок відкритий, віджет приховано.",
        "A persistent camera widget outside BYD Extend. It is hidden while the application is open.",
        "在 BYD Extend 外持续显示摄像头悬浮窗。应用打开时隐藏悬浮窗。"),
        color = colors.text, fontSize = 13.sp) }
    row("mirror-gesture-hint") { Text(strings.text(
        "Перетягніть, щоб перемістити. Утримуйте 1 секунду, щоб приховати до наступного відкриття застосунку. Натискання крізь камеру не проходять.",
        "Drag to move. Hold for 1 second to hide until the next app opening. Taps do not pass through the camera.",
        "拖动可移动，长按 1 秒可隐藏，直到下次打开应用。点击不会穿透摄像头窗口。"),
        color = colors.muted, fontSize = 13.sp) }
    if (!state.overlayPermissionGranted) {
        row("mirror-overlay-permission") { ActionButton(strings.text("Дозволити показ поверх інших застосунків",
            "Allow display over other apps", "允许显示在其他应用上层"), colors,
            Modifier.fillMaxWidth(), maxLines = 2) {
            onAction(BydExtendUiAction.RequestMirrorOverlayPermission)
        } }
    }
    if (state.target == DisplayTarget.Cluster && !state.clusterAvailable) {
        row("mirror-cluster-warning") { Text(strings.text(
            "Другий дисплей недоступний. Розташування на приборці показане лише тут; віджет не переноситься на планшет.",
            "No secondary display is available. Cluster placement is shown here only; the widget will not move to the tablet.",
            "无可用的第二显示屏。这里只模拟仪表屏布局，悬浮窗不会改在中控屏显示。"),
            color = colors.yellow, fontSize = 12.sp) }
    }
    return this
}

@Composable
internal fun MirrorBindingRow(
    title: String?, action: CameraButtonBindings.Action, binding: CameraButtonBindings.Binding,
    enabled: Boolean, strings: UiStrings, colors: UiPalette, onAction: (BydExtendUiAction) -> Unit,
    showPress: Boolean = true,
    footer: @Composable ColumnScope.() -> Unit = {},
) {
    val sources = CameraButtonBindings.sourcesFor(action).toList()
    val sourceChoice = sources.size > 1
    val sourceIndex = sources.indexOf(binding.source).coerceAtLeast(0)
    val presses = CameraButtonBindings.pressesFor(action, binding.source).toList()
    val pressIndex = presses.indexOf(binding.press).coerceAtLeast(0)
    val rescueSource = binding.source != CameraButtonBindings.Source.AndroidKey
    val sourceLabel = if (rescueSource) strings.resource(binding.source.labelResourceId)
        else steeringButtonLabel(binding.keyCode, strings).ifBlank {
            strings.resource(R.string.calls_button_not_selected)
        }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(7.dp)).background(colors.panelAlt)
        .border(1.dp, colors.borderStrong, RoundedCornerShape(7.dp)).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (title != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, color = if (enabled) colors.text else colors.muted.copy(alpha = .62f),
                fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, modifier = Modifier.weight(1f))
            if (showPress && !sourceChoice) ChoiceField("", presses.map { pressLabel(it, strings) },
                pressIndex, { onAction(BydExtendUiAction.SetCameraButtonPress(action, presses[it])) },
                colors, Modifier.width(148.dp), enabled = enabled, hudCompact = true)
        }
        if (sourceChoice) ChoiceField(strings.resource(R.string.calls_binding_source),
            sources.map { strings.resource(it.labelResourceId) }, sourceIndex,
            { onAction(BydExtendUiAction.SetCameraButtonSource(action, sources[it])) },
            colors, enabled = enabled)
        if (showPress && sourceChoice) ChoiceField(strings.resource(R.string.calls_press_type),
            presses.map { pressLabel(it, strings) }, pressIndex,
            { onAction(BydExtendUiAction.SetCameraButtonPress(action, presses[it])) },
            colors, enabled = enabled)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!rescueSource) {
                ActionButton(strings.text("Вибрати кнопку…", "Select button…", "选择按键…"), colors,
                    Modifier.weight(1.15f), enabled = enabled, primary = true, height = 40.dp) {
                    onAction(BydExtendUiAction.LearnCameraButton(action))
                }
            } else {
                Box(Modifier.weight(1.15f).height(40.dp).clip(RoundedCornerShape(7.dp))
                    .background(colors.field).border(1.dp, colors.borderStrong, RoundedCornerShape(7.dp))
                    .padding(horizontal = 8.dp), contentAlignment = Alignment.CenterStart) {
                    Text(sourceLabel, color = if (enabled) colors.text else colors.muted,
                        fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
            }
            if (!rescueSource || showPress) {
                val assignmentLabel = if (rescueSource) pressLabel(binding.press, strings)
                    else sourceLabel
                Box(Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(7.dp)).background(colors.field)
                    .border(1.dp, colors.borderStrong, RoundedCornerShape(7.dp)).padding(horizontal = 8.dp),
                    contentAlignment = Alignment.CenterStart) {
                    Text(assignmentLabel, color = if (enabled) colors.text else colors.muted, fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            ActionButton("", colors, Modifier.size(40.dp).semantics {
                contentDescription = strings.text("Скинути кнопку", "Reset button", "重置按键")
            }, icon = Icons.Outlined.Refresh, enabled = enabled && binding.isAssigned(),
                mainBackground = true, height = 40.dp) { onAction(BydExtendUiAction.ResetCameraButton(action)) }
        }
        footer()
    }
}

private fun pressLabel(press: CameraButtonBindings.Press, strings: UiStrings): String = strings.resource(when (press) {
    CameraButtonBindings.Press.Single -> R.string.calls_press_single
    CameraButtonBindings.Press.Double -> R.string.calls_press_double
    CameraButtonBindings.Press.Hold -> R.string.calls_press_hold
})

/** One frame control used by every camera profile; the renderer keeps the frame outside image transforms. */
@Composable
internal fun CameraBorderControls(
    profile: CameraProfileId, state: CameraProfileUiState, strings: UiStrings,
    colors: UiPalette, onAction: (BydExtendUiAction) -> Unit,
    identity: Any = profile,
) {
    var pickingColor by rememberSaveable(profile) { mutableStateOf(false) }
    NumericSetting(strings.text("Товщина рамки", "Border width", "边框宽度"), state.borderWidth, "dp", colors,
        { onAction(BydExtendUiAction.SetProfileBorder(profile, width = it)) },
        0f..16f, adjustable = true, slider = true, identity = identity to "border")
    Text(strings.text("0 — без рамки", "0 removes the border", "0 表示无边框"),
        color = colors.muted, fontSize = 12.sp)
    MirrorBorderColorLine(colors, strings, state.borderArgb, onPick = { pickingColor = true })
    if (pickingColor) MirrorBorderColorPicker(colors, strings, state.borderArgb,
        onDismiss = { pickingColor = false },
        onSelect = { color ->
            onAction(BydExtendUiAction.SetProfileBorder(profile, argb = color))
            pickingColor = false
        })
}

@Composable
internal fun MirrorBorderColorLine(
    colors: UiPalette,
    strings: UiStrings,
    argb: Int,
    onPick: () -> Unit,
    title: String = strings.text("Колір рамки", "Border color", "边框颜色"),
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, color = colors.text,
            fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        Box(Modifier.size(52.dp, 44.dp).clip(RoundedCornerShape(7.dp))
            .background(colors.field).border(1.dp, colors.borderStrong, RoundedCornerShape(7.dp)),
            contentAlignment = Alignment.Center) {
            Box(Modifier.size(28.dp).background(Color(argb), RoundedCornerShape(4.dp))
                .border(1.dp, colors.borderStrong, RoundedCornerShape(4.dp)))
        }
        ActionButton("", colors, Modifier.size(44.dp).semantics {
            contentDescription = title
        }, icon = Icons.Outlined.Palette, onClick = onPick)
    }
}

@Composable
internal fun MirrorBorderColorPicker(
    colors: UiPalette,
    strings: UiStrings,
    initial: Int,
    onDismiss: () -> Unit,
    onSelect: (Int) -> Unit,
    title: String = strings.text("Колір рамки", "Border color", "边框颜色"),
) {
    fun hex(value: Int) = "%06X".format(java.util.Locale.ROOT, value and 0xFFFFFF)
    var picked by remember(initial) { mutableIntStateOf(initial or 0xFF000000.toInt()) }
    var hexDraft by remember(initial) { mutableStateOf(hex(initial)) }
    var hexFocused by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    fun update(value: Int) {
        picked = value or 0xFF000000.toInt()
        hexDraft = hex(picked)
    }
    fun commitHexDraft() {
        val parsed = hexDraft.takeIf { it.length == 6 }?.toIntOrNull(16)
        if (parsed == null) hexDraft = hex(picked) else update(parsed)
    }
    fun finishHexEditing() {
        commitHexDraft()
        hexFocused = false
        keyboard?.hide()
        focusManager.clearFocus()
    }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        ImeDismissalEffect(hexFocused, ::finishHexEditing)
        Column(Modifier.width(560.dp).heightIn(max = 560.dp).clip(RoundedCornerShape(8.dp))
            .background(colors.surface).border(1.dp, colors.borderStrong, RoundedCornerShape(8.dp))
            .verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, color = colors.text,
                fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.size(48.dp).background(Color(picked), RoundedCornerShape(7.dp))
                    .border(1.dp, colors.borderStrong, RoundedCornerShape(7.dp)))
                BasicTextField(hexDraft, { raw ->
                    val filtered = raw.removePrefix("#")
                        .filter { it in '0'..'9' || it.uppercaseChar() in 'A'..'F' }.take(6).uppercase()
                    hexDraft = filtered
                    if (filtered.length == 6) filtered.toIntOrNull(16)?.let { picked = it or 0xFF000000.toInt() }
                }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { finishHexEditing() }),
                    textStyle = TextStyle(color = colors.text, fontSize = 16.sp, fontFamily = FontFamily.Monospace),
                    modifier = Modifier.width(112.dp).height(44.dp).clip(RoundedCornerShape(7.dp))
                        .background(colors.field).border(1.dp, colors.borderStrong, RoundedCornerShape(7.dp))
                        .semantics { contentDescription = strings.text("Колір HEX", "Hex color", "十六进制颜色") }
                        .onFocusChanged {
                            if (hexFocused && !it.isFocused) commitHexDraft()
                            hexFocused = it.isFocused
                        }.padding(horizontal = 10.dp),
                    decorationBox = { field -> Row(Modifier.fillMaxHeight(),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("#", color = colors.muted, fontSize = 16.sp); field()
                    } })
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                listOf(colors.accent, colors.green, colors.yellow, colors.red,
                    Color.Gray, Color.White, Color.Black).forEach { color ->
                    val press = rememberPressFeedback()
                    val click = rememberVisualFirstClick { update(color.toArgb()) }
                    Box(Modifier.size(36.dp).then(press.modifier).clip(RoundedCornerShape(6.dp))
                        .background(pressBackground(color, colors, press.pressed))
                        .border(if (picked == color.toArgb()) 3.dp else 1.dp, colors.borderStrong,
                            RoundedCornerShape(6.dp))
                        .semantics { contentDescription = "#${hex(color.toArgb())}" }
                        .clickable(interactionSource = press.interactionSource, indication = null,
                            role = Role.Button, onClick = click))
                }
            }
            CompositionLocalProvider(LocalCompactControls provides true) {
                listOf(16 to "R", 8 to "G", 0 to "B").forEach { (shift, label) ->
                    ColorChannelSetting(label, (picked ushr shift) and 255, colors, strings,
                        "mirror-color-$label-$initial") { value ->
                        update((picked and (255 shl shift).inv()) or (value shl shift))
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionButton(strings.text("Обрати", "Select", "选择"), colors,
                    primary = true, modifier = Modifier.weight(1f)) { onSelect(picked) }
                ActionButton(strings.text("Скасувати", "Cancel", "取消"), colors,
                    modifier = Modifier.weight(1f), onClick = onDismiss)
            }
        }
    }
}

private fun percent(value: Float): String {
    val bounded = (value * 100f).coerceIn(0f, 100f)
    return if (bounded == bounded.toInt().toFloat()) bounded.toInt().toString()
    else java.lang.String.format(java.util.Locale.US, "%.1f", bounded).trimEnd('0').trimEnd('.')
}

private fun RootTab.pageIndex(): Int = when (this) {
    RootTab.Signals -> 0
    RootTab.Blind -> 1
    RootTab.Parking -> 2
    RootTab.Distance -> 3
    RootTab.Reverse -> 4
    RootTab.Mirror -> 5
    RootTab.Settings -> 6
    RootTab.Debug -> 7
}
