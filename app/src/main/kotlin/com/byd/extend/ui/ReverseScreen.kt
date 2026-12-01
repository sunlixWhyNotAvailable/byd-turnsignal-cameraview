package com.byd.extend.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.Text
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun ReverseScreen(
    state: ReverseUiState,
    strings: UiStrings,
    colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit,
    cameraHost: @Composable (CameraHostSlot) -> Unit,
    onPreview: (NumberTarget, String, Long) -> String?,
) {
    val selected = state.selectedElement
    val cameraElement = selected in listOf(ReverseElement.Rear, ReverseElement.RearLeft, ReverseElement.RearRight)
    val profileId = CameraProfileId.Reverse(selected, state.selectedSource)
    val profile = state.profiles[profileId] ?: CameraProfileUiState()
    // Reverse composition owns one frame lifecycle even when the selected control is the
    // background/widget or a different camera pane.  Keep the display status on the canonical
    // Rear profile; calibration remains selected-profile scoped below.
    val compositionStatusProfile = CameraProfileId.Reverse(ReverseElement.Rear, state.selectedSource)
    val compositionStatus = state.profiles[compositionStatusProfile]?.operation?.status
        ?: StatusUiState()
    val gearSwitchEnabled = state.hasAnyFrontIntegration()
    val sourceIndex = reverseSourceIndex(selected, state.selectedSource)
    val profileControls: @Composable FormScope.() -> FormScope = {
        row("profile-enabled") { SwitchLine(strings.text("Увімкнути задній вид", "Enable reverse view"), "", state.enabled,
            { onAction(BydExtendUiAction.Toggle(ToggleTarget.Simple(ToggleId.ReverseEnabled), it)) }, colors) }
        row("profile-element") { ChoiceField(strings.text("Елемент", "Element"), strings.reverseElements, selected.ordinal,
            { onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.ReverseElement), it)) }, colors) }
        row("profile-cluster-auto-switch") { SwitchLine(
            strings.text("Автоматично перемикати приборку", "Switch the cluster automatically"),
            strings.text("Тільки для камер на приборці, при активації",
                "Only for cameras on the cluster, on activation"),
            state.clusterAutoSwitch,
            { onAction(BydExtendUiAction.Toggle(ToggleTarget.Simple(ToggleId.ReverseClusterAutoSwitch), it)) },
            colors) }
        if (cameraElement) {
            row("profile-front-integration") { SwitchLine(
                if (selected == ReverseElement.Rear) strings.text("Інтеграція передньої камери", "Integrate front camera")
                else strings.text("Інтеграція передніх камер", "Integrate front cameras"), "",
                state.frontIntegration[selected] == true,
                { onAction(BydExtendUiAction.Toggle(
                    ToggleTarget.Reverse(ToggleId.ReverseFrontIntegration, selected), it)) }, colors,
            ) }
        }
        row("profile-switch-by-gear") { ChoiceField(strings.text("Перемикати за передачею", "Switch cameras by gear"),
            listOf(strings.resource(com.byd.extend.R.string.gear_switch_no),
                strings.resource(com.byd.extend.R.string.gear_switch_native),
                strings.resource(com.byd.extend.R.string.gear_switch_ours),
                strings.resource(com.byd.extend.R.string.gear_switch_both)),
            state.gearSwitching,
            { onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.ReverseGearSwitching), it)) }, colors,
            optionEnabled = { it < 2 || gearSwitchEnabled }) }
        if (selected == ReverseElement.Widget) {
            row("profile-widget-key") { ReverseWidgetLearningRow(state.steeringKeyCode, strings, colors, onAction) }
        }
        if (cameraElement) {
            row("profile-source") { Segmented(listOf(strings.text("Задня", "Rear"), strings.text("Передня", "Front")),
                state.selectedSource.ordinal, colors, Modifier.fillMaxWidth().testTag("reverse-source"),
                enabled = { it == ReverseSource.Rear.ordinal || state.frontIntegration[selected] == true }) {
                onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.ReverseSource), it))
            } }
        }
        if (selected == ReverseElement.Rear) {
            row("reverse-direction-guidelines") { SwitchLine(
                strings.text("Лінії напрямку", "Direction guidelines", "行驶轨迹线"),
                strings.text("Недоступно в цій версії", "Not available in this build", "当前版本暂不可用"),
                state.directionGuidelines,
                { onAction(BydExtendUiAction.Toggle(ToggleTarget.ReverseSource(
                    ToggleId.ReverseDirectionGuidelines, state.selectedSource), it)) }, colors,
                enabled = false) }
            row("reverse-camera-shift-with-steering") { SwitchLine(
                strings.text("Зміщення від оберту керма", "Camera shift with steering", "随方向盘转动偏移画面"), "",
                state.cameraShiftWithSteering,
                { onAction(BydExtendUiAction.Toggle(ToggleTarget.ReverseSource(
                    ToggleId.ReverseCameraShiftWithSteering, state.selectedSource), it)) }, colors) }
        }
        row("profile-presets") { ProfilePresetButtons(profileId, profile.presetAvailable,
            selected == ReverseElement.RearLeft || selected == ReverseElement.RearRight ||
                selected == ReverseElement.Rear,
            strings, colors, onAction) }
        this
    }
    ScreenSurface(colors, scroll = false, compact = true) {
        if (state.section == CameraSection.Calibration && cameraElement) {
            CameraWorkspace(
                pageTab = 4, section = state.section, reverse = true, calibrationEnabled = true,
                previewTitle = strings.text("Калібрування", "Calibration"), strings = strings, colors = colors,
                onSection = {
                    onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.CameraSection), it.ordinal))
                },
                profileStatus = profile.operation.status,
                panoramaStatus = state.panoramaOperation.status,
                profileControls = profileControls,
                controls = {
                    CameraProfileControls(profileId, profile, state.section, false, strings, colors, onAction,
                        onPreview = onPreview,
                        parameters = { this })
                },
                preview = { CameraProfilePreview(
                    profileId, sourceIndex, profile, state.section, strings, colors, onAction, cameraHost) },
            )
        } else {
            CameraWorkspace(
                pageTab = 4, section = state.section, reverse = true, calibrationEnabled = cameraElement,
                previewTitle = strings.text("Композиція заднього ходу", "Reverse composition") +
                    " • ${strings.reverseElements[selected.ordinal]}",
                strings = strings, colors = colors,
                onSection = {
                    onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.CameraSection), it.ordinal))
                },
                profileStatus = compositionStatus,
                panoramaStatus = state.panoramaOperation.status,
                profileControls = profileControls,
                controls = {
                    if (state.section == CameraSection.Parameters) {
                        ReverseElement.entries.forEach { element ->
                            val visible = state.geometry[element]?.visible ?: true
                            row("reverse-visible-${element.name}") { SwitchLine(strings.reverseElements[element.ordinal], "", visible,
                                { onAction(BydExtendUiAction.Toggle(
                                    ToggleTarget.Reverse(ToggleId.ReverseElementVisible, element), it)) },
                                colors) }
                        }
                        row("reverse-border") { CameraBorderControls(profileId, profile, strings, colors, onAction) }
                    } else {
                        ReverseCompositionControls(state, selected, cameraElement, strings, colors, onAction)
                    }
                },
                preview = {
                    ReverseCompositionFrame(state, cameraHost, selected)
                },
            )
        }
    }
}

