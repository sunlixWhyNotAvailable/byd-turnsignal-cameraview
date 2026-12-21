package com.byd.extend;

import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.getField;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class HelperUpdateWatchTest {
    private final List<Boolean> changes = new ArrayList<>();
    private final HelperUpdateWatch watch = new HelperUpdateWatch(new Handler(Looper.getMainLooper()),
            (required, operation) -> changes.add(required));

    private static void seconds(int n) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(n));
    }

    @Test public void stalledPingDoesNotBlockDeadlineOrAccumulateRequests() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        Binder owner = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                calls.incrementAndGet();
                entered.countDown();
                try { release.await(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return false;
            }
        };
        Thread worker = new Thread(() -> TurnSignalController.ping(owner));
        watch.watch(owner, "ping");
        worker.start();
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            seconds(29);
            assertTrue(changes.isEmpty());
            watch.watch(owner, "ping");
            seconds(31);
            assertEquals(List.of(true), changes);
            assertEquals(1, calls.get());
            watch.report();
            assertEquals(List.of(true, true), changes);
        } finally { release.countDown(); worker.join(3000); }
        watch.clear();
        assertEquals(List.of(true, true, false), changes);
    }

    @Test public void missingRegistrationReleasesRetirementEvenWithALiveBinder() throws Exception {
        Binder old = new Binder(), next = new Binder();
        watch.watch(old, "retire");
        assertTrue(watch.linkForShutdown(old, () -> watch.release(old)));
        watch.shutdownAccepted(old);
        assertTrue(watch.waitingForExit());
        seconds(29);
        assertTrue(old.isBinderAlive());
        assertNull(HelperLinks.find(HelperRegistration.GUARD));
        assertTrue(watch.ownerExited());
        assertFalse(watch.waitingForExit());
        watch.watch(next, "ping");
        assertFalse(watch.release(old));
        watch.shutdownAccepted(old);
        assertFalse(watch.waitingForExit());
        seconds(1);
        assertTrue(changes.isEmpty());
        seconds(29);
        assertEquals(List.of(true), changes);
        assertTrue(watch.release(next));
        assertEquals(List.of(true, false), changes);
    }

    @Test public void fallbackRequiresSameProcessAndStartTimeTwice() {
        watch.pending("88:210");
        seconds(31);
        watch.pending("88:211");
        assertTrue(changes.isEmpty());
        seconds(30);
        watch.pending("88:211");
        watch.pending("88:211");
        watch.clear();
        assertEquals(List.of(true, false), changes);
    }

    @Test public void unregisteredRetiringOwnerDoesNotDemandRestartAtDeadline() throws Exception {
        Binder old = new Binder();
        watch.watch(old, "retire");
        assertTrue(watch.linkForShutdown(old, () -> watch.release(old)));
        watch.shutdownAccepted(old);
        seconds(30);
        assertTrue(changes.isEmpty());
        assertTrue(watch.ownerExited());
        assertFalse(watch.waitingForExit());
    }

    @Test public void serviceQueueRejected() throws Exception { shutdown(true, false); }
    @Test public void guardQueueRejected() throws Exception { shutdown(false, true); }
    @Test public void bothQueuesRejected() throws Exception { shutdown(true, true); }

    @Test public void repeatedStopWaitsForRetiringSteeringWorker() throws Exception {
        ReverseSteeringRuntime steering = new ReverseSteeringRuntime(RuntimeEnvironment.getApplication(),
                new Handler(Looper.getMainLooper()), (kind, fields) -> {});
        CountDownLatch release = new CountDownLatch(1);
        steering.start();
        Handler worker = getField(steering, "worker");
        Thread retiring;
        try {
            assertTrue(worker.post(() -> {
                try { release.await(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }));
            retiring = steering.stop();
            assertNotNull(retiring);
            assertSame(retiring, steering.stop());
        } finally { release.countDown(); }
        retiring.join(3000);
        assertFalse(retiring.isAlive());
    }

    private static void shutdown(boolean closeService, boolean closeGuard) throws Exception {
        HandlerThread service = new HandlerThread("test-service");
        service.start();
        CountDownLatch release = new CountDownLatch(1), exit = new CountDownLatch(1);
        AtomicInteger exits = new AtomicInteger();
        TurnSignalShellMain.ShellBinder shell = new TurnSignalShellMain.ShellBinder(
                RuntimeEnvironment.getApplication(), new Handler(service.getLooper()), Process.myUid(),
                BuildConfig.VERSION_CODE, () -> { exits.incrementAndGet(); exit.countDown(); });
        HandlerThread guard = getField(shell, "guardThread");
        TpmsHost tpms = getField(shell, "tpms");
        ExecutorService worker = getField(tpms, "worker");
        MusicVisualizerRuntime music = getField(shell, "musicRuntime");
        MusicMetadataRuntime metadata = getField(music, "metadataRuntime");
        ExecutorService writer = getField(metadata, "writerExecutor");
        CountDownLatch finishWrite = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(2);
            writer.execute(() -> {
                entered.countDown();
                try { finishWrite.await(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            });
            worker.execute(() -> {
                entered.countDown();
                try { release.await(); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            Parcel check = Parcel.obtain(), response = Parcel.obtain();
            try {
                check.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
                check.writeString(java.util.UUID.randomUUID().toString());
                assertTrue(shell.transact(TurnSignalShellProtocol.TX_TPMS_CHECK_VEHICLE, check, response, 0));
                response.readException();
            } finally { check.recycle(); response.recycle(); }
            assertTrue(TpmsClient.busy(shell));
            if (closeService) { service.quit(); service.join(2000); }
            if (closeGuard) { guard.quit(); guard.join(2000); }
            for (int i = 0; i < 2; i++) {
                Parcel data = Parcel.obtain(), reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(TurnSignalShellProtocol.DESCRIPTOR);
                    assertTrue(shell.transact(TurnSignalShellProtocol.TX_SHUTDOWN, data, reply, 0));
                    reply.readException();
                } finally { data.recycle(); reply.recycle(); }
            }
            guard.join(3000);
            assertFalse(guard.isAlive());
            assertTrue(worker.isShutdown());
            assertEquals(0, exits.get());
            release.countDown();
            assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS));
            // A pre-closed guard cannot signal that asynchronous music shutdown has started.
            if (closeGuard) {
                for (int i = 0; i < 300 && !writer.isShutdown(); i++) Thread.sleep(10);
            }
            assertTrue(writer.isShutdown());
            assertEquals(0, exits.get());
            finishWrite.countDown();
            assertTrue(exit.await(5, TimeUnit.SECONDS));
            assertTrue(writer.isTerminated());
            assertEquals(1, exits.get());
            assertTrue((boolean) getField(music, "terminalStopped"));
            assertTrue(((ExecutorService) getField(music, "accWorker")).isTerminated());
            assertTrue((boolean) getField(metadata, "terminalStop"));
            assertEquals(1L, (long) getField(getField(shell, "rescueButtons"), "generation"));
            if (closeGuard) {
                Object telemetry = getField(getField(shell, "runtime"), "telemetryController");
                assertEquals(1L, (long) getField(telemetry, "generation"));
            }
        } finally {
            release.countDown();
            finishWrite.countDown();
            shell.stop();
            service.quit();
            service.join(2000);
        }
    }
}
