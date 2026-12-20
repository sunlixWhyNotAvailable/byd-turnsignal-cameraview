package com.byd.extend;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/** In-flight work belongs to one network session and runs on the original caller thread. */
final class Apn3Work<T> {
    interface Job<T> { T run(BooleanSupplier needed) throws Exception; }
    private static final class Flight<T> {
        final CopyOnWriteArrayList<BooleanSupplier> callers = new CopyOnWriteArrayList<>();
        final CompletableFuture<T> result = new CompletableFuture<>();
        boolean needed() {
            for (BooleanSupplier caller : callers) if (caller.getAsBoolean()) return true;
            return false;
        }
    }
    private final Map<String, Flight<T>> flights = new HashMap<>();

    static void check(BooleanSupplier needed) throws IOException {
        if (!needed.getAsBoolean()) throw new IOException("Network request cancelled or session retired");
    }

    T join(String key, BooleanSupplier caller, Job<T> job) throws Exception {
        return join(key, caller, caller, job);
    }

    // A blocking system lookup can outlive its first caller. Followers still cancel independently.
    T join(String key, BooleanSupplier caller, BooleanSupplier lifetime, Job<T> job) throws Exception {
        check(caller);
        Flight<T> flight;
        boolean leader;
        synchronized (flights) {
            Flight<T> existing = flights.get(key);
            leader = existing == null || !existing.needed();
            flight = leader ? new Flight<>() : existing;
            flight.callers.add(lifetime);
            if (leader) flights.put(key, flight);
        }
        long joinedAt = System.nanoTime();
        try {
            if (leader) {
                try {
                    check(flight::needed);
                    flight.result.complete(job.run(flight::needed));
                } catch (Throwable error) {
                    flight.result.completeExceptionally(error);
                } finally {
                    synchronized (flights) { flights.remove(key, flight); }
                }
            }
            while (true) {
                try {
                    T value = flight.result.get(50, TimeUnit.MILLISECONDS);
                    check(caller);
                    return value;
                } catch (TimeoutException waiting) {
                    check(caller);
                } catch (ExecutionException failed) {
                    Throwable cause = failed.getCause();
                    if (cause instanceof Exception) throw (Exception) cause;
                    if (cause instanceof Error) throw (Error) cause;
                    throw failed;
                }
            }
        } finally {
            flight.callers.remove(lifetime);
            Apn3Timing timing = Apn3Timing.current();
            if (!leader && timing != null) timing.sharedWait += System.nanoTime() - joinedAt;
        }
    }

    /** Promote a shared destination if signaling joins a queued native request. */
    static final class Queue {
        private static final class Ticket {
            final String host;
            Ticket(String host) { this.host = host; }
        }
        private final ArrayDeque<Ticket> urgent = new ArrayDeque<>(), normal = new ArrayDeque<>();
        private boolean busy;
        synchronized void promote(String host) {
            for (Ticket ticket : normal) {
                if (!ticket.host.equals(host)) continue;
                normal.remove(ticket);
                urgent.addLast(ticket);
                notifyAll();
                return;
            }
        }
        void write(String host, boolean priority, BooleanSupplier needed, Job<Void> job) throws Exception {
            long start = System.nanoTime();
            Ticket ticket = new Ticket(host);
            synchronized (this) {
                (priority ? urgent : normal).addLast(ticket);
                try {
                    while (busy || (urgent.isEmpty() ? normal : urgent).getFirst() != ticket) {
                        check(needed);
                        wait(50);
                    }
                    check(needed);
                    busy = true;
                } finally {
                    if (!urgent.remove(ticket)) normal.remove(ticket);
                    notifyAll();
                    Apn3Timing timing = Apn3Timing.current();
                    if (timing != null) timing.queue += System.nanoTime() - start;
                }
            }
            try { job.run(needed); }
            finally {
                synchronized (this) {
                    busy = false;
                    notifyAll();
                }
            }
        }
    }
}
