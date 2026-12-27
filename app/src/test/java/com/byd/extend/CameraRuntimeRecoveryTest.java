package com.byd.extend;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.*;

import android.content.Context;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@org.junit.runner.RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, manifest = Config.NONE, shadows = {HelperBrokerTest.Services.class, CameraRuntimeRecoveryTest.AutoVideo.class},
        application = CameraRuntimeRecoveryTest.App.class)
public final class CameraRuntimeRecoveryTest {
    @org.robolectric.annotation.Implements(value = OemCameraApi.class, isInAndroidSdk = false)
    public static class AutoVideo {
        @org.robolectric.annotation.Implementation
        protected static Bundle captureMetadata(Context context, boolean retry) {
            Bundle result = new Bundle();
            if (retry) {
                Bundle ids = new Bundle();
                ids.putInt("pano_h", 2);
                result.putBundle("ids", ids);
            } else result.putString("error", "map not ready");
            return result;
        }
    }

    public static class App extends android.app.Application {
        @Override public void sendBroadcast(android.content.Intent intent) {
            // Robolectric otherwise loops the package-targeted HUD signal back to Extend.
            if (!DashboardLink.HUD_PACKAGE.equals(intent.getPackage())) super.sendBroadcast(intent);
        }
    }

    private final List<Integer> operations = new ArrayList<>();
    private final List<String> events = new ArrayList<>();
    private boolean failWidgets, expired;
    private int deniedOperation = -1;
    private boolean denyPing;
    private boolean receivedMap;
    private CameraRuntimeClient client;
    private CameraHelperService service;
    private Context app;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        service = Robolectric.buildService(CameraHelperService.class).get();
        Handler handler = new Handler(Looper.getMainLooper());
        CameraHelperMain.HelperBinder helper = new CameraHelperMain.HelperBinder(app, handler, events::add);
        client = helper.cameraRuntime();
        setField(service, "runtimeHandler", handler);
        setField(service, "helper", helper);
        setField(service, "helperRuntimeStarted", true);
        setField(service, "cameraRuntime", client);
        client.setRecoveryListener(() -> callInstanceMethod(service, "reconcileCameraRetry",
                ClassParameter.from(CameraRuntimeClient.class, client)));
        client.setUiState(true, false);
        HelperBrokerTest.Services.guard = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                data.enforceInterface(TurnSignalShellProtocol.DESCRIPTOR);
                if (code == TurnSignalShellProtocol.TX_PING) {
                    if (denyPing) {
                        reply.writeException(new SecurityException("caller uid denied"));
                        return true;
                    }
                    reply.writeNoException();
                    reply.writeInt(TurnSignalShellProtocol.VERSION);
                    reply.writeInt(BuildConfig.VERSION_CODE);
                    reply.writeInt(123);
                    return true;
                }
                if (code != TurnSignalShellProtocol.TX_CAMERA_RUNTIME) return false;
                int op = data.readInt();
                operations.add(op);
                if (op == deniedOperation)
                    TurnSignalShellMain.writeTransactionFailure(code, reply, new SecurityException("denied"));
                else if (expired || failWidgets && op == CameraRuntimeHost.TABLET_WIDGETS_HIDDEN)
                    reply.writeException(new IllegalStateException(expired ? "expired" : "widget error"));
                else {
                    reply.writeNoException();
                    if (op == CameraRuntimeHost.REFRESH_OEM_PACKAGE) {
                        int force = data.readInt();
                        Bundle map = data.readBundle(getClass().getClassLoader()).getBundle("ids");
                        receivedMap = force == 1 && map != null && map.getInt("pano_h") == 2;
                    } else if (op == CameraRuntimeHost.ATTACH) {
                        reply.writeInt(1);
                        reply.writeStrongBinder(new Binder());
                        reply.writeBundle(Bundle.EMPTY);
                    } else if (op == CameraRuntimeHost.SETTINGS) reply.writeBundle(Bundle.EMPTY);
                }
                return true;
            }
        };
    }

    @After public void close() {
        if (client != null) client.detach();
        HelperBrokerTest.Services.guard = null;
    }

    private void advance(long ms) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms));
    }

    private int count(int operation) { return java.util.Collections.frequency(operations, operation); }

    @Test public void widgetFailureDoesNotBreakVisibilityAndOldOwnerCannotTriggerRecovery() {
        failWidgets = true;
        assertTrue(client.connect());
        IBinder owner = client.attachment();
        assertNotNull(owner);
        assertTrue(operations.indexOf(CameraRuntimeHost.TABLET_WIDGETS_HIDDEN)
                < operations.indexOf(CameraRuntimeHost.VISIBILITY));
        client.tabletWidgets();
        assertEquals(1, count(CameraRuntimeHost.STATUS));
        failWidgets = false;
        client.visibility(false);
        assertEquals(3, count(CameraRuntimeHost.TABLET_WIDGETS_HIDDEN));
        client.visibility(true);
        assertEquals(3, count(CameraRuntimeHost.TABLET_WIDGETS_HIDDEN));
        assertSame(owner, client.attachment());
        advance(0);
        assertTrue(events.stream().anyMatch(s -> s.contains("camera_runtime_command_failed_39")
                && s.contains("widget error")));
        expired = true;
        client.tabletWidgets();
        assertNull(client.attachment());
        expired = false;
        advance(2999);
        assertEquals(1, count(CameraRuntimeHost.ATTACH));
        advance(1);
        assertEquals(2, count(CameraRuntimeHost.ATTACH));
        IBinder replacement = client.attachment();
        assertNotNull(replacement);
        ((IBinder.DeathRecipient) owner).binderDied();
        client.acceptPlatformEvent(WAITING, owner);
        advance(3100);
        assertSame(replacement, client.attachment());
        assertFalse(client.recoveryNeeded());
    }

    private static final String WAITING =
            "{\"kind\":\"camera_discovery\",\"ok\":false,\"waiting_app_metadata\":true,\"retained\":true}";

    @Test public void metadataRetryUsesExistingAttachmentAndEndsOnDiscoveryOrDemandLoss() {
        assertTrue(client.connect());
        IBinder owner = client.attachment();
        for (String end : new String[]{"\"ok\":true", "\"ok\":false,\"waiting_app_metadata\":false"}) {
            int before = count(CameraRuntimeHost.REFRESH_OEM_PACKAGE);
            client.acceptPlatformEvent(WAITING, owner);
            advance(1500);
            client.acceptPlatformEvent(WAITING, owner);
            advance(1500);
            assertEquals(before + 1, count(CameraRuntimeHost.REFRESH_OEM_PACKAGE));
            assertTrue(receivedMap);
            assertSame(owner, client.attachment());
            assertTrue(client.recoveryNeeded());
            client.acceptPlatformEvent("{\"kind\":\"camera_discovery\"," + end + "}", owner);
            advance(3100);
            assertFalse(client.recoveryNeeded());
            assertEquals(before + 1, count(CameraRuntimeHost.REFRESH_OEM_PACKAGE));
        }
    }

    @Test public void deniedMetadataRefreshKeepsLiveOwnerAndStopsAutomaticRetries() {
        assertTrue(client.connect());
        IBinder owner = client.attachment();
        client.acceptPlatformEvent(WAITING, owner);
        deniedOperation = CameraRuntimeHost.REFRESH_OEM_PACKAGE;
        advance(6100);
        deniedOperation = -1;
        client.acceptPlatformEvent(WAITING, owner);
        advance(3100);
        assertEquals(2, count(CameraRuntimeHost.REFRESH_OEM_PACKAGE));
        assertSame(owner, client.attachment());
        assertFalse(client.recoveryNeeded());
        client.requestDiscovery();
        client.acceptPlatformEvent(WAITING, owner);
        advance(3100);
        assertEquals(3, count(CameraRuntimeHost.REFRESH_OEM_PACKAGE));
    }

    @Test public void endpointDeathRespectsDisabledFeaturesAndShutdown() {
        assertTrue(client.connect());
        client.setUiState(false, false);
        ((IBinder.DeathRecipient) client.attachment()).binderDied();
        advance(3100);
        assertFalse(client.recoveryNeeded());
        assertEquals(1, count(CameraRuntimeHost.ATTACH));
        client.setUiState(true, false);
        assertTrue(client.connect());
        ((IBinder.DeathRecipient) client.attachment()).binderDied();
        advance(1000);
        app.getSharedPreferences("settings", 0).edit().putBoolean(GuardRecovery.KEY_USER_SHUTDOWN, true).apply();
        advance(3000);
        assertEquals(2, count(CameraRuntimeHost.ATTACH));
    }

    @Test public void deniedGuardPingStopsBeforeAttachAndDoesNotPollAgain() {
        denyPing = true;
        assertFalse(client.connect());
        denyPing = false;
        advance(6100);
        assertFalse(client.recoveryNeeded());
        assertTrue(operations.isEmpty());
        assertTrue(events.stream().anyMatch(s -> s.contains("caller uid denied")));
    }

    @Test public void commandDenialDoesNotScheduleAReconnectLoop() {
        assertTrue(client.connect());
        deniedOperation = CameraRuntimeHost.TABLET_WIDGETS_HIDDEN;
        client.tabletWidgets();
        advance(6000);
        assertNull(client.attachment());
        assertFalse(client.recoveryNeeded());
        assertEquals(1, count(CameraRuntimeHost.ATTACH));
    }

    @Test public void retainedMetadataWaitOnlyRequestsWorkWhileSourceIsNeeded() {
        CameraHelperMain.HelperBinder helper = getField(service, "helper");
        setField(helper, "discoveryError", "metadata missing");
        setField(helper, "waitingAppMetadata", true);
        helper.reportRetainedCameraState(true);
        helper.pauseMetadataRetry();
        helper.reportRetainedCameraState(false);
        advance(0);
        List<String> results = events.stream().filter(s -> s.contains("\"camera_discovery\"")).toList();
        assertEquals(3, results.size());
        assertTrue(results.get(0).contains("\"waiting_app_metadata\":true"));
        assertTrue(results.get(1).contains("\"waiting_app_metadata\":false"));
        assertTrue(results.get(2).contains("\"waiting_app_metadata\":false"));
        assertEquals(CameraHelperMain.DiscoveryResult.WAITING_APP_METADATA, helper.retryCameraDiscovery());
    }

    @Test public void onlySustainedUnshownTriggersProduceOneStallSnapshot() {
        List<String> stalls = new ArrayList<>();
        List<String> timeouts = new ArrayList<>();
        BlindSpotOverlayController blind = new BlindSpotOverlayController(app, new Handler(Looper.getMainLooper()),
                (kind, fields) -> {
                    if ("blind_show_stalled".equals(kind)) stalls.add(java.util.Arrays.toString(fields));
                    if ("overlay_first_frame_timeout".equals(kind)) timeouts.add(java.util.Arrays.toString(fields));
                });
        try {
            RearBlindSettings.setTurnMode(app.getSharedPreferences("settings", 0), RearBlindSettings.ALWAYS);
            Object[] panes = getField(blind, "panes");
            Object left = panes[CameraProfile.REAR_LEFT];
            setField(left, "expected", true);
            setField(left, "target", CameraDisplayTarget.TABLET);
            setField(left, "requestId", 45);
            setField(blind, "helper", getField(service, "helper"));
            setField(blind, "telemetryIssue", null);
            setField(blind, "speedKph", 22f);
            setField(blind, "blink", 2);
            callInstanceMethod(blind, "evaluate");
            advance(2000);
            setField(blind, "reversePriority", true);
            callInstanceMethod(blind, "evaluate");
            advance(3100);
            assertTrue(stalls.isEmpty());
            setField(blind, "reversePriority", false);
            callInstanceMethod(blind, "evaluate");
            advance(1500);
            callInstanceMethod(left, "invalidateVisibilityRequest");
            setField(left, "expected", false);
            callInstanceMethod(blind, "evaluate");
            setField(left, "expected", true);
            callInstanceMethod(blind, "evaluate");
            advance(1499);
            assertTrue(stalls.isEmpty());
            advance(1);
            callInstanceMethod(left, "invalidateVisibilityRequest");
            callInstanceMethod(blind, "evaluate");
            advance(3100);
            assertEquals(1, stalls.size());
            assertTrue(stalls.get(0).contains("request_id, 45"));
            assertTrue(stalls.get(0).contains("stage, surface"));
            assertTrue(stalls.get(0).contains("shell_binder_alive, false"));
            setField(left, "generation", 7);
            BlindSpotOverlayController.FrameFreshness freshness = getField(left, "freshness");
            OverlayFrameArm arm = OverlayFrameArm.create(CameraProfile.REAR_LEFT, 45, 7, freshness.arm());
            callInstanceMethod(blind, "firstFrameTimedOut", ClassParameter.from(OverlayFrameArm.class, arm));
            assertEquals(1, stalls.size());
            assertEquals(1, timeouts.size());
            assertTrue(timeouts.get(0).contains("surface_generation, 7"));
            setField(blind, "blink", 0);
            callInstanceMethod(blind, "evaluate");
            setField(blind, "blink", 2);
            setField(blind, "cameraShellEpoch", 23L);
            callInstanceMethod(blind, "evaluate");
            callInstanceMethod(blind, "cameraShellDied", ClassParameter.from(long.class, 23L));
            callInstanceMethod(blind, "evaluate");
            advance(3100);
            assertEquals(2, stalls.size());
            assertTrue(stalls.get(1).contains("stage, camera_shell_died"));
            assertTrue(stalls.get(1).contains("request_id, 45"));
            assertTrue(stalls.get(1).contains("surface_generation, 7"));
        } finally {
            setField(blind, "helper", null);
            blind.shutdown();
        }
    }
}
