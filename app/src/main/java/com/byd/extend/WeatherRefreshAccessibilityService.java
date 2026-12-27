package com.byd.extend;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.Consumer;

/** Listens for the stock WeatherData refresh click and global camera-button bindings. */
public final class WeatherRefreshAccessibilityService extends AccessibilityService {
    public static final String WEATHER_PACKAGE = "com.byd.weatherdata";
    public static final String REFRESH_VIEW_ID = "com.byd.weatherdata:id/iv_refresh";

    private static volatile WeatherRefreshAccessibilityService activeService;
    final TabletStatusStrip tabletStrip = new TabletStatusStrip(this);
    private static final Object connectionLock = new Object();
    private static final CopyOnWriteArraySet<ConnectionListener> connectionListeners =
            new CopyOnWriteArraySet<>();
    private static volatile boolean connected;
    private final Handler steeringHandler = new Handler(Looper.getMainLooper());
    private final CameraButtonGesturePolicy steeringGestures = new CameraButtonGesturePolicy(
            ViewConfiguration.getLongPressTimeout(), steeringMultiPressTimeout());
    private final MusicMediaKeyPolicy.RoutedKeys routedMusicKeys =
            new MusicMediaKeyPolicy.RoutedKeys();
    private final Runnable steeringTimeout = this::handleSteeringTimeout;
    private static Consumer<KeyEvent> wheelKeyObserver;
    private final List<ReplayMark> replayMarks = new ArrayList<>();
    private IBinder steeringEndpoint;
    private SharedPreferences steeringPreferences;
    private String foregroundPackage = "";
    private AvasMicrophoneCapture microphone;
    private CallsRuntime callsRuntime;
    private AvasConfig.Engine engineConfig = AvasConfig.Engine.defaults();
    private final SharedPreferences.OnSharedPreferenceChangeListener steeringPreferenceListener =
            (preferences, key) -> {
                if (callsRuntime != null) callsRuntime.onPreferencesChanged(preferences, key);
                if (AvasAudioLibrary.PREF_CONFIG.equals(key)) {
                    refreshEngineConfig(preferences);
                    if (!engineConfig.enabled && steeringGestures.learningAction()
                            == CameraButtonBindings.Action.AvasEngine) steeringGestures.cancelLearning();
                }
                if (microphone != null) {
                    if ((AvasMicrophoneSettings.ENABLED.equals(key)
                            && !AvasMicrophoneSettings.enabled(preferences))
                            || (GuardRecovery.KEY_USER_SHUTDOWN.equals(key)
                            && GuardRecovery.isUserShutdownActive(this))) microphone.stop(false);
                    if (AvasMicrophoneSettings.VOLUME.equals(key))
                        microphone.volume(AvasMicrophoneSettings.volume(preferences));
                    if (AvasMicrophoneSettings.NOISE_SUPPRESSION.equals(key)
                            || AvasMicrophoneSettings.ECHO_CANCELLATION.equals(key))
                        microphone.processing(preferences);
                }
                if (!isSteeringPreference(key)) return;
                if (key == null || SteeringKeyTraining.KEY.equals(key)) {
                    steeringGestures.setTraining(SteeringKeyTraining.load(preferences));
                }
                steeringGestures.bindingsChanged(currentAssignments(preferences));
                syncSteeringTimeout();
            };

    static boolean startMicrophone() {
        WeatherRefreshAccessibilityService service = activeService;
        if (service == null || service.microphone == null) return false;
        service.steeringHandler.post(service.microphone::start);
        return true;
    }

    static void stopMicrophone() {
        WeatherRefreshAccessibilityService service = activeService;
        if (service != null && service.microphone != null)
            service.steeringHandler.post(() -> service.microphone.stop(false));
    }

    static boolean ownsMicrophone(String sessionId) {
        WeatherRefreshAccessibilityService service = activeService;
        return service != null && service.microphone != null && service.microphone.owns(sessionId);
    }

