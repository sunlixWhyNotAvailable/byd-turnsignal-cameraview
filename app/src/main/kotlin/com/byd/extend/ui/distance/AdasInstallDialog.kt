package com.byd.extend.ui.distance

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import com.byd.extend.ui.icons.FileDownload
import com.byd.extend.*
import com.byd.extend.ui.*
import com.byd.extend.R
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
@Composable
internal fun AdasRequiredMessage(palette: UiPalette, strings: UiStrings, onManage: () -> Unit) {
    Column(Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onManage)
        .padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(Icons.Outlined.FileDownload, null, Modifier.size(36.dp), tint = palette.muted)
        Text(strings.distanceText(R.string.adas_required), color = palette.accent, fontSize = 15.sp,
            textAlign = TextAlign.Center)
    }
}

internal fun AdasIdentity?.protectionMessage(): Int = when {
    // The helper can also reject a registration for another user without a protected local APK.
    this == null || !protected -> R.string.adas_protected
    compatible -> R.string.adas_protected_compatible
    else -> R.string.adas_protected_incompatible
}

private fun AdasUi.message(): Int = when (step) {
    AdasStep.Idle -> 0
    AdasStep.Preflight -> R.string.adas_preflight
    AdasStep.Download -> R.string.adas_download
    AdasStep.Cancelled -> R.string.adas_cancelled
    AdasStep.Verify -> R.string.adas_verify
    AdasStep.Backup -> R.string.adas_backup
    AdasStep.Snapshot -> R.string.adas_snapshot
    AdasStep.VerifyBackup -> R.string.adas_verify_backup
    AdasStep.Remove -> R.string.adas_remove
    AdasStep.Install -> R.string.adas_installing
    AdasStep.Restore -> R.string.adas_restoring
    AdasStep.Check -> R.string.adas_check
    AdasStep.Rollback -> R.string.adas_rollback
    AdasStep.Done -> when (action) {
        AdasAction.Install -> R.string.adas_installed
        AdasAction.Update -> R.string.adas_updated
        AdasAction.Restore -> R.string.adas_restored
        AdasAction.Uninstall -> R.string.adas_uninstalled
        AdasAction.Recover -> R.string.adas_recovered
        null -> 0
    }
    AdasStep.Error -> when (problem) {
        AdasProblem.Unsupported -> R.string.adas_unsupported
        AdasProblem.Protected -> installed.protectionMessage()
        AdasProblem.Unknown -> R.string.adas_unknown
        AdasProblem.Adb -> R.string.adas_adb
        AdasProblem.Space -> R.string.adas_space
        AdasProblem.Verification -> R.string.adas_invalid
        AdasProblem.Download -> R.string.adas_download_error
        AdasProblem.Backup -> R.string.adas_bad_backup
        AdasProblem.NoBackup -> R.string.adas_no_backup
        AdasProblem.Changed -> R.string.adas_changed
        AdasProblem.Interrupted -> R.string.adas_interrupted
        AdasProblem.InstallOption -> R.string.adas_install_option
        AdasProblem.InstallConflict -> R.string.adas_install_conflict
        AdasProblem.InstallDowngrade -> R.string.adas_install_downgrade
        AdasProblem.InstallRestricted -> R.string.adas_install_restricted
        AdasProblem.InstallInvalid -> R.string.adas_install_invalid
        AdasProblem.InstallIncompatible -> R.string.adas_install_incompatible
        AdasProblem.ScenePause -> R.string.adas_scene_pause
        AdasProblem.None, AdasProblem.Install -> R.string.adas_error
    }
}

