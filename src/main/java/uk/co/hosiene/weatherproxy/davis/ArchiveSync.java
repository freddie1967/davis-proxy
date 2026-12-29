// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import static uk.co.hosiene.weatherproxy.davis.Protocol.*;

/** Confirm the saved checkpoint against the actual logger before merging records. */
final class ArchiveSync {
    private ArchiveSync() {}

    @FunctionalInterface interface Downloader {
        List<ArchiveRecord> download(LocalDateTime after) throws IOException;
    }
    @FunctionalInterface interface Invalidate {
        void run();
    }
    record Result(List<ArchiveRecord> received, boolean full) {}

    static Result refresh(List<ArchiveRecord> previous, boolean full, Downloader download,
                          Invalidate invalidate) throws IOException {
        // For an empty or one-record logger, a full download is also cheap and
        // there is no penultimate timestamp from which to verify an overlap.
        if (full || previous.size() < 2) return new Result(download.download(null), true);
        ArchiveRecord newest = previous.getLast();
        LocalDateTime checkpoint = previous.get(previous.size() - 2).time();
        List<ArchiveRecord> received = download.download(checkpoint);
        boolean match = received.stream().anyMatch(r -> r.time().equals(newest.time())
                && Arrays.equals(r.bytes(), newest.bytes()));
        if (match) return new Result(received, false);

        // The checkpoint may have been overwritten, the logger cleared, or its
        // contents changed. Rebuild instead of combining unrelated snapshots.
        invalidate.run();
        return new Result(download.download(null), true);
    }
}
