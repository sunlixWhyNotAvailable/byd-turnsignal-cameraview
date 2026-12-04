package com.byd.extend;

import java.util.concurrent.locks.ReentrantLock;

/** Serialize short commands, admitting waiters before RSA can supersede their work. */
final class AdbCommandGate {
    private final ReentrantLock lock = new ReentrantLock(true);

    Ticket enter(AdbAuthorizationSession authorization)
            throws InterruptedException, LocalAdbClient.AuthorizationSupersededException {
        AdbAuthorizationSession.RecoveryOperation admission = authorization.beginRecovery();
        if (admission == null) throw new LocalAdbClient.AuthorizationSupersededException();
        boolean acquired = false;
        try {
            lock.lockInterruptibly();
            acquired = true;
            if (admission.cancelled()) throw new LocalAdbClient.AuthorizationSupersededException();
            return new Ticket(admission);
        } catch (InterruptedException | RuntimeException | Error | LocalAdbClient.AuthorizationSupersededException error) {
            if (acquired) lock.unlock();
            admission.close();
            throw error;
        }
    }

    void exclusively(Runnable cleanup) {
        lock.lock();
        try { cleanup.run(); } finally { lock.unlock(); }
    }

    final class Ticket implements AutoCloseable {
        private final AdbAuthorizationSession.RecoveryOperation admission;
        private Ticket(AdbAuthorizationSession.RecoveryOperation admission) { this.admission = admission; }
        boolean cancelled() { return admission.cancelled(); }
        @Override public void close() {
            lock.unlock();
            admission.close();
        }
    }
}
