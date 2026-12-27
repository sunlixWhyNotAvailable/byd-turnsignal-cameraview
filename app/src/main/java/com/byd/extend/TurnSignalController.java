package com.byd.extend;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

final class TurnSignalController {
    private static final long PING_MS = 5_000;
    private static final long HELPER_READINESS_TIMEOUT_MS = 3_000;
    private static final long HELPER_READINESS_INTERVAL_MS = 250;
    private static final long RETRY_BACKOFF_MS = 30_000;
    private static final Object LAUNCH_LOCK = new Object();
    static final String KEY_HELPER_NAMESPACE_MIGRATED = "helper_namespace_extend";

    private final Context context;
    private final boolean cameraRuntimeHost;
    private final Handler handler;
    private final Handler steeringMainHandler = new Handler(Looper.getMainLooper());
    private final Consumer<String> shellEventSink;
    private final BiConsumer<String, Object[]> eventSink;
    private final SharedPreferences settings;
    private final SharedPreferences.OnSharedPreferenceChangeListener motionTelemetrySettingsChanged =
            (preferences, key) -> {
                if ("motion_monitoring_enabled".equals(key))
                    configureMotionTelemetry(preferences.getBoolean(key, false));
                if (TaskMonitorLink.SETTING.equals(key)) configureTaskMonitor();
            };
    private final AvasAudioLibrary avasLibrary;
    private final String apkMarker;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Consumer<String> enginePackInstalled = this::onEnginePackInstalled;

