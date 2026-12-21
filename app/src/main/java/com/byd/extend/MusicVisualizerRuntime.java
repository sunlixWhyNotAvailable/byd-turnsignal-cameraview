package com.byd.extend;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.Collections;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

final class MusicVisualizerRuntime {
    static final String MEDIA_SELECTOR = "com.byd.mediacenter";
    static final long STOP_DEBOUNCE_MS = 3_000;
    private static final int OEM_CONTENT_TYPE_NAVI = 6;
    private static final long STOP_RETRY_MS = 1_000;
    static final int MAX_STOP_RETRIES = 3;

    private final Handler handler;
    private final BiConsumer<String, Object[]> eventSink;
    private final AudioManager audioManager;
    private final PowerManager powerManager;
    private final MusicMetadataRuntime metadataRuntime;
    private final MusicVisualizerAccTransport accTransport;
    private final MusicVisualizerAccSession accSession;
    private final ExecutorService accWorker = Executors.newSingleThreadExecutor(task ->
            new Thread(task, "music-acc-telemetry"));
    private final AtomicLong accEpoch = new AtomicLong();
    private volatile AtomicLong accTelemetrySequence = new AtomicLong();
    private final AudioManager.AudioPlaybackCallback playbackCallback;
    private final Runnable deferredStop = this::finishDeferredStop;
    private final Runnable retryStop = this::retryStop;

    private boolean enabled;
    private boolean captureFocusOnOpen = true;
    private boolean engineVisualizationEnabled;
    private Set<String> excludedPackages = Collections.emptySet();
    private List<AudioPlaybackConfiguration> currentPlayback = Collections.emptyList();
    private boolean exclusionActive;
    private boolean awake;
    private boolean callbackRegistered;
    private boolean mediaActive;
    private boolean stopPending;
    private boolean stopRetryPending;
    private boolean stopRetryMustComplete;
    private boolean stopRetryExhausted;
    private int stopRetryAttempts;
    private long accReadSequence;
    private long accAppliedSequence;
    private boolean accObservationActive;
    private boolean accUnavailableLogged;
    private boolean accSubscriptionFailureLogged;
    private boolean terminalStopped;
    // Accessed only on accWorker.
    private MusicVisualizerAccTransport.Subscription accSubscription;
    private long accSubscriptionEpoch = Long.MIN_VALUE;
    private String error = "";
    private String lastSourceFilterStatus = "";

    MusicVisualizerRuntime(
            Context context, Handler handler, BiConsumer<String, Object[]> eventSink) {
        this.handler = handler;
        this.eventSink = eventSink;
        audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        metadataRuntime = new MusicMetadataRuntime(
                context, handler, eventSink, this::reconcileMetadataEvent);
        accTransport = new MusicVisualizerAccTransport(context);
        accSession = new MusicVisualizerAccSession(new MusicVisualizerAccSession.Scheduler() {
            @Override public void postDelayed(Runnable task, long delayMs) {
                handler.postDelayed(task, delayMs);
            }
            @Override public void removeCallbacks(Runnable task) {
                handler.removeCallbacks(task);
            }
        }, new MusicVisualizerAccSession.Listener() {
            @Override public void onAccOff(String reason) { invalidateAccSession(reason); }
            @Override public void onAccOnReady(String reason) {
                emit("music_acc_reconcile", "state", "on", "source_event", reason);
                if (enabled && awake) queryPlaybackConfigurations("acc_on_ready");
            }
            @Override public void onUnavailable(String reason) {
                reportAccUnavailable(reason);
            }
        });
        playbackCallback = new AudioManager.AudioPlaybackCallback() {
            @Override
            public void onPlaybackConfigChanged(
                    List<AudioPlaybackConfiguration> configurations) {
                runOnHandler(() -> {
                    reconcileAwakeFromSystem("playback_callback");
                    applyPlaybackConfigurations(configurations, "callback");
                });
            }
        };
        selfCheck();
    }

    void configure(boolean value) {
        runOnHandler(() -> configureOnHandler(
                value, captureFocusOnOpen, engineVisualizationEnabled, false, false,
                Collections.emptySet()));
    }

