package com.byd.extend.remote;

import org.json.JSONObject;
import org.junit.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static org.junit.Assert.*;

public class ViewerStopReasonTest {
    @Test public void packagedScriptMatchesServerRevision() throws Exception {
        Path assets = Path.of(System.getProperty("cameraViewerAssets", "src/main/assets"));
        String script = new String(Files.readAllBytes(assets.resolve("camera-view/viewer.js")),
                StandardCharsets.UTF_8);
        Matcher revision = Pattern.compile("(?m)^\\s*const WEB_REVISION = ([1-9][0-9]*);\\s*$")
                .matcher(script);
        assertTrue("Packaged viewer has no declared protocol revision", revision.find());
        assertEquals("Packaged viewer and server are incompatible", ViewerStopReason.WEB_REVISION,
                Integer.parseInt(revision.group(1)));
        assertFalse("Packaged viewer declares multiple protocol revisions", revision.find());
    }

    @Test public void snapshotKeepsDownloadAndAppendTimingsAndRejectsNonNumericInput() throws Exception {
        JSONObject value = new JSONObject().put("reason", "stall").put("lastFirstByteMs", 200)
                .put("lastReceiveMs", 400).put("lastBufferedFragment", 17).put("lastAppendMs", 100)
                .put("lastBufferedAgeMs", 600);
        assertEquals("reason=stall lastFirstByteMs=200 lastReceiveMs=400 lastBufferedFragment=17"
                + " lastAppendMs=100 lastBufferedAgeMs=600", ViewerStopReason.playbackSnapshot(value));
        value.put("lastFirstByteMs", "secret").put("lastReceiveMs", -1).put("lastAppendMs", 0.5);
        assertEquals("reason=stall lastBufferedFragment=17 lastBufferedAgeMs=600",
                ViewerStopReason.playbackSnapshot(value));
    }
    @Test public void snapshotRetainsFrameWatcherAndStallMeasurementsWithoutInventingBytes() throws Exception {
        JSONObject sample = new JSONObject().put("reason", "recovered").put("watcher", 1)
                .put("targetMs", 1793290000000L).put("presentedMs", 1793290000800L)
                .put("lastStallMs", 1800).put("hidden", 0);
        assertEquals("reason=recovered targetMs=1793290000000 presentedMs=1793290000800"
                + " lastStallMs=1800 watcher=1 hidden=0", ViewerStopReason.playbackSnapshot(sample));
        sample.put("watcher", 2).put("targetMs", "secret").put("presentedMs", -1)
                .put("lastStallMs", -1).put("hidden", 2);
        assertEquals("reason=recovered", ViewerStopReason.playbackSnapshot(sample));
    }

    @Test public void retainsCodesWithoutLoggingBrowserMessagesUrlsOrCredentials() throws Exception {
        JSONObject cause = new JSONObject().put("origin", "playback_error").put("category", "hls")
                .put("mediaCode", 3).put("exception", "NotSupportedError")
                .put("hlsType", "mediaError").put("hlsDetails", "bufferAppendError")
                .put("fragment", 7).put("httpStatus", 404)
                .put("url", "https://private.example/?password=secret").put("message", "secret");
        assertEquals("origin=playback_error category=hls exception=NotSupportedError hlsType=mediaError"
                + " hlsDetails=bufferAppendError mediaCode=3 fragment=7 httpStatus=404", ViewerStopReason.describe(cause));
        cause.put("exception", "secret\r\nforged_log").put("fragment", -1).put("httpStatus", "token");
        assertFalse(ViewerStopReason.describe(cause).contains("secret"));
        assertFalse(ViewerStopReason.describe(cause).contains("fragment="));
        assertFalse(ViewerStopReason.describe(cause).contains("httpStatus="));
        assertEquals("origin=pagehide", ViewerStopReason.describe(new JSONObject().put("origin", "pagehide")));
    }

    @Test public void classifiesLegacyCurrentAndStaleMediaWithoutExposingIdentifiers() {
        FragmentedVideoWindow current = new FragmentedVideoWindow();
        FragmentedVideoWindow retired = new FragmentedVideoWindow();
        String playlist = current.getPlaylistPath();
        String serverRevision = " serverRevision=" + ViewerStopReason.WEB_REVISION;
        assertEquals("resource=playlist generation=legacy clientRevision=unknown" + serverRevision,
                ViewerStopReason.mediaRequest("/live.m3u8", playlist, null));
        assertEquals("resource=playlist generation=current clientRevision=2" + serverRevision,
                ViewerStopReason.mediaRequest(playlist, playlist, "2"));
        assertEquals("resource=playlist generation=current clientRevision=2" + serverRevision,
                ViewerStopReason.mediaRequest(playlist.replace("live.m3u8", "live-23.m3u8"), playlist, "2"));
        assertEquals("resource=playlist generation=stale clientRevision=1" + serverRevision,
                ViewerStopReason.mediaRequest(retired.getPlaylistPath(), playlist, "1"));
        assertEquals("resource=init generation=current clientRevision=2" + serverRevision,
                ViewerStopReason.mediaRequest(playlist.replace("live.m3u8", "init.mp4"), playlist, "2"));
        assertEquals("resource=segment generation=current clientRevision=2" + serverRevision,
                ViewerStopReason.mediaRequest(playlist.replace("live.m3u8", "segment/7.m4s"), playlist, "2"));
        assertEquals("resource=playlist generation=none clientRevision=2" + serverRevision,
                ViewerStopReason.mediaRequest(playlist, null, "2"));
        assertEquals("resource=other generation=invalid clientRevision=unknown" + serverRevision,
                ViewerStopReason.mediaRequest("/media/secret/private?password=secret", playlist, "secret\r\nforged"));
    }

