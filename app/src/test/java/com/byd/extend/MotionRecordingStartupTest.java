package com.byd.extend;

import android.app.Application;
import android.Manifest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 32, manifest = Config.NONE, application = Application.class)
public class MotionRecordingStartupTest {
    @Test public void checkupReportsMissingMicPermissionBeforeCodecSelection() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        List<String> events = new ArrayList<>();
        MotionVideoRecorder recorder = new MotionVideoRecorder(app, events::add);
        MotionConfig config = MotionConfig.parse("{\"audio\":true,\"enabled\":true}");
        IOException failure = assertThrows(IOException.class, () -> recorder.startBuffering(config, true));
        assertTrue(failure.getMessage(), failure.getMessage().contains(app.getPackageName() + " denied "
                + Manifest.permission.RECORD_AUDIO));
        assertFalse(recorder.isBuffering());
        assertTrue(events.isEmpty());

        recorder.startBuffering(config);
        assertEquals(java.util.Collections.singletonList(failure.getMessage()), events);
    }
}