    static void microphoneUnavailable(String sessionId) {
        WeatherRefreshAccessibilityService service = activeService;
        if (service != null && service.microphone != null) service.microphone.unavailable(sessionId);
    }

    static void microphoneEvent(String line) {
        WeatherRefreshAccessibilityService service = activeService;
        if (service == null || service.microphone == null) return;
        try {
            org.json.JSONObject event = new org.json.JSONObject(line);
            String kind = event.optString("kind");
            if ("avas_microphone_status".equals(kind) || "avas_status".equals(kind))
                service.microphone.accept(event);
            else if ("helper_ping_failed".equals(kind))
                service.steeringHandler.post(() -> service.microphone.stop(true));
        } catch (org.json.JSONException ignored) {}
    }

    @Override public int onStartCommand(android.content.Intent intent, int flags, int startId) {
        if (intent != null && AvasMicrophoneCapture.ACTION_STOP.equals(intent.getAction())
                && microphone != null) microphone.stop(false);
        return START_NOT_STICKY;
    }

    static boolean beginCameraButtonLearning(
            Context context, CameraButtonBindings.Action action) {
        WeatherRefreshAccessibilityService service = activeService;
        if (service == null) {
            CameraHelperService.requestWeatherAccessibilityRecovery(context, "learning");
            return false;
        }
        if (action == null || GuardRecovery.isUserShutdownActive(service)
                || LegacySettingsImporter.blocksRuntime(service)) return false;
        if (action == CameraButtonBindings.Action.AvasMicrophone
                && !AvasMicrophoneSettings.enabled(service.getSharedPreferences("settings", 0)))
            return false;
        if (action == CameraButtonBindings.Action.AvasEngine && !service.engineConfig.enabled)
            return false;
        service.steeringHandler.removeCallbacks(service.steeringTimeout);
        service.steeringGestures.beginLearning(action);
        return true;
    }

    /** Only the open training dialog observes keys, including on top of an OEM screen. */
    public static void observeWheelKeys(Context context, Consumer<KeyEvent> observer) {
        wheelKeyObserver = observer;
        WeatherRefreshAccessibilityService service = activeService;
        if (service != null) service.clearSteeringState();
        else CameraHelperService.requestWeatherAccessibilityRecovery(context, "wheel_training");
    }

    public static void stopObservingWheelKeys(Consumer<KeyEvent> observer) {
        if (wheelKeyObserver == observer) wheelKeyObserver = null;
    }

    static void cancelSteeringButtonLearning() {
        cancelCameraButtonLearning();
    }

    static void cancelCameraButtonLearning() {
        WeatherRefreshAccessibilityService service = activeService;
        if (service == null) return;
        service.steeringGestures.cancelLearning();
        service.syncSteeringTimeout();
    }

    static boolean isCameraButtonLearning(CameraButtonBindings.Action action) {
        WeatherRefreshAccessibilityService service = activeService;
        return service != null && service.steeringGestures.learningAction() == action;
    }

    static boolean isCameraButtonLearning() {
        WeatherRefreshAccessibilityService service = activeService;
        return service != null && service.steeringGestures.isLearning();
    }

    public interface ConnectionListener {
        void onAccessibilityConnectionChanged(boolean connected);
    }

    public static boolean isConnected() {
        return connected;
    }

    public static void addConnectionListener(ConnectionListener listener) {
        if (listener != null) connectionListeners.add(listener);
    }

    public static void removeConnectionListener(ConnectionListener listener) {
        if (listener != null) connectionListeners.remove(listener);
    }

