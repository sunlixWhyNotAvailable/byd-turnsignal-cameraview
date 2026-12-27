package com.byd.extend;

import com.byd.extend.remote.CameraViewingDiagnostics;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class MotionDiagnosticLogTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

    @Test public void exteriorPreparationKeepsTheFinalCauseAndGroupsOnlyEquivalentRetries() {
        var offline = new MotionCameraPreparation.Sample("motion", 0, 0, 1, "");
        var first = MotionDetectorShellMain.RemoteDecision.source(0, offline, 100, 1_101);
        var retry = MotionDetectorShellMain.RemoteDecision.source(0, offline, 100, 1_601);
        assertFalse(first.ready());
        assertEquals("idc_not_ready", first.reason());
        assertEquals(1_001L, first.frameAgeMs());
        assertEquals(first.state("a", 0), retry.state("a", 0));
        assertNotEquals(first.state("a", 0), retry.state("b", 0));

        var avm = new MotionCameraPreparation.Sample("motion", 0, 1, -10011, "");
        var missing = MotionDetectorShellMain.RemoteDecision.source(0, avm, -1, 1_601);
        assertEquals("avm_not_ready", missing.reason());
        assertEquals(-10011, missing.sample().stream());
        assertNotEquals(first.state("a", 0), missing.state("a", 0));
        var recovered = MotionDetectorShellMain.RemoteDecision.source(0, avm, 601, 1_601);
        assertTrue(recovered.ready());
        assertEquals("fresh_frame", recovered.reason());
        assertNotEquals(missing.state("a", 0), recovered.state("a", 0));
    }

    @Test public void recorderStartupContextRetainsOriginalExceptionForExport() {
        NoSuchFileException cause = assertThrows(NoSuchFileException.class,
                () -> Files.size(files.getRoot().toPath().resolve("missing-input")));
        IOException startup = MotionVideoRecorder.encoderStartFailure("createByCodecName", "candidate", cause);
        assertSame(cause, startup.getCause());
        assertTrue(startup.getMessage().contains("stage=createByCodecName codec=candidate"));
        assertTrue(startup.getMessage().contains(cause.toString()));
        assertTrue(CameraViewingDiagnostics.describe(startup).contains("Caused by: " + cause));
    }

    @Test public void ordinaryDetectionLogsOnlyActivityEdgesAndLevelChanges() {
        MotionDetectorShellMain.DetectionLogState state =
                new MotionDetectorShellMain.DetectionLogState();
        assertNull(state.observe(MotionEventPolicy.LEVEL_NONE, false));
        assertEquals("begin", state.observe(1, false));
        assertNull(state.observe(1, false));
        assertEquals("level_change", state.observe(2, false));
        assertEquals("end", state.observe(MotionEventPolicy.LEVEL_NONE, false));
        assertNull(state.observe(MotionEventPolicy.LEVEL_NONE, false));
    }

    @Test public void extendedDetectionKeepsRepeatedActivityAndResetStartsANewWindow() {
        MotionDetectorShellMain.DetectionLogState state =
                new MotionDetectorShellMain.DetectionLogState();
        assertNull(state.observe(MotionEventPolicy.LEVEL_NONE, true));
        assertEquals("begin", state.observe(1, true));
        assertEquals("active", state.observe(1, true));
        assertEquals("active", state.observe(1, true));
        assertEquals("end", state.observe(MotionEventPolicy.LEVEL_NONE, true));

        state.reset();
        assertEquals("state", state.observe(2, false));
        assertNull(state.observe(2, false));
    }
}