    @Test public void browserRevisionIsNumericAndBounded() throws Exception {
        JSONObject cause = new JSONObject().put("origin", "playback_error").put("clientRevision", 2);
        assertEquals("origin=playback_error clientRevision=2", ViewerStopReason.describe(cause));
        for (Object invalid : new Object[] {-1, 2.5, 1_000_001, "secret"}) {
            cause.put("clientRevision", invalid);
            assertEquals("origin=playback_error", ViewerStopReason.describe(cause));
        }
    }

    @Test public void transportMeasurementsPreserveCountsButExcludeUntrustedPayloads() throws Exception {
        JSONObject sample = new JSONObject().put("reason", "stall").put("requests", 93)
                .put("completed", 7).put("aborted", 86).put("receivedBytes", 9924255)
                .put("completedBytes", 1608091).put("ready", 1).put("seeking", 1)
                .put("url", "https://private.example/?token=secret").put("message", "secret");
        assertEquals("reason=stall requests=93 completed=7 aborted=86 receivedBytes=9924255"
                + " completedBytes=1608091 ready=1 seeking=1", ViewerStopReason.transport(sample));
        sample.put("reason", "secret\nforged");
        assertNull(ViewerStopReason.transport(sample));
        sample.put("reason", "progress").put("requests", "secret").put("completed", -1)
                .put("aborted", 1.5).put("receivedBytes", 9_007_199_254_740_992L).put("ready", 5);
        assertEquals("reason=progress completedBytes=1608091 seeking=1", ViewerStopReason.transport(sample));
    }

    @Test public void recoveryMeasurementsRetainActualSpeedAndBoundedPositions() throws Exception {
        JSONObject sample = new JSONObject().put("reason", "recovery")
                .put("bufferedRecoveries", 2).put("missingFragments", 3).put("lastMissingSequence", 103)
                .put("recoveryFromMs", 8020).put("recoveryTargetMs", 12400).put("playbackRatePermille", 1500)
                .put("url", "https://private.example/?token=secret");
        assertEquals("reason=recovery bufferedRecoveries=2 missingFragments=3 lastMissingSequence=103"
                + " recoveryFromMs=8020 recoveryTargetMs=12400 playbackRatePermille=1500",
                ViewerStopReason.transport(sample));
        sample.put("playbackRatePermille", 16001).put("recoveryFromMs", -1).put("lastMissingSequence", "secret");
        assertEquals("reason=recovery bufferedRecoveries=2 missingFragments=3 recoveryTargetMs=12400",
                ViewerStopReason.transport(sample));
    }

    @Test public void playbackSnapshotKeepsFragmentBufferAndRecoveryEvidenceWithoutSecrets() throws Exception {
        JSONObject sample = new JSONObject().put("reason", "http404").put("revision", 3)
                .put("currentMs", 23000).put("bufferAheadMs", 120).put("fragment", 42)
                .put("lastFragment", 41).put("lastLoadMs", 2600).put("lastBytes", 250000)
                .put("lastFragmentAgeMs", 900).put("recoveryAgeMs", 0).put("httpStatus", 404)
                .put("playbackRatePermille", 1500).put("ready", 2).put("seeking", 0).put("pending", 1)
                .put("recovery", "refresh_playlist").put("url", "https://private.example/?token=secret")
                .put("message", "secret\nforged");
        assertEquals("reason=http404 revision=3 currentMs=23000 bufferAheadMs=120 fragment=42"
                + " lastFragment=41 lastLoadMs=2600 lastBytes=250000 lastFragmentAgeMs=900 recoveryAgeMs=0"
                + " httpStatus=404 playbackRatePermille=1500 ready=2 seeking=0 pending=1 recovery=refresh_playlist",
                ViewerStopReason.playbackSnapshot(sample));
    }

    @Test public void playbackSnapshotAcceptsCurrentProgressButRejectsUnknownReasonsAndInvalidMeasurements() throws Exception {
        assertNull(ViewerStopReason.playbackSnapshot(null));
        assertEquals("reason=progress currentMs=12000 edgeMs=14000 lagMs=2000 targetLatencyMs=2000",
                ViewerStopReason.playbackSnapshot(new JSONObject().put("reason", "progress")
                        .put("currentMs", 12000).put("edgeMs", 14000).put("lagMs", 2000)
                        .put("targetLatencyMs", 2000).put("url", "secret")));
        for (String reason : new String[] {"render", "playing", "stall\nsecret"})
            assertNull(ViewerStopReason.playbackSnapshot(new JSONObject().put("reason", reason)));
        JSONObject sample = new JSONObject().put("reason", "stall").put("lastBytes", "secret")
                .put("bufferAheadMs", -1).put("lastLoadMs", 1.5).put("lastFragmentAgeMs", 9_007_199_254_740_992L)
                .put("httpStatus", 600).put("ready", 5).put("seeking", 2).put("pending", -1)
                .put("playbackRatePermille", 16001).put("recovery", "stop\nsecret");
        assertEquals("reason=stall", ViewerStopReason.playbackSnapshot(sample));
        // Native HLS or a failure before the first download has no fragment measurement.
        assertEquals("reason=fatal recovery=stop", ViewerStopReason.playbackSnapshot(
                new JSONObject().put("reason", "fatal").put("recovery", "stop")));
    }
}
