package com.byd.extend;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import androidx.core.content.ContextCompat;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;

/** Application-scoped UI observer and owner of manual exports; never owns camera runtimes. */
public final class LogShareRuntime {
    private static LogShareRuntime instance;
    public static synchronized LogShareRuntime get(Context context) {
        if (instance == null) instance = new LogShareRuntime(context.getApplicationContext());
        return instance;
    }
    private final Context context;
    private final File root;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService preparation = Executors.newSingleThreadExecutor(r -> new Thread(r, "log-share-prepare"));
    private final ExecutorService jobs = Executors.newCachedThreadPool(r -> new Thread(r, "log-share-job"));
    private final CopyOnWriteArrayList<Runnable> observers = new CopyOnWriteArrayList<>();
    private final Map<String, JSONObject> states = new LinkedHashMap<>();
    private final Map<String, JSONObject> ui = new HashMap<>();
    private final Set<String> fetching = new HashSet<>();
    private final Set<String> handoffs = new HashSet<>();
    private final Set<String> saves = new HashSet<>();
    private final Runnable retryCleanup = () -> jobs.execute(this::cleanupReleased);
    private boolean loading = true;
    private volatile boolean dialogOpen;
    private volatile boolean saveOnly;
    private volatile boolean modalVisible;
    private java.lang.ref.WeakReference<AsyncServiceLog> activityLog = new java.lang.ref.WeakReference<>(null);

    void setActivityLog(AsyncServiceLog log) { activityLog = new java.lang.ref.WeakReference<>(log); }

    private LogShareRuntime(Context context) {
        this.context = context;
        root = new File(context.getFilesDir(), "log_share");
        jobs.execute(this::load);
    }

    public synchronized List<Job> snapshots() {
        List<Job> result = new ArrayList<>();
        for (JSONObject state : states.values()) result.add(new Job(state, ui.get(state.optString("id"))));
        return result;
    }
    public boolean isDialogOpen() { return dialogOpen; }
    public boolean isSaveOnly() { return saveOnly; }
    public synchronized boolean isLoaded() { return !loading; }
    public void setModalVisible(boolean value) { modalVisible = value; }
    public boolean isModalVisible() { return modalVisible || dialogOpen; }
    public synchronized boolean hasPreparation() {
        return states.values().stream().anyMatch(s -> LogShareFiles.preparing(s.optString("phase")));
    }
    public void open(boolean saveOnly) {
        this.saveOnly = saveOnly; dialogOpen = true;
        jobs.execute(() -> { cleanupReleased(); refresh(true); observeActiveJobs(); }); changed();
    }
    public void closeDialog() { dialogOpen = false; changed(); }
    public void observe(Runnable listener) { observers.add(listener); }
    public void removeObserver(Runnable listener) { observers.remove(listener); }
    private void changed() { main.post(() -> observers.forEach(Runnable::run)); }

    public synchronized long cooldownSeconds() {
        long latest = 0, now = SystemClock.elapsedRealtime();
        for (JSONObject state : states.values()) {
            // A later value was recorded before the last reboot.
            if (state.optLong("upload_at") <= now) latest = Math.max(latest, state.optLong("upload_at"));
        }
        return latest == 0 ? 0 : Math.max(0, (latest + 30_000 - now + 999) / 1000);
    }
    public synchronized boolean canPrepare() {
        return !loading && states.values().stream().noneMatch(s -> LogShareFiles.preparing(s.optString("phase"))
                || s.optString("phase").equals("oversized") || s.optString("phase").equals("partial"));
    }
    public synchronized boolean canSend() {
        return canPrepare() && cooldownSeconds() == 0 && states.values().stream().noneMatch(s ->
                LogShareFiles.uploading(s.optString("phase")) || s.optString("phase").equals("upload_failed"));
    }
    synchronized boolean active() { return states.values().stream().anyMatch(s -> LogShareFiles.active(s.optString("phase"))); }

    public synchronized void begin(String destination, String comment, String fallbackTitle) {
        if (!canPrepare() || (destination.equals("developer") && !canSend())) return;
        String id = LogShareFiles.newId();
        try {
            File dir = LogShareFiles.directory(root, id);
            JSONObject state = new JSONObject().put("id", id).put("destination", destination)
                    .put("comment", comment).put("title", LogShareFiles.title(BuildConfig.VERSION_NAME, comment, fallbackTitle))
                    .put("created_at", System.currentTimeMillis()).put("started_at", SystemClock.elapsedRealtime())
                    .put("phase", "waiting").put("app_boot", appBootCount());
            LogShareFiles.write(dir, state);
            states.put(id, state); ui.put(id, new JSONObject());
            ContextCompat.startForegroundService(context, new Intent(context, LogShareService.class));
            dialogOpen = false;
            jobs.execute(this::cleanupReleased);
            preparation.execute(() -> prepare(id));
        } catch (Exception error) { failure(id, "start", error); }
        changed();
    }

