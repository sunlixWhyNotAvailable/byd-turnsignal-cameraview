package com.byd.extend.ui

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.byd.extend.R
import com.byd.extend.TpmsClient.Problem
import com.byd.extend.ui.icons.Visibility
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin

private val wheels = listOf(R.string.tpms_fl, R.string.tpms_fr, R.string.tpms_rl, R.string.tpms_rr)
private val shape = RoundedCornerShape(8.dp)
private val gap = Arrangement.spacedBy(10.dp)


@Composable
internal fun TpmsScreen(p: UiPalette, s: UiStrings, adbReady: Boolean) {
    val guide = LocalGuideFocus.current
    if (guide != null) {
        @Composable fun panels(car: Modifier, sets: Modifier) {
            Section(s.resource(R.string.tpms_car), p, car.guideAnchor("tpms-car")) {
                WheelDiagram(null, p, s, Modifier.fillMaxWidth().weight(1f), {}, {}, false, null)
                Text(s.resource(R.string.tpms_hint), color = p.muted, fontSize = 14.sp)
            }
            Section(s.resource(R.string.tpms_sets), p, sets.guideAnchor("tpms-sets"), trailing = {
                ActionButton(s.resource(R.string.tpms_add), p, icon = Icons.Outlined.Add, primary = true, height = 40.dp) {}
            }) { Text(s.resource(R.string.tpms_empty), color = p.muted, fontSize = 14.sp) }
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (maxWidth >= 800.dp) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                panels(Modifier.weight(1f).fillMaxHeight(), Modifier.weight(1f).fillMaxHeight())
            } else Column(Modifier.fillMaxSize().guideScroll(guide), verticalArrangement = gap) {
                panels(Modifier.height(424.dp), Modifier.height(410.dp))
            }
        }
        return
    }
    val model = TpmsController.get(LocalContext.current)
    var waitingForAdb by remember { mutableStateOf(!adbReady) }
    LaunchedEffect(model) { model.refresh() }
    LaunchedEffect(adbReady, model.busy, model.error) {
        if (adbReady && !model.busy && model.error == R.string.tpms_helper_error && waitingForAdb) {
            waitingForAdb = false
            model.refresh()
        }
    }
    val open = model::open
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth >= 800.dp) {
            // Keep the sets next to the wheels even when system bars reduce the available height.
            val row = if (maxHeight < 360.dp) {
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).height(360.dp)
            } else Modifier.fillMaxSize()
            CompositionLocalProvider(LocalCompactControls provides (maxHeight < 400.dp)) {
                Row(row, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CarPanel(model, p, s, Modifier.weight(1f).fillMaxHeight(), open)
                    SetsPanel(model, p, s, Modifier.weight(1f).fillMaxHeight(), open)
                }
            }
        } else {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = gap) {
                CarPanel(model, p, s, Modifier.height(424.dp), open)
                SetsPanel(model, p, s, Modifier.height(410.dp), open)
            }
        }
    }

    model.sheet?.let { action ->
        key(action) { TpmsDialog(action, model, p, s, open, model::close) }
    }
}

