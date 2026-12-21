package com.byd.extend.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.byd.extend.R
import com.byd.extend.RearBlindSettings

@Composable
internal fun BlindScreen(
    state: BlindUiState,
    strings: UiStrings,
    colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit,
    cameraHost: @Composable (CameraHostSlot) -> Unit,
    onPreview: (NumberTarget, String, Long) -> String?,
) {
    val groupIndicatorPosition by animateFloatAsState(
        state.selectedGroup.ordinal.toFloat(), tween(durationMillis = 180, delayMillis = 0),
        label = "blindGroupIndicator",
    )
    val sideIndicatorPosition by animateFloatAsState(
        state.selectedSide.ordinal.toFloat(), tween(durationMillis = 180, delayMillis = 0),
        label = "blindSideIndicator",
    )
    val profileId = CameraProfileId.Blind(state.selectedGroup, state.selectedSide)
    val profile = state.profiles[profileId] ?: CameraProfileUiState()
    val rules = state.rules[state.selectedGroup] ?: BlindRuleUiState()
    val sourceIndex = if (state.selectedSide == CameraSide.Left) 2 else 3
    val label = strings.text(
        (if (state.selectedGroup == CameraGroup.Rear) "Задня " else "Передня ") +
            if (state.selectedSide == CameraSide.Left) "ліва" else "права",
        "${state.selectedGroup.name} ${state.selectedSide.name}",
    )
    ScreenSurface(colors, scroll = false, compact = true) {
        CameraWorkspace(
            pageTab = 1,
            section = state.effectiveSection,
            settingsVisible = state.settingsVisible,
            reverse = false,
            calibrationEnabled = true,
            previewTitle = strings.format(
                "Попередній перегляд • %1\$s", "Preview • %1\$s", "预览 • %1\$s", label),
            strings = strings,
            colors = colors,
            onSection = {
                onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.CameraSection), it.ordinal))
            },
            profileStatus = profile.operation.status,
            profileControls = profileControls@{
                row("profile-selector") { Row(Modifier.height(40.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Segmented(listOf(strings.text("Задні", "Rear"), strings.text("Передні", "Front")),
                        state.selectedGroup.ordinal, colors, Modifier.weight(1f), groupIndicatorPosition) {
                        onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.BlindGroup), it))
                    }
                    Segmented(listOf(strings.text("Ліва", "Left"), strings.text("Права", "Right")),
                        state.selectedSide.ordinal, colors, Modifier.weight(1f), sideIndicatorPosition) {
                        onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.BlindSide), it))
                    }
                } }
                if (state.selectedGroup == CameraGroup.Rear) {
                    row("profile-turn") { ChoiceField(
                        strings.resource(R.string.blind_turn_display),
                        listOf(strings.resource(R.string.blind_turn_off), strings.resource(R.string.blind_turn_always),
                            strings.resource(R.string.blind_turn_with_object)), state.rearTurnMode,
                        { onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.BlindTurnMode), it)) },
                        colors, optionEnabled = { !state.autoShow || it != RearBlindSettings.WITH_OBJECT },
                        selectedMaxLines = 2,
                    ) }
                    row("profile-auto") { SwitchLine(
                        strings.resource(R.string.blind_auto_show), "", state.autoShow,
                        { onAction(BydExtendUiAction.Toggle(ToggleTarget.Blind(ToggleId.BlindAutoShow, CameraGroup.Rear), it)) },
                        colors, enabled = state.rearTurnMode != RearBlindSettings.WITH_OBJECT,
                    ) }
                    if (state.autoShow) row("profile-object-hold") {
                        val target = NumberTarget.Blind(CameraGroup.Rear, BlindNumber.ObjectHold)
                        NumericSetting(strings.resource(R.string.blind_object_hold), rules.objectHoldSeconds,
                            strings.resource(R.string.camera_seconds_suffix), colors,
                            { onAction(BydExtendUiAction.CommitNumber(target, it)) },
                            range = 0f..RearBlindSettings.MAX_HOLD.toFloat(), adjustable = true,
                            wholeNumbersOnly = true, compactSuffix = true, inputWidth = 36.dp, identity = target)
                    }
                } else {
                    row("profile-enabled") { SwitchLine(
                        strings.text("Увімкнути передні камери", "Enable front cameras"), "", state.frontEnabled,
                        { onAction(BydExtendUiAction.Toggle(ToggleTarget.Blind(ToggleId.BlindFront, CameraGroup.Front), it)) },
                        colors,
                    ) }
                }
                if (!state.settingsVisible) return@profileControls this
                row("profile-panorama") { SwitchLine(
                    strings.text(
                        "Не показувати під час панорамного виду",
                        "Do not show while panorama is open",
                        "全景视图开启时不显示",
                    ), strings.text("Тільки для планшету", "Tablet only", "仅限平板"), rules.suppressWhilePanorama,
                    { onAction(BydExtendUiAction.Toggle(ToggleTarget.Blind(
                        ToggleId.BlindSuppressWhilePanorama, state.selectedGroup), it)) }, colors,
                ) }
                row("profile-short-turn-hold") { SwitchLine(
                    strings.resource(com.byd.extend.R.string.camera_hold_enabled),
                    strings.resource(com.byd.extend.R.string.camera_hold_duration_hint),
                    rules.holdAfterShortTurn,
                    { onAction(BydExtendUiAction.Toggle(ToggleTarget.Blind(
                        ToggleId.BlindHoldAfterShortTurn, state.selectedGroup), it)) }, colors,
                    enabled = state.turnEnabled, beforeSwitch = {
                        NumericSetting(
                            strings.resource(com.byd.extend.R.string.camera_hold_duration),
                            rules.holdDurationSeconds,
                            strings.resource(com.byd.extend.R.string.camera_seconds_suffix), colors,
                            { onAction(BydExtendUiAction.CommitNumber(
                                NumberTarget.BlindHoldDuration(state.selectedGroup), it)) },
                            range = 1f..5f, adjustable = true, inlineLabel = true, enabled = state.turnEnabled,
                            showLabel = false, compactSuffix = true, narrowInput = true,
                            identity = NumberTarget.BlindHoldDuration(state.selectedGroup),
                        )
                    },
                ) }
                row("profile-presets") { ProfilePresetButtons(
                    profileId, profile.presetAvailable, true, strings, colors, onAction) }
            },
            controls = {
                CameraProfileControls(profileId, profile, state.section, true, strings, colors, onAction,
                    onPreview = onPreview,
                    parameters = { BlindParameters(state.selectedGroup, rules, state.turnEnabled, strings, colors, onAction) })
            },
            preview = { CameraProfilePreview(
                profileId, sourceIndex, profile, state.effectiveSection, strings, colors, onAction, cameraHost) },
        )
    }
}