    private void prepare(String id) {
        try {
            File dir = LogShareFiles.directory(root, id);
            CountDownLatch flushed = new CountDownLatch(2);
            CameraHelperService.flushExistingLogs(flushed::countDown);
            AsyncServiceLog log = activityLog.get();
            if (log == null) flushed.countDown(); else log.flush(flushed::countDown);
            if (!flushed.await(5, TimeUnit.SECONDS)) LogShareFiles.diagnostic(dir, "flush", "Existing service journal flush not confirmed within 5000ms");
            JSONObject state = LogShareFiles.read(dir);
            state.put("phase", "copying"); writeState(dir, state);
            CompatibilityBundleExporter.ExportControl control = new CompatibilityBundleExporter.ExportControl(progress -> {
                try {
                    state.put("bytes", progress.bytes).put("total", progress.totalBytes).put("path", progress.currentPath);
                    writeState(dir, state);
                } catch (Exception e) { LogShareFiles.diagnostic(dir, "snapshot_progress", e); }
            }, () -> new File(dir, "cancel").exists());
            IBinder helper = null;
            try {
                TurnSignalController.Ping ping = TurnSignalController.probeGuard();
                if (ping.healthy()) helper = ping.binder;
                else LogShareFiles.diagnostic(dir, "helper_ping", ping.diagnostic(-1));
            } catch (Exception unavailable) { LogShareFiles.diagnostic(dir, "helper_lookup", unavailable); }
            state.put("guard_available", helper != null);
            DiagnosticLogExporter.Snapshot sources = DiagnosticLogExporter.snapshot(context);
            File appArchive;
            if (helper != null) {
                state.put("collector", "guard");
                appArchive = DiagnosticLogExporter.export(dir, sources, DiagnosticLogExporter.deviceIdentity(),
                        null, null, state.getLong("created_at"), control);
            } else {
                DiagnosticLogExporter.LogcatSnapshot logcat = new DiagnosticLogExporter.LogcatSnapshot();
                appArchive = DiagnosticLogExporter.exportDirect(context, dir, sources, state.getLong("created_at"),
                        control, logcat);
                logcat.recordCoverage(state);
                state.put("collector", state.has("adb_error") ? "app" : "adb");
                if (state.has("adb_error")) LogShareFiles.diagnostic(dir, "adb_probe", state.getString("adb_error"));
                if (logcat.failure() != null) state.put("logcat_failure",
                        LogShareFiles.diagnostic(dir, "read_continuous_logcat", logcat.failure()));
                LogShareFiles.event(dir, "collection", "collector=" + state.getString("collector")
                        + " adb_uid=" + state.optString("adb_uid", "unavailable")
                        + " system_source_errors=" + state.getInt("system_source_errors"));
            }
            File snapshot = new File(dir, "snapshot.zip");
            if (!appArchive.renameTo(snapshot)) throw new IOException("Cannot prepare snapshot descriptor");
            CompatibilityBundleExporter.checkCancelled(control);
            writeState(dir, state);
            if (helper != null) {
                // Persist the handoff before IPC: a lost reply must never start a duplicate upload.
                synchronized (this) { handoffs.add(id); }
                writeUi(id, "remote", true);
                CompatibilityBundleExporter.checkCancelled(control);
                JSONObject remote = LogShareShellClient.call(helper, LogShareShellHost.START, id, state, snapshot, null);
                writeRemoteState(dir, remote);
                if (new File(dir, "cancel").exists())
                    LogShareShellClient.call(helper, LogShareShellHost.CANCEL, id, null, null, null);
                if (!snapshot.delete()) LogShareFiles.diagnostic(dir, "snapshot_cleanup", "Snapshot descriptor transferred; local file retained");
            } else {
                jobs.execute(() -> {
                    try { new LogShareWorker(dir).run(false); }
                    catch (Exception error) { failure(id, "app_worker", error); }
                    finally { refresh(false); }
                });
            }
        } catch (Exception error) { failure(id, "prepare", error); }
        finally { synchronized (this) { handoffs.remove(id); } }
    }

