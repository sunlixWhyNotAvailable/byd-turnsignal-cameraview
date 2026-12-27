package com.byd.extend;

import static org.junit.Assert.*;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Actual policy, telemetry callback and queue paths. The audio device is replaced by PCM acceptance. */
public final class AvasLockCycleTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();
    private final List<String> events = new ArrayList<>();
    private final AvasPlaybackQueue queue = new AvasPlaybackQueue();

    private File path() { return new File(files.getRoot(), "lock-cycle.bin"); }

    private AvasLockCycle load() { return load(10001); }

    private AvasLockCycle load(int uid) {
        return new AvasLockCycle(path(), uid, (name, fields) -> events.add(name + Arrays.toString(fields)));
    }

    private AvasLockCycle reloadOff() {
        AvasLockCycle restored = load();
        restored.observe(0, true);
        return restored;
    }

    private static AvasConfig.Profile limited(String id) {
        return AvasConfig.empty().profile(id).withSettings(true, false, 15, "").withCycleLimit(true);
    }

    private static void use(AvasLockCycle cycle, String id) {
        if ("lock".equals(id)) cycle.parkedLock();
        AvasLockCycle.Reservation reservation = cycle.reserve(id);
        assertNotNull(id, reservation);
        assertEquals(4, reservation.writeFirstWav(() -> 4, 2));
        reservation.release("finished");
        assertNull(id, cycle.reserve(id));
    }

    @Test public void offSeedsSilentlyAndOnlyAnotherRealOffRenewsBoth() {
        AvasLockCycle cycle = load();
        cycle.observe(0, true);
        use(cycle, "lock");
        use(cycle, "unlock");
        for (int raw : new int[]{0, 0, -1, 255, 0, 1, 2, 3, -1, 4}) {
            cycle.observe(raw, true);
            assertNull(cycle.reserve("lock"));
            assertNull(cycle.reserve("unlock"));
        }
        assertEquals(1, events.stream().filter(e -> e.startsWith("avas_cycle_started")).count());
        cycle.observe(0, true);
        assertNull(cycle.reserve("unlock"));
        use(cycle, "lock");
        use(cycle, "unlock");
    }

    @Test public void unlockCanWaitUntilPowerOnButDrivingCannotUseLock() {
        AvasLockCycle cycle = load();
        cycle.observe(2, true);
        assertNull(cycle.reserve("unlock"));
        cycle.observe(0, true);
        cycle.parkedLock();
        cycle.observe(1, true);
        assertNull(cycle.reserve("lock"));
        use(cycle, "unlock");
        cycle.observe(3, true);
        assertNull(cycle.reserve("unlock"));
        cycle.observe(0, true);
        use(cycle, "lock");
    }

    @Test public void stateSurvivesHelperReplacementGapsAndSilentRecovery() {
        AvasLockCycle cycle = load();
        cycle.observe(0, true);
        use(cycle, "lock");
        assertNotNull(cycle.reserve("unlock")); // process died before writing any WAV
        cycle = load();
        cycle.observe(0, true);
        assertNull(cycle.reserve("lock"));
        cycle.observe(4, true);
        use(cycle, "unlock");
        cycle = load();
        cycle.observe(1, true);
        assertNull(cycle.reserve("unlock"));
        cycle = load();
        cycle.observe(0, true);
        use(cycle, "lock");
        use(cycle, "unlock");
        cycle = load(10002);
        cycle.observe(0, true);
        use(cycle, "lock");
    }

    @Test public void duplicateIsBlockedAndQueueFailureReturnsTheSlot() throws Exception {
        AvasLockCycle cycle = load();
        cycle.observe(0, true);
        AvasConfig.Profile lock = limited("lock");
        AvasPlaybackQueue.Request first = queue.enqueueAutomatic(lock, cycle);
        assertNotNull(first);
        assertNull(queue.enqueueAutomatic(lock, cycle));
        assertSame(first, queue.take());
        assertNull(queue.enqueueAutomatic(lock, cycle));
        queue.finish(first); // preparation failed
        AvasPlaybackQueue.Request second = queue.enqueueAutomatic(lock, cycle);
        assertNotNull(second);
        queue.retainAutomaticProfiles(Collections.emptySet());
        assertEquals(0, queue.pendingCount());
        AvasPlaybackQueue.Request third = queue.enqueueAutomatic(lock, cycle);
        assertNotNull(third);
        assertSame(third, queue.take());
        queue.retainAutomaticProfiles(Collections.emptySet());
        assertTrue(third.cancelled.get());
        queue.finish(third);
        AvasPlaybackQueue.Request played = queue.enqueueAutomatic(lock, cycle);
        assertSame(played, queue.take());
        assertEquals(4, played.reservation.writeFirstWav(() -> 4, 2));
        played.cancelled.set(true);
        queue.finish(played);
        assertNull(queue.enqueueAutomatic(lock, cycle));
        assertNull(reloadOff().reserve("lock"));
    }

    @Test public void staleRequestsCannotCommitOrReleaseAReplacement() throws Exception {
        AvasLockCycle cycle = load();
        cycle.observe(0, true);
        cycle.parkedLock();
        AvasPlaybackQueue.Request old = queue.enqueueAutomatic(limited("unlock"), cycle);
        assertSame(old, queue.take());
        AvasLockCycle.Reservation lock = cycle.reserve("lock");
        cycle.observe(1, true);
        assertTrue(lock.cancelled.get());
        assertFalse(old.cancelled.get());
        cycle.observe(0, true);
        assertTrue(old.cancelled.get());
        cycle.parkedLock();
        AvasLockCycle.Reservation current = cycle.reserve("unlock");
        assertNotNull(current);
        assertEquals(0, old.reservation.writeFirstWav(() -> { throw new AssertionError(); }, 2));
        queue.finish(old);
        assertNull(cycle.reserve("unlock"));
        current.release("cancelled");
        use(cycle, "unlock");
    }

    @Test public void unrestrictedProfilesManualAndNotesDoNotConsumeSlots() throws Exception {
        AvasLockCycle cycle = load();
        cycle.observe(0, false);
        assertFalse(path().exists());
        for (String id : AvasConfig.PROFILE_IDS) {
            AvasConfig.Profile free = AvasConfig.empty().profile(id).withSettings(true, false, 15, "");
            for (int n = 0; n < 2; n++) {
                AvasPlaybackQueue.Request request = queue.enqueueAutomatic(free, cycle);
                assertNotNull(request);
                assertNull(request.reservation);
                queue.finish(queue.take());
            }
        }
        assertNull(queue.enqueueExterior("lock", true).reservation);
        queue.finish(queue.take());
        assertNull(queue.enqueueAudition("unlock", "test", "session").reservation);
        queue.finish(queue.take());
        assertFalse(path().exists());
        use(cycle, "lock");
        use(cycle, "unlock");
        assertNotNull(queue.enqueueAutomatic(limited("lock").withCycleLimit(false), cycle));
        assertNull(queue.enqueueAutomatic(limited("lock"), cycle));
    }

    @Test public void queueCloseReleasesWaitingRequestAndRejectionDoesNotReserve() {
        AvasLockCycle cycle = load();
        cycle.observe(0, true);
        assertNotNull(queue.enqueueAutomatic(limited("lock"), cycle));
        queue.close();
        assertNull(queue.enqueueAutomatic(limited("unlock"), cycle));
        use(cycle, "lock");
        use(cycle, "unlock");
    }

    @Test public void simultaneousPowerAndDeferredReplacementConsumeIndependently() {
        for (boolean defer : new boolean[]{false, true}) {
            AvasLockCycle cycle = load();
            Harness signals = new Harness(cycle, defer);
            assertTrue(signals.output.isEmpty());
            signals.power(0, 200);
            signals.lock(2, defer ? 5000 : 1200);
            assertEquals(Collections.singletonList("power_off"), signals.output);
            assertNull(reloadOff().reserve("lock"));
            assertEquals(defer, signals.replaced);
            signals.power(1, 6000);
            signals.lock(1, 6500);
            assertEquals(Arrays.asList("power_off", "power_on"), signals.output);
            assertNull(load().reserve("unlock"));
            signals.power(2, 7000);
            assertNull(cycle.reserve("unlock"));
            signals.power(0, 7100);
            assertNotNull(cycle.reserve("lock"));
            assertNull(cycle.reserve("unlock"));
        }
    }

    @Test public void priorityOnlyConsumesEnabledLimitedDirectionAndCancelsItsPendingRequest() {
        AvasLockCycle cycle = load();
        cycle.observe(0, true);
        cycle.powerPriority(limited("lock").withCycleLimit(false), true, "power_off");
        cycle.powerPriority(limited("lock"), false, "power_off");
        cycle.powerPriority(limited("unlock").withSettings(false, false, 15, ""), true, "power_on");
        AvasLockCycle.Reservation lock = cycle.reserve("lock");
        assertNotNull(lock);
        cycle.parkedLock();
        cycle.powerPriority(limited("lock"), true, "power_off");
        assertTrue(lock.cancelled.get());
        lock.release("cancelled");
        assertNull(cycle.reserve("lock"));
        use(cycle, "unlock");
    }

    @Test public void disablingALimitWithdrawsOnlyItsPendingPlayback() throws Exception {
        AvasLockCycle cycle = load();
        cycle.observe(0, true);
        AvasConfig limited = AvasConfig.empty().withProfile(limited("lock")).withProfile(limited("unlock"));
        cycle.parkedLock();
        AvasPlaybackQueue.Request waiting = queue.enqueueAutomatic(limited.profile("lock"), cycle);
        AvasPlaybackQueue.Request opening = queue.enqueueAutomatic(limited.profile("unlock"), cycle);
        assertSame(waiting, queue.take());
        cycle.configure(limited);
        assertFalse(waiting.cancelled.get());
        cycle.configure(limited.withProfile(limited.profile("lock").withCycleLimit(false)));
        assertTrue(waiting.cancelled.get());
        assertFalse(opening.cancelled.get());
        assertEquals(0, waiting.reservation.writeFirstWav(() -> { throw new AssertionError(); }, 2));
        queue.finish(waiting);
        assertSame(opening, queue.take());
        assertEquals(4, opening.reservation.writeFirstWav(() -> 4, 2));
        cycle.configure(limited.withProfile(limited.profile("unlock").withCycleLimit(false)));
        assertFalse(opening.cancelled.get());
        queue.finish(opening);
        cycle.configure(limited);
        assertNull(cycle.reserve("unlock"));
        use(cycle, "lock");
    }

    @Test public void onlyPositiveCompletePcmWritesCommitTheSlot() {
        AvasLockCycle cycle = load();
        cycle.observe(0, true);
        AvasLockCycle.Reservation first = cycle.reserve("lock");
        for (int result : new int[]{0, -6, 1}) {
            assertEquals(result, first.writeFirstWav(() -> result, 2));
            assertNotNull(reloadOff().reserve("lock"));
        }
        assertThrows(IllegalStateException.class, () -> first.writeFirstWav(
                () -> { throw new IllegalStateException("write failed"); }, 2));
        first.release("write_failed");
        use(cycle, "lock");
    }

    @Test public void consumptionIsDurableBeforeTheFirstWriteReturnsToThePlayer() {
        AvasLockCycle cycle = load();
        cycle.observe(0, true);
        AvasLockCycle.Reservation pending = cycle.reserve("lock");
        assertEquals(4, pending.writeFirstWav(() -> 4, 2));
        assertNull(reloadOff().reserve("lock")); // no finish, shutdown or telemetry task
    }

    @Test public void invalidPowerCancelsPendingLockWithoutRenewingEitherAllowance() {
        AvasLockCycle cycle = load();
        cycle.observe(0, true);
        cycle.parkedLock();
        use(cycle, "unlock");
        AvasLockCycle.Reservation pending = cycle.reserve("lock");
        cycle.observe(-1, true);
        assertTrue(pending.cancelled.get());
        assertEquals(0, pending.writeFirstWav(() -> { throw new AssertionError(); }, 2));
        assertNull(cycle.reserve("lock"));
        assertNull(load().reserve("lock")); // restored OFF alone is not a live OFF
        cycle.observe(0, true);
        assertNull(cycle.reserve("unlock"));
        use(cycle, "lock");
        cycle.observe(255, true);
        cycle.observe(0, true);
        assertNull(cycle.reserve("lock"));
    }

    @Test public void corruptStateWaitsForAConfirmedBoundaryInsteadOfReplaying() throws Exception {
        java.nio.file.Files.write(path().toPath(), new byte[]{1, 2});
        AvasLockCycle restored = reloadOff();
        assertNull(restored.reserve("lock"));
        assertNull(restored.reserve("unlock"));
        assertTrue(events.stream().anyMatch(e -> e.contains("operation, load") && e.contains("EOFException")));
        restored.observe(1, true);
        restored.observe(0, true);
        use(restored, "lock");
        assertNull(reloadOff().reserve("lock"));
    }

    @Test public void failedPersistenceKeepsInMemoryLimitAndReportsOriginalCause() {
        assertTrue(path().mkdir());
        AvasLockCycle cycle = load();
        cycle.observe(1, true);
        cycle.observe(0, true);
        use(cycle, "lock");
        assertTrue(events.stream().anyMatch(e -> e.contains("avas_cycle_storage_error")
                && e.contains("operation, save") && e.contains("Exception") && e.contains("at ")));
    }

    @Test public void exitUnlockDoesNotSpendReturnEvenAcrossReplacementAndDeferredOff() {
        AvasLockCycle cycle = load();
        Harness signals = new Harness(cycle, true);
        signals.lock(2, 100);
        signals.power(0, 200);
        signals.lock(1, 300);
        assertNull(queue.enqueueAutomatic(limited("unlock"), cycle));
        cycle.powerPriority(limited("unlock"), true, "power_on");
        assertNull(reloadOff().reserve("unlock"));
        signals.lock(2, 10000);
        assertTrue(signals.replaced);
        AvasLockCycle restored = reloadOff();
        AvasLockCycle.Reservation first = restored.reserve("unlock");
        assertNotNull(first);
        first.release("cancelled");
        use(restored, "unlock");
        assertNull(reloadOff().reserve("unlock"));
    }

    @Test public void cameraOnlyUsesPowerAndResumesWithASilentLockBaseline() {
        Harness signals = new Harness(load(), false);
        AvasTelemetryController.Listener retired = signals.listener;
        signals.controller.activate(true, false);
        assertTrue(signals.powerOnly);
        assertTrue(signals.ready);
        signals.power(0, 100);
        assertTrue(signals.controller.cameraPowerStateSnapshot().off);
        retired.onValue(AvasTelemetryController.POWER_DEVICE, AvasTelemetryController.POWER_FID, 1, 110);
        assertTrue(signals.controller.cameraPowerStateSnapshot().off);
        signals.controller.activate(false, true);
        assertFalse(signals.powerOnly);
        assertFalse(signals.controller.cameraPowerStateSnapshot().off);
        assertTrue(signals.output.isEmpty());
        signals.controller.deactivate();
        signals.controller.activate(true, false);
        assertTrue(signals.powerOnly);
    }

    private static final class Harness implements AvasTelemetryController.Transport,
            AvasTelemetryController.Sink, AvasTelemetryController.Executor {
        final AvasLockCycle cycle;
        final boolean defer;
        final List<String> output = new ArrayList<>();
        AvasTelemetryController.Listener listener;
        boolean replaced;
        boolean powerOnly, ready;
        final AvasTelemetryController controller;
        public void powerOnly(boolean enabled) { powerOnly = enabled; ready = false; }

        Harness(AvasLockCycle cycle, boolean defer) {
            this.cycle = cycle;
            this.defer = defer;
            controller = new AvasTelemetryController(() -> 0L, this, this, this, new AvasEventPolicy());
            controller.activate();
        }

        void power(int value, long now) {
            listener.onValue(AvasTelemetryController.POWER_DEVICE, AvasTelemetryController.POWER_FID, value, now);
        }
        void lock(int value, long now) {
            listener.onValue(AvasTelemetryController.LOCK_DEVICE, AvasTelemetryController.LOCK_FID, value, now);
        }
        public void execute(Runnable task) { task.run(); }
        public AvasTelemetryController.Cancellable schedule(Runnable task, long delay) { return () -> {}; }
        public AvasTelemetryController.Subscription subscribe(AvasTelemetryController.Listener callback) {
            listener = callback;
            return () -> {};
        }
        public AvasTelemetryController.Snapshot read() { return new AvasTelemetryController.Snapshot(1, powerOnly ? -1 : 1); }
        public boolean powerOnSuppressionEligible() { return true; }
        public boolean powerOffSuppressionEligible() { return !defer; }
        public boolean lockTriggeredPowerOff() { return defer; }
        public boolean powerOffPlaybackReady() { return true; }
        public void onRawPower(int power, boolean baseline) { cycle.observe(power, true); }
        public void onParkedLock() { cycle.parkedLock(); }
        public void onProfile(String id) { output.add(id); }
        public void onLockReplacedByPowerOff() {
            replaced = true;
            cycle.powerPriority(limited("lock"), true, "deferred_power_off");
        }
        public void onSuppressed(String id, String source, long delta) {
            cycle.powerPriority(limited(id), true, source);
        }
        public void log(String name, Object... fields) {
            if ("avas_telemetry_ready".equals(name)) ready = true;
        }
    }
}