    void configure(boolean value, boolean captureFocus, boolean engineVisualization,
            boolean showArtwork, boolean showPlayerIcon, Set<String> excluded) {
        Set<String> snapshot = Collections.unmodifiableSet(new java.util.HashSet<>(excluded));
        runOnHandler(() -> configureOnHandler(value, captureFocus, engineVisualization,
                showArtwork, showPlayerIcon, snapshot));
    }

    void noteForegroundPackage(String packageName) {
        metadataRuntime.noteForegroundPackage(packageName);
    }

    boolean dispatchMediaKey(String foregroundPackage, int rawKeyCode, int action,
            int repeatCount, long downTime, long eventTime) {
        return metadataRuntime.dispatchMediaKey(foregroundPackage, rawKeyCode, action,
                repeatCount, downTime, eventTime);
    }

    void powerStateChanged(boolean interactive) {
        runOnHandler(() -> applyPowerState(interactive, "power_broadcast", true));
    }

    void reconcilePowerState(String reason) {
        runOnHandler(() -> {
            boolean awakeChanged = reconcileAwakeFromSystem(reason);
            if (enabled && awake) {
                if (!awakeChanged) refreshAcc(reason);
                refreshCurrentState(reason);
            }
        });
    }

    void stop() {
        Runnable shutdown = () -> {
            boolean wasEnabled = enabled;
            terminalStopped = true;
            stopAccObservation(true);
            metadataRuntime.stop();
            enabled = false;
            awake = false;
            deactivate("shutdown");
            accSession.close();
            if (wasEnabled) emitConfig("shutdown");
        };
        if (handler.getLooper().getThread().isAlive()) runOnHandler(shutdown);
        else shutdown.run();
    }

    void awaitStopped() {
        TurnSignalShellMain.awaitTermination(accWorker);
        metadataRuntime.awaitStopped();
    }

    void reportStatus() {
        runOnHandler(() -> {
            emitStatus("report");
            metadataRuntime.reportStatus();
        });
    }

    private void configureOnHandler(
            boolean value, boolean captureFocus, boolean engineVisualization,
            boolean showArtwork, boolean showPlayerIcon, Set<String> excluded) {
        if (value) refreshAcc("configure");
        if (value || showArtwork || showPlayerIcon) reconcileAwakeFromSystem("configure");
        boolean changed = enabled != value || captureFocusOnOpen != captureFocus
                || engineVisualizationEnabled != engineVisualization || !excludedPackages.equals(excluded);
        enabled = value;
        captureFocusOnOpen = captureFocus;
        engineVisualizationEnabled = engineVisualization;
        excludedPackages = excluded;
        metadataRuntime.configure(value, showArtwork, showPlayerIcon);
        metadataRuntime.setCaptureFocusOnOpen(captureFocus);
        reportSourceTagCapability("configure");
        if (enabled) {
            activate(changed ? "configure" : "configure_retry");
            if (awake) refreshCurrentState(changed ? "configure" : "configure_retry");
        } else {
            stopAccObservation(false);
            deactivate("disabled");
        }
        if (changed) emitConfig("configure");
    }

    private void applyPowerState(boolean interactive, String reason, boolean refreshOnWake) {
        boolean previous = awake;
        awake = interactive;
        metadataRuntime.powerStateChanged(interactive, reason);
        if (previous == interactive) return;
        emit("music_awake_reconcile", "source_event", reason,
                "old_awake", previous, "awake", awake,
                "callback_registered", callbackRegistered);
        if (awake && enabled) {
            refreshAcc("wake");
            activate("wake");
            if (refreshOnWake) refreshCurrentState("wake");
        } else if (!awake) {
            suspendOutput("sleep");
        }
    }

    private boolean reconcileAwakeFromSystem(String reason) {
        boolean previous = awake;
        boolean interactive = false;
        try {
            if (powerManager == null) throw new IllegalStateException("PowerManager unavailable");
            interactive = powerManager.isInteractive();
        } catch (Throwable failure) {
            setRuntimeError("power_state: " + summary(failure), reason);
        }
        applyPowerState(interactive, reason, false);
        return previous != awake;
    }

    private void reconcileMetadataEvent(String reason, Runnable action) {
        runOnHandler(() -> {
            boolean awakeChanged = reconcileAwakeFromSystem(reason);
            if (awakeChanged && awake) queryPlaybackConfigurations("wake");
            action.run();
            if (enabled && awake && callbackRegistered) reconcilePlayback(reason);
        });
    }

