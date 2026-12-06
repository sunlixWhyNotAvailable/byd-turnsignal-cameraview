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
    private static volatile Apn3Network current;
    private final ConnectivityManager connectivity;
    private final File root, cache, receipt;
    private final BiConsumer<String, Boolean> listener;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, String> routes = new LinkedHashMap<>();
    private ScheduledFuture<?> timer;
    private volatile int mode;
    private volatile long request;
    private volatile boolean active, closed, viewingEnabled, initialized;
    private boolean announcedActive;
    private boolean drainPending;
    private volatile String status = "pending", source = "", iface = "";
    private long offSince = -1;
    private String lastFailure;
    private String lastCapability;
    private final Context context;
    private FixedBydTelemetryManager.Subscription powerSubscription;
    private final String boot;
    private final ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
        public void onAvailable(Network network) { schedule(); }
        public void onLost(Network network) { active = false; schedule(); }
        public void onLinkPropertiesChanged(Network network, LinkProperties props) { schedule(); }
        public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) { schedule(); }
    };

    public Apn3Network(Context context, File directory, BiConsumer<String, Boolean> listener) throws Exception {
        if (Process.myUid() != 2000) throw new SecurityException("APN3 requires shell UID 2000");
        this.context = context;
        this.listener = listener;
        root = new File(directory, "apn3");
        Files.createDirectories(root.toPath());
        if (Files.isSymbolicLink(root.toPath()) || Os.stat(root.getPath()).st_uid != 2000)
            throw new SecurityException("Untrusted APN3 state directory");
        Os.chmod(root.getPath(), 0700);
        cache = new File(root, "capability.json"); receipt = new File(root, "routes.json");
        boot = read(new File("/proc/sys/kernel/random/boot_id"));
        connectivity = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        recover();
        connectivity.registerNetworkCallback(new NetworkRequest.Builder().removeCapability(
                NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), callback);
        current = this;
    }

    public synchronized void configure(int value, long generation) {
        if (value < 0 || value > 2 || generation < 0) throw new IllegalArgumentException("Invalid cellular mode");
        initialized = true;
        if (mode == value && request == generation) return;
        mode = value; request = generation;
        if (value != 2) active = false;
        schedule();
    }
    public String status() { return status; }
    public synchronized void setViewingEnabled(boolean value) {
        if (viewingEnabled == value) return;
        viewingEnabled = value;
        if (!value) active = false;
        schedule();
    }
    public boolean ready() { return active; }
    public static boolean usingApn3() { Apn3Network n = current; return n != null && n.active; }

    private synchronized void schedule() {
        if (closed || !initialized) return;
        if (timer != null) timer.cancel(false);
        timer = worker.schedule(this::reconcile, 0, TimeUnit.MILLISECONDS);
    }

    private void reconcile() {
        boolean previous = announcedActive;
        boolean drained = !previous;
        try {
            if (mode == 2) {
                observePower();
                if (!checkCapability()) return;
                boolean allowed = eligible(true);
                if (allowed && "found".equals(status)) {
                    active = true;
                    ensure("1.1.1.1");
                } else active = false;
            } else {
                active = false;
                if (powerSubscription != null) { powerSubscription.close(); powerSubscription = null; }
            }
            if (previous != active || drainPending) {
                drained = false; drainPending = true;
                listener.accept(status, true);
                drained = true; drainPending = false;
                event("egress_changed", "active=" + active + " iface=" + iface + " request=" + request);
            }
            if (!active) cleanup();
            lastFailure = null;
        } catch (Throwable error) {
            active = false;
            failure("reconcile", error);
            try {
                if (!drained) { listener.accept(status, true); drained = true; drainPending = false; }
                if (drained) cleanup();
            } catch (Exception secondary) { error.addSuppressed(secondary); failure("cleanup_after_failure", error); }
        }
        announcedActive = drained ? active : previous;
        listener.accept(status, false);
        synchronized (this) {
            if (!closed && mode == 2) {
                long age = offSince < 0 ? Long.MAX_VALUE : SystemClock.elapsedRealtime() - offSince;
                timer = worker.schedule(this::reconcile, age < 30_000 ? 5 : 30, TimeUnit.SECONDS);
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
                        if (value != 0) active = false;
                        schedule();
                    }
                    public void onError(String reason, long receivedMs) {
                        active = false;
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
    private boolean eligible(boolean reconcileIdentity) throws Exception {
        if (!viewingEnabled || mode != 2 || closed) return false;
        int power = MotionScreenControl.readPowerRaw();
        if (power != 0) { offSince = -1; return false; }
        if (offSince < 0) offSince = SystemClock.elapsedRealtime();
        NetworkInfo wifi = connectivity.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
        if (wifi != null && wifi.isConnected()) return false;
        for (Network network : connectivity.getAllNetworks()) {
            NetworkCapabilities c = connectivity.getNetworkCapabilities(network);
            if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false;
        }
        String apn2 = property("net.lte.apn2.ifname");
        NetworkInterface apn2Device = apn2.isEmpty() ? null : NetworkInterface.getByName(apn2);
        if (apn2Device != null && apn2Device.isUp()
                || "connect".equals(property("net.lte.apn2.real_state"))) return false;
        String next = property("net.lte.apn3.ifname");
        if (!next.matches("rmnet_data[0-9]{1,3}")) return false;
        NetworkInterface device = NetworkInterface.getByName(next);
        if (device == null || !device.isUp()) return false;
        String address = Collections.list(device.getInetAddresses()).stream().filter(a -> a instanceof Inet4Address)
                .map(InetAddress::getHostAddress).findFirst().orElse("");
        if (address.isEmpty()) return false;
        if (!iface.equals(next) || !source.equals(address)) {
            active = false;
            if (!reconcileIdentity) { schedule(); throw new IOException("APN3 interface/source changed before send"); }
            if (announcedActive) listener.accept(status, true);
            cleanup(); iface = next; source = address;
        }
        return mode == 2 && !closed;
    }
    private static String property(String key) throws Exception {
        return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, key);
    }
    private static Throwable unwrap(Throwable error) {
        return error instanceof InvocationTargetException && error.getCause() != null ? error.getCause() : error;
    }

    private synchronized void ensure(String host) throws Exception {
        InetAddress address = InetAddress.getByName(host);
        if (!(address instanceof Inet4Address) || address.isAnyLocalAddress() || address.isMulticastAddress())
            throw new IOException("APN3 requires an IPv4 destination: " + host);
        if (address.isLoopbackAddress()) return;
        if (!active || !eligible(false)) throw new IOException("APN3 egress no longer permitted");
        if (routes.containsKey(host)) return;
        String selected = commandOptional("ip", "-4", "route", "get", host, "from", source, "uid", "2000");
        if (selected != null && iface.equals(Apn3Packets.routeDevice(selected))) return;
        String rules = command("ip", "-4", "rule", "show");
        if (!java.util.regex.Pattern.compile("(?m)^10:\\s+from all lookup 10\\s*$").matcher(rules).find())
            throw new IOException("OEM table 10 policy selector unavailable");
        String before = command("ip", "-4", "route", "show", "table", "10");
        if (!"absent".equals(Apn3Packets.routeOwnership(before, host, iface)))
            throw new IOException("Foreign APN3 prefix will not be replaced: " + host);
        routes.put(host, iface); persistRoutes();
        invokeRoute("addPolicyRoute", host, iface);
        if (!"owned".equals(Apn3Packets.routeOwnership(command("ip", "-4", "route", "show", "table", "10"), host, iface)))
            throw new IOException("APN3 route creation not confirmed: " + host);
        String after = command("ip", "-4", "route", "get", host, "from", source, "uid", "2000");
        if (!iface.equals(Apn3Packets.routeDevice(after))) throw new IOException("APN3 egress mismatch: " + after);
        event("route_added", "destination=" + host + " iface=" + iface + " uid=" + Process.myUid());
    }
    private static void invokeRoute(String method, String host, String device) throws Exception {
        try { Class.forName("android.os.INetworkManagementService").getMethod(method, String.class,
                String.class, String.class, int.class).invoke(service(), host + "/32", "0.0.0.0", device, 10); }
        catch (InvocationTargetException error) { throw new IOException(method + " rejected", error.getCause()); }
    }
    private synchronized void cleanup() throws Exception {
        Exception first = null;
        for (String host : new ArrayList<>(routes.keySet())) {
            String device = routes.get(host);
            try {
                String table = command("ip", "-4", "route", "show", "table", "10");
                if ("owned".equals(Apn3Packets.routeOwnership(table, host, device))) invokeRoute("removePolicyRoute", host, device);
                if ("owned".equals(Apn3Packets.routeOwnership(command("ip", "-4", "route", "show", "table", "10"), host, device)))
                    throw new IOException("APN3 route cleanup unconfirmed: " + host);
                routes.remove(host); persistRoutes(); event("route_removed", "destination=" + host);
            } catch (Exception error) { if (first == null) first = error; else first.addSuppressed(error); }
        }
        if (first != null) throw first;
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
        if (n == null || !n.active) return Arrays.asList(InetAddress.getAllByName(host));
        try {
            if (host.matches("[0-9.]+")) { n.ensure(host); return Collections.singletonList(InetAddress.getByName(host)); }
            n.ensure("1.1.1.1");
            int id = new java.security.SecureRandom().nextInt(65536);
            byte[] query = Apn3Packets.dnsQuery(host, id);
            try (DatagramSocket socket = new DatagramSocket(new InetSocketAddress(n.source, 0))) {
                socket.setSoTimeout(8000); socket.connect(InetAddress.getByName("1.1.1.1"), 53);
                socket.send(new DatagramPacket(query, query.length));
                DatagramPacket reply = new DatagramPacket(new byte[4096], 4096); socket.receive(reply);
                List<InetAddress> answers = Apn3Packets.dnsAnswers(Arrays.copyOf(reply.getData(), reply.getLength()), id);
                for (InetAddress address : answers) n.ensure(address.getHostAddress());
                return answers;
            }
        } catch (Exception error) {
            n.failure("dns", error); UnknownHostException wrapped = new UnknownHostException("APN3 DNS: " + host);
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
        if (!detail.equals(lastFailure)) { CameraViewingDiagnostics.failure("apn3_" + stage, "cellular", error); lastFailure = detail; }
    }
    @Override public synchronized void close() {
        closed = true; active = false; if (current == this) current = null;
        if (timer != null) timer.cancel(false);
        connectivity.unregisterNetworkCallback(callback);
        if (powerSubscription != null) { powerSubscription.close(); powerSubscription = null; }
        worker.execute(() -> { try { cleanup(); } catch (Exception error) { failure("close_cleanup", error); } });
        worker.shutdown();
    }
}