    void refresh(boolean includeUnconfirmed) {
        for (Job job : snapshots()) {
            try {
                synchronized (this) { if (handoffs.contains(job.id)) continue; }
                File dir = LogShareFiles.directory(root, job.id);
                boolean localAction;
                synchronized (this) { localAction = ui.getOrDefault(job.id, new JSONObject()).optBoolean("local_action"); }
                if (job.remote && !localAction && (job.active || (includeUnconfirmed && job.phase.equals("unconfirmed")))) {
                    IBinder helper = LogShareShellClient.available();
                    if (helper == null) throw new IOException("Log share helper unavailable; remote outcome unknown");
                    JSONObject remote = LogShareShellClient.call(helper, LogShareShellHost.STATUS, job.id, null, null, null);
                    writeRemoteState(dir, remote);
                } else if ((!job.remote || localAction) && job.active) {
                    publish(job.id, LogShareFiles.read(dir));
                }
                Job current = find(job.id);
                if (current != null && !current.compatibility && LogShareFiles.available(current.phase)
                        && !archive(job.id).isFile()) fetchArchive(current);
            } catch (Exception error) { failure(job.id, "status", error); }
        }
        changed();
    }

    private void fetchArchive(Job job) throws Exception {
        synchronized (this) { if (!fetching.add(job.id)) return; }
        try {
            File dir = LogShareFiles.directory(root, job.id);
            File target = archive(job.id);
            File part = new File(target.getPath() + ".part");
            if (job.remote) {
                LogShareShellClient.call(LogShareShellClient.available(), LogShareShellHost.ARCHIVE,
                        job.id, null, null, part);
            } else try (InputStream in = new FileInputStream(new File(dir, "archive.zip"));
                        OutputStream out = new FileOutputStream(part)) { LogShareFiles.copy(in, out); }
            // The user may have confirmed sending or cancelled while a large archive was being copied.
            Job current = find(job.id);
            if (current == null || !LogShareFiles.available(current.phase)) {
                if (!part.delete()) LogShareFiles.diagnostic(dir, "cleanup", "Cannot remove unused archive copy");
            } else if (!part.renameTo(target)) throw new IOException("Cannot publish shared archive");
        } finally { synchronized (this) { fetching.remove(job.id); } }
    }

    public synchronized Job find(String id) {
        JSONObject state = states.get(id);
        return state == null ? null : new Job(state, ui.get(id));
    }
    // The compatibility exporter owns the original cache file and its fixed completion deadline.
    boolean retainCompatibility(File archive, String title, Throwable error) {
        String id = LogShareFiles.newId();
        try {
            File dir = LogShareFiles.directory(root, id);
            long expiry = CompatibilityExportArtifacts.archiveExpiry(archive);
            if (expiry <= System.currentTimeMillis()) throw new IOException("Compatibility ZIP missing or expired");
            boolean missingPicker = error instanceof android.content.ActivityNotFoundException;
            long now = SystemClock.elapsedRealtime();
            JSONObject state = new JSONObject().put("id", id).put("destination", "save")
                    .put("title", title).put("compatibility", archive.getName())
                    .put("created_at", expiry - CompatibilityExportArtifacts.RETENTION_MS)
                    .put("started_at", now).put("ended_at", now).put("bytes", archive.length())
                    .put("save_retry_expires_at", expiry).put("download_only", missingPicker)
                    .put("detail", LogShareFiles.diagnostic(dir, "compatibility_save", error));
            LogShareFiles.retainSaveFailure(state, missingPicker, System.currentTimeMillis());
            writeState(dir, state);
            scheduleRetryCleanup();
            return true;
        } catch (Exception secondary) {
            error.addSuppressed(secondary);
            android.util.Log.e("BydExtendLogShare", "Could not retain compatibility archive", error);
            return false;
        }
    }

    public synchronized File archive(String id) throws IOException {
        JSONObject state = states.get(id);
        if (state == null) throw new IOException("Log operation missing");
        File file = archiveFile(LogShareFiles.directory(root, id), state);
        if (file == null) throw new IOException("Compatibility ZIP missing or expired");
        return file;
    }
    public boolean archiveReady(String id) {
        try { return archive(id).isFile(); } catch (IOException ignored) { return false; }
    }