    private void refreshCurrentState(String reason) {
        queryPlaybackConfigurations(reason);
        metadataRuntime.refreshSessions(reason);
    }

    private void refreshAcc(String reason) {
        if (terminalStopped || accWorker.isShutdown()) return;
        if (!accObservationActive) {
            accObservationActive = true;
            accEpoch.incrementAndGet();
            accTelemetrySequence = new AtomicLong();
            accAppliedSequence = 0;
        }
        long epoch = accEpoch.get();
        long readId = ++accReadSequence;
        accSession.beginRead();
        try {
            accWorker.execute(() -> {
                if (epoch != accEpoch.get()) return;
                AtomicLong telemetrySequence = accTelemetrySequence;
                if (accSubscription == null || accSubscriptionEpoch != epoch) {
                    closeAccSubscriptionOnWorker();
                    try {
                        accSubscription = accTransport.subscribe(
                                new MusicVisualizerAccTransport.Listener() {
                            @Override public void onValue(int value) {
                                long sequence = telemetrySequence.incrementAndGet();
                                runOnHandler(() -> applyAccCallback(
                                        epoch, telemetrySequence, sequence, value, "callback"));
                            }
                            @Override public void onError(String error) {
                                long sequence = telemetrySequence.incrementAndGet();
                                runOnHandler(() -> applyAccError(
                                        epoch, telemetrySequence, sequence,
                                        "subscription_error: " + error));
                            }
                        });
                        accSubscriptionEpoch = epoch;
                        runOnHandler(() -> {
                            if (epoch != accEpoch.get()) return;
                            accSubscriptionFailureLogged = false;
                            emit("music_acc_subscription", "registered", true,
                                    "source_event", reason);
                        });
                    } catch (Throwable failure) {
                        runOnHandler(() -> reportAccSubscriptionFailure(epoch, reason, failure));
                    }
                }
                if (epoch != accEpoch.get()) return;
                long sequenceBeforeRead = telemetrySequence.get();
                Integer value = accTransport.read();
                runOnHandler(() -> {
                    if (epoch != accEpoch.get() || telemetrySequence != accTelemetrySequence
                            || readId != accReadSequence
                            || !MusicVisualizerAccSession.isReadSnapshotCurrent(
                                    sequenceBeforeRead, telemetrySequence.get(),
                                    accAppliedSequence)) return;
                    applyAccRead(value, reason);
                });
            });
        } catch (RejectedExecutionException failure) {
            accSession.readFailed("worker_unavailable");
        }
    }

    private void applyAccCallback(long epoch, AtomicLong telemetrySequence,
            long sequence, int value, String reason) {
        if (epoch != accEpoch.get() || telemetrySequence != accTelemetrySequence
                || sequence <= accAppliedSequence) return;
        accAppliedSequence = sequence;
        applyAccValue(value, false, reason);
    }

    private void applyAccError(long epoch, AtomicLong telemetrySequence,
            long sequence, String reason) {
        if (epoch != accEpoch.get() || telemetrySequence != accTelemetrySequence
                || sequence <= accAppliedSequence) return;
        accAppliedSequence = sequence;
        reportAccSubscriptionFailure(epoch, "listener_error", reason);
        accSession.readFailed(reason);
        if (enabled && awake) queryPlaybackConfigurations("acc_unknown_fallback");
    }

    private void applyAccRead(Integer value, String reason) {
        if (value == null) {
            accSession.readFailed(reason + "_get_failed");
            if (enabled && awake) queryPlaybackConfigurations("acc_unknown_fallback");
            return;
        }
        applyAccValue(value, true, reason);
    }

    private void applyAccValue(int value, boolean reconcile, String reason) {
        if (value != MusicVisualizerAccSession.OFF && value != MusicVisualizerAccSession.ON) {
            boolean wasReadPending = accSession.readPending();
            accSession.readFailed(reason);
            if (wasReadPending && enabled && awake) {
                queryPlaybackConfigurations("acc_unknown_fallback");
            }
            return;
        }
        int previous = accSession.accState();
        accSession.update(value, reconcile, reason);
        int current = accSession.accState();
        if (current == MusicVisualizerAccSession.UNKNOWN) return;
        accUnavailableLogged = false;
        if (current != previous || reconcile) {
            emit("music_acc_state", "acc",
                    current == MusicVisualizerAccSession.ON ? "on" : "off",
                    "source_event", reason);
        }
        if (reconcile && enabled && awake) queryPlaybackConfigurations("acc_reconcile");
    }

