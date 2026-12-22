package com.byd.extend;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Best-effort, separate compatibility evidence bundle. No vehicle writes or camera opens. */
final class CompatibilityBundleExporter {
    static final long MAX_FILE_BYTES = 2L * 1024L * 1024L * 1024L;
    static final long MAX_TOTAL_BYTES = 4L * 1024L * 1024L * 1024L;
    static final long MAX_TEXT_BYTES = 16L * 1024L * 1024L;
    static final int MANIFEST_SCHEMA_VERSION = 3;
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final long PROGRESS_INTERVAL_MS = 250L;
    private static final long MAIN_PREPARE_TIMEOUT_MS = 5_000L;
    private static final String ARCHIVE_DIRECTORY = "shared_logs";
    private static final String MANIFEST_ENTRY = "manifest.json";
    private static final String PACKAGE_NAME = "com.byd.avc";
    private static final String[] ALLOWED_ROOTS = {
            "/system/framework/", "/system_ext/framework/", "/vendor/framework/",
            "/odm/framework/", "/product/framework/", "/system/app/", "/system/priv-app/",
            "/system_ext/app/", "/system_ext/priv-app/", "/vendor/app/", "/vendor/priv-app/",
            "/odm/app/", "/odm/priv-app/", "/product/app/", "/product/priv-app/",
            "/vendor/etc/", "/odm/etc/", "/system/etc/", "/system_ext/etc/",
            "/data/app/", "/data/vendor/camera/", "/data/misc/camera/"
    };
    private static final String[] PROPERTY_COMMANDS = {
            "getprop ro.build.version.release; getprop ro.build.version.sdk; "
                    + "getprop ro.build.version.security_patch",
            "getprop ro.product.board; getprop ro.board.platform; getprop ro.hardware; "
                    + "getprop ro.soc.model; getprop ro.boot.hardware",
            "getprop ro.product.cpu.abi; getprop ro.product.cpu.abilist; "
                    + "getprop ro.product.cpu.abilist32; getprop ro.product.cpu.abilist64",
            "getprop ro.build.fingerprint; getprop ro.product.manufacturer; "
                    + "getprop ro.product.model; getprop ro.product.name"
    };
    private static final String CAMERA_COMMAND =
            "getprop vehicle.config.cam_sort; getprop vendor.vehicle.config.cam_sort; getprop vehicle.config.camInfo.avm; "
                    + "getprop vendor.vehicle.config.camInfo.avm; "
                    + "getprop persist.vendor.camera.autostudy.avm; "
                    + "getprop persist.vendor.camera.pano; getprop vendor.camera.config";
    private static final String CLASSPATH_COMMAND =
            "printf 'BOOTCLASSPATH=%s\\nSYSTEMSERVERCLASSPATH=%s\\n' "
                    + "\"$BOOTCLASSPATH\" \"$SYSTEMSERVERCLASSPATH\"";
    private static final String PACKAGE_COMMAND = "pm path " + PACKAGE_NAME + " 2>/dev/null";
    private static final String JAR_FIND_COMMAND =
            "find /system/framework /system_ext/framework /vendor/framework /odm/framework "
            + "/product/framework -maxdepth 1 -type f \\( "
                    + "-iname '*byd*.jar' -o -iname '*dilink*.jar' -o -iname '*avm*.jar' "
                    + "-o -iname '*pano*.jar' -o -name 'framework.jar' -o -name 'services.jar'"
            + " \\) -print 2>/dev/null";
    private static final String CONFIG_FIND_COMMAND =
            "find /vendor/etc /odm/etc /system/etc /system_ext/etc /data/vendor/camera "
                    + "/data/misc/camera -maxdepth 4 -type f -print 2>/dev/null";

    private CompatibilityBundleExporter() {}

    static File export(Context context, SharedPreferences preferences) throws IOException {
        return export(context, preferences, new ExportControl());
    }

    static File export(
            Context context,
            SharedPreferences preferences,
            ExportControl control) throws IOException {
        if (control == null) control = new ExportControl();
        Identity identity = new Identity(
                context.getPackageName(), BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE,
                Build.MANUFACTURER, Build.MODEL, Build.PRODUCT, Build.DEVICE,
                Build.VERSION.RELEASE, Build.VERSION.SDK_INT);
        ExportControl operation = control;
        CompatibilityExportArtifacts.checkBeforeExport(context);
        try {
            ProgressReporter preparationProgress = new ProgressReporter(operation);
            preparationProgress.report(Progress.Phase.PREPARING,
                    "camera/oem-model", 0, 0, 0L, 0L, true);
            CollectionEvidence evidence;
            try {
                evidence = collectEvidence(context, operation);
            } catch (CancellationException canceled) {
                preparationProgress.cancelled();
                throw canceled;
            }
            return export(context.getCacheDir(), preferences, identity,
                    (command, limit) -> fromAdbResult(LocalAdbClient.executeDedicatedText(
                            context, command, limit, LocalAdbClient.EXPORT_READ_TIMEOUT_MS,
                            operation, (kind, fields) -> {})),
                    (command, output, limit) -> {
                        if (command.startsWith(SentryExportEvidence.STREAM_PREFIX))
                            return SentryExportEvidence.stream(context,
                                    command.substring(SentryExportEvidence.STREAM_PREFIX.length()), output, limit, operation);
                        CountingOutputStream counted = new CountingOutputStream(output);
                        LocalAdbClient.Result result = LocalAdbClient.executeAuthorizedStreaming(
                            context, command, counted, limit, LocalAdbClient.EXPORT_READ_TIMEOUT_MS,
                            operation, (kind, fields) -> {});
                        return fromAdbResult(result, counted.count);
                    },
                    System.currentTimeMillis(), operation,
                    new CompatibilityExportSpace.Guard(
                            new File(context.getCacheDir(), ARCHIVE_DIRECTORY)), evidence);
        } finally {
            CompatibilityExportArtifacts.checkAsync(context);
        }
    }

    static File export(
            File cacheDirectory,
            SharedPreferences preferences,
            Identity identity,
            TextCommandRunner textRunner,
            StreamCommandRunner streamRunner,
            long createdAtMillis) throws IOException {
        return export(cacheDirectory, preferences, identity, textRunner, streamRunner,
                createdAtMillis, new ExportControl());
    }

    static File export(
            File cacheDirectory,
            SharedPreferences preferences,
            Identity identity,
            TextCommandRunner textRunner,
            StreamCommandRunner streamRunner,
            long createdAtMillis,
            ExportControl control) throws IOException {
        return export(cacheDirectory, preferences, identity, textRunner, streamRunner,
                createdAtMillis, control, new CompatibilityExportSpace.Guard(
                        new File(cacheDirectory, ARCHIVE_DIRECTORY)));
    }

    static File export(
            File cacheDirectory,
            SharedPreferences preferences,
            Identity identity,
            TextCommandRunner textRunner,
            StreamCommandRunner streamRunner,
            long createdAtMillis,
            ExportControl control,
            CompatibilityExportSpace.Guard space) throws IOException {
        return export(cacheDirectory, preferences, identity, textRunner, streamRunner,
                createdAtMillis, control, space, null);
    }

