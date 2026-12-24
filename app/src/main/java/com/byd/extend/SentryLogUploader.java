package com.byd.extend;

import io.sentry.*;
import io.sentry.hints.SubmissionResult;
import io.sentry.protocol.Message;
import io.sentry.protocol.SentryId;
import io.sentry.util.HintUtils;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.ZipFile;

/** HUD manual-report transport; never installed as a global automatic Sentry client. */
final class SentryLogUploader {
    /** Sentry accepts up to 40 MB per request; a larger ZIP is sent as several raw parts. */
    static final int PART_BYTES = 39_000_000;
    static final long CONFIRMATION_MS = 120_000L;

    static final class Result {
        final String phase, eventId, detail;
        Result(String phase, String eventId, String detail) {
            this.phase = phase; this.eventId = eventId; this.detail = detail;
        }
    }

    static void validate(File archive) throws IOException {
        if (!archive.isFile()) throw new IOException("Archive is missing");
        try (ZipFile zip = new ZipFile(archive)) {
            if (!zip.entries().hasMoreElements()) throw new IOException("Archive is empty");
        }
    }

    static int parts(long bytes) {
        return Math.toIntExact(Math.max(1, (bytes + PART_BYTES - 1) / PART_BYTES));
    }

    /** Parts joined in order restore the ZIP; archivers open them from .001. */
    static byte[] part(File archive, int part) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(archive, "r")) {
            long offset = (part - 1L) * PART_BYTES;
            long size = Math.min(PART_BYTES, in.length() - offset);
            if (part < 1 || size <= 0) throw new IOException("Archive has no part " + part);
            byte[] bytes = new byte[(int) size];
            in.seek(offset);
            in.readFully(bytes);
            return bytes;
        }
    }

    /** Separates a missing connection from a rejected or lost request. */
    static boolean reachable(File dir) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(new URI(BuildConfig.SENTRY_DSN).getHost(), 443), 5_000);
            return true;
        } catch (IOException offline) {
            LogShareFiles.diagnostic(dir, "sentry_unreachable", offline);
            return false;
        } catch (Exception invalid) {
            LogShareFiles.diagnostic(dir, "sentry_address", invalid);
            return true;
        }
    }

    static SentryOptions options() {
        SentryOptions options = new SentryOptions();
        options.setDsn(BuildConfig.SENTRY_DSN);
        options.setSampleRate(1.0);
        options.setTracesSampleRate(0.0);
        options.setProfilesSampleRate(0.0);
        options.setSendDefaultPii(false);
        options.setEnableUncaughtExceptionHandler(false);
        options.setEnableAutoSessionTracking(false);
        options.setEnableShutdownHook(false);
        options.setMaxAttachmentSize(PART_BYTES);
        options.setShutdownTimeoutMillis(2_000);
        options.setFlushTimeoutMillis(2_000);
        options.getIntegrations().clear();
        options.setBeforeSend((event, hint) -> "true".equals(event.getTag("bydextend_manual_upload")) ? event : null);
        return options;
    }

    static SentryEvent event(String id, String title, String comment, boolean systemLogs) {
        SentryEvent event = new SentryEvent();
        Message message = new Message(); message.setMessage(title); event.setMessage(message);
        event.setLevel(SentryLevel.INFO);
        event.setRelease(BuildConfig.APPLICATION_ID + "@" + BuildConfig.VERSION_NAME + "+" + BuildConfig.VERSION_CODE);
        event.setTag("bydextend_manual_upload", "true");
        event.setTag("upload_id", id);
        event.setTag("system_logs", systemLogs ? "included" : "app_only");
        event.setExtra("user_comment", comment);
        event.setFingerprints(Collections.singletonList("manual-diagnostic-upload:" + id));
        return event;
    }

    static Result upload(File dir, File archive, int part, int parts, String title, String comment,
            boolean systemLogs, BooleanSupplier cancelled, Consumer<String> accepted) {
        String eventId = "";
        SentryClient client = null;
        try {
            SentryOptions options = options();
            byte[] bytes = part(archive, part);
            SentryEvent event = event(dir.getName(), title, comment, systemLogs);
            String name = archive.getName(), type = "application/zip";
            if (parts > 1) {
                name += String.format(java.util.Locale.ROOT, ".%03d", part);
                type = "application/octet-stream";
                describePart(event, title, part, parts, archive.length(), bytes);
            }
            options.setDebug(true);
            options.setDiagnosticLevel(SentryLevel.WARNING);
            options.setLogger(new ILogger() {
                public boolean isEnabled(SentryLevel level) { return level.ordinal() >= SentryLevel.WARNING.ordinal(); }
                public void log(SentryLevel level, String message, Object... args) {
                    if (isEnabled(level)) LogShareFiles.diagnostic(dir, "sentry_transport", String.format(java.util.Locale.ROOT, message, args));
                }
                public void log(SentryLevel level, String message, Throwable error) {
                    if (isEnabled(level)) {
                        LogShareFiles.diagnostic(dir, "sentry_transport", message);
                        if (error != null) LogShareFiles.diagnostic(dir, "sentry_transport", error);
                    }
                }
                public void log(SentryLevel level, Throwable error, String message, Object... args) {
                    log(level, message, args);
                    if (isEnabled(level) && error != null) LogShareFiles.diagnostic(dir, "sentry_transport", error);
                }
            });
            client = new SentryClient(options);
            Hint hint = new Hint();
            // The SDK sends asynchronously; bytes remain valid even after timeout cleanup.
            hint.addAttachment(new Attachment(bytes, name, type));
            Delivery delivery = new Delivery();
            HintUtils.setTypeCheckHint(hint, delivery);
            SentryId id = client.captureEvent(event, hint);
            if (SentryId.EMPTY_ID.equals(id)) return new Result("failed", "", "Sentry rejected the report; see transport diagnostic");
            eventId = id.toString();
            accepted.accept(eventId);
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONFIRMATION_MS);
            while (!delivery.done.await(250, TimeUnit.MILLISECONDS)) {
                if (cancelled.getAsBoolean()) {
                    // Interrupt the request instead of waiting for the SDK to finish it.
                    options.setShutdownTimeoutMillis(0); options.setFlushTimeoutMillis(0);
                    return new Result("cancelled", eventId, "Upload stopped by the user");
                }
                if (System.nanoTime() >= deadline)
                    return new Result("unconfirmed", eventId, "Delivery not confirmed within " + CONFIRMATION_MS + "ms");
            }
            return delivery.success ? new Result("success", eventId, "uploaded")
                    : new Result("failed", eventId, "Sentry submission failed; see transport diagnostic");
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            return new Result(eventId.isEmpty() ? "failed" : "unconfirmed", eventId,
                    LogShareFiles.diagnostic(dir, "upload", error));
        } finally {
            try { if (client != null) client.close(false); }
            catch (Exception cleanup) { LogShareFiles.diagnostic(dir, "transport_cleanup", cleanup); }
        }
    }

    static void describePart(SentryEvent event, String title, int part, int parts, long total, byte[] bytes)
            throws java.security.NoSuchAlgorithmException {
        Message message = new Message(); message.setMessage(title + " (" + part + "/" + parts + ")"); event.setMessage(message);
        event.setTag("upload_part", part + "/" + parts);
        event.setExtra("archive_bytes", total);
        StringBuilder sha256 = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) sha256.append(String.format("%02x", value));
        event.setExtra("part_sha256", sha256.toString());
    }

    private static final class Delivery implements SubmissionResult {
        final CountDownLatch done = new CountDownLatch(1);
        volatile boolean success;
        public void setResult(boolean result) { success = result; done.countDown(); }
        public boolean isSuccess() { return success; }
    }
    private SentryLogUploader() { }
}
