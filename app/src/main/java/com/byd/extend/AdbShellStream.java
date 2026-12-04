package com.byd.extend;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** Decodes one legacy shell stream. Inputs are protocol packets, not command-success guesses. */
final class AdbShellStream {
    final int localId;
    private int remoteId;
    private final byte[] marker;
    private final OutputStream output;
    private final long maxBytes;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private long written;
    private boolean finished;
    private int exitCode = -1;

    AdbShellStream(int localId, String marker, OutputStream output, long maxBytes) {
        if (localId <= 0) throw new IllegalArgumentException("Nonzero positive ADB stream id required");
        this.localId = localId;
        this.marker = marker.getBytes(StandardCharsets.US_ASCII);
        this.output = output;
        this.maxBytes = maxBytes;
    }

    AdbPacket accept(AdbPacket packet) throws IOException {
        // Only one stream is active; older IDs have already been closed on this transport.
        if (packet.arg1 > 0 && packet.arg1 < localId
                && (packet.command == AdbPacket.A_OKAY || packet.command == AdbPacket.A_WRTE
                    || packet.command == AdbPacket.A_CLSE)) return null;
        if (finished || packet.arg1 != localId) throw new IOException("Unexpected ADB stream id");
        if (packet.command == AdbPacket.A_OKAY || packet.command == AdbPacket.A_WRTE) {
            if (packet.arg0 == 0 || remoteId != 0 && remoteId != packet.arg0)
                throw new IOException("ADB remote id changed");
            remoteId = packet.arg0;
            if (packet.command == AdbPacket.A_OKAY) return null;
            pending.write(packet.payload, 0, packet.payload.length);
            int flush = pending.size() - (marker.length + 24);
            if (flush > 0) {
                byte[] bytes = pending.toByteArray();
                write(bytes, flush);
                pending.reset();
                pending.write(bytes, flush, bytes.length - flush);
            }
            return new AdbPacket(AdbPacket.A_OKAY, localId, remoteId, null);
        }
        if (packet.command != AdbPacket.A_CLSE)
            throw new IOException("Unexpected ADB shell packet");
        // Legacy adbd can use remote ID zero even for a normal close.
        if (packet.arg0 != 0 && remoteId != 0 && packet.arg0 != remoteId)
            throw new IOException("ADB CLSE remote id changed");
        byte[] tail = pending.toByteArray();
        int index = lastIndexOf(tail, marker);
        write(tail, index < 0 ? tail.length : index);
        if (index >= 0) {
            int start = index + marker.length, end = start;
            while (end < tail.length && tail[end] >= '0' && tail[end] <= '9') end++;
            try { exitCode = Integer.parseInt(new String(tail, start, end - start, StandardCharsets.US_ASCII)); }
            catch (NumberFormatException ignored) { /* Missing result remains -1, never success. */ }
        }
        finished = true;
        // Keep the existing adbd close acknowledgement; any delayed reply belongs to this ID.
        return remoteId == 0 ? null : new AdbPacket(AdbPacket.A_CLSE, localId, remoteId, null);
    }

    boolean finished() { return finished; }
    int exitCode() { return exitCode; }
    long bytesWritten() { return written; }

    private void write(byte[] data, int length) throws IOException {
        if (written > maxBytes - length) throw new LocalAdbClient.TooLargeException();
        try { if (length > 0) output.write(data, 0, length); }
        catch (IOException error) { throw new LocalAdbClient.OutputSinkException(error); }
        written += length;
    }

    private static int lastIndexOf(byte[] value, byte[] needle) {
        outer: for (int i = value.length - needle.length; i >= 0; i--) {
            for (int j = 0; j < needle.length; j++) if (value[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }
}