    private void reportAccUnavailable(String reason) {
        if (accUnavailableLogged) return;
        accUnavailableLogged = true;
        emit("music_acc_telemetry", "available", false, "fallback", "android_playback",
                "source_event", reason);
    }

    private void reportAccSubscriptionFailure(long epoch, String reason, Throwable failure) {
        reportAccSubscriptionFailure(epoch, reason, summary(failure));
    }

    private void reportAccSubscriptionFailure(long epoch, String reason, String failure) {
        if (epoch != accEpoch.get() || accSubscriptionFailureLogged) return;
        accSubscriptionFailureLogged = true;
        emit("music_acc_subscription", "registered", false,
                "fallback", "android_playback", "source_event", reason,
                "error", failure);
    }

    private void invalidateAccSession(String reason) {
        cancelDeferredStop("acc_off");
        handler.removeCallbacks(retryStop);
        stopRetryPending = false;
        stopRetryMustComplete = false;
        stopRetryExhausted = false;
        stopRetryAttempts = 0;
        if (error.startsWith("stopAudioOutput:")) clearError();
        emit("music_visualizer_acc", "state", "off", "source_event", reason,
                "session_invalidated", true, "stop_requested", false);
    }

    private void stopAccObservation(boolean terminal) {
        if (accObservationActive) {
            accObservationActive = false;
            accEpoch.incrementAndGet();
            accReadSequence++;
            accSession.cancelPendingStart();
            try { accWorker.execute(this::closeAccSubscriptionOnWorker); }
            catch (RejectedExecutionException ignored) {}
        } else if (terminal) {
            accSession.cancelPendingStart();
            try { accWorker.execute(this::closeAccSubscriptionOnWorker); }
            catch (RejectedExecutionException ignored) {}
        }
        if (terminal) accWorker.shutdown();
    }

    private void closeAccSubscriptionOnWorker() {
        MusicVisualizerAccTransport.Subscription old = accSubscription;
        accSubscription = null;
        accSubscriptionEpoch = Long.MIN_VALUE;
        if (old != null) {
            try { old.close(); }
            catch (RuntimeException failure) {
                runOnHandler(() -> emit("music_acc_subscription", "registered", false,
                        "source_event", "close", "error", summary(failure)));
            }
        }
    }

    private String accStateName() {
        switch (accSession.accState()) {
            case MusicVisualizerAccSession.OFF: return "off";
            case MusicVisualizerAccSession.ON: return "on";
            default: return "unknown";
        }
    }

    private void activate(String reason) {
        if (shouldRearmStopRetries(enabled, awake, stopRetryExhausted)) {
            stopRetryExhausted = false;
            stopRetryAttempts = 0;
        }
        if (!shouldRegisterPlaybackObserver(enabled, callbackRegistered)) return;
        if (audioManager == null) {
            setRuntimeError("audio_manager_unavailable", reason);
            return;
        }
        try {
            audioManager.registerAudioPlaybackCallback(playbackCallback, handler);
            callbackRegistered = true;
            clearError();
            emit("music_playback_observer", "registered", true,
                    "source_event", reason, "awake", awake);
        } catch (Throwable failure) {
            callbackRegistered = false;
            setMediaActive(false, "registration_error");
            cancelDeferredStop("registration_error");
            stopOutput("registration_error");
            setRuntimeError("callback_registration: " + summary(failure), reason);
            return;
        }
        queryPlaybackConfigurations("initial");
    }

    private void queryPlaybackConfigurations(String reason) {
        if (!enabled || !callbackRegistered) return;
        try {
            applyPlaybackConfigurations(audioManager.getActivePlaybackConfigurations(), reason);
        } catch (Throwable failure) {
            setMediaActive(false, "initial_query_error");
            setRuntimeError("initial_playback_query: " + summary(failure), reason);
        }
    }

