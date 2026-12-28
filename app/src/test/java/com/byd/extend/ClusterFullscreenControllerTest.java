package com.byd.extend;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowDisplayManager;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 33)
public final class ClusterFullscreenControllerTest {
    @org.robolectric.annotation.Implements(value = TurnSignalShellMain.class, isInAndroidSdk = false)
    public static class ShellContext {
        @org.robolectric.annotation.Implementation
        protected static Context shellContext(Context system) { return system; }
    }

    @Test @Config(sdk = 29)
    public void androidTenShellFindsThePreferredProjectionAndTracksItsId() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        int uid = android.os.Process.myUid();
        int secondary = ShadowDisplayManager.addDisplay("w1920dp-h720dp-land-mdpi", "XDJAScreenProjection_0");
        int primary = ShadowDisplayManager.addDisplay("w1920dp-h720dp-land-mdpi", "XDJAScreenProjection_1");
        try {
            org.robolectric.shadows.ShadowProcess.setUid(2000);
            assertEquals(primary, CameraDisplayTarget.resolve(app, CameraDisplayTarget.CLUSTER).getDisplayId());
            assertEquals(secondary, CameraDisplayTarget.clusterDisplay(app, secondary).getDisplayId());
            ShadowDisplayManager.removeDisplay(primary);
            assertNull(CameraDisplayTarget.clusterDisplay(app, primary));
            assertEquals(secondary, CameraDisplayTarget.resolve(app, CameraDisplayTarget.CLUSTER).getDisplayId());
        } finally {
            org.robolectric.shadows.ShadowProcess.setUid(uid);
            ShadowDisplayManager.removeDisplay(secondary);
        }
    }

    @Test public void idleDisplayEventsSkipLookupAndFailureDoesNotEndHudProjection() {
        Context app = RuntimeEnvironment.getApplication();
        boolean[] unavailable = {false};
        Context context = new android.content.ContextWrapper(app) {
            @Override public Object getSystemService(String name) {
                if (unavailable[0] && Context.DISPLAY_SERVICE.equals(name))
                    throw new NullPointerException("missing display resources");
                return super.getSystemService(name);
            }
        };
        Handler main = new Handler(Looper.getMainLooper());
        DashboardLink hud = new DashboardLink(main, (kind, fields) -> {});
        AtomicReference<String> failure = new AtomicReference<>();
        ClusterFullscreenController controller = new ClusterFullscreenController(context,
                app.getSharedPreferences("display-events", Context.MODE_PRIVATE), hud, main,
                Binder.getCallingUid(), () -> null, (kind, fields) -> {
                    if ("cluster_switch_error".equals(kind)) failure.set(java.util.Arrays.toString(fields));
                });
        try {
            unavailable[0] = true;
            controller.onDisplayChanged(7);
            controller.onDisplayRemoved(7);
            assertNull(failure.get());
            hud.leftFull = true;
            controller.onDisplayChanged(7);
            assertTrue(failure.get().contains("NullPointerException: missing display resources"));
            assertTrue(hud.leftFull);
            unavailable[0] = false;
            controller.onDisplayRemoved(7);
            assertFalse(hud.leftFull);
        } finally {
            controller.shutdown();
        }
    }

    @Config(shadows = ShellContext.class)
    @Test public void missingClusterServiceLeavesTabletTargetAndCauseIntact() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        Context denied = new android.content.ContextWrapper(app) {
            @Override public Object getSystemService(String name) {
                if (Context.DISPLAY_SERVICE.equals(name)) throw new SecurityException("display registration denied");
                return super.getSystemService(name);
            }
        };
        Handler main = new Handler(Looper.getMainLooper());
        AtomicReference<String> diagnostic = new AtomicReference<>();
        ClusterFullscreenController controller = ClusterFullscreenController.create(denied,
                app.getSharedPreferences("cluster-unavailable", Context.MODE_PRIVATE),
                new DashboardLink(main, (kind, fields) -> {}), main, Binder.getCallingUid(),
                () -> null, (kind, fields) -> diagnostic.set(kind + java.util.Arrays.toString(fields)));
        assertNull(controller);
        assertTrue(diagnostic.get().contains("SecurityException: display registration denied"));
        assertNotNull(CameraDisplayTarget.resolve(denied, CameraDisplayTarget.TABLET));
        if (!CameraHelperMain.PACKAGE_NAME.equals(app.getPackageName())) {
            android.content.pm.PackageInfo info = new android.content.pm.PackageInfo();
            info.packageName = CameraHelperMain.PACKAGE_NAME;
            info.applicationInfo = new android.content.pm.ApplicationInfo(app.getApplicationInfo());
            info.applicationInfo.packageName = info.packageName;
            Shadows.shadowOf(app.getPackageManager()).installPackage(info);
        }
        CameraRuntimeContext runtime = new CameraRuntimeContext(denied, app.getApplicationInfo().uid,
                () -> null, unused -> {});
        RecordingWidgetController widget = new RecordingWidgetController(runtime, main,
                (kind, fields) -> diagnostic.set(kind + java.util.Arrays.toString(fields)));
        widget.power(true);
        widget.shutdown();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(diagnostic.get(), diagnostic.get().contains("recording_widget_error"));
        assertTrue(diagnostic.get().contains("SecurityException: display registration denied"));
    }

    @Test public void navigationGetDecodesOnlyCompleteSuccessfulKnownModes() throws Exception {
        for (int mode = 1; mode <= 4; mode++) {
            Parcel reply = Parcel.obtain();
            try {
                reply.writeInt(0);
                reply.writeInt(mode);
                reply.setDataPosition(0);
                assertEquals(mode, ClusterProjection.navigationMode(reply));
            } finally { reply.recycle(); }
        }
        for (int bytes : new int[]{0, 4}) {
            Parcel reply = Parcel.obtain();
            try {
                if (bytes == 4) reply.writeInt(-10011);
                reply.setDataPosition(0);
                String error = assertThrows(java.io.IOException.class,
                        () -> ClusterProjection.navigationMode(reply)).getMessage();
                assertTrue(error.contains("incomplete"));
                if (bytes == 4) assertTrue(error.contains("status=-10011"));
            } finally { reply.recycle(); }
        }
        for (int mode : new int[]{0, 5, -1}) {
            Parcel reply = Parcel.obtain();
            try {
                reply.writeInt(0);
                reply.writeInt(mode);
                reply.setDataPosition(0);
                assertTrue(assertThrows(IllegalStateException.class,
                        () -> ClusterProjection.navigationMode(reply)).getMessage().contains("=" + mode));
            } finally { reply.recycle(); }
        }
        Parcel reply = Parcel.obtain();
        try {
            reply.writeInt(-10011);
            reply.writeInt(4);
            reply.setDataPosition(0);
            assertTrue(assertThrows(java.io.IOException.class,
                    () -> ClusterProjection.navigationMode(reply)).getMessage().contains("status=-10011 value=4"));
        } finally { reply.recycle(); }
    }

    @Test public void defaultsAndExplicitSelectionsSurviveReopenAndHelperSync() {
        SharedPreferences prefs = RuntimeEnvironment.getApplication()
                .getSharedPreferences("cluster-setup", Context.MODE_PRIVATE);
        String method = ClusterFullscreenController.PREF_ALTERNATIVE;
        String restore = ClusterFullscreenController.PREF_RESTORE;
        for (boolean existing : new boolean[]{false, true}) {
            prefs.edit().clear().commit();
            ClusterFullscreenController.initialize(prefs, existing);
            assertEquals(!existing, prefs.getBoolean(method, existing));
            assertEquals(!existing, prefs.getBoolean(restore, existing));
            CameraRuntimePreferences replica = new CameraRuntimePreferences();
            replica.reconcile(CameraRuntimePreferences.snapshot(prefs), true);
            prefs.edit().putBoolean(method, existing).apply();
            ClusterFullscreenController.initialize(prefs, !existing);
            replica.updateFromClient(CameraRuntimePreferences.encode(
                    CameraRuntimeClient.changes(replica.getAll(), prefs.getAll())));
            assertEquals(existing, replica.getBoolean(method, !existing));
            assertEquals(!existing, replica.getBoolean(restore, existing));
            prefs.edit().remove(restore).apply();
            ClusterFullscreenController.initialize(prefs, existing);
            assertEquals(existing, prefs.getBoolean(method, !existing));
            assertEquals(!existing, prefs.getBoolean(restore, existing));
        }
    }

    @Test public void reverseOnlyAndGlobalAreIndependent() {
        for (boolean general : new boolean[]{false, true})
            for (boolean reverse : new boolean[]{false, true}) {
                assertEquals(general, ClusterSession.eligible(general, reverse, false));
                assertEquals(general || reverse, ClusterSession.eligible(general, reverse, true));
            }
    }

    @Test public void sameBuildMustReplaceHelperWithoutLauncherCallback() {
        assertEquals("protocol_mismatch", TurnSignalShellProtocol.compatibilityError(77, BuildConfig.VERSION_CODE));
        assertEquals("", TurnSignalShellProtocol.compatibilityError(TurnSignalShellProtocol.VERSION, BuildConfig.VERSION_CODE));
    }

    @Test public void cancelledAndDetachedLauncherTicketsExpireWithoutSendingAnOemCommand() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = context.getSharedPreferences("cluster-channel", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        int display = ShadowDisplayManager.addDisplay("w1920dp-h720dp-land-mdpi", "XDJAScreenProjection_1");
        AtomicReference<Bundle> request = new AtomicReference<>();
        AtomicReference<IBinder> client = new AtomicReference<>(new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                assertEquals(CameraRuntimeHost.CLUSTER_COMMAND, code);
                data.enforceInterface(CameraRuntimeHost.CALLBACK);
                Bundle command = data.readBundle(getClass().getClassLoader());
                if (!command.getBoolean("cancel")) request.set(command);
                return true; // received only, no LauncherMap response
            }
        });
        Handler main = new Handler(Looper.getMainLooper());
        ClusterFullscreenController controller = new ClusterFullscreenController(context, prefs,
                new DashboardLink(main, (kind, fields) -> {}), main,
                Binder.getCallingUid(), client::get, (kind, fields) -> {});
        try {
            controller.prepare("warm", false);
            controller.remove("warm", null);
            controller.shown("warm");
            Shadows.shadowOf(main.getLooper()).idleFor(Duration.ofMillis(510));
            assertNull(request.get());
            prefs.edit().putBoolean(ClusterFullscreenController.PREF_AUTO_ENABLED, false)
                    .putBoolean(ClusterFullscreenController.PREF_REVERSE_AUTO_SWITCH, true).apply();
            controller.prepare("reverse", true);
            controller.prepare("mirror", false);
            controller.shown("mirror");
            Shadows.shadowOf(main.getLooper()).idleFor(Duration.ofMillis(510));
            assertNull(request.get());
            controller.shown("reverse");
            assertNotNull(request.getAndSet(null));
            controller.remove("reverse", null);
            Shadows.shadowOf(main.getLooper()).idle();
            prefs.edit().clear().commit();
            for (int reason = 0; reason < 4; reason++) {
                controller.prepare("mirror", false);
                controller.shown("mirror");
                Shadows.shadowOf(main.getLooper()).idleFor(Duration.ofMillis(510));
                Bundle command = request.getAndSet(null);
                assertNotNull(command);
                assertEquals(4, command.getInt("operation"));
                assertTrue(current(command, 0));
                assertFalse(current(command, 1));
                if (reason == 1) {
                    IBinder previous = client.getAndSet(null);
                    controller.clientChanged();
                    client.set(previous);
                    controller.clientChanged();
                }
                if (reason == 2) controller.onDisplayRemoved(display);
                if (reason == 3) {
                    controller.remove("mirror", null);
                    assertFalse(current(command, 0));
                    assertFalse(controller.controls("mirror"));
                }
                int[] hidden = {0};
                controller.remove("mirror", () -> hidden[0]++);
                Shadows.shadowOf(main.getLooper()).idleFor(Duration.ofMillis(510));
                assertEquals(1, hidden[0]);
                assertFalse(current(command, 0));
                assertNull(request.get());
            }
        } finally {
            controller.shutdown();
            ShadowDisplayManager.removeDisplay(display);
        }
    }

    @Test public void hideDeadlineAndNewLayerKeepAnUnansweredModeCommandUntilVehicleOff() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = context.getSharedPreferences("cluster-return", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        int display = ShadowDisplayManager.addDisplay("w1920dp-h720dp-land-mdpi", "XDJAScreenProjection_1");
        AtomicReference<Bundle> request = new AtomicReference<>();
        IBinder client = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                data.enforceInterface(CameraRuntimeHost.CALLBACK);
                Bundle command = data.readBundle(getClass().getClassLoader());
                if (!command.getBoolean("cancel")) request.set(command);
                return true; // received only, no LauncherMap response
            }
        };
        java.util.List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        Handler main = new Handler(Looper.getMainLooper());
        ClusterFullscreenController controller = new ClusterFullscreenController(context, prefs,
                new DashboardLink(main, (kind, fields) -> {}), main,
                Binder.getCallingUid(), () -> client, (kind, fields) -> events.add(kind));
        try {
            controller.prepare("bsd", false);
            controller.shown("bsd");
            Shadows.shadowOf(main.getLooper()).idleFor(Duration.ofMillis(510));
            Bundle command = request.getAndSet(null);
            assertEquals(4, command.getInt("operation"));
            assertTrue(exchange(command, ClusterLauncherClient.DISPATCH, 0));
            int[] hidden = {0};
            controller.remove("bsd", () -> hidden[0]++);
            Shadows.shadowOf(main.getLooper()).idleFor(Duration.ofMillis(460));
            assertEquals(1, hidden[0]);
            assertFalse(events.contains("cluster_switch_session"));
            controller.prepare("mirror", false);
            controller.shown("mirror");
            Shadows.shadowOf(main.getLooper()).idleFor(Duration.ofMillis(510));
            assertTrue(current(command, 0));
            assertNull(request.get()); // the first command still owns the switch
            controller.powerOff();
            assertFalse(controller.controls("mirror"));
            Shadows.shadowOf(main.getLooper()).idleFor(Duration.ofMillis(1_010));
            assertTrue(events.contains("cluster_switch_session"));
            assertFalse(exchange(command, ClusterLauncherClient.DISPATCH, 0));
            assertNull(request.get());
        } finally {
            controller.shutdown();
            ShadowDisplayManager.removeDisplay(display);
        }
    }

    private static boolean current(Bundle command, int offset) throws Exception {
        return exchange(command, ClusterLauncherClient.CURRENT, offset);
    }

    private static boolean exchange(Bundle command, int code, int offset) throws Exception {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(ClusterLauncherClient.REPLY);
            data.writeLong(command.getLong("session"));
            data.writeLong(command.getLong("request") + offset);
            assertTrue(command.getBinder("reply").transact(code, data, reply, 0));
            reply.readException();
            return reply.readInt() == 1;
        } finally { data.recycle(); reply.recycle(); }
    }

    @Test public void everyInitialModeAndReturnPolicy() {
        int[][] stock = {{}, {1}, {1, 2}, {3}, {}};
        int[][] direct = {{18}, {18, 1}, {18, 1, 2}, {18, 3}, {}};
        for (boolean alternative : new boolean[]{false, true})
            for (boolean restore : new boolean[]{false, true})
                for (int original = 0; original <= 4; original++) {
                    ClusterSession session = new ClusterSession(alternative, restore);
                    session.initial = original;
                    session.prepare("bsd");
                    assertEquals(0, session.begin(true, 0));
                    assertTrue(session.shown("bsd"));
                    int op = session.begin(true, 0);
                    assertEquals(original == 4 ? 0 : alternative ? 16 : 4, op);
                    assertEquals(0, session.begin(true, 0));
                    assertArrayEquals(new int[0], session.finish(4)); // no confirmed acquisition
                    session.acquired = op; // explicit input to the return policy
                    assertArrayEquals(alternative ? direct[original == 4 || restore ? original : 0]
                            : stock[restore ? original : 0], session.finish(4));
                }
    }

    @Test public void oldReadbackStillReturnsAndVehicleOffSendsOneCommand() {
        int[][] normal = {{}, {1}, {1, 2}, {3}, {}};
        int[][] off = {{}, {1}, {2}, {3}, {}};
        for (int original = 0; original <= 4; original++) {
            ClusterSession session = new ClusterSession(false, true);
            session.initial = original;
            session.acquired = 4;
            assertArrayEquals(normal[original], session.finish(original));
            assertArrayEquals(off[original], session.atPowerOff(original));
            assertArrayEquals(off[original], session.atPowerOff(4));
            session.acquired = 16;
            assertArrayEquals(new int[]{18}, session.atPowerOff(4));
        }
        ClusterSession manual = new ClusterSession(false, true);
        manual.initial = 2;
        manual.acquired = 4;
        assertArrayEquals(new int[0], manual.atPowerOff(3));
        ClusterSession disabled = new ClusterSession(false, false);
        disabled.initial = 2;
        disabled.acquired = 4;
        assertArrayEquals(new int[0], disabled.atPowerOff(4));
    }

    @Test public void replacementUsesOneSnapshotAndLateFramesCannotStart() {
        ClusterSession session = new ClusterSession(true, true);
        session.initial = 2;
        session.prepare("mirror");
        session.remove("mirror");
        assertFalse(session.shown("mirror"));
        assertEquals(0, session.begin(true, 0));
        session.prepare("mirror");
        session.shown("mirror");
        assertEquals(16, session.begin(true, 0));
        for (String next : new String[]{"reverse", "diagram", "sr", "bsd"}) {
            session.prepare(next);
            assertTrue(session.remove("mirror"));
            assertFalse(session.empty());
            assertFalse(session.visible());
            assertTrue(session.shown(next));
            assertFalse(session.shown(next));
            assertEquals(0, session.begin(true, 0));
            session.prepare("mirror");
            session.shown("mirror");
            session.remove(next);
            assertEquals(0, session.begin(true, 0));
        }
        assertEquals(2, session.initial);
        session.remove("mirror");
        assertTrue(session.empty());
    }

    @Test public void onlyDefiniteRejectionPermitsFallbackAndManualSelectionWins() {
        ClusterSession s = new ClusterSession(true, true);
        s.initial = 2;
        s.prepare("reverse");
        s.shown("reverse");
        assertEquals(4, s.begin(false, 0));
        assertFalse(s.fallback(16, true));
        assertFalse(s.fallback(4, false));
        assertFalse(s.fallback(18, false));
        assertTrue(s.fallback(16, false));
        s.remove("reverse");
        assertFalse(s.fallback(16, false));
        s.acquired = 4;
        assertArrayEquals(new int[0], s.finish(3));
        s.acquired = 16;
        assertArrayEquals(new int[]{18}, s.finish(3));
        assertArrayEquals(new int[]{18, 1, 2}, s.finish(2));
    }

    @Test public void launcherWritesOnlySelectedNavigationOperation() {
        for (int op = 1; op <= 4; op++) {
            Parcel data = Parcel.obtain();
            try {
                ClusterFullscreenProtocol.writeProtocolModel(data, "com.byd.extend", op);
                data.setDataPosition(0);
                assertEquals(30011, data.readInt());
                data.readLong(); data.readInt(); data.readString();
                assertEquals("com.byd.extend", data.readString());
                data.readString();
                assertEquals(1, data.readInt());
                assertEquals(op, data.readInt());
            } finally { data.recycle(); }
        }
    }
}
