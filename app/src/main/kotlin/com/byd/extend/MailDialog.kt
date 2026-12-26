package com.byd.extend

import com.byd.extend.ui.*

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MailOutline
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun MailControlButton(language: UiStrings, p: UiPalette) {
    if (LocalGuideFocus.current != null) {
        MailHeader(language, p, 1) {}
        return
    }
    val mail = DeveloperMailbox
    var open by rememberSaveable { mutableStateOf(false) }
    val anchor = LocalView.current
    DisposableEffect(anchor) {
        val lifecycle = anchor.findViewTreeLifecycleOwner()?.lifecycle
        val observer = LifecycleEventObserver { _, _ ->
            mail.visible(anchor, lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true)
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer); mail.visible(null, false) }
    }
    if (open) MailDialog(mail, language, p) { open = false }
    MailHeader(language, p, mail.unread) { open = true }
}

@Composable
private fun MailHeader(language: UiStrings, p: UiPalette, unread: Int, onClick: () -> Unit) {
    val label = language.resource(R.string.mail_title)
    Box(Modifier.guideAnchor("mail")) {
        HeaderAction(label, p, Modifier.semantics {
            if (unread > 0) contentDescription = "$label ($unread)"
        }, Icons.Outlined.MailOutline, onClick = onClick)
        if (unread > 0) Text(if (unread > 99) "99+" else unread.toString(),
            color = Color.White, fontSize = 11.sp, lineHeight = 13.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.TopEnd).offset(x = 4.dp, y = (-4).dp)
                .background(p.red, CircleShape).padding(horizontal = 5.dp, vertical = 2.dp))
    }
}

private enum class MailFolder { Inbox, Sent, Trash }
private enum class MailPage { List, Message, Compose, Settings }
private val mailTimestamp = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss", Locale.ROOT)

private fun mailDate(value: Long): String =
    mailTimestamp.format(Instant.ofEpochMilli(value).atZone(ZoneId.systemDefault()))

internal fun UiStrings.mailRejection(reason: String): String? =
    mailRejectionResource(reason)?.let { resource(it) }

internal fun mailRejectionResource(reason: String): Int? = when (reason) {
    "invalid_request" -> R.string.mail_rejected
    "message_not_available" -> R.string.mail_reply_missing
    "request_id_conflict" -> R.string.mail_conflict
    else -> null
}