    private void suspendOutput(String reason) {
        cancelDeferredStop(reason);
        setMediaActive(false, reason);
        stopOutput(reason);
    }

    private void deactivate(String reason) {
        cancelDeferredStop(reason);
        setMediaActive(false, reason);
        stopOutput(reason);
        unregisterCallback(reason);
    }

    private void unregisterCallback(String reason) {
        if (!callbackRegistered) return;
        callbackRegistered = false;
        try {
            audioManager.unregisterAudioPlaybackCallback(playbackCallback);
            emit("music_playback_observer", "registered", false,
                    "source_event", reason, "awake", awake);
        } catch (Throwable failure) {
            setRuntimeError("callback_unregistration: " + summary(failure), reason);
        }
    }

    private void applyPlaybackConfigurations(
            List<AudioPlaybackConfiguration> configurations, String source) {
        // Observation survives sleep; activity must not cancel a required sleep-stop retry.
        if (!shouldProcessPlayback(enabled, awake, callbackRegistered)) return;
        currentPlayback = configurations == null ? Collections.emptyList() : new ArrayList<>(configurations);
        metadataRuntime.audioPlaybackChanged(source);
        reconcilePlayback(source);
    }

    private void reconcilePlayback(String source) {
        boolean excluded = MusicSettings.excludesPlaying(metadataRuntime.playingPackages(), excludedPackages);
        if (excluded != exclusionActive) {
            exclusionActive = excluded;
            emit("music_visualization_exclusion", "blocked", excluded,
                    "playing_packages", metadataRuntime.playingPackages().toString(), "source_event", source);
        }
        if (excluded) {
            cancelDeferredStop(source);
            setMediaActive(false, source);
            if (accSession.outputClaimed()) stopOutput("excluded_session");
            return;
        }
        boolean nextActive = hasMediaPlayback(currentPlayback, engineVisualizationEnabled);
        reportSourceTagCapability(source);
        if (nextActive == mediaActive) {
            if (nextActive) startOutput(source);
            else if (accSession.outputClaimed()) scheduleDeferredStop(source);
            return;
        }
        if (nextActive) {
            cancelDeferredStop(source);
            cancelStopRetry();
            setMediaActive(true, source);
            startOutput(source);
        } else {
            setMediaActive(false, source);
            if (accSession.outputClaimed()) scheduleDeferredStop(source);
        }
    }

    private void setMediaActive(boolean value, String reason) {
        if (mediaActive == value) return;
        mediaActive = value;
        emit("music_playback_state",
                "active", value, "source_event", reason,
                "session_active", accSession.outputClaimed(), "stop_pending", stopPending);
    }

    private void startOutput(String reason) {
        if (!shouldStartOutput(enabled, awake, callbackRegistered, mediaActive,
                        accSession.outputClaimed()) || !accSession.canStart()) {
            return;
        }
        try {
            boolean requested = accSession.requestStart(true, () -> {
                Method startAudioOutput = audioManager.getClass().getMethod(
                        "startAudioOutput", String.class);
                startAudioOutput.invoke(audioManager, MEDIA_SELECTOR);
            });
            if (!requested) return;
            clearError();
            emit("music_visualizer_start",
                    "ok", true, "request_accepted", true,
                    "physical_output_confirmed", false, "selector", MEDIA_SELECTOR,
                    "source_event", reason, "session_active", true, "error", "");
        } catch (Throwable failure) {
            String value = "startAudioOutput: " + summary(failure);
            emit("music_visualizer_start",
                    "ok", false, "request_accepted", false,
                    "physical_output_confirmed", false, "selector", MEDIA_SELECTOR,
                    "source_event", reason, "session_active", accSession.outputClaimed(),
                    "error", value);
            stopOutput("start_failed_cleanup");
            setRuntimeError(accSession.outputClaimed() ? value + "; cleanup_pending" : value, reason);
        }
    }

