package com.byd.extend;

import android.os.Binder;
import android.os.Bundle;
import android.os.DeadObjectException;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;

/**
 * Protocol 1 with BYD HUD about the shared instrument display. It lives as long as the helper process,
 * so the HUD need and the numbers survive a replaced camera runtime. All state belongs to its handler,
 * which camera work never blocks: HUD waits only 1 s for a decision.
 */
final class DashboardLink {
    static final String HUD_PACKAGE = "com.bydhud.app";
    static final int PROTOCOL = 1;
    static final String CONNECT_INTERFACE = "com.byd.apps.dashboard.IConnect";
    static final String DISPLAY_INTERFACE = "com.byd.apps.dashboard.IDisplay";
    static final String HUD_INTERFACE = "com.byd.apps.dashboard.IHud";
    static final int CONNECT = 1;
    static final int NEED = 1, COMMANDS = 2;
    static final int DECISION = 1, SHOWN = 2, HIDDEN = 3, RELEASED = 4, STOPPED = 5;
    static final int ACT = 1, WAIT = 2, ALREADY_FULL = 3, TAKE = 4;
    static final int TEMPORARY = 1, PERMANENT = 2;
    static final int METHOD_CONTAINER = 2;
    static final int DONE = 1, NOTHING = 2, REFUSED = 3, UNKNOWN = 4, DISPLAY_LOST = 5;
    // The instrument confirms a mode later than LauncherMap accepts it.
    private static final long SETTLE_MS = 1_000;
    private static final long NEVER = Long.MIN_VALUE / 2;

    final Handler handler;
    private final ClusterFullscreenController.Events events;
    private ClusterFullscreenController controller;
    private Endpoint endpoint;
    private long sessions, open;
    private boolean stopping;

    private long seq, seriesSeq;
    private int container, nativeMode;
    private long heldSleep, seriesEnd;
    int need, method;
    boolean app, series;
    /** Mode 4 stayed on after an earlier show and HUD has sent no commands since. */
    boolean leftFull;

    DashboardLink(Handler handler, ClusterFullscreenController.Events events) {
        this.handler = handler;
        this.events = events;
        forget();
    }

    private void run(Runnable work) {
        if (Looper.myLooper() == handler.getLooper()) work.run(); else handler.post(work);
    }

    private void forget() {
        seq = seriesSeq = Long.MIN_VALUE;
        need = method = 0;
        app = series = false;
        seriesEnd = NEVER;
        clearHeld();
    }

    /** The first matching row of the contract's decision table. Without a show {@code kind} is 0. */
    static int decide(boolean returning, int kind, boolean managed, int command,
            boolean permanentDrawn, int need, int container, int nativeMode, boolean app) {
        if (returning) return WAIT;
        if (kind == 0) return need == 0 && container != 0 && !app && permanentDrawn ? TAKE : ACT;
        if (managed) {
            if (need == 0) return TAKE;
            return need == ClusterSession.FULL
                    && (command == ClusterProjection.SHOW || command == ClusterSession.FULL)
                    ? ALREADY_FULL : WAIT;
        }
        return kind == TEMPORARY && (container != 0 || nativeMode >= 3) ? WAIT : ACT;
    }

    void attach(ClusterFullscreenController next) {
        if (Looper.myLooper() == handler.getLooper()) controller = next;
        else if (!handler.post(() -> controller = next))
            throw new IllegalStateException("Dashboard handler rejected cluster attachment");
    }
    void detach(ClusterFullscreenController old) { if (controller == old) controller = null; }

    /** Any thread. The app has already verified the HUD package, signature and UID. */
    IBinder connect(IBinder hud, int uid) throws RemoteException {
        Endpoint next = new Endpoint(hud, uid);
        hud.linkToDeath(next, 0);
        handler.post(() -> {
            if (endpoint != null) lost(endpoint, "replaced");
            endpoint = next;
            events.log("dashboard_link", "state", "connected", "hud_uid", uid);
            if (controller != null) controller.hudConnected();
        });
        return next;
    }

    /** Extend stops while its process stays alive, so HUD would not notice it on its own. */
    void stop() {
        run(() -> {
            if (endpoint == null) return;
            // An open show first ends with its own HIDDEN and RELEASED.
            if (open != 0) { stopping = true; return; }
            send(STOPPED, new Bundle());
            lost(endpoint, "stopped");
        });
    }

    void close() { handler.getLooper().quitSafely(); }

    private void lost(Endpoint old, String reason) {
        if (endpoint != old) return;
        endpoint = null;
        stopping = false;
        open = 0;
        old.hud.unlinkToDeath(old, 0);
        forget();
        events.log("dashboard_link", "state", "disconnected", "reason", reason);
        if (controller != null) controller.hudLost();
    }

    // Deep sleep stops only the uptime clock, and every projection ends with it.
    private static long slept() { return SystemClock.elapsedRealtime() - SystemClock.uptimeMillis(); }
    private boolean current() { return slept() - heldSleep < 1_000; }
    /** What HUD holds in AutoContainer: 0, 16 or 17. */
    int container() { return current() ? container : 0; }
    /** The last 30011 command accepted from HUD, or 0. */
    int nativeMode() { return current() ? nativeMode : 0; }

    private void hold(int container, int nativeMode) {
        this.container = container;
        this.nativeMode = nativeMode;
        heldSleep = slept();
    }

    /** Vehicle OFF, sleep and a lost display end every projection; the need itself stays. */
    void clearHeld() {
        hold(0, 0);
        leftFull = false;
    }

