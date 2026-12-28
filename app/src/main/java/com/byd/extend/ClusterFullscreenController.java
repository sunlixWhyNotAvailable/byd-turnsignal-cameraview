package com.byd.extend;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.view.Display;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * One selected instrument display per camera runtime. All state belongs to the handler of DashboardLink;
 * hide continuations run on the camera handler.
 */
final class ClusterFullscreenController implements DisplayManager.DisplayListener {
    static final String PREF_AUTO_ENABLED = "cluster_auto_fullscreen_enabled";
    static final boolean DEFAULT_AUTO_ENABLED = true;
    static final String PREF_REVERSE_AUTO_SWITCH = "reverse_cluster_auto_switch_enabled";
    static final boolean DEFAULT_REVERSE_AUTO_SWITCH = false;
    static final String PREF_ALTERNATIVE = "cluster_alternative";
    static final String PREF_RESTORE = "cluster_restore";

    static void initialize(SharedPreferences settings, boolean existingInstall) {
        SharedPreferences.Editor edit = settings.edit();
        if (!settings.contains(PREF_ALTERNATIVE)) edit.putBoolean(PREF_ALTERNATIVE, !existingInstall);
        if (!settings.contains(PREF_RESTORE)) edit.putBoolean(PREF_RESTORE, !existingInstall);
        edit.apply();
    }