    static File export(
            File cacheDirectory,
            SharedPreferences preferences,
            Identity identity,
            TextCommandRunner textRunner,
            StreamCommandRunner streamRunner,
            long createdAtMillis,
            ExportControl control,
            CompatibilityExportSpace.Guard space,
            CollectionEvidence evidence) throws IOException {
        if (control == null) control = new ExportControl();
        ProgressReporter progress = new ProgressReporter(control);
        progress.report(Progress.Phase.PREPARING, "", 0, 0, 0L, 0L, true);
        try {
            checkCancelled(control);
        } catch (CancellationException error) {
            progress.cancelled();
            throw error;
        }
        File outputDirectory = new File(cacheDirectory, ARCHIVE_DIRECTORY);
        if (!outputDirectory.isDirectory() && !outputDirectory.mkdirs()) {
            throw new IOException("Unable to create compatibility archive directory");
        }
        CompatibilityExportArtifacts.checkDirectoryBeforeExport(
                outputDirectory, System.currentTimeMillis());
        space.check(0L);
        File finished;
        File partial;
        synchronized (CompatibilityBundleExporter.class) {
            finished = nextAvailableFile(outputDirectory, archiveName(createdAtMillis));
            CompatibilityExportArtifacts.protect(finished);
            partial = new File(finished.getPath() + ".part");
            if (partial.exists() && !partial.delete()) {
                CompatibilityExportArtifacts.unprotect(finished);
                throw new IOException("Unable to replace incomplete compatibility archive");
            }
            if (!partial.createNewFile()) {
                CompatibilityExportArtifacts.unprotect(finished);
                throw new IOException("Unable to reserve compatibility archive");
            }
        }
        File tempDirectory = new File(outputDirectory, ".compatibility-tmp-"
                + Long.toHexString(createdAtMillis) + "-" + Long.toHexString(System.nanoTime()));
        CompatibilityExportArtifacts.protect(tempDirectory);
        if (!tempDirectory.isDirectory() && !tempDirectory.mkdirs()) {
            partial.delete();
            CompatibilityExportArtifacts.unprotect(tempDirectory);
            CompatibilityExportArtifacts.unprotect(finished);
            throw new IOException("Unable to create compatibility temporary directory");
        }
        try {
        byte[] prefsBytes = sanitizedPreferences(preferences)
                .getBytes(StandardCharsets.UTF_8);
        long reservedPrefsBytes = fitsBudget(
                prefsBytes.length, 0L, MAX_FILE_BYTES, MAX_TOTAL_BYTES)
                ? prefsBytes.length : 0L;
        long textBudget = Math.max(0L, MAX_TOTAL_BYTES - reservedPrefsBytes);
        List<TextCapture> text = new ArrayList<>();
        long textTotal = 0L;
        List<TextSpec> textSpecs = textSpecs();
        try {
            space.check(0L);
            for (int textIndex = 0; textIndex < textSpecs.size(); textIndex++) {
                TextSpec spec = textSpecs.get(textIndex);
                checkCancelled(control);
                progress.report(Progress.Phase.TEXT, spec.entry, textIndex + 1,
                        textSpecs.size(), 0L, textTotal, true);
                CommandResult result;
                long limit = Math.min(MAX_TEXT_BYTES, Math.max(0L, textBudget - textTotal));
                try {
                    result = limit <= 0L
                            ? CommandResult.failure("total_limit", -1)
                            : textRunner.run(spec.command, limit);
                    if (result == null) result = CommandResult.failure("runner_returned_null", -1);
                } catch (Throwable error) {
                    if (error instanceof CancellationException) {
                        throw (CancellationException) error;
                    }
                    result = CommandResult.failure(com.byd.extend.remote.CameraViewingDiagnostics.describe(error), -1);
                }
                checkCancelled(control);
                byte[] value = result.output.getBytes(StandardCharsets.UTF_8);
                if (value.length > limit) {
                    value = Arrays.copyOf(value, (int) limit);
                    result = CommandResult.failure(new String(value, StandardCharsets.UTF_8),
                            "too_large", result.exitCode);
                }
                textTotal += value.length;
                text.add(new TextCapture(spec, result, value));
                if ("huawei_package_metadata".equals(spec.type) || "sentry_package_metadata".equals(spec.type)) {
                    List<String> nativeDirs = CompatibilityBundleEvidence.huaweiNativeLibraryDirs(
                            new String(value, StandardCharsets.UTF_8));
                    if (spec.type.startsWith("sentry_") && nativeDirs.isEmpty()) {
                        text.add(new TextCapture(new TextSpec(
                                "packages/com.byd.sentrymode/native-discovery.txt", "sentry_native_inventory",
                                "parse nativeLibraryDir/secondaryNativeLibraryDir/legacyNativeLibraryDir from " + spec.command),
                                CommandResult.failure("No package-scoped native directory discovered; inspect package.txt. "
                                        + "APKs are still collected; external native-library coverage is unknown. "
                                        + "Metadata exit=" + result.exitCode + " error=" + result.error, -1), new byte[0]));
                    }
                    for (int i = 0; i < nativeDirs.size(); i++) {
                        String directory = nativeDirs.get(i);
                        textSpecs.add(new TextSpec(
                                spec.entry.replace("package.txt", "native-libraries-" + i + ".txt"),
                                spec.type.startsWith("sentry_") ? "sentry_native_inventory" : "huawei_native_inventory",
                                "find -L " + shellQuote(directory)
                                        + " -maxdepth 3 -type f -name '*.so' -print"
                                        + (spec.type.startsWith("sentry_") ? "" : " 2>/dev/null"),
                                directory));
                    }
                }
                progress.report(Progress.Phase.TEXT, spec.entry, textIndex + 1,
                        textSpecs.size(), value.length, textTotal, false);
            }
            if (evidence != null) {
                for (int index = 0; index < evidence.text.size(); index++) {
                    checkCancelled(control);
                    EvidenceText item = evidence.text.get(index);
                    progress.report(Progress.Phase.TEXT, item.spec.entry,
                            textSpecs.size() + index + 1,
                            textSpecs.size() + evidence.text.size(), 0L, textTotal, true);
                    long limit = Math.min(MAX_TEXT_BYTES,
                            Math.max(0L, textBudget - textTotal));
                    byte[] value = item.value.getBytes(StandardCharsets.UTF_8);
                    CommandResult result = item.error == null
                            ? CommandResult.success(item.value)
                            : CommandResult.failure(item.error, item.exitCode);
                    if (value.length > limit) {
                        value = Arrays.copyOf(value, (int) limit);
                        result = CommandResult.failure(
                                new String(value, StandardCharsets.UTF_8), "too_large", -1);
                    }
                    textTotal += value.length;
                    text.add(new TextCapture(item.spec, result, value));
                    progress.report(Progress.Phase.TEXT, item.spec.entry,
                            textSpecs.size() + index + 1,
                            textSpecs.size() + evidence.text.size(), value.length,
                            textTotal, false);
                }
            }
        } catch (Throwable error) {
            if (partial.exists()) partial.delete();
            deleteTree(tempDirectory);
            if (error instanceof CancellationException || control.isCancellationRequested()) {
                progress.cancelled();
                if (error instanceof CancellationException) throw (CancellationException) error;
                throw new CancellationException();
            }
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException("Unable to collect compatibility text", error);
        }
        List<RemoteSpec> remote = new ArrayList<>();
        Set<String> paths = new HashSet<>();
        addRemote(remote, paths, "/system/framework/framework.jar", "framework");
        addRemote(remote, paths, "/system/framework/services.jar", "framework");
        addPaths(remote, paths, text.get(6).result.output, "com.byd.avc", false);
        addPaths(remote, paths, text.get(7).result.output, "allowlisted_jar", true);
        addPaths(remote, paths, text.get(8).result.output, "avm_config", false);
        if (evidence != null) addEvidencePaths(remote, paths, evidence);
        for (TextCapture capture : text) {
            boolean sentry = capture.spec.type.startsWith("sentry_");
            boolean apkPaths = "huawei_package_paths".equals(capture.spec.type) || "sentry_package_paths".equals(capture.spec.type);
            if (!apkPaths && capture.spec.nativeRoot == null) continue;
            for (String line : new String(capture.value, StandardCharsets.UTF_8).split("\\r?\\n")) {
                String path = line.trim();
                if (apkPaths) {
                    if (!path.startsWith("package:")) continue;
                    path = path.substring("package:".length());
                    if (!CompatibilityBundleEvidence.isHuaweiApk(path)) continue;
                } else if (!CompatibilityBundleEvidence.isHuaweiNativeLibrary(
                        path, capture.spec.nativeRoot)) continue;
                addRemote(remote, paths, path, sentry ? (apkPaths ? "sentry_apk" : "sentry_native_library")
                        : (apkPaths ? "huawei_apk" : "huawei_native_library"));
            }
        }
        for (String path : CompatibilityBundleEvidence.CAMERA_FIRMWARE_FILES) {
            addRemote(remote, paths, path, "camera_firmware");
        }
        if (evidence != null && evidence.dolphinFiles != null) {
            for (String path : evidence.dolphinFiles) {
                if (paths.add(path)) remote.add(new RemoteSpec(path, "dolphin_oem"));
            }
            for (String path : text.get(8).result.output.split("\\r?\\n")) {
                if (CompatibilityBundleEvidence.isAudioConfiguration(path))
                    addRemote(remote, paths, path, "dolphin_oem");
            }
        }
        try {
            checkCancelled(control);
        } catch (CancellationException error) {
            if (partial.exists()) partial.delete();
            deleteTree(tempDirectory);
            progress.cancelled();
            throw error;
        }

        List<SourceRecord> records = new ArrayList<>();
        long total = 0L;
        space.check(0L);
        FileOutputStream zipFile = new FileOutputStream(partial);
        CompatibilityExportSpace.CheckedOutputStream zipOutput;
        try {
            zipOutput = new CompatibilityExportSpace.CheckedOutputStream(zipFile, space);
        } catch (IOException error) {
            try { zipFile.close(); }
            catch (IOException closeError) { error.addSuppressed(closeError); }
            throw error;
        }
        try (CompatibilityExportSpace.CheckedOutputStream ownedZipOutput = zipOutput;
                ZipOutputStream zip = new ZipOutputStream(ownedZipOutput)) {
            for (int textIndex = 0; textIndex < text.size(); textIndex++) {
                TextCapture capture = text.get(textIndex);
                checkCancelled(control);
                progress.report(Progress.Phase.ZIP, capture.spec.entry, textIndex + 1,
                        text.size(), 0L, total, true);
                SourceRecord record = new SourceRecord(
                        capture.spec.type, capture.spec.entry, capture.spec.command, -1);
                byte[] value = capture.value;
                record.sizeBytes = value.length;
                if (value.length > 0 && total + value.length <= MAX_TOTAL_BYTES) {
                    if ("legacy_pi_profile".equals(capture.spec.type) || "voicereminder_package_paths".equals(capture.spec.type))
                        record.sha256 = SentryExportEvidence.hex(SentryExportEvidence.digest().digest(value));
                    zip.putNextEntry(new ZipEntry(capture.spec.entry));
                    writeChecked(zip, value, control, progress, capture.spec.entry,
                            textIndex + 1, text.size(), total);
                    zip.closeEntry();
                    record.status = capture.result.ok ? "included"
                            : "too_large".equals(capture.result.error) ? "too_large" : "partial";
                    if (!capture.result.ok) record.error = capture.result.error;
                    total += value.length;
                } else if (value.length > 0) {
                    record.status = "too_large";
                    record.error = "total_limit";
                } else if (isPermission(capture.result.error)) {
                    record.status = "permission_denied";
                    record.error = capture.result.error;
                } else if ("too_large".equals(capture.result.error)
                        || "total_limit".equals(capture.result.error)) {
                    record.status = "too_large";
                    record.error = capture.result.error;
                } else if (capture.result.ok) {
                    record.status = "missing";
                } else {
                    record.status = capture.result.exitCode == 44 ? "missing" : "error";
                    record.error = capture.result.error;
                }
                records.add(record);
                progress.report(Progress.Phase.ZIP, capture.spec.entry, textIndex + 1,
                        text.size(), value.length, total, false);
            }
            String prefsEntry = "app/sanitized-camera-preferences.json";
            SourceRecord prefsRecord = new SourceRecord("sanitized_preferences", prefsEntry,
                    "local SharedPreferences", prefsBytes.length);
            prefsRecord.sizeBytes = prefsBytes.length;
            if (fitsBudget(prefsBytes.length, total, MAX_FILE_BYTES, MAX_TOTAL_BYTES)) {
                zip.putNextEntry(new ZipEntry(prefsEntry));
                writeChecked(zip, prefsBytes, control, progress, prefsEntry, 1, 1, total);
                zip.closeEntry();
                prefsRecord.status = "included";
                total += prefsBytes.length;
            } else {
                prefsRecord.status = "too_large";
                prefsRecord.error = prefsBytes.length > MAX_FILE_BYTES
                        ? "size_limit" : "total_limit";
            }
            records.add(prefsRecord);

            for (int remoteIndex = 0; remoteIndex < remote.size(); remoteIndex++) {
                RemoteSpec spec = remote.get(remoteIndex);
                checkCancelled(control);
                progress.report(Progress.Phase.REMOTE, spec.path, remoteIndex + 1,
                        remote.size(), 0L, total, true);
                SourceRecord record = new SourceRecord(spec.type, entryFor(spec.path),
                        spec.path, -1);
                if (total >= MAX_TOTAL_BYTES) {
                    record.status = "too_large";
                    record.error = "total_limit";
                    records.add(record);
                    continue;
                }
                boolean sentry = spec.type.startsWith("sentry_");
                boolean dolphin = "dolphin_oem".equals(spec.type);
                if (sentry || dolphin) {
                    CommandResult resolved;
                    String resolve = dolphin ? readableCommand(spec.path, true) : "readlink -f " + shellQuote(spec.path);
                    try { resolved = textRunner.run(resolve, MAX_TEXT_BYTES); }
                    catch (Exception failure) { resolved = CommandResult.failure(
                            com.byd.extend.remote.CameraViewingDiagnostics.describe(failure), -1); }
                    checkCancelled(control);
                    String actual = resolved == null ? "" : resolved.output.trim();
                    if (resolved == null || !resolved.ok || !(dolphin
                            ? allowedDolphinSource(spec.path, actual, evidence.dolphinFiles)
                            : SentryExportEvidence.allowedResolved(actual))) {
                        record.status = dolphin && resolved != null && resolved.exitCode == 44 ? "missing"
                                : dolphin && resolved != null && (resolved.exitCode == 13
                                || isPermission(resolved.error)) ? "permission_denied" : "error";
                        record.error = (dolphin ? "resolve Dolphin source: " : "resolve Sentry source: ")
                                + (resolved == null ? "no result"
                                : "exit=" + resolved.exitCode + " error=" + resolved.error + " output=" + resolved.output);
                        records.add(record); continue;
                    }
                    record.resolvedPath = actual;
                }
                File temp = new File(tempDirectory, Integer.toHexString(records.size()) + ".bin");
                StreamResult result = null;
                space.check(0L);
                FileOutputStream tempFile = new FileOutputStream(temp);
                CompatibilityExportSpace.CheckedOutputStream checked;
                try {
                    checked = new CompatibilityExportSpace.CheckedOutputStream(tempFile, space);
                } catch (IOException error) {
                    try { tempFile.close(); }
                    catch (IOException closeError) { error.addSuppressed(closeError); }
                    throw error;
                }
                try (CompatibilityExportSpace.CheckedOutputStream output = checked) {
                    long remaining = MAX_TOTAL_BYTES - total;
                    OutputStream monitored = new ProgressOutputStream(
                            output, control, progress, spec.path, remoteIndex + 1,
                            remote.size(), total);
                    result = streamRunner.run(sentry || dolphin ? SentryExportEvidence.STREAM_PREFIX
                            + "cat " + shellQuote(dolphin ? record.resolvedPath : spec.path) : readableCommand(spec.path, false), monitored,
                            Math.min(MAX_FILE_BYTES, remaining));
                    output.rethrowFailure();
                } catch (Throwable error) {
                    if (error instanceof CancellationException) {
                        throw (CancellationException) error;
                    }
                    if (control.isCancellationRequested()) throw new CancellationException();
                    try { checked.rethrowFailure(); }
                    catch (IOException localFailure) { throw localFailure; }
                    result = StreamResult.failure(com.byd.extend.remote.CameraViewingDiagnostics.describe(error), -1, 0L);
                }
                checkCancelled(control);
                long size = temp.isFile() ? temp.length() : 0L;
                record.sizeBytes = size;
                if (result != null && result.ok && temp.isFile()) {
                    if (size > MAX_FILE_BYTES || size > MAX_TOTAL_BYTES - total) {
                        record.status = "too_large";
                        record.error = "size_limit";
                    } else {
                        space.check(size);
                        zip.putNextEntry(new ZipEntry(record.entry));
                        record.sha256 = copyFile(temp, zip, control, progress, spec.path,
                                remoteIndex + 1, remote.size(), total);
                        zip.closeEntry();
                        record.sizeBytes = size;
                        record.status = "included";
                        total += size;
                    }
                } else if (result != null && "too_large".equals(result.error)) {
                    record.status = "too_large";
                    record.error = result.error;
                } else if (result != null && size > 0L) {
                    if (size > MAX_FILE_BYTES || size > MAX_TOTAL_BYTES - total) {
                        record.status = "too_large";
                        record.error = "size_limit";
                    } else {
                        space.check(size);
                        zip.putNextEntry(new ZipEntry(record.entry));
                        record.sha256 = copyFile(temp, zip, control, progress, spec.path,
                                remoteIndex + 1, remote.size(), total);
                        zip.closeEntry();
                        record.status = "partial";
                        record.error = result.error;
                        total += size;
                    }
                } else if (result != null && result.exitCode == 44) {
                    record.status = "missing";
                    record.error = result.error;
                } else if (result != null && isPermission(result.error)) {
                    record.status = "permission_denied";
                    record.error = result.error;
                } else {
                    record.status = "error";
                    record.error = result == null ? "stream_returned_null" : result.error;
                }
                records.add(record);
                if (temp.exists()) temp.delete();
                progress.report(Progress.Phase.REMOTE, spec.path, remoteIndex + 1,
                        remote.size(), size, total, false);
            }
            byte[] manifest = manifest(identity, createdAtMillis, records)
                    .getBytes(StandardCharsets.UTF_8);
            zip.putNextEntry(new ZipEntry(MANIFEST_ENTRY));
            writeChecked(zip, manifest, control, progress, MANIFEST_ENTRY, 1, 1, total);
            zip.closeEntry();
            ownedZipOutput.rethrowFailure();
        } catch (Throwable error) {
            if (partial.exists()) partial.delete();
            deleteTree(tempDirectory);
            if (error instanceof CancellationException
                    || control.isCancellationRequested()) {
                progress.cancelled();
                if (error instanceof CancellationException) throw (CancellationException) error;
                throw new CancellationException();
            }
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException("Unable to create compatibility archive", error);
        }
        deleteTree(tempDirectory);
        try {
            checkCancelled(control);
        } catch (CancellationException error) {
            if (partial.exists()) partial.delete();
            progress.cancelled();
            throw error;
        }
        space.check(0L);
        try {
            CompatibilityExportArtifacts.completed(finished, System.currentTimeMillis());
        } catch (IOException error) {
            partial.delete();
            CompatibilityExportArtifacts.discardMetadata(finished);
            throw error;
        }
        if (!partial.renameTo(finished)) {
            partial.delete();
            CompatibilityExportArtifacts.discardMetadata(finished);
            throw new IOException("Unable to finish compatibility archive atomically");
        }
        progress.report(Progress.Phase.COMPLETE, finished.getName(), 1, 1,
                finished.length(), finished.length(), true);
        return finished;
        } finally {
            CompatibilityExportArtifacts.unprotect(tempDirectory);
            CompatibilityExportArtifacts.unprotect(finished);
            if (!finished.isFile()) CompatibilityExportArtifacts.discardMetadata(finished);
            CompatibilityExportArtifacts.checkDirectoryBeforeExport(
                    outputDirectory, System.currentTimeMillis());
        }
    }

