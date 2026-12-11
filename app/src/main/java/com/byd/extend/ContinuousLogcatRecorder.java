package com.byd.extend;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** Diagnostic capture owned by the existing shell recovery process, not the audio worker. */
final class ContinuousLogcatRecorder implements AutoCloseable {
    static final String PREF_ENABLED = "diagnostic_logcat_recording_enabled";
    static final String DIRECTORY = "/data/local/tmp/bydextend_diagnostic_logcat";
    static final String LOG_PATH = DIRECTORY + "/logcat.txt";
    static final String STATUS_PATH = DIRECTORY + "/status.txt";
    static final String MISSING_SIZE = "missing";
    // Only stat's ENOENT means an optional recording is absent. Preserve all other diagnostics.
    static final String SIZE_COMMAND = "if size=$(LC_ALL=C stat -c %s '" + LOG_PATH + "' 2>&1); then "
            + "printf '%s\\n' \"$size\"; else rc=$?; case \"$size\" in "
            + "*': No such file or directory') echo " + MISSING_SIZE + ";; "
            + "*) printf '%s\\n' \"$size\" >&2; (exit \"$rc\");; esac; fi";

    static String snapshotCommand(long bytes) {
        if (bytes < 0) throw new IllegalArgumentException("Negative snapshot size");
        return "head -c " + bytes + " '" + LOG_PATH + "' 2>/dev/null";
    }
    static final long MIN_FREE_BYTES = 512L * 1024L * 1024L;
    private static final int BUFFER_BYTES = 64 * 1024;
    private final File directory;
    private final String bootId;
    private final String identity;
    private final BiConsumer<String, Object[]> events;
    private final Function<List<String>, java.lang.Process> launch;
    private volatile boolean running;
    private volatile java.lang.Process process;
    private volatile Thread reader;
    private final Object statusLock = new Object();
    private String lastStatus = "";
    private String lastEventStatus = "";
    private String lastStatusFailure = "";
    private String lastRecordingFailure = "";
    private volatile String controlId = "unknown";
    private volatile String stopReason = "unknown";

    ContinuousLogcatRecorder(String identity, BiConsumer<String, Object[]> events) {
        this(new File(DIRECTORY), bootId(), identity, events);
    }

    ContinuousLogcatRecorder(File directory, String bootId, String identity,
            BiConsumer<String, Object[]> events) {
        this(directory, bootId, identity, events, command -> {
            try { return new ProcessBuilder(command).redirectErrorStream(true).start(); }
            catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
        });
    }

    ContinuousLogcatRecorder(File directory, String bootId, String identity,
            BiConsumer<String, Object[]> events, Function<List<String>, java.lang.Process> launch) {
        this.directory = directory;
        this.bootId = bootId;
        this.identity = identity;
        this.events = events;
        this.launch = launch;
    }

    synchronized void start() {
        start("legacy_start", "unknown");
    }

    synchronized void start(String reason, String controlId) {
        if (running) return;
        if (reader != null && reader.isAlive()) throw new IllegalStateException("Recorder still stopping");
        synchronized (statusLock) {
            this.controlId = controlId;
            stopReason = reason;
            lastRecordingFailure = "";
            running = true;
        }
        reader = new Thread(this::record, "diagnostic-logcat");
        reader.setDaemon(true);
        reader.start();
    }

