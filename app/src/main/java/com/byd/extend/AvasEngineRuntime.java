package com.byd.extend;

import android.content.Context;
import android.os.SystemClock;
import org.json.JSONObject;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Continuous engine lane; four event sounds retain their independent sequential queue. */
final class AvasEngineRuntime implements AutoCloseable {
    private final Context context;
    private final Callable<AvasAudioPlayer> player;
    private final BooleanSupplier microphoneActive;
    private final Runnable changed;
    private final Consumer<JSONObject> events;
    private final AvasEngineCueGate cueGate;
    private final AvasEngineTelemetry telemetry;
    private final AvasEngineReadyMonitor readiness;
    private final AvasEngineSessionPolicy policy;
    private final Consumer<Boolean> saveChoice;
    private Boolean savedChoice;
    private final ExecutorService render = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "avas-engine-pcm"));
    private volatile AvasConfig.Engine config = AvasConfig.Engine.defaults();
    private boolean configured;
    private volatile Session current;
    private volatile boolean closed;
    private String state = "stopped";
    private String error = "";
    private int lastLoggedPower = AvasEngineSessionPolicy.POWER_INVALID;
    private boolean loggedPower;

    AvasEngineRuntime(Context context, Callable<AvasAudioPlayer> player,
            BooleanSupplier microphoneActive, ScheduledExecutorService executor,
            Consumer<JSONObject> events, Runnable changed, AvasEngineCueGate cueGate) {
        this(context, player, microphoneActive, executor, events, changed, cueGate, null, value -> {});
    }

    AvasEngineRuntime(Context context, Callable<AvasAudioPlayer> player,
            BooleanSupplier microphoneActive, ScheduledExecutorService executor,
            Consumer<JSONObject> events, Runnable changed, AvasEngineCueGate cueGate,
            Boolean savedChoice, Consumer<Boolean> saveChoice) {
        this.context = context;
        this.player = player;
        this.microphoneActive = microphoneActive;
        this.changed = changed;
        this.events = events;
        this.cueGate = cueGate;
        this.savedChoice = savedChoice;
        this.saveChoice = saveChoice;
        policy = new AvasEngineSessionPolicy(savedChoice);
        telemetry = new AvasEngineTelemetry(context, executor, events, this::onGear);
        readiness = new AvasEngineReadyMonitor(context, executor, this::onReady, events);
    }

    static boolean sameEngineConfig(AvasConfig.Engine a, AvasConfig.Engine b) {
        return a.enabled == b.enabled && a.packId.equals(b.packId)
                && a.exteriorEnabled == b.exteriorEnabled && a.interiorEnabled == b.interiorEnabled
                && a.exteriorVolume == b.exteriorVolume && a.interiorVolume == b.interiorVolume
                && a.navigationPriority == b.navigationPriority && a.buttonOnly == b.buttonOnly
                && a.soundInPark == b.soundInPark;
    }

    synchronized void configure(AvasConfig.Engine next) {
        if (closed) return;
        AvasConfig.Engine previous = config;
        if (configured && sameEngineConfig(previous, next)) return;
        configured = true;
        // An idle OK/button-only mode has no selector subscription; require a fresh read.
        if (current == null && (previous.soundInPark || previous.buttonOnly)) policy.clearGear();
        config = next;
        readiness.setEnabled(next.enabled && hasOutput(next));
        AvasEngineSessionPolicy.Action action = policy.configure(next.enabled, hasOutput(next),
                next.buttonOnly, next.soundInPark);
        telemetry.setGearEnabled(next.enabled && hasOutput(next) && policy.gearAutomatic());
        persistChoice();
        if (action != AvasEngineSessionPolicy.Action.NONE || previous.soundInPark != next.soundInPark) {
            logPolicy("configure", policy.rawPower(), false, action);
        }
        if (!next.enabled || !hasOutput(next)) {
            if (current != null) current.cancelled = true;
            setState(current == null ? "stopped" : "stopping", "");
            return;
        }
        boolean reroute = !previous.packId.equals(next.packId)
                || previous.exteriorEnabled != next.exteriorEnabled
                || previous.interiorEnabled != next.interiorEnabled;
        if (action == AvasEngineSessionPolicy.Action.NONE && reroute && current != null
                && !current.tail && next.enabled && hasOutput(next)) {
            start(!previous.packId.equals(next.packId));
        } else if (action == AvasEngineSessionPolicy.Action.NONE && reroute && current == null
                && policy.desiredActive()) start(false);
        else apply(action);
    }

    synchronized void onPower(int value, boolean baseline) {
        if (closed) return;
        telemetry.onPower(value);
        AvasEngineSessionPolicy.Action action = policy.observePower(value, baseline);
        readiness.onPower(value);
        if (!loggedPower || value != lastLoggedPower || action != AvasEngineSessionPolicy.Action.NONE) {
            logPolicy("power", value, baseline, action);
            lastLoggedPower = value;
            loggedPower = true;
        }
        apply(action, "power_off");
    }

    private synchronized void onGear(int raw, String source, long generation) {
        if (closed || !telemetry.currentGearDelivery(generation)) return;
        int previous = policy.rawGear();
        AvasEngineSessionPolicy.Action action = policy.observeGear(raw);
        if (policy.gearAutomatic() && (previous != policy.rawGear()
                || action != AvasEngineSessionPolicy.Action.NONE)) {
            logPolicy("gear_" + source, policy.rawPower(), false, action);
        }
        apply(action, "park");
    }

    private synchronized void onReady(Boolean present) {
        if (closed) return;
        AvasEngineSessionPolicy.Action action = policy.observeReady(present);
        if (action != AvasEngineSessionPolicy.Action.NONE) {
            logPolicy("ok_indicator", policy.rawPower(), false, action);
        }
        apply(action);
    }

    synchronized void startManual() {
        if (closed || current != null && current.tail) return;
        AvasEngineSessionPolicy.Action action = policy.manualStart();
        logPolicy("manual_start", policy.rawPower(), false, action);
        apply(action);
    }

    synchronized void stopManual() {
        if (closed) return;
        AvasEngineSessionPolicy.Action action = policy.manualStop();
        logPolicy("manual_stop", policy.rawPower(), false, action);
        if (action == AvasEngineSessionPolicy.Action.STOP_NOW && current != null) {
            log("avas_engine_cancel", "source", "manual_stop", "pack", current.pack);
        }
        apply(action);
    }

    synchronized void toggleLive() {
        if (closed) return;
        AvasEngineSessionPolicy.Action action = policy.toggleLive();
        persistChoice();
        logPolicy("live_toggle", policy.rawPower(), false, action);
        apply(action, "live_toggle");
    }

    private void persistChoice() {
        Boolean choice = policy.rememberedChoice();
        if (choice != null && !choice.equals(savedChoice)) {
            try {
                saveChoice.accept(choice);
                savedChoice = choice;
            } catch (RuntimeException failure) {
                log("avas_engine_choice_error", "operation", "save", "session", current == null ? 0 : current.id,
                        "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure));
            }
        }
    }

    synchronized JSONObject status() {
        try { return new JSONObject().put("state", state).put("error", error)
                .put("packId", config.packId).put("testActive", policy.testActive())
                .put("liveRequested", policy.liveRequested()); }
        catch (Exception ignored) { return new JSONObject(); }
    }

    boolean exteriorActive() {
        Session session = current;
        return session != null && !session.cancelled && session.exterior;
    }

    private void apply(AvasEngineSessionPolicy.Action action) {
        apply(action, "policy");
    }

    private void apply(AvasEngineSessionPolicy.Action action, String reason) {
        switch (action) {
            case START: start(true); break;
            case RESTORE: start(false); break;
            case STOP_WITH_TAIL:
                if (current != null && !current.cancelled) {
                    // Published synchronously before the Power/Lock sink enqueues its event.
                    current.cue = cueGate.begin();
                    current.tailReason = reason;
                    current.tail = true;
                    setState("stopping", "");
                } else {
                    setState(current == null ? "stopped" : "stopping", "");
                    apply(policy.playbackTailFinished());
                }
                break;
            case STOP_NOW:
                if (current != null) current.cancelled = true;
                setState(current == null ? "stopped" : "stopping", "");
                break;
            default: break;
        }
    }

    private void logPolicy(String source, int rawPower, boolean baseline,
            AvasEngineSessionPolicy.Action action) {
        log("avas_engine_policy", "source", source, "power_raw", rawPower,
                "power_valid", policy.hasValidPower(), "last_valid_power", policy.lastValidPower(),
                "baseline", baseline, "action", action.name(),
                "sound_in_park", config.soundInPark, "gear_automatic", policy.gearAutomatic(),
                "gear_raw", policy.rawGear(), "gear_valid", policy.gearValid(),
                "manual_override", policy.manualOverride(),
                "desired_active", policy.desiredActive(), "test_active", policy.testActive(),
                "live_requested", policy.liveRequested());
    }

    private void start(boolean ignition) {
        if (current != null) current.cancelled = true;
        if (!AvasRuntime.enginePackReady(config.packId)) {
            setState("waiting_pack", "");
            return;
        }
        Session next = new Session(config, ignition);
        if (ignition) next.cue = cueGate.begin();
        current = next;
        telemetry.setEnabled(true);
        setState("starting", "");
        render.execute(() -> run(next));
    }

    static boolean canContinueInterior(boolean requested, boolean restored, boolean cancelled) {
        return requested && restored && !cancelled;
    }

    private void run(Session session) {
        AvasAudioPlayer.EngineOutput exterior = null;
        AvasAudioPlayer.EngineOutput interior = null;
        String failure = "";
        boolean exteriorRefused = false;
        boolean startCueStarted = false;
        boolean startCueEnded = false;
        boolean stopCueStarted = false;
        boolean stopCueEnded = false;
        long startExteriorSubmitted = 0;
        long startInteriorSubmitted = 0;
        long stopExteriorSubmitted = 0;
        long stopInteriorSubmitted = 0;
        long startExteriorEnd = -1;
        long startInteriorEnd = -1;
        try {
            if (session.cancelled || closed) return;
            Context owner = context.createPackageContext(BuildConfig.APPLICATION_ID, 0);
            OptionalPackCatalog.Pack entry = OptionalPackCatalog.engine(session.pack);
            AvasEnginePack pack = entry.bundled() ? AvasEnginePack.load(owner.getAssets(), session.pack)
                    : AvasEnginePack.load(OptionalPackFiles.content(AvasRuntime.ENGINE_PACKS, entry), session.pack);
            AvasEngineSynth synth = new AvasEngineSynth(pack);
            AvasEngineModel model = new AvasEngineModel(pack.idleRpm, pack.maxRpm);
            AvasAudioPlayer output = player.call();
            BooleanSupplier cancelled = () -> session.cancelled || closed;
            if (session.exterior) {
                try {
                    exterior = output.openEngineOutput(true, cancelled,
                            () -> config.exteriorVolume, session.exteriorVolume);
                } catch (AvasExteriorRoute.Rejected refusal) {
                    log("avas_engine_exterior_rejected", "session", session.id, "status", refusal.status,
                            "cancelled", cancelled.getAsBoolean() || session.tail,
                            "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(refusal));
                    if (!canContinueInterior(session.interior, refusal.restored && refusal.getSuppressed().length == 0,
                            cancelled.getAsBoolean() || session.tail || Thread.currentThread().isInterrupted())) throw refusal;
                    session.exterior = false;
                }
            }
            if (cancelled.getAsBoolean()) return;
            if (session.interior) interior = output.openEngineOutput(false, cancelled);
            if (cancelled.getAsBoolean()) return;
            synchronized (this) {
                if (current == session && !session.tail) setState("active", "");
            }
            float[] block = new float[480];
            short[] pcm = new short[480];
            float duck = 1f;
            float[] intro = session.ignition ? pack.start : null;
            int introAt = 0;
            int tailAt = 0;
            boolean stopping = false;
            long lastLog = 0;
            if (intro != null) {
                startCueStarted = true;
                logCue("start", "begin", intro.length, 0, 0, "ignition");
            }
            while (!cancelled.getAsBoolean()) {
                if (exterior != null && exterior.suspended() && interior == null
                        && (session.tail || intro != null && introAt < intro.length)) {
                    Thread.sleep(10);
                    continue;
                }
                if (session.tail && !stopping) {
                    stopping = true;
                    stopCueStarted = true;
                    logCue("stop", "begin", pack.stop.length, 0, 0, session.tailReason);
                }
                int frames = block.length;
                int cue = 0;
                if (stopping) {
                    frames = Math.min(frames, pack.stop.length - tailAt);
                    if (frames <= 0) {
                        break;
                    }
                    System.arraycopy(pack.stop, tailAt, block, 0, frames);
                    tailAt += frames;
                    cue = 2;
                } else if (intro != null && introAt < intro.length) {
                    frames = Math.min(frames, intro.length - introAt);
                    AvasEngineModel.State drive = telemetry.update(model,
                            SystemClock.elapsedRealtime());
                    synth.renderStart(block, frames, introAt, drive.rpm, drive.load);
                    introAt += frames;
                    cue = 1;
                } else {
                    long now = SystemClock.elapsedRealtime();
                    boolean logMotion = now - lastLog >= 5000;
                    AvasEngineTelemetry.Snapshot snapshot = logMotion
                            ? telemetry.updateSnapshot(model, now) : null;
                    AvasEngineModel.State drive = snapshot == null
                            ? telemetry.update(model, now) : snapshot.state;
                    synth.render(block, 0, frames, drive.rpm, drive.load);
                    if (logMotion) {
                        AvasConfig.Engine settings = config;
                        log("avas_engine_motion", "pack", pack.id,
                                "rpm", drive.rpm, "load", drive.load,
                                "gear", drive.gear, "model_valid", drive.valid,
                                "speed_raw_bits", snapshot.speedRaw,
                                "speed_validity_raw", snapshot.speedValidityRaw,
                                "speed_valid", snapshot.speedValid,
                                "speed_kph", jsonFloat(snapshot.roadSpeedKph),
                                "speed_source", snapshot.speedSource,
                                "speed_validity_source", snapshot.speedValiditySource,
                                "selector_raw", snapshot.selectorRaw,
                                "selector_valid", snapshot.selectorValid,
                                "selector_source", snapshot.selectorSource,
                                "pedal_raw", snapshot.pedalRaw,
                                "pedal_validity_raw", snapshot.pedalValidityRaw,
                                "pedal_valid", snapshot.pedalValid,
                                "pedal_source", snapshot.pedalSource,
                                "pedal_validity_source", snapshot.pedalValiditySource,
                                "brake_raw", snapshot.brakeRaw,
                                "brake_validity_raw", snapshot.brakeValidityRaw,
                                "brake_valid", snapshot.brakeValid,
                                "brake_source", snapshot.brakeSource,
                                "brake_validity_source", snapshot.brakeValiditySource,
                                "front_motor_raw", snapshot.frontMotorRaw,
                                "front_motor_valid", snapshot.frontMotorValid,
                                "front_motor_source", snapshot.frontMotorSource,
                                "front_raw_per_kph", jsonFloat(snapshot.frontRawPerKph),
                                "motor_scale_kind", "audio_motion_not_measured_speed",
                                "front_calibration_samples", snapshot.frontCalibrationSamples,
                                "rear_motor_raw", snapshot.rearMotorRaw,
                                "rear_motor_valid", snapshot.rearMotorValid,
                                "rear_motor_source", snapshot.rearMotorSource,
                                "rear_raw_per_kph", jsonFloat(snapshot.rearRawPerKph),
                                "rear_calibration_samples", snapshot.rearCalibrationSamples,
                                "motion_source", snapshot.motionSource,
                                "motion_kph", jsonFloat(snapshot.motionKph),
                                "exterior_enabled", exterior != null,
                                "exterior_user_volume", settings.exteriorVolume,
                                "exterior_track_volume", exterior == null ? -1
                                        : exterior.trackVolumePercent(),
                                "exterior_loudness_enabled", exterior != null
                                        && exterior.loudnessEnabled(),
                                "exterior_loudness_gain_mb", exterior == null ? 0
                                        : exterior.loudnessGainMb(),
                                "interior_enabled", interior != null,
                                "interior_pcm_volume", settings.interiorVolume,
                                "interior_pcm_multiplier", AvasPlaybackPlan.interiorPcmGain(settings.interiorVolume),
                                "microphone_duck", duck);
                        lastLog = now;
                    }
                }
                float target = microphoneActive.getAsBoolean() ? 0.25118864f : 1f;
                float step = (1f - 0.25118864f) / (target < duck ? 4800f : 14400f);
                for (int i = 0; i < frames; i++) {
                    duck += Math.max(-step, Math.min(step, target - duck));
                    block[i] *= duck;
                }
                AvasConfig.Engine settings = config;
                if (exterior != null) {
                    pcm(block, pcm, frames, 1f);
                    int written = exterior.write(pcm, frames);
                    if (cue == 1) startExteriorSubmitted += written;
                    else if (cue == 2) stopExteriorSubmitted += written;
                }
                if (interior != null) {
                    pcm(block, pcm, frames, AvasPlaybackPlan.interiorPcmGain(settings.interiorVolume));
                    int written = interior.write(pcm, frames);
                    if (cue == 1) startInteriorSubmitted += written;
                    else if (cue == 2) stopInteriorSubmitted += written;
                }
                if (interior == null && exterior != null && exterior.suspended()) {
                    // Keep current telemetry/synthesis moving without spinning or replaying stale RPM.
                    Thread.sleep(Math.max(1, frames * 1000L / AvasEnginePack.SAMPLE_RATE));
                }
                if (cue == 1 && introAt >= intro.length) {
                    startExteriorEnd = exterior == null ? 0 : exterior.submittedFrames();
                    startInteriorEnd = interior == null ? 0 : interior.submittedFrames();
                }
                if (!stopping && intro != null && startExteriorEnd >= 0 && !startCueEnded
                        && (exterior == null || exterior.playedThrough(startExteriorEnd))
                        && (interior == null || interior.playedThrough(startInteriorEnd))
                        && !cancelled.getAsBoolean()) {
                    startCueEnded = true;
                    logCue("start", "end", intro.length,
                            startExteriorSubmitted, startInteriorSubmitted,
                            exterior != null && exterior.discardedFrames() > 0
                                    ? "exterior_interrupted" : "drained");
                    synchronized (this) {
                        if (!session.tail) cueGate.finish(session.cue);
                    }
                }
            }
            if (!cancelled.getAsBoolean()) {
                if (exterior != null) exterior.drain();
                if (interior != null) interior.drain();
                if (stopCueStarted && !cancelled.getAsBoolean()) {
                    stopCueEnded = true;
                    logCue("stop", "end", pack.stop.length,
                            stopExteriorSubmitted, stopInteriorSubmitted, "drained");
                }
            }
        } catch (Exception problem) {
            if (!session.cancelled && !closed) {
                exteriorRefused = problem instanceof AvasExteriorRoute.Rejected
                        && ((AvasExteriorRoute.Rejected) problem).status == AvasExteriorRoute.UNAVAILABLE;
                failure = com.byd.extend.remote.CameraViewingDiagnostics.safeText(problem.toString());
                log("avas_engine_error", "session", session.id, "pack", session.pack, "phase", state,
                        "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(problem));
            }
        } finally {
            if (startCueStarted && !startCueEnded) {
                logCue("start", "cancel", -1, startExteriorSubmitted,
                        startInteriorSubmitted, "session_cancelled");
            }
            if (stopCueStarted && !stopCueEnded) {
                logCue("stop", "cancel", -1, stopExteriorSubmitted,
                        stopInteriorSubmitted, "session_cancelled");
            }
            if (session.cancelled || closed) {
                log("avas_engine_cancel", "source", closed ? "shutdown" : "session",
                        "pack", session.pack);
            }
            failure = closeOutput(session, "interior", interior, failure);
            failure = closeOutput(session, "exterior", exterior, failure);
            synchronized (this) {
                synchronized (cueGate) {
                    // Finish first, then reconcile and possibly begin one replacement cue while
                    // event starters are still excluded by the same gate monitor.
                    cueGate.finish(session.cue);
                    if (current == session) {
                        current = null;
                        if (!config.enabled || !hasOutput(config)) failure = "";
                        AvasEngineSessionPolicy.Action recovery = AvasEngineSessionPolicy.Action.NONE;
                        if (!failure.isEmpty()) {
                            recovery = policy.playbackFailed(exteriorRefused && config.exteriorEnabled
                                    && config.interiorEnabled == session.interior);
                            logPolicy("playback_failed", policy.rawPower(), false, recovery);
                        } else if (session.tail) {
                            recovery = policy.playbackTailFinished();
                        }
                        setState(failure.isEmpty() ? "stopped" : "error", failure);
                        apply(recovery);
                        if (current == null && policy.desiredActive() && !AvasRuntime.enginePackReady(config.packId))
                            setState("waiting_pack", "");
                        if (current == null) telemetry.setEnabled(false);
                    }
                }
            }
            // Even loading/routing/PCM failures must never strand the event lane.
        }
    }

    synchronized void packInstalled(String id) {
        if (!closed && id.equals(config.packId) && policy.desiredActive()
                && (current == null || current.cancelled)) start(false);
    }

    private void logCue(String cue, String phase, int frames, long exteriorSubmitted,
            long interiorSubmitted, String reason) {
        log("avas_engine_cue", "cue", cue, "phase", phase, "frames", frames,
                "exterior_submitted_frames", exteriorSubmitted,
                "interior_submitted_frames", interiorSubmitted, "reason", reason);
    }

    private static Object jsonFloat(float value) {
        return Float.isFinite(value) ? value : JSONObject.NULL;
    }

    static void pcm(float[] input, short[] output, int frames, float gain) {
        for (int i = 0; i < frames; i++) {
            float value = input[i] * gain;
            output[i] = Float.isFinite(value)
                    ? (short) Math.round(Math.max(-1f, Math.min(1f, value)) * 32767f) : 0;
        }
    }

    private String closeOutput(Session session, String route, AvasAudioPlayer.EngineOutput output, String failure) {
        if (output == null) return failure;
        try { output.close(); }
        catch (Exception problem) {
            log("avas_engine_cleanup_error", "session", session.id, "route", route, "secondary", !failure.isEmpty(),
                    "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(problem));
            if (failure.isEmpty()) return com.byd.extend.remote.CameraViewingDiagnostics.safeText(problem.toString());
        }
        return failure;
    }

    private void setState(String next, String failure) {
        if (state.equals(next) && error.equals(failure)) return;
        state = next;
        error = failure;
        log("avas_engine_state", "state", next, "error", failure, "packId", config.packId);
        changed.run();
    }

    private void log(String kind, Object... fields) {
        if (!DiagnosticLogPolicy.shouldProduce(kind)) return;
        try {
            JSONObject value = new JSONObject().put("kind", kind);
            for (int i = 0; i + 1 < fields.length; i += 2) value.put((String) fields[i], fields[i + 1]);
            events.accept(value);
        } catch (Exception ignored) {}
    }

    private static boolean hasOutput(AvasConfig.Engine settings) {
        return settings.exteriorEnabled || settings.interiorEnabled;
    }

    @Override public void close() {
        synchronized (this) {
            closed = true;
            if (current != null) current.cancelled = true;
        }
        readiness.close();
        telemetry.close();
        render.shutdown();
        boolean interrupted = false;
        while (!render.isTerminated()) {
            try { render.awaitTermination(1, TimeUnit.SECONDS); }
            catch (InterruptedException ignored) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static final class Session {
        final long id = System.nanoTime();
        final String pack;
        volatile boolean exterior;
        final boolean interior;
        final boolean ignition;
        final int exteriorVolume;
        volatile Object cue;
        volatile boolean cancelled;
        volatile boolean tail;
        String tailReason = "";
        Session(AvasConfig.Engine settings, boolean ignition) {
            pack = settings.packId;
            exterior = settings.exteriorEnabled;
            interior = settings.interiorEnabled;
            this.ignition = ignition;
            exteriorVolume = settings.exteriorVolume;
        }
    }
}