    static String archiveName(long createdAtMillis) {
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return "byd-extend-compatibility-" + format.format(new Date(createdAtMillis)) + ".zip";
    }

    static boolean isAllowedRemotePath(String path) {
        if (path == null || path.isEmpty() || path.indexOf('\0') >= 0
                || path.contains("..") || !path.startsWith("/")) return false;
        if (CompatibilityBundleEvidence.isCameraFirmwareFile(path)) return true;
        for (String root : ALLOWED_ROOTS) {
            if (path.startsWith(root) && path.length() > root.length()) return true;
        }
        return false;
    }

    static boolean fitsBudget(long size, long total, long maxFile, long maxTotal) {
        return size >= 0L && total >= 0L && size <= maxFile && total <= maxTotal - size;
    }

    static boolean isAllowedJarPath(String path) {
        if (!isAllowedRemotePath(path) || !path.endsWith(".jar")) return false;
        String name = basename(path).toLowerCase(Locale.US);
        return name.equals("framework.jar") || name.equals("services.jar")
                || name.contains("byd") || name.contains("dilink")
                || name.contains("avm") || name.contains("pano");
    }

    static String sanitizedPreferences(SharedPreferences preferences) {
        if (preferences == null) return "{}";
        Map<String, Object> all = new java.util.LinkedHashMap<>(preferences.getAll());
        all.putAll(DistanceWidgetStore.exportValues(preferences));
        List<String> keys = new ArrayList<>(all.keySet());
        if (!keys.contains(MotionConfig.CELLULAR_MODE_PREF)) keys.add(MotionConfig.CELLULAR_MODE_PREF);
        if (!keys.contains(MotionConfig.CELLULAR_PREF)) keys.add(MotionConfig.CELLULAR_PREF);
        if (!keys.contains(MotionConfig.CELLULAR_SCREEN_OFF_PREF)) keys.add(MotionConfig.CELLULAR_SCREEN_OFF_PREF);
        if (!keys.contains(RemoteCameraView.PREFERENCE_KEY)) {
            keys.add(RemoteCameraView.PREFERENCE_KEY);
        }
        if (!keys.contains(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY)) {
            keys.add(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY);
        }
        for (String key : new String[]{com.byd.extend.remote.ViewerQuality.PREFERENCE_KEY,
                RemoteCameraView.INITIAL_VIEW_PREFERENCE_KEY}) if (!keys.contains(key)) keys.add(key);
        Collections.sort(keys);
        StringBuilder json = new StringBuilder("{");
        boolean first = true;
        for (String key : keys) {
            String lower = key == null ? "" : key.toLowerCase(Locale.US);
            if (!isSafePreferenceKey(lower)) continue;
            Object value = all.get(key);
            if (MotionConfig.CELLULAR_MODE_PREF.equals(key)) value = MotionConfig.cellularMode(preferences);
            if (MotionConfig.CELLULAR_SCREEN_OFF_PREF.equals(key)) {
                if (value == null) value = true;
                if (!(value instanceof Boolean))
                    throw new IllegalStateException("cellular backlight preference must be a boolean");
            }
            if (MotionConfig.CELLULAR_PREF.equals(key)) {
                if (value == null) value = false;
                if (!(value instanceof Boolean))
                    throw new IllegalStateException("cellular recovery preference must be a boolean");
            }
            if (com.byd.extend.remote.ViewerQuality.PREFERENCE_KEY.equals(key)
                    || RemoteCameraView.INITIAL_VIEW_PREFERENCE_KEY.equals(key)) {
                if (value == null) value = 0;
                CameraModeSettings.validateSetting(com.byd.extend.remote.ViewerQuality.PREFERENCE_KEY.equals(key)
                        ? "viewingQuality" : "initialView", value);
            }
            if (RemoteCameraView.PREFERENCE_KEY.equals(key)) {
                if (value == null) value = RemoteCameraView.NONE;
                if (!(value instanceof Integer)) {
                    throw new IllegalStateException("interior camera preference must be an integer");
                }
                RemoteCameraView.validateMask((Integer) value);
            }
            if (RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY.equals(key)) {
                if (value == null) value = false;
                if (!(value instanceof Boolean))
                    throw new IllegalStateException("cabin mirror preference must be a boolean");
            }
            if (!(value instanceof String || value instanceof Number || value instanceof Boolean)) {
                continue;
            }
            if (!first) json.append(',');
            first = false;
            json.append(quote(key)).append(':');
            if (value instanceof String) json.append(quote(String.valueOf(value)));
            else json.append(String.valueOf(value));
        }
        return json.append('}').toString();
    }