@Composable
private fun CarPanel(model: TpmsController, p: UiPalette, s: UiStrings, modifier: Modifier, open: (Sheet) -> Unit) {
    val sensors = model.sensors
    Section(s.resource(R.string.tpms_car), p, modifier, titleTrailing = {
        val pill = when {
            model.busy -> StatusUiState(s.resource(requireNotNull(model.phase)), StatusTone.Warning, true)
            model.error != null -> StatusUiState(s.resource(R.string.error), StatusTone.Error, true)
            sensors.pending -> StatusUiState(s.resource(R.string.tpms_unsaved), StatusTone.Warning, true)
            else -> null
        }
        if (pill != null) StatusPill(pill, "", p)
    }, trailing = {
        ActionButton(s.resource(R.string.tpms_refresh), p, icon = Icons.Outlined.Refresh,
            height = 40.dp, enabled = !model.busy && (!sensors.pending || model.error != null)) {
            model.refresh()
        }
    }) {
        WheelDiagram(sensors.takeIf { model.hasSnapshot }, p, s, Modifier.fillMaxWidth().weight(1f),
            open, model::stage, model.canChange, model.pendingTarget)
        val hint = when {
            model.slot in wheels.indices && model.busy -> s.resource(wheels[model.slot])
            model.busy -> s.resource(requireNotNull(model.phase))
            model.error != null -> s.resource(requireNotNull(model.error))
            !model.hasSnapshot -> ""
            sensors.pending -> s.resource(R.string.tpms_pending, wheels.indices.count { sensors.draft[it] != sensors.car[it] })
            else -> s.resource(R.string.tpms_hint)
        }
        val color = when { model.busy -> p.muted; model.error != null -> p.red; sensors.pending -> p.accent; else -> p.muted }
        Text(hint, color = color, minLines = 2, fontSize = 14.sp, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = gap, verticalAlignment = Alignment.CenterVertically) {
            Text(s.resource(model.message ?: R.string.tpms_park), color = if (model.message != null) p.green else p.muted,
                fontSize = 12.sp, modifier = Modifier.weight(1f))
            if (model.canAcceptCurrent) {
                ActionButton(s.resource(R.string.tpms_accept_current), p, primary = true) {
                    open(Sheet.AcceptCurrent)
                }
            } else ActionButton(s.resource(R.string.tpms_apply), p, icon = Icons.Outlined.Check,
                primary = true, enabled = model.canChange && sensors.pending) {
                open(Sheet.Write(Operation.Apply, sensors.applyDraft()))
            }
            ActionButton(s.resource(R.string.tpms_restore), p, icon = RestoreIcon,
                enabled = model.canRecover || (model.canChange && sensors.canRestore), onClick = model::restore)
        }
    }
}

@Composable
private fun WheelDiagram(sensors: SensorIds?, p: UiPalette, s: UiStrings, modifier: Modifier,
                         open: (Sheet) -> Unit, stage: (SensorIds) -> Unit, enabled: Boolean, targetIds: List<String>?) {
    val bounds = remember { List(wheels.size) { Rect.Zero }.toMutableStateList() }
    var source by remember(sensors, enabled) { mutableStateOf<Int?>(null) }
    var point by remember { mutableStateOf(Offset.Zero) }
    var grab by remember { mutableStateOf(Offset.Zero) }
    fun wheelAt(at: Offset) = wheels.indices.firstOrNull { bounds[it].contains(at) }
    fun swap(from: Int, to: Int) {
        if (sensors != null && enabled) stage(sensors.swap(from, to))
    }

    // A tap belongs to the wheel. Only claim movement after it crosses the drag threshold.
    BoxWithConstraints(modifier.clipToBounds().pointerInput(sensors, enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val from = wheelAt(down.position) ?: return@awaitEachGesture
            val start = awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                ?: return@awaitEachGesture
            grab = down.position - bounds[from].topLeft
            source = from
            point = start.position
            try {
                val released = drag(start.id) { change ->
                    point = change.position
                    change.consume()
                }
                if (released) {
                    val up = currentEvent.changes.singleOrNull { it.id == start.id && !it.pressed }
                    val to = up?.let { wheelAt(it.position) }
                    if (to != null && to != from) swap(from, to)
                }
            } finally {
                source = null
            }
        }
    }, contentAlignment = Alignment.Center) {
        val picture = minOf(maxHeight, maxWidth * 0.68f)
        val cardWidth = (maxWidth - picture * 0.48f) / 2
        val dragged = source
        val target = dragged?.let { from -> wheelAt(point)?.takeIf { it != from } }
        val moves = remember(sensors, dragged, target) {
            val preview = if (dragged != null && target != null) sensors?.swap(dragged, target) else sensors
            preview?.movements().orEmpty()
        }
        Image(painterResource(R.drawable.tpms_vehicle), null, Modifier.height(picture).width(picture * 0.48f),
            alpha = if (moves.isEmpty()) 1f else 0.60f)
        if (moves.isNotEmpty()) Canvas(Modifier.matchParentSize()) {
            for ((from, to) in moves) {
                val exchange = moves[to] == from
                if (exchange && from > to) continue
                drawWheelMove(bounds[from], bounds[to], exchange, p)
            }
        }
        for (i in wheels.indices) {
            val edge = if (i % 2 == 0) Alignment.CenterStart else Alignment.CenterEnd
            val tile = Modifier.align(edge).offset(y = if (i < 2) -maxHeight / 4 else maxHeight / 4)
                .width(cardWidth).onGloballyPositioned { bounds[i] = it.boundsInParent() }
                .clip(shape).clickable(enabled = enabled) { open(Sheet.Wheel(i)) }
                .semantics {
                    customActions = wheels.indices.filter { enabled && it != i }.map { other ->
                        CustomAccessibilityAction(s.resource(R.string.tpms_exchange_with, s.resource(wheels[other]))) {
                            swap(i, other)
                            true
                        }
                    }
                }
            val id = sensors?.draft?.get(i)
            WheelCard(s.resource(wheels[i]), id ?: "—", p, tile, i == source || id != sensors?.car?.get(i),
                i == target, targetIds?.let { it[i] == id })
        }
        if (sensors != null) source?.let { from ->
            val preview = Modifier.align(Alignment.TopStart).width(cardWidth).graphicsLayer {
                translationX = (point.x - grab.x).coerceIn(0f, (constraints.maxWidth - size.width).coerceAtLeast(0f))
                translationY = (point.y - grab.y).coerceIn(0f, (constraints.maxHeight - size.height).coerceAtLeast(0f))
                alpha = 0.82f
            }.shadow(8.dp, shape).clearAndSetSemantics { }
            WheelCard(s.resource(wheels[from]), sensors.draft[from], p, preview, active = true, target = target != null)
        }
    }
}

