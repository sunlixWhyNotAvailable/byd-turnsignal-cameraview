package com.byd.extend.ui

import android.content.Context
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import com.byd.extend.ui.icons.MotionPlayerPause
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.byd.extend.R
import com.byd.extend.TaskMonitorLink
import com.byd.extend.TaskPoint
import com.byd.extend.TaskReceiver
import com.byd.extend.TaskSnapshot
import com.byd.extend.remote.CameraViewingDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private val taskShape = RoundedCornerShape(8.dp)

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun TaskManagerScreen(p: UiPalette, s: UiStrings, adbReady: Boolean) {
    val context = LocalContext.current
    val demo = LocalGuideFocus.current != null
    val prefs = remember(context) { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var background by remember { mutableStateOf(!demo && prefs.getBoolean(TaskMonitorLink.SETTING, false)) }
    var paused by remember { mutableStateOf(false) }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var sort by rememberSaveable { mutableStateOf(TaskColumn.Cpu) }
    var descending by rememberSaveable { mutableStateOf(true) }
    var expanded by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var touching by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val packages = remember(context, s) { TaskPackages(context) }
    var snapshot by remember { mutableStateOf(if (demo) TaskSnapshot(8, 8388608, List(40) {
        com.byd.extend.TaskPoint(it * 1000L, 250 + it % 5 * 10, 3025412, 43, it == 0)
    }, emptyList()) else null) }
    val mb = s.resource(R.string.tasks_mb)
    var received by remember { mutableStateOf(snapshot) }
    var apps by remember { mutableStateOf(emptyList<TaskRow>()) }
    var orderedAt by remember { mutableStateOf(emptyList<TaskRow>()) }
    var failed by remember { mutableStateOf(false) }

    LaunchedEffect(received, packages, s.locale, mb) {
        val sample = received ?: return@LaunchedEffect
        try {
            val updated = withContext(Dispatchers.IO) {
                val groups = if (demo) listOf(
                    TaskRow("extend", "BYD Extend", 1201, 9, 74240, false, true),
                    TaskRow("system", "Android", 122, 32, 115712, true, false)
                ) else taskGroups(sample.processes, packages.own, packages::lookup)
                groups.map { it.formatted(s.locale, mb) }
            }
            if (received !== sample) return@LaunchedEffect
            snapshot = sample
            apps = updated
            if (orderedAt.isEmpty() || (!touching && !list.isScrollInProgress && !list.canScrollBackward &&
                    apps.none { it.key in expanded && it.visibleIn(filter) })) orderedAt = apps
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CameraViewingDiagnostics.failure("prepare_rows", "task_monitor", e)
            failed = true
        }
    }

    LaunchedEffect(adbReady, paused, lifecycle) {
        if (demo || !adbReady || paused) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            TaskMonitorLink.attached.collectLatest { helper ->
                failed = false
                snapshot = null
                received = null
                if (helper == null) return@collectLatest
                val receiver = TaskReceiver()
                try {
                    withContext(Dispatchers.IO) { TaskMonitorLink.watch(helper, true, receiver) }
                    for (sample in receiver.snapshots) received = sample
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    CameraViewingDiagnostics.failure("subscribe", "task_monitor", e)
                    failed = true
                } finally {
                    receiver.snapshots.close()
                    withContext(NonCancellable + Dispatchers.IO) {
                        try { TaskMonitorLink.watch(helper, false, receiver) }
                        catch (e: Exception) { CameraViewingDiagnostics.failure("unsubscribe", "task_monitor", e) }
                    }
                }
            }
        }
    }

    fun decimal(value: Double) = String.format(s.locale, "%.1f", value)
    fun percent(tenths: Int) = if (tenths < 0) "—" else decimal(tenths / 10.0) + "%"
    fun gb(kib: Int) = decimal(kib / 1048576.0) + " " + s.resource(R.string.motion_gb)
    val rows = remember(apps, orderedAt, filter, sort, descending, expanded) {
        taskRows(apps, orderedAt, filter, sort, descending, expanded)
    }
    val sample = snapshot
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val showTitle = maxWidth >= 1040.dp
        val guide = LocalGuideFocus.current
        val surface = if (guide == null) Modifier.fillMaxSize()
            else Modifier.fillMaxWidth().guideScroll(guide).height(maxOf(400.dp, maxHeight))
        val controls = @Composable {
            FlowRow(Modifier.fillMaxWidth().guideAnchor("task-controls"), horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (showTitle) Text(s.resource(R.string.tasks_title), color = p.text, fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Segmented(listOf(s.resource(R.string.tasks_all), s.resource(R.string.tasks_user),
                        s.resource(R.string.tasks_system)), filter, p, Modifier.width(404.dp)) {
                        filter = it
                        orderedAt = apps
                        list.requestScrollToItem(0)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    BackgroundMonitor(p, s, background) {
                        background = it
                        prefs.edit().putBoolean(TaskMonitorLink.SETTING, it).apply()
                    }
                    ActionButton(s.resource(if (paused) R.string.tasks_resume else R.string.motion_player_pause),
                        p, Modifier.width(148.dp), icon = if (paused) Icons.Outlined.PlayArrow else Icons.Outlined.MotionPlayerPause,
                        primary = paused, enabled = paused || (adbReady && sample != null), height = 42.dp) { paused = !paused }
                }
            }
        }
        if (!adbReady || failed || sample == null) {
            val message = when {
                !adbReady -> R.string.tasks_adb
                failed -> R.string.tasks_disconnected
                else -> R.string.tasks_waiting
            }
            Column(surface, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                controls()
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(s.resource(message), color = p.muted, fontSize = 16.sp)
                }
            }
            return@BoxWithConstraints
        }
        LazyColumn(surface.pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                touching = true
                try {
                    while (awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }) Unit
                } finally {
                    touching = false
                }
            }
        }, state = list) {
            item(key = "summary") {
                Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    controls()
                    val history = sample.history
                    Row(Modifier.fillMaxWidth().guideAnchor("task-metrics"), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TaskMetric(if (sample.cores > 0) s.resource(R.string.tasks_cores, sample.cores) else "CPU",
                            history, TaskPoint::cpu, 1000, p.accent, p, s, ::percent)
                        TaskMetric(if (sample.totalRam > 0) "RAM · " + gb(sample.totalRam) else "RAM",
                            history, TaskPoint::ram, sample.totalRam.coerceAtLeast(1),
                            if (p.dark) p.green else Color(0xFF12875C), p, s, ::gb)
                        TaskMetric(s.resource(R.string.tasks_temp), history, TaskPoint::temperature, 100,
                            if (p.dark) p.yellow else Color(0xFFAF6511), p, s) { "$it °C" }
                    }
                }
            }
            stickyHeader(key = "columns") {
                Row(Modifier.fillMaxWidth().guideAnchor("task-table").height(40.dp).background(p.surface)
                    .formSegment(p, p.panelAlt, top = true, bottom = rows.isEmpty() && apps.isNotEmpty())) {
                    val labels = listOf(s.resource(R.string.tasks_name), "PID", "CPU", "RAM")
                    TaskColumn.entries.forEach { column ->
                        val active = sort == column
                        val tint = if (active) p.text else p.muted
                        Row(Modifier.weight(column.width).fillMaxHeight()
                            .background(if (active) p.active else Color.Transparent)
                            .clickable(role = Role.Button) {
                                descending = if (active) !descending else column != TaskColumn.Name
                                sort = column
                                orderedAt = apps
                                // Return to the first task without pulling a hidden summary back into view.
                                if (list.firstVisibleItemIndex > 0) list.requestScrollToItem(1)
                            }.padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = if (column == TaskColumn.Name) Arrangement.Start else Arrangement.End) {
                            Text(labels[column.ordinal], color = tint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (active) {
                                val direction = s.resource(if (descending) R.string.tasks_desc else R.string.tasks_asc)
                                Text(if (descending) " ↓" else " ↑", color = tint,
                                    modifier = Modifier.semantics { contentDescription = direction })
                            }
                        }
                    }
                }
            }
            if (apps.isEmpty()) item {
                Text(s.resource(R.string.tasks_processes_unavailable),
                    Modifier.fillMaxWidth().formSegment(p, p.panel, top = false, bottom = true).padding(16.dp), color = p.muted)
            }
            itemsIndexed(rows, key = { _, pair -> pair.second.key }) { index, (app, row) ->
                val open = app.key in expanded
                TaskLine(app, row, packages, open, index == rows.lastIndex, p, s) {
                    expanded = if (open) expanded - app.key else expanded + app.key
                }
            }
        }
    }
}