    private static boolean isSafePreferenceKey(String key) {
        if (key.isEmpty() || key.contains("adb") || key.contains("rsa")
                || key.contains("serial") || key.contains("android_id")
                || key.contains("device_id") || key.contains("vin")
                || key.contains("token") || key.contains("fingerprint")
                || key.contains("personal")) return false;
        return key.equals(com.byd.extend.remote.ViewerQuality.PREFERENCE_KEY)
                || DistanceWidgetStore.transferKeys().contains(key)
                || DistanceWidgetStore.BUTTON_KEYS.contains(key)
                || key.equals(RemoteCameraView.INITIAL_VIEW_PREFERENCE_KEY)
                || key.equals(RemoteCameraView.PREFERENCE_KEY)
                || key.equals(RemoteCameraView.MIRROR_CABIN_PREFERENCE_KEY)
                || key.startsWith("camera_") || key.startsWith("reverse_")
                || key.startsWith("calibration_") || key.startsWith("dewarp_")
                || key.startsWith("blindspot_") || key.startsWith("guard_")
                || key.startsWith("hazard_thanks_");
    }

    private static List<TextSpec> textSpecs() {
        List<TextSpec> specs = new ArrayList<>();
        for (int i = 0; i < PROPERTY_COMMANDS.length; i++) {
            specs.add(new TextSpec("device/properties-" + i + ".txt", "build", PROPERTY_COMMANDS[i]));
        }
        specs.add(new TextSpec("camera/discovery-config.txt", "camera_discovery", CAMERA_COMMAND));
        specs.add(new TextSpec("runtime/classpaths.txt", "classpath", CLASSPATH_COMMAND));
        specs.add(new TextSpec("com.byd.avc/paths.txt", "package_metadata", PACKAGE_COMMAND));
        specs.add(new TextSpec("framework/allowlisted-jars.txt", "jar_metadata", JAR_FIND_COMMAND));
        specs.add(new TextSpec("camera/allowlisted-config-files.txt", "config_metadata", CONFIG_FIND_COMMAND));
        for (String packageName : CompatibilityBundleEvidence.HUAWEI_PACKAGES) {
            String directory = "packages/" + packageName + "/";
            specs.add(new TextSpec(directory + "paths.txt", "huawei_package_paths",
                    "pm path " + packageName + " 2>/dev/null"));
            specs.add(new TextSpec(directory + "package.txt", "huawei_package_metadata",
                    "dumpsys package " + packageName));
        }
        specs.add(new TextSpec("packages/com.byd.sentrymode/paths.txt", "sentry_package_paths",
                "pm path " + SentryExportEvidence.PACKAGE));
        specs.add(new TextSpec("packages/com.byd.sentrymode/package.txt", "sentry_package_metadata",
                "dumpsys package " + SentryExportEvidence.PACKAGE));
        return specs;
    }

