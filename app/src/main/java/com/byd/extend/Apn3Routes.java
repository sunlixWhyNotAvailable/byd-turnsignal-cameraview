package com.byd.extend;

import org.json.JSONObject;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.BooleanSupplier;

/** Cooperative IPv4 host routes. Kernel inventory alone never proves ownership. */
final class Apn3Routes {
    static final int RELEASE_BATCH = 8;

    interface Removal { void remove(String host, Apn3Link link) throws Exception; }
    interface Kernel {
        default Removal remover() throws Exception { return (host, link) -> write(false, host, link); }
        default void timing(String name, String details) {}
        String table(int id) throws Exception;
        String selected(String host, String source, int uid) throws Exception;
        void write(boolean add, String host, Apn3Link link) throws Exception;
        boolean matches(Apn3Link link) throws Exception;
        boolean legacyConflict(String host) throws Exception;
        boolean dead(int pid, long start) throws Exception;
        void event(String name, String detail);
        void failure(String name, Throwable error);
        boolean missing(Throwable error) throws Exception;
    }

    static final class Owner {
        final String app, consumer, session;
        final int pid, uid;
        final long start;
        Owner(String app, String consumer, int pid, long start, int uid) {
            this.app = app;
            this.consumer = consumer;
            this.pid = pid;
            this.start = start;
            this.uid = uid;
            session = UUID.randomUUID().toString();
        }
        JSONObject json() throws Exception {
            return new JSONObject().put("app", app).put("consumer", consumer)
                    .put("pid", pid).put("start", start).put("uid", uid);
        }
    }

    private final Apn3Store store;
    private final Kernel kernel;
    private final Owner owner;
    private String generation;
    private Apn3Link link;
    // Claims can be added by native socket threads during a read-only validation.
    private final Set<String> claims = new CopyOnWriteArraySet<>();
    private final Set<String> verified = ConcurrentHashMap.newKeySet();

    Apn3Routes(Apn3Store store, Kernel kernel, Owner owner) {
        this.store = store;
        this.kernel = kernel;
        this.owner = owner;
    }

    Set<String> destinations() {
        return new HashSet<>(claims);
    }

    private static List<String> keys(JSONObject object) {
        List<String> result = new ArrayList<>();
        for (Iterator<String> it = object.keys(); it.hasNext();) result.add(it.next());
        return result;
    }

    private static JSONObject validate(JSONObject state) throws Exception {
        String phase = state.getString("phase");
        if (!phase.equals("ACTIVE") && !phase.equals("DRAINING")) throw new IOException("Invalid APN3 phase");
        String current = state.getString("generation");
        if (!current.isEmpty() || phase.equals("ACTIVE")) {
            UUID.fromString(current);
            Apn3Link.parse(state.getJSONObject("link"));
        }
        JSONObject routes = state.getJSONObject("routes");
        for (String ip : keys(routes)) {
            if (!Apn3Link.ipv4(ip)) throw new IOException("Invalid APN3 prefix");
            JSONObject row = routes.getJSONObject(ip);
            Apn3Link actual = Apn3Link.parse(row);
            UUID.fromString(row.getString("generation"));
            if (current.equals(row.getString("generation")) && !actual.same(Apn3Link.parse(state.getJSONObject("link"))))
                throw new IOException("Inconsistent APN3 link for " + ip);
            String status = row.getString("state");
            if (!Arrays.asList("owned","borrowed","pending_add","pending_delete","uncertain").contains(status))
                throw new IOException("Unknown APN3 route state");
            JSONObject users = row.getJSONObject("owners");
            if (users.length() != 0 && status.equals("pending_delete")) throw new IOException("Live pending delete");
            for (String session : keys(users)) {
                UUID.fromString(session);
                JSONObject user = users.getJSONObject(session);
                if (user.getString("app").isEmpty() || user.getString("consumer").isEmpty()
                        || user.getInt("uid") <= 0 || user.getInt("pid") <= 0 || user.getLong("start") < 0)
                    throw new IOException("Invalid APN3 owner");
            }
        }
        return routes;
    }