    interface Events { void log(String kind, Object... fields); }
    /** Permanent layers. Their names also identify the steering-wheel buttons that turn them on. */
    static final String MIRROR = "mirror", DISTANCE = "distance";
    private static final long HIDE_LIMIT_MS = 450;
    // LauncherMap acknowledges a mode before the instrument reports it. Keep the known initial mode meanwhile.
    private static final long SETTLE_MS = 1_000;
    // The stock map process stops shortly after vehicle OFF and must not be started again.
    private static final long POWER_OFF_LIMIT_MS = 1_000;
    // BYD HUD is sending its own commands: draw at once, but let them finish before switching.
    private static final long HUD_COMMANDS_LIMIT_MS = 500;
    // HUD waits 4 s for the end of a show.
    private static final long HUD_REPLY_LIMIT_MS = 3_000;
    private final Context shell;
    private final SharedPreferences settings;
    private final Handler handler;
    private final Handler cameras;
    private final DashboardLink hud;
    private final Events events;
    private final int appUid;
    private final Supplier<IBinder> client;
    private final DisplayManager displays;
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> new Thread(r, "cluster-oem"));
    private final ExecutorService navigation = Executors.newSingleThreadExecutor(r -> new Thread(r, "cluster-read"));
    private final Map<Object, Layer> layers = new HashMap<>();
    private final Set<String> buttons = new HashSet<>();
    /** Visible permanent layers that HUD's need keeps from switching the display. */
    private volatile Set<String> drawnOnly = Collections.emptySet();
    private long sequence;
    private volatile Run run;
    private Show show;
    private boolean stopped;
    private volatile Ticket ticket;

    private static final class Layer {
        String permanent; // null for a temporary layer
        boolean managed;  // Extend may switch the display for it
        boolean visible;
        boolean member;   // belongs to the show HUD is told about
    }

    /** What HUD knows. It ends when the last member layer is gone and every Extend command is over. */
    private static final class Show {
        final long id;
        int kind, command;
        boolean managed, hidden, releasing;
        Show(long id) { this.id = id; }
    }

    private static final class Run {
        final long id;
        final int display;
        final ClusterSession state;
        final long start = now();
        int used;
        volatile IBinder service;
        boolean navigationReady, lookupComplete, pending, returning, poweringOff;
        volatile boolean ended;
        volatile boolean wantsFrame;
        volatile boolean ownsProjection;
        boolean settled;  // the initial mode was read while HUD was not changing it
        boolean again;    // HUD commands ended after Extend had decided
        boolean sent, lost;
        int outcome;      // DashboardLink.REFUSED or UNKNOWN
        long waitUntil;
        long closing;
        long closeId;
        Object closingKey;
        int[] steps;
        int step;
        Runnable hide;
        Run(long id, int display, ClusterSession state) {
            this.id = id;
            this.display = display;
            this.state = state;
        }
    }

    static ClusterFullscreenController create(Context shell, SharedPreferences settings, DashboardLink hud,
            Handler cameras, int appUid, Supplier<IBinder> client, Events events) {
        try {
            return new ClusterFullscreenController(shell, settings, hud, cameras, appUid, client, events);
        } catch (RuntimeException | LinkageError failure) {
            events.log("cluster_switch_error", "operation", "initialize",
                    "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure));
            return null;
        }
    }

    ClusterFullscreenController(Context shell, SharedPreferences settings, DashboardLink hud, Handler cameras,
            int appUid, Supplier<IBinder> client, Events events) {
        this.shell = shell;
        this.settings = settings;
        this.hud = hud;
        this.handler = hud.handler;
        this.cameras = cameras;
        this.appUid = appUid;
        this.client = client;
        this.events = events;
        displays = (DisplayManager) shell.getSystemService(Context.DISPLAY_SERVICE);
        try {
            if (displays == null) throw new IllegalStateException("Cluster display service unavailable");
            displays.registerDisplayListener(this, handler);
            hud.attach(this);
        } catch (RuntimeException | LinkageError failure) {
            stopped = true;
            hud.detach(this);
            if (displays != null) {
                try { displays.unregisterDisplayListener(this); }
                catch (RuntimeException | LinkageError cleanup) { failure.addSuppressed(cleanup); }
            }
            io.shutdown();
            navigation.shutdown();
            throw failure;
        }
    }

    static ClusterFullscreenController of(Context context) {
        return context instanceof CameraRuntimeContext ? ((CameraRuntimeContext) context).cluster : null;
    }

    private static long now() { return SystemClock.elapsedRealtime(); }

    private void timing(Run r, String phase, long since) {
        if (DiagnosticLogPolicy.extended()) events.log("cluster_switch_timing", "session", r.id,
                "display", r.display, "phase", phase, "elapsed_ms", now() - since);
    }

    static long hideStart() { return DiagnosticLogPolicy.extended() ? now() : 0; }

    void hidden(String layer, long start, boolean success) {
        if (start > 0 && DiagnosticLogPolicy.extended()) events.log("cluster_switch_timing",
                "phase", "hidden", "layer", layer, "elapsed_ms", now() - start, "success", success);
    }

    private void error(Run r, String operation, String reason) {
        events.log("cluster_switch_error", "session", r.id, "display", r.display,
                "operation", operation, "error", reason);
    }

    private boolean elsewhere(Runnable work) {
        if (Looper.myLooper() == handler.getLooper()) return false;
        handler.post(work);
        return true;
    }

    private Display cluster() {
        try {
            return activeDisplay(Display.INVALID_DISPLAY);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            displayError("resolve", Display.INVALID_DISPLAY, failure);
            return null;
        }
    }

    private Display activeDisplay(int id) throws ReflectiveOperationException {
        Display display = CameraDisplayTarget.clusterDisplay(shell, id);
        return display == null || display.getState() == Display.STATE_OFF ? null : display;
    }

    private void displayError(String operation, int id, Throwable failure) {
        events.log("cluster_switch_error", "operation", operation, "display", id,
                "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure));
    }

    void prepare(Object key, boolean reverse) { prepare(key, reverse, null); }

    /** @param permanent the name of a layer that stays for the whole trip, or null for a temporary one */
    void prepare(Object key, boolean reverse, String permanent) {
        if (elsewhere(() -> prepare(key, reverse, permanent)) || stopped) return;
        Layer layer = layers.computeIfAbsent(key, ignored -> new Layer());
        layer.permanent = permanent;
        layer.managed |= ClusterSession.eligible(settings.getBoolean(PREF_AUTO_ENABLED, DEFAULT_AUTO_ENABLED),
                settings.getBoolean(PREF_REVERSE_AUTO_SWITCH, DEFAULT_REVERSE_AUTO_SWITCH), reverse);
        if (layer.managed && right(layer)) join(key);
    }

    private Run join(Object key) {
        if (run == null) {
            Display display = cluster();
            if (display == null) return null;
            run = new Run(++sequence, display.getDisplayId(), new ClusterSession(
                    settings.getBoolean(PREF_ALTERNATIVE, false), settings.getBoolean(PREF_RESTORE, false)));
            snapshot(run);
        }
        Run r = run;
        r.state.prepare(key);
        r.poweringOff = false;
        if (r.closing != 0) {
            flushHide(r);
            r.closingKey = null;
            // This layer may never get a frame, so only shown() stops a return already under way.
            if (!r.returning) r.closing = 0;
        }
        return r;
    }

    void shown(Object key) {
        if (elsewhere(() -> shown(key))) return;
        Layer layer = layers.get(key);
        if (layer == null) return;
        if (!layer.visible) {
            layer.visible = true;
            layer.member = right(layer);
        }
        if (layer.member && layer.managed) enter(key, layer);
        publish();
    }

    private void enter(Object key, Layer layer) {
        Run r = join(key);
        if (r == null || !r.state.shown(key)) return;
        r.wantsFrame = true;
        if (r.returning) {
            r.closing = 0;
            r.returning = false;
            r.steps = null;
            if (ticket != null) {
                if (ticket.dispatched) r.state.acquired = 0;
                cancelTicket();
            }
            if (!r.pending && r.state.acquired == 0) r.state.attempted = false;
        }
        // A permanent layer keeps HUD's 17, a camera needs the whole display.
        if (r.state.acquired == ClusterProjection.PARTIAL && layer.permanent == null) r.state.attempted = false;
        timing(r, "first_frame", r.start);
        advance(r);
    }

    /** Passing no continuation means the surface was lost or must disappear immediately. */
    void remove(Object key, Runnable hide) {
        if (elsewhere(() -> remove(key, hide))) return;
        Layer layer = layers.remove(key);
        Run r = run;
        if (r != null && hide == null && r.closingKey != null && key == r.closingKey) {
            flushHide(r);
            publish();
            return;
        }
        if (layer != null && layer.visible && layer.permanent == null && !temporaryVisible()) recheck(null);
        leave(key, hide);
        publish();
    }

    private void leave(Object key, Runnable hide) {
        Run r = run;
        if (r == null || !r.state.remove(key)) {
            onCameras(hide);
            return;
        }
        r.wantsFrame = r.state.visible();
        if (!r.wantsFrame && ticket != null && ticket.operation == ClusterSession.FULL
                && !ticket.dispatched) cancelTicket();
        if (!r.state.empty() || r.returning) {
            onCameras(hide);
            return;
        }
        r.hide = hide;
        r.closingKey = key;
        r.closing = Math.max(1L, now());
        long stamp = r.closeId = ++sequence;
        limitReply(r);
        // Coalesce an exchange of layers within this same camera decision.
        handler.post(() -> { if (run == r && r.closeId == stamp && r.closing != 0) advance(r); });
        // Only the picture has a deadline. The mode return continues without it.
        if (hide != null) handler.postDelayed(() -> {
            if (run == r && r.closeId == stamp && r.closing != 0) flushHide(r);
        }, HIDE_LIMIT_MS);
    }

    private void onCameras(Runnable hide) { if (hide != null) cameras.post(hide); }

    private boolean temporaryVisible() {
        for (Layer layer : layers.values()) if (layer.visible && layer.permanent == null) return true;
        return false;
    }

    /** A permanent layer may hold the display only when HUD needs nothing or the driver asked after HUD. */
    private boolean right(Layer layer) {
        return layer.permanent == null
                || !hud.app && (hud.need == 0 || buttons.contains(layer.permanent));
    }

    /** @param name one permanent layer, or null for all of them */
    private void recheck(String name) {
        for (Map.Entry<Object, Layer> entry : new ArrayList<>(layers.entrySet())) {
            Layer layer = entry.getValue();
            if (layer.permanent == null || !layer.visible || name != null && !name.equals(layer.permanent)
                    || layer.member == right(layer)) continue;
            layer.member = !layer.member;
            if (!layer.managed) continue;
            if (layer.member) enter(entry.getKey(), layer); else leave(entry.getKey(), null);
        }
    }

    /** The driver turned this permanent layer on with its button. */
    void button(String name) {
        if (elsewhere(() -> button(name))) return;
        buttons.add(name);
        recheck(name);
        publish();
    }

    /** The driver hid the layer, or opened Extend when the name is null. */
    void revoke(String name) {
        if (elsewhere(() -> revoke(name))) return;
        if (name == null) buttons.clear(); else buttons.remove(name);
    }

    /** Any thread. HUD's mode may cover this layer, so its button first shows it instead of hiding it. */
    boolean claim(String name) {
        if (!drawnOnly.contains(name)) return false;
        button(name);
        return true;
    }

    private void publish() {
        boolean visible = false, temporary = false, managed = false;
        Set<String> covered = new HashSet<>();
        Run r = run;
        boolean ending = r != null && (r.returning || r.closing != 0);
        for (Map.Entry<Object, Layer> entry : layers.entrySet()) {
            Layer layer = entry.getValue();
            if (!layer.visible) continue;
            if (layer.member) {
                visible = true;
                temporary |= layer.permanent == null;
                managed |= r != null && r.state.tracks(entry.getKey());
            } else if (layer.managed && !hud.app && hud.need != ClusterSession.FULL
                    && hud.container() != ClusterProjection.SHOW) covered.add(layer.permanent);
        }
        drawnOnly = covered;
        if (!visible) {
            if (show != null && !show.hidden) handler.post(this::conceal);
            return;
        }
        // A layer that is still preparing keeps the selected mode.
        managed |= r != null && !ending && !r.state.empty() && r.state.acquired != 0;
        // The mode returns before the remaining unmanaged layer gets a show of its own.
        if (show != null && show.managed && !managed && ending) return;
        if (show != null && show.releasing) {
            hud.released(show.id, 0, 0, DashboardLink.UNKNOWN);
            show = null;
        }
        int kind = temporary ? DashboardLink.TEMPORARY : DashboardLink.PERMANENT;
        int command = managed ? r.state.acquired : 0;
        if (show == null) show = new Show(hud.nextSession());
        else if (!show.hidden && show.kind == kind && show.managed == managed && show.command == command) return;
        show.kind = kind;
        show.managed = managed;
        show.command = command;
        show.hidden = false;
        hud.shown(show.id, kind, managed, command);
    }

    private void conceal() {
        if (show == null || show.hidden) return;
        for (Layer layer : layers.values()) if (layer.visible && layer.member) return;
        Run r = run;
        if (show.managed && r != null && !r.returning && !r.state.empty()) return; // a replacement is preparing
        hideShow();
        if (r == null || !show.managed || r.closing == 0) released(0, 0, DashboardLink.NOTHING);
    }

    private void hideShow() {
        if (show == null || show.hidden) return;
        show.hidden = true;
        hud.hidden(show.id);
    }

    private void released(int initialMode, int remaining, int result) {
        if (show == null) return;
        hideShow();
        long id = show.id;
        show = null;
        hud.released(id, initialMode, remaining, result);
        publish(); // an unmanaged layer that stayed visible starts a show of its own
    }

    /** Every Extend command of this show is over. */
    private void release(Run r) {
        boolean lost = r.lost || r.poweringOff;
        int remaining = r.state.acquired == ClusterProjection.PARTIAL ? ClusterProjection.SHOW : r.state.acquired;
        boolean untouched = remaining == 0 && !r.sent && hud.leftFull;
        if (untouched && r.state.initial == ClusterSession.FULL) remaining = ClusterSession.FULL;
        int result = lost ? DashboardLink.DISPLAY_LOST : r.outcome != 0 ? r.outcome
                : r.sent ? DashboardLink.DONE : DashboardLink.NOTHING;
        r.sent = r.again = false;
        r.outcome = 0;
        r.state.acquired = 0;
        r.state.kept = r.state.taken = false;
        r.ownsProjection = false;
        // A show can be over before its mode is read.
        hud.leftFull = !lost && (remaining == ClusterSession.FULL || untouched && r.state.initial == 0);
        if (!lost && remaining == ClusterProjection.SHOW) hud.holds(remaining);
        released(r.settled ? r.state.initial : 0, remaining, result);
    }

    void hudConnected() {
        if (show != null && !show.hidden) hud.shown(show.id, show.kind, show.managed, show.command);
    }

    /** Extend forgets the need and later removes only its own projection. */
    void hudLost() {
        if (run != null) run.state.kept = false;
        publish();
    }

    void hudNeed(boolean fresh) {
        if (!fresh) {
            if (hud.need != 0) recheck(null);
            publish();
            return;
        }
        buttons.clear();
        Run r = run;
        boolean returning = show != null && (show.releasing || r != null && show.managed
                && (r.returning || r.closing != 0 && r.state.empty()));
        boolean permanentDrawn = false;
        for (Layer layer : layers.values()) permanentDrawn |= layer.visible && layer.managed && layer.permanent != null;
        int container = hud.container();
        int decision = DashboardLink.decide(returning, show == null ? 0 : show.kind, show != null && show.managed,
                r == null ? 0 : r.state.acquired, permanentDrawn && cluster() != null,
                hud.need, container, hud.nativeMode(), hud.app);
        // HUD must know the decision before anything that follows from it.
        if (decision == DashboardLink.TAKE) {
            hud.holds(0);
            hud.decision(decision, container != 0 ? container : r == null ? 0 : r.state.acquired);
            take(container);
        } else if (decision == DashboardLink.ALREADY_FULL) {
            r.state.kept = true;
            hud.holds(r.state.acquired);
            hud.decision(decision, r.state.acquired);
        } else {
            hud.decision(decision, show == null ? 0 : show.command);
            if (decision == DashboardLink.WAIT) {
                if (returning) shorten(r);
                else if (show.managed && show.kind == DashboardLink.PERMANENT) recheck(null);
            }
        }
        publish();
    }

    /** HUD needs nothing any more and leaves its projection to the layers that are still visible. */
    private void take(int container) {
        if (show != null) {
            take(run, container);
            return;
        }
        for (Map.Entry<Object, Layer> entry : new ArrayList<>(layers.entrySet())) {
            Layer layer = entry.getValue();
            if (!layer.visible || !layer.managed || layer.permanent == null) continue;
            layer.member = true;
            Run r = join(entry.getKey());
            if (r == null) continue;
            r.state.attempted = true; // the projection is already there
            take(r, container);
            enter(entry.getKey(), layer);
        }
    }

    private static void take(Run r, int container) {
        r.state.taken = true;
        r.state.kept = false;
        if (r.state.acquired == 0) r.state.acquired = container;
        r.ownsProjection = true;
    }

    /** HUD has a new need and waits: finish what is already on its way and drop the rest. */
    private void shorten(Run r) {
        if (r == null || hud.need == 0 || !r.returning || r.poweringOff) return;
        if (r.steps == null) r.steps = steps(r, 0);
        else {
            if (ticket != null && !ticket.dispatched) {
                cancelTicket();
                r.step--;
            }
            r.steps = Arrays.copyOf(r.steps, r.step);
            limitReply(r);
        }
        advance(r);
    }

    private void limitReply(Run r) {
        Ticket sent = ticket;
        if (hud.need == 0 || sent == null) return;
        handler.postDelayed(() -> {
            if (ticket != sent) return;
            cancelTicket();
            completed(r, sent.operation, new ClusterFullscreenProtocol.Result(
                    "no LauncherMap reply within 3000ms while HUD waits", false, sent.dispatched), sent.start);
        }, HUD_REPLY_LIMIT_MS);
    }

    void hudCommands(boolean begin) {
        Run r = run;
        if (r != null && begin) {
            // HUD selects another mode, so the one kept for a quick return is out of date.
            if (r.state.empty() && !r.returning && r.closing == 0) finish(r);
        } else if (r != null && !r.returning && r.state.visible()) {
            r.again = r.state.attempted;
            advance(r);
        }
        publish();
    }

    private void flushHide(Run r) {
        Runnable hide = r.hide;
        r.hide = null;
        if (hide != null) {
            if (r.closing != 0) timing(r, "hide_requested", r.closing);
            onCameras(hide);
        }
    }

    private int read(Run r) {
        try { return ClusterProjection.readNavigation(); }
        catch (Exception | LinkageError failure) {
            error(r, "INSTRUMENT_NAVI_TYPE", ClusterFullscreenProtocol.stackTrace(failure));
            return 0;
        }
    }

    private void snapshot(Run r) {
        navigation.execute(() -> {
            if (r.ended) return;
            int mode = read(r);
            handler.post(() -> {
                if (run != r || r.state.attempted && r.navigationReady) return;
                r.state.initial = mode;
                r.settled = !hud.series && !hud.settling();
                r.navigationReady = true;
                timing(r, "snapshot", r.start);
                advance(r);
            });
        });
        io.execute(() -> {
            if (r.ended) return;
            // 18 may follow on this thread before the handler learns about the service.
            try { r.service = ClusterProjection.service(); }
            catch (Exception | LinkageError failure) {
                error(r, "auto_container_lookup", ClusterFullscreenProtocol.stackTrace(failure));
            }
            handler.post(() -> {
                if (run != r) return;
                r.lookupComplete = true;
                timing(r, "auto_container_lookup", r.start);
                advance(r);
            });
        });
        handler.postDelayed(() -> {
            if (run != r) return;
            if (!r.navigationReady) {
                error(r, "snapshot", "navigation read exceeded 500ms; initial mode unknown");
                r.navigationReady = true;
            }
            if (r.state.alternative && !r.lookupComplete && r.state.initial != ClusterSession.FULL)
                error(r, "auto_container_lookup", "lookup still pending after 500ms");
            advance(r);
        }, 500);
    }

    private void advance(Run r) {
        if (run != r || r.pending || ticket != null) return;
        if (!r.returning) {
            if (!r.state.empty()) {
                if (!r.navigationReady || (r.state.alternative || hud.container() == ClusterProjection.PARTIAL)
                        && !r.lookupComplete) return;
                if (!r.state.visible() || waitForHud(r)) return;
                int op;
                if (r.again) {
                    op = r.state.again(r.service != null, hud.container(), hud.nativeMode());
                    if (hud.container() == ClusterProjection.SHOW) r.ownsProjection = false;
                    publish();
                } else {
                    if (!r.state.attempted && hud.settling() && hud.nativeMode() != 0) {
                        r.state.initial = hud.nativeMode();
                        r.settled = false;
                    }
                    op = r.state.begin(r.service != null, hud.container());
                }
                r.again = false;
                if (op != 0) dispatch(r, op);
                return;
            }
            if (r.state.acquired == 0 && !r.state.taken) { finish(r); return; }
            r.returning = true;
            r.step = 0;
            hideShow();
            // Nothing follows 18 at vehicle OFF, so it does not wait for a read.
            if ((hud.need == 0 || r.poweringOff) && r.state.restore && r.state.initial != 0
                    && !(r.poweringOff && r.state.projection())) {
                long closing = r.closeId;
                navigation.execute(() -> {
                    if (r.ended) return;
                    int current = read(r);
                    handler.post(() -> plan(r, closing, current));
                });
                handler.postDelayed(() -> {
                    if (run != r || r.closeId != closing || !r.returning || r.steps != null) return;
                    error(r, "return", "navigation read exceeded 500ms; current mode unknown");
                    plan(r, closing, 0);
                }, 500);
                return;
            }
            r.steps = steps(r, 0);
        }
        if (r.steps == null) return;
        if (r.step == r.steps.length) returned(r);
        else dispatch(r, r.steps[r.step++]);
    }

    private void plan(Run r, long closing, int current) {
        if (run != r || r.closeId != closing || !r.returning || r.steps != null) return;
        r.steps = steps(r, current);
        advance(r);
    }

    private int[] steps(Run r, int current) {
        return r.poweringOff ? r.state.atPowerOff(current) : r.state.end(hud.need, hud.method, current);
    }

    private boolean waitForHud(Run r) {
        if (!hud.series || r.state.attempted) {
            r.waitUntil = 0;
            return false;
        }
        if (r.waitUntil == 0) {
            r.waitUntil = now() + HUD_COMMANDS_LIMIT_MS;
            handler.postDelayed(() -> { if (run == r) advance(r); }, HUD_COMMANDS_LIMIT_MS);
        }
        return now() < r.waitUntil;
    }

    /** The return is over. A layer that appears before the mode settles reuses the known initial mode. */
    private void returned(Run r) {
        boolean settling = r.step > 0 && r.steps[r.step - 1] <= ClusterSession.FULL;
        if (r.poweringOff || (r.state.empty() && !settling)) { finish(r); return; }
        flushHide(r);
        r.closing = 0;
        r.closingKey = null;
        r.returning = false;
        r.steps = null;
        release(r);
        r.state.attempted = false;
        long stamp = r.closeId = ++sequence;
        if (settling) handler.postDelayed(() -> {
            if (run == r && r.closeId == stamp && r.state.empty()) finish(r);
        }, SETTLE_MS);
        else {
            // Someone may have selected another mode, so the waiting layer needs a new reading.
            r.navigationReady = false;
            snapshot(r);
        }
    }

    private void dispatch(Run r, int op) {
        long started = now();
        timing(r, "dispatch_" + op, r.returning ? r.closing : r.start);
        if (op <= ClusterSession.FULL) {
            IBinder app = client.get();
            if (app == null) {
                completed(r, op, new ClusterFullscreenProtocol.Result(
                        "no attached LauncherMap client", false, false), started);
                return;
            }
            Ticket next = new Ticket(r, ++sequence, op, app, started);
            ticket = next;
            next.send(false);
            handler.postDelayed(() -> {
                if (ticket != next) return;
                cancelTicket();
                completed(r, op, new ClusterFullscreenProtocol.Result(
                        "LauncherMap response deadline exceeded", false, next.dispatched), started);
            }, 19_000);
            return;
        }
        r.pending = true;
        io.execute(() -> {
            if (r.ended || (op == ClusterProjection.SHOW && !r.wantsFrame)
                    || (op == ClusterProjection.END && (!r.ownsProjection || r.wantsFrame))) {
                handler.post(() -> {
                    r.pending = false;
                    if (op == ClusterProjection.SHOW) r.state.attempted = false;
                    advance(r);
                });
                return;
            }
            ClusterFullscreenProtocol.Result result = ClusterProjection.send(r.service, op);
            if (result.succeeded()) r.ownsProjection = op == ClusterProjection.SHOW;
            if (op == ClusterProjection.END) r.ownsProjection = false; // never repeat an ambiguous release
            if (!result.succeeded()) error(r, "auto_container_" + op, result.state() + ": " + result.error);
            handler.post(() -> {
                r.pending = false;
                completed(r, op, result, started);
            });
        });
    }

    private void completed(Run r, int op, ClusterFullscreenProtocol.Result result, long started) {
        if (run != r) return;
        timing(r, "reply_" + op, started);
        if (!result.succeeded()) {
            if (result.indeterminate) r.outcome = DashboardLink.UNKNOWN;
            else if (r.outcome == 0) r.outcome = DashboardLink.REFUSED;
            if (op <= ClusterSession.FULL) error(r, "LauncherMap_" + op, result.state() + ": " + result.error);
            if (r.state.fallback(op, result.indeterminate)) {
                dispatch(r, ClusterSession.FULL);
                return;
            }
            if (r.returning) { returned(r); return; }
        } else if (op == ClusterProjection.SHOW || op == ClusterSession.FULL) {
            r.used = op;
            r.sent = true;
            r.state.acquired = op;
            if (r.outcome == DashboardLink.REFUSED) r.outcome = 0; // the other method worked
            if (op == ClusterProjection.SHOW && hud.container() == ClusterProjection.PARTIAL) hud.holds(0);
            publish();
        } else {
            r.sent = true;
            // 18 removes a projection, but not a stock mode selected under it.
            if (op != ClusterProjection.END || r.state.acquired != ClusterSession.FULL) r.state.acquired = 0;
            if (!r.returning) r.state.attempted = false;
        }
        advance(r);
    }

    private void cancelTicket() {
        Ticket old = ticket;
        ticket = null;
        if (old != null) {
            if (old.operation == ClusterSession.FULL && !old.dispatched) old.owner.state.attempted = false;
            old.send(true);
        }
    }

    /** Each app attachment receives only a single-use permission to answer its own request. */
    private final class Ticket extends Binder {
        final Run owner;
        final long request, start;
        final int operation;
        final IBinder app;
        volatile boolean dispatched;

        Ticket(Run owner, long request, int operation, IBinder app, long start) {
            this.owner = owner;
            this.request = request;
            this.operation = operation;
            this.app = app;
            this.start = start;
        }

        void send(boolean cancel) {
            Bundle data = new Bundle();
            data.putLong("session", owner.id);
            data.putLong("request", request);
            data.putInt("operation", operation);
            data.putBoolean("cancel", cancel);
            data.putBinder("reply", this);
            Parcel parcel = Parcel.obtain();
            try {
                parcel.writeInterfaceToken(CameraRuntimeHost.CALLBACK);
                parcel.writeBundle(data);
                if (!app.transact(CameraRuntimeHost.CLUSTER_COMMAND, parcel, null, IBinder.FLAG_ONEWAY))
                    throw new android.os.RemoteException("cluster callback transaction rejected");
            } catch (android.os.RemoteException | RuntimeException failure) {
                error(owner, cancel ? "cancel_launcher" : "dispatch_launcher",
                        ClusterFullscreenProtocol.stackTrace(failure));
                if (!cancel) {
                    ticket = null;
                    completed(owner, operation, new ClusterFullscreenProtocol.Result(
                            ClusterFullscreenProtocol.stackTrace(failure), false, false), start);
                }
            } finally { parcel.recycle(); }
        }

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (Binder.getCallingUid() != appUid) throw new SecurityException("cluster app caller required");
            data.enforceInterface(ClusterLauncherClient.REPLY);
            boolean valid = data.readLong() == owner.id && data.readLong() == request
                    && this == ticket && client.get() == app;
            if (valid && (code == ClusterLauncherClient.CURRENT || code == ClusterLauncherClient.DISPATCH)) {
                valid = !owner.ended && (operation == ClusterSession.FULL ? owner.wantsFrame : !owner.wantsFrame);
                if (valid && code == ClusterLauncherClient.DISPATCH) dispatched = true;
                valid &= this == ticket;
            } else if (valid && code == ClusterLauncherClient.RESULT) {
                String message = data.readString();
                boolean uncertain = data.readInt() != 0;
                long bound = data.readLong(), sent = data.readLong();
                if (message == null) throw new IllegalArgumentException("missing LauncherMap result");
                handler.post(() -> {
                    if (ticket != this || client.get() != app) return;
                    ticket = null;
                    if (DiagnosticLogPolicy.extended())
                        events.log("cluster_switch_timing", "session", owner.id, "request", request,
                                "phase", "launcher", "operation", operation, "bind_ms", bound,
                                "sent_ms", sent, "reply_ms", now());
                    completed(owner, operation, new ClusterFullscreenProtocol.Result(message, false, uncertain), start);
                });
            } else if (valid) return false;
            reply.writeNoException();
            reply.writeInt(valid ? 1 : 0);
            return true;
        }
    }

    void clientChanged() {
        if (elsewhere(this::clientChanged)) return;
        Ticket old = ticket;
        if (old == null || old.app == client.get()) return;
        ticket = null;
        if (old.dispatched) old.owner.outcome = DashboardLink.UNKNOWN;
        error(old.owner, "LauncherMap_" + old.operation, "attachment lost; outcome indeterminate");
        if (old.owner.returning) returned(old.owner);
        else advance(old.owner);
    }

    private void finish(Run r) {
        if (run != r) return;
        run = null;
        r.ended = true;
        if (ticket != null && ticket.dispatched) r.outcome = DashboardLink.UNKNOWN;
        cancelTicket();
        // HUD goes on using this projection for its own application.
        if (!r.lost && !r.poweringOff && r.state.acquired == ClusterProjection.SHOW
                && r.state.end(hud.need, hud.method, 0).length == 0) r.ownsProjection = false;
        events.log("cluster_switch_session", "session", r.id, "display", r.display,
                "initial", r.state.initial, "alternative", r.state.alternative,
                "restore", r.state.restore, "projection_service", r.service != null,
                "accepted_operation", r.used, "power_off", r.poweringOff, "projection_owner_before",
                r.state.taken ? "hud" : "unknown");
        flushHide(r);
        if (!r.pending && !r.ownsProjection) {
            release(r);
            return;
        }
        hideShow();
        Show ending = show;
        if (ending != null) ending.releasing = true;
        // Serialized behind an in-flight 16, even if the layer deadline or display loss came first.
        io.execute(() -> {
            ClusterFullscreenProtocol.Result result = null;
            if (r.ownsProjection) {
                r.ownsProjection = false;
                result = ClusterProjection.send(r.service, ClusterProjection.END);
                if (!result.succeeded()) error(r, "auto_container_cleanup_18", result.error);
            }
            ClusterFullscreenProtocol.Result cleanup = result;
            handler.post(() -> {
                if (ending == null || show != ending) return;
                if (cleanup != null && !cleanup.succeeded()) {
                    r.outcome = cleanup.indeterminate ? DashboardLink.UNKNOWN : DashboardLink.REFUSED;
                    r.state.acquired = ClusterProjection.SHOW;
                } else {
                    r.sent |= cleanup != null;
                    if (r.state.acquired != ClusterSession.FULL) r.state.acquired = 0;
                }
                release(r);
            });
        });
    }

    /** The display or the whole vehicle is gone, and every projection with it. */
    private void displayLost() {
        hud.clearHeld();
        layers.clear();
        if (run != null) {
            run.lost = true;
            finish(run);
        } else released(0, 0, DashboardLink.DISPLAY_LOST);
        publish();
    }

    void reset() {
        if (elsewhere(this::reset)) return;
        displayLost();
    }

    /** Vehicle OFF: hide at once and send at most one return command, without a retry after wake. */
    void powerOff() {
        if (elsewhere(this::powerOff)) return;
        hud.clearHeld();
        layers.clear();
        Run r = run;
        if (r == null) {
            released(0, 0, DashboardLink.DISPLAY_LOST);
            publish();
            return;
        }
        if (r.poweringOff) return;
        r.poweringOff = true;
        r.state.clear();
        r.wantsFrame = false;
        if (ticket != null && ticket.operation == ClusterSession.FULL && !ticket.dispatched) cancelTicket();
        flushHide(r);
        r.closingKey = null;
        r.closing = Math.max(1L, now());
        r.closeId = ++sequence;
        // Once a navigation command was sent, finish that sequence: 1 must still be followed by 2.
        if (r.returning && (r.step == 0 || r.steps[r.step - 1] > ClusterSession.FULL)) {
            r.returning = false;
            r.steps = null;
        }
        advance(r);
        handler.postDelayed(() -> { if (run == r && r.poweringOff) finish(r); }, POWER_OFF_LIMIT_MS);
        publish();
    }

    boolean controls(Object key) {
        Run r = run;
        return r != null && r.state.tracks(key);
    }

    /** Runs on the camera handler: a pending picture disappears before its controller closes. */
    void shutdown() {
        FutureTask<Runnable> stop = new FutureTask<>(() -> {
            Runnable hide = run == null ? null : run.hide;
            if (run != null) run.hide = null;
            stopped = true;
            layers.clear();
            if (run != null) finish(run); else released(0, 0, DashboardLink.NOTHING);
            hud.detach(this);
            try { displays.unregisterDisplayListener(this); }
            catch (RuntimeException | LinkageError failure) {
                events.log("cluster_switch_error", "operation", "unregister_display",
                        "error", com.byd.extend.remote.CameraViewingDiagnostics.describe(failure));
            } finally {
                io.shutdown();
                navigation.shutdown();
            }
            return hide;
        });
        if (!elsewhere(stop)) stop.run();
        try {
            Runnable hide = stop.get(1, TimeUnit.SECONDS);
            if (hide != null) hide.run();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            events.log("cluster_switch_error", "operation", "shutdown",
                    "error", ClusterFullscreenProtocol.stackTrace(interrupted));
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            events.log("cluster_switch_error", "operation", "shutdown",
                    "error", ClusterFullscreenProtocol.stackTrace(failure));
        }
    }

    @Override public void onDisplayAdded(int id) {}
    @Override public void onDisplayRemoved(int id) { displayEvent(id, true); }
    @Override public void onDisplayChanged(int id) { displayEvent(id, false); }

    private void displayEvent(int id, boolean removed) {
        if (stopped) return;
        Run r = run;
        if (r != null) {
            if (r.display != id || r.poweringOff) return;
        } else if (layers.isEmpty() && show == null && !hud.leftFull
                && hud.container() == 0 && hud.nativeMode() == 0) return;
        try {
            if (r != null && removed || activeDisplay(r == null ? Display.INVALID_DISPLAY : id) == null)
                displayLost();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            // A failed lookup is not confirmation that the projection ended.
            displayError(removed ? "display_removed" : "display_changed", id, failure);
        }
    }
}