    private static CollectionEvidence collectEvidence(
            Context context, ExportControl control) throws IOException {
        SteeringEvidence steering = captureSteeringEvidence(context, control);
        AutoVideoInfo packageInfo = readAutoVideoInfo(context, steering.selection);
        List<CompatibilityBundleEvidence.NativeLibraryCandidate> nativeLibraries =
                CompatibilityBundleEvidence.nativeLibraryCandidates(packageInfo.nativeLibraryDir);
        String externalPath = steering.selection == null ? ""
                : steering.selection.externalConfigurationPath;
        List<EvidenceText> text = new ArrayList<>();
        try {
            text.add(new EvidenceText("packages/com.byd.sentrymode/metadata.json", "sentry_package_identity",
                    "PackageManager " + SentryExportEvidence.PACKAGE, SentryExportEvidence.metadata(context), null, 0));
        } catch (Exception failure) {
            String cause = com.byd.extend.remote.CameraViewingDiagnostics.describe(failure);
            text.add(new EvidenceText("packages/com.byd.sentrymode/metadata.json", "sentry_package_identity",
                    "PackageManager " + SentryExportEvidence.PACKAGE, "", cause, -1));
        }
        text.add(new EvidenceText(
                "camera/autovideo-package.json", "autovideo_package_metadata",
                "PackageManager applicationInfo " + PACKAGE_NAME,
                packageMetadataJson(packageInfo), null, 0));
        text.add(new EvidenceText(
                "camera/selected-oem-model.json", "selected_oem_model_metadata",
                "ReverseSteeringModelConfig selection",
                steeringMetadataJson(steering), null, 0));

        String assetPath = steering.selection == null ? ""
                : steering.selection.configurationPath;
        if (CompatibilityBundleEvidence.isAllowedSelectedAssetPath(assetPath)) {
            String format = steering.selection.configurationFormat;
            String extension = "yaml".equalsIgnoreCase(format) ? "yaml"
                    : "json".equalsIgnoreCase(format) ? "json"
                    : assetPath.toLowerCase(Locale.US).endsWith(".yaml") ? "yaml" : "json";
            String raw = steering.capture == null ? "" : steering.capture.rawConfiguration;
            String error = null;
            int exitCode = 0;
            if (steering.capture == null) {
                error = steering.error == null ? "configuration_unavailable" : steering.error;
                exitCode = 1;
            } else if (raw.isEmpty()) {
                error = "missing_selected_configuration";
                exitCode = 44;
            }
            text.add(new EvidenceText("camera/selected-oem-config." + extension,
                    "selected_oem_model_configuration", "stock asset: " + assetPath,
                    raw, error, exitCode));
        }
        List<String> dolphinFiles = null;
        if (steering.selection != null && "PI".equals(steering.selection.renderer)
                && "stf/stfb".equals(steering.selection.model)) {
            dolphinFiles = CompatibilityBundleEvidence.dolphinFiles(
                    packageInfo.nativeLibraryDir, packageInfo.devicePreferredAbi);
            collectDolphinEvidence(context, text, dolphinFiles);
        }
        return new CollectionEvidence(packageInfo.nativeLibraryDir,
                packageInfo.packageAbi, packageInfo.packageAbiSource,
                packageInfo.devicePreferredAbi, externalPath, nativeLibraries, text, dolphinFiles);
    }

    static boolean allowedDolphinSource(String requested, String actual, List<String> files) {
        if (CompatibilityBundleEvidence.isAudioConfiguration(requested))
            return CompatibilityBundleEvidence.isAudioConfiguration(actual)
                    && basename(requested).equals(basename(actual));
        return files.contains(requested) && files.contains(actual)
                && (requested.equals(actual) || requested.endsWith(".so")
                && basename(requested).equals(basename(actual)));
    }