@Composable
private fun FormScope.BlindParameters(
    group: CameraGroup,
    rules: BlindRuleUiState,
    turnEnabled: Boolean,
    strings: UiStrings,
    colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit,
): FormScope {
    row("blind-min-speed") { NumericSetting(strings.text("Мінімальна швидкість", "Minimum speed"), rules.minimumSpeed,
        strings.text("км/год", "km/h"), colors,
        { onAction(BydExtendUiAction.CommitNumber(NumberTarget.Blind(group, BlindNumber.MinimumSpeed), it)) }, 0f..300f,
        identity = NumberTarget.Blind(group, BlindNumber.MinimumSpeed)) }
    row("blind-max-speed") { NumericSetting(strings.text("Максимальна швидкість", "Maximum speed"), rules.maximumSpeed,
        strings.text("км/год", "km/h"), colors,
        { onAction(BydExtendUiAction.CommitNumber(NumberTarget.Blind(group, BlindNumber.MaximumSpeed), it)) }, 0f..300f,
        identity = NumberTarget.Blind(group, BlindNumber.MaximumSpeed)) }
    val angle = NumberTarget.Blind(group, BlindNumber.SteeringAngle)
    if (group == CameraGroup.Rear) {
        row("blind-sharp-turn") {
            val title = strings.text("Протилежна камера\nрізкого повороту", "Opposite camera\non sharp turns")
            SwitchLine(title, "", rules.sharpTurnEnabled,
                { onAction(BydExtendUiAction.Toggle(ToggleTarget.Blind(ToggleId.BlindSharpTurn, group), it)) },
                colors, enabled = turnEnabled, beforeSwitch = {
                    NumericSetting(title, rules.steeringAngle, "°", colors,
                        { onAction(BydExtendUiAction.CommitNumber(angle, it)) }, 0f..780f,
                        enabled = turnEnabled, inlineLabel = true, showLabel = false, identity = angle)
                })
        }
        row("blind-warning-mode") { ChoiceField(strings.text("Підсвітка об’єкта у сліпій зоні", "Blind-spot object highlight"),
            listOf(strings.text("Вимкнена", "Off"), strings.text("Постійно", "Steady"),
                strings.text("Пульсація", "Pulse")), rules.warningMode,
            { onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.BlindWarningMode), it)) }, colors) }
    } else {
        row("blind-steering-angle") { NumericSetting(
            strings.text("Мінімальний кут керма", "Minimum steering angle"), rules.steeringAngle, "°", colors,
            { onAction(BydExtendUiAction.CommitNumber(angle, it)) }, 0f..780f, identity = angle) }
        row("blind-turn-required") { SwitchLine(strings.text("Обов'язково поворотник", "Turn signal required"), "", rules.turnRequired,
            { onAction(BydExtendUiAction.Toggle(ToggleTarget.Blind(ToggleId.BlindTurnRequired, group), it)) }, colors) }
    }
    return this
}

