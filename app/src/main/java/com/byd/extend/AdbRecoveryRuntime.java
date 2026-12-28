package com.byd.extend;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;

import java.io.IOException;
import java.util.EnumSet;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/** Service-owned, event-driven ADB recovery owner. Construction performs no blocking I/O. */
public final class AdbRecoveryRuntime implements AutoCloseable {
    public enum Reason { START, RECONFIGURE, BOOT, WAKE, NETWORK_CHANGE, MANUAL, ADB_FAILURE }

    public interface SnapshotListener {
        void onAdbRecoverySnapshot(AdbRecoverySnapshot snapshot);
    }

    public interface LogSink {
        void log(String event, Object... fields);
    }

    private static final String SETTINGS_PREFS = "settings";
    private static final String RECOVERY_ENABLED = "adb_recovery_enabled";
    private static final String STATE_PREFS = "adb_recovery_runtime";
    private static final String CYCLE_ID = "cycle_id";
    private static final String CYCLE_ACTIVE = "cycle_active";
    private static final String HINT_SUPPRESSED = "hint_suppressed";
    private static final String TLS_OWNED = "tls_owned";
    private static final String BOOT_COUNT = "boot_count";
    private static final String LAST_START_ELAPSED = "last_start_elapsed";
    private static final String ADB_ENABLED = "adb_enabled";
    private static final String ADB_WIFI_ENABLED = "adb_wifi_enabled";
    private static final String PROOF_COMMAND = "echo BYD_EXTEND_ADB_RECOVERY; id -u";
    private static final String PROOF_MARKER = "BYD_EXTEND_ADB_RECOVERY";