    void begin(Apn3Link next) throws Exception {
        generation = store.locked(state -> {
            validate(state);
            sweepOrphans(state);
            if ("ACTIVE".equals(state.getString("phase"))) {
                if (next.same(Apn3Link.parse(state.getJSONObject("link")))) return state.getString("generation");
                markDraining(state);
            }
            String id = UUID.randomUUID().toString();
            store.save(state.put("generation", id).put("link", next.json()).put("phase", "ACTIVE"));
            return id;
        });
        link = next;
        kernel.event("generation", "id=" + generation + " " + link);
    }

    private void markDraining(JSONObject state) throws Exception {
        if ("ACTIVE".equals(state.getString("phase"))) {
            store.save(state.put("phase", "DRAINING"));
            kernel.event("draining", "id=" + state.getString("generation"));
        }
    }

    void drain() throws Exception {
        store.locked(state -> {
            validate(state);
            if (generation == null || generation.equals(state.getString("generation"))) markDraining(state);
            return null;
        });
    }

    private boolean current(JSONObject state) throws Exception {
        return generation != null && generation.equals(state.getString("generation"))
                && "ACTIVE".equals(state.getString("phase")) && link.same(Apn3Link.parse(state.getJSONObject("link")));
    }

    boolean valid() throws Exception { return valid(false); }

    boolean valid(boolean verifyPaths) throws Exception { return invalidReason(verifyPaths) == null; }

    String invalidReason(boolean verifyPaths) throws Exception {
        Set<String> checking = destinations();
        try (Apn3Timing timing = new Apn3Timing()) {
            try {
                if (verifyPaths) verified.clear();
                JSONObject before = store.snapshot();
                JSONObject rows = validate(before);
                if (!current(before)) return "registry_changed_before";
                if (!kernel.matches(link)) return "kernel_link_changed_before";
                String inventory = null;
                for (String host : checking) {
                    String status = claimState(rows, host);
                    if (status == null) return "claim_missing_before";
                    if ("owned".equals(status)) {
                        if (inventory == null) inventory = kernel.table(link.table);
                        if ("owned".equals(Apn3Packets.routeOwnership(inventory, host, link.iface))
                                && (!verifyPaths || selected(host, true))) continue;
                    } else if (selected(host, false)) continue;
                    kernel.event("route_lost", "destination=" + host + " " + link);
                    // Only a confirmed path loss can drain this generation. Never touch its successor.
                    drain();
                    return "owned".equals(status) ? "owned_path_lost" : "borrowed_path_lost";
                }

                if (needsRecovery(rows)) {
                    try { recover(false); }
                    catch (Apn3Store.RegistryBusy busy) {
                        // Housekeeping is optional. Only a writer holding registry.lock may reap an owner.
                        kernel.failure("orphan_cleanup_deferred", busy);
                    }
                }
                // Recheck our rows, not the global revision: a peer can join or release unrelated IPs.
                JSONObject after = store.snapshot();
                JSONObject latest = validate(after);
                if (!current(after)) return "registry_changed_after";
                if (!kernel.matches(link)) return "kernel_link_changed_after";
                for (String host : checking) {
                    if (!claimState(rows, host).equals(claimState(latest, host))) return "claim_changed_after";
                }
                verified.addAll(checking);
                return null;
            } finally {
                kernel.timing("validation_timing", "hosts=" + checking.size() + " full=" + verifyPaths
                        + " " + timing.summary());
            }
        }
    }