    static boolean awaitConnection(long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + Math.max(0, timeoutMs);
        synchronized (connectionLock) {
            while (!connected) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) return false;
                try {
                    connectionLock.wait(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    private static void publishConnection(boolean value) {
        synchronized (connectionLock) {
            if (connected == value) return;
            connected = value;
            connectionLock.notifyAll();
        }
        CameraHelperService.accessibilityConnectionChanged(value);
        for (ConnectionListener listener : connectionListeners) {
            try {
                listener.onAccessibilityConnectionChanged(value);
            } catch (RuntimeException ignored) {
                // An observer must not take down the global key-filter service.
            }
        }
    }

    private void publishDisconnectedIfActive() {
        if (activeService != this) return;
        activeService = null;
        TabletAccess.disconnected(this);
        publishConnection(false);
    }

    private void clearSteeringState() {
        steeringHandler.removeCallbacks(steeringTimeout);
        steeringGestures.cancelLearning();
        steeringGestures.cancelActions();
        dispatchSteeringResult(steeringGestures.takeCancellations(), preferences());
    }

    private void resetSteeringState() {
        steeringHandler.removeCallbacks(steeringTimeout);
        steeringGestures.reset();
        dispatchSteeringResult(steeringGestures.takeCancellations(), preferences());
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        releaseRoutedMusicKeys();
        resetSteeringState();
        if (steeringPreferences != null) {
            steeringPreferences.unregisterOnSharedPreferenceChangeListener(
                    steeringPreferenceListener);
        }
        steeringPreferences = getSharedPreferences("settings", MODE_PRIVATE);
        steeringGestures.setTraining(SteeringKeyTraining.load(steeringPreferences));
        refreshEngineConfig(steeringPreferences);
        if (microphone != null) microphone.stop(false);
        microphone = new AvasMicrophoneCapture(this);
        steeringPreferences.registerOnSharedPreferenceChangeListener(steeringPreferenceListener);
        activeService = this;
        callsRuntime = CallsRuntime.attachAndGet(this);
        publishConnection(true);
        TabletAccess.connected(this);
    }

    static void replayMusicForeground() {
        WeatherRefreshAccessibilityService service = activeService;
        if (service != null) service.steeringHandler.post(() -> {
            if (service == activeService && !service.foregroundPackage.isEmpty())
                service.publishMusicForeground();
        });
    }

    private void publishMusicForeground() {
        SharedPreferences prefs = preferences();
        if (prefs.getBoolean("music_visualizer_enabled", false)
                && prefs.getBoolean("music_capture_focus_on_open", true))
            CameraHelperService.noteMusicForegroundPackage(foregroundPackage);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        if (callsRuntime != null) callsRuntime.onAccessibilityEvent(event);
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence packageName = event.getPackageName();
            String value = packageName == null ? "" : packageName.toString();
            String next = MusicMediaKeyPolicy.isValidPackage(value) ? value : "";
            if (!next.equals(foregroundPackage)) {
                foregroundPackage = next;
                publishMusicForeground();
            }
            return;
        }
        if (event.getEventType() != AccessibilityEvent.TYPE_VIEW_CLICKED
                || event.getPackageName() == null
                || !WEATHER_PACKAGE.contentEquals(event.getPackageName())
                || !preferences().getBoolean(WeatherRuntime.PREF_ENABLED, false)) {
            return;
        }
        AccessibilityNodeInfo source = event.getSource();
        if (source == null) return;
        try {
            if (!REFRESH_VIEW_ID.equals(source.getViewIdResourceName())) return;
            CameraHelperService.weatherRefreshRequested(this, "oem_button", null);
        } catch (RuntimeException ignored) {
            // A host callback must never kill AccessibilityService.
        } finally {
            source.recycle();
        }
    }

    @Override
    public boolean onKeyEvent(KeyEvent event) {
        if (event == null) return false;
        if (isReplay(event)) return false;
        if (dispatchRoutedMusicKeyTail(event)) return true;
        long now = SystemClock.uptimeMillis();
        IBinder endpoint = refreshSteeringEndpoint();
        if (GuardRecovery.isUserShutdownActive(this)
                || LegacySettingsImporter.blocksRuntime(this)) {
            // Stop accepting new cycles, but finish consuming any cycle this filter already owns.
            clearSteeringState();
            return dispatchSteeringResult(steeringGestures.onKey(event, now,
                    java.util.Collections.emptyList(), false, true), preferences());
        }
        SharedPreferences preferences = preferences();
        Consumer<KeyEvent> observer = wheelKeyObserver;
        CameraButtonGesturePolicy.Result result = steeringGestures.onKey(event, now,
                currentAssignments(preferences), endpoint != null, observer != null);
        syncSteeringTimeout();
        if (observer != null) {
            if (!result.consumed && event.getDeviceId() >= 0) observer.accept(event);
            return result.consumed;
        }
        if (dispatchSteeringResult(result, preferences)) {
            logInitialMediaKey(event, "camera_assignment_or_learning");
            return true;
        }
        if (!MusicMediaKeyPolicy.shouldRouteInitialDown(
                preferences.getBoolean("music_visualizer_enabled", false),
                preferences.getBoolean("music_capture_focus_on_open", true),
                steeringGestures.isLearning(), result.consumed,
                event.getKeyCode(), event.getAction(), event.getRepeatCount())) {
            logInitialMediaKey(event, "disabled_or_ineligible");
            return false;
        }
        logInitialMediaKey(event, "helper_dispatch");
        if (!CameraHelperService.dispatchMusicMediaKey(
                foregroundPackage, event.getKeyCode(), event.getAction(),
                event.getRepeatCount(), event.getDownTime(), event.getEventTime())) return false;
        routedMusicKeys.begin(event.getKeyCode(), event.getDownTime());
        return true;
    }

    private void logInitialMediaKey(KeyEvent event, String reason) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0
                && MusicMediaKeyPolicy.isMediaKey(event.getKeyCode())) {
            CameraHelperService.logMusicKeyDecision(event.getKeyCode(), reason, foregroundPackage);
        }
    }