private fun DrawScope.drawWheelMove(from: Rect, to: Rect, exchange: Boolean, p: UiPalette) {
    if (from.isEmpty || to.isEmpty) return
    // Keep arrows between the cards. Separate the horizontal and diagonal ends of a rotation.
    fun anchor(a: Rect, b: Rect): Offset {
        if (a.center.x == b.center.x) return if (a.center.y < b.center.y) a.bottomCenter else a.topCenter
        val x = if (a.center.x < b.center.x) a.right else a.left
        val dy = (b.center.y - a.center.y).coerceIn(-a.height / 4, a.height / 4)
        return Offset(x, a.center.y + dy)
    }
    val start = anchor(from, to)
    val end = anchor(to, from)
    val length = (end - start).getDistance()
    if (length <= 0f) return
    val direction = (end - start) / length
    val head = minOf(9.dp.toPx(), length / 4)
    val wing = Offset(-direction.y, direction.x) * (head * 0.75f)
    val inset = direction * (head * 0.55f)
    val line = Path()
    fun arrowhead(tip: Offset, back: Offset) {
        val base = tip + back * head
        line.moveTo(base.x - wing.x, base.y - wing.y)
        line.lineTo(tip.x, tip.y)
        line.lineTo(base.x + wing.x, base.y + wing.y)
    }
    line.moveTo(start.x + inset.x, start.y + inset.y)
    line.lineTo(end.x - inset.x, end.y - inset.y)
    arrowhead(end - inset, -direction)
    if (exchange) arrowhead(start + inset, direction)
    // A contrasting outline also separates intersecting diagonal paths.
    drawPath(line, p.panel, style = Stroke(6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    drawPath(line, p.accent, style = Stroke(3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@Composable
private fun WheelCard(label: String, id: String, p: UiPalette, modifier: Modifier, active: Boolean, target: Boolean,
                      verified: Boolean? = null) {
    val tint = when { verified == false -> p.red; target || verified == true -> p.green; active -> p.accent; else -> p.borderStrong }
    val fill = when { verified == false -> p.redSoft; target || verified == true -> p.greenSoft; active -> p.active; else -> p.field }
    Column(modifier.background(fill, shape).border(if (target || active || verified != null) 2.dp else 1.dp, tint, shape)
        .padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, color = p.muted, fontSize = 13.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(4.dp))
        Text(id, color = tint.takeIf { verified != null } ?: p.text, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 18.sp)
    }
}

@Composable
private fun SetsPanel(model: TpmsController, p: UiPalette, s: UiStrings, modifier: Modifier, open: (Sheet) -> Unit) {
    val spacing = if (LocalCompactControls.current) 4.dp else 8.dp
    Section(s.resource(R.string.tpms_sets), p, modifier, contentSpacing = spacing, trailing = {
        ActionButton(s.resource(R.string.tpms_add), p, icon = Icons.Outlined.Add, primary = true, height = 40.dp, enabled = model.canManage) {
            open(Sheet.Edit(null))
        }
    }) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (model.sets.isEmpty()) item {
                Text(s.resource(R.string.tpms_empty), color = p.muted, fontSize = 14.sp)
            }
            items(model.sets, key = { it.key }) { set ->
                val matches = model.hasSnapshot && model.car == set.ids
                val title = set.title(s)
                Column(Modifier.fillMaxWidth().clip(shape).background(p.surface)
                    .border(1.dp, if (matches) p.green.copy(alpha = 0.65f) else p.border, shape)
                    .padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = gap) {
                        Row(Modifier.weight(1f).heightIn(min = 42.dp).clickable { open(Sheet.View(set)) },
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = gap) {
                            Icon(when (set.key) {
                                0L -> SummerIcon
                                1L -> WinterIcon
                                else -> SetIcon
                            }, null, tint = when (set.key) { 0L -> p.yellow; 1L -> p.accent; else -> p.muted })
                            Column {
                                Text(title, color = p.text, fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (set.ids.isEmpty()) Text(s.resource(R.string.tpms_empty_set), color = p.muted, fontSize = 12.sp)
                                if (matches) Text(s.resource(R.string.tpms_current), color = p.green, fontSize = 12.sp)
                            }
                        }
                        SetIconButton(Icons.Outlined.Visibility, s.resource(R.string.tpms_view), p,
                            model.canManage) { open(Sheet.View(set)) }
                        SetIconButton(Icons.Outlined.Edit, s.resource(R.string.motion_edit), p,
                            model.canManage) { open(Sheet.Edit(set)) }
                        DeleteIconButton(s.resource(R.string.motion_delete), p, enabled = model.canManage) { open(Sheet.Remove(set)) }
                    }
                    Row(horizontalArrangement = gap) {
                        ActionButton(s.resource(R.string.tpms_apply_set), p,
                            Modifier.weight(1f), enabled = model.canChange && set.ids.isNotEmpty() &&
                                (!matches || set.ids != model.sensors.baseline),
                            maxLines = 2, primary = true) {
                            open(Sheet.Write(Operation.Install, SensorIds(set.ids), title))
                        }
                        ActionButton(s.resource(R.string.tpms_copy), p,
                            Modifier.weight(1f), enabled = model.canManage && model.canCopy && !matches, maxLines = 2) { open(Sheet.Copy(set)) }
                    }
                }
            }
        }
        Text(s.resource(R.string.tpms_local), color = p.muted, fontSize = 13.sp)
        WriteWarning(p, s)
    }
}

@Composable
private fun WriteWarning(p: UiPalette, s: UiStrings) {
    Text(s.resource(R.string.tpms_risk), color = p.yellow, fontSize = 13.sp, lineHeight = 17.sp,
        modifier = Modifier.fillMaxWidth().background(p.yellowSoft, shape).padding(10.dp))
}

@Composable
private fun TpmsDialog(action: Sheet, model: TpmsController, p: UiPalette, s: UiStrings,
                       open: (Sheet) -> Unit, close: () -> Unit) {
    var confirmingSwap by remember(action) { mutableStateOf(false) }
    val dismiss = { if (confirmingSwap) confirmingSwap = false else close() }
    val title = when (action) {
        is Sheet.View -> action.set.title(s)
        is Sheet.Edit -> s.resource(if (action.set == null) R.string.tpms_new else R.string.tpms_edit)
        is Sheet.Remove -> s.resource(R.string.tpms_remove, action.set.title(s))
        is Sheet.Copy -> s.resource(R.string.tpms_replace, action.set.title(s))
        is Sheet.Wheel -> s.resource(if (confirmingSwap) R.string.tpms_swap_title else wheels[action.index])
        is Sheet.Write -> s.resource(action.operation.label)
        Sheet.AcceptCurrent -> s.resource(R.string.tpms_accept_current)
    }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.imePadding().padding(16.dp).widthIn(max = 560.dp).fillMaxWidth().clip(shape)
            .background(p.surface).border(1.dp, p.borderStrong, shape)
            .verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(title, color = p.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            if (model.error == R.string.tpms_save_error && action !is Sheet.View && action !is Sheet.Wheel) {
                Text(s.resource(R.string.tpms_save_error), color = p.red)
            }
            if (model.busy) {
                Text(s.resource(requireNotNull(model.phase)), color = p.muted)
            }
            when (action) {
                is Sheet.Edit -> SetEditor(action.set, model, p, s, close)
                Sheet.AcceptCurrent -> {
                    Text(s.resource(R.string.tpms_accept_hint), color = p.muted)
                    WheelGrid { i -> WheelValue(i, model.car[i], p, s) }
                    DialogActions(p, s, R.string.tpms_accept_current, close,
                        enabled = model.canAcceptCurrent, confirm = model::acceptCurrent)
                }
                is Sheet.View -> {
                    WheelGrid { i -> WheelValue(i, action.set.ids.getOrNull(i) ?: "—", p, s) }
                    DialogActions(p, s, R.string.motion_edit, close, cancel = R.string.motion_close) {
                        open(Sheet.Edit(action.set))
                    }
                }
                is Sheet.Remove -> {
                    Text(s.resource(R.string.tpms_remove_hint), color = p.muted)
                    DialogActions(p, s, R.string.motion_delete, close, destructive = true) {
                        model.delete(action.set)
                    }
                }
                is Sheet.Copy -> {
                    Text(s.resource(R.string.tpms_copy_hint), color = p.muted)
                    Changes(action.set.ids.ifEmpty { List(4) { "—" } }, model.car, p, s)
                    DialogActions(p, s, R.string.calls_save, close) {
                        model.save(action.set.copy(ids = model.car))
                    }
                }
                is Sheet.Wheel -> {
                    val current = model.sensors
                    var value by remember { mutableStateOf(current.draft[action.index]) }
                    val other = current.exchangeTarget(action.index, value)
                    if (confirmingSwap && other != null) {
                        Text(s.resource(R.string.tpms_swap_hint), color = p.muted)
                        Text(s.resource(wheels[action.index]) + " ↔ " + s.resource(wheels[other]),
                            color = p.text, fontWeight = FontWeight.Bold)
                        DialogActions(p, s, R.string.tpms_swap, dismiss, enabled = model.canChange) {
                            model.stage(current.swap(action.index, other))
                            close()
                        }
                    } else {
                        val next = current.edit(action.index, value)
                        val error = if (other == null) next.draft.problem(s) else null
                        IdInput(s.resource(R.string.tpms_sensor), value, p, hex = true, invalid = error != null) { value = it }
                        val hint = if (other == null) s.resource(R.string.tpms_format)
                            else s.resource(R.string.tpms_exchange_with, s.resource(wheels[other]))
                        Text(error ?: hint, color = if (error != null) p.red else p.muted)
                        DialogActions(p, s, R.string.done, close,
                            enabled = model.canChange && error == null && next != current) {
                            if (other != null) confirmingSwap = true
                            else {
                                model.stage(next)
                                close()
                            }
                        }
                    }
                }
                is Sheet.Write -> {
                    val ids = action.result.car
                    val error = ids.problem(s)
                    action.setName?.let { Text(it, color = p.text, fontWeight = FontWeight.SemiBold) }
                    Changes(model.car, ids, p, s)
                    Text(s.resource(action.operation.hint), color = p.muted)
                    if (action.operation != Operation.Apply && model.sensors.pending && model.sensors.draft != ids) {
                        Text(s.resource(R.string.tpms_discard_hint), color = p.yellow)
                    }
                    if (error != null) Text(error, color = p.red)
                    if (ids != model.car) WriteWarning(p, s)
                    WriteActions(action, model, p, s, error == null, close)
                }
            }
        }
    }
}

@Composable
private fun WriteActions(action: Sheet.Write, model: TpmsController, p: UiPalette, s: UiStrings,
                         valid: Boolean, close: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val eligible = valid && if (action.operation == Operation.Recover) model.canRecover else model.canChange
    var check by remember(action) { mutableStateOf(TpmsCheck(null, SystemClock.elapsedRealtime())) }
    LaunchedEffect(action, lifecycle, eligible) {
        if (!eligible) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                while (isActive && model.sheet === action && !model.busy) {
                    val start = SystemClock.elapsedRealtime()
                    check = TpmsCheck(model.checkVehicle(), start)
                    delay((start + TpmsCheck.INTERVAL_MS - SystemClock.elapsedRealtime()).coerceAtLeast(1))
                }
            } finally {
                check = TpmsCheck(null, SystemClock.elapsedRealtime())
            }
        }
    }
    // Invalidate the previous result even if a Binder call stalls.
    LaunchedEffect(check) {
        val sample = check
        delay((sample.startedMs + TpmsCheck.VALID_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        if (check === sample) check = sample.copy(problem = Problem.TELEMETRY_UNAVAILABLE)
    }
    val condition = check.current(SystemClock.elapsedRealtime())
    val (label, tint) = when (condition) {
        null -> R.string.tpms_checking_vehicle to p.muted
        Problem.NONE -> R.string.tpms_vehicle_ready to p.green
        Problem.STATIONARY -> R.string.tpms_vehicle_blocked to p.red
        else -> R.string.tpms_telemetry_unavailable to p.red
    }
    Text(s.resource(label), color = tint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    DialogActions(p, s, action.operation.label, close, enabled = eligible && condition == Problem.NONE) {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) model.confirm(action, check)
    }
}

@Composable
private fun SetEditor(set: WheelSet?, model: TpmsController, p: UiPalette, s: UiStrings, close: () -> Unit) {
    var name by remember { mutableStateOf(set?.title(s).orEmpty()) }
    var ids by remember { mutableStateOf(set?.ids?.takeIf { it.isNotEmpty() }
        ?: model.car.takeIf { model.canCopy } ?: List(4) { "" }) }
    val taken = model.sets.any { it.key != set?.key && it.title(s).equals(name.trim(), ignoreCase = true) }
    IdInput(s.resource(R.string.tpms_name), name, p, invalid = taken) { name = it }
    if (set?.ids.isNullOrEmpty() && model.canCopy) Text(s.resource(R.string.tpms_prefill), color = p.muted, fontSize = 14.sp)
    WheelGrid { i ->
        IdInput(s.resource(wheels[i]), ids[i], p, hex = true, invalid = ids.issue(ids[i]) != null) { value ->
            ids = ids.toMutableList().apply { set(i, value) }
        }
    }
    val error = if (taken) s.resource(R.string.tpms_duplicate_name) else ids.problem(s)
    Text(error ?: s.resource(R.string.tpms_format), color = if (error != null) p.red else p.muted, fontSize = 14.sp)
    DialogActions(p, s, R.string.calls_save, close, enabled = name.isNotBlank() && error == null) {
        val title = if (set != null && name.trim() == set.title(s)) set.name else name.trim()
        val id = set?.key ?: ((model.sets.maxOfOrNull { it.key } ?: 1L).coerceAtLeast(1L) + 1L)
        model.save(WheelSet(id, title, ids))
    }
}

private fun List<String>.issue(id: String) = when {
    id.any { it !in "0123456789ABCDEF" } -> R.string.tpms_characters
    id.length != 8 -> R.string.tpms_length
    id == "00000000" || id == "FFFFFFFF" -> R.string.tpms_invalid
    count { it == id } > 1 -> R.string.tpms_duplicate
    else -> null
}

private fun List<String>.problem(s: UiStrings): String? {
    val messages = distinct().mapNotNull { id ->
        val issue = issue(id) ?: return@mapNotNull null
        val positions = indices.filter { this[it] == id }.joinToString(", ") { s.resource(wheels[it]) }
        if (issue == R.string.tpms_duplicate) s.resource(issue, id, positions) else s.resource(issue, positions)
    }
    return messages.takeIf { it.isNotEmpty() }?.joinToString("\n")
}

@Composable
private fun WheelGrid(cell: @Composable (Int) -> Unit) {
    for (axle in listOf(0, 2)) {
        Row(horizontalArrangement = gap) {
            Box(Modifier.weight(1f)) { cell(axle) }
            Box(Modifier.weight(1f)) { cell(axle + 1) }
        }
    }
}

@Composable
private fun WheelValue(i: Int, value: String, p: UiPalette, s: UiStrings) {
    Column(Modifier.fillMaxWidth().clip(shape).background(p.field)
        .border(1.dp, p.borderStrong, shape).padding(12.dp)) {
        Text(s.resource(wheels[i]), color = p.muted, fontSize = 14.sp)
        Text(value, color = p.text, fontSize = 18.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun IdInput(label: String, value: String, p: UiPalette, hex: Boolean = false,
                    invalid: Boolean = false, change: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = if (invalid) p.red else p.muted, fontSize = 14.sp)
        var focus by remember { mutableStateOf(false) }
        BasicTextField(value, { raw ->
            change(if (hex) raw.trim().uppercase() else raw)
        }, modifier = Modifier.fillMaxWidth().onFocusChanged { focus = it.isFocused }.clip(shape)
            .background(p.field).border(1.dp, if (invalid) p.red else if (focus) p.accent else p.borderStrong, shape)
            .padding(horizontal = 12.dp, vertical = 11.dp), singleLine = true,
            cursorBrush = SolidColor(p.accent),
            keyboardOptions = if (hex) KeyboardOptions(capitalization = KeyboardCapitalization.Characters,
                keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false) else KeyboardOptions.Default,
            textStyle = TextStyle(color = p.text, fontSize = 17.sp, fontFamily = if (hex) FontFamily.Monospace else FontFamily.Default))
    }
}

@Composable
private fun Changes(from: List<String>, to: List<String>, p: UiPalette, s: UiStrings) {
    for (i in wheels.indices) {
        val changed = from[i] != to[i]
        Row(Modifier.fillMaxWidth().clip(shape).background(if (changed) p.active else p.panel)
            .padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = gap) {
            Text(s.resource(wheels[i]), color = if (changed) p.text else p.muted, modifier = Modifier.weight(1f))
            Text(from[i], color = p.muted, fontFamily = FontFamily.Monospace)
            Text("→", color = if (changed) p.accent else p.muted)
            Text(to[i], color = if (changed) p.text else p.muted, fontFamily = FontFamily.Monospace,
                fontWeight = if (changed) FontWeight.Bold else FontWeight.Normal)
        }
    }
}

@Composable
private fun DialogActions(p: UiPalette, s: UiStrings, label: Int, close: () -> Unit,
                          enabled: Boolean = true, destructive: Boolean = false, cancel: Int = R.string.cancel,
                          confirm: () -> Unit) {
    Row(horizontalArrangement = gap) {
        ActionButton(s.resource(label), colors = p, primary = !destructive, destructive = destructive,
            enabled = enabled, modifier = Modifier.weight(1f), onClick = confirm)
        ActionButton(s.resource(cancel), colors = p, modifier = Modifier.weight(1f), onClick = close)
    }
}

@Composable
private fun SetIconButton(icon: ImageVector, description: String, p: UiPalette, enabled: Boolean, click: () -> Unit) {
    Box(Modifier.size(42.dp).clip(shape).background(p.panelAlt)
        .border(1.dp, p.borderStrong, shape).clickable(enabled = enabled, onClick = click),
        contentAlignment = Alignment.Center) {
        Icon(icon, description, tint = if (enabled) p.accent else p.muted)
    }
}

private fun tpmsSymbol(name: String, draw: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit) =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) { draw() }
    }.build()

