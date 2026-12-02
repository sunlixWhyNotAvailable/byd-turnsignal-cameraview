package com.byd.extend;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Display;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;

final class ClusterFullscreenController {
    // Old attempt markers cannot distinguish a successful command from a failed bind.
    private static final String PREF_SUCCEEDED_SESSION = "cluster_fullscreen_succeeded_session";
    private static final String PREF_SUCCEEDED_BOOT = "cluster_fullscreen_succeeded_boot";
    private static final String PREF_SUCCEEDED_DISPLAY = "cluster_fullscreen_succeeded_display";
    private static final int TARGET_REAR_LEFT = 1;
    private static final int TARGET_REAR_RIGHT = 1 << 1;
    private static final int TARGET_FRONT_LEFT = 1 << 2;
    private static final int TARGET_FRONT_RIGHT = 1 << 3;
    private static final int TARGET_MIRROR = 1 << 4;
    private static final int TARGET_REVERSE = 1 << 5;
    private static final int TARGET_DISTANCE = 1 << 6;
    private static final int TARGET_REVERSE_SHOW = 1 << 7;
    static final String PREF_AUTO_ENABLED = "cluster_auto_fullscreen_enabled";
    static final boolean DEFAULT_AUTO_ENABLED = true;
    static final String PREF_REVERSE_AUTO_SWITCH = "reverse_cluster_auto_switch_enabled";
    static final boolean DEFAULT_REVERSE_AUTO_SWITCH = false;
    private static final long[] RETRY_DELAYS_MS = {1_000, 3_000, 10_000};
    private static final long[] REVERSE_SHOW_RETRY_DELAYS_MS = {1_000, 3_000};

