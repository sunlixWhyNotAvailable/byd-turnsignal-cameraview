package com.byd.extend;

import org.json.JSONObject;
import java.io.IOException;
import java.util.*;

/** Cooperative IPv4 host routes. Kernel inventory alone never proves ownership. */
final class Apn3Routes {
    interface Kernel {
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
    private final Set<String> claims = new LinkedHashSet<>();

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
            sweep(state, false);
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

    boolean valid(boolean verifyPaths) throws Exception {
        return store.locked(state -> {
            JSONObject routes = validate(state);
            if (!current(state)) return false;
            sweep(state, false);
            String inventory = null;
            for (String host : claims) {
                JSONObject row = routes.optJSONObject(host);
                if (row == null || !row.getJSONObject("owners").has(owner.session)
                        || !generation.equals(row.getString("generation"))) return false;
                if ("owned".equals(row.getString("state"))) {
                    if (inventory == null) inventory = kernel.table(link.table);
                    if ("owned".equals(Apn3Packets.routeOwnership(inventory, host, link.iface))
                            && (!verifyPaths || selected(host, true))) continue;
                } else if (selected(host, false)) continue;
                markDraining(state);
                kernel.event("route_lost", "destination=" + host + " " + link);
                return false;
            }
            return true;
        });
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

    void claim(String host) throws Exception {
        if (!Apn3Link.ipv4(host)) throw new IOException("Invalid APN3 destination: " + host);
        String result = store.locked(state -> {
            JSONObject routes = validate(state);
            if (!current(state)) throw new IOException("APN3 generation retired");
            if (kernel.legacyConflict(host)) throw new IOException("Legacy APN3 writer holds " + host);
            JSONObject row = routes.optJSONObject(host);
            if (row != null && (!generation.equals(row.getString("generation"))
                    || row.getJSONObject("owners").length() == 0)) {
                sweep(state, false);
                row = routes.optJSONObject(host);
                if (row != null && "uncertain".equals(row.getString("state"))
                        && row.getJSONObject("owners").length() == 0) {
                    // Never promote an ambiguous write to an owned route. Reuse only as external.
                    if (!selected(host, false)) throw new IOException("Uncertain APN3 route: " + host);
                    row = link.json().put("generation", generation).put("state", "borrowed").put("owners", new JSONObject());
                    routes.put(host, row);
                } else if (row != null) throw new IOException("APN3 destination still pinned: " + host);
            }
            // A registered user must join even if the kernel already selects this interface.
            String before = kernel.selected(host, "", owner.uid);
            if (row != null) {
                boolean owned = "owned".equals(row.getString("state"));
                if (!selected(host, before, owned) || owned && !"owned".equals(
                        Apn3Packets.routeOwnership(kernel.table(link.table), host, link.iface)))
                    throw new IOException("Shared APN3 route mismatch: " + host + " selected=" + before);
                JSONObject users = row.getJSONObject("owners");
                if (users.has(owner.session)) return null;
                users.put(owner.session, owner.json());
                store.save(state);
                claims.add(host);
                return "joined";
            }
            boolean borrow = selected(host, before, false);
            row = link.json().put("generation", generation).put("owners", new JSONObject());
            routes.put(host, row);
            if (!borrow) {
                if (!"absent".equals(Apn3Packets.routeOwnership(kernel.table(link.table), host, link.iface)))
                    throw new IOException("Foreign APN3 prefix will not be replaced: " + host);
                if (!kernel.matches(link)) throw new IOException("APN3 interface changed before route write");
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
            } else row.put("state", "borrowed");
            row.getJSONObject("owners").put(owner.session, owner.json());
            store.save(state);
            claims.add(host);
            return borrow ? "borrowed" : "added";
        });
        if (result != null) kernel.event("route_" + result, "destination=" + host + " " + link
                + " uid=" + owner.uid + " consumer=" + owner.consumer);
    }

    void release() throws Exception {
        store.locked(state -> {
            validate(state);
            sweep(state, true);
            claims.clear();
            return null;
        });
    }

    /** Ordinary reconnect must not silently reuse an old generation retained by a live peer. */
    Set<String> pinned() throws Exception {
        return store.locked(state -> {
            JSONObject rows = validate(state);
            Set<String> hosts = new HashSet<>();
            for (String ip : keys(rows)) {
                JSONObject row = rows.getJSONObject(ip);
                Apn3Link existing = Apn3Link.parse(row);
                String path = kernel.selected(ip, "", owner.uid);
                if (path != null && existing.iface.equals(Apn3Packets.routeDevice(path))) hosts.add(ip);
            }
            return hosts;
        });
    }

    void recover() throws Exception {
        store.locked(state -> {
            validate(state);
            sweep(state, false);
            return null;
        });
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

    private void sweep(JSONObject state, boolean release) throws Exception {
        long started = System.nanoTime();
        JSONObject routes = state.getJSONObject("routes");
        Map<Integer, List<String>> batches = new LinkedHashMap<>();
        Map<String, Boolean> dead = new HashMap<>();
        int removedOwners = 0;
        for (String host : keys(routes)) {
            JSONObject row = routes.getJSONObject(host);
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
        Exception primary = null;
        for (Map.Entry<Integer, List<String>> batch : batches.entrySet()) {
            try { cleanupTable(state, batch.getKey(), batch.getValue()); }
            catch (Exception error) {
                // A failed stale prefix must not stop a different client's live generation.
                // An actual release still reports failure to its caller for reconciliation.
                if (release && !Collections.disjoint(batch.getValue(), claims)) primary = append(primary, error);
                else kernel.failure("orphan_cleanup_table_" + batch.getKey(), error);
            }
        }
        if (removedOwners > 0 || !batches.isEmpty()) {
            kernel.event("route_cleanup", "released=" + removedOwners + " remaining=" + routes.length()
                    + " duration_ms=" + ((System.nanoTime() - started) / 1_000_000));
        }
        if (primary != null) throw primary;
    }

    private void cleanupTable(JSONObject state, int table, List<String> hosts) throws Exception {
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
            try { kernel.write(false, host, Apn3Link.parse(rows.getJSONObject(host))); }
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
                if (failed != null && kernel.missing(failed)) {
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