@Composable
internal fun ParkingScreen(
    state: ParkingUiState,
    strings: UiStrings,
    colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit,
    cameraHost: @Composable (CameraHostSlot) -> Unit,
    onPreview: (NumberTarget, String, Long) -> String?,
) {
    val view = state.selectedView
    val viewState = state.views[view] ?: ParkingViewUiState()
    val profileId = CameraProfileId.Parking(view)
    val label = strings.parkingViews[view.ordinal]
    ScreenSurface(colors, scroll = false, compact = true) {
        CameraWorkspace(
            pageTab = 2,
            section = state.section,
            reverse = false,
            calibrationEnabled = true,
            previewTitle = strings.format(
                "Попередній перегляд • %1\$s", "Preview • %1\$s", "预览 • %1\$s", label),
            strings = strings,
            colors = colors,
            onSection = {
                onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.CameraSection), it.ordinal))
            },
            profileStatus = viewState.profile.operation.status,
            profileControls = {
                row("profile-view") { ChoiceField(strings.text("Вид камери", "Camera view"), strings.parkingViews, view.ordinal,
                    { onAction(BydExtendUiAction.Select(SelectionTarget.Simple(SelectionId.ParkingView), it)) }, colors) }
                row("profile-enabled") { SwitchLine(strings.text("Увімкнути камеру", "Enable camera"), "", viewState.enabled,
                    { onAction(BydExtendUiAction.Toggle(ToggleTarget.Parking(ToggleId.ParkingView, view), it)) }, colors) }
                row("profile-bulk") { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton(strings.text("Увімкнути всі камери", "Enable all cameras"), colors,
                        Modifier.weight(1f), height = 32.dp) {
                        onAction(BydExtendUiAction.Run(CommandId.EnableAllParking))
                    }
                    ActionButton(strings.text("Вимкнути всі камери", "Disable all cameras"), colors,
                        Modifier.weight(1f), height = 32.dp) {
                        onAction(BydExtendUiAction.Run(CommandId.DisableAllParking))
                    }
                } }
                row("profile-presets") { ProfilePresetButtons(
                    profileId, viewState.profile.presetAvailable, true, strings, colors, onAction) }
            },
            controls = {
                CameraProfileControls(profileId, viewState.profile, state.section, false, strings, colors, onAction,
                    onPreview = onPreview,
                    placementExtra = {
                        row("placement-sync-size") { SwitchLine(strings.text("Синхронізувати розмір", "Synchronize size"), "",
                            state.synchronizeSize,
                            { onAction(BydExtendUiAction.Toggle(
                                ToggleTarget.Parking(ToggleId.ParkingSynchronizeSize), it)) }, colors) }
                    },
                    parameters = { ParkingParameters(state, view, viewState, strings, colors, onAction) })
            },
            preview = { CameraProfilePreview(
                profileId, view.sourceIndex, viewState.profile, state.section, strings,
                colors, onAction, cameraHost) },
        )
    }
}

@Composable
private fun FormScope.ParkingParameters(
    state: ParkingUiState,
    view: ParkingView,
    viewState: ParkingViewUiState,
    strings: UiStrings,
    colors: UiPalette,
    onAction: (BydExtendUiAction) -> Unit,
): FormScope {
    row("parking-trigger-distance") { NumericSetting(strings.text("Відстань спрацювання", "Trigger distance"), viewState.triggerDistance,
        strings.text("см", "cm"), colors,
        { onAction(BydExtendUiAction.CommitNumber(NumberTarget.Parking(view, ParkingNumber.TriggerDistance), it)) }, 0f..150f,
        identity = NumberTarget.Parking(view, ParkingNumber.TriggerDistance)) }
    row("parking-max-speed") { NumericSetting(strings.text("Макс. швидкість • усі види", "Max. speed • all views"), state.maximumSpeed,
        strings.text("км/год", "km/h"), colors,
        { onAction(BydExtendUiAction.CommitNumber(NumberTarget.Parking(null, ParkingNumber.MaximumSpeed), it)) }, 0f..300f,
        identity = NumberTarget.Parking(null, ParkingNumber.MaximumSpeed)) }
    if (view in listOf(ParkingView.FrontLeft, ParkingView.FrontRight, ParkingView.RearRight, ParkingView.RearLeft)) {
        val central = if (view == ParkingView.FrontLeft || view == ParkingView.FrontRight) {
            strings.text("Передня", "Front")
        } else strings.text("Задня", "Rear")
        row("parking-central") { SwitchLine(strings.text("Додати центральну камеру", "Add the central camera"), central,
            viewState.addCentralCamera,
            { onAction(BydExtendUiAction.Toggle(ToggleTarget.Parking(ToggleId.ParkingAddCentral, view), it)) }, colors) }
    }
    row("parking-alongside-reverse") { SwitchLine(strings.text("Разом із заднім ходом", "Alongside reverse"), "", state.alongsideReverse,
        { onAction(BydExtendUiAction.Toggle(ToggleTarget.Parking(ToggleId.ParkingAlongsideReverse), it)) }, colors) }
    return this
}
