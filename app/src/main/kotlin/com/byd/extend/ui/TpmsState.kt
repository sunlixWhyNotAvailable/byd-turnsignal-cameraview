package com.byd.extend.ui

import android.util.AtomicFile
import com.byd.extend.R
import com.byd.extend.TpmsClient.Problem
import com.byd.extend.TpmsData
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

// Sensor ID registration and seasonal sets inspired by BYDMate (https://github.com/AndyShaman/BYDMate).
// Lists are ordered front left, front right, rear left, rear right.
internal data class WheelSet(val key: Long, val name: String, val ids: List<String>) {
    fun title(s: UiStrings) = name.ifEmpty {
        s.resource(if (key == 0L) R.string.tpms_summer else R.string.tpms_winter)
    }
}


internal enum class Operation(val label: Int, val hint: Int) {
    Apply(R.string.tpms_apply, R.string.tpms_apply_hint),
    Install(R.string.tpms_apply_set, R.string.tpms_set_hint),
    Restore(R.string.tpms_restore, R.string.tpms_restore_hint),
    Recover(R.string.tpms_restore, R.string.tpms_recovery_hint)
}

// All lists are snapshots. Editing a saved set must never change the restore point.
internal data class SensorIds(
    val car: List<String>,
    val baseline: List<String> = car,
    val draft: List<String> = car
) {
    val pending get() = draft != car
    val canRestore get() = pending || car != baseline

    fun swap(from: Int, to: Int) = copy(draft = draft.toMutableList().apply {
        set(from, draft[to])
        set(to, draft[from])
    })

    fun edit(index: Int, value: String) = copy(draft = draft.toMutableList().apply { set(index, value) })

    fun exchangeTarget(index: Int, value: String): Int? =
        draft.indices.singleOrNull { it != index && draft[it] == value }

    // Compare with the last vehicle read, even after several swaps. A new ID has no prior position.
    fun movements(): Map<Int, Int> = buildMap {
        // An interrupted write may leave duplicate IDs in a read-only snapshot.
        if (!pending) return@buildMap
        car.forEachIndexed { from, id ->
            val to = draft.indexOf(id)
            if (to >= 0 && to != from) put(from, to)
        }
    }

    fun applyDraft() = copy(car = draft)
    fun restore() = SensorIds(baseline)
}

/** Time is measured from the start of the request, including any delay getting a reply. */
internal data class TpmsCheck(val problem: Problem?, val startedMs: Long) {
    fun current(nowMs: Long): Problem? =
        if (nowMs - startedMs in 0L until VALID_MS) problem else Problem.TELEMETRY_UNAVAILABLE

    companion object {
        const val INTERVAL_MS = 500L
        const val VALID_MS = 2 * INTERVAL_MS
    }
}

internal sealed interface Sheet {
    data object AcceptCurrent : Sheet
    data class View(val set: WheelSet) : Sheet
    data class Edit(val set: WheelSet?) : Sheet
    data class Remove(val set: WheelSet) : Sheet
    data class Copy(val set: WheelSet) : Sheet
    data class Wheel(val index: Int) : Sheet
    data class Write(val operation: Operation, val result: SensorIds, val setName: String? = null) : Sheet
}


internal data class PendingChange(
    val before: List<String>,
    val target: List<String>,
    val install: Boolean,
    val recovering: Boolean = false
) {
    val expectedIds get() = if (recovering) before else target
}

