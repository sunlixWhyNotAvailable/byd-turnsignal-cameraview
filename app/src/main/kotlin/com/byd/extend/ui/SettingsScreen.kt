package com.byd.extend.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import com.byd.extend.ui.icons.BugReport
import com.byd.extend.ui.icons.Security
import androidx.compose.material.icons.outlined.Share
import com.byd.extend.ui.icons.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import com.byd.extend.R
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun SettingsScreen(
    state: SettingsUiState,
    legacyRuntimeBlocked: Boolean,
    language: UiLanguage,
    darkTheme: Boolean,
    strings: UiStrings,
    colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit,
    sidebarScroll: androidx.compose.foundation.ScrollState,
    onPreview: (NumberTarget, String, Long) -> String? = { _, value, _ -> value },
) {
    val focus = LocalFocusManager.current
    var editUpdateHint by remember { mutableStateOf(false) }
    ScreenSurface(colors, scroll = false) {
        PageTitle(strings.tabs[6], strings.text("Дозволи, вивід камер, логи та кнопки керма",
            "Permissions, camera output, logs and steering wheel buttons"), colors)
        Row(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.width(260.dp).fillMaxHeight().clip(RoundedCornerShape(12.dp))
                .border(1.dp, colors.border, RoundedCornerShape(12.dp)).background(colors.panelAlt)
                .padding(horizontal = 8.dp, vertical = 10.dp)) {
                Text(strings.text("КАТЕГОРІЇ", "CATEGORIES"), color = colors.muted, fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
                Column(Modifier.fillMaxWidth().weight(1f).guideOrScroll(sidebarScroll, sidebar = true).selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val icons = listOf(Icons.Outlined.Security, Icons.Outlined.Videocam, Icons.Outlined.BugReport)
                    strings.settingsCategories.forEachIndexed { index, title ->
                        val selected = state.category.ordinal == index
                        val press = rememberPressFeedback()
                        val visualClick = rememberVisualFirstClick {
                            focus.clearFocus()
                            onAction(BydExtendUiAction.Select(
                                SelectionTarget.Simple(SelectionId.SettingsCategory), index))
                        }
                        Row(Modifier.fillMaxWidth().then(if (selected) Modifier.guideAnchor("section") else Modifier)
                            .clip(RoundedCornerShape(10.dp)).background(pressBackground(if (selected) colors.accent.copy(alpha = .14f) else Color.Transparent,
                                colors, press.pressed))
                            .then(press.modifier)
                            .clickable(interactionSource = press.interactionSource, indication = null,
                                enabled = true, role = Role.Tab) {
                                visualClick()
                            }.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            val tint = if (selected) colors.accent else colors.muted
                            if (index == SettingsCategory.WheelKeys.ordinal) {
                                Icon(painterResource(R.drawable.ic_steering_wheel), null, tint = tint,
                                    modifier = Modifier.size(22.dp))
                            } else {
                                Icon(icons[index], null, tint = tint, modifier = Modifier.size(22.dp))
                            }
                            Spacer(Modifier.width(12.dp))
                            Text(title, color = if (selected) colors.accent else colors.muted, fontSize = 14.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 2)
                        }
                    }
                }
            }
            LazyForm(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(12.dp))
                .border(1.dp, colors.border, RoundedCornerShape(12.dp)).background(colors.surface)
                .padding(12.dp), LocalPrimaryLazyList.current) {
                if (legacyRuntimeBlocked) {
                    row("runtime-blocked") { StatusText(StatusUiState(strings.text(
                        "Керування заблоковано до завершення переходу налаштувань.",
                        "Runtime controls are locked while settings transfer completes."),
                        StatusTone.Warning, true), colors) }
                }
                when (state.category) {
                    SettingsCategory.Permissions -> PermissionsSettings(state, strings, colors, onAction) {
                        editUpdateHint = true
                    }
                    SettingsCategory.CameraOutput -> CameraOutputSettings(state, strings, colors, onAction, onPreview)
                    SettingsCategory.Logs -> LogSettings(state, strings, colors, onAction)
                    SettingsCategory.WheelKeys -> WheelKeySettings(LocalWheelKeys.current, colors, strings)
                }
            }
        }
    }
    if (editUpdateHint) UpdateHintSettingsDialog(
        strings = strings,
        colors = colors,
        language = language,
        darkTheme = darkTheme,
        appearance = state.updateHintAppearance,
        onAppearanceChange = { onAction(BydExtendUiAction.SetUpdateHintAppearance(it)) },
        onClose = { editUpdateHint = false },
    )
}

