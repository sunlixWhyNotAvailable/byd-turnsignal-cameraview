package com.byd.extend;

import org.junit.Test;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.*;

public class MusicFidDiagnosticsTest {
    @Test public void interleavedFieldsDeduplicateIndependentlyAndRecoveryRearms() {
        DiagnosticLogPolicy.configure(false);
        List<String> kinds = new ArrayList<>();
        List<Object[]> fields = new ArrayList<>();
        MusicFidDiagnostics diagnostics = new MusicFidDiagnostics((kind, values) -> {
            kinds.add(kind); fields.add(values);
        });
        Throwable cause;
        try { Integer.parseInt("invalid"); throw new AssertionError(); }
        catch (NumberFormatException error) { cause = error; }
        int[] ids = {1};
        diagnostics.failed("write", "title", 0, ids, cause, null);
        diagnostics.failed("write", "artist", 0, ids, cause, null);
        diagnostics.failed("write", "title", 0, ids, cause, null);
        diagnostics.failed("write", "artist", 0, ids, cause, null);
        assertEquals(2, kinds.size());
        assertTrue(java.util.Arrays.toString(fields.get(0)).contains("NumberFormatException"));
        diagnostics.recovered("write", "title", 0, ids);
        assertEquals("music_metadata_fid_write_recovered", kinds.get(2));
        assertEquals(1L, fields.get(2)[9]);
        diagnostics.failed("write", "title", 0, ids, cause, null);
        assertEquals(4, kinds.size());
    }
}