    private final Context context;
    private final SharedPreferences settings;
    private final BiConsumer<String, Object[]> eventSink;
    private final Handler handler;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final DisplayManager displays;
    private final long bootId;
    private long awakeSessionId = -1;
    private boolean interactive;
    private boolean vehiclePowerKnown;
    private boolean vehiclePowerOff;
    private int consecutiveFailedPowerReads;
    private long vehiclePowerSourceEpoch = -1;
    private long vehiclePowerRevision = -1;
    private boolean displayObserved;
    private boolean displayWasReady;
    private String lastGate = "";
    private boolean stopped;
    private long generation, trackedSession = -1;
    private int trackedDisplay = -1, trackedTargetMask = -1;
    private boolean eligibleNow, inFlight;
    private final Attempts attempts = new Attempts();
    // One reverse show lasts from the session-policy start edge until it is no longer eligible.
    private boolean reverseShowActive, reverseShowPending;
    private String lastDistanceError = "";
    private String lastSettingsSnapshot = "";
    private CancellationSignal inFlightCancellation;
    private Runnable pendingRetry;
    private final DisplayManager.DisplayListener displayListener =
            new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int id) { displayChanged(); }
                @Override public void onDisplayRemoved(int id) { displayChanged(); }
                @Override public void onDisplayChanged(int id) { displayChanged(); }
            };

    ClusterFullscreenController(
            Context context, SharedPreferences settings, Handler handler,
            BiConsumer<String, Object[]> eventSink) {
        this.context = context.getApplicationContext();
        this.settings = settings;
        this.eventSink = eventSink;
        this.handler = handler;
        bootId = readBootId();
        displays = (DisplayManager) this.context.getSystemService(Context.DISPLAY_SERVICE);
        if (displays != null) displays.registerDisplayListener(displayListener, handler);
    }

    synchronized void acceptEvent(String line) {
        if (line == null || stopped) return;
        String kind = "";
        String trigger = null;
        try {
            JSONObject event = new JSONObject(line);
            kind = event.optString("kind");
            if ("shell_power_state".equals(kind)) {
                awakeSessionId = event.optLong("awake_session_id", -1);
                interactive = event.optBoolean("interactive", false);
                trigger = "power_state";
            } else if ("camera_vehicle_power_state".equals(kind)) {
                Object knownValue = event.opt("known");
                Object offValue = event.opt("off");
                Object failureCountValue = event.opt("consecutive_failed_reads");
                Object sourceEpochValue = event.opt("source_epoch");
                Object revisionValue = event.opt("revision");
                if (!(knownValue instanceof Boolean) || !(offValue instanceof Boolean)
                        || !(failureCountValue instanceof Number)
                        || !(sourceEpochValue instanceof Number)
                        || !(revisionValue instanceof Number)) {
                    throw new IllegalArgumentException("camera Power state fields missing");
                }
                boolean known = (Boolean) knownValue;
                boolean off = (Boolean) offValue;
                int failures = ((Number) failureCountValue).intValue();
                long sourceEpoch = ((Number) sourceEpochValue).longValue();
                long revision = ((Number) revisionValue).longValue();
                if (sourceEpoch < 0 || revision < 0 || off && !known
                        || failures < 0 || failures > 5
                        || known && failures == 5) {
                    throw new IllegalArgumentException("camera Power state out of range");
                }
                if (sourceEpoch < vehiclePowerSourceEpoch
                        || sourceEpoch == vehiclePowerSourceEpoch
                        && revision < vehiclePowerRevision) return;
                if (sourceEpoch == vehiclePowerSourceEpoch && revision == vehiclePowerRevision
                        && (known != vehiclePowerKnown || off != vehiclePowerOff
                        || failures != consecutiveFailedPowerReads)) {
                    throw new IllegalArgumentException(
                            "camera Power decision changed without a new revision");
                }
                vehiclePowerKnown = known;
                vehiclePowerOff = off;
                consecutiveFailedPowerReads = failures;
                vehiclePowerSourceEpoch = sourceEpoch;
                vehiclePowerRevision = revision;
                trigger = "vehicle_power_state";
            } else if ("reverse_camera_decision".equals(kind)) {
                Object startedValue = event.opt("started");
                Object eligibleValue = event.opt("eligible");
                if (!(startedValue instanceof Boolean) || !(eligibleValue instanceof Boolean)) {
                    throw new IllegalArgumentException("reverse decision fields missing");
                }
                // A disabled reverse runtime repeats started=true; latch it to one show.
                if ((Boolean) startedValue && !reverseShowActive) {
                    reverseShowActive = true;
                    reverseShowPending = true;
                    attempts.startShow();
                    trigger = "reverse_show_started";
                } else if (!(Boolean) eligibleValue && reverseShowActive) {
                    reverseShowActive = false;
                    reverseShowPending = false;
                    trigger = "reverse_show_ended";
                }
            }
        } catch (Throwable error) {
            emit("cluster_fullscreen_error", "stage", "parse_event",
                    "event", kind, "error", ClusterFullscreenProtocol.stackTrace(error));
            return;
        }
        if (trigger != null) {
            try { evaluate(trigger); }
            catch (Throwable error) {
                emit("cluster_fullscreen_error", "stage", "evaluate", "trigger", trigger,
                        "event", kind, "error", ClusterFullscreenProtocol.stackTrace(error));
            }
        }
    }

    synchronized void settingsChanged() {
        if (!stopped) evaluate("settings_changed");
    }

    private synchronized void displayChanged() {
        if (!stopped) evaluate("display_changed");
    }

    synchronized void shutdown() {
        stopped = true;
        generation++;
        cancelRetry();
        cancelInFlight();
        if (displays != null) displays.unregisterDisplayListener(displayListener);
        worker.shutdownNow();
    }

    private void evaluate(String trigger) {
        if (stopped) return;
        boolean rearEnabled = settings.getBoolean(
                BlindSpotOverlayController.PREF_ENABLED, false);
        boolean frontEnabled = settings.getBoolean(
                BlindSpotOverlayController.PREF_FRONT_ENABLED, false);
        int rearLeftTarget = BlindSpotOverlayController.readTarget(
                settings, CameraProfile.of(CameraProfile.REAR_LEFT));
        int rearRightTarget = BlindSpotOverlayController.readTarget(
                settings, CameraProfile.of(CameraProfile.REAR_RIGHT));
        int frontLeftTarget = BlindSpotOverlayController.readTarget(
                settings, CameraProfile.of(CameraProfile.FRONT_LEFT));
        int frontRightTarget = BlindSpotOverlayController.readTarget(
                settings, CameraProfile.of(CameraProfile.FRONT_RIGHT));
        boolean reverseEnabled = settings.getBoolean(
                ReverseCameraController.PREF_ENABLED, ReverseCameraController.DEFAULT_ENABLED);
        RearviewMirrorSettings.Settings mirror = new RearviewMirrorSettings(settings).load();
        Display display = CameraDisplayTarget.resolve(context, CameraDisplayTarget.CLUSTER);
        int displayId = display == null ? -1 : display.getDisplayId();
        int displayState = display == null ? Display.STATE_UNKNOWN : display.getState();
        boolean displayReady = displayUsable(display != null, displayState);
        if (!displayReady && (!displayObserved || displayWasReady)) {
            // Re-arm after destination sleep/removal, including across service restarts.
            settings.edit().remove(PREF_SUCCEEDED_SESSION).apply();
        }
        displayObserved = true;
        displayWasReady = displayReady;
        long succeeded = settings.getLong(PREF_SUCCEEDED_SESSION, -1);
        long succeededBoot = settings.getLong(PREF_SUCCEEDED_BOOT, Long.MIN_VALUE);
        int succeededDisplay = settings.getInt(PREF_SUCCEEDED_DISPLAY, -1);
        boolean globalOn = settings.getBoolean(PREF_AUTO_ENABLED, DEFAULT_AUTO_ENABLED);
        boolean reverseVisibleCluster = reverseEnabled
                && ReverseCameraController.hasVisibleTarget(settings, CameraDisplayTarget.CLUSTER);
        boolean reverseSwitch = settings.getBoolean(
                PREF_REVERSE_AUTO_SWITCH, DEFAULT_REVERSE_AUTO_SWITCH);
        boolean showRequested = reverseShowPending && reverseVisibleCluster && reverseSwitch;
        boolean distanceCluster = distanceOnCluster();
        int baseMask = clusterTargetMask(
                        rearEnabled, rearLeftTarget, rearRightTarget,
                        frontEnabled, frontLeftTarget, frontRightTarget,
                        mirror.enabled, mirror.target,
                        distanceCluster, reverseVisibleCluster);
        String snapshot = globalOn + "/" + reverseSwitch + "/" + reverseEnabled + "/"
                + reverseVisibleCluster + "/" + distanceCluster + "/" + baseMask;
        if (!snapshot.equals(lastSettingsSnapshot)) {
            lastSettingsSnapshot = snapshot;
            emit("cluster_fullscreen_settings", "trigger", trigger,
                    "global_enabled", globalOn, "reverse_switch", reverseSwitch,
                    "reverse_enabled", reverseEnabled,
                    "reverse_visible_cluster", reverseVisibleCluster,
                    "distance_cluster", distanceCluster, "target_mask", baseMask);
        }
        if ("reverse_show_started".equals(trigger)) {
            emit("cluster_fullscreen_reverse_show", "requested", showRequested,
                    "reason", reverseShowReason(reverseSwitch, reverseEnabled, reverseVisibleCluster),
                    "awake_session_id", awakeSessionId);
        }
        int targetMask = (globalOn ? baseMask : 0) | (showRequested ? TARGET_REVERSE_SHOW : 0);
        boolean eligible = targetMask != 0;
        boolean ready = eligible && displayReady && interactive && awakeSessionId >= 0
                && !(vehiclePowerKnown && vehiclePowerOff);
        attempts.scope(awakeSessionId, displayId, globalOn ? baseMask : 0,
                displayReady && interactive && awakeSessionId >= 0
                        && !(vehiclePowerKnown && vehiclePowerOff));
        if (trackedSession != awakeSessionId || trackedDisplay != displayId
                || trackedTargetMask != targetMask || eligibleNow != ready) {
            generation++;
            cancelRetry();
            cancelInFlight();
            trackedSession = awakeSessionId;
            trackedDisplay = displayId;
            trackedTargetMask = targetMask;
            eligibleNow = ready;
        }
        // A reverse show requests once per show, even after this session already succeeded.
        boolean needsCommand = showRequested ? ready : shouldAttempt(ready, displayReady,
                awakeSessionId, succeeded, bootId, succeededBoot, displayId, succeededDisplay);
        boolean terminal = attempts.finished(showRequested);
        String gate = !eligible ? (globalOn ? "no_enabled_cluster_target" : "disabled_by_setting")
                : !displayReady ? "waiting_for_cluster_display"
                : vehiclePowerKnown && vehiclePowerOff ? "vehicle_power_off"
                : awakeSessionId < 0 ? "waiting_for_power_state"
                : !interactive ? "waiting_for_wake"
                : !needsCommand ? "already_succeeded"
                : inFlight ? "in_flight"
                : pendingRetry != null ? "waiting_for_retry"
                : terminal ? "attempts_finished" : "request";
        if (!gate.equals(lastGate)) {
            lastGate = gate;
            emit("cluster_fullscreen_gate", "reason", gate, "trigger", trigger,
                    "boot_id", bootId, "awake_session_id", awakeSessionId,
                    "shell_interactive", interactive, "display_id", displayId,
                    "display_state", displayState, "vehicle_power_known", vehiclePowerKnown,
                    "vehicle_power_off", vehiclePowerOff,
                    "consecutive_failed_power_reads", consecutiveFailedPowerReads,
                    "mirror_hidden", mirror.manualHidden,
                    "global_enabled", globalOn, "reverse_show", showRequested);
        }
        if (!needsCommand || inFlight || pendingRetry != null || terminal) {
            return;
        }
        boolean forShow = showRequested;
        long session = awakeSessionId;
        long attemptGeneration = generation;
        inFlight = true;
        int attempt = attempts.next(forShow, globalOn && baseMask != 0);
        CancellationSignal cancellation = new CancellationSignal();
        inFlightCancellation = cancellation;
        emit("cluster_fullscreen", "state", "requested",
                "attempt", attempt,
                "awake_session_id", session, "trigger", trigger,
                "boot_id", bootId, "display_id", displayId,
                "display_state", displayState, "shell_interactive", interactive,
                "mirror_hidden", mirror.manualHidden,
                "global_enabled", globalOn, "reverse_show", forShow,
                "protocol", ClusterFullscreenProtocol.protocolForTest(),
                "operation", ClusterFullscreenProtocol.operationForTest());
        worker.execute(() -> {
            ClusterFullscreenProtocol.Result result = ClusterFullscreenProtocol.dispatch(
                    context, () -> isCurrentAttempt(attemptGeneration), cancellation);
            long completedAt = SystemClock.uptimeMillis();
            handler.post(() -> finishAttempt(attemptGeneration, session, displayId, attempt,
                    completedAt, forShow, result));
        });
    }

    private boolean distanceOnCluster() {
        try {
            DistanceWidgetSettings distance = DistanceWidgetStore.read(settings);
            lastDistanceError = "";
            // The widget's visibility button only hides it; it can be shown again in the same show.
            return distance.getEnabled() && distance.getTarget() == DistanceTarget.Cluster;
        } catch (Exception error) { // Kotlin decode can surface a checked JSONException.
            String text = ClusterFullscreenProtocol.stackTrace(error);
            if (!text.equals(lastDistanceError)) {
                lastDistanceError = text;
                emit("cluster_fullscreen_error", "stage", "read_distance_settings",
                        "error", text);
            }
            return false;
        }
    }

    private synchronized boolean isCurrentAttempt(long expectedGeneration) {
        return !stopped && eligibleNow && !(vehiclePowerKnown && vehiclePowerOff)
                && generation == expectedGeneration;
    }

    private synchronized void finishAttempt(long expectedGeneration, long session, int displayId,
            int attempt, long completedAt, boolean forShow, ClusterFullscreenProtocol.Result result) {
        inFlight = false;
        inFlightCancellation = null;
        boolean current = isCurrentAttempt(expectedGeneration);
        long retryDelay = current && result.retryable ? retryDelay(attempt, forShow) : -1;
        emit("cluster_fullscreen", "state", result.state(), "awake_session_id", session,
                "boot_id", bootId, "display_id", displayId, "attempt", attempt,
                "error", result.error, "stale", !current,
                "retry_in_session", retryDelay >= 0, "retry_delay_ms", retryDelay);
        if (!current) {
            evaluate("stale_attempt_finished");
            return;
        }
        if (result.succeeded()) {
            settings.edit().putLong(PREF_SUCCEEDED_SESSION, session)
                    .putLong(PREF_SUCCEEDED_BOOT, bootId)
                    .putInt(PREF_SUCCEEDED_DISPLAY, displayId).apply();
        } else if (retryDelay >= 0) {
            pendingRetry = () -> {
                synchronized (ClusterFullscreenController.this) {
                    if (!isCurrentAttempt(expectedGeneration)) return;
                    pendingRetry = null;
                    evaluate("bind_retry");
                }
            };
            handler.postDelayed(pendingRetry, Math.max(0, completedAt + retryDelay - SystemClock.uptimeMillis()));
        } else attempts.finish(forShow);
        // No second request within the same show after success or exhausted show retries.
        if (forShow && pendingRetry == null) {
            reverseShowPending = false;
            // Completing this show must not re-arm the global series through a mask change.
            trackedTargetMask &= ~TARGET_REVERSE_SHOW;
        }
        evaluate("attempt_finished");
    }

    static String reverseShowReason(boolean switchOn, boolean reverseEnabled, boolean visibleCluster) {
        if (!switchOn) return "switch_off";
        if (!reverseEnabled) return "reverse_disabled";
        return visibleCluster ? "request" : "no_cluster_element";
    }

    static long retryDelay(int attempt, boolean reverseShow) {
        long[] delays = reverseShow ? REVERSE_SHOW_RETRY_DELAYS_MS : RETRY_DELAYS_MS;
        return attempt >= 1 && attempt <= delays.length ? delays[attempt - 1] : -1;
    }

    /** The per-show request can be cancelled without replenishing the awake-session budget. */
    static final class Attempts {
        private long session = Long.MIN_VALUE;
        private int display = -1, targets;
        private boolean ready, globalDone, showDone;
        private int global, show;

        void scope(long nextSession, int nextDisplay, int nextTargets, boolean nextReady) {
            if (session != nextSession || display != nextDisplay || targets != nextTargets
                    || ready != nextReady) {
                global = show = 0;
                globalDone = showDone = false;
                session = nextSession; display = nextDisplay; targets = nextTargets; ready = nextReady;
            }
        }

        void startShow() { show = 0; showDone = false; }

        int next(boolean forShow, boolean globalRequested) {
            if (!forShow || globalRequested) global++;
            return forShow ? ++show : global;
        }

        boolean finished(boolean forShow) {
            return forShow ? showDone || show > REVERSE_SHOW_RETRY_DELAYS_MS.length
                    : globalDone || global > RETRY_DELAYS_MS.length;
        }

        void finish(boolean forShow) {
            if (forShow) showDone = true;
            // The same completed command already served the global request; no fresh series.
            if (!forShow || global != 0) globalDone = true;
        }
    }

    private void cancelRetry() {
        if (pendingRetry != null) handler.removeCallbacks(pendingRetry);
        pendingRetry = null;
    }

    private void cancelInFlight() {
        if (inFlightCancellation != null) inFlightCancellation.cancel();
    }

    static boolean shouldAttempt(
            boolean enabled, int leftTarget, int rightTarget,
            boolean displayReady, long sessionId, long attemptedSessionId) {
        return shouldAttempt(enabled && (leftTarget == CameraDisplayTarget.CLUSTER
                        || rightTarget == CameraDisplayTarget.CLUSTER),
                displayReady, sessionId, attemptedSessionId);
    }

    static int clusterTargetMask(
            boolean rearEnabled, int rearLeftTarget, int rearRightTarget,
            boolean frontEnabled, int frontLeftTarget, int frontRightTarget,
            boolean mirrorEnabled, int mirrorTarget,
            boolean distanceCluster, boolean reverseVisibleCluster) {
        int mask = 0;
        if (rearEnabled && rearLeftTarget == CameraDisplayTarget.CLUSTER)
            mask |= TARGET_REAR_LEFT;
        if (rearEnabled && rearRightTarget == CameraDisplayTarget.CLUSTER)
            mask |= TARGET_REAR_RIGHT;
        if (frontEnabled && frontLeftTarget == CameraDisplayTarget.CLUSTER)
            mask |= TARGET_FRONT_LEFT;
        if (frontEnabled && frontRightTarget == CameraDisplayTarget.CLUSTER)
            mask |= TARGET_FRONT_RIGHT;
        if (mirrorEnabled && mirrorTarget == CameraDisplayTarget.CLUSTER) mask |= TARGET_MIRROR;
        if (distanceCluster) mask |= TARGET_DISTANCE;
        if (reverseVisibleCluster) mask |= TARGET_REVERSE;
        return mask;
    }

    static boolean shouldAttempt(
            boolean eligible, boolean displayReady,
            long sessionId, long attemptedSessionId) {
        return eligible && displayReady && sessionId >= 0 && sessionId != attemptedSessionId;
    }

    static boolean displayUsable(boolean present, int state) {
        // Match camera preparation: an OEM UNKNOWN state is not a confirmed OFF state.
        return present && state != Display.STATE_OFF;
    }

    static boolean shouldAttempt(boolean eligible, boolean displayReady,
            long sessionId, long attemptedSessionId, long bootId, long attemptedBootId,
            int displayId, int attemptedDisplayId) {
        return shouldAttempt(eligible, displayReady, sessionId,
                bootId == attemptedBootId && displayId == attemptedDisplayId
                        ? attemptedSessionId : -1);
    }

    private long readBootId() {
        try {
            int count = Settings.Global.getInt(context.getContentResolver(),
                    Settings.Global.BOOT_COUNT, -1);
            if (count >= 0) return count;
        } catch (RuntimeException error) {
            emit("cluster_fullscreen_error", "stage", "read_boot_count", "error", summary(error));
        }
        // If an OEM omits BOOT_COUNT, deduplicate within this controller lifetime only.
        return -System.currentTimeMillis();
    }

    private void emit(String kind, Object... fields) {
        eventSink.accept(kind, fields);
    }

    private static String summary(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }
}
