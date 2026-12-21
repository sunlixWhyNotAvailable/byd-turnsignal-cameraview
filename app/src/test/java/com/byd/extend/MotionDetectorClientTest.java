package com.byd.extend;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertFalse;
import org.junit.Test;

public class MotionDetectorClientTest {
    @Test public void staleWorkerIdentityRequiresShellUidExactNameMappedApkAndStartTime() {
        String apk = "/data/app/com.byd.extend-example/base.apk";
        String command = MotionDetectorProtocol.PROCESS_NAME + '\0';
        String uid = "Name:\tbydextend_motion\nUid:\t2000\t2000\t2000\t2000\n";
        String stat = "12433 (bydextend_motion) S 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 12345 20";
        String environment = "CLASSPATH=" + apk + '\0' + "PATH=/system/bin" + '\0';
        String maps = "1000-2000 r--p 00000000 00:01 10 " + apk + " (deleted)\n";
        MotionWorkerRecovery.Identity parsed = MotionWorkerRecovery.Identity.parse(12433, command, uid, stat, environment, maps);
        assertTrue(parsed.pid == 12433 && parsed.start == 12345 && apk.equals(parsed.apk));
        org.junit.Assert.assertNotEquals(parsed, MotionWorkerRecovery.Identity.parse(12433, command, uid,
                stat.replace("12345", "12346"), environment, maps));
        assertThrows(SecurityException.class, () -> MotionWorkerRecovery.Identity.parse(12433, "other\0", uid, stat, environment, maps));
        assertThrows(SecurityException.class, () -> MotionWorkerRecovery.Identity.parse(12433, command, uid.replace("2000", "10181"), stat, environment, maps));
        assertThrows(SecurityException.class, () -> MotionWorkerRecovery.Identity.parse(12433, command, uid, stat, environment, ""));
        assertThrows(SecurityException.class, () -> MotionWorkerRecovery.Identity.parse(12433, command, uid, stat,
                environment.replace("com.byd.extend-", "com.other-"), maps));
        assertThrows(IllegalArgumentException.class, () -> MotionWorkerRecovery.Identity.parse(12433, command, uid, "truncated", environment, maps));
    }
    @Test public void disabledCompletionRequiresEmptySessionAndCannotRetainViewing() throws Exception {
        String disabled = MotionConfig.parse("{}").toJson();
        assertTrue(MotionDetectorClient.validConfiguredSession("", disabled, 0));
        assertFalse(MotionDetectorClient.validConfiguredSession("", disabled, 1));
        assertFalse(MotionDetectorClient.validConfiguredSession("session", disabled, 0));
        assertFalse(MotionDetectorClient.validConfiguredSession(null, disabled, 0));
        assertFalse(MotionDetectorClient.validConfiguredSession("", "{", 0));
        assertFalse(MotionDetectorClient.validConfiguredSession("", disabled, 2));
    }

    @Test public void disabledLaunchChecksProcessAndBothStoresBeforeAcknowledgingIdle() {
        String command = MotionDetectorClient.unlessMotionIdle("start_worker", 10112);
        assertTrue(command.contains("\"ownerUid\":10112,\"enabled\":false"));
        assertTrue(command.contains("! -e " + MotionDetectorProtocol.CONFIG_PATH));
        assertTrue(command.contains("! -e " + MotionDetectorProtocol.STATE_ROOT + "/oem-retention.json"));
        assertTrue(command.contains("! pidof " + MotionDetectorProtocol.PROCESS_NAME));
        assertTrue(command.endsWith("then echo motion_idle; else start_worker; fi"));
    }

    @Test public void enabledCompletionStillRequiresAnAuthenticatedSession() throws Exception {
        String enabled = MotionConfig.parse("{\"warning\":true,\"warningWithRecording\":false}").toJson();
        String session = java.util.UUID.randomUUID().toString().replace("-", "");
        assertFalse(MotionDetectorClient.validConfiguredSession("", enabled, 0));
        assertFalse(MotionDetectorClient.validConfiguredSession("invalid/session", enabled, 0));
        assertTrue(MotionDetectorClient.validConfiguredSession(session, enabled, 0));
        assertTrue(MotionDetectorClient.validConfiguredSession(session, enabled, 1));
    }
    @Test public void replacementRejectsProcessGroupPids() {
        assertThrows(IllegalArgumentException.class,
                () -> MotionDetectorClient.stopObsoleteWorkerCommand(0));
        assertThrows(IllegalArgumentException.class,
                () -> MotionDetectorClient.stopObsoleteWorkerCommand(-1));
    }

    @Test public void failureEvidenceIsReadOnlyScopedAndDistinguishesNewCauses() {
        for (HelperStartupDiagnostics.Helper helper : HelperStartupDiagnostics.Helper.values()) {
            String registration = helper.registrationCheck();
            assertTrue(registration.endsWith("service_unconfirmed; false; fi"));
            assertTrue(registration.contains("child_exit=$?"));
            assertTrue(registration.contains("service_list_exit="));
            String command = helper.snapshotCommand("/data/app/Extend's base.apk");
            assertTrue(command.contains("Extend'\\''s base.apk"));
            assertTrue(command.contains("service check " + helper.service));
            assertTrue(command.contains("command -v"));
            assertTrue(command.contains("tail -c 3072"));
            assertFalse(command.contains("kill "));
            assertFalse(command.contains("rm "));
            String first = HelperStartupDiagnostics.signature("launch", null,
                    new java.io.IOException("denied pid=123 rc=7"), "dead", "ps 123");
            String again = HelperStartupDiagnostics.signature("launch", null,
                    new java.io.IOException("denied pid=789 rc=7"), "missing", "ps 789");
            String changed = HelperStartupDiagnostics.signature("launch", null,
                    new java.io.IOException("denied pid=789 rc=8"), "missing", "ps 789");
            assertNull(helper.repeated(first, "a"));
            assertEquals("a", helper.repeated(again, "b"));
            assertNull(helper.repeated(changed, "c"));
        }
    }

    @Test public void nativeEnvironmentBelongsToTheSpawnedRuntimeAndPathsAreQuoted() {
        String command = MotionDetectorClient.launchCommand("/data/app/Extend's base.apk", 10123,
                "apk:123", "/system/app/Sentry's libraries/arm64", true);
        assertTrue(command.contains("LD_LIBRARY_PATH='/system/app/Sentry'\\''s libraries/arm64:/system/lib64:/vendor/lib64' CLASSPATH='/data/app/Extend'\\''s base.apk' setsid app_process"));
        assertTrue(command.contains(" 10123 'apk:123' </dev/null"));
    }

    @Test public void mediaOnlyLaunchWithoutSentryKeepsAbiAppropriateSystemPaths() {
        String command = MotionDetectorClient.launchCommand("/data/app/base.apk", 10123,
                "apk:123", null, false);
        assertTrue(command.contains("LD_LIBRARY_PATH='/system/lib:/vendor/lib'"));
        assertFalse(command.contains("lib64"));
        assertFalse(command.contains("null:"));
    }
}
