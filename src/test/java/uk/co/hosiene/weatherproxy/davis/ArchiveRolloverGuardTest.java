// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import org.junit.jupiter.api.Test;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class ArchiveRolloverGuardTest {
    @Test void protectsOnlyLiveIncrementalDownloadAtFreshZeroPointer() {
        var guard = new ArchiveRolloverGuard();
        assertEquals(513, guard.pageLimit(false, true, 0));
        assertEquals(513, guard.pageLimit(true, false, 0));
        assertEquals(513, guard.pageLimit(true, true, -1));
        assertEquals(513, guard.pageLimit(true, true, 2559));
        assertEquals(513, guard.pageLimit(true, true, 1));
        assertEquals(8, guard.pageLimit(true, true, 0));
    }

    @Test void retriesOnAdvanceOrBoundedTimeoutAndNeverDefersTwice() {
        var guard = new ArchiveRolloverGuard();
        long now = 1000;
        guard.deferred(now);
        assertTrue(guard.waiting());
        assertFalse(guard.retryDue(0, 1, now + TimeUnit.SECONDS.toNanos(89)));
        assertFalse(guard.retryDue(-1, 1, now));
        assertTrue(guard.retryDue(1, 1, now));
        assertTrue(guard.retryDue(0, 1, now + TimeUnit.SECONDS.toNanos(90)));
        assertTrue(guard.retryDue(-1, 1, now + TimeUnit.SECONDS.toNanos(90)));
        guard.beginRetry();
        assertFalse(guard.waiting());
        assertEquals(513, guard.pageLimit(true, true, 0));
        guard.reset();
        assertEquals(8, guard.pageLimit(true, true, 0));
    }
}