@Composable
private fun FormScope.PermissionsSettings(state: SettingsUiState, strings: UiStrings, colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit, onEditUpdateHint: () -> Unit): FormScope {
    FormSection(strings.settingsCategories[0], colors, bodyPadding = 0.dp, key = "permissions") {
        row("adb") { SettingsActionRow(strings.resource(R.string.adb_permissions),
            strings.resource(R.string.adb_permissions_hint),
            colors, verticalPadding = 14.dp) {
            ActionButton(strings.text("Видати ADB", "Grant ADB"), colors, Modifier.width(190.dp), primary = true,
                enabled = state.adbOperation.enabled) {
                onAction(BydExtendUiAction.Run(CommandId.GrantAdb))
            }
        } }
        row("divider-1") { Divider(colors) }
        row("background") { SettingsActionRow(strings.text("Робота у фоні", "Background apps"),
            strings.text("Відкрити екран керування фоновою роботою", "Open background management screen"),
            colors, verticalPadding = 14.dp) {
            ActionButton(strings.text("Робота у фоні", "Disable BG Apps"), colors, Modifier.width(190.dp),
                enabled = !state.adbOperation.pending) {
                onAction(BydExtendUiAction.Run(CommandId.OpenBackgroundSettings))
            }
        } }
        row("divider-2") { Divider(colors) }
        row("autostart") { Box(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            SwitchLine(strings.resource(R.string.boot_runtime_service),
                strings.resource(R.string.auto_start_hint), state.automaticStart,
                { onAction(BydExtendUiAction.Toggle(ToggleTarget.Simple(ToggleId.AutoStart), it)) }, colors,
                pending = state.automaticStartOperation.pending, enabled = state.automaticStartOperation.enabled,
                compactSwitch = false)
        } }
        row("divider-3") { Divider(colors) }
        row("updates") { SettingsActionRow(strings.text("Перевіряти оновлення", "Check for updates"),
            strings.text("Перевіряти наявність нової версії та пропонувати оновитися",
                "Check for new version and offer updating"), colors, verticalPadding = 14.dp) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionButton(strings.text("Перевірити оновлення", "Check for updates"), colors, Modifier.width(190.dp),
                    enabled = state.updateOperation.enabled && !state.updateOperation.pending) {
                    onAction(BydExtendUiAction.Run(CommandId.CheckForUpdates))
                }
                AppSwitch(state.automaticUpdate,
                    { onAction(BydExtendUiAction.Toggle(ToggleTarget.Simple(ToggleId.AutomaticUpdate), it)) },
                    colors, compact = false)
            }
        } }
        row("divider-4") { Divider(colors) }
        row("update-hint") { val hintPress = rememberPressFeedback()
        SettingsActionRow(
            strings.text("Віджет-підказка нової версії", "New version hint widget", "新版本提示悬浮窗"),
            strings.text(
                "Показувати підказку на 10 секунд, коли перевірка виявить оновлення",
                "Show a hint for 10 seconds when a check finds an update",
                "检测到新版本时显示提示 10 秒",
            ),
            colors,
            modifier = Modifier
                .background(pressBackground(Color.Transparent, colors, hintPress.pressed))
                .then(hintPress.modifier)
                .clickable(
                    interactionSource = hintPress.interactionSource,
                    indication = null,
                    role = Role.Switch,
                ) { onAction(BydExtendUiAction.Toggle(
                    ToggleTarget.Simple(ToggleId.UpdateHintEnabled), !state.updateHintEnabled)) },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                UpdateHintSettingsButton(strings, colors, onEditUpdateHint)
                AppSwitch(
                    state.updateHintEnabled,
                    { onAction(BydExtendUiAction.Toggle(
                        ToggleTarget.Simple(ToggleId.UpdateHintEnabled), it)) },
                    colors,
                    compact = false,
                    clearSemantics = true,
                )
            }
        } }
        row("divider-5") { Divider(colors) }
        row("shutdown") { SettingsActionRow(strings.text("Вимкнути", "Shutdown", "关闭应用"),
            strings.text("Завершити роботу застосунку до наступного відкриття",
                "Stop the app until it is opened again", "停止应用，直到下次打开"),
            colors, verticalPadding = 8.dp) {
            ShutdownButton(strings.text("Вимкнути", "Shutdown", "关闭应用"), colors) {
                onAction(BydExtendUiAction.Run(CommandId.Shutdown))
            }
        } }
    }
    return this
}

