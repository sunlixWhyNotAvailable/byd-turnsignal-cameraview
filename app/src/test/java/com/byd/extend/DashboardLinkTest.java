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
import android.os.Process;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBinder;
import org.robolectric.shadows.ShadowDisplayManager;

/**
 * Protocol 1 with BYD HUD. HUD messages enter through the real endpoint and the replies are only recorded.
 * No vehicle, LauncherMap or AutoContainer answer is simulated, so accepted commands are covered by the
 * policy tables alone.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 33)
public final class DashboardLinkTest {
    private static final int HUD_UID = 10123;
    private static final String MIRROR = ClusterFullscreenController.MIRROR;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<String> sent = new ArrayList<>();
    private final List<String> shownLogs = new ArrayList<>();
    /** LauncherMap commands requested from the app and not cancelled. */
    private final List<Integer> launcher = new ArrayList<>();
    private final IBinder hud = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            assertEquals(IBinder.FLAG_ONEWAY, flags & IBinder.FLAG_ONEWAY);
            data.enforceInterface("com.byd.apps.dashboard.IHud");
            Bundle b = data.readBundle(getClass().getClassLoader());
            switch (code) {
                case 1: sent.add("decision " + b.getLong("seq") + " " + b.getInt("decision") + " " + b.getInt("command")); break;
                case 2: sent.add("shown " + b.getLong("session") + " " + b.getInt("kind") + " "
                        + b.getBoolean("managed") + " " + b.getInt("command")); break;
                case 3: sent.add("hidden " + b.getLong("session")); break;
                case 4: sent.add("released " + b.getLong("session") + " " + b.getInt("initialMode") + " "
                        + b.getInt("remaining") + " " + b.getInt("result")); break;
                case 5: sent.add("stopped"); break;
                default: fail("unknown IHud code " + code);
            }
            return true;
        }
    };
    private final IBinder app = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            data.enforceInterface(CameraRuntimeHost.CALLBACK);
            Bundle command = data.readBundle(getClass().getClassLoader());
            Integer operation = command.getInt("operation");
            if (command.getBoolean("cancel")) launcher.remove(operation); else launcher.add(operation);
            return true; // received only, no LauncherMap response
        }
    };
    private int display;
    private SharedPreferences prefs;
    private DashboardLink link;
    private ClusterFullscreenController cluster;
    private IBinder endpoint;

    @Before public void setUp() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        prefs = context.getSharedPreferences("dashboard-link", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        display = ShadowDisplayManager.addDisplay("w1920dp-h720dp-land-mdpi", "XDJAScreenProjection_1");
        link = new DashboardLink(main, (kind, fields) -> {
            if ("dashboard_shown".equals(kind)) shownLogs.add(new DiagnosticEvent("shell_helper", kind, fields).line());
        });
        cluster = new ClusterFullscreenController(context, prefs, link, main, Process.myUid(),
                () -> app, (kind, fields) -> {});
        endpoint = link.connect(hud, HUD_UID);
        idle(0);
    }

    @After public void tearDown() {
        ShadowBinder.reset();
        cluster.shutdown();
        ShadowDisplayManager.removeDisplay(display);
    }

    private void idle(long ms) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)); }

    private void message(int uid, int code, Bundle message) throws Exception {
        Parcel data = Parcel.obtain();
        ShadowBinder.setCallingUid(uid);
        try {
            data.writeInterfaceToken("com.byd.apps.dashboard.IDisplay");
            data.writeBundle(message);
            endpoint.transact(code, data, null, IBinder.FLAG_ONEWAY);
        } finally {
            ShadowBinder.reset();
            data.recycle();
        }
        idle(0);
    }

    private void need(long seq, int need, int method, int container, int mode, boolean visible, int event)
            throws Exception {
        Bundle b = new Bundle();
        b.putLong("seq", seq);
        b.putInt("need", need);
        b.putInt("method", method);
        b.putInt("container", container);
        b.putInt("nativeMode", mode);
        b.putBoolean("app", visible);
        b.putInt("event", event);
        message(HUD_UID, 1, b);
    }

    private void commands(long seq, int phase, int container, int mode) throws Exception {
        Bundle b = new Bundle();
        b.putLong("seq", seq);
        b.putInt("phase", phase);
        b.putInt("container", container);
        b.putInt("nativeMode", mode);
        message(HUD_UID, 2, b);
    }

    private void show(String key, String permanent) {
        cluster.prepare(key, false, permanent);
        cluster.shown(key);
        idle(0);
    }

    private void hide(String key) {
        cluster.remove(key, null);
        idle(0);
    }

    private void expect(String... lines) {
        assertEquals(Arrays.asList(lines), sent);
        sent.clear();
    }

    @Test public void cameraShowIsReportedFromFirstFrameToTheEnd() throws Exception {
        need(1, 2, 1, 0, 0, false, 1);
        expect("decision 1 1 0");
        cluster.prepare("bsd", false);
        idle(0);
        expect();
        cluster.shown("bsd");
        expect("shown 1 1 true 0");
        org.json.JSONObject shown = new org.json.JSONObject(shownLogs.get(0));
        assertEquals("dashboard_shown", shown.getString("kind"));
        assertEquals(DashboardLink.TEMPORARY, shown.getInt("show_kind"));
        need(2, 3, 2, 0, 2, true, 1);
        expect("decision 2 2 0");
        hide("bsd");
        expect("hidden 1", "released 1 0 0 2");
        show("bsd", null);
        hide("bsd");
        expect("shown 2 1 true 0", "hidden 2", "released 2 0 0 2");
    }

    @Test public void switchingOffLeavesTheShowUnmanaged() throws Exception {
        prefs.edit().putBoolean(ClusterFullscreenController.PREF_AUTO_ENABLED, false).commit();
        show("bsd", null);
        expect("shown 1 1 false 0");
        need(1, 2, 1, 0, 1, false, 1);
        expect("decision 1 1 0");
        need(2, 3, 2, 17, 1, true, 1);
        expect("decision 2 2 0");
        hide("bsd");
        expect("hidden 1", "released 1 0 0 2");
        idle(1_000);
        assertTrue(launcher.isEmpty());
    }

    @Test public void routeStartTakesTheDisplayFromAPermanentLayer() throws Exception {
        show("mirror", MIRROR);
        expect("shown 1 2 true 0");
        need(1, 2, 1, 0, 0, false, 1);
        expect("decision 1 2 0", "hidden 1", "released 1 0 0 2");
        idle(1_000);
        assertTrue(launcher.isEmpty());
        // A camera over the mirror ends as if the mirror were not there.
        show("bsd", null);
        hide("bsd");
        expect("shown 2 1 true 0", "hidden 2", "released 2 0 0 2");
        assertFalse(cluster.controls("mirror"));
    }

    @Test public void buttonGivesTheMirrorTheDisplayUntilItIsHidden() throws Exception {
        need(1, 2, 1, 0, 0, false, 1);
        show("mirror", MIRROR);
        expect("decision 1 1 0");
        assertTrue(cluster.claim(MIRROR));
        idle(0);
        expect("shown 1 2 true 0");
        assertFalse(cluster.claim(MIRROR));
        show("bsd", null);
        hide("bsd");
        expect("shown 1 1 true 0", "shown 1 2 true 0");
        hide("mirror");
        expect("hidden 1", "released 1 0 0 2");
        show("mirror", MIRROR); // for example after the reverse camera
        expect("shown 2 2 true 0");
        hide("mirror");
        cluster.revoke(MIRROR);
        show("mirror", MIRROR);
        expect("hidden 2", "released 2 0 0 2");
        assertTrue(cluster.claim(MIRROR));
        idle(0);
        need(2, 2, 1, 0, 2, false, 1); // the next route takes the display back
        expect("shown 3 2 true 0", "decision 2 2 0", "hidden 3", "released 3 0 0 2");
    }

    @Test public void hudApplicationIsOnlyDrawnOver() throws Exception {
        need(1, 0, 0, 0, 0, true, 2);
        show("mirror", MIRROR);
        assertFalse(cluster.claim(MIRROR));
        cluster.button(MIRROR);
        idle(600);
        expect();
        assertTrue(launcher.isEmpty());
        show("bsd", null);
        hide("bsd");
        expect("shown 1 1 true 0", "hidden 1", "released 1 0 0 2");
    }

    @Test public void mirrorKeepsTheProjectionOfAClosedApplication() throws Exception {
        for (int container : new int[]{16, 17}) {
            need(container * 10L, container == 16 ? 4 : 3, 2, container, 0, true, 2);
            show("mirror", MIRROR);
            expect();
            need(container * 10L + 1, 0, 0, container, 0, false, 1);
            long session = container == 16 ? 1 : 2;
            expect("decision " + (container * 10L + 1) + " 4 " + container,
                    "shown " + session + " 2 true " + container);
            idle(1_000);
            assertTrue(launcher.isEmpty());
            hide("mirror");
            // This process is not the shell, so the real 18 is refused and stays with HUD.
            for (int i = 0; i < 400 && sent.size() < 2; i++) {
                Thread.sleep(5);
                idle(0);
            }
            expect("hidden " + session, "released " + session + " 0 16 3");
        }
    }

    @Test public void joiningDuringARouteReleasesAMirrorShownBefore() throws Exception {
        show("mirror", MIRROR);
        expect("shown 1 2 true 0");
        need(5, 2, 1, 0, 2, false, 2);
        expect("hidden 1", "released 1 0 0 2");
    }

    @Test public void drawsAtOnceButLetsHudFinishItsCommands() throws Exception {
        need(1, 2, 1, 0, 0, false, 1);
        commands(1, 1, 0, 0);
        cluster.prepare("bsd", false);
        idle(600);
        cluster.shown("bsd");
        idle(300);
        expect("decision 1 1 0", "shown 1 1 true 0");
        assertTrue(launcher.isEmpty());
        commands(1, 2, 0, 1);
        assertEquals(Arrays.asList(4), launcher);
        hide("bsd");
        idle(4_000);
        sent.clear();
        launcher.clear();
        commands(1, 1, 0, 1);
        cluster.prepare("bsd", false);
        cluster.shown("bsd");
        idle(490);
        assertTrue(launcher.isEmpty());
        idle(520);
        assertEquals(Arrays.asList(4), launcher); // HUD has 500 ms, not more
    }

    @Test public void fullProjectionOfHudIsLeftAlone() throws Exception {
        need(1, 4, 2, 0, 0, true, 1);
        commands(1, 1, 0, 0);
        commands(1, 2, 16, 0);
        show("bsd", null);
        idle(1_100);
        assertTrue(launcher.isEmpty());
        cluster.powerOff(); // HUD's projection does not survive vehicle OFF
        idle(1_100);
        expect("decision 1 1 0", "shown 1 1 true 0", "hidden 1", "released 1 0 0 5");
        assertEquals(0, link.container());
        assertEquals(4, link.need);
    }

    @Test public void onlyCurrentNumbersFromTheConnectedHudCount() throws Exception {
        need(7, 2, 1, 0, 0, false, 1);
        need(7, 0, 0, 0, 0, false, 1);
        need(6, 0, 0, 0, 0, false, 2);
        expect("decision 7 1 0");
        assertEquals(2, link.need);
        Bundle broken = new Bundle();
        broken.putLong("seq", 8);
        broken.putInt("need", 9);
        broken.putInt("event", 1);
        message(HUD_UID, 1, broken);
        assertEquals(2, link.need);
        Bundle foreign = new Bundle();
        foreign.putLong("seq", 9);
        foreign.putInt("event", 1);
        message(HUD_UID + 1, 1, foreign);
        assertEquals(2, link.need);
        IBinder old = endpoint;
        show("bsd", null);
        sent.clear();
        endpoint = link.connect(hud, HUD_UID);
        idle(0);
        expect("shown 1 1 true 0"); // a new connection learns about the running show
        assertEquals(0, link.need);
        IBinder current = endpoint;
        endpoint = old;
        need(9, 2, 1, 0, 0, false, 1);
        expect();
        endpoint = current;
        need(1, 0, 0, 0, 0, false, 1);
        expect("decision 1 4 0");
    }

    @Test public void stoppingEndsTheShowFirst() throws Exception {
        show("bsd", null);
        sent.clear();
        link.stop();
        idle(0);
        expect();
        cluster.shutdown();
        idle(0);
        expect("hidden 1", "released 1 0 0 2", "stopped");
        need(1, 2, 1, 0, 0, false, 1);
        expect();
    }

    @Test public void decisionTable() {
        int act = 1, wait = 2, full = 3, take = 4;
        // returning, kind, managed, command, permanent drawn, need, container, native mode, application
        assertEquals(wait, DashboardLink.decide(true, 0, false, 0, false, 0, 0, 0, false));
        assertEquals(take, DashboardLink.decide(false, 0, false, 0, true, 0, 17, 0, false));
        assertEquals(act, DashboardLink.decide(false, 0, false, 0, true, 0, 0, 4, false));
        assertEquals(act, DashboardLink.decide(false, 0, false, 0, true, 0, 16, 0, true));
        assertEquals(act, DashboardLink.decide(false, 0, false, 0, true, 2, 16, 0, false));
        assertEquals(act, DashboardLink.decide(false, 0, false, 0, false, 0, 16, 0, false));
        for (int kind = 1; kind <= 2; kind++) {
            assertEquals(take, DashboardLink.decide(false, kind, true, 0, false, 0, 0, 0, false));
            assertEquals(full, DashboardLink.decide(false, kind, true, 16, false, 4, 0, 0, true));
            assertEquals(full, DashboardLink.decide(false, kind, true, 4, false, 4, 0, 0, true));
            assertEquals(wait, DashboardLink.decide(false, kind, true, 0, false, 4, 0, 0, true));
            assertEquals(wait, DashboardLink.decide(false, kind, true, 17, false, 4, 0, 0, true));
            assertEquals(wait, DashboardLink.decide(false, kind, true, 16, false, 2, 0, 0, false));
        }
        for (int need = 0; need <= 4; need++) {
            assertEquals(wait, DashboardLink.decide(false, 1, false, 0, false, need, 16, 0, false));
            assertEquals(wait, DashboardLink.decide(false, 1, false, 0, false, need, 0, 3, false));
            assertEquals(act, DashboardLink.decide(false, 1, false, 0, false, need, 0, 2, false));
            assertEquals(act, DashboardLink.decide(false, 2, false, 0, false, need, 16, 4, false));
        }
    }

    private static ClusterSession session(boolean alternative, int initial, int acquired) {
        ClusterSession session = new ClusterSession(alternative, true);
        session.initial = initial;
        session.acquired = acquired; // explicit input to the policy
        session.prepare("bsd");
        session.shown("bsd");
        return session;
    }

    @Test public void startOverHudModes() {
        for (boolean alternative : new boolean[]{false, true}) {
            assertEquals(0, session(alternative, 2, 0).begin(true, 16));
            assertEquals(16, session(alternative, 2, 0).begin(true, 17));
            assertEquals(16, session(alternative, 4, 0).begin(true, 17));
            assertEquals(16, session(alternative, 4, 17).begin(true, 0)); // the 17 taken over from HUD
            assertEquals(0, session(alternative, 4, 0).begin(true, 0));
            assertEquals(alternative ? 16 : 4, session(alternative, 3, 0).begin(true, 0));
        }
    }

    @Test public void lateHudCommandsAreCoveredAgain() {
        assertEquals(16, session(true, 2, 16).again(true, 0, 0));
        assertEquals(16, session(true, 2, 16).again(true, 17, 0));
        assertEquals(16, session(false, 2, 4).again(true, 17, 0));
        for (int mode = 1; mode <= 3; mode++) assertEquals(4, session(false, 2, 4).again(true, 0, mode));
        assertEquals(0, session(false, 2, 4).again(true, 0, 0));
        assertEquals(0, session(false, 2, 4).again(true, 0, 4));
        assertEquals(4, session(false, 4, 0).again(true, 0, 1));
        ClusterSession covered = session(true, 2, 16);
        assertEquals(0, covered.again(true, 16, 0));
        assertEquals(0, covered.acquired);
        ClusterSession taken = session(true, 2, 17);
        taken.taken = true;
        assertEquals(0, taken.again(true, 0, 1));
    }

    @Test public void endLeavesOrRemovesTheModeForHud() {
        int[] nothing = {}, release = {18};
        for (int need = 1; need <= 4; need++) for (int method = 1; method <= 2; method++) {
            assertArrayEquals(need >= 3 && method == 2 ? nothing : release, session(true, 2, 16).end(need, method, 4));
            assertArrayEquals(nothing, session(false, 2, 4).end(need, method, 4));
            assertArrayEquals(nothing, session(false, 2, 0).end(need, method, 2));
            ClusterSession kept = session(true, 2, 16);
            kept.kept = true;
            assertArrayEquals(nothing, kept.end(need, method, 4));
            ClusterSession taken = session(false, 2, 17);
            taken.taken = true;
            assertArrayEquals(release, taken.end(need, method, 4));
        }
        assertArrayEquals(new int[]{18, 1, 2}, session(true, 2, 16).end(0, 0, 4));
        ClusterSession kept = session(true, 2, 16);
        kept.kept = true;
        assertArrayEquals(new int[]{18, 1, 2}, kept.end(0, 0, 4));
        for (int acquired : new int[]{0, 4, 16, 17}) {
            ClusterSession taken = session(false, 1, acquired);
            taken.taken = true;
            assertArrayEquals(new int[]{18, 1}, taken.end(0, 0, 4));
            assertArrayEquals(release, taken.atPowerOff(4));
        }
    }
}