    public synchronized boolean canRetrySave(String id) {
        JSONObject state = states.get(id);
        try { return state != null && !saves.contains(id)
                && LogShareFiles.canRetrySave(state, archive(id), System.currentTimeMillis()); }
        catch (IOException error) { android.util.Log.e("BydExtendLogShare", "Cannot inspect save retry " + id, error); return false; }
    }

    public void retrySave(String id) {
        jobs.execute(() -> {
            try {
                synchronized (this) {
                    if (!canRetrySave(id)) return;
                    File dir = LogShareFiles.directory(root, id);
                    JSONObject state = LogShareFiles.read(dir);
                    state.put("phase", state.optBoolean("download_only") ? "save_fallback" : "ready");
                    writeUi(id, "handled", false); writeUi(id, "hidden", false);
                    writeState(dir, state);
                }
                scheduleRetryCleanup();
            } catch (Exception error) { saveFailed(id, error, false); }
        });
    }

    public void savePickerUnavailable(String id, Throwable error) { saveFailed(id, error, true); }

    public void saveFailed(String id, Throwable error, boolean missingPicker) {
        setUi(id, "local_action", true);
        jobs.execute(() -> {
            try {
                File dir = LogShareFiles.directory(root, id);
                JSONObject state = LogShareFiles.read(dir);
                LogShareFiles.retainSaveFailure(state, missingPicker, System.currentTimeMillis());
                if (missingPicker && state.has("compatibility")) state.put("download_only", true);
                // Release old staging before publishing a new action the user can confirm.
                try { release(id); } catch (Exception cleanup) { error.addSuppressed(cleanup); }
                state.put("ended_at", SystemClock.elapsedRealtime())
                        .put("detail", LogShareFiles.diagnostic(dir, missingPicker ? "save_picker" : "save", error));
                synchronized (this) {
                    releaseCompatibility(id);
                    saves.remove(id);
                    writeState(dir, state);
                }
            } catch (Exception secondary) {
                synchronized (this) { releaseCompatibility(id); saves.remove(id); }
                error.addSuppressed(secondary); android.util.Log.e("BydExtendLogShare", "Cannot retain archive save " + id, error);
            } finally {
                changed(); scheduleRetryCleanup();
            }
        });
    }

    private synchronized JSONObject beginSave(String id) throws Exception {
        if (saves.contains(id)) return null;
        File dir = LogShareFiles.directory(root, id);
        JSONObject state = LogShareFiles.read(dir);
        File source = archive(id);
        if (state.has("compatibility")) CompatibilityExportArtifacts.protect(source);
        try {
            LogShareFiles.beginSave(state, source, System.currentTimeMillis());
            writeUi(id, "local_action", true);
            writeState(dir, state);
            saves.add(id);
        } catch (Exception failure) {
            if (state.has("compatibility")) CompatibilityExportArtifacts.unprotect(source);
            throw failure;
        }
        return state;
    }

    public void saveToDownloads(String id) {
        final JSONObject state;
        try {
            state = beginSave(id);
            if (state == null) return;
            ContextCompat.startForegroundService(context, new Intent(context, LogShareService.class));
        } catch (Exception error) { saveFailed(id, error, false); return; }
        jobs.execute(() -> {
            try {
                File dir = LogShareFiles.directory(root, id);
                String location = DownloadsArchiveWriter.write(context, archive(id),
                        new CompatibilityBundleExporter.ExportControl(null, () -> new File(dir, "cancel").exists()),
                        (kind, target) -> {
                            if ("legacy_reservation".equals(kind)) state.put("save_output_reserved", target);
                            else state.put("save_output_kind", kind).put("save_output", target);
                            writeState(dir, state);
                        });
                state.remove("save_output_kind"); state.remove("save_output");
                state.remove("save_output_reserved");
                state.put("path", location); writeState(dir, state);
                finish(id, "saved", null);
            } catch (Exception error) {
                if (error instanceof CompatibilityBundleExporter.CancellationException) finish(id, "cancelled", error);
                else saveFailed(id, error, false);
            }
        });
    }