@Composable
internal fun AdasInstallDialog(
    state: AdasUi, palette: UiPalette, strings: UiStrings, onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val installed = state.installed
    val busy = state.busy || state.checking
    var pendingAction by remember(installed) { mutableStateOf<AdasAction?>(null) }
    val restore = installed?.allows(AdasAction.Restore, state.backup) == true
    val uninstall = installed?.allows(AdasAction.Uninstall, state.backup) == true
    val confirmation = pendingAction?.takeIf { installed?.allows(it, state.backup) == true &&
        !state.pending && !state.retryInspection && state.problem != AdasProblem.Unsupported }
    val confirm = confirmation != null
    val shape = RoundedCornerShape(10.dp)
    fun fileSize(bytes: Long) = android.text.format.Formatter.formatFileSize(context, bytes)
    // Looking up a release must never hold the installer lock or gate offline restoration.
    val lookup = installed != null && !installed.protected && installed.kind != AdasKind.Unknown &&
        !state.pending && state.problem !in listOf(AdasProblem.Unsupported, AdasProblem.Protected)
    var attempt by remember { mutableIntStateOf(0) }
    var offer by remember(lookup, attempt) { mutableStateOf<AdasManifest?>(null) }
    var failed by remember(lookup, attempt) { mutableStateOf(false) }
    LaunchedEffect(lookup, attempt) {
        if (lookup) {
            offer = AdasInstaller.checkRelease(context.applicationContext)
            failed = offer == null
        }
    }
    val target = if (state.busy) state.target else offer
    val update = installed?.allows(AdasAction.Update, state.backup, target) == true
    val download = target?.let { "103 r${it.revision} · " + fileSize(it.bytes) }
    val cached = target != null && state.cachedDigest == target.digest
    val label = when (installed?.kind) {
        null -> strings.distanceText(R.string.adas_check)
        AdasKind.Missing -> strings.distanceText(R.string.adas_absent)
        AdasKind.Unknown -> strings.distanceText(R.string.adas_unknown)
        AdasKind.Original -> strings.distanceText(R.string.adas_original) + " · " + installed.version
        else -> "BYD Extend · " + installed.version + if (installed.revision > 0) " r" + installed.revision else ""
    } + (installed?.installedBytes?.let { " · " + fileSize(it) } ?: "")
    Dialog(onDismissRequest = { if (!busy || state.step == AdasStep.Download) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().clip(shape).background(palette.surface)
            .border(1.dp, palette.borderStrong, shape).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(strings.distanceText(R.string.adas_installation), fontSize = 21.sp, fontWeight = FontWeight.Bold,
                color = palette.text)
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth().background(palette.panelAlt, RoundedCornerShape(8.dp)).padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(strings.distanceText(R.string.adas_package), Modifier.weight(1f), color = palette.muted, fontSize = 14.sp)
                    Text(label, Modifier.widthIn(max = 260.dp)
                        .background(if (installed?.compatible == true) palette.greenSoft else palette.field, RoundedCornerShape(18.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp), fontSize = 14.sp,
                        color = if (installed?.compatible == true) palette.green else palette.text)
                }
                if (lookup && !busy && !confirm && target == null) {
                    if (failed) Text(strings.distanceText(R.string.adas_manifest_error), color = palette.yellow)
                    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = palette.accent)
                }
                if (download != null && installed != null && installed.allows(AdasAction.Install, state.backup)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(strings.distanceText(R.string.adas_download_size), Modifier.weight(1f), color = palette.muted, fontSize = 14.sp)
                        Text("ADAS $download", color = palette.text, fontSize = 14.sp)
                    }
                }
                val message = state.message()
                if (message != 0 && !confirm) Text(strings.distanceText(message), color = when (state.step) {
                    AdasStep.Done -> palette.green
                    AdasStep.Error -> palette.red
                    else -> palette.text
                }, fontWeight = FontWeight.SemiBold)
                if (cached && !busy && (update || installed?.allows(AdasAction.Install, state.backup) == true) && !confirm)
                    Text(strings.distanceText(R.string.adas_cached), color = palette.muted, fontSize = 14.sp)
                when {
                    state.step == AdasStep.Download -> {
                        LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth(),
                            color = palette.accent, trackColor = palette.border)
                        Text("${(100 * state.progress).toInt()}%", color = palette.muted)
                    }
                    busy -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = palette.accent)
                    state.pending -> if (state.problem != AdasProblem.Interrupted)
                        Text(strings.distanceText(R.string.adas_interrupted), color = palette.yellow)
                    installed == null || state.problem == AdasProblem.Unsupported -> Unit
                    state.problem == AdasProblem.Protected && !confirm -> Unit
                    installed.protected -> Text(strings.distanceText(installed.protectionMessage()), color = palette.yellow)
                    confirmation == AdasAction.Uninstall -> {
                        Text(strings.distanceText(R.string.adas_uninstall_warning), color = palette.text)
                        Text(strings.distanceText(if (state.backup) R.string.adas_backup_saved else R.string.adas_no_backup),
                            color = if (state.backup) palette.muted else palette.yellow, fontSize = 14.sp)
                    }
                    confirmation == AdasAction.Restore -> Text(strings.distanceText(R.string.adas_restore_warning), color = palette.text)
                    installed.kind == AdasKind.Original -> {
                        if (!cached) Text(strings.distanceText(R.string.adas_install_info), color = palette.text)
                        Text(strings.distanceText(R.string.adas_replace_warning), fontSize = 14.sp, color = palette.yellow)
                    }
                    installed.kind != AdasKind.Unknown -> {
                        if (download != null && installed.kind != AdasKind.Missing) {
                            Text(if (update)
                                strings.distanceText(R.string.adas_available, download)
                                else strings.distanceText(R.string.adas_latest), color = palette.text)
                        }
                        Text(strings.distanceText(when {
                            state.backup -> R.string.adas_backup_saved
                            installed.kind == AdasKind.Missing -> R.string.adas_clean
                            else -> R.string.adas_no_backup
                        }), color = palette.muted, fontSize = 14.sp)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (confirmation != null && !busy) {
                    DistanceActionButton(strings.distanceText(R.string.cancel), palette = palette,
                        modifier = Modifier.weight(1f)) { pendingAction = null }
                    DistanceActionButton(strings.distanceText(if (confirmation == AdasAction.Uninstall)
                        R.string.adas_uninstall else R.string.adas_restore), palette = palette,
                        modifier = Modifier.weight(1.5f), destructive = true, maxLines = 2) {
                        pendingAction = null
                        AdasInstaller.start(context, confirmation, expected = installed)
                    }
                } else {
                    DistanceActionButton(strings.distanceText(R.string.update_dialog_close), palette = palette,
                        modifier = Modifier.weight(1f), enabled = !busy || state.step == AdasStep.Download, onClick = onDismiss)
                    if (state.step == AdasStep.Download) {
                        DistanceActionButton(strings.distanceText(R.string.adas_cancel_download), palette = palette,
                            modifier = Modifier.weight(1.8f), destructive = true, maxLines = 2, enabled = !state.cancelling) {
                            AdasInstaller.cancelDownload(context)
                        }
                    }
                    if (!busy && installed != null && state.problem != AdasProblem.Unsupported) {
                        if (state.pending || state.retryInspection) {
                            DistanceActionButton(strings.distanceText(R.string.distance_sr_retry), palette = palette,
                                modifier = Modifier.weight(1f), primary = true) {
                                if (state.pending) AdasInstaller.start(context, AdasAction.Recover)
                                else AdasInstaller.refresh(context, retry = true)
                            }
                        } else if (!installed.protected && installed.kind != AdasKind.Unknown) {
                            DistanceActionButton(strings.distanceText(R.string.adas_uninstall), palette = palette,
                                modifier = Modifier.weight(1f), destructive = true, enabled = uninstall, maxLines = 2) {
                                pendingAction = AdasAction.Uninstall
                            }
                            if (restore || uninstall)
                                DistanceActionButton(strings.distanceText(R.string.adas_restore), palette = palette,
                                    modifier = Modifier.weight(1.55f), enabled = restore, maxLines = 2) { pendingAction = AdasAction.Restore }
                            if (failed) {
                                DistanceActionButton(strings.distanceText(R.string.distance_sr_retry), palette = palette,
                                    modifier = Modifier.weight(1f), primary = true) { attempt++ }
                            } else if (target != null && (update || installed.allows(AdasAction.Install, state.backup))) {
                                DistanceActionButton(strings.distanceText(if (update) R.string.adas_update else R.string.adas_install),
                                    palette = palette, modifier = Modifier.weight(1f), primary = true) {
                                    AdasInstaller.start(context, if (update) AdasAction.Update else AdasAction.Install, target)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
