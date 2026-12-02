package com.byd.extend;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BiConsumer;

/** Independent write failures must not defeat deduplication by interleaving fields. */
final class MusicFidDiagnostics {
    private static final class Failure {
        final String cause;
        long repeats;
        Failure(String cause) { this.cause = cause; }
    }
    private final Map<String, Failure> failures = new HashMap<>();
    private final BiConsumer<String, Object[]> sink;

    MusicFidDiagnostics(BiConsumer<String, Object[]> sink) { this.sink = sink; }

    void failed(String operation, String field, int device, int[] fids, Throwable error, Integer status) {
        String ids = Arrays.toString(fids);
        String key = operation + '/' + field + '/' + device + '/' + ids;
        String cause = com.byd.extend.remote.CameraViewingDiagnostics.describe(error);
        Failure previous = failures.get(key);
        boolean repeated = previous != null && previous.cause.equals(cause);
        if (repeated) previous.repeats++;
        else failures.put(key, new Failure(cause));
        if (!repeated || DiagnosticLogPolicy.extended()) {
            sink.accept("music_metadata_fid_write_failed", new Object[]{
                    "operation", operation, "field", field, "device", device, "fids", ids,
                    "error", cause, "framework_status", status,
                    "repeated", repeated, "repeated_count", previous == null ? 0 : previous.repeats});
        }
    }

    void recovered(String operation, String field, int device, int[] fids) {
        String ids = Arrays.toString(fids);
        Failure previous = failures.remove(operation + '/' + field + '/' + device + '/' + ids);
        if (previous != null) sink.accept("music_metadata_fid_write_recovered", new Object[]{
                "operation", operation, "field", field, "device", device, "fids", ids,
                "repeated_count", previous.repeats});
    }
}
