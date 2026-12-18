package com.byd.extend;

import android.content.Context;
import android.net.Uri;
import com.byd.extend.remote.CameraViewingDiagnostics;

/** One record per failed item. Do not include document names, URI paths or provider authorities. */
final class AvasImportDiagnostics {
    String stage = "directories";
    String mime = "";
    String codec = "";
    int rate = -1;
    int channels = -1;
    int encoding = -1;
    long bytes = -1;
    String providerMime = "";
    String displayName = "";
    Throwable metadataError;

    void metadataFailure(RuntimeException failure) {
        if (metadataError == null) metadataError = failure;
        else if (metadataError != failure) metadataError.addSuppressed(failure);
    }

    void report(Context context, String profile, int index, Uri uri, Throwable error) {
        if (metadataError != null && metadataError != error) error.addSuppressed(metadataError);
        AvasRecoveryJournal.event(context, "avas_import_failed",
                "profile_id", profile, "index", index, "stage", stage,
                "scheme", uri == null ? "" : uri.getScheme(), "bytes", bytes,
                "provider_mime", mimeType(providerMime), "mime", mimeType(mime), "codec", codec,
                "sample_rate", rate, "channels", channels, "pcm_encoding", encoding,
                "error", describe(error, uri == null ? "" : uri.toString(), displayName));
    }

    private static String mimeType(String value) {
        return value != null && value.matches("[a-zA-Z0-9.+_-]+/[a-zA-Z0-9.+_-]+") ? value : "";
    }

    static String describe(Throwable error, String uri, String name) {
        return AdbRecoveryDiagnostics.safeText(CameraViewingDiagnostics.describe(error, uri, name))
                .replaceAll("(?i)(?:content|file)://\\S+|/(?:storage|data|sdcard|mnt)/[^\\n]*", "[private path]");
    }
}