    private String claimState(JSONObject rows, String host) throws Exception {
        JSONObject row = rows.optJSONObject(host);
        if (row == null || !generation.equals(row.getString("generation"))) return null;
        JSONObject user = row.getJSONObject("owners").optJSONObject(owner.session);
        if (user == null || user.getInt("uid") != owner.uid || user.getInt("pid") != owner.pid
                || user.getLong("start") != owner.start || !owner.app.equals(user.getString("app"))
                || !owner.consumer.equals(user.getString("consumer"))) return null;
        String status = row.getString("state");
        return "owned".equals(status) || "borrowed".equals(status) ? status : null;
    }

    private boolean needsRecovery(JSONObject rows) throws Exception {
        Set<String> inspected = new HashSet<>();
        for (String host : keys(rows)) {
            JSONObject owners = rows.getJSONObject(host).getJSONObject("owners");
            if (owners.length() == 0) return true;
            for (String id : keys(owners)) {
                if (owner.session.equals(id) || !inspected.add(id)) continue;
                JSONObject user = owners.getJSONObject(id);
                if (kernel.dead(user.getInt("pid"), user.getLong("start"))) return true;
            }
        }
        return false;
    }

    private boolean selected(String host, boolean owned) throws Exception {
        return selected(host, kernel.selected(host, "", owner.uid), owned);
    }

    private boolean selected(String host, String unbound, boolean owned) throws Exception {
        // The tunnel sockets are unbound. Only the private DNS resolver binds the source.
        return link.selected(unbound, host, owner.uid, owned)
                && (!"1.1.1.1".equals(host)
                || link.selected(kernel.selected(host, link.source, owner.uid), host, owner.uid, owned));
    }

    void claim(String host) throws Exception { claim(host, false); }

    void claim(String host, boolean requireValidation) throws Exception {
        claim(host, requireValidation, () -> true);
    }

    void claim(String host, boolean requireValidation, BooleanSupplier needed) throws Exception {
        if (!Apn3Link.ipv4(host)) throw new IOException("Invalid APN3 destination: " + host);
        String result = store.locked(state -> {
            Apn3Work.check(needed);
            if (requireValidation) verified.remove(host);
            JSONObject routes = validate(state);
            if (!current(state)) throw new IOException("APN3 generation retired");
            if (kernel.legacyConflict(host)) throw new IOException("Legacy APN3 writer holds " + host);
            JSONObject row = routes.optJSONObject(host);
            if (row != null && (!generation.equals(row.getString("generation"))
                    || row.getJSONObject("owners").length() == 0)) {
                sweepOrphans(state);
                row = routes.optJSONObject(host);
                if (row != null && "uncertain".equals(row.getString("state"))
                        && row.getJSONObject("owners").length() == 0) {
                    // Never promote an ambiguous write to an owned route. Reuse only as external.
                    if (!selected(host, false)) throw new IOException("Uncertain APN3 route: " + host);
                    row = link.json().put("generation", generation).put("state", "borrowed").put("owners", new JSONObject());
                    routes.put(host, row);
                } else if (row != null) throw new IOException("APN3 destination still pinned: " + host);
            }
            if (row != null && verified.contains(host)
                    && ("owned".equals(row.getString("state")) || "borrowed".equals(row.getString("state")))
                    && row.getJSONObject("owners").has(owner.session) && link.same(Apn3Link.parse(row))) {
                Apn3Timing timing = Apn3Timing.current();
                if (timing != null) timing.cacheHits++;
                return null;
            }
            // A registered user must join even if the kernel already selects this interface.
            String before = kernel.selected(host, "", owner.uid);
            if (row != null) {
                boolean owned = "owned".equals(row.getString("state"));
                if (!selected(host, before, owned) || owned && !"owned".equals(
                        Apn3Packets.routeOwnership(kernel.table(link.table), host, link.iface)))
                    throw new IOException("Shared APN3 route mismatch: " + host + " selected=" + before);
                JSONObject users = row.getJSONObject("owners");
                if (users.has(owner.session)) {
                    verified.add(host);
                    return null;
                }
                Apn3Work.check(needed);
                users.put(owner.session, owner.json());
                store.save(state);
                claims.add(host);
                verified.add(host);
                return "joined";
            }
            boolean borrow = selected(host, before, false);
            row = link.json().put("generation", generation).put("owners", new JSONObject());
            routes.put(host, row);
            if (!borrow) {
                if (!"absent".equals(Apn3Packets.routeOwnership(kernel.table(link.table), host, link.iface)))
                    throw new IOException("Foreign APN3 prefix will not be replaced: " + host);
                if (!kernel.matches(link)) throw new IOException("APN3 interface changed before route write");
                // Once pending_add is durable, finish the transaction even if the caller disconnects.
                Apn3Work.check(needed);
                row.put("state", "pending_add");
                store.save(state);
                kernel.write(true, host, link);
                if (!"owned".equals(Apn3Packets.routeOwnership(kernel.table(link.table), host, link.iface)))
                    throw new IOException("Unconfirmed APN3 route add: " + host);
                row.put("state", "owned");
                try {
                    if (!selected(host, true)) throw new IOException("APN3 route not selected for UID " + owner.uid + ": " + host);
                } catch (Exception failure) {
                    try { store.save(state); }
                    catch (Exception secondary) { failure.addSuppressed(secondary); }
                    throw failure;
                }
            } else {
                Apn3Work.check(needed);
                row.put("state", "borrowed");
            }
            row.getJSONObject("owners").put(owner.session, owner.json());
            store.save(state);
            claims.add(host);
            verified.add(host);
            return borrow ? "borrowed" : "added";
        });
        if (result != null) kernel.event("route_" + result, "destination=" + host + " " + link
                + " uid=" + owner.uid + " consumer=" + owner.consumer);
    }

