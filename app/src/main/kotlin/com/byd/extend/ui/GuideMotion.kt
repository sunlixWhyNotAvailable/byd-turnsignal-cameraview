package com.byd.extend.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.byd.extend.MotionRecordingWidgetSettingsUi
import com.byd.extend.R
import com.byd.extend.ui.motion.MotionCheckupSection

// These forms normally subscribe to storage, camera and transport controllers at composition.
@Composable
internal fun FormScope.GuideMotion(step: GuideStep, p: UiPalette, s: UiStrings): FormScope {
    val tab = step.motionTab
    row("motion-checkup") {
        MotionCheckupSection(p, s, parkedBatteryNotice = tab != 2) {}
        Spacer(Modifier.height(12.dp))
    }
    row("motion-tabs") {
        Segmented(listOf(R.string.cameras_recording, R.string.cameras_tablet, R.string.cameras_viewing)
            .map { s.resource(it) }, listOf(1, 0, 2).indexOf(tab), p, Modifier.fillMaxWidth()) {}
        Spacer(Modifier.height(12.dp))
    }
    if (tab == 2) return GuideViewing(step, p, s)
    row("motion-shared-archive") {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Section(s.resource(R.string.motion_recording_sensitivity), p, Modifier.weight(1f)) {
                Segmented(listOf(R.string.motion_sensitivity_low, R.string.motion_sensitivity_medium,
                    R.string.motion_sensitivity_high).map { s.resource(it) }, 1, p, Modifier.fillMaxWidth()) {}
            }
            Section(s.resource(R.string.motion_archive), p, Modifier.weight(1f)) {
                ActionButton(s.resource(R.string.motion_archive), p, Modifier.fillMaxWidth()) {}
                Text(s.resource(R.string.motion_archive_hint), color = p.muted, fontSize = 13.sp)
            }
        }
        Spacer(Modifier.height(12.dp))
    }
    if (tab == 0) {
        row("motion-tablet-settings") {
            Section(s.resource(R.string.motion_tablet_warnings), p, trailing = { AppSwitch(true, {}, p) }) {
                Text(s.resource(R.string.motion_timing), color = p.muted)
                ChoiceField(s.resource(R.string.motion_lock), listOf(s.resource(R.string.motion_locked),
                    s.resource(R.string.motion_any)), 0, {}, p)
                SwitchLine(s.resource(R.string.motion_only_with_recording), "", false, {}, p)
            }
        }
        return row("tablet-templates") {
            Section(s.resource(R.string.preview), p) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(R.string.motion_edit, R.string.motion_show, R.string.motion_bases, R.string.motion_saved,
                        R.string.motion_import).forEach { ActionButton(s.resource(it), p, Modifier.weight(1f)) {} }
                }
                Text(s.resource(R.string.motion_import_hint), color = p.muted)
            }
        }
    }
    FormSection(s.resource(R.string.motion_video_title), p, key = "motion-video") {
        row("recording-mode") {
            Text(s.resource(R.string.motion_record_mode), color = p.text)
            Segmented(listOf(R.string.motion_record_mode_off, R.string.motion_record_mode_once,
                R.string.motion_record_mode_always).map { s.resource(it) }, 0, p, Modifier.fillMaxWidth()) {}
            Text(s.resource(R.string.motion_record_once_hint), color = p.muted, fontSize = 13.sp)
        }
        row("recording-widget") { MotionRecordingWidgetSettingsUi(p, s) }
        row("options") {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f).guideAnchor("recording-buffer"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    listOf(R.string.motion_before, R.string.motion_after).forEach {
                        NumericSetting(s.resource(it), "10", s.resource(R.string.motion_seconds), p, {}, adjustable = true)
                    }
                    Text(s.resource(R.string.motion_buffer_hint), color = p.muted, fontSize = 13.sp)
                    SwitchLine(s.resource(R.string.motion_audio), s.resource(R.string.motion_audio_hint), false, {}, p)
                }
                Column(Modifier.weight(1f).guideAnchor("recording-video"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(s.resource(R.string.motion_quality), color = p.text)
                    Segmented(listOf(R.string.motion_quality_low, R.string.motion_quality_medium,
                        R.string.motion_quality_high).map { s.resource(it) }, 1, p, Modifier.fillMaxWidth()) {}
                    Text(s.resource(R.string.motion_quality_hint, 1920, 4), color = p.muted, fontSize = 13.sp)
                    ActionButton(s.resource(R.string.motion_composition_edit), p, Modifier.fillMaxWidth()) {}
                }
            }
        }
    }
    FormSection(s.resource(R.string.motion_storage), p, key = "motion-storage") {
        val drives = listOf(R.string.motion_storage_internal, R.string.motion_storage_sd).map { s.resource(it) }
        row("primary") { ChoiceField(s.resource(R.string.motion_storage_primary), drives, 0, {}, p) }
        row("fallback") { SwitchLine(s.resource(R.string.motion_fallback), s.resource(R.string.motion_fallback_hint, drives[1]), true, {}, p) }
        row("sentry-demo") {
            Text(s.resource(R.string.motion_storage_sentry_demo), color = p.muted)
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                drives.forEach { Section(it, p, Modifier.weight(1f)) {
                    Text(s.resource(R.string.motion_storage_numbers, "24", "40", "64"), color = p.text)
                } }
            }
        }
        row("limits") {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                repeat(2) { index ->
                    Column(Modifier.weight(1f)) {
                        GuideGroup("storage-limit-$index") {
                            NumericSetting(s.resource(R.string.motion_quota), "12", s.resource(R.string.motion_gb), p, {}, adjustable = true)
                        }
                        GuideGroup("storage-free-$index") {
                            NumericSetting(s.resource(R.string.motion_keep_free), "5", s.resource(R.string.motion_gb), p, {}, adjustable = true)
                        }
                    }
                }
            }
        }
        row("oem-cleanup") { SwitchLine(s.resource(R.string.motion_oem_cleanup), s.resource(R.string.motion_oem_cleanup_hint), false, {}, p) }
        row("oem-quota") { NumericSetting(s.resource(R.string.motion_oem_quota), "8", s.resource(R.string.motion_gb), p, {}, adjustable = true) }
    }
    return row("motion-recording-battery") {
        Section(s.resource(R.string.cameras_battery_title), p) {
            NumericSetting("SOC", "20", "%", p, {}, adjustable = true)
            NumericSetting(s.resource(R.string.cameras_low_voltage), "12", "V", p, {}, adjustable = true)
            Text(s.resource(R.string.cameras_battery_shared), color = p.muted)
        }
    }
}