    /** HUD now owns this mode, or forgets its projection when Extend took or covered it. */
    void holds(int command) {
        if (endpoint == null) return;
        if (command == ClusterSession.FULL) hold(container(), command); else hold(command, nativeMode());
    }

    /** The mode HUD has just selected may not be readable yet. */
    boolean settling() { return !series && SystemClock.elapsedRealtime() - seriesEnd < SETTLE_MS; }

    private void need(long number, int need, int method, int container, int nativeMode,
            boolean app, boolean fresh) {
        if (fresh ? number <= seq : number < seq) {
            events.log("dashboard_link", "state", "stale_need", "seq", number, "current_seq", seq);
            return;
        }
        seq = number;
        this.need = need;
        this.method = method;
        this.app = app;
        hold(container, nativeMode);
        events.log("dashboard_need", "seq", number, "need", need, "method", method, "container", container,
                "native_mode", nativeMode, "app", app, "event", fresh ? 1 : 2);
        if (controller != null) controller.hudNeed(fresh);
        else if (fresh) decision(ACT, 0);
    }

    private void commands(long number, boolean begin, int container, int nativeMode) {
        // A series may end after a newer need, but it must still end.
        if (number < (begin ? seq : seriesSeq)) {
            events.log("dashboard_link", "state", "stale_commands", "seq", number, "current_seq", seq);
            return;
        }
        hold(container, nativeMode);
        series = begin;
        if (begin) {
            seriesSeq = number;
            leftFull = false;
        } else seriesEnd = SystemClock.elapsedRealtime();
        events.log("dashboard_commands", "seq", number, "phase", begin ? 1 : 2, "container", container,
                "native_mode", nativeMode);
        if (controller != null) controller.hudCommands(begin);
    }

    void decision(int decision, int command) {
        Bundle message = new Bundle();
        message.putLong("seq", seq);
        message.putInt("decision", decision);
        message.putInt("command", command);
        events.log("dashboard_decision", "seq", seq, "decision", decision, "command", command);
        send(DECISION, message);
    }

    long nextSession() { return ++sessions; }

    void shown(long session, int kind, boolean managed, int command) {
        if (endpoint == null) return;
        open = session;
        Bundle message = session(session);
        message.putInt("kind", kind);
        message.putBoolean("managed", managed);
        message.putInt("command", command);
        events.log("dashboard_shown", "session", session, "show_kind", kind, "managed", managed, "command", command);
        send(SHOWN, message);
    }

    void hidden(long session) {
        if (endpoint == null) return;
        events.log("dashboard_hidden", "session", session);
        send(HIDDEN, session(session));
    }

    void released(long session, int initialMode, int remaining, int result) {
        if (endpoint == null) return;
        Bundle message = session(session);
        message.putInt("initialMode", initialMode);
        message.putInt("remaining", remaining);
        message.putInt("result", result);
        events.log("dashboard_released", "session", session, "initial_mode", initialMode,
                "remaining", remaining, "result", result);
        send(RELEASED, message);
        open = 0;
        if (stopping) stop();
    }

    private static Bundle session(long session) {
        Bundle message = new Bundle();
        message.putLong("session", session);
        return message;
    }

    private void send(int code, Bundle message) {
        Endpoint target = endpoint;
        if (target == null) return;
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(HUD_INTERFACE);
            data.writeBundle(message);
            if (!target.hud.transact(code, data, null, IBinder.FLAG_ONEWAY))
                throw new RemoteException("IHud transaction " + code + " rejected");
        } catch (RemoteException | RuntimeException failure) {
            events.log("dashboard_link_error", "operation", "send_" + code,
                    "error", ClusterFullscreenProtocol.stackTrace(failure));
            // The caller is still in the middle of its own state change.
            if (failure instanceof DeadObjectException) handler.post(() -> lost(target, "dead_object"));
        } finally { data.recycle(); }
    }

    private final class Endpoint extends Binder implements IBinder.DeathRecipient {
        final IBinder hud;
        final int uid;

        Endpoint(IBinder hud, int uid) {
            this.hud = hud;
            this.uid = uid;
        }

        @Override public void binderDied() { handler.post(() -> lost(this, "died")); }

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (Binder.getCallingUid() != uid) throw new SecurityException("BYD HUD caller required");
            if (code != NEED && code != COMMANDS) return super.onTransact(code, data, reply, flags);
            data.enforceInterface(DISPLAY_INTERFACE);
            Bundle message = data.readBundle(getClass().getClassLoader());
            if (message == null) throw new IllegalArgumentException("missing dashboard message");
            long number = message.getLong("seq", -1);
            int container = message.getInt("container"), nativeMode = message.getInt("nativeMode");
            boolean valid = number >= 0 && nativeMode >= 0 && nativeMode <= 4 && (container == 0
                    || container == ClusterProjection.SHOW || container == ClusterProjection.PARTIAL);
            Runnable work;
            if (code == NEED) {
                int need = message.getInt("need", -1), method = message.getInt("method");
                int event = message.getInt("event");
                boolean app = message.getBoolean("app");
                valid &= need >= 0 && need <= 4 && method >= 0 && method <= 2 && (event == 1 || event == 2);
                work = () -> need(number, need, method, container, nativeMode, app, event == 1);
            } else {
                int phase = message.getInt("phase");
                valid &= phase == 1 || phase == 2;
                work = () -> commands(number, phase == 1, container, nativeMode);
            }
            if (valid) handler.post(() -> { if (endpoint == this) work.run(); });
            else events.log("dashboard_link_error", "operation", "receive_" + code,
                    "error", "invalid fields: " + message);
            return true;
        }
    }
}