@Composable
internal fun MailDialog(
    mail: DeveloperMailbox, language: UiStrings, p: UiPalette, demo: Boolean = false,
    showSettings: Boolean = false, onClose: () -> Unit
) {
    val inbox = language.resource(R.string.mail_inbox)
    val sent = language.resource(R.string.mail_sent)
    val trash = language.resource(R.string.mail_trash)
    val settings = language.resource(R.string.mail_settings)
    val compose = language.resource(R.string.mail_compose)
    val developer = language.resource(R.string.mail_developer)
    val close = language.resource(R.string.mail_close)
    var folder by rememberSaveable { mutableStateOf(MailFolder.Inbox) }
    var page by rememberSaveable(showSettings) { mutableStateOf(if (showSettings) MailPage.Settings else MailPage.List) }
    var selected by rememberSaveable { mutableStateOf("") }
    var draft by rememberSaveable { mutableStateOf(MailDraft(if (demo) "" else mail.id)) }
    var initialNews by rememberSaveable { mutableStateOf(true) }
    val letters = if (demo) remember(language) {
        listOf(
            MailLetter("guide-1", language.resource(R.string.mail_guide_start),
                language.resource(R.string.mail_guide_cameras),
                1792130400000L, sent = false, read = true, trash = false,
                announcement = false, delivery = "", appId = MAIL_APP_ID, appVersion = ""),
            MailLetter("guide-2", language.resource(R.string.mail_guide_update),
                language.resource(R.string.mail_guide_update_body),
                1792216800000L, sent = false, read = false, trash = false,
                announcement = true, delivery = "", appId = MAIL_APP_ID, appVersion = "")
        )
    } else mail.letters
    val unread = if (demo) 1 else mail.unread
    val letter = letters.find { it.id == selected }
    val ctx = LocalContext.current
    fun back() { if (page == MailPage.List) onClose() else page = MailPage.List }
    fun composeLetter(newDraft: MailDraft) { draft = newDraft; page = MailPage.Compose }

    val panel: @Composable () -> Unit = {
        Column(Modifier.widthIn(max = 900.dp).fillMaxWidth(.94f).fillMaxHeight(.92f)
            .clip(RoundedCornerShape(10.dp)).background(p.surface)
            .border(1.dp, p.borderStrong, RoundedCornerShape(10.dp)).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (page == MailPage.List) {
                    MailIconButton(R.drawable.ic_options_settings, settings, p, p.accent) { page = MailPage.Settings }
                } else {
                    MailIconButton(R.drawable.ic_mail_back, language.resource(R.string.mail_back), p, p.muted, onClick = { back() })
                }
                Text(when (page) {
                    MailPage.Settings -> settings
                    MailPage.Compose -> language.resource(R.string.mail_new_message)
                    MailPage.Message -> language.resource(R.string.mail_message)
                    MailPage.List -> language.resource(R.string.mail_title)
                }, Modifier.weight(1f).guideAnchor("mail-heading"), fontSize = 22.sp, color = p.text, fontWeight = FontWeight.Bold)
                if (page == MailPage.List) MailIconButton(android.R.drawable.ic_menu_close_clear_cancel, close, p, p.muted, onClick = onClose)
            }
            when (page) {
                MailPage.List -> {
                    var checked by remember(folder) {
                        mutableStateOf(if (demo) setOf(letters.last().id) else emptySet<String>())
                    }
                    var pendingPurge by remember(folder) { mutableStateOf<Set<String>?>(null) }
                    val inTrash = folder == MailFolder.Trash
                    val visible = letters.filter { when (folder) {
                        MailFolder.Inbox -> !it.sent && !it.trash
                        MailFolder.Sent -> it.sent && !it.trash
                        MailFolder.Trash -> it.trash
                    } }.asReversed()
                    Row(Modifier.fillMaxWidth().guideAnchor("mail-toolbar").heightIn(min = 44.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.guideAnchor("mail-folders")) {
                            Segmented(listOf(if (unread == 0) inbox else "$inbox ($unread)", sent, trash),
                                folder.ordinal, p, Modifier.width(330.dp)) { folder = MailFolder.entries[it] }
                        }
                        Spacer(Modifier.weight(1f))
                        if (folder == MailFolder.Inbox) MailButton(language.resource(R.string.mail_receive),
                            p, false, Modifier.guideAnchor("mail-receive"), enabled = demo || mail.active && !mail.busy, icon = R.drawable.ic_mail_receive) {
                            if (!demo) mail.receive()
                        }
                        if (folder != MailFolder.Trash) MailButton(compose, p, true, Modifier.guideAnchor("mail-compose"), enabled = demo || mail.active) { composeLetter(MailDraft(mail.id)) }
                    }
                    Row(Modifier.guideAnchor("mail-actions"), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        val selection = when {
                            checked.isEmpty() -> ToggleableState.Off
                            visible.all { it.id in checked } -> ToggleableState.On
                            else -> ToggleableState.Indeterminate
                        }
                        val enabled = visible.isNotEmpty()
                        Row(Modifier.width(152.dp).height(44.dp).clip(RoundedCornerShape(7.dp))
                            .background(if (enabled) p.panelAlt else p.disabled).border(1.dp, p.borderStrong, RoundedCornerShape(7.dp))
                            .triStateToggleable(state = selection, enabled = enabled, role = Role.Checkbox) {
                                checked = if (selection == ToggleableState.On) emptySet() else visible.map { it.id }.toSet()
                            }, verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.width(48.dp), contentAlignment = Alignment.Center) {
                                TriStateCheckbox(state = selection, onClick = null, enabled = enabled,
                                    colors = CheckboxDefaults.colors(checkedColor = p.accent, uncheckedColor = p.muted, checkmarkColor = Color.White))
                            }
                            Text(language.resource(R.string.mail_select_all), fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                                color = if (enabled) p.text else p.muted)
                        }
                        MailButton(language.resource(R.string.mail_delete_selected), p, false, Modifier.width(188.dp),
                            enabled = checked.isNotEmpty(), icon = R.drawable.ic_delete, destructive = true) {
                            if (inTrash) pendingPurge = checked
                            else if (!demo) { mail.trash(checked, true); checked = emptySet() }
                        }
                        if (inTrash) MailButton(language.resource(R.string.mail_restore_selected),
                            p, false, enabled = checked.isNotEmpty(), icon = R.drawable.ic_mail_restore) {
                            mail.trash(checked, false)
                            checked = emptySet()
                        }
                        if (folder == MailFolder.Inbox) {
                            Row(Modifier.guideAnchor("mail-read"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                MailIconButton(R.drawable.ic_mail_open, language.resource(R.string.mail_mark_read),
                                    p, p.accent, modifier = Modifier.size(48.dp), enabled = visible.any { it.id in checked && !it.read }) {
                                    if (!demo) mail.setRead(checked, true)
                                }
                                MailIconButton(R.drawable.ic_mail_closed, language.resource(R.string.mail_mark_unread),
                                    p, p.accent, modifier = Modifier.size(48.dp), enabled = visible.any { it.id in checked && it.read }) {
                                    if (!demo) mail.setRead(checked, false)
                                }
                            }
                        }
                        if (checked.isNotEmpty()) Text(language.resource(R.string.mail_selected) + checked.size,
                            color = p.muted, fontSize = 14.sp)
                    }
                    pendingPurge?.let { ids ->
                        AlertDialog(onDismissRequest = { pendingPurge = null },
                            title = { Text(language.resource(R.string.mail_confirm_delete)) },
                            text = { Text(language.resource(R.string.mail_permanent) + ids.size) },
                            confirmButton = { TextButton(onClick = {
                                mail.deleteFromTrash(ids); checked = emptySet(); pendingPurge = null
                            }) { Text(language.resource(R.string.mail_delete), color = p.red) } },
                            dismissButton = { TextButton(onClick = { pendingPurge = null }) { Text(language.resource(R.string.mail_cancel)) } },
                            containerColor = p.surface, titleContentColor = p.text, textContentColor = p.muted)
                    }
                    if (!demo && !mail.active) {
                        Column(Modifier.fillMaxWidth().background(p.panelAlt, RoundedCornerShape(7.dp)).padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Text(if (mail.id.isEmpty()) language.resource(R.string.mail_consent_needed)
                                else language.resource(R.string.mail_withdrawn), color = p.text)
                            MailButton(if (mail.id.isEmpty()) language.resource(R.string.mail_setup)
                                else language.resource(R.string.mail_resume), p, true) { page = MailPage.Settings }
                        }
                    }
                    if (visible.isEmpty()) Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Text(when (folder) {
                            MailFolder.Inbox -> language.resource(R.string.mail_empty_inbox)
                            MailFolder.Sent -> language.resource(R.string.mail_empty_sent)
                            MailFolder.Trash -> language.resource(R.string.mail_empty_trash)
                        }, color = p.muted)
                    } else LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        items(visible, key = { it.id }) { item ->
                            val unread = !item.sent && !item.read
                            val weight = if (unread) FontWeight.Bold else FontWeight.Normal
                            val secondary = if (unread) p.text else p.muted
                            val rowColor = when {
                                unread -> lerp(p.panelAlt, p.accent, if (p.dark) 0.34f else 0.23f)
                                item.id in checked -> p.active
                                else -> p.panelAlt
                            }
                            val sender = if (item.announcement) language.resource(R.string.mail_announcement) else developer
                            val detail = if (folder == MailFolder.Trash) {
                                (if (item.sent) language.resource(R.string.mail_outgoing) else language.resource(R.string.mail_incoming)) + " · " + sender
                            } else if (item.sent) language.resource(R.string.mail_to) + sender else sender
                            Row(Modifier.fillMaxWidth()
                                .then(if (demo && unread) Modifier.guideAnchor("mail-list") else Modifier)
                                .clip(RoundedCornerShape(6.dp))
                                .background(rowColor), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = item.id in checked,
                                    onCheckedChange = { checked = if (it) checked + item.id else checked - item.id },
                                    modifier = Modifier.semantics { contentDescription = language.resource(R.string.mail_select_message) + item.subject },
                                    colors = CheckboxDefaults.colors(checkedColor = p.accent, uncheckedColor = p.muted, checkmarkColor = Color.White))
                                Row(Modifier.weight(1f)
                                    .clickable(role = Role.Button) {
                                        if (demo) return@clickable
                                        selected = item.id
                                        if (!item.read) mail.setRead(setOf(item.id), true)
                                        page = MailPage.Message
                                    }
                                    .padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                    Box(Modifier.size(8.dp).background(if (unread) p.red else Color.Transparent, CircleShape))
                                    Column(Modifier.weight(1f)) {
                                        Text(item.subject, color = p.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            fontWeight = weight)
                                        val status = when (item.delivery) {
                                            "queued" -> language.resource(R.string.mail_queued)
                                            "held" -> language.resource(R.string.mail_unconfirmed)
                                            else -> language.mailRejection(item.delivery).orEmpty()
                                        }
                                        Text(listOf(detail, status).filter { it.isNotEmpty() }.joinToString(" · "), fontSize = 13.sp, color = secondary, fontWeight = weight)
                                    }
                                    Text(mailDate(item.date), color = secondary, fontSize = 13.sp, fontWeight = weight)
                                }
                            }
                        }
                    }
                }
                MailPage.Message -> if (letter != null) {
                    Text(letter.subject, color = p.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text((if (letter.sent) language.resource(R.string.mail_to) else language.resource(R.string.mail_from)) + developer + "   ·   " + mailDate(letter.date),
                        color = p.muted, fontSize = 14.sp)
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                        MailBody(letter, language, p)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (letter.canReply) MailButton(language.resource(R.string.mail_reply),
                            p, true, enabled = mail.active) { composeLetter(MailDraft.reply(mail.id, letter)) }
                        MailButton(if (letter.trash) language.resource(R.string.mail_restore)
                            else language.resource(R.string.mail_move_trash), p, false) {
                            mail.trash(setOf(letter.id), !letter.trash); page = MailPage.List
                        }
                    }
                }
                MailPage.Compose -> {
                    val draftId = draft.requestId
                    val queued = mail.letters.any { it.sent && it.id == draftId }
                    LaunchedEffect(draftId, queued) {
                        if (queued) { page = MailPage.List; folder = MailFolder.Sent }
                    }
                    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
                    val wait = mail.waitMillis(now)
                    LaunchedEffect(wait > 0) {
                        while (mail.waitMillis(System.currentTimeMillis()) > 0) { delay(1000L); now = System.currentTimeMillis() }
                        now = System.currentTimeMillis()
                    }
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(language.resource(R.string.mail_to) + developer, color = p.muted)
                        MailField(draft.subject, { if (mail.pendingDraft != draftId && it.codePointCount(0, it.length) <= 200)
                            draft = draft.copy(subject = it) }, language.resource(R.string.mail_subject), p, true)
                        MailField(draft.body, { if (mail.pendingDraft != draftId && it.codePointCount(0, it.length) <= 4000)
                            draft = draft.copy(body = it) },
                            language.resource(R.string.mail_body), p, false)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        MailButton(language.resource(R.string.mail_send), p, true,
                            enabled = mail.active && !queued && mail.pendingDraft == null && wait == 0L && draft.subject.isNotBlank() && draft.body.isNotBlank()) {
                            mail.send(draft)
                        }
                        Text("${draft.body.codePointCount(0, draft.body.length)} / 4000", color = p.muted)
                        if (wait > 0) {
                            val seconds = (wait + 999) / 1000
                            Text(language.resource(R.string.mail_wait, seconds), color = p.muted)
                        }
                    }
                }
                MailPage.Settings -> Column(Modifier.fillMaxWidth().weight(1f).guideOrScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val profileName = if (demo) "Demo" else mail.nickname
                    val vehicle = if (demo) "BYD" else mail.vehicleDescription
                    val mailboxId = if (demo) "00000000-0000-4000-8000-000000000001" else mail.id
                    val connected = demo || mail.active
                    var nickname by rememberSaveable(profileName) { mutableStateOf(profileName) }
                    var description by rememberSaveable(vehicle) { mutableStateOf(vehicle) }
                    Column(Modifier.fillMaxWidth().guideAnchor("mail-profile").background(p.panelAlt, RoundedCornerShape(7.dp)).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(language.resource(R.string.mail_exchange), color = p.text,
                            fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Text(language.resource(R.string.mail_disclosure), color = p.muted)
                        if (profileName.isEmpty()) {
                            MailField(nickname, { if (it.codePointCount(0, it.length) <= DeveloperMailbox.MAX_NICKNAME) nickname = it },
                                language.resource(R.string.mail_nickname), p, true)
                            MailField(description, { if (it.codePointCount(0, it.length) <= DeveloperMailbox.MAX_DESCRIPTION) description = it },
                                language.resource(R.string.mail_description), p, true)
                        } else {
                            Text(listOf(profileName, vehicle).filter { it.isNotEmpty() }.joinToString(" · "),
                                color = p.text, fontWeight = FontWeight.SemiBold)
                        }
                        if (mailboxId.isNotEmpty()) Text("ID: " + mailboxId, color = p.text, fontSize = 14.sp)
                        if (mailboxId.isEmpty()) {
                            MailSwitch(language.resource(R.string.mail_news),
                                language.resource(R.string.mail_news_hint),
                                initialNews, mail.ready && !mail.signupPending, p) { initialNews = it }
                        }
                        if (!connected || profileName.isEmpty()) {
                            MailButton(when {
                                connected -> language.resource(R.string.mail_save)
                                mailboxId.isEmpty() -> language.resource(R.string.mail_register)
                                else -> language.resource(R.string.mail_renew)
                            }, p, true, enabled = mail.ready && !mail.signupPending && nickname.isNotBlank()) {
                                mail.confirmProfile(nickname, description, initialNews)
                            }
                        }
                        if (connected) MailButton(language.resource(R.string.mail_revoke), p, false) {
                            if (!demo) mail.revoke { page = MailPage.List; folder = MailFolder.Inbox }
                        }
                    }
                    Column(Modifier.fillMaxWidth().guideAnchor("mail-notifications"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (mailboxId.isNotEmpty()) MailSwitch(language.resource(R.string.mail_news),
                            language.resource(R.string.mail_news_details),
                            demo || mail.announcements, connected, p) { if (!demo) mail.setNewsEnabled(it) }
                        MailSwitch(language.resource(R.string.mail_banner),
                            language.resource(R.string.mail_banner_hint),
                            demo || mail.banner, connected, p) { if (!demo) { mail.setBannerEnabled(it); if (!it) MailBanner.dismiss() } }
                    }
                    if (!demo && mail.active && mail.banner && !Settings.canDrawOverlays(ctx)) {
                        MailButton(language.resource(R.string.mail_overlay), p, false) {
                            ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName)))
                        }
                    }
                }
            }
            if (!demo) {
                val pending = when {
                    mail.signupPending -> language.resource(R.string.mail_connecting)
                    mail.id.isNotEmpty() && !mail.active && mail.controlPending ->
                        language.resource(R.string.mail_withdraw_pending)
                    mail.active && mail.state?.revision == 0L ->
                        language.resource(R.string.mail_registration_pending)
                    else -> ""
                }
                val feedback = listOf(pending, mail.status).filter { it.isNotBlank() }.joinToString(" · ")
                if (feedback.isNotEmpty()) Text(feedback, color = p.muted, fontSize = 14.sp)
            }
        }
    }
    if (demo) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .45f)),
            contentAlignment = Alignment.Center) { panel() }
    } else {
        Dialog(onDismissRequest = { back() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            val dialogView=LocalView.current
            DisposableEffect(dialogView) {
                mail.dialog(dialogView)
                onDispose { mail.dialog(null) }
            }
            panel()
        }
    }
}

