package com.byd.extend;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class ContinuousLogcatRecorderTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

    @Test public void failedAtomicWriteKeepsPreviousStatusAndDoesNotSuppressRetry() throws Exception {
        File directory = files.newFolder();
        List<String> diagnostics = new ArrayList<>();
        ContinuousLogcatRecorder recorder = new ContinuousLogcatRecorder(directory, "boot", "identity",
                (kind, fields) -> {
                    if (kind.equals("diagnostic_logcat_status_failed"))
                        for (int i = 0; i < fields.length; i += 2)
                            if (fields[i].equals("error")) diagnostics.add((String) fields[i + 1]);
                });
        File status = new File(directory, "status.txt");
        recorder.status("recording");
        byte[] previous = Files.readAllBytes(status.toPath());
        File blockedStage = new File(directory, "status.txt.part");
        Files.createDirectory(blockedStage.toPath());
        File child = new File(blockedStage, "keep");
        Files.write(child.toPath(), new byte[]{1});
        recorder.status("stopped");
        assertArrayEquals(previous, Files.readAllBytes(status.toPath()));
        assertEquals(1, diagnostics.size());
        assertTrue(diagnostics.get(0), diagnostics.get(0).contains("status.txt.part"));
        assertTrue(diagnostics.get(0), diagnostics.get(0).contains("\tat "));
        assertTrue(diagnostics.get(0), diagnostics.get(0).contains("Suppressed:"));
        Files.delete(child.toPath());
        Files.delete(blockedStage.toPath());
        recorder.status("stopped");
        String saved = new String(Files.readAllBytes(status.toPath()), StandardCharsets.UTF_8);
        assertTrue(saved, saved.startsWith("state=stopped\n"));
        assertTrue(saved, saved.contains("boot_id=boot\nidentity\n"));
        assertFalse(blockedStage.exists());
    }

    @Test public void actualHostLaunchFailureCanStopAndRestartWithoutLosingTerminalStatus() throws Exception {
        // Exercises the real failed host launch and reader lifecycle, not Android Logcat delivery.
        File directory = files.newFolder();
        LinkedBlockingQueue<String> failures = new LinkedBlockingQueue<>();
        ContinuousLogcatRecorder recorder = new ContinuousLogcatRecorder(directory, "boot", "identity",
                (kind, fields) -> { if (kind.equals("diagnostic_logcat_record_failed")) failures.add(kind); });
        try {
            for (int cycle = 0; cycle < 2; cycle++) {
                String id = "control-" + cycle;
                recorder.start("host_start", id);
                assertNotNull("Actual launch failure must be reported", failures.poll(5, TimeUnit.SECONDS));
                Thread.currentThread().interrupt();
                try {
                    recorder.close("host_stop", id);
                } catch (IOException interruptedJoin) {
                    assertTrue(interruptedJoin.toString(), interruptedJoin.getCause() instanceof InterruptedException);
                } finally {
                    assertTrue("Caller interrupt must survive cleanup", Thread.interrupted());
                }
                recorder.close("host_stop", id);
                assertFalse(recorder.readerActive());
                String status = new String(Files.readAllBytes(new File(directory, "status.txt").toPath()),
                        StandardCharsets.UTF_8);
                assertTrue(status, status.startsWith("state=stopped\n"));
                assertTrue(status, status.contains("control_id=" + id + "\nreason=host_stop\n"));
            }
        } finally {
            Thread.interrupted();
            recorder.close();
        }
    }
}
