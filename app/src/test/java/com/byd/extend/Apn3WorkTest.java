package com.byd.extend;

import org.junit.After;
import org.junit.Test;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

public class Apn3WorkTest {
    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    @After public void stop() { pool.shutdownNow(); }

    @Test public void cancelledAttemptCannotConsumeOrAbortAnothersLookup() throws Exception {
        Apn3Work<String> work = new Apn3Work<>();
        CountDownLatch started = new CountDownLatch(1), joined = new CountDownLatch(1);
        AtomicBoolean current = new AtomicBoolean(true);
        AtomicInteger checks = new AtomicInteger();
        Future<String> first = pool.submit(() -> work.join("wss", current::get, needed -> {
            started.countDown();
            assertTrue(joined.await(3, TimeUnit.SECONDS));
            current.set(false);
            assertTrue(needed.getAsBoolean());
            return "shared";
        }));
        assertTrue(started.await(3, TimeUnit.SECONDS));
        Future<String> second = pool.submit(() -> work.join("wss", () -> {
            if (checks.incrementAndGet() >= 2) joined.countDown();
            return true;
        }, needed -> { throw new AssertionError("duplicate lookup"); }));
        assertEquals("shared", second.get(4, TimeUnit.SECONDS));
        assertTrue(assertThrows(ExecutionException.class, first::get).getCause() instanceof IOException);
        assertEquals("new", work.join("wss", () -> true, needed -> "new"));
        assertThrows(IOException.class, () -> work.join("wss", () -> false,
                needed -> { throw new AssertionError("expired lookup"); }));
    }

    @Test public void signalingJumpsQueuedBulkWorkButNeverInterruptsCurrentWrite() throws Exception {
        Apn3Work.Queue queue = new Apn3Work.Queue();
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch started = new CountDownLatch(1), waiters = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean retired = new AtomicBoolean();
        Future<Void> running = pool.submit(() -> {
            queue.write("first", false, () -> true, demand -> {
                started.countDown();
                assertTrue(release.await(4, TimeUnit.SECONDS));
                order.add("first");
                return null;
            });
            return null;
        });
        assertTrue(started.await(3, TimeUnit.SECONDS));
        List<Future<Void>> pending = new ArrayList<>();
        for (String host : Arrays.asList("native", "expired", "vdo")) {
            AtomicBoolean queued = new AtomicBoolean();
            pending.add(pool.submit(() -> {
                queue.write(host, host.equals("vdo"), () -> {
                    if (queued.compareAndSet(false, true)) waiters.countDown();
                    return !host.equals("expired") || !retired.get();
                }, demand -> { order.add(host); return null; });
                return null;
            }));
        }
        assertTrue(waiters.await(3, TimeUnit.SECONDS));
        retired.set(true);
        release.countDown();
        running.get(3, TimeUnit.SECONDS);
        pending.get(0).get(3, TimeUnit.SECONDS);
        assertTrue(assertThrows(ExecutionException.class, pending.get(1)::get).getCause() instanceof IOException);
        pending.get(2).get(3, TimeUnit.SECONDS);
        assertEquals(Arrays.asList("first", "vdo", "native"), order);
    }
}