    private static final class Cleanup {
        int released, deleted, absent, remaining = -1, errors;
        Removal remover;
    }

    void release() throws Exception {
        Cleanup counts = new Cleanup();
        boolean complete = false;
        try (Apn3Timing timing = new Apn3Timing()) {
            try {
                List<String> hosts = store.locked(state -> {
                    verified.clear();
                    return keys(validate(state));
                });
                counts.remaining = hosts.size();
                Exception primary = null;
                for (int from = 0; from < hosts.size(); from += RELEASE_BATCH) {
                    List<String> group = hosts.subList(from, Math.min(hosts.size(), from + RELEASE_BATCH));
                    try {
                        store.locked(state -> {
                            JSONObject rows = validate(state);
                            try { sweep(state, group, counts); }
                            finally { counts.remaining = rows.length(); }
                            return null;
                        });
                    } catch (Exception error) {
                        counts.errors++;
                        primary = append(primary, error);
                    }
                }
                if (primary != null) throw primary;
                claims.clear();
                complete = true;
            } finally {
                kernel.event("route_cleanup", "released=" + counts.released + " remaining="
                        + (complete ? Integer.toString(counts.remaining) : "unknown") + " complete=" + complete
                        + " duration_ms=" + Apn3Timing.ms(System.nanoTime() - timing.start)
                        + " deleted=" + counts.deleted + " already_absent=" + counts.absent
                        + " failed_groups=" + counts.errors);
                kernel.timing("cleanup_timing", timing.summary());
            }
        }
    }


    // No route or writer lock is held during kernel lookups. A replacement row needs its own check.
    final class PinScan {
        private final JSONObject rows;
        private final Set<String> pending;
        private final Set<String> blocked;

        PinScan(JSONObject snapshot) throws Exception {
            rows = validate(snapshot);
            pending = new LinkedHashSet<>(keys(rows));
            blocked = new HashSet<>(pending);
        }

        Set<String> blocked() { return new HashSet<>(blocked); }

        String next(Set<String> priority) {
            if (pending.isEmpty()) return null;
            for (String ip : priority) if (pending.contains(ip)) return ip;
            return pending.iterator().next();
        }

