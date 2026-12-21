package com.byd.extend;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.zip.ZipFile;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static com.byd.extend.CompatibilityBundleExporter.*;
import static org.junit.Assert.*;

public class DolphinEvidenceTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void onlyExactSourcesForTheMatchingAbiAreEligible() {
        List<String> paths = CompatibilityBundleEvidence.dolphinFiles("/system/app/AutoVideo/lib/arm", "arm64-v8a");
        assertTrue(paths.contains("/vendor/lib/hw/audio.primary.trinket.so"));
        assertFalse(paths.contains("/vendor/lib64/hw/audio.primary.trinket.so"));
        assertTrue(allowedDolphinSource("/system/app/AutoVideo/lib/arm/libVehiclePano.so",
                "/system/lib/libVehiclePano.so", paths));
        assertFalse(allowedDolphinSource("/system/bin/autoservice", "/system/lib/libbydauto.so", paths));
        assertFalse(allowedDolphinSource("/system/lib/libVehiclePano.so", "/data/private/libVehiclePano.so", paths));
        assertFalse(allowedDolphinSource("/system/app/Other/Other.apk", "/system/app/Other/Other.apk", paths));
        assertTrue(CompatibilityBundleEvidence.isAudioConfiguration("/vendor/etc/audio/audio_policy_configuration.xml"));
        assertTrue(CompatibilityBundleEvidence.isAudioConfiguration("/vendor/etc/mixer_paths_qrd_convert_i2s.xml"));
        assertFalse(CompatibilityBundleEvidence.isAudioConfiguration("/data/vendor/camera/mixer_paths.xml"));
        assertFalse(CompatibilityBundleEvidence.isAudioConfiguration("/vendor/etc/../mixer_paths.xml"));
        assertFalse(CompatibilityBundleEvidence.isAudioConfiguration("/vendor/etc/mixer_paths.xml.bak"));
        assertFalse(fitsBudget(MAX_FILE_BYTES + 1, 0, MAX_FILE_BYTES, MAX_TOTAL_BYTES));
        assertFalse(fitsBudget(2, MAX_TOTAL_BYTES - 1, MAX_FILE_BYTES, MAX_TOTAL_BYTES));
    }

    @Test public void archiveContainsRealFixtureBytesAndPreservesIndividualFailures() throws Exception {
        String lib = "/system/lib64/libVehiclePano.so";
        String denied = "/system/bin/autoservice";
        String xml = "/vendor/etc/mixer_paths_qrd.xml";
        String redirect = "/vendor/etc/audio_policy_configuration.xml";
        String missing = "/vendor/lib64/hw/audio.primary.trinket.so";
        String apk = "/system/app/VoiceReminder/VoiceReminder.apk";
        File root = temporary.getRoot();
        for (String path : List.of(lib, xml, apk)) {
            File file = new File(root, path.substring(1));
            Files.createDirectories(file.toPath().getParent());
            Files.write(file.toPath(), ("fixture " + path).getBytes(StandardCharsets.UTF_8));
        }
        List<String> paths = CompatibilityBundleEvidence.dolphinFiles("/system/app/AutoVideo/lib/arm64", null);
        paths.add(apk);
        String profile = "camera/legacy-pi-profile.json";
        CollectionEvidence evidence = new CollectionEvidence(null, "64", "", "", "",
                List.of(), List.of(new EvidenceText(profile, "legacy_pi_profile", "fixture",
                        "{\"camera_type\":\"1\"}", null, 0)), paths);
        // The runners expose a local file tree. No connected device, OEM calls or Binder replies.
        File archive = export(root, null, new Identity("extend", "unit", 1, "", "", "", "", "", 29),
                (command, limit) -> {
                    if (command.startsWith("find /vendor/etc "))
                        return CommandResult.success(xml + "\n/vendor/etc/mixer_paths.xml.bak");
                    if (!command.contains("readlink -f ")) return CommandResult.failure("absent", 44);
                    String path = command.split("'")[1];
                    if (path.equals(denied)) return CommandResult.failure("permission denied", 13);
                    if (path.equals(redirect)) return CommandResult.success("/data/private/secrets");
                    return new File(root, path.substring(1)).isFile()
                            ? CommandResult.success(path) : CommandResult.failure("absent", 44);
                }, (command, output, limit) -> {
                    if (!command.startsWith(SentryExportEvidence.STREAM_PREFIX)) return StreamResult.failure("absent", 44, 0);
                    String path = command.split("'")[1];
                    try {
                        long size = Files.copy(new File(root, path.substring(1)).toPath(), output);
                        return StreamResult.success(0, size);
                    } catch (IOException e) { return StreamResult.failure(e.toString(), 1, 0); }
                }, System.currentTimeMillis(), new ExportControl(),
                new CompatibilityExportSpace.Guard(root), evidence);
        try (ZipFile zip = new ZipFile(archive)) {
            JSONArray entries = new JSONObject(new String(zip.getInputStream(zip.getEntry("manifest.json"))
                    .readAllBytes(), StandardCharsets.UTF_8)).getJSONArray("sources");
            assertEquals("1", new JSONObject(new String(zip.getInputStream(zip.getEntry(profile))
                    .readAllBytes(), StandardCharsets.UTF_8)).getString("camera_type"));
            assertEquals(64, find(entries, "fixture").getString("sha256").length());
            for (String path : List.of(lib, xml, apk)) {
                byte[] content = Files.readAllBytes(new File(root, path.substring(1)).toPath());
                assertArrayEquals(content, zip.getInputStream(zip.getEntry("remote" + path)).readAllBytes());
                JSONObject record = find(entries, path);
                assertEquals("included", record.getString("status"));
                assertEquals(content.length, record.getLong("size_bytes"));
                assertEquals(SentryExportEvidence.hex(SentryExportEvidence.digest().digest(content)), record.getString("sha256"));
            }
            assertEquals("permission_denied", find(entries, denied).getString("status"));
            assertEquals("missing", find(entries, missing).getString("status"));
            assertEquals("error", find(entries, redirect).getString("status"));
            assertNull(zip.getEntry("remote" + redirect));
            assertNull(zip.getEntry("remote/vendor/etc/mixer_paths.xml.bak"));
        }
    }

    private static JSONObject find(JSONArray records, String path) throws org.json.JSONException {
        for (int i = 0; i < records.length(); i++) {
            JSONObject record = records.getJSONObject(i);
            if (path.equals(record.getString("source"))) return record;
        }
        throw new AssertionError("missing source " + path);
    }
}