private val RestoreIcon = tpmsSymbol("Restore") {
    moveTo(3f, 11f); lineTo(3f, 5f); moveTo(3f, 11f); lineTo(9f, 11f)
    moveTo(3f, 11f); curveTo(5f, 0f, 21f, 1f, 21f, 12f)
    curveTo(21f, 20f, 12f, 24f, 6f, 18f)
    moveTo(12f, 9f); lineTo(12f, 13f); lineTo(15f, 15f)
}
private val SummerIcon = tpmsSymbol("Summer") {
    moveTo(17f, 12f); arcTo(5f, 5f, 0f, true, true, 7f, 12f); arcTo(5f, 5f, 0f, true, true, 17f, 12f)
    for (i in 0..7) {
        val x = kotlin.math.cos(i * Math.PI / 4).toFloat()
        val y = kotlin.math.sin(i * Math.PI / 4).toFloat()
        moveTo(12 + x * 8, 12 + y * 8); lineTo(12 + x * 10, 12 + y * 10)
    }
}
private val WinterIcon = tpmsSymbol("Winter") {
    for (i in 0..5) {
        val x = kotlin.math.cos(i * Math.PI / 3).toFloat()
        val y = kotlin.math.sin(i * Math.PI / 3).toFloat()
        moveTo(12f, 12f); lineTo(12 + x * 10, 12 + y * 10)
        moveTo(12 + x * 8 - y * 2, 12 + y * 8 + x * 2)
        lineTo(12 + x * 6, 12 + y * 6); lineTo(12 + x * 8 + y * 2, 12 + y * 8 - x * 2)
    }
}
private val SetIcon = tpmsSymbol("SensorSet") {
    moveTo(2f, 8f); lineTo(12f, 3f); lineTo(22f, 8f); lineTo(12f, 13f); close()
    for (y in listOf(12f, 16f)) { moveTo(2f, y); lineTo(12f, y + 5); lineTo(22f, y) }
}
