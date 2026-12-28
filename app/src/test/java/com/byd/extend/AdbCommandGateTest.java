package com.byd.extend;

import static org.junit.Assert.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/** Process-local gate and foreground session ownership. */
public final class AdbCommandGateTest {
    @Test public void firstRegistrationKeepsItsOwnerUntilThePermissionPassFinishes() throws Exception {
        AdbAuthorizationSession session = new AdbAuthorizationSession();
        CountDownLatch accepted = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        session.addListener(() -> {
            if (session.pendingFirstOpen() != null) finished.countDown();
        });
        AdbAuthorizationSession.Submission first = session.requestForeground(
                LocalAdbClient.PromptMode.AUTO_ONCE, true, null, (id, mode, token) -> {
                    accepted.await(3, TimeUnit.SECONDS);
                    return LocalAdbClient.Result.ok("", 0, "key", true);
                });
        assertTrue(session.registeringFirstKey());
        assertNull(session.beginRecovery());
        accepted.countDown();
        assertTrue(finished.await(3, TimeUnit.SECONDS));
        assertFalse(session.pending());
        assertNull(session.reuseAuthorizedTransport());
        AdbAuthorizationSession.Submission duplicate = session.requestForeground(
                LocalAdbClient.PromptMode.AUTO_ONCE, false, null, (id, mode, token) -> {
                    throw new AssertionError("duplicate automatic request");
                });
        assertEquals(AdbAuthorizationSession.Disposition.COALESCED, duplicate.disposition);
        assertSame(session.pendingFirstOpen(), duplicate.snapshot);
        session.finishForegroundPermissions(first.snapshot.requestId + 1);
        assertTrue(session.foregroundPermissionsPending());
        session.finishForegroundPermissions(first.snapshot.requestId);
        assertNull(session.pendingFirstOpen());
        assertFalse(session.foregroundPermissionsPending());
    }

    @Test public void coldStartCannotSkipAuthorizationOrCancelQueuedWorkByCheckingForProof() throws Exception {
        AdbAuthorizationSession authorization = new AdbAuthorizationSession();
        try (AdbCommandGate.Ticket command = new AdbCommandGate().enter(authorization)) {
            assertNull(authorization.reuseAuthorizedTransport());
            assertNull(authorization.foregroundSnapshot());
            assertFalse(command.cancelled());
        }
    }

    @Test public void aSpentAutomaticPromptStillAllowsManualAuthorizationForTheSameKey() throws Exception {
        AdbAuthorizationSession session = new AdbAuthorizationSession();
        try (AdbAuthorizationSession.PromptReservation prompt = session.reservePrompt("key", false)) {
            assertTrue(prompt.markWriteStarted());
        }
        assertNull(session.reservePrompt("key", false));
        CountDownLatch finished = new CountDownLatch(1);
        session.addListener(() -> {
            if (session.foregroundPermissionsPending()) finished.countDown();
        });
        AdbAuthorizationSession.Submission manual = session.requestForeground(
                LocalAdbClient.PromptMode.FORCE, false, null, (id, mode, token) -> {
                    try (AdbAuthorizationSession.PromptReservation prompt = session.reservePrompt("key", true)) {
                        assertNotNull(prompt);
                        return LocalAdbClient.Result.ok("", 0, "key", false);
                    }
                });
        assertTrue(finished.await(3, TimeUnit.SECONDS));
        assertFalse(session.isFirstOpen(manual.snapshot.requestId));
        assertNull(session.pendingFirstOpen());
        session.finishForegroundPermissions(manual.snapshot.requestId);
        assertFalse(session.foregroundPermissionsPending());
    }

    @Test public void serializesWaiterAndAdmitsItAfterTheOwnerFinishes() throws Exception {
        AdbAuthorizationSession authorization = new AdbAuthorizationSession();
        AdbCommandGate gate = new AdbCommandGate();
        CountDownLatch entered = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread waiter;
        try (AdbCommandGate.Ticket first = gate.enter(authorization)) {
            waiter = startWaiter(gate, authorization, entered, error);
            awaitBlocked(waiter);
            assertEquals(1L, entered.getCount());
        }
        waiter.join(2000);
        assertFalse(waiter.isAlive());
        assertNull(error.get());
        assertEquals(0L, entered.getCount());
    }

    @Test public void queuedCommandRemainsSupersededEvenAfterForegroundHasFinished() throws Exception {
        AdbAuthorizationSession authorization = new AdbAuthorizationSession();
        AdbCommandGate gate = new AdbCommandGate();
        CountDownLatch entered = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread waiter;
        try (AdbCommandGate.Ticket first = gate.enter(authorization)) {
            waiter = startWaiter(gate, authorization, entered, error);
            awaitBlocked(waiter);
            try (AdbAuthorizationSession.Attempt foreground = authorization.begin()) {
                assertTrue(first.cancelled());
                assertThrows(LocalAdbClient.AuthorizationSupersededException.class,
                        () -> gate.enter(authorization));
            }
        }
        waiter.join(2000);
        assertFalse(waiter.isAlive());
        assertTrue(error.get() instanceof LocalAdbClient.AuthorizationSupersededException);
        assertEquals(1L, entered.getCount());
        try (AdbCommandGate.Ticket next = gate.enter(authorization)) { assertFalse(next.cancelled()); }
    }

    @Test public void interruptedWaiterDoesNotReleaseAnotherCommandsOwnership() throws Exception {
        AdbAuthorizationSession authorization = new AdbAuthorizationSession();
        AdbCommandGate gate = new AdbCommandGate();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread waiter;
        try (AdbCommandGate.Ticket first = gate.enter(authorization)) {
            waiter = startWaiter(gate, authorization, new CountDownLatch(1), error);
            awaitBlocked(waiter);
            waiter.interrupt();
            waiter.join(2000);
            assertFalse(waiter.isAlive());
            assertTrue(error.get() instanceof InterruptedException);
            assertFalse(first.cancelled());
        }
        try (AdbCommandGate.Ticket next = gate.enter(authorization)) { assertFalse(next.cancelled()); }
    }

    private static Thread startWaiter(AdbCommandGate gate, AdbAuthorizationSession authorization,
            CountDownLatch entered, AtomicReference<Throwable> error) {
        Thread thread = new Thread(() -> {
            try (AdbCommandGate.Ticket ticket = gate.enter(authorization)) { entered.countDown(); }
            catch (Throwable failure) { error.set(failure); }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void awaitBlocked(Thread thread) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (thread.getState() != Thread.State.WAITING && thread.isAlive() && System.nanoTime() < end)
            Thread.sleep(1);
        assertEquals(Thread.State.WAITING, thread.getState());
    }
}
