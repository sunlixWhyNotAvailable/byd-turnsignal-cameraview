package com.byd.extend.ui

import com.byd.extend.*
import com.byd.extend.R

import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal val UiPalette.guideAccent: Color
    get() = if (dark) lerp(accent, text, .4f) else Color(0xFF1565C0)

internal class GuideFocus(val step: GuideStep, val form: ScrollState, val sidebar: ScrollState) {
    val bounds = mutableStateMapOf<String, Rect>()
    val full = mutableStateMapOf<String, Rect>()
    val anchors = step.targets + when (step.target) {
        "status", "support", "language", "theme", "guide", "mail",
        "mail-list", "mail-profile", "mail-notifications", "mail-compose" -> emptyList()
        else -> listOf("section", "tab")
    }
}

private fun Rect.unionWith(other: Rect) = Rect(minOf(left, other.left), minOf(top, other.top),
    maxOf(right, other.right), maxOf(bottom, other.bottom))

// Join aligned neighbours across normal layout gaps. Keep separate control groups distinct.
internal fun guideFrames(rects: List<Rect>, density: Density): List<Rect> {
    val gap = with(density) { 16.dp.roundToPx() }
    // Compose rounds the gutter and the two card insets independently.
    val horizontalGap = gap + 2 * with(density) { 12.dp.roundToPx() }
    val frames = mutableListOf<Rect>()
    for (rect in rects) {
        var box = rect
        var i = 0
        while (i < frames.size) {
            val other = frames[i]
            val dx = minOf(box.right, other.right) - maxOf(box.left, other.left)
            val dy = minOf(box.bottom, other.bottom) - maxOf(box.top, other.top)
            if ((dy >= -gap && dx >= minOf(box.width, other.width) * .85f) ||
                (dx >= -horizontalGap && dy >= minOf(box.height, other.height) * .85f)) {
                box = box.unionWith(frames.removeAt(i))
                i = 0
            } else i++
        }
        frames.add(box)
    }
    return frames
}

internal fun guidePanelOverlaps(panel: Rect, frames: List<Rect>, section: Rect?): Boolean =
    section?.overlaps(panel) == true || frames.any { it.overlaps(panel) }

internal fun guideRightSpace(target: Rect, frames: List<Rect>, screenWidth: Int): Float {
    if (target.center.x >= screenWidth / 2f) return 0f
    val edge = frames.filter { it.left >= target.right }.minOfOrNull { it.left } ?: screenWidth.toFloat()
    return edge - target.right
}

internal fun guideScrollDelta(view: Rect, area: Rect): Float = when {
    area.top < view.top -> area.top - view.top
    area.bottom > view.bottom -> minOf(area.top - view.top, area.bottom - view.bottom)
    else -> 0f
}

@Composable
internal fun Modifier.guideScroll(focus: GuideFocus, sidebar: Boolean = false): Modifier {
    val scroll = if (sidebar) focus.sidebar else focus.form
    val ids = if (sidebar) listOf("section") else focus.step.targets
    var viewport by remember { mutableStateOf<Rect?>(null) }
    LaunchedEffect(focus, scroll) {
        val delta = snapshotFlow {
            val view = viewport ?: return@snapshotFlow null
            val rows = ids.map { focus.full[it] ?: return@snapshotFlow null }
            val area = rows.reduce { a, b -> a.unionWith(b) }
            guideScrollDelta(view, if (area.height > view.height) rows.first() else area)
        }.filterNotNull().first()
        if (delta != 0f) scroll.animateScrollTo(scroll.value + delta.roundToInt(), tween(170))
    }
    return onGloballyPositioned { viewport = it.boundsInRoot() }.verticalScroll(scroll)
}

internal val LocalGuideFocus = compositionLocalOf<GuideFocus?> { null }

internal fun Modifier.guideAnchor(id: String) = composed {
    val focus = LocalGuideFocus.current
    if (focus == null || id !in focus.anchors) this else {
        DisposableEffect(focus, id) { onDispose { focus.bounds.remove(id); focus.full.remove(id) } }
        onGloballyPositioned {
            val origin = it.localToRoot(Offset.Zero)
            focus.full[id] = Rect(origin.x, origin.y, origin.x + it.size.width, origin.y + it.size.height)
            val rect = it.boundsInRoot()
            if (rect.isEmpty) focus.bounds.remove(id) else focus.bounds[id] = rect
        }
    }
}

