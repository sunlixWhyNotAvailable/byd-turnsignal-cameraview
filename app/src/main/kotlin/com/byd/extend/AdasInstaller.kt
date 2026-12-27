package com.byd.extend

import android.content.Context
import android.os.Parcel
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID

internal data class AdasUi(
    val installed: AdasIdentity? = null,
    val action: AdasAction? = null,
    val step: AdasStep = AdasStep.Idle,
    val problem: AdasProblem = AdasProblem.None,
    val backup: Boolean = false, val pending: Boolean = false, val progress: Float = 0f,
    val checking: Boolean = false, val cachedDigest: String? = null, val cancelling: Boolean = false,
    val target: AdasManifest? = null
) {
    val busy get() = step !in listOf(AdasStep.Idle, AdasStep.Done, AdasStep.Error, AdasStep.Cancelled)
    val ready get() = installed?.compatible == true && !busy && !pending
    // A registration for another user can disappear without changing the local package token.
    val retryInspection get() = problem == AdasProblem.Adb || problem == AdasProblem.Changed ||
        (problem == AdasProblem.Protected && installed != null && !installed.protected && installed.kind != AdasKind.Unknown)
}

/** Application-owned observation. DownloadManager owns the transfer, the guard owns replacement. */
internal object AdasInstaller {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val ui = MutableStateFlow(AdasUi())
    val state = ui.asStateFlow()

    // Serialized by submit. A protected package can stop at inspection without a helper action.
    private var lastReported: AdasIdentity? = null
    private fun readInstalled(context: Context): AdasIdentity {
        val current = AdasPackage.installed(context.packageManager)
        if (current != lastReported) {
            CameraHelperService.logAdasFields(context, *current.inspectionFields())
            lastReported = current
        }
        return current
    }

    fun refresh(context: Context, retry: Boolean = false) = submit(context, null, retry)
    fun cancelDownload(context: Context) = AdasDownload(context.applicationContext, ui).cancel()

    @JvmStatic fun shutdown(context: Context) {
        val transfer = AdasDownload(context.applicationContext, ui)
        if (transfer.cancelOnShutdown()) {
            // The observer may be gone. Only its serialized owner may clear the receipt.
            scope.launch { lock.withLock { transfer.consumeCancellation() } }
        }
    }

    @JvmStatic fun downloadCompleted(context: Context, id: Long) {
        if (AdasDownload(context, ui).ownsCompletion(id) && !GuardRecovery.isUserShutdownActive(context))
            refresh(context)
    }
    @JvmStatic fun attached(context: Context) {
        if (context.getSharedPreferences(AdasDownload.PREFS, 0).contains("action") || state.value.installed != null)
            refresh(context)
    }

    suspend fun checkRelease(context: Context): AdasManifest? = withContext(Dispatchers.IO) {
        try {
            AdasManifest.fetch(context.packageManager).also {
                CameraHelperService.logAdas(context, "manifest_verified", "revision=${it.revision} bytes=${it.bytes}")
            }
        } catch (error: Exception) {
            CameraHelperService.logAdas(context, "manifest_failed", error.stackTraceToString())
            null
        }
    }

    fun start(context: Context, action: AdasAction, target: AdasManifest? = null,
              expected: AdasIdentity? = state.value.installed) =
        submit(context, action, target = target, expected = expected)

    private fun submit(context: Context, requested: AdasAction?, retry: Boolean = false, target: AdasManifest? = null,
                       expected: AdasIdentity? = state.value.installed) {
        if (!lock.tryLock()) return
        val app = context.applicationContext
        ui.value = state.value.copy(checking = true)
        scope.launch {
            try {
                run(app, requested, expected, retry, target)
            } catch (error: Exception) {
                val old = state.value
                val problem = when {
                    error is AdasFailure -> error.problem
                    old.step == AdasStep.Download -> AdasProblem.Download
                    old.step == AdasStep.Verify -> AdasProblem.Verification
                    else -> AdasProblem.Install
                }
                val actual = try { if (AdasPackage.supported()) readInstalled(app)
                    else AdasIdentity(AdasKind.Unknown) }
                    catch (secondary: Exception) { error.addSuppressed(secondary); AdasIdentity(AdasKind.Unknown) }
                val stage = if (old.step == AdasStep.Error) "error_$problem" else "error_${old.step}_$problem"
                CameraHelperService.logAdas(app, stage, error.stackTraceToString())
                ui.value = old.copy(installed = actual, step = AdasStep.Error, problem = problem, cancelling = false)
            } finally {
                ui.value = state.value.copy(checking = false)
                lock.unlock()
            }
        }
    }

