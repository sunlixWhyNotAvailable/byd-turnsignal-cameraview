package com.byd.extend;

import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.concurrent.Callable;

/** Each manual operation owns its files until its consumer releases them. */
final class LogShareFiles {
    static final long RETENTION_MS = 10 * 60_000L;
    static String newId() { return UUID.randomUUID().toString(); }

    static File directory(File root, String id) throws IOException {
        if (id == null || !id.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
            throw new IOException("Invalid log operation ID");
        File dir = new File(root, id);
        if (!dir.getCanonicalFile().getParentFile().equals(root.getCanonicalFile()))
            throw new IOException("Log operation outside workspace");
        if (!dir.isDirectory()) {
            if (!dir.mkdirs()) throw new IOException("Cannot create log operation directory");
            dir.setReadable(false, false); dir.setWritable(false, false); dir.setExecutable(false, false);
            dir.setReadable(true, true); dir.setWritable(true, true); dir.setExecutable(true, true);
        }
        return dir;
    }

    static JSONObject read(File dir) throws IOException {
        try { return new JSONObject(new String(Files.readAllBytes(new File(dir, "state.json").toPath()), StandardCharsets.UTF_8)); }
        catch (org.json.JSONException e) { throw new IOException("Invalid log operation state", e); }
    }

    static void write(File dir, JSONObject state) throws IOException {
        File part = new File(dir, "state.json.part");
        try (FileOutputStream out = new FileOutputStream(part)) {
            out.write(state.toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        Files.move(part.toPath(), new File(dir, "state.json").toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    static boolean preparing(String phase) {
        return phase.equals("waiting") || phase.equals("copying") || phase.equals("archiving");
    }
    /** "offline" is the countdown before the automatic attempt. */
    static boolean uploading(String phase) { return phase.equals("uploading") || phase.equals("offline"); }
    static boolean active(String phase) { return preparing(phase) || uploading(phase); }
    static boolean needsArchive(String phase) {
        return active(phase) || available(phase) || resumable(phase);
    }

    /** The archive waits for the user: to confirm splitting, or to retry a failed part. */
    static boolean resumable(String phase) {
        return phase.equals("oversized") || phase.equals("upload_failed");
    }

    static boolean failed(String phase) {
        return phase.equals("failed") || phase.equals("upload_failed") || phase.equals("unconfirmed")
                || phase.equals("save_failed") || phase.equals("save_fallback");
    }

    static boolean available(String phase) {
        return phase.equals("ready") || phase.equals("oversized") || phase.equals("partial");
    }

    static boolean holdsSaveRetry(JSONObject state) {
        String phase = state.optString("phase");
        return state.optLong("save_retry_expires_at") > 0
                && (phase.equals("save_failed") || phase.equals("save_fallback") || phase.equals("ready"));
    }

    static boolean canRetrySave(JSONObject state, File archive, long now) {
        return "save".equals(state.optString("destination")) && holdsSaveRetry(state)
                && now < state.optLong("save_retry_expires_at") && archive.isFile();
    }

    static void retainSaveFailure(JSONObject state, boolean missingPicker, long now) throws IOException {
        try {
            if (state.optLong("save_retry_expires_at") == 0)
                state.put("save_retry_expires_at", Math.addExact(now, RETENTION_MS));
            state.put("phase", missingPicker ? "save_fallback" : "save_failed");
        } catch (org.json.JSONException error) { throw new IOException("Cannot retain save retry", error); }
    }

    static void beginSave(JSONObject state, File archive, long now) throws IOException {
        if (!"save".equals(state.optString("destination")) || !archive.isFile())
            throw new IOException("Prepared save archive is unavailable");
        if (state.optLong("save_retry_expires_at") > 0 && now >= state.optLong("save_retry_expires_at"))
            throw new IOException("Prepared save archive retry has expired");
        String phase = state.optString("phase");
        if (!phase.equals("ready") && !phase.equals("partial") && !phase.equals("save_failed") && !phase.equals("save_fallback"))
            throw new IOException("Save is not awaiting a user action: " + phase);
        try { state.put("phase", "copying").put("path", "").put("detail", ""); }
        catch (org.json.JSONException error) { throw new IOException("Cannot begin archive save", error); }
    }

    static boolean expireSaveRetry(File dir, JSONObject state, File archive, long now) throws IOException {
        if (!holdsSaveRetry(state) || now < state.optLong("save_retry_expires_at")) return false;
        try { state.put("phase", "save_expired"); }
        catch (org.json.JSONException error) { throw new IOException("Cannot expire save retry", error); }
        write(dir, state);
        if (archive != null && archive.exists() && !archive.delete())
            throw new IOException("Cannot remove expired save archive");
        cleanupArchive(dir);
        return true;
    }

    /** The worker may be another process, so phase changes and user commands share one file lock. */
    static synchronized <T> T locked(File dir, Callable<T> change) throws Exception {
        try (FileOutputStream lockFile = new FileOutputStream(new File(dir, "transition.lock"), true);
                java.nio.channels.FileLock ignored = lockFile.getChannel().lock()) {
            return change.call();
        }
    }

    private static void mark(File dir, String name) throws IOException {
        try (FileOutputStream marker = new FileOutputStream(new File(dir, name))) { marker.getFD().sync(); }
    }

    /** Asks the running worker to stop; an operation without a worker is finished by its owner. */
    static void cancel(File dir) throws Exception {
        locked(dir, () -> {
            if (active(read(dir).optString("phase"))) mark(dir, "cancel");
            return null;
        });
    }

    /** Continues an upload on the user's command. Returns true when a new worker must be started. */
    static boolean resume(File dir) throws Exception {
        return locked(dir, () -> {
            JSONObject state = read(dir);
            String phase = state.optString("phase");
            if (phase.equals("offline")) { mark(dir, "retry"); return false; }
            // The countdown has just ended or the command was repeated.
            if (uploading(phase)) return false;
            if (!resumable(phase)) throw new IOException("Upload is not waiting for the user: " + phase);
            if (!new File(dir, "archive.zip").isFile()) throw new IOException("Prepared upload archive is missing");
            state.put("phase", "uploading").put("detail", "");
            state.remove("ended_at"); state.remove("unconfirmed");
            write(dir, state);
            return true;
        });
    }

    /** A lost upload keeps its archive, so the user can still retry or stop it. */
    static void interrupted(File dir, JSONObject state) throws org.json.JSONException {
        boolean uploading = uploading(state.optString("phase"));
        state.put("phase", !uploading ? "failed"
                : new File(dir, "archive.zip").isFile() ? "upload_failed" : "unconfirmed");
        if (uploading) state.put("unconfirmed", true);
    }

    static String title(String version, String comment, String fallback) {
        String summary = comment == null ? "" : comment.trim().replaceAll("\\s+", " ");
        if (summary.isEmpty()) summary = fallback;
        int end = summary.offsetByCodePoints(0, Math.min(100, summary.codePointCount(0, summary.length())));
        return "BYD Extend " + version + " — " + summary.substring(0, end);
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int n;
        while ((n = in.read(buffer)) >= 0) out.write(buffer, 0, n);
    }

    static String diagnostic(File dir, String operation, Throwable error) {
        StringWriter trace = new StringWriter();
        error.printStackTrace(new PrintWriter(trace));
        return diagnostic(dir, operation, trace.toString());
    }

    static synchronized String diagnostic(File dir, String operation, String detail) {
        return record(dir, operation, detail, true);
    }

    static synchronized void event(File dir, String operation, String detail) {
        record(dir, operation, detail, false);
    }

    private static String record(File dir, String operation, String detail, boolean error) {
        String safe = detail.replace(BuildConfig.SENTRY_DSN, "[sentry-dsn]")
                .replaceAll("(?i)([?&](?:password|token|key|auth)=[^\\s&]*)", "[redacted]");
        try {
            JSONObject entry = new JSONObject().put("time", System.currentTimeMillis())
                    .put("operation_id", dir.getName()).put("operation", operation).put("detail", safe);
            try (FileOutputStream out = new FileOutputStream(new File(dir, "diagnostic.jsonl"), true)) {
                out.write((entry + "\n").getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
        } catch (Exception secondary) {
            android.util.Log.e("BydExtendLogShare", "Cannot persist diagnostic for " + operation, secondary);
        }
        String message = "id=" + dir.getName() + " operation=" + operation + " " + safe;
        if (error) android.util.Log.e("BydExtendLogShare", message);
        else android.util.Log.i("BydExtendLogShare", message);
        return safe;
    }

    static void cleanupArchive(File dir) {
        for (String name : new String[] { "snapshot.zip", "archive.zip" }) {
            File file = new File(dir, name);
            if (file.exists() && !file.delete()) diagnostic(dir, "cleanup", "Cannot remove " + name);
        }
        File shared = new File(dir, "shared_logs");
        File[] files = shared.listFiles();
        if (files != null) for (File file : files) {
            if (file.isFile() && !file.delete()) diagnostic(dir, "cleanup", "Cannot remove " + file.getName());
        }
    }

    private LogShareFiles() { }
}
