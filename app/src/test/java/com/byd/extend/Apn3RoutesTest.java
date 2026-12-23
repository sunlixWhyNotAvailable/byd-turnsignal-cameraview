package com.byd.extend;

import org.json.JSONObject;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;

/** The clients use independent file handles and the production registry. No device writes. */
public class Apn3RoutesTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final String DNS = "1.1.1.1", PEER = "192.0.2.1";
    private final Inventory kernel = new Inventory();
    private final Apn3Store.Trust host = (path, directory) -> {};
    private Path dir;
    private Apn3Link link;
    private Apn3Routes extend, collector;

    @Before public void setup() throws Exception {
        dir = temp.getRoot().toPath().resolve("shared");
        link = new Apn3Link("ccmni2", "10.0.0.3", 15, 20);
        extend = client(41, 123, "boot");
        collector = client(52, 124, "boot");
    }

    private Apn3Routes client(int pid, long start, String boot) throws Exception {
        boolean app = pid == 52;
        return new Apn3Routes(new Apn3Store(dir, boot, host), kernel,
                new Apn3Routes.Owner(app ? "collector" : "com.byd.extend", app ? "ha" : "viewing",
                        pid, start, app ? 10169 : 2000));
    }

    private JSONObject snapshot() throws Exception {
        return new JSONObject(new String(Files.readAllBytes(dir.resolve(Apn3Store.FILE)), StandardCharsets.UTF_8));
    }

    @Test public void sharedFixtureRetainsOnlyLiveOwnersAcrossProcesses() throws Exception {
        try (InputStream sample = Apn3RoutesTest.class.getResourceAsStream("apn3-shared-v1.json")) {
            assertNotNull(sample);
            Files.copy(sample, dir.resolve(Apn3Store.FILE));
        }
        kernel.rows.put(DNS, link.iface);
        Apn3Routes peer = client(55, 700, snapshot().getString("boot"));
        peer.begin(link);
        peer.claim(DNS);
        assertEquals(3, snapshot().getJSONObject("routes").getJSONObject(DNS).getJSONObject("owners").length());
        kernel.dead.add("41:123");
        peer.release();
        assertEquals(1, snapshot().getJSONObject("routes").getJSONObject(DNS).getJSONObject("owners").length());
        assertEquals(0, kernel.removes);
        kernel.dead.add("52:124");
        peer.recover();
        assertTrue(kernel.rows.isEmpty());
        assertEquals(1, kernel.removes);
    }

    @Test public void expiredDemandDoesNotWriteAfterWaitingForRegistryOrKernel() throws Exception {
        extend.begin(link);
        assertThrows(IOException.class, () -> extend.claim(DNS, false, () -> false));
        java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
        assertThrows(IOException.class, () -> extend.claim(DNS, false, () -> checks.incrementAndGet() == 1));
        assertTrue(kernel.rows.isEmpty());
        assertEquals(0, snapshot().getJSONObject("routes").length());
        assertTrue(extend.destinations().isEmpty());
    }

    @Test public void activeReadsSurviveBusyRegistryButStillVerifyOwners() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        collector.begin(link);
        collector.claim(DNS);
        int reads = kernel.reads;
        Apn3Store peer = new Apn3Store(dir, "boot", host);
        // Use the real registry writer. No nested exclusive acquisition may be needed to read.
        peer.locked(state -> {
            assertTrue(extend.valid(true));
            assertEquals(Collections.singleton(DNS), extend.pinned());
            assertTrue(kernel.reads > reads);
            JSONObject owners = state.getJSONObject("routes").getJSONObject(DNS).getJSONObject("owners");
            for (Iterator<String> it = owners.keys(); it.hasNext();) {
                JSONObject owner = owners.getJSONObject(it.next());
                if (owner.getInt("pid") == 41) owner.put("start", 321L);
            }
            peer.save(state);
            assertFalse(extend.valid());
            return null;
        });
        assertEquals(0, kernel.removes);
    }

    @Test public void optionalRecoveryDefersToWriterThenRechecksBeforeReaping() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        collector.begin(link);
        collector.claim(PEER);
        kernel.dead.add("52:124");
        Apn3Store writer = new Apn3Store(dir, "boot", host);
        writer.locked(state -> {
            assertTrue(extend.valid(true));
            assertEquals(1, kernel.deferred);
            assertEquals(0, kernel.removes);
            return null;
        });
        assertTrue(extend.valid(true));
        assertEquals(1, kernel.removes);
        assertTrue(snapshot().getJSONObject("routes").has(DNS));
        assertFalse(snapshot().getJSONObject("routes").has(PEER));
    }

    @Test public void writerCanJoinDuringPathVerificationAndGenerationChangeWins() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        collector.begin(link);
        kernel.duringSelection = () -> collector.claim(DNS);
        assertTrue(extend.valid(true));
        assertEquals(2, snapshot().getJSONObject("routes").getJSONObject(DNS).getJSONObject("owners").length());
        kernel.duringSelection = collector::drain;
        assertFalse(extend.valid(true));
        assertEquals("DRAINING", snapshot().getString("phase"));
    }

    @Test public void tunnelPathNeedsTheSamePowerGenerationAndRealInterface() {
        String iface = "apn2_interface_up iface=ccmni1";
        String link = "192.0.2.1/dns1";
        Apn3Network.TunnelPath path = new Apn3Network.TunnelPath(7, 1, iface, link);
        assertTrue(path.matches(new Apn3Network.TunnelPath(7, 1, iface, link)));
        assertFalse(path.matches(new Apn3Network.TunnelPath(8, 1, iface, link)));
        assertFalse(path.matches(new Apn3Network.TunnelPath(7, 0, iface, link)));
        assertFalse(path.matches(new Apn3Network.TunnelPath(7, 1, null, "")));
        assertFalse(path.matches(new Apn3Network.TunnelPath(7, 1, "wifi_network network=42", link)));
        assertFalse(path.matches(new Apn3Network.TunnelPath(7, 1, iface, "192.0.2.2/dns1")));
        assertFalse(path.matches(new Apn3Network.TunnelPath(7, 1, iface, "192.0.2.1/dns2")));
    }

    @Test public void onlySnapshotAddressesWaitAndRequestedAddressIsCheckedFirstForShell() throws Exception {
        collector.begin(link);
        collector.claim(DNS);
        collector.claim(PEER);
        kernel.uids.clear();
        Apn3Routes.PinScan scan = extend.pinScan();
        assertEquals(new HashSet<>(Arrays.asList(DNS, PEER)), scan.blocked());
        assertTrue(kernel.uids.isEmpty());
        String first = scan.next(Collections.emptySet());
        String needed = first.equals(DNS) ? PEER : DNS;
        assertEquals(needed, scan.next(Collections.singleton(needed)));
        kernel.redirected = true;
        assertTrue(scan.check(needed));
        assertEquals(Collections.singleton(first), scan.blocked());
        assertEquals(Collections.singleton(2000), kernel.uids);
        kernel.redirected = false;
        assertFalse(scan.check(first));
        assertNull(scan.next(Collections.emptySet()));
        assertEquals(Collections.singleton(first), scan.finish());
        Files.write(dir.resolve(Apn3Store.FILE), "{}".getBytes(StandardCharsets.UTF_8));
        assertThrows(org.json.JSONException.class, extend::pinScan);
    }

    @Test public void pinnedScanTreatsNewlyAddedPeerPathAsUnavailable() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        collector.begin(link);
        kernel.duringSelection = () -> collector.claim(PEER);
        assertEquals(new HashSet<>(Arrays.asList(DNS, PEER)), extend.pinned());
    }

    @Test public void lostPathMustNotDrainReplacementDuringScan() throws Exception {
        extend.begin(link);
        extend.claim(PEER);
        collector.begin(link);
        kernel.duringSelection = () -> {
            collector.drain();
            collector.begin(link);
            kernel.redirected = true;
        };
        assertFalse(extend.valid(true));
        assertEquals("ACTIVE", snapshot().getString("phase"));
    }

    @Test public void wakeVerifiesActualSelectedUidPathEvenWithIntactInventory() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        kernel.redirected = true;
        assertEquals("owned_path_lost", extend.invalidReason(true));
        assertEquals("DRAINING", snapshot().getString("phase"));
    }

    @Test public void vendorNeutralLiveIdentityAndSelector() throws Exception {
        for (String name : Arrays.asList("ccmni0", "rmnet_data3", "wwan-3.4", "a_3")) {
            assertNull(Apn3Link.rejection(name, "connect", "", ""));
            assertNull(Apn3Link.rejection(name, "", "", ""));
        }
        for (String bad : Arrays.asList("lo", "a/../x", "", "-x", "1234567890123456", "x;y"))
            assertNotNull(Apn3Link.rejection(bad, "connect", "connect", "0"));
        assertNotNull(Apn3Link.rejection("ccmni1", "disconnect", "connect", ""));
        assertNotNull(Apn3Link.rejection("ccmni1", "connect", "disconnect", ""));
        assertNotNull(Apn3Link.rejection("ccmni1", "connect", "connect", "1"));
        List<String> ips = Arrays.asList("10.0.0.1", "10.0.0.3");
        assertEquals(link.source, Apn3Link.address(link.source, ips));
        assertEquals(link.source, Apn3Link.address("", Collections.singletonList(link.source)));
        assertThrows(IOException.class, () -> Apn3Link.address("", ips));
        assertThrows(IOException.class, () -> Apn3Link.address("10.0.0.4", ips));
        assertFalse(link.same(new Apn3Link(link.iface, link.source, 17, link.table)));
        assertFalse(link.same(new Apn3Link(link.iface, link.source, link.index, 10)));
        String conditional = "0: from all lookup local\n2: from all lookup 253\n3: from all lookup 254\n"
                + "4: from all lookup 255\n5: from all fwmark 0x01 lookup 7\n6: from all lookup 9 suppress_prefixlength 0\n";
        assertThrows(IOException.class, () -> Apn3Link.policy(conditional));
        assertEquals(10, Apn3Link.policy(conditional + "10:\tfrom all lookup 10\n"));
        assertEquals(20, Apn3Link.policy(conditional + "32: from all lookup 9\n12: from all lookup 20\n"));
        assertFalse(link.selected(PEER + " dev ccmni2 table 10", PEER, 2000, true));
        assertFalse(link.selected(PEER + " dev ccmni2 table 20 uid 1000", PEER, 2000, true));
        assertFalse(link.selected(PEER + " from 10.1.1.1 dev ccmni2 table 20", PEER, 2000, true));
    }

    @Test public void onePhysicalRouteTwoUidsAndIndependentDestinations() throws Exception {
        extend.begin(link);
        collector.begin(link);
        extend.claim(DNS);
        extend.claim(DNS);
        collector.claim(DNS);
        extend.claim(PEER);
        assertEquals(2, kernel.adds);
        assertEquals(2, snapshot().getJSONObject("routes").getJSONObject(DNS).getJSONObject("owners").length());
        assertTrue(kernel.uids.containsAll(Arrays.asList(2000, 10169)));
        extend.release();
        assertTrue(collector.valid());
        assertEquals(Collections.singleton(DNS), kernel.rows.keySet());
        collector.release();
        assertTrue(kernel.rows.isEmpty());
        assertEquals(2, kernel.removes);
        assertEquals(0, snapshot().getJSONObject("routes").length());
    }

    @Test public void otherStartOrderDoesNotAuthorizeEarlyCleanup() throws Exception {
        collector.begin(link);
        collector.claim(PEER);
        extend.begin(link);
        extend.claim(PEER);
        collector.release();
        collector.release();
        assertEquals(0, kernel.removes);
        assertTrue(extend.valid());
        extend.release();
        assertEquals(1, kernel.removes);
    }

    @Test public void simultaneousClaimsSerializeOnStableLock() throws Exception {
        extend.begin(link);
        collector.begin(link);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch gate = new CountDownLatch(1);
            Future<?> a = pool.submit(() -> { gate.await(); extend.claim(PEER); return null; });
            Future<?> b = pool.submit(() -> { gate.await(); collector.claim(PEER); return null; });
            gate.countDown();
            a.get(5, TimeUnit.SECONDS);
            b.get(5, TimeUnit.SECONDS);
            assertEquals(1, kernel.adds);
            collector.release();
            assertEquals(0, kernel.removes);
            extend.release();
            assertEquals(1, kernel.removes);
        } finally { pool.shutdownNow(); }
    }

    @Test public void borrowedAndForeignRoutesRemainUntouched() throws Exception {
        kernel.rows.put(DNS, link.iface);
        kernel.rows.put(PEER, "wlan0");
        extend.begin(link);
        extend.claim(DNS);
        assertEquals("borrowed", snapshot().getJSONObject("routes").getJSONObject(DNS).getString("state"));
        assertThrows(IOException.class, () -> extend.claim(PEER));
        extend.release();
        assertEquals(2, kernel.rows.size());
        assertEquals(0, kernel.removes + kernel.adds);
    }

    @Test public void retiredGenerationCannotReacquireAndStalledOwnerPinsOnlyItsHost() throws Exception {
        extend.begin(link);
        collector.begin(link);
        collector.claim(DNS);
        extend.claim(DNS);
        extend.drain();
        assertFalse(collector.valid());
        assertThrows(IOException.class, () -> collector.claim(PEER));
        extend.release();
        assertEquals(Collections.singleton(DNS), extend.pinned());
        Apn3Routes next = client(41, 123, "boot");
        next.begin(link);
        assertThrows(IOException.class, () -> next.claim(DNS));
        next.claim(PEER);
        collector.release();
        next.claim(DNS);
        assertTrue(next.valid());
        next.release();
        assertTrue(kernel.rows.isEmpty());
    }

    @Test public void lostRouteOrRecycledInterfaceCannotBeClaimedByOldEpoch() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        kernel.rows.clear();
        assertFalse(extend.valid());
        extend.release();
        assertEquals(0, kernel.removes);
        extend.begin(link);
        extend.claim(DNS);
        kernel.index = 16;
        extend.release();
        assertEquals(0, kernel.removes);
        assertEquals("uncertain", snapshot().getJSONObject("routes").getJSONObject(DNS).getString("state"));
    }

    @Test public void deadOwnerAndReusedPidOnlyReapTheDeadSession() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        extend.claim(PEER);
        collector.begin(link);
        collector.claim(DNS);
        kernel.dead.add("41:123");
        Apn3Routes replacement = client(41, 999, "boot");
        replacement.recover();
        assertEquals(Collections.singleton(DNS), kernel.rows.keySet());
        assertTrue(collector.valid());
        kernel.dead.add("52:124");
        replacement.recover();
        assertEquals(2, kernel.removes);
    }

    @Test public void previousBootDoesNotDeleteMatchingRoute() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        Apn3Routes next = client(41, 123, "next");
        next.begin(link);
        next.claim(DNS);
        next.release();
        assertEquals(0, kernel.removes);
        assertEquals("next", snapshot().getString("boot"));
    }

    @Test public void pendingAddNeverConfersOwnership() throws Exception {
        extend.begin(link);
        kernel.failAfterWrite = true;
        assertThrows(IOException.class, () -> extend.claim(DNS));
        assertEquals("pending_add", snapshot().getJSONObject("routes").getJSONObject(DNS).getString("state"));
        collector.recover();
        assertEquals("uncertain", snapshot().getJSONObject("routes").getJSONObject(DNS).getString("state"));
        assertEquals(0, kernel.removes);
    }

    @Test public void codeThreeNeedsReadbackAndAbandonedDeleteDoesNotClaimReplacement() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        extend.claim(PEER);
        kernel.failBeforeDelete = true;
        assertThrows(IOException.class, extend::release);
        assertEquals("pending_delete", snapshot().getJSONObject("routes").getJSONObject(DNS).getString("state"));
        kernel.failBeforeDelete = false;
        collector.recover();
        assertEquals("uncertain", snapshot().getJSONObject("routes").getJSONObject(DNS).getString("state"));
        assertEquals(2, kernel.rows.size());
        assertEquals(0, kernel.removes);
    }

    @Test public void cachedDnsRetainsGenerationChecksAndWakeRevalidates() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        int reads = kernel.reads;
        try (Apn3Timing timing = new Apn3Timing()) {
            extend.claim(DNS);
            assertEquals(1, timing.cacheHits);
            assertEquals(reads, kernel.reads);
            kernel.redirected = true;
            assertThrows(IOException.class, () -> extend.claim(DNS, true));
            assertFalse(extend.valid(true));
            assertThrows(IOException.class, () -> extend.claim(DNS));
        }
        kernel.redirected = false;
        extend.release();
        extend.begin(link);
        extend.claim(DNS);
        collector.begin(link);
        collector.drain();
        assertThrows(IOException.class, () -> extend.claim(DNS));
        extend.release();
    }

    @Test public void unreadableRegistryCannotReportSuccessfulCleanup() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        Files.write(dir.resolve(Apn3Store.FILE), "{}".getBytes(StandardCharsets.UTF_8));
        assertThrows(Exception.class, extend::release);
        assertTrue(kernel.summary, kernel.summary.contains("remaining=unknown complete=false"));
        assertTrue(extend.destinations().contains(DNS));
        assertEquals(0, kernel.removes);
    }

    @Test public void threeGroupsReuseOneRemoverAndKeepASecondOwner() throws Exception {
        extend.begin(link);
        collector.begin(link);
        for (int i = 1; i <= 18; i++) extend.claim("192.0.2." + i);
        collector.claim("192.0.2.18");
        int reads = kernel.reads;
        extend.release();
        assertEquals(6, kernel.reads - reads); // table before and after each group
        assertEquals(1, kernel.removers);
        assertEquals(17, kernel.removes);
        assertTrue(kernel.summary, kernel.summary.contains("released=18 remaining=1"));
        assertTrue(kernel.summary, kernel.summary.contains("deleted=17"));
        assertTrue(collector.valid(true));
        collector.release();
        assertEquals(18, kernel.removes);
        assertTrue(kernel.rows.isEmpty());
    }

    @Test public void codeThreeWithVerifiedAbsenceCompletesOneBatch() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        extend.claim(PEER);
        kernel.failAfterWrite = true;
        int reads = kernel.reads;
        extend.release();
        assertEquals(2, kernel.reads - reads);
        assertEquals(2, kernel.absent);
        assertTrue(kernel.rows.isEmpty());
    }

    @Test public void unboundUidMismatchCannotBeHiddenBySourceForcedLookup() throws Exception {
        extend.begin(link);
        kernel.boundOnly = true;
        assertThrows(IOException.class, () -> extend.claim(DNS));
        assertFalse(link.selected(DNS + " dev ccmni2 table 20 uid 2000", DNS, 2000, true));
        extend.release();
        assertTrue(kernel.rows.isEmpty());
    }

    @Test public void unrelatedOrphanCleanupFailureDoesNotStopActiveConsumer() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        collector.begin(link);
        collector.claim(PEER);
        kernel.failBeforeDelete = true;
        kernel.dead.add("41:123");
        assertTrue(collector.valid());
        assertEquals(1, kernel.orphans);
        assertTrue(kernel.rows.containsKey(PEER));
    }

    @Test public void corruptOrUnsupportedRegistryIsNotOverwritten() throws Exception {
        extend.begin(link);
        extend.claim(DNS);
        for (String invalid : new String[]{"{", "{\"version\":2}", "{\"version\":1,\"boot\":\"boot\"}"}) {
            Files.write(dir.resolve(Apn3Store.FILE), invalid.getBytes(StandardCharsets.UTF_8));
            assertThrows(Exception.class, extend::release);
            assertEquals(0, kernel.removes);
            assertArrayEquals(invalid.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(dir.resolve(Apn3Store.FILE)));
        }
    }

    @Test public void legacyWriterBlocksOnlyConflictingAddresses() throws Exception {
        collector.begin(link);
        kernel.legacy = DNS;
        assertThrows(IOException.class, () -> collector.claim(DNS));
        collector.claim(PEER);
        kernel.legacy = null;
        collector.claim(DNS);
        collector.release();
        assertTrue(kernel.rows.isEmpty());
    }

    @Test public void legacyNeedsPostAddProofAndMatchingBootAndDevice() throws Exception {
        JSONObject receipt = new JSONObject().put("boot", "boot")
                .put("routes", new JSONObject().put(DNS, link.iface).put(PEER, link.iface));
        assertTrue(Apn3Legacy.pending(receipt, "old").isEmpty());
        Map<String, String> pending = Apn3Legacy.pending(receipt, "boot");
        assertEquals(2, pending.size());
        Path journal = temp.newFile().toPath();
        List<String> log = new ArrayList<>();
        JSONObject event = new JSONObject().put("boot_id", "boot").put("pid", 31).put("source", "viewing_helper");
        log.add(event.put("stage", "apn3_route_added").put("details", "destination=" + DNS
                + " iface=" + link.iface + " uid=2000").toString());
        log.add(event.put("stage", "apn3_active_changed").put("details", "previous_active=false active=true "
                + "status=found iface=" + link.iface + " source=" + link.source + " gate=eligible").toString());
        Files.write(journal, log, StandardCharsets.UTF_8);
        assertEquals(Collections.singletonMap(DNS, link.source),
                Apn3Legacy.confirmed(pending, "boot", Collections.singletonList(journal), host));
        log.add(event.put("stage", "apn3_route_cleanup").toString());
        Files.write(journal, log, StandardCharsets.UTF_8);
        assertTrue(Apn3Legacy.confirmed(pending, "boot", Collections.singletonList(journal), host).isEmpty());
        kernel.rows.put(DNS, link.iface);
        kernel.rows.put(PEER, link.iface);
        extend.importConfirmed(Collections.singletonMap(DNS, new Apn3Link(link.iface, link.source, link.index, 10)));
        extend.recover();
        assertEquals(Collections.singleton(PEER), kernel.rows.keySet());
        assertEquals(10, kernel.lastTable);
    }

    private static class Inventory implements Apn3Routes.Kernel {
        final Map<String, String> rows = new HashMap<>();
        final Set<String> dead = new HashSet<>();
        final Set<Integer> uids = new HashSet<>();
        int index = 15, adds, removes, reads, absent, lastTable;
        boolean failBeforeDelete, failAfterWrite;
        String legacy;
        boolean redirected, boundOnly;
        int orphans, removers, deferred;
        String summary = "";
        @Override public Apn3Routes.Removal remover() throws Exception {
            removers++;
            return Apn3Routes.Kernel.super.remover();
        }
        public boolean legacyConflict(String ip) { return ip.equals(legacy); }

        public String table(int table) {
            reads++;
            StringBuilder text = new StringBuilder();
            rows.forEach((ip, device) -> text.append(ip).append(" dev ").append(device).append(" proto static scope link\n"));
            return text.toString();
        }
        interface Action { void run() throws Exception; }
        Action duringSelection;
        public String selected(String ip, String source, int uid) throws Exception {
            Action action = duringSelection;
            if (action != null) {
                duringSelection = null;
                action.run();
            }
            uids.add(uid);
            if (redirected || boundOnly && source.isEmpty()) return ip + " dev wlan0 table 30 uid " + uid;
            if (!rows.containsKey(ip)) return null;
            return ip + (source.isEmpty() ? " src 10.0.0.3" : " from " + source)
                    + " dev " + rows.get(ip) + " table 20 uid " + uid;
        }
        public void write(boolean add, String ip, Apn3Link link) throws IOException {
            lastTable = link.table;
            if (add) {
                assertNull(rows.put(ip, link.iface));
                adds++;
            } else {
                if (failBeforeDelete) throw new IOException("code 3");
                assertEquals(link.iface, rows.remove(ip));
                removes++;
            }
            if (failAfterWrite) throw new IOException("code 3");
        }
        public boolean matches(Apn3Link route) { return index == route.index; }
        public boolean dead(int pid, long start) { return dead.contains(pid + ":" + start); }
        public void event(String name, String detail) {
            if (name.equals("route_cleanup")) summary = detail;
        }
        public void failure(String name, Throwable reason) {
            if (name.equals("orphan_cleanup_deferred")) {
                assertTrue(reason instanceof Apn3Store.RegistryBusy);
                deferred++;
                return;
            }
            if (name.startsWith("orphan_cleanup_table_")) { orphans++; return; }
            assertEquals("route_remove_already_absent", name);
            absent++;
        }
        public boolean missing(Throwable error) { return "code 3".equals(error.getMessage()); }
    }
}
