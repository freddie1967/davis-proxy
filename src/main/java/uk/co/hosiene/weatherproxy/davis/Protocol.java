// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

/** Wire formats from the Davis Communications Reference, rev. 2.6.1. */
final class Protocol {
    static final int ACK = 0x06, NAK = 0x21, BAD_CRC = 0x18, ESC = 0x1b;
    static final int LOOP_SIZE = 99, RECORD_SIZE = 52, PAGE_SIZE = 267;
    static final byte[] WAKE = ascii("\n\r"), OK = ascii("\n\rOK\n\r");

    private Protocol() {}

    static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }
    static String text(byte[] data) { return new String(data, StandardCharsets.US_ASCII); }

    // CRC-16, polynomial 0x1021, initial 0, no final XOR. Wire CRC is big-endian.
    static int crc(byte[] data, int length) {
        int crc = 0;
        for (int i = 0; i < length; i++) {
            crc ^= (data[i] & 0xff) << 8;
            for (int bit = 0; bit < 8; bit++) {
                crc = ((crc << 1) ^ ((crc & 0x8000) != 0 ? 0x1021 : 0)) & 0xffff;
            }
        }
        return crc;
    }
    static boolean crcOk(byte[] data) { return crc(data, data.length) == 0; }

    static byte[] appendCrc(byte[] payload) {
        byte[] result = Arrays.copyOf(payload, payload.length + 2);
        int c = crc(payload, payload.length);
        result[payload.length] = (byte) (c >>> 8);
        result[payload.length + 1] = (byte) c;
        return result;
    }

    static byte[] checked(byte[] data, String description) throws IOException {
        if (!crcOk(data)) throw new IOException("Bad CRC: " + description);
        return data;
    }

    static int u16(byte[] data, int offset) {
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8);
    }

    static void put16(byte[] data, int offset, int value) {
        data[offset] = (byte) value;
        data[offset + 1] = (byte) (value >>> 8);
    }

    static boolean validLoop(byte[] data, int type) {
        return data.length == LOOP_SIZE && data[0] == 'L' && data[1] == 'O' && data[2] == 'O'
                && data[4] == type && crcOk(data);
    }

    /** Null means an empty/invalid timestamp; not a missing weather reading. */
    static LocalDateTime archiveStamp(byte[] record) {
        int d = u16(record, 0), t = u16(record, 2);
        if (d == 0 || d == 0xffff || t == 0xffff) return null;
        try {
            return LocalDateTime.of(2000 + (d >>> 9), (d >>> 5) & 15, d & 31,
                    t / 100, t % 100);
        } catch (DateTimeException e) { return null; }
    }

    static byte[] dateRequest(LocalDateTime stamp) {
        byte[] data = new byte[4];
        if (stamp != null) {
            if (stamp.getYear() < 2000 || stamp.getYear() > 2127)
                throw new IllegalArgumentException("Year outside Davis archive range");
            put16(data, 0, stamp.getDayOfMonth() + 32 * stamp.getMonthValue() + 512 * (stamp.getYear() - 2000));
            put16(data, 2, 100 * stamp.getHour() + stamp.getMinute());
        }
        return appendCrc(data);
    }
    static boolean zeroRequest(byte[] data) {
        return u16(data, 0) == 0 && u16(data, 2) == 0;
    }

    static byte[] pageHeader(int pages, int offset) {
        byte[] b = new byte[4];
        put16(b, 0, pages);
        put16(b, 2, offset);
        return appendCrc(b);
    }

    static byte[] archivePage(int index, List<ArchiveRecord> records) {
        byte[] data = new byte[PAGE_SIZE - 2];
        Arrays.fill(data, (byte) 0xff);
        data[0] = (byte) index;
        int from = index * 5;
        for (int i = 0; i < 5 && from + i < records.size(); i++) {
            System.arraycopy(records.get(from + i).bytes(), 0, data, 1 + i * RECORD_SIZE, RECORD_SIZE);
        }
        return appendCrc(data);
    }

    static boolean validLoggerInterval(int minutes) {
        return switch (minutes) {
            case 1, 5, 10, 15, 30, 60, 120 -> true;
            default -> false;
        };
    }

    static LocalDateTime readClock(byte[] data) throws IOException {
        checked(data, "GETTIME");
        try {
            return LocalDateTime.of(1900 + (data[5] & 0xff), data[4] & 0xff, data[3] & 0xff,
                    data[2] & 0xff, data[1] & 0xff, data[0] & 0xff);
        } catch (DateTimeException e) { throw new IOException("Invalid console clock", e); }
    }
    static byte[] encodeClock(LocalDateTime time) {
        return appendCrc(new byte[]{(byte) time.getSecond(), (byte) time.getMinute(),
                (byte) time.getHour(), (byte) time.getDayOfMonth(), (byte) time.getMonthValue(),
                (byte) (time.getYear() - 1900)});
    }

    record ArchiveRecord(LocalDateTime time, byte[] bytes) {
        ArchiveRecord {
            if (time == null || bytes.length != RECORD_SIZE) throw new IllegalArgumentException("Archive record");
            bytes = bytes.clone();
        }
        @Override public byte[] bytes() { return bytes.clone(); }
    }
}