// The scrim intercepts pointers. Also exclude the demonstration from keyboard and accessibility actions.
private fun Modifier.guideBackdrop() = clearAndSetSemantics {}.focusProperties { canFocus = false }

internal enum class GuideEntry { Invitation, Picker }

@Composable
internal fun GuideHost(
    strings: UiStrings, p: UiPalette, mailbox: DeveloperMailbox, reminder: InstallationReminder,
    entry: GuideEntry, onClose: () -> Unit, content: @Composable (GuideStep) -> Unit
) {
    val token = remember { Any() }
    androidx.lifecycle.compose.LifecycleResumeEffect(token) {
        DeveloperMailbox.openGuide(token)
        onPauseOrDispose { DeveloperMailbox.closeGuide(token) }
    }
    var tour by remember { mutableStateOf<GuideTour?>(null) }

    val current = tour
    if (current == null && entry == GuideEntry.Invitation) {
        GuideInvitation(strings, p, reminder, onStart = { tour = GuideTour(guideCatalog { strings.resource(it) }) }, onSkip = onClose)
        return
    }
    if (current == null || current.singleTopic) {
        GuidePicker(strings, p, visible = current == null, onClose = onClose, onStart = { tour = it })
    }
    if (current == null) return
    val step = current.current
    val form = remember(step.tab, step.category, step.motionTab) { ScrollState(0) }
    val sidebar = remember(step.tab) { ScrollState(0) }
    val focus = remember(step) { GuideFocus(step, form, sidebar) }
    fun exit() { if (current.singleTopic) tour = null else onClose() }
    // A separate window keeps input and focus away from the live runtime underneath.
    Dialog(onDismissRequest = ::exit, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(p.background)) {
            GuideBackdrop(focus, mailbox, strings, p, content)
            GuideOverlay(current, focus, strings, p,
                onNext = { if (current.last) exit() else tour = current.next() },
                onBack = { tour = current.previous() }, onExit = onClose)
        }
    }
}

@Composable
internal fun GuideBackdrop(focus: GuideFocus, mailbox: DeveloperMailbox, strings: UiStrings, p: UiPalette,
                          content: @Composable (GuideStep) -> Unit) {
    val step = focus.step
    CompositionLocalProvider(LocalGuideFocus provides focus) {
        Box(Modifier.fillMaxSize().guideBackdrop()) {
            // Each step registers a new set of bounds even when sibling geometry has not moved.
            key(step) {
                content(step)
                if (step.target in listOf("mail-list", "mail-compose", "mail-profile", "mail-notifications")) {
                    MailDialog(mailbox, strings, p, demo = true,
                        showSettings = step.target == "mail-profile" || step.target == "mail-notifications") {}
                }
            }
        }
    }
}

private fun UiStrings.guideTitle() = resource(R.string.guide_title)

