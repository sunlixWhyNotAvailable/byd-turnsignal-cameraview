package com.byd.extend;

import android.content.Context;
import android.os.Bundle;
import android.os.Environment;
import android.os.FileObserver;
import android.os.IBinder;
import android.os.Process;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** One role per shell process. Keep direct peer Binders alive across app process changes. */
final class HelperLinks {
    private static final ConcurrentHashMap<HelperRegistration, IBinder> peers = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<HelperRegistration, String> pending = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<HelperRegistration, String> children = new ConcurrentHashMap<>();
    private static volatile HelperLinks self;
    private final HelperRegistration role;
    private final IBinder endpoint;
    private final Context context;
    private final int ownerUid;
    private final String instance = UUID.randomUUID().toString();
    private java.util.function.Consumer<String> retire;
    private volatile boolean motionSuspended;
    private long startTicks;
    private volatile String apk;
    private volatile IBinder owner;
    private volatile String generation;
    private volatile File marker;

    private HelperLinks(HelperRegistration role, Context context, int ownerUid, IBinder endpoint) {
        this.role = role;
        this.context = context;
        this.ownerUid = ownerUid;
        this.endpoint = endpoint;
    }

    static void publish(HelperRegistration role, Context context, int ownerUid, IBinder endpoint)
            throws Exception {
        publish(role, context, ownerUid, endpoint, () -> {}, null);
    }

    static void publish(HelperRegistration role, Context context, int ownerUid, IBinder endpoint,
            Runnable initialize, java.util.function.Consumer<String> retire) throws Exception {
        HelperLinks local = new HelperLinks(role, context, ownerUid, endpoint);
        self = local;
        java.lang.reflect.Method add = Class.forName("android.os.ServiceManager")
                .getMethod("addService", String.class, IBinder.class);
        try {
            add.invoke(null, role.service, endpoint);
        } catch (InvocationTargetException | SecurityException denial) {
            if (!HelperRegistration.denied(denial)) throw denial;
            try {
                if (system(role) != null) throw new SecurityException("Existing service for " + role);
                local.retire = retire;
                local.startTicks = HelperRegistration.ticks(new String(Files.readAllBytes(
                        new File("/proc/self/stat").toPath()), StandardCharsets.US_ASCII));
                System.err.println("extend_join=" + Process.myPid() + ":" + local.startTicks + ":" + role);
                System.err.flush();
                initialize.run();
                local.join(null, HelperStartupDiagnostics.describe(denial));
                return;
            } catch (Exception failure) {
                denial.addSuppressed(failure);
                throw denial;
            }
        }
        initialize.run();
    }

    static IBinder system(HelperRegistration role) throws Exception {
        return (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, role.service);
    }

    static IBinder find(HelperRegistration target) throws Exception {
        IBinder primary = system(target);
        if (primary != null) {
            children.remove(target);
            return primary;
        }
        if (Process.myUid() != 2000) return HelperBroker.current(target, true);
        HelperLinks local = self;
        if (local == null || !local.role.needs(target)) return null;
        IBinder known = peers.get(target);
        if (known != null && known.isBinderAlive()) return known;
        // Guard can finish the launch command before a slow Camera or AVM reaches addService.
        String child = children.get(target);
        if (child != null && requested(target, child)) sendReceipt(target, child);
        // A mixed-mode consumer may itself be published normally. Do not start the app
        // to look for an absent peer on a device using only ServiceManager.
        if (local.generation == null && !defaultMarker().isFile()) return null;
        if (local.generation != null && (local.owner == null || !local.owner.isBinderAlive())) return null;
        Bundle request = new Bundle();
        request.putString("target", target.name());
        Bundle result = local.request("peer", request);
        String previous = result.getString("pending");
        if (previous == null) pending.remove(target); else pending.put(target, previous);
        IBinder peer = result.getBinder("peer");
        if (peer != null) peers.put(target, peer);
        return peer;
    }

    private static File defaultMarker() {
        return new File(Environment.getExternalStorageDirectory(), "Android/data/"
                + CameraViewingShellProtocol.OWNER_PACKAGE + "/files/" + HelperBroker.MARKER);
    }

    static String protect(HelperRegistration target, String command) {
        return HelperRegistration.protect(command, Process.myUid() == 2000
                ? pending.get(target) : HelperBroker.pending(target));
    }

    static void launched(HelperRegistration target, LocalAdbClient.Result launch) {
        if (!HelperRegistration.started(launch)) return;
        String receipt = HelperRegistration.receipt(launch.output);
        if (Process.myUid() != 2000) {
            HelperBroker.launched(target, receipt);
            return;
        }
        children.put(target, receipt);
        if (launch.output.contains("helper_handoff_pending")) sendReceipt(target, receipt);
    }

    private static boolean requested(HelperRegistration role, String receipt) throws IOException {
        try (RandomAccessFile log = new RandomAccessFile(role.log, "r")) {
            int length = (int) Math.min(log.length(), 4096);
            byte[] tail = new byte[length];
            log.seek(log.length() - length);
            log.readFully(tail);
            return new String(tail, StandardCharsets.US_ASCII).contains("extend_join=" + receipt + ":" + role);
        }
    }

    private static void sendReceipt(HelperRegistration target, String receipt) {
        if (!children.remove(target, receipt)) return;
        try {
            Bundle request = new Bundle();
            request.putString("target", target.name());
            request.putString("receipt", receipt);
            self.request("child", request);
        } catch (Exception e) {
            children.putIfAbsent(target, receipt);
            System.err.println("helper_child_receipt_failed " + target);
            e.printStackTrace(System.err);
        }
    }

