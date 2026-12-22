package com.byd.extend;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

final class MusicMetadataRuntime {
    static final long PUBLISH_DEBOUNCE_MS = 750;
    static final long SESSION_REPAIR_DEBOUNCE_MS = PUBLISH_DEBOUNCE_MS;
    static final long PROGRESS_REFRESH_INTERVAL_MS = 1_000;
    static final long MEDIA_KEY_HANDOFF_TIMEOUT_MS = 300;
    static final int SOURCE_THIRD_PARTY = 26;
    static final int DEVICE_AUDIO = 1002;
    static final int DEVICE_INSTRUMENT = 1007;
    private static final int MUSIC_PLAYING = 1;
    private static final int MUSIC_PAUSED = 2;
    private static final int RADIO_OFF = 2;
    private static final int MAX_TEXT_BYTES = 254;
    private static final Set<String> OEM_MANAGED_PACKAGES = new HashSet<>(Arrays.asList(
            "android",
            "com.android.server.telecom",
            "com.android.bluetooth",
            "com.byd.mediacenter",
            "com.byd.videoplay.youku",
            "com.byd.videoplay.youku.fse",
            "com.byd.videoplay",
            "com.byd.videoplay.fse",
            "com.byd.videoplay.hd",
            "com.tencent.qqmusiccar",
            "com.tencent.qqmusictv",
            "com.tencent.qqmusic",
            "com.netease.cloudmusic",
            "com.netease.cloudmusic.iot",
            "com.netease.cloudmusic.tv",
            "com.ximalaya.ting.android.car.byd",
            "com.ximalaya.ting.android",
            "bubei.tingshu.hd",
            "com.kugou.android.auto",
            "com.kugou.android",
            "cn.kuwo.kwmusiccar",
            "cn.kuwo.player",
            "cn.wenyu.bodian",
            "app.podcast.cosmos",
            "cmgyunting.vehicleplayer.cnr",
            "com.byd.synclink",
            "com.huawei.dmsdpdevice"));

