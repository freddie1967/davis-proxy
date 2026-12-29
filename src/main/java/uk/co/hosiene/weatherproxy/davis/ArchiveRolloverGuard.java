// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.util.concurrent.TimeUnit;

/** Defer at most once per catch-up when pointer zero announces an excessive transfer. */
final class ArchiveRolloverGuard {
    static final int INCREMENTAL_PAGE_LIMIT = 8;
    private boolean used;
    private boolean waiting;
    private long deferredAt;

    int pageLimit(boolean live, boolean incremental, int freshPointer) {
        return live && incremental && freshPointer == 0 && !used
                ? INCREMENTAL_PAGE_LIMIT : 513;
    }

    void deferred(long now) {
        used = waiting = true;
        deferredAt = now;
    }

    boolean waiting() { return waiting; }

    boolean retryDue(int pointer, int loggerInterval, long now) {
        long waitSeconds = loggerInterval > 0 ? loggerInterval * 60L + 30 : 300;
        return (ArchiveCatchUp.validPointer(pointer) && pointer != 0)
                || now - deferredAt >= TimeUnit.SECONDS.toNanos(waitSeconds);
    }

    void beginRetry() { waiting = false; }

    void reset() {
        used = waiting = false;
    }
}