    public void cancel(String id) {
        setUi(id, "stopping", true);
        jobs.execute(() -> {
            Job job = find(id);
            if (job == null || !job.unfinished) return;
            // No worker is running after the final failure: only its archive is left.
            if (!job.active) { finish(id, "cancelled", null); return; }
            try {
                boolean localAction;
                boolean handingOff;
                synchronized (this) {
                    localAction = ui.getOrDefault(id, new JSONObject()).optBoolean("local_action");
                    handingOff = handoffs.contains(id);
                }
                File dir = LogShareFiles.directory(root, id);
                JSONObject state;
                if (job.remote && !localAction && !handingOff) state = LogShareShellClient.call(
                        LogShareShellClient.available(), LogShareShellHost.CANCEL, id, null, null, null);
                else { LogShareFiles.cancel(dir); state = LogShareFiles.read(dir); }
                // The worker finished just before the command; only its archive is left.
                if (LogShareFiles.resumable(state.optString("phase"))) finish(id, "cancelled", null);
            } catch (Exception error) { setUi(id, "stopping", false); failure(id, "cancel", error); }
        });
    }

    /** Confirms splitting, retries a failed part, or ends the countdown early. */
    public void send(String id) {
        setUi(id, "hidden", false); setUi(id, "stopping", false);
        jobs.execute(() -> {
            Job job = find(id);
            if (job == null || !job.canRetry && !job.phase.equals("oversized")) return;
            try {
                File dir = LogShareFiles.directory(root, id);
                boolean start = false;
                if (job.remote) writeRemoteState(dir, LogShareShellClient.call(LogShareShellClient.available(),
                        LogShareShellHost.SEND, id, null, null, null));
                else {
                    start = LogShareFiles.resume(dir);
                    publish(id, LogShareFiles.read(dir));
                }
                changed();
                observeActiveJobs();
                File copy = archive(id);
                if (copy.isFile() && !copy.delete()) LogShareFiles.diagnostic(dir, "cleanup", "Cannot remove unused archive copy");
                if (start) try { new LogShareWorker(dir).run(false); }
                catch (Exception error) { failure(id, "app_worker", error); }
                finally { refresh(false); }
            } catch (Exception error) {
                // The archive still waits for the user; an unavailable helper must not discard it.
                try {
                    File dir = LogShareFiles.directory(root, id);
                    writeState(dir, LogShareFiles.read(dir).put("detail", LogShareFiles.diagnostic(dir, "send", error)));
                } catch (Exception secondary) {
                    error.addSuppressed(secondary); android.util.Log.e("BydExtendLogShare", "send", error);
                }
            }
        });
    }

    public void showHidden() {
        for (Job job : snapshots()) if (job.inProgress && job.hidden) setUi(job.id, "hidden", false);
    }

    public void hide(String id) { setUi(id, "hidden", true); }
    public void handled(String id) { setUi(id, "local_action", true); setUi(id, "handled", true); }
    public void resumeUi(String pendingDocumentId) {
        cleanupReleased();
        for (Job job : snapshots()) {
            if (job.id.equals(pendingDocumentId) || job.retryExpiresAt > 0) continue;
            if (LogShareFiles.available(job.phase)) setUi(job.id, "handled", false);
        }
    }
    public void anotherApp(String id) { setUi(id, "share_requested", true); changed(); }
    public synchronized void retryPartial(String id, String title) {
        Job job = find(id);
        if (job == null || !job.phase.equals("partial") || job.shareRequested) return;
        finish(id, "cancelled", null, () -> begin(job.destination, job.comment, title));
    }
    public void finish(String id, String phase, Throwable error) {
        finish(id, phase, error, null);
    }
    private void finish(String id, String phase, Throwable error, Runnable after) {
        setUi(id, "local_action", true);
        jobs.execute(() -> {
            try {
                File dir = LogShareFiles.directory(root, id);
                JSONObject state = LogShareFiles.read(dir);
                if (error != null) state.put("detail", LogShareFiles.diagnostic(dir, phase, error));
                state.put("phase", phase).put("ended_at", SystemClock.elapsedRealtime());
                if (phase.equals("shared")) state.put("shared_at", System.currentTimeMillis());
                writeState(dir, state);
                File owned = archiveFile(dir, state);
                if (!phase.equals("shared") && owned != null && owned.exists() && !owned.delete())
                    LogShareFiles.diagnostic(dir, "cleanup", "Could not remove private export");
                release(id);
                if (after != null) main.post(after);
            } catch (Exception e) { failure(id, "finish", e); }
            finally {
                synchronized (this) { saves.remove(id); }
                releaseCompatibility(id);
                scheduleRetryCleanup();
            }
        });
    }