    private boolean dispatchRoutedMusicKeyTail(KeyEvent event) {
        int keyCode = event.getKeyCode();
        long downTime = event.getDownTime();
        boolean keyUp = event.getAction() == KeyEvent.ACTION_UP;
        boolean repeat = event.getAction() == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() > 0;
        if (!routedMusicKeys.owns(keyCode, downTime) || (!keyUp && !repeat)) return false;
        if (keyUp) routedMusicKeys.finish(keyCode, downTime);
        // The DOWN was already routed, so always consume its tail even if helper/session died.
        CameraHelperService.dispatchMusicMediaKey(
                foregroundPackage, keyCode, event.getAction(), event.getRepeatCount(),
                downTime, event.getEventTime());
        return true;
    }

    private void releaseRoutedMusicKeys() {
        long now = SystemClock.uptimeMillis();
        for (java.util.Map.Entry<Integer, Long> routed : routedMusicKeys.drain().entrySet()) {
            long downTime = routed.getValue();
            CameraHelperService.dispatchMusicMediaKey("", routed.getKey(),
                    KeyEvent.ACTION_UP, 0, downTime, Math.max(downTime, now));
        }
    }

    private void handleSteeringTimeout() {
        if (GuardRecovery.isUserShutdownActive(this)
                || LegacySettingsImporter.blocksRuntime(this)) {
            clearSteeringState();
            return;
        }
        SharedPreferences preferences = preferences();
        refreshSteeringEndpoint();
        dispatchSteeringResult(steeringGestures.advance(
                SystemClock.uptimeMillis(), currentAssignments(preferences)), preferences);
        syncSteeringTimeout();
    }

