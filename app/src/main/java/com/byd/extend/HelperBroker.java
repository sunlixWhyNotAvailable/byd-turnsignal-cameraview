package com.byd.extend;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.EnumMap;
import java.util.UUID;

/** App process only. The provider introduces verified endpoints; it never forwards their operations. */
final class HelperBroker {
    static final String METHOD = "helperRegistration";
    static final String MARKER = ".extend-binder-ready";
    static final String STOP = "shutdown";
    private static final String generation = UUID.randomUUID().toString();
    private static final Object lock = new Object();
    private static final EnumMap<HelperRegistration, Slot> slots = new EnumMap<>(HelperRegistration.class);
    private static volatile Context app;
    private static SharedPreferences records;
    private static String apk;
    private static volatile boolean shutdown;
    private static File marker;
    private static final long REJOIN_MS = 1800;
    private static long grace;

    private static final class Slot {
        String launched;
        long expires;
        String saved;
        IBinder endpoint;
        int pid;
    }

    static void open(Context context) {
        try {
            synchronized (lock) {
                app = context.getApplicationContext();
                marker = null;
                shutdown = GuardRecovery.isUserShutdownActive(app);
                apk = CameraViewingShellProtocol.currentApkIdentity(app);
                records = app.getSharedPreferences("helper_binder_sessions", Context.MODE_PRIVATE);
                int boot = Settings.Global.getInt(app.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
                String install = apk + "#" + boot;
                if (!install.equals(records.getString("install", null))) {
                    if (records.getAll().isEmpty()) return;
                    String previous = records.getString("install", "");
                    records.edit().clear().apply();
                    // Wake old fallback owners to check their own installed APK, without adopting them.
                    if (boot >= 0 && previous.endsWith("#" + boot)) signal();
                    else clearMarker();
                    return;
                }
                for (HelperRegistration role : HelperRegistration.values()) {
                    String saved = records.getString(role.name(), null);
                    if (saved != null) slot(role).saved = saved;
                }
                if (hasSessions()) signal();
            }
        } catch (Exception e) { failure("open", null, e); }
    }

    private static Slot slot(HelperRegistration role) {
        return slots.computeIfAbsent(role, key -> new Slot());
    }

    private static boolean hasSessions() {
        for (Slot s : slots.values()) if (s.saved != null) return true;
        return false;
    }

    static void shutdownChanged(boolean active) {
        synchronized (lock) {
            if (shutdown == active) return;
            // On cold Shutdown the service still needs its old endpoints to send the existing
            // stop/suspend RPCs. Allow only pinned survivors while the saved flag blocks new starts.
            if (active && Looper.myLooper() != Looper.getMainLooper()) {
                long deadline = System.nanoTime() + REJOIN_MS * 1_000_000L;
                while (awaitingSurvivors()) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) break;
                    try { lock.wait(1 + left / 1_000_000); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
            }
            shutdown = active;
            if (app != null && hasSessions()) signal();
            lock.notifyAll();
        }
    }

    private static boolean awaitingSurvivors() {
        for (Slot s : slots.values()) if (s.saved != null && s.endpoint == null) return true;
        return false;
    }

    private static void signal() {
        try {
            File directory = app.getExternalFilesDir(null);
            if (directory == null) throw new IOException("External files directory unavailable");
            marker = new File(directory, MARKER);
            File tmp = new File(directory, MARKER + ".tmp");
            // A late survivor still needs a live receiver to deliver its authenticated teardown.
            String value = shutdown && !awaitingSurvivors() ? STOP : generation;
            Files.write(tmp.toPath(), value.getBytes(StandardCharsets.UTF_8));
            Files.move(tmp.toPath(), marker.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            if (!shutdown) grace = SystemClock.elapsedRealtime() + REJOIN_MS;
        } catch (Exception e) { failure("write_marker", null, e); }
    }

    private static void clearMarker() {
        try {
            File directory = app.getExternalFilesDir(null);
            if (directory != null) Files.deleteIfExists(new File(directory, MARKER).toPath());
        } catch (Exception e) { failure("remove_marker", null, e); }
        marker = null;
        grace = 0;
    }

    // Called with the launcher's own command result, never with a PID supplied by a joining child.
    static void launched(HelperRegistration role, String receipt) {
        if (receipt == null) return;
        synchronized (lock) {
            Slot s = slot(role);
            s.launched = receipt;
            s.expires = SystemClock.elapsedRealtime() + 25_000;
            lock.notifyAll();
        }
    }

    static IBinder current(HelperRegistration role, boolean awaitRejoin) {
        synchronized (lock) {
            Slot s = slots.get(role);
            if (s == null) return null;
            while (awaitRejoin && s.saved != null && s.endpoint == null && !shutdown
                    && Looper.myLooper() != Looper.getMainLooper()) {
                long remaining = grace - SystemClock.elapsedRealtime();
                if (remaining <= 0) break;
                try { lock.wait(remaining); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            return s.endpoint != null && s.endpoint.isBinderAlive() ? s.endpoint : null;
        }
    }

    // During recovery a valid receipt pins the previous process until its death is confirmed.
    static String pending(HelperRegistration role) {
        synchronized (lock) {
            Slot s = slots.get(role);
            if (s == null || s.saved == null || s.endpoint != null) return null;
            String[] parts = s.saved.split(":");
            return parts.length == 3 ? HelperRegistration.receipt("byd_launch_identity=" + parts[0] + ":" + parts[1]) : null;
        }
    }

    static Bundle call(Context context, String caller, String method, Bundle args) {
        int pid = Binder.getCallingPid();
        context.enforceCallingPermission(Manifest.permission.DUMP, "Extend helper handoff requires DUMP");
        if (Binder.getCallingUid() != 2000 || pid <= 1 || !"com.android.shell".equals(caller)
                || Process.myUid() != context.getApplicationInfo().uid || Process.myUid() / 100000 != 0
                || args == null || app == null || records == null || apk == null)
            throw new SecurityException("Unexpected helper caller or owner");
        HelperRegistration role = HelperRegistration.valueOf(args.getString("role", ""));
        try {
            if (!apk.equals(args.getString("apk")) || !apk.equals(CameraViewingShellProtocol.currentApkIdentity(context)))
                throw new SecurityException("Stale helper APK");
            if ("join".equals(method)) return join(role, pid, args);
            HelperRegistration target = HelperRegistration.valueOf(args.getString("target", ""));
            if (!role.needs(target)) throw new SecurityException("Unexpected helper relationship");
            verifySource(role, pid);
            if ("child".equals(method) && role == HelperRegistration.GUARD) {
                String id = HelperRegistration.receipt("byd_launch_identity=" + args.getString("receipt"));
                if (id == null) throw new SecurityException("Invalid camera launch identity");
                launched(target, id);
                return Bundle.EMPTY;
            }
            if (!"peer".equals(method)) throw new SecurityException("Unknown helper request");
            Bundle result = new Bundle();
            result.putBinder("peer", current(target, false));
            result.putString("pending", pending(target));
            return result;
        } catch (Exception e) {
            failure(method, role, e);
            throw new IllegalStateException("Helper handoff " + method + " for " + role + " pid=" + pid, e);
        }
    }

    private static void verifySource(HelperRegistration role, int pid) throws Exception {
        IBinder registered = HelperLinks.system(role);
        if (registered == null) registered = current(role, false);
        verifyEndpoint(role, registered, pid);
    }

    private static Bundle join(HelperRegistration role, int pid, Bundle args) throws Exception {
        String id = pid + ":" + args.getLong("ticks");
        String instance = args.getString("instance");
        IBinder endpoint = args.getBinder("endpoint");
        boolean reconnect = args.getBoolean("reconnect");
        String expected = args.getString("generation");
        if ((!reconnect && (shutdown || GuardRecovery.isUserShutdownActive(app)))
                || LegacySettingsImporter.blocksRuntime(app))
            throw new IllegalStateException("Runtime stopped");
        if (reconnect && !generation.equals(expected)) throw new SecurityException("Expired app generation");
        if (HelperLinks.system(role) != null) throw new SecurityException("Service already registered");
        long deadline = SystemClock.elapsedRealtime() + 5000;
        synchronized (lock) {
            Slot s = slot(role);
            while (!reconnect && !shutdown && !id.equals(s.launched)) {
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0) throw new SecurityException("No matching launcher receipt");
                lock.wait(left);
            }
            authorize(s, id, instance, endpoint, reconnect);
        }
        event(role, reconnect ? "rejoin" : "add_service_denied", pid, args.getString("detail"));
        // A nested callback must run as Extend. The shell caller and launch are checked above.
        long token = Binder.clearCallingIdentity();
        try { verifyEndpoint(role, endpoint, pid); }
        finally { Binder.restoreCallingIdentity(token); }
        boolean stopLate;
        synchronized (lock) {
            Slot s = slot(role);
            authorize(s, id, instance, endpoint, reconnect);
            stopLate = shutdown;
            if (s.endpoint != endpoint) {
                endpoint.linkToDeath(() -> removed(role, endpoint), 0);
                String identity = id + ":" + instance;
                if (!reconnect) {
                    int boot = Settings.Global.getInt(app.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
                    if (!records.edit().putString("install", apk + "#" + boot)
                            .putString(role.name(), identity).commit())
                        throw new IOException("Cannot retain helper identity");
                }
                s.saved = identity;
                s.launched = null;
                s.endpoint = endpoint;
                s.pid = pid;
                if (stopLate || marker == null || !marker.isFile()) signal();
                lock.notifyAll();
            }
        }
        if (stopLate && shutdown) {
            // The original shutdown pass already ran. Never launch or configure a new worker here.
            token = Binder.clearCallingIdentity();
            try {
                stopSurvivor(role, endpoint);
                event(role, "late_shutdown", pid, "acknowledged");
            } catch (Exception e) { failure("late_shutdown", role, e); }
            finally { Binder.restoreCallingIdentity(token); }
        } else {
            event(role, reconnect ? "rejoined_ready" : "handoff_ready", pid, "ping_ok");
        }
        Bundle result = new Bundle();
        result.putBinder("owner", owner);
        result.putString("generation", generation);
        result.putString("marker", marker == null ? null : marker.getAbsolutePath());
        return result;
    }

    private static void stopSurvivor(HelperRegistration role, IBinder endpoint) throws Exception {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(role.descriptor);
            int code;
            switch (role) {
                case GUARD: code = TurnSignalShellProtocol.TX_SHUTDOWN; break;
                case CAMERA: code = CameraShellProtocol.TX_SHUTDOWN; break;
                case AVM: code = StockAvmShellProtocol.TX_SHUTDOWN; break;
                case KEEPALIVE:
                    code = AvasRecoveryDaemonProtocol.TX_SHUTDOWN;
                    new AvasRecoveryDaemonProtocol.Control(UUID.randomUUID().toString(),
                            "explicit_shutdown", -1).writeTo(data);
                    break;
                case VIEWING:
                    code = CameraViewingShellProtocol.TX_REQUEST;
                    data.writeString("shutdown");
                    data.writeString("{}");
                    break;
                case MOTION:
                    try { MotionDetectorClient.suspendOemRetention(app); }
                    catch (Exception e) { failure("late_suspend_storage", role, e); }
                    String session = MotionDetectorClient.readStatus(app).sessionId;
                    if (!MotionDetectorProtocol.validSession(session) || !shutdown) return;
                    code = MotionDetectorProtocol.TX_EXPLICIT_SHUTDOWN;
                    data.writeString(session);
                    data.writeString("explicit_shutdown");
                    break;
                default: throw new IllegalArgumentException("Unknown helper " + role);
            }
            if (!shutdown) return;
            if (!endpoint.transact(code, data, reply, 0))
                throw new IllegalStateException("Shutdown transaction rejected " + code);
            reply.readException();
            if (role == HelperRegistration.MOTION && reply.readInt() != 1)
                throw new IllegalStateException("Motion shutdown not accepted");
        } finally { data.recycle(); reply.recycle(); }
    }

    private static final Binder owner = new Binder();

    private static void authorize(Slot s, String id, String instance, IBinder endpoint, boolean reconnect) {
        if ((shutdown && (!reconnect || s.endpoint != null)) || endpoint == null
                || (s.endpoint != null && s.endpoint != endpoint && s.endpoint.isBinderAlive())
                || (!reconnect && (s.launched == null || s.expires < SystemClock.elapsedRealtime()))
                || !HelperRegistration.canAttach(id, instance, s.saved, reconnect ? null : s.launched))
            throw new SecurityException("Helper instance or launch mismatch");
    }

    private static void removed(HelperRegistration role, IBinder old) {
        int pid;
        synchronized (lock) {
            Slot s = slot(role);
            if (s.endpoint != old) return;
            pid = s.pid;
            s.endpoint = null;
            s.saved = null;
            records.edit().remove(role.name()).apply();
            if (!hasSessions()) clearMarker();
            lock.notifyAll();
        }
        event(role, "removed", pid, null);
    }

    // Decode each role's existing ping, including the two camera protocols without an APK field.
    private static void verifyEndpoint(HelperRegistration role, IBinder binder, int pid) throws Exception {
        if (binder == null || !binder.isBinderAlive()) throw new SecurityException("Missing helper endpoint");
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(role.descriptor);
            if (!binder.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0))
                throw new SecurityException("Helper ping rejected");
            reply.readException();
            if (reply.readInt() != role.version) throw new SecurityException("Wrong protocol");
            if (role != HelperRegistration.KEEPALIVE && reply.readInt() != BuildConfig.VERSION_CODE)
                throw new SecurityException("Wrong build");
            if ((role == HelperRegistration.MOTION || role == HelperRegistration.VIEWING) && reply.readInt() != 2000)
                throw new SecurityException("Wrong helper UID");
            if (reply.readInt() != pid) throw new SecurityException("Wrong helper PID");
            if (role == HelperRegistration.CAMERA) {
                if (reply.readInt() != CameraShellProtocol.CAP_REVERSE_TOGGLE_MODE)
                    throw new SecurityException("Wrong camera capabilities");
            } else if (role != HelperRegistration.AVM && !apk.equals(reply.readString()))
                throw new SecurityException("Wrong helper APK");
            if (reply.dataAvail() != 0) throw new SecurityException("Unexpected ping data");
        } finally { reply.recycle(); data.recycle(); }
    }

    private static void event(HelperRegistration role, String stage, int pid, String detail) {
        AvasRecoveryJournal.event(app, "helper_binder", "role", String.valueOf(role), "stage", stage,
                "helper_pid", pid, "detail", detail == null ? "" : detail);
    }

    private static void failure(String stage, HelperRegistration role, Exception e) {
        Log.e("ExtendBinder", stage + " " + role, e);
        if (app != null) event(role, stage + "_failed", Binder.getCallingPid(), HelperStartupDiagnostics.describe(e));
    }
}
