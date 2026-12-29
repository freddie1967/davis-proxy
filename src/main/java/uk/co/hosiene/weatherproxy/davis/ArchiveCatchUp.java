// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.io.IOException;

/** Verify that no logger write occurred during a completed archive pass. */
final class ArchiveCatchUp {
    static final int MAX_PASSES = 4; // initial pass plus at most three catch-up passes
    private ArchiveCatchUp() {}

    @FunctionalInterface interface PointerReader { int read() throws IOException; }
    @FunctionalInterface interface Pass { void download(int beforePointer) throws IOException; }
    record Result(boolean caughtUp, int pointer, int passes) {}

    static boolean validPointer(int pointer) {
        return pointer >= 0 && pointer < WeatherStore.MAX_ARCHIVE_RECORDS;
    }

    static Result run(PointerReader pointer, Pass pass) throws IOException {
        int before = pointer.read();
        for (int attempt = 1; attempt <= MAX_PASSES; attempt++) {
            pass.download(before);
            int after = pointer.read();
            // Unknown/invalid samples are not evidence of a stable pointer.
            // Equality handles ring-buffer wrap correctly for normal transfer lengths.
            if (validPointer(before) && before == after)
                return new Result(true, after, attempt);
            before = after;
        }
        return new Result(false, before, MAX_PASSES);
    }
}
