package com.byd.extend;

import android.os.Handler;
import android.os.IBinder;
import android.os.SystemClock;

import java.util.function.BiConsumer;

/** Never queue a second synchronous transaction behind a hung retirement. */
final class HelperUpdateWatch {
    private final Handler handler;
    private final BiConsumer<Boolean, String> status;
    private IBinder owner;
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

    private void recheck(IBinder candidate, String operation) {
        if (!candidate.isBinderAlive()) return;
        IBinder registered;
        try {
            registered = HelperLinks.system(HelperRegistration.GUARD);
            if (registered == null) registered = HelperBroker.current(HelperRegistration.GUARD, false);
        } catch (Exception failure) {
            operation += " registration_lookup: " + HelperStartupDiagnostics.describe(failure);
            registered = null;
        }
        synchronized (this) {
            if (owner != candidate || !candidate.isBinderAlive()) return;
            if (registered != null && registered != candidate) clear();
            else publish(true, operation);
        }
    }

    synchronized void shutdownAccepted(IBinder candidate) {
        if (owner == candidate) retiring = true;
    }

    synchronized boolean waitingForExit() {
        return retiring && owner.isBinderAlive();
    }

    synchronized boolean ownerExited() {
        if (owner == null || owner.isBinderAlive()) return false;
        clear();
        return true;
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