    private Bundle request(String operation, Bundle args) throws Exception {
        Context shell = "com.android.shell".equals(context.getPackageName())
                ? context : TurnSignalShellMain.shellContext(context);
        if (Process.myUid() != 2000 || shell.getPackageManager()
                .getApplicationInfo(CameraViewingShellProtocol.OWNER_PACKAGE, 0).uid != ownerUid)
            throw new SecurityException("Unexpected helper or APK owner");
        if (apk == null) {
            String identity = CameraViewingShellProtocol.currentApkIdentity(shell);
            if (!identity.equals(System.getenv("CLASSPATH") + ":" + shell.getPackageManager()
                    .getPackageInfo(CameraViewingShellProtocol.OWNER_PACKAGE, 0).lastUpdateTime))
                throw new SecurityException("Helper APK changed");
            apk = identity;
        }
        args.putString("role", role.name());
        args.putString("apk", apk);
        try (CameraModeClient.ExternalProvider provider = new CameraModeClient.ExternalProvider(shell)) {
            Bundle reply = provider.call(HelperBroker.METHOD, operation, args);
            if (reply == null) throw new IOException("No reply to helper " + operation);
            return reply;
        }
    }

    private void join(String next, String detail) throws Exception {
        Bundle args = new Bundle();
        args.putLong("ticks", startTicks);
        args.putString("instance", instance);
        args.putBoolean("reconnect", next != null);
        args.putString("generation", next);
        args.putBinder("endpoint", endpoint);
        args.putString("detail", detail);
        Bundle reply = request("join", args);
        IBinder connected = reply.getBinder("owner");
        String epoch = reply.getString("generation");
        if (connected == null || epoch == null || next != null && !next.equals(epoch))
            throw new SecurityException("Missing or obsolete helper host");
        String path = reply.getString("marker");
        marker = path == null ? defaultMarker() : new File(path);
        generation = epoch;
        owner = connected;
        try { connected.linkToDeath(() -> disconnected(connected), 0); }
        catch (android.os.RemoteException lost) { disconnected(connected); }
    }

    // Only the app-authenticated shutdown and configure transactions set this state.
    static void motionSuspended(boolean suspended) {
        HelperLinks local = self;
        if (local != null && local.role == HelperRegistration.MOTION) local.motionSuspended = suspended;
    }

    private synchronized void disconnected(IBinder dead) {
        if (owner != dead) return;
        owner = null;
        if (retireSuspendedMotion()) return;
        Thread worker = new Thread(() -> awaitApp(role, marker, generation, this::join,
                this::retireIfNeeded), "extend-binder-return");
        worker.setDaemon(true);
        worker.start();
    }

    private boolean retireSuspendedMotion() {
        if (!motionSuspended || owner != null || retire == null) return false;
        retire.accept("explicit_shutdown");
        return true;
    }

    private boolean retireIfNeeded() throws Exception {
        // Shutdown can arrive during rejoin, before the provider returns its owner Binder.
        if (retireSuspendedMotion()) return true;
        // A marker cannot authorize process retirement. Only PackageManager can prove replacement.
        android.content.pm.PackageInfo info = context.getPackageManager()
                .getPackageInfo(CameraViewingShellProtocol.OWNER_PACKAGE, 0);
        if (info.applicationInfo == null || info.applicationInfo.uid != ownerUid
                || info.applicationInfo.sourceDir == null || info.lastUpdateTime <= 0)
            throw new SecurityException("Cannot verify installed owner for " + role);
        if (apk.equals(info.applicationInfo.sourceDir + ":" + info.lastUpdateTime)) return false;
        System.err.println("helper_apk_replaced role=" + role + " pid=" + Process.myPid());
        // Camera and AVM already follow their controller's death. Keepalive checks its APK itself.
        if (retire != null) retire.accept("apk_replaced");
        return true;
    }

    interface Rejoin { void connect(String generation, String detail) throws Exception; }

    static void awaitApp(HelperRegistration role, File marker, String generation, Rejoin rejoin,
                         java.util.concurrent.Callable<Boolean> retired) {
        Semaphore changed = new Semaphore(0);
        File directory = marker.getParentFile();
        FileObserver watch = new FileObserver(directory.getPath(), FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE) {
            @Override public void onEvent(int event, String name) {
                if (HelperBroker.MARKER.equals(name)) changed.release();
            }
        };
        String previousFailure = "";
        String signal = "initial";
        try {
            try { watch.startWatching(); }
            catch (RuntimeException error) { previousFailure = report(role, error, previousFailure); }
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    if ("initial".equals(signal) && retired.call()) return;
                    String next = readMarker(marker);
                    if (next != null && !next.equals(generation)) {
                        if ((!"initial".equals(signal) && retired.call()) || HelperBroker.STOP.equals(next)) return;
                        rejoin.connect(next, "source=" + signal + " " + previousFailure);
                        return;
                    }
                } catch (Exception error) { previousFailure = report(role, error, previousFailure); }
                signal = changed.tryAcquire(1, TimeUnit.SECONDS) ? "file_observer" : "timer";
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } finally { watch.stopWatching(); }
    }

    private static String report(HelperRegistration role, Exception error, String previous) {
        String detail = HelperStartupDiagnostics.describe(error);
        if (!detail.equals(previous)) System.err.println("helper_reconnect " + role + " " + detail);
        return detail;
    }

    static String readMarker(File marker) throws IOException {
        // External storage is untrusted. A notification never supplies the endpoint or credentials.
        byte[] buffer = new byte[37];
        int n = 0;
        try (InputStream in = Files.newInputStream(marker.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            for (int count; n < buffer.length && (count = in.read(buffer, n, buffer.length - n)) > 0;)
                n += count;
        }
        String text = new String(buffer, 0, n, StandardCharsets.US_ASCII);
        return HelperBroker.STOP.equals(text) || text.matches("[0-9a-f-]{36}") ? text : null;
    }
}
