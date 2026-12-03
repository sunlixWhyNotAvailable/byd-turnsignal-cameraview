package com.byd.extend;

import android.app.Application;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** Actual file persistence/rotation with exception inputs; no helper or provider outcomes. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class ShellFatalJournalTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void laterHelperWriteRetainsPrimaryCauseStackAndSuppressedFailure() throws Exception {
        File directory = temporary.newFolder();
        IOException failure = new IOException("provider failed password=secret", new SecurityException("caller not registered"));
        failure.addSuppressed(new IOException("window cleanup failed"));
        ShellFatalJournal.write(directory, "main_loop", failure);
        ShellFatalJournal.write(directory, "cleanup", new IOException("second process failed"));
        String[] lines = read(new File(directory, ShellFatalJournal.FILE_NAME)).trim().split("\n");
        assertEquals(2, lines.length);
        JSONObject first = new JSONObject(lines[0]);
        assertEquals("helper_fatal_error", first.getString("kind"));
        assertEquals("main_loop", first.getString("operation"));
        String diagnostic = first.getString("error");
        assertTrue(diagnostic.contains("java.io.IOException"));
        assertTrue(diagnostic.contains("Caused by: java.lang.SecurityException: caller not registered"));
        assertTrue(diagnostic.contains("Suppressed: java.io.IOException: window cleanup failed"));
        assertTrue(diagnostic.contains("ShellFatalJournalTest.laterHelperWriteRetains"));
        assertFalse(diagnostic.contains("password=secret"));
        assertTrue(new JSONObject(lines[1]).getString("error").contains("second process failed"));
    }

    @Test public void sizeRotationKeepsThePreviousFatalRecord() throws Exception {
        File directory = temporary.newFolder();
        File current = new File(directory, ShellFatalJournal.FILE_NAME);
        ShellFatalJournal.write(directory, "main_loop", new IOException("original failure"));
        String original = read(current);
        try (java.io.RandomAccessFile padding = new java.io.RandomAccessFile(current, "rw")) {
            padding.setLength(AvasRecoveryJournal.MAX_BYTES);
        }
        ShellFatalJournal.write(directory, "main_loop", new IOException("next failure"));
        assertTrue(read(new File(current.getPath() + ".1")).startsWith(original));
        assertTrue(new JSONObject(read(current).trim()).getString("error").contains("next failure"));
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }
}