@Composable
private fun ReverseWidgetLearningRow(
    steeringKeyCode: Int,
    strings: UiStrings,
    colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().testTag("reverse-key-binding"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ActionButton(
            strings.text("Вибрати кнопку…", "Select button…"), colors,
            Modifier.weight(1.15f).testTag("reverse-key-learn"), primary = true,
        ) { onAction(BydExtendUiAction.Run(CommandId.ReverseLearnButton)) }
        val keyLabel = steeringButtonLabel(steeringKeyCode, strings)
        Box(
            Modifier.weight(1f).height(44.dp).testTag("reverse-key-value").clip(RoundedCornerShape(7.dp))
                .background(colors.field)
                .border(1.dp, colors.borderStrong, RoundedCornerShape(7.dp))
                .semantics {
                    contentDescription = strings.format(
                        "Вибрана кнопка: %1\$s", "Selected button: %1\$s",
                        "已选按键：%1\$s", keyLabel)
                }
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                keyLabel, color = colors.text, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        ActionButton(
            "", colors,
            Modifier.size(44.dp).testTag("reverse-key-reset").semantics {
                contentDescription = strings.text("Скинути кнопку", "Reset button")
            },
            icon = Icons.Outlined.Refresh,
            enabled = steeringKeyCode >= 0,
            mainBackground = true,
        ) { onAction(BydExtendUiAction.Run(CommandId.ReverseResetButton)) }
    }
}

@Composable
private fun FormScope.ReverseCompositionControls(
    state: ReverseUiState,
    selected: ReverseElement,
    cameraElement: Boolean,
    strings: UiStrings,
    colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit,
): FormScope {
    row("reverse-display-target") { Segmented(
        listOf(strings.resource(com.byd.extend.R.string.reverse_target_tablet),
            strings.resource(com.byd.extend.R.string.reverse_target_cluster)),
        state.selectedTarget.ordinal, colors, Modifier.fillMaxWidth(),
    ) { target -> onAction(BydExtendUiAction.Select(
        SelectionTarget.Simple(SelectionId.ReverseTarget), target)) } }
    val geometry = state.geometry[selected] ?: ReverseGeometryUiState()
    fun commit(field: ReverseGeometryNumber, value: String) {
        onAction(BydExtendUiAction.CommitNumber(
            NumberTarget.ReverseGeometry(selected, field, state.selectedTarget), value))
    }
    val width = (geometry.width.toFloatOrNull() ?: 100f).coerceIn(5f, 100f)
    val height = (geometry.height.toFloatOrNull() ?: 100f).coerceIn(5f, 100f)
    val x = (geometry.x.toFloatOrNull() ?: 0f).coerceIn(0f, 100f)
    val y = (geometry.y.toFloatOrNull() ?: 0f).coerceIn(0f, 100f)
    row("reverse-position") { CoordinatePair(geometry.x, geometry.y, colors,
        { commit(ReverseGeometryNumber.X, it) }, { commit(ReverseGeometryNumber.Y, it) },
        NumberTarget.ReverseGeometry(selected, ReverseGeometryNumber.X, state.selectedTarget),
        NumberTarget.ReverseGeometry(selected, ReverseGeometryNumber.Y, state.selectedTarget),
        maxX = 100f - width, maxY = 100f - height,
        horizontalTitle = strings.text("Горизонталь", "Horizontal"),
        verticalTitle = strings.text("Вертикаль", "Vertical")) }
    row("reverse-size") { GeometryPair(strings.text("Ширина", "Width"), geometry.width,
        { commit(ReverseGeometryNumber.Width, it) }, strings.text("Висота", "Height"), geometry.height,
        { commit(ReverseGeometryNumber.Height, it) }, colors,
        5f..(100f - x).coerceAtLeast(5f), "reverse-size-pair",
        secondRange = 5f..(100f - y).coerceAtLeast(5f),
        identityFirst = NumberTarget.ReverseGeometry(selected, ReverseGeometryNumber.Width, state.selectedTarget),
        identitySecond = NumberTarget.ReverseGeometry(selected, ReverseGeometryNumber.Height, state.selectedTarget)) }
    row("reverse-layer") { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ActionButton(strings.text("Нижче шар", "Lower layer"), colors, Modifier.weight(1f), height = 32.dp,
            enabled = cameraElement && state.zOrder.indexOf(selected) > 0) {
            onAction(BydExtendUiAction.Run(CommandId.ReverseLower))
        }
        ActionButton(strings.text("Вище шар", "Raise layer"), colors, Modifier.weight(1f), height = 32.dp,
            enabled = cameraElement && state.zOrder.indexOf(selected) in 0 until state.zOrder.lastIndex) {
            onAction(BydExtendUiAction.Run(CommandId.ReverseRaise))
        }
    } }
    row("reverse-reset") { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        ActionButton(strings.text("Скинути композицію", "Reset layout"), colors, Modifier.width(260.dp), mainBackground = true) {
            onAction(BydExtendUiAction.Run(CommandId.ReverseResetLayout, reverseElement = selected))
        }
    } }
    return this
}

@Composable
private fun ReverseCompositionFrame(
    state: ReverseUiState,
    cameraHost: @Composable (CameraHostSlot) -> Unit,
    selected: ReverseElement,
) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        val aspect = state.displayGeometry.aspect.takeIf { it.isFinite() && it > 0f } ?: (16f / 9f)
        val width = minOf(maxWidth, maxHeight * aspect)
        Box(Modifier.size(width, width / aspect).clip(RoundedCornerShape(7.dp))) {
            cameraHost(CameraHostSlot(CameraHostKind.ReverseComposition,
                reverseElement = selected,
                editable = state.section == CameraSection.Placement,
                displayTarget = state.selectedTarget))
        }
    }
}

private fun reverseSourceIndex(element: ReverseElement, source: ReverseSource): Int = when {
    source == ReverseSource.Front && element == ReverseElement.Rear -> 4
    source == ReverseSource.Front && element == ReverseElement.RearLeft -> 2
    source == ReverseSource.Front -> 3
    element == ReverseElement.Rear -> 1
    element == ReverseElement.RearLeft -> 2
    else -> 3
}
