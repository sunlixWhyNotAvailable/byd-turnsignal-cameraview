package com.byd.extend;

import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SystemClock;

import java.util.function.BiConsumer;

/** Never queue a second synchronous transaction behind a hung retirement. */
final class HelperUpdateWatch {
    private final Handler handler;
    private final BiConsumer<Boolean, String> status;
    private IBinder owner;
    private IBinder.DeathRecipient death;
    private Runnable deadline;
    private boolean retiring, required;
    private String process;
    private long since;

    HelperUpdateWatch(Handler handler, BiConsumer<Boolean, String> status) {
        this.handler = handler;
        this.status = status;
    }

    synchronized void watch(IBinder candidate, String operation) {
        if (candidate == null || candidate == owner) return;
        clear();
        owner = candidate;
        deadline = () -> recheck(candidate, operation);
        handler.postDelayed(deadline, 30_000);
    }

    private static IBinder registeredGuard() throws Exception {
        IBinder registered = HelperLinks.system(HelperRegistration.GUARD);
        return registered != null ? registered : HelperBroker.current(HelperRegistration.GUARD, false);
    }

    private void recheck(IBinder candidate, String operation) {
        if (!candidate.isBinderAlive()) return;
        IBinder registered;
        try {
            registered = registeredGuard();
        } catch (Exception failure) {
            operation += " registration_lookup: " + HelperStartupDiagnostics.describe(failure);
            registered = candidate;
        }
        synchronized (this) {
            if (owner != candidate || !candidate.isBinderAlive()) return;
            // The worker reconciles a missing retiring owner on its next health check.
            if (retiring && registered != candidate) return;
            if (registered != null && registered != candidate) clear();
            else publish(true, operation);
        }
    }

    // Incompatible helpers never reach installHelper(), so they have no regular death recipient.
    synchronized boolean linkForShutdown(IBinder candidate, IBinder.DeathRecipient recipient)
            throws RemoteException {
        if (owner != candidate) return false;
        candidate.linkToDeath(recipient, 0);
        death = recipient;
        return true;
    }

    synchronized void shutdownAccepted(IBinder candidate) {
        if (owner == candidate) retiring = true;
    }

    synchronized boolean waitingForExit() {
        return retiring && owner.isBinderAlive();
    }

    synchronized boolean release(IBinder candidate) {
        if (owner != candidate || candidate == null) return false;
        clear();
        return true;
    }

    // ServiceManager and the DiLink fallback can forget a helper before its death notification.
    // Never transact with a retiring helper. The launch command still checks the process itself.
    boolean ownerExited() throws Exception {
        IBinder candidate;
        synchronized (this) {
            candidate = owner;
            if (candidate == null) return false;
            if (!candidate.isBinderAlive()) return release(candidate);
            if (!retiring) return false;
        }
        return registeredGuard() != candidate && release(candidate);
    }

    // No Binder on the fallback registration path. Compare two actual shell observations.
    synchronized void pending(String identity) {
        if (identity == null || owner != null) return;
        if (!identity.equals(process)) {
            clear();
            process = identity;
            since = SystemClock.elapsedRealtime();
        } else if (SystemClock.elapsedRealtime() - since >= 30_000) {
            publish(true, "previous_process");
        }
    }

    synchronized void clear() {
        if (deadline != null) handler.removeCallbacks(deadline);
        if (death != null && owner.isBinderAlive()) {
            try {
                owner.unlinkToDeath(death, 0);
            } catch (java.util.NoSuchElementException removed) {
                android.util.Log.w("HelperUpdateWatch", "Retirement recipient already removed", removed);
            }
        }
        death = null;
        deadline = null;
        owner = null;
        process = null;
        retiring = false;
        publish(false, "resolved");
    }

    synchronized void report() {
        status.accept(required, "status");
    }

    private void publish(boolean enabled, String operation) {
        if (enabled == required) return;
        required = enabled;
        status.accept(enabled, operation);
    }
}