    private void stopOutput(String reason) {
        try {
            boolean requested = accSession.requestStop(stopRetryExhausted, () -> {
                Method stopAudioOutput = audioManager.getClass().getMethod(
                        "stopAudioOutput", String.class);
                stopAudioOutput.invoke(audioManager, MEDIA_SELECTOR);
            });
            if (!requested) return;
            stopRetryPending = false;
            stopRetryMustComplete = false;
            stopRetryExhausted = false;
            stopRetryAttempts = 0;
            handler.removeCallbacks(retryStop);
            clearError();
            emit("music_visualizer_stop",
                    "ok", true, "selector", MEDIA_SELECTOR,
                    "source_event", reason, "session_active", false, "error", "");
        } catch (Throwable failure) {
            if ("start_failed_cleanup".equals(reason)) stopRetryMustComplete = true;
            String value = "stopAudioOutput: " + summary(failure);
            if (!error.equals(value)) {
                error = value;
                emit("music_visualizer_stop",
                        "ok", false, "selector", MEDIA_SELECTOR,
                        "source_event", reason, "session_active", accSession.outputClaimed(),
                        "error", error);
            }
            if (shouldScheduleStopRetry(stopRetryPending, stopRetryAttempts)) {
                stopRetryAttempts++;
                stopRetryPending = true;
                handler.postDelayed(retryStop, STOP_RETRY_MS);
            } else if (!stopRetryPending && stopRetryAttempts >= MAX_STOP_RETRIES) {
                stopRetryMustComplete = false;
                stopRetryExhausted = true;
                emit("music_runtime_error", "error", "stop_retry_exhausted",
                        "source_event", reason, "session_active", accSession.outputClaimed(),
                        "retry_attempts", stopRetryAttempts);
            }
        }
    }

    private void retryStop() {
        stopRetryPending = false;
        if (shouldCancelStopRetry(
                mediaActive, enabled, awake, stopRetryMustComplete)) {
            stopRetryAttempts = 0;
            return;
        }
        stopOutput("stop_retry");
    }

    private void cancelStopRetry() {
        if (!stopRetryPending || stopRetryMustComplete) return;
        stopRetryPending = false;
        stopRetryAttempts = 0;
        handler.removeCallbacks(retryStop);
    }

    private void scheduleDeferredStop(String reason) {
        if (!shouldScheduleStop(accSession.outputClaimed(), mediaActive, stopPending)) return;
        stopPending = true;
        handler.postDelayed(deferredStop, STOP_DEBOUNCE_MS);
        emit("music_visualizer_stop_pending",
                "delay_ms", STOP_DEBOUNCE_MS, "source_event", reason,
                "session_active", accSession.outputClaimed(), "stop_pending", true);
    }

    private void cancelDeferredStop(String reason) {
        if (!stopPending) return;
        stopPending = false;
        handler.removeCallbacks(deferredStop);
    }

    private void finishDeferredStop() {
        if (!stopPending) return;
        stopPending = false;
        if (!mediaActive) stopOutput("debounce_elapsed");
    }

    private void setRuntimeError(String value, String reason) {
        if (error.equals(value)) return;
        error = value;
        emit("music_runtime_error", "error", error, "source_event", reason,
                "enabled", enabled, "awake", awake,
                "callback_registered", callbackRegistered,
                "playback_active", mediaActive, "session_active", accSession.outputClaimed(),
                "stop_pending", stopPending, "selector", MEDIA_SELECTOR);
    }

    private void clearError() {
        error = "";
    }

    private void emitConfig(String reason) {
        emit("music_runtime_config", "enabled", enabled,
                "capture_focus_on_open", captureFocusOnOpen,
                "engine_visualization", engineVisualizationEnabled,
                "source_event", reason, "awake", awake,
                "callback_registered", callbackRegistered,
                "playback_active", mediaActive, "session_active", accSession.outputClaimed(),
                "stop_pending", stopPending, "error", error);
    }

    private void emitStatus(String reason) {
        emit("music_runtime_status",
                "source_event", reason, "enabled", enabled, "awake", awake,
                "capture_focus_on_open", captureFocusOnOpen,
                "engine_visualization", engineVisualizationEnabled,
                "callback_registered", callbackRegistered,
                "playback_active", mediaActive,
                "session_active", accSession.outputClaimed(),
                "acc_state", accStateName(),
                "stop_pending", stopPending,
                "selector", MEDIA_SELECTOR,
                "stop_debounce_ms", STOP_DEBOUNCE_MS,
                "error", error);
    }

