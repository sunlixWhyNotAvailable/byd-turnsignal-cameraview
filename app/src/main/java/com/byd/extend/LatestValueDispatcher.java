package com.byd.extend;

import java.util.concurrent.Executor;
import java.util.function.BiConsumer;

/** One replaceable value and one drain; control events always get a turn between values. */
final class LatestValueDispatcher<T> {
    private final Executor executor;
    private final BiConsumer<T, Long> consume;
    private final BiConsumer<T, Boolean> discarded;
    private T pending;
    private boolean scheduled;
    private volatile long generation;
    private long replaced;

    LatestValueDispatcher(Executor executor, BiConsumer<T, Long> consume) {
        this(executor, consume, null);
    }

    LatestValueDispatcher(Executor executor, BiConsumer<T, Long> consume, BiConsumer<T, Boolean> discarded) {
        this.executor = executor;
        this.consume = consume;
        this.discarded = discarded;
    }

    synchronized void offer(T value) {
        if (value == null) throw new IllegalArgumentException("value required");
        if (pending != null) {
            replaced++;
            if (discarded != null) discarded.accept(pending, true);
        }
        pending = value;
        if (!scheduled) {
            scheduled = true;
            schedule();
        }
    }

    // A callback may still be copying its input when clear() retires its generation.
    long ticket() { return generation; }
    synchronized boolean offerIfCurrent(long ticket, T value) {
        if (ticket != generation) return false;
        offer(value);
        return true;
    }

    synchronized void clear() {
        if (pending != null && discarded != null) discarded.accept(pending, false);
        pending = null;
        generation++;
    }
    synchronized boolean current(long token) { return generation == token; }
    synchronized long replaced() { return replaced; }

    synchronized void control(Runnable action) {
        clear();
        executor.execute(action);
    }

    private void schedule() {
        long ticket = generation;
        executor.execute(() -> drain(ticket));
    }

    private void drain(long ticket) {
        T value;
        long token;
        synchronized (this) {
            token = generation;
            value = ticket == token ? pending : null;
            if (ticket == token) pending = null;
        }
        try { if (value != null) consume.accept(value, token); }
        finally {
            synchronized (this) {
                if (pending == null) scheduled = false;
                else schedule();
            }
        }
    }
}
