package com.byd.extend;

import static org.junit.Assert.*;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/** Packet-input parsing only: no simulated adbd or asserted network/authorization success. */
public final class AdbShellStreamTest {
    private static AdbPacket packet(int command, int remote, int local, String text) {
        return new AdbPacket(command, remote, local, text.getBytes(StandardCharsets.UTF_8));
    }

    @Test public void separatesSequentialStreamsAndIgnoresLateClosedStreamPackets() throws Exception {
        ByteArrayOutputStream first = new ByteArrayOutputStream(), second = new ByteArrayOutputStream();
        AdbShellStream a = new AdbShellStream(1, "END:", first, 1024);
        a.accept(packet(AdbPacket.A_OKAY, 20, 1, ""));
        AdbPacket ack = a.accept(packet(AdbPacket.A_WRTE, 20, 1, "first\nEND:0\n"));
        assertEquals(AdbPacket.A_OKAY, ack.command);
        assertEquals(1, ack.arg0);
        assertEquals(20, ack.arg1);
        a.accept(packet(AdbPacket.A_CLSE, 20, 1, ""));
        assertTrue(a.finished());
        assertEquals(0, a.exitCode());
        AdbShellStream b = new AdbShellStream(2, "NEXT:", second, 1024);
        assertNull(b.accept(packet(AdbPacket.A_WRTE, 20, 1, "late")));
        assertNull(b.accept(packet(AdbPacket.A_CLSE, 20, 1, "")));
        b.accept(packet(AdbPacket.A_OKAY, 31, 2, ""));
        b.accept(packet(AdbPacket.A_WRTE, 31, 2, "second\nNEXT:7\n"));
        b.accept(packet(AdbPacket.A_CLSE, 31, 2, ""));
        assertEquals("first\n", first.toString("UTF-8"));
        assertEquals("second\n", second.toString("UTF-8"));
        assertEquals(7, b.exitCode());
    }

    @Test public void preservesFragmentedUtf8AndSplitExitMarker() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        AdbShellStream stream = new AdbShellStream(3, "END:", output, 1024);
        byte[] bytes = "Київ\nEND:12\n".getBytes(StandardCharsets.UTF_8);
        for (byte value : bytes)
            stream.accept(new AdbPacket(AdbPacket.A_WRTE, 42, 3, new byte[]{value}));
        stream.accept(packet(AdbPacket.A_CLSE, 0, 3, ""));
        assertEquals("Київ\n", output.toString("UTF-8"));
        assertEquals(12, stream.exitCode());
    }

    @Test public void enforcesLimitAndPreservesOutputBeforeUnterminatedResult() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        AdbShellStream stream = new AdbShellStream(1, "END:", output, 4);
        stream.accept(packet(AdbPacket.A_WRTE, 8, 1, "data"));
        stream.accept(packet(AdbPacket.A_CLSE, 8, 1, ""));
        assertEquals("data", output.toString("UTF-8"));
        assertEquals(-1, stream.exitCode());
        AdbShellStream oversized = new AdbShellStream(2, "END:", new ByteArrayOutputStream(), 3);
        oversized.accept(packet(AdbPacket.A_WRTE, 9, 2, "dataEND:0\n"));
        assertThrows(LocalAdbClient.TooLargeException.class,
                () -> oversized.accept(packet(AdbPacket.A_CLSE, 9, 2, "")));
    }

    @Test public void rejectsForeignCurrentStreamAndChangedRemoteIdentity() throws Exception {
        AdbShellStream stream = new AdbShellStream(4, "END:", new ByteArrayOutputStream(), 100);
        stream.accept(packet(AdbPacket.A_OKAY, 10, 4, ""));
        assertThrows(IOException.class, () -> stream.accept(packet(AdbPacket.A_WRTE, 11, 4, "bad")));
        assertThrows(IOException.class, () -> stream.accept(packet(AdbPacket.A_CLSE, 11, 4, "")));
        assertThrows(IOException.class, () -> stream.accept(packet(AdbPacket.A_WRTE, 10, 5, "bad")));
    }
}