    static boolean hasMediaPlayback(List<AudioPlaybackConfiguration> configurations) {
        return hasMediaPlayback(configurations, false);
    }

    static boolean hasMediaPlayback(
            List<AudioPlaybackConfiguration> configurations, boolean engineVisualizationEnabled) {
        if (configurations == null) return false;
        for (AudioPlaybackConfiguration configuration : configurations) {
            if (configuration == null) continue;
            AudioAttributes attributes = configuration.getAudioAttributes();
            if (attributes != null
                    && MusicPlaybackSource.isEligibleForVisualization(
                            configuration, engineVisualizationEnabled)
                    && isMediaPlayback(isActive(configuration),
                            attributes.getUsage(), attributes.getContentType())) return true;
        }
        return false;
    }

    private void reportSourceTagCapability(String reason) {
        boolean identity = MusicPlaybackSource.playerIdentityAvailable();
        boolean tags = MusicPlaybackSource.sourceTagsAvailable();
        String status = identity + ":" + tags;
        if (lastSourceFilterStatus.equals(status)) return;
        lastSourceFilterStatus = status;
        emit("music_source_filter_status", "available", identity,
                "classification", identity ? "owned_player_id" : "source_tags_unverified",
                "tag_api_available", tags,
                "source_event", reason,
                "engine_visualization_enabled", engineVisualizationEnabled);
    }

    static boolean isMediaPlayback(boolean active, int usage, int contentType) {
        return active && isMusicAttributes(usage, contentType);
    }

    static boolean isMusicAttributes(int usage, int contentType) {
        if (usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
                || contentType == OEM_CONTENT_TYPE_NAVI) return false;
        return usage == AudioAttributes.USAGE_MEDIA
                || contentType == AudioAttributes.CONTENT_TYPE_MUSIC;
    }

    static boolean shouldStartOutput(
            boolean enabled, boolean awake, boolean callbackRegistered,
            boolean mediaActive, boolean outputActive) {
        return enabled && awake && callbackRegistered && mediaActive && !outputActive;
    }

    static boolean shouldRegisterPlaybackObserver(
            boolean enabled, boolean callbackRegistered) {
        return enabled && !callbackRegistered;
    }

    static boolean shouldProcessPlayback(
            boolean enabled, boolean awake, boolean callbackRegistered) {
        return enabled && awake && callbackRegistered;
    }

    static boolean shouldRearmStopRetries(
            boolean enabled, boolean awake, boolean exhausted) {
        return enabled && awake && exhausted;
    }

    static boolean shouldScheduleStop(
            boolean outputActive, boolean mediaActive, boolean stopPending) {
        return outputActive && !mediaActive && !stopPending;
    }

    static boolean shouldScheduleStopRetry(boolean pending, int attempts) {
        return !pending && attempts < MAX_STOP_RETRIES;
    }

    static boolean shouldCancelStopRetry(
            boolean mediaActive, boolean enabled, boolean awake, boolean mustComplete) {
        return !mustComplete && mediaActive && enabled && awake;
    }

    private static boolean isActive(AudioPlaybackConfiguration configuration) {
        try {
            Method isActive = configuration.getClass().getMethod("isActive");
            return Boolean.TRUE.equals(isActive.invoke(configuration));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void runOnHandler(Runnable action) {
        if (Looper.myLooper() == handler.getLooper()) action.run();
        else handler.post(action);
    }

    private void emit(String kind, Object... fields) {
        eventSink.accept(kind, fields);
    }

    private static void selfCheck() {
        if (!isMediaPlayback(
                        true, AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_UNKNOWN)
                || isMediaPlayback(
                        false, AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC)
                || !isMusicAttributes(
                        AudioAttributes.USAGE_UNKNOWN, AudioAttributes.CONTENT_TYPE_MUSIC)
                || isMusicAttributes(
                        AudioAttributes.USAGE_ALARM, AudioAttributes.CONTENT_TYPE_SONIFICATION)) {
            throw new IllegalStateException("Music playback filter self-check failed");
        }
    }

    private static String summary(Throwable error) {
        Throwable root = error;
        while (root instanceof InvocationTargetException && root.getCause() != null) {
            root = root.getCause();
        }
        String message = root.getMessage();
        return root.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }
}