    private static void collectDolphinEvidence(Context context, List<EvidenceText> text, List<String> files) {
        Map<String, String> properties = new LinkedHashMap<>();
        String error = null;
        try {
            Context stock = context.createPackageContext(PACKAGE_NAME,
                    Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
            if (!LegacyPiProfile.supported(stock.getClassLoader()))
                throw new IllegalStateException("AutoVideo CarSetting profile not supported");
            StockAvmPreview.Config config = LegacyStockAvm.readConfig(LegacyStockAvm.context(stock, context));
            properties.put("panorama_state", Integer.toString(config.panoramaState));
            if (!LegacyPiProfile.target(config.panoramaState, config.carType, config.subCarType))
                throw new IllegalStateException("Dolphin PI profile not active: " + config.detail());
            LegacyPiProfile.read(properties);
        } catch (Exception | LinkageError failure) {
            error = com.byd.extend.remote.CameraViewingDiagnostics.describe(failure);
        }
        text.add(new EvidenceText("camera/legacy-pi-profile.json", "legacy_pi_profile",
                "AutoVideo camera properties (app)", stringMapJson(properties), error, error == null ? 0 : -1));

        String voice = "com.android.voicereminder";
        List<String> apks = new ArrayList<>();
        error = null;
        try {
            ApplicationInfo info = context.getPackageManager().getApplicationInfo(voice, 0);
            apks.add(info.sourceDir);
            if (info.splitSourceDirs != null) Collections.addAll(apks, info.splitSourceDirs);
            for (String apk : apks) {
                if (!CompatibilityBundleEvidence.isHuaweiApk(apk))
                    throw new IOException("Unexpected VoiceReminder package path: " + apk);
                files.add(apk);
            }
        } catch (Exception failure) {
            error = com.byd.extend.remote.CameraViewingDiagnostics.describe(failure);
        }
        text.add(new EvidenceText("packages/" + voice + "/paths.txt", "voicereminder_package_paths",
                "PackageManager " + voice, String.join("\n", apks), error, error == null ? 0 : -1));
    }

    private static SteeringEvidence captureSteeringEvidence(
            Context context, ExportControl control) throws IOException {
        checkCancelled(control);
        Looper mainLooper = Looper.getMainLooper();
        if (mainLooper == null) return new SteeringEvidence(null, null, "main_looper_unavailable");
        if (Looper.myLooper() == mainLooper) {
            return new SteeringEvidence(null, null, "export_must_run_on_worker");
        }
        AtomicReference<ReverseSteeringModelConfig.PreparedModel> selected = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch prepared = new CountDownLatch(1);
        Handler handler;
        Runnable preparation = () -> {
            try {
                selected.set(ReverseSteeringModelConfig.prepareLoad(context));
            } catch (Exception | LinkageError error) {
                failure.set(error);
            } finally {
                prepared.countDown();
            }
        };
        try {
            handler = new Handler(mainLooper);
        } catch (RuntimeException error) {
            return new SteeringEvidence(null, null, summary(error));
        }
        final boolean posted;
        try {
            posted = handler.post(preparation);
        } catch (RuntimeException error) {
            return new SteeringEvidence(null, null, summary(error));
        }
        if (!posted) return new SteeringEvidence(null, null, "main_handler_rejected");

        long deadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(MAIN_PREPARE_TIMEOUT_MS);
        try {
            while (!prepared.await(100L, TimeUnit.MILLISECONDS)) {
                checkCancelled(control);
                if (System.nanoTime() >= deadline) {
                    handler.removeCallbacks(preparation);
                    return new SteeringEvidence(null, null, "main_prepare_timeout");
                }
            }
        } catch (CancellationException canceled) {
            handler.removeCallbacks(preparation);
            throw canceled;
        } catch (InterruptedException interrupted) {
            handler.removeCallbacks(preparation);
            Thread.currentThread().interrupt();
            return new SteeringEvidence(null, null, "main_prepare_interrupted");
        }
        checkCancelled(control);
        if (failure.get() != null) {
            return new SteeringEvidence(null, null, summary(failure.get()));
        }
        ReverseSteeringModelConfig.PreparedModel model = selected.get();
        if (model == null) return new SteeringEvidence(null, null, "selection_unavailable");
        ReverseSteeringModelConfig.Selection selection = null;
        try {
            selection = model.resolve();
            return new SteeringEvidence(selection, selection.load(), null);
        } catch (Exception | LinkageError error) {
            if (control != null && control.isCancellationRequested()) {
                throw new CancellationException();
            }
            return new SteeringEvidence(selection, null, summary(error));
        }
    }

    private static AutoVideoInfo readAutoVideoInfo(
            Context context, ReverseSteeringModelConfig.Selection selection) {
        String versionName = selection == null ? null : selection.packageVersionName;
        Integer versionCode = selection == null ? null : selection.packageVersionCode;
        Long lastUpdateTime = selection == null ? null : selection.packageLastUpdateTime;
        String sourceDir = selection == null ? null : selection.packageSourceDir;
        String nativeLibraryDir = null;
        String error = null;
        try {
            Context stockContext = context.createPackageContext(PACKAGE_NAME,
                    Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
            ApplicationInfo info = stockContext.getApplicationInfo();
            if (info != null) {
                if (sourceDir == null || sourceDir.isEmpty()) sourceDir = info.sourceDir;
                nativeLibraryDir = info.nativeLibraryDir;
            }
            PackageInfo packageInfo = stockContext.getPackageManager()
                    .getPackageInfo(PACKAGE_NAME, 0);
            if (packageInfo != null) {
                if (versionName == null || versionName.isEmpty()) versionName = packageInfo.versionName;
                if (versionCode == null) versionCode = packageInfo.versionCode;
                if (lastUpdateTime == null) lastUpdateTime = packageInfo.lastUpdateTime;
            }
        } catch (PackageManager.NameNotFoundException errorNotFound) {
            error = summary(errorNotFound);
        } catch (Exception unavailable) {
            error = summary(unavailable);
        }
        String[] supportedAbis = Build.SUPPORTED_ABIS;
        String devicePreferredAbi = supportedAbis == null || supportedAbis.length == 0
                ? null : supportedAbis[0];
        CompatibilityBundleEvidence.PackageAbi packageAbi =
                CompatibilityBundleEvidence.resolvePackageAbi(nativeLibraryDir);
        return new AutoVideoInfo(versionName, versionCode, lastUpdateTime, sourceDir,
                nativeLibraryDir, packageAbi.abi, packageAbi.source, devicePreferredAbi, error);
    }

    private static String packageMetadataJson(AutoVideoInfo info) {
        return "{\"package\":" + quote(PACKAGE_NAME)
                + ",\"version_name\":" + quote(info.versionName)
                + ",\"version_code\":" + numberOrNull(info.versionCode)
                + ",\"last_update_time_ms\":" + numberOrNull(info.lastUpdateTime)
                + ",\"source_dir\":" + quote(info.sourceDir)
                + ",\"native_library_dir\":" + quote(info.nativeLibraryDir)
                + ",\"package_abi\":" + quote(info.packageAbi)
                + ",\"package_abi_source\":" + quote(info.packageAbiSource)
                + ",\"device_preferred_abi\":" + quote(info.devicePreferredAbi)
                + ",\"metadata_error\":" + quote(info.error) + "}";
    }

    private static String steeringMetadataJson(SteeringEvidence evidence) {
        ReverseSteeringModelConfig.Selection selection = evidence.selection;
        ReverseSteeringModelConfig.Capture capture = evidence.capture;
        String renderer = capture != null ? capture.renderer
                : selection == null ? null : selection.renderer;
        String model = capture != null ? capture.model
                : selection == null ? null : selection.model;
        String suffix = capture != null ? capture.resourceSuffix
                : selection == null ? null : selection.resourceSuffix;
        String assetPath = capture != null ? capture.configurationPath
                : selection == null ? null : selection.configurationPath;
        String format = capture != null ? capture.configurationFormat
                : selection == null ? null : selection.configurationFormat;
        String externalPath = capture != null ? capture.externalConfigurationPath
                : selection == null ? null : selection.externalConfigurationPath;
        Map<String, String> rawParameters = capture == null
                ? Collections.emptyMap() : capture.rawSteeringParameters;
        float minimum = capture == null ? Float.NaN : capture.minimumDegrees;
        float maximum = capture == null ? Float.NaN : capture.maximumDegrees;
        boolean boundsAvailable = capture != null && capture.boundsAvailable;
        boolean provisional = capture != null ? capture.provisionalBounds
                : "BYD".equals(renderer);
        String error = capture != null && capture.parseError != null
                && !capture.parseError.isEmpty() ? capture.parseError : evidence.error;
        return "{\"renderer\":" + quote(renderer)
                + ",\"model\":" + quote(model)
                + ",\"resource_suffix\":" + quote(suffix)
                + ",\"configuration_format\":" + quote(format)
                + ",\"configuration_path\":" + quote(
                        CompatibilityBundleEvidence.isAllowedSelectedAssetPath(assetPath)
                                ? assetPath : null)
                + ",\"external_configuration_path\":" + quote(
                        CompatibilityBundleEvidence.isAllowedExternalConfigPath(externalPath)
                                ? externalPath : null)
                + ",\"raw_steering_parameters\":" + stringMapJson(rawParameters)
                + ",\"computed_bounds\":{\"minimum_degrees\":"
                + floatOrNull(minimum) + ",\"maximum_degrees\":" + floatOrNull(maximum)
                + ",\"available\":" + boundsAvailable + "}"
                + ",\"provisional_bounds\":" + provisional
                + ",\"parse_error\":" + quote(error) + "}";
    }

    private static String stringMapJson(Map<String, String> values) {
        List<String> keys = new ArrayList<>(values.keySet());
        Collections.sort(keys);
        StringBuilder json = new StringBuilder("{");
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) json.append(',');
            String key = keys.get(i);
            json.append(quote(key)).append(':').append(quote(values.get(key)));
        }
        return json.append('}').toString();
    }

    private static String numberOrNull(Number value) {
        return value == null ? "null" : value.toString();
    }

    private static String floatOrNull(float value) {
        return Float.isNaN(value) || Float.isInfinite(value) ? "null" : Float.toString(value);
    }

    private static void addPaths(
            List<RemoteSpec> remote, Set<String> paths, String output, String type, boolean jars) {
        if (output == null) return;
        for (String line : output.split("\\r?\\n")) {
            String path = line.trim();
            if (path.startsWith("package:")) path = path.substring("package:".length());
            boolean allowed = jars ? isAllowedJarPath(path)
                    : type.equals("avm_config")
                    ? isAllowedConfigPath(path) : isAllowedRemotePath(path);
            if (allowed) {
                addRemote(remote, paths, path, type);
            }
        }
    }

    private static void addEvidencePaths(
            List<RemoteSpec> remote, Set<String> paths, CollectionEvidence evidence) {
        for (CompatibilityBundleEvidence.NativeLibraryCandidate candidate
                : evidence.nativeLibraries) {
            if (CompatibilityBundleEvidence.isAllowedNativeLibraryCandidate(
                    candidate.path, evidence.nativeLibraryDir)
                    && paths.add(candidate.path)) {
                remote.add(new RemoteSpec(candidate.path, candidate.origin));
            }
        }
        String externalPath = evidence.externalConfigurationPath;
        if (CompatibilityBundleEvidence.isAllowedExternalConfigPath(externalPath)
                && paths.add(externalPath)) {
            remote.add(new RemoteSpec(externalPath,
                    "external_oem_config_copy_unverified"));
        }
    }

