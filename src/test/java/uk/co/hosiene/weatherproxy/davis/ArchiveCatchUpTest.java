// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static uk.co.hosiene.weatherproxy.davis.Protocol.*;

class ArchiveCatchUpTest {
    @Test void unchangedPointerNeedsOnlyOneTransfer() throws Exception {
        var passes = new AtomicInteger();
        var result = ArchiveCatchUp.run(() -> 25, pointer -> passes.incrementAndGet());
        assertTrue(result.caughtUp());
        assertEquals(1, passes.get());
        assertEquals(25, result.pointer());
    }

    @Test void recordsLoggedDuringFullAndCatchUpPassesAreRetainedBeforePublish() throws Exception {
        var t = LocalDateTime.of(2026, 12, 25, 12, 0);
        var physical = new ArrayList<ArchiveRecord>();
        physical.add(ProtocolTest.record(t, 1));
        physical.add(ProtocolTest.record(t.plusMinutes(1), 2));
        var store = new WeatherStore();
        store.ready(true);
        var pass = new AtomicInteger();
        var queries = new ArrayList<LocalDateTime>();
        var result = ArchiveCatchUp.run(physical::size, pointer -> {
            int n = pass.incrementAndGet();
            var synced = ArchiveSync.refresh(store.archiveSnapshot(), false, after -> {
                queries.add(after);
                var snapshot = physical.stream().filter(r -> after == null || r.time().isAfter(after)).toList();
                // Logger writes while the already-determined snapshot is transferred.
                if (n == 1) {
                    physical.add(ProtocolTest.record(t.plusMinutes(2), 3));
                    physical.add(ProtocolTest.record(t.plusMinutes(3), 4));
                } else if (n == 2) {
                    physical.add(ProtocolTest.record(t.plusMinutes(4), 5));
                }
                return snapshot;
            }, () -> fail("Overlap must remain valid"));
            store.stageArchive(synced.received(), synced.full());
            assertNull(store.archiveAfter(null, 300), "Incomplete checkpoint must not be served");
        });
        assertTrue(result.caughtUp());
        assertEquals(3, result.passes());
        assertEquals(5, result.pointer());
        assertNull(queries.get(0));
        assertEquals(t, queries.get(1));
        assertEquals(t.plusMinutes(2), queries.get(2));
        assertEquals(physical.stream().map(ArchiveRecord::time).toList(),
                store.archiveSnapshot().stream().map(ArchiveRecord::time).toList());
        store.archiveCaughtUp();
        assertEquals(5, store.archiveAfter(null, 300).size());
    }

    @Test void ringWrapTriggersCatchUp() throws Exception {
        var pointers = new ArrayDeque<>(List.of(2559, 1, 1));
        var sampledBefore = new ArrayList<Integer>();
        var result = ArchiveCatchUp.run(pointers::removeFirst, sampledBefore::add);
        assertEquals(List.of(2559, 1), sampledBefore);
        assertTrue(result.caughtUp());
        assertEquals(2, result.passes());
        assertEquals(1, result.pointer());
    }

    @Test void continuousWritesOrUnknownPointerCannotDeclareCatchUp() throws Exception {
        var pointer = new AtomicInteger();
        var continuouslyChanging = ArchiveCatchUp.run(pointer::getAndIncrement, before -> {});
        assertFalse(continuouslyChanging.caughtUp());
        assertEquals(ArchiveCatchUp.MAX_PASSES, continuouslyChanging.passes());
        assertFalse(ArchiveCatchUp.run(() -> -1, before -> {}).caughtUp());
        assertFalse(ArchiveCatchUp.run(() -> 65535, before -> {}).caughtUp());
    }

    @Test void invalidSampleThenStableSamplesRequiresAnotherCompletePass() throws Exception {
        var pointers = new ArrayDeque<>(List.of(-1, 7, 7));
        var result = ArchiveCatchUp.run(pointers::removeFirst, pointer -> {});
        assertTrue(result.caughtUp());
        assertEquals(2, result.passes());
    }

    @Test void failedTransferDoesNotContinueToPointerVerification() {
        var pointerReads = new AtomicInteger();
        assertThrows(IOException.class, () -> ArchiveCatchUp.run(pointerReads::incrementAndGet,
                before -> { throw new IOException("CRC loss"); }));
        assertEquals(1, pointerReads.get());
    }
}