@Composable
private fun FormScope.GuideViewing(step: GuideStep, p: UiPalette, s: UiStrings): FormScope {
    val providers = listOf("VDO.Ninja", "Tailscale", "zrok")
    val provider = when (step.example) {
        GuideExample.Tailscale, GuideExample.TailscalePublic -> 1
        GuideExample.Zrok -> 2
        else -> 0
    }
    val public = step.example == GuideExample.TailscalePublic
    FormSection(s.resource(R.string.cameras_viewing), p, key = "viewing", trailing = { AppSwitch(true, {}, p) }) {
        row("method") { ChoiceField(s.resource(R.string.cameras_connection_method), providers, provider, {}, p) }
        row("quality") {
            Text(s.resource(R.string.cameras_viewing_quality), color = p.text)
            Segmented(listOf(R.string.cameras_quality_auto, R.string.cameras_quality_low,
                R.string.cameras_quality_medium, R.string.cameras_quality_high).map { s.resource(it) }, 0, p, Modifier.fillMaxWidth()) {}
        }
        if (provider == 0) row("internal-cameras") {
            Text(s.resource(R.string.cameras_internal), color = p.text)
            Segmented(listOf(R.string.cameras_internal_none, R.string.cameras_internal_cabin,
                R.string.cameras_internal_driver, R.string.cameras_internal_both).map { s.resource(it) }, 0, p, Modifier.fillMaxWidth()) {}
        } else row("initial") {
            Text(s.resource(R.string.cameras_initial_view), color = p.text)
            Segmented(listOf(R.string.cameras_initial_composition, R.string.cameras_initial_exterior,
                R.string.cameras_initial_interior).map { s.resource(it) }, 0, p, Modifier.fillMaxWidth()) {}
        }
        row("mirrored-cameras") { SwitchLine(s.resource(R.string.cameras_internal_mirroring), "", false, {}, p) }
        row("restore-cellular") { SwitchLine(s.resource(R.string.cameras_restore_cellular), s.resource(R.string.cameras_cellular_hint), false, {}, p) }
        row("apn3-check") { Text(s.resource(R.string.cameras_apn3_check_pending), color = p.muted) }
        row("screen-off-after-cellular") { SwitchLine(s.resource(R.string.cameras_screen_off_after_cellular), "", true, {}, p) }
    }
    FormSection(providers[provider], p, key = "viewing-$provider") {
        if (provider == 1) {
            row("mode") { Segmented(listOf(s.resource(R.string.cameras_private), s.resource(R.string.cameras_public)),
                if (public) 1 else 0, p, Modifier.fillMaxWidth()) {} }
            row("security") { Text(s.resource(if (public) R.string.cameras_public_security else R.string.cameras_private_security), color = p.yellow) }
            row("setup") { Text(s.resource(if (public) R.string.cameras_tailscale_public_setup else R.string.cameras_tailscale_private_setup), color = p.muted) }
        }
        if (provider == 2) row("token") { GuideField(s.resource(R.string.cameras_account_token), "••••••••", p) }
        if (provider == 0) row("id") { GuideField(s.resource(R.string.cameras_stream_id), "BYD-Extend", p) }
        else row("name") { GuideField(s.resource(if (provider == 1) R.string.cameras_device_name else R.string.cameras_connection_name), "BYD-Extend", p) }
        if (provider != 1 || public) row("password") { GuideField(s.resource(R.string.cameras_viewer_password), "••••••••", p) }
        row("provider-actions") { ActionButton(s.resource(R.string.cameras_authorize), p, primary = true) {} }
    }
    return FormSection(s.resource(R.string.cameras_access), p, key = "viewing-access") {
        row("status") { Text(s.resource(R.string.cameras_access_authorized), color = p.green) }
        row("identity") { Text(s.resource(R.string.cameras_access_identity, "BYD-Extend"), color = p.text) }
        row("link") { Text("https://example.invalid/", color = p.accent) }
        row("actions") {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf(R.string.cameras_copy_link, R.string.cameras_qr, R.string.cameras_revoke).forEach {
                    ActionButton(s.resource(it), p, Modifier.weight(1f)) {}
                }
            }
        }
    }
}

@Composable
private fun GuideField(label: String, value: String, p: UiPalette) {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(label, color = p.text, modifier = Modifier.weight(1f))
        Panel(p, Modifier.weight(1f)) { Text(value, color = p.muted) }
    }
}
