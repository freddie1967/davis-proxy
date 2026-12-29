// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static uk.co.hosiene.weatherproxy.davis.Protocol.*;

class ArchiveCacheTest {
    @TempDir Path directory;
    private final LocalDateTime t = LocalDateTime.of(2026, 12, 24, 12, 0);
    private List<ArchiveRecord> sample() {
        return List.of(ProtocolTest.record(t, 10), ProtocolTest.record(t.plusMinutes(5), 20));
    }

    @Test void persistsRawRecordsAcrossInstancesWithoutUnchangedWrites() throws Exception {
        Path path = directory.resolve("archive.bin");
        var writer = new ArchiveCache(path, "fake");
        assertTrue(writer.load(5).isEmpty());
        var records = sample();
        assertTrue(writer.save(records, 5));
        var reader = new ArchiveCache(path, "fake");
        var restored = reader.load(5);
        assertEquals(2, restored.size());
        for (int i = 0; i < records.size(); i++) {
            assertEquals(records.get(i).time(), restored.get(i).time());
            assertArrayEquals(records.get(i).bytes(), restored.get(i).bytes());
        }
        assertFalse(reader.save(restored, 5));
        assertTrue(reader.save(List.of(restored.getFirst(), restored.getLast(),
                ProtocolTest.record(t.plusMinutes(10), 30)), 5));
        assertEquals(3, new ArchiveCache(path, "fake").load(5).size());
    }

    @Test void rejectsDifferentStationOrIntervalAndCorruptOrTruncatedFile() throws Exception {
        Path path = directory.resolve("archive.bin");
        var writer = new ArchiveCache(path, "fake");
        writer.save(sample(), 5);
        assertThrows(IOException.class, () -> new ArchiveCache(path, "other").load(5));
        assertThrows(IOException.class, () -> new ArchiveCache(path, "fake").load(10));
        byte[] original = Files.readAllBytes(path);
        byte[] damaged = original.clone();
        damaged[damaged.length - 33] ^= 1;
        Files.write(path, damaged);
        assertThrows(IOException.class, () -> new ArchiveCache(path, "fake").load(5));
        Files.write(path, Arrays.copyOf(original, 12));
        assertThrows(IOException.class, () -> new ArchiveCache(path, "fake").load(5));
        assertTrue(new ArchiveCache(path, "fake").save(sample(), 5));
        assertEquals(2, new ArchiveCache(path, "fake").load(5).size());
    }

    @Test void invalidateDeletesCheckpointAndDoesNotDeleteDirectories() throws Exception {
        Path path = directory.resolve("archive.bin");
        var cache = new ArchiveCache(path, "fake");
        cache.save(sample(), 5);
        cache.invalidate();
        assertFalse(Files.exists(path));
        assertTrue(cache.load(5).isEmpty());
        Files.createDirectory(path);
        assertThrows(IOException.class, cache::invalidate);
        assertTrue(Files.isDirectory(path));
    }

    @Test void maxArchiveSizeIsSmallAndRestoredHistoryNotServedUntilRefreshed() throws Exception {
        var records = new ArrayList<ArchiveRecord>();
        for (int i = 0; i < WeatherStore.MAX_ARCHIVE_RECORDS; i++)
            records.add(ProtocolTest.record(t.plusMinutes(i * 5L), i));
        Path path = directory.resolve("archive.bin");
        var cache = new ArchiveCache(path, "fake");
        cache.save(records, 5);
        assertTrue(Files.size(path) < 135_000);
        var store = new WeatherStore();
        store.restoreArchive(cache.load(5));
        store.ready(true);
        assertEquals(records.getLast().time(), store.latestArchive());
        assertNull(store.archiveAfter(null, 300));
        assertNull(store.loop(0, 30));
        store.publishArchive(List.of(ProtocolTest.record(t.plusMinutes(2560 * 5L), 9)), false);
        assertEquals(2560, store.archiveSnapshot().size());
        assertEquals(records.get(1).time(), store.archiveSnapshot().getFirst().time());
        assertEquals(2560, store.archiveAfter(null, 300).size());
    }

    @Test void relativeCachePathIsResolvedAgainstConfiguration() throws Exception {
        Path config = directory.resolve("proxy.properties");
        Files.writeString(config, "serial.port=fake\n");
        var settings = Config.load(config).archiveCache();
        assertTrue(settings.enabled());
        assertEquals(directory.resolve("archive-cache.bin"), settings.file());
        Files.writeString(config, "serial.port=fake\narchive.cache.enabled=false\narchive.cache.file=data/cache.bin\n");
        settings = Config.load(config).archiveCache();
        assertFalse(settings.enabled());
        assertEquals(directory.resolve("data/cache.bin"), settings.file());
        Files.writeString(config, "serial.port=fake\narchive.cache.file=proxy.properties\n");
        assertThrows(IllegalArgumentException.class, () -> Config.load(config));
    }
}