internal fun cameraChannelName(slot: Int, strings: UiStrings) = strings.resource(when (slot) {
    1 -> com.byd.extend.R.string.runtime_profile_rear
    2 -> com.byd.extend.R.string.camera_channel_left
    3 -> com.byd.extend.R.string.camera_channel_right
    4 -> com.byd.extend.R.string.runtime_profile_front
    else -> throw IllegalArgumentException("Invalid directional slot $slot")
})

@Composable
private fun FormScope.CameraOutputSettings(state: SettingsUiState, strings: UiStrings, colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit,
    onPreview: (NumberTarget, String, Long) -> String?): FormScope {
    FormSection(strings.settingsCategories[1], colors, key = "camera-output") {
        row("quality-title") { Text(strings.text("Якість зображення", "Image quality"), color = colors.text,
            fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
        row("quality") { Segmented(listOf(strings.text("Швидкодія", "Performance"), strings.text("Баланс", "Balanced"),
            strings.text("Якість", "Quality"), strings.text("Оригінал", "Original")),
            state.cameraOutput.quality, colors, Modifier.fillMaxWidth()) {
            onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.CameraQuality), it))
        } }
        row("corner-radius") { NumericSetting(strings.text("Заокруглення камер", "Camera corner radius"),
            state.cameraOutput.cornerRadius, "dp", colors,
            { onAction(BydExtendUiAction.CommitNumber(NumberTarget.Output(OutputNumber.CornerRadius), it)) },
            0f..48f, adjustable = true, slider = true, sliderDots = true,
            identity = NumberTarget.Output(OutputNumber.CornerRadius),
            onPreview = { value, session ->
                onPreview(NumberTarget.Output(OutputNumber.CornerRadius), value, session)
            },
            onCommitSession = { value, session -> onAction(BydExtendUiAction.CommitNumber(
                NumberTarget.Output(OutputNumber.CornerRadius), value, session)) }) }
        row("transparency") { NumericSetting(strings.text("Прозорість камер", "Camera transparency"),
            state.cameraOutput.transparency, "%", colors,
            { onAction(BydExtendUiAction.CommitNumber(NumberTarget.Output(OutputNumber.Transparency), it)) },
            0f..100f, adjustable = true, slider = true,
            identity = NumberTarget.Output(OutputNumber.Transparency),
            onPreview = { value, session ->
                onPreview(NumberTarget.Output(OutputNumber.Transparency), value, session)
            },
            onCommitSession = { value, session -> onAction(BydExtendUiAction.CommitNumber(
                NumberTarget.Output(OutputNumber.Transparency), value, session)) }) }
        row("cluster-auto-fullscreen") { SwitchLine(strings.text(
            "Автоматично вмикати повноекранний режим приборки для камер на приборці",
            "Automatically enable cluster full-screen mode for cameras on the cluster"), "",
            state.cameraOutput.clusterAutoFullscreen,
            { onAction(BydExtendUiAction.Toggle(ToggleTarget.Simple(ToggleId.ClusterAutoFullscreen), it)) },
            colors) }
        val alternative = state.cameraOutput.clusterAlternative
        row("cluster-method") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(strings.resource(R.string.cluster_method), Modifier.weight(1f), color = colors.text)
                    Segmented(listOf(strings.resource(R.string.cluster_method_stock),
                        strings.resource(R.string.cluster_method_alternative)),
                        if (alternative) 1 else 0, colors, Modifier.weight(1.4f)) {
                        onAction(BydExtendUiAction.Toggle(ToggleTarget.Simple(ToggleId.ClusterAlternative), it == 1))
                    }
                }
                Text(strings.resource(R.string.cluster_method_hint), color = colors.muted, fontSize = 13.sp)
            }
        }
        row("cluster-restore") {
            SwitchLine(strings.resource(R.string.cluster_restore),
                strings.resource(if (alternative) R.string.cluster_restore_alternative_hint
                    else R.string.cluster_restore_hint), state.cameraOutput.clusterRestore,
                { onAction(BydExtendUiAction.Toggle(ToggleTarget.Simple(ToggleId.ClusterRestore), it)) }, colors)
        }
    }

    FormSection(strings.resource(com.byd.extend.R.string.camera_channel_bindings), colors,
        key = "camera-channel-bindings") {
        val choices = listOf(SelectionId.CameraChannelFront, SelectionId.CameraChannelRear,
            SelectionId.CameraChannelLeft, SelectionId.CameraChannelRight)
        choices.forEachIndexed { direction, selection ->
            val slot = com.byd.extend.MotionDirectionIcon.sourceIndexFor(direction)
            row("channel-$slot") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    com.byd.extend.ui.motion.MotionCameraTile(direction, Modifier.size(132.dp, 76.dp))
                    Text(cameraChannelName(slot, strings), Modifier.weight(1f), color = colors.text)
                    Segmented(listOf("1", "2", "3", "4"), state.cameraOutput.bindings.physical(slot) - 1,
                        colors, Modifier.weight(2f)) {
                        onAction(BydExtendUiAction.Select(SelectionTarget.Simple(selection), it))
                    }
                }
            }
        }
        this
    }
    return this
}

