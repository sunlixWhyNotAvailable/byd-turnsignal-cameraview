package com.byd.extend.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.unit.dp

@Composable
internal fun Modifier.guideOrScroll(scroll: ScrollState, sidebar: Boolean = false): Modifier =
    LocalGuideFocus.current?.let { guideScroll(it, sidebar) } ?: verticalScroll(scroll)

internal fun guideSnapshot(step: GuideStep, language: UiLanguage, theme: UiTheme): BydExtendUiState {
    val section = when (step.example) {
        GuideExample.Placement -> CameraSection.Placement
        GuideExample.Original, GuideExample.Correction, GuideExample.Output -> CameraSection.Calibration
        else -> CameraSection.Parameters
    }
    val ok = StatusUiState("", StatusTone.Ok, true)
    return BydExtendUiState(
        language = language, theme = theme, activeTab = step.tab,
        header = HeaderUiState(adb = ok, location = ok, weatherEnabled = true),
        settings = SettingsUiState(category = if (step.tab == RootTab.Settings) SettingsCategory.entries[step.category]
            else SettingsCategory.Permissions),
        signals = SignalsUiState(category = if (step.tab == RootTab.Signals) SignalsCategory.entries[step.category]
            else SignalsCategory.TurnSignals, guard = GuardUiState(enabled = true),
            music = MusicUiState(enabled = true), weather = WeatherUiState(enabled = true)),
        avas = AvasUiState(microphone = AvasMicrophoneUiState(
            enabled = true, noiseSuppressionSupported = true, echoCancellationSupported = true)),
        blind = BlindUiState(section = section, autoShow = true, frontEnabled = true,
            selectedGroup = if (step.example == GuideExample.Front) CameraGroup.Front else CameraGroup.Rear),
        parking = ParkingUiState(section = section),
        mirror = MirrorUiState(section = section, frontIntegrated = true),
        reverse = ReverseUiState(enabled = true, section = section, selectedElement = when (step.example) {
            GuideExample.Button -> ReverseElement.Widget
            GuideExample.Center -> ReverseElement.Rear
            else -> ReverseElement.RearLeft
        }),
        debug = DebugUiState(mode = when (step.example) {
            GuideExample.Direct -> DiagnosticMode.Direct
            GuideExample.Avm -> DiagnosticMode.Avm
            else -> DiagnosticMode.Signals
        }),
    )
}


@Composable
internal fun ColumnScope.GuideGroup(id: String, content: @Composable ColumnScope.() -> Unit) {
    if (LocalGuideFocus.current == null) content()
    else Column(Modifier.guideAnchor(id), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}
