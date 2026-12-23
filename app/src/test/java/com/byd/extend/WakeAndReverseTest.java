package com.byd.extend;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Parcel;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class WakeAndReverseTest {
    @Test public void shellWakeIdsAreOptionalAndShutdownStillStopsDelivery() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        String turn = GuardRecovery.requestId("turn");
        String avas = GuardRecovery.requestId("avas");
        assertNotEquals(turn, GuardRecovery.requestId("turn"));
        List<String> command = java.util.Arrays.asList(TurnSignalShellMain.ShellBinder.recoveryCommand(10, turn));
        assertEquals("10", command.get(command.indexOf("--user") + 1));
        assertEquals(turn, command.get(command.indexOf(GuardRecovery.EXTRA_REQUEST_ID) + 1));
        android.content.Intent wake = new android.content.Intent(GuardRecovery.ACTION_SHELL_RECOVERY);
        assertEquals("", GuardRecovery.readRequestId(wake));
        assertEquals("", GuardRecovery.readRequestId(wake.putExtra(GuardRecovery.EXTRA_REQUEST_ID, "untrusted")));
        assertEquals(avas, GuardRecovery.readRequestId(wake.putExtra(GuardRecovery.EXTRA_REQUEST_ID, avas)));
        app.getSharedPreferences("settings", 0).edit().putBoolean(GuardRecovery.KEY_USER_SHUTDOWN, true).commit();
        new ShellRecoveryReceiver().onReceive(app, wake);
        assertNull(org.robolectric.Shadows.shadowOf(app).getNextStartedService());
        java.io.File log = new java.io.File(app.getExternalFilesDir(null), "captures/" + AvasRecoveryJournal.FILE_NAME);
        String events = new String(java.nio.file.Files.readAllBytes(log.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(events.contains("shell_recovery_receiver_entered"));
        assertTrue(events.contains("recovery_gate_blocked"));
        assertTrue(events.contains(avas));
        assertFalse(events.contains(turn));
        assertFalse(events.contains("shell_recovery_foreground_started"));
    }

    @Test public void eachAcceptedRequestCarriesItsOwnIdButDoesNotProveServiceEntry() {
        Application app = RuntimeEnvironment.getApplication();
        String[] requests = { GuardRecovery.requestId("turn"), GuardRecovery.requestId("avas"), "" };
        for (String id : requests) {
            android.content.Intent wake = new android.content.Intent(GuardRecovery.ACTION_SHELL_RECOVERY);
            if (!id.isEmpty()) wake.putExtra(GuardRecovery.EXTRA_REQUEST_ID, id);
            new ShellRecoveryReceiver().onReceive(app, wake);
        }
        for (String id : requests) {
            android.content.Intent start = org.robolectric.Shadows.shadowOf(app).getNextStartedService();
            assertNotNull(start);
            assertEquals(CameraHelperService.class.getName(), start.getComponent().getClassName());
            assertEquals(id, GuardRecovery.readRequestId(start));
        }
        assertNull(org.robolectric.Shadows.shadowOf(app).getNextStartedService());
    }

    @Test public void cameraGenerationPrecedesPowerGateInEitherOrder() {
        CameraWakeBoundary fence = new CameraWakeBoundary();
        CameraRuntimeLifetime<Object> lifetime = new CameraRuntimeLifetime<>();
        lifetime.start(() -> {});
        assertFalse(lifetime.updateAwakeSession(489, false));
        fence.screen(489, false, 1);
        fence.power(false, true, 1);
        // Duplicate OFF baseline during startup must not consume the next screen transition.
        assertEquals(-1, fence.screen(489, false, 2));
        assertTrue(lifetime.updateAwakeSession(490, true));
        assertEquals(1, fence.screen(490, true, 2));
        assertEquals(-1, fence.screen(490, true, 2));
        fence.power(true, false, 2);
        fence.screen(490, false, 2);
        assertEquals(2, fence.screen(491, true, 2));
        fence.power(false, true, 2);
        fence.screen(491, false, 3);
        assertEquals(3, fence.screen(492, true, 3));
        fence.power(true, false, 0);
        fence.power(false, true, 0);
        assertEquals(0, fence.screen(493, true, 1));
        assertFalse(CameraWakeBoundary.matches(1, 2, true, 17, 17));
        assertFalse(CameraWakeBoundary.matches(2, 2, true, 16, 17));
        assertFalse(CameraWakeBoundary.matches(2, 2, false, 17, 17));
        assertTrue(CameraWakeBoundary.matches(2, 2, true, 17, 17));
    }

    @Test public void shellWakeRequiresLiveForegroundInstanceAndMonotonicPulse() {
        assertTrue(GuardRecovery.liveForShellWake(true, true, true, 100000, 10000));
        // The turn-signal helper uses the same receiver when its client Binder is gone.
        assertFalse(GuardRecovery.liveForShellWake(false, true, true, 100000, 10000));
        assertFalse(GuardRecovery.liveForShellWake(true, true, true, 100001, 10000));
        assertFalse(GuardRecovery.liveForShellWake(true, true, true, 100, 10000));
        assertFalse(GuardRecovery.liveForShellWake(true, true, true, 100, 0));
        assertFalse(GuardRecovery.liveForShellWake(true, false, true, 100, 90));
        assertFalse(GuardRecovery.liveForShellWake(true, true, false, 100, 90));
        RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0).edit()
                .putLong("service_heartbeat_ms", android.os.SystemClock.elapsedRealtime()).apply();
        assertFalse(CameraHelperService.healthyForPeriodicWake(true));
    }

    @Test public void initialModeSurvivesParcelAndRetainedViewsOnBothDisplays() {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences settings = context.getSharedPreferences("gear-initial-mode", 0);
        ReverseCameraController.saveWidgetVisible(settings, true);
        ReverseCameraController.saveFrontIntegrated(settings, ReverseCameraLayout.REAR_CAMERA_INDEX, true);
        for (int display : new int[]{CameraDisplayTarget.TABLET, CameraDisplayTarget.CLUSTER}) {
            ReverseCameraCompositionView root = new ReverseCameraCompositionView(context);
            root.setDisplayTarget(display);
            for (int gear : new int[]{ReverseGearSessionPolicy.RAW_DRIVE,
                    ReverseGearSessionPolicy.RAW_REVERSE, ReverseGearSessionPolicy.RAW_DRIVE}) {
                ReverseGearSessionPolicy.Decision decision = ReverseGearSessionPolicy.update(
                        new ReverseGearSessionPolicy.State(), true, true, gear, true);
                CameraShellProtocol.ReverseOverlaySpec spec =
                        ReverseCameraController.buildOverlaySpec(context, settings, 17);
                spec.initialMode = spec.initialModeFor(decision.targetMode);
                Parcel parcel = Parcel.obtain();
                try {
                    spec.writeToParcel(parcel);
                    parcel.setDataPosition(0);
                    CameraShellProtocol.ReverseOverlaySpec decoded =
                            CameraShellProtocol.ReverseOverlaySpec.readFromParcel(parcel);
                    assertEquals(0, parcel.dataAvail());
                    root.applyOverlayConfiguration(decoded, decoded.requiresCentralFrontSource());
                    root.setWidgetAvailable(display == CameraDisplayTarget.TABLET);
                    boolean front = gear == ReverseGearSessionPolicy.RAW_DRIVE;
                    assertEquals(front ? ReverseSideSelectorView.MODE_FRONT : ReverseSideSelectorView.MODE_REAR,
                            root.sideMode());
                    assertEquals(front, ReverseCameraController.initiallyActive(4, display,
                            ReverseCameraLayout.VISIBILITY_ALL, decoded.initialMode));
                    assertFalse(ReverseCameraController.initiallyActive(4, display, 0, decoded.initialMode));
                    assertTrue(ReverseCameraController.initiallyActive(1, display,
                            ReverseCameraLayout.VISIBILITY_ALL, decoded.initialMode));
                } finally { parcel.recycle(); }
            }
        }
    }

    @Test public void latestSteeringWinsAndStaleAnglesExpireWhileQueued() {
        ArrayDeque<Runnable> queue = new ArrayDeque<>();
        List<Float> values = new ArrayList<>();
        LatestValueDispatcher<Runnable> receiver = new LatestValueDispatcher<>(queue::add,
                (action, token) -> action.run());
        for (int i = 0; i < 30; i++) {
            ReverseSteeringSample sample = new ReverseSteeringSample(i, -500, 500, 1000);
            receiver.offer(() -> values.add(sample.freshAngle(2250)));
        }
        assertEquals(1, queue.size());
        queue.remove().run();
        assertEquals(29f, values.get(0), 0f);
        assertTrue(Float.isNaN(new ReverseSteeringSample(29, -500, 500, 1000).freshAngle(2251)));
        receiver.offer(() -> fail("a retired receiver cannot deliver steering"));
        receiver.clear();
        queue.remove().run();
    }
}
