// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static uk.co.hosiene.weatherproxy.davis.Protocol.*;

class ArchiveSyncTest {
    private final LocalDateTime t = LocalDateTime.of(2026, 12, 24, 12, 0);
    private final ArchiveRecord first = ProtocolTest.record(t, 10);
    private final ArchiveRecord last = ProtocolTest.record(t.plusMinutes(5), 20);
    private final ArchiveRecord next = ProtocolTest.record(t.plusMinutes(10), 30);
    private final List<ArchiveRecord> saved = List.of(first, last);

    @Test void overlappingRecordProvesCheckpointAndMergesOnlyNewRecords() throws Exception {
        var result = ArchiveSync.refresh(saved, false, after -> {
            assertEquals(t, after);
            return List.of(ProtocolTest.record(last.time(), 20), next);
        }, () -> fail("Unexpected full refresh"));
        assertFalse(result.full());
        var store = new WeatherStore();
        store.restoreArchive(saved);
        store.publishArchive(result.received(), result.full());
        assertEquals(List.of(t, last.time(), next.time()),
                store.archiveSnapshot().stream().map(ArchiveRecord::time).toList());
    }

    @Test void noNewRecordsStillVerifiesOverlap() throws Exception {
        var result = ArchiveSync.refresh(saved, false, after -> {
            assertEquals(t, after);
            return List.of(last);
        }, () -> fail("Unexpected full refresh"));
        assertFalse(result.full());
        assertEquals(1, result.received().size());
    }

    @Test void missingOrChangedOverlapInvalidatesBeforeFullDownload() throws Exception {
        for (var returned : List.of(List.<ArchiveRecord>of(), List.of(next),
                List.of(ProtocolTest.record(last.time(), 99), next))) {
            var invalidated = new AtomicBoolean();
            var queries = new ArrayList<LocalDateTime>();
            var result = ArchiveSync.refresh(saved, false, after -> {
                queries.add(after);
                if (after != null) return returned;
                assertTrue(invalidated.get());
                return List.of(next);
            }, () -> invalidated.set(true));
            assertEquals(2, queries.size());
            assertEquals(t, queries.getFirst());
            assertNull(queries.getLast());
            assertTrue(result.full());
            assertEquals(List.of(next), result.received());
        }
    }

    @Test void fullFailureAfterOverlapMismatchDoesNotSilentlyReturnOldRecords() {
        var invalidated = new AtomicBoolean();
        assertThrows(IOException.class, () -> ArchiveSync.refresh(saved, false, after -> {
            if (after != null) return List.of();
            throw new IOException("Interrupted");
        }, () -> invalidated.set(true)));
        assertTrue(invalidated.get());
    }

    @Test void firstRunOrSingleRecordUsesFullDownload() throws Exception {
        for (var prior : List.of(List.<ArchiveRecord>of(), List.of(first))) {
            var result = ArchiveSync.refresh(prior, false, after -> {
                assertNull(after);
                return saved;
            }, () -> fail("No invalidation needed"));
            assertTrue(result.full());
        }
    }
}