    private void record() {
        String terminalReason = "reader_ended";
        try {
            while (running) {
                try {
                    ensureDirectory();
                    requireSpace(directory.getUsableSpace());
                    // Replay retained buffers after recovery, then follow. Nothing is cleared in logd.
                    // Session markers distinguish replayed records from a second real vehicle event.
                    try (FileOutputStream output = new FileOutputStream(new File(directory, "logcat.txt"), true)) {
                        output.write(("\n# recorder_session wall_ms=" + System.currentTimeMillis()
                                + " monotonic_ns=" + System.nanoTime() + " boot_id=" + bootId
                                + " " + identity + "\n").getBytes(StandardCharsets.UTF_8));
                        output.getFD().sync();
                        process = launch.apply(command(clearSince()));
                        status("recording; replay_retained_buffers=true");
                        try (InputStream input = process.getInputStream()) {
                            byte[] buffer = new byte[BUFFER_BYTES];
                            long checked = 0L;
                            long synced = System.nanoTime();
                            int count;
                            while (running && (count = input.read(buffer)) != -1) {
                                long now = System.nanoTime();
                                if (now - checked >= 1_000_000_000L) {
                                    requireSpace(directory.getUsableSpace());
                                    checked = now;
                                }
                                output.write(buffer, 0, count);
                                lastRecordingFailure = "";
                                if (now - synced >= 5_000_000_000L) {
                                    output.getFD().sync();
                                    synced = now;
                                }
                            }
                            output.getFD().sync();
                        }
                        if (running) {
                            Integer exitCode = null;
                            try { exitCode = process.exitValue(); }
                            catch (IllegalThreadStateException stillAlive) { /* EOF can precede exit. */ }
                            event("diagnostic_logcat_child_exit", "exit_code", exitCode,
                                    "control_id", controlId);
                            status("logcat_exited; restarting");
                        }
                    }
                } catch (Exception failure) {
                    String diagnostic = diagnostic(failure);
                    if (!diagnostic.equals(lastRecordingFailure)) {
                        lastRecordingFailure = diagnostic;
                        event("diagnostic_logcat_record_failed", "operation", "record",
                                "during_stop", !running, "control_id", controlId, "error", diagnostic);
                    }
                    if (running) status("paused: " + failure);
                } finally {
                    java.lang.Process child = process;
                    if (child != null) {
                        try { child.destroy(); }
                        catch (RuntimeException cleanup) {
                            event("diagnostic_logcat_cleanup_failed", "operation", "destroy_child",
                                    "control_id", controlId, "error", diagnostic(cleanup));
                        }
                    }
                    process = null;
                }
                if (running) {
                    try { Thread.sleep(1000L); }
                    catch (InterruptedException stop) {
                        if (running) event("diagnostic_logcat_reader_interrupted", "control_id", controlId,
                                "error", diagnostic(stop));
                        terminalReason = "reader_interrupted";
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } catch (RuntimeException | Error failure) {
            terminalReason = "reader_failed";
            event("diagnostic_logcat_reader_failed", "operation", "reader_loop",
                    "control_id", controlId, "error", diagnostic(failure));
            throw failure;
        } finally {
            // close() owns normal finalization after join; do not contend with its lifecycle lock.
            synchronized (statusLock) {
                if (running) {
                    running = false;
                    stopReason = terminalReason;
                    terminalStatus();
                }
            }
        }
    }

    /** Stop/join before deletion: neither a live file descriptor nor queued bytes survive Clear. */
    synchronized int clear() throws IOException {
        return clear("unknown");
    }

    synchronized int clear(String controlId) throws IOException {
        boolean restart = running;
        close("clear", controlId);
        Throwable primary = null;
        try { return clearStored(); }
        catch (IOException | RuntimeException failure) { primary = failure; throw failure; }
        finally {
            if (restart) {
                try { start("clear_restart", controlId); }
                catch (RuntimeException cleanup) {
                    if (primary == null) throw cleanup;
                    primary.addSuppressed(cleanup);
                    event("diagnostic_logcat_cleanup_failed", "operation", "restart_after_clear",
                            "control_id", controlId, "error", diagnostic(cleanup));
                }
            }
        }
    }

    /** Caller must own the recovery-daemon lock when this instance is not running. */
    int clearStored() throws IOException {
        ensureDirectory();
        String since = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        // A later recorder restart must not refill a cleared file with the old logd ring.
        Files.write(new File(directory, "clear-since.txt").toPath(),
                (bootId + "\n" + since).getBytes(StandardCharsets.UTF_8));
        int removed = Files.deleteIfExists(new File(directory, "logcat.txt").toPath()) ? 1 : 0;
        status("cleared; since=" + since);
        return removed;
    }

    String clearSince() throws IOException {
        File cutoff = new File(directory, "clear-since.txt");
        if (!cutoff.isFile()) return "";
        String[] value = new String(Files.readAllBytes(cutoff.toPath()), StandardCharsets.UTF_8).split("\n", 2);
        return value.length == 2 && bootId.equals(value[0])
                && value[1].matches("[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}")
                ? value[1] : "";
    }

    static List<String> command(String since) {
        List<String> command = new ArrayList<>();
        java.util.Collections.addAll(command, "/system/bin/logcat", "-b", "all", "-v", "threadtime");
        if (!since.isEmpty()) java.util.Collections.addAll(command, "-T", since);
        return command;
    }

    static void requireSpace(long usable) throws IOException {
        if (usable < MIN_FREE_BYTES) throw new IOException("low_space; free_bytes=" + usable
                + "; reserve_bytes=" + MIN_FREE_BYTES + "; existing_logs_retained");
    }

    private void ensureDirectory() throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot create log directory");
        // Full Logcat contains other apps' data. Only shell owns these on-device files.
        directory.setReadable(false, false);
        directory.setWritable(false, false);
        directory.setExecutable(false, false);
        directory.setReadable(true, true);
        directory.setWritable(true, true);
        directory.setExecutable(true, true);
    }

    void status(String state) {
        synchronized (statusLock) {
            String statusKey = state + "\n" + controlId + "\n" + stopReason;
            if (statusKey.equals(lastStatus)) return;
            String value = "state=" + state + "\nwall_ms=" + System.currentTimeMillis()
                    + "\nboot_id=" + bootId + "\n" + identity + "\ncontrol_id=" + controlId
                    + "\nreason=" + stopReason + "\n";
            boolean persisted = false;
            File stage = new File(directory, "status.txt.part");
            try {
                ensureDirectory();
                try (FileOutputStream output = new FileOutputStream(stage)) {
                    output.write(value.getBytes(StandardCharsets.UTF_8));
                    output.getFD().sync();
                }
                Files.move(stage.toPath(), new File(directory, "status.txt").toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                lastStatus = statusKey;
                lastStatusFailure = "";
                persisted = true;
            } catch (IOException failure) {
                try { Files.deleteIfExists(stage.toPath()); }
                catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                String diagnostic = diagnostic(failure);
                if (!diagnostic.equals(lastStatusFailure)) {
                    lastStatusFailure = diagnostic;
                    event("diagnostic_logcat_status_failed", "operation", "persist_status",
                            "path", new File(directory, "status.txt").getPath(), "state", state,
                            "control_id", controlId, "error", diagnostic);
                }
            }
            String eventStatus = statusKey + ":" + persisted;
            if (!eventStatus.equals(lastEventStatus)) {
                lastEventStatus = eventStatus;
                event("diagnostic_logcat_state", "state", state, "status_persisted", persisted,
                        "control_id", controlId, "reason", stopReason,
                        "path", new File(directory, "logcat.txt").getPath());
            }
        }
    }

    @Override public synchronized void close() throws IOException {
        close("close", "unknown");
    }

    synchronized void close(String reason, String controlId) throws IOException {
        synchronized (statusLock) {
            this.controlId = controlId;
            stopReason = reason;
            running = false;
        }
        java.lang.Process child = process;
        if (child != null) child.destroy();
        if (reader == null) return;
        reader.interrupt();
        try { reader.join(3000L); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while stopping Logcat", interrupted);
        }
        if (reader.isAlive()) throw new IOException("Logcat reader still active; retained files not cleared");
        reader = null;
        terminalStatus();
    }

    boolean readerActive() {
        Thread current = reader;
        return current != null && current.isAlive();
    }

    private void terminalStatus() {
        boolean interrupted = Thread.interrupted();
        try { status("stopped"); }
        finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    private void event(String kind, Object... fields) {
        if (events != null) events.accept(kind, fields);
    }

    private static String diagnostic(Throwable failure) {
        StringWriter result = new StringWriter();
        failure.printStackTrace(new PrintWriter(result));
        return result.toString();
    }

    private static String bootId() {
        try { return new String(Files.readAllBytes(new File("/proc/sys/kernel/random/boot_id").toPath()),
                StandardCharsets.UTF_8).trim(); }
        catch (IOException unavailable) { return "unknown"; }
    }
}