@Composable
private fun BackgroundMonitor(p: UiPalette, s: UiStrings, checked: Boolean, change: (Boolean) -> Unit) {
    var showHint by remember { mutableStateOf(false) }
    val hint = s.resource(R.string.tasks_background_hint)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box {
            Icon(Icons.Outlined.Info, hint, Modifier.size(42.dp).clip(taskShape)
                .clickable(role = Role.Button) { showHint = true }.padding(10.dp), tint = p.muted)
            DropdownMenu(showHint, { showHint = false }, Modifier.width(320.dp),
                shape = taskShape, containerColor = p.panelAlt) {
                Text(hint, Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                    color = p.text, fontSize = 14.sp, lineHeight = 19.sp)
            }
        }
        Row(Modifier.height(42.dp).clip(taskShape).toggleable(checked, role = Role.Switch, onValueChange = change),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Text(s.resource(R.string.tasks_background), color = p.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            AppSwitch(checked, change, p, compact = true, clearSemantics = true)
        }
    }
}

private val TaskColumn.width get() = when (this) {
    TaskColumn.Name -> .49f
    TaskColumn.Pid -> .13f
    TaskColumn.Cpu -> .18f
    TaskColumn.Ram -> .20f
}

@Composable
private fun RowScope.TaskMetric(
    title: String, history: List<TaskPoint>, value: (TaskPoint) -> Int, maximum: Int, tint: Color, p: UiPalette, s: UiStrings,
    format: (Int) -> String
) {
    val points = history.map(value)
    val valid = points.filter { it >= 0 }
    Column(Modifier.weight(1f).clip(taskShape).background(p.panel).border(1.dp, p.border, taskShape)
        .padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), p.muted, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(s.resource(R.string.tasks_minute), color = p.muted, fontSize = 12.sp)
        }
        Row(Modifier.fillMaxWidth().height(39.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (points.last() < 0) "—" else format(points.last()), color = p.text, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Canvas(Modifier.padding(start = 10.dp).weight(1f).height(34.dp)) {
                val fill = Brush.verticalGradient(listOf(tint.copy(alpha = .45f), tint.copy(alpha = .03f)))
                val radius = 2.dp.toPx()
                val width = (size.width - 2 * radius).coerceAtLeast(0f)
                var first = 0
                val path = Path()
                var startX = 0f
                history.forEachIndexed { index, point ->
                    if (points[index] < 0) {
                        first = index + 1
                        return@forEachIndexed
                    }
                    val x = radius + width * (1f - (history.last().time - point.time) / 60_000f)
                    val y = size.height * (1 - (points[index].toFloat() / maximum).coerceIn(0f, 1f))
                    if (index == first) {
                        startX = x
                        path.moveTo(x, y)
                    } else path.lineTo(x, y)
                    if (index == history.lastIndex || points[index + 1] < 0 || history[index + 1].startsLine) {
                        if (index == first) drawCircle(tint, radius, androidx.compose.ui.geometry.Offset(x, y))
                        else {
                            drawPath(path, tint, style = Stroke(1.6.dp.toPx()))
                            path.lineTo(x, size.height)
                            path.lineTo(startX, size.height)
                            path.close()
                            drawPath(path, fill)
                        }
                        path.reset()
                        first = index + 1
                    }
                }
            }
        }
        Text(s.resource(R.string.tasks_stats, if (valid.isEmpty()) "—" else format(valid.average().roundToInt()),
            valid.maxOrNull()?.let(format) ?: "—"),
            color = p.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun TaskLine(
    app: TaskRow, row: TaskRow, packages: TaskPackages, open: Boolean, last: Boolean,
    p: UiPalette, s: UiStrings, toggle: () -> Unit
) {
    val child = row !== app
    val group = row.children.isNotEmpty()
    val own = app.own
    val fill = when {
        own -> p.accent.copy(alpha = if (child) .10f else .21f)
        child -> p.surface
        else -> Color.Transparent
    }
    val action = s.resource(if (open) R.string.tasks_collapse else R.string.tasks_expand)
    Column(Modifier.formSegment(p, p.panel, top = false, bottom = last)) {
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(p.border.copy(alpha = .55f)))
        Row(Modifier.fillMaxWidth().height(if (child) 39.dp else 48.dp).background(fill)
            .then(if (group) Modifier.clickable(role = Role.Button, onClickLabel = action, onClick = toggle)
                else Modifier), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(TaskColumn.Name.width).fillMaxHeight().padding(end = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.width(3.dp).fillMaxHeight().background(if (own) p.accent else Color.Transparent))
                if (child) {
                    Spacer(Modifier.width(50.dp))
                    Text("↳", color = p.muted, fontSize = 17.sp)
                } else {
                    Box(Modifier.width(38.dp), contentAlignment = Alignment.Center) {
                        if (group) Text(if (open) "−" else "+", fontSize = 21.sp, fontWeight = FontWeight.Bold,
                            color = if (own) p.accent else p.muted)
                    }
                    TaskIcon(app, packages, p)
                }
                Text(if (group) "${row.name} (${row.children.size})" else row.name,
                    Modifier.padding(start = 9.dp), color = if (child && !own) p.muted else p.text,
                    fontWeight = if (child) FontWeight.Normal else FontWeight.SemiBold,
                    fontSize = if (child) 13.sp else 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TaskCell(TaskColumn.Pid, if (row.pid < 0) "—" else row.pid.toString(), 0f, p)
            TaskCell(TaskColumn.Cpu, row.cpuText, row.cpu / 350f, p)
            TaskCell(TaskColumn.Ram, row.ramText, row.ram / (2048f * 1024), p)
        }
    }
}

@Composable
private fun RowScope.TaskCell(column: TaskColumn, label: String, load: Float, p: UiPalette) {
    val intensity = load.coerceIn(0f, 1f)
    val heat = if (p.dark) Color(0xFFDE8917) else Color(0xFFFFB92D)
    Box(Modifier.weight(column.width).fillMaxHeight().padding(start = 1.dp)
        .background(heat.copy(alpha = if (column == TaskColumn.Pid) 0f else
            .045f + intensity * (if (p.dark) .49f else .68f))).padding(horizontal = 12.dp),
        contentAlignment = Alignment.CenterEnd) {
        Text(label, color = if (column == TaskColumn.Pid) p.muted else p.text, fontSize = 14.sp,
            fontWeight = if (intensity > .5f) FontWeight.Bold else FontWeight.Normal, maxLines = 1)
    }
}

@Composable
private fun TaskIcon(app: TaskRow, packages: TaskPackages, p: UiPalette) {
    if (app.own) {
        Image(painterResource(R.drawable.byd_extend_mark), null, Modifier.size(28.dp))
        return
    }
    var icon by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(packages, app.pkg) {
        icon = app.pkg?.let { withContext(Dispatchers.IO) { packages.icon(it) } }
    }
    val bitmap = icon
    if (bitmap != null) Image(bitmap, null, Modifier.size(28.dp))
    else Icon(Icons.Outlined.Settings, null,
        Modifier.size(28.dp).clip(RoundedCornerShape(7.dp)).background(p.borderStrong).padding(4.dp),
        tint = Color.White)
}