@Composable
private fun MailBody(letter: MailLetter, language: UiStrings, p: UiPalette) {
    val context = LocalContext.current
    val body = remember(letter.body, language, p) {
        val style = TextLinkStyles(SpanStyle(color = if (p.dark) Color(0xFF2F86F6) else Color(0xFF1565C0),
            textDecoration = TextDecoration.Underline))
        mailMarkdown(letter.body, p) { url ->
            LinkAnnotation.Url(url, style) { openMailLink(context, language, url) }
        }
    }
    CompositionLocalProvider(LocalTextSelectionColors provides TextSelectionColors(p.accent, p.accent.copy(alpha = .4f))) {
        key(letter.id) { SelectionContainer { Text(body, color = p.text, fontSize = 17.sp) } }
    }
}

/** A head unit may have no browser, so a link that cannot open is copied instead. */
private fun openMailLink(context: Context, language: UiStrings, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (error: RuntimeException) {
        mailError(context, "link/open", error)
        val message = try {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("BYD Extend", url))
            R.string.mail_link_failed
        } catch (secondary: RuntimeException) {
            mailError(context, "link/copy", secondary)
            R.string.mail_error
        }
        Toast.makeText(context, language.resource(message), Toast.LENGTH_LONG).show()
    }
}

@Composable
private fun MailSwitch(label: String, hint: String, value: Boolean, enabled: Boolean, p: UiPalette, change: (Boolean) -> Unit) {
    SwitchLine(label, hint, value, change, p, enabled = enabled)
}

