package com.byd.extend;

import android.content.Context;
import android.net.*;
import android.os.*;
import android.os.Process;
import android.system.Os;
import com.byd.extend.remote.CameraViewingDiagnostics;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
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
    // Cleanup receipts are not evidence that the kernel accepted a route.
    private final Map<String, String> routes = new LinkedHashMap<>();
    // Route I/O must never hold the configuration/scheduling monitor.
    private final Object routeLock = new Object();
    // Only cached diagnostic state lives under this lock; never hold it across OEM/network I/O.
    private final Object diagnosticLock = new Object();
    private long diagnosticRevision;
    private String activeReason = "created", gateReason = "not_checked", ordinaryReason = "not_checked";
    private String powerObservation = "not_read";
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
    private String lastCapability;
    private final Context context;
    private FixedBydTelemetryManager.Subscription powerSubscription;
    private String boot;
    private final ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
        public void onAvailable(Network network) { schedule(); }
        public void onLost(Network network) {
            setActive(false, "network_lost network=" + network);
            startAllowed = mode != 2; schedule();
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

    private void initialize() throws Exception {
        if (setupComplete) return;
        if (Process.myUid() != 2000) throw new SecurityException("APN3 requires shell UID 2000");
        Files.createDirectories(root.toPath());
        if (Files.isSymbolicLink(root.toPath()) || Os.stat(root.getPath()).st_uid != 2000)
            throw new SecurityException("Untrusted APN3 state directory");
        Os.chmod(root.getPath(), 0700);
        boot = read(new File("/proc/sys/kernel/random/boot_id"));
        recover();
        connectivity().registerNetworkCallback(new NetworkRequest.Builder().removeCapability(
                NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), callback);
        networkRegistered = true;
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
            configuration = "phase=received first=" + first + " previous_mode=" + previousMode
                    + " previous_generation=" + previousRequest + " " + diagnosticState();
        }
        startAllowed = false;
        if (value != 2) setActive(false, "configure_mode_" + value);
        schedule();
        event("configuration", configuration);
    }
    public String status() { return status; }
    public synchronized void setViewingEnabled(boolean value) {
        if (viewingEnabled == value) return;
        synchronized (diagnosticLock) { viewingEnabled = value; }
        if (mode == 2) startAllowed = false;
        if (!value) setActive(false, "viewing_disabled");
        schedule();
        event("viewing_enabled", "enabled=" + value + " " + diagnosticSnapshot());
    }
    public boolean ready() { return active; }
    public boolean canStart() { return startAllowed && !closed; }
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
    private boolean ordinary(boolean available, String reason) {
        synchronized (diagnosticLock) { ordinaryReason = reason; }
        return available;
    }
    private void observePowerValue(int value, String origin) {
        synchronized (diagnosticLock) {
            powerObservation = origin + ":" + value + "@" + SystemClock.elapsedRealtime();
        }
    }

    private synchronized void schedule() {
        if (closed || !initialized) return;
        wakeRevision++;
        if (timer != null) timer.cancel(false);
        timer = worker.schedule(this::reconcile, 0, TimeUnit.MILLISECONDS);
    }

    private void reconcile() {
        final long revision;
        synchronized (this) { revision = wakeRevision; }
        boolean previous = announcedActive;
        boolean drained = !previous;
        boolean ordinary = mode != 2;
        String operation = "ordinary_network";
        try {
            if (mode == 2) {
                ordinary = ordinaryAvailable();
                operation = "initialize";
                initialize();
                operation = "power_subscription";
                observePower();
                operation = "capability";
                if (!checkCapability()) { gate(false, "capability_obsolete"); return; }
                operation = "eligibility";
                boolean allowed = eligible(true);
                if (allowed && "found".equals(status)) {
                    operation = "dns_route";
                    ensure("1.1.1.1", true);
                    setActive(true, "reconcile_ready");
                    operation = "route_revalidation";
                    revalidateRoutes();
                } else setActive(false, allowed ? "capability_" + status : "eligibility_rejected");
            } else {
                setActive(false, "reconcile_mode_" + mode);
                operation = "receipt_recovery";
                if (!setupComplete && receipt.exists()) initialize();
                operation = "power_unsubscribe";
                if (powerSubscription != null) { powerSubscription.close(); powerSubscription = null; }
            }
            if (previous != active || drainPending) {
                startAllowed = false;
                drained = false; drainPending = true;
                operation = "egress_notification";
                listener.accept(status, true);
                drained = true; drainPending = false;
                event("egress_changed", "active=" + active + " iface=" + iface + " request=" + request);
            }
            operation = "cleanup";
            if (!active) cleanup();
            startAllowed = ordinary || active;
            lastFailure = null;
        } catch (Throwable error) {
            setActive(false, "reconcile_error operation=" + operation);
            startAllowed = false;
            failure("reconcile", error);
            try {
                if (!drained) { drainPending = true; listener.accept(status, true); drained = true; drainPending = false; }
                if (drained) cleanup();
            } catch (Exception secondary) { error.addSuppressed(secondary); failure("cleanup_after_failure", error); }
            startAllowed = ordinary && drained;
            if (!setupComplete && mode == 2) status = "failed";
        } finally {
            announcedActive = drained ? active : previous;
            synchronized (this) { if (closed || wakeRevision != revision) startAllowed = false; }
            boolean notificationFailed = false;
            try { listener.accept(status, false); }
            catch (Throwable error) { notificationFailed = true; failure("notification", error); }
            synchronized (this) {
                if (!closed && wakeRevision == revision && (mode == 2 || drainPending || notificationFailed)) {
                    long age = offSince < 0 ? Long.MAX_VALUE : SystemClock.elapsedRealtime() - offSince;
                    timer = worker.schedule(this::reconcile, age < 30_000 ? 5 : 30, TimeUnit.SECONDS);
                }
            }
        }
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

    @SuppressWarnings("deprecation")
    private boolean ordinaryAvailable() throws Exception {
        ConnectivityManager manager = connectivity();
        NetworkInfo wifi = manager.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
        if (wifi != null && wifi.isConnected()) return ordinary(true, "wifi_info_connected");
        for (Network network : manager.getAllNetworks()) {
            NetworkCapabilities c = manager.getNetworkCapabilities(network);
            if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                return ordinary(true, "wifi_network network=" + network);
        }
        String apn2 = property("net.lte.apn2.ifname");
        NetworkInterface apn2Device = apn2.isEmpty() ? null : NetworkInterface.getByName(apn2);
        if (apn2Device != null && apn2Device.isUp()) return ordinary(true, "apn2_interface_up iface=" + apn2);
        if ("connect".equals(property("net.lte.apn2.real_state"))) return ordinary(true, "apn2_property_connect iface=" + apn2);
        return ordinary(false, "none");
    }

    private boolean eligible(boolean reconcileIdentity) throws Exception {
        if (!viewingEnabled || mode != 2 || closed) return gate(false,
                !viewingEnabled ? "viewing_disabled" : closed ? "closed" : "mode_not_apn3");
        int power = MotionScreenControl.readPowerRaw();
        observePowerValue(power, "get");
        if (power != 0) { offSince = -1; return gate(false, "power_not_off"); }
        if (offSince < 0) offSince = SystemClock.elapsedRealtime();
        if (ordinaryAvailable()) return gate(false, "ordinary_network_present");
        String next = property("net.lte.apn3.ifname");
        if (!next.matches("rmnet_data[0-9]{1,3}")) return gate(false, "apn3_interface_invalid observed_iface=" + next);
        NetworkInterface device = NetworkInterface.getByName(next);
        if (device == null || !device.isUp()) return gate(false, "apn3_interface_down observed_iface=" + next);
        String address = Collections.list(device.getInetAddresses()).stream().filter(a -> a instanceof Inet4Address)
                .map(InetAddress::getHostAddress).findFirst().orElse("");
        if (address.isEmpty()) return gate(false, "apn3_address_missing observed_iface=" + next);
        if (!iface.equals(next) || !source.equals(address)) {
            setActive(false, "apn3_identity_changed next_iface=" + next + " next_source=" + address);
            if (!reconcileIdentity) { schedule(); throw new IOException("APN3 interface/source changed before send"); }
            if (announcedActive) { startAllowed = false; listener.accept(status, true); }
            cleanup();
            synchronized (diagnosticLock) { iface = next; source = address; }
        }
        boolean allowed = mode == 2 && !closed;
        return gate(allowed, allowed ? "eligible" : "configuration_changed");
    }
    private static String property(String key) throws Exception {
        return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, key);
    }
    private static Throwable unwrap(Throwable error) {
        return error instanceof InvocationTargetException && error.getCause() != null ? error.getCause() : error;
    }

    private void ensure(String host) throws Exception { ensure(host, false); }

    private void ensure(String host, boolean preparing) throws Exception {
        synchronized (routeLock) {
            InetAddress address = InetAddress.getByName(host);
            if (!(address instanceof Inet4Address) || address.isAnyLocalAddress() || address.isMulticastAddress())
                throw new IOException("APN3 requires an IPv4 destination: " + host);
            if (address.isLoopbackAddress()) return;
            if ((!active && !preparing) || !eligible(false)) throw new IOException("APN3 egress no longer permitted");
            String selected = commandOptional("ip", "-4", "route", "get", host, "from", source, "uid", "2000");
            if (selected != null && iface.equals(Apn3Packets.routeDevice(selected))) return;
            String rules = command("ip", "-4", "rule", "show");
            if (!java.util.regex.Pattern.compile("(?m)^10:\\s+from all lookup 10\\s*$").matcher(rules).find())
                throw new IOException("OEM table 10 policy selector unavailable");
            String before = command("ip", "-4", "route", "show", "table", "10");
            String ownership = Apn3Packets.routeOwnership(before, host, iface);
            if (!"absent".equals(ownership)) {
                if ("owned".equals(ownership) && routes.containsKey(host))
                    throw new IOException("Owned APN3 route is not selected: " + host + " route=" + selected);
                throw new IOException("Foreign APN3 prefix will not be replaced: " + host);
            }
            routes.put(host, iface); persistRoutes();
            if ((!active && !preparing) || !eligible(false)) throw new IOException("APN3 egress changed before route write");
            invokeRoute("addPolicyRoute", host, iface);
            if (!"owned".equals(Apn3Packets.routeOwnership(command("ip", "-4", "route", "show", "table", "10"), host, iface)))
                throw new IOException("APN3 route creation not confirmed: " + host);
            String after = command("ip", "-4", "route", "get", host, "from", source, "uid", "2000");
            if (!iface.equals(Apn3Packets.routeDevice(after))) throw new IOException("APN3 egress mismatch: " + after);
            event("route_added", "destination=" + host + " iface=" + iface + " uid=" + Process.myUid());
        }
    }

    private void revalidateRoutes() throws Exception {
        synchronized (routeLock) {
            if (routes.isEmpty()) return;
            String table = command("ip", "-4", "route", "show", "table", "10");
            for (String host : new ArrayList<>(routes.keySet())) {
                if (!"owned".equals(Apn3Packets.routeOwnership(table, host, routes.get(host)))) ensure(host);
            }
        }
    }
    private static void invokeRoute(String method, String host, String device) throws Exception {
        invokeRoute(Class.forName("android.os.INetworkManagementService").getMethod(method, String.class,
                String.class, String.class, int.class), service(), host, device);
    }
    private static void invokeRoute(Method method, Object manager, String host, String device) throws Exception {
        try { method.invoke(manager, host + "/32", "0.0.0.0", device, 10); }
        catch (InvocationTargetException error) {
            throw new IOException(method.getName() + " rejected destination=" + host + " iface=" + device, error.getCause());
        }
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
            if (routes.isEmpty()) return;
            long started = SystemClock.elapsedRealtime();
            Map<String, String> pending = new LinkedHashMap<>(routes);
            try {
                String before = command("ip", "-4", "route", "show", "table", "10");
                Method remove = null;
                Object manager = null;
                Map<String, Exception> failures = new LinkedHashMap<>();
                for (Map.Entry<String, String> entry : pending.entrySet()) {
                    String host = entry.getKey(), device = entry.getValue();
                    try {
                        if (!"owned".equals(Apn3Packets.routeOwnership(before, host, device))) continue;
                        if (remove == null) {
                            manager = service();
                            remove = Class.forName("android.os.INetworkManagementService").getMethod("removePolicyRoute",
                                    String.class, String.class, String.class, int.class);
                        }
                        invokeRoute(remove, manager, host, device);
                    } catch (Exception error) { failures.put(host, error); }
                }
                final String after;
                try { after = command("ip", "-4", "route", "show", "table", "10"); }
                catch (Exception verification) {
                    if (failures.isEmpty()) throw verification;
                    Exception primary = failures.values().iterator().next();
                    for (Exception error : failures.values()) if (error != primary) primary.addSuppressed(error);
                    primary.addSuppressed(verification);
                    throw primary;
                }
                Exception first = null;
                for (Map.Entry<String, String> entry : pending.entrySet()) {
                    String host = entry.getKey();
                    Exception error = failures.get(host);
                    try {
                        if ("owned".equals(Apn3Packets.routeOwnership(after, host, entry.getValue())))
                            throw new IOException("APN3 route cleanup unconfirmed: " + host);
                        routes.remove(host);
                        if (error != null && missingRoute(error)) {
                            failure("route_remove_already_absent", error);
                            error = null;
                        }
                    } catch (Exception verification) {
                        if (error == null) error = verification; else error.addSuppressed(verification);
                    }
                    if (error != null) { if (first == null) first = error; else first.addSuppressed(error); }
                }
                if (!routes.equals(pending)) {
                    try { persistRoutes(); }
                    catch (Exception persistence) {
                        // The old receipt still owns the whole batch; retry its verified commit next time.
                        routes.clear(); routes.putAll(pending);
                        if (first == null) first = persistence; else first.addSuppressed(persistence);
                    }
                }
                if (first != null) throw first;
            } finally {
                event("route_cleanup", "requested=" + pending.size() + " removed=" + (pending.size() - routes.size())
                        + " remaining=" + routes.size() + " duration_ms=" + (SystemClock.elapsedRealtime() - started));
            }
        }
    }
    private void recover() throws Exception {
        if (!receipt.exists()) return;
        JSONObject saved = load(receipt);
        if (boot.equals(saved.getString("boot"))) {
            JSONObject entries = saved.getJSONObject("routes");
            for (Iterator<String> it = entries.keys(); it.hasNext();) {
                String host = it.next();
                String device = entries.getString(host);
                if (!host.matches("[0-9.]{7,15}") || !device.matches("rmnet_data[0-9]{1,3}"))
                    throw new IOException("Invalid APN3 route receipt");
                routes.put(host, device);
            }
            cleanup();
        } else Files.delete(receipt.toPath());
    }
    private void persistRoutes() throws Exception {
        save(receipt, new JSONObject().put("boot", boot).put("routes", new JSONObject(routes)));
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
        java.lang.Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
        if (!process.waitFor(3, TimeUnit.SECONDS)) { process.destroyForcibly(); throw new IOException("Route read deadline: " + Arrays.toString(args)); }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream input = process.getInputStream()) {
            byte[] block = new byte[8192];
            for (int count; (count = input.read(block)) >= 0;) bytes.write(block, 0, count);
        }
        String output = new String(bytes.toByteArray(), StandardCharsets.UTF_8).trim();
        if (process.exitValue() != 0) {
            event("route_read_failed", "command=" + Arrays.toString(args) + " exit=" + process.exitValue() + " output=" + output);
            return null;
        }
        return output;
    }

    public static List<InetAddress> resolve(String host) throws UnknownHostException {
        Apn3Network n = current;
        long lookup = dnsSequence.incrementAndGet(), started = SystemClock.elapsedRealtime();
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
            List<InetAddress> result = apn3 ? n.resolveApn3(host) : Arrays.asList(InetAddress.getAllByName(host));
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
    private List<InetAddress> resolveApn3(String host) throws UnknownHostException {
        try {
            if (host.matches("[0-9.]+")) { ensure(host); return Collections.singletonList(InetAddress.getByName(host)); }
            ensure("1.1.1.1");
            int id = new java.security.SecureRandom().nextInt(65536);
            byte[] query = Apn3Packets.dnsQuery(host, id);
            try (DatagramSocket socket = new DatagramSocket(new InetSocketAddress(source, 0))) {
                socket.setSoTimeout(8000); socket.connect(InetAddress.getByName("1.1.1.1"), 53);
                socket.send(new DatagramPacket(query, query.length));
                DatagramPacket reply = new DatagramPacket(new byte[4096], 4096); socket.receive(reply);
                List<InetAddress> answers = Apn3Packets.dnsAnswers(Arrays.copyOf(reply.getData(), reply.getLength()), id);
                List<InetAddress> usable = new ArrayList<>();
                Exception first = null;
                for (InetAddress address : answers) {
                    try { ensure(address.getHostAddress()); usable.add(address); }
                    catch (Exception error) {
                        failure("dns_address_route", error);
                        if (first == null) first = error; else first.addSuppressed(error);
                    }
                }
                if (usable.isEmpty()) throw first == null ? new IOException("No usable APN3 DNS address") : first;
                return usable;
            }
        } catch (Exception error) {
            failure("dns", error); UnknownHostException wrapped = new UnknownHostException("APN3 DNS: " + host);
            wrapped.initCause(error); throw wrapped;
        }
    }
    /** JNI callback returns an exact failure string rather than discarding a Java exception. */
    public static String nativeState() { Apn3Network n = current; return n != null && n.active ? n.source : ""; }
    public static String prepareNative(String address) {
        Apn3Network n = current;
        if (n == null || !n.active) return "";
        try { n.ensure(address); return ""; }
        catch (Exception error) { n.failure("native_destination", error); return CellularRecovery.diagnosticDetail(error, "apn3_native_route"); }
    }
    public static void prepareCandidate(String candidate) throws Exception {
        Apn3Network n = current; if (n == null || !n.active) return;
        String[] fields = candidate.trim().split("\\s+");
        if (fields.length < 6) throw new IOException("Malformed ICE candidate");
        for (InetAddress address : resolve(fields[4])) n.ensure(address.getHostAddress());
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
        if (!detail.equals(lastFailure)) {
            event(stage + "_context", diagnosticSnapshot());
            CameraViewingDiagnostics.failure("apn3_" + stage, "cellular", error); lastFailure = detail;
        }
    }
    @Override public synchronized void close() {
        closed = true; setActive(false, "close"); if (current == this) current = null;
        if (timer != null) timer.cancel(false);
        if (networkRegistered) {
            try { connectivity.unregisterNetworkCallback(callback); }
            catch (RuntimeException error) { failure("network_cleanup", error); }
            networkRegistered = false;
        }
        if (powerSubscription != null) { powerSubscription.close(); powerSubscription = null; }
        worker.execute(() -> { try { cleanup(); } catch (Exception error) { failure("close_cleanup", error); } });
        worker.shutdown();
        event("closed", diagnosticSnapshot());
    }
}
