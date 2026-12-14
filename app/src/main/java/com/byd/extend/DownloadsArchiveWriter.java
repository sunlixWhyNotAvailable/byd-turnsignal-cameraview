package com.byd.extend;

import android.Manifest;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** Writes only the user-confirmed diagnostic or compatibility archive to the public Download directory. */
final class DownloadsArchiveWriter {
    interface Pending { void created(String kind, String target) throws Exception; }

    static String write(Context context, File archive, CompatibilityBundleExporter.ExportControl control,
            Pending pending) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) return writeMedia(context, archive, control, pending);
        if (context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("WRITE_EXTERNAL_STORAGE is not granted for legacy Download save");
        return writeLegacy(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                archive, control, pending).getAbsolutePath();
    }

    @androidx.annotation.RequiresApi(29)
    private static String writeMedia(Context context, File archive,
            CompatibilityBundleExporter.ExportControl control, Pending pending) throws Exception {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, archive.getName());
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = context.getContentResolver().insert(
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        if (uri == null) throw new IOException("MediaStore did not create the Download ZIP");
        try {
            pending.created("media", uri.toString());
            String name;
            try (Cursor cursor = context.getContentResolver().query(uri,
                    new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor == null || !cursor.moveToFirst()) throw new IOException("Cannot read new Download ZIP name");
                name = cursor.getString(0);
                if (name == null || name.isEmpty()) throw new IOException("New Download ZIP has no display name");
            }
            try (OutputStream output = context.getContentResolver().openOutputStream(uri, "w")) {
                ArchiveDocumentWriter.copy(archive, output, control);
            }
            CompatibilityBundleExporter.checkCancelled(control);
            values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (context.getContentResolver().update(uri, values, null, null) != 1)
                throw new IOException("Cannot publish completed Download ZIP: " + uri);
            return Environment.DIRECTORY_DOWNLOADS + "/" + name;
        } catch (Exception error) {
            try { cleanupPending(context, "media", uri.toString()); }
            catch (Exception cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
    }

    static File writeLegacy(File directory, File archive, CompatibilityBundleExporter.ExportControl control,
            Pending pending) throws Exception {
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Download directory unavailable: " + directory);
        File partial = File.createTempFile("byd-extend-export-", ".zip.part", directory);
        File target = null;
        try {
            pending.created("legacy", partial.getAbsolutePath());
            try (FileOutputStream output = new FileOutputStream(partial)) {
                ArchiveDocumentWriter.copy(archive, output, control);
                output.getFD().sync();
            }
            CompatibilityBundleExporter.checkCancelled(control);
            target = reserveName(directory, archive.getName());
            pending.created("legacy_reservation", target.getAbsolutePath());
            CompatibilityBundleExporter.checkCancelled(control);
            Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return target;
        } catch (Exception error) {
            if (target != null && target.exists() && !target.delete())
                error.addSuppressed(new IOException("Cannot remove unpublished Download reservation: " + target));
            if (partial.exists() && !partial.delete())
                error.addSuppressed(new IOException("Cannot remove incomplete Download ZIP: " + partial));
            throw error;
        }
    }

    private static File reserveName(File directory, String name) throws IOException {
        if (!name.equals(new File(name).getName()) || !name.endsWith(".zip")) throw new IOException("Invalid ZIP name");
        String base = name.substring(0, name.length() - 4);
        for (int suffix = 0; ; suffix++) {
            File candidate = new File(directory, suffix == 0 ? name : base + " (" + suffix + ").zip");
            if (candidate.createNewFile()) return candidate;
        }
    }

    static void cleanupPending(Context context, String kind, String target) throws Exception {
        if (target.isEmpty()) return;
        if ("legacy".equals(kind) || "legacy_reservation".equals(kind)) {
            File file = new File(target);
            File directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getCanonicalFile();
            boolean reservation = "legacy_reservation".equals(kind);
            boolean validName = reservation ? (file.getName().startsWith("byd-extend-diagnostics-")
                    || file.getName().startsWith("byd-extend-compatibility-")) && file.getName().endsWith(".zip")
                    : file.getName().startsWith("byd-extend-export-") && file.getName().endsWith(".zip.part");
            if (!directory.equals(file.getCanonicalFile().getParentFile()) || !validName)
                throw new IOException("Unexpected pending Download path");
            if (reservation && file.length() > 0) return;
            if (file.exists() && !file.delete()) throw new IOException("Cannot remove incomplete Download ZIP: " + file);
        } else if ("media".equals(kind) && Build.VERSION.SDK_INT >= 29) {
            Uri uri = Uri.parse(target);
            if (!"content".equals(uri.getScheme()) || !"media".equals(uri.getAuthority()))
                throw new IOException("Unexpected pending Download URI");
            try (Cursor cursor = context.getContentResolver().query(uri,
                    new String[]{MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.OWNER_PACKAGE_NAME}, null, null, null)) {
                if (cursor == null) throw new IOException("Cannot inspect pending Download URI: " + uri);
                if (!cursor.moveToFirst() || cursor.getInt(0) == 0) return; // Never remove an already published file.
                if (!context.getPackageName().equals(cursor.getString(1))) throw new SecurityException("Pending Download owner mismatch");
            }
            if (context.getContentResolver().delete(uri, null, null) != 1)
                throw new IOException("Cannot remove incomplete Download ZIP: " + uri);
        } else throw new IOException("Unknown pending Download kind: " + kind);
    }

    private DownloadsArchiveWriter() { }
}
