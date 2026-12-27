package com.byd.extend

import android.os.Parcel
import com.byd.extend.ui.TaskApp
import com.byd.extend.ui.TaskColumn
import com.byd.extend.ui.taskGroups
import com.byd.extend.ui.taskRows
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class TaskManagerTest {
    private val extend = TaskApp(10119, "com.byd.extend", "BYD Extend", false)

    @Test fun formatsBothRowsWithoutChangingNumericMetrics() {
        val row = com.byd.extend.ui.TaskRow("a", "A", 2, 19, 1536, false, true)
        val group = row.copy(children = listOf(row.copy(cpu = -1, ram = -1)))
        val formatted = group.formatted(java.util.Locale.GERMANY, "MB")
        assertEquals("1,9%", formatted.cpuText)
        assertEquals("2 MB", formatted.ramText)
        assertEquals("—", formatted.children.single().cpuText)
        assertEquals("—", formatted.children.single().ramText)
        assertEquals("1.9%", formatted.formatted(java.util.Locale.US, "MB").cpuText)
        assertEquals(1536, formatted.ram)
        assertEquals(19, formatted.cpu)
    }

    @Test fun normalizesCountersAcrossAllCoresAndRejectsReusedPids() {
        // Consecutive eight-core SL06 samples. Idle includes iowait.
        val start = CpuTicks(143938107, 55072227 + 88794L)
        val end = CpuTicks(143962544, 55085733 + 88933L)
        assertEquals(442, end.busySince(start))
        assertEquals(NO_READING, start.busySince(null))
        assertEquals(125, CpuTicks.share(100, 800))
        val helper = ProcessTicks(18243668, 283)
        val later = ProcessTicks(18243668, 342)
        assertEquals(2, later.shareSince(helper, end.total - start.total))
        assertEquals(NO_READING, later.shareSince(helper.copy(start = 18243669), end.total - start.total))
    }

    @Test fun groupsOnlyExtendProcessesFromTheSameSl06Snapshot() {
        val processes = sl06Processes()
        val groups = taskGroups(processes, extend) { emptyList() }
        val app = groups.single { it.own }
        assertEquals(463625, app.ram)
        assertEquals(6750, groups.single { !it.own }.pid)
        val expanded = listOf(app.key)
        val rows = taskRows(groups, groups, 1, TaskColumn.Ram, true, expanded)
        assertEquals(listOf(9101, 9309, 9287, 9277, 9295), rows.drop(1).map { it.second.pid })
        val next = taskGroups(processes.drop(1) + processes.first().copy(ram = NO_READING), extend) { emptyList() }
        assertEquals(NO_READING, next.single { it.own }.ram)
        assertEquals(rows.map { it.second.pid },
            taskRows(next, groups, 1, TaskColumn.Ram, true, expanded).map { it.second.pid })
        assertEquals(6750, taskRows(next, next, 2, TaskColumn.Cpu, false, expanded).single().second.pid)
    }

    @Test fun keepsOneMinuteWithoutFillingDisabledIntervalsOrSleep() {
        val history = TaskHistory()
        val visible = TaskMode.select(true, true)
        val background = TaskMode.select(false, true)
        assertEquals(2000L, visible.intervalMs)
        assertEquals(5000L, background.intervalMs)
        assertEquals(TaskMode.Stopped, TaskMode.select(false, false))
        assertEquals(visible, TaskMode.select(true, false))
        for (t in 0L..90000L step background.intervalMs) history.add(t, t, 442, 10724240, NO_READING)
        assertEquals((30000L..90000L step 5000L).toList(), history.snapshot().map { it.time })
        history.interrupt()
        history.add(100000, 100000, 442, 10724240, NO_READING)
        history.add(102000, 102000, 442, 10724240, NO_READING)
        history.add(120000, 104000, 442, 10724240, NO_READING)
        assertEquals(listOf(true, false, true), history.snapshot().takeLast(3).map { it.startsLine })
        assertEquals(NO_READING, history.snapshot().last().cpu)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class TaskParcelTest {
    @Test fun preservesProcessIdentityAndMissingReadingsInParcel() {
        val snapshot = TaskSnapshot(8, 11501492, listOf(TaskPoint(182486142, NO_READING, 10724240,
            NO_READING, true)), sl06Processes())
        val receiver = TaskReceiver()
        val parcel = Parcel.obtain()
        try {
            assertEquals(snapshot.processes.size, snapshot.writeChunk(parcel, 0))
            parcel.setDataPosition(0)
            receiver.acceptChunk(parcel)
            assertEquals(0, parcel.dataAvail())
            assertEquals(snapshot, receiver.snapshots.tryReceive().getOrThrow())
        } finally {
            parcel.recycle()
        }
    }
}

private fun sl06Processes() = listOf(
    TaskProcess(9101, 10119, 18243486, "com.byd.extend", null, NO_READING, 177619),
    TaskProcess(9277, 2000, 18243658, "bydextend_avas_keepalive", null, NO_READING, 47525),
    TaskProcess(9287, 2000, 18243668, "bydextend_helper", null, NO_READING, 58147),
    TaskProcess(9295, 2000, 18243671, "bydextend_viewing", null, NO_READING, 42754),
    TaskProcess(9309, 2000, 18243688, "bydextend_motion", null, NO_READING, 137580),
    TaskProcess(6750, 2000, 3673, "bydmate_helper", null, NO_READING, NO_READING)
)
