package com.byd.extend;

import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.provider.Settings;
import org.json.JSONObject;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Reconnectable UI facade. It never owns a video source, controller, or overlay Surface. */
final class CameraRuntimeClient {
    private final Context context;
    private final Handler handler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Consumer<String> events;
    private final SharedPreferences settings;
    private final java.util.function.BiConsumer<Boolean, Boolean> steeringDemand;
    private final String apkMarker;
    private volatile IBinder shell;
    private IBinder camera;
    private IBinder attemptedShell;
    private boolean terminalInitialization;
    private boolean waitingAppMetadata;
    private boolean metadataRejected;
    private boolean disconnectedWhileOff;
    private boolean widgetsPending;
    private Runnable recoveryChanged;
    private String lastConnectFailure = "";
    private boolean packageRefreshDeferred;
    private String lastPackageRefreshFailure = "";
    private boolean reconcilePackage = true;
    private boolean explicitDiscovery;
    private boolean packageRegistered;
    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ignored, Intent intent) {
            if (intent == null || intent.getData() == null) return;
            String name = intent.getData().getSchemeSpecificPart();
            if (Intent.ACTION_PACKAGE_REMOVED.equals(intent.getAction()) &&
                    (!com.byd.extend.sr.SrWire.SR.equals(name) || intent.getBooleanExtra(Intent.EXTRA_REPLACING, false))) return;
            if (com.byd.extend.sr.SrWire.SR.equals(name)) {
                // ACTION_PACKAGE_ADDED with REPLACING is followed by PACKAGE_REPLACED.
                if (Intent.ACTION_PACKAGE_ADDED.equals(intent.getAction())
                        && intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return;
                AdasInstaller.attached(context);
                synchronized (CameraRuntimeClient.this) {
                    if (!detached && camera != null) command(CameraRuntimeHost.SR_PACKAGE, false, "", null);
                }
                return;
            }
            if (!"com.byd.avc".equals(name)) return;
            synchronized (CameraRuntimeClient.this) {
                OemCameraApi.invalidateFailure();
                metadataRejected = false;
                reconcilePackage = true;
                packageRefreshDeferred = false;
            }
            connect();
            updateSteeringDemand(true);
        }
    };
    private boolean dashboardRegistered;
    private final BroadcastReceiver dashboardReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ignored, Intent intent) { announceDashboard(); }
    };
    private volatile boolean visible;
    private volatile boolean preview;
    private volatile boolean distancePreview;
    private static volatile CameraRuntimeClient sceneClient;
    private static volatile Bundle sceneTarget;
    static void scenePreview(Bundle target) {
        Bundle previous = sceneTarget;
        boolean stale = previous != null && target.getLong("target") < previous.getLong("target");
        if (stale) return;
        boolean feedback = target.containsKey("stall") || target.containsKey("presented");
        if (!feedback) sceneTarget = target;
        CameraRuntimeClient client = sceneClient;
        if (client == null) return;
        IBinder owner = client.attachment();
        client.handler.post(() -> {
            if (client.detached) return;
            if (feedback) client.sendSceneFeedback(target, owner);
            else if (sceneTarget == target) client.sendSceneTarget();
        });
    }
    /** Any thread. Null means that Extend is not running and BYD HUD works on its own. */
    static IBinder connectDashboard(IBinder hud, int hudUid) {
        CameraRuntimeClient client = sceneClient;
        IBinder target = client == null || client.attachment() == null ? null : client.shell;
        if (target == null) return null;
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeStrongBinder(hud);
            data.writeInt(hudUid);
            if (!target.transact(TurnSignalShellProtocol.TX_DASHBOARD_CONNECT, data, reply, 0))
                throw new IllegalStateException("dashboard connection unsupported by attached helper");
            reply.readException();
            return reply.readStrongBinder();
        } catch (Exception error) {
            client.platformEvent("dashboard_connect_failed", "error",
                    com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
            return null;
        } finally { data.recycle(); reply.recycle(); }
    }
    /** BYD HUD connects only after this signal, so it never starts a stopped Extend. */
    private void announceDashboard() {
        if (attachment() == null || shell == null) return;
        try {
            context.sendBroadcast(new Intent(DashboardCoordinationService.READY).setPackage(DashboardLink.HUD_PACKAGE));
        } catch (RuntimeException error) {
            platformEvent("dashboard_ready_failed", "error",
                    com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
        }
    }
    private synchronized void sendSceneFeedback(Bundle data, IBinder owner) {
        if (owner != null && owner == attachment() && distancePreview)
            command(CameraRuntimeHost.SR_PREVIEW, false, "", data);
    }
    private synchronized void sendSceneTarget() {
        Bundle target = sceneTarget;
        if (distancePreview && target != null) command(CameraRuntimeHost.SR_PREVIEW, false, "", target);
    }
    private volatile boolean recordingWidgetEditing;
    private volatile boolean detached;
    private final LatestValueDispatcher<Bundle> distanceFrames = new LatestValueDispatcher<>(
            mainHandler::post, (frame, token) -> { if (!detached) acceptDistanceFrame(frame); });
    private String lastDistanceMetadataError = "";

    private void acceptDistanceFrame(Bundle frame) {
        try {
            DistanceWidgetUiFeed.accept(frame, error -> {
                String detail = com.byd.extend.remote.CameraViewingDiagnostics.describe(error);
                if (detail.equals(lastDistanceMetadataError)) return;
                lastDistanceMetadataError = detail;
                try { deliverEvent(new JSONObject().put("kind", "distance_metadata_error")
                        .put("operation", "decode_optional_distance_metadata").put("error", detail).toString()); }
                catch (org.json.JSONException ignored) { /* fixed String fields */ }
            });
        } catch (Exception error) { failure("distance_frame_decode_error", error); }
    }
    // Android registrations/bindService need a real AMS-owned process. Video stays in the helper.
    private final NativePanoramaController nativePanorama;
    private java.util.function.BiConsumer<Boolean, Boolean> vehiclePowerListener;

    synchronized void setVehiclePowerListener(java.util.function.BiConsumer<Boolean, Boolean> listener) {
        vehiclePowerListener = listener;
        if (listener != null) listener.accept(lastVehiclePowerKnown, lastVehiclePowerOff);
    }
    private long lastVehiclePowerSourceEpoch = -1;
    private long lastVehiclePowerRevision = -1;
    private boolean lastVehiclePowerKnown;
    private boolean lastVehiclePowerOff;
    private int lastVehiclePowerFailureCount;
    private volatile OemCameraVisibilityRuntime pano;
    private boolean platformRegistered;
    private final BroadcastReceiver platformReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ignored, Intent intent) {
            String action = intent == null ? "" : intent.getAction();
            if ("android.media.VOLUME_CHANGED_ACTION".equals(action)
                    || "android.media.STREAM_MUTE_CHANGED_ACTION".equals(action)) {
                platformCommand(CameraRuntimeHost.NAV_VOLUME, 0, "");
            } else {
                int event = powerEvent(action);
                if (shouldReconcilePano(event)) {
                    reconcilePano();
                    synchronized (CameraRuntimeClient.this) {
                        if (disconnectedWhileOff) {
                            disconnectedWhileOff = false;
                            signalRecovery();
                        }
                    }
                }
                platformCommand(CameraRuntimeHost.POWER, event, "");
            }
        }
    };
    static int powerEvent(String action) {
        if (Intent.ACTION_SCREEN_OFF.equals(action)) return CameraRuntimeHost.POWER_SCREEN_OFF;
        if (Intent.ACTION_SCREEN_ON.equals(action)) return CameraRuntimeHost.POWER_SCREEN_ON;
        if (Intent.ACTION_USER_PRESENT.equals(action)) return CameraRuntimeHost.POWER_USER_PRESENT;
        return "android.intent.action.QUICKBOOT_POWERON".equals(action)
                ? CameraRuntimeHost.POWER_QUICKBOOT : 0;
    }
    static boolean shouldReconcilePano(int event) {
        return event == CameraRuntimeHost.POWER_SCREEN_ON
                || event == CameraRuntimeHost.POWER_USER_PRESENT
                || event == CameraRuntimeHost.POWER_QUICKBOOT;
    }
    private java.util.Map<String, Object> lastSettings = new java.util.HashMap<>();
    private final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener =
            (prefs, key) -> { if (!"service_heartbeat_ms".equals(key)) scheduleSettingsSync(); };
    private final Runnable preferenceSync = this::syncPreferenceEdits;
    private volatile Attachment callback;

    IBinder attachment() { return detached ? null : callback; }

    private final class Attachment extends Binder implements IBinder.DeathRecipient {
        @Override public void binderDied() {
            handler.post(() -> {
                synchronized (CameraRuntimeClient.this) {
                    if (this != attachment()) return;
                    disconnect();
                    platformEvent("camera_runtime_endpoint_died");
                }
            });
        }

        private final ClusterLauncherClient launcher =
                new ClusterLauncherClient(context, () -> this == attachment(), CameraRuntimeClient.this::platformEvent);

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (Binder.getCallingUid() != 2000) throw new SecurityException("camera runtime sender denied");
            data.enforceInterface(CameraRuntimeHost.CALLBACK);
            if (this != attachment()) return false;
            if (code == CameraRuntimeHost.EVENT) {
                String line = data.readString();
                handler.post(() -> { if (this == attachment()) events.accept(line); });
            } else if (code == CameraRuntimeHost.CLUSTER_COMMAND) {
                launcher.receive(data.readBundle(getClass().getClassLoader()));
            } else if (code == CameraRuntimeHost.DISTANCE_FRAME) {
                long ticket = distanceFrames.ticket();
                Bundle frame = data.readBundle(getClass().getClassLoader());
                if (this == attachment() && frame != null) distanceFrames.offerIfCurrent(ticket, frame);
            } else if (code == CameraRuntimeHost.PREFERENCES) {
                data.readBundle(getClass().getClassLoader());
                handler.post(() -> { if (this == attachment()) settingsChanged("sync"); });
            } else if (code == CameraRuntimeHost.AVM_CONFIG) {
                writeAvmConfig(reply, this);
            } else return false;
            return true;
        }
    }

    private void writeAvmConfig(Parcel reply, Attachment owner) {
        FutureTask<StockAvmPreview.Config> task = new FutureTask<>(() -> {
            if (owner != attachment()) throw new IllegalStateException("camera runtime attachment expired");
            return StockAvmPreview.readConfig(context, (stage, detail) -> {
                try { deliverEvent(new org.json.JSONObject().put("kind", "stock_avm_config_stage")
                        .put("stage", stage).put("detail", detail).toString()); }
                catch (org.json.JSONException ignored) { /* fixed String fields */ }
            });
        });
        try {
            if (!mainHandler.post(task)) throw new IllegalStateException("app main handler unavailable");
            StockAvmPreview.Config config = task.get(10, TimeUnit.SECONDS);
            if (owner != attachment()) throw new IllegalStateException("camera runtime attachment expired");
            reply.writeNoException();
            reply.writeInt(1);
            config.writeToParcel(reply);
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            Throwable cause = error instanceof java.util.concurrent.ExecutionException
                    ? error.getCause() : error;
            reply.writeNoException();
            reply.writeInt(0);
            reply.writeString(cause instanceof StockAvmPreview.StageException
                    ? ((StockAvmPreview.StageException) cause).stage : "camera_config_read");
            reply.writeString(StockAvmShellProtocol.diagnostic(cause));
        } finally {
            mainHandler.removeCallbacks(task);
            task.cancel(false);
        }
    }

    CameraRuntimeClient(Context context, Handler handler, Consumer<String> events,
            java.util.function.BiConsumer<Boolean, Boolean> steeringDemand) {
        this.steeringDemand = steeringDemand;
        this.context = context.getApplicationContext();
        this.handler = handler;
        apkMarker = TurnSignalController.currentApkMarker(this.context);
        sceneClient = this;
        this.events = events;
        settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        ReverseGearSwitching.migrate(settings);
        nativePanorama = new NativePanoramaController(this.context, handler, settings, this::platformEvent,
                (epoch, revision) -> {
                    Bundle acknowledgement = new Bundle();
                    acknowledgement.putLong("source_epoch", epoch);
                    acknowledgement.putLong("revision", revision);
                    command(CameraRuntimeHost.NATIVE_DIRECTION_ACK, false, "", acknowledgement);
                });
        settings.registerOnSharedPreferenceChangeListener(preferenceListener);
        // A shell app_process has no AMS ProcessRecord; registration belongs to this app.
        IntentFilter packages = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
        packages.addAction(Intent.ACTION_PACKAGE_REMOVED);
        packages.addAction(Intent.ACTION_PACKAGE_REPLACED);
        packages.addDataScheme("package");
        try {
            this.context.registerReceiver(packageReceiver, packages, null, handler);
            packageRegistered = true;
        } catch (RuntimeException error) { failure("camera_package_receiver_registration_failed", error); }
    }

    synchronized void requestDiscovery() {
        OemCameraApi.invalidateFailure();
        metadataRejected = false;
        reconcilePackage = true; explicitDiscovery = true; packageRefreshDeferred = false;
        updateSteeringDemand(true);
    }

    synchronized void setRecoveryListener(Runnable listener) { recoveryChanged = listener; }

    private void signalRecovery() {
        // The service can hold HelperBinder's lock while entering this client.
        if (!detached && recoveryChanged != null) handler.post(recoveryChanged);
    }

    synchronized boolean recoveryNeeded() {
        if (detached || terminalInitialization) return false;
        // Only the host knows whether Motion or a viewer still owns the source while OFF.
        if (camera != null) return waitingAppMetadata;
        return (!disconnectedWhileOff && (visible || preview || distancePreview
                || DiagnosticLogPolicy.extended() || CameraSourceDemand.needsPanorama(settings)
                || CameraHelperService.anyParkingEnabled(settings)
                || settings.getBoolean(DistanceWidgetStore.ENABLED, false)))
                || MotionConfig.read(context).anyEnabled();
    }

    synchronized CameraHelperMain.DiscoveryResult connectionResult() {
        if (waitingAppMetadata && !terminalInitialization) {
            OemCameraApi.invalidateFailure();
            reconcilePackage = true;
            packageRefreshDeferred = false;
        }
        if (connect()) return waitingAppMetadata ? CameraHelperMain.DiscoveryResult.WAITING_APP_METADATA
                : CameraHelperMain.DiscoveryResult.READY;
        return terminalInitialization ? CameraHelperMain.DiscoveryResult.TERMINAL_INITIALIZATION
                : CameraHelperMain.DiscoveryResult.RETRYABLE_FAILURE;
    }

    synchronized boolean connect() {
        if (detached) return unavailable("camera runtime client detached");
        if (camera != null && camera.isBinderAlive() && (!reconcilePackage || packageRefreshDeferred)) return true;
        try {
            IBinder candidate = HelperLinks.find(HelperRegistration.GUARD);
            // A retained host may belong to the previous APK. The existing launcher replaces it.
            TurnSignalController.Ping ping = TurnSignalController.ping(candidate, true);
            if (!ping.healthy()) {
                disconnect();
                return unavailable("camera helper unavailable: " + ping.error);
            }
            if (TurnSignalController.shouldReplaceInstalledHelper(ping, apkMarker, settings)) {
                disconnect();
                attemptedShell = null;
                terminalInitialization = false;
                return unavailable("camera helper APK mismatch: expected=" + apkMarker + " actual=" + ping.apkIdentity);
            }
            if (attemptedShell != candidate) {
                attemptedShell = candidate;
                terminalInitialization = false;
                reconcilePackage = true;
                packageRefreshDeferred = false;
            }
            if (reconcilePackage) {
                Parcel refresh = Parcel.obtain(), result = Parcel.obtain();
                try {
                    refresh.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
                    refresh.writeInt(CameraRuntimeHost.REFRESH_OEM_PACKAGE);
                    Bundle metadata = OemCameraApi.captureMetadata(context, waitingAppMetadata);
                    // Retry installation of a complete map even if its IDs have not changed.
                    refresh.writeInt(explicitDiscovery || (waitingAppMetadata && metadata.containsKey("ids")) ? 1 : 0);
                    refresh.writeBundle(metadata);
                    if (!candidate.transact(TurnSignalShellProtocol.TX_CAMERA_RUNTIME, refresh, result, 0))
                        throw new IllegalStateException("camera package refresh unsupported");
                    result.readException();
                    reconcilePackage = false;
                    explicitDiscovery = false;
                    terminalInitialization = false;
                    lastPackageRefreshFailure = "";
                } catch (Exception refreshFailure) {
                    if (shell != candidate || camera == null || !camera.isBinderAlive()) throw refreshFailure;
                    String diagnostic = com.byd.extend.remote.CameraViewingDiagnostics.describe(refreshFailure);
                    if (!diagnostic.equals(lastPackageRefreshFailure)) {
                        lastPackageRefreshFailure = diagnostic;
                        com.byd.extend.remote.CameraViewingDiagnostics.failure(
                                "camera_package_refresh_failed", "shared", refreshFailure);
                    }
                    if (refreshFailure instanceof SecurityException || refreshFailure instanceof OemCameraApi.UnsupportedApi) {
                        metadataRejected = true;
                        waitingAppMetadata = false;
                        signalRecovery();
                    }
                    // Keep reconciliation pending; a new discovery/package event re-arms it.
                    packageRefreshDeferred = true;
                    return true;
                } finally { refresh.recycle(); result.recycle(); }
            }
            if (terminalInitialization) {
                if (lastConnectFailure.isEmpty()) return unavailable("camera initialization remains rejected by helper");
                return false;
            }
            if (shell == candidate && camera != null && camera.isBinderAlive()) return true;
            disconnect();
            Attachment owner = new Attachment();
            callback = owner;
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
                data.writeInt(CameraRuntimeHost.ATTACH);
                java.util.Map<String, Object> snapshot = new java.util.HashMap<>(settings.getAll());
                data.writeBundle(CameraRuntimePreferences.encode(snapshot));
                data.writeStrongBinder(callback);
                data.writeInt(Settings.canDrawOverlays(context) ? 1 : 0);
                data.writeInt(visible ? 1 : 0);
                data.writeInt(preview ? 1 : 0);
                if (!candidate.transact(TurnSignalShellProtocol.TX_CAMERA_RUNTIME, data, reply, 0))
                    throw new IllegalStateException("camera helper does not accept ATTACH");
                if (CameraRuntimeFailure.readReply(reply) != 1)
                    throw new IllegalStateException("camera runtime refused attachment");
                IBinder endpoint = reply.readStrongBinder();
                if (endpoint == null) throw new IllegalStateException("camera attachment returned no endpoint");
                Bundle pending = reply.readBundle(getClass().getClassLoader());
                shell = candidate; camera = endpoint;
                endpoint.linkToDeath(owner, 0);
                disconnectedWhileOff = false;
                lastConnectFailure = "";
                lastSettings = snapshot;
                applyRuntimeSettings(pending, snapshot);
                syncTabletWidgets(true);
                command(CameraRuntimeHost.VISIBILITY, visible, "", null);
                if (preview) command(CameraRuntimeHost.PREVIEW, true, "", null);
                if (distancePreview) {
                    command(CameraRuntimeHost.DISTANCE_PREVIEW, true, "", null);
                    sendSceneTarget();
                }
                if (TabletAccess.guideActive() || (recordingWidgetEditing && visible)) command(CameraRuntimeHost.RECORDING_WIDGET_EDITOR, true, "", null);
                command(CameraRuntimeHost.SR_PACKAGE, false, "", null);
                if (callback != owner || !endpoint.isBinderAlive()) {
                    disconnect();
                    return unavailable("camera endpoint lost while completing attachment");
                }
                UpdateHintRuntime.get(context).setDisplayReader(this);
                signalRecovery();
                handler.post(() -> platformAttached(owner));
                return true;
            } finally { data.recycle(); reply.recycle(); }
        } catch (Exception error) {
            disconnect();
            terminalInitialization = error instanceof SecurityException || error instanceof CameraRuntimeFailure
                    && ((CameraRuntimeFailure) error).errorCode == TurnSignalShellProtocol.CAMERA_INIT_TERMINAL;
            lastConnectFailure = com.byd.extend.remote.CameraViewingDiagnostics.describe(error);
            failure("camera_runtime_attach_failed", error);
            signalRecovery();
            return false;
        }
    }

    private void disconnect() {
        IBinder previous = camera;
        shell = null;
        camera = null;
        if (callback == null) return;
        if (previous != null) {
            try { previous.unlinkToDeath(callback, 0); }
            catch (RuntimeException cleanup) { commandFailure("camera_runtime_unlink_failed", cleanup); }
            disconnectedWhileOff = lastVehiclePowerKnown && lastVehiclePowerOff;
        }
        waitingAppMetadata = false;
        metadataRejected = false;
        widgetsPending = false;
        callback.launcher.cancel();
        callback = null;
        distanceFrames.control(DistanceWidgetUiFeed::disconnected);
        UpdateHintRuntime.get(context).clearDisplayReader(this);
        DeveloperMailbox.reverseEvent("detached", -1);
        lastVehiclePowerKnown = lastVehiclePowerOff = false;
        lastVehiclePowerSourceEpoch = lastVehiclePowerRevision = -1;
        lastVehiclePowerFailureCount = 0;
        if (vehiclePowerListener != null) vehiclePowerListener.accept(false, false);
        signalRecovery();
    }

    private boolean unavailable(String reason) {
        if (!reason.equals(lastConnectFailure)) {
            lastConnectFailure = reason;
            failure("camera_runtime_unavailable", new IllegalStateException(reason));
        }
        signalRecovery();
        return false;
    }

    private synchronized void applyRuntimeSettings(Bundle delta, java.util.Map<String, Object> snapshot) {
        if (delta == null || delta.isEmpty()) return;
        java.util.Map<String, ?> current = settings.getAll();
        Bundle accepted = new Bundle(delta);
        for (String key : delta.keySet()) {
            // Preserve a UI edit made while the Binder transaction was in flight.
            if (!java.util.Objects.equals(current.get(key), snapshot.get(key))) accepted.remove(key);
        }
        if (!accepted.isEmpty() && CameraRuntimePreferences.apply(settings, accepted)) {
            for (String key : accepted.keySet()) {
                Object value = CameraRuntimePreferences.normalize(accepted.get(key));
                if (value == null) lastSettings.remove(key); else lastSettings.put(key, value);
            }
            command(CameraRuntimeHost.ACK_SETTINGS, false, "", accepted);
            CameraProbeActivity.publishMirrorSettingsChanged();
        }
    }

    private void scheduleSettingsSync() {
        if (detached) return;
        handler.removeCallbacks(preferenceSync);
        handler.post(preferenceSync);
    }

    private synchronized void syncPreferenceEdits() {
        nativePanorama.settingsChanged();
        // Preference-only edits (language, restore-on-open, etc.) have no service action.
        // Push changes to an attached runtime; never start a helper just for a disk write.
        if (!detached && camera != null && !changes(lastSettings, settings.getAll()).isEmpty())
            settingsChanged("sync");
    }

    synchronized void settingsChanged(String scope) {
        if (!connect()) return;
        if (widgetsPending) syncTabletWidgets(false);
        java.util.Map<String, Object> snapshot = new java.util.HashMap<>(settings.getAll());
        Bundle delta = CameraRuntimePreferences.encode(changes(lastSettings, snapshot));
        Bundle pending = command(CameraRuntimeHost.SETTINGS, Settings.canDrawOverlays(context), scope, delta);
        if (pending != null) {
            lastSettings = snapshot;
            applyRuntimeSettings(pending, snapshot);
            if (!"sync".equals(scope) || !delta.isEmpty()) updateObservers(false, false);
        }
    }

    synchronized void visibility(boolean value) {
        boolean opened = value && !visible;
        if (opened) reconcilePackage = true;
        visible = value;
        if (!value) preview = false;
        if (connect()) {
            if (widgetsPending) syncTabletWidgets(true);
            command(CameraRuntimeHost.VISIBILITY, value, "", null);
            updateObservers(false, opened);
            if (TabletAccess.guideActive() || (value && recordingWidgetEditing)) command(CameraRuntimeHost.RECORDING_WIDGET_EDITOR, true, "", null);
        }
    }

    synchronized void tabletWidgets() {
        syncTabletWidgets(false);
    }

    private void syncTabletWidgets(boolean visibilityFollows) {
        if (camera == null) return;
        Attachment owner = callback;
        boolean sent = command(CameraRuntimeHost.TABLET_WIDGETS_HIDDEN,
                TabletAccess.widgetsHidden(), "", null) != null;
        if (owner == null || owner != callback) return;
        widgetsPending = !sent;
        // A live Binder can belong to a superseded client. VISIBILITY checks the same owner.
        if (!sent && !visibilityFollows) command(CameraRuntimeHost.STATUS, false, "", null);
    }

    synchronized void recordingWidgetEditor(boolean open) {
        recordingWidgetEditing = open;
        if (connect()) refreshRecordingWidgetEditor();
    }

    synchronized void refreshRecordingWidgetEditor() {
        if (camera != null) command(CameraRuntimeHost.RECORDING_WIDGET_EDITOR,
                recordingWidgetEditing || TabletAccess.guideActive(), "", null);
    }

    void setUiState(boolean visible, boolean preview) {
        this.visible = visible;
        this.preview = preview;
    }

    synchronized void preview(boolean value) {
        preview = value;
        if (connect()) command(CameraRuntimeHost.PREVIEW, value, "", null);
        updateObservers(false, false);
    }

    synchronized void distancePreview(boolean visible) {
        distancePreview = visible;
        if (connect()) {
            command(CameraRuntimeHost.DISTANCE_PREVIEW, visible, "", null);
            if (visible) sendSceneTarget();
        }
    }

    synchronized void distanceToggle() {
        if (connect()) command(CameraRuntimeHost.DISTANCE_TOGGLE, false, "", null);
    }

    /**
     * @param turnedOn the button has just turned the mirror on; false asks before hiding it
     * @return true when the press only brings the covered mirror up on the instrument display
     */
    synchronized boolean mirrorButton(boolean turnedOn) {
        if (camera == null) return false;
        Bundle answer = command(CameraRuntimeHost.MIRROR_BUTTON, turnedOn, "", null);
        return answer != null && answer.getBoolean("claimed");
    }

    synchronized void toggleReverse() {
        if (!visible && camera != null) command(CameraRuntimeHost.TOGGLE_REVERSE, false, "", null);
    }

    synchronized void reportStatus() {
        if (connect()) command(CameraRuntimeHost.STATUS, false, "", null);
        if (pano != null) pano.reportStatus();
    }

    Bundle readUpdateDisplayState(IBinder owner) throws Exception {
        IBinder target;
        synchronized (this) {
            if (owner != attachment() || shell == null) throw new IllegalStateException("Update display attachment expired");
            target = shell;
        }
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeInt(CameraRuntimeHost.UPDATE_DISPLAY_STATE);
            data.writeStrongBinder(owner);
            if (!target.transact(TurnSignalShellProtocol.TX_CAMERA_RUNTIME, data, reply, 0))
                throw new IllegalStateException("Update display read unsupported by attached helper");
            reply.readException();
            Bundle result = reply.readBundle(getClass().getClassLoader());
            if (result == null) throw new IllegalStateException("Update display response missing");
            return result;
        } finally { data.recycle(); reply.recycle(); }
    }

    private synchronized void platformAttached(Attachment owner) {
        if (owner != attachment() || camera == null || !camera.isBinderAlive()) return;
        AdasInstaller.attached(context);
        if (!platformRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            filter.addAction("android.intent.action.QUICKBOOT_POWERON");
            filter.addAction("android.media.VOLUME_CHANGED_ACTION");
            filter.addAction("android.media.STREAM_MUTE_CHANGED_ACTION");
            try {
                context.registerReceiver(platformReceiver, filter, null, handler);
                platformRegistered = true;
                platformEvent("app_platform_listener", "registered", true);
            } catch (RuntimeException error) {
                platformEvent("app_platform_listener", "registered", false, "error", error.toString());
            }
        }
        if (!dashboardRegistered) {
            try {
                context.registerReceiver(dashboardReceiver,
                        new IntentFilter(DashboardCoordinationService.READY), null, handler);
                dashboardRegistered = true;
            } catch (RuntimeException error) {
                platformEvent("dashboard_receiver_failed", "error",
                        com.byd.extend.remote.CameraViewingDiagnostics.describe(error));
            }
        }
        announceDashboard();
        // Reconcile current state after a process gap; do not recreate live cameras or tracks.
        platformCommand(CameraRuntimeHost.POWER, 0, "");
        if (owner != attachment()) return;
        platformCommand(CameraRuntimeHost.NAV_VOLUME, 0, "");
        if (owner != attachment()) return;
        MotionDetectorClient.notifyCameraHostReady(context);
        com.byd.extend.remote.CameraViewingController.get(context).workerReconfigured();
        updateObservers(true, true);
    }

    private void updateSteeringDemand(boolean force) {
        boolean allowed = !(lastVehiclePowerKnown && lastVehiclePowerOff);
        steeringDemand.accept(visible || preview || DiagnosticLogPolicy.extended()
                || allowed && CameraSourceDemand.needsSteering(settings), force);
    }

    private void updateObservers(boolean attached, boolean refreshSteering) {
        if (detached || camera == null) return;
        updateSteeringDemand(refreshSteering);
        boolean needed = !(lastVehiclePowerKnown && lastVehiclePowerOff)
                && (preview || visible || CameraSourceDemand.needsPanorama(settings));
        if (!needed) {
            if (pano != null) {
                pano.stop();
                pano = null;
                nativePanorama.visibility(false, false);
                platformCommand(CameraRuntimeHost.PANO, -1, "idle");
            }
            return;
        }
        if (attached) nativePanorama.visibility(false, false);
        if (pano == null) {
            pano = new OemCameraVisibilityRuntime(context, handler,
                    (known, active, source) -> {
                        nativePanorama.visibility(known, active);
                        platformCommand(CameraRuntimeHost.PANO, known ? (active ? 1 : 0) : -1, source);
                    }, this::platformEvent);
            pano.start();
        } else if (attached) pano.reconcile();
    }

    private void reconcilePano() {
        if (detached) return;
        OemCameraVisibilityRuntime runtime = pano;
        if (runtime != null) runtime.reconcile();
    }

    synchronized void acceptPlatformEvent(String line, IBinder owner) {
        if (owner == null || owner != attachment() || line == null) return;
        if ("vehicle_state".equals(DiagnosticLogPolicy.kind(line))) return;
        try {
            String kind = new JSONObject(line).optString("kind");
            if ("camera_discovery".equals(kind)) {
                JSONObject event = new JSONObject(line);
                boolean waiting = !metadataRejected && !event.optBoolean("ok") && event.optBoolean("waiting_app_metadata");
                if (waiting != waitingAppMetadata) {
                    waitingAppMetadata = waiting;
                    signalRecovery();
                }
            } else if ("camera_vehicle_power_state".equals(kind)) {
                JSONObject event = new JSONObject(line);
                Object epochValue = event.opt("source_epoch");
                Object revisionValue = event.opt("revision");
                Object knownValue = event.opt("known");
                Object offValue = event.opt("off");
                Object failuresValue = event.opt("consecutive_failed_reads");
                if (!(epochValue instanceof Number) || !(revisionValue instanceof Number)
                        || !(knownValue instanceof Boolean) || !(offValue instanceof Boolean)
                        || !(failuresValue instanceof Number)) {
                    platformEvent("camera_runtime_platform_event_error", "stage",
                            "invalid_camera_power_state", "reason", "required field missing");
                    return;
                }
                long sourceEpoch = ((Number) epochValue).longValue();
                long revision = ((Number) revisionValue).longValue();
                boolean known = (Boolean) knownValue;
                boolean off = (Boolean) offValue;
                int failures = ((Number) failuresValue).intValue();
                if (sourceEpoch < 0 || revision < 0 || failures < 0 || failures > 5
                        || off && !known || known && failures == 5) {
                    platformEvent("camera_runtime_platform_event_error", "stage",
                            "invalid_camera_power_state", "reason", "field out of range");
                    return;
                }
                if (sourceEpoch < lastVehiclePowerSourceEpoch
                        || sourceEpoch == lastVehiclePowerSourceEpoch
                        && revision < lastVehiclePowerRevision) return;
                if (sourceEpoch == lastVehiclePowerSourceEpoch
                        && revision == lastVehiclePowerRevision
                        && (known != lastVehiclePowerKnown || off != lastVehiclePowerOff
                        || failures != lastVehiclePowerFailureCount)) {
                    platformEvent("camera_runtime_platform_event_error", "stage",
                            "invalid_camera_power_state", "reason",
                            "decision changed without a new revision");
                    return;
                }
                boolean wasOff = lastVehiclePowerKnown && lastVehiclePowerOff;
                lastVehiclePowerSourceEpoch = sourceEpoch;
                lastVehiclePowerRevision = revision;
                lastVehiclePowerKnown = known;
                lastVehiclePowerOff = off;
                lastVehiclePowerFailureCount = failures;
                if (vehiclePowerListener != null) vehiclePowerListener.accept(known, off);
                nativePanorama.power(!(known && off));
                if (wasOff != (known && off)) updateObservers(false, false);
            } else if ("reverse_camera_start".equals(kind) || "reverse_camera_stopped".equals(kind)
                    || "reverse_camera_state".equals(kind)) {
                DeveloperMailbox.reverseEvent(kind, new JSONObject(line).getInt("request_id"));
            } else if ("reverse_native_direction".equals(kind)) {
                nativePanorama.accept(new JSONObject(line));
            }
        } catch (org.json.JSONException | IllegalArgumentException failure) {
            platformEvent("camera_runtime_platform_event_error", "stage", "parse_helper_event",
                    "error", failure.toString());
        }
    }

    private synchronized void platformCommand(int operation, int value, String source) {
        if (!detached && shell != null) command(operation, false, source, null, value);
    }

    private void platformEvent(String kind, Object... fields) {
        try {
            org.json.JSONObject event = new org.json.JSONObject().put("kind", kind)
                    .put("source", "app_platform").put("t_ms", android.os.SystemClock.elapsedRealtime());
            for (int i = 0; i + 1 < fields.length; i += 2)
                event.put(String.valueOf(fields[i]), fields[i + 1]);
            deliverEvent(event.toString());
        } catch (org.json.JSONException error) { throw new IllegalArgumentException(error); }
    }

    synchronized void shutdown() {
        recoveryChanged = null;
        nativePanorama.close();
        // The existing global helper shutdown resolves unattached hosts as well.
        // Never initialize camera sources merely to shut the application down.
        if (shell != null) command(CameraRuntimeHost.STOP, false, "", null);
        disconnect();
        attemptedShell = null;
        terminalInitialization = false;
        reconcilePackage = true;
    }

    synchronized void detach() {
        detached = true;
        recoveryChanged = null;
        if (sceneClient == this) sceneClient = null;
        nativePanorama.close();
        vehiclePowerListener = null;
        settings.unregisterOnSharedPreferenceChangeListener(preferenceListener);
        handler.removeCallbacks(preferenceSync);
        if (pano != null) { pano.stopForTeardown(); pano = null; }
        if (platformRegistered) {
            context.unregisterReceiver(platformReceiver);
            platformRegistered = false;
        }
        if (dashboardRegistered) {
            context.unregisterReceiver(dashboardReceiver);
            dashboardRegistered = false;
        }
        if (packageRegistered) {
            try { context.unregisterReceiver(packageReceiver); }
            catch (RuntimeException error) { failure("camera_package_receiver_cleanup_failed", error); }
            packageRegistered = false;
        }
        if (shell != null) command(CameraRuntimeHost.DETACH, false, "", null);
        disconnect();
    }

    private Bundle command(int operation, boolean flag, String scope, Bundle bundle) {
        return command(operation, flag, scope, bundle, 0);
    }

    void flushDiagnostics(Runnable completion) {
        IBinder target = shell;
        if (target == null) { handler.post(completion); return; }
        java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable timeout = () -> {
            if (!finished.compareAndSet(false, true)) return;
            events.accept(new DiagnosticEvent("camera_client", "diagnostic_flush_timeout", "deadline_ms", 5000).line());
            completion.run();
        };
        handler.postDelayed(timeout, 5000);
        Runnable complete = () -> { if (finished.compareAndSet(false, true)) { handler.removeCallbacks(timeout); completion.run(); } };
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeInt(CameraRuntimeHost.FLUSH_DIAGNOSTICS);
            data.writeStrongBinder(callback);
            new android.os.ResultReceiver(handler) {
                @Override protected void onReceiveResult(int code, Bundle result) { complete.run(); }
            }.writeToParcel(data, 0);
            if (!target.transact(TurnSignalShellProtocol.TX_CAMERA_RUNTIME, data, reply, 0))
                throw new IllegalStateException("camera diagnostic flush unsupported");
            reply.readException();
        } catch (Exception error) {
            deliverEvent(new DiagnosticEvent("camera_client", "diagnostic_flush_failed", "error",
                    com.byd.extend.remote.CameraViewingDiagnostics.describe(error)).line());
            handler.post(complete);
        } finally { data.recycle(); reply.recycle(); }
    }

    private Bundle command(int operation, boolean flag, String scope, Bundle bundle, int platformValue) {
        IBinder target = shell;
        if (target == null) return null;
        Attachment owner = callback;
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
            data.writeInt(operation);
            data.writeStrongBinder(callback);
            if (operation == CameraRuntimeHost.SETTINGS || operation == CameraRuntimeHost.ACK_SETTINGS
                    || operation == CameraRuntimeHost.NATIVE_DIRECTION_ACK || operation == CameraRuntimeHost.SR_PREVIEW)
                data.writeBundle(bundle);
            if (operation == CameraRuntimeHost.SETTINGS || operation == CameraRuntimeHost.VISIBILITY
                    || operation == CameraRuntimeHost.PREVIEW || operation == CameraRuntimeHost.DISTANCE_PREVIEW
                    || operation == CameraRuntimeHost.RECORDING_WIDGET_EDITOR
                    || operation == CameraRuntimeHost.TABLET_WIDGETS_HIDDEN
                    || operation == CameraRuntimeHost.MIRROR_BUTTON) data.writeInt(flag ? 1 : 0);
            if (operation == CameraRuntimeHost.PANO || operation == CameraRuntimeHost.POWER)
                data.writeInt(platformValue);
            if (operation == CameraRuntimeHost.SETTINGS || operation == CameraRuntimeHost.PANO)
                data.writeString(scope);
            if (!target.transact(TurnSignalShellProtocol.TX_CAMERA_RUNTIME, data, reply, 0))
                throw new IllegalStateException("camera runtime command unsupported");
            reply.readException();
            return operation == CameraRuntimeHost.SETTINGS || operation == CameraRuntimeHost.MIRROR_BUTTON
                    ? reply.readBundle(getClass().getClassLoader()) : Bundle.EMPTY;
        } catch (Exception error) {
            if (operation == CameraRuntimeHost.TABLET_WIDGETS_HIDDEN && owner != null
                    && owner == attachment() && target == shell && target.isBinderAlive()
                    && camera != null && camera.isBinderAlive()
                    && !(error instanceof android.os.DeadObjectException) && !(error instanceof SecurityException)) {
                commandFailure("camera_runtime_command_failed_" + operation, error);
                return null;
            }
            if (operation != CameraRuntimeHost.NATIVE_DIRECTION_ACK && operation != CameraRuntimeHost.SR_PREVIEW) {
                if (error instanceof SecurityException) terminalInitialization = true;
                disconnect();
            }
            failure("camera_runtime_command_failed_" + operation, error);
            return null;
        } finally { data.recycle(); reply.recycle(); }
    }

    private void failure(String kind, Exception error) {
        distanceFrames.control(DistanceWidgetUiFeed::disconnected);
        commandFailure(kind, error);
    }

    private void commandFailure(String kind, Exception error) {
        try { deliverEvent(new org.json.JSONObject().put("kind", kind)
                .put("error", com.byd.extend.remote.CameraViewingDiagnostics.describe(error)).toString()); }
        catch (org.json.JSONException ignored) { /* fixed String fields */ }
    }

    private void deliverEvent(String line) {
        // HelperBinder's camera entry holds its own lock before ours. Never call it back under ours.
        handler.post(() -> { if (!detached) events.accept(line); });
    }

    static java.util.Map<String, Object> changes(java.util.Map<String, ?> before,
            java.util.Map<String, ?> after) {
        java.util.Map<String, Object> delta = new java.util.HashMap<>();
        java.util.Set<String> keys = new java.util.HashSet<>(before.keySet());
        keys.addAll(after.keySet());
        keys.remove("service_heartbeat_ms");
        for (String key : keys) if (!java.util.Objects.equals(before.get(key), after.get(key)))
            delta.put(key, after.get(key));
        return delta;
    }

    synchronized boolean transactCamera(int code, Parcel data, Parcel reply, int flags)
            throws android.os.RemoteException {
        if (!connect()) {
            reply.writeException(new IllegalStateException("camera_runtime_unavailable: " + lastConnectFailure));
            return true;
        }
        return camera.transact(code, data, reply, flags);
    }

    static boolean isCameraTransaction(int code) {
        return code == CameraHelperMain.TX_OPEN || code == CameraHelperMain.TX_CLOSE
                || code == CameraHelperMain.TX_OPEN_STOCK_AVM || code == CameraHelperMain.TX_OPEN_DIRECT
                || code == CameraHelperMain.TX_OPEN_REVERSE_PREVIEW
                || code == CameraHelperMain.TX_OPEN_REVERSE_PREVIEW_TARGETED
                || code == CameraHelperMain.TX_OPEN_MOTION_PREVIEW
                || code == CameraHelperMain.TX_CLOSE_MOTION_PREVIEW
                || code == CameraHelperMain.TX_UPDATE_VISUALS
                || code == CameraHelperMain.TX_UPDATE_REVERSE_VISIBILITY;
    }
}
