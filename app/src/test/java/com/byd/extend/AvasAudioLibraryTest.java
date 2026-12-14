package com.byd.extend;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 33, shadows = AvasAudioLibraryTest.Extractor.class)
public class AvasAudioLibraryTest {
    /** Only the platform decoder is simulated. The import, PCM writer and journal use real files. */
    @Implements(MediaExtractor.class)
    public static class Extractor {
        @Implementation protected void __constructor__() {}
        @Implementation protected void setDataSource(String path) throws IOException {
            if (new File(path).length() == 1) throw new IOException("unrecognized audio");
        }
        @Implementation protected int getTrackCount() { return 1; }
        @Implementation protected MediaFormat getTrackFormat(int i) {
            return MediaFormat.createAudioFormat("audio/raw", 16000, 1);
        }
        @Implementation protected void selectTrack(int i) {}
        @Implementation protected long getSampleSize() { return 4; }
        @Implementation protected int readSampleData(ByteBuffer buffer, int offset) {
            buffer.putInt(0);
            return 4;
        }
        @Implementation protected boolean advance() { return false; }
        @Implementation protected void release() {}
    }

    @Test public void mixedBatchKeepsGoodFileAndReportsEachFailureWithoutPaths() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        AvasAudioLibrary library = new AvasAudioLibrary(app, app.getSharedPreferences("assets", 0));
        File good = new File(app.getCacheDir(), "good.wav");
        File bad = new File(app.getCacheDir(), "private-name.mp3");
        Files.write(good.toPath(), new byte[4]);
        Files.write(bad.toPath(), new byte[1]);
        AvasAudioLibrary.ImportResult result = library.importFiles("lock",
                Arrays.asList(Uri.fromFile(bad), null, Uri.fromFile(good)));
        File journal = new File(app.getExternalFilesDir(null), "captures/" + AvasRecoveryJournal.FILE_NAME);
        String log = new String(Files.readAllBytes(journal.toPath()), StandardCharsets.UTF_8);
        assertEquals(log, 1, result.added.size());
        assertEquals(2, result.failureCount);
        assertEquals(48, library.preparedFile(result.added.get(0).id).length());
        assertEquals(1, new File(app.getFilesDir(), "avas/lock").list().length);
        assertEquals(1, new File(app.getFilesDir(), "avas-prepared").list().length);
        assertTrue(log.contains("extractor_source"));
        assertTrue(log.contains("unrecognized audio"));
        assertTrue(log.contains("missing source URI"));
        assertFalse(log.contains("private-name"));
    }
}
