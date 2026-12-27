package com.byd.extend;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.net.*;
import android.os.*;
import android.os.Process;
import android.system.Os;
import com.byd.extend.remote.CameraViewingDiagnostics;
import com.byd.extend.remote.tunnel.CameraTunnelProvider;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import org.json.*;

/** Viewing-helper-only APN3 egress. Never changes an ordinary Android network or wakes the display. */
public final class Apn3Network implements AutoCloseable {
    public static final okhttp3.Dns DNS = Apn3Network::resolve;
    private static final int CHECKER = 1;
    private static final java.util.concurrent.atomic.AtomicLong dnsSequence = new java.util.concurrent.atomic.AtomicLong();
    private static volatile Apn3Network current;
    private ConnectivityManager connectivity;
    private final File root, cache, receipt;
    private final BiConsumer<String, Boolean> listener;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private static final Path SHARED = Paths.get("/data/local/tmp/byd_apn3_routes");
    private FileObserver observer;
    private volatile DisplayManager displays;
    private int displayState = Display.STATE_UNKNOWN;
    private final java.util.concurrent.atomic.AtomicBoolean verifyPaths = new java.util.concurrent.atomic.AtomicBoolean();
    private final DisplayManager.DisplayListener wake = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { onDisplayChanged(id); }
        @Override public void onDisplayRemoved(int id) {
            if (id == Display.DEFAULT_DISPLAY) displayState = Display.STATE_UNKNOWN;
        }
        @Override public void onDisplayChanged(int id) {
            DisplayManager manager = displays;
            if (closed || manager == null || id != Display.DEFAULT_DISPLAY) return;
            try {
                int previous = displayState;
                displayState = screenState(manager);
                if (mode == 2 && previous != Display.STATE_ON && displayState == Display.STATE_ON) {
                    verifyPaths.set(true);
                    schedule();
                }
            } catch (RuntimeException error) { failure("wake_display", error); }
        }
    };

    private static int screenState(DisplayManager manager) {
        Display display = manager.getDisplay(Display.DEFAULT_DISPLAY);
        return display == null ? Display.STATE_UNKNOWN : display.getState();
    }
    private Apn3Store store;
    private volatile Apn3Routes routes;
    private static final class Requests {
        final Apn3Work<Void> addresses = new Apn3Work<>();
        final Apn3Work<List<InetAddress>> names = new Apn3Work<>();
        final Apn3Work.Queue queue = new Apn3Work.Queue();
    }
    private volatile Requests requests = new Requests();
    private volatile Apn3Work<List<InetAddress>> systemNames = new Apn3Work<>();

    public void invalidateSystemDns() {
        systemNames = new Apn3Work<>();
    }
    private final Object socketLock = new Object();
    private Apn3Link link;
    private volatile Set<String> pinned = Collections.emptySet();
    // Null means the registry still needs validation. Never treat a failed read as an empty registry.
    private volatile Set<String> nativePins = Collections.emptySet();
    private final Set<String> requestedPins = ConcurrentHashMap.newKeySet();
    private volatile long registryChange;
    private volatile TunnelPath tunnelPath;
    private boolean queued;
    private volatile boolean switching, retainUntilExit;
    private final Set<DatagramSocket> dnsSockets = new HashSet<>();
    private final Set<okhttp3.Call> turnCalls = new HashSet<>();
    public Set<String> pinnedDestinations() { return Collections.unmodifiableSet(pinned); }
    public void retryAfterUnpin() { schedule(); }

    public static boolean closingTransport() {
        Apn3Network n = current;
        return n != null && (n.active || n.switching || n.closed);
    }

    public static AutoCloseable trackTurn(okhttp3.Call call) {
        Apn3Network n = current;
        if (n == null) return () -> {};
        synchronized (n.socketLock) {
            if (n.switching || n.closed) call.cancel();
            else n.turnCalls.add(call);
        }
        return () -> { synchronized (n.socketLock) { n.turnCalls.remove(call); } };
    }

    private void cancelLookups() {
        List<okhttp3.Call> pending;
        synchronized (socketLock) {
            for (DatagramSocket socket : dnsSockets) socket.close();
            dnsSockets.clear();
            pending = new ArrayList<>(turnCalls);
            turnCalls.clear();
        }
        for (okhttp3.Call call : pending) call.cancel();
    }
    private final Apn3Routes.Kernel kernel = new Apn3Routes.Kernel() {
        public String table(int id) throws Exception {
            return command("ip", "-4", "route", "show", "table", Integer.toString(id));
        }
        public String selected(String host, String from, int uid) throws Exception {
            return from.isEmpty() ? commandOptional("ip", "-4", "route", "get", host, "uid", Integer.toString(uid))
                    : commandOptional("ip", "-4", "route", "get", host, "from", from, "uid", Integer.toString(uid));
        }
        public boolean legacyConflict(String host) throws Exception {
            // This helper acquires the old exclusive process lock before migration. A peer
            // seeing a private receipt must defer the individual destinations still listed.
            if (Files.notExists(receipt.toPath(), LinkOption.NOFOLLOW_LINKS)) return false;
            trusted(receipt.toPath(), false);
            return Apn3Legacy.pending(load(receipt), boot).containsKey(host);
        }
        public boolean matches(Apn3Link expected) throws Exception {
            NetworkInterface device = NetworkInterface.getByName(expected.iface);
            return device != null && device.getIndex() == expected.index && addresses(device).contains(expected.source);
        }
        public void write(boolean add, String host, Apn3Link target) throws Exception {
            if (add && (switching || !stillAllowed(target)
                    || target.table != Apn3Link.policy(command("ip", "-4", "rule", "show"))))
                throw new IOException("APN3 egress changed before add: " + target);
            if (add) writePolicy(service(), policyMethod("addPolicyRoute"), host, target);
            else remover().remove(host, target);
        }
        public Apn3Routes.Removal remover() throws Exception {
            Object manager = service();
            Method method = policyMethod("removePolicyRoute");
            return (host, target) -> {
                if (!((IInterface) manager).asBinder().isBinderAlive())
                    throw new IOException("network_management binder died during cleanup");
                writePolicy(manager, method, host, target);
            };
        }
        public void timing(String name, String details) {
            CameraViewingDiagnostics.verbose("apn3_" + name, "cellular", () -> details);
        }
        public boolean dead(int pid, long start) throws Exception {
            if (pid == Process.myPid()) return start != processStart;
            try { return processStart(pid) != start; }
            catch (NoSuchFileException | FileNotFoundException absent) {
                try { Os.kill(pid, 0); }
                catch (android.system.ErrnoException error) {
                    if (error.errno == android.system.OsConstants.ESRCH) return true;
                    absent.addSuppressed(error);
                }
                failure("peer_liveness_unknown", absent);
                return false;
            } catch (IOException denied) {
                failure("peer_liveness_unknown", denied);
                return false;
            }
        }
        public boolean missing(Throwable error) throws Exception { return missingRoute(error); }
        public void event(String name, String detail) { Apn3Network.event(name, detail); }
        public void failure(String name, Throwable error) { Apn3Network.this.failure(name, error); }
    };
    private long processStart;
    private static long processStart(int pid) throws IOException {
        String stat = read(new File("/proc/" + pid + "/stat"));
        int end = stat.lastIndexOf(')');
        if (end < 0) throw new IOException("Malformed process stat pid=" + pid);
        String[] fields = stat.substring(end + 1).trim().split("\\s+");
        if (fields.length <= 19) throw new IOException("Incomplete process stat pid=" + pid);
        return Long.parseLong(fields[19]); // field 22, after pid and (comm)
    }

    private static int trusted(Path path, boolean directory) throws Exception {
        android.system.StructStat stat = Os.lstat(path.toString());
        if (stat.st_uid != 2000 || (directory ? !android.system.OsConstants.S_ISDIR(stat.st_mode)
                : !android.system.OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1)) {
            String detail = "Untrusted APN3 path " + path + " uid=" + stat.st_uid
                    + " mode=" + Integer.toOctalString(stat.st_mode) + " nlink=" + stat.st_nlink
                    + " inode=" + stat.st_ino + " directory=" + directory;
            if (!directory && stat.st_uid == 2000 && android.system.OsConstants.S_ISREG(stat.st_mode)
                    && stat.st_nlink == 0 && path.equals(SHARED.resolve(Apn3Store.FILE)))
                throw new Apn3Store.RegistryReplaced(detail);
            throw new IOException(detail);
        }
        return stat.st_mode & 0777;
    }
    private static void secure(Path path, boolean directory) throws Exception {
        int expected = directory ? 0700 : 0600;
        if (trusted(path, directory) != expected) {
            Os.chmod(path.toString(), expected);
            if (trusted(path, directory) != expected) throw new IOException("Invalid APN3 permissions: " + path);
        }
    }
    private Apn3Routes newSession() {
        return new Apn3Routes(store, kernel, new Apn3Routes.Owner("com.byd.extend", "viewing",
                Process.myPid(), processStart, Process.myUid()));
    }

    @SuppressWarnings("deprecation")
    private boolean registryRecoveryPending;

    private void initializeRegistry() throws Exception {
        registryRecoveryPending = true;
        if (store == null) {
            processStart = processStart(Process.myPid());
            store = new Apn3Store(SHARED, boot, Apn3Network::secure);
        }
        if (observer == null) {
            observer = new FileObserver(SHARED.toString(), FileObserver.MOVED_TO | FileObserver.DELETE | FileObserver.CLOSE_WRITE) {
                @Override public void onEvent(int event, String path) {
                    if (!Apn3Store.FILE.equals(path)) return;
                    synchronized (Apn3Network.this) {
                        if (closed) return;
                        if (routes == null && !active && !switching) {
                            invalidatePins();
                            schedule();
                            return;
                        }
                        worker.execute(() -> {
                            try { if (!closed && store.changed()) schedule(); }
                            catch (Exception failure) { failure("registry_watch", failure); schedule(); }
                        });
                    }
                }
            };
            observer.startWatching();
        }
        Apn3Routes recovery = newSession();
        if (!Files.notExists(receipt.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            // CameraViewingShellMain already holds the v1.14.1 process lock for its entire lifetime.
            trusted(receipt.toPath(), false);
            Map<String, String> pending = Apn3Legacy.pending(load(receipt), boot);
            if (!pending.isEmpty()) {
                String path = "/data/local/tmp/bydextend_viewing-events.jsonl";
                Map<String, String> acks;
                try {
                    acks = Apn3Legacy.confirmed(pending, boot,
                            Arrays.asList(Paths.get(path + ".1"), Paths.get(path)), Apn3Network::trusted);
                } catch (Exception error) {
                    failure("legacy_journal", error);
                    acks = Collections.emptyMap();
                }
                Map<String, Apn3Link> evidence = new LinkedHashMap<>();
                for (Map.Entry<String, String> e : acks.entrySet()) {
                    String name = pending.get(e.getKey());
                    NetworkInterface device = NetworkInterface.getByName(name);
                    if (device != null && addresses(device).contains(e.getValue()))
                        evidence.put(e.getKey(), new Apn3Link(name, e.getValue(), device.getIndex(), 10));
                }
                recovery.importConfirmed(evidence);
                event("legacy_receipt", "entries=" + pending.size() + " matching_events=" + evidence.size());
            }
            Files.delete(receipt.toPath());
        }
        recovery.recover();
        registryRecoveryPending = false;
    }
    // Route I/O must never hold the configuration/scheduling monitor.
    private final Object routeLock = new Object();
    // Only cached diagnostic state lives under this lock; never hold it across OEM/network I/O.
    private final Object diagnosticLock = new Object();
    private long diagnosticRevision;
    private String activeReason = "created", gateReason = "not_checked", ordinaryReason = "not_checked";
    private String powerObservation = "not_read";
    private int lastPower = Integer.MIN_VALUE;
    private ScheduledFuture<?> timer;
    private long wakeRevision;
    private volatile int mode;
    private volatile long request;
    private volatile boolean active, closed, viewingEnabled, initialized, startAllowed = true;
    private volatile boolean setupComplete;
    private boolean networkRegistered;
    private boolean announcedActive;
    private boolean drainPending;
    private volatile String status = "pending", source = "", iface = "";
    private long offSince = -1;
    private String lastFailure;
    private DiagnosticLogPolicy.RepeatedState deferredCleanup;
    private String lastCapability;
    private final Context context;
    private FixedBydTelemetryManager.Subscription powerSubscription;
    private String boot;
    private final ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
        public void onAvailable(Network network) { schedule(); }
        public void onLost(Network network) {
            verifyPaths.set(true);
            schedule();
        }
        public void onLinkPropertiesChanged(Network network, LinkProperties props) { schedule(); }
        public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) { schedule(); }
    };

    public Apn3Network(Context context, File directory, BiConsumer<String, Boolean> listener) {
        this.context = context;
        this.listener = listener;
        root = new File(directory, "apn3");
        cache = new File(root, "capability.json"); receipt = new File(root, "routes.json");
        current = this;
    }

    private void ensureDirectory() throws Exception {
        if (Process.myUid() != 2000) throw new SecurityException("APN3 requires shell UID 2000");
        Files.createDirectories(root.toPath());
        if (Files.isSymbolicLink(root.toPath()) || Os.stat(root.getPath()).st_uid != 2000)
            throw new SecurityException("Untrusted APN3 state directory");
        Os.chmod(root.getPath(), 0700);
        boot = read(new File("/proc/sys/kernel/random/boot_id"));
    }

    private void initialize() throws Exception {
        if (setupComplete) return;
        ensureDirectory();
        initializeRegistry();
        connectivity().registerNetworkCallback(new NetworkRequest.Builder().removeCapability(
                NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), callback);
        networkRegistered = true;
        try {
            DisplayManager manager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            if (manager == null) throw new IllegalStateException("Display service unavailable");
            displayState = screenState(manager);
            displays = manager;
            manager.registerDisplayListener(wake, new Handler(Looper.getMainLooper()));
        } catch (RuntimeException error) { failure("wake_registration", error); }
        setupComplete = true;
    }

    private ConnectivityManager connectivity() throws IOException {
        if (connectivity == null) connectivity = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (connectivity == null) throw new IOException("Connectivity service unavailable");
        return connectivity;
    }

    public synchronized void configure(int value, long generation) {
        if (value < 0 || value > 2 || generation < 0) throw new IllegalArgumentException("Invalid cellular mode");
        boolean first = !initialized;
        initialized = true;
        if (!first && mode == value && request == generation) return;
        String configuration;
        synchronized (diagnosticLock) {
            int previousMode = mode; long previousRequest = request;
            mode = value; request = generation; diagnosticRevision++;
            if (value == 2 && (previousMode != value || previousRequest != generation)) status = "pending";
            configuration = "phase=received first=" + first + " previous_mode=" + previousMode
                    + " previous_generation=" + previousRequest + " " + diagnosticState();
        }
        startAllowed = false;
        tunnelPath = null;
        if (value != 2) setActive(false, "configure_mode_" + value);
        schedule();
        event("configuration", configuration);
    }
    public String status() { return status; }
    public synchronized void setViewingEnabled(boolean value) {
        if (viewingEnabled == value) return;
        synchronized (diagnosticLock) { viewingEnabled = value; }
        if (mode == 2) startAllowed = false;
        if (!value) tunnelPath = null;
        if (!value) setActive(false, "viewing_disabled");
        schedule();
        event("viewing_enabled", "enabled=" + value + " " + diagnosticSnapshot());
    }
    public boolean ready() { return active; }
    public boolean canStart() { return startAllowed && !closed && !switching; }
    static final class TunnelPath {
        final long generation;
        final int power;
        final String path;
        private final String link;

        TunnelPath(long generation, int power, String path, String link) {
            this.generation = generation;
            this.power = power;
            this.path = path;
            this.link = link;
        }

        boolean matches(TunnelPath current) {
            return generation == current.generation && power == current.power && path != null
                    && path.equals(current.path) && link.equals(current.link);
        }
    }

    public boolean tunnelReady() {
        return !closed && !switching && viewingEnabled && (active ? canStart()
                : nativePins != null && (mode != 2 ? canStart() : tunnelPath != null));
    }

    // Called only for an actual zrok/Tailscale attempt, never for a running stream.
    public boolean canStartTunnel() {
        if (!tunnelReady()) return false;
        if (active || mode != 2) return canStart();
        TunnelPath expected = tunnelPath;
        try {
            if (expected != null && expected.matches(readTunnelPath(request))
                    && expected == tunnelPath && tunnelReady()) return true;
            schedule();
        } catch (Exception error) { failure("tunnel_start_path", error); }
        return false;
    }

    public static boolean validDestination(String address) { return Apn3Link.ipv4(address); }

    public boolean nativePinned(String address) {
        Set<String> pins = nativePins;
        return !active && (pins == null || pins.contains(address));
    }

    public String tunnelNetwork() {
        TunnelPath current = tunnelPath;
        return active ? "apn3" : current == null ? "" : current.path;
    }

    public static boolean usingApn3() { Apn3Network n = current; return n != null && n.active; }

    private String diagnosticState() {
        return "manager=" + Integer.toHexString(System.identityHashCode(this))
                + " state_revision=" + diagnosticRevision + " mode=" + mode + " generation=" + request
                + " active=" + active + " active_reason=" + activeReason + " start_allowed=" + startAllowed
                + " initialized=" + initialized + " setup_complete=" + setupComplete
                + " viewing_enabled=" + viewingEnabled + " closed=" + closed + " status=" + status
                + " iface=" + iface + " source=" + source + " gate=" + gateReason
                + " ordinary=" + ordinaryReason + " power_observation=" + powerObservation
                + " uid=" + Process.myUid() + " pid=" + Process.myPid()
                + " observed_elapsed_ms=" + SystemClock.elapsedRealtime();
    }
    private String diagnosticSnapshot() {
        synchronized (diagnosticLock) { return diagnosticState(); }
    }
    private void setActive(boolean value, String reason) {
        String transition = null;
        synchronized (diagnosticLock) {
            boolean previous = active;
            if (!value && previous) switching = true;
            active = value; activeReason = reason;
            if (previous != value) {
                diagnosticRevision++;
                transition = "previous_active=" + previous + " " + diagnosticState();
            }
        }
        if (transition != null) event("active_changed", transition);
    }
    private boolean gate(boolean allowed, String reason) {
        String transition = null;
        synchronized (diagnosticLock) {
            if (!gateReason.equals(reason)) {
                gateReason = reason; diagnosticRevision++;
                transition = "allowed=" + allowed + " " + diagnosticState();
            }
        }
        if (transition != null) event("eligibility", transition);
        return allowed;
    }
    private String ordinaryPath() throws Exception {
        String path = readOrdinaryPath(null);
        synchronized (diagnosticLock) { ordinaryReason = path == null ? "none" : path; }
        return path;
    }
    private void observePowerValue(int value, String origin) {
        synchronized (diagnosticLock) {
            if (lastPower != value) verifyPaths.set(true);
            lastPower = value;
            powerObservation = origin + ":" + value + "@" + SystemClock.elapsedRealtime();
        }
    }

    private synchronized void schedule() {
        if (closed || !initialized) return;
        wakeRevision++;
        if (queued) return;
        queued = true;
        if (timer != null) timer.cancel(false);
        timer = worker.schedule(this::reconcile, 0, TimeUnit.MILLISECONDS);
    }

    private void stopObservers() {
        setupComplete = false;
        if (observer != null) { observer.stopWatching(); observer = null; }
        if (displays != null) {
            try { displays.unregisterDisplayListener(wake); }
            catch (RuntimeException error) { failure("wake_cleanup", error); }
            displays = null;
        }
        if (networkRegistered) {
            try { connectivity.unregisterNetworkCallback(callback); }
            catch (RuntimeException error) { failure("network_cleanup", error); }
            networkRegistered = false;
        }
        if (powerSubscription != null) {
            try { powerSubscription.close(); }
            catch (RuntimeException failure) { failure("power_cleanup", failure); }
            powerSubscription = null;
        }
    }

    private void reconcile() {
        final long revision;
        final long generation;
        final int requestedMode;
        synchronized (this) {
            if (closed) return;
            queued = false;
            revision = wakeRevision;
            generation = request;
            requestedMode = mode;
        }
        boolean ordinary = requestedMode != 2;
        int power = -1;
        long started = SystemClock.elapsedRealtime();
        String operation = "ordinary_network";
        try {
            if (!viewingEnabled) {
                operation = "idle_release";
                startAllowed = false;
                retire("viewing_disabled");
                if (registryRecoveryPending || receipt.exists()
                        || store == null && Files.exists(SHARED.resolve(Apn3Store.FILE))) {
                    ensureDirectory();
                    initializeRegistry();
                }
                if (requestedMode == 2 && "pending".equals(status)) {
                    operation = "idle_capability";
                    ensureDirectory();
                    checkCapability();
                }
                return;
            }
            if (requestedMode == 2) ordinary = ordinaryPath() != null;
            if (registryRecoveryPending || mode == 2 || receipt.exists() || Files.exists(SHARED.resolve(Apn3Store.FILE))) {
                operation = "initialize";
                initialize();
            }
            Apn3Link next = null;
            boolean globalStop = false;
            if (mode == 2) {
                operation = "power_subscription";
                observePower();
                operation = "capability";
                if (!checkCapability()) { gate(false, "capability_obsolete"); return; }
                operation = "eligibility";
                power = MotionScreenControl.readPowerRaw();
                observePowerValue(power, "get");
                if (power != 0) offSince = -1;
                else if (offSince < 0) offSince = SystemClock.elapsedRealtime();
                globalStop = power > 0 || ordinary;
                if (power != 0) gate(false, "power_not_off");
                else if (ordinary) gate(false, "ordinary_network_present");
                else if (!viewingEnabled) gate(false, "viewing_disabled");
                else if ("found".equals(status)) {
                    try { next = discover(0); }
                    catch (Apn3Link.AddressUnavailable lost) {
                        try { (routes != null ? routes : newSession()).drain(); }
                        catch (Exception secondary) { lost.addSuppressed(secondary); }
                        throw lost;
                    }
                    if (next != null) gate(true, "eligible");
                    else globalStop = true;
                } else gate(false, "capability_" + status);
            } else if (powerSubscription != null) {
                powerSubscription.close();
                powerSubscription = null;
            }

            if (requestedMode != mode || generation != request) return;
            if (!ordinary) tunnelPath = null;
            operation = "route_revalidation";
            boolean same = next != null && next.same(link);
            String reason = routes == null ? null : !same ? "network_changed" : !active ? "inactive"
                    : drainPending ? "drain_pending" : routes.invalidReason(verifyPaths.getAndSet(false));
            if (reason != null) {
                startAllowed = false;
                setActive(false, reason);
                cancelLookups();
            }
            if (globalStop || routes != null && next != null && !same) {
                operation = "drain_generation";
                if (routes != null) routes.drain();
                else if (store != null) newSession().drain();
            }
            if (reason != null || drainPending) {
                operation = "retire";
                retire(reason != null ? reason : "drain_pending");
                // Re-read the power/network observations after stopping the old consumers.
                if (next != null) { schedule(); return; }
            }
            if (next != null && routes == null && stillAllowed(next)) {
                operation = "begin_generation";
                startAllowed = false;
                synchronized (routeLock) {
                    requests = new Requests();
                    routes = newSession();
                    routes.begin(next);
                    link = next;
                    synchronized (diagnosticLock) { iface = next.iface; source = next.source; }
                }
                operation = "dns_route";
                ensure("1.1.1.1", true);
                if (!stillAllowed(next)) { schedule(); return; }
                operation = "egress_notification";
                stopConsumers();
                if (!stillAllowed(next)) { schedule(); return; }
                String invalid = routes.invalidReason(false);
                if (invalid != null) {
                    event("activation_deferred", "reason=" + invalid);
                    schedule();
                    return;
                }
                pinned = Collections.emptySet();
                nativePins = Collections.emptySet();
                requestedPins.clear();
                announcedActive = true;
                setActive(true, "reconcile_ready");
                switching = false;
                event("egress_changed", "active=true " + link + " request=" + request);
            } else if (routes == null && store != null) {
                operation = "idle_recovery";
                Apn3Routes idle = newSession();
                idle.recover();
                // A link can appear during release without a ConnectivityManager callback.
                operation = "post_release_path";
                TunnelPath expected = requestedMode == 2 ? readTunnelPath(generation) : null;
                if (closed || requestedMode != mode || generation != request) return;
                if (expected != null && (power != expected.power || ordinary && expected.path == null)) {
                    tunnelPath = null;
                    startAllowed = false;
                    schedule();
                    return;
                }
                if (ordinary || expected != null && expected.path != null) {
                    operation = "ordinary_pins";
                    if (!refreshPinned(idle, expected, started)) return;
                }
            }
            startAllowed = (ordinary || active) && !switching;
            lastFailure = null;
        } catch (Throwable error) {
            startAllowed = false;
            tunnelPath = null;
            if (!active && store != null) invalidatePins();
            failure("reconcile_" + operation, error);
            try {
                retire("reconcile_error operation=" + operation);
                if (viewingEnabled && ordinary && store != null && routes == null && !"ordinary_pins".equals(operation)) {
                    refreshPinned(newSession(), null, started);
                }
            } catch (Exception secondary) {
                error.addSuppressed(secondary);
                failure("cleanup_after_failure", error);
            }
            startAllowed = viewingEnabled && ordinary && !drainPending && !switching;
            if (store != null && !setupComplete && mode == 2 && "pending".equals(status)) {
                try { checkCapability(); }
                catch (Exception check) { error.addSuppressed(check); failure("capability_after_failure", error); }
            }
        } finally {
            if (!viewingEnabled && routes == null && !drainPending) stopObservers();
            synchronized (this) { if (closed || wakeRevision != revision) startAllowed = false; }
            boolean notificationFailed = false;
            try { if (!closed) listener.accept(status, false); }
            catch (Throwable error) { notificationFailed = true; failure("notification", error); }
            synchronized (this) {
                if (!closed && wakeRevision == revision && (viewingEnabled && mode == 2
                        || routes != null || registryRecoveryPending || drainPending || notificationFailed)) {
                    long age = offSince < 0 ? Long.MAX_VALUE : SystemClock.elapsedRealtime() - offSince;
                    timer = worker.schedule(this::reconcile, age < 30_000 ? 5 : 30, TimeUnit.SECONDS);
                }
            }
        }
    }

    private void stopConsumers() {
        startAllowed = false;
        tunnelPath = null;
        switching = true;
        drainPending = true;
        cancelLookups();
        if (!closed) listener.accept(status, true);
        drainPending = false;
    }

    private void retire(String reason) throws Exception {
        if (active || drainPending || routes != null) {
            setActive(false, reason);
            if (announcedActive || drainPending) stopConsumers();
            announcedActive = false;
            try { cleanup(); }
            finally { switching = false; }
            event("egress_changed", "active=false reason=" + reason);
        }
    }

    private synchronized void invalidatePins() {
        registryChange++;
        nativePins = null;
        CameraTunnelProvider.notifyNetworkChanged();
    }

    private boolean refreshPinned(Apn3Routes idle, TunnelPath expected, long started) throws Exception {
        long version = registryChange;
        Apn3Routes.PinScan scan = idle.pinScan();
        Set<String> provisional = ConcurrentHashMap.newKeySet();
        provisional.addAll(scan.blocked());
        synchronized (this) {
            if (version != registryChange || closed) return false;
            if (expected != null && (mode != 2 || request != expected.generation)) return false;
            if (nativePins != null && !nativePins.containsAll(provisional)) {
                nativePins = null;
                CameraTunnelProvider.notifyNetworkChanged();
            }
            nativePins = provisional;
            requestedPins.retainAll(provisional);
            tunnelPath = expected;
        }
        if (expected != null && viewingEnabled) {
            CameraViewingDiagnostics.verbose("apn3_tunnel_start", "cellular", () ->
                    "generation=" + expected.generation + " power=" + expected.power + " path=" + expected.path
                    + " pending=" + provisional.size() + " elapsed_ms=" + (SystemClock.elapsedRealtime() - started));
            listener.accept(status, false);
        }
        String address;
        while ((address = scan.next(requestedPins)) != null) {
            if (closed || version != registryChange || expected != null && expected != tunnelPath) return false;
            if (scan.check(address)) {
                synchronized (this) {
                    if (version != registryChange || closed) return false;
                    provisional.remove(address);
                }
                if (requestedPins.remove(address) && !closed) listener.accept(status, false);
            }
        }
        Set<String> current = scan.finish();
        synchronized (this) {
            if (version != registryChange || closed) return false;
            if (!current.equals(nativePins)) {
                invalidatePins();
                schedule();
                return false;
            }
        }
        if (!current.equals(pinned)) {
            pinned = current;
            event("pinned", "unavailable_destinations=" + current);
        }
        return true;
    }

    private void observePower() {
        if (powerSubscription != null) return;
        try {
            powerSubscription = FixedBydTelemetryManager.get(context).subscribe(
                new FixedBydTelemetryManager.Request[]{new FixedBydTelemetryManager.Request(1001, 315621418)},
                new FixedBydTelemetryManager.Listener() {
                    public void onValue(int device, int fid, int value, long receivedMs) {
                        observePowerValue(value, "callback");
                        if (value != 0) setActive(false, "power_callback value=" + value);
                        schedule();
                    }
                    public void onError(String reason, long receivedMs) {
                        setActive(false, "power_callback_error");
                        failure("power_subscription", new IOException(reason));
                        schedule();
                    }
                });
        } catch (Exception error) { failure("power_subscription", error); }
    }
    private static Method policyMethod(String name) throws Exception {
        return Class.forName("android.os.INetworkManagementService").getMethod(name, String.class,
                String.class, String.class, int.class);
    }
    private static void writePolicy(Object manager, Method method, String host, Apn3Link target)
            throws Exception {
        long started = System.nanoTime();
        try {
            method.invoke(manager, host + "/32", "0.0.0.0", target.iface, target.table);
        } catch (InvocationTargetException error) {
            throw new IOException(method.getName() + " rejected destination=" + host + " " + target, error.getCause());
        } finally {
            Apn3Timing timing = Apn3Timing.current();
            if (timing != null) timing.binder += System.nanoTime() - started;
        }
    }
    private static Object service() throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                .invoke(null, "network_management");
        if (binder == null || !binder.isBinderAlive()) throw new IOException("network_management unavailable");
        return Class.forName("android.os.INetworkManagementService$Stub").getMethod("asInterface", IBinder.class)
                .invoke(null, binder);
    }
    private String identity() throws Exception {
        StringBuilder value = new StringBuilder(Build.FINGERPRINT).append(Build.VERSION.INCREMENTAL).append(CHECKER);
        for (File file : WakeDiscoveryState.sources()) value.append('\n').append(file).append(':')
                .append(file.length()).append(':').append(file.lastModified());
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(value.toString().getBytes(StandardCharsets.UTF_8)));
    }
    static boolean reusable(JSONObject saved, String identity, long request) {
        return identity.equals(saved.optString("identity")) && ("found".equals(saved.optString("status"))
                || "failed".equals(saved.optString("status")) && request == saved.optLong("request", -1));
    }
    private boolean checkCapability() throws Exception {
        String id = identity(); long generation = request;
        if (cache.exists()) {
            JSONObject saved = load(cache);
            if (reusable(saved, id, generation)) {
                if (mode != 2 || request != generation || closed) return false;
                status = saved.getString("status");
                String observed = id + ":" + generation + ":" + status;
                if (!observed.equals(lastCapability)) {
                    event("capability_cache", "status=" + status + " request=" + generation + " checker=" + CHECKER);
                    lastCapability = observed;
                }
                return true;
            }
        }
        status = "pending"; listener.accept(status, false);
        JSONObject result = new JSONObject().put("identity", id).put("request", generation)
                .put("checker", CHECKER).put("firmware", Build.FINGERPRINT);
        try {
            Object manager = service(); Class<?> api = Class.forName("android.os.INetworkManagementService");
            api.getMethod("addPolicyRoute", String.class, String.class, String.class, int.class);
            api.getMethod("removePolicyRoute", String.class, String.class, String.class, int.class);
            // A real protected read validates this Binder caller, without test route mutations.
            api.getMethod("listInterfaces").invoke(manager);
            command("ip", "-4", "rule", "show");
            result.put("status", "found");
        } catch (Throwable error) {
            Throwable cause = unwrap(error); failure("capability", cause);
            result.put("status", "failed").put("error", CellularRecovery.diagnosticDetail(cause, "apn3_capability"));
        }
        save(cache, result);
        if (mode != 2 || request != generation || closed) return false;
        status = result.getString("status");
        event("capability_checked", "status=" + result.getString("status") + " request=" + generation + " uid=" + Process.myUid());
        return true;
    }

    private TunnelPath readTunnelPath(long generation) throws Exception {
        int power = MotionScreenControl.readPowerRaw();
        StringBuilder identity = new StringBuilder();
        String path = readOrdinaryPath(identity);
        return new TunnelPath(generation, power, path, identity.toString());
    }

    // Only capture address/DNS identity for the selected uplink, and keep it out of diagnostics.
    private static void describeLink(StringBuilder identity, Network network, LinkProperties properties) {
        identity.append(network);
        if (properties != null) identity.append(properties.getLinkAddresses()).append(properties.getDnsServers());
    }

    @SuppressWarnings("deprecation")
    private String readOrdinaryPath(StringBuilder identity) throws Exception {
        ConnectivityManager manager = connectivity();
        NetworkInfo wifi = manager.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
        boolean connected = wifi != null && wifi.isConnected();
        if (connected && identity == null) return "wifi_info_connected";
        Network[] networks = manager.getAllNetworks();
        for (Network network : networks) {
            NetworkCapabilities c = manager.getNetworkCapabilities(network);
            if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                if (identity != null) describeLink(identity, network, manager.getLinkProperties(network));
                return "wifi_network network=" + network;
            }
        }
        if (connected) return "wifi_info_connected";
        String apn2 = property("net.lte.apn2.ifname");
        NetworkInterface device = apn2.isEmpty() ? null : NetworkInterface.getByName(apn2);
        boolean up = device != null && device.isUp();
        if (!up && !"connect".equals(property("net.lte.apn2.real_state"))) return null;
        if (identity != null && !apn2.isEmpty()) {
            if (device != null) identity.append(device.getIndex()).append(addresses(device));
            for (Network network : networks) {
                LinkProperties properties = manager.getLinkProperties(network);
                if (properties != null && apn2.equals(properties.getInterfaceName())) {
                    describeLink(identity, network, properties);
                    break;
                }
            }
        }
        return (up ? "apn2_interface_up iface=" : "apn2_property_connect iface=") + apn2;
    }

    private static List<String> addresses(NetworkInterface device) {
        List<String> result = new ArrayList<>();
        for (InetAddress ip : Collections.list(device.getInetAddresses()))
            if (ip instanceof Inet4Address) result.add(ip.getHostAddress());
        return result;
    }

    private Apn3Link discover(int table) throws Exception {
        String name = property("net.lte.apn3.ifname");
        String rejection = Apn3Link.rejection(name, property("net.lte.apn3.state"),
                property("net.lte.apn3.real_state"), property("persist.radio.net.lte.apn3.disable"));
        if (rejection != null) { gate(false, rejection + " observed_iface=" + name); return null; }
        NetworkInterface device = NetworkInterface.getByName(name);
        if (device == null || !device.isUp()) {
            gate(false, "apn3_interface_down observed_iface=" + name);
            return null;
        }
        String address = Apn3Link.address(property("net.lte.apn3.ip"), addresses(device));
        if (table == 0) table = Apn3Link.policy(command("ip", "-4", "rule", "show"));
        return new Apn3Link(name, address, device.getIndex(), table);
    }

    private boolean stillAllowed(Apn3Link expected) throws Exception {
        return expected != null && viewingEnabled && !closed && mode == 2
                && MotionScreenControl.readPowerRaw() == 0 && ordinaryPath() == null
                && expected.same(discover(expected.table));
    }
    private static String property(String key) throws Exception {
        return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, key);
    }
    private static Throwable unwrap(Throwable error) {
        return error instanceof InvocationTargetException && error.getCause() != null ? error.getCause() : error;
    }

    private void ensure(String host, boolean preparing) throws Exception {
        ensure(host, requests, preparing, preparing, () -> true);
    }

    private void ensure(String host, Requests group, boolean priority, boolean preparing,
                        BooleanSupplier needed) throws Exception {
        if (!Apn3Link.ipv4(host)) throw new IOException("APN3 requires a unicast IPv4 destination: " + host);
        BooleanSupplier live = () -> group == requests && !closed && (preparing || active && !switching)
                && needed.getAsBoolean();
        if (priority) group.queue.promote(host);
        group.addresses.join(host, live, demand -> {
            group.queue.write(host, priority, demand, authorized -> {
                synchronized (routeLock) {
                    Apn3Work.check(authorized);
                    if (routes == null || !stillAllowed(link)) {
                        if (active) schedule();
                        throw new IOException("APN3 egress no longer permitted");
                    }
                    Apn3Work.check(authorized);
                    routes.claim(host, verifyPaths.get(), authorized);
                }
                return null;
            });
            return null;
        });
    }
    private static boolean missingRoute(Throwable error) throws ReflectiveOperationException {
        for (int depth = 0; error != null && depth < 16; depth++, error = error.getCause()) {
            if ("android.os.ServiceSpecificException".equals(error.getClass().getName()) &&
                    error.getClass().getField("errorCode").getInt(error) == 3) return true;
            // BYD can parcel this service exception as IllegalStateException instead of its original type.
            if (error instanceof IllegalStateException &&
                    "android.os.ServiceSpecificException: No such process (code 3)".equals(error.getMessage())) return true;
        }
        return false;
    }
    private void cleanup() throws Exception {
        synchronized (routeLock) {
            if (retainUntilExit) {
                event("cleanup_deferred", "consumer_close_unconfirmed pid=" + Process.myPid());
                return;
            }
            if (routes != null) {
                try { routes.release(); }
                catch (Exception error) {
                    pinned = routes.destinations();
                    throw error;
                }
                routes = null;
            }
            link = null;
        }
    }
    private static JSONObject load(File path) throws Exception {
        if (Files.isSymbolicLink(path.toPath()) || Os.stat(path.getPath()).st_uid != 2000 || path.length() > 196608)
            throw new IOException("Untrusted APN3 state file");
        return new JSONObject(read(path));
    }
    private static void save(File path, JSONObject value) throws Exception { CellularRecovery.writeAtomic(path.toPath(), value.toString().getBytes(StandardCharsets.UTF_8)); }
    private static String read(File file) throws IOException { return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim(); }
    private static String command(String... args) throws Exception {
        String result = commandOptional(args);
        if (result == null) throw new IOException("Route read failed: " + Arrays.toString(args));
        return result;
    }
    private static String commandOptional(String... args) throws Exception {
        long started = System.nanoTime();
        try { return executeIp(args); }
        finally {
            Apn3Timing timing = Apn3Timing.current();
            if (timing != null) timing.command += System.nanoTime() - started;
        }
    }
    private static String executeIp(String... args) throws Exception {
        java.lang.Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
        // A table can exceed pipe capacity. Drain while ip runs, including on a large shared table.
        FutureTask<String> reader = new FutureTask<>(() -> {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (InputStream input = process.getInputStream()) {
                byte[] block = new byte[8192];
                for (int count; (count = input.read(block)) >= 0;) bytes.write(block, 0, count);
            }
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8).trim();
        });
        new Thread(reader, "apn3-ip-read").start();
        String output;
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS))
                throw new IOException("Route read deadline: " + Arrays.toString(args));
            output = reader.get(3, TimeUnit.SECONDS);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        if (process.exitValue() != 0) {
            String detail = "command=" + Arrays.toString(args) + " exit=" + process.exitValue() + " output=" + output;
            if (args.length > 3 && "get".equals(args[3]) && (output.contains("Network is unreachable")
                    || output.contains("No route to host") || output.contains("Host is unreachable"))) {
                CameraViewingDiagnostics.verbose("apn3_no_selected_route", "cellular", () -> detail);
                return null;
            }
            throw new IOException("APN3 route lookup failed: " + detail);
        }
        return output;
    }

    public static List<InetAddress> resolve(String host) throws UnknownHostException {
        return resolve(host, () -> true);
    }

    public static List<InetAddress> resolve(String host, BooleanSupplier needed) throws UnknownHostException {
        try (Apn3Timing timing = new Apn3Timing()) {
            long lookup = dnsSequence.incrementAndGet();
            try { return lookup(host, needed, lookup); }
            finally {
                if (!needed.getAsBoolean() || Apn3Timing.ms(System.nanoTime() - timing.start) >= 15_000) {
                    CameraViewingDiagnostics.detail("apn3_dns_timing", "vdo",
                            "lookup=" + lookup + " " + timing.summary());
                } else {
                    CameraViewingDiagnostics.verbose("apn3_dns_timing", "vdo",
                            () -> "lookup=" + lookup + " " + timing.summary());
                }
            }
        }
    }
    private static List<InetAddress> lookup(String host, BooleanSupplier needed, long lookup)
            throws UnknownHostException {
        Apn3Network n = current;
        Requests group = n == null ? null : n.requests;
        Apn3Work<List<InetAddress>> names = n == null ? null : n.systemNames;
        long started = SystemClock.elapsedRealtime();
        boolean apn3;
        String state;
        if (n == null) {
            apn3 = false;
            state = "manager=none uid=" + Process.myUid() + " pid=" + Process.myPid();
        } else synchronized (n.diagnosticLock) {
            // The branch and its cached context must describe the same active read.
            apn3 = n.active;
            state = n.diagnosticState();
        }
        String context = "lookup=" + lookup + " host=" + host + " resolver=" + (apn3 ? "apn3_private" : "android_system")
                + " started_elapsed_ms=" + started + " " + state;
        CameraViewingDiagnostics.detail("apn3_dns_start", "vdo", context);
        try {
            if (n != null && n.switching) throw new UnknownHostException("APN3 handover in progress");
            List<InetAddress> result = apn3 ? n.resolveApn3(host, group, needed)
                    : n == null ? Arrays.asList(InetAddress.getAllByName(host))
                    : n.resolveSystem(host, names, needed);
            if (!apn3 && n != null && !n.pinned.isEmpty()) {
                result = new ArrayList<>(result);
                result.removeIf(ip -> n.pinned.contains(ip.getHostAddress()));
                if (result.isEmpty()) throw new UnknownHostException("Destination still routed through APN3");
            }
            CameraViewingDiagnostics.detail("apn3_dns_result", "vdo", context + " outcome=success answers=" + result.size()
                    + " duration_ms=" + (SystemClock.elapsedRealtime() - started)
                    + " end_state={" + (n == null ? "manager=none" : n.diagnosticSnapshot()) + "}");
            return result;
        } catch (UnknownHostException | RuntimeException error) {
            CameraViewingDiagnostics.detail("apn3_dns_result", "vdo", context + " outcome=failure duration_ms="
                    + (SystemClock.elapsedRealtime() - started)
                    + " end_state={" + (n == null ? "manager=none" : n.diagnosticSnapshot()) + "}\n"
                    + CameraViewingDiagnostics.describe(error));
            throw error;
        }
    }
    private List<InetAddress> resolveSystem(String host, Apn3Work<List<InetAddress>> names,
            BooleanSupplier needed) throws UnknownHostException {
        // Android's blocking lookup outlives a cancelled WebSocket. A retry on the same
        // network can still join it. Never deliver an answer to a retired caller.
        BooleanSupplier live = () -> this == current && names == systemNames
                && !closed && !switching && !active;
        try {
            return names.join(host.toLowerCase(Locale.ROOT), () -> live.getAsBoolean() && needed.getAsBoolean(), live,
                    ignored -> Collections.unmodifiableList(Arrays.asList(InetAddress.getAllByName(host))));
        } catch (UnknownHostException error) {
            throw error;
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            throw (UnknownHostException) new UnknownHostException("System DNS: " + host).initCause(error);
        }
    }

    private List<InetAddress> resolveApn3(String host, Requests group, BooleanSupplier needed)
            throws UnknownHostException {
        try {
            BooleanSupplier live = () -> group == requests && active && !closed && !switching
                    && needed.getAsBoolean();
            return group.names.join(host.toLowerCase(Locale.ROOT), live, demand -> {
                if (host.matches("[0-9.]+")) {
                    ensure(host, group, true, false, demand);
                    return Collections.singletonList(InetAddress.getByName(host));
                }
                ensure("1.1.1.1", group, true, false, demand);
                List<InetAddress> answers = query(host, demand);
                List<InetAddress> usable = new ArrayList<>();
                Exception first = null;
                long start = System.nanoTime();
                try {
                    for (InetAddress address : answers) {
                        Apn3Work.check(demand);
                        try {
                            ensure(address.getHostAddress(), group, true, false, demand);
                            usable.add(address);
                        } catch (Exception error) {
                            failure("dns_address_route", error);
                            if (first == null) first = error; else first.addSuppressed(error);
                        }
                    }
                } finally {
                    Apn3Timing.current().addresses += System.nanoTime() - start;
                }
                if (usable.isEmpty()) throw first == null ? new IOException("No usable APN3 DNS address") : first;
                return Collections.unmodifiableList(usable);
            });
        } catch (Exception error) {
            failure("dns", error);
            UnknownHostException wrapped = new UnknownHostException("APN3 DNS: " + host);
            wrapped.initCause(error);
            throw wrapped;
        }
    }

    private List<InetAddress> query(String host, BooleanSupplier needed) throws Exception {
        int id = new java.security.SecureRandom().nextInt(65536);
        byte[] query = Apn3Packets.dnsQuery(host, id);
        Apn3Work.check(needed);
        try (DatagramSocket socket = new DatagramSocket(new InetSocketAddress(source, 0))) {
            synchronized (socketLock) {
                Apn3Work.check(needed);
                dnsSockets.add(socket);
            }
            long started = System.nanoTime();
            try {
                socket.connect(InetAddress.getByName("1.1.1.1"), 53);
                socket.send(new DatagramPacket(query, query.length));
                DatagramPacket reply = new DatagramPacket(new byte[4096], 4096);
                long until = SystemClock.elapsedRealtime() + 8000;
                while (true) {
                    Apn3Work.check(needed);
                    long remaining = until - SystemClock.elapsedRealtime();
                    if (remaining <= 0) throw new SocketTimeoutException("APN3 DNS receive deadline");
                    socket.setSoTimeout((int) Math.min(250, remaining));
                    try { socket.receive(reply); break; }
                    catch (SocketTimeoutException slice) {
                        if (SystemClock.elapsedRealtime() >= until) throw slice;
                    }
                }
                return Apn3Packets.dnsAnswers(Arrays.copyOf(reply.getData(), reply.getLength()), id);
            } finally {
                Apn3Timing.current().udp += System.nanoTime() - started;
                synchronized (socketLock) { dnsSockets.remove(socket); }
            }
        }
    }
    /** JNI callback returns an exact failure string rather than discarding a Java exception. */
    public static String nativeState() { Apn3Network n = current; return n != null && n.active ? n.source : ""; }
    // The watcher may have fenced the cache while a live tunnel is opening a new socket.
    private Set<String> pinsForSocket() throws Exception {
        long version = registryChange;
        Set<String> pins = nativePins;
        if (pins != null) return pins;
        Set<String> snapshot = newSession().pinScan().blocked();
        synchronized (this) {
            if (version != registryChange || closed || switching || active)
                throw new IOException("APN3 registry changed during socket preparation");
            if (nativePins == null) nativePins = snapshot;
            return nativePins;
        }
    }

    public static String prepareNative(String address) {
        Apn3Network n = current;
        if (n == null) return "";
        if (n.switching || n.closed) return "APN3 handover in progress";
        if (!n.active) {
            Set<String> pins;
            try { pins = n.pinsForSocket(); }
            catch (Exception error) {
                n.failure("socket_registry", error);
                return CellularRecovery.diagnosticDetail(error, "apn3_socket_registry");
            }
            if (!pins.contains(address)) return "";
            n.requestedPins.add(address);
            return "Destination still routed through APN3: " + address;
        }
        try (Apn3Timing timing = new Apn3Timing()) {
            try { n.ensure(address, false); return ""; }
            finally { CameraViewingDiagnostics.verbose("apn3_native_timing", "cellular", timing::summary); }
        }
        catch (Exception error) { n.failure("native_destination", error); return CellularRecovery.diagnosticDetail(error, "apn3_native_route"); }
    }
    public static void prepareCandidate(String candidate) throws Exception {
        Apn3Network n = current; if (n == null || !n.active) return;
        String[] fields = candidate.trim().split("\\s+");
        if (fields.length < 6) throw new IOException("Malformed ICE candidate");
        resolve(fields[4]); // APN3 resolution already prepares each returned address.
    }
    public static String prepareSdp(String sdp) {
        if (!usingApn3()) return sdp;
        StringBuilder accepted = new StringBuilder();
        for (String line : sdp.split("\\r?\\n")) {
            if (line.startsWith("a=candidate:")) {
                try { prepareCandidate(line.substring(2)); }
                catch (Exception error) {
                    CameraViewingDiagnostics.failure("apn3_embedded_ice_route", "vdo", error);
                    continue;
                }
            }
            accepted.append(line).append("\r\n");
        }
        return accepted.toString();
    }
    private static void event(String stage, String text) { CameraViewingShellMain.logViewingEvent("apn3_" + stage, "cellular", text); }
    private void failure(String stage, Throwable error) {
        String detail = CellularRecovery.diagnosticDetail(error, "apn3_" + stage);
        // Successful reconciliation clears lastFailure even if optional cleanup was deferred.
        if ("orphan_cleanup_deferred".equals(stage) && error instanceof Apn3Store.RegistryBusy) {
            long now = SystemClock.elapsedRealtime();
            if (deferredCleanup != null && deferredCleanup.signature.equals(detail)) {
                deferredCleanup.repeat(now, null);
                if (now - deferredCleanup.windowStart >= DiagnosticLogPolicy.VIEWING_REPEAT_MS) flushDeferredCleanup(now);
                return;
            }
            flushDeferredCleanup(now);
            deferredCleanup = new DiagnosticLogPolicy.RepeatedState("apn3_" + stage, "cellular", detail, now, now);
            event(stage + "_context", diagnosticSnapshot());
            CameraViewingDiagnostics.failure("apn3_" + stage, "cellular", error);
            return;
        }
        if (!detail.equals(lastFailure)) {
            event(stage + "_context", diagnosticSnapshot());
            CameraViewingDiagnostics.failure("apn3_" + stage, "cellular", error); lastFailure = detail;
        }
    }
    private void flushDeferredCleanup(long now) {
        if (deferredCleanup == null) return;
        String summary = deferredCleanup.finish();
        if (summary != null) event("orphan_cleanup_deferred_repeated", summary);
        deferredCleanup.windowStart = now;
    }
    @Override public void close() throws Exception { close(false); }

    public void close(boolean socketsClosed) throws Exception {
        synchronized (this) {
            retainUntilExit = !socketsClosed;
            closed = true;
            startAllowed = false;
            switching = true;
            setActive(false, "close");
            if (timer != null) timer.cancel(false);
        }
        try {
            // The owner has stopped its consumers and is no longer holding its serialized executor.
            worker.submit(() -> {
                flushDeferredCleanup(SystemClock.elapsedRealtime());
                cancelLookups();
                stopObservers();
                cleanup();
                return null;
            }).get(30, TimeUnit.SECONDS);
            event("closed", diagnosticSnapshot());
        } catch (Exception failure) {
            failure("close_cleanup", failure);
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw failure;
        } finally {
            if (current == this) current = null;
            worker.shutdown();
        }
    }
}
