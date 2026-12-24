package com.byd.extend;

import android.content.ActivityNotFoundException;
import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 29)
public class LogShareRuntimeTest {
    @Test public void onlyMissingPickerOffersDownloadAndRetryReferencesTheOriginalZip() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        LogShareRuntime runtime = LogShareRuntime.get(app);
        ActivityNotFoundException picker = new ActivityNotFoundException("no picker");
        assertFalse(runtime.retainCompatibility(new File(app.getCacheDir(), "missing.zip"), "Compatibility", picker));
        assertEquals(1, picker.getSuppressed().length);
        File cache = new File(app.getCacheDir(), "shared_logs");
        assertTrue(cache.isDirectory() || cache.mkdirs());
        long now = System.currentTimeMillis();
        for (boolean missing : new boolean[]{true, false}) {
            File zip = new File(cache, CompatibilityBundleExporter.archiveName(now++));
            Files.write(zip.toPath(), new byte[]{1, 2, 3});
            CompatibilityExportArtifacts.completed(zip, now);
            assertTrue(runtime.retainCompatibility(zip, "Compatibility", missing
                    ? new ActivityNotFoundException("no picker") : new IOException("write error")));
            LogShareRuntime.Job job = runtime.snapshots().stream()
                    .filter(item -> item.createdAt == CompatibilityExportArtifacts.archiveExpiry(zip)
                            - CompatibilityExportArtifacts.RETENTION_MS).findFirst().get();
            assertEquals("save", job.destination);
            assertEquals(missing ? "save_fallback" : "save_failed", job.phase);
            assertTrue(job.compatibility);
            assertTrue(runtime.canRetrySave(job.id));
            assertEquals(zip, runtime.archive(job.id));
            assertEquals(now + CompatibilityExportArtifacts.RETENTION_MS, job.retryExpiresAt);
            CompatibilityExportArtifacts.completed(zip, now + 100);
            assertFalse(runtime.canRetrySave(job.id));
            assertTrue(zip.exists());
        }
    }

    @Test public void serviceOrTransportAloneDoesNotDetermineArchiveCoverage() throws Exception {
        JSONObject state = new JSONObject().put("phase", "copying").put("guard_available", true);
        assertFalse(new LogShareRuntime.Job(state, null).coverageKnown);
        state.put("guard_available", false).put("collector", "adb").put("phase", "ready")
                .put("system_logs", true).put("system_source_errors", 1);
        LogShareRuntime.Job ready = new LogShareRuntime.Job(state, null);
        assertTrue(ready.coverageKnown && ready.sourceErrors && ready.systemLogs);
    }

    @Test public void truncatedAdbLogcatStopsBeforeAnyDeveloperUpload() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        String id = LogShareFiles.newId();
        File dir = LogShareFiles.directory(app.getFilesDir(), id);
        JSONObject state = new JSONObject().put("id", id).put("destination", "developer")
                .put("system_logs", true).put("logcat_expected", 9).put("logcat_archived", 3)
                .put("logcat_failure", "EOF after 3 bytes");
        LogShareFiles.write(dir, state);
        Files.write(new File(dir, "snapshot.zip").toPath(), new byte[]{1, 2, 3});
        new LogShareWorker(dir).run(false);
        JSONObject result = LogShareFiles.read(dir);
        assertEquals("partial", result.getString("phase"));
        assertTrue(result.getBoolean("system_logs"));
        assertFalse(result.has("upload_at"));
        assertFalse(result.has("event_id"));
        assertEquals(3, new File(dir, "archive.zip").length());
    }

    @Test public void largeArchiveWaitsForConfirmationBeforeAnyUpload() throws Exception {
        File dir = LogShareFiles.directory(RuntimeEnvironment.getApplication().getFilesDir(), LogShareFiles.newId());
        LogShareFiles.write(dir, new JSONObject().put("id", dir.getName()).put("destination", "developer"));
        try (java.io.RandomAccessFile snapshot = new java.io.RandomAccessFile(new File(dir, "snapshot.zip"), "rw")) {
            snapshot.setLength(39_000_001);
        }
        new LogShareWorker(dir).run(false);
        JSONObject state = LogShareFiles.read(dir);
        assertEquals("oversized", state.getString("phase"));
        assertFalse(state.has("upload_at") || state.has("event_id"));
        assertEquals(39_000_001, new File(dir, "archive.zip").length());
        LogShareRuntime.Job job = new LogShareRuntime.Job(state, null);
        assertEquals(2, job.parts);
        assertTrue(job.inProgress);
        assertFalse(job.unfinished);
    }

    @Test public void stopBeforeAResumedUploadSendsNothingAndRemovesTheArchive() throws Exception {
        File dir = LogShareFiles.directory(RuntimeEnvironment.getApplication().getFilesDir(), LogShareFiles.newId());
        LogShareFiles.write(dir, new JSONObject().put("id", dir.getName()).put("destination", "developer")
                .put("phase", "upload_failed").put("part", 3));
        File archive = new File(dir, "archive.zip");
        try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(archive))) {
            out.putNextEntry(new java.util.zip.ZipEntry("manifest.json")); out.closeEntry();
        }
        assertTrue(LogShareFiles.resume(dir));
        LogShareFiles.cancel(dir);
        assertTrue(new File(dir, "cancel").exists());
        new LogShareWorker(dir).run(false);
        JSONObject state = LogShareFiles.read(dir);
        assertEquals("cancelled", state.getString("phase"));
        assertFalse(state.has("event_id"));
        assertFalse(archive.exists());
    }
}
