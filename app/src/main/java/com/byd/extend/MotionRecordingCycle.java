package com.byd.extend;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.json.JSONObject;

/** Worker-owned OFF/ON history. A completed revision remains consumed across config deletion. */
final class MotionRecordingCycle {
    private final File file;
    private final int owner;
    private long revision = -1;
    private boolean offSeen, completed;

    MotionRecordingCycle(File root, int owner) throws IOException {
        file = new File(root, "recording-cycle.json"); this.owner = owner;
        if (!file.isFile()) return;
        try {
            if (file.length() > 1024) throw new IOException("recording cycle exceeds size limit");
            JSONObject saved = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            if (saved.getInt("owner") != owner) return;
            revision = saved.getLong("revision");
            offSeen = saved.getBoolean("offSeen"); completed = saved.getBoolean("completed");
        } catch (Exception error) { throw new IOException("could not restore recording cycle", error); }
    }

    boolean completed(MotionConfig config) {
        return config.recordingMode == MotionRecordingMode.ONCE && revision == config.recordingRevision && completed;
    }

    long completedRevision() { return completed ? revision : -1; }

    boolean power(MotionConfig config, int power) throws IOException {
        if (config.recordingMode != MotionRecordingMode.ONCE || power < 0 || power > 1) return false;
        if (revision != config.recordingRevision) {
            revision = config.recordingRevision; offSeen = false; completed = false;
        }
        if (completed) return true;
        if (power == 0 && !offSeen) {
            save(revision, true, false); offSeen = true;
        } else if (power == 1 && offSeen) {
            save(revision, true, true); completed = true;
        }
        return completed;
    }

    private void save(long revision, boolean offSeen, boolean completed) throws IOException {
        File root = file.getParentFile();
        if (!root.isDirectory() && !root.mkdirs() && !root.isDirectory())
            throw new IOException("could not create recording cycle directory");
        File temporary = new File(root, "recording-cycle.tmp");
        try {
            byte[] bytes = new JSONObject().put("owner", owner).put("revision", revision)
                    .put("offSeen", offSeen).put("completed", completed).toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(bytes); output.getFD().sync();
            }
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception failure) { throw new IOException("could not persist recording cycle", failure); }
    }
}