internal data class TpmsLocal(
    val sets: List<WheelSet> = listOf(WheelSet(0, "", emptyList()), WheelSet(1, "", emptyList())),
    val block: String = "",
    val baseline: List<String> = emptyList(),
    val pending: PendingChange? = null
) {
    fun prepare(actual: List<String>, action: Sheet.Write): TpmsLocal {
        val target = TpmsData.positions(action.result.car, false)
        require(TpmsData.supportedIdentity(block) && baseline.size == 4)
        if (action.operation == Operation.Recover) {
            require(pending != null && target == pending.before && TpmsData.partial(target, pending.target, actual))
            return copy(pending = pending.copy(recovering = true))
        }
        require(pending == null)
        if (actual == target && action.operation == Operation.Install) return copy(baseline = target)
        return copy(pending = PendingChange(TpmsData.positions(actual, false), target, action.operation == Operation.Install))
    }

    fun conflict(identity: String, ids: List<String>): Boolean = pending != null &&
        identity == block && TpmsData.supportedIdentity(identity) && ids.size == 4 &&
        ids.distinct().size == 4 && ids != pending.before && ids != pending.target &&
        !TpmsData.partial(pending.before, pending.target, ids)

    fun acceptCurrent(identity: String, displayed: List<String>, confirmed: List<String>): TpmsLocal {
        require(displayed == confirmed && conflict(identity, confirmed))
        return copy(baseline = TpmsData.positions(confirmed, false), pending = null)
    }

    /** A verified read is the only way a pending operation can complete. Never infer success from ACK. */
    fun reconcile(identity: String, actual: List<String>): TpmsLocal {
        if (!TpmsData.supportedIdentity(identity)) return this
        if (pending != null) {
            if (identity != block) return this
            return when (actual) {
                pending.target -> copy(pending = null, baseline = if (pending.install && !pending.recovering) actual else baseline)
                pending.before -> copy(pending = null)
                else -> this
            }
        }
        if (block == identity && baseline.isNotEmpty()) return this
        return copy(block = identity, baseline = TpmsData.positions(actual, false))
    }

    fun encode(): String {
        val json = JSONObject().put("block", block).put("baseline", JSONArray(baseline))
        val rows = JSONArray()
        for (set in sets) rows.put(JSONObject().put("key", set.key).put("name", set.name).put("ids", JSONArray(set.ids)))
        json.put("sets", rows)
        pending?.let {
            json.put("pending", JSONObject().put("before", JSONArray(it.before))
                .put("target", JSONArray(it.target)).put("install", it.install).put("recovering", it.recovering))
        }
        return json.toString()
    }

    companion object {
        fun decode(raw: String): TpmsLocal {
            val json = JSONObject(raw)
            fun JSONArray.ids(empty: Boolean = false): List<String> =
                if (empty && length() == 0) emptyList()
                else TpmsData.positions(List(length()) { getString(it) }, false)
            val rows = json.getJSONArray("sets")
            val sets = List(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                WheelSet(row.getLong("key"), row.getString("name"), row.getJSONArray("ids").ids(true))
            }
            require(sets.distinctBy { it.key }.size == sets.size)
            val block = json.getString("block")
            val baseline = json.getJSONArray("baseline").ids(true)
            val pending = if (!json.has("pending")) null else json.getJSONObject("pending").let {
                PendingChange(it.getJSONArray("before").ids(), it.getJSONArray("target").ids(),
                    it.getBoolean("install"), it.optBoolean("recovering", false))
            }
            require(if (block.isEmpty()) baseline.isEmpty() && pending == null
                    else TpmsData.supportedIdentity(block) && baseline.isNotEmpty())
            return TpmsLocal(sets, block, baseline, pending)
        }
    }
}

/** Private to this installation. No settings, compatibility, or log exporter reads this file. */
internal class TpmsStore(root: File) {
    private val file = AtomicFile(File(root, "tpms.json"))

    fun load(): TpmsLocal {
        val bytes = try {
            file.readFully()
        } catch (missing: java.io.FileNotFoundException) {
            if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) throw missing
            return TpmsLocal()
        }
        return TpmsLocal.decode(bytes.toString(Charsets.UTF_8))
    }

    fun save(data: TpmsLocal) {
        val encoded = data.encode().toByteArray()
        val output = file.startWrite()
        try {
            output.write(encoded)
            output.fd.sync()
        } catch (failure: IOException) {
            file.failWrite(output)
            throw failure
        }
        file.finishWrite(output)
        if (!encoded.contentEquals(file.readFully())) throw IOException("TPMS store verification failed")
    }
}