    private final Context context;
    private final Handler handler;
    private final BiConsumer<String, Object[]> eventSink;
    private final BiConsumer<String, Runnable> eventReconciler;
    private final AudioManager audioManager;
    private final ActivityManager activityManager;
    private final MusicArtworkRuntime artwork;
    private final ExecutorService writerExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "byd-music-metadata");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<MediaSession.Token, SessionBinding> sessions = new HashMap<>();
    private final Map<Integer, PendingMediaKey> pendingMediaKeys = new HashMap<>();
    private final MusicMediaKeyPolicy.Selection mediaSelection = new MusicMediaKeyPolicy.Selection();
    private final MediaSessionManager.OnActiveSessionsChangedListener sessionListener;
    private final Runnable publishRunnable = this::publishSelectedSession;
    private final Runnable progressRunnable = this::refreshPlayingProgress;
    private final Runnable receiverFallbackRunnable = this::onReceiverFallbackTimeout;

    private MediaSessionManager sessionManager;
    private Context mediaContext;
    private Method currentFocusPackage;
    private BydMediaWriter writer;
    private boolean enabled;
    private boolean showArtwork;
    private boolean showPlayerIcon;
    private boolean captureFocusOnOpen = true;
    private boolean awake;
    private boolean observersStarted;
    private boolean publishPending;
    private boolean forcePending;
    private boolean published;
    private boolean writeInFlight;
    private volatile boolean terminalStop;
    private int lifecycleGeneration;
    private int progressGeneration;
    private SessionBinding progressSession;
    private final ProgressCache progressCache = new ProgressCache();
    private MediaSession.Token selectedToken;
    private String pendingReason = "";
    private String lastFocusPackage = "";
    private String lastPublishedPackage = "";
    private String lastFingerprint = "";
    private String lastMetadataFingerprint = "";
    private String error = "";
    private WriteRequest queuedWrite;
    private ReceiverFallbackAttempt receiverFallback;

    MusicMetadataRuntime(
            Context context, Handler handler, BiConsumer<String, Object[]> eventSink,
            BiConsumer<String, Runnable> eventReconciler) {
        this(context, handler, eventSink, eventReconciler,
                (AudioManager) context.getSystemService(Context.AUDIO_SERVICE),
                (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE));
    }

    MusicMetadataRuntime(
            Context context, Handler handler, BiConsumer<String, Object[]> eventSink,
            BiConsumer<String, Runnable> eventReconciler,
            AudioManager audioManager, ActivityManager activityManager) {
        this.context = context;
        this.handler = handler;
        this.eventSink = eventSink;
        this.eventReconciler = eventReconciler;
        this.artwork = new MusicArtworkRuntime(context, eventSink);
        sessionListener = controllers -> {
            try {
                observeReceiverFallbackSessions(controllers);
                eventReconciler.accept("sessions_callback", () -> {
                    try {
                        replaceSessions(controllers, "sessions_callback");
                    } catch (Throwable failure) {
                        cancelReceiverFallback("session_observation_error");
                        setError("session_callback", failure, "sessions_callback");
                    }
                });
            } catch (Throwable failure) {
                cancelReceiverFallback("session_observation_error");
                setError("session_callback", failure, "sessions_callback");
            }
        };
        this.audioManager = audioManager;
        this.activityManager = activityManager;
    }

    void configure(boolean value, boolean artworkEnabled, boolean iconEnabled) {
        runOnHandler(() -> {
            if (terminalStop) return;
            boolean disableMetadata = enabled && !value;
            enabled = value;
            showArtwork = artworkEnabled;
            showPlayerIcon = iconEnabled;
            artwork.configure(artworkEnabled, iconEnabled);
            if (disableMetadata) {
                cancelReceiverFallback("metadata_disabled");
                releaseAllMediaKeys("metadata_disabled");
                mediaSelection.clear();
                lifecycleGeneration++;
                cancelProgressRefresh();
                queuedWrite = null;
                if (awake) cleanupOwnedCard("metadata_disabled");
            }
            if (outputsEnabled()) {
                artwork.reset();
                startObservers("configure");
                schedulePublish("configure", true);
            } else stopObservers("disabled", awake);
            emit("music_metadata_config", "enabled", enabled, "awake", awake,
                    "artwork", showArtwork, "player_icon", showPlayerIcon,
                    "observer_active", observersStarted, "error", error);
        });
    }

    private boolean outputsEnabled() { return enabled || showArtwork || showPlayerIcon; }

    Set<String> playingPackages() {
        Set<String> result = new HashSet<>();
        if (!observersStarted || !awake) return result;
        for (SessionBinding session : sessions.values()) {
            if (!session.destroyed && session.playbackState != null
                    && session.playbackState.getState() == PlaybackState.STATE_PLAYING)
                result.add(session.packageName);
        }
        return result;
    }

    void setCaptureFocusOnOpen(boolean value) {
        runOnHandler(() -> {
            if (captureFocusOnOpen == value) return;
            captureFocusOnOpen = value;
            if (!value) {
                cancelReceiverFallback("capture_disabled");
                releaseAllMediaKeys("capture_disabled");
                mediaSelection.clear();
            }
            emit("music_media_key_config", "capture_focus_on_open", value,
                    "enabled", enabled, "awake", awake);
        });
    }

    void noteForegroundPackage(String packageName) {
        runOnHandler(() -> {
            mediaSelection.opened(packageName, false);
            if (!enabled || !captureFocusOnOpen || !awake || !observersStarted) return;
            refreshSessions("player_open");
            considerOpenedPlayer();
        });
    }

    private void considerOpenedPlayer() {
        if (!enabled || !captureFocusOnOpen || !awake) return;
        String candidate = mediaSelection.foreground;
        if (!MusicMediaKeyPolicy.isValidPackage(candidate)) return;
        String previous = mediaSelection.player;
        boolean capable = controlSession(candidate, 0) != null
                || isLiveMediaProcess(candidate, true) && mediaReceiver(candidate) != null;
        mediaSelection.opened(candidate, capable);
        if (!previous.equals(mediaSelection.player)) {
            cancelReceiverFallback("target_changed");
            emit("music_media_target", "package", mediaSelection.player, "previous", previous);
        }
    }

    private SessionBinding controlSession(String packageName, int keyCode) {
        SessionBinding best = null;
        for (SessionBinding binding : sessions.values()) {
            if (binding.destroyed || !binding.packageName.equals(packageName)) continue;
            try { binding.playbackState = binding.controller.getPlaybackState(); }
            catch (RuntimeException dead) { continue; }
            PlaybackState state = binding.playbackState;
            long actions = state == null ? 0 : state.getActions();
            if (!MusicMediaKeyPolicy.isPlayer(actions)
                    || keyCode != 0 && !MusicMediaKeyPolicy.supports(actions, keyCode)) continue;
            if (best == null || binding.score() > best.score()) best = binding;
        }
        return best;
    }

    private ComponentName mediaReceiver(String packageName) {
        if (!MusicMediaKeyPolicy.isValidPackage(packageName)) return null;
        try {
            PackageManager pm = context.getPackageManager();
            if ((pm.getApplicationInfo(packageName, 0).flags & ApplicationInfo.FLAG_STOPPED) != 0) return null;
            List<ResolveInfo> receivers = pm.queryBroadcastReceivers(
                    new Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(packageName), 0);
            ComponentName selected = null;
            for (ResolveInfo resolved : receivers) {
                ActivityInfo info = resolved.activityInfo;
                if (info == null || !packageName.equals(info.packageName) || !info.exported
                        || !info.enabled || !info.applicationInfo.enabled) continue;
                if (info.permission != null && context.checkSelfPermission(info.permission)
                        != PackageManager.PERMISSION_GRANTED) continue;
                if (selected != null) return null; // Ambiguous endpoints must not receive duplicate commands.
                selected = new ComponentName(info.packageName, info.name);
            }
            return selected;
        } catch (RuntimeException | PackageManager.NameNotFoundException failure) {
            logFailure("media_button_receiver", failure);
            return null;
        }
    }

    private boolean isLiveMediaProcess(String packageName, boolean requireForeground) {
        if (activityManager == null || !MusicMediaKeyPolicy.isValidPackage(packageName)) return false;
        try {
            if ((context.getPackageManager().getApplicationInfo(packageName, 0).flags
                    & ApplicationInfo.FLAG_STOPPED) != 0) return false;
            List<ActivityManager.RunningAppProcessInfo> processes = activityManager.getRunningAppProcesses();
            if (processes == null) return false;
            for (ActivityManager.RunningAppProcessInfo process : processes) {
                if (process == null || requireForeground && process.importance
                        > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) continue;
                if (packageName.equals(process.processName)) return true;
                if (process.pkgList != null && Arrays.asList(process.pkgList).contains(packageName)) return true;
            }
        } catch (RuntimeException | PackageManager.NameNotFoundException failure) {
            logFailure("live_media_process", failure);
        }
        return false;
    }

    boolean dispatchMediaKey(String foregroundPackage, int rawKeyCode, int action,
            int repeatCount, long downTime, long eventTime) {
        if (!MusicMediaKeyPolicy.isValidCommand(foregroundPackage, rawKeyCode,
                action, repeatCount, downTime, eventTime)) return false;
        if (Looper.myLooper() == handler.getLooper()) {
            return dispatchMediaKeyOnHandler(foregroundPackage, rawKeyCode, action,
                    repeatCount, downTime, eventTime);
        }
        AtomicInteger state = new AtomicInteger(); // queued, running, completed, cancelled
        AtomicBoolean result = new AtomicBoolean();
        CountDownLatch complete = new CountDownLatch(1);
        boolean posted = handler.post(() -> {
            if (!state.compareAndSet(0, 1)) return;
            result.set(dispatchMediaKeyOnHandler(foregroundPackage, rawKeyCode, action,
                    repeatCount, downTime, eventTime));
            state.set(2);
            complete.countDown();
        });
        if (!posted) return false;
        try {
            if (complete.await(MEDIA_KEY_HANDOFF_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return result.get();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        // Cancel a not-yet-started command; an in-flight command is consumed conservatively
        // so timeout cannot fall through to stock after the MediaSession receives its DOWN.
        if (state.compareAndSet(0, 3)) return false;
        return state.get() == 1 || result.get();
    }

    private boolean dispatchMediaKeyOnHandler(String foregroundPackage, int rawKeyCode,
            int action, int repeatCount, long downTime, long eventTime) {
        int keyCode = MusicMediaKeyPolicy.standardKeyCode(rawKeyCode);
        PendingMediaKey pending = pendingMediaKeys.get(keyCode);
        try {
            if (action == android.view.KeyEvent.ACTION_UP) {
                if (pending == null || pending.downTime != downTime) return false;
                pendingMediaKeys.remove(keyCode);
                boolean dispatched = dispatchPendingMediaKey(pending,
                        android.view.KeyEvent.ACTION_UP, 0, downTime, eventTime);
                completeReceiverFallbackOriginalUp(pending, dispatched, eventTime);
                return true;
            }
            if (repeatCount > 0) {
                cancelReceiverFallback("key_repeat");
                if (pending == null || pending.downTime != downTime) return false;
                dispatchPendingMediaKey(pending,
                        android.view.KeyEvent.ACTION_DOWN, repeatCount, downTime, eventTime);
                return true;
            }
            cancelReceiverFallback("new_media_press");
            if (pending != null) {
                pendingMediaKeys.remove(keyCode);
                releaseMediaKey(pending, eventTime);
            }
            if (!enabled || !captureFocusOnOpen || !awake || !observersStarted) {
                return mediaKeyDecision(rawKeyCode, false, "disabled_or_unavailable");
            }
            mediaSelection.opened(foregroundPackage, false);
            considerOpenedPlayer();
            SessionBinding target = controlSession(mediaSelection.player, keyCode);
            boolean sessionObservationAvailable = true;
            if (mediaSelection.needsSessionRefresh(target != null)) {
                sessionObservationAvailable = refreshSessionsOnHandler("media_key");
                considerOpenedPlayer();
                target = controlSession(mediaSelection.player, keyCode);
            }
            String packageName = mediaSelection.player;
            if (!isLiveMediaProcess(packageName, false)) {
                return mediaKeyDecision(rawKeyCode, false, "player_closed_or_unavailable");
            }
            ComponentName receiver = null;
            if (target == null && controlSession(packageName, 0) == null
                    && mediaSelection.mayUseReceiver(packageName)) {
                receiver = mediaReceiver(packageName);
            }
            if (target == null && receiver == null) {
                return mediaKeyDecision(rawKeyCode, false, "no_supported_endpoint");
            }
            Map<Object, Integer> initialStates = null;
            boolean receiverFallbackEligible = receiver != null
                    && MusicMediaKeyPolicy.supportsReceiverFallback(keyCode);
            if (receiverFallbackEligible && sessionObservationAvailable) {
                try {
                    initialStates = receiverPlaybackStates(packageName);
                } catch (Throwable failure) {
                    sessionObservationAvailable = false;
                    setError("media_key_session_state", failure, "media_key");
                }
            }
            PendingMediaKey selected = new PendingMediaKey(target, receiver, packageName, keyCode, downTime);
            if (!dispatchPendingMediaKey(selected, android.view.KeyEvent.ACTION_DOWN, 0, downTime, eventTime)) {
                return mediaKeyDecision(rawKeyCode, false, "dispatch_rejected");
            }
            pendingMediaKeys.put(keyCode, selected);
            if (receiverFallbackEligible && sessionObservationAvailable) {
                startReceiverFallback(selected, initialStates);
            }
            return mediaKeyDecision(rawKeyCode, true, target == null ? "receiver" : "session");
        } catch (Throwable failure) {
            logFailure("dispatch_media_key", failure);
            return mediaKeyDecision(rawKeyCode, false, "dispatch_error:" + summary(failure));
        }
    }

    private boolean mediaKeyDecision(int key, boolean handled, String reason) {
        emit("music_media_key_route", "raw_key", key, "handled", handled, "reason", reason,
                "foreground", mediaSelection.foreground, "target", mediaSelection.player);
        return handled;
    }

    private boolean dispatchPendingMediaKey(PendingMediaKey pending, int action, int repeats,
            long downTime, long eventTime) {
        boolean dispatched = false;
        String failure = "";
        try {
            android.view.KeyEvent key = new android.view.KeyEvent(
                    downTime, eventTime, action, pending.keyCode, repeats);
            if (pending.binding != null && !pending.binding.destroyed) {
                dispatched = pending.binding.controller.dispatchMediaButtonEvent(key);
                if (!dispatched) failure = "session_rejected";
            } else if (pending.binding == null && pending.receiver != null
                    && mediaContext != null && isLiveMediaProcess(pending.packageName, false)) {
                sendMediaButtonBroadcast(mediaContext, new Intent(Intent.ACTION_MEDIA_BUTTON)
                        .setComponent(pending.receiver).putExtra(Intent.EXTRA_KEY_EVENT, key));
                dispatched = true;
            } else failure = "endpoint_unavailable";
        } catch (Throwable problem) {
            logFailure("dispatch_pending_media_key", problem);
            failure = summary(problem);
        }
        if (repeats == 0 || !dispatched) emit("music_media_key_dispatch",
                "endpoint", pending.binding != null ? "session" : "receiver",
                "target", pending.packageName, "receiver", pending.receiver == null ? ""
                        : pending.receiver.flattenToShortString(),
                "caller_package", mediaContext == null ? "" : mediaContext.getPackageName(),
                "caller_uid", android.os.Process.myUid(), "key_code", pending.keyCode,
                "action", action, "accepted", dispatched, "dispatched", dispatched,
                "delivery", pending.binding != null ? "session_api" : "broadcast_enqueued_only",
                "acknowledged", false,
                "temporary_fgs_allowlist_ms", pending.binding == null
                        && android.os.Build.VERSION.SDK_INT >= 31 && dispatched ? 10_000 : 0,
                "error", failure);
        return dispatched;
    }

    static void sendMediaButtonBroadcast(Context context, Intent intent) throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 31) {
            context.sendBroadcast(intent);
            return;
        }
        // Match MediaButtonReceiverHolder; permission enforcement remains in system_server.
        Class<?> optionsType = Class.forName("android.app.BroadcastOptions");
        Object options = optionsType.getMethod("makeBasic").invoke(null);
        optionsType.getMethod("setTemporaryAppAllowlist", long.class, int.class, int.class, String.class)
                .invoke(options, 10_000L, 0, 313, ""); // FGS_ALLOWED, MEDIA_BUTTON
        android.os.Bundle bundle = (android.os.Bundle) optionsType.getMethod("toBundle").invoke(options);
        Context.class.getMethod("sendBroadcast", Intent.class, String.class, android.os.Bundle.class)
                .invoke(context, intent, null, bundle);
    }

    private Map<Object, Integer> receiverPlaybackStates(String packageName) throws Throwable {
        Map<Object, Integer> states = new HashMap<>();
        for (SessionBinding binding : new ArrayList<>(sessions.values())) {
            if (binding.destroyed || !binding.packageName.equals(packageName)) continue;
            PlaybackState state = binding.controller.getPlaybackState();
            binding.playbackState = state;
            states.put(binding.token, state == null ? null : state.getState());
        }
        return states;
    }

    private void observeReceiverFallbackSessions(List<MediaController> controllers) {
        ReceiverFallbackAttempt attempt = receiverFallback;
        if (attempt == null || !attempt.policy.isActive()) return;
        if (controllers == null) {
            cancelReceiverFallback("session_observation_error");
            return;
        }
        Map<Object, Integer> states = new HashMap<>();
        try {
            for (MediaController controller : controllers) {
                if (controller == null) continue;
                String packageName = controller.getPackageName();
                if (!attempt.packageName.equals(packageName)) continue;
                MediaSession.Token token = controller.getSessionToken();
                if (token == null) throw new IllegalStateException("Session token unavailable");
                PlaybackState state = controller.getPlaybackState();
                SessionBinding binding = sessions.get(token);
                if (binding != null) binding.playbackState = state;
                states.put(token, state == null ? null : state.getState());
            }
        } catch (Throwable failure) {
            cancelReceiverFallback("session_observation_error");
            setError("media_key_session_observation", failure, "media_key_fallback");
            return;
        }
        if (attempt.policy.observeSessions(states)) {
            finishReceiverFallback(attempt, "observed_response", attempt.policy.cancelReason());
        }
    }

    private void observeReceiverFallbackPlaybackState(SessionBinding binding, PlaybackState state) {
        ReceiverFallbackAttempt attempt = receiverFallback;
        if (attempt == null || !attempt.packageName.equals(binding.packageName)) return;
        Integer stateValue = state == null ? null : state.getState();
        if (attempt.policy.observePlaybackState(binding.token, stateValue)) {
            finishReceiverFallback(attempt, "observed_response", attempt.policy.cancelReason());
        }
    }

    private void observeReceiverFallbackSessionDestroyed(SessionBinding binding) {
        ReceiverFallbackAttempt attempt = receiverFallback;
        if (attempt == null || !attempt.packageName.equals(binding.packageName)) return;
        if (attempt.policy.cancel("session_destroyed")) {
            finishReceiverFallback(attempt, "observed_response", "session_destroyed");
        }
    }

    private void startReceiverFallback(PendingMediaKey pending, Map<Object, Integer> initialStates) {
        ReceiverFallbackAttempt attempt = new ReceiverFallbackAttempt(
                pending.packageName, pending.receiver, pending.keyCode, pending.downTime,
                initialStates);
        receiverFallback = attempt;
        emit("music_media_receiver_fallback", "event", "attempt",
                "target", attempt.packageName,
                "receiver", attempt.receiver.flattenToShortString(),
                "key_code", pending.keyCode,
                "fallback_key_code", KeyEvent.KEYCODE_HEADSETHOOK,
                "timeout_ms", MusicMediaKeyPolicy.ReceiverFallback.TIMEOUT_MS);
        long elapsed = Math.max(0L, SystemClock.uptimeMillis() - pending.downTime);
        long delay = Math.max(0L, MusicMediaKeyPolicy.ReceiverFallback.TIMEOUT_MS - elapsed);
        if (!handler.postDelayed(receiverFallbackRunnable, delay)) {
            cancelReceiverFallback("timer_unavailable");
        }
    }

    private void completeReceiverFallbackOriginalUp(PendingMediaKey pending, boolean dispatched,
            long eventTime) {
        ReceiverFallbackAttempt attempt = receiverFallback;
        if (attempt == null || attempt.downTimeMs != pending.downTime
                || attempt.keyCode != pending.keyCode
                || !attempt.packageName.equals(pending.packageName)) return;
        if (!dispatched) {
            cancelReceiverFallback(isLiveMediaProcess(attempt.packageName, false)
                    ? "original_up_not_dispatched" : "player_process_dead");
            return;
        }
        if (attempt.policy.originalUp(eventTime)) {
            finishReceiverFallback(attempt, "cancelled", attempt.policy.cancelReason());
            return;
        }
        if (attempt.policy.shouldDispatch(SystemClock.uptimeMillis())) onReceiverFallbackTimeout();
    }

    private void onReceiverFallbackTimeout() {
        ReceiverFallbackAttempt attempt = receiverFallback;
        if (attempt == null || !attempt.policy.shouldDispatch(SystemClock.uptimeMillis())) return;
        if (!enabled || !awake || !observersStarted || sessionManager == null) {
            cancelReceiverFallback("observer_unavailable");
            return;
        }
        if (!isLiveMediaProcess(attempt.packageName, false)) {
            cancelReceiverFallback("player_process_dead");
            return;
        }
        try {
            List<MediaController> active = sessionManager.getActiveSessions(null);
            if (active == null) throw new IllegalStateException("Active sessions unavailable");
            observeReceiverFallbackSessions(active);
            if (receiverFallback != attempt) return;
            replaceSessions(active, "media_key_fallback_check");
        } catch (Throwable failure) {
            cancelReceiverFallback("session_observation_error");
            setError("media_key_fallback_refresh", failure, "media_key_fallback");
            return;
        }
        if (receiverFallback != attempt) return;
        if (hasUsableObservedSession(attempt.packageName, attempt.keyCode)) {
            if (attempt.policy.cancel("session_usable")) {
                finishReceiverFallback(attempt, "observed_response", "session_usable");
            }
            return;
        }
        if (!isLiveMediaProcess(attempt.packageName, false)) {
            cancelReceiverFallback("player_process_dead");
            return;
        }
        if (!attempt.packageName.equals(mediaSelection.player)) {
            cancelReceiverFallback("target_changed");
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (!attempt.policy.markDispatched(now)) return;
        PendingMediaKey fallback = new PendingMediaKey(null, attempt.receiver,
                attempt.packageName, KeyEvent.KEYCODE_HEADSETHOOK, now);
        boolean downDispatched = dispatchPendingMediaKey(
                fallback, KeyEvent.ACTION_DOWN, 0, now, now);
        if (!downDispatched) {
            finishReceiverFallback(attempt, "cancelled",
                    isLiveMediaProcess(attempt.packageName, false)
                            ? "fallback_down_not_dispatched" : "player_process_dead");
            return;
        }
        boolean upDispatched = dispatchPendingMediaKey(
                fallback, KeyEvent.ACTION_UP, 0, now, now + 1);
        finishReceiverFallback(attempt, "79_dispatched",
                "down=true,up=" + upDispatched);
    }

    private boolean hasUsableObservedSession(String packageName, int keyCode) {
        for (SessionBinding binding : sessions.values()) {
            if (binding.destroyed || !binding.packageName.equals(packageName)) continue;
            PlaybackState state = binding.playbackState;
            long actions = state == null ? 0 : state.getActions();
            if (MusicMediaKeyPolicy.isPlayer(actions)
                    && MusicMediaKeyPolicy.supports(actions, keyCode)) return true;
        }
        return false;
    }

    private void cancelReceiverFallback(String reason) {
        ReceiverFallbackAttempt attempt = receiverFallback;
        if (attempt == null) return;
        attempt.policy.cancel(reason);
        finishReceiverFallback(attempt, "cancelled", attempt.policy.cancelReason());
    }

    private void finishReceiverFallback(ReceiverFallbackAttempt attempt, String event,
            String reason) {
        if (receiverFallback != attempt) return;
        receiverFallback = null;
        handler.removeCallbacks(receiverFallbackRunnable);
        emit("music_media_receiver_fallback", "event", event,
                "target", attempt.packageName,
                "receiver", attempt.receiver.flattenToShortString(),
                "key_code", attempt.keyCode,
                "fallback_key_code", KeyEvent.KEYCODE_HEADSETHOOK,
                "reason", reason);
    }

    private void releaseMediaKey(PendingMediaKey pending, long eventTime) {
        dispatchPendingMediaKey(pending,
                android.view.KeyEvent.ACTION_UP, 0, pending.downTime,
                Math.max(pending.downTime, eventTime));
    }

    private void releaseMediaKeysFor(SessionBinding binding, String reason) {
        long now = SystemClock.uptimeMillis();
        for (Map.Entry<Integer, PendingMediaKey> entry
                : new ArrayList<>(pendingMediaKeys.entrySet())) {
            PendingMediaKey pending = entry.getValue();
            if (pending.binding != binding) continue;
            pendingMediaKeys.remove(entry.getKey());
            releaseMediaKey(pending, now);
            emit("music_media_key_released", "key_code", entry.getKey(),
                    "reason", reason, "target_package", binding.packageName);
        }
    }

    private void releaseAllMediaKeys(String reason) {
        if (pendingMediaKeys.isEmpty()) return;
        long now = SystemClock.uptimeMillis();
        for (Map.Entry<Integer, PendingMediaKey> entry
                : new ArrayList<>(pendingMediaKeys.entrySet())) {
            PendingMediaKey pending = entry.getValue();
            pendingMediaKeys.remove(entry.getKey());
            releaseMediaKey(pending, now);
            emit("music_media_key_released", "key_code", entry.getKey(),
                    "reason", reason, "target_package", pending.packageName);
        }
    }

    void powerStateChanged(boolean interactive, String reason) {
        runOnHandler(() -> {
            if (awake == interactive) return;
            boolean previous = awake;
            awake = interactive;
            if (awake) artwork.reset();
            emit("music_metadata_awake", "source_event", reason,
                    "old_awake", previous, "awake", awake,
                    "observer_active", observersStarted);
            if (awake && outputsEnabled()) refreshSessions("wake");
            else if (!awake) pausePublishing();
        });
    }

    void refreshSessions(String reason) {
        runOnHandler(() -> refreshSessionsOnHandler(reason));
    }

    private boolean refreshSessionsOnHandler(String reason) {
        if (!outputsEnabled() || !awake || !observersStarted || sessionManager == null) return false;
        try {
            List<MediaController> active = sessionManager.getActiveSessions(null);
            if (active == null) throw new IllegalStateException("Active sessions unavailable");
            observeReceiverFallbackSessions(active);
            replaceSessions(active, reason);
            schedulePublish(reason, true);
            return true;
        } catch (Throwable failure) {
            cancelReceiverFallback("session_observation_error");
            setError("session_refresh", failure, reason);
            return false;
        }
    }

    void audioPlaybackChanged(String reason) {
        runOnHandler(() -> {
            if (!observersStarted) return;
            cancelProgressRefresh();
            selectedToken = null;
            boolean force = false;
            try {
                force = !currentAudioFocusPackage().equals(lastFocusPackage);
            } catch (Throwable ignored) {
            }
            schedulePublish(reason, force);
        });
    }

    void reportStatus() {
        runOnHandler(() -> emit("music_metadata_status",
                "enabled", enabled, "awake", awake,
                "observer_active", observersStarted,
                "session_count", sessions.size(),
                "focus_package", lastFocusPackage,
                "published", published,
                "write_in_flight", writeInFlight,
                "error", error));
    }

    // Called by the visualizer on the service loop or after that thread has exited.
    void stop() {
        if (terminalStop) return;
        terminalStop = true;
        enabled = false;
        stopObservers("shutdown", awake);
        writerExecutor.shutdown();
    }

    void awaitStopped() {
        TurnSignalShellMain.awaitTermination(writerExecutor);
    }

    private void startObservers(String reason) {
        if (!shouldRegisterSessionObservers(outputsEnabled(), terminalStop, observersStarted)) {
            if (observersStarted && awake) refreshSessions(reason + "_retry");
            return;
        }
        try {
            ensureMediaFrameworkInitialized();
            if (mediaContext == null) mediaContext = TurnSignalShellMain.shellContext(context);
            sessionManager = (MediaSessionManager) mediaContext.getSystemService(
                    Context.MEDIA_SESSION_SERVICE);
            if (sessionManager == null) {
                throw new IllegalStateException("MediaSessionManager unavailable");
            }
            if (audioManager == null) throw new IllegalStateException("AudioManager unavailable");
            currentFocusPackage = audioManager.getClass().getMethod(
                    "getCurrentAudioFocusPackage");
            sessionManager.addOnActiveSessionsChangedListener(sessionListener, null, handler);
            observersStarted = true;
            emit("music_metadata_observer", "registered", true,
                    "source_event", reason, "awake", awake);
            replaceSessions(sessionManager.getActiveSessions(null), reason);
            clearError();
            schedulePublish(reason, true);
        } catch (Throwable failure) {
            stopObservers(reason + "_failed", false);
            setError("observer_start", failure, reason);
        }
    }

    private void stopObservers(String reason, boolean clearCard) {
        artwork.update(null, null);
        cancelReceiverFallback("observer_stop:" + reason);
        lifecycleGeneration++;
        handler.removeCallbacks(publishRunnable);
        cancelProgressRefresh();
        publishPending = false;
        forcePending = false;
        pendingReason = "";
        if (observersStarted && sessionManager != null) {
            try {
                sessionManager.removeOnActiveSessionsChangedListener(sessionListener);
            } catch (Throwable failure) {
                setError("observer_stop", failure, reason);
            }
        }
        if (observersStarted) {
            emit("music_metadata_observer", "registered", false,
                    "source_event", reason, "awake", awake);
        }
        observersStarted = false;
        releaseAllMediaKeys("observer_stop:" + reason);
        for (SessionBinding binding : new ArrayList<>(sessions.values())) {
            binding.destroyed = true;
            binding.unregister();
        }
        sessions.clear();
        mediaSelection.clear();
        sessionManager = null;
        currentFocusPackage = null;
        queuedWrite = null;
        lastFocusPackage = "";
        lastPublishedPackage = "";
        lastFingerprint = "";
        lastMetadataFingerprint = "";
        selectedToken = null;
        if (clearCard && (published || writeInFlight)) {
            enqueueWrite(WriteRequest.cleanup(lifecycleGeneration, reason));
        } else {
            published = false;
        }
    }

    private void pausePublishing() {
        artwork.update(null, null);
        cancelReceiverFallback("sleep");
        releaseAllMediaKeys("sleep");
        lifecycleGeneration++;
        handler.removeCallbacks(publishRunnable);
        cancelProgressRefresh();
        publishPending = false;
        forcePending = false;
        pendingReason = "";
        queuedWrite = null;
    }

    private void replaceSessions(List<MediaController> controllers, String reason) {
        if (!observersStarted) return;
        cancelProgressRefresh();
        selectedToken = null;
        Map<MediaSession.Token, MediaController> next = new HashMap<>();
        if (controllers != null) {
            for (MediaController controller : controllers) {
                if (controller == null || controller.getSessionToken() == null) continue;
                next.put(controller.getSessionToken(), controller);
                if (!sessions.containsKey(controller.getSessionToken())) {
                    SessionBinding binding = new SessionBinding(controller);
                    sessions.put(controller.getSessionToken(), binding);
                    binding.register();
                }
            }
        }
        for (MediaSession.Token token : new ArrayList<>(sessions.keySet())) {
            if (next.containsKey(token)) continue;
            SessionBinding removed = sessions.remove(token);
            if (removed != null) {
                artwork.removed(removed.controller);
                releaseMediaKeysFor(removed, "session_removed");
                removed.destroyed = true;
                removed.unregister();
            }
            if (progressSession == removed) cancelProgressRefresh();
        }
        considerOpenedPlayer();
        schedulePublish(reason, false);
    }

    private void schedulePublish(String reason, boolean force) {
        if (!outputsEnabled() || !awake || !observersStarted) return;
        forcePending = coalesceForce(forcePending, force);
        String nextReason = reason == null ? "unknown" : reason;
        if ("sessions_callback".equals(nextReason)
                || !"sessions_callback".equals(pendingReason)) {
            pendingReason = nextReason;
        }
        publishPending = true;
        handler.removeCallbacks(publishRunnable);
        handler.postDelayed(publishRunnable, publishDelayMs(pendingReason));
    }

    private void publishSelectedSession() {
        if (!publishPending || !outputsEnabled() || !awake || !observersStarted) return;
        publishPending = false;
        boolean force = forcePending;
        forcePending = false;
        String reason = pendingReason;
        pendingReason = "";

        String focusPackage;
        try {
            focusPackage = currentAudioFocusPackage();
        } catch (Throwable failure) {
            setError("audio_focus", failure, reason);
            artwork.update(null, null);
            return;
        }
        if (!focusPackage.equals(lastFocusPackage)) {
            emit("music_metadata_focus", "from", lastFocusPackage,
                    "to", focusPackage, "source_event", reason);
            lastFocusPackage = focusPackage;
            force = true;
        }
        if (isOemManagedPackage(focusPackage)) {
            relinquishToOem(reason);
            return;
        }
        String selectionPackage = focusPackage;
        if (selectionPackage.isEmpty() && isPackageProcessAlive(lastPublishedPackage)) {
            selectionPackage = lastPublishedPackage;
        }
        SessionBinding selected = selectSession(sessions.values(), selectionPackage);
        artwork.update(selected == null ? null : selected.controller,
                selected == null ? null : selected.metadata);
        if (!enabled) return;
        if (selected == null) {
            cancelProgressRefresh();
            selectedToken = null;
            if (shouldRetainPublishedCard(false,
                    isPackageProcessAlive(focusPackage),
                    isPackageProcessAlive(lastPublishedPackage))) return;
            cleanupOwnedCard(reason + "_no_session");
            return;
        }
        Snapshot snapshot;
        try {
            snapshot = selected.snapshot();
        } catch (Throwable failure) {
            setError("session_snapshot", failure, reason);
            return;
        }
        if (snapshot == null || snapshot.title.isEmpty() && snapshot.artist.isEmpty()) {
            cancelProgressRefresh();
            selectedToken = null;
            if (shouldRetainPublishedCard(true, true,
                    isPackageProcessAlive(lastPublishedPackage))) return;
            cleanupOwnedCard(reason + "_empty_metadata");
            return;
        }
        selectedToken = selected.token;
        if (progressSession != null && progressSession != selected) {
            cancelProgressRefresh();
        }
        if (!snapshot.playing) cancelProgressRefresh();
        boolean claimSource = shouldClaimSource(
                force, published, lastPublishedPackage, snapshot.packageName);
        boolean repair = shouldRepairPublishedSource(
                reason, published, lastPublishedPackage, snapshot.packageName);
        claimSource |= repair;
        if (!shouldPublish(force || repair, published,
                lastFingerprint, snapshot.fingerprint)) {
            if (snapshot.playing && published
                    && snapshot.metadataFingerprint.equals(lastMetadataFingerprint)) {
                progressSession = selected;
                scheduleProgressRefresh(selected);
            }
            return;
        }
        enqueueWrite(WriteRequest.publish(
                lifecycleGeneration, reason, snapshot, claimSource, selected.token));
    }

    private void relinquishToOem(String reason) {
        artwork.update(null, null);
        cancelProgressRefresh();
        boolean owned = published || writeInFlight || queuedWrite != null;
        if (owned) lifecycleGeneration++;
        queuedWrite = null;
        published = false;
        lastPublishedPackage = "";
        lastFingerprint = "";
        lastMetadataFingerprint = "";
        selectedToken = null;
        progressCache.clear();
        if (owned) {
            emit("music_metadata_relinquished", "focus_package", lastFocusPackage,
                    "source_event", reason);
        }
    }

    private void cleanupOwnedCard(String reason) {
        if (!published && !writeInFlight
                && (queuedWrite == null || queuedWrite.cleanup)) return;
        enqueueWrite(WriteRequest.cleanup(lifecycleGeneration, reason));
    }

    private void enqueueWrite(WriteRequest request) {
        if (queuedWrite != null
                && shouldDropQueuedProgress(queuedWrite.progressOnly, request.progressOnly)) return;
        queuedWrite = request;
        startNextWrite();
    }

    private void startNextWrite() {
        // Queue terminal cleanup behind the current write without waiting for a dying Looper.
        if (queuedWrite == null || (writeInFlight && !terminalStop)) return;
        WriteRequest request = queuedWrite;
        queuedWrite = null;
        if (request.progressOnly) {
            boolean ownerMatches = progressSession != null
                    && request.token != null
                    && request.token.equals(progressSession.token)
                    && sessions.get(request.token) == progressSession
                    && isCurrentBindingSnapshot(request.token, request.snapshot);
            if (request.generation != lifecycleGeneration
                    || !isCurrentProgressGeneration(
                    request.progressGeneration, progressGeneration, ownerMatches)) {
                return;
            }
            Snapshot snapshot;
            try {
                snapshot = progressSession.snapshot();
            } catch (Throwable failure) {
                setError("session_snapshot", failure, request.reason);
                scheduleProgressRefresh(progressSession);
                return;
            }
            if (!snapshot.playing
                    || !snapshot.metadataFingerprint.equals(lastMetadataFingerprint)) {
                cancelProgressRefresh();
                schedulePublish("progress_state_change", false);
                return;
            }
            ProgressDelta delta = progressDelta(snapshot);
            if (delta.isEmpty()) {
                scheduleProgressRefresh(progressSession);
                return;
            }
            request = WriteRequest.progress(
                    lifecycleGeneration, progressGeneration, request.reason,
                    request.token, snapshot, delta);
        }
        WriteRequest requestToRun = request;
        writeInFlight = true;
        writerExecutor.execute(() -> {
            String failure = "";
            ProgressWriteResult progressResult = null;
            try {
                if (writer == null) writer = new BydMediaWriter(context, eventSink);
                if (requestToRun.cleanup) writer.cleanup();
                else if (requestToRun.progressOnly) {
                    progressResult = writer.publishProgress(requestToRun);
                } else {
                    writer.publish(requestToRun.snapshot, requestToRun.claimSource);
                }
            } catch (Throwable error) {
                logFailure("metadata_write", error);
                failure = summary(error);
            }
            String result = failure;
            ProgressWriteResult resultProgress = progressResult;
            if (!terminalStop && !handler.post(() -> finishWrite(requestToRun, result, resultProgress))) {
                emit("music_operation_error", "operation", "metadata_write_completion",
                        "reason", "service_handler_rejected_callback");
            }
        });
    }

    void finishWrite(
            WriteRequest request, String failure, ProgressWriteResult progressResult) {
        if (terminalStop) return;
        writeInFlight = false;
        boolean requestOwner = request.token == null
                || request.token.equals(selectedToken) && sessions.get(request.token) != null
                && isCurrentBindingSnapshot(request.token, request.snapshot);
        boolean current = request.generation == lifecycleGeneration && requestOwner;
        if (request.progressOnly) {
            boolean progressOwner = progressSession != null
                    && request.token != null
                    && request.token.equals(progressSession.token)
                    && sessions.get(request.token) == progressSession
                    && isCurrentBindingSnapshot(request.token, request.snapshot);
            current = current && isCurrentProgressGeneration(
                    request.progressGeneration, progressGeneration, progressOwner);
            if (current && progressResult != null) {
                if (progressResult.timelineSuccess) {
                    progressCache.markTimelineSuccess(request.timeline);
                }
                if (progressResult.progressSuccess) {
                    progressCache.markProgressSuccess(request.progress);
                }
            }
            if (current && progressResult != null && !progressResult.failure.isEmpty()) {
                setError("metadata_write: " + progressResult.failure, request.reason);
            } else if (current && failure.isEmpty()) {
                clearError();
            } else if (current && !failure.isEmpty()) {
                setError("metadata_write: " + failure, request.reason);
            }
            if (queuedWrite != null) startNextWrite();
            else if (current) scheduleProgressRefresh(progressSession);
            return;
        }
        if (failure.isEmpty()) {
            if (current) {
                published = !request.cleanup;
                lastPublishedPackage = request.cleanup ? "" : request.snapshot.packageName;
                lastFingerprint = request.cleanup ? "" : request.snapshot.fingerprint;
                lastMetadataFingerprint = request.cleanup ? "" : request.snapshot.metadataFingerprint;
                if (request.cleanup) progressCache.clear();
                else progressCache.markSnapshotSuccess(request.snapshot);
                clearError();
            }
            if (request.cleanup) {
                emit("music_metadata_cleanup", "ok", true,
                        "source_event", request.reason, "stale", !current);
            } else {
                emit("music_metadata_publish", "ok", true,
                        "package", request.snapshot.packageName,
                        "title_present", !request.snapshot.title.isEmpty(),
                        "artist_present", !request.snapshot.artist.isEmpty(),
                        "title_bytes", request.snapshot.titleBytes,
                        "artist_bytes", request.snapshot.artistBytes,
                        "title_code_points", request.snapshot.titleCodePoints,
                        "artist_code_points", request.snapshot.artistCodePoints,
                        "normalization_changed",
                        request.snapshot.titleNormalizationChanged
                                || request.snapshot.artistNormalizationChanged,
                        "duration_ms", request.snapshot.durationMs,
                        "position_ms", request.snapshot.positionMs,
                        "progress", request.snapshot.progress,
                        "playing", request.snapshot.playing,
                        "source_event", request.reason,
                        "source_claimed", request.claimSource,
                        "stale", !current);
            }
        } else if (current) {
            setError("metadata_write: " + failure, request.reason);
        }
        if (queuedWrite != null) {
            startNextWrite();
        } else if (failure.isEmpty() && current && !request.cleanup && request.snapshot.playing
                && request.token != null) {
            SessionBinding binding = sessions.get(request.token);
            if (binding != null) {
                progressSession = binding;
                scheduleProgressRefresh(binding);
            }
        }
    }

    private void refreshPlayingProgress() {
        if (!shouldRefreshProgress(
                enabled, awake, observersStarted, true, progressSession != null)) return;
        SessionBinding binding = progressSession;
        int generation = progressGeneration;
        if (sessions.get(binding.token) != binding) {
            cancelProgressRefresh();
            return;
        }
        Snapshot snapshot;
        try {
            snapshot = binding.snapshot();
        } catch (Throwable failure) {
            setError("session_snapshot", failure, "progress_refresh");
            scheduleProgressRefresh(binding);
            return;
        }
        if (!snapshot.playing) {
            cancelProgressRefresh();
            schedulePublish("progress_state_change", false);
            return;
        }
        if (!snapshot.metadataFingerprint.equals(lastMetadataFingerprint)) {
            cancelProgressRefresh();
            schedulePublish("progress_metadata_change", true);
            return;
        }
        ProgressDelta delta = progressDelta(snapshot);
        if (delta.isEmpty()) {
            if (generation == progressGeneration) scheduleProgressRefresh(binding);
            return;
        }
        enqueueWrite(WriteRequest.progress(
                lifecycleGeneration, generation, "progress_refresh", binding.token,
                snapshot, delta));
    }

    private ProgressDelta progressDelta(Snapshot snapshot) {
        return new ProgressDelta(
                progressCache.timelineDiffers(snapshot.timeline),
                progressCache.progressDiffers(snapshot.progress),
                snapshot.timeline, snapshot.progress);
    }

    private void scheduleProgressRefresh(SessionBinding binding) {
        if (!shouldRefreshProgress(
                enabled, awake, observersStarted, true,
                binding != null && binding == progressSession
                        && sessions.get(binding.token) == binding)) return;
        handler.removeCallbacks(progressRunnable);
        handler.postDelayed(progressRunnable, PROGRESS_REFRESH_INTERVAL_MS);
    }

    private void cancelProgressRefresh() {
        handler.removeCallbacks(progressRunnable);
        progressGeneration++;
        progressSession = null;
    }

    private boolean isCurrentBindingSnapshot(
            MediaSession.Token token, Snapshot expected) {
        if (token == null || expected == null) return false;
        SessionBinding binding = sessions.get(token);
        if (binding == null) return false;
        try {
            Snapshot actual = binding.snapshot();
            return expected.metadataFingerprint.equals(actual.metadataFingerprint)
                    && expected.playing == actual.playing;
        } catch (Throwable failure) {
            logFailure("compare_session_snapshot", failure);
            return false;
        }
    }

    private String currentAudioFocusPackage() throws Exception {
        if (audioManager == null || currentFocusPackage == null) {
            throw new IllegalStateException("audio focus API unavailable");
        }
        Object value = currentFocusPackage.invoke(audioManager);
        return value == null ? "" : value.toString();
    }

    private boolean isPackageProcessAlive(String packageName) {
        if (packageName == null || packageName.isEmpty()) return false;
        if (activityManager == null) return true;
        try {
            List<ActivityManager.RunningAppProcessInfo> processes =
                    activityManager.getRunningAppProcesses();
            if (processes == null) return true;
            for (ActivityManager.RunningAppProcessInfo process : processes) {
                if (process == null) continue;
                if (packageName.equals(process.processName)
                        || process.processName != null
                        && process.processName.startsWith(packageName + ":")) return true;
                if (process.pkgList == null) continue;
                for (String value : process.pkgList) {
                    if (packageName.equals(value)) return true;
                }
            }
            return false;
        } catch (Throwable failure) {
            logFailure("package_process_lookup", failure);
            return true;
        }
    }

    private void logFailure(String operation, Throwable failure) {
        emit("music_operation_error", "operation", operation, "diagnostic",
                com.byd.extend.remote.CameraViewingDiagnostics.describe(failure));
    }

    private void setError(String operation, Throwable failure, String reason) {
        logFailure(operation, failure);
        setError(operation + ": " + summary(failure), reason);
    }

    private void setError(String value, String reason) {
        if (error.equals(value)) return;
        error = value;
        emit("music_metadata_error", "error", value, "source_event", reason,
                "focus_package", lastFocusPackage, "published", published);
    }

    private void clearError() {
        error = "";
    }

    private void runOnHandler(Runnable action) {
        if (Looper.myLooper() == handler.getLooper()) action.run();
        else handler.post(action);
    }

    private void emit(String kind, Object... fields) {
        eventSink.accept(kind, fields);
    }

    static boolean isOemManagedPackage(String packageName) {
        return packageName != null && OEM_MANAGED_PACKAGES.contains(packageName);
    }

    static boolean shouldPublish(
            boolean force, boolean published, String previousFingerprint,
            String nextFingerprint) {
        return force || !published || !nextFingerprint.equals(previousFingerprint);
    }

    static boolean shouldRegisterSessionObservers(
            boolean enabled, boolean terminalStop, boolean observersStarted) {
        return enabled && !terminalStop && !observersStarted;
    }

    static boolean shouldClaimSource(
            boolean published, String previousPackage, String nextPackage) {
        return !published || nextPackage == null || !nextPackage.equals(previousPackage);
    }

    static boolean shouldClaimSource(
            boolean force, boolean published, String previousPackage, String nextPackage) {
        return force || shouldClaimSource(published, previousPackage, nextPackage);
    }

    static boolean shouldRepairPublishedSource(
            String reason, boolean published, String previousPackage, String nextPackage) {
        return published && "sessions_callback".equals(reason)
                && nextPackage != null && nextPackage.equals(previousPackage);
    }

    static boolean coalesceForce(boolean pending, boolean requested) {
        return pending || requested;
    }

    static boolean shouldDropQueuedProgress(boolean queuedProgressOnly, boolean nextProgressOnly) {
        return !queuedProgressOnly && nextProgressOnly;
    }

    static boolean shouldRefreshProgress(
            boolean enabled, boolean awake, boolean observersStarted,
            boolean playing, boolean ownerMatches) {
        return enabled && awake && observersStarted && playing && ownerMatches;
    }

    static boolean isCurrentProgressGeneration(
            int requestGeneration, int currentGeneration, boolean ownerMatches) {
        return requestGeneration == currentGeneration && ownerMatches;
    }

    static long publishDelayMs(String reason) {
        return "sessions_callback".equals(reason)
                ? SESSION_REPAIR_DEBOUNCE_MS : PUBLISH_DEBOUNCE_MS;
    }

    static boolean shouldRetainPublishedCard(
            boolean hasLiveSession, boolean focusedProcessAlive,
            boolean publishedProcessAlive) {
        return hasLiveSession || focusedProcessAlive || publishedProcessAlive;
    }

    static int progressPercent(long positionMs, long durationMs) {
        if (durationMs <= 0L) return 0;
        long position = Math.max(0L, Math.min(positionMs, durationMs));
        return (int) Math.max(0L, Math.min(100L,
                Math.round(position * 100.0d / durationMs)));
    }

    static int[] timeline(long positionMs, long durationMs) {
        int[] current = hms(positionMs);
        int[] total = hms(durationMs);
        return new int[]{current[0], current[1], current[2],
                total[0], total[1], total[2]};
    }

    static long estimatePosition(PlaybackState state, long durationMs, long nowMs) {
        if (state == null) return 0L;
        long value = Math.max(0L, state.getPosition());
        if (state.getState() == PlaybackState.STATE_PLAYING
                && state.getLastPositionUpdateTime() > 0L
                && nowMs > state.getLastPositionUpdateTime()
                && state.getPlaybackSpeed() != 0f) {
            value += Math.round((nowMs - state.getLastPositionUpdateTime())
                    * state.getPlaybackSpeed());
        }
        return durationMs > 0L ? Math.min(value, durationMs) : value;
    }

    static byte[] utf16Le(String value) {
        String safe = normalizeText(value);
        while (safe.getBytes(StandardCharsets.UTF_16LE).length > MAX_TEXT_BYTES) {
            safe = safe.substring(0, safe.offsetByCodePoints(safe.length(), -1));
        }
        return safe.getBytes(StandardCharsets.UTF_16LE);
    }

    static String normalizeText(String value) {
        return Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFKC);
    }

    private static int[] hms(long valueMs) {
        long seconds = Math.max(0L, valueMs / 1_000L);
        int hours = (int) Math.min(Integer.MAX_VALUE, seconds / 3_600L);
        return new int[]{hours, (int) (seconds / 60L % 60L), (int) (seconds % 60L)};
    }

    private static SessionBinding selectSession(
            Iterable<SessionBinding> candidates, String focusPackage) {
        if (focusPackage == null || focusPackage.isEmpty()) return null;
        SessionBinding best = null;
        int bestScore = Integer.MIN_VALUE;
        for (SessionBinding binding : candidates) {
            if (!focusPackage.equals(binding.packageName)) continue;
            if (binding.destroyed) continue;
            int score = binding.score();
            if (score > bestScore) {
                best = binding;
                bestScore = score;
            }
        }
        return best;
    }

    private static String firstText(MediaMetadata metadata, String... keys) {
        if (metadata == null) return "";
        for (String key : keys) {
            CharSequence value = metadata.getText(key);
            if (value != null && !value.toString().trim().isEmpty()) {
                return value.toString().trim();
            }
        }
        return "";
    }

    static synchronized void ensureMediaFrameworkInitialized() throws Exception {
        // Android 10 registers MEDIA_SESSION_SERVICE without the modular media initializer.
        if (android.os.Build.VERSION.SDK_INT == 29) return;
        Class<?> managerType = Class.forName("android.media.MediaServiceManager");
        Object manager = managerType.getConstructor().newInstance();
        for (String name : new String[]{
                "android.media.MediaFrameworkPlatformInitializer",
                "android.media.MediaFrameworkInitializer"}) {
            Class<?> initializer = Class.forName(name);
            Method getManager = initializer.getMethod("getMediaServiceManager");
            if (getManager.invoke(null) == null) {
                initializer.getMethod("setMediaServiceManager", managerType)
                        .invoke(null, manager);
            }
        }
    }

    private final class PendingMediaKey {
        final SessionBinding binding;
        final ComponentName receiver;
        final String packageName;
        final int keyCode;
        final long downTime;

        PendingMediaKey(SessionBinding binding, ComponentName receiver, String packageName,
                int keyCode, long downTime) {
            this.binding = binding;
            this.receiver = receiver;
            this.packageName = packageName;
            this.keyCode = keyCode;
            this.downTime = downTime;
        }
    }

    private static final class ReceiverFallbackAttempt {
        final String packageName;
        final ComponentName receiver;
        final int keyCode;
        final long downTimeMs;
        final MusicMediaKeyPolicy.ReceiverFallback policy;

        ReceiverFallbackAttempt(String packageName, ComponentName receiver, int keyCode,
                long downTimeMs, Map<?, Integer> initialStates) {
            this.packageName = packageName;
            this.receiver = receiver;
            this.keyCode = keyCode;
            this.downTimeMs = downTimeMs;
            policy = new MusicMediaKeyPolicy.ReceiverFallback(downTimeMs, initialStates);
        }
    }

    private final class SessionBinding extends MediaController.Callback {
        final MediaController controller;
        final MediaSession.Token token;
        final String packageName;
        volatile boolean destroyed;
        private MediaMetadata metadata;
        private PlaybackState playbackState;

        SessionBinding(MediaController controller) {
            this.controller = controller;
            token = controller.getSessionToken();
            packageName = controller.getPackageName() == null
                    ? "" : controller.getPackageName();
        }

        void register() {
            controller.registerCallback(this, handler);
            try {
                metadata = controller.getMetadata();
                playbackState = controller.getPlaybackState();
            } catch (Throwable failure) {
                emit("music_session_read_error", "package", packageName,
                        "diagnostic", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure));
            }
        }

        void unregister() {
            try {
                controller.unregisterCallback(this);
            } catch (Throwable ignored) {
            }
        }

        int score() {
            PlaybackState state = playbackState;
            int value = metadata == null ? 0 : 1;
            if (state == null) return value;
            if (state.getState() == PlaybackState.STATE_PLAYING) return value + 4;
            if (state.getState() == PlaybackState.STATE_BUFFERING
                    || state.getState() == PlaybackState.STATE_CONNECTING) return value + 3;
            if (state.getState() == PlaybackState.STATE_PAUSED) return value + 2;
            return value;
        }

        Snapshot snapshot() {
            MediaMetadata metadata = this.metadata;
            PlaybackState state = playbackState;
            MediaDescription description = metadata == null ? null : metadata.getDescription();
            String title = firstText(metadata,
                    MediaMetadata.METADATA_KEY_TITLE,
                    MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
            if (title.isEmpty() && description != null && description.getTitle() != null) {
                title = description.getTitle().toString().trim();
            }
            String artist = firstText(metadata,
                    MediaMetadata.METADATA_KEY_ARTIST,
                    MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
                    MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
            if (artist.isEmpty() && description != null && description.getSubtitle() != null) {
                artist = description.getSubtitle().toString().trim();
            }
            long duration = metadata == null ? 0L
                    : Math.max(0L, metadata.getLong(MediaMetadata.METADATA_KEY_DURATION));
            long position = estimatePosition(state, duration, SystemClock.elapsedRealtime());
            boolean playing = state != null && state.getState() == PlaybackState.STATE_PLAYING;
            return new Snapshot(packageName, title, artist, duration, position, playing);
        }

        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            this.metadata = metadata;
            artwork.metadataChanged(controller, metadata);
            eventReconciler.accept("metadata_callback",
                    () -> schedulePublish("metadata_callback", false));
        }

        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            observeReceiverFallbackPlaybackState(this, state);
            playbackState = state;
            considerOpenedPlayer();
            if (state == null || state.getState() != PlaybackState.STATE_PLAYING) {
                cancelProgressRefresh();
            }
            eventReconciler.accept("session_playback_callback",
                    () -> schedulePublish("playback_callback", false));
        }

        @Override
        public void onSessionDestroyed() {
            artwork.removed(controller);
            observeReceiverFallbackSessionDestroyed(this);
            releaseMediaKeysFor(this, "session_destroyed");
            destroyed = true;
            SessionBinding removed = sessions.remove(token);
            if (removed != null) removed.unregister();
            if (removed == progressSession) cancelProgressRefresh();
            eventReconciler.accept("session_destroyed",
                    () -> schedulePublish("session_destroyed", false));
        }
    }

    static final class Snapshot {
        final String packageName;
        final String title;
        final String artist;
        final long durationMs;
        final long positionMs;
        final boolean playing;
        final int progress;
        final int[] timeline;
        final String metadataFingerprint;
        final String fingerprint;
        final boolean titleNormalizationChanged;
        final boolean artistNormalizationChanged;
        final int titleCodePoints;
        final int artistCodePoints;
        final int titleBytes;
        final int artistBytes;

        Snapshot(
                String packageName, String title, String artist,
                long durationMs, long positionMs, boolean playing) {
            this.packageName = packageName == null ? "" : packageName;
            String rawTitle = title == null ? "" : title;
            String rawArtist = artist == null ? "" : artist;
            this.title = normalizeText(rawTitle);
            this.artist = normalizeText(rawArtist);
            titleNormalizationChanged = !this.title.equals(rawTitle);
            artistNormalizationChanged = !this.artist.equals(rawArtist);
            titleCodePoints = this.title.codePointCount(0, this.title.length());
            artistCodePoints = this.artist.codePointCount(0, this.artist.length());
            titleBytes = utf16Le(this.title).length;
            artistBytes = utf16Le(this.artist).length;
            this.durationMs = Math.max(0L, durationMs);
            this.positionMs = Math.max(0L, positionMs);
            this.playing = playing;
            progress = progressPercent(this.positionMs, this.durationMs);
            timeline = timeline(this.positionMs, this.durationMs);
            metadataFingerprint = this.packageName + '\u0000' + this.title + '\u0000' + this.artist
                    + '\u0000' + this.durationMs;
            fingerprint = metadataFingerprint + '\u0000' + this.positionMs / 1_000L
                    + '\u0000' + this.playing;
        }
    }

    static final class ProgressCache {
        private int[] timeline;
        private int progress;
        private boolean timelineValid;
        private boolean progressValid;

        boolean timelineDiffers(int[] value) {
            return !timelineValid || !Arrays.equals(timeline, value);
        }

        boolean progressDiffers(int value) {
            return !progressValid || progress != value;
        }

        void markTimelineSuccess(int[] value) {
            timeline = value == null ? null : Arrays.copyOf(value, value.length);
            timelineValid = value != null;
        }

        void markProgressSuccess(int value) {
            progress = value;
            progressValid = true;
        }

        void markSnapshotSuccess(Snapshot snapshot) {
            if (snapshot == null) {
                clear();
                return;
            }
            markTimelineSuccess(snapshot.timeline);
            markProgressSuccess(snapshot.progress);
        }

        void clear() {
            timeline = null;
            progress = 0;
            timelineValid = false;
            progressValid = false;
        }
    }

    private static final class ProgressDelta {
        final boolean timelineChanged;
        final boolean progressChanged;
        final int[] timeline;
        final int progress;

        ProgressDelta(
                boolean timelineChanged, boolean progressChanged,
                int[] timeline, int progress) {
            this.timelineChanged = timelineChanged;
            this.progressChanged = progressChanged;
            this.timeline = timeline == null ? null : Arrays.copyOf(timeline, timeline.length);
            this.progress = progress;
        }

        boolean isEmpty() {
            return !timelineChanged && !progressChanged;
        }
    }

    static final class ProgressWriteResult {
        final boolean timelineSuccess;
        final boolean progressSuccess;
        final String failure;

        ProgressWriteResult(boolean timelineSuccess, boolean progressSuccess, String failure) {
            this.timelineSuccess = timelineSuccess;
            this.progressSuccess = progressSuccess;
            this.failure = failure == null ? "" : failure;
        }
    }

    static final class WriteRequest {
        final int generation;
        final int progressGeneration;
        final String reason;
        final Snapshot snapshot;
        final boolean cleanup;
        final boolean claimSource;
        final boolean progressOnly;
        final MediaSession.Token token;
        final int[] timeline;
        final boolean timelineChanged;
        final int progress;
        final boolean progressChanged;

        private WriteRequest(
                int generation, int progressGeneration, String reason, Snapshot snapshot,
                boolean cleanup, boolean claimSource, boolean progressOnly,
                MediaSession.Token token, int[] timeline, boolean timelineChanged,
                int progress, boolean progressChanged) {
            this.generation = generation;
            this.progressGeneration = progressGeneration;
            this.reason = reason;
            this.snapshot = snapshot;
            this.cleanup = cleanup;
            this.claimSource = claimSource;
            this.progressOnly = progressOnly;
            this.token = token;
            this.timeline = timeline == null ? null : Arrays.copyOf(timeline, timeline.length);
            this.timelineChanged = timelineChanged;
            this.progress = progress;
            this.progressChanged = progressChanged;
        }

        static WriteRequest publish(
                int generation, String reason, Snapshot snapshot,
                boolean claimSource, MediaSession.Token token) {
            return new WriteRequest(generation, -1, reason, snapshot,
                    false, claimSource, false, token,
                    null, false, 0, false);
        }

        static WriteRequest progress(
                int generation, int progressGeneration, String reason,
                MediaSession.Token token, Snapshot snapshot, ProgressDelta delta) {
            return new WriteRequest(generation, progressGeneration, reason, snapshot,
                    false, false, true, token, delta.timeline, delta.timelineChanged,
                    delta.progress, delta.progressChanged);
        }

        static WriteRequest cleanup(int generation, String reason) {
            return new WriteRequest(generation, -1, reason, null,
                    true, false, false, null, null, false, 0, false);
        }
    }

    static final class BydMediaWriter {
        private final BiConsumer<String, Object[]> eventSink;
        private final MusicFidDiagnostics writeDiagnostics;
        private final Object autoManager;
        private final Method setInt;
        private final Method setBuffer;
        private final Method setIntArray;
        private final int sourceFid;
        private final int musicStateFid;
        private final int radioStateFid;
        private final int titleFid;
        private final int singerFid;
        private final int progressFid;
        private final int[] timeFids;

        BydMediaWriter(Context context, BiConsumer<String, Object[]> eventSink) throws Exception {
            this(requireAutoManager(context), eventSink,
                    feature("INSTRUMENT_MUSIC_SOURCE_SET"),
                    feature("INSTRUMENT_MUSIC_STATE_SET"),
                    feature("INSTRUMENT_RADIO_STATE_SET"),
                    feature("INSTRUMENT_MUSIC_INFO_SET"),
                    feature("AUDIO_ARMREST_SCREEN_SINGER_NAME_SET"),
                    feature("INSTRUMENT_MUSIC_PLAYBACK_PROGRESS_SET"),
                    new int[]{
                            feature("AUDIO_PLAY_TIME_HOUR_SET"),
                            feature("AUDIO_PLAY_TIME_MINUTE_SET"),
                            feature("AUDIO_PLAY_TIME_SECOND_SET"),
                            feature("AUDIO_TOTAL_TIME_HOUR_SET"),
                            feature("AUDIO_TOTAL_TIME_MINUTE_SET"),
                            feature("AUDIO_TOTAL_TIME_SECOND_SET")});
        }

        @SuppressLint("WrongConstant")
        private static Object requireAutoManager(Context context) {
            Object manager = context.getSystemService("auto");
            if (manager == null) throw new IllegalStateException("BYDAutoManager unavailable");
            return manager;
        }

        BydMediaWriter(
                Object autoManager, BiConsumer<String, Object[]> eventSink,
                int sourceFid, int musicStateFid, int radioStateFid,
                int titleFid, int singerFid, int progressFid, int[] timeFids)
                throws Exception {
            this.eventSink = eventSink;
            this.writeDiagnostics = new MusicFidDiagnostics(eventSink);
            this.autoManager = autoManager;
            if (this.autoManager == null) {
                throw new IllegalStateException("BYDAutoManager unavailable");
            }
            setInt = autoManager.getClass().getMethod(
                    "setInt", int.class, int.class, int.class);
            setBuffer = autoManager.getClass().getMethod(
                    "setBuffer", int.class, int.class, byte[].class);
            setIntArray = autoManager.getClass().getMethod(
                    "setIntArray", int.class, int[].class, int[].class);
            this.sourceFid = sourceFid;
            this.musicStateFid = musicStateFid;
            this.radioStateFid = radioStateFid;
            this.titleFid = titleFid;
            this.singerFid = singerFid;
            this.progressFid = progressFid;
            this.timeFids = timeFids;
        }

        void publish(Snapshot snapshot, boolean claimSource) throws Exception {
            if (claimSource) {
                writeInt(DEVICE_INSTRUMENT, sourceFid, SOURCE_THIRD_PARTY, "source");
                writeInt(DEVICE_INSTRUMENT, radioStateFid, RADIO_OFF, "radio_state");
            }
            writeBytes(DEVICE_INSTRUMENT, titleFid, metadataBuffer(snapshot.title), "title");
            writeBytes(DEVICE_AUDIO, singerFid, metadataBuffer(snapshot.artist), "artist");
            writeIntArray(DEVICE_AUDIO, timeFids, snapshot.timeline, "timeline");
            writeInt(DEVICE_INSTRUMENT, progressFid, snapshot.progress, "progress");
            writeInt(DEVICE_INSTRUMENT, musicStateFid,
                    snapshot.playing ? MUSIC_PLAYING : MUSIC_PAUSED, "music_state");
        }

        ProgressWriteResult publishProgress(WriteRequest request) {
            boolean timelineSuccess = !request.timelineChanged;
            boolean progressSuccess = !request.progressChanged;
            StringBuilder failures = new StringBuilder();
            if (request.timelineChanged) {
                try {
                    writeIntArray(DEVICE_AUDIO, timeFids, request.timeline, "timeline");
                    timelineSuccess = true;
                } catch (Throwable failure) {
                    appendFailure(failures, "timeline", failure);
                }
            }
            if (request.progressChanged) {
                try {
                    writeInt(DEVICE_INSTRUMENT, progressFid, request.progress, "progress");
                    progressSuccess = true;
                } catch (Throwable failure) {
                    appendFailure(failures, "progress", failure);
                }
            }
            return new ProgressWriteResult(
                    timelineSuccess, progressSuccess, failures.toString());
        }

        private void appendFailure(
                StringBuilder failures, String field, Throwable failure) {
            if (failures.length() > 0) failures.append("; ");
            eventSink.accept("music_metadata_write_error", new Object[]{"field", field, "diagnostic",
                    com.byd.extend.remote.CameraViewingDiagnostics.describe(failure)});
            failures.append(field).append(": ").append(summary(failure));
        }

        void cleanup() throws Exception {
            String failure = firstFailure(
                    safeInt(DEVICE_INSTRUMENT, sourceFid,
                            SOURCE_THIRD_PARTY, "cleanup_source"),
                    safeInt(DEVICE_INSTRUMENT, musicStateFid,
                            MUSIC_PAUSED, "cleanup_music_state"),
                    safeInt(DEVICE_INSTRUMENT, radioStateFid,
                            RADIO_OFF, "cleanup_radio_state"),
                    safeBytes(DEVICE_INSTRUMENT, titleFid,
                            utf16Le(" "), "cleanup_title"),
                    safeBytes(DEVICE_AUDIO, singerFid,
                            utf16Le(" "), "cleanup_artist"),
                    safeIntArray(DEVICE_AUDIO, timeFids,
                            new int[]{0, 0, 0, 0, 0, 0}, "cleanup_timeline"),
                    safeInt(DEVICE_INSTRUMENT, progressFid, 0, "cleanup_progress"));
            if (!failure.isEmpty()) {
                throw new IllegalStateException("cleanup incomplete: " + failure);
            }
        }

        private String safeInt(int device, int fid, int value, String field) {
            try {
                writeInt(device, fid, value, field);
                return "";
            } catch (Throwable failure) {
                return emitFailure(field, failure);
            }
        }

        private String safeBytes(int device, int fid, byte[] value, String field) {
            try {
                writeBytes(device, fid, value, field);
                return "";
            } catch (Throwable failure) {
                return emitFailure(field, failure);
            }
        }

        private String safeIntArray(
                int device, int[] fids, int[] values, String field) {
            try {
                writeIntArray(device, fids, values, field);
                return "";
            } catch (Throwable failure) {
                return emitFailure(field, failure);
            }
        }

        private void writeInt(int device, int fid, int value, String field) throws Exception {
            invoke(setInt, new Object[]{device, fid, value}, device, new int[]{fid},
                    field, "int", value);
        }

        private void writeBytes(int device, int fid, byte[] value, String field)
                throws Exception {
            invoke(setBuffer, new Object[]{device, fid, value}, device, new int[]{fid},
                    field, "bytes", value.length);
        }

        private static byte[] metadataBuffer(String value) {
            return utf16Le(value.isEmpty() ? " " : value);
        }

        private void writeIntArray(
                int device, int[] fids, int[] values, String field) throws Exception {
            invoke(setIntArray, new Object[]{device, fids, values}, device, fids,
                    field, "int_array", values);
        }

        private void invoke(
                Method method, Object[] arguments, int device, int[] fids,
                String field, String payloadType, Object payload) throws Exception {
            int status;
            try {
                Object result = method.invoke(autoManager, arguments);
                if (!(result instanceof Integer)) {
                    String type = result == null ? "null" : result.getClass().getName();
                    throw new IllegalStateException("unexpected " + method.getName() + " result type: " + type);
                }
                status = (Integer) result;
            } catch (Exception failure) {
                writeDiagnostics.failed(method.getName(), field, device, fids, failure, null);
                throw failure;
            }
            if (status != 0) {
                IllegalStateException failure = new IllegalStateException(field + " framework status " + status);
                writeDiagnostics.failed(method.getName(), field, device, fids, failure, status);
                throw failure;
            }
            writeDiagnostics.recovered(method.getName(), field, device, fids);
            if (DiagnosticLogPolicy.shouldProduce("music_metadata_fid_write")) {
                eventSink.accept("music_metadata_fid_write", new Object[]{
                        "field", field, "device", device, "fids", Arrays.toString(fids),
                        "payload_type", payloadType,
                        "payload", payload instanceof int[] ? Arrays.toString((int[]) payload) : payload,
                        "framework_status", status});
            }
        }

        private String emitFailure(String field, Throwable failure) {
            String value = summary(failure);
            eventSink.accept("music_metadata_cleanup_error", new Object[]{
                    "field", field, "error", value, "diagnostic",
                    com.byd.extend.remote.CameraViewingDiagnostics.describe(failure)});
            return field + ": " + value;
        }

        private static String firstFailure(String... values) {
            for (String value : values) {
                if (value != null && !value.isEmpty()) return value;
            }
            return "";
        }

        private static int feature(String name) throws Exception {
            Class<?> type = Class.forName("android.hardware.bydauto.BYDAutoFeatureIds");
            Field field = type.getField(name);
            return field.getInt(null);
        }
    }

    private static String summary(Throwable failure) {
        Throwable root = failure;
        while (root instanceof InvocationTargetException && root.getCause() != null) {
            root = root.getCause();
        }
        String message = com.byd.extend.remote.CameraViewingDiagnostics.safeText(root.getMessage());
        return root.getClass().getSimpleName()
                + (message == null || message.isEmpty() ? "" : ": " + message);
    }
}