@Composable
private fun MailField(value: String, change: (String) -> Unit, label: String, p: UiPalette, single: Boolean) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = single,
        minLines = if (single) 1 else 3, maxLines = if (single) 1 else 6,
        colors = OutlinedTextFieldDefaults.colors(focusedTextColor = p.text, unfocusedTextColor = p.text,
            focusedLabelColor = p.accent, unfocusedLabelColor = p.muted, unfocusedBorderColor = p.borderStrong,
            focusedBorderColor = p.accent, cursorColor = p.accent))
}


@Composable
private fun MailButton(text: String, p: UiPalette, primary: Boolean, modifier: Modifier = Modifier,
    enabled: Boolean = true, icon: Int? = null, destructive: Boolean = false, onClick: ()->Unit) {
    val tint = when {
        !enabled -> p.muted
        destructive -> p.red
        primary && p.dark -> Color.White
        else -> p.text
    }
    val shape = RoundedCornerShape(7.dp)
    Row(modifier.height(44.dp).clip(shape)
        .background(when { !enabled -> p.disabled; destructive -> p.redSoft; primary -> p.accent.copy(alpha=if(p.dark) .78f else .08f); else -> p.panelAlt })
        .border(1.dp, if(destructive) p.red else if(primary) p.accent else p.borderStrong,shape)
        .clickable(enabled=enabled,role=Role.Button,onClick=onClick).padding(horizontal=12.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center) {
        if(icon!=null) { Icon(painterResource(icon),null,Modifier.size(20.dp),tint=tint); Spacer(Modifier.width(6.dp)) }
        Text(text,color=tint,fontWeight=FontWeight.SemiBold,fontSize=14.sp,maxLines=1)
    }
}

@Composable
private fun MailIconButton(icon: Int, description: String, p: UiPalette, tint: Color,
                           modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val color = if (enabled) tint else p.muted.copy(alpha = .62f)
    val shape = RoundedCornerShape(7.dp)
    Icon(painterResource(icon), description, modifier.size(42.dp).clip(shape)
        .background(color.copy(alpha = if (enabled) .16f else 0f))
        .border(1.dp, color, shape).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(6.dp), tint = color)
}
