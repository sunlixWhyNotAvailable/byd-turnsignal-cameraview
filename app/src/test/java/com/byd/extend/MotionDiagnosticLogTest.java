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
