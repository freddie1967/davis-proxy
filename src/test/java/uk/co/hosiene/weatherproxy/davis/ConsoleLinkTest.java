// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static uk.co.hosiene.weatherproxy.davis.Protocol.*;

class ConsoleLinkTest {
    /** Simulates a fragmented, non-blocking physical port and one corrupted archive page. */
    private static final class FakePort implements Transport {
        final ArrayDeque<Byte> incoming = new ArrayDeque<>();
        final List<byte[]> writes = new ArrayList<>();
        final byte[] packet = ProtocolTest.loop(0, 7);
        final ArchiveRecord record = ProtocolTest.record(LocalDateTime.of(2026, 12, 24, 12, 0), 42);
        final byte[] page = archivePage(0, List.of(record));
        int stage;
        int announcedPages = 1;

        void push(byte[] data) { for (byte b : data) incoming.add(b); }
        @Override public int read(byte[] dest, int offset, int count) {
            int n = Math.min(7, Math.min(incoming.size(), count));
            for (int i = 0; i < n; i++) dest[offset + i] = incoming.removeFirst();
            return n;
        }
        @Override public void write(byte[] data) throws IOException {
            writes.add(data.clone());
            if (stage == 1 && data.length == 6 && crcOk(data)) {
                stage = 2;
                push(new byte[]{ACK}); push(pageHeader(announcedPages, 0)); return;
            }
            if (stage == 2 && Arrays.equals(data, new byte[]{ESC})) {
                stage = 0; return;
            }
            if (stage == 2 && Arrays.equals(data, new byte[]{ACK})) {
                stage = 3;
                byte[] bad = page.clone();
                bad[45] ^= 1;
                push(bad); return;
            }
            if (stage == 3 && Arrays.equals(data, new byte[]{NAK})) {
                stage = 0; push(page); return;
            }
            switch (text(data)) {
                case "\n" -> push(WAKE);
                case "LOOP 2\n" -> { push(new byte[]{ACK}); push(packet); push(packet); }
                case "LOOP 3\n" -> {
                    push(new byte[]{ACK}); push(packet);
                    byte[] bad = packet.clone(); bad[23] ^= 1; push(bad);
                    push(packet);
                }
                case "DMPAFT\n" -> { stage = 1; push(new byte[]{ACK}); }
                case "GETTIME\n" -> { push(new byte[]{ACK}); push(encodeClock(record.time())); }
                case "NVER\n" -> { push(OK); push(ascii("3.88\n\r")); }
                default -> throw new IOException("Unexpected serial write " + Arrays.toString(data));
            }
        }
        @Override public void purge() { incoming.clear(); }
        @Override public void close() {}
    }

    @Test void cancelsLargeHeaderBeforeAckAndImmediatelyResumesLoop() throws Exception {
        FakePort port = new FakePort();
        port.announcedPages = 513;
        ConsoleLink link = new ConsoleLink(port);
        assertThrows(ConsoleLink.ArchiveDeferred.class, () ->
                link.download(port.record.time().minusMinutes(1), ArchiveRolloverGuard.INCREMENTAL_PAGE_LIMIT));
        assertArrayEquals(new byte[]{ESC}, port.writes.getLast());
        assertFalse(port.writes.stream().anyMatch(b -> Arrays.equals(b, new byte[]{ACK})));
        List<byte[]> packets = new ArrayList<>();
        link.collectLoop(0, 2, packets::add);
        assertEquals(2, packets.size());
        port.announcedPages = 1;
        assertEquals(1, link.download(port.record.time().minusMinutes(1), 513).size());
    }

    @Test void skipsCorruptAlignedLoopPacket() throws Exception {
        FakePort port = new FakePort();
        List<byte[]> packets = new ArrayList<>();
        new ConsoleLink(port).collectLoop(0, 3, packets::add);
        assertEquals(2, packets.size());
        assertTrue(packets.stream().allMatch(p -> validLoop(p, 0)));
    }

    @Test void readsFragmentedLoopAndRetriesCorruptArchivePage() throws Exception {
        FakePort port = new FakePort();
        ConsoleLink link = new ConsoleLink(port);
        List<byte[]> packets = new ArrayList<>();
        assertEquals("3.88", link.textCommand("NVER"));
        assertEquals(port.record.time(), readClock(link.binaryCommand("GETTIME", 8, true)));
        link.collectLoop(0, 2, packets::add);
        assertEquals(2, packets.size());
        assertArrayEquals(port.packet, packets.getLast());
        var archive = link.download(null);
        assertEquals(1, archive.size());
        assertArrayEquals(port.record.bytes(), archive.getFirst().bytes());
        assertTrue(port.writes.stream().anyMatch(b -> Arrays.equals(b, new byte[]{NAK})));
    }
}