    internal fun nextAction(pending: Boolean, actual: AdasIdentity, inspected: AdasIdentity,
                            requested: AdasAction?, saved: AdasAction?): AdasAction? {
        if (requested == AdasAction.Uninstall) {
            if (pending || saved != null)
                throw AdasFailure(AdasProblem.Interrupted, "Another ADAS operation precedes uninstall")
            if (actual != inspected || !inspected.allows(AdasAction.Uninstall, false))
                throw AdasFailure(AdasProblem.Changed, "ADAS uninstall target changed during inspection")
        }
        if (saved == AdasAction.Uninstall)
            throw AdasFailure(AdasProblem.Interrupted, "Refusing to replay ADAS uninstall")
        if (!pending) return saved ?: requested
        if (inspected != actual)
            throw AdasFailure(AdasProblem.Changed, "ADAS changed during pending operation inspection")
        if (inspected.kind == AdasKind.Unknown)
            throw AdasFailure(AdasProblem.Unknown, "Cannot reconcile ADAS: ${inspected.blockReason}")
        if (inspected.protected)
            throw AdasFailure(AdasProblem.Protected, "Cannot reconcile ADAS: ${inspected.blockReason}")
        if (requested != AdasAction.Recover && saved == null && !inspected.compatible)
            throw AdasFailure(AdasProblem.Interrupted, "Pending ADAS transaction requires recovery")
        return AdasAction.Recover
    }

