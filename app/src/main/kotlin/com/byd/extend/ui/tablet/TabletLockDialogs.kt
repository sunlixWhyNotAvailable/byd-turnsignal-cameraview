package com.byd.extend.ui.tablet

import com.byd.extend.*
import com.byd.extend.R
import com.byd.extend.ui.*
import com.byd.extend.ui.motion.*

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
private fun LockPanel(p: UiPalette, title: String, body: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().clip(shape).background(p.surface)
        .border(1.dp, p.borderStrong, shape).verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(title, color = p.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        body()
    }
}

@Composable
internal fun LockConfirmation(p: UiPalette, s: UiStrings, setup: Boolean, onNo: () -> Unit, onYes: () -> Unit) {
    LockPanel(p, s.resource(if (setup) R.string.tablet_confirm_setup else R.string.tablet_confirm_lock)) {
        val message = when {
            setup -> s.resource(R.string.tablet_no_pin)
            TabletAccess.timed -> s.resource(R.string.tablet_confirm_timed, TabletAccess.hours)
            else -> s.resource(R.string.tablet_confirm_safe)
        }
        Text(message, color = p.text, fontSize = 16.sp, lineHeight = 22.sp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionButton(s.resource(R.string.tablet_no), colors = p, modifier = Modifier.weight(1f), onClick = onNo)
            ActionButton(s.resource(R.string.tablet_yes), colors = p, modifier = Modifier.weight(1f),
                primary = true, onClick = onYes)
        }
    }
}

@Composable
internal fun RecoveryCodeDialog(code: String, p: UiPalette, s: UiStrings, onCancel: () -> Unit, onLock: () -> Unit) {
    val context = LocalContext.current
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn)) {
        RecoveryCodePanel(code, p, s, onCancel, onLock) {
            context.startActivity(recoveryChooser(code, s.resource(R.string.share)))
        }
    }
}

internal fun recoveryChooser(code: String, title: String): Intent = Intent.createChooser(
    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, code), title)

@Composable
internal fun RecoveryCodePanel(code: String, p: UiPalette, s: UiStrings,
    onCancel: () -> Unit, onLock: () -> Unit, onShare: () -> Unit) {
    var shareFailed by remember(code) { mutableStateOf(false) }
    val share = s.resource(R.string.share)
    LockPanel(p, s.resource(R.string.tablet_recovery)) {
        Text(s.resource(R.string.tablet_code_hint), color = p.text, fontSize = 16.sp, lineHeight = 22.sp)
        Box(Modifier.fillMaxWidth().background(p.field, RoundedCornerShape(8.dp))
            .padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
            Text(code, color = p.text, fontSize = 30.sp, fontFamily = FontFamily.Monospace, letterSpacing = 4.sp)
        }
        Text(s.resource(R.string.tablet_recovery_reset), color = p.yellow, fontSize = 15.sp)
        if (shareFailed) Text(s.resource(R.string.tablet_code_share_error), color = p.red, fontSize = 14.sp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionButton(s.resource(R.string.cancel), colors = p, modifier = Modifier.weight(1f), onClick = onCancel)
            ActionButton(share, p, Modifier.weight(1.25f), icon = Icons.Outlined.Share) {
                shareFailed = false
                try {
                    onShare()
                } catch (error: RuntimeException) {
                    TabletAccess.failure("Open recovery share chooser", error)
                    shareFailed = true
                }
            }
            ActionButton(s.resource(R.string.tablet_start), colors = p, modifier = Modifier.weight(1.2f),
                primary = true, onClick = onLock)
        }
    }
}
