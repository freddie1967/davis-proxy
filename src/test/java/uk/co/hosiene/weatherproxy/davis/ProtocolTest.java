// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import org.junit.jupiter.api.Test;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static uk.co.hosiene.weatherproxy.davis.Protocol.*;

class ProtocolTest {
    static ArchiveRecord record(LocalDateTime t, int value) {
        byte[] b = new byte[RECORD_SIZE];
        System.arraycopy(dateRequest(t), 0, b, 0, 4);
        b[4] = (byte) value;
        return new ArchiveRecord(t, b);
    }

    static byte[] loop(int type, int value) {
        byte[] b = new byte[LOOP_SIZE - 2];
        b[0] = 'L'; b[1] = 'O'; b[2] = 'O'; b[4] = (byte) type;
        b[5] = (byte) value;
        b[95] = '\n'; b[96] = '\r';
        return appendCrc(b);
    }

    @Test void crcMatchesKnownVectors() {
        assertEquals(0x31c3, crc(ascii("123456789"), 9)); // CRC-16/XMODEM check value
        assertArrayEquals(new byte[]{(byte) 0xc6, (byte) 0xce, (byte) 0xa2, 0x03, (byte) 0xe2, (byte) 0xb4},
                appendCrc(new byte[]{(byte) 0xc6, (byte) 0xce, (byte) 0xa2, 0x03}));
    }
    @Test void loopValidationRejectsCorruptionAndWrongType() {
        byte[] data = loop(1, 10);
        assertTrue(validLoop(data, 1));
        assertFalse(validLoop(data, 0));
        data[20] ^= 1;
        assertFalse(validLoop(data, 1));
    }
    @Test void archivePagesHaveCorrectHeaderPaddingAndCrc() {
        var t = LocalDateTime.of(2026, 12, 24, 12, 0);
        var r = record(t, 10);
        byte[] header = pageHeader(1, 0);
        assertTrue(crcOk(header));
        assertEquals(1, u16(header, 0));
        byte[] p = archivePage(0, List.of(r));
        assertEquals(PAGE_SIZE, p.length);
        assertTrue(crcOk(p));
        assertArrayEquals(r.bytes(), Arrays.copyOfRange(p, 1, 53));
        assertNull(archiveStamp(Arrays.copyOfRange(p, 53, 105)));
        assertEquals(t, archiveStamp(r.bytes()));
    }
    @Test void clockRoundTripAndCacheCopies() throws Exception {
        var t = LocalDateTime.of(2026, 12, 24, 12, 0, 15);
        assertEquals(t, readClock(encodeClock(t)));
        var store = new WeatherStore();
        store.ready(true);
        byte[] p = loop(0, 10);
        store.publishLoop(0, p);
        p[0] = 0;
        assertTrue(validLoop(store.loop(0, 8), 0));
        store.offline();
        assertNull(store.loop(0, 8));
        assertNull(store.archiveAfter(null, 300));
    }
    @Test void archiveSnapshotSortsDeduplicatesAndFilters() {
        var t = LocalDateTime.of(2026, 12, 24, 12, 0);
        var s = new WeatherStore();
        s.ready(true);
        s.publishArchive(List.of(record(t.plusMinutes(5), 2), record(t, 1)), true);
        s.publishArchive(List.of(record(t.plusMinutes(5), 3), record(t.plusMinutes(10), 4)), false);
        assertEquals(3, s.archiveAfter(null, 300).size());
        assertEquals(2, s.archiveAfter(t, 300).size());
        assertEquals(3, s.archiveAfter(t, 300).getFirst().bytes()[4]);
        assertTrue(s.archiveAfter(t.plusMinutes(10), 300).isEmpty());
    }
}