private fun com.byd.extend.LogShareRuntime.Job.preparesArchive() =
    inProgress && phase != "uploading" && phase != "offline" && phase != "upload_failed"

@Composable
private fun FormScope.LogSettings(state: SettingsUiState, strings: UiStrings, colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit): FormScope {
    FormSection(strings.settingsCategories[2], colors, bodyPadding = 0.dp, key = "logs") {
        val operationFeedbackHidden = state.feedbackOperation in setOf(
            SettingsOperation.Logs,
            SettingsOperation.Compatibility,
            SettingsOperation.Preset,
            SettingsOperation.Import,
        )
        if (state.feedback.visible && !operationFeedbackHidden) {
            row("feedback") { Box(Modifier.padding(14.dp)) { StatusText(state.feedback, colors) } }
        }
        row("actions") { SettingsActionRow(strings.text("Діагностичні логи", "Diagnostic logs"),
            strings.text("Поділитися або очистити локальну історію", "Share or clear local history"), colors) {
            val jobs = rememberLogShareJobs()
            val inProgress = jobs.any { it.inProgress }
            val available = state.logOperation.enabled && !state.logOperation.pending && !state.compatibilityExporting
            val context = androidx.compose.ui.platform.LocalContext.current
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                ActionButton(if (inProgress) strings.resource(com.byd.extend.R.string.show_progress)
                    else strings.text("Поділитись", "Share"), colors, Modifier.width(190.dp),
                    icon = Icons.Outlined.Share.takeUnless { inProgress }, primary = true,
                    enabled = if (inProgress) jobs.any { it.inProgress && it.hidden } else available) {
                    if (inProgress) com.byd.extend.LogShareRuntime.get(context.applicationContext).showHidden()
                    else onAction(BydExtendUiAction.Run(CommandId.ShareLogs))
                }
                ActionButton(strings.text("Зберегти як…", "Save as…", "另存为…"), colors, Modifier.width(190.dp),
                    mainBackground = true, enabled = available && jobs.none { it.preparesArchive() }) {
                    onAction(BydExtendUiAction.Run(CommandId.SaveLogs))
                }
                ActionButton(strings.text("Очистити логи", "Clear logs"), colors, Modifier.width(190.dp),
                    enabled = available, mainBackground = true) {
                    onAction(BydExtendUiAction.Run(CommandId.ClearLogs))
                }
            }
        } }
        row("divider-1") { Divider(colors) }
        row("extended-logs") { Box(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            SwitchLine(strings.text("Зберігати розширені логи", "Save extended logs", "保存扩展日志"),
                strings.text(
                    "Може збільшити навантаження на процесор і використання сховища.",
                    "May increase CPU load and storage use.",
                    "可能会增加 CPU 负载和存储空间占用。",
                ),
                state.extendedLogs, { onAction(BydExtendUiAction.Toggle(
                    ToggleTarget.Simple(ToggleId.ExtendedLogs), it)) }, colors, compactSwitch = false)
        } }
        row("divider-2") { Divider(colors) }
        row("record-logcat") { Box(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            SwitchLine(strings.text("Записувати logcat", "Record logcat", "记录 logcat"),
                strings.text("Розмір файлу швидко збільшується, використовуйте з обережністю та очищайте логи після відправки.",
                    "The file size grows quickly. Use with caution and clear the logs after sending them.",
                    "日志文件大小会快速增长，请谨慎使用，并在发送后清除日志。"),
                state.recordLogcat, { onAction(BydExtendUiAction.Toggle(
                    ToggleTarget.Simple(ToggleId.RecordLogcat), it)) }, colors, compactSwitch = false)
        } }
        row("divider-3") { Divider(colors) }
        row("compatibility") { SettingsActionRow(strings.text("Експортувати конфігурацію", "Export configuration", "导出配置"),
            strings.resource(com.byd.extend.R.string.system_details_for_compatibility_checks),
            colors, verticalPadding = 8.dp) {
            val exporting = state.compatibilityExporting
            val jobs = rememberLogShareJobs()
            val available = state.compatibilityOperation.enabled && !state.compatibilityOperation.pending &&
                jobs.none { it.preparesArchive() }
            Row(Modifier.width(586.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(if (exporting) strings.resource(com.byd.extend.R.string.show_progress)
                    else strings.text("Поділитись", "Share"), colors, Modifier.width(190.dp),
                    icon = Icons.Outlined.Share.takeUnless { exporting }, primary = true, enabled = exporting || available) {
                    onAction(BydExtendUiAction.Run(CommandId.ShareCompatibilityPackage))
                }
                ActionButton(strings.text("Зберегти як…", "Save as…", "另存为…"), colors, Modifier.width(190.dp),
                    mainBackground = true, enabled = available) {
                    onAction(BydExtendUiAction.Run(CommandId.SaveCompatibilityPackage))
                }
            }
        } }
        row("divider-4") { Divider(colors) }
        row("presets") { SettingsActionRow(strings.text("Пресети камер", "Camera presets"),
            strings.text("Експорт і завантаження налаштувань камер", "Export and load camera settings"),
            colors, verticalPadding = 8.dp) {
            Row(Modifier.width(586.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(strings.text("Поділитись", "Share"), colors, Modifier.width(190.dp),
                    icon = Icons.Outlined.Share, primary = true,
                    enabled = state.presetOperation.enabled && !state.presetOperation.pending && !state.compatibilityExporting) {
                    onAction(BydExtendUiAction.Run(CommandId.ExportCameraPresets))
                }
                ActionButton(strings.text("Зберегти як…", "Save as…", "另存为…"), colors, Modifier.width(190.dp),
                    mainBackground = true,
                    enabled = state.presetOperation.enabled && !state.presetOperation.pending && !state.compatibilityExporting) {
                    onAction(BydExtendUiAction.Run(CommandId.SaveCameraPresets))
                }
                ActionButton(strings.text("Завантажити", "Load"), colors, Modifier.width(190.dp),
                    enabled = state.presetOperation.enabled && !state.presetOperation.pending && !state.compatibilityExporting) {
                    onAction(BydExtendUiAction.Run(CommandId.LoadCameraPresets))
                }
            }
        } }
        row("divider-5") { Divider(colors) }
        row("import") { SettingsActionRow(strings.text("Імпортувати налаштування", "Import settings"),
            strings.text("Перенести налаштування з попереднього застосунку",
                "Transfer settings from the previous application"), colors, verticalPadding = 8.dp) {
            ActionButton(strings.text("Імпортувати", "Import"), colors, Modifier.width(190.dp),
                enabled = state.importOperation.enabled && !state.importOperation.pending, mainBackground = true) {
                onAction(BydExtendUiAction.Run(CommandId.ImportLegacySettings))
            }
        } }
        if (state.restoreLegacyAccessVisible) {
            row("divider-6") { Divider(colors) }
            row("restore-access") { SettingsActionRow(strings.text("Відновити доступ", "Restore access"),
                strings.text("Відновити доступ без повторного імпорту", "Restore access without importing again"), colors) {
                ActionButton(strings.text("Відновити", "Restore"), colors, Modifier.width(190.dp)) {
                    onAction(BydExtendUiAction.Run(CommandId.RestoreLegacyAccess))
                }
            } }
        }
        this
    }
    return this
}
