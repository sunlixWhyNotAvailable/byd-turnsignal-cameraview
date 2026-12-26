package com.byd.extend;

import android.os.Parcel;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 33)
public class AvasRecoveryControlParcelTest {
    @Test public void readyHeartbeatsAreFilteredBeforeBothJournals() throws Exception {
        android.app.Application app = org.robolectric.RuntimeEnvironment.getApplication();
        java.io.File journal = new java.io.File(app.getExternalFilesDir(null),
                "captures/" + AvasRecoveryJournal.FILE_NAME);
        java.util.List<String> service = new java.util.ArrayList<>();
        AvasRecoveryDaemonController controller = new AvasRecoveryDaemonController(app, (kind, fields) ->
                service.add(new DiagnosticEvent("service", kind, fields).line()), null);
        boolean extended = DiagnosticLogPolicy.extended();
        try {
            DiagnosticLogPolicy.configure(false);
            String beat = "service_heartbeat";
            controller.reportReady(71, false, new AvasRecoveryDaemonProtocol.Control("a", beat, 1));
            controller.reportReady(71, false, new AvasRecoveryDaemonProtocol.Control("b", beat, 1));
            controller.reportReady(71, false, new AvasRecoveryDaemonProtocol.Control("down", "service_not_ready", 1));
            controller.reportReady(71, false, new AvasRecoveryDaemonProtocol.Control("resumed", beat, 1));
            controller.reportReady(71, false, new AvasRecoveryDaemonProtocol.Control("repeat", beat, 1));
            controller.reportReady(71, false, new AvasRecoveryDaemonProtocol.Control("c", "service_start", 1));
            controller.reportReady(72, false, new AvasRecoveryDaemonProtocol.Control("d", beat, 1));
            controller.reportReady(72, true, new AvasRecoveryDaemonProtocol.Control("e", beat, 2));
            DiagnosticLogPolicy.configure(true);
            controller.reportReady(72, true, new AvasRecoveryDaemonProtocol.Control("f", beat, 2));
            controller.reportReady(72, true, new AvasRecoveryDaemonProtocol.Control("g", beat, 2));
            DiagnosticLogPolicy.configure(false);
            controller.reportReady(72, true, new AvasRecoveryDaemonProtocol.Control("h", beat, 2));
            controller.reportReady(72, true, new AvasRecoveryDaemonProtocol.Control("i", beat, 2));
            for (java.util.List<String> lines : java.util.Arrays.asList(service, java.nio.file.Files.readAllLines(journal.toPath()))) {
                java.util.List<String> ids = new java.util.ArrayList<>();
                for (String line : lines) {
                    org.json.JSONObject event = new org.json.JSONObject(line);
                    if ("avas_recovery_daemon_reconcile".equals(event.getString("kind"))) ids.add(event.getString("control_id"));
                }
                assertEquals(java.util.Arrays.asList("a", "down", "resumed", "c", "d", "e", "f", "g", "h"), ids);
            }
        } finally {
            DiagnosticLogPolicy.configure(extended);
        }
    }

    @Test public void sameBuildNumberRequiresCurrentInstalledApk() {
        android.content.SharedPreferences prefs = org.robolectric.RuntimeEnvironment.getApplication()
                .getSharedPreferences("helper_identity", 0);
        String current = "/base.apk:42";
        TurnSignalController.Ping installed = new TurnSignalController.Ping(
                new android.os.Binder(), 74, 143, 7, "", current);
        assertTrue(TurnSignalController.shouldReplaceInstalledHelper(installed, "/base.apk:43", prefs));
        assertTrue(TurnSignalController.shouldReplaceInstalledHelper(installed, "/other.apk:42", prefs));
        prefs.edit().putString("helper_apk_marker", "/old.apk:41").commit();
        assertFalse(TurnSignalController.shouldReplaceInstalledHelper(installed, current, prefs));
        assertTrue(TurnSignalController.shouldReplaceInstalledHelper(
                new TurnSignalController.Ping(installed.binder, 74, 143, 7, ""), current, prefs));
    }