@Composable
private fun GuideInvitation(strings: UiStrings, p: UiPalette, reminder: InstallationReminder, onStart: () -> Unit, onSkip: () -> Unit) {
    Dialog(onDismissRequest = onSkip, properties = DialogProperties(
        usePlatformDefaultWidth = false, dismissOnClickOutside = false
    )) {
        LaunchedEffect(Unit) { reminder.markGuideOffered() }
        val shape = RoundedCornerShape(8.dp)
        Column(
            Modifier.widthIn(max = 620.dp).fillMaxWidth(.94f).clip(shape).background(p.surface)
                .border(1.dp, p.borderStrong, shape).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(strings.guideTitle(), color = p.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(strings.resource(R.string.guide_invitation), modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                color = p.text, fontSize = 16.sp, lineHeight = 23.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                GuideButton(strings.resource(R.string.guide_ok), p, primary = true,
                    modifier = Modifier.weight(1f), onClick = onStart)
                GuideButton(strings.resource(R.string.guide_skip), p, primary = false,
                    modifier = Modifier.weight(1f), onClick = onSkip)
            }
        }
    }
}

@Composable
internal fun GuideHeaderButton(strings: UiStrings, p: UiPalette, enabled: Boolean, onClick: () -> Unit) {
    HeaderAction(strings.guideTitle(), p, Modifier.guideAnchor("guide"), icon = Icons.Outlined.Info, enabled = enabled, onClick = onClick)
}

@Composable
private fun GuidePicker(strings: UiStrings, p: UiPalette, visible: Boolean, onClose: () -> Unit, onStart: (GuideTour) -> Unit) {
    val catalog = remember(strings) { guideCatalog { strings.resource(it) } }
    val groups = remember(catalog) { catalog.groupBy { it.group } }
    var selected by remember(strings) { mutableStateOf(catalog.first().group) }
    var query by remember { mutableStateOf("") }
    // Keep both lists in place while a single topic temporarily replaces the dialog.
    val sections = remember { LazyListState() }
    val results = remember(selected, query) { LazyListState() }
    if (!visible) return
    val searching = query.isNotBlank()
    val matches = remember(query, selected, catalog) {
        if (searching) catalog.matching(query) else groups.getValue(selected)
    }
    val accent = p.guideAccent
    val shape = RoundedCornerShape(8.dp)
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = true)) {
        val focus = LocalFocusManager.current
        Column(
            Modifier.widthIn(max = 920.dp).fillMaxWidth(.94f).heightIn(max = 540.dp).fillMaxHeight(.9f)
                .clip(shape).background(p.surface).border(1.dp, p.borderStrong, shape).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                GuideButton(strings.resource(R.string.guide_full), p, true, Modifier.width(176.dp),
                    icon = Icons.Outlined.PlayArrow) { onStart(GuideTour(catalog)) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(strings.guideTitle(), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = p.text)
                    Text(strings.resource(R.string.guide_subtitle), fontSize = 14.sp, color = p.muted)
                }
                GuideIconButton(Icons.Outlined.Close, strings.resource(R.string.mail_close), p, p.text, onClick = onClose)
            }
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(Modifier.width(264.dp).fillMaxHeight().clip(shape)
                    .background(p.panelAlt).border(1.dp, p.border, shape).padding(8.dp)) {
                    Text(strings.resource(R.string.guide_sections), color = p.muted, fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp))
                    LazyColumn(state = sections, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(groups.keys.toList(), key = { it }) { name ->
                            val active = name == selected && !searching
                            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(shape)
                                .background(if (active) p.active else Color.Transparent)
                                .border(1.dp, if (active) p.accent else Color.Transparent, shape)
                                .clickable(role = Role.Button) {
                                    focus.clearFocus()
                                    query = ""
                                    selected = name
                                }.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(name, Modifier.weight(1f), fontSize = 15.sp, color = p.text,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                                Text(groups.getValue(name).size.toString(), fontSize = 13.sp, color = if (active) accent else p.muted)
                            }
                        }
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val hint = strings.resource(R.string.guide_search)
                    Row(Modifier.fillMaxWidth().height(46.dp).clip(shape).background(p.field)
                        .border(1.dp, p.borderStrong, shape).padding(start = 12.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Outlined.Search, null, Modifier.size(22.dp), tint = p.muted)
                        BasicTextField(query, { query = it }, singleLine = true,
                            textStyle = TextStyle(fontSize = 16.sp, color = p.text),
                            cursorBrush = SolidColor(p.accent),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                            modifier = Modifier.weight(1f).semantics { contentDescription = hint },
                            decorationBox = { text ->
                                Box(Modifier.fillMaxWidth().height(44.dp), contentAlignment = Alignment.CenterStart) {
                                    if (query.isEmpty()) Text(hint, color = p.muted, fontSize = 16.sp)
                                    text()
                                }
                            })
                        if (query.isNotEmpty()) GuideIconButton(Icons.Outlined.Close, strings.resource(R.string.guide_clear),
                            p, p.muted, Modifier.size(36.dp)) { query = "" }
                    }
                    Column(Modifier.fillMaxWidth().weight(1f).clip(shape).background(p.panel).border(1.dp, p.border, shape)) {
                        Text(if (searching) strings.resource(R.string.guide_results) else selected,
                            color = p.muted, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                            modifier = Modifier.fillMaxWidth().background(p.panelAlt).padding(horizontal = 14.dp, vertical = 10.dp))
                        if (matches.isEmpty()) {
                            Text(strings.resource(R.string.guide_no_results), color = p.muted, fontSize = 15.sp, modifier = Modifier.padding(16.dp))
                        }
                        key(selected, query) {
                            LazyColumn(state = results) {
                                items(matches, key = { it.topicKey }) { step ->
                                    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp)
                                        .clickable(role = Role.Button) { onStart(GuideTour(listOf(step))) }
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(step.title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = p.text)
                                            Text(if (searching) step.group else step.explanation, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                                fontSize = 13.sp, color = p.muted)
                                        }
                                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(22.dp), tint = accent)
                                    }
                                    Spacer(Modifier.fillMaxWidth().height(1.dp).background(p.border))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun GuideOverlay(
    tour: GuideTour, focus: GuideFocus, strings: UiStrings, p: UiPalette,
    onNext: () -> Unit, onBack: () -> Unit, onExit: () -> Unit
) {
    val step = tour.current
    val density = LocalDensity.current
    val padding = with(density) { 4.dp.toPx() }
    val frames = guideFrames(step.targets.mapNotNull { focus.bounds[it] }, density)
        .map { it.inflate(padding) }
    val contextFrames = listOfNotNull(focus.bounds["section"], focus.bounds["tab"], focus.bounds["mail-heading"])
        .map { it.inflate(padding / 2) }
    val main = focus.bounds[step.target]
    val frame = main?.let { target ->
        frames.firstOrNull { it.contains(target.center) }
    }
    val shape = RoundedCornerShape(8.dp)
    val accent = p.guideAccent
    BoxWithConstraints(Modifier.fillMaxSize()) {
        var panelSize by remember { mutableStateOf(IntSize.Zero) }
        val panelStart = 18.dp
        val panelBottom = 78.dp
        val lowerPanel = with(density) {
            val x = panelStart.roundToPx()
            val y = constraints.maxHeight - panelBottom.roundToPx()
            Rect(x.toFloat(), (y - panelSize.height).toFloat(), (x + panelSize.width).toFloat(), y.toFloat())
        }
        // The next step reports its anchors after layout. Keep the panel still until then.
        var lastRaised by remember { mutableStateOf(false) }
        val raised = if (frame == null) lastRaised else
            guidePanelOverlaps(lowerPanel, frames, focus.bounds["section"]?.inflate(padding / 2))
        SideEffect { lastRaised = raised }
        Canvas(Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent().changes.forEach { it.consume() }
            }
        }) {
            val shade = Color.Black.copy(alpha = .73f)
            if (frame == null) {
                drawRect(shade)
            } else {
                val radius = CornerRadius(9.dp.toPx())
                val window = Path().apply {
                    (frames + contextFrames).forEach { addRoundRect(RoundRect(it, radius)) }
                }
                clipPath(window, ClipOp.Difference) { drawRect(shade) }
                for (rect in contextFrames) {
                    drawRoundRect(p.accent, rect.topLeft, rect.size, radius, style = Stroke(1.dp.toPx()))
                }
                for (rect in frames) {
                    drawRoundRect(p.accent, rect.topLeft, rect.size, radius, style = Stroke(2.dp.toPx()))
                }
            }
        }
        if (frame != null) {
            val column = frames.filter { frame.center.x in it.left..it.right }
            val above = with(density) { column.minOf { it.top }.toDp() }
            val bottom = with(density) { column.maxOf { it.bottom }.toDp() }
            val spaceBelow = maxHeight - bottom - 82.dp
            val below = spaceBelow >= above - 12.dp
            val roomRight = with(density) { guideRightSpace(frame, frames, constraints.maxWidth).toDp() }
            val beside = roomRight >= 280.dp
            val compact = if (beside) roomRight < 502.dp else maxOf(spaceBelow, above) < 240.dp
            val gap = if (compact) 24.dp else 36.dp
            val width = if (beside) minOf(450.dp, roomRight - gap - 16.dp)
                else minOf(if (compact) 620.dp else 450.dp, maxWidth - 32.dp)
            val center = with(density) { frame.center.x.toDp() }
            val left = if (beside) with(density) { frame.right.toDp() } + gap
                else (center - width / 2).coerceIn(16.dp, maxWidth - width - 16.dp)
            val targetY = with(density) { frame.center.y.toDp() }.coerceIn(32.dp, maxHeight - 102.dp)
            val arrow = if (beside) {
                Modifier.offset(left - gap / 2 - 10.dp, targetY - gap / 2).size(20.dp, gap).rotate(-90f)
            } else {
                val x = center.coerceIn(left + 20.dp, left + width - 20.dp)
                Modifier.offset(x - 10.dp, if (below) bottom else above - gap).size(20.dp, gap)
            }
            Canvas(arrow) {
                val forward = beside || below
                val tip = Offset(size.width / 2, if (forward) 5.dp.toPx() else size.height - 5.dp.toPx())
                val end = Offset(tip.x, if (forward) size.height else 0f)
                val wing = 6.dp.toPx()
                val dy = if (forward) wing else -wing
                val stroke = 2.5.dp.toPx()
                drawLine(p.accent, tip, end, stroke, StrokeCap.Round)
                drawLine(p.accent, tip, tip + Offset(wing, dy), stroke, StrokeCap.Round)
                drawLine(p.accent, tip, tip + Offset(-wing, dy), stroke, StrokeCap.Round)
            }
            val card = if (beside) {
                val anchor = with(density) { (targetY - 12.dp).roundToPx() }
                Modifier.offset(left, 12.dp).height(maxHeight - 94.dp).wrapContentHeight(
                    Alignment.Vertical { size, space -> (anchor - size / 2).coerceIn(0, space - size) })
            } else {
                val height = (if (below) spaceBelow - gap else above - gap - 12.dp).coerceAtLeast(1.dp)
                Modifier.offset(left, if (below) bottom + gap else 12.dp).height(height)
                    .wrapContentHeight(if (below) Alignment.Top else Alignment.Bottom)
            }
            Box(card.width(width)) {
                key(step.target) {
                    Column(Modifier.fillMaxWidth().clip(shape).background(p.panel).border(1.dp, p.accent, shape)
                        .verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = if (compact) 9.dp else 14.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(step.title, fontSize = 19.sp, fontWeight = FontWeight.Bold, color = p.text)
                        Text(step.explanation, fontSize = 16.sp, lineHeight = 22.sp, color = p.text)
                    }
                }
            }
        }
        Row(Modifier.align(if (raised) Alignment.TopStart else Alignment.BottomStart)
            .padding(start = panelStart, top = if (raised) 24.dp else 0.dp, bottom = if (raised) 0.dp else panelBottom)
            .onSizeChanged { panelSize = it }
            .clip(shape).background(p.panel).border(1.dp, p.borderStrong, shape).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
            GuideButton(if (tour.last) strings.resource(R.string.guide_finish) else strings.resource(R.string.guide_next),
                p, true, Modifier.width(if (tour.last) 120.dp else 76.dp), enabled = frame != null, horizontalPadding = 2.dp,
                icon = if (tour.last) Icons.Outlined.Check else Icons.AutoMirrored.Outlined.ArrowForward, onClick = onNext)
            if (!tour.singleTopic) GuideButton(strings.resource(R.string.mail_back), p, false,
                Modifier.width(76.dp), enabled = !tour.first, horizontalPadding = 2.dp,
                icon = Icons.AutoMirrored.Outlined.ArrowBack, onClick = onBack)
            if (!tour.last) GuideButton(strings.resource(R.string.guide_exit), p, false,
                Modifier.width(52.dp), horizontalPadding = 2.dp, fontStyle = FontStyle.Italic, onClick = onExit)
            Text("${tour.index + 1}/${tour.steps.size}", color = p.text, fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}
