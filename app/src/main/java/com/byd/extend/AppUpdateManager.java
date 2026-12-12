package com.byd.extend;

import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

final class AppUpdateManager {
    static final int MAX_RELEASE_RESPONSE_BYTES = 512 * 1024;
    private static final String RELEASE_API_HOST = "api.github.com";
    private static final String RELEASE_API_PATH =
            "/repos/sunlixWhyNotAvailable/byd-turnsignal-cameraview/releases/latest";
    private static final String RELEASE_HISTORY_API_PATH =
            "/repos/sunlixWhyNotAvailable/byd-turnsignal-cameraview/releases";
    static final int RELEASE_HISTORY_PAGE_SIZE = 30;
    private static final String APK_DOWNLOAD_HOST = "github.com";
    private static final String APK_PATH_MARKER =
            "/sunlixWhyNotAvailable/byd-turnsignal-cameraview/releases/download/";
    private static final String APK_NAME_PREFIX = "byd-extend-v";
    private static final String APK_MIME = "application/vnd.android.package-archive";
    private static final long DOWNLOAD_TIMEOUT_MS = 10 * 60 * 1000L;

    interface ProgressListener {
        void onProgress(int percent);
    }

    static final class UpdateInfo {
        final String resultId = UUID.randomUUID().toString();
        final String version;
        final String downloadUrl;
        final String releaseNotes;
        final List<ReleaseNotesEntry> releaseHistory;
        final boolean historyComplete;

        UpdateInfo(String version, String downloadUrl, String releaseNotes) {
            this(version, downloadUrl, releaseNotes,
                    Collections.singletonList(new ReleaseNotesEntry(version, releaseNotes)), true);
        }

        UpdateInfo(String version, String downloadUrl, String releaseNotes,
                List<ReleaseNotesEntry> releaseHistory, boolean historyComplete) {
            this.version = version;
            this.downloadUrl = downloadUrl;
            this.releaseNotes = releaseNotes;
            this.releaseHistory = Collections.unmodifiableList(new ArrayList<>(releaseHistory));
            this.historyComplete = historyComplete;
        }
    }

    static final class ReleaseNotesEntry {
        final String version;
        final String body;

        ReleaseNotesEntry(String version, String body) {
            this.version = version;
            this.body = body == null ? "" : body;
        }
    }

    static final class ReleaseHistory {
        final List<ReleaseNotesEntry> entries;
        final boolean complete;

        ReleaseHistory(List<ReleaseNotesEntry> entries, boolean complete) {
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
            this.complete = complete;
        }
    }

    static final class CheckResult {
        final UpdateInfo available;
        final boolean fresh;

        CheckResult(UpdateInfo available, boolean fresh) {
            this.available = available;
            this.fresh = fresh;
        }
    }

    CheckResult checkForUpdate() throws Exception {
        JSONObject release = new JSONObject(fetchLatestRelease());
        if (release.optBoolean("draft", false) || release.optBoolean("prerelease", false)) {
            throw new IllegalStateException("GitHub latest release is not stable");
        }
        String version = normalizeVersion(release.optString("tag_name", ""));
        if (!isNewerVersion(version, BuildConfig.VERSION_NAME)) {
            return new CheckResult(null, true);
        }

        String notes = release.optString("body", "");
        String apkUrl = findApkAssetUrl(release.optJSONArray("assets"), version);
        ReleaseHistory history = fetchReleaseHistory(BuildConfig.VERSION_NAME, version, notes);
        UpdateInfo available = new UpdateInfo(
                version, apkUrl, notes, history.entries, history.complete);
        return new CheckResult(available, true);
    }

    File downloadAndVerify(Context context, UpdateInfo info, ProgressListener listener)
            throws Exception {
        return downloadAndVerify(context, info, listener, new android.os.CancellationSignal(), Runnable::run);
    }

