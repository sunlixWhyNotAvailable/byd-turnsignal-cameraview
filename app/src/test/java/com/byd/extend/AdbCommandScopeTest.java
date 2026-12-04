package com.byd.extend;

import static org.junit.Assert.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/** Actual cancellation registration and socket close, without an adbd or prepared ADB replies. */
public final class AdbCommandScopeTest {
    @Test public void oldOwnerCannotCloseSocketAfterCommandReleasesIt() throws Exception {
        CompatibilityBundleExporter.ExportControl first = new CompatibilityBundleExporter.ExportControl();
        CompatibilityBundleExporter.ExportControl next = new CompatibilityBundleExporter.ExportControl();
        try (Socket socket = new Socket()) {
            AdbCommandScope a = new AdbCommandScope(first);
            a.registerActiveConnection(socket);
            a.close();
            try (AdbCommandScope b = new AdbCommandScope(next)) {
                b.registerActiveConnection(socket);
                first.cancel();
                assertFalse(socket.isClosed());
                assertFalse(b.isCancellationRequested());
                next.cancel();
                assertTrue(socket.isClosed());
                assertTrue(b.isCancellationRequested());
            }
        }
    }

    @Test public void alreadyCancelledCommandClosesItsOwnRegistration() throws Exception {
        CompatibilityBundleExporter.ExportControl owner = new CompatibilityBundleExporter.ExportControl();
        owner.cancel();
        try (Socket socket = new Socket(); AdbCommandScope scope = new AdbCommandScope(owner)) {
            scope.registerActiveConnection(socket);
            assertTrue(socket.isClosed());
            assertTrue(scope.isCancellationRequested());
        }
    }

    @Test public void cancellationInterruptsAnActualBlockedSocketRead() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                Socket client = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
                Socket peer = listener.accept()) {
            CompatibilityBundleExporter.ExportControl owner = new CompatibilityBundleExporter.ExportControl();
            try (AdbCommandScope scope = new AdbCommandScope(owner)) {
                scope.registerActiveConnection(client);
                CountDownLatch reading = new CountDownLatch(1);
                var read = worker.submit(() -> {
                    reading.countDown();
                    try { client.getInputStream().read(); return false; }
                    catch (java.net.SocketException expected) { return client.isClosed(); }
                });
                assertTrue(reading.await(2, TimeUnit.SECONDS));
                owner.cancel();
                assertTrue(read.get(2, TimeUnit.SECONDS));
            }
        } finally { worker.shutdownNow(); }
    }

    @Test public void foregroundCancelsIdleTransportWithoutAnyCommandOwner() throws Exception {
        AdbAuthorizationSession session = new AdbAuthorizationSession();
        try (Socket socket = new Socket();
                AdbAuthorizationSession.RecoveryOperation lifetime = session.beginRecovery()) {
            lifetime.register(socket);
            CompatibilityBundleExporter.ExportControl owner = new CompatibilityBundleExporter.ExportControl();
            try (AdbCommandScope scope = new AdbCommandScope(owner)) { scope.registerActiveConnection(socket); }
            assertFalse(socket.isClosed());
            try (AdbAuthorizationSession.Attempt foreground = session.begin()) {
                assertTrue(socket.isClosed());
                assertTrue(lifetime.cancelled());
                assertNull(session.beginRecovery());
            }
        }
    }
}
