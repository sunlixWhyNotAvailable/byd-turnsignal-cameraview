package com.byd.extend.ui

import com.byd.extend.NO_READING
import com.byd.extend.TaskProcess
import kotlin.math.roundToInt

internal enum class TaskColumn { Name, Pid, Cpu, Ram }

internal data class TaskApp(val uid: Int, val pkg: String, val title: String, val system: Boolean)
internal data class TaskRow(
    val key: String, val name: String, val pid: Int, val cpu: Int, val ram: Int,
    val system: Boolean, val own: Boolean, val pkg: String? = null,
    val children: List<TaskRow> = emptyList(),
    val cpuText: String = "—", val ramText: String = "—"
) {
    fun visibleIn(filter: Int) = filter == 0 || system == (filter == 2)

    fun formatted(locale: java.util.Locale, mb: String): TaskRow = copy(
        cpuText = if (cpu < 0) "—" else String.format(locale, "%.1f%%", cpu / 10.0),
        ramText = if (ram < 0) "—" else "${(ram / 1024.0).roundToInt()} $mb",
        children = children.map { it.formatted(locale, mb) }
    )
}

internal fun taskGroups(processes: List<TaskProcess>, own: TaskApp, lookup: (Int) -> List<TaskApp>): List<TaskRow> {
    val groups = linkedMapOf<TaskApp, MutableList<TaskRow>>()
    val result = mutableListOf<TaskRow>()
    for (process in processes) {
        val uid = process.uid
        val name = process.name.substringBefore(':')
        val app = when {
            process.extendHelper -> own
            uid == own.uid && (name == own.pkg || process.packageName == own.pkg) -> own
            else -> {
                val candidates = lookup(uid).filter { it.uid == uid }
                val pkg = process.packageName
                if (pkg != null) candidates.singleOrNull { it.pkg == pkg }
                else candidates.singleOrNull { it.pkg == name }
                    ?: candidates.singleOrNull()?.takeIf { uid % 100000 >= 10000 }
            }
        }
        val row = TaskRow("pid:${process.pid}:${process.start}", process.name, process.pid, process.cpu,
            process.ram, app?.system ?: (uid % 100000 < 10000), app == own)
        if (app == null) result.add(row) else groups.getOrPut(app) { mutableListOf() }.add(row)
    }
    for ((app, children) in groups) {
        fun total(metric: (TaskRow) -> Int) =
            if (children.any { metric(it) == NO_READING }) NO_READING else children.sumOf(metric)
        result.add(TaskRow("app:${app.uid}:${app.pkg}", app.title, children.singleOrNull()?.pid ?: NO_READING,
            total(TaskRow::cpu), total(TaskRow::ram), app.system, app == own, app.pkg,
            if (children.size > 1 || app == own) children else emptyList()))
    }
    return result
}

// Sort by a frozen snapshot while the user is inspecting a group. Values still come from live rows.
internal fun taskRows(apps: List<TaskRow>, order: List<TaskRow>, filter: Int, column: TaskColumn,
                      descending: Boolean, expanded: List<String>): List<Pair<TaskRow, TaskRow>> {
    val byValue = when (column) {
        TaskColumn.Name -> compareBy<TaskRow, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
        TaskColumn.Pid -> compareBy { it.pid }
        TaskColumn.Cpu -> compareBy { it.cpu }
        TaskColumn.Ram -> compareBy { it.ram }
    }
    val comparator = compareBy<TaskRow> {
        when (column) {
            TaskColumn.Name -> false
            TaskColumn.Pid -> it.pid < 0
            TaskColumn.Cpu -> it.cpu < 0
            TaskColumn.Ram -> it.ram < 0
        }
    }.then(if (descending) byValue.reversed() else byValue).thenBy { it.key }
    fun sorted(current: List<TaskRow>, frozen: List<TaskRow>): List<TaskRow> {
        if (current === frozen) return current.sortedWith(comparator)
        val indices = frozen.sortedWith(comparator).mapIndexed { i, row -> row.key to i }.toMap()
        return current.sortedWith(compareBy<TaskRow> { indices[it.key] ?: Int.MAX_VALUE }.thenBy { it.key })
    }
    return buildList {
        for (app in sorted(apps, order)) {
            if (!app.visibleIn(filter)) continue
            add(app to app)
            if (app.key in expanded) {
                val original = order.firstOrNull { it.key == app.key }
                for (child in sorted(app.children, original?.children.orEmpty())) add(app to child)
            }
        }
    }
}
