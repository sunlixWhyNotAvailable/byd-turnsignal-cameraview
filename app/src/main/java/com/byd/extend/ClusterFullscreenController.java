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

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/** One selected instrument display per camera runtime. All state belongs to its handler. */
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
    private static final long HIDE_LIMIT_MS = 450;
    // LauncherMap acknowledges a mode before the instrument reports it. Keep the known initial mode meanwhile.
    private static final long SETTLE_MS = 1_000;
    // The stock map process stops shortly after vehicle OFF and must not be started again.
    private static final long POWER_OFF_LIMIT_MS = 1_000;
    private final Context shell;
    private final SharedPreferences settings;
    private final Handler handler;
    private final Events events;
    private final int appUid;
    private final Supplier<IBinder> client;
    private final DisplayManager displays;
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> new Thread(r, "cluster-oem"));
    private final ExecutorService navigation = Executors.newSingleThreadExecutor(r -> new Thread(r, "cluster-read"));
    private long sequence;
    private Run run;
    private boolean stopped;
    private volatile Ticket ticket;

    private static final class Run {
        final long id;
        final int display;
        final ClusterSession state;
        final long start = now();
        int used;
        IBinder service;
        boolean navigationReady, lookupComplete, pending, returning, poweringOff;
        volatile boolean ended;
        volatile boolean wantsFrame;
        boolean ownsProjection; // OEM worker only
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

    ClusterFullscreenController(Context shell, SharedPreferences settings, Handler handler,
            int appUid, Supplier<IBinder> client, Events events) {
        this.shell = shell;
        this.settings = settings;
        this.handler = handler;
        this.appUid = appUid;
        this.client = client;
        this.events = events;
        displays = (DisplayManager) shell.getSystemService(Context.DISPLAY_SERVICE);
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

    void prepare(Object key, boolean reverse) {
        if (Looper.myLooper() != handler.getLooper()) { handler.post(() -> prepare(key, reverse)); return; }
        if (stopped || !ClusterSession.eligible(settings.getBoolean(PREF_AUTO_ENABLED, DEFAULT_AUTO_ENABLED),
                settings.getBoolean(PREF_REVERSE_AUTO_SWITCH, DEFAULT_REVERSE_AUTO_SWITCH), reverse)) return;
        if (run == null) {
            Display display = CameraDisplayTarget.resolve(shell, CameraDisplayTarget.CLUSTER);
            if (display == null || display.getState() == Display.STATE_OFF) return;
            run = new Run(++sequence, display.getDisplayId(), new ClusterSession(
                    settings.getBoolean(PREF_ALTERNATIVE, false), settings.getBoolean(PREF_RESTORE, false)));
            displays.registerDisplayListener(this, handler);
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
    }

    void shown(Object key) {
        if (Looper.myLooper() != handler.getLooper()) { handler.post(() -> shown(key)); return; }
        Run r = run;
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
        timing(r, "first_frame", r.start);
        advance(r);
    }

    /** Passing no continuation means the surface was lost or must disappear immediately. */
    void remove(Object key, Runnable hide) {
        if (Looper.myLooper() != handler.getLooper()) { handler.post(() -> remove(key, hide)); return; }
        Run r = run;
        if (r != null && hide == null && r.closingKey != null && key == r.closingKey) {
            flushHide(r);
            return;
        }
        if (r != null && r.state.remove(key)) {
            r.wantsFrame = r.state.visible();
            if (!r.wantsFrame && ticket != null && ticket.operation == ClusterSession.FULL
                    && !ticket.dispatched) cancelTicket();
        } else {
            if (hide != null) hide.run();
            return;
        }
        if (!r.state.empty() || r.returning) {
            if (hide != null) hide.run();
            return;
        }
        r.hide = hide;
        r.closingKey = key;
        r.closing = Math.max(1L, now());
        long stamp = r.closeId = ++sequence;
        // Coalesce an exchange of layers within this same camera decision.
        handler.post(() -> { if (run == r && r.closeId == stamp && r.closing != 0) advance(r); });
        // Only the picture has a deadline. The mode return continues without it.
        if (hide != null) handler.postDelayed(() -> {
            if (run == r && r.closeId == stamp && r.closing != 0) flushHide(r);
        }, HIDE_LIMIT_MS);
    }

    private void flushHide(Run r) {
        Runnable hide = r.hide;
        r.hide = null;
        if (hide != null) {
            if (r.closing != 0) timing(r, "hide_requested", r.closing);
            hide.run();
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
                if (run != r || r.state.attempted) return;
                r.state.initial = mode;
                r.navigationReady = true;
                timing(r, "snapshot", r.start);
                advance(r);
            });
        });
        io.execute(() -> {
            if (r.ended) return;
            IBinder service = null;
            try { service = ClusterProjection.service(); }
            catch (Exception | LinkageError failure) {
                error(r, "auto_container_lookup", ClusterFullscreenProtocol.stackTrace(failure));
            }
            IBinder available = service;
            handler.post(() -> {
                if (run != r) return;
                r.service = available;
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
                if (!r.navigationReady || (r.state.alternative && !r.lookupComplete)) return;
                int op = r.state.begin(r.service != null);
                if (op != 0) dispatch(r, op);
                return;
            }
            if (r.state.acquired == 0) { finish(r); return; }
            r.returning = true;
            r.step = 0;
            // Nothing follows 18 at vehicle OFF, so it does not wait for a read.
            if (r.state.restore && r.state.initial != 0
                    && !(r.poweringOff && r.state.acquired == ClusterProjection.SHOW)) {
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

    private static int[] steps(Run r, int current) {
        return r.poweringOff ? r.state.atPowerOff(current) : r.state.finish(current);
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
        r.state.acquired = 0;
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
            if (op <= ClusterSession.FULL) error(r, "LauncherMap_" + op, result.state() + ": " + result.error);
            if (r.state.fallback(op, result.indeterminate)) {
                dispatch(r, ClusterSession.FULL);
                return;
            }
            if (r.returning) { returned(r); return; }
        } else if (op == ClusterProjection.SHOW || op == ClusterSession.FULL) {
            r.used = op;
            r.state.acquired = op;
        } else {
            r.state.acquired = 0;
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
        Ticket old = ticket;
        if (old == null || old.app == client.get()) return;
        ticket = null;
        error(old.owner, "LauncherMap_" + old.operation, "attachment lost; outcome indeterminate");
        if (old.owner.returning) returned(old.owner);
        else advance(old.owner);
    }

    private void finish(Run r) {
        if (run != r) return;
        run = null;
        r.ended = true;
        cancelTicket();
        displays.unregisterDisplayListener(this);
        // Serialized behind an in-flight 16, even if the layer deadline or display loss came first.
        if (r.service != null && r.state.alternative) io.execute(() -> {
            if (!r.ownsProjection) return;
            r.ownsProjection = false;
            ClusterFullscreenProtocol.Result result = ClusterProjection.send(r.service, ClusterProjection.END);
            if (!result.succeeded()) error(r, "auto_container_cleanup_18", result.error);
        });
        events.log("cluster_switch_session", "session", r.id, "display", r.display,
                "initial", r.state.initial, "alternative", r.state.alternative,
                "restore", r.state.restore, "projection_service", r.service != null,
                "accepted_operation", r.used, "power_off", r.poweringOff, "projection_owner_before", "unknown");
        flushHide(r);
    }

    void reset() { if (run != null) finish(run); }

    /** Vehicle OFF: hide at once and send at most one return command, without a retry after wake. */
    void powerOff() {
        Run r = run;
        if (r == null || r.poweringOff) return;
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
    }

    boolean controls(Object key) { return run != null && run.state.tracks(key); }
    void shutdown() { stopped = true; reset(); io.shutdown(); navigation.shutdown(); }

    @Override public void onDisplayAdded(int id) {}
    @Override public void onDisplayRemoved(int id) {
        if (run != null && run.display == id && !run.poweringOff) reset();
    }
    @Override public void onDisplayChanged(int id) {
        if (run == null || run.display != id || run.poweringOff) return;
        Display current = displays.getDisplay(id);
        if (current == null || current.getState() == Display.STATE_OFF) reset();
    }
}