    @Test public void guardReadinessRequiresNewCompatibleProcessEvenAfterServiceMiss() throws Exception {
        LocalAdbClient.Result miss = LocalAdbClient.Result.failed("shell_exit_1",
                "child_pid=8\nservice_list_exit=0\nservice_unconfirmed", 1, "");
        assertFalse(TurnSignalController.shouldAwaitHelperReadiness(
                LocalAdbClient.Result.failed("shell_exit_1", "helper_stop_timeout", 1, "")));
        LocalAdbClient.Result timeout = LocalAdbClient.Result.commandReadTimeout("read timeout", "")
                .withCause(new java.net.SocketTimeoutException("timed out waiting for registration"));
        assertTrue(HelperStartupDiagnostics.canReadEvidence(timeout));
        assertTrue(TurnSignalController.shouldAwaitHelperReadiness(timeout));
        assertFalse(HelperStartupDiagnostics.canReadEvidence(LocalAdbClient.Result.transportUnavailable("offline")));
        assertFalse(HelperStartupDiagnostics.canReadEvidence(
                LocalAdbClient.Result.authorizationRequired("denied", false, "")));
        android.os.Binder binder = new android.os.Binder();
        TurnSignalController.Ping[] probes = {
                TurnSignalController.Ping.failed("helper_unavailable"),
                new TurnSignalController.Ping(binder, 1, 1, 4, "protocol_mismatch"),
                new TurnSignalController.Ping(binder, 2, 2, -1, ""),
                new TurnSignalController.Ping(binder, 2, 2, 7, ""),
                new TurnSignalController.Ping(binder, 2, 2, 8, "")
        };
        long[] time = {0};
        int[] calls = {0};
        assertSame(probes[4], TurnSignalController.awaitHelperReadiness(miss, 7,
                () -> probes[calls[0]++], () -> time[0], ms -> time[0] += ms, () -> true));
        assertEquals(5, calls[0]);
        assertEquals(1000, time[0]);
        time[0] = 0;
        assertNull(TurnSignalController.awaitHelperReadiness(miss, 7, () -> probes[1],
                () -> time[0], ms -> time[0] += ms, () -> true));
        assertEquals(3000, time[0]);
        assertNull(TurnSignalController.awaitHelperReadiness(miss, 7, () -> probes[4],
                () -> time[0], ms -> time[0] += ms, () -> false));
        assertFalse(new AvasRecoveryDaemonController.DaemonPing(binder, 12, "old", "").healthy("current"));
        assertFalse(new AvasRecoveryDaemonController.DaemonPing(binder, 0, "current", "").healthy("current"));
    }

    @Test public void optionalControlMetadataRoundTripsAndAbsentTailRemainsUnknown() {
        Parcel data = Parcel.obtain();
        try {
            data.writeInt(1);
            data.writeInt(0);
            data.writeInt(1);
            new AvasRecoveryDaemonProtocol.Control("operation-7", "user_logcat_toggle", 7L).writeTo(data);
            data.setDataPosition(0);
            assertEquals(1, data.readInt());
            assertEquals(0, data.readInt());
            assertEquals(1, data.readInt());
            AvasRecoveryDaemonProtocol.Control decoded = AvasRecoveryDaemonProtocol.Control.readFrom(data);
            assertEquals("operation-7", decoded.id);
            assertEquals("user_logcat_toggle", decoded.reason);
            assertEquals(7L, decoded.generation);
            assertEquals(0, data.dataAvail());
            AvasRecoveryDaemonProtocol.Control legacy = AvasRecoveryDaemonProtocol.Control.readFrom(data);
            assertEquals("unknown", legacy.id);
            assertEquals("legacy_unknown", legacy.reason);
            assertEquals(-1L, legacy.generation);
        } finally { data.recycle(); }
    }
}
