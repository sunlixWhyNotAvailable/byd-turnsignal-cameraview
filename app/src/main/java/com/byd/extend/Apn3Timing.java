package com.byd.extend;

import java.util.concurrent.TimeUnit;

/** Per-caller timing, including nested registry transactions. No process-wide counters. */
final class Apn3Timing implements AutoCloseable {
    private static final ThreadLocal<Apn3Timing> local = new ThreadLocal<>();
    private final Apn3Timing parent = local.get();
    final long start = System.nanoTime();
    long queue, sharedWait, lockWait, held, longestHold, command, binder, save, udp, addresses;
    int cacheHits;

    Apn3Timing() { local.set(this); }
    static Apn3Timing current() { return local.get(); }
    static long ms(long nanos) { return TimeUnit.NANOSECONDS.toMillis(nanos); }
    void unlock(long acquired) {
        long duration = System.nanoTime() - acquired;
        held += duration;
        longestHold = Math.max(longestHold, duration);
    }
    String summary() {
        return "total_ms=" + ms(System.nanoTime() - start) + " queue_ms=" + ms(queue)
                + " shared_wait_ms=" + ms(sharedWait) + " registry_wait_ms=" + ms(lockWait) + " registry_held_ms=" + ms(held)
                + " max_hold_ms=" + ms(longestHold) + " ip_ms=" + ms(command)
                + " binder_ms=" + ms(binder) + " save_ms=" + ms(save)
                + " udp_ms=" + ms(udp) + " addresses_ms=" + ms(addresses) + " cache_hits=" + cacheHits;
    }
    @Override public void close() {
        if (parent == null) local.remove();
        else local.set(parent);
    }
}