    private suspend fun run(context: Context, requested: AdasAction?, expected: AdasIdentity?, retry: Boolean,
                            confirmed: AdasManifest?) {
        val prefs = context.getSharedPreferences(AdasDownload.PREFS, 0)
        val transfer = AdasDownload(context, ui)
        val pm = context.packageManager
        if (!AdasPackage.supported()) throw AdasFailure(AdasProblem.Unsupported, "ADAS requires SDK 32+ ARM64")
        val actual = readInstalled(context)
        val previous = state.value
        val saved = prefs.getString("action", null)?.let(AdasAction::valueOf)
        if (requested != null && actual != expected)
            throw AdasFailure(AdasProblem.Changed, "ADAS target changed since confirmation")
        if (actual != previous.installed) ui.value = AdasUi(actual, checking = true)
        if (transfer.consumeCancellation()) return
        val prior = transact(AdasRequest.Status)
        val active = if (prior.busy) waitFor(prior) else prior
        val result = call(AdasRequest.Inspect)
        val inspected = readInstalled(context)
        ui.value = state.value.copy(backup = result.backup, pending = result.pending, cachedDigest = transfer.cachedDigest,
            installed = inspected)
        val handedOff = prefs.getString("apply", null)
        if (handedOff != null && !result.pending) {
            // The guard may have completed while the app was gone. Never send Apply twice.
            if (active.id != handedOff || active.problem != AdasProblem.None) {
                transfer.forgetAction()
                if (active.id == handedOff) failed(active)
                throw AdasFailure(AdasProblem.Interrupted, "Guard lost ADAS receipt $handedOff")
            }
            transfer.finish(saved, inspected)
            ui.value = state.value.copy(step = AdasStep.Done, action = saved, problem = AdasProblem.None, cachedDigest = transfer.cachedDigest)
            return
        }
        val action = nextAction(result.pending, actual, inspected, requested, saved)
        if (action == null || action == AdasAction.Recover && !result.pending) {
            // Reopening the screen must not erase a result delivered in the background.
            if (retry || state.value.busy)
                ui.value = state.value.copy(step = AdasStep.Idle, problem = AdasProblem.None, action = null)
            return
        }
        ui.value = state.value.copy(action = action, step = AdasStep.Preflight, problem = AdasProblem.None,
            progress = 0f, checking = false, target = null)
        val token = actual.token
        var sent = false
        try {
            if (action != AdasAction.Recover && saved != null && prefs.getString("token", null) != token)
                throw AdasFailure(AdasProblem.Changed, "Interrupted download has a different installed target")
            val target = when {
                !action.needsRelease -> null
                saved != null -> transfer.resumeTarget()
                else -> requireNotNull(confirmed) { "No confirmed ADAS release" }
            }
            if (target != null && !actual.allows(action, result.backup, target))
                throw AdasFailure(AdasProblem.Changed, "Refused $action to r${target.revision} for $actual")
            ui.value = state.value.copy(target = target)
            authorize(context)
            // Apply performs the same package/space checks without reserving another download.
            if (action == AdasAction.Restore || action == AdasAction.Uninstall || (target != null && !transfer.active(target)))
                call(AdasRequest.Prepare, action, token, target = target)
            val file = if (target != null) {
                val apk = transfer.acquire(action, token, target) ?: return
                if (!target.matches(AdasPackage.archive(pm, apk)))
                    throw AdasFailure(AdasProblem.Verification, "Unexpected ADAS archive identity")
                authorize(context)
                apk
            } else null
            val id = UUID.randomUUID().toString()
            val request = if (action == AdasAction.Recover) AdasRequest.Recover else AdasRequest.Apply
            file?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }.use { fd ->
                check(prefs.edit().putString("action", action.name).putString("apply", id).commit())
                sent = true
                val outcome = call(request, action, token, fd, id, target)
                val installed = readInstalled(context)
                transfer.finish(action, installed)
                ui.value = AdasUi(installed, action, AdasStep.Done, backup = outcome.backup, cachedDigest = transfer.cachedDigest)
            }
        } catch (error: Exception) {
            // Keep the receipt if Apply may still be running. A known refusal consumes
            // the request only, never a verified APK or an interrupted replacement.
            if (!state.value.pending && (!sent || state.value.step == AdasStep.Error)) transfer.forgetAction()
            throw error
        }
    }

    private fun authorize(context: Context) {
        if (GuardRecovery.isUserShutdownActive(context)) throw AdasFailure(AdasProblem.Adb, "Extend was shut down")
        val check = LocalAdbClient.executeAuthorized(context, "echo BYD_EXTEND_ADB_CHECK") { event, details ->
            CameraHelperService.logAdas(context, event, details.contentToString())
        }
        if (!check.ok || check.output.trim() != "BYD_EXTEND_ADB_CHECK")
            throw AdasFailure(AdasProblem.Adb, "ADAS authorization failed: ${check.exitCode} ${check.error}", check.cause)
    }

    private fun failed(result: AdasReport): Nothing =
        throw AdasFailure(result.problem, "ADAS helper failed, reference=${result.id}")

    private suspend fun call(request: AdasRequest, action: AdasAction = AdasAction.Install, token: String = "",
                             fd: ParcelFileDescriptor? = null, id: String = UUID.randomUUID().toString(),
                             target: AdasManifest? = null): AdasReport {
        val response = transact(request, id, action, token, fd, target)
        if (response.id != id) throw AdasFailure(AdasProblem.Changed, "ADAS guard busy: ${response.id}")
        val result = waitFor(response, request != AdasRequest.Inspect)
        if (result.problem != AdasProblem.None) failed(result)
        return result
    }

    private suspend fun waitFor(response: AdasReport, publish: Boolean = true): AdasReport {
        var report = response
        while (report.busy) {
            if (publish) ui.value = state.value.copy(step = report.step)
            delay(if (publish) 250L else 80L)
            report = transact(AdasRequest.Status)
            if (report.id != response.id) throw AdasFailure(AdasProblem.Interrupted, "Lost ADAS operation ${response.id}")
        }
        if (publish) ui.value = state.value.copy(backup = report.backup, pending = report.pending,
            step = if (report.step == AdasStep.Error) AdasStep.Error else state.value.step)
        return report
    }

    private fun transact(request: AdasRequest, id: String = "", action: AdasAction = AdasAction.Install,
                         token: String = "", fd: ParcelFileDescriptor? = null, target: AdasManifest? = null): AdasReport {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            val guard = TurnSignalController.probeGuard()
            if (!guard.healthy()) throw IOException("ADAS guard: ${guard.error}")
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR)
            data.writeString(request.name)
            if (request != AdasRequest.Status) {
                data.writeString(id)
                data.writeString(action.name)
                data.writeString(token)
                fd?.writeToParcel(data, 0)
                if (request.needsManifest(action)) data.writeString(requireNotNull(target).document)
            }
            if (!guard.binder.transact(TurnSignalShellProtocol.TX_ADAS_PACKAGE, data, reply, 0))
                throw IOException("ADAS transaction rejected")
            return AdasReport.read(reply)
        } catch (error: Exception) { throw AdasFailure(AdasProblem.Adb, "ADAS helper $request ref=$id", error) }
        finally { reply.recycle(); data.recycle() }
    }
}
