package com.byd.extend;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.nio.file.Files;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** Actual preference/file persistence and policy, with input telemetry; no OEM/Binder substitutes. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class MotionRecordingModeTest {
    private SharedPreferences preferences(String name) {
        SharedPreferences p = RuntimeEnvironment.getApplication().getSharedPreferences(name, Context.MODE_PRIVATE);
        p.edit().clear().commit(); return p;
    }
    private MotionConfig once(long revision) throws Exception {
        return MotionConfig.parse("{\"recordingMode\":1,\"recordingRevision\":" + revision + "}");
    }
    @Test public void migrationAndReopenPreserveExplicitModeAndOtherSettings() {
        SharedPreferences p = preferences("mode-migration");
        p.edit().putBoolean("enabled", true).putInt("before", 23).commit();
        assertEquals(MotionRecordingMode.ALWAYS, MotionRecordingMode.read(p));
        assertTrue(MotionRecordingMode.save(p, MotionRecordingMode.ONCE));
        long revision = p.getLong(MotionRecordingMode.REVISION, -1);
        assertFalse(MotionRecordingMode.save(p, MotionRecordingMode.ONCE));
        p.edit().putBoolean("enabled", false).commit();
        SharedPreferences reopened = RuntimeEnvironment.getApplication().getSharedPreferences("mode-migration", 0);
        assertEquals(MotionRecordingMode.ONCE, MotionRecordingMode.read(reopened));
        assertEquals(revision, reopened.getLong(MotionRecordingMode.REVISION, -1));
        assertEquals(23, reopened.getInt("before", 0));
        assertEquals(MotionRecordingMode.OFF, MotionRecordingMode.read(preferences("mode-default")));
    }
    @Test public void completionCannotEraseANewerSelection() {
        SharedPreferences p = preferences("mode-cas");
        MotionRecordingMode.save(p, MotionRecordingMode.ONCE);
        long old = p.getLong(MotionRecordingMode.REVISION, -1);
        MotionRecordingMode.save(p, MotionRecordingMode.ALWAYS);
        MotionRecordingMode.save(p, MotionRecordingMode.ONCE);
        assertFalse(MotionRecordingMode.complete(p, old));
        assertEquals(MotionRecordingMode.ONCE, MotionRecordingMode.read(p));
        assertTrue(MotionRecordingMode.complete(p, p.getLong(MotionRecordingMode.REVISION, -1)));
        assertFalse(p.getBoolean("enabled", true));
        assertEquals(MotionRecordingMode.OFF, MotionRecordingMode.read(p));
    }
    @Test public void onceSurvivesRestartAndOnlyAnOffThenOnCompletesIt() throws Exception {
        File root = Files.createTempDirectory("recording-cycle").toFile();
        MotionConfig selected = once(7);
        MotionRecordingCycle cycle = new MotionRecordingCycle(root, 10123);
        assertFalse(cycle.power(selected, 1));
        assertFalse(cycle.power(selected, 1));
        assertFalse(cycle.power(selected, -1));
        assertFalse(cycle.power(selected, 0));
        cycle = new MotionRecordingCycle(root, 10123);
        assertFalse(cycle.completed(selected));
        assertFalse(cycle.power(selected, -1));
        assertFalse(cycle.power(selected, 0));
        assertTrue(cycle.power(selected, 1));
        assertTrue(new MotionRecordingCycle(root, 10123).completed(selected));
        assertFalse(cycle.completed(once(8)));
        assertFalse(new MotionRecordingCycle(root, 10124).completed(selected));
        assertFalse(cycle.power(once(8), 1));
        assertFalse(cycle.power(once(8), 0));
        assertTrue(cycle.power(once(8), 1));
    }
    @Test public void consumedRevisionCannotBeRestoredOrRepublishedAsEnabled() throws Exception {
        File root = Files.createTempDirectory("consumed-recording").toFile();
        MotionSessionConfigStore store = new MotionSessionConfigStore(root, 10123);
        MotionConfig selected = once(4);
        store.write(selected.toJson());
        MotionRecordingCycle cycle = new MotionRecordingCycle(root, 10123);
        cycle.power(selected, 0); cycle.power(selected, 1);
        assertNull(new MotionSessionConfigStore(root, 10123).read());
        assertNull(store.write(selected.toJson()));
        assertNotNull(store.write(once(5).toJson()));
    }
    @Test public void modeOnlyChangesRetainSessionAndEffectiveDisableRetainsChoice() throws Exception {
        File root = Files.createTempDirectory("mode-in-place").toFile();
        MotionSessionConfigStore store = new MotionSessionConfigStore(root, 10123);
        MotionSessionConfigStore.Snapshot first = store.write("{\"recordingMode\":2,\"recordingRevision\":1}");
        MotionSessionConfigStore.Snapshot next = store.write(once(2).toJson());
        assertEquals(first.sessionId, next.sessionId);
        assertTrue(next.config.recordingEnabled);
        assertEquals(MotionRecordingMode.ONCE, next.config.withoutMotionDetection().recordingMode);
        assertFalse(next.config.withoutMotionDetection().recordingEnabled);
        assertEquals(next.config.toJson(), MotionConfig.parse(next.config.toJson()).toJson());
    }
    @Test public void realPersistenceFailureRetainsThePrimaryIoCause() throws Exception {
        File blockedRoot = File.createTempFile("cycle-root-is-file", ".tmp");
        MotionRecordingCycle cycle = new MotionRecordingCycle(blockedRoot, 10123);
        java.io.IOException failure = assertThrows(java.io.IOException.class, () -> cycle.power(once(1), 0));
        assertTrue(failure.getMessage().contains("directory"));
        assertFalse(cycle.completed(once(1)));
    }
    @Test public void malformedModeCannotBecomeAlwaysThroughTheLegacyFlag() {
        for (String value : new String[]{"3", "1.5", "\"once\"", "true", "null"})
            assertThrows(IllegalArgumentException.class, () -> MotionConfig.parse("{\"enabled\":true,\"recordingMode\":" + value + "}"));
    }
    @Test public void clearingAppDataDoesNotReuseAConsumedShellRevision() throws Exception {
        SharedPreferences p = preferences("mode-new-installation");
        MotionRecordingMode.save(p, MotionRecordingMode.ONCE);
        long consumed = p.getLong(MotionRecordingMode.REVISION, -1);
        p.edit().clear().commit();
        MotionRecordingMode.save(p, MotionRecordingMode.ONCE);
        assertNotEquals(consumed, p.getLong(MotionRecordingMode.REVISION, -1));
    }
}
