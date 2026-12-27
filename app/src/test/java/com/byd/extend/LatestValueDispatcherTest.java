package com.byd.extend;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import static org.junit.Assert.*;

public class LatestValueDispatcherTest {
    @Test public void adasDiagnosticsSeparateReplacementFromControlAndPause() {
        Deque<Runnable> tasks=new ArrayDeque<>();
        DistanceAdasTraffic traffic=new DistanceAdasTraffic(9);
        LatestValueDispatcher<DistanceAdasTraffic> queue=new LatestValueDispatcher<>(tasks::addLast,
                (stats,token)->stats.count(DistanceAdasTraffic.Counter.PROCESSED),DistanceAdasTraffic::discarded);
        for(int i=0;i<2;i++) {
            traffic.received(DistanceAdasSource.Demand.LIVE);
            queue.offer(traffic);
        }
        queue.control(()->{});
        traffic.received(DistanceAdasSource.Demand.PAUSED);
        traffic.count(DistanceAdasTraffic.Counter.DROP_PAUSED);
        traffic.received(DistanceAdasSource.Demand.LIVE);
        queue.offer(traffic);
        while(!tasks.isEmpty()) tasks.removeFirst().run();
        Object[] values=traffic.snapshot(3,DistanceAdasSource.Demand.LIVE,"ready",true,"stop");
        Map<Object,Object> fields=new HashMap<>();
        for(int i=0;i<values.length;i+=2) fields.put(values[i],values[i+1]);
        assertEquals(4L,fields.get("received"));
        assertEquals(3L,fields.get("live"));
        assertEquals(1L,fields.get("paused"));
        assertEquals(1L,fields.get("drop_paused"));
        assertEquals(1L,fields.get("drop_replaced"));
        assertEquals(1L,fields.get("drop_cleared"));
        assertEquals(1L,fields.get("processed"));
        assertEquals(0L,fields.get("in_flight"));
    }

    @Test public void stopAccountsForCallbackStillCopyingBeforeGenerationChange() {
        DistanceAdasTraffic stats=new DistanceAdasTraffic(1);
        LatestValueDispatcher<String> queue=new LatestValueDispatcher<>(task->fail("late enqueue"),(v,t)->fail());
        long ticket=queue.ticket();
        stats.received(DistanceAdasSource.Demand.LIVE);
        queue.clear();
        Object[] stop=stats.snapshot(1,DistanceAdasSource.Demand.OFF,"waiting_first_packet",true,"stop");
        assertFalse(queue.offerIfCurrent(ticket,"late callback"));
        stats.count(DistanceAdasTraffic.Counter.DROP_GENERATION);
        List<Object> fields=Arrays.asList(stop);
        assertEquals(1L,fields.get(fields.indexOf("received")+1));
        assertEquals(1L,fields.get(fields.indexOf("in_flight")+1));
        assertEquals(0L,fields.get(fields.indexOf("drop_generation")+1));
    }

    @Test public void callbackCopyStartedBeforePauseCannotReplaceFirstResumedPacket() {
        Deque<Runnable> tasks = new ArrayDeque<>();
        List<String> delivered = new ArrayList<>();
        LatestValueDispatcher<String> queue = new LatestValueDispatcher<>(tasks::addLast,
                (value, token) -> delivered.add(value));
        long beforePause = queue.ticket();
        assertTrue(queue.offerIfCurrent(beforePause, "pending"));
        queue.clear();
        long paused = queue.ticket();
        queue.control(() -> delivered.add("service"));
        queue.clear();
        assertTrue(queue.offerIfCurrent(queue.ticket(), "resumed"));
        assertFalse(queue.offerIfCurrent(beforePause, "late old callback"));
        assertFalse(queue.offerIfCurrent(paused, "late paused callback"));
        while (!tasks.isEmpty()) tasks.removeFirst().run();
        assertEquals(Arrays.asList("service","resumed"), delivered);
    }

    @Test public void blockedRealExecutorKeepsOnlyLatestAndYieldsToControl() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch blocked = new CountDownLatch(1), release = new CountDownLatch(1), delivered = new CountDownLatch(1);
        List<Double> received = new CopyOnWriteArrayList<>();
        try {
            executor.execute(() -> { blocked.countDown(); await(release); });
            assertTrue(blocked.await(3,TimeUnit.SECONDS));
            LatestValueDispatcher<AdasDistanceModel.Obstacle> queue = new LatestValueDispatcher<>(executor,(box,token) -> {
                received.add(AdasDistanceModel.distances(Collections.singletonList(box))[4]);
                delivered.countDown();
            });
            for(int i=0;i<100;i++) queue.offer(new AdasDistanceModel.Obstacle(-120.25-i,-.75,10,10,0));
            assertEquals(99,queue.replaced());
            release.countDown();
            assertTrue(delivered.await(3,TimeUnit.SECONDS));
            assertEquals(Collections.singletonList(129.0),received);
        } finally { release.countDown(); executor.shutdownNow(); assertTrue(executor.awaitTermination(3,TimeUnit.SECONDS)); }
    }

    @Test public void controlInvalidatesInFlightAndPendingThenRunsBeforeNewData() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch decoding = new CountDownLatch(1), release = new CountDownLatch(1), delivered = new CountDownLatch(1);
        List<String> output = new CopyOnWriteArrayList<>();
        AtomicReference<LatestValueDispatcher<String>> reference = new AtomicReference<>();
        try {
            LatestValueDispatcher<String> queue = new LatestValueDispatcher<>(executor,(value,token) -> {
                if(value.equals("old")) { decoding.countDown(); await(release); }
                if(reference.get().current(token)) { output.add(value); delivered.countDown(); }
            });
            reference.set(queue);
            queue.offer("old"); assertTrue(decoding.await(3,TimeUnit.SECONDS));
            queue.offer("pending-old");
            queue.control(() -> output.add("disconnected"));
            queue.offer("new"); release.countDown();
            assertTrue(delivered.await(3,TimeUnit.SECONDS));
            assertEquals(Arrays.asList("disconnected","new"),output);
        } finally { release.countDown(); executor.shutdownNow(); assertTrue(executor.awaitTermination(3,TimeUnit.SECONDS)); }
    }

    @Test public void queuedOldDrainCannotOvertakeControlWithNewData() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch release = new CountDownLatch(1), delivered = new CountDownLatch(1);
        List<String> output = new CopyOnWriteArrayList<>();
        try {
            executor.execute(() -> await(release));
            LatestValueDispatcher<String> queue = new LatestValueDispatcher<>(executor,(value,token) -> {
                output.add(value); delivered.countDown();
            });
            queue.offer("old"); queue.control(() -> output.add("stop")); queue.offer("new");
            release.countDown(); assertTrue(delivered.await(3,TimeUnit.SECONDS));
            assertEquals(Arrays.asList("stop","new"),output);
        } finally { release.countDown(); executor.shutdownNow(); assertTrue(executor.awaitTermination(3,TimeUnit.SECONDS)); }
    }
    private static void await(CountDownLatch latch) {
        try { if(!latch.await(3,TimeUnit.SECONDS)) throw new AssertionError("test executor did not unblock"); }
        catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
}