    public void save(String id, Uri destination) {
        if (destination == null) { finish(id, "cancelled", null); return; }
        try {
            if (beginSave(id) == null) return;
            ContextCompat.startForegroundService(context, new Intent(context, LogShareService.class));
        }
        catch (Exception error) {
            deleteFailedDocument(destination, error); saveFailed(id, error, false); return;
        }
        jobs.execute(() -> {
            boolean copied = false;
            try {
                File dir = LogShareFiles.directory(root, id);
                try (OutputStream out = context.getContentResolver().openOutputStream(destination, "w")) {
                    ArchiveDocumentWriter.copy(archive(id), out,
                            new CompatibilityBundleExporter.ExportControl(null, () -> new File(dir, "cancel").exists()));
                }
                copied = true;
                JSONObject state = LogShareFiles.read(dir).put("path", destination.toString());
                writeState(dir, state); finish(id, "saved", null);
            } catch (Exception error) {
                if (!copied) deleteFailedDocument(destination, error);
                if (error instanceof CompatibilityBundleExporter.CancellationException) finish(id, "cancelled", error);
                else saveFailed(id, error, false);
            }
        });
    }

    private void deleteFailedDocument(Uri destination, Throwable error) {
        try {
            if (!android.provider.DocumentsContract.deleteDocument(context.getContentResolver(), destination))
                throw new IOException("Document provider did not remove the unfinished ZIP: " + destination);
        } catch (Exception secondary) { error.addSuppressed(secondary); }
    }

    private void release(String id) throws Exception {
        Job job = find(id);
        if (job != null && job.remote) {
            try { LogShareShellClient.call(LogShareShellClient.available(), LogShareShellHost.RELEASE, id, null, null, null); }
            catch (Exception error) { LogShareFiles.diagnostic(LogShareFiles.directory(root, id), "remote_release", error); }
        }
        LogShareFiles.cleanupArchive(LogShareFiles.directory(root, id));
    }

    private synchronized void setUi(String id, String key, boolean value) {
        try {
            writeUi(id, key, value);
        } catch (Exception error) { android.util.Log.e("BydExtendLogShare", "Cannot persist UI operation " + id, error); }
        changed();
    }
    private synchronized void writeUi(String id, String key, boolean value) throws Exception {
        JSONObject data = new JSONObject(ui.getOrDefault(id, new JSONObject()).toString()); data.put(key, value);
        File dir = LogShareFiles.directory(root, id);
        File part = new File(dir, "ui.json.part");
        try (FileOutputStream out = new FileOutputStream(part)) { out.write(data.toString().getBytes(StandardCharsets.UTF_8)); out.getFD().sync(); }
        if (!part.renameTo(new File(dir, "ui.json"))) throw new IOException("Cannot commit log UI state");
        ui.put(id, data);
    }
    private synchronized void writeState(File dir, JSONObject state) throws IOException {
        LogShareFiles.write(dir, state);
        try { publish(dir.getName(), new JSONObject(state.toString())); }
        catch (org.json.JSONException error) { throw new IOException("Cannot publish operation state", error); }
        changed();
    }

    /** A hidden card returns only when something went wrong and the user may be needed. */
    private synchronized void publish(String id, JSONObject state) {
        JSONObject previous = states.put(id, state);
        String phase = state.optString("phase");
        if (LogShareFiles.failed(phase) && (previous == null || !phase.equals(previous.optString("phase"))))
            setUi(id, "hidden", false);
    }

    private synchronized void writeRemoteState(File dir, JSONObject state) throws IOException {
        if (!ui.getOrDefault(dir.getName(), new JSONObject()).optBoolean("local_action")) writeState(dir, state);
    }

    private void failure(String id, String operation, Throwable error) {
        try {
            File dir = LogShareFiles.directory(root, id);
            synchronized (this) {
                if (operation.equals("status") && ui.getOrDefault(id, new JSONObject()).optBoolean("local_action")) {
                    LogShareFiles.diagnostic(dir, "late_status", error); return;
                }
            }
            JSONObject state = new File(dir, "state.json").isFile() ? LogShareFiles.read(dir) : new JSONObject().put("id", id);
            Job job = find(id);
            state.put("phase", error instanceof CompatibilityBundleExporter.CancellationException ? "cancelled"
                    : job != null && (job.remote || LogShareFiles.uploading(job.phase)) ? "unconfirmed" : "failed");
            state.put("detail", LogShareFiles.diagnostic(dir, operation, error));
            writeState(dir, state);
        } catch (Exception secondary) { error.addSuppressed(secondary); android.util.Log.e("BydExtendLogShare", operation, error); }
        changed();
    }

