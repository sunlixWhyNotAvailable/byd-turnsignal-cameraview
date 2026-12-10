package com.byd.extend;

import org.junit.Test;
import java.io.File;
import java.nio.file.Files;
import static org.junit.Assert.*;

public class MotionSessionConfigStoreTest {
    @Test public void oemQuotaDoesNotRotateCamerasAndSurvivesCameraOffAndShutdown() throws Exception {
        File root = Files.createTempDirectory("motion-independent-retention").toFile();
        File retentionFile = new File(root, "oem-retention.json");
        try {
            MotionSessionConfigStore store = new MotionSessionConfigStore(root, 10_123);
            MotionSessionConfigStore.Snapshot first = store.write("{\"enabled\":true}");
            MotionConfig changed = MotionConfig.parse("{\"enabled\":true,\"oemCleanup\":true,\"oemQuota\":12}");
            MotionOemRetentionState.from(changed).write(retentionFile, 10_123);
            MotionSessionConfigStore.Snapshot applied = store.write(changed.toJson());
            assertEquals(first.sessionId, applied.sessionId);
            assertEquals(first.config.toJson(), applied.config.toJson());

            assertNull(store.write("{\"oemCleanup\":true,\"oemQuota\":12}"));
            assertNull(new MotionSessionConfigStore(root, 10_123).read());
            MotionOemRetentionState restored = MotionOemRetentionState.read(retentionFile, 10_123);
            assertTrue(restored.active());
            assertEquals(12, restored.limitGb);
            new MotionOemRetentionState(restored.enabled, restored.primarySd, restored.limitGb, true)
                    .write(retentionFile, 10_123);
            MotionOemRetentionState stopped = MotionOemRetentionState.read(retentionFile, 10_123);
            assertFalse(stopped.active());
            assertTrue(stopped.enabled);
            assertEquals(12, stopped.limitGb);
            assertFalse(new File(root, "oem-retention.json.tmp").exists());

            MotionOemRetentionState newOwner = MotionOemRetentionState.read(retentionFile, 10_124);
            assertFalse(newOwner.active());
            assertFalse(newOwner.enabled);
            assertTrue(newOwner.needsRewrite);
            assertTrue(MotionOemRetentionState.read(retentionFile, 10_123).enabled);
            MotionOemRetentionState disabled = new MotionOemRetentionState(false, false, 0, false);
            assertTrue(disabled.sameAs(newOwner));
            disabled.write(retentionFile, 10_124);
            MotionOemRetentionState reopened = MotionOemRetentionState.read(retentionFile, 10_124);
            assertFalse(reopened.needsRewrite);
            assertFalse(reopened.active());
            assertTrue(MotionOemRetentionState.read(retentionFile, 10_123).needsRewrite);
            String current = new String(Files.readAllBytes(retentionFile.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            Files.write(retentionFile.toPath(), new org.json.JSONObject(current).put("version", 2)
                    .toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.io.IOException version = assertThrows(java.io.IOException.class,
                    () -> MotionOemRetentionState.read(retentionFile, 10_123));
            assertTrue(version.getMessage().contains("version=2"));
            Files.write(retentionFile.toPath(), "{broken".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try {
                MotionOemRetentionState.read(retentionFile, 10_123);
                fail("invalid retention state must not enable cleanup");
            } catch (java.io.IOException expected) {
                assertNotNull(expected.getCause());
            }
        } finally {
            Files.deleteIfExists(new File(root, "config.json.tmp").toPath());
            Files.deleteIfExists(new File(root, "config.json").toPath());
            Files.deleteIfExists(new File(root, "oem-retention.json.tmp").toPath());
            Files.deleteIfExists(retentionFile.toPath());
            Files.deleteIfExists(root.toPath());
        }
    }
    @Test public void sensitivityAndModeChangesKeepSessionAcrossReopenButOtherChangesRotateIt() throws Exception {
        File root = Files.createTempDirectory("motion-live-settings-store").toFile();
        try {
            MotionSessionConfigStore store = new MotionSessionConfigStore(root, 10_123);
            MotionSessionConfigStore.Snapshot remoteOnly = store.write(
                    "{\"remoteViewingEnabled\":true,\"lock\":2,\"before\":7}");
            assertEquals(MotionConfig.DEFAULT_RECORDING_SENSITIVITY,
                    remoteOnly.config.recordingSensitivity);
            MotionSessionConfigStore.Snapshot enabled = store.write(
                    "{\"remoteViewingEnabled\":true,\"lock\":2,\"before\":7,\"enabled\":true,\"recordingSensitivity\":0}");
            assertEquals(remoteOnly.sessionId, enabled.sessionId);

            MotionSessionConfigStore afterRestart = new MotionSessionConfigStore(root, 10_123);
            MotionSessionConfigStore.Snapshot reopened = afterRestart.read();
            assertEquals(enabled.sessionId, reopened.sessionId);
            assertEquals(enabled.config.toJson(), reopened.config.toJson());
            assertEquals(0, reopened.config.recordingSensitivity);

            MotionSessionConfigStore.Snapshot sensitivityOnly = afterRestart.write(
                    "{\"remoteViewingEnabled\":true,\"lock\":2,\"before\":7,\"enabled\":true,\"recordingSensitivity\":2}");
            assertEquals(enabled.sessionId, sensitivityOnly.sessionId);
            assertEquals(2, sensitivityOnly.config.recordingSensitivity);
            MotionSessionConfigStore.Snapshot sameValue = afterRestart.write(sensitivityOnly.config.toJson());
            assertEquals(sensitivityOnly.sessionId, sameValue.sessionId);
            assertEquals(sensitivityOnly.config.toJson(), sameValue.config.toJson());
            MotionSessionConfigStore.Snapshot fullChange = afterRestart.write(
                    "{\"remoteViewingEnabled\":true,\"lock\":2,\"before\":7,\"enabled\":true,\"recordingSensitivity\":2,\"quality\":2}");
            assertNotEquals(sensitivityOnly.sessionId, fullChange.sessionId);
            assertEquals(2, fullChange.config.recordingSensitivity);
            MotionSessionConfigStore.Snapshot reopenedSensitivity =
                    new MotionSessionConfigStore(root, 10_123).read();
            assertEquals(fullChange.sessionId, reopenedSensitivity.sessionId);
            assertEquals(2, reopenedSensitivity.config.recordingSensitivity);
        } finally {
            Files.deleteIfExists(new File(root, "config.json.tmp").toPath());
            Files.deleteIfExists(new File(root, "config.json").toPath());
            Files.deleteIfExists(root.toPath());
        }
    }

    @Test public void configSurvivesWorkerRecreationAndChangesSessionAtomically() throws Exception {
        File root = Files.createTempDirectory("motion-config-store").toFile();
        try {
            MotionSessionConfigStore first = new MotionSessionConfigStore(root, 10_123);
            MotionSessionConfigStore.Snapshot saved = first.write(
                    "{\"enabled\":true,\"lock\":2,\"before\":7}");
            assertNotNull(saved);
            assertTrue(MotionDetectorProtocol.validSession(saved.sessionId));
            assertEquals(1, saved.config.lockCondition);

            MotionSessionConfigStore afterRestart = new MotionSessionConfigStore(root, 10_123);
            MotionSessionConfigStore.Snapshot reopened = afterRestart.read();
            assertNotNull(reopened);
            assertEquals(saved.sessionId, reopened.sessionId);
            assertEquals(saved.config.toJson(), reopened.config.toJson());

            MotionSessionConfigStore.Snapshot changed = afterRestart.write(
                    "{\"warning\":true,\"warningWithRecording\":false,\"lock\":0,\"after\":19}");
            assertNotEquals(saved.sessionId, changed.sessionId);
            assertEquals(0, changed.config.lockCondition);
            MotionSessionConfigStore.Snapshot persistedChange = first.read();
            assertEquals(changed.sessionId, persistedChange.sessionId);
            assertEquals(19, persistedChange.config.afterSeconds);
        } finally {
            Files.deleteIfExists(new File(root, "config.json.tmp").toPath());
            Files.deleteIfExists(new File(root, "config.json").toPath());
            Files.deleteIfExists(root.toPath());
        }
    }

    @Test public void chargeEditsKeepPersistedSessionWarmupAndArmedRecordingRevision() throws Exception {
        File root = Files.createTempDirectory("motion-live-charge").toFile();
        try {
            MotionSessionConfigStore store = new MotionSessionConfigStore(root, 10_123);
            org.json.JSONObject settings = new org.json.JSONObject().put("enabled", true).put("lock", 1);
            MotionSessionConfigStore.Snapshot initial = store.write(settings.toString());
            MotionSessionRuntime runtime = new MotionSessionRuntime();
            runtime.configure(initial.sessionId, initial.config);
            runtime.telemetry("epoch", "power", 0, true, 1_000);
            runtime.telemetry("epoch", "lock", 2, true, 1_000);
            long revision = runtime.recordingRevision();

            MotionSessionConfigStore.Snapshot supply = store.write(settings.put("chargeVoltageSource", 2).toString());
            assertEquals(initial.sessionId, supply.sessionId);
            assertEquals(MotionSessionRuntime.Change.NONE, runtime.updateInPlaceConfig(supply.config, 1_500));
            assertEquals(2_000L, runtime.remainingArmDelayMs(1_500));
            assertEquals(MotionSessionRuntime.Change.ARMED, runtime.advance(3_500));

            org.json.JSONObject[] edits = {
                    new org.json.JSONObject().put("chargeSocEnabled", false),
                    new org.json.JSONObject().put("chargeVoltageSource", 0),
                    new org.json.JSONObject().put("chargeVoltageSource", 1),
                    new org.json.JSONObject().put("chargeSocThreshold", 30),
                    new org.json.JSONObject().put("chargeVoltageTenths", 128),
                    new org.json.JSONObject().put("chargeSupplyVoltageTenths", 127),
                    new org.json.JSONObject().put("chargeSocEnabled", true).put("cellularMode", 2)
            };
            for (org.json.JSONObject edit : edits) {
                for (java.util.Iterator<String> keys = edit.keys(); keys.hasNext();) {
                    String key = keys.next();
                    settings.put(key, edit.get(key));
                }
                MotionSessionConfigStore.Snapshot next = store.write(settings.toString());
                assertEquals(initial.sessionId, next.sessionId);
                assertEquals(MotionSessionRuntime.Change.NONE, runtime.updateInPlaceConfig(next.config, 4_000));
                assertTrue(runtime.armed());
                assertEquals(revision, runtime.recordingRevision());
                assertEquals("epoch", runtime.sourceEpoch());
                assertEquals(0, runtime.power());
                assertEquals(2, runtime.lock());
                assertEquals(next.config.toJson(), new MotionSessionConfigStore(root, 10_123).read().config.toJson());
            }
        } finally {
            Files.deleteIfExists(new File(root, "config.json.tmp").toPath());
            Files.deleteIfExists(new File(root, "config.json").toPath());
            Files.deleteIfExists(root.toPath());
        }
    }

    @Test public void persistedConfigCannotBeReadUnderDifferentInstalledOwner() throws Exception {
        File root = Files.createTempDirectory("motion-config-owner").toFile();
        try {
            MotionSessionConfigStore.Snapshot old = new MotionSessionConfigStore(root, 10_123).write("{\"enabled\":true}");
            MotionSessionConfigStore current = new MotionSessionConfigStore(root, 10_124);
            assertNull(current.read());
            MotionSessionConfigStore.Snapshot fresh = current.write(
                    "{\"warning\":true,\"warningWithRecording\":false,\"after\":19}");
            assertNotEquals(old.sessionId, fresh.sessionId);
            assertEquals(19, new MotionSessionConfigStore(root, 10_124).read().config.afterSeconds);
            assertNull(new MotionSessionConfigStore(root, 10_123).read());
        } finally {
            Files.deleteIfExists(new File(root, "config.json.tmp").toPath());
            Files.deleteIfExists(new File(root, "config.json").toPath());
            Files.deleteIfExists(root.toPath());
        }
    }
}
