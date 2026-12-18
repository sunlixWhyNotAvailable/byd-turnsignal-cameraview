package com.byd.extend.ui

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.*
import com.byd.extend.R
import com.byd.extend.TpmsClient
import com.byd.extend.TpmsClient.Phase
import com.byd.extend.TpmsClient.Problem
import com.byd.extend.TpmsData
import com.byd.extend.remote.CameraViewingDiagnostics
import java.io.IOException
import kotlinx.coroutines.*

/** One owner for all tabs and activity recreations. Only an outstanding job polls its status. */
internal class TpmsController private constructor(private val context: Context) {
    private val store = TpmsStore(context.noBackupFilesDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var local by mutableStateOf(TpmsLocal())
    private var loaded by mutableStateOf(false)
    private var block by mutableStateOf("")
    private var cleanRead by mutableStateOf(false)
    var sensors by mutableStateOf(SensorIds(emptyList()))
        private set
    var sheet by mutableStateOf<Sheet?>(null)
        private set
    var error by mutableStateOf<Int?>(null)
        private set
    var message by mutableStateOf<Int?>(null)
        private set
    var phase by mutableStateOf<Int?>(null)
        private set
    var slot by mutableIntStateOf(-1)
        private set
    val busy get() = phase != null
    val sets get() = local.sets
    val car get() = sensors.car
    val pending get() = local.pending
    val hasSnapshot get() = block.isNotEmpty() && car.size == 4
    val pendingTarget get() = if (hasSnapshot && block == local.block) pending?.expectedIds else null
    val canManage get() = loaded && !busy
    val canAcceptCurrent get() = canManage && cleanRead && local.conflict(block, car)
    val canCopy get() = hasSnapshot && car.distinct().size == 4 && pending == null
    val canChange get() = canManage && canCopy && TpmsData.supportedIdentity(block) && block == local.block
    val canRecover get() = canManage && block == local.block && error != R.string.tpms_changed &&
        pending?.let { TpmsData.partial(it.before, it.target, car) } == true

    fun open(action: Sheet) {
        if (canManage) sheet = action
    }

    fun close() { if (!busy) sheet = null }

    fun stage(next: SensorIds) {
        if (!canChange || next.car != car || next.baseline != sensors.baseline) return
        sensors = next
        message = null
        error = null
    }

    fun restore() {
        if (canRecover) open(Sheet.Write(Operation.Recover, SensorIds(requireNotNull(pending).before)))
        else if (canChange && sensors.canRestore) {
            if (car == sensors.baseline) stage(sensors.restore())
            else open(Sheet.Write(Operation.Restore, sensors.restore()))
        }
    }

    fun save(set: WheelSet) {
        val updated = if (sets.any { it.key == set.key }) sets.map { if (it.key == set.key) set else it }
            else sets + set
        editSets(updated, R.string.tpms_saved)
    }

    fun delete(set: WheelSet) = editSets(sets - set, R.string.tpms_deleted)

    private fun editSets(next: List<WheelSet>, status: Int) {
        if (!canManage) return
        launch(R.string.tpms_saving) {
            persist(local.copy(sets = next))
            sheet = null
            message = status
            if (error == R.string.tpms_save_error) error = null
        }
    }

    fun refresh() {
        if (busy || sheet != null) return
        launch(R.string.tpms_reading) {
            if (!loaded) {
                try {
                    local = withContext(Dispatchers.IO) { store.load() }
                    loaded = true
                } catch (failure: Exception) {
                    error = R.string.tpms_local_error
                    throw failure
                }
            }
            receive(query(null, reconnect = pending != null), null)
        }
    }

    suspend fun checkVehicle(): Problem = try {
        withContext(Dispatchers.IO) {
            val client = TpmsClient(context)
            val started = SystemClock.elapsedRealtime()
            var result = client.checkVehicle()
            while (result.phase == Phase.CHECKING) {
                if (SystemClock.elapsedRealtime() - started >= TpmsCheck.VALID_MS)
                    throw IOException("TPMS vehicle check exceeded freshness window, ref=" + client.reference)
                delay(40)
                result = client.status()
            }
            if (result.phase != Phase.DONE || result.problem == Problem.INTERRUPTED)
                throw IOException("TPMS vehicle check ${result.phase} ${result.problem}, ref=" + client.reference)
            result.problem
        }
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        report("check_vehicle", failure)
        Problem.TELEMETRY_UNAVAILABLE
    }

    fun acceptCurrent() {
        if (sheet != Sheet.AcceptCurrent || !canAcceptCurrent) return
        sheet = null
        cleanRead = false
        launch(R.string.tpms_reading) {
            val result = query(null)
            if (result.problem != Problem.NONE || result.block != block || result.ids != car) {
                block = ""
                error = if (result.problem == Problem.NONE) R.string.tpms_changed else R.string.tpms_read_error
                return@launch
            }
            persist(local.acceptCurrent(result.block, car, result.ids))
            sensors = SensorIds(local.baseline)
            message = R.string.tpms_saved
        }
    }

    fun confirm(write: Sheet.Write, check: TpmsCheck) {
        val recovering = write.operation == Operation.Recover
        if (sheet !== write || check.current(SystemClock.elapsedRealtime()) != Problem.NONE ||
            !(if (recovering) canRecover else canChange)) return
        launch(R.string.tpms_saving) {
            if (car == write.result.car) {
                // Installing an already matching set changes only the local restore point.
                sheet = null
                val check = query(null)
                if (check.problem != Problem.NONE || check.block != block || check.ids != car) {
                    receive(check, null)
                    if (error == null) error = R.string.tpms_changed
                    message = null
                    return@launch
                }
            }
            val next = local.prepare(car, write)
            // No Binder write before the app has durably recorded the exact pre-change state.
            persist(next)
            sheet = null
            if (car == write.result.car) {
                sensors = SensorIds(car, local.baseline)
                message = R.string.tpms_written
                return@launch
            }
            val response = try {
                query(write)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                report("contact_change", failure)
                null
            }
            if (response == null || response.problem == Problem.INTERRUPTED ||
                response.writeAttempted && response.ids.size != 4) {
                // A lost acknowledgement can follow a completed write. Only a fresh read may resolve it.
                phase = R.string.tpms_verifying
                receive(query(null, reconnect = true), write)
            } else {
                if (!recovering && !response.writeAttempted) persist(local.copy(pending = null))
                receive(response, write)
            }
        }
    }

    private fun launch(initial: Int, body: suspend () -> Unit) {
        phase = initial
        slot = -1
        message = null
        if (initial == R.string.tpms_reading || sheet is Sheet.Write) error = null
        scope.launch {
            try {
                body()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                report("operation phase=$phase", failure)
                if (error == null) error = if (pending != null) R.string.tpms_unconfirmed else R.string.tpms_helper_error
                if (error != R.string.tpms_save_error) block = ""
            } finally {
                phase = null
                slot = -1
            }
        }
    }

    private suspend fun persist(next: TpmsLocal) {
        try {
            withContext(Dispatchers.IO) { store.save(next) }
            local = next
        } catch (failure: Exception) {
            // A failed verification may follow an atomic rename. Reload before acting on a stale journal.
            if (next.pending != local.pending || next.baseline != local.baseline) {
                loaded = false
                block = ""
                sheet = null
            }
            error = R.string.tpms_save_error
            throw failure
        }
    }

    private suspend fun query(change: Sheet.Write?, reconnect: Boolean = false): TpmsClient.Result {
        val before = car
        val ecu = block
        val previous = pending
        val started = SystemClock.elapsedRealtime()
        var delayMs = 500L
        while (true) {
            val client = try {
                withContext(Dispatchers.IO) { TpmsClient(context) }
            } catch (failure: Exception) {
                if (failure is CancellationException || !reconnect || SystemClock.elapsedRealtime() - started > 30000) throw failure
                report("reconnect", failure)
                delay(delayMs)
                delayMs = (delayMs * 2).coerceAtMost(5000L)
                continue
            }
            var result = withContext(Dispatchers.IO) {
                when (change?.operation) {
                    null -> client.read()
                    Operation.Restore -> client.restore(ecu, before, change.result.car, null)
                    Operation.Recover -> client.restore(ecu, before, change.result.car, requireNotNull(previous).target)
                    else -> client.write(ecu, before, change.result.car)
                }
            }
            while (result.phase != Phase.DONE && result.phase != Phase.BUSY) {
                phase = when (result.phase) {
                    Phase.READING -> R.string.tpms_reading
                    Phase.WRITING -> R.string.tpms_writing
                    Phase.VERIFYING -> R.string.tpms_verifying
                    else -> R.string.tpms_checking
                }
                slot = result.slot
                delay(350)
                result = withContext(Dispatchers.IO) { client.status() }
                if (result.phase != Phase.DONE && SystemClock.elapsedRealtime() - started > 80000)
                    throw IOException("TPMS status deadline exceeded, ref=" + client.reference)
            }
            if (result.phase == Phase.DONE) return result
            if (change != null || SystemClock.elapsedRealtime() - started > 80000)
                throw IOException("TPMS session busy, ref=" + client.reference)
            // Reopening the app while the previous helper job finishes.
            delay(500)
        }
    }

    private suspend fun receive(result: TpmsClient.Result, write: Sheet.Write?) {
        cleanRead = write == null && result.problem == Problem.NONE
        val actual = result.ids.toList()
        val issue = when (result.problem) {
            Problem.NONE -> null
            Problem.UNSUPPORTED -> R.string.tpms_unsupported
            Problem.STATIONARY -> R.string.tpms_stationary
            Problem.TELEMETRY_UNAVAILABLE -> R.string.tpms_telemetry_unavailable
            Problem.CHANGED -> R.string.tpms_changed
            Problem.COOLDOWN -> R.string.tpms_cooldown
            Problem.DIAGNOSTICS -> R.string.tpms_diagnostics
            Problem.READ_FAILED -> R.string.tpms_read_error
            Problem.CLEANUP -> R.string.tpms_cleanup
            Problem.WRITE_FAILED -> R.string.tpms_write_error
            else -> R.string.tpms_unconfirmed
        }
        if (actual.size != 4) {
            error = issue ?: R.string.tpms_read_error
            block = ""
            return
        }
        val previous = sensors
        val identity = result.block
        val sameBlock = identity == local.block
        val duplicate = actual.distinct().size != 4
        val next = if (duplicate) local else local.reconcile(identity, actual)
        block = ""
        if (next != local) persist(next)
        val baseline = if (identity == local.block) local.baseline else actual
        val keepDraft = previous.pending && actual == previous.car && pending == null &&
            sameBlock && actual != write?.result?.car
        sensors = SensorIds(actual, baseline, if (keepDraft) previous.draft else actual)
        block = identity
        val vehicleCheckFailed = result.problem == Problem.STATIONARY || result.problem == Problem.TELEMETRY_UNAVAILABLE
        error = when {
            !TpmsData.supportedIdentity(identity) -> R.string.tpms_unsupported
            issue != null && result.problem != Problem.UNCONFIRMED && !vehicleCheckFailed -> issue
            canReconcilePartial(identity, actual) -> R.string.tpms_partial
            vehicleCheckFailed -> issue
            pending != null || duplicate -> R.string.tpms_unconfirmed
            issue != null -> issue
            write != null && actual != write.result.car -> R.string.tpms_write_error
            previous.pending && write == null && actual != previous.car -> R.string.tpms_changed
            else -> null
        }
        message = when {
            error != null -> null
            write == null -> R.string.tpms_read
            write.operation == Operation.Restore || write.operation == Operation.Recover -> R.string.tpms_restored
            else -> R.string.tpms_written
        }
    }

    private fun canReconcilePartial(identity: String, actual: List<String>) =
        identity == local.block && pending?.let { TpmsData.partial(it.before, it.target, actual) } == true

    private fun report(operation: String, failure: Exception) {
        val detail = if (failure is org.json.JSONException) CameraViewingDiagnostics.describePrivateDocument(failure)
                     else CameraViewingDiagnostics.describe(failure)
        Log.e("Tpms", "$operation " + detail.replace(Regex("(?i)[0-9a-f]{8,}"), "[redacted]"))
    }

    companion object {
        @Volatile private var instance: TpmsController? = null

        fun get(context: Context): TpmsController = instance ?: synchronized(this) {
            instance ?: TpmsController(context.applicationContext).also { instance = it }
        }
    }
}