    private boolean dispatchSteeringResult(CameraButtonGesturePolicy.Result result,
            SharedPreferences preferences) {
        for (List<KeyEvent> sequence : result.stock) {
            long start = SystemClock.uptimeMillis();
            if (!SteeringKeyReplay.valid(sequence)) {
                CameraHelperService.logSteeringKey("steering_replay", "id", start,
                        "status", "incomplete_physical_sequence", "events", sequence.size());
                continue;
            }
            replayMarks.removeIf(mark -> mark.until < start);
            KeyEvent first = sequence.get(0);
            for (KeyEvent event : sequence) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    replayMarks.add(new ReplayMark(event.getKeyCode(), event.getSource(),
                            event.getScanCode(), event.getDownTime(),
                            start + 65_000L));
                }
            }
            CameraHelperService.logSteeringKey("steering_replay", "id", start,
                    "status", "requested", "key", first.getKeyCode(), "events", sequence.size());
            CameraHelperService.replaySteeringKey(steeringEndpoint, sequence, start);
        }
        for (SteeringKeyReplay.Part part : result.continuations) {
            long start = SystemClock.uptimeMillis();
            replayMarks.removeIf(mark -> mark.until < start);
            for (KeyEvent event : part.events) {
                replayMarks.removeIf(mark -> mark.code == event.getKeyCode()
                        && mark.source == event.getSource() && mark.scan == event.getScanCode()
                        && mark.down == event.getDownTime());
                replayMarks.add(new ReplayMark(event.getKeyCode(), event.getSource(),
                        event.getScanCode(), event.getDownTime(), start + 65_000L));
            }
            CameraHelperService.replaySteeringKey(steeringEndpoint, part.events, start, part.id, part.end);
        }
        if (result.learnedAction != null) {
            CameraButtonBindings.Binding current = CameraButtonBindings.load(
                    preferences, result.learnedAction);
            CameraButtonBindings.save(preferences, result.learnedAction,
                    CameraButtonBindings.Binding.observed(result.learnedKeyCode, current.press));
            CameraProbeActivity.publishCameraSteeringButtonCaptured(result.learnedAction);
            if (result.learnedAction == CameraButtonBindings.Action.AvasEngine) {
                CameraHelperService.configureAvas(this);
            }
        }
        dispatchSteeringActions(result.actions, preferences);
        for (java.util.EnumSet<CameraButtonBindings.Action> actions : result.additionalActions) {
            dispatchSteeringActions(actions, preferences);
        }
        return result.consumed;
    }

    private void dispatchSteeringActions(java.util.EnumSet<CameraButtonBindings.Action> actions,
            SharedPreferences preferences) {
        if (actions.isEmpty()) return;
        CameraHelperService.logSteeringKey("steering_action", "actions", actions.toString());
        if (actions.contains(CameraButtonBindings.Action.ReverseSource)) {
            CameraHelperService.requestReverseSteeringToggle(this);
        }
        if (actions.contains(CameraButtonBindings.Action.DistanceVisibility)) CameraHelperService.distanceToggle(this);
        boolean source = actions.contains(CameraButtonBindings.Action.MirrorSource);
        boolean visibility = actions.contains(
                CameraButtonBindings.Action.MirrorVisibility);
        if (source || visibility) {
            CameraHelperService.requestMirrorButtonAction(this, source, visibility);
        }
        if (actions.contains(CameraButtonBindings.Action.AvasMicrophone)
                && microphone != null) microphone.toggle();
        if (actions.contains(CameraButtonBindings.Action.AvasEngine)) {
            CameraHelperService.toggleAvasEngine(this);
        }
        if (actions.contains(CameraButtonBindings.Action.HazardThanks)) {
            CameraButtonBindings.Binding binding = CameraButtonBindings.load(
                    preferences, CameraButtonBindings.Action.HazardThanks);
            CameraHelperService.requestHazardThanks(this,
                    "steering key " + binding.keyCode + " " + binding.press.name());
        }
    }

    private IBinder refreshSteeringEndpoint() {
        IBinder endpoint = CameraHelperService.steeringReplayEndpoint();
        if (steeringEndpoint != null && steeringEndpoint != endpoint) steeringGestures.cancelActions();
        steeringEndpoint = endpoint;
        return endpoint;
    }

    private boolean isReplay(KeyEvent event) {
        if (event.getDeviceId() != android.view.KeyCharacterMap.VIRTUAL_KEYBOARD) return false;
        long now = SystemClock.uptimeMillis();
        replayMarks.removeIf(mark -> mark.until < now);
        return replayMarks.stream().anyMatch(mark -> mark.code == event.getKeyCode()
                && mark.source == event.getSource() && mark.scan == event.getScanCode()
                && mark.down == event.getDownTime());
    }

    private static final class ReplayMark {
        final int code, source, scan;
        final long down, until;

        ReplayMark(int code, int source, int scan, long down, long until) {
            this.code = code;
            this.source = source;
            this.scan = scan;
            this.down = down;
            this.until = until;
        }
    }

    private void syncSteeringTimeout() {
        dispatchSteeringResult(steeringGestures.takeCancellations(), preferences());
        steeringHandler.removeCallbacks(steeringTimeout);
        long deadline = steeringGestures.nextDeadline();
        if (deadline != Long.MAX_VALUE) steeringHandler.postAtTime(steeringTimeout, deadline);
    }

    private SharedPreferences preferences() {
        return steeringPreferences != null
                ? steeringPreferences : getSharedPreferences("settings", MODE_PRIVATE);
    }

    private List<CameraButtonGesturePolicy.Assignment> currentAssignments(
            SharedPreferences preferences) {
        List<CameraButtonGesturePolicy.Assignment> result = java.util.Collections.emptyList();
        if (preferences.getBoolean(DistanceWidgetStore.ENABLED, false))
            result = addAssignment(result, preferences, CameraButtonBindings.Action.DistanceVisibility, 1L);
        result = addAssignment(result, preferences, CameraButtonBindings.Action.ReverseSource,
                CameraProbeActivity.reverseOwnerEpochSnapshot());
        boolean mirrorEnabled = RearviewMirrorSettings.enabled(preferences);
        if (mirrorEnabled && RearviewMirrorSettings.frontIntegrated(preferences)) {
            result = addAssignment(result, preferences, CameraButtonBindings.Action.MirrorSource, 3L);
        }
        if (mirrorEnabled) {
            result = addAssignment(result, preferences, CameraButtonBindings.Action.MirrorVisibility, 1L);
        }
        if (AvasMicrophoneSettings.enabled(preferences)) {
            result = addAssignment(result, preferences, CameraButtonBindings.Action.AvasMicrophone, 1L);
        }
        if (engineConfig.enabled && (engineConfig.exteriorEnabled || engineConfig.interiorEnabled)) {
            result = addAssignment(result, preferences, CameraButtonBindings.Action.AvasEngine, 1L);
        }
        if (HazardThanksSettings.enabled(preferences)) {
            result = addAssignment(result, preferences, CameraButtonBindings.Action.HazardThanks, 1L);
        }
        return result;
    }

    private void refreshEngineConfig(SharedPreferences preferences) {
        try {
            String json = preferences.getString(AvasAudioLibrary.PREF_CONFIG, "");
            engineConfig = json == null || json.isEmpty()
                    ? AvasConfig.Engine.defaults() : AvasConfig.parse(json).engine;
        } catch (RuntimeException invalidConfig) {
            engineConfig = AvasConfig.Engine.defaults();
        }
    }

    private static List<CameraButtonGesturePolicy.Assignment> addAssignment(
            List<CameraButtonGesturePolicy.Assignment> result,
            SharedPreferences preferences, CameraButtonBindings.Action action, long contextToken) {
        CameraButtonBindings.Binding binding = CameraButtonBindings.load(preferences, action);
        if (binding.source == CameraButtonBindings.Source.AndroidKey && binding.isAssigned()) {
            if (result.isEmpty()) result = new ArrayList<>(7);
            result.add(new CameraButtonGesturePolicy.Assignment(action, binding, contextToken));
        }
        return result;
    }

    void dispatchRescueButtonAction(CameraButtonBindings.Action action,
            CameraButtonBindings.Source source, CameraButtonBindings.Press press) {
        if (action == null || source == null || source == CameraButtonBindings.Source.AndroidKey
                || GuardRecovery.isUserShutdownActive(this)
                || LegacySettingsImporter.blocksRuntime(this)) return;
        SharedPreferences preferences = preferences();
        CameraButtonBindings.Binding binding = CameraButtonBindings.load(preferences, action);
        if (!binding.isAssigned() || binding.source != source || binding.press != press
                || !CameraButtonBindings.supports(action, source, press)) return;
        if (action == CameraButtonBindings.Action.AvasMicrophone) {
            if (AvasMicrophoneSettings.enabled(preferences) && microphone != null) microphone.toggle();
            return;
        }
        if (action == CameraButtonBindings.Action.HazardThanks) {
            if (HazardThanksSettings.enabled(preferences))
                CameraHelperService.requestHazardThanks(this,
                        source.name() + " " + press.name());
            return;
        }
        boolean mirrorEnabled = RearviewMirrorSettings.enabled(preferences);
        if (!mirrorEnabled) return;
        if (action == CameraButtonBindings.Action.MirrorSource) {
            if (RearviewMirrorSettings.frontIntegrated(preferences))
                CameraHelperService.requestMirrorButtonAction(this, true, false);
        } else if (action == CameraButtonBindings.Action.MirrorVisibility) {
            CameraHelperService.requestMirrorButtonAction(this, false, true);
        }
    }

    private static boolean isSteeringPreference(String key) {
        return key == null
                || SteeringKeyTraining.KEY.equals(key)
                || CameraButtonBindings.MICROPHONE_KEY_CODE.equals(key)
                || CameraButtonBindings.MICROPHONE_PRESS.equals(key)
                || CameraButtonBindings.MICROPHONE_SOURCE.equals(key)
                || CameraButtonBindings.ENGINE_KEY_CODE.equals(key)
                || CameraButtonBindings.ENGINE_PRESS.equals(key)
                || CameraButtonBindings.ENGINE_SOURCE.equals(key)
                || CameraButtonBindings.HAZARD_THANKS_KEY_CODE.equals(key)
                || CameraButtonBindings.HAZARD_THANKS_PRESS.equals(key)
                || CameraButtonBindings.HAZARD_THANKS_SOURCE.equals(key)
                || (CameraButtonBindings.HAZARD_THANKS_PRESS + "_android").equals(key)
                || AvasAudioLibrary.PREF_CONFIG.equals(key)
                || AvasMicrophoneSettings.ENABLED.equals(key)
                || HazardThanksSettings.ENABLED.equals(key)
                || ReverseSteeringButtonPreferences.KEY_CODE.equals(key)
                || CameraButtonBindings.MIRROR_SOURCE_KEY_CODE.equals(key)
                || CameraButtonBindings.MIRROR_SOURCE_PRESS.equals(key)
                || CameraButtonBindings.MIRROR_SOURCE_SOURCE.equals(key)
                || CameraButtonBindings.MIRROR_VISIBILITY_KEY_CODE.equals(key)
                || CameraButtonBindings.MIRROR_VISIBILITY_PRESS.equals(key)
                || CameraButtonBindings.MIRROR_VISIBILITY_SOURCE.equals(key)
                || RearviewMirrorSettings.PREF_ENABLED.equals(key)
                || RearviewMirrorSettings.PREF_FRONT_INTEGRATED.equals(key);
    }

    public static int steeringMultiPressTimeout() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ViewConfiguration.getMultiPressTimeout();
        }
        return ViewConfiguration.getDoubleTapTimeout();
    }

    @Override
    public void onInterrupt() {
        if (microphone != null) microphone.stop(false);
        if (callsRuntime != null) callsRuntime.onInterrupt();
        clearSteeringState();
        releaseRoutedMusicKeys();
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        if (microphone != null) microphone.stop(false);
        CallsRuntime.detach(this);
        callsRuntime = null;
        releaseRoutedMusicKeys();
        publishDisconnectedIfActive();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (microphone != null) microphone.stop(false);
        CallsRuntime.detach(this);
        callsRuntime = null;
        releaseRoutedMusicKeys();
        resetSteeringState();
        if (steeringPreferences != null) {
            steeringPreferences.unregisterOnSharedPreferenceChangeListener(
                    steeringPreferenceListener);
            steeringPreferences = null;
        }
        publishDisconnectedIfActive();
        super.onDestroy();
    }
}
