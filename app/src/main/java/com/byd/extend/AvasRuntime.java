package com.byd.extend;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Isolated AVAS state, telemetry and one-player FIFO owned by the shell helper. */
final class AvasRuntime implements AutoCloseable {
    private final long cameraPowerSourceEpoch = SystemClock.elapsedRealtimeNanos();
    private static final File CACHE = new File("/data/local/tmp/bydextend_avas");
    static final File ENGINE_PACKS = new File(CACHE, "engine-packs");
    private static final File CONFIG = new File(CACHE, "config.json");
    private final Context context;
    private final int ownerUid;
    private final Consumer<JSONObject> eventSink;
    private final AvasPlaybackQueue queue;
    private final AvasEngineCueGate cueGate = new AvasEngineCueGate();
    private final AvasEventPolicy policy;
    private final AvasLockCycle lockCycle;
    private final AvasTelemetryController telemetryController;
    private final AvasEngineRuntime engine;
    private final ExecutorService playback = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "avas-playback"));
    private final ScheduledExecutorService telemetry = Executors.newSingleThreadScheduledExecutor(r ->
            new Thread(r, "avas-telemetry"));
    private final ExecutorService microphone = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "avas-microphone"));
    private volatile AvasConfig config = AvasConfig.empty();
    private volatile AvasAudioPlayer player;
    private boolean started;
    private volatile boolean closed;
    private volatile boolean motionTelemetryEnabled;
    private volatile boolean cameraTelemetryEnabled;
    private volatile int lastMotionPower = Integer.MIN_VALUE;
    private volatile int lastMotionLock = Integer.MIN_VALUE;
    private volatile long lastMotionPowerSentAt = Long.MIN_VALUE;
    private volatile long lastMotionLockSentAt = Long.MIN_VALUE;
    private boolean configOwned;
    private final Set<String> pendingPrune = new HashSet<>();
    private final Object engineInstallLock = new Object();
    private volatile String activeAssetId = "";
    private String auditionProfileId = "";
    private String auditionAssetId = "";
    private volatile String auditionSessionId = "";
    private volatile MicrophoneSession microphoneSession;

    AvasRuntime(Context context, int ownerUid, Consumer<JSONObject> eventSink,
            AvasLockCycle.Log cycleLog) {
        if (context == null) throw new IllegalArgumentException("context is null");
        if (ownerUid <= 0) throw new IllegalArgumentException("ownerUid is invalid");
        this.context = context;
        this.ownerUid = ownerUid;
        this.eventSink = eventSink;
        AvasPowerOffLatch powerOffLatch = new AvasPowerOffLatch(new File(CACHE, "power-off-latch.bin"), ownerUid);
        if (powerOffLatch.loadError() != null) event("avas_power_off_latch_error",
                "operation", "load", "error", powerOffLatch.loadError().toString());
        policy = new AvasEventPolicy(powerOffLatch);
        lockCycle = new AvasLockCycle(new File(CACHE, "lock-cycle.bin"), ownerUid, cycleLog);
        AvasEngineChoiceStore choiceStore = new AvasEngineChoiceStore(
                new File(CACHE, "engine-choice.json"), ownerUid);
        Boolean savedChoice = null;
        try { savedChoice = choiceStore.load(); }
        catch (Exception failure) {
            event("avas_engine_choice_error", "operation", "load", "error", failure.toString());
        }
        queue = new AvasPlaybackQueue(SystemClock::elapsedRealtime, Process.myPid());
        engine = new AvasEngineRuntime(context, () -> {
                    queue.stopAllAuditions();
                    return audioPlayer();
                },
                () -> {
                    MicrophoneSession session = microphoneSession;
                    return session != null && "active".equals(session.state);
                }, telemetry, this::emit, () -> {
                    if (!closed) telemetry.execute(this::reportStatus);
                }, cueGate, savedChoice, choice -> {
                    try {
                        ensureCache();
                        choiceStore.save(choice);
                    } catch (Exception failure) {
                        throw new IllegalStateException("engine choice persistence failed", failure);
                    }
                });
        AvasVehicleTelemetryTransport transport = new AvasVehicleTelemetryTransport(context);
        telemetryController = new AvasTelemetryController(SystemClock::elapsedRealtime,
                new AvasTelemetryController.Executor() {
                    @Override public void execute(Runnable task) { telemetry.execute(task); }
                    @Override public AvasTelemetryController.Cancellable schedule(
                            Runnable task, long delayMs) {
                        ScheduledFuture<?> future = telemetry.schedule(task, delayMs,
                                TimeUnit.MILLISECONDS);
                        return () -> future.cancel(false);
                    }
                }, transport, new AvasTelemetryController.Sink() {
                    @Override public boolean powerOnSuppressionEligible() {
                        return skipEligible(config, "power_on");
                    }
                    @Override public boolean powerOffSuppressionEligible() {
                        return skipEligible(config, "power_off");
                    }
                    @Override public boolean lockTriggeredPowerOff() {
                        return config.profile("power_off").onlyWhenLockingPoweredOff;
                    }
                    @Override public boolean powerOffPlaybackReady() {
                        AvasConfig.Profile profile = config.profile("power_off");
                        return profile.enabled && automaticReady(profile) != null;
                    }
                    @Override public void onProfile(String profile) { enqueueAutomatic(profile); }
                    @Override public void onPowerOffObserved() {
                        stopCurrentMicrophone("vehicle_power_off");
                    }
                    @Override public void onRawPower(int power, boolean baseline) {
                        AvasConfig current = config;
                        lockCycle.observe(power, current.profile("lock").oncePerPowerCycle
                                || current.profile("unlock").oncePerPowerCycle);
                        engine.onPower(power, baseline);
                        publishMotionTelemetry("power", power, baseline);
                    }
                    @Override public void onCameraPowerState(
                            CameraSourceDemand.PowerGate.Snapshot state, boolean baseline) {
                        publishCameraPowerState(state, baseline);
                    }
                    @Override public void onRawLock(int lock, boolean baseline) {
                        publishMotionTelemetry("lock", lock, baseline);
                    }
                    @Override public void onParkedLock() { lockCycle.parkedLock(); }
                    @Override public void onLockReplacedByPowerOff() {
                        consumePowerPriority("lock", "deferred_power_off");
                    }
                    @Override public void onSuppressed(String profile, String powerProfile,
                            long deltaMs) {
                        consumePowerPriority(profile, powerProfile);
                        event("avas_event_skipped", "profile", profile,
                                "power_profile", powerProfile, "observed_delta_ms", deltaMs,
                                "reason", "power_profile_concurrent_lock_unlock");
                    }
                    @Override public void log(String kind, Object... fields) { event(kind, fields); }
                }, policy);
    }

    synchronized void start() {
        if (closed || started) return;
        started = true;
        config = loadConfig();
        engine.configure(config.engine);
        // Recover a route left dirty by helper death even when no new sound is requested.
        try {
            player = new AvasAudioPlayer(context, this::emit, cueGate);
            player.setNavigationPriority(config.engine.navigationPriority);
        } catch (Exception failure) {
            // The dirty marker remains set; the existing next-play construction retries cleanup.
            event("avas_error", "stage", "recovery", "error", failure.toString());
        }
        playback.execute(this::playbackLoop);
        updateTelemetry();
        event("avas_runtime_started", "ownerUid", ownerUid);
        reportStatus();
    }

    boolean hasExteriorSession() {
        AvasAudioPlayer current = player;
        return !closed && current != null && current.hasExteriorSession();
    }

    void navigationVolumeChanged() {
        AvasAudioPlayer current = player;
        if (!closed && current != null) current.navigationVolumeChanged();
    }

    synchronized void configure(AvasConfig next) {
        if (closed) return;
        if (next == null) throw new IllegalArgumentException("AVAS config is null");
        String previous = config.toJson();
        Set<String> deleted = assetIds(config);
        deleted.removeAll(assetIds(next));
        lockCycle.configure(next);
        config = next;
        if (player != null) player.setNavigationPriority(next.engine.navigationPriority);
        engine.configure(next.engine);
        telemetryController.eligibilityChanged(skipEligible(next, "power_on"),
                skipEligible(next, "power_off"));
        if (!deleted.isEmpty()) {
            queue.removeAuditionsForAssets(deleted);
            pendingPrune.addAll(deleted);
            pruneDeletedAssets();
        }
        if (!previous.equals(next.toJson()) || !configOwned) {
            configOwned = persistConfig(next);
            Set<String> enabled = new HashSet<>();
            for (AvasConfig.Profile profile : next.profiles) {
                if (profile.enabled) enabled.add(profile.id);
            }
            queue.retainAutomaticProfiles(enabled);
            event("avas_configured", "automaticProfiles", enabled.size());
        }
        updateTelemetry();
        reportStatus();
    }

    synchronized void setMotionTelemetryEnabled(boolean enabled) {
        if (closed || !enabled && !motionTelemetryEnabled) return;
        motionTelemetryEnabled = enabled;
        lastMotionPower = lastMotionLock = Integer.MIN_VALUE;
        lastMotionPowerSentAt = lastMotionLockSentAt = Long.MIN_VALUE;
        event("motion_telemetry_demand", "enabled", enabled);
        if (!started) return;
        updateTelemetry(enabled);
    }

    synchronized void setCameraTelemetryEnabled(boolean enabled) {
        if (closed || !enabled && !cameraTelemetryEnabled) return;
        cameraTelemetryEnabled = enabled;
        lastMotionPower = Integer.MIN_VALUE;
        lastMotionPowerSentAt = Long.MIN_VALUE;
        if (!started) return;
        updateTelemetry(enabled);
    }

    String cameraPowerStateSnapshot() {
        return cameraPowerStateLine(telemetryController.cameraPowerStateSnapshot(), true);
    }

    static boolean enginePackReady(String id) {
        OptionalPackCatalog.Pack pack = OptionalPackCatalog.engine(id);
        try { return pack.bundled() || OptionalPackFiles.ready(ENGINE_PACKS, pack); }
        catch (java.io.UncheckedIOException failure) {
            DiagnosticLogPolicy.printEvent(new DiagnosticEvent("avas", "avas_engine_pack_error",
                    "pack", id, "operation", "read_receipt", "error", android.util.Log.getStackTraceString(failure)));
            return false;
        }
    }

    void installEnginePack(String id, ParcelFileDescriptor descriptor) throws IOException {
        try (InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
            OptionalPackCatalog.Pack pack = OptionalPackCatalog.engine(id);
            if (closed) throw new IOException("AVAS runtime is closed");
            synchronized (engineInstallLock) {
                ensureCache();
                if (!pack.bundled() && !enginePackReady(id))
                    OptionalPackFiles.install(ENGINE_PACKS, pack, input, () -> closed);
            }
            event("avas_engine_pack_installed", "pack", id, "uid", Process.myUid());
            // OEM/engine work runs under the helper identity, outside the incoming Binder call.
            telemetry.execute(() -> engine.packInstalled(id));
        } catch (IOException | RuntimeException failure) {
            event("avas_engine_pack_error", "pack", id, "operation", "install",
                    "error", android.util.Log.getStackTraceString(failure));
            throw failure;
        }
    }

    void installAsset(String assetId, ParcelFileDescriptor descriptor) throws IOException {
        if (!validAssetId(assetId)) {
            closeDescriptor(descriptor);
            throw new IOException("invalid AVAS asset id");
        }
        if (descriptor == null) throw new IOException("AVAS asset descriptor unavailable");
        synchronized (this) {
            if (closed) {
                closeDescriptor(descriptor);
                throw new IOException("AVAS runtime is closed");
            }
        }
        File temporary = null;
        File ready = assetFile(assetId);
        try (FileInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
            ensureCache();
            temporary = new File(CACHE, "." + assetId + "." + UUID.randomUUID() + ".tmp");
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                byte[] buffer = new byte[32 * 1024];
                int count;
                while ((count = input.read(buffer)) >= 0) {
                    if (count > 0) output.write(buffer, 0, count);
                }
                output.getFD().sync();
            }
            AvasWav.read(temporary);
            moveAtomic(temporary, ready);
            event("avas_asset_ready", "asset", assetId, "bytes", ready.length());
            reportStatus();
        } catch (IOException failure) {
            event("avas_asset_error", "asset", assetId, "error", failure.toString());
            throw failure;
        } catch (RuntimeException failure) {
            IOException wrapped = new IOException("AVAS asset publication failed", failure);
            event("avas_asset_error", "asset", assetId, "error", wrapped.toString());
            throw wrapped;
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary.toPath()); } catch (Exception ignored) {}
            }
        }
    }

    void startManual(String profileId) {
        if (closed) return;
        queue.stopAllAuditions();
        AvasConfig.Profile profile = config.profile(profileId);
        File selected = selectedReady(profile);
        if (selected == null) {
            event("avas_profile_skipped", "profile", profileId, "source", "manual",
                    "reason", "selected_asset_not_ready");
            reportStatus();
            return;
        }
        AvasPlaybackQueue.Request request = queue.enqueueExterior(profileId, true);
        if (request == null) {
            event("avas_profile_skipped", "profile", profileId, "source", "manual",
                    "reason", "already_queued_or_playing");
        } else {
            event(request, "avas_request_accepted", "accepted_t_ms", request.diagnostics.acceptedMs);
            event(request, "avas_queue_enqueued", "pending", queue.pendingCount());
        }
        reportStatus();
    }

    void stopManual(String profileId) {
        if (closed) return;
        config.profile(profileId);
        queue.stopManual(profileId);
        event("avas_manual_stopped", "profile", profileId, "pending", queue.pendingCount());
        reportStatus();
    }

    void startEngine() {
        if (closed) return;
        queue.stopAllAuditions();
        engine.startManual();
        reportStatus();
    }

    void stopEngine() {
        if (closed) return;
        engine.stopManual();
        reportStatus();
    }

    void toggleEngine() {
        if (closed) return;
        engine.toggleLive();
        reportStatus();
    }

    synchronized void startAudition(String profileId, String assetId, String sessionId) {
        if (closed) return;
        if (!validSessionId(sessionId)) {
            auditionError(profileId, assetId, sessionId, "invalid audition session id");
            reportStatus();
            return;
        }
        MicrophoneSession microphone = microphoneSession;
        if (microphone != null && !microphone.terminal() || engine.exteriorActive()) {
            auditionError(profileId, assetId, sessionId,
                    "exterior audio is active");
            reportStatus();
            return;
        }
        AvasConfig.Profile profile;
        try {
            profile = config.profile(profileId);
        } catch (Exception failure) {
            auditionError(profileId, assetId, sessionId, failure.toString());
            reportStatus();
            return;
        }
        if (!profileContains(profile, assetId)) {
            auditionError(profileId, assetId, sessionId, "asset is not in AVAS profile");
            reportStatus();
            return;
        }
        File file = assetFile(assetId);
        if (!file.isFile()) {
            auditionError(profileId, assetId, sessionId, "AVAS asset is not ready");
            reportStatus();
            return;
        }
        auditionProfileId = profileId;
        auditionAssetId = assetId;
        auditionSessionId = sessionId;
        AvasPlaybackQueue.Request request = queue.enqueueAudition(profileId, assetId, sessionId);
        if (request == null) {
            auditionError(profileId, assetId, sessionId, "exterior playback is busy");
        } else {
            event(request, "avas_request_accepted", "accepted_t_ms", request.diagnostics.acceptedMs);
            event(request, "avas_queue_enqueued", "asset", assetId, "session", sessionId,
                    "pending", queue.pendingCount());
        }
        reportStatus();
    }

    void stopAudition(String sessionId) {
        if (closed) return;
        if (!validSessionId(sessionId)) {
            auditionError("", "", sessionId, "invalid audition session id");
            return;
        }
        queue.stopAudition(sessionId);
        event("avas_audition_stopped", "session_id", sessionId);
        reportStatus();
    }

    void stopAllAuditions() {
        if (closed) return;
        queue.stopAllAuditions();
        event("avas_auditions_stopped");
        reportStatus();
    }

    synchronized void startMicrophone(String sessionId, ParcelFileDescriptor pcm,
            int format, int volume) throws IOException {
        if (!validSessionId(sessionId)
                || !TurnSignalShellProtocol.isAvasMicrophoneFormatAllowed(format)
                || !TurnSignalShellProtocol.isAvasMicrophoneVolumeAllowed(volume)) {
            closeDescriptor(pcm);
            throw new IllegalArgumentException("invalid AVAS microphone request");
        }
        if (pcm == null) throw new IOException("AVAS microphone pipe unavailable");
        MicrophoneSession current = microphoneSession;
        if (closed || current != null && !current.terminal()) {
            closeDescriptor(pcm);
            throw new IllegalStateException(closed ? "AVAS runtime is closed"
                    : "AVAS microphone session already active");
        }
        MicrophoneSession next = new MicrophoneSession(sessionId, pcm, format, volume);
        microphoneSession = next;
        microphoneStatus(next, "starting", "");
        updateTelemetry();
        reportStatus();
        try {
            microphone.execute(() -> runMicrophone(next));
        } catch (RuntimeException failure) {
            closeDescriptor(pcm);
            next.state = "error";
            microphoneStatus(next, "error", failure.toString());
            updateTelemetry();
            reportStatus();
            throw new IllegalStateException("AVAS microphone could not start", failure);
        }
    }

    void stopMicrophone(String sessionId, String reason) {
        if (!validSessionId(sessionId)) return;
        MicrophoneSession current = microphoneSession;
        if (current == null || !current.id.equals(sessionId)) return;
        stopMicrophone(current, reason);
    }

    void stopCurrentMicrophone(String reason) {
        MicrophoneSession current = microphoneSession;
        if (current != null) stopMicrophone(current, reason);
    }

    void setMicrophoneVolume(String sessionId, int volume) throws Exception {
        if (!validSessionId(sessionId)
                || !TurnSignalShellProtocol.isAvasMicrophoneVolumeAllowed(volume)) {
            throw new IllegalArgumentException("invalid AVAS microphone volume");
        }
        MicrophoneSession current = microphoneSession;
        if (current == null || !current.id.equals(sessionId) || current.terminal()) return;
        current.volume = volume;
        AvasAudioPlayer output = player;
        if (output != null) output.setMicrophoneVolume(sessionId, volume);
        microphoneStatus(current, current.state, "");
        reportStatus();
    }

    String microphoneSessionId() {
        MicrophoneSession current = microphoneSession;
        return current == null || current.terminal() ? "" : current.id;
    }

    private void stopMicrophone(MicrophoneSession session, String reason) {
        synchronized (session) {
            if (session.terminal() || session.stopRequested) return;
            session.stopRequested = true;
            session.state = "stopping";
        }
        microphoneStatus(session, "stopping", reason);
        AvasAudioPlayer output = player;
        if (output != null) output.stopMicrophone(session.id);
        closeDescriptor(session.pcm);
        updateTelemetry();
        reportStatus();
    }

    private void runMicrophone(MicrophoneSession session) {
        String failure = "";
        try {
            AvasAudioPlayer output = audioPlayer();
            AvasAudioPlayer microphonePlayer = output;
            microphonePlayer.playMicrophone(session.id, session.pcm, session.format,
                    session::stopped, () -> session.volume,
                    () -> setMicrophoneActive(session));
        } catch (Exception error) {
            if (!session.stopped()) failure = error.toString();
        } finally {
            closeDescriptor(session.pcm);
            String terminalState = failure.isEmpty() ? "stopped" : "error";
            synchronized (session) {
                session.state = terminalState;
                session.stopRequested = true;
            }
            if (failure.isEmpty()) microphoneStatus(session, "stopped", "");
            else microphoneStatus(session, "error", failure);
            updateTelemetry();
            reportStatus();
        }
    }

    /** Event and microphone workers must share the route-owning player instance. */
    private synchronized AvasAudioPlayer audioPlayer() throws Exception {
        if (closed) throw new IllegalStateException("AVAS runtime is closed");
        AvasAudioPlayer current = player;
        if (current == null) {
            current = new AvasAudioPlayer(context, this::emit, cueGate);
            current.setNavigationPriority(config.engine.navigationPriority);
            player = current;
        }
        return current;
    }

    private void setMicrophoneActive(MicrophoneSession session) {
        synchronized (session) {
            if (session.stopRequested || microphoneSession != session) return;
            session.state = "active";
        }
        microphoneStatus(session, "active", "");
        reportStatus();
    }

    private void microphoneStatus(MicrophoneSession session, String state, String error) {
        try {
            JSONObject event = new JSONObject().put("kind", "avas_microphone_status")
                    .put("session_id", session.id).put("state", state)
                    .put("format", session.format).put("volume", session.volume);
            if (error != null && !error.isEmpty()) event.put("error", error);
            emit(event);
        } catch (Exception ignored) {
        }
    }

    private static final class MicrophoneSession {
        final String id;
        final ParcelFileDescriptor pcm;
        final int format;
        volatile int volume;
        volatile String state = "starting";
        volatile boolean stopRequested;

        MicrophoneSession(String id, ParcelFileDescriptor pcm, int format, int volume) {
            this.id = id;
            this.pcm = pcm;
            this.format = format;
            this.volume = volume;
        }

        boolean stopped() { return stopRequested; }
        boolean terminal() { return "stopped".equals(state) || "error".equals(state); }
    }

    /** Lock-free helper-death snapshot; callers stop only this captured session. */
    String auditionSessionId() { return auditionSessionId; }

    void reportStatus() {
        if (closed) return;
        try {
            JSONObject profiles = new JSONObject();
            for (String id : AvasConfig.PROFILE_IDS) profiles.put(id, queue.state(id));
            String profile;
            String asset;
            String session;
            synchronized (this) {
                profile = auditionProfileId;
                asset = auditionAssetId;
                session = auditionSessionId;
            }
            JSONObject audition = new JSONObject().put("profileId", profile)
                    .put("assetId", asset).put("sessionId", session)
                    .put("state", queue.auditionState(session));
            MicrophoneSession microphone = microphoneSession;
            JSONObject microphoneStatus = microphone == null ? new JSONObject()
                    : new JSONObject().put("session_id", microphone.id)
                            .put("state", microphone.state).put("format", microphone.format)
                            .put("volume", microphone.volume);
            emit(new JSONObject().put("kind", "avas_status").put("profiles", profiles)
                    .put("audition", audition).put("microphone", microphoneStatus)
                    .put("engine", engine.status()));
        } catch (Exception ignored) {
        }
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            queue.close();
        }
        telemetryController.close();
        engine.close();
        telemetry.shutdownNow();
        boolean interrupted = false;
        stopCurrentMicrophone("helper_shutdown");
        microphone.shutdown();
        while (!microphone.isTerminated()) {
            try {
                if (microphone.awaitTermination(1, TimeUnit.SECONDS)) break;
            } catch (InterruptedException ignored) {
                interrupted = true;
                stopCurrentMicrophone("helper_shutdown");
            }
        }
        AvasAudioPlayer current = player;
        if (current != null) current.stop();
        playback.shutdown();
        while (true) {
            try {
                if (playback.awaitTermination(1, TimeUnit.SECONDS)) break;
            } catch (InterruptedException ignored) {
                interrupted = true;
                if (current != null) current.stop();
            }
        }
        lockCycle.flush();
        // A dequeued request may have created the player after the pre-join stop snapshot.
        current = player;
        player = null;
        if (current != null) current.close();
        if (interrupted) Thread.currentThread().interrupt();
        event("avas_runtime_closed");
    }

    private void playbackLoop() {
        AvasPlaybackQueue.Request request = null;
        while (true) {
            try {
                if (request == null) request = queue.take();
            } catch (InterruptedException ignored) {
                if (closed) return;
                continue;
            }
            if (request == null) return;
            AvasPlaybackQueue.Request next = null;
            try {
                event(request, "avas_queue_dequeued", "pending", queue.pendingCount(),
                        "dequeued_t_ms", SystemClock.elapsedRealtime());
                play(request);
            } finally {
                queue.finish(request);
                if (player != null && player.holdingEventRoute(request.diagnostics)
                        && !cueGate.active() && !request.cancelled.get()) next = queue.takeNextExterior(config);
                if (next == null && player != null) {
                    try { player.finishEventRoute(); }
                    catch (Exception failure) {
                        event(request, "avas_play_error", "stage", "release_event_route",
                                "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure));
                    }
                }
                event(request, "avas_request_cleanup", "cancelled", request.cancelled.get(),
                        "cleanup_t_ms", SystemClock.elapsedRealtime());
                reportStatus();
            }
            request = next;
        }
    }

    private void play(AvasPlaybackQueue.Request request) {
        AvasConfig.Profile profile = config.profile(request.profile);
        if (request.cancelled.get()) {
            event(request, "avas_play_cancel", "cancelled", true,
                    "finish_t_ms", SystemClock.elapsedRealtime(), "phase", "before_prepare");
            return;
        }
        File file = request.audition() ? assetFile(request.asset)
                : request.manual ? selectedReady(profile) : automaticReady(profile);
        if (file == null) {
            event(request, "avas_profile_skipped", "reason", "asset_not_ready");
            return;
        }
        setActiveAsset(assetId(file));
        if (!file.isFile()) {
            if (request.audition()) {
                auditionError(request.profile, request.asset, request.session,
                        "AVAS asset is not ready");
            }
            clearActiveAsset(assetId(file));
            return;
        }
        try {
            if (player != null && (profile.internalSpeaker || cueGate.active())) player.finishEventRoute();
            cueGate.awaitEventStart(() -> closed || request.cancelled.get());
            if (closed || request.cancelled.get()) return;
            AvasAudioPlayer output = audioPlayer();
            AvasPlaybackPlan.Output destination = AvasPlaybackPlan.output(profile, request.audition());
            event(request, "avas_play_start", "asset", assetId(file),
                    "gain", profile.volume, "output", destination.name());
            reportStatus();
            if (destination == AvasPlaybackPlan.Output.NAVIGATION) {
                output.playNavigation(file, profile.volume, request.cancelled::get,
                        request.diagnostics,
                        () -> config.profile(request.profile).volume);
            } else if (destination == AvasPlaybackPlan.Output.INTERIOR_MEDIA) {
                output.playInterior(file, profile.volume, request.cancelled::get,
                        request.diagnostics, request.reservation,
                        () -> config.profile(request.profile).volume);
            } else {
                output.play(file, profile.volume, request.cancelled::get,
                        request.diagnostics, request.kind, request.reservation,
                        () -> config.profile(request.profile).volume,
                        () -> !cueGate.active() && queue.nextUsesExterior(config));
            }
            if (request.cancelled.get()) {
                event(request, "avas_play_cancel", "asset", assetId(file), "cancelled", true,
                        "finish_t_ms", SystemClock.elapsedRealtime());
            }
            event(request, "avas_play_finish", "asset", assetId(file),
                    "cancelled", request.cancelled.get(),
                    "finish_t_ms", SystemClock.elapsedRealtime());
        } catch (Exception failure) {
            event(request, "avas_play_error", "asset", assetId(file),
                    "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure),
                    "error_t_ms", SystemClock.elapsedRealtime());
            if (request.audition()) {
                auditionError(request.profile, request.asset, request.session, failure.toString());
            } else if (request.manual) {
                event("avas_error", "stage", "manual_playback", "profile_id", request.profile,
                        "asset_id", assetId(file), "error", failure instanceof AvasExteriorRoute.Rejected
                                && ((AvasExteriorRoute.Rejected) failure).status == AvasExteriorRoute.UNAVAILABLE
                                ? "exterior_unavailable" : failure.toString());
            }
        } finally {
            clearActiveAsset(assetId(file));
        }
    }

    private void updateTelemetry() { updateTelemetry(false); }

    private synchronized void updateTelemetry(boolean refresh) {
        if (!started || closed) return;
        boolean enabled = motionTelemetryEnabled || config.engine.enabled;
        for (AvasConfig.Profile profile : config.profiles) enabled |= profile.enabled;
        MicrophoneSession microphone = microphoneSession;
        enabled |= microphone != null && !microphone.terminal();
        if (enabled || cameraTelemetryEnabled) telemetryController.activate(!enabled, refresh);
        else telemetryController.deactivate();
    }

    private void publishMotionTelemetry(String signal, int value, boolean baseline) {
        if (!motionTelemetryEnabled && !(cameraTelemetryEnabled && "power".equals(signal))) return;
        long now = SystemClock.elapsedRealtime();
        boolean resync;
        if ("power".equals(signal)) {
            resync = baseline || elapsedSince(lastMotionPowerSentAt, now)
                    >= AvasTelemetryController.RECONCILE_MS;
            if (value == lastMotionPower && !resync) return;
            lastMotionPower = value;
            lastMotionPowerSentAt = now;
        } else {
            resync = baseline || elapsedSince(lastMotionLockSentAt, now)
                    >= AvasTelemetryController.RECONCILE_MS;
            if (value == lastMotionLock && !resync) return;
            lastMotionLock = value;
            lastMotionLockSentAt = now;
        }
        try {
            emit(new JSONObject().put("kind", "motion_vehicle_state")
                    .put("signal", signal).put("value", value).put("baseline", resync));
        } catch (Exception ignored) {
        }
    }

    private void publishCameraPowerState(
            CameraSourceDemand.PowerGate.Snapshot state, boolean baseline) {
        if (!cameraTelemetryEnabled) return;
        emit(cameraPowerStateEvent(state, baseline));
    }

    private String cameraPowerStateLine(
            CameraSourceDemand.PowerGate.Snapshot state, boolean baseline) {
        return cameraPowerStateEvent(state, baseline).toString();
    }

    private JSONObject cameraPowerStateEvent(
            CameraSourceDemand.PowerGate.Snapshot state, boolean baseline) {
        try {
            return new JSONObject().put("kind", "camera_vehicle_power_state")
                    .put("known", state.known).put("off", state.off)
                    .put("consecutive_failed_reads", state.consecutiveFailedReads)
                    .put("source_epoch", cameraPowerSourceEpoch)
                    .put("revision", state.revision)
                    .put("baseline", baseline).put("source", "avas_runtime")
                    .put("t_ms", SystemClock.elapsedRealtime());
        } catch (Exception failure) {
            throw new IllegalStateException("camera Power state serialization failed", failure);
        }
    }

    private static long elapsedSince(long previous, long now) {
        return previous == Long.MIN_VALUE || now < previous ? Long.MAX_VALUE : now - previous;
    }

    private synchronized void consumePowerPriority(String id, String reason) {
        AvasConfig.Profile profile = config.profile(id);
        if (profile.enabled && profile.oncePerPowerCycle) {
            lockCycle.powerPriority(profile, automaticReady(profile) != null, reason);
        }
    }

    private synchronized void enqueueAutomatic(String profileId) {
        AvasConfig.Profile profile = config.profile(profileId);
        if (!profile.enabled || automaticReady(profile) == null) {
            event("avas_event_skipped", "profile", profileId, "reason", "disabled_or_not_ready");
            return;
        }
        AvasPlaybackQueue.Request request = queue.enqueueAutomatic(profile, lockCycle);
        if (request != null) {
            event(request, "avas_event_accepted", "accepted_t_ms", request.diagnostics.acceptedMs);
            event(request, "avas_request_accepted", "accepted_t_ms", request.diagnostics.acceptedMs);
            event(request, "avas_queue_enqueued", "pending", queue.pendingCount());
            reportStatus();
        }
    }

    private boolean skipEligible(AvasConfig value, String profileId) {
        AvasConfig.Profile profile = value.profile(profileId);
        return profile.skipConcurrentLockUnlock && profile.enabled
                && automaticReady(profile) != null;
    }

    private File selectedReady(AvasConfig.Profile profile) {
        if (profile.selectedAssetId.isEmpty()) return null;
        File file = assetFile(profile.selectedAssetId);
        return file.isFile() ? file : null;
    }

    private File automaticReady(AvasConfig.Profile profile) {
        if (!profile.random) return selectedReady(profile);
        List<File> ready = new ArrayList<>();
        for (AvasConfig.Asset asset : profile.assets) {
            if (AvasBuiltinSounds.isBuiltinAsset(asset.id)) continue;
            File file = assetFile(asset.id);
            if (file.isFile()) ready.add(file);
        }
        if (ready.isEmpty()) return null;
        return ready.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(ready.size()));
    }

    private AvasConfig loadConfig() {
        if (!CONFIG.isFile()) return AvasConfig.empty();
        try {
            JSONObject root = new JSONObject(new String(
                    Files.readAllBytes(CONFIG.toPath()), StandardCharsets.UTF_8));
            int storedUid = root.getInt("ownerUid");
            if (storedUid != ownerUid) {
                event("avas_config_rejected", "storedOwnerUid", storedUid, "ownerUid", ownerUid);
                return AvasConfig.empty();
            }
            AvasConfig loaded = AvasConfig.parse(root.getJSONObject("config").toString());
            configOwned = true;
            return loaded;
        } catch (Exception failure) {
            event("avas_config_error", "operation", "load", "error", failure.toString());
            return AvasConfig.empty();
        }
    }

    private boolean persistConfig(AvasConfig value) {
        File temporary = null;
        try {
            ensureCache();
            temporary = new File(CACHE, ".config." + UUID.randomUUID() + ".tmp");
            JSONObject root = new JSONObject().put("ownerUid", ownerUid)
                    .put("config", new JSONObject(value.toJson()));
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(root.toString().getBytes(StandardCharsets.UTF_8));
                output.getFD().sync();
            }
            moveAtomic(temporary, CONFIG);
            return true;
        } catch (Exception failure) {
            event("avas_config_error", "operation", "save", "error", android.util.Log.getStackTraceString(failure));
            return false;
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary.toPath()); } catch (IOException ignored) {}
            }
        }
    }

    private static void ensureCache() throws IOException {
        if (!CACHE.isDirectory() && !CACHE.mkdirs()) throw new IOException("AVAS cache unavailable");
        try {
            Os.chmod(CACHE.getAbsolutePath(), 0700);
        } catch (ErrnoException failure) {
            throw new IOException("AVAS cache permissions unavailable", failure);
        }
    }

    private static void moveAtomic(File source, File target) throws IOException {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException failure) {
            throw new IOException("atomic AVAS publication unavailable", failure);
        }
    }

    private static boolean validAssetId(String assetId) {
        return assetId != null && assetId.matches("[0-9a-f]{32}");
    }

    private static File assetFile(String assetId) {
        if (!validAssetId(assetId)) throw new IllegalArgumentException("invalid AVAS asset id");
        return new File(CACHE, assetId + ".wav");
    }

    private static String assetId(File file) {
        String name = file.getName();
        return name.substring(0, name.length() - 4);
    }

    private static boolean profileContains(AvasConfig.Profile profile, String assetId) {
        if (!validAssetId(assetId)) return false;
        for (AvasConfig.Asset asset : profile.assets) if (asset.id.equals(assetId)) return true;
        return false;
    }

    private static boolean validSessionId(String sessionId) {
        return sessionId != null && sessionId.matches("[0-9a-f]{32}");
    }

    private static String safe(String value) { return value == null ? "" : value; }

    private static Set<String> assetIds(AvasConfig value) {
        Set<String> ids = new HashSet<>();
        for (AvasConfig.Profile profile : value.profiles) {
            for (AvasConfig.Asset asset : profile.assets) ids.add(asset.id);
        }
        return ids;
    }

    private synchronized void setActiveAsset(String assetId) { activeAssetId = assetId; }

    private synchronized void clearActiveAsset(String assetId) {
        if (activeAssetId.equals(assetId)) activeAssetId = "";
        pruneDeletedAssets();
    }

    private void pruneDeletedAssets() {
        pendingPrune.removeIf(assetId -> {
            if (assetId.equals(activeAssetId)) return false;
            try {
                return Files.deleteIfExists(assetFile(assetId).toPath())
                        || !assetFile(assetId).exists();
            } catch (Exception failure) {
                event("avas_asset_error", "asset", assetId, "operation", "prune",
                        "error", failure.toString());
                return false;
            }
        });
    }

    private void auditionError(String profileId, String assetId, String sessionId, String error) {
        event("avas_error", "stage", "audition", "profile_id", safe(profileId),
                "asset_id", safe(assetId), "session_id", safe(sessionId), "error", error);
    }

    private void event(String kind, Object... fields) {
        if (!DiagnosticLogPolicy.shouldProduce(kind)) return;
        try {
            JSONObject event = new JSONObject().put("kind", kind);
            for (int index = 0; index + 1 < fields.length; index += 2) {
                event.put(String.valueOf(fields[index]), fields[index + 1]);
            }
            emit(event);
        } catch (Exception ignored) {
        }
    }

    private void event(AvasPlaybackQueue.Request request, String kind, Object... fields) {
        if (!DiagnosticLogPolicy.shouldProduce(kind)) return;
        if (request == null) {
            event(kind, fields);
            return;
        }
        AvasAudioDiagnostics.Context context = request.diagnostics;
        Object[] correlated = new Object[fields.length + 12];
        Object[] identity = {"request", context.requestId, "profile", context.profile,
                "source", context.source, "helper_pid", context.helperPid,
                "accepted_t_ms", context.acceptedMs, "enqueued_t_ms", context.enqueuedMs};
        System.arraycopy(identity, 0, correlated, 0, identity.length);
        System.arraycopy(fields, 0, correlated, identity.length, fields.length);
        event(kind, correlated);
    }

    private void emit(JSONObject event) {
        if (eventSink == null) return;
        try {
            if (!event.has("source")) event.put("source", "shell_helper");
            if (!event.has("wall_time")) event.put("wall_time", new SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(new Date()));
            if (!event.has("t_ms")) event.put("t_ms", SystemClock.elapsedRealtime());
            eventSink.accept(event);
        } catch (Throwable ignored) {}
    }

    private static void closeDescriptor(ParcelFileDescriptor descriptor) {
        if (descriptor == null) return;
        try { descriptor.close(); } catch (IOException ignored) {}
    }

}