        boolean check(String host) throws Exception {
            long started = System.nanoTime();
            if (!pending.remove(host)) throw new IllegalStateException("Unknown APN3 scan destination");
            Apn3Link existing = Apn3Link.parse(rows.getJSONObject(host));
            String path = kernel.selected(host, "", owner.uid);
            kernel.timing("pinned_lookup", "uid=" + owner.uid + " elapsed_ms="
                    + Apn3Timing.ms(System.nanoTime() - started));
            if (path != null && existing.iface.equals(Apn3Packets.routeDevice(path))) return false;
            return blocked.remove(host);
        }

        Set<String> finish() throws Exception {
            JSONObject latest = validate(store.snapshot());
            for (String ip : keys(latest)) {
                JSONObject old = rows.optJSONObject(ip), now = latest.getJSONObject(ip);
                if (old == null || !old.getString("generation").equals(now.getString("generation"))
                        || !old.getString("state").equals(now.getString("state"))
                        || !Apn3Link.parse(old).same(Apn3Link.parse(now))) blocked.add(ip);
            }
            return blocked();
        }
    }

    PinScan pinScan() throws Exception { return new PinScan(store.snapshot()); }

    Set<String> pinned() throws Exception {
        PinScan scan = pinScan();
        String host;
        while ((host = scan.next(Collections.emptySet())) != null) scan.check(host);
        return scan.finish();
    }

    void recover() throws Exception { recover(true); }

    private void recover(boolean wait) throws Exception {
        store.locked(state -> {
            validate(state);
            sweepOrphans(state);
            return null;
        }, wait);
    }

    /** Called only by Extend holding the old viewing-process lock. The journal supplies the add ACK. */
    void importConfirmed(Map<String, Apn3Link> evidence) throws Exception {
        store.locked(state -> {
            JSONObject routes = validate(state);
            String previous = UUID.randomUUID().toString();
            int count = 0;
            for (Map.Entry<String, Apn3Link> e : evidence.entrySet()) {
                String host = e.getKey();
                Apn3Link old = e.getValue();
                if (routes.has(host) || !Apn3Link.ipv4(host) || old.table != 10 || !kernel.matches(old)) continue;
                if (!"owned".equals(Apn3Packets.routeOwnership(kernel.table(10), host, old.iface))) continue;
                routes.put(host, old.json().put("generation", previous)
                        .put("owners", new JSONObject()).put("state", "owned"));
                count++;
            }
            if (count != 0) store.save(state);
            kernel.event("legacy_import", "confirmed=" + count);
            return null;
        });
    }

    private static Exception append(Exception first, Exception next) {
        if (first == null) return next;
        if (first != next) first.addSuppressed(next);
        return first;
    }

    private void sweepOrphans(JSONObject state) throws Exception {
        sweep(state, keys(state.getJSONObject("routes")), null);
    }

