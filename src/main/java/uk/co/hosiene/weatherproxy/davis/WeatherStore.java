// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.time.LocalDateTime;
import java.time.Instant;
import java.util.concurrent.atomic.LongAdder;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;
import static uk.co.hosiene.weatherproxy.davis.Protocol.*;

/** Thread-safe latest real packets, console metadata, and a bounded archive snapshot. */
final class WeatherStore {
    static final int MAX_ARCHIVE_RECORDS = 2560;
    private record Sample(byte[] bytes, long at) {
        Sample(byte[] bytes) { this(bytes.clone(), System.nanoTime()); }
        boolean fresh(int seconds) { return System.nanoTime() - at <= TimeUnit.SECONDS.toNanos(seconds); }
    }
    private record ClockSample(LocalDateTime time, long at) {}
    private record Archive(List<ArchiveRecord> records, long at, boolean available) {}

    private final AtomicReferenceArray<Sample> live = new AtomicReferenceArray<>(2);
    private final Map<String, Sample> metadata = new ConcurrentHashMap<>();
    private volatile ClockSample clock;
    private volatile Archive archive;
    private volatile boolean ready;
    private volatile boolean connected;
    private final Instant started = Instant.now();
    private final LongAdder physical1 = new LongAdder(), physical2 = new LongAdder();
    private final LongAdder sent1 = new LongAdder(), sent2 = new LongAdder(), archiveRequests = new LongAdder();
    private volatile Instant lastArchiveRefresh;
    private volatile int loggerInterval = -1;

    void connected() { connected = true; }
    void loggerInterval(int interval) { loggerInterval = interval; }
    void sentLoop(int type) { (type == 0 ? sent1 : sent2).increment(); }
    void servedArchive() { archiveRequests.increment(); }

    record Status(boolean connected, boolean ready, Instant started, long physical1, long physical2,
                  long sent1, long sent2, long archiveRequests, int nextRecord, long loop1AgeMs,
                  long loop2AgeMs, int archiveCount, boolean archiveAvailable, Instant lastArchiveRefresh,
                  LocalDateTime oldest, LocalDateTime newest, int loggerInterval) {}

    Status status() {
        Sample first = live.get(0), second = live.get(1);
        Archive a = archive;
        List<ArchiveRecord> records = a == null ? List.of() : a.records();
        int pointer = first == null ? -1 : u16(first.bytes(), 5);
        return new Status(connected, ready, started, physical1.sum(), physical2.sum(),
                sent1.sum(), sent2.sum(), archiveRequests.sum(),
                pointer >= 0 && pointer < MAX_ARCHIVE_RECORDS ? pointer : -1,
                ageMs(first), ageMs(second), records.size(), a != null && a.available(),
                lastArchiveRefresh, records.isEmpty() ? null : records.getFirst().time(),
                records.isEmpty() ? null : records.getLast().time(), loggerInterval);
    }

    private static long ageMs(Sample s) {
        return s == null ? -1 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - s.at());
    }

    void ready(boolean value) { ready = value; }
    boolean ready() { return ready; }

    // Clear on every lost physical connection; never continue serving old live packets indefinitely.
    void offline() {
        ready = false;
        connected = false;
        loggerInterval = -1;
        live.set(0, null);
        live.set(1, null);
        metadata.clear();
        clock = null;
        archiveUnavailable(); // retain only the cursor/snapshot for reconnect refresh
    }

    void publishLoop(int type, byte[] raw) {
        if (!validLoop(raw, type)) throw new IllegalArgumentException("Invalid LOOP");
        live.set(type, new Sample(raw));
        (type == 0 ? physical1 : physical2).increment();
    }
    boolean hasLoop(int type, int age) {
        Sample s = live.get(type);
        return s != null && s.fresh(age);
    }
    byte[] loop(int type, int age) {
        Sample s = live.get(type);
        return ready && s != null && s.fresh(age) ? s.bytes().clone() : null;
    }

    void put(String key, byte[] data) { metadata.put(key, new Sample(data)); }
    byte[] get(String key, int maxAgeSeconds) {
        Sample s = metadata.get(key);
        return ready && s != null && s.fresh(maxAgeSeconds) ? s.bytes().clone() : null;
    }

    void clearClock() { clock = null; }
    void setClock(LocalDateTime time) { clock = new ClockSample(time, System.nanoTime()); }
    byte[] clock() {
        ClockSample c = clock;
        if (!ready || c == null || System.nanoTime() - c.at() > TimeUnit.MINUTES.toNanos(3)) return null;
        // Advance the last actually measured console clock, not the proxy host's wall clock.
        return encodeClock(c.time().plusNanos(System.nanoTime() - c.at()));
    }

    synchronized void publishArchive(List<ArchiveRecord> received, boolean full) {
        mergeArchive(received, full, true);
    }

    /** A completed CRC-valid pass is a checkpoint, not yet a caught-up archive. */
    synchronized void stageArchive(List<ArchiveRecord> received, boolean full) {
        mergeArchive(received, full, false);
    }

    private void mergeArchive(List<ArchiveRecord> received, boolean full, boolean available) {
        TreeMap<LocalDateTime, ArchiveRecord> map = new TreeMap<>();
        Archive current = archive;
        if (!full && current != null)
            for (ArchiveRecord r : current.records()) map.put(r.time(), r);
        for (ArchiveRecord r : received) map.put(r.time(), r);
        while (map.size() > MAX_ARCHIVE_RECORDS) map.pollFirstEntry();
        archive = new Archive(List.copyOf(map.values()), System.nanoTime(), available);
    }

    List<ArchiveRecord> archiveSnapshot() {
        Archive current = archive;
        return current == null ? List.of() : current.records();
    }

    // A restored disk snapshot is a private checkpoint, not live verified data.
    synchronized void restoreArchive(List<ArchiveRecord> records) {
        archive = new Archive(List.copyOf(records), 0, false);
    }

    synchronized void clearArchive() {
        archive = null;
    }

    synchronized void archiveUnavailable() {
        Archive current = archive;
        if (current != null) archive = new Archive(current.records(), current.at(), false);
    }

    synchronized void archiveCaughtUp() {
        Archive current = archive;
        if (current != null) {
            archive = new Archive(current.records(), System.nanoTime(), true);
            lastArchiveRefresh = Instant.now();
        }
    }

    LocalDateTime latestArchive() {
        Archive a = archive;
        return a == null || a.records().isEmpty() ? null : a.records().getLast().time();
    }

    List<ArchiveRecord> archiveAfter(LocalDateTime time, int maxAgeSeconds) {
        Archive a = archive;
        if (!ready || a == null || !a.available() || System.nanoTime() - a.at() > TimeUnit.SECONDS.toNanos(maxAgeSeconds))
            return null; // unavailable, NOT an empty successful result
        return a.records().stream().filter(r -> time == null || r.time().isAfter(time)).toList();
    }
}
