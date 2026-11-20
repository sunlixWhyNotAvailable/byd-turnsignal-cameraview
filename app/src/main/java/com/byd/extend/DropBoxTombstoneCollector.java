package com.byd.extend;

import android.content.Context;
import android.os.DropBoxManager;
import android.os.Looper;
import android.os.Process;
import com.byd.extend.remote.CameraViewingDiagnostics;
import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/** One-shot, read-only ADB export. DropBox's text dump lists binary entries without their data. */
public final class DropBoxTombstoneCollector {
    private static final String TAG = "SYSTEM_TOMBSTONE_PROTO";

    @android.annotation.SuppressLint("MissingPermission") // Actual shell UID is checked below; OEM permission denial is exported with its cause.
    public static void main(String[] args) {
        OutputStream binary = new FileOutputStream(FileDescriptor.out);
        System.setOut(System.err); // Framework initialization must not corrupt the binary archive.
        try (ZipOutputStream zip = new ZipOutputStream(binary)) {
            if (Process.myUid() != 2000) throw new SecurityException("DropBox export requires ADB shell UID");
            JSONObject manifest = new JSONObject().put("tag", TAG).put("uid", Process.myUid())
                    .put("pid", Process.myPid()).put("android_user", Process.myUid() / 100000);
            JSONArray entries = new JSONArray();
            manifest.put("entries", entries);
            try {
                if (Looper.myLooper() == null) Looper.prepare();
                Class<?> activityThread = Class.forName("android.app.ActivityThread");
                Object thread = activityThread.getMethod("systemMain").invoke(null);
                Context system = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
                Context shell = TurnSignalShellMain.shellContext(system);
                manifest.put("attribution", shell.getPackageName());
                if (!"com.android.shell".equals(shell.getPackageName()))
                    throw new SecurityException("DropBox shell Context attribution mismatch");
                DropBoxManager manager = (DropBoxManager) shell.getSystemService(Context.DROPBOX_SERVICE);
                if (manager == null) throw new IllegalStateException("DropBox service unavailable");
                long cursor = 0;
                boolean lostPayload = false;
                while (true) {
                    try (DropBoxManager.Entry entry = manager.getNextEntry(TAG, cursor)) {
                        if (entry == null) break;
                        long timestamp = entry.getTimeMillis();
                        if (timestamp <= cursor) throw new IOException("DropBox cursor did not advance: " + timestamp);
                        JSONObject record = new JSONObject().put("tag", TAG).put("time_ms", timestamp)
                                .put("status", "partial").put("bytes", JSONObject.NULL);
                        entries.put(record);
                        try (InputStream input = entry.getInputStream()) {
                            if (input == null) {
                                lostPayload = true;
                                record.put("status", "payload_lost").put("bytes", 0);
                            } else {
                                String name = TAG + "_" + timestamp + ".pb";
                                record.put("entry", name);
                                record.put("bytes", writePayload(zip, name, input)).put("status", "included");
                            }
                        }
                        cursor = timestamp;
                    }
                }
                manifest.put("method", "DropBoxManager.getNextEntry").put("enumeration_complete", true)
                        .put("status", lostPayload ? "partial" : "complete");
            } catch (Throwable primary) {
                manifest.put("primary_failure", CameraViewingDiagnostics.describe(primary))
                        .put("status", "partial");
                try {
                    String help = dumpHelp();
                    boolean proto = supportsProto(help);
                    String fallbackTag = proto ? TAG : "SYSTEM_TOMBSTONE";
                    String entryName = proto ? "dropbox-limited.pb" : "dropbox-tombstones.txt";
                    manifest.put("fallback_help", help);
                    File stderr = File.createTempFile("extend-dropbox-", ".err", new File("/data/local/tmp"));
                    java.lang.Process dump = null;
                    try {
                        dump = new ProcessBuilder("dumpsys", "dropbox", proto ? "--proto" : "--print", fallbackTag)
                                .redirectError(stderr).start();
                        try (InputStream input = dump.getInputStream()) {
                            manifest.put("fallback_bytes", writePayload(zip, entryName, input));
                        }
                        manifest.put("fallback_exit", dump.waitFor())
                                .put("fallback_method", proto ? "dumpsys --proto" : "dumpsys --print")
                                .put("fallback_tag", fallbackTag).put("fallback_entry", entryName)
                                .put("fallback_limit_per_entry_bytes", proto ? 262144 : JSONObject.NULL)
                                .put("fallback_complete_payloads_guaranteed", false);
                        try (InputStream input = new FileInputStream(stderr)) {
                            writePayload(zip, "fallback-stderr.txt", input);
                        }
                    } finally {
                        if (dump != null) dump.destroy();
                        if (!stderr.delete()) manifest.put("cleanup_failure", "could not remove fallback stderr");
                    }
                } catch (Throwable secondary) {
                    manifest.put("fallback_failure", CameraViewingDiagnostics.describe(secondary));
                }
            }
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (Throwable failure) {
            failure.printStackTrace(System.err);
            System.exit(1);
        }
        System.exit(0);
    }

    private static String dumpHelp() throws Exception {
        java.lang.Process process = new ProcessBuilder("dumpsys", "dropbox", "--help")
                .redirectErrorStream(true).start();
        try (InputStream input = process.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            for (int n; (n = input.read(buffer)) != -1;) {
                if (output.size() + n > 32768) throw new IOException("DropBox help exceeds 32 KiB");
                output.write(buffer, 0, n);
            }
            String help = output.toString("UTF-8");
            int exit = process.waitFor();
            if (exit != 0) throw new IOException("DropBox help failed: exit=" + exit + " output=" + help);
            return help;
        } finally { process.destroy(); }
    }

    static boolean supportsProto(String help) throws IOException {
        if (help.contains("--proto")) return true;
        if (help.contains("--print")) return false;
        throw new IOException("DropBox exposes no supported dump format: " + help);
    }

    static long writePayload(ZipOutputStream zip, String name, InputStream input) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        long bytes = 0;
        byte[] buffer = new byte[64 * 1024];
        Throwable primary = null;
        try {
            int count;
            while ((count = input.read(buffer)) != -1) {
                zip.write(buffer, 0, count);
                bytes += count;
            }
        } catch (IOException | RuntimeException | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            try { zip.closeEntry(); }
            catch (IOException cleanup) {
                if (primary == null) throw cleanup;
                primary.addSuppressed(cleanup);
            }
        }
        return bytes;
    }

    static String command(String apkPath) {
        return "CLASSPATH='" + apkPath.replace("'", "'\\''") + "' app_process /system/bin "
                + DropBoxTombstoneCollector.class.getName()
                + " 2>/data/local/tmp/bydextend-dropbox-export.err";
    }
}