    private void onEnginePackInstalled(String key) {
        if (stopped || !key.startsWith("engine-")) return;
        try {
            worker.execute(() -> {
                IBinder value = healthyHelper();
                if (stopped || value == null) return;
                try { provisionEnginePack(value, avasLibrary.loadConfig().engine.packId); }
                catch (Exception failure) {
                    confirmedAvas = null;
                    emit("avas_engine_pack_transfer_error", "pack", key, "error", Log.getStackTraceString(failure));
                }
            });
        } catch (RejectedExecutionException ignored) { /* Controller has already stopped. */ }
    }
    private final ExecutorService reverseHideWorker = Executors.newSingleThreadExecutor(r -> new Thread(r, "reverse-hide"));
    private volatile int closingReverseRequestId;
    private java.util.concurrent.CompletableFuture<LocalAdbClient.Result> cameraLaunch, avmLaunch;
    private long cameraLaunchGeneration;
    private boolean avmLaunchReplacement;
    private volatile boolean terminatePendingLaunches;
    private final AtomicReference<Runnable> pendingReverseSteering = new AtomicReference<>();
    private final ReverseOverlayVisibilityGate reverseVisibilityGate =
            new ReverseOverlayVisibilityGate();
    private final Binder controllerToken = new Binder();
    private final Binder callback = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code != TurnSignalShellProtocol.CB_EVENT) return false;
            data.enforceInterface(TurnSignalShellProtocol.CALLBACK_DESCRIPTOR);
            acceptShellEvent(data.readString());
            return true;
        }
    };
    private final Binder cameraCallback = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code != CameraShellProtocol.CB_EVENT) return false;
            data.enforceInterface(CameraShellProtocol.CALLBACK_DESCRIPTOR);
            acceptShellEvent(data.readString());
            return true;
        }
    };
    private final HelperUpdateWatch updateWatch;
    private final AtomicBoolean healthQueued = new AtomicBoolean();
    private final Runnable pingRunnable = new Runnable() {
        @Override
        public void run() {
            if (!stopped && healthQueued.compareAndSet(false, true)) worker.execute(() -> {
                try { checkHealth(); }
                finally { healthQueued.set(false); }
            });
            if (!stopped) handler.postDelayed(this, PING_MS);
        }
    };

    private volatile boolean stopped;
    private volatile boolean healthy;
    private volatile boolean rescueButtonsNeeded;
    private ReverseSteeringModelConfig.Selection steeringSelection;
    private ReverseSteeringModelConfig.Capture steeringCapture;
    private ReverseSteeringModelConfig steeringModel;
    private IBinder steeringModelHelper;
    private volatile boolean steeringNeeded;
    private boolean steeringUnavailableSent;
    private boolean musicFocusActive;
    private ReverseSteeringModelConfig.Selection steeringFailureSelection;
    private String steeringFailureMessage = "";
    private ReverseSteeringModelConfig.Selection steeringModelFailureCache;
    private long steeringModelSelectionAt;
    private boolean steeringModelLoadPending;
    private volatile boolean authorizationPending;
    private volatile LocalAdbClient.PromptMode authorizationMode;
    private volatile IBinder helper;
    private volatile IBinder cameraHelper;
    private volatile IBinder avmShell;
    private IBinder.DeathRecipient helperDeathRecipient;
    private IBinder avasSyncedBinder;
    private IBinder confirmedAvas;
    private String confirmedAudioSettings;
    private int confirmedEngineKey;
    private final Set<String> transferredAvasAssets = new HashSet<>();
    private final PendingAvasOperations pendingAvas = new PendingAvasOperations();
    private volatile String desiredAvasAudition = "";
    private volatile String desiredAvasMicrophone = "";
    private IBinder.DeathRecipient cameraHelperDeathRecipient;
    private IBinder.DeathRecipient avmShellDeathRecipient;
    private long cameraHelperEpoch;
    private volatile long cameraHelperInvalidationGeneration;
    private long avmShellEpoch;
    private volatile int stockAvmRetryRequestId;
    private volatile int stockAvmRetryAttempt;
    private volatile boolean stockAvmRetryActive;
    private volatile boolean stockAvmResetInProgress;
    private String lastAvmPingFailure = "";
    private StockAvmOpenState activeStockAvmOpen;
    private boolean cameraRecoveryPending;
    private final PendingOverlay[] pendingOverlays =
            new PendingOverlay[CameraOverlayProfile.COUNT];
    private volatile int pendingReverseRequestId;
    private volatile ReversePreparation reversePreparation;
    // Only the existing worker admits preparation and releases its resources.
    private volatile ReversePreparation reverseResourceOwner;
    private IBinder reverseResourceHelper;
    private volatile long reverseResourceEpoch;
    private volatile Consumer<ReverseSurfaces> pendingReverseSurfaceSink;
    private volatile IBinder pendingReverseHelper;
    private volatile long pendingReverseHelperEpoch;
    private volatile boolean pendingReverseClusterExpected;
    private long lastLaunchFailureAt;
    private boolean launchFailureWasTransport;
    private volatile String automaticAuthorizationBlockedFor = "";
    private volatile boolean automaticAuthorizationBlockReported;
    private volatile String primaryError = "helper_not_started";

    TurnSignalController(
            Context context,
            Handler handler,
            Consumer<String> shellEventSink,
            BiConsumer<String, Object[]> eventSink) {
        this.context = context.getApplicationContext();
        cameraRuntimeHost = this.context instanceof CameraRuntimeContext;
        this.handler = handler;
        this.shellEventSink = shellEventSink;
        this.eventSink = eventSink;
        updateWatch = new HelperUpdateWatch(handler, (required, operation) -> {
            if (!stopped) emit("helper_update_restart", "required", required, "operation", operation);
        });
        settings = this.context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        settings.registerOnSharedPreferenceChangeListener(motionTelemetrySettingsChanged);
        avasLibrary = cameraRuntimeHost ? null : new AvasAudioLibrary(this.context, settings);
        apkMarker = currentApkMarker(this.context);
        if (!cameraRuntimeHost) migrateLegacyLatchState();
        if (!cameraRuntimeHost) OptionalPacks.get(this.context).addInstalledListener(enginePackInstalled);
    }

    void start() {
        if (cameraRuntimeHost) return;
        if (LegacySettingsImporter.blocksRuntime(context)) {
            emit("runtime_blocked", "reason", "legacy_handover");
            return;
        }
        worker.execute(() -> ensureRunning(LocalAdbClient.PromptMode.NEVER, false));
        handler.postDelayed(pingRunnable, PING_MS);
    }

    void configureLogging() {
        if (stopped) return;
        worker.execute(() -> {
            if (stopped) return;
            configureExistingLogger(helper, TurnSignalShellProtocol.DESCRIPTOR,
                    TurnSignalShellProtocol.TX_CONFIGURE_LOGGING);
            configureExistingLogger(cameraHelper, CameraShellProtocol.DESCRIPTOR,
                    CameraShellProtocol.TX_CONFIGURE_LOGGING);
            configureExistingLogger(avmShell, StockAvmShellProtocol.DESCRIPTOR,
                    StockAvmShellProtocol.TX_CONFIGURE_LOGGING);
        });
    }

    private void configureExistingLogger(IBinder value, String descriptor, int code) {
        if (value == null) return;
        try { transactLogging(value, descriptor, code); }
        catch (Throwable failure) {
            emit("logging_config_error", "source", descriptor, "error", summary(failure));
        }
    }

    private void transactLogging(IBinder value, String descriptor, int code) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(descriptor);
            data.writeInt(settings.getBoolean(DiagnosticLogPolicy.PREF_ENABLED, false) ? 1 : 0);
            requireTransact(value, code, data, reply);
        } finally { data.recycle(); reply.recycle(); }
    }

    void shutdown(boolean terminateShells) {
        shutdown(terminateShells, false);
    }

    void shutdownKeepingAvas() {
        shutdown(false, true);
    }

    private void shutdown(boolean terminateShells, boolean keepAvas) {
        cancelReversePreparation(0);
        cancelReverseOverlayShows(0, -1, 0, "controller_shutdown");
        for (ReverseOverlayVisibilityGate.Show canceled
                : reverseVisibilityGate.close()) {
            finishCanceledReverseShow(canceled, "controller_shutdown");
        }
        synchronized (this) {
            stopped = true;
            terminatePendingLaunches |= terminateShells || keepAvas;
            desiredAvasAudition = "";
            desiredAvasMicrophone = "";
        }
        settings.unregisterOnSharedPreferenceChangeListener(motionTelemetrySettingsChanged);
        if (!cameraRuntimeHost) OptionalPacks.get(context).removeInstalledListener(enginePackInstalled);
        pendingAvas.clear();
        handler.removeCallbacks(pingRunnable);
        updateWatch.clear();
        // Foreground RSA belongs to the process session, not this controller's lifetime.
        StockAvmOpenState canceledOpen = cancelStockAvmOpen(0);
        if (keepAvas) {
            shutdownTurnHelperKeepingAvas();
            shutdownCameraHelper();
        } else if (terminateShells) {
            shutdownTurnHelper();
            shutdownCameraHelper();
        } else if (cameraRuntimeHost) {
            for (CameraOverlayProfile profile : CameraOverlayProfile.values()) {
                closeCameraOverlayNow(profile.id, "controller_shutdown");
            }
            try {
                worker.execute(() -> {
                    if (!closeReverseOverlayNow("controller_shutdown", reverseResourceOwner)) shutdownCameraHelper();
                });
            } catch (RejectedExecutionException ignored) {
                // A previous shutdown has already queued the final cleanup.
            }
        }
        clearHelper(null);
        clearCameraHelper(null);
        healthy = false;
        try {
            if (canceledOpen != null) {
                queueStockAvmCleanup(canceledOpen, "controller_shutdown");
            }
            if (terminateShells || keepAvas) {
                worker.execute(this::shutdownAvmShell);
            } else if (cameraRuntimeHost && canceledOpen == null) {
                worker.execute(() -> closeStockAvmNow("controller_shutdown"));
            }
        } catch (RejectedExecutionException ignored) {
            // The worker may already be draining after a repeated shutdown call.
        }
        worker.shutdown();
        reverseHideWorker.shutdown();
    }

    void setRecoveryEnabled(boolean enabled) {
        if (enabled && LegacySettingsImporter.blocksRuntime(context)) {
            emit("runtime_blocked", "reason", "legacy_handover");
            enabled = false;
        }
        IBinder value = helper;
        if (value != null && value.isBinderAlive()) {
            try {
                transactAttach(value, enabled);
                emit("helper_recovery_configured", "enabled", enabled);
                return;
            } catch (Throwable error) {
                emit("helper_recovery_config_failed", "enabled", enabled,
                        "error", summary(error));
            }
        }
        if (enabled) worker.execute(
                () -> ensureRunning(LocalAdbClient.PromptMode.NEVER, false));
    }

    void configure(
            boolean enabled, float outward, float center, int delayMs, int maxSpeedKph) {
        settings.edit()
                .putBoolean("guard_enabled", enabled)
                .putFloat("outward_deg", outward)
                .putFloat("center_deg", center)
                .putInt("correction_delay_ms", delayMs)
                .putInt("max_speed_kph", maxSpeedKph)
                .apply();
        GuardRecovery.schedule(context);
        applyGuard(enabled, outward, center, delayMs, maxSpeedKph);
    }

    void applyGuard(
            boolean enabled, float outward, float center, int delayMs, int maxSpeedKph) {
        worker.execute(() -> {
            if (!sendConfig(enabled, outward, center, delayMs, maxSpeedKph)) {
                ensureRunning(LocalAdbClient.PromptMode.NEVER, false);
            }
        });
    }

    void configureMusic(boolean enabled) {
        settings.edit().putBoolean("music_visualizer_enabled", enabled).apply();
        applyMusic(enabled);
    }

    void configureMusic(boolean enabled, boolean captureFocusOnOpen,
            boolean engineVisualizationEnabled) {
        settings.edit()
                .putBoolean("music_visualizer_enabled", enabled)
                .putBoolean("music_capture_focus_on_open", captureFocusOnOpen)
                .putBoolean("music_engine_visualization_enabled", engineVisualizationEnabled)
                .apply();
        applyMusic(enabled, captureFocusOnOpen, engineVisualizationEnabled);
    }

    void applyMusic(boolean enabled) {
        applyMusic(enabled,
                settings.getBoolean("music_capture_focus_on_open", true),
                settings.getBoolean("music_engine_visualization_enabled", false));
    }

    void applyMusic(boolean enabled, boolean captureFocusOnOpen,
            boolean engineVisualizationEnabled) {
        worker.execute(() -> {
            if (!sendMusicConfig(enabled, captureFocusOnOpen, engineVisualizationEnabled)) {
                ensureRunning(LocalAdbClient.PromptMode.NEVER, false);
            }
        });
    }

    void noteMusicForegroundPackage(String packageName) {
        worker.execute(() -> {
            IBinder value = helper;
            if (!healthy || value == null || !value.isBinderAlive()) return;
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
                data.writeString(packageName);
                requireTransact(value, TurnSignalShellProtocol.TX_MUSIC_FOREGROUND, data, reply);
            } catch (Exception failure) {
                // An observation must not launch a helper or interrupt camera/guard work.
                emit("music_foreground_failed", "operation", "TX_MUSIC_FOREGROUND",
                        "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure));
            } finally { data.recycle(); reply.recycle(); }
        });
    }

    boolean dispatchMusicMediaKey(String foregroundPackage, int rawKeyCode, int action,
            int repeatCount, long downTime, long eventTime) {
        IBinder value = helper;
        if (!healthy || value == null || !value.isBinderAlive()) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeString(foregroundPackage);
            data.writeInt(rawKeyCode);
            data.writeInt(action);
            data.writeInt(repeatCount);
            data.writeLong(downTime);
            data.writeLong(eventTime);
            requireTransact(value, TurnSignalShellProtocol.TX_DISPATCH_MUSIC_KEY, data, reply);
            int handled = reply.readInt();
            if (handled != 0 && handled != 1) {
                throw new IllegalStateException("invalid media-key reply");
            }
            return handled == 1;
        } catch (Throwable error) {
            emit("music_media_key_binder_error", "operation", "dispatch_music_media_key",
                    "raw_key", rawKeyCode, "action", action,
                    "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
            clearHelper(value);
            healthy = false;
            primaryError = "music_key_binder_error: " + summary(error);
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    boolean isHealthy() {
        if (cameraRuntimeHost) return !stopped;
        IBinder value = helper;
        return healthy && value != null && value.isBinderAlive();
    }

    IBinder steeringReplayEndpoint() {
        IBinder value = helper;
        return healthy && value != null && value.isBinderAlive() ? value : null;
    }

    void requestLegacyAccessibilityRestart(String reference) {
        worker.execute(() -> {
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                IBinder endpoint = steeringReplayEndpoint();
                if (endpoint == null) throw new IllegalStateException("accessibility restart helper is not connected");
                data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
                data.writeString(reference);
                requireTransact(endpoint, TurnSignalShellProtocol.TX_LEGACY_ACCESSIBILITY_RESTART, data, reply);
            } catch (Exception failure) {
                emit("legacy_accessibility_restart", "status", "transport_failed",
                        "correlation_id", reference, "error", android.util.Log.getStackTraceString(failure));
            } finally {
                data.recycle();
                reply.recycle();
            }
        });
    }

    void replaySteeringKey(IBinder endpoint, java.util.List<android.view.KeyEvent> events,
            long start, long streamId, boolean end) {
        worker.execute(() -> {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                if (endpoint != steeringReplayEndpoint()) {
                    throw new IllegalStateException("steering replay helper connection changed");
                }
                data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
                data.writeLong(start);
                data.writeLong(streamId);
                data.writeInt(end ? 1 : 0);
                data.writeInt(events.size());
                for (android.view.KeyEvent event : events) event.writeToParcel(data, 0);
                requireTransact(endpoint, TurnSignalShellProtocol.TX_REPLAY_STEERING_KEY, data, reply);
            } catch (Throwable error) {
                emit("steering_replay", "id", start, "status", "transport_failed",
                        "error", android.util.Log.getStackTraceString(error));
            } finally {
                data.recycle();
                reply.recycle();
            }
        });
    }

    void configureParkingRadar(boolean anyEnabled) {
        settings.edit().putBoolean("parking_any_enabled", anyEnabled).apply();
        applyParkingRadar(anyEnabled);
    }

    void applyParkingRadar(boolean anyEnabled) {
        worker.execute(() -> {
            if (!sendParkingRadarConfig(anyEnabled)) {
                ensureRunning(LocalAdbClient.PromptMode.NEVER, false);
            }
        });
    }

    void configureAvas(boolean heartbeat) {
        worker.execute(() -> {
            if (stopped) return;
            IBinder value = healthyHelper();
            if (value == null) {
                ensureRunning(LocalAdbClient.PromptMode.NEVER, false);
                value = healthyHelper();
            }
            if (value == null) {
                if (stopped) return;
                if (deferPendingAvasConfiguration()) return;
                emitAvasError("config", null, null, "helper_unavailable");
                return;
            }
            if (heartbeat && value == confirmedAvas
                    && settings.getString(AvasAudioLibrary.PREF_CONFIG, "").equals(confirmedAudioSettings)
                    && engineKey() == confirmedEngineKey) return;
            syncAvas(value);
        });
    }

    private void configureTaskMonitor() {
        if (stopped || cameraRuntimeHost) return;
        try {
            worker.execute(() -> {
                IBinder value = healthyHelper();
                if (!stopped && value != null) TaskMonitorLink.configure(value, settings);
            });
        } catch (RejectedExecutionException error) {
            emit("task_monitor_error", "operation", "configure", "error",
                    com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
        }
    }

    private void configureMotionTelemetry(boolean enabled) {
        if (stopped || cameraRuntimeHost) return;
        try {
            worker.execute(() -> {
                if (stopped) return;
                IBinder value = helper;
                if (!healthy || value == null || !value.isBinderAlive()) return;
                try {
                    transactMotionTelemetry(value, enabled);
                } catch (Throwable failure) {
                    clearHelper(value);
                    healthy = false;
                    primaryError = "motion_telemetry_config_failed: " + summary(failure);
                    emit("helper_ping_failed", "error", primaryError);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Shutdown owns the helper link after the worker begins draining.
        }
    }

    void configureCalls(boolean needed) {
        rescueButtonsNeeded = needed;
        worker.execute(() -> {
            if (stopped) return;
            IBinder value = healthyHelper();
            if (value == null && rescueButtonsNeeded) {
                ensureRunning(LocalAdbClient.PromptMode.NEVER, false);
                value = healthyHelper();
            }
            if (value != null) syncRescueConfig(value);
        });
    }

    void configureHazardThanks() {
        if (stopped || cameraRuntimeHost) return;
        try {
            worker.execute(() -> {
                if (stopped) return;
                IBinder value = healthyHelper();
                if (value == null && HazardThanksSettings.enabled(settings)) {
                    ensureRunning(LocalAdbClient.PromptMode.NEVER, false);
                    value = healthyHelper();
                }
                if (value == null) return;
                try {
                    transactHazardThanksConfig(value);
                } catch (Exception failure) {
                    emit("hazard_thanks_config_failed", "error", Log.getStackTraceString(failure));
                }
            });
        } catch (RejectedExecutionException failure) {
            emit("hazard_thanks_config_failed", "error", Log.getStackTraceString(failure));
        }
    }

    void startHazardThanks(String source, long requestedAtMs) {
        IBinder owner = healthyHelper();
        if (stopped || owner == null || !HazardThanksSettings.enabled(settings)) {
            emit("hazard_thanks_rejected", "reason", stopped ? "controller_stopped"
                    : !HazardThanksSettings.enabled(settings) ? "disabled" : "helper_not_ready",
                    "source_button", source, "helper_error", primaryError);
            return;
        }
        try {
            worker.execute(() -> {
                // A gesture belongs to the helper that received it; never replay after recovery.
                if (stopped || healthyHelper() != owner || !HazardThanksSettings.enabled(settings)) {
                    emit("hazard_thanks_rejected", "reason", "gesture_owner_changed",
                            "source_button", source);
                    return;
                }
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
                    data.writeString(source == null ? "" : source);
                    data.writeLong(requestedAtMs);
                    requireTransact(owner, TurnSignalShellProtocol.TX_START_HAZARD_THANKS, data, reply);
                } catch (Exception failure) {
                    emit("hazard_thanks_start_failed", "source_button", source,
                            "error", Log.getStackTraceString(failure));
                } finally { data.recycle(); reply.recycle(); }
            });
        } catch (RejectedExecutionException failure) {
            emit("hazard_thanks_start_failed", "source_button", source,
                    "error", Log.getStackTraceString(failure));
        }
    }

    void startAvasManual(String profileId) {
        requireAvasProfile(profileId);
        desiredAvasAudition = "";
        worker.execute(() -> startAvasManualNow(profileId));
    }

    void startAvasEngine() {
        worker.execute(() -> dispatchAvasEngineNow(false));
    }

    void toggleAvasEngine() {
        worker.execute(() -> dispatchAvasEngineNow(true));
    }

    void stopAvasEngine() {
        worker.execute(() -> {
            IBinder value = healthyHelper();
            if (value == null) {
                emitAvasError("engine_stop", "engine", null, "helper_unavailable");
                return; // Stop never creates a helper.
            }
            try {
                transactNoArgs(value, TurnSignalShellProtocol.TX_STOP_AVAS_ENGINE);
            } catch (Throwable error) {
                emitAvasError("engine_stop", "engine", null, summary(error));
                clearHelper(value);
            }
        });
    }

    void startAvasAudition(String profileId, String assetId, String sessionId) {
        requireAvasProfile(profileId);
        if (!TurnSignalShellProtocol.isAvasAssetAllowed(assetId)
                || !TurnSignalShellProtocol.isAvasSessionAllowed(sessionId)) {
            throw new IllegalArgumentException("invalid AVAS audition identity");
        }
        desiredAvasAudition = sessionId;
        worker.execute(() -> {
            if (stopped || !sessionId.equals(desiredAvasAudition)) return;
            try {
                AvasConfig config = avasLibrary.loadConfig();
                AvasConfig.Profile profile = config.profile(profileId);
                IBinder value = healthyHelper();
                if (value == null) {
                    ensureRunning(LocalAdbClient.PromptMode.NEVER, false);
                    value = healthyHelper();
                }
                if (stopped || !sessionId.equals(desiredAvasAudition)) return;
                if (value == null) throw new IllegalStateException("helper_unavailable");
                if (!ensureAvasAsset(value, profileId, profile.assets, assetId)) {
                    throw new IllegalStateException("asset_transfer_failed");
                }
                if (!sessionId.equals(desiredAvasAudition)) return;
                config = avasLibrary.loadConfig();
                transactAvasConfig(value, config);
                if (!sessionId.equals(desiredAvasAudition)) return;
                Parcel data = Parcel.obtain(), reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
                    data.writeString(profileId);
                    data.writeString(assetId);
                    data.writeString(sessionId);
                    requireTransact(value, TurnSignalShellProtocol.TX_START_AVAS_AUDITION, data, reply);
                } finally { data.recycle(); reply.recycle(); }
            } catch (Throwable error) {
                emit("avas_error", "stage", "audition", "profile_id", profileId,
                        "asset_id", assetId, "session_id", sessionId, "error", summary(error));
            }
        });
    }

    void stopAvasAudition(String sessionId) {
        if (!TurnSignalShellProtocol.isAvasSessionAllowed(sessionId)) return;
        if (sessionId.equals(desiredAvasAudition)) desiredAvasAudition = "";
        if (stopped) return;
        worker.execute(() -> {
            IBinder value = healthyHelper();
            if (value == null) return;
            try {
                transactAvasProfile(value, TurnSignalShellProtocol.TX_STOP_AVAS_AUDITION, sessionId);
            } catch (Throwable error) {
                emit("avas_error", "stage", "audition_stop", "session_id", sessionId,
                        "error", summary(error));
            }
        });
    }

    /** Takes ownership of the app-owned bounded PCM read pipe until Binder transfer finishes. */
    void startAvasMicrophone(String sessionId, ParcelFileDescriptor pcmReadFd,
            int format, int volume) {
        if (!TurnSignalShellProtocol.isAvasSessionAllowed(sessionId)
                || !TurnSignalShellProtocol.isAvasMicrophoneFormatAllowed(format)
                || !TurnSignalShellProtocol.isAvasMicrophoneVolumeAllowed(volume)
                || pcmReadFd == null) {
            closeDescriptor(pcmReadFd);
            avasMicrophoneStatus(sessionId, "error", "invalid_microphone_request");
            return;
        }
        desiredAvasMicrophone = sessionId;
        try {
            worker.execute(() -> startAvasMicrophoneNow(
                    sessionId, pcmReadFd, format, volume));
        } catch (RuntimeException failure) {
            closeDescriptor(pcmReadFd);
            if (sessionId.equals(desiredAvasMicrophone)) desiredAvasMicrophone = "";
            avasMicrophoneStatus(sessionId, "error", summary(failure));
        }
    }

    void setAvasMicrophoneVolume(String sessionId, int volume) {
        if (!TurnSignalShellProtocol.isAvasSessionAllowed(sessionId)
                || !TurnSignalShellProtocol.isAvasMicrophoneVolumeAllowed(volume)) {
            avasMicrophoneStatus(sessionId, "error", "invalid_microphone_volume");
            return;
        }
        if (stopped) return;
        try {
            worker.execute(() -> {
                IBinder value = healthyHelper();
                if (value == null) {
                    avasMicrophoneStatus(sessionId, "error", "helper_unavailable");
                    return;
                }
                try {
                    Parcel data = Parcel.obtain(), reply = Parcel.obtain();
                    try {
                        data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
                        data.writeString(sessionId);
                        data.writeInt(volume);
                        requireTransact(value,
                                TurnSignalShellProtocol.TX_SET_AVAS_MICROPHONE_VOLUME, data, reply);
                    } finally { data.recycle(); reply.recycle(); }
                } catch (Throwable error) {
                    avasMicrophoneStatus(sessionId, "error", summary(error));
                    clearHelper(value);
                }
            });
        } catch (RuntimeException failure) {
            avasMicrophoneStatus(sessionId, "error", summary(failure));
        }
    }

    void stopAvasMicrophone(String sessionId) {
        if (!TurnSignalShellProtocol.isAvasSessionAllowed(sessionId)) return;
        if (sessionId.equals(desiredAvasMicrophone)) desiredAvasMicrophone = "";
        if (stopped) return;
        try {
            worker.execute(() -> {
                IBinder value = healthyHelper();
                if (value == null) {
                    avasMicrophoneStatus(sessionId, "error", "helper_unavailable");
                    return;
                }
                try {
                    transactAvasProfile(value,
                            TurnSignalShellProtocol.TX_STOP_AVAS_MICROPHONE, sessionId);
                } catch (Throwable error) {
                    avasMicrophoneStatus(sessionId, "error", summary(error));
                    clearHelper(value);
                }
            });
        } catch (RuntimeException failure) {
            avasMicrophoneStatus(sessionId, "error", summary(failure));
        }
    }

    private void startAvasMicrophoneNow(String sessionId, ParcelFileDescriptor pcmReadFd,
            int format, int volume) {
        try (ParcelFileDescriptor descriptor = pcmReadFd) {
            if (stopped || !sessionId.equals(desiredAvasMicrophone)) {
                avasMicrophoneStatus(sessionId, "stopped", "request_superseded");
                return;
            }
            IBinder value = healthyHelper();
            if (value == null) {
                ensureRunning(LocalAdbClient.PromptMode.NEVER, false);
                value = healthyHelper();
            }
            if (value == null) throw new IllegalStateException("helper_unavailable");
            if (!sessionId.equals(desiredAvasMicrophone)) {
                avasMicrophoneStatus(sessionId, "stopped", "request_superseded");
                return;
            }
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
                data.writeString(sessionId);
                descriptor.writeToParcel(data, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                data.writeInt(format);
                data.writeInt(volume);
                requireTransact(value,
                        TurnSignalShellProtocol.TX_START_AVAS_MICROPHONE, data, reply);
            } finally { data.recycle(); reply.recycle(); }
        } catch (Throwable failure) {
            if (sessionId.equals(desiredAvasMicrophone)) desiredAvasMicrophone = "";
            avasMicrophoneStatus(sessionId, "error", summary(failure));
        }
    }

    private void avasMicrophoneStatus(String sessionId, String state, String error) {
        if (!TurnSignalShellProtocol.isAvasSessionAllowed(sessionId)) return;
        try {
            JSONObject event = new JSONObject().put("kind", "avas_microphone_status")
                    .put("session_id", sessionId).put("state", state);
            if (error != null && !error.isEmpty()) event.put("error", error);
            String line = event.toString();
            shellEventSink.accept(line);
            emit("avas_microphone_status", "session_id", sessionId,
                    "state", state, "error", error == null ? "" : error);
        } catch (Throwable ignored) {
        }
    }

    private static void closeDescriptor(ParcelFileDescriptor descriptor) {
        if (descriptor == null) return;
        try { descriptor.close(); } catch (Exception ignored) {}
    }

    void stopAvasManual(String profileId) {
        requireAvasProfile(profileId);
        worker.execute(() -> {
            IBinder value = healthyHelper();
            if (value == null) {
                emitAvasError("manual_stop", profileId, null, "helper_unavailable");
                return; // Stop never creates a helper.
            }
            try {
                transactAvasProfile(value, TurnSignalShellProtocol.TX_STOP_AVAS_MANUAL, profileId);
            } catch (Throwable error) {
                emitAvasError("manual_stop", profileId, null, summary(error));
                reportAvasStatus(value);
            }
        });
    }

    void reportAvasStatus() {
        worker.execute(() -> {
            if (stopped) return;
            IBinder value = healthyHelper();
            if (value == null) {
                if (stopped) return;
                if (deferPendingAvasStatus()) return;
                emitAvasError("status", null, null, "helper_unavailable");
                return;
            }
            reportAvasStatus(value);
        });
    }

    void setManualState(int payload) {
        if (payload < 0 || payload > 3) throw new IllegalArgumentException("payload not whitelisted");
        worker.execute(() -> {
            if (!healthy || !transactManual(payload)) {
                emitUnavailable("manual_turn_state_rejected");
            }
        });
    }

    void openStockAvm(
            Surface surface, int viewpoint, boolean horizontal, boolean stockDewarp, int requestId,
            Consumer<Surface> inputSurfaceSink) {
        if (requestId <= 0) {
            surface.release();
            throw new IllegalArgumentException("camera request id required");
        }
        if (!StockAvmPreview.isAllowedViewpoint(viewpoint)) {
            surface.release();
            throw new IllegalArgumentException("viewpoint not whitelisted");
        }
        StockAvmOpenState openState = beginStockAvmOpen(requestId);
        Runnable readConfig = () -> readCameraConfigAndOpen(
                openState, surface, viewpoint, horizontal, stockDewarp,
                requestId, inputSurfaceSink);
        try {
            // The app callback needs its main thread; keep the helper runtime handler free for IPC.
            if (cameraRuntimeHost) worker.execute(readConfig);
            else if (!handler.post(readConfig)) throw new IllegalStateException("main handler rejected task");
        } catch (RuntimeException error) {
            surface.release();
            cancelStockAvmOpen(openState);
            emit("camera_error", "renderer", "stock_avm_shell",
                    "stage", "config_main_handler_unavailable",
                    "viewpoint", viewpoint, "request_id", requestId,
                    "error", StockAvmShellProtocol.diagnostic(error));
        }
    }

    private void readCameraConfigAndOpen(
            StockAvmOpenState openState, Surface surface, int viewpoint,
            boolean horizontal, boolean stockDewarp,
            int requestId, Consumer<Surface> inputSurfaceSink) {
        if (isStockAvmCanceled(openState)) {
            surface.release();
            return;
        }
        final StockAvmPreview.Config config;
        try {
            config = cameraRuntimeHost ? ((CameraRuntimeContext) context).avmConfig.call()
                    : StockAvmPreview.readConfig(context,
                    (stage, detail) -> emit("stock_avm_config_stage",
                            "stage", stage, "detail", detail));
            emit("camera_config_read", "ok", true,
                    "detail", config.detail(), "viewpoint", viewpoint,
                    "request_id", requestId,
                    "orientation", horizontal ? "horizontal" : "vertical",
                    "dewarp", stockDewarp);
        } catch (Throwable error) {
            String stage = error instanceof StockAvmPreview.StageException
                    ? ((StockAvmPreview.StageException) error).stage : "camera_config_read";
            emit("camera_error", "renderer", "stock_avm_shell",
                    "stage", stage, "view", StockAvmPreview.viewName(viewpoint),
                    "viewpoint", viewpoint, "request_id", requestId,
                    "error", StockAvmShellProtocol.diagnostic(error));
            clearStockAvmOpen(openState);
            surface.release();
            return;
        }
        if (isStockAvmCanceled(openState)) {
            surface.release();
            return;
        }
        try {
            worker.execute(() -> {
            IBinder value = null;
            long epoch = 0;
            boolean transactionComplete = false;
            boolean remoteOpenAttempted = false;
            boolean resetRetried = false;
            Throwable primaryFailure = null;
            try {
                if (isStockAvmCanceled(openState)) return;
                beginStockAvmAttempt(requestId, 1);
                for (int attempt = 0; attempt < 2; attempt++) {
                    try {
                        if (isStockAvmCanceled(openState)) return;
                        value = ensureAvmShell();
                        epoch = avmShellEpoch(value);
                        openState.shell = value;
                        openState.avmEpoch = epoch;
                        openState.cameraEpoch = cameraHelperEpoch;
                        if (stopped || !openState.beginRemoteOpen()) return;
                        remoteOpenAttempted = true;
                        Surface inputSurface = transactAvmOpen(
                                value, surface, viewpoint, horizontal, stockDewarp,
                                requestId, attempt + 1, config, stockAvmCancellation(openState));
                        transactionComplete = true;
                        if (!publishStockAvmInput(
                                openState, inputSurface, inputSurfaceSink)) return;
                        synchronized (openState) {
                            if (isStockAvmCanceled(openState)) return;
                            openState.published.set(true);
                        }
                        boolean inputSurfaceValid = inputSurface.isValid();
                        emit("camera_shell_opened", "viewpoint", viewpoint,
                                "request_id", requestId,
                                "orientation", horizontal ? "horizontal" : "vertical",
                                "dewarp", stockDewarp,
                                "input_surface_valid", inputSurfaceValid,
                                "avm_shell_epoch", epoch);
                        break;
                    } catch (Throwable error) {
                        if (primaryFailure == null) primaryFailure = error;
                        emit("stock_avm_open_attempt_failed", "request_id", requestId,
                                "attempt", attempt + 1, "cancelled", isStockAvmCanceled(openState),
                                "error", StockAvmShellProtocol.diagnostic(error));
                        if (isStockAvmCanceled(openState)
                                || error instanceof StockAvmShellProtocol.RendererConfigurationException
                                || error instanceof StockAvmShellProtocol.BydConfigAccessDeniedException
                                || error instanceof StockAvmShellProtocol.PiConfigurationException
                                || !shouldRetryStockAvm(transactionComplete, resetRetried, stopped)) {
                            throw error;
                        }
                        if (isStockAvmCanceled(openState)) return;
                        resetRetried = true;
                        setStockAvmAttempt(requestId, 2);
                        emit("stock_avm_reset_retry", "request_id", requestId,
                                "viewpoint", viewpoint, "error", StockAvmShellProtocol.diagnostic(error));
                        stockAvmResetInProgress = true;
                        try {
                            if (isStockAvmCanceled(openState)) return;
                            resetAvmShell();
                            if (isStockAvmCanceled(openState)) return;
                        } finally {
                            stockAvmResetInProgress = false;
                        }
                    }
                }
                if (!transactionComplete) {
                    throw new IllegalStateException("stock_avm_open_retry_exhausted");
                }
            } catch (Throwable error) {
                if (primaryFailure != null && primaryFailure != error) {
                    primaryFailure.addSuppressed(error);
                    error = primaryFailure;
                }
                emit("stock_avm_open_failure", "request_id", requestId,
                        "cancelled", isStockAvmCanceled(openState),
                        "error", StockAvmShellProtocol.diagnostic(error));
                boolean shellFailureNotified = false;
                if (isStockAvmCanceled(openState)) return;
                if (!transactionComplete) {
                    if (value == null) {
                        emit("stock_avm_shell_died", "avm_shell_epoch", epoch,
                                "camera_shell_epoch", openState.cameraEpoch,
                                "request_id", requestId, "error", summary(error));
                    } else if (!avmPing(value)) {
                        shellFailureNotified = avmShellLost(value, epoch, summary(error));
                        if (!shellFailureNotified) {
                            emit("stock_avm_shell_died", "avm_shell_epoch", epoch,
                                    "camera_shell_epoch", openState.cameraEpoch,
                                    "request_id", requestId, "error", summary(error));
                        }
                    }
                }
                emit("camera_error", "renderer", "stock_avm_shell",
                        "stage", "avm_shell_launch_or_open",
                        "view", StockAvmPreview.viewName(viewpoint),
                        "viewpoint", viewpoint, "request_id", requestId,
                        "error", StockAvmShellProtocol.diagnostic(error));
            } finally {
                endStockAvmAttempt(requestId);
                surface.release();
                if (!openState.published.get()) {
                    // A thrown input callback or failed reply can follow a successful SDK
                    // open. Retiring local state alone would orphan that remote session.
                    if (remoteOpenAttempted) {
                        queueStockAvmCleanup(openState, "stock_avm_open_not_published");
                    } else {
                        clearStockAvmOpen(openState);
                    }
                }
            }
            });
        } catch (RejectedExecutionException error) {
            surface.release();
            emit("camera_error", "renderer", "stock_avm_shell",
                    "stage", "open_worker_unavailable", "request_id", requestId,
                    "error", StockAvmShellProtocol.diagnostic(error));
            clearStockAvmOpen(openState);
        }
    }

    void closeStockAvm(String reason, int requestId) {
        if (requestId <= 0) return;
        StockAvmOpenState canceledOpen = cancelStockAvmOpen(requestId);
        if (canceledOpen != null) {
            queueStockAvmCleanup(canceledOpen, reason);
            return;
        }
        try {
            worker.execute(() -> closeStockAvmNow(reason, requestId));
        } catch (RejectedExecutionException error) {
            emit("camera_error", "renderer", "stock_avm_shell", "stage", "close",
                    "request_id", requestId, "reason", reason,
                    "camera_shell_epoch", cameraHelperEpoch, "avm_shell_epoch", avmShellEpoch,
                    "error", StockAvmShellProtocol.diagnostic(error));
        }
    }

    void updateCameraVisuals(int cornerRadiusDp, int transparencyPercent) {
        CameraShellProtocol.validateVisualStyle(cornerRadiusDp, transparencyPercent);
        try {
            worker.execute(() -> {
                IBinder value;
                long epoch;
                synchronized (TurnSignalController.this) {
                    value = cameraHelper;
                    epoch = cameraHelper == null ? 0L : cameraHelperEpoch;
                }
                if (value == null || !value.isBinderAlive()) return;
                synchronized (TurnSignalController.this) {
                    if (cameraHelper != value || cameraHelperEpoch != epoch) return;
                }
                try {
                    transactCameraVisuals(value, cornerRadiusDp, transparencyPercent);
                } catch (Throwable error) {
                    emit("camera_shell_visuals_error", "error", summary(error),
                            "camera_helper_epoch", epoch);
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    void recoverCameraHelper() {
        synchronized (this) {
            if (!shouldQueueCameraRecovery(stopped, cameraRecoveryPending)) return;
            cameraRecoveryPending = true;
        }
        worker.execute(() -> {
            try {
                if (!stopped) ensureCameraHelper();
            } catch (Throwable error) {
                emit("camera_shell_recovery_failed", "error", summary(error));
            } finally {
                synchronized (TurnSignalController.this) {
                    cameraRecoveryPending = false;
                }
            }
        });
    }

    void prepareCameraOverlay(
            CameraShellProtocol.OverlaySpec spec,
            Consumer<OverlaySurface> surfaceSink,
            Consumer<Integer> prepareResultSink) {
        if (spec == null || surfaceSink == null || prepareResultSink == null) {
            throw new IllegalArgumentException("overlay spec/sinks required");
        }
        long shellGeneration = cameraHelperInvalidationGeneration;
        worker.execute(() -> {
            if (!isCurrentCameraShellGeneration(shellGeneration)) return;
            PendingOverlay pending = new PendingOverlay(spec.cameraId, spec.requestId, surfaceSink);
            pendingOverlays[spec.cameraId] = pending;
            IBinder value = null;
            long epoch = 0;
            boolean transactionComplete = false;
            try {
                if (deferBlindPreparation(spec, prepareResultSink)) return;
                value = ensureCameraHelper();
                epoch = cameraHelperEpoch(value);
                if (deferBlindPreparation(spec, prepareResultSink)) return;
                int prepareResult = transactOverlayPrepare(value, spec);
                if (prepareResult == CameraShellProtocol.PREPARE_RESTART_REQUIRED) {
                    if (!isCurrentPendingOverlay(pending)) return;
                    emit("camera_shell_restart", "scope", "overlay",
                            "camera_id", spec.cameraId, "request_id", spec.requestId,
                            "reason", "incompatible_prepare", "camera_shell_epoch", epoch);
                    value = restartCameraHelper(value, epoch, "overlay_prepare");
                    epoch = cameraHelperEpoch(value);
                    if (!isCurrentPendingOverlay(pending)) return;
                    if (deferBlindPreparation(spec, prepareResultSink)) return;
                    prepareResult = transactOverlayPrepare(value, spec);
                }
                if (prepareResult == CameraShellProtocol.PREPARE_DEFERRED) {
                    if (!isCurrentPendingOverlay(pending)) return;
                    transactionComplete = true;
                    clearPendingOverlaySurface(spec.cameraId, spec.requestId);
                    emit("camera_overlay_prepare_deferred", "camera_id", spec.cameraId,
                            "request_id", spec.requestId, "reason", "reverse_priority");
                    if (!handler.post(() -> prepareResultSink.accept(
                            CameraShellProtocol.PREPARE_DEFERRED))) {
                        throw new IllegalStateException("main handler rejected deferred overlay result");
                    }
                    return;
                }
                if (prepareResult != CameraShellProtocol.PREPARE_OK) {
                    throw new IllegalStateException("unknown overlay prepare result: "
                            + prepareResult);
                }
                pending.preparedHelper = value;
                pending.preparedEpoch = epoch;
                transactionComplete = true;
                emit("camera_overlay_prepare", "camera_id", spec.cameraId,
                        "request_id", spec.requestId,
                        "target", CameraDisplayTarget.name(spec.target),
                        "width", spec.width, "height", spec.height,
                        "x", spec.x, "y", spec.y);
                if (!handler.post(() -> prepareResultSink.accept(
                        CameraShellProtocol.PREPARE_OK))) {
                    throw new IllegalStateException("main handler rejected overlay prepare");
                }
            } catch (Throwable error) {
                if (!isCurrentPendingOverlay(pending)) return;
                if (!transactionComplete && value != null && !cameraPing(value)) {
                    cameraHelperLost(value, epoch, summary(error));
                    if (!isCurrentPendingOverlay(pending)) return;
                }
                clearPendingOverlaySurface(spec.cameraId, spec.requestId);
                emit("camera_overlay_error", "stage", "prepare",
                        "camera_id", spec.cameraId,
                        "request_id", spec.requestId, "error", summary(error));
            }
        });
    }

    void armCameraOverlayFrame(OverlayFrameArm arm) {
        worker.execute(() -> {
            try {
                IBinder value = ensureCameraHelper();
                transactOverlayFrame(value, arm);
            } catch (Throwable error) {
                emit("camera_overlay_error", "stage", "arm_first_frame",
                        "camera_id", arm.cameraId, "request_id", arm.requestId,
                        "surface_generation", arm.surfaceGeneration,
                        "frame_arm_epoch", arm.frameArmEpoch,
                        "error", summary(error));
            }
        });
    }

    private boolean isCurrentPendingOverlay(PendingOverlay pending) {
        return pending != null && !stopped
                && pendingOverlays[pending.cameraId()] == pending;
    }

    private boolean isCurrentCameraShellGeneration(long generation) {
        return !stopped && cameraHelperInvalidationGeneration == generation;
    }

    private boolean isCurrentPendingReverse(int requestId) {
        return requestId > 0 && pendingReverseRequestId == requestId
                && currentReversePreparation(requestId) != null;
    }

    private ReversePreparation currentReversePreparation(int requestId) {
        ReversePreparation pending = reversePreparation;
        return pending != null && pending.requestId == requestId && !stopped
                && pending.current() && isCurrentCameraShellGeneration(pending.shellGeneration)
                ? pending : null;
    }

    private void cancelReversePreparation(int requestId) {
        ReversePreparation pending = reversePreparation;
        if (pending != null && (requestId == 0 || requestId == pending.requestId)) pending.cancel();
    }

    private boolean deferBlindPreparation(CameraShellProtocol.OverlaySpec spec, Consumer<Integer> sink) {
        ReversePreparation pending = reversePreparation;
        if (spec.cameraId >= CameraOverlayProfile.BLIND_COUNT || pending == null
                || currentReversePreparation(pending.requestId) == null || !pending.pending()) return false;
        emit("camera_overlay_prepare_deferred", "camera_id", spec.cameraId,
                "request_id", spec.requestId, "reason", "reverse_priority");
        if (!handler.post(() -> sink.accept(CameraShellProtocol.PREPARE_DEFERRED)))
            throw new IllegalStateException("main handler rejected deferred overlay result");
        clearPendingOverlaySurface(spec.cameraId, spec.requestId);
        return true;
    }

    private boolean isCurrentPendingReverse(
            int requestId, Consumer<ReverseSurfaces> sink) {
        return isCurrentPendingReverse(requestId) && sink != null
                && pendingReverseSurfaceSink == sink;
    }

    // The pane and the Binder worker race only for this command, never for mutable pane state.
    static final class BlindHide {
        final int cameraId, requestId, generation;
        private final AtomicBoolean queued = new AtomicBoolean(true);

        BlindHide(int cameraId, int requestId, int generation) {
            this.cameraId = cameraId;
            this.requestId = requestId;
            this.generation = generation;
        }

        boolean cancel(int cameraId, int requestId, int generation) {
            return this.cameraId == cameraId && this.requestId == requestId
                    && this.generation == generation && queued.getAndSet(false);
        }

        boolean begin() { return queued.getAndSet(false); }
    }

    void setCameraOverlayVisible(
            int cameraId, int requestId, int surfaceGeneration, boolean visible) {
        setCameraOverlayVisible(cameraId, requestId, surfaceGeneration, visible, null);
    }

    void setCameraOverlayVisible(
            int cameraId, int requestId, int surfaceGeneration,
            boolean visible, Consumer<Boolean> completion) {
        setCameraOverlayVisible(cameraId, requestId, surfaceGeneration, visible, completion, null);
    }

    void setCameraOverlayVisible(
            int cameraId, int requestId, int surfaceGeneration,
            boolean visible, Consumer<Boolean> completion, BlindHide hide) {
        long queued = cameraId < CameraOverlayProfile.BLIND_COUNT && DiagnosticLogPolicy.extended()
                ? SystemClock.elapsedRealtime() : 0;
        worker.execute(() -> {
            if (hide != null && !hide.queued.get()) return;
            long started = queued == 0 ? 0 : SystemClock.elapsedRealtime();
            long binder = 0;
            boolean success = false;
            try {
                IBinder value = ensureCameraHelper();
                if (hide != null && !hide.begin()) return; // Cancellation was settled by the pane.
                if (queued != 0) binder = SystemClock.elapsedRealtime();
                transactOverlayVisibility(
                        value, cameraId, requestId, surfaceGeneration, visible);
                success = true;
            } catch (Throwable error) {
                emit("camera_overlay_error", "stage", visible ? "show" : "hide",
                        "camera_id", cameraId, "request_id", requestId,
                        "surface_generation", surfaceGeneration,
                        "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
            }
            final boolean result = success;
            final long call = binder;
            long returned = queued == 0 ? 0 : SystemClock.elapsedRealtime();
            if (completion != null && !handler.post(() -> {
                long delivered = queued == 0 ? 0 : SystemClock.elapsedRealtime();
                completion.accept(result);
                if (queued != 0 && delivered - queued >= 100 && DiagnosticLogPolicy.extended()) {
                    emit("bsd_visibility_slow", "camera_id", cameraId, "request_id", requestId,
                            "surface_generation", surfaceGeneration, "visible", visible,
                            "success", result, "queued_ms", queued, "queue_ms", started - queued,
                            "helper_ms", (call == 0 ? returned : call) - started,
                            "binder_ms", call == 0 ? -1 : returned - call,
                            "callback_ms", delivered - returned);
                }
            })) {
                emit("camera_overlay_error", "stage", "visibility_completion",
                        "request_id", requestId);
            }
        });
    }

    void setCameraOverlayWarning(
            int cameraId, int requestId, int surfaceGeneration, int edge, int mode) {
        long queued = DiagnosticLogPolicy.extended() ? SystemClock.elapsedRealtime() : 0;
        worker.execute(() -> {
            long started = queued == 0 ? 0 : SystemClock.elapsedRealtime();
            long binder = 0;
            try {
                IBinder value = ensureCameraHelper();
                if (queued != 0) binder = SystemClock.elapsedRealtime();
                transactOverlayWarning(
                        value, cameraId, requestId, surfaceGeneration, edge, mode);
            } catch (Throwable error) {
                emit("camera_overlay_warning_error", "stage", "set_warning",
                        "camera_id", cameraId, "request_id", requestId,
                        "surface_generation", surfaceGeneration,
                        "edge", edge, "mode", mode,
                        "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
                return;
            }
            if (queued == 0) return;
            long returned = SystemClock.elapsedRealtime();
            if (returned - queued >= 100 && DiagnosticLogPolicy.extended()) {
                emit("bsd_warning_slow", "camera_id", cameraId, "request_id", requestId,
                        "surface_generation", surfaceGeneration, "edge", edge, "mode", mode,
                        "queued_ms", queued, "queue_ms", started - queued,
                        "helper_ms", binder - started, "binder_ms", returned - binder);
            }
        });
    }

    void closeCameraOverlay(int cameraId, String reason) {
        CameraOverlayProfile.of(cameraId);
        executeCleanup(worker, () -> stopped,
                () -> closeCameraOverlayNow(cameraId, reason));
    }

    void closeCameraOverlays(String reason) {
        long revision = DiagnosticLogPolicy.revision();
        long queued = DiagnosticLogPolicy.extended() ? SystemClock.elapsedRealtimeNanos() : 0;
        executeCleanup(worker, () -> stopped, () -> {
            boolean measure = queued != 0 && DiagnosticLogPolicy.extended()
                    && revision == DiagnosticLogPolicy.revision();
            long started = measure ? SystemClock.elapsedRealtimeNanos() : 0;
            long cpu = measure ? android.os.Debug.threadCpuTimeNanos() : 0;
            boolean closed = false;
            for (CameraProfile profile : CameraProfile.values()) pendingOverlays[profile.id] = null;
            try {
                IBinder value = cameraHelper;
                if (!cameraPing(value)) {
                    value = resolveCameraHelper();
                    if (!cameraPing(value)) return;
                }
                transactBlindCloseBatch(value, reason);
                closed = true;
            } catch (Throwable error) {
                emit("camera_overlay_error", "stage", "close_blind_batch", "reason", reason,
                        "error", StockAvmShellProtocol.diagnostic(error));
            } finally {
                if (measure && DiagnosticLogPolicy.extended() && revision == DiagnosticLogPolicy.revision())
                    emit("reverse_phase_detail", "stage", "close_blind_batch", "reason", reason,
                            "queue_us", (started - queued) / 1000,
                            "run_us", (SystemClock.elapsedRealtimeNanos() - started) / 1000,
                            "cpu_us", (android.os.Debug.threadCpuTimeNanos() - cpu) / 1000,
                            "closed", closed);
            }
        });
    }

    static void executeCleanup(
            java.util.concurrent.Executor executor, BooleanSupplier stopped,
            Runnable cleanup) {
        if (stopped.getAsBoolean()) return;
        try {
            executor.execute(() -> {
                if (!stopped.getAsBoolean()) cleanup.run();
            });
        } catch (RejectedExecutionException rejected) {
            if (!stopped.getAsBoolean()) throw rejected;
        }
    }

    void prepareReverseOverlay(
            CameraShellProtocol.ReverseOverlaySpec spec,
            Consumer<ReverseSurfaces> surfaceSink,
            Runnable preparedSink) {
        if (spec == null || surfaceSink == null || preparedSink == null) {
            throw new IllegalArgumentException("reverse spec/sinks required");
        }
        final ReversePreparation pending;
        synchronized (this) {
            if (stopped) return;
            cancelReversePreparation(0);
            pending = new ReversePreparation(spec.requestId, cameraHelperInvalidationGeneration);
            reversePreparation = pending;
            pendingReverseRequestId = spec.requestId;
            pendingReverseSurfaceSink = surfaceSink;
            pendingReverseHelper = null;
            pendingReverseHelperEpoch = 0;
            pendingReverseClusterExpected = spec.layout.containsTarget(CameraDisplayTarget.CLUSTER);
        }
        long queuedMs = SystemClock.elapsedRealtime();
        reverseTiming("prepare", "queued", spec.requestId, -1, queuedMs, -1, false);
        worker.execute(() -> {
            if (currentReversePreparation(spec.requestId) != pending) return;
            long startedMs = SystemClock.elapsedRealtime();
            reverseTiming("prepare", "start", spec.requestId, -1, queuedMs, startedMs, false);
            clearPendingBlindOverlays();
            IBinder value = null;
            long epoch = 0;
            boolean transactionComplete = false;
            try {
                ReversePreparation previous = reverseResourceOwner;
                if (previous != null && previous != pending && !closeReverseOverlayNow("request_replaced", previous))
                    throw new IllegalStateException("previous reverse overlay cleanup failed");
                if (currentReversePreparation(spec.requestId) != pending) return;
                value = ensureCameraHelper();
                epoch = cameraHelperEpoch(value);
                if (currentReversePreparation(spec.requestId) != pending || !pending.begin()) return;
                reverseResourceHelper = value;
                reverseResourceEpoch = epoch;
                reverseResourceOwner = pending;
                reverseTiming("prepare_binder", "start", spec.requestId, -1,
                        queuedMs, startedMs, false);
                int prepareResult = transactReversePrepare(value, spec);
                if (currentReversePreparation(spec.requestId) != pending) return;
                if (prepareResult == CameraShellProtocol.PREPARE_RESTART_REQUIRED) {
                    if (!isCurrentPendingReverse(spec.requestId)) return;
                    emit("camera_shell_restart", "scope", "reverse",
                            "request_id", spec.requestId,
                            "reason", "incompatible_prepare", "camera_shell_epoch", epoch);
                    value = restartCameraHelper(value, epoch, "reverse_prepare");
                    epoch = cameraHelperEpoch(value);
                    if (currentReversePreparation(spec.requestId) != pending) return;
                    prepareResult = transactReversePrepare(value, spec);
                }
                if (prepareResult != CameraShellProtocol.PREPARE_OK) {
                    throw new IllegalStateException("unknown reverse prepare result: "
                            + prepareResult);
                }
                synchronized (this) {
                    if (currentReversePreparation(spec.requestId) != pending) return;
                    pendingReverseHelper = value;
                    pendingReverseHelperEpoch = epoch;
                    pending.prepared();
                }
                transactionComplete = true;
                emit("reverse_overlay_prepare", "request_id", spec.requestId);
                if (!handler.post(() -> {
                    if (currentReversePreparation(spec.requestId) == pending) preparedSink.run();
                })) {
                    throw new IllegalStateException("main handler rejected reverse prepare");
                }
            } catch (Throwable error) {
                emit("reverse_overlay_error", "stage", "prepare", "request_id", spec.requestId,
                        "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
                if (!isCurrentPendingReverse(spec.requestId, surfaceSink)) return;
                if (!transactionComplete && value != null && !cameraPing(value)) {
                    cameraHelperLost(value, epoch, summary(error));
                    if (!isCurrentPendingReverse(spec.requestId, surfaceSink)) return;
                }
                clearPendingReverseSurfaces(spec.requestId);
                pending.cancel();
            } finally {
                if (currentReversePreparation(spec.requestId) != pending)
                    closeReverseOverlayNow("prepare_cancelled", pending);
                reverseTiming("prepare", "end", spec.requestId, -1,
                        queuedMs, startedMs, transactionComplete);
            }
        });
    }

    void acquireReverseSurfacesForFallback(int requestId) {
        if (requestId <= 0) return;
        queueReverseSurfaceAcquire(requestId, true);
    }

    void armReverseOverlayFrames(int requestId, int displayTarget, int[] generations) {
        long queuedMs = SystemClock.elapsedRealtime();
        reverseTiming("arm_frames", "queued", requestId, displayTarget, queuedMs, -1, false);
        worker.execute(() -> {
            ReversePreparation pending = currentReversePreparation(requestId);
            if (pending == null) return;
            long startedMs = SystemClock.elapsedRealtime();
            boolean success = false;
            reverseTiming("arm_frames", "start", requestId, displayTarget, queuedMs, startedMs, false);
            try {
                IBinder value = ensureCameraHelper();
                if (currentReversePreparation(requestId) != pending) return;
                transactReverseFrames(value, requestId, displayTarget, generations);
                success = true;
            } catch (Throwable error) {
                emit("reverse_overlay_error", "stage", "arm_first_frames",
                        "request_id", requestId, "error", summary(error));
            } finally {
                reverseTiming("arm_frames", "end", requestId, displayTarget,
                        queuedMs, startedMs, success);
            }
        });
    }

    void setReverseOverlayVisible(
            int requestId, int displayTarget, int[] generations, boolean visible,
            Consumer<Boolean> completion) {
        setReverseOverlayVisible(requestId, displayTarget, generations, visible, 0, completion);
    }

    void setReverseOverlayVisible(
            int requestId, int displayTarget, int[] generations, boolean visible,
            long expectedHelperEpoch, Consumer<Boolean> completion) {
        long queuedMs = SystemClock.elapsedRealtime();
        String stage = visible ? "show" : "hide";
        reverseTiming(stage, "queued", requestId, displayTarget, queuedMs, -1, false);
        final int[] visibilityGenerations = generations == null ? null : generations.clone();
        ReverseOverlayVisibilityGate.Show show = null;
        if (visible) {
            ReverseHelperGeneration expected = currentReverseHelperGeneration();
            show = new ReverseOverlayVisibilityGate.Show(
                            requestId, displayTarget, visibilityGenerations,
                            expectedHelperEpoch > 0
                                    ? expectedHelperEpoch : expected.helperEpoch,
                            expected.invalidationGeneration, completion);
            ReverseOverlayVisibilityGate.Show replaced = reverseVisibilityGate.queue(show);
            if (replaced != null) finishCanceledReverseShow(replaced, replaced.cancelReason());
            if (show.isCancelled()) {
                finishCanceledReverseShow(show, show.cancelReason());
                return;
            }
        } else {
            cancelReverseOverlayShows(requestId, displayTarget, 0, "hide_requested");
        }
        final ReverseOverlayVisibilityGate.Show pendingShow = show;
        try {
            worker.execute(() -> {
                long startedMs = SystemClock.elapsedRealtime();
                reverseTiming(stage, "start", requestId, displayTarget, queuedMs, startedMs, false);
                boolean success = false;
                try {
                    if (visible && !isCurrentReverseShow(pendingShow)) {
                        finishCanceledReverseShow(pendingShow, pendingShow.cancelReason());
                        return;
                    }
                    IBinder value = ensureCameraHelper();
                    if (visible && !beginReverseShow(pendingShow, cameraHelperEpoch(value))) {
                        finishCanceledReverseShow(pendingShow, pendingShow.cancelReason());
                        return;
                    }
                    transactReverseVisibility(value, requestId, displayTarget,
                            pendingShow == null ? visibilityGenerations : pendingShow.generations,
                            visible);
                    success = true;
                } catch (Throwable error) {
                    emit("reverse_overlay_error", "stage", visible ? "show" : "hide",
                            "request_id", requestId, "error", summary(error));
                } finally {
                    reverseTiming(stage, "end", requestId, displayTarget, queuedMs, startedMs, success);
                    if (pendingShow == null) {
                        postCompletion(completion, success, "reverse_visibility", requestId);
                    } else {
                        completeReverseShow(pendingShow, success);
                    }
                }
            });
        } catch (RejectedExecutionException error) {
            if (pendingShow != null) {
                reverseVisibilityGate.cancel(pendingShow, "worker_rejected");
                finishCanceledReverseShow(pendingShow, "worker_rejected");
            }
            throw error;
        }
    }

    void hideReverseOverlays(int requestId, long expectedEpoch, int[] tablet, int[] cluster, Consumer<Boolean> completion) {
        long requested = SystemClock.elapsedRealtime();
        closingReverseRequestId = requestId;
        invalidateReverseOverlayShows(requestId, "hide_requested");
        ReversePreparation pending = reversePreparation;
        if (pending != null && pending.requestId == requestId && !pending.hasResources()
                && (reverseResourceOwner == null || !reverseResourceOwner.hasResources())) {
            emit("reverse_overlay_hide_skipped", "request_id", requestId, "reason", "prepare_not_started");
            postCompletion(completion, true, "reverse_hide_batch", requestId);
            return;
        }
        IBinder value; long epoch;
        synchronized (this) { value = cameraHelper; epoch = cameraHelperEpoch; }
        int[] tabletCopy = tablet == null ? null : tablet.clone();
        int[] clusterCopy = cluster == null ? null : cluster.clone();
        long submitted = SystemClock.elapsedRealtime();
        try {
            reverseHideWorker.execute(() -> {
                long started = SystemClock.elapsedRealtime();
                CriticalOperationTrace trace = CriticalOperationTrace.begin("reverse_hide_binder", this::emit,
                        "request_id", requestId, "helper_epoch", epoch, "expected_epoch", expectedEpoch, "submitted_ms", submitted);
                boolean success = false;
                Parcel data = Parcel.obtain(), reply = Parcel.obtain();
                try {
                    synchronized (this) {
                        if (stopped || value == null || cameraHelper != value || cameraHelperEpoch != epoch
                                || expectedEpoch > 0 && expectedEpoch != epoch)
                            throw new IllegalStateException("reverse hide helper attachment expired");
                    }
                    data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
                    data.writeInt(requestId); data.writeLong(epoch);
                    data.writeInt((tabletCopy == null ? 0 : 1) + (clusterCopy == null ? 0 : 1));
                    for (int target = 0; target < 2; target++) {
                        int[] generations = target == CameraDisplayTarget.TABLET ? tabletCopy : clusterCopy;
                        if (generations == null) continue;
                        data.writeInt(target); data.writeInt(generations.length);
                        for (int generation : generations) data.writeInt(generation);
                    }
                    requireTransact(value, CameraShellProtocol.TX_REVERSE_HIDE_BATCH, data, reply);
                    success = true;
                } catch (Throwable error) {
                    emit("reverse_overlay_error", "stage", "hide_batch", "request_id", requestId,
                            "camera_shell_epoch", epoch, "expected_epoch", expectedEpoch,
                            "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
                } finally {
                    CriticalOperationTrace.end(trace);
                    data.recycle(); reply.recycle();
                    if (DiagnosticLogPolicy.extended()) emit("reverse_phase_detail", "stage", "hide_batch",
                            "request_id", requestId, "camera_shell_epoch", epoch,
                            "requested_ms", requested, "submitted_ms", submitted, "started_ms", started,
                            "pre_submit_ms", submitted-requested, "queue_ms", started-submitted,
                            "run_ms", SystemClock.elapsedRealtime()-started, "success", success);
                    postCompletion(completion, success, "reverse_hide_batch", requestId);
                }
            });
        } catch (RejectedExecutionException failure) {
            emit("reverse_overlay_error", "stage", "submit_hide_batch", "request_id", requestId, "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure));
            postCompletion(completion, false, "reverse_hide_batch", requestId);
        }
    }

    void invalidateReverseOverlayShows(int requestId, String reason) {
        cancelReversePreparation(requestId);
        cancelReverseOverlayShows(requestId, -1, 0, reason);
    }

    void invalidateReverseOverlayShow(int requestId, int displayTarget, String reason) {
        cancelReverseOverlayShows(requestId, displayTarget, 0, reason);
    }

    private void cancelReverseOverlayShows(
            int requestId, int displayTarget, long helperEpoch, String reason) {
        for (ReverseOverlayVisibilityGate.Show canceled
                : reverseVisibilityGate.invalidate(
                        requestId, displayTarget, helperEpoch, reason)) {
            finishCanceledReverseShow(canceled, reason);
        }
    }

    private void invalidateReverseShowsForHelperLoss(long helperEpoch, String reason) {
        ReversePreparation owner = reverseResourceOwner;
        if (owner != null && reverseResourceEpoch == helperEpoch) owner.cancel();
        cancelReverseOverlayShows(0, -1, helperEpoch, reason);
    }

    private boolean isCurrentReverseShow(ReverseOverlayVisibilityGate.Show show) {
        if (show == null) return false;
        ReverseHelperGeneration current = currentReverseHelperGeneration();
        return reverseVisibilityGate.isCurrent(
                show, current.helperEpoch, current.invalidationGeneration);
    }

    private boolean beginReverseShow(
            ReverseOverlayVisibilityGate.Show show, long actualHelperEpoch) {
        return show != null && reverseVisibilityGate.begin(
                show, actualHelperEpoch, cameraHelperInvalidationGeneration);
    }

    private ReverseHelperGeneration currentReverseHelperGeneration() {
        synchronized (this) {
            return new ReverseHelperGeneration(
                    cameraHelperEpoch, cameraHelperInvalidationGeneration);
        }
    }

    private void finishCanceledReverseShow(
            ReverseOverlayVisibilityGate.Show show, String reason) {
        if (show == null) return;
        String cancellationReason = reason == null || reason.isEmpty()
                ? show.cancelReason() : reason;
        if (!show.completeCancelled((completion, result) -> postCompletion(
                completion, result, "reverse_visibility_cancelled", show.requestId))) return;
        emit("reverse_overlay_show_cancelled",
                "request_id", show.requestId,
                "display_target", show.displayTarget,
                "surface_generations", Arrays.toString(show.generations),
                "camera_shell_epoch", show.helperEpoch,
                "reason", cancellationReason == null ? "cancelled" : cancellationReason);
    }

    private void completeReverseShow(
            ReverseOverlayVisibilityGate.Show show, boolean success) {
        if (show != null) {
            show.complete(success, (completion, result) -> postCompletion(
                    completion, result, "reverse_visibility", show.requestId));
        }
    }

    private static final class ReverseHelperGeneration {
        final long helperEpoch;
        final long invalidationGeneration;

        ReverseHelperGeneration(long helperEpoch, long invalidationGeneration) {
            this.helperEpoch = helperEpoch;
            this.invalidationGeneration = invalidationGeneration;
        }
    }

    static final class ReverseOverlayVisibilityGate {
        private static final int QUEUED = 0;
        private static final int IN_FLIGHT = 1;
        private static final int CANCELLED = 2;
        private static final int COMPLETED = 3;
        private final Show[] currentByTarget = new Show[2];
        private boolean closed;

        synchronized Show queue(Show show) {
            if (closed) {
                show.cancel("controller_shutdown");
                return null;
            }
            int target = slot(show.displayTarget);
            if (target < 0) {
                show.cancel("invalid_display_target");
                return null;
            }
            Show previous = currentByTarget[target];
            currentByTarget[target] = show;
            return previous != null && previous.cancel("replaced") ? previous : null;
        }

        synchronized boolean isCurrent(
                Show show, long helperEpoch, long invalidationGeneration) {
            return matches(show, helperEpoch, invalidationGeneration, false);
        }

        synchronized boolean begin(
                Show show, long helperEpoch, long invalidationGeneration) {
            if (!matches(show, helperEpoch, invalidationGeneration, true)) return false;
            if (show.helperEpoch == 0) show.helperEpoch = helperEpoch;
            show.state = IN_FLIGHT;
            currentByTarget[slot(show.displayTarget)] = null;
            return true;
        }

        synchronized boolean cancel(Show show, String reason) {
            if (show == null || !show.cancel(reason)) return false;
            int target = slot(show.displayTarget);
            if (target >= 0 && currentByTarget[target] == show) currentByTarget[target] = null;
            return true;
        }

        synchronized Show[] invalidate(
                int requestId, int displayTarget, long helperEpoch, String reason) {
            Show[] canceled = new Show[currentByTarget.length];
            int count = 0;
            for (int target = 0; target < currentByTarget.length; target++) {
                Show show = currentByTarget[target];
                if (show == null || (requestId > 0 && show.requestId != requestId)
                        || (displayTarget >= 0 && show.displayTarget != displayTarget)
                        || (helperEpoch > 0 && show.helperEpoch != helperEpoch
                                && !(helperEpoch == 1 && show.helperEpoch == 0))) continue;
                currentByTarget[target] = null;
                if (show.cancel(reason)) canceled[count++] = show;
            }
            return Arrays.copyOf(canceled, count);
        }

        synchronized Show[] close() {
            closed = true;
            return invalidate(0, -1, 0, "controller_shutdown");
        }

        private void cancelCurrent(Show show, String reason) {
            int target = slot(show.displayTarget);
            if (target >= 0 && currentByTarget[target] == show) currentByTarget[target] = null;
            show.cancel(reason);
        }

        private boolean matches(
                Show show, long helperEpoch, long invalidationGeneration,
                boolean beforeTransact) {
            int target = slot(show.displayTarget);
            if (show.state != QUEUED || target < 0 || currentByTarget[target] != show) {
                show.cancel("replaced");
                return false;
            }
            boolean initialBind = show.helperEpoch == 0
                    && (beforeTransact ? helperEpoch == 1 : helperEpoch <= 1);
            if (invalidationGeneration != show.invalidationGeneration
                    || helperEpoch <= 0 && beforeTransact
                    || (!initialBind && show.helperEpoch != helperEpoch)) {
                cancelCurrent(show, "helper_generation_changed");
                return false;
            }
            return true;
        }

        private static int slot(int displayTarget) {
            return CameraDisplayTarget.isValid(displayTarget) ? displayTarget : -1;
        }

        static final class Show {
            final int requestId;
            final int displayTarget;
            final int[] generations;
            final long invalidationGeneration;
            final Consumer<Boolean> completion;
            private final AtomicBoolean completionClaimed = new AtomicBoolean();
            private volatile long helperEpoch;
            private volatile String cancellationReason;
            private volatile int state = QUEUED;

            Show(
                    int requestId, int displayTarget, int[] generations,
                    long helperEpoch, long invalidationGeneration,
                    Consumer<Boolean> completion) {
                this.requestId = requestId;
                this.displayTarget = displayTarget;
                this.generations = generations == null ? new int[0] : generations.clone();
                this.helperEpoch = helperEpoch;
                this.invalidationGeneration = invalidationGeneration;
                this.completion = completion;
            }

            private boolean cancel(String reason) {
                if (state != QUEUED) return false;
                state = CANCELLED;
                cancellationReason = reason;
                return true;
            }

            boolean isCancelled() {
                return state == CANCELLED;
            }

            boolean isInFlight() {
                return state == IN_FLIGHT;
            }

            long helperEpoch() {
                return helperEpoch;
            }

            String cancelReason() {
                return cancellationReason;
            }

            private boolean complete(boolean success, CompletionDispatcher dispatcher) {
                if (!completionClaimed.compareAndSet(false, true)) return false;
                state = COMPLETED;
                dispatcher.dispatch(completion, success);
                return true;
            }

            boolean completeCancelled(CompletionDispatcher dispatcher) {
                return state == CANCELLED && complete(false, dispatcher);
            }

        }

        interface CompletionDispatcher {
            void dispatch(Consumer<Boolean> completion, boolean success);
        }
    }

    void closeReverseOverlay(int requestId, String reason, Consumer<Boolean> completion) {
        ReversePreparation current = reversePreparation;
        ReversePreparation owner = reverseResourceOwner;
        ReversePreparation pending = current != null && current.requestId == requestId ? current
                : owner != null && owner.requestId == requestId ? owner : null;
        if (pending != null) pending.cancel();
        try {
            worker.execute(() -> {
                boolean success = closeReverseOverlayNow(reason, pending);
                postCompletion(completion, success, "reverse_close", requestId);
            });
        } catch (RejectedExecutionException error) {
            emit("reverse_overlay_error", "stage", "submit_close", "request_id", requestId,
                    "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
            postCompletion(completion, false, "reverse_close", requestId);
        }
    }

    /** Updates Reverse pane visibility in place; no prepare/reload or Surface recreation. */
    void updateReverseOverlayVisibility(
            int requestId, int[] generations, int visibilityMask,
            boolean widgetVisible, Consumer<Boolean> completion) {
        updateReverseOverlayVisibility(requestId, CameraDisplayTarget.TABLET,
                generations, visibilityMask, widgetVisible, completion);
    }

    void updateReverseOverlayVisibility(
            int requestId, int displayTarget, int[] generations, int visibilityMask,
            boolean widgetVisible, Consumer<Boolean> completion) {
        if (requestId <= 0 || generations == null
                || (generations.length != 3 && generations.length != 4)) {
            throw new IllegalArgumentException("reverse visibility identity is required");
        }
        if (!CameraDisplayTarget.isValid(displayTarget)) {
            throw new IllegalArgumentException("invalid Reverse display target");
        }
        ReverseCameraLayout.requireVisibilityMask(visibilityMask);
        worker.execute(() -> {
            boolean success = false;
            try {
                IBinder value = ensureCameraHelper();
                transactReverseVisibilityMask(
                        value, requestId, displayTarget,
                        generations, visibilityMask, widgetVisible);
                success = true;
            } catch (Throwable error) {
                emit("reverse_overlay_error", "stage", "visibility_mask",
                        "request_id", requestId, "error", summary(error));
            } finally {
                postCompletion(completion, success, "reverse_visibility_mask", requestId);
            }
        });
    }

    /** Queues one selector toggle on the already-attached camera shell; never launches/retries. */
    void toggleReverseSideMode(int requestId, long ownerEpoch) {
        if (requestId <= 0 || ownerEpoch < 0) {
            throw new IllegalArgumentException("reverse toggle identity required");
        }
        IBinder value;
        long epoch;
        synchronized (this) {
            if (stopped) return;
            value = cameraHelper;
            epoch = value == null ? 0L : cameraHelperEpoch;
        }
        if (value == null || !value.isBinderAlive()) return;
        try {
            worker.execute(() -> {
                synchronized (TurnSignalController.this) {
                    if (stopped || cameraHelper != value || cameraHelperEpoch != epoch) return;
                }
                if (!cameraRuntimeHost && !CameraProbeActivity.reverseOwnerStillAbsent(ownerEpoch)) return;
                if (cameraRuntimeHost && ((CameraRuntimeContext) context).uiVisible) return;
                try {
                    transactReverseToggle(value, requestId);
                } catch (Throwable error) {
                    emit("reverse_overlay_error", "stage", "toggle_side_mode",
                            "request_id", requestId,
                            "camera_shell_epoch", epoch,
                            "error", summary(error));
                }
            });
        } catch (RejectedExecutionException ignored) {
            // A shutdown worker consumes no further key commands.
        }
    }

    /** Queues one automatic Reverse front/rear direction request on the current camera shell. */
    boolean setReverseSideMode(int requestId, int mode) {
        if (requestId <= 0 || (mode != ReverseGearSessionPolicy.MODE_REAR
                && mode != ReverseGearSessionPolicy.MODE_FRONT)) {
            throw new IllegalArgumentException("reverse direction identity is required");
        }
        IBinder value;
        long epoch;
        synchronized (this) {
            if (stopped) return false;
            value = cameraHelper;
            epoch = value == null ? 0L : cameraHelperEpoch;
        }
        if (value == null || !value.isBinderAlive()) return false;
        try {
            worker.execute(() -> {
                synchronized (TurnSignalController.this) {
                    if (stopped || cameraHelper != value || cameraHelperEpoch != epoch) return;
                }
                try {
                    transactReverseSetMode(value, requestId, mode);
                } catch (Throwable error) {
                    emit("reverse_overlay_error", "stage", "set_side_mode",
                            "request_id", requestId,
                            "mode", mode == ReverseGearSessionPolicy.MODE_FRONT
                                    ? "front" : "rear",
                            "camera_shell_epoch", epoch,
                            "error", summary(error));
                }
            });
            return true;
        } catch (RejectedExecutionException ignored) {
            // A shutdown worker consumes no further direction commands.
            return false;
        }
    }

    /** Keep steering off the Surface acquisition worker. Both queues retain only the latest sample. */
    void updateReverseSteering(int requestId, ReverseSteeringSample sample) {
        if (requestId <= 0 || sample == null) return;
        final IBinder value;
        final long epoch;
        synchronized (this) {
            if (stopped) return;
            value = cameraHelper;
            epoch = cameraHelperEpoch;
        }
        if (value == null || !value.isBinderAlive()) return;
        Runnable latest = () -> {
            synchronized (TurnSignalController.this) {
                if (stopped || closingReverseRequestId == requestId || cameraHelper != value || cameraHelperEpoch != epoch) return;
            }
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
                data.writeInt(requestId);
                data.writeFloat(sample.angleDegrees);
                data.writeFloat(sample.minimumDegrees);
                data.writeFloat(sample.maximumDegrees);
                data.writeLong(sample.observedMs);
                if (!value.transact(CameraShellProtocol.TX_REVERSE_STEERING, data, null, IBinder.FLAG_ONEWAY))
                    throw new IllegalStateException("camera shell rejected reverse steering");
            } catch (Throwable error) {
                // Steering loss restores the saved crop; it must not close a working camera.
                emit("reverse_steering_unavailable", "stage", "camera_shell",
                        "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
            } finally {
                data.recycle();
            }
        };
        if (pendingReverseSteering.getAndSet(latest) != null) return;
        if (!handler.post(() -> {
            Runnable pending = pendingReverseSteering.getAndSet(null);
            if (pending != null) pending.run();
        })) {
            pendingReverseSteering.set(null);
            emit("reverse_steering_unavailable", "stage", "enqueue", "error", "controller looper stopped");
        }
    }

    private void postCompletion(
            Consumer<Boolean> completion, boolean success, String stage, int requestId) {
        if (completion != null && !handler.post(() -> completion.accept(success))) {
            emit("reverse_overlay_error", "stage", stage + "_completion",
                    "request_id", requestId);
        }
    }

    boolean cameraShellAlive() {
        IBinder endpoint = cameraHelper;
        return endpoint != null && endpoint.isBinderAlive();
    }

    synchronized void reportCameraShellState() {
        if (stopped) return;
        // Registration already owns the callback lock; serialize replay with shutdown.
        replayCameraShellState(
                cameraHelper, cameraHelperEpoch, avmShell, avmShellEpoch, eventSink);
    }

    static void replayCameraShellState(
            IBinder camera, long cameraEpoch, IBinder avm, long avmEpoch,
            BiConsumer<String, Object[]> events) {
        // Camera attach can resume a preview, so establish its AVM epoch first.
        if (avm != null && avmEpoch > 0 && avm.isBinderAlive()) {
            events.accept("stock_avm_shell_attached",
                    new Object[]{"avm_shell_epoch", avmEpoch});
        }
        if (camera != null && cameraEpoch > 0 && camera.isBinderAlive()) {
            events.accept("camera_shell_attached",
                    new Object[]{"camera_shell_epoch", cameraEpoch});
        }
    }

    void reportStatus() {
        if (cameraRuntimeHost) return;
        updateWatch.report();
        emitAuthorizationState();
        if (!healthy && healthQueued.get()) return;
        worker.execute(() -> {
            if (authorizationPending || requestedForegroundMode() != null) return;
            IBinder value = helper;
            if (healthy && value != null) {
                try {
                    transactNoArgs(value, TurnSignalShellProtocol.TX_REPORT_STATUS);
                    return;
                } catch (Throwable error) {
                    primaryError = "status_binder_error: " + summary(error);
                }
            }
            emitUnavailable("helper_status_unavailable");
        });
    }

    AuthorizationRequestAction requestAuthorization(LocalAdbClient.PromptMode mode) {
        AdbAuthorizationSession.Submission submission =
                ForegroundAdbAuthorization.request(context, mode, "helper_authorization_request");
        return switch (submission.disposition) {
            case ACCEPTED -> AuthorizationRequestAction.ACCEPTED;
            case REPLACED_AUTO -> AuthorizationRequestAction.REPLACED_AUTO;
            case REPLACED_FORCE -> AuthorizationRequestAction.REPLACED_FORCE;
            case COALESCED -> AuthorizationRequestAction.COALESCED;
        };
    }

    void adbTransportRestored() {
        if (cameraRuntimeHost || stopped) return;
        worker.execute(() -> {
            if (stopped || GuardRecovery.isUserShutdownActive(context)
                    || requestedForegroundMode() != null) return;
            if (launchFailureWasTransport && lastLaunchFailureAt != 0) {
                emit("helper_launch_backoff_cleared", "reason", "adb_transport_restored",
                        "failure_age_ms", SystemClock.elapsedRealtime() - lastLaunchFailureAt);
                lastLaunchFailureAt = 0;
                launchFailureWasTransport = false;
            }
            ensureRunning(LocalAdbClient.PromptMode.NEVER, false);
        });
    }

    void foregroundAdbFinished(boolean authorized) {
        if (cameraRuntimeHost || stopped) return;
        worker.execute(() -> {
            if (stopped || requestedForegroundMode() != null) return;
            authorizationPending = false;
            authorizationMode = null;
            if (authorized) {
                automaticAuthorizationBlockedFor = "";
                automaticAuthorizationBlockReported = false;
                lastLaunchFailureAt = 0;
                ensureRunning(LocalAdbClient.PromptMode.NEVER, true);
            } else if (healthyHelper() == null) {
                failPendingAvas("helper_unavailable");
            }
        });
    }

    private static LocalAdbClient.PromptMode requestedForegroundMode() {
        AdbAuthorizationSession.RequestSnapshot snapshot =
                LocalAdbClient.AUTHORIZATION.foregroundSnapshot();
        return snapshot != null && snapshot.isActive() ? snapshot.mode : null;
    }

    private void checkHealth() {
        if (stopped) return;
        if (LegacySettingsImporter.blocksRuntime(context)) {
            emit("runtime_blocked", "reason", "legacy_handover");
            CameraHelperService.pauseActiveRuntime();
            return;
        }
        try {
            if (updateWatch.ownerExited()) {
                lastLaunchFailureAt = 0;
                emit("helper_update_released", "reason", "owner_gone");
            }
        } catch (Exception error) {
            emit("helper_update_lookup_failed", "error", HelperStartupDiagnostics.describe(error));
            return;
        }
        if (updateWatch.waitingForExit()) return;
        Ping ping = pingForUpdate(resolveHelper());
        if (ping.healthy() && !shouldReplaceInstalledHelper(ping)) {
            if (!healthy || helper != ping.binder) {
                attach(ping);
                return;
            }
            syncSteeringModel(ping.binder, false);
            // TX_PING is the steady-state health probe. Full status is emitted only on
            // attach/reconnect, explicit reportStatus(), or a material/error transition.
            return;
        }
        if (healthy) {
            healthy = false;
            primaryError = ping.error;
            emit("helper_ping_failed", "error", ping.error);
        }
        ensureRunning(LocalAdbClient.PromptMode.NEVER, false);
    }

    private void ensureRunning(LocalAdbClient.PromptMode mode, boolean ignoreBackoff) {
        ensureRunning(mode, ignoreBackoff, LocalAdbClient.cancellationToken());
    }

    private void ensureRunning(
            LocalAdbClient.PromptMode mode, boolean ignoreBackoff, long cancellationToken) {
        if (stopped || LegacySettingsImporter.blocksRuntime(context)) {
            if (!stopped) emit("runtime_blocked", "reason", "legacy_handover");
            return;
        }
        String authorizationIdentity = authorizationIdentity();
        if (shouldBlockAutomaticAuthorization(
                mode, automaticAuthorizationBlockedFor, authorizationIdentity)) {
            if (!automaticAuthorizationBlockReported) {
                emit("adb_auth_auto_blocked", "identity", authorizationIdentity,
                        "reason", "authorization_required");
                automaticAuthorizationBlockReported = true;
            }
            return;
        }
        if (!automaticAuthorizationBlockedFor.isEmpty()
                && !automaticAuthorizationBlockedFor.equals(authorizationIdentity)) {
            automaticAuthorizationBlockedFor = "";
            automaticAuthorizationBlockReported = false;
            lastLaunchFailureAt = 0;
        }
        LocalAdbClient.PromptMode requestedMode = requestedForegroundMode();
        if (isSupersededByRequest(mode, requestedMode)) {
            authorizationPending = true;
            authorizationMode = requestedMode;
            emit("adb_auth_deferred", "mode", mode.name(),
                    "active_mode", modeName(requestedMode));
            return;
        }
        synchronized (LAUNCH_LOCK) {
            if (updateWatch.waitingForExit()) return;
            Ping current = pingForUpdate(resolveHelper());
            boolean replaceInstalledApk = shouldReplaceInstalledHelper(current);
            boolean helperReady = current.healthy() && !replaceInstalledApk;
            if (canReuseHealthyHelperBeforeAuthorization(helperReady, mode)) {
                attach(current);
                return;
            }
            int replacedPid = replaceInstalledApk && current.healthy() ? current.pid : -1;
            long now = SystemClock.elapsedRealtime();
            if (!ignoreBackoff && lastLaunchFailureAt != 0
                    && now - lastLaunchFailureAt < RETRY_BACKOFF_MS) {
                emit("helper_launch_backoff", "remaining_ms",
                        RETRY_BACKOFF_MS - (now - lastLaunchFailureAt),
                        "error", primaryError);
                return;
            }

            authorizationPending = true;
            requestedMode = requestedForegroundMode();
            authorizationMode = requestedMode != null ? requestedMode : mode;
            emit("adb_auth_start", "mode", mode.name(),
                    "endpoint", LocalAdbClient.endpointForTest());
            LocalAdbClient.Result authorization = LocalAdbClient.authorize(
                    context, mode, cancellationToken, this::emit);
            if (authorization.superseded) {
                authorizationMode = requestedForegroundMode();
                authorizationPending = authorizationMode != null;
                emit("authorization_superseded", "mode", mode.name(),
                        "next_mode", modeName(authorizationMode),
                        "stage", "socket");
                return;
            }
            emit("adb_auth_result", "ok", authorization.ok,
                    "mode", mode.name(),
                    "authorization_required", authorization.authorizationRequired,
                    "public_key_sent", authorization.publicKeySent,
                    "fingerprint", authorization.fingerprint,
                    "error", authorization.error);
            LocalAdbClient.PromptMode activeRequestedMode = requestedForegroundMode();
            if (isSupersededByRequest(mode, activeRequestedMode)) {
                emit("authorization_superseded", "mode", mode.name(),
                        "next_mode", modeName(activeRequestedMode),
                        "stage", "result");
                return;
            }
            if (activeRequestedMode == null) {
                authorizationPending = false;
                authorizationMode = null;
                emitAuthorizationState();
            }
            if (shouldRememberAutomaticAuthorizationBlock(mode, authorization)) {
                automaticAuthorizationBlockedFor = BuildConfig.VERSION_CODE + ":"
                        + authorization.fingerprint;
                automaticAuthorizationBlockReported = false;
            } else if (authorization.ok) {
                automaticAuthorizationBlockedFor = "";
                automaticAuthorizationBlockReported = false;
            }
            if (shouldRecordLaunchFailure(authorization)) {
                String error = authorization.authorizationRequired
                        ? authorization.error : "adb_authorization_failed: " + authorization.error;
                if (helperReady) {
                    emit("adb_authorization_failed_helper_preserved",
                            "mode", mode.name(), "error", error,
                            "helper_pid", current.pid);
                    attach(current);
                } else {
                    launchFailed(error, authorization.transportFailed());
                }
                return;
            }
            if (helperReady) {
                lastLaunchFailureAt = 0;
                attach(current);
                return;
            }

            if (!migrateHelperNamespace()) {
                launchFailed("helper_namespace_migration_failed");
                return;
            }
            // Authorization may have taken a minute. Inspect the actual owner again before replacing it.
            Ping owner;
            try {
                IBinder candidate = HelperLinks.find(HelperRegistration.GUARD);
                owner = pingForUpdate(candidate);
                if (owner.healthy() && !shouldReplaceInstalledHelper(owner)) {
                    attach(owner);
                    return;
                }
                if (owner.binder != null && owner.protocol >= 69) {
                    updateWatch.watch(owner.binder, "retire");
                    boolean busy;
                    try {
                        busy = TpmsClient.busy(owner.binder);
                    } catch (IllegalStateException rejected) {
                        // Older AVAS-only helpers reject STATUS until the controller reattaches.
                        // Let the next health check prove idleness before retiring this process.
                        emit("helper_replacement_deferred", "reason", "tpms_status_rejected",
                                "pid", owner.pid, "error", HelperStartupDiagnostics.describe(rejected));
                        transactAttach(owner.binder, false);
                        updateWatch.clear();
                        return;
                    }
                    if (busy) {
                        updateWatch.clear();
                        emit("helper_replacement_deferred", "reason", "tpms_active", "pid", owner.pid);
                        return;
                    }
                    if (stopped || HelperLinks.find(HelperRegistration.GUARD) != owner.binder) {
                        updateWatch.clear();
                        return;
                    }
                    if (!retireHelper(owner)) return;
                } else if (owner.binder == null && !"helper_unavailable".equals(owner.error)) {
                    emit("helper_ping_failed", "error", owner.error);
                    if (candidate != null && candidate.isBinderAlive()) return;
                }
            } catch (Exception failure) {
                launchFailed("helper_retirement: " + HelperStartupDiagnostics.describe(failure));
                return;
            }
            HelperStartupDiagnostics startup = new HelperStartupDiagnostics(
                    HelperStartupDiagnostics.Helper.GUARD, null);
            LocalAdbClient.Result launch = LocalAdbClient.executeAuthorized(
                    context, HelperLinks.protect(HelperRegistration.GUARD, launchCommand(context.getApplicationInfo().sourceDir,
                            Process.myUid(), BuildConfig.VERSION_CODE, owner)),
                    cancellationToken, this::emit);
            HelperLinks.launched(HelperRegistration.GUARD, launch);
            if (launch.superseded) {
                emit("authorization_superseded", "mode", mode.name(),
                        "next_mode", modeName(requestedForegroundMode()),
                        "stage", "helper_launch");
                return;
            }
            if (!shouldAwaitHelperReadiness(launch)) {
                if (launch.output.contains("helper_rejoin_pending")) {
                    updateWatch.pending(HelperBroker.pending(HelperRegistration.GUARD));
                } else if (launch.output.contains("helper_stop_timeout")) {
                    updateWatch.pending(HelperRegistration.receipt(
                            launch.output.replace("helper_stop_identity=", "byd_launch_identity=")));
                }
                launchFailed("helper_launch_failed: " + launch.error
                        + (launch.output.isEmpty() ? "" : ": " + launch.output),
                        launch.transportFailed());
                startup.failed(context, "shell_launch", launch, null);
                return;
            }
            if (launch.commandReadTimeout) {
                emit("helper_launch_read_timeout", "error", launch.error,
                        "fingerprint", launch.fingerprint);
            } else {
                emit("helper_launch_command", "attempt", startup.id, "exit", launch.exitCode,
                        "output", launch.output);
            }

            Ping started;
            try {
                started = awaitHelperReadiness(
                        launch, replacedPid,
                        () -> {
                            Ping result;
                            try {
                                result = pingForUpdate(HelperLinks.find(HelperRegistration.GUARD));
                            } catch (Exception lookup) {
                                result = Ping.failed("lookup_failed: " + HelperStartupDiagnostics.describe(lookup));
                            }
                            startup.ping = result.diagnostic(replacedPid);
                            return result;
                        },
                        SystemClock::elapsedRealtime,
                        Thread::sleep,
                        () -> mayContinueHelperReadiness(mode, cancellationToken));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            if (started == null) {
                if (mayContinueHelperReadiness(mode, cancellationToken)) {
                    launchFailed(launch.commandReadTimeout
                            ? "helper_binder_timeout_after_command_read_timeout: " + launch.error
                            : "helper_binder_timeout");
                    startup.failed(context, "binder_readiness", launch, null);
                } else {
                    reportHelperReadinessAbort(mode, cancellationToken);
                }
                return;
            }
            if (!mayContinueHelperReadiness(mode, cancellationToken)) {
                reportHelperReadinessAbort(mode, cancellationToken);
                return;
            }
            lastLaunchFailureAt = 0;
            emit("helper_launch", "ok", true, "attempt", startup.id, "output", launch.output,
                    "command_exit", launch.exitCode,
                    "command_read_timeout", launch.commandReadTimeout ? launch.error : "",
                    "helper_pid", started.pid);
            attach(started);
        }
    }

    private boolean retireHelper(Ping owner) throws Exception {
        IBinder previous = owner.binder;
        try {
            if (!updateWatch.linkForShutdown(previous, () -> retiredHelperDied(previous, owner.pid))) {
                emit("helper_replacement_deferred", "reason", "owner_changed", "pid", owner.pid);
                return false;
            }
            emit("helper_update_shutdown", "pid", owner.pid, "build", owner.build);
            transactNoArgs(previous, TurnSignalShellProtocol.TX_SHUTDOWN);
            updateWatch.shutdownAccepted(previous);
            emit("helper_update_wait", "pid", owner.pid, "reason", "shutdown_accepted");
            return true;
        } catch (android.os.DeadObjectException exited) {
            emit("helper_update_released", "pid", owner.pid, "reason", "already_dead",
                    "error", HelperStartupDiagnostics.describe(exited));
            updateWatch.release(previous);
            return true;
        } catch (Exception failure) {
            updateWatch.release(previous);
            throw failure;
        }
    }

    private void retiredHelperDied(IBinder previous, int pid) {
        if (stopped) return;
        try {
            // Serialize with launch/attach. A successful launch has already cleared the watch.
            worker.execute(() -> {
                if (stopped) return;
                boolean current = updateWatch.release(previous);
                emit("helper_update_released", "pid", pid, "reason", "binder_died",
                        "waiting", current);
                if (!current || GuardRecovery.isUserShutdownActive(context)) return;
                lastLaunchFailureAt = 0;
                if (requestedForegroundMode() != null) {
                    emit("helper_replacement_deferred", "reason", "foreground_authorization", "pid", pid);
                    return;
                }
                ensureRunning(LocalAdbClient.PromptMode.NEVER, false);
            });
        } catch (RejectedExecutionException closed) {
            if (!stopped) emit("helper_update_resume_failed", "pid", pid,
                    "error", HelperStartupDiagnostics.describe(closed));
        }
    }

    private void launchFailed(String error) {
        launchFailed(error, false);
    }

    private void launchFailed(String error, boolean transportUnavailable) {
        healthy = false;
        clearHelper(null);
        primaryError = error;
        lastLaunchFailureAt = SystemClock.elapsedRealtime();
        launchFailureWasTransport = transportUnavailable;
        failPendingAvas(error);
        emit("helper_launch", "ok", false, "error", error);
        emit("telemetry_ready", "ok", false, "listener_ok", false,
                "poll_ok", false, "control_ready", false, "error", error);
    }

    static boolean shouldRecordLaunchFailure(LocalAdbClient.Result result) {
        return !result.ok && !result.superseded;
    }

    static boolean shouldAwaitHelperReadiness(LocalAdbClient.Result launch) {
        return launch.ok || launch.commandReadTimeout
                || (launch.exitCode == 1 && launch.output.trim().endsWith("service_unconfirmed"));
    }

    static Ping awaitHelperReadiness(
            LocalAdbClient.Result launch,
            int replacedPid,
            Supplier<Ping> probe,
            LongSupplier elapsedRealtime,
            HelperReadinessSleeper sleeper,
            BooleanSupplier mayContinue) throws InterruptedException {
        if (!shouldAwaitHelperReadiness(launch)) return null;
        long deadline = elapsedRealtime.getAsLong() + HELPER_READINESS_TIMEOUT_MS;
        do {
            if (!mayContinue.getAsBoolean()) return null;
            Ping current = probe.get();
            if (current.healthy() && current.pid != replacedPid) {
                return mayContinue.getAsBoolean() ? current : null;
            }
            if (!mayContinue.getAsBoolean()) return null;
            sleeper.sleep(HELPER_READINESS_INTERVAL_MS);
        } while (elapsedRealtime.getAsLong() < deadline);
        return null;
    }

    private boolean mayContinueHelperReadiness(
            LocalAdbClient.PromptMode mode, long cancellationToken) {
        return !stopped
                && !LegacySettingsImporter.blocksRuntime(context)
                && LocalAdbClient.isCancellationTokenCurrent(cancellationToken)
                && !isSupersededByRequest(mode, requestedForegroundMode());
    }

    private void reportHelperReadinessAbort(
            LocalAdbClient.PromptMode mode, long cancellationToken) {
        if (stopped) return;
        if (LegacySettingsImporter.blocksRuntime(context)) {
            emit("runtime_blocked", "reason", "legacy_handover");
            return;
        }
        if (!LocalAdbClient.isCancellationTokenCurrent(cancellationToken)
                || isSupersededByRequest(mode, requestedForegroundMode())) {
            emit("authorization_superseded", "mode", mode.name(),
                    "next_mode", modeName(requestedForegroundMode()),
                    "stage", "helper_binder_wait");
        }
    }

    @FunctionalInterface
    interface HelperReadinessSleeper {
        void sleep(long millis) throws InterruptedException;
    }

    static boolean shouldRememberAutomaticAuthorizationBlock(
            LocalAdbClient.PromptMode mode, LocalAdbClient.Result result) {
        return mode != LocalAdbClient.PromptMode.NEVER && result.authorizationRequired;
    }

    static boolean canReuseHealthyHelperBeforeAuthorization(
            boolean helperReady, LocalAdbClient.PromptMode mode) {
        return helperReady && mode == LocalAdbClient.PromptMode.NEVER;
    }

    static boolean isSupersededByRequest(
            LocalAdbClient.PromptMode mode, LocalAdbClient.PromptMode requestedMode) {
        return requestedMode != null && mode != requestedMode;
    }

    static boolean shouldBlockAutomaticAuthorization(
            LocalAdbClient.PromptMode mode, String blockedIdentity, String currentIdentity) {
        return mode != LocalAdbClient.PromptMode.FORCE
                && !blockedIdentity.isEmpty()
                && blockedIdentity.equals(currentIdentity);
    }

    private void emitAuthorizationState() {
        AdbAuthorizationSession.RequestSnapshot snapshot =
                LocalAdbClient.AUTHORIZATION.foregroundSnapshot();
        emit("adb_auth_state", "pending", snapshot != null && snapshot.isActive(),
                "request_id", snapshot == null ? 0L : snapshot.requestId,
                "mode", modeName(snapshot != null && snapshot.isActive() ? snapshot.mode : null));
    }

    private static String modeName(LocalAdbClient.PromptMode mode) {
        return mode == null ? "NONE" : mode.name();
    }

    private String authorizationIdentity() {
        return BuildConfig.VERSION_CODE + ":" + LocalAdbClient.keyFingerprint(context);
    }

    private void attach(Ping ping) {
        if (stopped || !ping.healthy()) return;
        IBinder value = ping.binder;
        if (helper != value) {
            try {
                installHelper(value, ping.pid);
            } catch (Throwable error) {
                launchFailed("helper_link_to_death_failed: " + summary(error));
                return;
            }
        }
        try {
            transactLogging(value, TurnSignalShellProtocol.DESCRIPTOR,
                    TurnSignalShellProtocol.TX_CONFIGURE_LOGGING);
            transactAttach(value, GuardRecovery.shouldRecover(context));
            transactCallback(value);
            transactMotionTelemetry(value,
                    settings.getBoolean("motion_monitoring_enabled", false));
            transactConfig(value);
            transactHazardThanksConfig(value);
            musicFocusActive = false;
            transactMusicConfig(value,
                    settings.getBoolean("music_visualizer_enabled", false),
                    settings.getBoolean("music_capture_focus_on_open", true),
                    settings.getBoolean("music_engine_visualization_enabled", false));
            transactParkingRadarConfig(value,
                    CameraHelperService.anyParkingEnabled(settings));
            transactNoArgs(value, TurnSignalShellProtocol.TX_REPORT_STATUS);
            healthy = true;
            primaryError = "";
            settings.edit().putString("helper_apk_marker", apkMarker).apply();
            updateWatch.clear();
            emit("helper_ping", "ok", true, "protocol", ping.protocol,
                    "build", ping.build, "pid", ping.pid);
        } catch (Throwable error) {
            clearHelper(value);
            healthy = false;
            primaryError = "helper_attach_failed: " + summary(error);
            emit("helper_attach", "ok", false, "error", primaryError);
            emit("telemetry_ready", "ok", false, "listener_ok", false,
                    "poll_ok", false, "control_ready", false, "error", primaryError);
            failPendingAvas(primaryError);
        }
        if (healthy && helper == value) {
            if (!cameraRuntimeHost && !stopped) TaskMonitorLink.connect(value, settings);
            syncRescueConfig(value);
            syncSteeringModel(value, true);
            syncAvas(value);
            if (pendingAvas.completeAttachSync()) reportAvasStatus(value);
        }
    }

    private void helperDied(IBinder deadHelper, int deadPid) {
        boolean stale;
        String diedAudition = "";
        String diedMicrophone = "";
        synchronized (this) {
            stale = helper != deadHelper;
            if (!stale) {
                if (!cameraRuntimeHost) TaskMonitorLink.disconnect(deadHelper);
                helper = null;
                helperDeathRecipient = null;
                healthy = false;
                primaryError = "helper_binder_died";
                lastLaunchFailureAt = 0;
                diedAudition = desiredAvasAudition;
                desiredAvasAudition = "";
                diedMicrophone = desiredAvasMicrophone;
                desiredAvasMicrophone = "";
            }
        }
        if (stale) {
            emit("helper_death_ignored", "pid", deadPid, "reason", "stale_binder");
            return;
        }
        emit("helper_death", "pid", deadPid, "error", primaryError,
                "audition_session_id", diedAudition,
                "microphone_session_id", diedMicrophone);
        if (TurnSignalShellProtocol.isAvasSessionAllowed(diedMicrophone)) {
            avasMicrophoneStatus(diedMicrophone, "error", "helper_binder_died");
        }
        if (!stopped) worker.execute(() -> ensureRunning(LocalAdbClient.PromptMode.NEVER, true));
    }

    private boolean sendConfig(
            boolean enabled, float outward, float center, int delayMs, int maxSpeedKph) {
        IBinder value = helper;
        if (!healthy || value == null) return false;
        try {
            transactConfig(value, enabled, outward, center, delayMs, maxSpeedKph);
            return true;
        } catch (Throwable error) {
            clearHelper(value);
            healthy = false;
            primaryError = "guard_config_binder_error: " + summary(error);
            emit("helper_ping_failed", "error", primaryError);
            return false;
        }
    }

    private boolean sendMusicConfig(boolean enabled, boolean captureFocusOnOpen,
            boolean engineVisualizationEnabled) {
        IBinder value = helper;
        if (!healthy || value == null) return false;
        try {
            transactMusicConfig(value, enabled, captureFocusOnOpen, engineVisualizationEnabled);
            return true;
        } catch (Throwable error) {
            clearHelper(value);
            healthy = false;
            primaryError = "music_config_binder_error: " + summary(error);
            emit("helper_ping_failed", "error", primaryError);
            return false;
        }
    }

    private boolean sendParkingRadarConfig(boolean anyEnabled) {
        IBinder value = helper;
        if (!healthy || value == null) return false;
        try {
            transactParkingRadarConfig(value, anyEnabled);
            return true;
        } catch (Throwable error) {
            clearHelper(value);
            healthy = false;
            primaryError = "parking_radar_config_binder_error: " + summary(error);
            emit("helper_ping_failed", "error", primaryError);
            return false;
        }
    }

    private void startAvasManualNow(String profileId) {
        AvasConfig config;
        AvasConfig.Profile profile;
        try {
            config = avasLibrary.loadConfig();
            profile = config.profile(profileId);
            if (profile.selectedAssetId.isEmpty()) {
                throw new IllegalStateException("no selected AVAS asset");
            }
            if (!avasLibrary.preparedFile(profile.selectedAssetId).isFile()) {
                throw new IllegalStateException("selected AVAS asset is not ready");
            }
        } catch (Throwable error) {
            emitAvasError("manual_start", profileId, null, summary(error));
            return;
        }
        IBinder value = healthyHelper();
        if (value == null) {
            ensureRunning(LocalAdbClient.PromptMode.NEVER, false);
            value = healthyHelper();
        }
        if (value == null) {
            emitAvasError("manual_start", profileId, profile.selectedAssetId,
                    "helper_unavailable");
            return;
        }
        try {
            if (!ensureAvasAsset(value, profileId, profile.assets, profile.selectedAssetId)) {
                emitAvasError("manual_start", profileId, profile.selectedAssetId,
                        "asset_transfer_failed");
                reportAvasStatus(value);
                return;
            }
            transactAvasConfig(value, config);
            transactAvasProfile(value, TurnSignalShellProtocol.TX_START_AVAS_MANUAL, profileId);
        } catch (Throwable error) {
            emitAvasError("manual_start", profileId, profile.selectedAssetId, summary(error));
            reportAvasStatus(value);
        }
    }

    private void dispatchAvasEngineNow(boolean liveToggle) {
        String stage = liveToggle ? "engine_toggle" : "engine_start";
        AvasConfig config;
        try {
            config = avasLibrary.loadConfig();
            if (!config.engine.enabled) {
                throw new IllegalStateException("engine is disabled");
            }
            if (!config.engine.exteriorEnabled && !config.engine.interiorEnabled) {
                throw new IllegalStateException("engine outputs are disabled");
            }
        } catch (Throwable error) {
            emitAvasError(stage, "engine", null, summary(error));
            return;
        }
        IBinder value = healthyHelper();
        if (value == null) {
            ensureRunning(LocalAdbClient.PromptMode.NEVER, false);
            value = healthyHelper();
        }
        if (value == null) {
            emitAvasError(stage, "engine", null, "helper_unavailable");
            return;
        }
        try {
            transactAvasConfig(value, config);
            transactNoArgs(value, liveToggle ? TurnSignalShellProtocol.TX_TOGGLE_AVAS_ENGINE
                    : TurnSignalShellProtocol.TX_START_AVAS_ENGINE);
        } catch (Throwable error) {
            emitAvasError(stage, "engine", null, summary(error));
            reportAvasStatus(value);
        }
    }

    private int engineKey() {
        return CameraButtonBindings.load(settings, CameraButtonBindings.Action.AvasEngine).keyCode;
    }

    private void syncAvas(IBinder value) {
        confirmedAvas = null;
        try {
            avasLibrary.ensureBuiltins();
            String saved = settings.getString(AvasAudioLibrary.PREF_CONFIG, "");
            int key = engineKey();
            AvasConfig config = avasLibrary.loadConfig();
            boolean transferred = true;
            for (AvasConfig.Profile profile : config.profiles) {
                for (AvasConfig.Asset asset : profile.assets) {
                    transferred &= ensureAvasAsset(value, profile.id, profile.assets, asset.id);
                }
            }
            if (transactAvasConfig(value, config) && transferred) {
                confirmedAvas = value;
                confirmedAudioSettings = saved;
                confirmedEngineKey = key;
            }
        } catch (Throwable error) {
            emitAvasError("config", null, null, summary(error));
        }
    }

    private boolean ensureAvasAsset(IBinder value, String profileId,
            java.util.List<AvasConfig.Asset> assets, String assetId) {
        synchronized (this) {
            if (avasSyncedBinder == value && transferredAvasAssets.contains(assetId)) return true;
        }
        boolean declared = false;
        for (AvasConfig.Asset asset : assets) {
            if (asset.id.equals(assetId)) {
                declared = true;
                break;
            }
        }
        if (!declared) {
            emitAvasError("asset_transfer", profileId, assetId, "asset_not_in_profile");
            return false;
        }
        try (ParcelFileDescriptor descriptor = avasLibrary.openPrepared(assetId)) {
            transactAvasAsset(value, assetId, descriptor);
            synchronized (this) {
                if (avasSyncedBinder == value) transferredAvasAssets.add(assetId);
            }
            return true;
        } catch (Throwable error) {
            emitAvasError("asset_transfer", profileId, assetId, summary(error));
            return false;
        }
    }

    private IBinder healthyHelper() {
        IBinder value = helper;
        return healthy && value != null && value.isBinderAlive() ? value : null;
    }

    private boolean deferPendingAvasConfiguration() {
        synchronized (this) {
            return !stopped && shouldDeferAvasReadiness(LocalAdbClient.hasAuthorizedIdentity(context),
                    authorizationPending || requestedForegroundMode() != null)
                    && pendingAvas.deferConfigurationIf(true);
        }
    }

    private boolean deferPendingAvasStatus() {
        synchronized (this) {
            return !stopped && shouldDeferAvasReadiness(LocalAdbClient.hasAuthorizedIdentity(context),
                    authorizationPending || requestedForegroundMode() != null)
                    && pendingAvas.deferStatusIf(true);
        }
    }

    private void failPendingAvas(String error) {
        // Automatic configuration/status wait for authorization; playback errors remain explicit.
        if (shouldDeferAvasReadiness(LocalAdbClient.hasAuthorizedIdentity(context),
                requestedForegroundMode() != null)) return;
        for (String stage : pendingAvas.takeFailureStages()) {
            emitAvasError(stage, null, null, error);
        }
    }

    static boolean shouldDeferAvasReadiness(boolean authorizedIdentity, boolean authorizationPending) {
        return !authorizedIdentity || authorizationPending;
    }

    static final class PendingAvasOperations {
        private boolean configuration;
        private boolean status;

        synchronized boolean deferConfigurationIf(boolean readinessPending) {
            if (!readinessPending) return false;
            configuration = true;
            return true;
        }

        synchronized boolean deferStatusIf(boolean readinessPending) {
            if (!readinessPending) return false;
            status = true;
            return true;
        }

        synchronized boolean completeAttachSync() {
            configuration = false;
            boolean reportStatus = status;
            status = false;
            return reportStatus;
        }

        synchronized String[] takeFailureStages() {
            String[] stages;
            if (configuration && status) stages = new String[] {"config", "status"};
            else if (configuration) stages = new String[] {"config"};
            else if (status) stages = new String[] {"status"};
            else stages = new String[0];
            configuration = false;
            status = false;
            return stages;
        }

        synchronized void clear() {
            configuration = false;
            status = false;
        }
    }

    private void reportAvasStatus(IBinder value) {
        try {
            transactNoArgs(value, TurnSignalShellProtocol.TX_REPORT_AVAS_STATUS);
        } catch (Throwable error) {
            emitAvasError("status", null, null, summary(error));
        }
    }

    private static void requireAvasProfile(String profileId) {
        if (!TurnSignalShellProtocol.isAvasProfileAllowed(profileId)) {
            throw new IllegalArgumentException("invalid AVAS profile id");
        }
    }

    private void emitAvasError(String stage, String profileId, String assetId, String error) {
        if (profileId != null && assetId != null) {
            emit("avas_error", "stage", stage, "profile_id", profileId,
                    "asset_id", assetId, "error", error);
        } else if (profileId != null) {
            emit("avas_error", "stage", stage, "profile_id", profileId, "error", error);
        } else if (assetId != null) {
            emit("avas_error", "stage", stage, "asset_id", assetId, "error", error);
        } else {
            emit("avas_error", "stage", stage, "error", error);
        }
    }

    private boolean transactManual(int payload) {
        IBinder value = helper;
        if (value == null) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeInt(payload);
            requireTransact(value, TurnSignalShellProtocol.TX_SET_MANUAL_STATE, data, reply);
            return true;
        } catch (Throwable error) {
            primaryError = "manual_binder_error: " + summary(error);
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void transactAttach(IBinder value, boolean recoveryEnabled) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeStrongBinder(controllerToken);
            data.writeInt(recoveryEnabled ? 1 : 0);
            requireTransact(value, TurnSignalShellProtocol.TX_ATTACH_CONTROLLER, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void transactConfig(IBinder value) throws Exception {
        transactConfig(value,
                settings.getBoolean("guard_enabled", false),
                settings.getFloat("outward_deg", 90.0f),
                settings.getFloat("center_deg", 10.0f),
                settings.getInt("correction_delay_ms", 100),
                settings.getInt("max_speed_kph", 30));
    }

    private void transactConfig(
            IBinder value, boolean enabled, float outward, float center,
            int delayMs, int maxSpeedKph) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeInt(enabled ? 1 : 0);
            data.writeFloat(outward);
            data.writeFloat(center);
            data.writeInt(delayMs);
            data.writeInt(maxSpeedKph);
            data.writeInt(settings.getInt("assumed_latch_state", -1));
            requireTransact(value, TurnSignalShellProtocol.TX_CONFIGURE_GUARD, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void transactCallback(IBinder value) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeStrongBinder(callback);
            requireTransact(value, TurnSignalShellProtocol.TX_REGISTER_CALLBACK, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void transactHazardThanksConfig(IBinder value) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeInt(HazardThanksSettings.enabled(settings) ? 1 : 0);
            data.writeInt(HazardThanksSettings.flashes(settings));
            requireTransact(value, TurnSignalShellProtocol.TX_CONFIGURE_HAZARD_THANKS, data, reply);
        } finally { data.recycle(); reply.recycle(); }
    }

    private void transactMotionTelemetry(IBinder value, boolean enabled) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeInt(enabled ? 1 : 0);
            requireTransact(value, TurnSignalShellProtocol.TX_SET_MOTION_TELEMETRY,
                    data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void transactMusicConfig(IBinder value, boolean enabled,
            boolean captureFocusOnOpen, boolean engineVisualizationEnabled) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeInt(enabled ? 1 : 0);
            data.writeInt(captureFocusOnOpen ? 1 : 0);
            data.writeInt(engineVisualizationEnabled ? 1 : 0);
            data.writeInt(settings.getBoolean(MusicSettings.ARTWORK, MusicSettings.DEFAULT_SHOW_ARTWORK) ? 1 : 0);
            data.writeInt(settings.getBoolean(MusicSettings.PLAYER_ICON, MusicSettings.DEFAULT_SHOW_PLAYER_ICON) ? 1 : 0);
            data.writeString(MusicSettings.encode(MusicSettings.excluded(settings)));
            requireTransact(value, TurnSignalShellProtocol.TX_CONFIGURE_MUSIC, data, reply);
            boolean active = enabled && captureFocusOnOpen;
            if (active && !musicFocusActive) WeatherRefreshAccessibilityService.replayMusicForeground();
            musicFocusActive = active;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    void steeringDemand(boolean needed, boolean force) {
        boolean changed = steeringNeeded != needed;
        steeringNeeded = needed;
        if (!needed || stopped || (!changed && !force)) return;
        worker.execute(() -> {
            if (force) steeringModelFailureCache = null;
            syncSteeringModel(helper, true);
        });
    }

    private void syncSteeringModel(IBinder value, boolean attaching) {
        if (!steeringNeeded) return;
        if (stopped || value == null || helper != value || !healthy) return;
        if (steeringModelLoadPending) return;
        long now = SystemClock.elapsedRealtime();
        if (!attaching && now - steeringModelSelectionAt < RETRY_BACKOFF_MS) {
            if (steeringModel != null && steeringModelHelper != value) {
                configureSteeringModel(value, steeringModel, steeringCapture);
            } else if (!ReverseSteeringModelConfig.shouldLoadAfterCachedFailure(
                    steeringSelection, steeringModelFailureCache)
                    && steeringModelHelper != value) {
                configureSteeringModel(value, null, steeringCapture);
            }
            return;
        }
        steeringModelSelectionAt = now;
        steeringModelLoadPending = true;
        if (!steeringMainHandler.post(this::prepareSteeringModelOnMain)) {
            steeringModelLoadPending = false;
            reportSteeringModelFailure(
                    new IllegalStateException("app main handler rejected task"), null);
        }
    }

    private void prepareSteeringModelOnMain() {
        if (stopped) return;
        ReverseSteeringModelConfig.PreparedModel selection = null;
        Throwable failure = null;
        try {
            selection = ReverseSteeringModelConfig.prepareLoad(context);
        } catch (Throwable error) {
            failure = error;
        }
        final ReverseSteeringModelConfig.PreparedModel prepared = selection;
        final Throwable preparationFailure = failure;
        try {
            worker.execute(() -> {
                finishSteeringModelSelection(prepared, preparationFailure);
            });
        } catch (RejectedExecutionException ignored) {
            // Controller shutdown already owns cleanup; never revive a stopped worker.
        }
    }

    private void finishSteeringModelSelection(
            ReverseSteeringModelConfig.PreparedModel prepared, Throwable failure) {
        if (stopped) return;
        ReverseSteeringModelConfig.Selection selection = null;
        if (failure == null) {
            try {
                selection = prepared.resolve(readCameraRendererMarker(helper));
            } catch (Throwable error) {
                failure = error;
            }
        }
        if (failure != null) {
            steeringModelLoadPending = false;
            steeringSelection = null;
            steeringCapture = null;
            steeringModel = null;
            steeringModelFailureCache = null;
            configureSteeringModel(helper, null, null);
            reportSteeringModelFailure(failure, null);
            return;
        }

        boolean changed = steeringSelection == null || !steeringSelection.sameIdentity(selection);
        steeringSelection = selection;
        if (changed) {
            steeringCapture = null;
            steeringModel = null;
            steeringModelFailureCache = null;
            steeringFailureSelection = null;
            steeringFailureMessage = "";
            configureSteeringModel(helper, null, null);
        }
        if (!ReverseSteeringModelConfig.shouldLoadAfterCachedFailure(
                selection, steeringModelFailureCache)) {
            steeringModelLoadPending = false;
            if (steeringModelHelper != helper) configureSteeringModel(helper, null, steeringCapture);
            return;
        }
        if (steeringModel != null) {
            steeringModelLoadPending = false;
            if (steeringModelHelper != helper) {
                configureSteeringModel(helper, steeringModel, steeringCapture);
            }
            return;
        }

        try {
            steeringCapture = selection.load();
            if (!steeringCapture.boundsAvailable) {
                steeringModelFailureCache = selection;
                configureSteeringModel(helper, null, steeringCapture);
                reportSteeringModelFailure(
                        new IllegalArgumentException(steeringCapture.parseError), steeringCapture);
            } else {
                steeringModel = steeringCapture.toConfig();
                steeringModelFailureCache = null;
                steeringFailureSelection = null;
                steeringFailureMessage = "";
                configureSteeringModel(helper, steeringModel, steeringCapture);
            }
        } catch (Throwable readFailure) {
            steeringModelFailureCache = isDeterministicSteeringFailure(readFailure)
                    ? selection : null;
            configureSteeringModel(helper, null, steeringCapture);
            reportSteeringModelFailure(readFailure, steeringCapture);
        } finally {
            steeringModelLoadPending = false;
        }
    }

    private ReverseSteeringModelConfig.RendererMarker readCameraRendererMarker(IBinder value)
            throws Exception {
        if (value == null || !value.isBinderAlive()) {
            throw new IllegalStateException("renderer marker helper unavailable");
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            requireTransact(value, TurnSignalShellProtocol.TX_READ_CAMERA_RENDERER_MARKER,
                    data, reply);
            JSONObject marker = new JSONObject(reply.readString());
            return new ReverseSteeringModelConfig.RendererMarker(
                    marker.optString("status", "error"),
                    marker.optString("renderer", ""),
                    marker.optString("path", ""),
                    marker.optString("error", ""));
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void configureSteeringModel(
            IBinder value, ReverseSteeringModelConfig model,
            ReverseSteeringModelConfig.Capture capture) {
        if (stopped || value == null || helper != value || !healthy) return;
        if (model == null && steeringUnavailableSent && steeringModelHelper == value) return;
        try {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
                data.writeString(model == null ? null : model.model);
                if (model != null) {
                    data.writeFloat(model.minimumDegrees);
                    data.writeFloat(model.maximumDegrees);
                }
                requireTransact(value, TurnSignalShellProtocol.TX_CONFIGURE_REVERSE_STEERING,
                        data, reply);
                steeringModelHelper = value;
                steeringUnavailableSent = model == null;
                if (model != null) {
                    steeringFailureSelection = null;
                    steeringFailureMessage = "";
                    emit("reverse_steering_model", "available", true, "model", model.model,
                            "model_value", capture.modelValue,
                            "renderer_selection_source", capture.rendererSelectionSource,
                            "renderer_marker_status", capture.rendererMarkerStatus,
                            "renderer_marker_path", capture.rendererMarkerPath,
                            "renderer", capture.renderer, "resource_suffix", capture.resourceSuffix,
                            "configuration_path", capture.configurationPath,
                            "minimum_degrees", model.minimumDegrees,
                            "maximum_degrees", model.maximumDegrees,
                            "raw_steering_parameters", capture.rawSteeringParameters,
                            "provisional_bounds", capture.provisionalBounds);
                }
            } finally {
                data.recycle();
                reply.recycle();
            }
        } catch (Throwable failure) {
            steeringModelHelper = null;
            // Model availability must never make the camera/AVAS helper unavailable.
            reportSteeringModelFailure(failure, capture);
        }
    }

    private static boolean isDeterministicSteeringFailure(Throwable failure) {
        return failure instanceof IllegalArgumentException
                || failure instanceof java.io.FileNotFoundException;
    }

    private void reportSteeringModelFailure(
            Throwable failure, ReverseSteeringModelConfig.Capture capture) {
        ReverseSteeringModelConfig.Selection selection = steeringSelection;
        String message = summary(failure);
        if (steeringFailureMessage.equals(message)
                && ((selection == null && steeringFailureSelection == null)
                || (selection != null && selection.sameIdentity(steeringFailureSelection)))) return;
        steeringFailureSelection = selection;
        steeringFailureMessage = message;
        if (capture == null) {
            emit("reverse_steering_model", "available", false, "error", message,
                    "model", selection == null ? "" : selection.model,
                    "model_value", selection == null ? -1 : selection.modelValue,
                    "renderer", selection == null ? "" : selection.renderer,
                    "renderer_selection_source", selection == null ? "" : selection.rendererSelectionSource,
                    "renderer_marker_status", selection == null ? "" : selection.rendererMarkerStatus,
                    "renderer_marker_path", selection == null ? "" : selection.rendererMarkerPath,
                    "configuration_path", selection == null ? "" : selection.configurationPath,
                    "stack", Log.getStackTraceString(failure));
            return;
        }
        emit("reverse_steering_model", "available", false, "error", message,
                "stack", Log.getStackTraceString(failure), "model", capture.model,
                "model_value", capture.modelValue,
                "renderer_selection_source", capture.rendererSelectionSource,
                "renderer_marker_status", capture.rendererMarkerStatus,
                "renderer_marker_path", capture.rendererMarkerPath,
                "renderer", capture.renderer, "resource_suffix", capture.resourceSuffix,
                "configuration_path", capture.configurationPath,
                "raw_steering_parameters", capture.rawSteeringParameters,
                "provisional_bounds", capture.provisionalBounds);
    }

    private void transactParkingRadarConfig(IBinder value, boolean anyEnabled) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeInt(anyEnabled ? 1 : 0);
            requireTransact(value, TurnSignalShellProtocol.TX_CONFIGURE_PARKING_RADAR,
                    data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void syncRescueConfig(IBinder value) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeInt(rescueButtonsNeeded ? 1 : 0);
            requireTransact(value, TurnSignalShellProtocol.TX_CONFIGURE_RESCUE, data, reply);
        } catch (Throwable failure) {
            emit("rescue_transport", "connected", false, "session_id", "",
                    "reason", "config_" + failure.getClass().getSimpleName());
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private boolean transactAvasConfig(IBinder value, AvasConfig config) throws Exception {
        confirmedAvas = null;
        AvasConfig.Engine engine = config.engine;
        if (engine.buttonOnly && engineKey() < 0) {
            config = config.withEngine(new AvasConfig.Engine(engine.enabled, engine.packId,
                    engine.exteriorEnabled, engine.exteriorVolume, engine.interiorEnabled,
                    engine.interiorVolume, engine.navigationPriority, false, engine.soundInPark));
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeString(config.toJson());
            requireTransact(value, TurnSignalShellProtocol.TX_CONFIGURE_AVAS, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
        try { provisionEnginePack(value, config.engine.packId); return true; }
        catch (Exception failure) {
            // Configuration is already delivered; only this engine waits for its content.
            emit("avas_engine_pack_transfer_error", "pack", config.engine.packId,
                    "error", Log.getStackTraceString(failure));
            return false;
        }
    }

    private void provisionEnginePack(IBinder value, String id) throws Exception {
        OptionalPackCatalog.Pack pack = OptionalPackCatalog.engine(id);
        if (pack.bundled()) return;
        java.io.File root = OptionalPacks.get(context).root();
        if (!OptionalPackFiles.ready(root, pack)) return;
        if (transactEnginePack(value, id, null)) return;
        try (ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(OptionalPackFiles.archive(root, pack),
                ParcelFileDescriptor.MODE_READ_ONLY)) {
            if (!transactEnginePack(value, id, descriptor)) throw new java.io.IOException("Helper did not install engine pack: " + id);
        }
    }

    private static boolean transactEnginePack(IBinder value, String id, ParcelFileDescriptor descriptor) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeString(id);
            data.writeInt(descriptor == null ? 0 : 1);
            if (descriptor != null) descriptor.writeToParcel(data, 0);
            requireTransact(value, TurnSignalShellProtocol.TX_INSTALL_ENGINE_PACK, data, reply);
            return reply.readInt() != 0;
        } finally { data.recycle(); reply.recycle(); }
    }

    private static void transactAvasAsset(
            IBinder value, String assetId, ParcelFileDescriptor descriptor) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeString(assetId);
            descriptor.writeToParcel(data, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            requireTransact(value, TurnSignalShellProtocol.TX_INSTALL_AVAS_ASSET, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void transactAvasProfile(IBinder value, int transaction, String profileId)
            throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeString(profileId);
            requireTransact(value, transaction, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void transactNoArgs(IBinder value, int code) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            requireTransact(value, code, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void transactCameraNoArgs(IBinder value, int code) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            requireTransact(value, code, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void requireTransact(IBinder binder, int code, Parcel data, Parcel reply)
            throws Exception {
        if (!binder.transact(code, data, reply, 0)) {
            throw new IllegalStateException("binder transaction rejected: " + code);
        }
        reply.readException();
    }

    private Ping pingForUpdate(IBinder candidate) {
        if (candidate == null || healthy && candidate == helper) return ping(candidate);
        updateWatch.watch(candidate, "ping");
        Ping result = ping(candidate);
        if (result.binder != null) {
            try {
                if (stopped || candidate != HelperLinks.find(HelperRegistration.GUARD)) {
                    updateWatch.clear();
                    return Ping.failed("helper_owner_changed");
                }
            } catch (Exception error) {
                return Ping.failed("helper_lookup: " + HelperStartupDiagnostics.describe(error));
            }
            updateWatch.clear();
        }
        return result;
    }

    static Ping probeGuard() throws Exception {
        IBinder binder = HelperLinks.find(HelperRegistration.GUARD);
        return ping(binder);
    }

    static Ping ping(IBinder value) {
        return ping(value, false);
    }

    static Ping ping(IBinder value, boolean propagateAccessDenial) {
        if (value == null) return Ping.failed("helper_unavailable");
        if (!value.isBinderAlive()) return Ping.failed("binder_dead");
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            if (!value.transact(TurnSignalShellProtocol.TX_PING, data, reply, 0)) {
                return Ping.failed("ping_rejected");
            }
            reply.readException();
            int protocol = reply.readInt();
            int build = reply.readInt();
            int pid = reply.readInt();
            String incompatible = TurnSignalShellProtocol.compatibilityError(protocol, build);
            return new Ping(value, protocol, build, pid,
                    incompatible.isEmpty() && pid <= 0 ? "invalid_pid" : incompatible,
                    reply.dataAvail() > 0 ? reply.readString() : "");
        } catch (Throwable error) {
            if (propagateAccessDenial && error instanceof SecurityException) throw (SecurityException) error;
            return Ping.failed("ping_failed: " + HelperStartupDiagnostics.describe(error));
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private IBinder resolveHelper() {
        IBinder cached = helper;
        if (cached != null && cached.isBinderAlive()) return cached;
        try {
            return HelperLinks.find(HelperRegistration.GUARD);
        } catch (Throwable error) {
            primaryError = "service_manager_error: " + summary(error);
            return null;
        }
    }

    private IBinder ensureCameraHelper() throws Exception {
        return ensureCameraHelper(false);
    }

    private IBinder ensureCameraHelper(boolean forceFresh) throws Exception {
        return ensureCameraHelper(forceFresh, null);
    }

    private IBinder ensureCameraHelper(boolean forceFresh, IBinder staleBinder)
            throws Exception {
        if (stopped || LegacySettingsImporter.blocksRuntime(context)) {
            throw new IllegalStateException("runtime blocked by shutdown or legacy handover");
        }
        IBinder stale = forceFresh
                ? (staleBinder == null ? cameraHelper : staleBinder) : null;
        CameraHelperResolution resolution = resolveCameraHelperFlow(
                forceFresh ? null : cameraHelper,
                this::cameraPing,
                forceFresh ? () -> {
                    IBinder candidate = resolveCameraHelper();
                    return candidate == stale ? null : candidate;
                } : this::resolveCameraHelper,
                () -> {
                    if (stopped || (!cameraRuntimeHost && !migrateHelperNamespace())) {
                        return java.util.concurrent.CompletableFuture.completedFuture(LocalAdbClient.Result.failed(
                                "helper_namespace_migration_failed", "", -1, "unavailable"));
                    }
                    return launchCameraAsync(false, forceFresh);
                },
                SystemClock::elapsedRealtime,
                Thread::sleep,
                3_000, () -> stopped);
        IBinder value = resolution.binder;
        LocalAdbClient.Result launch = resolution.launch;
        if (stopped) throw new IllegalStateException("camera launch cancelled by shutdown");
        if (value == null || cameraHelper != value)
            emitCameraStartupJournal(false, value == null ? "not_ready" : "binder_ready");
        if (value == null && resolution.pendingLaunch instanceof CameraLaunchAttempt) {
            CameraLaunchAttempt attempt = (CameraLaunchAttempt) resolution.pendingLaunch;
            emit("camera_launch_not_ready", "generation", attempt.generation, "pid", attempt.pid,
                    "start_ticks", attempt.startTicks, "deadline_ms", attempt.deadlineMs,
                    "elapsed_ms", SystemClock.elapsedRealtime(), "command_finished", attempt.isDone());
        }
        if (launch != null && value == null)
            throw new IllegalStateException(cameraHelperFailureMessage(launch));
        int pid = cameraHelperPid(value);
        if (pid <= 0) throw new IllegalStateException("camera_shell_binder_timeout");
        synchronized (this) {
            CameraLaunchAttempt attempt = cameraLaunch instanceof CameraLaunchAttempt
                    ? (CameraLaunchAttempt) cameraLaunch : null;
            if (attempt != null && !attempt.ready
                    && (attempt == resolution.pendingLaunch || attempt.pid == pid)) {
                attempt.ready = true;
                emit("camera_launch_ready", "generation", attempt.generation, "pid", pid,
                        "started_ms", attempt.startedAtMs, "deadline_ms", attempt.deadlineMs,
                        "duration_ms", SystemClock.elapsedRealtime() - attempt.startedAtMs);
            }
        }
        if (cameraHelper != value) {
            emit("camera_process_binder_ready", "avm", false, "elapsed_ms", SystemClock.elapsedRealtime());
            long epoch = installCameraHelper(value);
            try {
                transactCameraCallback(value);
            } catch (Throwable error) {
                cameraHelperLost(value, epoch, summary(error));
                throw error;
            }
        }
        if (resolution.pendingLaunch != null) {
            long epoch = cameraHelperEpoch(value);
            // The shell command can finish after its validated Binder is already in use.
            resolution.pendingLaunch.thenAccept(result -> {
                if (!result.ok) emit("camera_shell_launch_reconciled", "launch_ok", false,
                        "launch_error", result.error, "output", result.output,
                        "validated_pid", pid, "validated_epoch", epoch,
                        "runtime_ready", !stopped && epoch > 0 && cameraHelperEpoch(value) == epoch
                                && value.isBinderAlive());
            });
        }
        return value;
    }

    /**
     * Replaces a camera shell once after it reports an incompatible Windowless host.  The shell
     * owns no safe in-process destruction path, so TX_SHUTDOWN is followed by the existing launch
     * command's process kill/reap and a bounded Binder readiness wait before reattach.
     */
    private IBinder restartCameraHelper(
            IBinder expected, long expectedEpoch, String reason) throws Exception {
        if (stopped) throw new IllegalStateException("camera shell restart cancelled");
        if (cameraPing(expected)) {
            try {
                transactCameraNoArgs(expected, CameraShellProtocol.TX_SHUTDOWN);
            } catch (Throwable error) {
                // A dead or already-stopped shell must not block the fresh replacement.
                emit("shell_shutdown_failed", "helper", "camera",
                        "error", summary(error));
            }
        }
        cameraHelperLost(expected, expectedEpoch,
                "planned camera shell restart: " + reason, true);
        final IBinder value;
        try {
            value = ensureCameraHelper(true, expected);
        } catch (Throwable error) {
            emit("camera_shell_recovery_failed", "planned_restart", true,
                    "camera_shell_epoch", expectedEpoch, "error", summary(error));
            throw error;
        }
        long epoch = cameraHelperEpoch(value);
        emit("camera_shell_restarted", "reason", reason,
                "camera_shell_epoch", epoch);
        return value;
    }

    private IBinder resolveCameraHelper() {
        try {
            return HelperLinks.find(HelperRegistration.CAMERA);
        } catch (Throwable error) {
            emit("camera_shell_resolve_error", "error", summary(error));
            return null;
        }
    }

    private IBinder ensureAvmShell() throws Exception {
        return ensureAvmShell(false, null);
    }

    private IBinder ensureAvmShell(boolean replacement, IBinder stale) throws Exception {
        if (stopped || LegacySettingsImporter.blocksRuntime(context)) {
            throw new IllegalStateException("runtime blocked by shutdown or legacy handover");
        }
        CameraHelperResolution resolution = resolveCameraHelperFlow(
                replacement ? null : avmShell,
                this::avmPing,
                () -> {
                    IBinder candidate = resolveAvmShell();
                    return replacement && candidate == stale ? null : candidate;
                },
                () -> launchCameraAsync(true, replacement),
                SystemClock::elapsedRealtime,
                Thread::sleep,
                3_000);
        IBinder value = resolution.binder;
        if (stopped) throw new IllegalStateException("AVM launch cancelled by shutdown");
        if (value == null) {
            emitAvmStartupJournal();
            LocalAdbClient.Result launch = resolution.launch;
            throw new IllegalStateException(launch != null && !launch.ok
                    ? "stock_avm_shell_launch_failed: " + launch.error + ";exit=" + launch.exitCode
                            + ";output=" + launch.output
                    : "stock_avm_shell_binder_not_registered_after_3000ms;last_ping="
                            + lastAvmPingFailure);
        }
        if (!avmPing(value)) throw new IllegalStateException("stock_avm_shell_ping_failed: "
                + lastAvmPingFailure);
        if (avmShell != value) {
            emit("camera_process_binder_ready", "avm", true, "elapsed_ms", SystemClock.elapsedRealtime());
            long epoch = installAvmShell(value);
            try {
                transactAvmCallback(value);
            } catch (Throwable error) {
                avmShellLost(value, epoch, summary(error));
                throw error;
            }
        }
        return value;
    }

    private IBinder resolveAvmShell() {
        try {
            return HelperLinks.find(HelperRegistration.AVM);
        } catch (Throwable error) {
            emit("stock_avm_shell_resolve_error", "error", StockAvmShellProtocol.diagnostic(error));
            return null;
        }
    }

    private boolean avmPing(IBinder value) {
        if (value == null) return avmPingFailed("binder_not_registered");
        if (!value.isBinderAlive()) return avmPingFailed("binder_not_alive");
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(StockAvmShellProtocol.DESCRIPTOR);
            if (!value.transact(StockAvmShellProtocol.TX_PING, data, reply, 0)) {
                return avmPingFailed("ping_transaction_rejected");
            }
            reply.readException();
            int protocol = reply.readInt(), build = reply.readInt(), pid = reply.readInt();
            if (protocol != StockAvmShellProtocol.VERSION || build != BuildConfig.VERSION_CODE || pid <= 0) {
                return avmPingFailed("identity_mismatch: protocol=" + protocol + ";build=" + build
                        + ";pid=" + pid + ";expected_protocol=" + StockAvmShellProtocol.VERSION
                        + ";expected_build=" + BuildConfig.VERSION_CODE);
            }
            lastAvmPingFailure = "";
            return true;
        } catch (Throwable error) {
            return avmPingFailed(StockAvmShellProtocol.diagnostic(error));
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private boolean avmPingFailed(String failure) {
        if (!failure.equals(lastAvmPingFailure)) {
            emit("stock_avm_ping_failed", "error", failure);
            lastAvmPingFailure = failure;
        }
        return false;
    }

    private void emitAvmStartupJournal() {
        try (java.io.RandomAccessFile log = new java.io.RandomAccessFile(
                StockAvmShellProtocol.LOG_PATH, "r")) {
            long length = log.length();
            long offset = Math.max(0, length - 32_768);
            byte[] bytes = new byte[(int) (length - offset)];
            log.seek(offset);
            log.readFully(bytes);
            emit("stock_avm_startup_diagnostic", "request_id", stockAvmRetryRequestId,
                    "attempt", stockAvmRetryAttempt, "full_log", StockAvmShellProtocol.LOG_PATH,
                    "tail_offset", offset, "output", new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception failure) {
            emit("stock_avm_startup_log_read_failed", "error", StockAvmShellProtocol.diagnostic(failure));
        }
    }

    private void transactAvmCallback(IBinder value) throws Exception {
        transactLogging(value, StockAvmShellProtocol.DESCRIPTOR, StockAvmShellProtocol.TX_CONFIGURE_LOGGING);
        long registeredEpoch = avmShellEpoch(value);
        Binder avmCallback = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code != StockAvmShellProtocol.CB_EVENT) return false;
                data.enforceInterface(StockAvmShellProtocol.CALLBACK_DESCRIPTOR);
                try {
                    JSONObject event = new JSONObject(data.readString());
                    event.put("avm_shell_epoch", registeredEpoch);
                    synchronized (TurnSignalController.this) {
                        StockAvmOpenState state = activeStockAvmOpen;
                        if (state != null && state.shell == value
                                && state.requestId == event.optInt("request_id", 0)) {
                            event.put("camera_shell_epoch", state.cameraEpoch);
                        }
                    }
                    acceptShellEvent(event.toString());
                } catch (org.json.JSONException error) {
                    emit("shell_event_parse_error", "error", summary(error));
                }
                return true;
            }
        };
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(StockAvmShellProtocol.DESCRIPTOR);
            data.writeStrongBinder(avmCallback);
            requireTransact(value, StockAvmShellProtocol.TX_REGISTER_CALLBACK, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void resetAvmShell() throws Exception {
        IBinder stale = avmShell;
        if (stale == null) stale = resolveAvmShell();
        clearAvmShell(null);
        ensureAvmShell(true, stale);
    }

    private LocalAdbClient.Result launchCameraProcess(boolean avm, CameraLaunchAttempt previous) {
        String apk = context.getApplicationInfo().sourceDir;
        int owner = context.getApplicationInfo().uid;
        String command = avm ? avmLaunchCommand(apk, owner, BuildConfig.VERSION_CODE)
                : cameraLaunchCommand(apk, owner, BuildConfig.VERSION_CODE,
                        previous == null ? 0 : previous.pid, previous == null ? 0 : previous.startTicks);
        HelperRegistration role = avm ? HelperRegistration.AVM : HelperRegistration.CAMERA;
        command = HelperLinks.protect(role, command);
        LocalAdbClient.Result result = cameraRuntimeHost ? launchShellProcess(command, avm)
                : LocalAdbClient.executeAuthorized(context, command, this::emit);
        HelperLinks.launched(role, result);
        return result;
    }

    private synchronized java.util.concurrent.CompletableFuture<LocalAdbClient.Result> launchCameraAsync(
            boolean avm, boolean replacement) {
        java.util.concurrent.CompletableFuture<LocalAdbClient.Result> previous = avm ? avmLaunch : cameraLaunch;
        if (!avm && previous instanceof CameraLaunchAttempt
                && ((CameraLaunchAttempt) previous).canJoin(SystemClock.elapsedRealtime(), replacement)) {
            emit("camera_launch_join", "generation", ((CameraLaunchAttempt) previous).generation,
                    "command_finished", previous.isDone(), "deadline_ms", ((CameraLaunchAttempt) previous).deadlineMs);
            return previous;
        }
        if (avm && previous != null && !previous.isDone()
                && (!replacement || avmLaunchReplacement)) return previous;
        CameraLaunchAttempt attempt = avm ? null : new CameraLaunchAttempt(
                ++cameraLaunchGeneration, SystemClock.elapsedRealtime(), replacement);
        java.util.concurrent.CompletableFuture<LocalAdbClient.Result> next = avm
                ? new java.util.concurrent.CompletableFuture<>() : attempt;
        if (avm) { avmLaunch = next; avmLaunchReplacement = replacement; }
        else cameraLaunch = next;
        new Thread(() -> {
            try {
                if (stopped) { next.complete(LocalAdbClient.Result.cancelled()); return; }
                if (previous != null && !previous.isDone()) previous.join();
                if (stopped) { next.complete(LocalAdbClient.Result.cancelled()); return; }
                if (attempt != null && SystemClock.elapsedRealtime() >= attempt.deadlineMs) {
                    next.complete(LocalAdbClient.Result.failed("camera_startup_deadline_before_launch", "", -1, "launch"));
                    return;
                }
                // Recheck at the destructive boundary: a late ready Binder wins over replacement.
                if (!avm && !replacement && cameraPing(resolveCameraHelper())) {
                    next.complete(LocalAdbClient.Result.ok("camera_binder_ready_before_launch", 0, "shell", false));
                    return;
                }
                emitCameraStartupJournal(avm, "before_replacement");
                long began = SystemClock.elapsedRealtime();
                emit("camera_process_launch_begin", "avm", avm, "elapsed_ms", began);
                LocalAdbClient.Result result = launchCameraProcess(avm,
                        previous instanceof CameraLaunchAttempt ? (CameraLaunchAttempt) previous : null);
                if (attempt != null) {
                    attempt.recordIdentity(result.output);
                    emit("camera_launch_owned", "generation", attempt.generation, "pid", attempt.pid,
                            "start_ticks", attempt.startTicks, "started_ms", attempt.startedAtMs,
                            "deadline_ms", attempt.deadlineMs, "command_ok", result.ok);
                }
                emit("camera_process_launch_end", "avm", avm, "ok", result.ok,
                        "elapsed_ms", SystemClock.elapsedRealtime(), "duration_ms", SystemClock.elapsedRealtime() - began,
                        "error", result.error, "output", result.output);
                emitCameraStartupJournal(avm, "command_finished");
                if (terminatePendingLaunches) {
                    if (avm) shutdownAvmShell(); else shutdownCameraHelper();
                }
                next.complete(result);
            } catch (Throwable failure) {
                emit("camera_process_launch_error", "avm", avm,
                        "error", StockAvmShellProtocol.diagnostic(failure));
                next.complete(LocalAdbClient.Result.failed(StockAvmShellProtocol.diagnostic(failure), "", -1, "launch"));
            }
        }, avm ? "avm-launch" : "camera-launch").start();
        return next;
    }

    private void emitCameraStartupJournal(boolean avm, String phase) {
        java.io.File file = new java.io.File(avm ? StockAvmShellProtocol.LOG_PATH : CameraShellProtocol.LOG_PATH);
        if (!file.exists()) return;
        try (java.io.RandomAccessFile log = new java.io.RandomAccessFile(file, "r")) {
            long length = log.length(), offset = Math.max(0, length - 32_768);
            byte[] bytes = new byte[(int) (length - offset)];
            log.seek(offset); log.readFully(bytes);
            emit("camera_process_startup_evidence", "avm", avm, "phase", phase, "tail_offset", offset,
                    "output", com.byd.extend.remote.CameraViewingDiagnostics.safeText(
                            new String(bytes, java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception error) {
            emit("camera_process_startup_evidence_failed", "phase", phase, "avm", avm,
                    "error", StockAvmShellProtocol.diagnostic(error));
        }
    }

    private LocalAdbClient.Result launchShellProcess(String command, boolean avm) {
        java.io.File output = null;
        java.lang.Process process = null;
        boolean retainOutput = false;
        try {
            output = java.io.File.createTempFile(avm ? "bydextend-avm-launch-" : "bydextend-camera-launch-", ".log",
                    new java.io.File("/data/local/tmp"));
            process = new ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectErrorStream(true).redirectOutput(output).start();
            boolean finished = process.waitFor(8, java.util.concurrent.TimeUnit.SECONDS);
            int exit = finished ? process.exitValue() : -1;
            String error = !finished ? "camera_launch_timeout" : exit != 0 ? "camera_launch_failed" : "";
            String captured = "";
            try {
                if (!finished) process.destroy();
                captured = new String(java.nio.file.Files.readAllBytes(output.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception diagnosticFailure) {
                retainOutput = true;
                emit(avm ? "stock_avm_launch_output_failed" : "camera_launch_output_failed", "request_id", stockAvmRetryRequestId,
                        "attempt", stockAvmRetryAttempt, "launch_error", error, "exit", exit,
                        "full_log", output.getPath(),
                        "error", StockAvmShellProtocol.diagnostic(diagnosticFailure));
            }
            emit(avm ? "stock_avm_launch_result" : "camera_launch_result", "request_id", stockAvmRetryRequestId,
                    "attempt", stockAvmRetryAttempt, "exit", exit, "finished", finished,
                    "output", captured, "error", error);
            return error.isEmpty() ? LocalAdbClient.Result.ok(captured, exit, "shell", false)
                    : LocalAdbClient.Result.failed(error, captured, exit, "shell");
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            retainOutput = true;
            try {
                if (process != null && process.isAlive()) process.destroy();
            } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            String captured = "";
            if (output != null) {
                try {
                    captured = new String(java.nio.file.Files.readAllBytes(output.toPath()),
                            java.nio.charset.StandardCharsets.UTF_8);
                } catch (Exception diagnosticFailure) { failure.addSuppressed(diagnosticFailure); }
            }
            String detail = StockAvmShellProtocol.diagnostic(failure);
            emit(avm ? "stock_avm_launch_failed" : "camera_launch_failed", "request_id", stockAvmRetryRequestId,
                    "attempt", stockAvmRetryAttempt, "error", detail, "output", captured,
                    "full_log", output == null ? "" : output.getPath());
            return LocalAdbClient.Result.failed(detail, captured, -1, "shell");
        } finally {
            if (output != null && !retainOutput && !output.delete()) {
                emit(avm ? "stock_avm_launch_log_cleanup_failed" : "camera_launch_log_cleanup_failed", "path", output.getPath(),
                        "error", "temporary launch diagnostic could not be deleted");
            }
        }
    }

    private boolean cameraPing(IBinder value) {
        return cameraHelperPid(value) > 0;
    }

    private int cameraHelperPid(IBinder value) {
        try { return readCameraHelperPid(value); }
        catch (Throwable unavailable) { return -1; }
    }

    static int readCameraHelperPid(IBinder value) throws android.os.RemoteException {
        if (value == null || !value.isBinderAlive()) return -1;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            if (!value.transact(CameraShellProtocol.TX_PING, data, reply, 0)) return -1;
            reply.readException();
            if (reply.readInt() != CameraShellProtocol.VERSION
                    || reply.readInt() != BuildConfig.VERSION_CODE) return -1;
            int pid = reply.readInt();
            if (reply.dataAvail() < 4) return -1;
            int capabilities = reply.readInt();
            if ((capabilities & CameraShellProtocol.CAP_REVERSE_TOGGLE_MODE) == 0) return -1;
            return pid;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    void panoramaSizesChanged() {
        if (cameraHelper == null || stopped) return;
        worker.execute(() -> {
            IBinder value = cameraHelper;
            if (value == null) return;
            try { sendPanoramaSizes(value); }
            catch (Exception failure) { emit("camera_geometry_delivery_failed", "error",
                    android.util.Log.getStackTraceString(failure)); }
        });
    }

    private void sendPanoramaSizes(IBinder value) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            for (long size : PanoramaViewSizes.snapshot()) data.writeLong(size);
            requireTransact(value, CameraShellProtocol.TX_PANORAMA_GEOMETRY, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void transactCameraCallback(IBinder value) throws Exception {
        if (cameraRuntimeHost) sendPanoramaSizes(value);
        transactLogging(value, CameraShellProtocol.DESCRIPTOR, CameraShellProtocol.TX_CONFIGURE_LOGGING);
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            data.writeStrongBinder(cameraCallback);
            requireTransact(value, CameraShellProtocol.TX_REGISTER_CALLBACK, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static Surface transactAvmOpen(
            IBinder value,
            Surface surface,
            int viewpoint,
            boolean horizontal,
            boolean stockDewarp,
            int requestId,
            int attempt,
            StockAvmPreview.Config config, IBinder cancellation) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(StockAvmShellProtocol.DESCRIPTOR);
            CameraGpuOutput.writeSurface(data, surface);
            data.writeInt(viewpoint);
            data.writeInt(horizontal ? 1 : 0);
            data.writeInt(stockDewarp ? 1 : 0);
            data.writeInt(requestId);
            data.writeInt(attempt);
            config.writeToParcel(data);
            data.writeStrongBinder(cancellation);
            requireTransact(value, StockAvmShellProtocol.TX_OPEN, data, reply);
            int result = reply.readInt();
            if (result == StockAvmShellProtocol.OPEN_RESULT_PI_CONFIG) {
                int rejectedRequest = reply.readInt(), rejectedAttempt = reply.readInt();
                int uid = reply.readInt(), pid = reply.readInt();
                String diagnostic = reply.readString();
                if (rejectedRequest != requestId || rejectedAttempt != attempt || uid != 2000
                        || pid <= 0 || diagnostic == null || diagnostic.isEmpty() || reply.dataAvail() != 0)
                    throw new IllegalStateException("invalid PI configuration rejection reply");
                String reference = "pi_config:" + pid + ":" + requestId + ":" + attempt;
                int end = diagnostic.indexOf('\n');
                if (end > 0 && end < 96 && diagnostic.startsWith(reference + ":")) {
                    reference = diagnostic.substring(0, end);
                    diagnostic = diagnostic.substring(end + 1);
                }
                throw new StockAvmShellProtocol.PiConfigurationException(reference, diagnostic);
            }
            if (result == StockAvmShellProtocol.OPEN_RESULT_BYD_CONFIG_EACCES) {
                int deniedRequestId = reply.readInt();
                int deniedAttempt = reply.readInt();
                int shellUid = reply.readInt();
                int shellPid = reply.readInt();
                int errno = reply.readInt();
                String stage = reply.readString();
                String operation = reply.readString();
                String path = reply.readString();
                String errnoName = reply.readString();
                String sourceErrorType = reply.readString();
                String sourceErrorMessage = reply.readString();
                String errorReference = reply.readString();
                if (deniedRequestId != requestId || deniedAttempt != attempt
                        || shellUid != 2000 || shellPid <= 0
                        || !StockAvmShellProtocol.isEacces(errno) || reply.dataAvail() != 0)
                    throw new IllegalStateException("invalid stock AVM config rejection"
                            + ";request_id=" + deniedRequestId + ";attempt=" + deniedAttempt
                            + ";shell_uid=" + shellUid + ";shell_pid=" + shellPid
                            + ";errno=" + errno + ";error_ref=" + errorReference);
                throw new StockAvmShellProtocol.BydConfigAccessDeniedException(
                        deniedRequestId, deniedAttempt, shellUid, shellPid, errno,
                        stage, operation, path, errnoName, sourceErrorType,
                        sourceErrorMessage, errorReference);
            }
            if (result == StockAvmShellProtocol.OPEN_RESULT_RENDERER_CONFIG)
                throw new StockAvmShellProtocol.RendererConfigurationException(reply.readString());
            if (result != StockAvmShellProtocol.OPEN_RESULT_OK) {
                throw new IllegalStateException("unknown stock AVM open result: " + result);
            }
            Surface inputSurface = Surface.CREATOR.createFromParcel(reply);
            if (inputSurface == null || !inputSurface.isValid()) {
                if (inputSurface != null) inputSurface.release();
                throw new IllegalStateException("camera helper returned invalid input Surface");
            }
            return inputSurface;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    static int transactOverlayPrepare(
            IBinder value, CameraShellProtocol.OverlaySpec spec) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            spec.writeToParcel(data);
            requireTransact(value, CameraShellProtocol.TX_OVERLAY_PREPARE, data, reply);
            return reply.dataAvail() > 0
                    ? requireOverlayPrepareResult(reply.readInt()) : CameraShellProtocol.PREPARE_OK;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    static void transactCameraVisuals(
            IBinder value, int cornerRadiusDp, int transparencyPercent) throws Exception {
        CameraShellProtocol.validateVisualStyle(cornerRadiusDp, transparencyPercent);
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            data.writeInt(cornerRadiusDp);
            data.writeInt(transparencyPercent);
            requireTransact(value, CameraShellProtocol.TX_UPDATE_VISUALS, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    static OverlaySurface transactOverlayAcquire(
            IBinder value, int cameraId, int requestId, int appUid) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            data.writeInt(cameraId);
            data.writeInt(requestId);
            requireTransact(
                    value, CameraShellProtocol.TX_OVERLAY_ACQUIRE_SURFACE, data, reply);
            int returnedCameraId = reply.readInt();
            int returnedRequestId = reply.readInt();
            int surfaceGeneration = reply.readInt();
            int ownerUid = reply.readInt();
            if (ownerUid != 2000 && ownerUid != appUid)
                throw new SecurityException("unexpected overlay Surface owner UID: " + ownerUid);
            Surface surface = CameraGpuOutput.readSurface(reply, ownerUid);
            if (returnedCameraId != cameraId || returnedRequestId != requestId
                    || surfaceGeneration <= 0
                    || surface == null || !surface.isValid()) {
                if (surface != null) surface.release();
                throw new IllegalStateException("camera helper returned stale overlay Surface");
            }
            return new OverlaySurface(
                    returnedCameraId, returnedRequestId, surfaceGeneration, surface);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    static void transactOverlayFrame(IBinder value, OverlayFrameArm arm)
            throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            for (int field : arm.wireFields()) data.writeInt(field);
            requireTransact(
                    value, CameraShellProtocol.TX_OVERLAY_ARM_FRAME, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    static void transactOverlayVisibility(
            IBinder value, int cameraId, int requestId,
            int surfaceGeneration, boolean visible)
            throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            data.writeInt(cameraId);
            data.writeInt(requestId);
            data.writeInt(surfaceGeneration);
            data.writeInt(visible ? 1 : 0);
            requireTransact(
                    value, CameraShellProtocol.TX_OVERLAY_SET_VISIBLE, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    static void transactOverlayClose(
            IBinder value, int cameraId, String reason) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            data.writeInt(cameraId);
            data.writeString(reason == null ? "unknown" : reason);
            requireTransact(value, CameraShellProtocol.TX_OVERLAY_CLOSE, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    static void transactBlindCloseBatch(IBinder value, String reason) throws Exception {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            data.writeString(reason == null ? "unknown" : reason);
            requireTransact(value, CameraShellProtocol.TX_BLIND_CLOSE_BATCH, data, reply);
        } finally {
            data.recycle(); reply.recycle();
        }
    }

    static void transactOverlayWarning(
            IBinder value, int cameraId, int requestId,
            int surfaceGeneration, int edge, int mode)
            throws Exception {
        CameraShellProtocol.validateWarning(
                cameraId, requestId, surfaceGeneration, edge, mode);
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            data.writeInt(cameraId);
            data.writeInt(requestId);
            data.writeInt(surfaceGeneration);
            data.writeInt(edge);
            data.writeInt(mode);
            requireTransact(
                    value, CameraShellProtocol.TX_OVERLAY_SET_WARNING, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static int transactReversePrepare(
            IBinder value, CameraShellProtocol.ReverseOverlaySpec spec) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            spec.writeToParcel(data);
            requireTransact(value, CameraShellProtocol.TX_REVERSE_PREPARE, data, reply);
            return reply.dataAvail() > 0
                    ? requirePrepareResult(reply.readInt()) : CameraShellProtocol.PREPARE_OK;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static int requirePrepareResult(int result) {
        if (result != CameraShellProtocol.PREPARE_OK
                && result != CameraShellProtocol.PREPARE_RESTART_REQUIRED) {
            throw new IllegalStateException("invalid camera prepare result: " + result);
        }
        return result;
    }

    private static int requireOverlayPrepareResult(int result) {
        if (result != CameraShellProtocol.PREPARE_OK
                && result != CameraShellProtocol.PREPARE_RESTART_REQUIRED
                && result != CameraShellProtocol.PREPARE_DEFERRED) {
            throw new IllegalStateException("invalid camera overlay prepare result: " + result);
        }
        return result;
    }

    private static void transactReverseVisibilityMask(
            IBinder value, int requestId, int displayTarget, int[] generations,
            int visibilityMask, boolean widgetVisible) throws Exception {
        ReverseCameraLayout.requireVisibilityMask(visibilityMask);
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            data.writeInt(requestId);
            data.writeInt(displayTarget);
            data.writeInt(generations.length);
            for (int generation : generations) data.writeInt(generation);
            data.writeInt(visibilityMask);
            data.writeInt(widgetVisible ? 1 : 0);
            requireTransact(
                    value, CameraShellProtocol.TX_REVERSE_UPDATE_VISIBILITY, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void transactReverseToggle(IBinder value, int requestId) throws Exception {
        if (requestId <= 0) throw new IllegalArgumentException("reverse request id required");
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            data.writeInt(requestId);
            requireTransact(value, CameraShellProtocol.TX_REVERSE_TOGGLE_MODE, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void transactReverseSetMode(
            IBinder value, int requestId, int mode) throws Exception {
        if (requestId <= 0 || (mode != ReverseGearSessionPolicy.MODE_REAR
                && mode != ReverseGearSessionPolicy.MODE_FRONT)) {
            throw new IllegalArgumentException("reverse direction request is invalid");
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            data.writeInt(requestId);
            data.writeInt(mode);
            requireTransact(value, CameraShellProtocol.TX_REVERSE_SET_MODE, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static ReverseSurfaces transactReverseAcquire(
            IBinder value, int requestId, long helperEpoch, boolean clusterExpected,
            boolean forceTabletFallback) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        Surface[] surfaces = new Surface[8];
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            data.writeInt(requestId);
            data.writeInt(forceTabletFallback ? 1 : 0);
            requireTransact(value, CameraShellProtocol.TX_REVERSE_ACQUIRE_SURFACES, data, reply);
            int returnedRequestId = reply.readInt();
            int groupCount = reply.readInt();
            if (returnedRequestId != requestId || groupCount < 1 || groupCount > 2
                    || groupCount > (clusterExpected ? 2 : 1)) {
                throw new IllegalStateException("camera helper returned stale reverse Surfaces");
            }
            int[] preparedDisplayTargets = new int[groupCount];
            int[] targets = new int[surfaces.length];
            int[] sourceIndexes = new int[surfaces.length];
            int[] generations = new int[surfaces.length];
            boolean[] sourceSeen = new boolean[5];
            int total = 0;
            for (int group = 0; group < groupCount; group++) {
                int target = reply.readInt();
                int expectedTarget = group == 0
                        ? CameraDisplayTarget.TABLET : CameraDisplayTarget.CLUSTER;
                int count = reply.readInt();
                if (target != expectedTarget || count < 0 || count > 4) {
                    throw new IllegalStateException("invalid reverse Surface mapping");
                }
                preparedDisplayTargets[group] = target;
                int[] groupSources = new int[count];
                int[] groupGenerations = new int[count];
                for (int i = 0; i < count; i++) {
                    groupSources[i] = reply.readInt();
                    groupGenerations[i] = reply.readInt();
                    int sourceIndex = groupSources[i];
                    if (sourceIndex <= 0 || sourceIndex > 4
                            || sourceSeen[sourceIndex] || total + i >= surfaces.length) {
                        throw new IllegalStateException("invalid reverse Surface identity");
                    }
                    sourceSeen[sourceIndex] = true;
                }
                if (!ReverseCameraController.isValidOutputGroup(
                        target, groupSources, groupGenerations)) {
                    throw new IllegalStateException("invalid reverse Surface group identity");
                }
                for (int i = 0; i < count; i++) {
                    int sourceIndex = groupSources[i];
                    int generation = groupGenerations[i];
                    Surface surface = CameraGpuOutput.readSurface(reply);
                    if (surface == null || !surface.isValid()) {
                        if (surface != null) surface.release();
                        throw new IllegalStateException("invalid reverse Surface");
                    }
                    targets[total] = target;
                    sourceIndexes[total] = sourceIndex;
                    generations[total] = generation;
                    surfaces[total] = surface;
                    total++;
                }
            }
            return new ReverseSurfaces(
                    returnedRequestId, helperEpoch, preparedDisplayTargets,
                    Arrays.copyOf(targets, total), Arrays.copyOf(sourceIndexes, total),
                    Arrays.copyOf(generations, total), Arrays.copyOf(surfaces, total));
        } catch (Throwable error) {
            releaseSurfaces(surfaces);
            throw error;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void transactReverseFrames(
            IBinder value, int requestId, int displayTarget, int[] generations)
            throws Exception {
        transactReverseIdentity(value, CameraShellProtocol.TX_REVERSE_ARM_FRAMES,
                requestId, displayTarget, generations, false);
    }

    private static void transactReverseVisibility(
            IBinder value, int requestId, int displayTarget,
            int[] generations, boolean visible) throws Exception {
        transactReverseIdentity(value, CameraShellProtocol.TX_REVERSE_SET_VISIBLE,
                requestId, displayTarget, generations, visible);
    }

    private static void transactReverseIdentity(
            IBinder value, int transaction, int requestId, int displayTarget, int[] generations,
            boolean visible) throws Exception {
        if (requestId <= 0 || generations == null
                || generations.length > 4) {
            throw new IllegalArgumentException("invalid reverse request identity");
        }
        if (!CameraDisplayTarget.isValid(displayTarget)) {
            throw new IllegalArgumentException("invalid Reverse display target");
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            data.writeInt(requestId);
            data.writeInt(displayTarget);
            data.writeInt(generations.length);
            for (int generation : generations) data.writeInt(generation);
            if (transaction == CameraShellProtocol.TX_REVERSE_SET_VISIBLE) {
                data.writeInt(visible ? 1 : 0);
            }
            requireTransact(value, transaction, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static void transactReverseClose(IBinder value, String reason) throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CameraShellProtocol.DESCRIPTOR);
            data.writeString(reason == null ? "unknown" : reason);
            requireTransact(value, CameraShellProtocol.TX_REVERSE_CLOSE, data, reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void acquireCameraOverlaySurface(
            int cameraId, int requestId, int reportedGeneration) {
        if (!CameraOverlayProfile.isValid(cameraId)) return;
        PendingOverlay pending = pendingOverlays[cameraId];
        if (pending == null || pending.sink == null
                || requestId != pending.requestId || reportedGeneration <= 0) {
            return;
        }
        boolean pendingCleared = false;
        try {
            IBinder value = cameraHelper;
            long currentEpoch = cameraHelperEpoch(value);
            if (!matchesPreparedCameraSurfaceRequest(
                    requestId, pending.requestId, value, currentEpoch,
                    pending.preparedHelper, pending.preparedEpoch)) {
                throw new IllegalStateException(
                        "camera shell changed before overlay Surface acquisition");
            }
            if (!cameraPing(value)) {
                throw new IllegalStateException(
                        "camera shell unavailable before overlay Surface acquisition");
            }
            OverlaySurface result = transactOverlayAcquire(value, cameraId, requestId,
                    context.getApplicationInfo().uid);
            if (result.surfaceGeneration != reportedGeneration) {
                result.surface.release();
                throw new IllegalStateException("overlay Surface generation changed");
            }
            clearPendingOverlaySurface(cameraId, requestId);
            pendingCleared = true;
            if (!handler.post(() -> pending.sink.accept(result))) {
                result.surface.release();
                throw new IllegalStateException("main handler rejected overlay Surface");
            }
        } catch (Throwable error) {
            if (pendingOverlays[cameraId] != pending
                    && !(pendingCleared && pendingOverlays[cameraId] == null)) return;
            clearPendingOverlaySurface(cameraId, requestId);
            emit("camera_overlay_error", "stage", "acquire_surface",
                    "camera_id", cameraId, "request_id", requestId,
                    "surface_generation", reportedGeneration,
                    "error", summary(error));
        }
    }

    private void clearPendingOverlaySurface(int cameraId, int requestId) {
        if (!CameraOverlayProfile.isValid(cameraId)) return;
        PendingOverlay pending = pendingOverlays[cameraId];
        if (pending == null || requestId != pending.requestId) return;
        pendingOverlays[cameraId] = null;
    }

    private void clearPendingOverlays() {
        for (int i = 0; i < pendingOverlays.length; i++) pendingOverlays[i] = null;
    }

    private void clearPendingBlindOverlays() {
        for (int i = 0; i < reversePendingOverlayClearCount(); i++) {
            pendingOverlays[i] = null;
        }
    }

    static int reversePendingOverlayClearCount() {
        return CameraOverlayProfile.BLIND_COUNT;
    }

    private void queueReverseSurfaceAcquire(int requestId, boolean forceTabletFallback) {
        long queuedMs = SystemClock.elapsedRealtime();
        reverseTiming("acquire", "queued", requestId, -1, queuedMs, -1, false);
        worker.execute(() -> acquireReverseSurfaces(requestId, forceTabletFallback, queuedMs));
    }

    private void acquireReverseSurfaces(int requestId, boolean forceTabletFallback, long queuedMs) {
        ReversePreparation pending = currentReversePreparation(requestId);
        if (pending == null) return;
        Consumer<ReverseSurfaces> sink = pendingReverseSurfaceSink;
        if (sink == null || requestId != pendingReverseRequestId) return;
        long startedMs = SystemClock.elapsedRealtime();
        reverseTiming("acquire", "start", requestId, -1, queuedMs, startedMs, false);
        boolean pendingCleared = false;
        boolean delivered = false;
        try {
            IBinder value = cameraHelper;
            long currentEpoch = cameraHelperEpoch(value);
            if (!matchesPreparedCameraSurfaceRequest(
                    requestId, pendingReverseRequestId, value, currentEpoch,
                    pendingReverseHelper, pendingReverseHelperEpoch)) {
                throw new IllegalStateException(
                        "camera shell changed before reverse Surface acquisition");
            }
            if (!cameraPing(value)) {
                throw new IllegalStateException(
                        "camera shell unavailable before reverse Surface acquisition");
            }
            reverseTiming("acquire_binder", "start", requestId, -1, queuedMs, startedMs, false);
            if (currentReversePreparation(requestId) != pending) return;
            ReverseSurfaces result = transactReverseAcquire(
                    value, requestId, currentEpoch,
                    pendingReverseClusterExpected, forceTabletFallback);
            clearPendingReverseSurfaces(requestId);
            pendingCleared = true;
            long acquiredMs = SystemClock.elapsedRealtime();
            if (!handler.post(() -> {
                if (currentReversePreparation(requestId) != pending) {
                    releaseSurfaces(result.surfaces);
                    return;
                }
                emit("reverse_camera_timing", "stage", "surface_delivery", "state", "start",
                        "request_id", requestId, "queued_ms", acquiredMs,
                        "queue_ms", SystemClock.elapsedRealtime() - acquiredMs);
                sink.accept(result);
            })) {
                releaseSurfaces(result.surfaces);
                throw new IllegalStateException("main handler rejected reverse Surfaces");
            }
            delivered = true;
        } catch (Throwable error) {
            emit("reverse_overlay_error", "stage", "acquire_surfaces", "request_id", requestId,
                    "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
            if ((pendingReverseSurfaceSink != sink
                    || !isCurrentPendingReverse(requestId))
                    && !(pendingCleared && pendingReverseSurfaceSink == null)) return;
            clearPendingReverseSurfaces(requestId);
        } finally {
            reverseTiming("acquire", "end", requestId, -1, queuedMs, startedMs, delivered);
        }
    }

    private void reverseTiming(String stage, String state, int requestId, int displayTarget,
            long queuedMs, long startedMs, boolean success) {
        if (!DiagnosticLogPolicy.extended()) return;
        emit("reverse_camera_timing", "stage", stage, "state", state,
                "request_id", requestId, "display_target", displayTarget,
                "queued_ms", queuedMs, "started_ms", startedMs,
                "queue_ms", startedMs < 0 ? -1 : startedMs - queuedMs,
                "duration_ms", startedMs < 0 ? -1 : SystemClock.elapsedRealtime() - startedMs,
                "success", success);
    }

    private synchronized void clearPendingReverseSurfaces(int requestId) {
        if (requestId != pendingReverseRequestId) return;
        pendingReverseRequestId = 0;
        pendingReverseSurfaceSink = null;
        pendingReverseHelper = null;
        pendingReverseHelperEpoch = 0;
        pendingReverseClusterExpected = false;
    }

    private static void releaseSurfaces(Surface[] surfaces) {
        if (surfaces == null) return;
        for (Surface surface : surfaces) {
            if (surface != null) surface.release();
        }
    }

    private void closeStockAvmNow(String reason) {
        closeStockAvmNow(reason, 0);
    }

    private void closeStockAvmNow(String reason, int requestId) {
        StockAvmOpenState state;
        synchronized (this) {
            state = activeStockAvmOpen;
            if (state == null || requestId > 0 && state.requestId != requestId) {
                state = new StockAvmOpenState(requestId);
                state.shell = avmShell;
                state.avmEpoch = avmShellEpoch;
            }
            state.cameraEpoch = cameraHelperEpoch;
        }
        closeStockAvmNow(reason, state);
    }

    private void closeStockAvmNow(String reason, StockAvmOpenState state) {
        String closeReason = reason == null ? "unknown" : reason;
        int requestId = state.requestId;
        if (state.requestScoped && !state.remoteOpenAttempted()) {
            emit("camera_closed", "renderer", "stock_avm_shell", "view", "unknown",
                    "reason", closeReason, "request_id", requestId,
                    "camera_shell_epoch", state.cameraEpoch, "avm_shell_epoch", 0,
                    "closed_without_open", true, "error", "");
            return;
        }
        IBinder value = state.shell;
        if (state.requestScoped && requestId > 0 && value != null
                && state.cameraEpoch > 0 && state.avmEpoch > 0) {
            emit("camera_shell_close_owner", "request_id", requestId,
                    "reason", closeReason,
                    "camera_shell_epoch", state.cameraEpoch,
                    "avm_shell_epoch", state.avmEpoch);
        }
        if (!avmPing(value)) {
            emit("camera_closed", "renderer", "stock_avm_shell",
                    "view", "unknown", "reason", closeReason,
                    "request_id", requestId,
                    "camera_shell_epoch", state.cameraEpoch,
                    "avm_shell_epoch", state.avmEpoch,
                    "error", "camera_helper_unavailable: " + lastAvmPingFailure);
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(StockAvmShellProtocol.DESCRIPTOR);
            data.writeString(closeReason);
            data.writeInt(requestId);
            requireTransact(value, StockAvmShellProtocol.TX_CLOSE, data, reply);
        } catch (Throwable error) {
            emit("camera_error", "renderer", "stock_avm_shell",
                    "stage", "close", "reason", closeReason, "request_id", requestId,
                    "camera_shell_epoch", state.cameraEpoch,
                    "avm_shell_epoch", state.avmEpoch,
                    "error", StockAvmShellProtocol.diagnostic(error));
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void closeCameraOverlayNow(int cameraId, String reason) {
        CameraOverlayProfile.of(cameraId);
        pendingOverlays[cameraId] = null;
        IBinder value = cameraHelper;
        if (!cameraPing(value)) value = resolveCameraHelper();
        if (!cameraPing(value)) return;
        try {
            transactOverlayClose(value, cameraId, reason);
        } catch (Throwable error) {
            emit("camera_overlay_error", "stage", "close",
                    "camera_id", cameraId, "error", summary(error));
        }
    }

    private boolean closeReverseOverlayNow(String reason, ReversePreparation pending) {
        if (pending == null) return true;
        synchronized (this) {
            if (reversePreparation == pending) clearPendingReverseSurfaces(pending.requestId);
        }
        ReversePreparation previous = reverseResourceOwner;
        if (reversePreparation == pending && previous != null && previous != pending && !previous.current())
            return closeReverseOverlayNow(reason, previous);
        if (!pending.hasResources() || reverseResourceOwner != pending) return true;
        IBinder value = reverseResourceHelper;
        try {
            if (value == null || !value.isBinderAlive()) {
                pending.closed();
                return true;
            }
            transactReverseClose(value, reason);
            pending.closed();
            return true;
        } catch (Throwable error) {
            emit("reverse_overlay_error", "stage", "close", "request_id", pending.requestId,
                    "camera_shell_epoch", reverseResourceEpoch,
                    "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
            return false;
        }
    }

    private void shutdownTurnHelper() {
        if (cameraRuntimeHost) return;
        IBinder value = helper;
        if (value == null || !value.isBinderAlive()) value = resolveHelper();
        if (value == null || !value.isBinderAlive()) return;
        try {
            transactAttach(value, false);
            Ping owner = ping(value);
            if (owner.binder == null) throw new java.io.IOException(owner.error);
            if (owner.protocol >= 69 && !apkMarker.equals(owner.apkIdentity) && TpmsClient.busy(value)) {
                emit("shell_shutdown_deferred", "reason", "tpms_active", "pid", owner.pid);
                return;
            }
            transactNoArgs(value, TurnSignalShellProtocol.TX_SHUTDOWN);
            emit("shell_shutdown_requested", "helper", "turn");
        } catch (Throwable error) {
            emit("shell_shutdown_failed", "helper", "turn", "error", summary(error));
        }
    }

    private void shutdownTurnHelperKeepingAvas() {
        IBinder value = helper;
        if (value == null || !value.isBinderAlive()) return;
        try {
            transactAttach(value, false);
            transactNoArgs(value, TurnSignalShellProtocol.TX_SHUTDOWN_KEEPING_AVAS);
            emit("shell_shutdown_requested", "helper", "turn", "avas_retained", true);
        } catch (Throwable error) {
            emit("shell_shutdown_failed", "helper", "turn", "avas_retained", true,
                    "error", summary(error));
        }
    }

    private void shutdownCameraHelper() {
        IBinder cached;
        long cachedEpoch;
        synchronized (this) {
            cached = cameraHelper;
            cachedEpoch = cameraHelper == null ? 0 : cameraHelperEpoch;
        }
        IBinder value = cached;
        if (value == null || !value.isBinderAlive()) value = resolveCameraHelper();
        if (value == null || !value.isBinderAlive()) {
            if (cached != null) clearCameraHelper(cached, cachedEpoch);
            CameraLaunchAttempt attempt;
            synchronized (this) {
                attempt = cameraLaunch instanceof CameraLaunchAttempt ? (CameraLaunchAttempt) cameraLaunch : null;
            }
            if (attempt != null && !attempt.ready && attempt.pid > 0 && attempt.startTicks > 0) {
                new Thread(() -> {
                    try {
                        String command = cameraStopOwnedCommand(attempt.pid, attempt.startTicks);
                        LocalAdbClient.Result result = cameraRuntimeHost ? launchShellProcess(command, false)
                                : LocalAdbClient.executeAuthorized(context, command, this::emit);
                        emit("camera_initializing_shutdown", "generation", attempt.generation,
                                "pid", attempt.pid, "ok", result.ok, "error", result.error, "output", result.output);
                    } catch (Throwable failure) {
                        emit("camera_initializing_shutdown_failed", "generation", attempt.generation,
                                "pid", attempt.pid, "error", StockAvmShellProtocol.diagnostic(failure));
                    }
                }, "camera-launch-shutdown").start();
            }
            return;
        }
        try {
            transactCameraNoArgs(value, CameraShellProtocol.TX_SHUTDOWN);
            emit("shell_shutdown_requested", "helper", "camera");
        } catch (Throwable error) {
            emit("shell_shutdown_failed", "helper", "camera", "error", summary(error));
        } finally {
            if (cached != null) clearCameraHelper(cached, cachedEpoch);
            if (value != cached) clearCameraHelper(value);
        }
    }

    private void shutdownAvmShell() {
        IBinder cached;
        long cachedEpoch;
        synchronized (this) {
            cached = avmShell;
            cachedEpoch = avmShell == null ? 0 : avmShellEpoch;
        }
        IBinder value = cached;
        if (value == null || !value.isBinderAlive()) value = resolveAvmShell();
        if (value == null || !value.isBinderAlive()) {
            if (cached != null) clearAvmShell(cached, cachedEpoch);
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(StockAvmShellProtocol.DESCRIPTOR);
            requireTransact(value, StockAvmShellProtocol.TX_SHUTDOWN, data, reply);
            emit("shell_shutdown_requested", "helper", "stock_avm");
        } catch (Throwable error) {
            emit("shell_shutdown_failed", "helper", "stock_avm", "error", summary(error));
        } finally {
            data.recycle();
            reply.recycle();
            if (cached != null) clearAvmShell(cached, cachedEpoch);
            if (value != cached) clearAvmShell(value);
        }
    }

    private void acceptShellEvent(String line) {
        if (line == null) return;
        line = enrichShellEpoch(line);
        try {
            JSONObject event = new JSONObject(line);
            String kind = event.optString("kind");
            if ("avas_config_error".equals(kind) && "save".equals(event.optString("operation")) && !stopped)
                worker.execute(() -> confirmedAvas = null);
            int eventRequestId = event.optInt("request_id", 0);
            int eventAttempt = event.optInt("attempt", 0);
            if (shouldSuppressStockAvmError(
                    stockAvmRetryRequestId > 0, stockAvmRetryRequestId, stockAvmRetryAttempt,
                    eventRequestId, eventAttempt)
                    && "camera_error".equals(kind)
                    && "stock_avm_shell".equals(event.optString("renderer"))
                    && !StockAvmShellProtocol.isEacces(
                            event.optInt("preflight_errno", 0))) {
                emit("stock_avm_retry_error", "request_id", eventRequestId,
                        "error", event.optString("error", ""));
                return;
            }
            if ("turn_state_write".equals(kind) && event.optInt("framework_status", -1) == 0) {
                settings.edit().putInt("assumed_latch_state",
                        event.optInt("assumed_latch_state_after", -1)).apply();
            } else if ("turn_state_status".equals(kind)) {
                settings.edit().putInt("assumed_latch_state",
                        event.optInt("assumed_latch_state", -1)).apply();
            } else if ("camera_overlay_surface".equals(kind)
                    && "ready".equals(event.optString("state"))) {
                int cameraId = event.optInt("camera_id", -1);
                int requestId = event.optInt("request_id", -1);
                int surfaceGeneration = event.optInt("surface_generation", -1);
                worker.execute(() -> acquireCameraOverlaySurface(
                        cameraId, requestId, surfaceGeneration));
            } else if ("reverse_overlay_surface".equals(kind)
                    && "ready".equals(event.optString("state"))) {
                int requestId = event.optInt("request_id", -1);
                queueReverseSurfaceAcquire(requestId, false);
            }
        } catch (Throwable error) {
            emit("shell_event_parse_error", "error", summary(error));
        }
        shellEventSink.accept(line);
    }

    /** Adds the controller-owned Binder epoch to events emitted by either camera shell. */
    private String enrichShellEpoch(String line) {
        try {
            JSONObject event = new JSONObject(line);
            String source = event.optString("source");
            if ("camera_shell_helper".equals(source)
                    && !event.has("camera_shell_epoch")) {
                long epoch;
                synchronized (this) {
                    epoch = cameraHelper == null ? 0L : cameraHelperEpoch;
                }
                if (epoch > 0L) event.put("camera_shell_epoch", epoch);
            } else if ("stock_avm_shell".equals(source)) {
                long avmEpoch;
                long cameraEpoch;
                synchronized (this) {
                    avmEpoch = avmShell == null ? 0L : avmShellEpoch;
                    cameraEpoch = cameraHelper == null ? 0L : cameraHelperEpoch;
                }
                if (!event.has("avm_shell_epoch") && avmEpoch > 0L) {
                    event.put("avm_shell_epoch", avmEpoch);
                }
                if (!event.has("camera_shell_epoch") && cameraEpoch > 0L) {
                    event.put("camera_shell_epoch", cameraEpoch);
                }
            }
            return event.toString();
        } catch (Throwable ignored) {
            return line;
        }
    }

    private void emitUnavailable(String kind) {
        emit(kind, "reason", primaryError.isEmpty() ? "helper_unavailable" : primaryError);
        emit("telemetry_ready", "ok", false, "listener_ok", false,
                "poll_ok", false, "control_ready", false,
                "error", primaryError.isEmpty() ? "helper_unavailable" : primaryError);
    }

    private void emit(String kind, Object... fields) {
        eventSink.accept(kind, fields);
    }

    private void migrateLegacyLatchState() {
        if (settings.contains("assumed_latch_state")) return;
        SharedPreferences legacy = context.getSharedPreferences(
                "control_state", Context.MODE_PRIVATE);
        int state = legacy.getInt("assumed_latch_state", -1);
        if (state >= -1 && state <= 3) {
            settings.edit().putInt("assumed_latch_state", state).apply();
        }
        legacy.edit().remove("assumed_latch_state").apply();
    }

    private boolean migrateHelperNamespace() {
        if (stopped || LegacySettingsImporter.blocksRuntime(context)) return false;
        return migrateHelperNamespace(settings, () -> {
            LocalAdbClient.Result result = LocalAdbClient.executeAuthorized(
                    context, helperNamespaceMigrationCommand(), this::emit);
            emit("helper_namespace_migration", "ok", result.ok, "error", result.error);
            return result;
        });
    }

    static boolean migrateHelperNamespace(
            SharedPreferences settings, Supplier<LocalAdbClient.Result> migration) {
        if (settings.getBoolean(KEY_HELPER_NAMESPACE_MIGRATED, false)) return true;
        LocalAdbClient.Result result = migration.get();
        return result.ok && settings.edit()
                .putBoolean(KEY_HELPER_NAMESPACE_MIGRATED, true).commit();
    }

    static String helperNamespaceMigrationCommand() {
        String previous = "/data/local/tmp/bydturnguard_awake_session";
        String current = "/data/local/tmp/bydextend_awake_session";
        return "(" + LegacySettingsImporter.legacyHelperCleanupCommand() + ") && "
                + "(if [ ! -e " + current + " ] && [ -f " + previous + " ]; then "
                + "cp " + previous + " " + current + ".migrating && mv "
                + current + ".migrating " + current + "; fi)";
    }

    private boolean shouldReplaceInstalledHelper(Ping ping) {
        return shouldReplaceInstalledHelper(ping, apkMarker, settings);
    }

    static boolean shouldReplaceInstalledHelper(Ping ping, String apkMarker, SharedPreferences settings) {
        if (ping.healthy() && ping.apkIdentity != null && !ping.apkIdentity.isEmpty()
                && !apkMarker.endsWith(":unknown")) return !apkMarker.equals(ping.apkIdentity);
        String previous = settings.getString("helper_apk_marker", "");
        return !previous.isEmpty() && !previous.equals(apkMarker);
    }

    static String currentApkMarker(Context context) {
        try {
            long updated = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).lastUpdateTime;
            return context.getApplicationInfo().sourceDir + ":" + updated;
        } catch (Throwable error) {
            return context.getApplicationInfo().sourceDir + ":unknown";
        }
    }

    private static String launchCommand(String apkPath, int appUid, int versionCode, Ping owner) {
        String apk = shellQuote(apkPath);
        String process = TurnSignalShellProtocol.PROCESS_NAME;
        // Only a positively identified pre-TPMS owner can be stopped forcibly.
        return (owner.protocol > 0 && owner.protocol < 69 && owner.pid > 0
                ? "for pid in $(pidof " + process + " 2>/dev/null); do if [ \"$pid\" = "
                + owner.pid + " ]; then kill \"$pid\" || exit 1; fi; done; " : "")
                + "wait_count=0; while [ -n \"$(pidof " + process + " 2>/dev/null)\" ] "
                + "&& [ \"$wait_count\" -lt 30 ]; do sleep 0.1; "
                + "wait_count=$((wait_count + 1)); done; "
                + "if [ -n \"$(pidof " + process + " 2>/dev/null)\" ]; then "
                + "echo helper_stop_timeout; " + cameraIdentityFunction()
                + "for pid in $(pidof " + process + " 2>/dev/null); do "
                + "echo helper_stop_identity=$(camera_identity \"$pid\"); done; false; else "
                + "rm -f " + TurnSignalShellProtocol.LOCK_PATH + "; "
                + "trap '' HUP; CLASSPATH=" + apk
                + " setsid app_process /system/bin --nice-name=" + process + " "
                + TurnSignalShellProtocol.HELPER_CLASS + " " + appUid + " " + apk + " "
                + versionCode + " </dev/null >" + TurnSignalShellProtocol.LOG_PATH
                + " 2>&1 & "
                + HelperStartupDiagnostics.Helper.GUARD.registrationCheck() + "; fi";
    }

    static String cameraLaunchCommand(String apkPath, int appUid, int versionCode,
                                      int previousPid, long previousStartTicks) {
        String apk = shellQuote(apkPath);
        String process = CameraShellProtocol.PROCESS_NAME;
        String identities = previousPid > 0 && previousStartTicks > 0
                ? "'" + previousPid + ":" + previousStartTicks + "'"
                : "$(for pid in $(pidof " + process + " 2>/dev/null); do camera_identity \"$pid\"; done)";
        return cameraIdentityFunction() + "for identity in " + identities + "; do pid=${identity%%:*}; "
                + "if [ \"$(camera_identity \"$pid\")\" = \"$identity\" ] "
                + "&& [ -n \"$(pidof " + process + " 2>/dev/null | tr ' ' '\\n' | grep -x \"$pid\")\" ]; then "
                + "echo camera_replacing_identity=$identity; kill \"$pid\" || "
                + "echo camera_stop_signal_failed=$identity; fi; done; "
                + "wait_count=0; while [ -n \"$(pidof " + process + " 2>/dev/null)\" ] "
                + "&& [ \"$wait_count\" -lt 30 ]; do sleep 0.1; "
                + "wait_count=$((wait_count + 1)); done; "
                + "if [ -n \"$(pidof " + process + " 2>/dev/null)\" ]; then "
                + "echo camera_helper_stop_timeout; false; else "
                + "rm -f " + CameraShellProtocol.LOCK_PATH + "; "
                + "CLASSPATH=" + apk
                + " setsid app_process /system/bin --nice-name=" + process + " "
                + CameraShellProtocol.HELPER_CLASS + " " + appUid + " " + versionCode
                + " </dev/null >" + CameraShellProtocol.LOG_PATH + " 2>&1 & "
                + "pid=$!; identity=$(camera_identity \"$pid\"); "
                + "if [ -n \"$identity\" ]; then echo camera_process_identity=$identity; "
                + "else echo camera_process_identity_unavailable=$pid; fi; fi";
    }

    private static String cameraIdentityFunction() {
        return "camera_identity() { [ \"$(stat -c %u /proc/$1)\" = 2000 ] || return; "
                + "camera_pid=$1; camera_stat=$(cat /proc/$1/stat) || return; "
                + "camera_stat=${camera_stat##*) }; set -- $camera_stat; [ $# -ge 20 ] || return; "
                + "shift 19; printf '%s:%s\\n' \"$camera_pid\" \"$1\"; }; ";
    }

    static String cameraStopOwnedCommand(int pid, long startTicks) {
        if (pid <= 0 || startTicks <= 0) throw new IllegalArgumentException("Missing camera process identity");
        return cameraIdentityFunction() + "if [ \"$(camera_identity " + pid + ")\" = '"
                + pid + ":" + startTicks + "' ]; then kill " + pid + "; fi";
    }

    static String avmLaunchCommand(String apkPath, int appUid, int versionCode) {
        String apk = shellQuote(apkPath);
        String process = StockAvmShellProtocol.PROCESS_NAME;
        return "for pid in $(pidof " + process
                + " 2>/dev/null); do kill \"$pid\" 2>/dev/null || true; done; "
                + "wait_count=0; while [ -n \"$(pidof " + process + " 2>/dev/null)\" ] "
                + "&& [ \"$wait_count\" -lt 30 ]; do sleep 0.1; "
                + "wait_count=$((wait_count + 1)); done; "
                + "if [ -n \"$(pidof " + process + " 2>/dev/null)\" ]; then "
                + "echo stock_avm_shell_stop_timeout; false; else "
                + "rm -f " + StockAvmShellProtocol.LOCK_PATH + "; "
                + "CLASSPATH=" + apk + " setsid app_process /system/bin --nice-name=" + process + " "
                + StockAvmShellProtocol.HELPER_CLASS + " " + appUid + " " + versionCode
                + " </dev/null >>" + StockAvmShellProtocol.LOG_PATH + " 2>&1 & "
                + HelperRegistration.RECEIPT_COMMAND + HelperRegistration.AVM.cameraWait() + "; fi";
    }

    private synchronized void installHelper(IBinder value, int pid) throws Exception {
        if (helper == value) return;
        IBinder.DeathRecipient recipient = () -> helperDied(value, pid);
        value.linkToDeath(recipient, 0);
        IBinder previous = helper;
        IBinder.DeathRecipient previousRecipient = helperDeathRecipient;
        helper = value;
        helperDeathRecipient = recipient;
        avasSyncedBinder = value;
        transferredAvasAssets.clear();
        unlinkDeathRecipient(previous, previousRecipient);
    }

    private long installCameraHelper(IBinder value) throws Exception {
        IBinder previous;
        IBinder.DeathRecipient previousRecipient;
        long previousEpoch;
        long epoch;
        synchronized (this) {
            if (cameraHelper == value) return cameraHelperEpoch;
            previousEpoch = cameraHelperEpoch;
            epoch = cameraHelperEpoch + 1;
            IBinder.DeathRecipient recipient = () -> {
                invalidateReverseShowsForHelperLoss(epoch, "helper_lost");
                try {
                    worker.execute(() -> cameraHelperLost(
                            value, epoch, "camera helper Binder died"));
                } catch (Throwable ignored) {
                    // Controller shutdown already owns final cleanup.
                }
            };
            value.linkToDeath(recipient, 0);
            previous = cameraHelper;
            previousRecipient = cameraHelperDeathRecipient;
            cameraHelperEpoch = epoch;
            cameraHelper = value;
            cameraLaunch = null;
            cameraHelperDeathRecipient = recipient;
        }
        unlinkDeathRecipient(previous, previousRecipient);
        if (previousEpoch > 0) {
            invalidateReverseShowsForHelperLoss(previousEpoch, "helper_replaced");
        }
        emit("camera_shell_attached", "camera_shell_epoch", epoch);
        return epoch;
    }

    private long installAvmShell(IBinder value) throws Exception {
        IBinder previous;
        IBinder.DeathRecipient previousRecipient;
        long epoch;
        synchronized (this) {
            if (avmShell == value) return avmShellEpoch;
            epoch = avmShellEpoch + 1;
            IBinder.DeathRecipient recipient = () -> {
                try {
                    worker.execute(() -> avmShellLost(value, epoch,
                            "stock AVM shell Binder died"));
                } catch (Throwable ignored) {
                }
            };
            value.linkToDeath(recipient, 0);
            previous = avmShell;
            previousRecipient = avmShellDeathRecipient;
            avmShellEpoch = epoch;
            avmShell = value;
            avmLaunch = null;
            avmShellDeathRecipient = recipient;
        }
        unlinkDeathRecipient(previous, previousRecipient);
        emit("stock_avm_shell_attached", "avm_shell_epoch", epoch);
        return epoch;
    }

    private void cameraHelperLost(IBinder value, long epoch, String error) {
        cameraHelperLost(value, epoch, error, false);
    }

    private void cameraHelperLost(
            IBinder value, long epoch, String error, boolean plannedRestart) {
        if (!clearCameraHelper(value, epoch)) return;
        invalidateReverseShowsForHelperLoss(epoch,
                plannedRestart ? "helper_replaced" : "helper_lost");
        cameraHelperInvalidationGeneration++;
        int[] overlayRequestIds = pendingOverlayRequestIds();
        int reverseRequestId = pendingReverseRequestId;
        clearPendingOverlays();
        pendingReverseRequestId = 0;
        pendingReverseSurfaceSink = null;
        pendingReverseHelper = null;
        pendingReverseHelperEpoch = 0;
        pendingReverseClusterExpected = false;
        emit("camera_shell_died",
                "camera_shell_epoch", epoch,
                "planned_restart", plannedRestart,
                "pending_overlay_request_ids", Arrays.toString(overlayRequestIds),
                "pending_reverse_request_id", reverseRequestId,
                "error", error == null ? "camera helper unavailable" : error);
    }

    private boolean avmShellLost(IBinder value, long epoch, String error) {
        StockAvmOpenState state;
        synchronized (this) { state = activeStockAvmOpen; }
        if (!clearAvmShell(value, epoch)) return false;
        if (stockAvmResetInProgress
                || (stockAvmRetryActive && stockAvmRetryAttempt == 1)) return true;
        emit("stock_avm_shell_died", "avm_shell_epoch", epoch,
                "camera_shell_epoch", state == null ? cameraHelperEpoch : state.cameraEpoch,
                "request_id", state != null && state.shell == value ? state.requestId : 0,
                "error", error == null ? "stock AVM shell unavailable" : error);
        return true;
    }

    private void beginStockAvmAttempt(int requestId, int attempt) {
        stockAvmRetryRequestId = requestId;
        stockAvmRetryAttempt = attempt;
        stockAvmRetryActive = true;
    }

    private StockAvmOpenState beginStockAvmOpen(int requestId) {
        StockAvmOpenState previous;
        StockAvmOpenState next = new StockAvmOpenState(requestId, true);
        synchronized (this) {
            next.cameraEpoch = cameraHelperEpoch;
            next.avmEpoch = avmShellEpoch;
            previous = activeStockAvmOpen;
            activeStockAvmOpen = next;
        }
        if (previous != null) {
            previous.cancel();
            queueStockAvmCleanup(previous, "stock_avm_open_replaced");
        }
        return next;
    }

    private StockAvmOpenState cancelStockAvmOpen(int requestId) {
        StockAvmOpenState current;
        synchronized (this) {
            current = activeStockAvmOpen;
            if (current == null || (requestId > 0 && current.requestId != requestId)) {
                return null;
            }
        }
        cancelStockAvmOpen(current);
        return current;
    }

    private void cancelStockAvmOpen(StockAvmOpenState expected) {
        if (expected == null) return;
        synchronized (this) {
            if (activeStockAvmOpen != expected) return;
        }
        expected.cancel();
    }

    private IBinder stockAvmCancellation(StockAvmOpenState state) {
        return new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code != StockAvmShellProtocol.TX_IS_CANCELLED) return false;
                if (!StockAvmShellProtocol.isCallerAllowed(
                        Binder.getCallingUid(), context.getApplicationInfo().uid)) {
                    throw new SecurityException("AVM cancellation caller uid denied");
                }
                data.enforceInterface(StockAvmShellProtocol.CANCELLATION_DESCRIPTOR);
                reply.writeNoException();
                reply.writeInt(isStockAvmCanceled(state) ? 1 : 0);
                return true;
            }
        };
    }

    private boolean isStockAvmCanceled(StockAvmOpenState state) {
        return state == null || !stockAvmCanContinue(!state.cancelled.get(), stopped);
    }

    private boolean publishStockAvmInput(
            StockAvmOpenState state, Surface inputSurface, Consumer<Surface> sink) {
        return publishStockAvmInputGate(state, state.cancelled, stopped,
                inputSurface::release, () -> sink.accept(inputSurface));
    }

    static boolean stockAvmCanContinue(boolean requestActive, boolean stopped) {
        return requestActive && !stopped;
    }

    static boolean publishStockAvmInputGate(
            Object requestLock, AtomicBoolean canceled, boolean stopped,
            Runnable release, Runnable publish) {
        if (requestLock == null || canceled == null || release == null || publish == null) {
            throw new IllegalArgumentException("stock AVM publish gate arguments are required");
        }
        synchronized (requestLock) {
            if (!stockAvmCanContinue(!canceled.get(), stopped)) {
                release.run();
                return false;
            }
        }
        try {
            publish.run();
            return true;
        } catch (RuntimeException error) {
            release.run();
            throw error;
        } catch (Error error) {
            release.run();
            throw error;
        }
    }

    private void clearStockAvmOpen(StockAvmOpenState state) {
        synchronized (this) {
            // Retain a failed unopened request until its owner closes or replaces it.
            if (activeStockAvmOpen == state && state.cancelled.get() && !state.published.get()) {
                activeStockAvmOpen = null;
            }
        }
    }

    private void queueStockAvmCleanup(StockAvmOpenState state, String reason) {
        if (state == null || !state.cleanupQueued.compareAndSet(false, true)) return;
        state.cancel();
        if (!state.remoteOpenAttempted()) {
            // Leave the current direct-consumer teardown before acknowledging its OEM companion.
            if (!handler.post(() -> {
                closeStockAvmNow(reason, state);
                clearStockAvmOpen(state);
            })) {
                emit("camera_error", "renderer", "stock_avm_shell", "stage", "close",
                        "request_id", state.requestId, "reason", reason,
                        "camera_shell_epoch", state.cameraEpoch, "avm_shell_epoch", state.avmEpoch,
                        "error", "AVM local close handler rejected task");
            }
            return;
        }
        try {
            worker.execute(() -> {
                try {
                    closeStockAvmNow(reason, state);
                } finally {
                    synchronized (TurnSignalController.this) {
                        if (activeStockAvmOpen == state) activeStockAvmOpen = null;
                    }
                }
            });
        } catch (RejectedExecutionException error) {
            emit("camera_error", "renderer", "stock_avm_shell", "stage", "close",
                    "request_id", state.requestId, "reason", reason,
                    "camera_shell_epoch", state.cameraEpoch, "avm_shell_epoch", state.avmEpoch,
                    "error", StockAvmShellProtocol.diagnostic(error));
            synchronized (this) {
                if (activeStockAvmOpen == state) activeStockAvmOpen = null;
            }
        }
    }

    private void setStockAvmAttempt(int requestId, int attempt) {
        if (stockAvmRetryRequestId != requestId) return;
        stockAvmRetryAttempt = attempt;
    }

    private void endStockAvmAttempt(int requestId) {
        if (stockAvmRetryRequestId != requestId) return;
        stockAvmRetryActive = false;
        // Retain the completed identity so a late first-attempt callback cannot
        // clear a successful retry's current input Surface.
        stockAvmRetryAttempt = 2;
    }

    private void clearHelper(IBinder expected) {
        IBinder previous;
        IBinder.DeathRecipient previousRecipient;
        synchronized (this) {
            if (expected != null && helper != expected) return;
            previous = helper;
            previousRecipient = helperDeathRecipient;
            if (!cameraRuntimeHost) TaskMonitorLink.disconnect(previous);
            helper = null;
            helperDeathRecipient = null;
            if (avasSyncedBinder == previous) {
                avasSyncedBinder = null;
                transferredAvasAssets.clear();
            }
        }
        unlinkDeathRecipient(previous, previousRecipient);
    }

    private boolean clearCameraHelper(IBinder expected) {
        return clearCameraHelper(expected, 0);
    }

    private boolean clearCameraHelper(IBinder expected, long expectedEpoch) {
        IBinder previous;
        IBinder.DeathRecipient previousRecipient;
        synchronized (this) {
            if (!matchesExpectedCameraHelper(
                    cameraHelper, cameraHelperEpoch, expected, expectedEpoch)) return false;
            previous = cameraHelper;
            previousRecipient = cameraHelperDeathRecipient;
            cameraHelper = null;
            cameraHelperDeathRecipient = null;
        }
        unlinkDeathRecipient(previous, previousRecipient);
        return true;
    }

    private boolean clearAvmShell(IBinder expected) {
        return clearAvmShell(expected, 0);
    }

    private boolean clearAvmShell(IBinder expected, long expectedEpoch) {
        IBinder previous;
        IBinder.DeathRecipient previousRecipient;
        synchronized (this) {
            if (!matchesExpectedCameraHelper(avmShell, avmShellEpoch, expected, expectedEpoch)) {
                return false;
            }
            previous = avmShell;
            previousRecipient = avmShellDeathRecipient;
            avmShell = null;
            avmShellDeathRecipient = null;
        }
        unlinkDeathRecipient(previous, previousRecipient);
        return true;
    }

    static boolean matchesExpectedCameraHelper(IBinder current, IBinder expected) {
        return expected == null || current == expected;
    }

    static boolean matchesExpectedCameraHelper(
            IBinder current, long currentEpoch, IBinder expected, long expectedEpoch) {
        return matchesExpectedCameraHelper(current, expected)
                && (expectedEpoch <= 0 || currentEpoch == expectedEpoch);
    }

    static boolean matchesPreparedCameraSurfaceRequest(
            int eventRequestId, int pendingRequestId,
            IBinder current, long currentEpoch,
            IBinder prepared, long preparedEpoch) {
        return eventRequestId > 0
                && eventRequestId == pendingRequestId
                && prepared != null
                && current == prepared
                && currentEpoch > 0
                && currentEpoch == preparedEpoch;
    }

    private synchronized long cameraHelperEpoch(IBinder expected) {
        return cameraHelper == expected ? cameraHelperEpoch : 0;
    }

    private synchronized long avmShellEpoch(IBinder expected) {
        return avmShell == expected ? avmShellEpoch : 0;
    }

    static boolean isCurrentCameraShellEpoch(long current, long event) {
        return event > 0 && event == current;
    }

    static String cameraHelperFailureKind(boolean launchOk, boolean readyAfterLaunch) {
        if (readyAfterLaunch) return "";
        return launchOk ? "camera_shell_binder_timeout" : "camera_shell_launch_failed";
    }

    static String cameraHelperFailureMessage(LocalAdbClient.Result launch) {
        String failure = cameraHelperFailureKind(launch.ok, false);
        if (launch.ok) return failure;
        return failure + ": " + launch.error
                + (launch.output.isEmpty() ? "" : ": " + launch.output);
    }

    static CameraHelperResolution resolveCameraHelperFlow(
            IBinder cached,
            Predicate<IBinder> ping,
            Supplier<IBinder> resolve,
            Supplier<java.util.concurrent.CompletableFuture<LocalAdbClient.Result>> launch,
            LongSupplier clock,
            CameraHelperSleeper sleeper,
            long timeoutMs) throws InterruptedException {
        return resolveCameraHelperFlow(cached, ping, resolve, launch, clock, sleeper, timeoutMs, () -> false);
    }

    static CameraHelperResolution resolveCameraHelperFlow(
            IBinder cached, Predicate<IBinder> ping, Supplier<IBinder> resolve,
            Supplier<java.util.concurrent.CompletableFuture<LocalAdbClient.Result>> launch,
            LongSupplier clock, CameraHelperSleeper sleeper, long timeoutMs,
            java.util.function.BooleanSupplier canceled) throws InterruptedException {
        IBinder value = cached;
        if (ping.test(value)) return new CameraHelperResolution(value, null, null);
        value = resolve.get();
        if (ping.test(value)) return new CameraHelperResolution(value, null, null);

        java.util.concurrent.CompletableFuture<LocalAdbClient.Result> pending = launch.get();
        LocalAdbClient.Result result = null;
        boolean owned = pending instanceof CameraLaunchAttempt;
        long deadline = owned ? ((CameraLaunchAttempt) pending).deadlineMs : Long.MAX_VALUE;
        do {
            if (canceled.getAsBoolean()) return new CameraHelperResolution(null, result, pending);
            if (result == null && pending.isDone()) {
                result = pending.join();
                if (!owned) deadline = clock.getAsLong() + timeoutMs;
            }
            value = resolve.get();
            if (ping.test(value)) return new CameraHelperResolution(value, result, pending);
            if (clock.getAsLong() >= deadline) break;
            sleeper.sleep(100);
        } while (clock.getAsLong() < deadline);
        return new CameraHelperResolution(null, result, pending);
    }

    static boolean shouldQueueCameraRecovery(boolean stopped, boolean pending) {
        return !stopped && !pending;
    }

    static boolean shouldRetryStockAvm(
            boolean transactionComplete, boolean resetRetried, boolean stopped) {
        return !transactionComplete && !resetRetried && !stopped;
    }

    static boolean shouldRetryStockAvm(
            boolean transactionComplete, boolean resetRetried,
            boolean stopped, boolean canceled) {
        return !canceled && shouldRetryStockAvm(transactionComplete, resetRetried, stopped);
    }

    static boolean shouldSuppressStockAvmError(
            boolean tracked, int activeRequestId, int activeAttempt,
            int eventRequestId, int eventAttempt) {
        return tracked && activeRequestId > 0 && activeAttempt >= 1
                && eventRequestId == activeRequestId && eventAttempt == 1;
    }

    private int[] pendingOverlayRequestIds() {
        int count = 0;
        for (PendingOverlay pending : pendingOverlays) if (pending != null) count++;
        int[] values = new int[count];
        int index = 0;
        for (PendingOverlay pending : pendingOverlays) {
            if (pending != null) values[index++] = pending.requestId;
        }
        return values;
    }

    private static void unlinkDeathRecipient(
            IBinder binder, IBinder.DeathRecipient recipient) {
        if (binder == null || recipient == null) return;
        try {
            binder.unlinkToDeath(recipient, 0);
        } catch (Throwable ignored) {
        }
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static String summary(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    static final class StockAvmOpenState {
        final int requestId;
        final boolean requestScoped;
        volatile IBinder shell;
        volatile long cameraEpoch;
        volatile long avmEpoch;
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicBoolean cleanupQueued = new AtomicBoolean();
        final AtomicBoolean published = new AtomicBoolean();
        private boolean remoteOpenAttempted;

        synchronized boolean beginRemoteOpen() {
            if (cancelled.get()) return false;
            remoteOpenAttempted = true;
            return true;
        }

        synchronized void cancel() { cancelled.set(true); }

        synchronized boolean remoteOpenAttempted() { return remoteOpenAttempted; }

        StockAvmOpenState(int requestId) {
            this(requestId, false);
        }

        StockAvmOpenState(int requestId, boolean requestScoped) {
            this.requestId = requestId;
            this.requestScoped = requestScoped;
        }
    }

    static final class Ping {
        final IBinder binder;
        final int protocol;
        final int build;
        final int pid;
        final String error;
        final String apkIdentity;

        Ping(IBinder binder, int protocol, int build, int pid, String error) {
            this(binder, protocol, build, pid, error, "");
        }

        Ping(IBinder binder, int protocol, int build, int pid, String error, String apkIdentity) {
            this.binder = binder;
            this.apkIdentity = apkIdentity;
            this.protocol = protocol;
            this.build = build;
            this.pid = pid;
            this.error = error;
        }

        static Ping failed(String error) {
            return new Ping(null, -1, -1, -1, error);
        }

        boolean healthy() {
            return binder != null && pid > 0 && error.isEmpty();
        }

        String diagnostic(int replacedPid) {
            String reason = !error.isEmpty() ? error : pid <= 0 ? "invalid_pid"
                    : pid == replacedPid ? "previous_process" : "ready";
            return reason + " protocol=" + protocol + " build=" + build + " pid=" + pid;
        }
    }

    @FunctionalInterface
    interface CameraHelperSleeper {
        void sleep(long millis) throws InterruptedException;
    }

    static final class CameraHelperResolution {
        final IBinder binder;
        final LocalAdbClient.Result launch;
        final java.util.concurrent.CompletableFuture<LocalAdbClient.Result> pendingLaunch;

        CameraHelperResolution(IBinder binder, LocalAdbClient.Result launch,
                java.util.concurrent.CompletableFuture<LocalAdbClient.Result> pendingLaunch) {
            this.binder = binder;
            this.launch = launch;
            this.pendingLaunch = pendingLaunch;
        }
    }

    static final class OverlaySurface {
        final int cameraId;
        final int requestId;
        final int surfaceGeneration;
        final Surface surface;

        OverlaySurface(
                int cameraId, int requestId, int surfaceGeneration, Surface surface) {
            this.cameraId = cameraId;
            this.requestId = requestId;
            this.surfaceGeneration = surfaceGeneration;
            this.surface = surface;
        }
    }

    private static final class PendingOverlay {
        final int cameraId;
        final int requestId;
        final Consumer<OverlaySurface> sink;
        IBinder preparedHelper;
        long preparedEpoch;

        PendingOverlay(int cameraId, int requestId, Consumer<OverlaySurface> sink) {
            this.cameraId = cameraId;
            this.requestId = requestId;
            this.sink = sink;
        }

        int cameraId() {
            return cameraId;
        }
    }

    static final class ReverseSurfaces {
        final int requestId;
        final long helperEpoch;
        final int[] preparedDisplayTargets;
        final int[] displayTargets;
        final int[] sourceIndexes;
        final int[] generations;
        final Surface[] surfaces;

        ReverseSurfaces(
                int requestId, long helperEpoch,
                int[] preparedDisplayTargets, int[] displayTargets,
                int[] sourceIndexes, int[] generations, Surface[] surfaces) {
            this.requestId = requestId;
            this.helperEpoch = helperEpoch;
            this.preparedDisplayTargets = preparedDisplayTargets;
            this.displayTargets = displayTargets;
            this.sourceIndexes = sourceIndexes;
            this.generations = generations;
            this.surfaces = surfaces;
        }
    }

    enum AuthorizationRequestAction {
        ACCEPTED("accepted"),
        REPLACED_AUTO("accepted"),
        REPLACED_FORCE("accepted"),
        COALESCED("coalesced");

        private final String wireName;

        AuthorizationRequestAction(String wireName) {
            this.wireName = wireName;
        }

        String wireName() {
            return wireName;
        }

        boolean replacedAuto() {
            return this == REPLACED_AUTO;
        }
    }

}

final class OverlayFrameArm {
    static final String CAMERA_ID = "camera_id";
    static final String REQUEST_ID = "request_id";
    static final String SURFACE_GENERATION = "surface_generation";
    static final String FRAME_ARM_EPOCH = "frame_arm_epoch";

    final int cameraId;
    final int requestId;
    final int surfaceGeneration;
    final int frameArmEpoch;

    private OverlayFrameArm(
            int cameraId, int requestId, int surfaceGeneration, int frameArmEpoch) {
        if (!CameraOverlayProfile.isValid(cameraId)) {
            throw new IllegalArgumentException("camera id out of range");
        }
        if (requestId <= 0 || surfaceGeneration <= 0 || frameArmEpoch <= 0) {
            throw new IllegalArgumentException("positive overlay frame identity required");
        }
        this.cameraId = cameraId;
        this.requestId = requestId;
        this.surfaceGeneration = surfaceGeneration;
        this.frameArmEpoch = frameArmEpoch;
    }

    static OverlayFrameArm create(
            int cameraId, int requestId, int surfaceGeneration, int frameArmEpoch) {
        return new OverlayFrameArm(cameraId, requestId, surfaceGeneration, frameArmEpoch);
    }

    static OverlayFrameArm fromWireFields(
            int cameraId, int requestId, int surfaceGeneration, int frameArmEpoch) {
        return create(cameraId, requestId, surfaceGeneration, frameArmEpoch);
    }

    static OverlayFrameArm fromEvent(JSONObject event) {
        return create(
                event.optInt(CAMERA_ID, -1),
                event.optInt(REQUEST_ID, -1),
                event.optInt(SURFACE_GENERATION, -1),
                event.optInt(FRAME_ARM_EPOCH, -1));
    }

    int[] wireFields() {
        return new int[]{cameraId, requestId, surfaceGeneration, frameArmEpoch};
    }
}
