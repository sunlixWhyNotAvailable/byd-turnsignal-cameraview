package com.byd.extend;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.zip.*;
import static org.junit.Assert.*;

/** Real files and ZIPs; does not simulate ADB, Binder or Sentry delivery. */
public class LogShareArchiveTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private final DiagnosticLogExporter.Identity identity = new DiagnosticLogExporter.Identity(
            "com.byd.extend", "1.10.2", 132, "BYD", "tablet", "test", "device", "12", 31);

    private File export(File cache, DiagnosticLogExporter.Snapshot snapshot,
            CompatibilityBundleExporter.ExportControl control) throws Exception {
        return DiagnosticLogExporter.export(cache, snapshot, identity, null, null, 123456789L, control);
    }

    private byte[] entry(File archive, String name) throws IOException {
        try (ZipFile zip = new ZipFile(archive); InputStream in = zip.getInputStream(zip.getEntry(name))) {
            return in.readAllBytes();
        }
    }

    @Test public void continuousLogcatExportsRecordedBytesAndOmitsClearedFile() throws Exception {
        File cache = temporary.newFolder("cache");
        File logs = temporary.newFolder("recorder");
        File log = new File(logs, "logcat.txt");
        byte[] recorded = "recorded line\n".getBytes(StandardCharsets.UTF_8);
        Files.write(log.toPath(), recorded);
        final String entryName = "system/logcat-continuous.txt";
        for (String state : new String[]{"included", "partial", "error", "missing"}) {
            if (state.equals("missing")) {
                assertEquals(1, new ContinuousLogcatRecorder(logs, "boot", "test", null).clearStored());
            }
            File archive;
            try (DiagnosticLogExporter.LogcatSnapshot source =
                    new DiagnosticLogExporter.LogcatSnapshot(state.equals("error") ? logs : log)) {
                if (state.equals("included")) Files.write(log.toPath(), recorded, java.nio.file.StandardOpenOption.APPEND);
                if (state.equals("partial")) Files.write(log.toPath(), recorded);
                archive = DiagnosticLogExporter.export(cache, DiagnosticLogExporter.snapshot(), identity,
                        null, null, 123456789L, null, source);
                assertEquals(state.equals("partial") || state.equals("error"), source.failure() != null);
                if (state.equals("partial")) {
                    assertEquals(2L * recorded.length, source.expectedBytes());
                    assertEquals(recorded.length, source.archivedBytes());
                }
            }
            try (ZipFile zip = new ZipFile(archive)) {
                org.json.JSONArray sources = new JSONObject(new String(entry(archive, "manifest.json"),
                        StandardCharsets.UTF_8)).getJSONArray("sources");
                JSONObject record = sources.getJSONObject(sources.length() - 1);
                assertEquals(entryName, record.getString("entry"));
                assertEquals(record.toString(), state, record.getString("status"));
                if (state.equals("included") || state.equals("partial")) assertArrayEquals(recorded, entry(archive, entryName));
                if (state.equals("missing")) assertNull(zip.getEntry(entryName));
                if (state.equals("partial")) assertEquals(recorded.length, record.getLong("dropped_tail_bytes"));
                if (state.equals("error") || state.equals("partial")) assertFalse(record.getString("error").isEmpty());
                else assertTrue(record.isNull("error"));
            }
        }
    }

    @Test public void directCollectionUsesTheBoundAndPreservesReadErrors() throws Exception {
        for (String mode : new String[]{"complete", "short", "denied", "missing", "changed"}) {
            DiagnosticLogExporter.LogcatSnapshot source = new DiagnosticLogExporter.LogcatSnapshot();
            DiagnosticLogExporter.CommandRunner text = command -> {
                if ("id -u".equals(command)) return DiagnosticLogExporter.CommandResult.success("2000\n");
                if (command.startsWith("stat ")) {
                    if ("denied".equals(mode))
                        return DiagnosticLogExporter.CommandResult.failure("Permission denied", "shell_exit_1", 1);
                    if ("missing".equals(mode))
                        return DiagnosticLogExporter.CommandResult.failure("No such file or directory", "shell_exit_1", 1);
                    return DiagnosticLogExporter.CommandResult.success("509:617:4\n");
                }
                return DiagnosticLogExporter.CommandResult.success("system source");
            };
            DiagnosticLogExporter.StreamCommandRunner stream = (command, out) -> {
                if (command.contains("/proc/self/fd/0")) {
                    assertTrue(command.contains("'509:617'"));
                    assertTrue(command.contains("head -c 4 "));
                    if ("changed".equals(mode))
                        return DiagnosticLogExporter.CommandResult.failure("", "shell_exit_1", 1);
                    out.write(new byte["short".equals(mode) ? 2 : 4]);
                } else out.write(1);
                return DiagnosticLogExporter.CommandResult.success("");
            };
            source.prepareDirect(text, stream, null);
            File zip = DiagnosticLogExporter.export(temporary.newFolder(mode), DiagnosticLogExporter.snapshot(),
                    identity, text, stream, 123456789L, null, source);
            JSONObject state = new JSONObject();
            source.recordCoverage(state);
            assertTrue(state.getBoolean("system_logs"));
            assertEquals(!mode.equals("complete") && !mode.equals("missing"), source.failure() != null);
            assertEquals(source.failure() == null ? 0 : 1, state.getInt("system_source_errors"));
            assertEquals(mode.equals("complete") ? 4 : mode.equals("short") ? 2 : 0, source.archivedBytes());
            assertTrue(entry(zip, "system/bydextend_helper.log").length > 0);
            assertEquals(1, entry(zip, "system/dropbox-tombstones.zip").length);
            assertEquals(1, entry(zip, "system/logcat-all.txt").length);
            if (mode.equals("short"))
                assertEquals(2, entry(zip, "system/logcat-continuous.txt").length);
        }
    }

    @Test public void deniedAdbKeepsAppLogsWithActualFailureAndNoSecondProbe() throws Exception {
        File logs = temporary.newFolder();
        Files.write(new File(logs, "diagnostic.jsonl").toPath(), "{}\n".getBytes(StandardCharsets.UTF_8));
        DiagnosticLogExporter.LogcatSnapshot source = new DiagnosticLogExporter.LogcatSnapshot();
        source.prepareDirect(command -> {
            assertEquals("id -u", command);
            return DiagnosticLogExporter.CommandResult.failure("", "authorization_required", -1);
        }, null, null);
        File archive = DiagnosticLogExporter.export(temporary.newFolder(), DiagnosticLogExporter.snapshot(logs),
                identity, null, null, 123456789L, null, source);
        JSONObject state = new JSONObject();
        source.recordCoverage(state);
        assertFalse(state.getBoolean("system_logs"));
        assertTrue(state.getString("adb_error").contains("authorization_required"));
        String manifest = new String(entry(archive, "manifest.json"), StandardCharsets.UTF_8);
        assertTrue(manifest.contains("diagnostic.jsonl"));
        assertTrue(manifest.contains("authorization_required"));
        assertFalse(manifest.contains("adb_not_available"));
    }

    @Test public void cancelledDirectReadNeverPublishesArchive() throws Exception {
        DiagnosticLogExporter.LogcatSnapshot source = new DiagnosticLogExporter.LogcatSnapshot();
        CompatibilityBundleExporter.ExportControl control = new CompatibilityBundleExporter.ExportControl(null);
        source.prepareDirect(cmd -> DiagnosticLogExporter.CommandResult.success(
                "id -u".equals(cmd) ? "2000" : "1:2:100"), (cmd, output) -> {
                    output.write(0);
                    control.cancel();
                    AdbShellStream shell = new AdbShellStream(1, "END:", output, 1024);
                    shell.accept(new AdbPacket(AdbPacket.A_OKAY, 2, 1, new byte[0]));
                    shell.accept(new AdbPacket(AdbPacket.A_WRTE, 2, 1, new byte[128]));
                    return DiagnosticLogExporter.CommandResult.success("");
                }, control);
        File dir = temporary.newFolder();
        assertThrows(CompatibilityBundleExporter.CancellationException.class, () ->
                DiagnosticLogExporter.export(dir, DiagnosticLogExporter.snapshot(), identity,
                        null, null, 123456789L, control, source));
        assertEquals(0, new File(dir, "shared_logs").list().length);
    }

    @Test public void compatibilityRetryUsesCompletionTimeAndProtectsActiveCopy() throws Exception {
        File cache = temporary.newFolder();
        File dir = LogShareFiles.directory(temporary.newFolder(), LogShareFiles.newId());
        File zip = new File(cache, "byd-extend-compatibility-20261214-123000-123.zip");
        Files.copy(export(temporary.newFolder(), DiagnosticLogExporter.snapshot(), null).toPath(), zip.toPath());
        byte[] bytes = Files.readAllBytes(zip.toPath());
        CompatibilityExportArtifacts.completed(zip, 1_000);
        long expiry = CompatibilityExportArtifacts.archiveExpiry(zip);
        assertEquals(901_000L, expiry);
        JSONObject state = new JSONObject().put("destination", "save")
                .put("save_retry_expires_at", expiry).put("compatibility", zip.getName());
        LogShareFiles.retainSaveFailure(state, true, 10_000);
        assertEquals("save_fallback", state.getString("phase"));
        LogShareFiles.write(dir, state);
        JSONObject reopened = LogShareFiles.read(dir);
        LogShareFiles.retainSaveFailure(reopened, false, 750_000);
        assertTrue(LogShareFiles.canRetrySave(reopened, zip, expiry - 1));
        assertFalse(LogShareFiles.canRetrySave(reopened, zip, expiry));
        LogShareFiles.beginSave(reopened, zip, expiry - 1);
        CompatibilityExportArtifacts.sweep(cache, expiry, java.util.Collections.singleton(zip.getAbsolutePath()), line -> {});
        assertFalse(LogShareFiles.expireSaveRetry(dir, reopened, zip, expiry));
        File publicZip = DownloadsArchiveWriter.writeLegacy(temporary.newFolder(), zip, null, (kind, path) -> {});
        CompatibilityExportArtifacts.sweep(cache, expiry, java.util.Collections.emptySet(), line -> {});
        assertFalse(zip.exists());
        assertArrayEquals(bytes, Files.readAllBytes(publicZip.toPath()));
    }

    @Test public void snapshotKeepsWholeRowsAndNextExportKeepsPreviousArchive() throws Exception {
        File logs = temporary.newFolder("logs");
        File file = new File(logs, "guard-camera-session.jsonl");
        Files.write(file.toPath(), "{\"frame\":1}\n{\"frame\":".getBytes(StandardCharsets.UTF_8));
        DiagnosticLogExporter.Snapshot snapshot = DiagnosticLogExporter.snapshot(logs);
        Files.write(file.toPath(), "{\"frame\":1}\n{\"frame\":2}\n".getBytes(StandardCharsets.UTF_8));
        File cache = temporary.newFolder("cache");
        File first = export(cache, snapshot, null);
        assertEquals("{\"frame\":1}\n", new String(entry(first, "logs/" + file.getName()), StandardCharsets.UTF_8));
        JSONObject manifest = new JSONObject(new String(entry(first, "manifest.json"), StandardCharsets.UTF_8));
        assertEquals("partial", manifest.getJSONArray("sources").getJSONObject(0).getString("status"));
        for (int i = 1; i < manifest.getJSONArray("sources").length(); i++) {
            JSONObject source = manifest.getJSONArray("sources").getJSONObject(i);
            assertEquals("unavailable", source.getString("status"));
            assertEquals("adb_not_available", source.getString("error"));
        }
        byte[] original = Files.readAllBytes(first.toPath());
        File second = export(cache, DiagnosticLogExporter.snapshot(logs), null);
        assertNotEquals(first, second);
        assertArrayEquals(original, Files.readAllBytes(first.toPath()));
        assertEquals("{\"frame\":1}\n{\"frame\":2}\n", new String(entry(second, "logs/" + file.getName()), StandardCharsets.UTF_8));
    }

    @Test public void transferredSnapshotPreservesBytesAndPartialSourceEvidence() throws Exception {
        File logs = temporary.newFolder("logs");
        File file = new File(logs, "helper-service-session.jsonl");
        Files.write(file.toPath(), "{\"state\":\"ON\"}\nunfinished".getBytes(StandardCharsets.UTF_8));
        File original = export(temporary.newFolder("source"), DiagnosticLogExporter.snapshot(logs), null);
        File forwarded = export(temporary.newFolder("destination"), new DiagnosticLogExporter.Snapshot(original), null);
        assertArrayEquals(entry(original, "logs/" + file.getName()), entry(forwarded, "logs/" + file.getName()));
        JSONObject manifest = new JSONObject(new String(entry(forwarded, "manifest.json"), StandardCharsets.UTF_8));
        assertEquals("partial", manifest.getJSONArray("sources").getJSONObject(0).getString("status"));
        assertEquals(10, manifest.getJSONArray("sources").getJSONObject(0).getLong("dropped_tail_bytes"));
    }

    @Test public void cancelledPreparationNeverPublishesAnArchive() throws Exception {
        File cache = temporary.newFolder("cancel");
        CompatibilityBundleExporter.ExportControl control = new CompatibilityBundleExporter.ExportControl();
        control.cancel();
        assertThrows(CompatibilityBundleExporter.CancellationException.class,
                () -> export(cache, DiagnosticLogExporter.snapshot(), control));
        assertEquals(0, cache.list().length);
    }

    @Test public void uploadValidationChecksRealZip() throws Exception {
        File valid = temporary.newFile("valid.zip");
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(valid))) {
            out.putNextEntry(new ZipEntry("manifest.json")); out.write("{}".getBytes(StandardCharsets.UTF_8)); out.closeEntry();
        }
        SentryLogUploader.validate(valid);
        File empty = temporary.newFile("empty.zip");
        try (ZipOutputStream ignored = new ZipOutputStream(new FileOutputStream(empty))) { }
        assertThrows(IOException.class, () -> SentryLogUploader.validate(empty));
        Files.write(empty.toPath(), "not a ZIP".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> SentryLogUploader.validate(empty));
    }

    @Test public void uploadPartsJoinedInOrderRestoreTheArchive() throws Exception {
        long limit = 39_000_000L;
        long[][] counts = {{1, 1}, {limit, 1}, {limit + 1, 2}, {300_000_000L, 8}, {1_000_000_000L, 26}};
        for (long[] expected : counts) assertEquals(expected[1], SentryLogUploader.parts(expected[0]));
        File archive = temporary.newFile("large.zip");
        try (RandomAccessFile out = new RandomAccessFile(archive, "rw")) {
            for (long offset : new long[]{0, limit - 1, limit, 2 * limit - 1, 2 * limit, 2 * limit + 4}) {
                out.seek(offset); out.write((int) (offset % 251) + 1);
            }
        }
        java.security.MessageDigest joined = java.security.MessageDigest.getInstance("SHA-256");
        long size = 0;
        assertEquals(3, SentryLogUploader.parts(archive.length()));
        for (int part = 1; part <= 3; part++) {
            byte[] bytes = SentryLogUploader.part(archive, part);
            assertTrue(bytes.length <= limit);
            joined.update(bytes); size += bytes.length;
        }
        java.security.MessageDigest original = java.security.MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(archive)) {
            byte[] buffer = new byte[64 * 1024]; int n;
            while ((n = in.read(buffer)) != -1) original.update(buffer, 0, n);
        }
        assertEquals(archive.length(), size);
        assertArrayEquals(original.digest(), joined.digest());
        assertThrows(IOException.class, () -> SentryLogUploader.part(archive, 4));
    }

    @Test public void partReportKeepsTheGroupAndIdentifiesItsBytes() throws Exception {
        io.sentry.SentryEvent event = SentryLogUploader.event("operation", "Logs", "", true);
        SentryLogUploader.describePart(event, "Logs", 3, 8, 300_000_000L, "abc".getBytes(StandardCharsets.UTF_8));
        assertEquals("Logs (3/8)", event.getMessage().getMessage());
        assertEquals("3/8", event.getTag("upload_part"));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", event.getExtras().get("part_sha256"));
        assertEquals(java.util.Collections.singletonList("manual-diagnostic-upload:operation"), event.getFingerprints());
    }

    private File job(String phase, boolean archive) throws Exception {
        File dir = LogShareFiles.directory(temporary.newFolder(), LogShareFiles.newId());
        LogShareFiles.write(dir, new JSONObject().put("phase", phase).put("ended_at", 5).put("unconfirmed", true));
        if (archive) Files.write(new File(dir, "archive.zip").toPath(), new byte[]{1});
        return dir;
    }

    @Test public void userCommandContinuesOnlyAnUploadThatWaits() throws Exception {
        for (String phase : new String[]{"oversized", "upload_failed"}) {
            File dir = job(phase, true);
            assertTrue(LogShareFiles.resume(dir));
            JSONObject state = LogShareFiles.read(dir);
            assertEquals("uploading", state.getString("phase"));
            assertFalse(state.has("ended_at") || state.has("unconfirmed"));
            assertFalse("a repeated command must not start a second worker", LogShareFiles.resume(dir));
            assertFalse(new File(dir, "retry").exists());
        }
        File waiting = job("offline", true);
        assertFalse(LogShareFiles.resume(waiting));
        assertTrue(new File(waiting, "retry").exists());
        assertThrows(IOException.class, () -> LogShareFiles.resume(job("success", true)));
        File missing = job("upload_failed", false);
        assertThrows(IOException.class, () -> LogShareFiles.resume(missing));
        assertEquals("upload_failed", LogShareFiles.read(missing).getString("phase"));
    }

    @Test public void stopReachesEveryStageWithARunningWorker() throws Exception {
        for (String phase : new String[]{"waiting", "copying", "archiving", "uploading", "offline"}) {
            File dir = job(phase, true);
            LogShareFiles.cancel(dir);
            assertTrue(phase, new File(dir, "cancel").exists());
        }
        for (String phase : new String[]{"upload_failed", "oversized", "success"}) {
            File dir = job(phase, true);
            LogShareFiles.cancel(dir);
            assertFalse(phase, new File(dir, "cancel").exists());
        }
    }

    @Test public void lostUploadStaysRetryableOnlyWhileItsArchiveExists() throws Exception {
        String[][] outcomes = {{"uploading", "upload_failed", "unconfirmed"}, {"offline", "upload_failed", "unconfirmed"},
                {"archiving", "failed", "failed"}};
        for (String[] outcome : outcomes) for (boolean archive : new boolean[]{true, false}) {
            JSONObject state = new JSONObject().put("phase", outcome[0]);
            LogShareFiles.interrupted(job(outcome[0], archive), state);
            assertEquals(outcome[archive ? 1 : 2], state.getString("phase"));
        }
        assertTrue(LogShareFiles.needsArchive("upload_failed"));
    }

    @Test public void reportPreservesCommentWhileTitleUsesUnicodeCodePoints() throws Exception {
        String comment = "😀".repeat(101) + "\nfull diagnostic comment";
        String title = LogShareFiles.title("1.10.2", comment, "Logs");
        assertEquals("BYD Extend 1.10.2 — " + "😀".repeat(100), title);
        io.sentry.SentryEvent event = SentryLogUploader.event("operation", title, comment, false);
        assertEquals(comment, event.getExtras().get("user_comment"));
        assertEquals(title, event.getMessage().getMessage());
        assertEquals("app_only", event.getTag("system_logs"));
        assertEquals("included", SentryLogUploader.event("operation", title, comment, true).getTag("system_logs"));
        assertEquals("BYD Extend 1.10.2 — Logs", LogShareFiles.title("1.10.2", " \n", "Logs"));
    }

    @Test public void operationRecordReopensWithoutLosingInputAndRejectsEscapedDirectory() throws Exception {
        File root = temporary.newFolder("jobs");
        String id = LogShareFiles.newId();
        File dir = LogShareFiles.directory(root, id);
        LogShareFiles.write(dir, new JSONObject().put("id", id).put("comment", "Журнали 😀").put("created_at", 123));
        JSONObject reopened = LogShareFiles.read(LogShareFiles.directory(root, id));
        assertEquals(id, reopened.getString("id"));
        assertEquals("Журнали 😀", reopened.getString("comment"));
        assertEquals(123, reopened.getLong("created_at"));
        assertFalse(new File(dir, "state.json.part").exists());
        assertThrows(IOException.class, () -> LogShareFiles.directory(root, "../outside"));
    }

    @Test public void collectorHeaderLeavesBinaryArchivePayloadUntouched() throws Exception {
        byte[] payload = { 0x50, 0x4b, 3, 4, 0, (byte) 0xff, 10 };
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write("12345\n".getBytes(StandardCharsets.US_ASCII)); bytes.write(payload);
        try (InputStream in = new ByteArrayInputStream(bytes.toByteArray())) {
            assertEquals(12345, LogShareWorker.readCollectorPid(in));
            assertArrayEquals(payload, in.readAllBytes());
        }
        for (String invalid : new String[] { "", "0\n", "-12\n", "999999999999\n", "123" }) {
            assertThrows(IOException.class, () -> LogShareWorker.readCollectorPid(
                    new ByteArrayInputStream(invalid.getBytes(StandardCharsets.US_ASCII))));
        }
    }

    @Test public void downloadCopyPreservesZipAndDoesNotOverwriteAnExistingName() throws Exception {
        File archive = export(temporary.newFolder("download-source"), DiagnosticLogExporter.snapshot(), null);
        byte[] original = Files.readAllBytes(archive.toPath());
        File downloads = temporary.newFolder("downloads");
        File first = DownloadsArchiveWriter.writeLegacy(downloads, archive, null, (kind, path) -> {
            assertTrue(new File(path).isFile());
            if (kind.equals("legacy")) assertTrue(path.endsWith(".zip.part"));
            else { assertEquals("legacy_reservation", kind); assertEquals(0, new File(path).length()); }
        });
        File second = DownloadsArchiveWriter.writeLegacy(downloads, archive, null, (kind, path) -> {});
        assertEquals(archive.getName(), first.getName());
        assertNotEquals(first, second);
        assertTrue(second.getName().endsWith(" (1).zip"));
        assertArrayEquals(original, Files.readAllBytes(first.toPath()));
        assertArrayEquals(original, Files.readAllBytes(second.toPath()));
        assertArrayEquals(original, Files.readAllBytes(archive.toPath()));
        assertEquals(2, downloads.listFiles().length);
    }

    @Test public void realSaveErrorRetainsTheZipAndTheFirstRetryDeadlineAcrossReopen() throws Exception {
        File dir = LogShareFiles.directory(temporary.newFolder("save-retry"), LogShareFiles.newId());
        File archive = export(dir, DiagnosticLogExporter.snapshot(), null);
        byte[] original = Files.readAllBytes(archive.toPath());
        File blocker = temporary.newFile("not-a-directory");
        assertThrows(IOException.class, () -> DownloadsArchiveWriter.writeLegacy(
                new File(blocker, "Download"), archive, null, (kind, path) -> {}));
        JSONObject state = new JSONObject().put("destination", "save").put("created_at", 1);
        LogShareFiles.retainSaveFailure(state, false, 1_000);
        LogShareFiles.write(dir, state);
        JSONObject reopened = LogShareFiles.read(dir);
        assertTrue(LogShareFiles.canRetrySave(reopened, archive, 1_001));
        assertEquals(601_000, reopened.getLong("save_retry_expires_at"));
        LogShareFiles.retainSaveFailure(reopened, false, 2_000);
        assertEquals(601_000, reopened.getLong("save_retry_expires_at"));
        LogShareFiles.beginSave(reopened, archive, 2_001);
        assertFalse(LogShareFiles.expireSaveRetry(dir, reopened, archive, 700_000));
        File saved = DownloadsArchiveWriter.writeLegacy(temporary.newFolder("retry-download"), archive, null, (kind, path) -> {});
        assertArrayEquals(original, Files.readAllBytes(saved.toPath()));
        assertArrayEquals(original, Files.readAllBytes(archive.toPath()));
    }

    @Test public void expiredSaveRetryRemovesOnlyTheTemporaryArchive() throws Exception {
        File dir = LogShareFiles.directory(temporary.newFolder("expiry"), LogShareFiles.newId());
        File archive = export(dir, DiagnosticLogExporter.snapshot(), null);
        File saved = DownloadsArchiveWriter.writeLegacy(temporary.newFolder("public-download"), archive, null, (kind, path) -> {});
        byte[] original = Files.readAllBytes(saved.toPath());
        JSONObject state = new JSONObject().put("destination", "save");
        LogShareFiles.retainSaveFailure(state, false, 1_000);
        LogShareFiles.write(dir, state);
        JSONObject reopened = LogShareFiles.read(dir);
        assertFalse(LogShareFiles.expireSaveRetry(dir, reopened, archive, 600_999));
        assertTrue(LogShareFiles.expireSaveRetry(dir, reopened, archive, 601_000));
        assertEquals("save_expired", LogShareFiles.read(dir).getString("phase"));
        assertFalse(archive.exists());
        assertFalse(LogShareFiles.canRetrySave(reopened, archive, 601_000));
        assertArrayEquals(original, Files.readAllBytes(saved.toPath()));
    }

    @Test public void failedStreamOpeningRemovesItsPartialDownload() throws Exception {
        File downloads = temporary.newFolder("incomplete-download");
        assertThrows(FileNotFoundException.class, () -> DownloadsArchiveWriter.writeLegacy(downloads,
                new File(temporary.getRoot(), "absent.zip"), null, (kind, path) -> {}));
        assertEquals(0, downloads.listFiles().length);
    }

    @Test public void cancellationBeforePublishingRemovesPartialAndReservedName() throws Exception {
        File archive = export(temporary.newFolder("cancel-download-source"), DiagnosticLogExporter.snapshot(), null);
        File downloads = temporary.newFolder("cancel-download");
        CompatibilityBundleExporter.ExportControl control = new CompatibilityBundleExporter.ExportControl();
        assertThrows(CompatibilityBundleExporter.CancellationException.class, () ->
                DownloadsArchiveWriter.writeLegacy(downloads, archive, control, (kind, path) -> {
                    if (kind.equals("legacy_reservation")) control.cancel();
                }));
        assertTrue(archive.isFile());
        assertEquals(0, downloads.listFiles().length);
    }
}