    private void load() {
        File[] dirs = root.listFiles(File::isDirectory);
        if (dirs != null) for (File dir : dirs) {
            try {
                JSONObject state = LogShareFiles.read(dir);
                File flags = new File(dir, "ui.json");
                JSONObject extra = flags.isFile() ? new JSONObject(new String(Files.readAllBytes(flags.toPath()), StandardCharsets.UTF_8)) : new JSONObject();
                if ((!appBootCount().isEmpty() && !appBootCount().equals(state.optString("app_boot")))
                        || SystemClock.elapsedRealtime() < state.optLong("started_at")) state.remove("upload_at");
                if (state.optString("phase").equals("ready") && LogShareFiles.holdsSaveRetry(state)) {
                    state.put("phase", "save_failed"); LogShareFiles.write(dir, state);
                }
                if (LogShareFiles.active(state.optString("phase"))
                        && (!extra.optBoolean("remote") || extra.optBoolean("local_action"))) {
                    File retained = archiveFile(dir, state);
                    if ("save".equals(state.optString("destination")) && extra.optBoolean("local_action")
                            && retained != null && retained.isFile()) {
                        IOException interrupted = new IOException("Archive save interrupted; no automatic retry");
                        cleanupPendingSave(dir, state, interrupted);
                        LogShareFiles.retainSaveFailure(state, false, System.currentTimeMillis());
                        state.put("detail", LogShareFiles.diagnostic(dir, "save_interrupted", interrupted));
                    } else {
                        LogShareFiles.interrupted(dir, state);
                        state.put("detail", "Application worker interrupted; no automatic resend");
                        extra.put("hidden", false);
                    }
                    LogShareFiles.write(dir, state);
                }
                synchronized (this) { states.put(dir.getName(), state); ui.put(dir.getName(), extra); }
                if (!state.has("compatibility") && !LogShareFiles.holdsSaveRetry(state)
                        && !LogShareFiles.needsArchive(state.optString("phase"))
                        && System.currentTimeMillis() - state.optLong("shared_at", state.optLong("created_at")) >= LogShareFiles.RETENTION_MS) {
                    File archive = archive(dir.getName()); if (archive.isFile()) archive.delete();
                    LogShareFiles.cleanupArchive(dir);
                }
            } catch (Exception error) { LogShareFiles.diagnostic(dir, "restore", error); }
        }
        synchronized (this) { loading = false; }
        cleanupReleased();
        refresh(true);
        observeActiveJobs();
    }

    private void observeActiveJobs() {
        if (active()) {
            try { ContextCompat.startForegroundService(context, new Intent(context, LogShareService.class)); }
            catch (Exception error) { android.util.Log.e("BydExtendLogShare", "Could not resume status service", error); }
        }
    }

    private void cleanupReleased() {
        for (Job job : snapshots()) {
            try {
                synchronized (this) {
                    File dir = LogShareFiles.directory(root, job.id);
                    JSONObject state = LogShareFiles.read(dir);
                    if (saves.contains(job.id) || LogShareFiles.active(state.optString("phase"))) continue;
                    if (LogShareFiles.holdsSaveRetry(state)) {
                        if (System.currentTimeMillis() < state.optLong("save_retry_expires_at")) continue;
                        cleanupPendingSave(dir, state, null);
                        try { LogShareFiles.expireSaveRetry(dir, state, archiveFile(dir, state), System.currentTimeMillis()); }
                        finally { states.put(job.id, state); changed(); }
                        continue;
                    }
                    if (job.compatibility || LogShareFiles.needsArchive(state.optString("phase"))) continue;
                    if (System.currentTimeMillis() - state.optLong("shared_at", job.createdAt) < LogShareFiles.RETENTION_MS) continue;
                    File archive = archive(job.id);
                    if (archive.isFile() && !archive.delete()) throw new IOException("Cannot remove expired shared archive");
                    LogShareFiles.cleanupArchive(dir);
                }
            } catch (Exception error) { android.util.Log.e("BydExtendLogShare", "Archive retirement " + job.id, error); }
        }
        scheduleRetryCleanup();
    }

    // A compatibility ZIP can expire in its own cleanup job even while this process is stopped.
    private File archiveFile(File directory, JSONObject state) {
        if (state.has("compatibility")) {
            File archive = ArchiveDocumentWriter.restore(context.getCacheDir(), state.optString("compatibility"));
            // Never let an old job delete another export that reused the same name.
            if (archive != null && CompatibilityExportArtifacts.archiveExpiry(archive)
                    == state.optLong("save_retry_expires_at", -1)) return archive;
            return null;
        }
        return new File(directory, DiagnosticLogExporter.archiveName(state.optLong("created_at")));
    }