    File downloadAndVerify(Context context, UpdateInfo info, ProgressListener listener,
            android.os.CancellationSignal cancellation, java.util.concurrent.Executor cleanupQueue) throws Exception {
        cancellation.throwIfCanceled();
        requireTrustedApkDownloadUrl(info.downloadUrl);
        File downloadDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (downloadDir == null) throw new IOException("Update download directory is unavailable");
        if (!downloadDir.exists() && !downloadDir.mkdirs()) {
            throw new IOException("Cannot create update download directory");
        }

        String fileName = APK_NAME_PREFIX + info.version + ".apk";
        deleteOldApks(downloadDir, fileName);
        File downloaded = new File(downloadDir, fileName);
        if (downloaded.exists() && !downloaded.delete()) {
            throw new IOException("Cannot replace downloaded update");
        }

        DownloadManager manager = (DownloadManager) context.getSystemService(
                Context.DOWNLOAD_SERVICE);
        if (manager == null) throw new IllegalStateException("DownloadManager is unavailable");
        Context localized = AppLanguage.localizedContext(context,
                AppLanguage.read(context.getSharedPreferences("settings", Context.MODE_PRIVATE)));
        DownloadManager.Request request = new DownloadManager.Request(Uri.parse(info.downloadUrl))
                .setTitle("BYD Extend " + info.version)
                .setDescription(localized.getString(R.string.update_download_notification_description))
                .setMimeType(APK_MIME)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationInExternalFilesDir(
                        context, Environment.DIRECTORY_DOWNLOADS, fileName);
        long downloadId = manager.enqueue(request);
        File staged = new File(new File(context.getFilesDir(), "updates"), fileName);
        boolean completed = false;
        java.util.concurrent.atomic.AtomicBoolean cleanupClaimed = new java.util.concurrent.atomic.AtomicBoolean();
        Throwable primaryFailure = null;
        try {
            pollDownload(manager, downloadId, listener, cancellation);
            stageDownloadedApk(context, downloaded, fileName, cancellation);
            cancellation.throwIfCanceled();
            validateDownloadedApk(context, staged);
            cancellation.throwIfCanceled();
            // The caller can still cancel before the main thread accepts completion.
            // Queue that cleanup ahead of any retry reusing the same APK path.
            Thread worker = Thread.currentThread();
            cancellation.setOnCancelListener(() -> {
                if (Thread.currentThread() == worker) return; // already cancelled, handled in finally
                if (!cleanupClaimed.compareAndSet(false, true)) return;
                cleanupQueue.execute(() -> {
                    RuntimeException error = cleanupDownload(manager, downloadId, downloaded, staged);
                    if (error != null) {
                        android.util.Log.w("AppUpdateManager", "cancel download removal failed", error);
                        AvasRecoveryJournal.event(context, "update_cleanup_failed", "operation", "cancel_remove",
                                "version", info.version, "error", CellularRecovery.diagnosticDetail(error, "operation=cancel_remove"));
                    }
                });
            });
            cancellation.throwIfCanceled();
            completed = true;
            return staged;
        } catch (Exception | Error failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            // Keep cancellation live until the runtime accepts completion on the main thread.
            if (!completed) cancellation.setOnCancelListener(null);
            if (!completed && cleanupClaimed.compareAndSet(false, true)) {
                RuntimeException cleanupFailure = cleanupDownload(manager, downloadId, downloaded, staged);
                if (cleanupFailure != null) {
                    if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure);
                    else throw cleanupFailure;
                }
            }
        }
    }

    private static RuntimeException cleanupDownload(DownloadManager manager, long downloadId, File... files) {
        RuntimeException failure = null;
        try { manager.remove(downloadId); }
        catch (RuntimeException error) { failure = error; }
        for (File file : files) {
            try {
                if (file.exists() && !file.delete() && file.exists())
                    throw new IllegalStateException("Cannot remove cancelled update " + file.getName());
            }
            catch (RuntimeException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        return failure;
    }

    Intent prepareInstall(Context context, UpdateInfo info, File file) throws Exception {
        requireTrustedApkDownloadUrl(info.downloadUrl);
        validateDownloadedApk(context, file);
        Uri uri = FileProvider.getUriForFile(
                context, context.getPackageName() + ".fileprovider", file);
        Intent intent = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, APK_MIME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return intent;
    }

    static boolean isNewerVersion(String remote, String local) {
        int[] remoteParts = parseVersion(remote);
        int[] localParts = parseVersion(local);
        for (int index = 0; index < remoteParts.length; index++) {
            if (remoteParts[index] != localParts[index]) {
                return remoteParts[index] > localParts[index];
            }
        }
        return false;
    }

    static String requireTrustedReleaseApiUrl(String value) {
        URI uri = parseUri(value, "GitHub release API URL");
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || !RELEASE_API_HOST.equalsIgnoreCase(uri.getHost())
                || !RELEASE_API_PATH.equals(uri.getPath())
                || uri.getPort() != -1
                || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("GitHub release API URL is not allowed");
        }
        return value;
    }

    static String requireTrustedReleaseHistoryApiUrl(String value) {
        URI uri = parseUri(value, "GitHub release history API URL");
        String query = uri.getRawQuery() == null ? "" : uri.getRawQuery();
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || !RELEASE_API_HOST.equalsIgnoreCase(uri.getHost())
                || !RELEASE_HISTORY_API_PATH.equals(uri.getPath())
                || uri.getPort() != -1
                || uri.getUserInfo() != null
                || !query.matches("per_page=" + RELEASE_HISTORY_PAGE_SIZE + "&page=[1-9][0-9]*")) {
            throw new IllegalArgumentException("GitHub release history API URL is not allowed");
        }
        return value;
    }

    static String requireTrustedApkDownloadUrl(String value) {
        URI uri = parseUri(value, "GitHub APK URL");
        String path = uri.getPath() == null ? "" : uri.getPath();
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || !APK_DOWNLOAD_HOST.equalsIgnoreCase(uri.getHost())
                || !path.startsWith(APK_PATH_MARKER)
                || !path.toLowerCase(Locale.US).endsWith(".apk")
                || uri.getPort() != -1
                || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("GitHub APK URL is not allowed");
        }
        return value;
    }

    private String fetchLatestRelease() throws IOException {
        String trustedUrl = requireTrustedReleaseApiUrl(BuildConfig.UPDATE_RELEASE_API_URL);
        return fetchReleaseApiResponse(trustedUrl);
    }

    private ReleaseHistory fetchReleaseHistory(
            String installedVersion, String offeredVersion, String offeredBody) {
        Map<String, ReleaseNotesEntry> entries = new HashMap<>();
        boolean complete = true;
        for (int page = 1; ; page++) {
            try {
                String url = "https://" + RELEASE_API_HOST + RELEASE_HISTORY_API_PATH
                        + "?per_page=" + RELEASE_HISTORY_PAGE_SIZE + "&page=" + page;
                JSONArray releases = new JSONArray(fetchReleaseApiResponse(
                        requireTrustedReleaseHistoryApiUrl(url)));
                if (releases.length() == 0) break;
                if (!collectReleaseNotesPage(
                        releases, installedVersion, offeredVersion, entries)) complete = false;
                if (releases.length() < RELEASE_HISTORY_PAGE_SIZE) break;
            } catch (Exception error) {
                complete = false;
                break;
            }
        }

        return orderedReleaseHistory(entries, offeredVersion, offeredBody, complete);
    }

    static ReleaseHistory orderedReleaseHistory(Map<String, ReleaseNotesEntry> entries,
            String offeredVersion, String offeredBody, boolean complete) {
        ReleaseNotesEntry offered = entries.get(offeredVersion);
        if (offered == null || (offeredBody != null && !offeredBody.isEmpty())) {
            entries.put(offeredVersion, new ReleaseNotesEntry(offeredVersion, offeredBody));
        }
        List<ReleaseNotesEntry> ordered = new ArrayList<>(entries.values());
        ordered.sort((first, second) -> compareVersions(second.version, first.version));
        return new ReleaseHistory(ordered, complete);
    }

    static boolean collectReleaseNotesPage(JSONArray releases, String installedVersion,
            String offeredVersion, Map<String, ReleaseNotesEntry> entries) {
        boolean complete = true;
        for (int index = 0; index < releases.length(); index++) {
            JSONObject release = releases.optJSONObject(index);
            if (release == null) {
                complete = false;
                continue;
            }
            if (release.optBoolean("draft", false) || release.optBoolean("prerelease", false)) {
                continue;
            }
            String version;
            try {
                version = normalizeVersion(release.optString("tag_name", ""));
            } catch (IllegalArgumentException unsupportedTag) {
                complete = false;
                continue;
            }
            if (isNewerVersion(version, offeredVersion)
                    || !isNewerVersion(version, installedVersion)) continue;
            entries.putIfAbsent(version,
                    new ReleaseNotesEntry(version, release.optString("body", "")));
        }
        return complete;
    }

    private String fetchReleaseApiResponse(String trustedUrl) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(trustedUrl).openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(15_000);
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        connection.setRequestProperty("User-Agent", BuildConfig.UPDATE_USER_AGENT);
        try {
            int code = connection.getResponseCode();
            if (code < 200 || code > 299) {
                throw new IOException("GitHub API HTTP " + code);
            }
            try (java.io.InputStream input = connection.getInputStream()) {
                return new String(readReleaseResponse(input), StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static int compareVersions(String first, String second) {
        int[] firstParts = parseVersion(first);
        int[] secondParts = parseVersion(second);
        for (int index = 0; index < firstParts.length; index++) {
            int comparison = Integer.compare(firstParts[index], secondParts[index]);
            if (comparison != 0) return comparison;
        }
        return 0;
    }

    static byte[] readReleaseResponse(java.io.InputStream input) throws IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (read > MAX_RELEASE_RESPONSE_BYTES - output.size()) {
                throw new IOException("GitHub release response exceeds 512 KiB");
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    static String findApkAssetUrl(JSONArray assets, String version) {
        if (assets == null) throw new IllegalStateException("GitHub release has no assets");
        String expectedName = APK_NAME_PREFIX + normalizeVersion(version) + ".apk";
        for (int index = 0; index < assets.length(); index++) {
            JSONObject asset = assets.optJSONObject(index);
            if (asset == null) continue;
            String name = asset.optString("name", "");
            String url = asset.optString("browser_download_url", "");
            if (expectedName.equals(name) && !url.isEmpty()) {
                return requireTrustedApkDownloadUrl(url);
            }
        }
        throw new IllegalStateException("GitHub release has no canonical APK asset");
    }

    private static String normalizeVersion(String value) {
        String version = value == null ? "" : value.trim();
        if (version.startsWith("v") || version.startsWith("V")) version = version.substring(1);
        parseVersion(version);
        return version;
    }

    private static int[] parseVersion(String value) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.startsWith("v") || normalized.startsWith("V")) {
            normalized = normalized.substring(1);
        }
        String[] parts = normalized.split("\\.", -1);
        if (parts.length != 3) throw new IllegalArgumentException("Unsupported version: " + value);
        int[] result = new int[3];
        try {
            for (int index = 0; index < parts.length; index++) {
                if (parts[index].isEmpty()) throw new NumberFormatException();
                result[index] = Integer.parseInt(parts[index]);
                if (result[index] < 0) throw new NumberFormatException();
            }
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("Unsupported version: " + value, error);
        }
        return result;
    }

    private static URI parseUri(String value, String label) {
        try {
            return URI.create(value == null ? "" : value);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException(label + " is invalid", error);
        }
    }

    private static void pollDownload(
            DownloadManager manager, long downloadId, ProgressListener listener,
            android.os.CancellationSignal cancellation) throws Exception {
        long startedAt = android.os.SystemClock.elapsedRealtime();
        int lastProgress = -1;
        while (android.os.SystemClock.elapsedRealtime() - startedAt <= DOWNLOAD_TIMEOUT_MS) {
            cancellation.throwIfCanceled();
            try (Cursor cursor = manager.query(
                    new DownloadManager.Query().setFilterById(downloadId))) {
                if (cursor == null || !cursor.moveToFirst()) {
                    throw new IOException("Update download row is missing");
                }
                int status = cursor.getInt(cursor.getColumnIndexOrThrow(
                        DownloadManager.COLUMN_STATUS));
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    if (listener != null) listener.onProgress(100);
                    return;
                }
                if (status == DownloadManager.STATUS_FAILED) {
                    int reason = cursor.getInt(cursor.getColumnIndexOrThrow(
                            DownloadManager.COLUMN_REASON));
                    throw new IOException("Update download failed: " + reason);
                }
                long total = cursor.getLong(cursor.getColumnIndexOrThrow(
                        DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                long received = cursor.getLong(cursor.getColumnIndexOrThrow(
                        DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                int progress = total <= 0L ? 0 : (int) Math.min(99L, received * 100L / total);
                if (progress != lastProgress && listener != null) listener.onProgress(progress);
                lastProgress = progress;
            }
            try {
                Thread.sleep(500L);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("Update download interrupted", error);
            }
        }
        throw new IOException("Update download timed out");
    }

    private static File stageDownloadedApk(Context context, File source, String fileName,
            android.os.CancellationSignal cancellation)
            throws IOException {
        if (!source.isFile()) throw new IOException("Downloaded APK is missing");
        File directory = new File(context.getFilesDir(), "updates");
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IOException("Cannot create verified update directory");
        }
        deleteOldApks(directory, fileName);
        File target = new File(directory, fileName);
        try (FileInputStream input = new FileInputStream(source);
             FileOutputStream output = new FileOutputStream(target, false)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                cancellation.throwIfCanceled();
                output.write(buffer, 0, read);
            }
        }
        source.delete();
        return target;
    }

    private static void deleteOldApks(File directory, String keepName) {
        File[] files = directory.listFiles((dir, name) ->
                name.startsWith(APK_NAME_PREFIX) && name.endsWith(".apk")
                        && !name.equals(keepName));
        if (files == null) return;
        for (File file : files) file.delete();
    }

    /** User-facing category of an update failure; the raw cause is logged separately. */
    enum Failure { SIGNER_UNAVAILABLE, SIGNER_MISMATCH, OTHER }

    static final class SignerException extends SecurityException {
        final Failure failure;

        SignerException(Failure failure, String message) {
            super(message);
            this.failure = failure;
        }
    }

    static Failure failureOf(Throwable error) {
        return error instanceof SignerException ? ((SignerException) error).failure : Failure.OTHER;
    }

    /**
     * Android 9-10 getPackageArchiveInfo() collects certificates only for GET_SIGNATURES;
     * GET_SIGNING_CERTIFICATES alone leaves signingInfo null for an archive.
     */
    @SuppressWarnings("deprecation")
    static int archiveSignatureFlags(int sdk) {
        return sdk >= Build.VERSION_CODES.P
                ? PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES
                : PackageManager.GET_SIGNATURES;
    }

    @SuppressWarnings("deprecation")
    private static void validateDownloadedApk(Context context, File file) throws Exception {
        if (!file.isFile()) throw new IOException("Downloaded APK is missing");
        PackageManager packageManager = context.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                ? PackageManager.GET_SIGNING_CERTIFICATES
                : PackageManager.GET_SIGNATURES;
        PackageInfo archive = packageManager.getPackageArchiveInfo(
                file.getAbsolutePath(), archiveSignatureFlags(Build.VERSION.SDK_INT));
        if (archive == null) throw new IOException("Downloaded file is not an APK");
        if (!context.getPackageName().equals(archive.packageName)) {
            throw new SecurityException("Downloaded APK package mismatch: " + archive.packageName);
        }
        long archiveVersion = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                ? archive.getLongVersionCode() : archive.versionCode;
        if (archiveVersion <= BuildConfig.VERSION_CODE) {
            throw new SecurityException("Downloaded APK is not newer");
        }
        PackageInfo installed = packageManager.getPackageInfo(context.getPackageName(), flags);
        Set<String> archiveSigners = signerSet(archive);
        Set<String> installedSigners = signerSet(installed);
        if (archiveSigners.isEmpty()) {
            throw new SignerException(Failure.SIGNER_UNAVAILABLE,
                    "Downloaded APK signer unavailable: sdk=" + Build.VERSION.SDK_INT
                            + ", archive signers=0, installed=" + installedSigners);
        }
        if (!archiveSigners.equals(installedSigners)) {
            throw new SignerException(Failure.SIGNER_MISMATCH,
                    "Downloaded APK signing certificate mismatch: archive=" + archiveSigners
                            + " installed=" + installedSigners);
        }
    }

    /** SHA-256 of each signer certificate: compared for equality and readable in logs. */
    @SuppressWarnings("deprecation")
    private static Set<String> signerSet(PackageInfo info) throws NoSuchAlgorithmException {
        Signature[] signatures;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            signatures = info.signingInfo == null
                    ? new Signature[0] : info.signingInfo.getApkContentsSigners();
        } else {
            signatures = info.signatures == null ? new Signature[0] : info.signatures;
        }
        Set<String> result = new TreeSet<>();
        for (Signature signature : signatures) {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray());
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) hex.append(String.format(Locale.ROOT, "%02x", value));
            result.add(hex.toString());
        }
        return result;
    }
}
