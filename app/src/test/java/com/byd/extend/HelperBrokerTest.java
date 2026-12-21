package com.byd.extend;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.provider.Settings;
import java.io.File;
import java.nio.file.Files;
import java.util.UUID;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowServiceManager;
import org.robolectric.shadows.ShadowBinder;
import static org.junit.Assert.*;
import static com.byd.extend.HelperRegistration.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 29)
public class HelperBrokerTest {
    private Context app;
    private String apk;
    private File marker;

    @Before public void setup() throws Exception {
        app = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public void enforceCallingPermission(String permission, String message) {
                assertEquals(Manifest.permission.DUMP, permission);
            }
        };
        apk = CameraViewingShellProtocol.currentApkIdentity(app);
        marker = new File(app.getExternalFilesDir(null), HelperBroker.MARKER);
        Settings.Global.putInt(app.getContentResolver(), Settings.Global.BOOT_COUNT, 12);
        ShadowBinder.setCallingUid(2000);
        assertEquals(Process.myUid(), app.getApplicationInfo().uid);
    }

    @After public void closeEndpoints() {
        for (HelperRegistration role : values()) {
            Endpoint endpoint = (Endpoint) HelperBroker.current(role, false);
            if (endpoint != null) endpoint.death.binderDied();
        }
    }

    private final class Endpoint extends Binder {
        final HelperRegistration role;
        final int pid;
        DeathRecipient death;
        int pings;
        int shutdowns;
        Endpoint(HelperRegistration role, int pid) { this.role = role; this.pid = pid; }

        @Override public void linkToDeath(DeathRecipient listener, int flags) { death = listener; }
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (role == MOTION && code != MotionDetectorProtocol.TX_PING) {
                data.enforceInterface(role.descriptor);
                String id = "a".repeat(32);
                if (code == MotionDetectorProtocol.TX_SUSPEND_STORAGE) {
                    reply.writeException(new SecurityException("storage denied"));
                } else if (code == MotionDetectorProtocol.TX_STATUS) {
                    reply.writeNoException();
                    reply.writeString("active");
                    reply.writeInt(1);
                    reply.writeInt(1);
                    reply.writeString("");
                    reply.writeLong(12);
                    reply.writeString(id);
                    reply.writeString("{}");
                    reply.writeInt(0);
                    reply.writeInt(0);
                    MotionDetectorProtocol.writeChargeState(reply,
                            new CameraChargePolicy.State(80, 13f, 0, 0, false, true));
                } else {
                    assertEquals(MotionDetectorProtocol.TX_EXPLICIT_SHUTDOWN, code);
                    assertEquals(id, data.readString());
                    shutdowns++;
                    reply.writeNoException();
                    reply.writeInt(1);
                }
                return true;
            }
            if (role == GUARD && code == TurnSignalShellProtocol.TX_SHUTDOWN) {
                data.enforceInterface(role.descriptor);
                shutdowns++;
                reply.writeNoException();
                return true;
            }
            assertEquals(IBinder.FIRST_CALL_TRANSACTION, code);
            data.enforceInterface(role.descriptor);
            pings++;
            reply.writeNoException();
            reply.writeInt(role.version);
            if (role != KEEPALIVE) reply.writeInt(BuildConfig.VERSION_CODE);
            if (role == MOTION || role == VIEWING) reply.writeInt(2000);
            reply.writeInt(pid);
            if (role == CAMERA) reply.writeInt(CameraShellProtocol.CAP_REVERSE_TOGGLE_MODE);
            else if (role != AVM) reply.writeString(apk);
            return true;
        }
    }

    private Bundle args(Endpoint endpoint) {
        ShadowBinder.setCallingPid(endpoint.pid);
        Bundle args = new Bundle();
        args.putString("role", endpoint.role.name());
        args.putString("apk", apk);
        args.putLong("ticks", 45);
        args.putString("instance", UUID.randomUUID().toString());
        args.putBinder("endpoint", endpoint);
        return args;
    }

    private Bundle call(String op, Bundle args) {
        return HelperBroker.call(app, "com.android.shell", op, args);
    }

    @Implements(className = "android.os.ServiceManager", isInAndroidSdk = false)
    public static class Services extends ShadowServiceManager {
        static IBinder guard;
        @Implementation protected static void addService(String name, IBinder binder) {
            if (GUARD.service.equals(name)) guard = binder;
            else ShadowServiceManager.addService(name, binder);
        }
        @Implementation protected static IBinder getService(String name) {
            return GUARD.service.equals(name) ? guard : ShadowServiceManager.getService(name);
        }
    }

    @Test @Config(shadows = Services.class)
    public void mixedRegistrationKeepsPrimaryAndDoesNotWatchOnNormalStartup() throws Exception {
        HelperBroker.open(app);
        Endpoint guard = new Endpoint(GUARD, 802);
        int[] initialized = {0};
        HelperLinks.publish(GUARD, app, Process.myUid(), guard, () -> initialized[0]++, null);
        assertSame(guard, HelperLinks.find(GUARD));
        assertEquals(1, initialized[0]);
        assertFalse(marker.exists());
        assertNull(HelperBroker.current(GUARD, false));
        Endpoint camera = new Endpoint(CAMERA, 803);
        HelperBroker.launched(CAMERA, "803:45");
        call("join", args(camera));
        assertSame(camera, HelperLinks.find(CAMERA));
        assertSame(guard, HelperLinks.find(GUARD));
        assertThrows(IllegalStateException.class, () -> call("join", args(guard)));
    }

    @Test public void sixRolesRequirePingAndRemoveOnlyTheirOwnDeadEndpoint() throws Exception {
        HelperBroker.open(app);
        assertFalse(marker.exists());
        for (HelperRegistration role : values()) {
            int pid = 190 + role.ordinal();
            Endpoint endpoint = new Endpoint(role, pid);
            HelperBroker.launched(role, pid + ":45");
            Bundle result = call("join", args(endpoint));
            assertNotNull(result.getBinder("owner"));
            assertSame(endpoint, HelperLinks.find(role));
            assertEquals(1, endpoint.pings);
            assertEquals(result.getString("generation"), HelperLinks.readMarker(marker));
        }
        Endpoint old = (Endpoint) HelperBroker.current(MOTION, false);
        old.death.binderDied();
        assertNull(HelperBroker.current(MOTION, false));
        assertNotNull(HelperBroker.current(GUARD, false));
        Endpoint replacement = new Endpoint(MOTION, 899);
        HelperBroker.launched(MOTION, "899:45");
        call("join", args(replacement));
        old.death.binderDied();
        assertSame(replacement, HelperBroker.current(MOTION, false));
        Bundle lookup = args(replacement);
        lookup.putString("target", "GUARD");
        assertSame(HelperBroker.current(GUARD, false), call("peer", lookup).getBinder("peer"));
        lookup.putString("target", "AVM");
        assertThrows(IllegalStateException.class, () -> call("peer", lookup));
    }

    @Test public void appReturnReadsPrivatePinAndRejectsStaleSignalsWithoutLaunch() throws Exception {
        Endpoint e = new Endpoint(GUARD, 580);
        Bundle args = args(e);
        String pin = "580:45:" + args.getString("instance");
        app.getSharedPreferences("helper_binder_sessions", 0).edit()
                .putString("install", apk + "#12").putString("GUARD", pin).commit();
        HelperBroker.open(app);
        assertEquals("580:45", HelperBroker.pending(GUARD));
        String generation = HelperLinks.readMarker(marker);
        args.putBoolean("reconnect", true);
        args.putString("generation", "stale");
        assertThrows(IllegalStateException.class, () -> call("join", args));
        args.putString("generation", generation);
        args.putLong("ticks", 46);
        assertThrows(IllegalStateException.class, () -> call("join", args));
        args.putLong("ticks", 45);
        args.putString("generation", HelperLinks.readMarker(marker));
        assertEquals(0, e.pings);
        call("join", args);
        call("join", args);
        assertSame(e, HelperLinks.find(GUARD));
        assertNull(HelperBroker.pending(GUARD));
        Files.write(marker.toPath(), (generation + "a").getBytes());
        assertNull(HelperLinks.readMarker(marker));
    }

    @Test(timeout = 6000) public void missedEventRetriesUntilAttachedAndStopNeverConnects() throws Exception {
        String next = UUID.randomUUID().toString();
        File signal = new File(marker.getParent(), "unwatched");
        Files.write(signal.toPath(), next.getBytes());
        int[] attempts = {0};
        HelperLinks.awaitApp(GUARD, signal, "old", (epoch, detail) -> {
            assertEquals(next, epoch);
            if (++attempts[0] == 1) throw new java.io.IOException("provider not ready");
            assertTrue(detail.contains("source=timer"));
            assertTrue(detail.contains("provider not ready"));
        }, () -> false);
        assertEquals(2, attempts[0]);
        Files.write(signal.toPath(), HelperBroker.STOP.getBytes());
        HelperLinks.awaitApp(CAMERA, signal, next, (epoch, detail) -> fail(), () -> false);
    }

    @Test(timeout = 5000) public void lostJoinReplyChecksAuthenticatedSuspensionBeforeStop() throws Exception {
        Files.write(marker.toPath(), UUID.randomUUID().toString().getBytes());
        boolean[] suspended = {false};
        int[] retirements = {0};
        HelperLinks.awaitApp(MOTION, marker, "old", (epoch, detail) -> {
            assertFalse(suspended[0]);
            suspended[0] = true;
            Files.write(marker.toPath(), HelperBroker.STOP.getBytes());
            throw new java.io.IOException("owner died after suspend");
        }, () -> suspended[0] && ++retirements[0] == 1);
        assertEquals(1, retirements[0]);
    }

    @Test(timeout = 7000) public void shutdownAllowsAPinnedSurvivorToReceiveCleanupBeforeStop() throws Exception {
        Endpoint e = new Endpoint(GUARD, 851);
        Bundle join = args(e);
        app.getSharedPreferences("helper_binder_sessions", 0).edit()
                .putString("install", apk + "#12")
                .putString("GUARD", "851:45:" + join.getString("instance")).commit();
        HelperBroker.open(app);
        join.putBoolean("reconnect", true);
        join.putString("generation", HelperLinks.readMarker(marker));
        app.getSharedPreferences("settings", 0).edit()
                .putBoolean(GuardRecovery.KEY_USER_SHUTDOWN, true).commit();
        Thread shutdown = new Thread(() -> HelperBroker.shutdownChanged(true));
        shutdown.start();
        while (shutdown.isAlive() && shutdown.getState() != Thread.State.TIMED_WAITING) Thread.yield();
        assertTrue(shutdown.isAlive());
        call("join", join);
        shutdown.join(1000);
        assertFalse(shutdown.isAlive());
        assertSame(e, HelperBroker.current(GUARD, false));
        assertEquals(HelperBroker.STOP, HelperLinks.readMarker(marker));
        assertThrows(IllegalStateException.class, () -> call("join", join));
    }

    @Test public void lateSurvivorAfterShutdownReceivesStopOnlyForThePinnedInstance() throws Exception {
        Endpoint e = new Endpoint(GUARD, 650);
        Bundle join = args(e);
        app.getSharedPreferences("helper_binder_sessions", 0).edit()
                .putString("install", apk + "#12")
                .putString("GUARD", "650:45:" + join.getString("instance")).commit();
        HelperBroker.open(app);
        HelperBroker.shutdownChanged(true);
        assertThrows(IllegalStateException.class, () -> call("join", join));
        join.putBoolean("reconnect", true);
        join.putString("generation", HelperLinks.readMarker(marker));
        join.putLong("ticks", 44);
        assertThrows(IllegalStateException.class, () -> call("join", join));
        assertEquals(0, e.shutdowns);
        join.putLong("ticks", 45);
        call("join", join);
        assertEquals(1, e.shutdowns);
        assertEquals(HelperBroker.STOP, HelperLinks.readMarker(marker));
        assertThrows(IllegalStateException.class, () -> call("join", join));
        assertEquals(1, e.shutdowns);
    }

    @Test public void lateMotionShutdownStillStopsActiveSessionOnStorageFailure() throws Exception {
        Endpoint e = new Endpoint(MOTION, 652);
        Bundle join = args(e);
        app.getSharedPreferences("helper_binder_sessions", 0).edit()
                .putString("install", apk + "#12")
                .putString("MOTION", "652:45:" + join.getString("instance")).commit();
        HelperBroker.open(app);
        HelperBroker.shutdownChanged(true);
        join.putBoolean("reconnect", true);
        join.putString("generation", HelperLinks.readMarker(marker));
        call("join", join);
        assertEquals(1, e.shutdowns);
    }

    @Test(timeout = 5000) public void updatedAppSignalsRetirementWithoutAdoptingOldGuard() throws Exception {
        app.getSharedPreferences("helper_binder_sessions", 0).edit()
                .putString("install", "old.apk:45#12").putString("GUARD", "32:45:old").commit();
        HelperBroker.open(app);
        assertNull(HelperBroker.pending(GUARD));
        assertNotNull(HelperLinks.readMarker(marker));
        int[] checks = {0};
        HelperLinks.awaitApp(GUARD, marker, "old", (epoch, detail) -> fail(), () -> ++checks[0] == 1);
        assertEquals(1, checks[0]);
    }

    @Test public void refuseChangedInstallAndWrongCallerOrEndpoint() {
        app.getSharedPreferences("helper_binder_sessions", 0).edit()
                .putString("install", apk + "#11").putString("AVM", "98:45:old").commit();
        HelperBroker.open(app);
        assertFalse(marker.exists());
        assertNull(HelperBroker.pending(AVM));
        Bundle args = args(new Endpoint(AVM, 98));
        HelperBroker.launched(AVM, "98:45");
        ShadowBinder.setCallingUid(10000);
        assertThrows(SecurityException.class, () -> call("join", args));
        ShadowBinder.setCallingUid(2000);
        args.putString("apk", "previous");
        assertThrows(IllegalStateException.class, () -> call("join", args));
        args.putString("apk", apk);
        args.putBinder("endpoint", new Endpoint(AVM, 99));
        assertThrows(IllegalStateException.class, () -> call("join", args));
        assertNull(HelperBroker.current(AVM, false));
    }
}
