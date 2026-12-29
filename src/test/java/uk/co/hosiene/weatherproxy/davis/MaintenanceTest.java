// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static uk.co.hosiene.weatherproxy.davis.Protocol.*;

class MaintenanceTest {
    static final class FakePort implements Transport {
        int current = 5;
        boolean clockPending, badIntervalRead, rejectIntervalWrite, rejectClockPayload;
        LocalDateTime clock = LocalDateTime.of(2026, 12, 25, 9, 0);
        final ArrayDeque<Byte> incoming = new ArrayDeque<>();
        final List<byte[]> writes = new ArrayList<>();

        void push(byte[] data) { for (byte b : data) incoming.add(b); }
        @Override public int read(byte[] dest, int offset, int count) {
            int n = Math.min(3, Math.min(incoming.size(), count));
            for (int i = 0; i < n; i++) dest[offset + i] = incoming.removeFirst();
            return n;
        }
        @Override public void write(byte[] data) throws IOException {
            writes.add(data.clone());
            if (clockPending) {
                clockPending = false;
                assertEquals(8, data.length);
                assertTrue(crcOk(data));
                if (rejectClockPayload) { push(new byte[]{NAK}); return; }
                clock = readClock(data);
                push(new byte[]{ACK});
                return;
            }
            switch (text(data)) {
                case "\n" -> push(WAKE);
                case "GETTIME\n" -> { push(new byte[]{ACK}); push(encodeClock(clock)); }
                case "SETTIME\n" -> { clockPending = true; push(new byte[]{ACK}); }
                case "EEBRD 2D 01\n" -> {
                    push(new byte[]{ACK});
                    byte[] result = appendCrc(new byte[]{(byte) current});
                    if (badIntervalRead) result[2] ^= 1;
                    push(result);
                }
                default -> {
                    if (!text(data).startsWith("SETPER ")) throw new IOException("Unexpected write");
                    current = Integer.parseInt(text(data).strip().split(" ")[1]);
                    // Even a rejected/missing ACK can follow a destructive write.
                    push(new byte[]{(byte) (rejectIntervalWrite ? NAK : ACK)});
                }
            }
        }
        @Override public void purge() { incoming.clear(); }
        @Override public void close() {}
        long writesOf(String command) {
            return writes.stream().filter(b -> text(b).equals(command + "\n")).count();
        }
    }

    final ByteArrayOutputStream messages = new ByteArrayOutputStream();
    final PrintStream output = new PrintStream(messages);

    @Test void validatesCliBeforeHardwareAccess() {
        assertNull(Maintenance.parse(new String[]{"--get-logger-interval"}).minutes());
        var request = Maintenance.parse(new String[]{"--set-logger-interval", "10",
                "--confirm-clear-archive", "/tmp/proxy.properties"});
        assertEquals(10, request.minutes());
        assertEquals(Path.of("/tmp/proxy.properties"), request.configuration());
        for (String invalid : List.of("0", "2", "20", "121", "-1", "text"))
            assertThrows(IllegalArgumentException.class, () -> Maintenance.parse(
                    new String[]{"--set-logger-interval", invalid, "--confirm-clear-archive"}));
        assertThrows(IllegalArgumentException.class, () -> Maintenance.parse(
                new String[]{"--set-logger-interval", "5"}));
        assertThrows(IllegalArgumentException.class, () -> Maintenance.parse(
                new String[]{"--set-logger-interval", "5", "proxy.properties"}));
        assertThrows(IllegalArgumentException.class, () -> Maintenance.parse(
                new String[]{"--get-logger-interval", "--confirm-clear-archive"}));
    }

    @Test void clockWriteWaitsForFirstAckAndSendsCorrectBinaryTimeWithCrc() throws Exception {
        FakePort port = new FakePort();
        ConsoleLink link = new ConsoleLink(port);
        LocalDateTime target = LocalDateTime.of(2026, 12, 25, 15, 27, 3);
        link.setTime(() -> {
            assertTrue(port.clockPending);
            return target;
        });
        assertEquals(target, link.getTime());
        assertEquals(1, port.writesOf("SETTIME"));
        assertArrayEquals(encodeClock(target), port.writes.get(2));
    }

    @Test void clockWriteWithRejectedFinalAckIsNotRetried() {
        FakePort port = new FakePort();
        port.rejectClockPayload = true;
        assertThrows(IOException.class, () -> new ConsoleLink(port).setTime(() -> port.clock.plusMinutes(1)));
        assertEquals(1, port.writesOf("SETTIME"));
    }

    @Test void sameIntervalIsNotWritten() throws Exception {
        FakePort port = new FakePort();
        Maintenance.changeInterval(new ConsoleLink(port), 5, output, () -> fail("No write should occur"));
        assertEquals(0, port.writesOf("SETPER 5"));
        assertEquals(1, port.writesOf("EEBRD 2D 01"));
        assertTrue(messages.toString().contains("archive retained"));
    }

    @Test void writesDifferentIntervalExactlyOnceAndVerifiesReadback() throws Exception {
        FakePort port = new FakePort();
        Maintenance.changeInterval(new ConsoleLink(port), 10, output, () -> {});
        assertEquals(10, port.current);
        assertEquals(1, port.writesOf("SETPER 10"));
        assertEquals(2, port.writesOf("EEBRD 2D 01"));
        assertTrue(messages.toString().contains("Verified"));
    }

    @Test void invalidInitialReadNeverWrites() {
        FakePort port = new FakePort();
        port.badIntervalRead = true;
        assertThrows(IOException.class, () -> Maintenance.changeInterval(new ConsoleLink(port), 10, output, () -> {}));
        assertEquals(0, port.writesOf("SETPER 10"));
    }

    @Test void uncertainSetperNeverRetries() {
        FakePort port = new FakePort();
        port.rejectIntervalWrite = true;
        IOException e = assertThrows(IOException.class, () -> Maintenance.changeInterval(
                new ConsoleLink(port), 10, output, () -> {}));
        assertTrue(e.getMessage().contains("may already be erased"));
        assertEquals(1, port.writesOf("SETPER 10"));
    }

    @Test void invalidationPrecedesWriteAndDoesNotRunForNoOp() throws Exception {
        FakePort port = new FakePort();
        Maintenance.changeInterval(new ConsoleLink(port), 5, output, () -> {},
                () -> fail("No-op must retain cache"));
        assertThrows(IOException.class, () -> Maintenance.changeInterval(new ConsoleLink(port), 10,
                output, () -> {}, () -> { throw new IOException("Disk unavailable"); }));
        assertEquals(0, port.writesOf("SETPER 10"));
        port.rejectIntervalWrite = true;
        var invalidated = new java.util.concurrent.atomic.AtomicBoolean();
        assertThrows(IOException.class, () -> Maintenance.changeInterval(new ConsoleLink(port), 10,
                output, () -> {}, () -> {
                    assertEquals(0, port.writesOf("SETPER 10"));
                    invalidated.set(true);
                }));
        assertTrue(invalidated.get());
        assertEquals(1, port.writesOf("SETPER 10"));
    }

    @Test void inconsistentReadbackNeverRetries() {
        FakePort port = new FakePort();
        assertThrows(IOException.class, () -> Maintenance.changeInterval(new ConsoleLink(port),
                10, output, () -> port.current = 15));
        assertEquals(1, port.writesOf("SETPER 10"));
        assertFalse(messages.toString().contains("Verified"));
    }
}