    private void releaseCompatibility(String id) {
        Job job = find(id);
        if (job == null || !job.compatibility) return;
        File file = new File(new File(context.getCacheDir(), "shared_logs"), job.archiveName);
        CompatibilityExportArtifacts.unprotect(file);
        CompatibilityExportArtifacts.checkAsync(context);
    }

    private void cleanupPendingSave(File dir, JSONObject state, Throwable primary) {
        try {
            DownloadsArchiveWriter.cleanupPending(context, "legacy_reservation", state.optString("save_output_reserved"));
            state.remove("save_output_reserved");
            DownloadsArchiveWriter.cleanupPending(context, state.optString("save_output_kind"), state.optString("save_output"));
            state.remove("save_output_kind"); state.remove("save_output");
        } catch (Exception cleanup) {
            if (primary != null) primary.addSuppressed(cleanup);
            else LogShareFiles.diagnostic(dir, "save_output_cleanup", cleanup);
        }
    }

    private synchronized void scheduleRetryCleanup() {
        main.removeCallbacks(retryCleanup);
        long next = Long.MAX_VALUE;
        for (JSONObject state : states.values()) {
            if (LogShareFiles.holdsSaveRetry(state) && !saves.contains(state.optString("id")))
                next = Math.min(next, state.optLong("save_retry_expires_at"));
        }
        if (next != Long.MAX_VALUE) main.postDelayed(retryCleanup, Math.max(1, next - System.currentTimeMillis()));
    }

    public static final class Job {
        public final String id, title, comment, phase, detail, eventId, destination, path;
        public final long logcatExpected, logcatArchived;
        public final long createdAt, startedAt, endedAt, bytes, total, retryExpiresAt, retryAt;
        public final int part, parts;
        private final String archiveName;
        public final boolean active, preparing, hidden, handled, remote, coverageKnown, systemLogs,
                sourceErrors, shareRequested, compatibility,
                /** Can be hidden and stopped. A final failure is unfinished too: the user retries or stops. */
                unfinished, canRetry, inProgress, stopping, automatic, unconfirmed;
        Job(JSONObject state, JSONObject ui) {
            if (ui == null) ui = new JSONObject();
            id = state.optString("id"); title = state.optString("title"); comment = state.optString("comment");
            phase = state.optString("phase"); detail = state.optString("detail"); eventId = state.optString("event_id");
            destination = state.optString("destination"); path = state.optString("path");
            createdAt = state.optLong("created_at"); startedAt = state.optLong("started_at"); endedAt = state.optLong("ended_at");
            bytes = state.optLong("bytes"); total = state.optLong("total", -1);
            logcatExpected = state.optLong("logcat_expected", -1);
            logcatArchived = state.optLong("logcat_archived");
            retryExpiresAt = state.optLong("save_retry_expires_at");
            retryAt = state.optLong("retry_at");
            part = Math.max(1, state.optInt("part")); parts = SentryLogUploader.parts(bytes);
            automatic = state.optBoolean("automatic"); unconfirmed = state.optBoolean("unconfirmed");
            active = LogShareFiles.active(phase); preparing = LogShareFiles.preparing(phase);
            unfinished = active || phase.equals("upload_failed");
            canRetry = phase.equals("offline") || phase.equals("upload_failed");
            stopping = active && ui.optBoolean("stopping");
            hidden = ui.optBoolean("hidden"); handled = ui.optBoolean("handled"); remote = ui.optBoolean("remote");
            archiveName = state.optString("compatibility");
            compatibility = !archiveName.isEmpty();
            inProgress = !compatibility && (unfinished || phase.equals("oversized") || phase.equals("partial"));
            coverageKnown = state.has("system_source_errors");
            sourceErrors = state.optInt("system_source_errors") > 0;
            systemLogs = state.optBoolean("system_logs"); shareRequested = ui.optBoolean("share_requested");
        }
    }

    private String appBootCount() {
        try {
            int count = android.provider.Settings.Global.getInt(context.getContentResolver(), "boot_count", -1);
            return count < 0 ? "" : Integer.toString(count);
        } catch (RuntimeException error) {
            android.util.Log.e("BydExtendLogShare", "Boot counter unavailable; using elapsed clock reset", error);
            return "";
        }
    }
}
