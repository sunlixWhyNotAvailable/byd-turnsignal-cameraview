package com.byd.extend;

import android.os.Process;
import android.os.SystemClock;
import com.byd.extend.remote.CameraViewingDiagnostics;
import org.json.JSONObject;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Crash-only, synchronous journal; helper stdout is replaced on the next launch. */
final class ShellFatalJournal {
    static final String FILE_NAME = "bydextend_helper-fatal.jsonl";
    static final String PATH = "/data/local/tmp/" + FILE_NAME;

    private ShellFatalJournal() {}

    static void record(String operation, Throwable failure) {
        try { write(new File("/data/local/tmp"), operation, failure); }
        catch (Exception | Error journalFailure) {
            if (journalFailure != failure) failure.addSuppressed(journalFailure);
            System.err.println("helper_fatal_journal_failed " + CameraViewingDiagnostics.describe(failure));
        }
    }

    static void write(File directory, String operation, Throwable failure) throws Exception {
        JSONObject event = new JSONObject()
                .put("kind", "helper_fatal_error").put("source", "shell_helper")
                .put("operation", operation).put("pid", Process.myPid()).put("uid", Process.myUid())
                .put("thread", Thread.currentThread().getName())
                .put("wall_time", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(new Date()))
                .put("wall_time_ms", System.currentTimeMillis()).put("elapsed_ms", SystemClock.elapsedRealtime())
                .put("error", CameraViewingDiagnostics.describe(failure));
        AvasRecoveryJournal.writeRecord(directory, FILE_NAME, event);
    }
}
