package com.byd.extend;

import org.junit.Test;
import static org.junit.Assert.*;

public class AvasAudioDiagnosticsTest {
    @Test public void explicitExteriorRefusalHasItsOwnMessageUntilRetry() {
        AvasTestFeedback feedback = new AvasTestFeedback();
        feedback.failure("lock", "manual_playback", "exterior_unavailable");
        assertEquals(R.string.avas_exterior_unavailable, feedback.message("lock"));
        feedback.start("lock");
        assertEquals(0, feedback.message("lock"));
        feedback.failure("lock", "manual_playback", "timeout");
        assertEquals(R.string.avas_test_failed, feedback.message("lock"));
    }

    @Test public void manualErrorsAreIndependentAndSurviveAutomaticEvents() {
        AvasTestFeedback feedback = new AvasTestFeedback();
        feedback.failure("lock", "manual_start", "helper_unavailable");
        feedback.failure("engine", "engine_start", "configuration_failed");
        feedback.failure("unlock", "automatic_playback", "helper_unavailable");
        feedback.failure("engine", "engine_toggle", "helper_unavailable");
        feedback.failure("lock", "audition", "other");
        assertEquals(R.string.avas_test_unavailable, feedback.message("lock"));
        assertEquals(R.string.avas_test_failed, feedback.message("engine"));
        assertEquals(0, feedback.message("unlock"));
        feedback.start("engine");
        assertEquals(0, feedback.message("engine"));
        assertEquals(R.string.avas_test_unavailable, feedback.message("lock"));
        feedback.start("lock");
        assertEquals(0, feedback.message("lock"));
        feedback.failure("lock", "manual_playback", "decoder_failed");
        assertEquals(R.string.avas_test_failed, feedback.message("lock"));
    }

    @Test public void importFailureRetainsCausesAndSuppressionsWithoutDocumentIdentity() {
        String uri = "content://private.provider/7/test-user.mp3";
        Throwable primary = new java.io.IOException("open failed " + uri,
                new SecurityException("denied /storage/emulated/0/test-user.mp3",
                        new java.io.IOException("USB /mnt/media_rw/1234/Music folder/secret.wav")));
        primary.addSuppressed(new java.io.IOException("cleanup failed"));
        String trace = AvasImportDiagnostics.describe(primary, uri, "test-user.mp3");
        assertFalse(trace.contains("test-user"));
        assertFalse(trace.contains("Music folder"));
        assertTrue(trace.contains("USB [private path]"));
        assertFalse(trace.contains("private.provider"));
        assertTrue(trace.contains("open failed"));
        assertTrue(trace.contains("SecurityException: denied"));
        assertTrue(trace.contains("Suppressed: java.io.IOException: cleanup failed"));
        assertTrue(trace.contains("  at "));
    }

    @Test public void failureTimelineIsBoundedAndBelongsToOneRequest() {
        AvasAudioDiagnostics.Context first = new AvasAudioDiagnostics.Context(1, "power", "auto", 20, 1, 2);
        AvasAudioDiagnostics.Context second = new AvasAudioDiagnostics.Context(2, "lock", "auto", 20, 3, 4);
        first.record(10, "avas_audio_preparation", "phase", "begin");
        for (int i = 0; i < 48; i++) first.record(20 + i, "avas_route_call", "operation", "route");
        first.record(90, "avas_audio_sample", "head", 100); // Do not retain repeated samples.
        String timeline = first.timeline();
        assertFalse(timeline.contains("avas_audio_preparation"));
        assertFalse(timeline.contains("avas_audio_sample"));
        assertTrue(timeline.contains("20 avas_route_call"));
        assertTrue(timeline.contains("67 avas_route_call"));
        assertEquals("[]", second.timeline());
    }
}