    private void sweep(JSONObject state, List<String> group, Cleanup counts) throws Exception {
        boolean release = counts != null;
        if (!release) counts = new Cleanup();
        long started = System.nanoTime();
        JSONObject routes = state.getJSONObject("routes");
        Map<Integer, List<String>> batches = new LinkedHashMap<>();
        Map<String, Boolean> dead = new HashMap<>();
        int removedOwners = 0;
        for (String host : group) {
            JSONObject row = routes.optJSONObject(host);
            if (row == null) continue; // another owner may have released it between groups
            JSONObject owners = row.getJSONObject("owners");
            for (String id : keys(owners)) {
                JSONObject user = owners.getJSONObject(id);
                boolean mine = id.equals(owner.session);
                String key = user.getInt("pid") + ":" + user.getLong("start");
                if (!mine && !dead.containsKey(key))
                    dead.put(key, kernel.dead(user.getInt("pid"), user.getLong("start")));
                if (mine ? release : dead.get(key)) {
                    owners.remove(id);
                    removedOwners++;
                }
            }
            if (owners.length() != 0) continue;
            String status = row.getString("state");
            if ("borrowed".equals(status)) {
                routes.remove(host);
            } else {
                batches.computeIfAbsent(row.getInt("table"), unused -> new ArrayList<>()).add(host);
            }
        }
        if (removedOwners != 0) store.save(state);
        counts.released += removedOwners;
        Exception primary = null;
        for (Map.Entry<Integer, List<String>> batch : batches.entrySet()) {
            try { cleanupTable(state, batch.getKey(), batch.getValue(), counts); }
            catch (Exception error) {
                // A failed stale prefix must not stop a different client's live generation.
                // An actual release still reports failure to its caller for reconciliation.
                if (release && !Collections.disjoint(batch.getValue(), claims)) primary = append(primary, error);
                else kernel.failure("orphan_cleanup_table_" + batch.getKey(), error);
            }
        }
        if (!release && (removedOwners > 0 || !batches.isEmpty())) {
            kernel.event("route_cleanup", "released=" + removedOwners + " remaining=" + routes.length()
                    + " duration_ms=" + ((System.nanoTime() - started) / 1_000_000));
        }
        if (primary != null) throw primary;
    }

    private void cleanupTable(JSONObject state, int table, List<String> hosts, Cleanup counts) throws Exception {
        JSONObject rows = state.getJSONObject("routes");
        String before = kernel.table(table);
        List<String> remove = new ArrayList<>();
        boolean changed = false;
        Exception primary = null;
        for (String host : hosts) {
            JSONObject row = rows.getJSONObject(host);
            Apn3Link route = Apn3Link.parse(row);
            try {
                String shape = Apn3Packets.routeOwnership(before, host, route.iface);
                String status = row.getString("state");
                if (!"owned".equals(shape)) {
                    rows.remove(host);
                    changed = true;
                } else if (status.equals("pending_add") || status.equals("pending_delete")
                        || status.equals("uncertain") || !kernel.matches(route)) {
                    // Never infer ownership from a pre-write receipt or a recycled interface.
                    if (!status.equals("uncertain")) {
                        kernel.event("route_uncertain", "destination=" + host + " state=" + status + " " + route);
                        row.put("state", "uncertain");
                        changed = true;
                    }
                } else {
                    if (counts.remover == null) counts.remover = kernel.remover();
                    row.put("state", "pending_delete");
                    changed = true;
                    remove.add(host);
                }
            } catch (Exception error) { primary = append(primary, error); }
        }
        if (changed) {
            try { store.save(state); }
            catch (Exception failure) { throw append(primary, failure); }
        }
        if (remove.isEmpty()) {
            if (primary != null) throw primary;
            return;
        }
        Map<String, Exception> failures = new LinkedHashMap<>();
        for (String host : remove) {
            try { counts.remover.remove(host, Apn3Link.parse(rows.getJSONObject(host))); }
            catch (Exception error) { failures.put(host, error); }
        }
        String after;
        try { after = kernel.table(table); }
        catch (Exception error) {
            for (Exception failed : failures.values()) primary = append(primary, failed);
            throw append(primary, error);
        }
        for (String host : remove) {
            Exception failed = failures.get(host);
            try {
                if ("owned".equals(Apn3Packets.routeOwnership(after, host, rows.getJSONObject(host).getString("iface"))))
                    throw new IOException("APN3 cleanup unconfirmed: " + host);
                rows.remove(host);
                if (failed == null) counts.deleted++;
                if (failed != null && kernel.missing(failed)) {
                    counts.absent++;
                    kernel.failure("route_remove_already_absent", failed);
                    failed = null;
                }
            } catch (Exception verification) { failed = append(failed, verification); }
            if (failed != null) primary = append(primary, failed);
        }
        try { store.save(state); }
        catch (Exception error) { primary = append(primary, error); }
        if (primary != null) throw primary;
    }
}