    private final Context context;
    private final SharedPreferences settings;
    private final SharedPreferences state;
    private final SnapshotListener listener;
    private final Executor permissionWorker;
    private AdbRecoveryPolicy.FirstOpen firstOpen;
    private final LogSink log;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "BydAdbRecovery");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean queued = new AtomicBoolean();
    private final AtomicBoolean dirty = new AtomicBoolean();
    private final AdbRecoveryCoordinator coordinator;
    private final OemAdbRecovery oem;
    private final AtomicBoolean oemRetryRequested = new AtomicBoolean();
    private volatile OemAdbRecovery.Attempt oemAttempt;
    private final ConnectivityManager connectivity;
    private final ConnectivityManager.NetworkCallback networkCallback;
    private volatile boolean closed;
    private volatile boolean consentPaused;
    private final ThreadLocal<Boolean> internalProof =
            ThreadLocal.withInitial(() -> Boolean.FALSE);
    private final AtomicReference<Reason> pendingReason =
            new AtomicReference<>(Reason.RECONFIGURE);
    private volatile boolean networkRegistered;
    private AdbTlsDiscovery discovery;
    private volatile long discoveryGeneration;
    private AdbAuthorizationSession.RecoveryOperation operation;
    private volatile AdbRecoverySnapshot.Stage lastPrerequisite;
    // A persisted bit alone cannot prove ownership after a restart or failed commit.
    private long tlsEnableCycle = -1L;
    private int tlsEnableBoot = -1;
    private boolean tlsCleanupPending;
    private volatile long registrationCycle = -1L;
    private String lastWifiDiagnostic = "";
    private final Runnable authorizationListener = () -> {
        if (closed) return;
        if (LocalAdbClient.AUTHORIZATION.pending()) {
            cancelOemForAuthorization();
            waitForPrerequisite(AdbRecoverySnapshot.Stage.WAITING_FOR_AUTHORIZATION);
        } else enqueue(Reason.RECONFIGURE);
    };

    private void cancelOemForAuthorization() { oem.cancel(this, "foreground_rsa", false); }

    private final Runnable consentRetry = () -> {
        if (!closed && !consentPaused) enqueue(Reason.RECONFIGURE);
    };

    public AdbRecoveryRuntime(Context context, SnapshotListener listener, LogSink log,
            Executor permissionWorker) {
        this.context = Objects.requireNonNull(context).getApplicationContext();
        this.listener = Objects.requireNonNull(listener);
        this.permissionWorker = Objects.requireNonNull(permissionWorker);
        LogSink suppliedLog = log == null ? (event, fields) -> { } : log;
        this.log = (event, fields) -> {
            try { suppliedLog.log(event, fields); } catch (Throwable ignored) { }
        };
        settings = this.context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE);
        state = this.context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE);
        coordinator = new AdbRecoveryCoordinator(new PreferenceStore(state));
        oem = OemAdbRecovery.get(this.context);
        connectivity = (ConnectivityManager) this.context
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) { if (networkRegistered) enqueue(Reason.NETWORK_CHANGE); }
            @Override public void onLost(Network network) { if (networkRegistered) enqueue(Reason.NETWORK_CHANGE); }
            @Override public void onCapabilitiesChanged(Network network,
                    NetworkCapabilities capabilities) {
                if (networkRegistered && !coordinator.snapshot().authenticated5555()) enqueue(Reason.NETWORK_CHANGE);
            }
        };
        LocalAdbClient.AUTHORIZATION.addListener(authorizationListener);
        oem.observe(this, (attempt, completed, late) -> onOemFinished(attempt, Reason.RECONFIGURE, false, true));
    }

    public void startOrReconfigure(Reason reason) {
        if (closed) return;
        // Preserve this event even when higherPriority coalesces it with ADB_FAILURE.
        if (reason == Reason.BOOT || reason == Reason.WAKE || reason == Reason.MANUAL) {
            oemRetryRequested.set(true);
        }

        enqueue(reason == null ? Reason.RECONFIGURE : reason);
    }

    /** Immediate user request; it never performs a forced 0-to-1 bounce. */
    public void retryWifi() {
        oemRetryRequested.set(true);
        enqueue(Reason.MANUAL);
    }

    /** An observer hint only; true still receives a fresh command proof in the worker. */
    public void onAdbAccessChanged(boolean available) {
        if (internalProof.get()) return;
        if (available && coordinator.snapshot().authenticated5555()) return;
        enqueue(available ? Reason.RECONFIGURE : Reason.ADB_FAILURE);
    }

    public void onPermissionsChecked() { enqueue(Reason.RECONFIGURE); }

    /** Called after the UI's one-second hold; suppression is persisted for this cycle. */
    public void suppressHint() {
        execute(() -> {
            coordinator.suppressHint();
            publish();
        });
    }

    public AdbRecoverySnapshot snapshot() {
        return coordinator.snapshot();
    }

    /** Turns the feature off and cancels app-owned work; it does not revoke access or stop ADB. */
    public void disable() {
        settings.edit().putBoolean(RECOVERY_ENABLED, false).apply();
        oem.cancel(this, "disabled", false);
        execute(this::applyDisabled);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        oem.cancel(this, "runtime_closed", true);
        LocalAdbClient.AUTHORIZATION.removeListener(authorizationListener);
        mainHandler.removeCallbacks(consentRetry);
        closeDiscovery();
        removeNetworkCallback();
        worker.shutdownNow();
    }

    private synchronized void removeNetworkCallback() {
        if (networkRegistered && connectivity != null) {
            try { connectivity.unregisterNetworkCallback(networkCallback); }
            catch (RuntimeException error) {
                failure("adb_wifi_callback_cleanup_failed", "unregisterNetworkCallback", error);
                return;
            }
        }
        networkRegistered = false;
    }

    private void enqueue(Reason reason) {
        if (closed) return;
        pendingReason.updateAndGet(current -> AdbRecoveryPolicy.higherPriority(current, reason));
        dirty.set(true);
        if (!queued.compareAndSet(false, true)) return;
        execute(() -> {
            try {
                do {
                    dirty.set(false);
                    Reason trigger = pendingReason.getAndSet(Reason.RECONFIGURE);
                    recover(trigger);
                } while (!closed && dirty.get());
            } finally {
                queued.set(false);
                if (dirty.get()) enqueue(pendingReason.get());
            }
        });
    }

    private void recover(Reason reason) {
        boolean enabled = settings.getBoolean(RECOVERY_ENABLED, false);
        coordinator.configure(enabled);
        if (!enabled) {
            applyDisabled();
            return;
        }
        ensureNetworkCallback();
        if (deferForPrerequisite(false)) return;
        OemAdbRecovery.Attempt pending = oemAttempt;
        if (pending != null && pending.waiting()) {
            oemRetryRequested.set(false);
            return;
        }
        try (AdbAuthorizationSession.RecoveryOperation admitted =
                     LocalAdbClient.AUTHORIZATION.beginRecovery()) {
            if (admitted == null) {
                waitForPrerequisite(AdbRecoverySnapshot.Stage.WAITING_FOR_AUTHORIZATION);
                return;
            }
            operation = admitted;
            recoverAdmitted(reason);
        } finally { operation = null; }
    }

    private void clearTlsOwnership(String stage) {
        tlsEnableCycle = -1;
        tlsEnableBoot = -1;
        tlsCleanupPending = true;
        try {
            if (!state.edit().putBoolean(TLS_OWNED, false).commit())
                throw new IOException("SharedPreferences.commit returned false");
            tlsCleanupPending = false;
        } catch (IOException | RuntimeException error) {
            failure("adb_tls_ownership_clear_failed", stage, error, "cycle", coordinator.snapshot().cycleId());
        }
    }

    private boolean ownsCurrentTls() {
        return tlsEnableCycle >= 0 && tlsEnableCycle == coordinator.snapshot().cycleId()
                && tlsEnableBoot >= 0 && tlsEnableBoot == readGlobal(Settings.Global.BOOT_COUNT)
                && state.getBoolean(TLS_OWNED, false);
    }

    private void recoverAdmitted(Reason reason) {
        if (tlsCleanupPending || (state.getBoolean(TLS_OWNED, false) && !ownsCurrentTls()))
            clearTlsOwnership("reconcile_stale_ownership");
        AdbAuthorizationSession.RequestSnapshot request = LocalAdbClient.AUTHORIZATION.pendingFirstOpen();
        if (request != null) {
            oemRetryRequested.set(false);
            if (firstOpen == null || firstOpen.request != request)
                firstOpen = new AdbRecoveryPolicy.FirstOpen(request);
            if (!firstOpen.checkingPermissions) verifyFirstOpen(firstOpen, reason);
            return;
        }
        firstOpen = null;
        boolean wasReady = coordinator.snapshot().authenticated5555();
        if (wasReady && !AdbRecoveryPolicy.shouldRevalidateReady(reason)
                && !(state.getBoolean(TLS_OWNED, false)
                     && AppPermissionProvisioner.hasWriteSecureSettings(context))) {
            publish();
            return;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        boolean detectedNewBoot = detectAndRememberBoot(reason, nowElapsed);
        boolean forceCycle = reason == Reason.BOOT || detectedNewBoot
                || reason == Reason.ADB_FAILURE && wasReady;
        if (wasReady) {
            log.log("adb_recovery_revalidate", "cycle", coordinator.snapshot().cycleId(),
                    "trigger", reason, "new_boot", detectedNewBoot);
        } else {
            coordinator.begin(forceCycle, nowElapsed);
            log.log("adb_recovery_attempt", "cycle", coordinator.snapshot().cycleId(),
                    "trigger", reason, "new_boot", detectedNewBoot);
            publish();
        }

        logWifiState("recovery_check");
        AdbRecoveryPolicy.Proof proof = freshClassicProof();
        if (deferForPrerequisite(false)) return;
        boolean preserveReady = wasReady;
        if (proof != AdbRecoveryPolicy.Proof.AVAILABLE && preserveReady) {
            beginFailedRevalidation(reason, proof);
            preserveReady = false;
        }
        if (proof == AdbRecoveryPolicy.Proof.AUTHORIZATION_REQUIRED) {
            waitForPrerequisite(AdbRecoverySnapshot.Stage.WAITING_FOR_AUTHORIZATION);
            requestFirstRegistration();
            return;
        }
        if (proof == AdbRecoveryPolicy.Proof.FAILED) {
            blocked("classic_proof_failed");
            return;
        }

        if (proof == AdbRecoveryPolicy.Proof.AVAILABLE) {
            finishClassicRecovery(preserveReady, reason);
            return;
        }
        coordinator.stage(AdbRecoverySnapshot.Stage.PREPARING);
        publish();
        boolean explicitRetry = oemRetryRequested.getAndSet(false);
        try {
            OemAdbRecovery.Attempt started = oem.start(coordinator.snapshot().cycleId(), explicitRetry,
                    this, (attempt, completed, late) -> onOemFinished(attempt, reason, completed, late), log);
            if (started != null) {
                oemAttempt = started;
                cancelConsentRetry();
                closeDiscovery();
                return;
            }
        } catch (IOException | RuntimeException error) {
            failure("adb_oem_start_failed", "oem_admission", error);
        }
        continueLegacyRecovery(reason);
    }

    private boolean current(AdbRecoveryPolicy.FirstOpen opening) {
        return !closed && settings.getBoolean(RECOVERY_ENABLED, false)
                && LocalAdbClient.AUTHORIZATION.pendingFirstOpen() == opening.request
                && !LocalAdbClient.AUTHORIZATION.pending()
                && !GuardRecovery.isUserShutdownActive(context)
                && opening.request.result.fingerprint.equals(LocalAdbClient.keyFingerprint(context));
    }

    private void verifyFirstOpen(AdbRecoveryPolicy.FirstOpen opening, Reason reason) {
        boolean continuing = false;
        try {
            if (!current(opening)) return;
            if (!coordinator.snapshot().authenticated5555()) {
                coordinator.stage(AdbRecoverySnapshot.Stage.VERIFYING_5555);
                publish();
            }
            AdbRecoveryPolicy.Proof proof = proveWithRetries(false, opening);
            if (proof == null || !current(opening)) return;
            if (proof == AdbRecoveryPolicy.Proof.AUTHORIZATION_REQUIRED) {
                waitForPrerequisite(AdbRecoverySnapshot.Stage.WAITING_FOR_AUTHORIZATION);
                return;
            }
            if (proof == AdbRecoveryPolicy.Proof.TRANSPORT_UNAVAILABLE) {
                if (coordinator.snapshot().authenticated5555()) beginFailedRevalidation(reason, proof);
                boolean hasWss;
                try {
                    hasWss = AppPermissionProvisioner.hasWriteSecureSettings(context);
                } catch (RuntimeException error) {
                    failure("app_permission_readback_failed", "first_open_transport_wss", error);
                    blocked("wss_read_failed", false);
                    return;
                }
                if (opening.takeRecovery(hasWss)) {
                    coordinator.stage(AdbRecoverySnapshot.Stage.PREPARING);
                    publish();
                    try {
                        oemAttempt = oem.start(coordinator.snapshot().cycleId(), true, this,
                                (attempt, completed, late) -> execute(() -> {
                                    if (oemAttempt != attempt) return;
                                    oemAttempt = null;
                                    if (current(opening)) enqueue(Reason.RECONFIGURE);
                                    else LocalAdbClient.AUTHORIZATION.finishForegroundPermissions(
                                            opening.request.requestId);
                                }), log);
                        continuing = oemAttempt != null;
                        if (continuing) return;
                    } catch (IOException | RuntimeException failure) {
                        failure("adb_oem_start_failed", "first_open_recovery", failure);
                    }
                }
                if (!hasWss) {
                    waitForPrerequisite(AdbRecoverySnapshot.Stage.WAITING_FOR_PERMISSIONS);
                    log.log("adb_first_open_incomplete", "reason", "transport_lost_before_wss",
                            "request_id", opening.request.requestId);
                    return;
                }
                continueLegacyRecovery(reason);
            } else if (proof != AdbRecoveryPolicy.Proof.AVAILABLE) {
                blocked("first_open_proof_failed", false);
                return;
            } else if (!coordinator.snapshot().authenticated5555()) {
                finishClassicRecovery(false, reason);
            }
            if (!coordinator.snapshot().authenticated5555() || !current(opening)) return;
            opening.checkingPermissions = true;
            permissionWorker.execute(() -> checkFirstPermissions(opening));
            continuing = true;
        } finally {
            if (!continuing) LocalAdbClient.AUTHORIZATION.finishForegroundPermissions(opening.request.requestId);
        }
    }

    private void checkFirstPermissions(AdbRecoveryPolicy.FirstOpen opening) {
        EnumSet<AppPermissionProvisioner.Access> retry = EnumSet.noneOf(AppPermissionProvisioner.Access.class);
        try {
            if (current(opening)) retry.addAll(AppPermissionProvisioner.ensure(context,
                    "foreground_adb_authorized", log::log, opening.permissions,
                    () -> current(opening) && LocalAdbClient.hasAuthorizedIdentity(context)));
        } catch (RuntimeException error) {
            failure("app_permission_readback_failed", "first_open_permissions", error);
        } finally {
            execute(() -> finishFirstPermissions(opening, retry));
        }
    }

    private void finishFirstPermissions(AdbRecoveryPolicy.FirstOpen opening,
            EnumSet<AppPermissionProvisioner.Access> retry) {
        opening.checkingPermissions = false;
        boolean continuing = false;
        try {
            if (!current(opening)) return;
            if (!LocalAdbClient.hasAuthorizedIdentity(context, log::log)) {
                waitForPrerequisite(AdbRecoverySnapshot.Stage.WAITING_FOR_AUTHORIZATION);
            } else if (opening.retryMissing(retry)) {
                log.log("adb_first_open_permission_retry", "permissions", retry.toString(),
                        "request_id", opening.request.requestId);
                enqueue(Reason.RECONFIGURE);
                continuing = true;
            } else if (LocalAdbClient.readAccessState(context).status == LocalAdbClient.AccessState.Status.ERROR) {
                if (AppPermissionProvisioner.hasWriteSecureSettings(context)) enqueue(Reason.ADB_FAILURE);
                else waitForPrerequisite(AdbRecoverySnapshot.Stage.WAITING_FOR_PERMISSIONS);
            } else onPermissionsChecked();
        } finally {
            if (!continuing) LocalAdbClient.AUTHORIZATION.finishForegroundPermissions(opening.request.requestId);
        }
    }

    private void onOemFinished(OemAdbRecovery.Attempt attempt, Reason reason, boolean completed, boolean late) {
        execute(() -> {
            coordinator.configure(settings.getBoolean(RECOVERY_ENABLED, false));
            attempt.event(late ? "adb_oem_late_completion" : completed ? "adb_oem_completed"
                            : "deadline".equals(attempt.ticket.invalidation()) ? "adb_oem_deadline" : "adb_oem_yielded",
                    "reason", attempt.ticket.invalidation(), "mutation_unresolved", attempt.mutationOutstanding);
            if (late) {
                if (oemAttempt != null && oemAttempt != attempt) return;
            } else {
                if (oemAttempt != attempt) return;
                oemAttempt = null;
            }
            if (deferForPrerequisite(false)) return;
            try (AdbAuthorizationSession.RecoveryOperation admitted = LocalAdbClient.AUTHORIZATION.beginRecovery()) {
                if (admitted == null) return;
                operation = admitted;
                if (LocalAdbClient.AUTHORIZATION.pendingFirstOpen() != null) {
                    enqueue(Reason.RECONFIGURE);
                    return;
                }
                boolean wasReady = coordinator.snapshot().authenticated5555();
                AdbRecoveryPolicy.Proof proof = completed && !late
                        ? proveAfterUsbEnableTransition(false) : freshClassicProof();
                if (proof == null || deferForPrerequisite(false)) return;
                if (proof == AdbRecoveryPolicy.Proof.AVAILABLE) {
                    finishClassicRecovery(wasReady, reason);
                } else {
                    if (wasReady) beginFailedRevalidation(reason, proof);
                    if (proof == AdbRecoveryPolicy.Proof.AUTHORIZATION_REQUIRED) {
                        waitForPrerequisite(AdbRecoverySnapshot.Stage.WAITING_FOR_AUTHORIZATION);
                        requestFirstRegistration();
                    } else if (proof == AdbRecoveryPolicy.Proof.TRANSPORT_UNAVAILABLE) {
                        continueLegacyRecovery(late ? Reason.RECONFIGURE : reason);
                    } else blocked("classic_proof_after_oem_failed");
                }
            } finally { operation = null; }
        });
    }

    private void continueLegacyRecovery(Reason reason) {
        if (deferForWifiPermissions()) return;
        SettingResult adbEnabled = ensureGlobalSetting(ADB_ENABLED, 1, false);
        if (!adbEnabled.verified) {
            blocked("adb_enabled_write_failed");
            return;
        }
        if (adbEnabled.transitionedTo(1)) {
            AdbRecoveryPolicy.Proof proof = proveAfterUsbEnableTransition(true);
            if (proof == null || deferForPrerequisite()) return;
            if (proof == AdbRecoveryPolicy.Proof.AVAILABLE) {
                finishClassicRecovery(false, reason);
                return;
            }
            if (proof == AdbRecoveryPolicy.Proof.AUTHORIZATION_REQUIRED) {
                waitForPrerequisite(AdbRecoverySnapshot.Stage.WAITING_FOR_AUTHORIZATION);
                return;
            }
            if (proof != AdbRecoveryPolicy.Proof.TRANSPORT_UNAVAILABLE) {
                blocked("classic_proof_failed");
                return;
            }
        }
        continueWirelessRecovery(reason);
    }

    private void continueWirelessRecovery(Reason reason) {
        if (deferForWifiPermissions()) return;
        boolean wifi = wifiConnected();
        coordinator.wifi(wifi, SystemClock.elapsedRealtime());
        publish();
        logWifiState("wireless_prerequisite");
        if (!wifi) {
            cancelConsentRetry();
            closeDiscovery();
            log.log("adb_recovery_wait_wifi");
            return;
        }

        boolean requestReady = reason == Reason.MANUAL
                ? requestWirelessDebugging(true) : requestWirelessDebugging(false);
        if (!requestReady) return;
        if (closed || !settings.getBoolean(RECOVERY_ENABLED, false)
                || deferForPrerequisite()) return;
        coordinator.stage(AdbRecoverySnapshot.Stage.DISCOVERING_TLS);
        publish();
        startDiscovery();
        scheduleConsentRetry();
    }

    private void beginFailedRevalidation(Reason reason, AdbRecoveryPolicy.Proof proof) {
        coordinator.begin(true, SystemClock.elapsedRealtime());
        log.log("adb_recovery_attempt", "cycle", coordinator.snapshot().cycleId(),
                "trigger", reason, "revalidation_failed", proof);
        publish();
    }

    private void finishClassicRecovery(boolean preserveReady, Reason revalidationReason) {
        if (deferForPrerequisite()) return;
        boolean tlsOwned = ownsCurrentTls();
        boolean canWrite;
        try {
            canWrite = AppPermissionProvisioner.hasWriteSecureSettings(context);
        } catch (RuntimeException error) {
            if (LocalAdbClient.AUTHORIZATION.pendingFirstOpen() == null) throw error;
            // Defer settings writes to the independent permission pass after proof.
            failure("app_permission_readback_failed", "first_open_ready_wss", error);
            canWrite = false;
        }
        if (canWrite) {
            SettingResult adbEnabled = ensureGlobalSetting(ADB_ENABLED, 1, false);
            if (!adbEnabled.verified) {
                blocked("adb_enabled_write_failed");
                return;
            }
            if (adbEnabled.transitionedTo(1)) {
                if (!preserveReady) {
                    coordinator.stage(AdbRecoverySnapshot.Stage.PREPARING);
                    publish();
                }
                AdbRecoveryPolicy.Proof proof = proveAfterUsbEnableTransition(true);
                if (proof == null || deferForPrerequisite()) return;
                if (proof != AdbRecoveryPolicy.Proof.AVAILABLE) {
                    if (preserveReady) beginFailedRevalidation(revalidationReason, proof);
                    if (proof == AdbRecoveryPolicy.Proof.AUTHORIZATION_REQUIRED) {
                        waitForPrerequisite(AdbRecoverySnapshot.Stage.WAITING_FOR_AUTHORIZATION);
                    } else if (proof == AdbRecoveryPolicy.Proof.TRANSPORT_UNAVAILABLE) {
                        coordinator.stage(AdbRecoverySnapshot.Stage.PREPARING);
                        publish();
                        continueWirelessRecovery(revalidationReason);
                    } else {
                        blocked("classic_proof_failed");
                    }
                    return;
                }
            }
            if (tlsOwned) {
                if (!AdbRecoveryPolicy.mayCleanupOwnedTls(ownsCurrentTls(), adbEnabled.verified, true)) {
                    blocked("owned_tls_cleanup_failed");
                    return;
                }
                coordinator.stage(AdbRecoverySnapshot.Stage.CLEANING_UP);
                publish();
                if (!ensureGlobalSetting(ADB_WIFI_ENABLED, 0, false).verified
                        || readGlobal(ADB_WIFI_ENABLED) != 0) {
                    blocked("owned_tls_cleanup_failed");
                    return;
                }
                clearTlsOwnership("after_wireless_cleanup");
                coordinator.stage(AdbRecoverySnapshot.Stage.VERIFYING_5555);
                publish();
                if (freshClassicProof() != AdbRecoveryPolicy.Proof.AVAILABLE) {
                    blocked("classic_proof_after_cleanup_failed");
                    return;
                }
            }
        } else if (tlsOwned) {
            log.log("adb_owned_tls_cleanup_deferred", "reason", "wss_not_granted");
        }
        if (deferForPrerequisite()) return;
        try { oem.restored(); }
        catch (IOException error) { failure("adb_oem_state_failed", "reset_after_restored", error); }
        cancelConsentRetry();
        closeDiscovery();
        if (preserveReady) coordinator.stage(AdbRecoverySnapshot.Stage.READY);
        else coordinator.ready();
        publish();
        AdbRecoverySnapshot ready = coordinator.snapshot();
        log.log("adb_recovery_ready", "cycle", ready.cycleId(),
                "outcome", ready.readyOutcome());
        logWifiState("ready");
    }

    private AdbRecoveryPolicy.Proof proveAfterUsbEnableTransition(boolean requireAuthorizedIdentity) {
        return proveWithRetries(requireAuthorizedIdentity, null);
    }

    private AdbRecoveryPolicy.Proof proveWithRetries(boolean requireAuthorizedIdentity,
            AdbRecoveryPolicy.FirstOpen opening) {
        AdbRecoveryPolicy.Proof proof = AdbRecoveryPolicy.Proof.TRANSPORT_UNAVAILABLE;
        for (int attempt = 1; attempt <= AdbRecoveryPolicy.USB_ENABLE_PROOF_ATTEMPTS; attempt++) {
            if (closed || !settings.getBoolean(RECOVERY_ENABLED, false)
                    || deferForPrerequisite(requireAuthorizedIdentity)) return null;
            if (opening != null && !current(opening)) return null;
            proof = freshClassicProof(opening != null);
            if (deferForPrerequisite(requireAuthorizedIdentity)) return null;
            if (!AdbRecoveryPolicy.shouldRetryUsbEnableProof(proof, attempt)) return proof;
            SystemClock.sleep(AdbRecoveryPolicy.USB_ENABLE_PROOF_INTERVAL_MS);
        }
        return proof;
    }

    private boolean requestWirelessDebugging(boolean manual) {
        if (deferForPrerequisite()) return false;
        coordinator.stage(AdbRecoverySnapshot.Stage.REQUESTING_TLS);
        publish();
        int before = readGlobal(ADB_WIFI_ENABLED);
        if (before < 0) {
            blocked("adb_wifi_read_failed");
            return false;
        }
        if (before == 0 && !state.edit().putBoolean(TLS_OWNED, true).commit()) {
            clearTlsOwnership("rollback_ownership");
            blocked("tls_ownership_persist_failed");
            return false;
        }
        if (AdbRecoveryPolicy.shouldWriteWifiOne(manual, before)) {
            boolean written = requestGlobalOne(ADB_WIFI_ENABLED);
            if (written && before == 0) {
                tlsCleanupPending = false;
                tlsEnableCycle = coordinator.snapshot().cycleId();
                tlsEnableBoot = readGlobal(Settings.Global.BOOT_COUNT);
            }
            log.log(manual ? "adb_wifi_manual_request" : "adb_wifi_auto_request",
                    "before", before, "write_ok", written,
                    "readback", readGlobal(ADB_WIFI_ENABLED));
            if (!written && before == 0) {
                clearTlsOwnership("wireless_enable_failed");
                blocked("adb_wifi_write_failed");
                return false;
            }
        } else {
            log.log("adb_wifi_already_requested", "value", before);
        }
        return true;
    }

    private synchronized void startDiscovery() {
        if (deferForPrerequisite()) return;
        if (discovery == null) {
            long generation = ++discoveryGeneration;
            discovery = new AdbTlsDiscovery(context,
                    port -> execute(() -> tryTlsPort(port, generation)),
                    log);
        }
        discovery.start();
    }

    private void tryTlsPort(int port, long generation) {
        if (closed || !settings.getBoolean(RECOVERY_ENABLED, false)
                || deferForPrerequisite()) return;
        try (AdbAuthorizationSession.RecoveryOperation admitted =
                     LocalAdbClient.AUTHORIZATION.beginRecovery()) {
            if (admitted == null) {
                waitForPrerequisite(AdbRecoverySnapshot.Stage.WAITING_FOR_AUTHORIZATION);
                return;
            }
            operation = admitted;
            // Check after admission: RSA may have begun AND finished while this callback waited.
            if (generation != discoveryGeneration) return;
            tryTlsPortAdmitted(port);
        } finally { operation = null; }
    }

    private void tryTlsPortAdmitted(int port) {
        if (closed || !settings.getBoolean(RECOVERY_ENABLED, false)
                || consentPaused || !wifiConnected()
                || coordinator.snapshot().authenticated5555()) return;
        consentPaused = true;
        cancelConsentRetry();
        coordinator.stage(AdbRecoverySnapshot.Stage.SWITCHING_TO_5555);
        publish();
        try (LocalAdbTlsClient tls = LocalAdbTlsClient.connect(port,
                AdbTlsIdentity.load(new java.io.File(context.getFilesDir(), "adb_keys"), log::log), operation, log::log)) {
            if (closed || !settings.getBoolean(RECOVERY_ENABLED, false)
                    || !wifiConnected() || deferForPrerequisite()) {
                consentPaused = false;
                if (!closed && !settings.getBoolean(RECOVERY_ENABLED, false)) applyDisabled();
                return;
            }
            log.log("adb_tls_authenticated", "port", port);
            LocalAdbTlsClient.TcpipResult result = tls.requestTcpip5555(operation);
            log.log("adb_tls_tcpip_result", "port", port,
                    "category", result.category, "reason", result.reason);
        } catch (Throwable error) {
            consentPaused = false;
            failure("adb_tls_failed", "tls_connect_or_tcpip5555", error, "port", port,
                    "category", LocalAdbTlsClient.failureCategory(error),
                    "reason", LocalAdbTlsClient.failureReason(error));
            if (deferForPrerequisite()) return;
            if (!settings.getBoolean(RECOVERY_ENABLED, false)) {
                applyDisabled();
                return;
            }
            scheduleConsentRetry();
            return;
        }
        coordinator.stage(AdbRecoverySnapshot.Stage.VERIFYING_5555);
        publish();
        boolean verified = false;
        for (int attempt = 0; attempt < 12 && !closed
                && settings.getBoolean(RECOVERY_ENABLED, false)
                && wifiConnected(); attempt++) {
            if (deferForPrerequisite()) { consentPaused = false; return; }
            AdbRecoveryPolicy.Proof proof = freshClassicProof();
            if (deferForPrerequisite()) { consentPaused = false; return; }
            if (proof == AdbRecoveryPolicy.Proof.AVAILABLE) {
                verified = true;
                break;
            }
            if (proof != AdbRecoveryPolicy.Proof.TRANSPORT_UNAVAILABLE) {
                consentPaused = false;
                if (proof == AdbRecoveryPolicy.Proof.AUTHORIZATION_REQUIRED) {
                    waitForPrerequisite(AdbRecoverySnapshot.Stage.WAITING_FOR_AUTHORIZATION);
                } else blocked("classic_proof_failed");
                return;
            }
            SystemClock.sleep(1_000L);
        }
        consentPaused = false;
        if (closed) return;
        if (!settings.getBoolean(RECOVERY_ENABLED, false)) {
            applyDisabled();
            return;
        }
        if (verified) finishClassicRecovery(false, null);
        else {
            log.log("adb_5555_transition_unverified", "port", port);
            coordinator.stage(AdbRecoverySnapshot.Stage.DISCOVERING_TLS);
            publish();
            scheduleConsentRetry();
        }
    }

    private AdbRecoveryPolicy.Proof freshClassicProof() {
        return freshClassicProof(false);
    }

    private AdbRecoveryPolicy.Proof freshClassicProof(boolean firstRegistration) {
        internalProof.set(Boolean.TRUE);
        try {
            LocalAdbClient.Result result = LocalAdbClient.executeRecoveryProof(
                    context, PROOF_COMMAND, operation, PROOF_MARKER, noSecretsEventSink());
            AdbRecoveryPolicy.Proof proof = AdbRecoveryPolicy.classifyProof(result, PROOF_MARKER, firstRegistration);
            log.log("adb_5555_proof", "ok", proof == AdbRecoveryPolicy.Proof.AVAILABLE,
                    "category", proof,
                    "result", result.ok ? "ok" : AdbRecoveryDiagnostics.safeText(result.error),
                    "exit_code", result.exitCode,
                    "marker_present", result.output != null && result.output.contains(PROOF_MARKER));
            return proof;
        } finally {
            internalProof.remove();
        }
    }

    private BiConsumer<String, Object[]> noSecretsEventSink() {
        return (event, fields) -> log.log("adb_transport",
                AdbRecoveryDiagnostics.transportFields(event, fields));
    }

    private SettingResult ensureGlobalSetting(String key, int value, boolean writeWhenEqual) {
        if (deferForPrerequisite()) return new SettingResult(false, -1, -1, false);
        String step = "read_before";
        int current = -1;
        boolean wrote = false;
        try {
            current = Settings.Global.getInt(context.getContentResolver(), key, -1);
            if (current == -1) log.log("adb_setting_unavailable", "operation", "read",
                    "key", key, "reason", "missing_or_minus_one");
            if (current != value || writeWhenEqual) {
                step = "write";
                boolean[] written = {false};
                boolean[] permitted = {false};
                operation.write(() -> {
                    permitted[0] = AppPermissionProvisioner.hasWriteSecureSettings(context);
                    if (permitted[0]) {
                        written[0] = Settings.Global.putInt(context.getContentResolver(), key, value);
                    }
                });
                wrote = written[0];
                if (!written[0]) {
                    log.log("adb_setting_failed", "operation", "write", "key", key,
                            "before", current, "requested", value, "wss", permitted[0],
                            "reason", permitted[0] ? "putInt_returned_false" : "wss_not_granted");
                    return new SettingResult(false, current, -1, false);
                }
            }
            step = "readback";
            int readback = Settings.Global.getInt(context.getContentResolver(), key, -1);
            log.log(readback == value ? "adb_setting_verified" : "adb_setting_failed",
                    "operation", step, "key", key, "before", current,
                    "requested", value, "readback", readback, "write_performed", wrote,
                    "reason", readback == value ? "matched" : "readback_mismatch");
            return new SettingResult(readback == value, current, readback, wrote);
        } catch (Exception error) {
            failure("adb_setting_failed", step, error, "key", key,
                    "before", current, "requested", value);
            if (deferForPrerequisite()) return new SettingResult(false, current, -1, false);
            return new SettingResult(false, current, -1, false);
        }
    }

    private boolean requestGlobalOne(String key) {
        if (deferForPrerequisite()) return false;
        try {
            boolean[] written = {false};
            boolean[] permitted = {false};
            operation.write(() -> {
                permitted[0] = AppPermissionProvisioner.hasWriteSecureSettings(context);
                if (permitted[0]) {
                    written[0] = Settings.Global.putInt(context.getContentResolver(), key, 1);
                }
            });
            if (!written[0]) log.log("adb_setting_failed", "operation", "request_one",
                    "key", key, "requested", 1, "wss", permitted[0],
                    "reason", permitted[0] ? "putInt_returned_false" : "wss_not_granted");
            return written[0];
        } catch (Exception error) {
            failure("adb_setting_failed", "request_one", error, "key", key, "requested", 1);
            if (deferForPrerequisite()) return false;
            return false;
        }
    }

    private int readGlobal(String key) {
        try {
            int value = Settings.Global.getInt(context.getContentResolver(), key, -1);
            if (value == -1) log.log("adb_setting_unavailable", "operation", "read",
                    "key", key, "reason", "missing_or_minus_one");
            return value;
        } catch (RuntimeException error) {
            failure("adb_setting_failed", "read", error, "key", key);
            return -1;
        }
    }

    private boolean detectAndRememberBoot(Reason reason, long nowElapsed) {
        int currentBoot = readGlobal(Settings.Global.BOOT_COUNT);
        int storedBoot = state.getInt(BOOT_COUNT, -1);
        long storedElapsed = state.getLong(LAST_START_ELAPSED, -1L);
        boolean changed = AdbRecoveryPolicy.isNewBoot(
                storedBoot, currentBoot, storedElapsed, nowElapsed);
        if (reason == Reason.START || reason == Reason.WAKE || reason == Reason.BOOT || changed) {
            SharedPreferences.Editor editor = state.edit()
                    .putLong(LAST_START_ELAPSED, nowElapsed);
            if (currentBoot >= 0) editor.putInt(BOOT_COUNT, currentBoot);
            editor.commit();
        }
        if (changed) log.log("adb_recovery_new_boot", "boot_count", currentBoot);
        return changed;
    }

    // Observe on existing recovery work only; these reads never decide whether TLS may start.
    private void logWifiState(String phase) {
        int radioState = -1;
        int networkCount = -1;
        java.util.List<String> transports = new java.util.ArrayList<>();
        RuntimeException radioFailure = null, networkFailure = null;
        try {
            WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) radioState = wifi.getWifiState();
        } catch (RuntimeException failure) { radioFailure = failure; }
        try {
            if (connectivity != null) {
                Network[] networks = connectivity.getAllNetworks();
                networkCount = networks.length;
                for (Network network : networks) {
                    NetworkCapabilities capabilities = connectivity.getNetworkCapabilities(network);
                    if (capabilities == null) { transports.add("unavailable"); continue; }
                    // These transports exist on every supported Android version (API26+).
                    String[] names = {"CELLULAR", "WIFI", "BLUETOOTH", "ETHERNET",
                            "VPN", "WIFI_AWARE", "LOWPAN"};
                    java.util.List<String> types = new java.util.ArrayList<>();
                    for (int type = 0; type < names.length; type++)
                        if (capabilities.hasTransport(type)) types.add(names[type]);
                    transports.add(types.toString());
                }
            }
        } catch (RuntimeException failure) { networkFailure = failure; }
        java.util.Collections.sort(transports);
        AdbRecoverySnapshot snapshot = coordinator.snapshot();
        String signature = radioState + "|" + networkCount + "|" + transports + "|"
                + snapshot.authenticated5555() + "|"
                + AdbRecoveryDiagnostics.safeText(
                        com.byd.extend.remote.CameraViewingDiagnostics.describe(radioFailure)) + "|"
                + AdbRecoveryDiagnostics.safeText(
                        com.byd.extend.remote.CameraViewingDiagnostics.describe(networkFailure));
        if (signature.equals(lastWifiDiagnostic)) return;
        lastWifiDiagnostic = signature;
        log.log("adb_recovery_wifi_state", "phase", phase, "stage", snapshot.stage(),
                "cycle", snapshot.cycleId(), "radio_state", radioState,
                "network_count", networkCount, "transports", transports.toString(),
                "network_query_complete", connectivity != null && networkFailure == null,
                "radio_query_ok", radioState != -1 && radioFailure == null,
                "authenticated_5555", snapshot.authenticated5555());
        if (radioFailure != null)
            failure("adb_wifi_state_failed", "WifiManager.getWifiState", radioFailure);
        if (networkFailure != null)
            failure("adb_wifi_state_failed", "diagnostic_getAllNetworks/getNetworkCapabilities",
                    networkFailure);
    }

    private boolean wifiConnected() {
        if (connectivity == null) return false;
        try {
            for (Network network : connectivity.getAllNetworks()) {
                NetworkCapabilities capabilities = connectivity.getNetworkCapabilities(network);
                if (capabilities != null
                        && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException error) {
            failure("adb_wifi_state_failed", "getAllNetworks/getNetworkCapabilities", error);
            return false;
        }
    }

    private synchronized void ensureNetworkCallback() {
        if (networkRegistered || connectivity == null || closed) return;
        try {
            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build();
            connectivity.registerNetworkCallback(request, networkCallback);
            networkRegistered = true;
        } catch (RuntimeException error) {
            failure("adb_wifi_callback_failed", "registerNetworkCallback", error);
        }
    }

    private void scheduleConsentRetry() {
        if (deferForPrerequisite()) return;
        AdbRecoverySnapshot snapshot = coordinator.snapshot();
        if (closed || !AdbRecoveryPolicy.shouldScheduleConsentRetry(
                settings.getBoolean(RECOVERY_ENABLED, false), wifiConnected(),
                snapshot.authenticated5555(), consentPaused)) return;
        mainHandler.removeCallbacks(consentRetry);
        mainHandler.postDelayed(consentRetry, AdbRecoveryPolicy.CONSENT_RETRY_MS);
    }

    private void cancelConsentRetry() {
        mainHandler.removeCallbacks(consentRetry);
    }

    private void blocked(String reason) {
        blocked(reason, true);
    }

    private void blocked(String reason, boolean requireAuthorizedIdentity) {
        if (deferForPrerequisite(requireAuthorizedIdentity)) return;
        cancelConsentRetry();
        closeDiscovery();
        if (coordinator.snapshot().authenticated5555()) {
            coordinator.begin(true, SystemClock.elapsedRealtime());
        }
        coordinator.stage(AdbRecoverySnapshot.Stage.BLOCKED);
        publish();
        log.log("adb_recovery_blocked", "reason", reason);
    }

    private void applyDisabled() {
        AdbAuthorizationSession.RequestSnapshot request = LocalAdbClient.AUTHORIZATION.pendingFirstOpen();
        if (request != null) LocalAdbClient.AUTHORIZATION.finishForegroundPermissions(request.requestId);
        firstOpen = null;
        if (tlsCleanupPending || state.getBoolean(TLS_OWNED, false)) clearTlsOwnership("recovery_disabled");
        oem.cancel(this, "disabled", false);
        oemAttempt = null;
        cancelConsentRetry();
        closeDiscovery();
        if (tlsCleanupPending || state.getBoolean(TLS_OWNED, false)) ensureNetworkCallback();
        else removeNetworkCallback();
        consentPaused = false;
        coordinator.configure(false);
        publish();
        log.log("adb_recovery_disabled");
    }

    private void publish() {
        try {
            listener.onAdbRecoverySnapshot(coordinator.snapshot());
        } catch (Throwable error) {
            failure("adb_snapshot_listener_failed", "publish_snapshot", error);
        }
    }

    private synchronized void closeDiscovery() {
        discoveryGeneration++;
        if (discovery != null) discovery.close();
        discovery = null;
    }

    private boolean deferForPrerequisite() {
        return deferForPrerequisite(true);
    }

    /** Only the proof/OEM first-opening path passes false; every other write still needs a key. */
    private boolean deferForPrerequisite(boolean requireAuthorizedIdentity) {
        if (closed) return true;
        if (!settings.getBoolean(RECOVERY_ENABLED, false)) {
            applyDisabled();
            return true;
        }
        boolean pending = LocalAdbClient.AUTHORIZATION.pending();
        AdbRecoverySnapshot.Stage prerequisite = AdbRecoveryPolicy.prerequisite(pending,
                !pending && LocalAdbClient.hasAuthorizedIdentity(context, log::log),
                requireAuthorizedIdentity);
        if (prerequisite != null) {
            waitForPrerequisite(prerequisite);
            return true;
        }
        if (operation != null && operation.cancelled()) {
            enqueue(Reason.RECONFIGURE);
            return true;
        }
        lastPrerequisite = null;
        return false;
    }

    private boolean deferForWifiPermissions() {
        if (deferForPrerequisite()) return true;
        if (AppPermissionProvisioner.hasWriteSecureSettings(context)) return false;
        waitForPrerequisite(AdbRecoverySnapshot.Stage.WAITING_FOR_PERMISSIONS);
        return true;
    }

    /**
     * ADB answered but this key is not registered: start the standard RSA registration so the
     * user can approve it. The in-memory cycle guard only stops a request loop inside this process;
     * a restarted process may prompt once again until the key is approved (owner decision).
     */
    private void requestFirstRegistration() {
        if (LocalAdbClient.hasAuthorizedIdentity(context)) return;
        long cycle = coordinator.snapshot().cycleId();
        if (cycle == registrationCycle) return;
        AdbAuthorizationSession.RequestSnapshot current = LocalAdbClient.AUTHORIZATION.foregroundSnapshot();
        if (current != null && current.isActive()) return;
        registrationCycle = cycle;
        // Leave the held recovery admission first; the registration itself preempts background ADB.
        mainHandler.post(() -> {
            if (closed || !settings.getBoolean(RECOVERY_ENABLED, false)
                    || LocalAdbClient.AUTHORIZATION.foregroundSnapshot() != current
                    || coordinator.snapshot().cycleId() != cycle) return;
            try {
                AdbAuthorizationSession.Submission submission = ForegroundAdbAuthorization.request(
                        context, LocalAdbClient.PromptMode.AUTO_ONCE, ForegroundAdbAuthorization.FIRST_OPEN);
                log.log("adb_recovery_registration_requested", "cycle", cycle,
                        "request_id", submission.snapshot.requestId,
                        "disposition", submission.disposition.name());
            } catch (RuntimeException error) {
                failure("adb_recovery_registration_failed", "foreground_rsa_request", error,
                        "cycle", cycle);
            }
        });
    }

    private void waitForPrerequisite(AdbRecoverySnapshot.Stage stage) {
        cancelConsentRetry();
        closeDiscovery();
        coordinator.waitForPrerequisite(stage);
        if (lastPrerequisite != stage) {
            lastPrerequisite = stage;
            log.log("adb_recovery_deferred", "reason", stage);
        }
        publish();
    }

    private void execute(Runnable action) {
        if (closed) return;
        try {
            worker.execute(() -> {
                try { action.run(); }
                catch (RuntimeException | Error error) {
                    failure("adb_recovery_worker_failed", "worker_action", error);
                    throw error;
                }
            });
        } catch (RejectedExecutionException error) {
            failure("adb_recovery_worker_failed", "submit_action", error, "closed", closed);
        }
    }

    private void failure(String event, String operationName, Throwable error, Object... fields) {
        AdbRecoveryDiagnostics.failure(log::log, event, operationName, error, fields);
    }

    private static final class SettingResult {
        final boolean verified;
        final int before;
        final int readback;
        final boolean wrote;

        SettingResult(boolean verified, int before, int readback, boolean wrote) {
            this.verified = verified;
            this.before = before;
            this.readback = readback;
            this.wrote = wrote;
        }

        boolean transitionedTo(int value) {
            return verified && wrote && before != value && readback == value;
        }
    }

    private static final class PreferenceStore implements AdbRecoveryCoordinator.Store {
        private final SharedPreferences preferences;
        PreferenceStore(SharedPreferences preferences) { this.preferences = preferences; }
        @Override public long cycleId() { return preferences.getLong(CYCLE_ID, 0L); }
        @Override public boolean cycleActive() {
            return preferences.getBoolean(CYCLE_ACTIVE, false);
        }
        @Override public boolean hintSuppressed() {
            return preferences.getBoolean(HINT_SUPPRESSED, false);
        }
        @Override public void save(long id, boolean active, boolean suppressed) {
            preferences.edit().putLong(CYCLE_ID, id).putBoolean(CYCLE_ACTIVE, active)
                    .putBoolean(HINT_SUPPRESSED, suppressed).commit();
        }
    }
}