    private static void addRemote(List<RemoteSpec> remote, Set<String> paths,
            String path, String type) {
        if (!isAllowedRemotePath(path) || !paths.add(path)) return;
        remote.add(new RemoteSpec(path, type));
    }

    private static String readableCommand(String path, boolean resolve) {
        String quoted = shellQuote(path);
        String action = resolve ? "readlink -f " + quoted : "cat " + quoted + " 2>/dev/null";
        // Keep exit inside the subshell so the ADB transport can append its status marker.
        return "(if [ ! -e " + quoted + " ]; then exit 44; "
                + "elif [ ! -r " + quoted + " ]; then exit 13; else " + action + "; fi)";
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static boolean isAllowedConfigPath(String path) {
        if (!isAllowedRemotePath(path)) return false;
        String name = basename(path).toLowerCase(Locale.US);
        boolean cameraDataRoot = path.startsWith("/data/vendor/camera/")
                || path.startsWith("/data/misc/camera/");
        if (!cameraDataRoot && !(name.contains("avm") || name.contains("camera")
                || name.contains("cam") || name.contains("pano"))) return false;
        return name.endsWith(".xml") || name.endsWith(".json") || name.endsWith(".conf")
                || name.endsWith(".ini") || name.endsWith(".cfg") || name.endsWith(".bin")
                || name.endsWith(".dat") || name.endsWith(".db") || name.endsWith(".cache")
                || name.endsWith(".txt");
    }

    static CommandResult fromAdbResult(LocalAdbClient.Result result) {
        if (result.ok) return CommandResult.success(result.output);
        String error = result.authorizationRequired ? "authorization_required" : result.error;
        if (result.cause != null) error += "\n" + com.byd.extend.remote.CameraViewingDiagnostics.describe(result.cause);
        return CommandResult.failure(result.output, error, result.exitCode);
    }

    private static StreamResult fromAdbResult(LocalAdbClient.Result result, long bytes) {
        if (result.ok) return StreamResult.success(result.exitCode, bytes);
        String error = result.authorizationRequired ? "authorization_required" : result.error;
        if (result.cause != null) error += "\n" + com.byd.extend.remote.CameraViewingDiagnostics.describe(result.cause);
        return StreamResult.failure(error, result.exitCode, bytes);
    }

    static String copyFile(
            File source,
            OutputStream output,
            ExportControl control,
            ProgressReporter progress,
            String path,
            int index,
            int count,
            long total) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        long copied = 0L;
        java.security.MessageDigest digest = SentryExportEvidence.digest();
        try (FileInputStream input = new FileInputStream(source)) {
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) continue;
                checkCancelled(control);
                output.write(buffer, 0, read);
                digest.update(buffer, 0, read);
                copied += read;
                if (progress != null) {
                    progress.report(Progress.Phase.ZIP, path, index, count,
                            copied, total, false);
                }
            }
        }
        return SentryExportEvidence.hex(digest.digest());
    }

    private static void writeChecked(
            OutputStream output,
            byte[] value,
            ExportControl control,
            ProgressReporter progress,
            String path,
            int index,
            int count,
            long total) throws IOException {
        int offset = 0;
        while (offset < value.length) {
            checkCancelled(control);
            int length = Math.min(BUFFER_SIZE, value.length - offset);
            output.write(value, offset, length);
            offset += length;
            if (progress != null) {
                progress.report(Progress.Phase.ZIP, path, index, count,
                        offset, total, false);
            }
        }
    }

    private static String manifest(Identity identity, long createdAtMillis,
            List<SourceRecord> records) {
        StringBuilder json = new StringBuilder(2048);
        json.append('{').append("\"schema_version\":").append(MANIFEST_SCHEMA_VERSION)
                .append(",\"created_at_ms\":").append(createdAtMillis)
                .append(",\"app\":{\"package\":").append(quote(identity.packageName))
                .append(",\"version_name\":").append(quote(identity.versionName))
                .append(",\"version_code\":").append(identity.versionCode).append('}')
                .append(",\"device\":{\"manufacturer\":").append(quote(identity.manufacturer))
                .append(",\"model\":").append(quote(identity.model))
                .append(",\"product\":").append(quote(identity.product))
                .append(",\"device\":").append(quote(identity.device))
                .append(",\"android_release\":").append(quote(identity.androidRelease))
                .append(",\"sdk\":").append(identity.sdk).append("},\"sources\":[");
        for (int i = 0; i < records.size(); i++) {
            if (i > 0) json.append(',');
            SourceRecord record = records.get(i);
            json.append('{').append("\"type\":").append(quote(record.type))
                    .append(",\"entry\":").append(quote(record.entry))
                    .append(",\"source\":").append(quote(record.source))
                    .append(",\"status\":").append(quote(record.status))
                    .append(",\"size_bytes\":").append(record.sizeBytes)
                    .append(",\"sha256\":").append(quote(record.sha256))
                    .append(",\"resolved_path\":").append(quote(record.resolvedPath))
                    .append(",\"error\":").append(quote(record.error)).append('}');
        }
        return json.append("]}").toString();
    }

    private static String entryFor(String path) {
        return "remote" + path;
    }

    private static String basename(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    private static boolean isPermission(String error) {
        if (error == null) return false;
        String lower = error.toLowerCase(Locale.US);
        return lower.contains("authorization") || lower.contains("permission")
                || lower.contains("denied") || lower.equals("shell_exit_13");
    }

    static File nextAvailableFile(File directory, String preferredName) {
        File preferred = new File(directory, preferredName);
        if (!preferred.exists() && !new File(preferred.getPath() + ".part").exists()) return preferred;
        int extension = preferredName.lastIndexOf('.');
        String stem = extension < 0 ? preferredName : preferredName.substring(0, extension);
        String suffix = extension < 0 ? "" : preferredName.substring(extension);
        int index = 2;
        File candidate;
        do { candidate = new File(directory, stem + "-" + index++ + suffix); }
        while (candidate.exists() || new File(candidate.getPath() + ".part").exists());
        return candidate;
    }

    private static void deleteTree(File directory) {
        if (directory == null) return;
        File[] files = directory.listFiles();
        if (files != null) for (File file : files) {
            if (file.isDirectory()) deleteTree(file);
            else file.delete();
        }
        directory.delete();
    }

    private static String quote(String value) {
        return value == null ? "null" : JSONObject.quote(value);
    }

    private static String summary(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName()
                + (message == null || message.isEmpty() ? "" : ": " + message);
    }

    static void checkCancelled(ExportControl control) throws CancellationException {
        if (control != null && control.isCancellationRequested()) {
            throw new CancellationException();
        }
    }

    static final class CancellationException extends IOException {
        CancellationException() { super("export_cancelled"); }
    }

    static final class ExportControl implements LocalAdbClient.OperationCancellation {
        private final AtomicBoolean cancellationRequested = new AtomicBoolean();
        private final AtomicReference<java.io.Closeable> activeSocket = new AtomicReference<>();
        private final ProgressListener progressListener;
        private final java.util.function.BooleanSupplier externalCancellation;

        ExportControl() { this(null); }

        ExportControl(ProgressListener progressListener) {
            this(progressListener, () -> false);
        }

        ExportControl(ProgressListener progressListener, java.util.function.BooleanSupplier externalCancellation) {
            this.progressListener = progressListener;
            this.externalCancellation = externalCancellation;
        }

        void cancel() {
            cancellationRequested.set(true);
            java.io.Closeable socket = activeSocket.getAndSet(null);
            if (socket != null) {
                try { socket.close(); } catch (IOException ignored) { }
            }
        }

        @Override public boolean isCancellationRequested() {
            return cancellationRequested.get() || externalCancellation.getAsBoolean();
        }

        @Override public void registerActiveConnection(java.io.Closeable socket) {
            if (socket == null) return;
            activeSocket.set(socket);
            if (cancellationRequested.get() && activeSocket.compareAndSet(socket, null)) {
                try { socket.close(); } catch (IOException ignored) { }
            }
        }

        @Override public void clearActiveConnection(java.io.Closeable socket) {
            if (socket != null) activeSocket.compareAndSet(socket, null);
        }
    }

    interface ProgressListener { void onProgress(Progress progress); }

    static final class Progress {
        enum Phase { PREPARING, TEXT, REMOTE, ZIP, COMPLETE, CANCELED }
        final Phase phase;
        final String currentPath;
        final int index;
        final int count;
        final long bytes;
        final long totalBytes;

        Progress(Phase phase, String currentPath, int index, int count,
                long bytes, long totalBytes) {
            this.phase = phase;
            this.currentPath = currentPath == null ? "" : currentPath;
            this.index = index;
            this.count = count;
            this.bytes = bytes;
            this.totalBytes = totalBytes;
        }
    }

    static final class ProgressReporter {
        private final ExportControl control;
        private long lastEmit = Long.MIN_VALUE;
        private Progress last;

        ProgressReporter(ExportControl control) { this.control = control; }

        void report(Progress.Phase phase, String path, int index, int count,
                long bytes, long totalBytes, boolean force) {
            Progress next = new Progress(phase, path, index, count, bytes, totalBytes);
            long now = System.currentTimeMillis();
            boolean transition = last == null || last.phase != next.phase
                    || !last.currentPath.equals(next.currentPath)
                    || last.index != next.index || last.count != next.count;
            if (!force && !transition && now - lastEmit < PROGRESS_INTERVAL_MS) return;
            last = next;
            lastEmit = now;
            if (control != null && control.progressListener != null) {
                try { control.progressListener.onProgress(next); }
                catch (Throwable ignored) { }
            }
        }

        void cancelled() {
            Progress current = last;
            report(Progress.Phase.CANCELED,
                    current == null ? "" : current.currentPath,
                    current == null ? 0 : current.index,
                    current == null ? 0 : current.count,
                    current == null ? 0L : current.bytes,
                    current == null ? 0L : current.totalBytes, true);
        }
    }

    private static final class ProgressOutputStream extends OutputStream {
        private final OutputStream delegate;
        private final ExportControl control;
        private final ProgressReporter progress;
        private final String path;
        private final int index;
        private final int count;
        private final long total;
        private long bytes;

        ProgressOutputStream(OutputStream delegate, ExportControl control,
                ProgressReporter progress, String path, int index, int count, long total) {
            this.delegate = delegate;
            this.control = control;
            this.progress = progress;
            this.path = path;
            this.index = index;
            this.count = count;
            this.total = total;
        }

        @Override public void write(int value) throws IOException {
            checkCancelled(control);
            delegate.write(value);
            bytes++;
            progress.report(Progress.Phase.REMOTE, path, index, count,
                    bytes, total, false);
        }

        @Override public void write(byte[] value, int offset, int length) throws IOException {
            checkCancelled(control);
            delegate.write(value, offset, length);
            bytes += length;
            progress.report(Progress.Phase.REMOTE, path, index, count,
                    bytes, total, false);
        }

        @Override public void flush() throws IOException { delegate.flush(); }
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream delegate;
        long count;

        CountingOutputStream(OutputStream delegate) { this.delegate = delegate; }

        @Override public void write(int value) throws IOException {
            delegate.write(value);
            count++;
        }

        @Override public void write(byte[] value, int offset, int length) throws IOException {
            delegate.write(value, offset, length);
            count += length;
        }
    }

    static final class Identity {
        final String packageName, versionName, manufacturer, model, product, device, androidRelease;
        final int versionCode, sdk;
        Identity(String packageName, String versionName, int versionCode, String manufacturer,
                String model, String product, String device, String androidRelease, int sdk) {
            this.packageName = packageName; this.versionName = versionName; this.versionCode = versionCode;
            this.manufacturer = manufacturer; this.model = model; this.product = product;
            this.device = device; this.androidRelease = androidRelease; this.sdk = sdk;
        }
    }

    interface TextCommandRunner {
        CommandResult run(String command, long maxBytes);
    }
    interface StreamCommandRunner { StreamResult run(String command, OutputStream output, long maxBytes); }

    static final class CollectionEvidence {
        final String nativeLibraryDir, packageAbi, packageAbiSource;
        final String devicePreferredAbi, externalConfigurationPath;
        final List<CompatibilityBundleEvidence.NativeLibraryCandidate> nativeLibraries;
        final List<EvidenceText> text;
        final List<String> dolphinFiles;

        CollectionEvidence(String nativeLibraryDir, String packageAbi, String packageAbiSource,
                String devicePreferredAbi,
                String externalConfigurationPath,
                List<CompatibilityBundleEvidence.NativeLibraryCandidate> nativeLibraries,
                List<EvidenceText> text, List<String> dolphinFiles) {
            this.nativeLibraryDir = nativeLibraryDir;
            this.packageAbi = packageAbi;
            this.packageAbiSource = packageAbiSource;
            this.devicePreferredAbi = devicePreferredAbi;
            this.externalConfigurationPath = externalConfigurationPath;
            this.nativeLibraries = nativeLibraries;
            this.text = text;
            this.dolphinFiles = dolphinFiles;
        }
    }

    static final class EvidenceText {
        final TextSpec spec;
        final String value, error;
        final int exitCode;

        EvidenceText(String entry, String type, String source, String value,
                String error, int exitCode) {
            this.spec = new TextSpec(entry, type, source);
            this.value = value == null ? "" : value;
            this.error = error;
            this.exitCode = exitCode;
        }
    }

    private static final class SteeringEvidence {
        final ReverseSteeringModelConfig.Selection selection;
        final ReverseSteeringModelConfig.Capture capture;
        final String error;

        SteeringEvidence(ReverseSteeringModelConfig.Selection selection,
                ReverseSteeringModelConfig.Capture capture, String error) {
            this.selection = selection;
            this.capture = capture;
            this.error = error;
        }
    }

    private static final class AutoVideoInfo {
        final String versionName, sourceDir, nativeLibraryDir;
        final String packageAbi, packageAbiSource, devicePreferredAbi, error;
        final Integer versionCode;
        final Long lastUpdateTime;

        AutoVideoInfo(String versionName, Integer versionCode, Long lastUpdateTime,
                String sourceDir, String nativeLibraryDir, String packageAbi,
                String packageAbiSource, String devicePreferredAbi, String error) {
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.lastUpdateTime = lastUpdateTime;
            this.sourceDir = sourceDir;
            this.nativeLibraryDir = nativeLibraryDir;
            this.packageAbi = packageAbi;
            this.packageAbiSource = packageAbiSource;
            this.devicePreferredAbi = devicePreferredAbi;
            this.error = error;
        }
    }

    static final class CommandResult {
        final boolean ok; final String output; final String error; final int exitCode;
        private CommandResult(boolean ok, String output, String error, int exitCode) {
            this.ok = ok; this.output = output == null ? "" : output; this.error = error; this.exitCode = exitCode;
        }
        static CommandResult success(String output) { return new CommandResult(true, output, null, 0); }
        static CommandResult failure(String error, int exitCode) {
            return new CommandResult(false, "", error, exitCode);
        }
        static CommandResult failure(String output, String error, int exitCode) {
            return new CommandResult(false, output, error, exitCode);
        }
    }

    static final class StreamResult {
        final boolean ok; final String error; final int exitCode; final long bytesWritten;
        private StreamResult(boolean ok, String error, int exitCode, long bytesWritten) {
            this.ok = ok; this.error = error; this.exitCode = exitCode; this.bytesWritten = bytesWritten;
        }
        static StreamResult success(int exitCode, long bytes) { return new StreamResult(true, null, exitCode, bytes); }
        static StreamResult failure(String error, int exitCode, long bytes) {
            return new StreamResult(false, error, exitCode, bytes);
        }
    }

    private static final class TextSpec {
        final String entry, type, command, nativeRoot;
        TextSpec(String entry, String type, String command) { this(entry, type, command, null); }
        TextSpec(String entry, String type, String command, String nativeRoot) {
            this.entry = entry; this.type = type; this.command = command; this.nativeRoot = nativeRoot;
        }
    }
    private static final class TextCapture {
        final TextSpec spec;
        final CommandResult result;
        final byte[] value;
        TextCapture(TextSpec spec, CommandResult result, byte[] value) {
            this.spec = spec;
            this.result = result;
            this.value = value;
        }
    }
    private static final class RemoteSpec { final String path, type; RemoteSpec(String p, String t) { path = p; type = t; } }
    private static final class SourceRecord {
        final String type, entry, source; final long snapshotBytes; String status = "missing";
        String error, sha256, resolvedPath; long sizeBytes;
        SourceRecord(String t, String e, String s, long b) {
            type = t; entry = e; source = s; snapshotBytes = b;
        }
    }
}
