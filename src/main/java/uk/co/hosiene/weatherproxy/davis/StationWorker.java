// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import static uk.co.hosiene.weatherproxy.davis.Protocol.*;

/** One owner and one sequential command stream for the physical serial port. */
final class StationWorker implements Runnable {
    private static final Logger LOG = Logger.getLogger(StationWorker.class.getName());
    private final Config config;
    private final WeatherStore store;
    private final DailyClockSync clockSync;
    private final ArchiveCache diskCache;
    private final ArchiveRolloverGuard rolloverGuard = new ArchiveRolloverGuard();
    private int archiveInterval = -1;
    private int nextRecord = -1;
    private int archivedPointer = -1;
    private long archiveAt, clockAt, rxAt, hilowsAt;
    private boolean fullArchiveRequired, fullArchiveRetryDelayed, catchUpPending;
    private static final int CATCH_UP_RETRY_SECONDS = 10;
    private LocalDateTime lastConsoleTime;
    private long lastConsoleTimeAt;

    StationWorker(Config config, WeatherStore store) {
        this.config = config;
        this.store = store;
        this.diskCache = config.archiveCache().enabled()
                ? new ArchiveCache(config.archiveCache().file(), config.serialPort()) : null;
        this.clockSync = new DailyClockSync(config.clockSync(), Clock.systemUTC());
    }

    @Override public void run() {
        while (!Thread.currentThread().isInterrupted()) {
            try (Transport transport = Transport.openSerial(config)) {
                ConsoleLink console = new ConsoleLink(transport);
                console.recover();
                store.connected();
                LOG.info("Physical console connected on " + config.serialPort());
                initialise(console);
                while (!Thread.currentThread().isInterrupted()) {
                    collect(console, config.loopBatch());
                    maintain(console);
                }
            } catch (IOException | RuntimeException e) {
                if (!Thread.currentThread().isInterrupted()) LOG.warning("Station unavailable, reconnecting: " + e);
            } finally { store.offline(); }
            try { Transport.sleep(5000); }
            catch (IOException e) { return; }
        }
    }

    private void initialise(ConsoleLink console) throws IOException {
        nextRecord = archivedPointer = -1;
        rolloverGuard.reset();
        // Retain any outstanding full refresh across a serial reconnect.
        fullArchiveRetryDelayed = false;
        lastConsoleTime = null;
        // Read real identity and configuration, not synthetic constants.
        optional(console, () -> store.put("NVER", ascii(console.textCommand("NVER"))));
        optional(console, () -> store.put("VER", ascii(console.textCommand("VER"))));
        optional(console, () -> store.put("WRD", console.binaryCommand("WRD\u0012M", 1, false)));
        refreshClock(console);
        int[] observedInterval = {-1};
        optional(console, () -> {
            byte[] eeprom = console.binaryCommand("GETEE", 4098, true);
            store.put("EEPROM", eeprom);
            observedInterval[0] = eeprom[0x2d] & 0xff;
        });
        // Direct EEPROM read is preferred; the full EEPROM is a CRC-checked fallback.
        optional(console, () -> {
            byte[] interval = console.binaryCommand("EEBRD 2D 01", 3, true);
            store.put("INTERVAL", interval);
            observedInterval[0] = interval[0] & 0xff;
        });
        store.loggerInterval(validLoggerInterval(observedInterval[0]) ? observedInterval[0] : -1);
        refreshRx(console);
        refreshHilows(console);
        if (config.archiveEnabled()) {
            prepareArchive(observedInterval[0]);
            LOG.info(store.archiveSnapshot().size() >= 2 && !fullArchiveRequired
                    ? "Synchronising console archive from verified-overlap checkpoint"
                    : "Synchronising full console archive; this may take a few minutes");
            tryRefreshArchive(console, fullArchiveRequired || store.latestArchive() == null);
        }
        // Archive loading can be slow; sample the console clock again.
        refreshClock(console);
        for (int attempt = 0; attempt < 3; attempt++) {
            collect(console, 1);
            if (store.hasLoop(0, config.loop1AgeSeconds())
                    && (!config.loop2() || store.hasLoop(1, config.loop2AgeSeconds()))) break;
        }
        if (!store.hasLoop(0, config.loop1AgeSeconds())
                || (config.loop2() && !store.hasLoop(1, config.loop2AgeSeconds())))
            throw new IOException("No CRC-valid live packets received during startup");
        store.ready(true);
        LOG.info("Ready: serving cached station data");
    }

    private void prepareArchive(int observedInterval) {
        if (!validLoggerInterval(observedInterval)) {
            LOG.warning("Logger interval unavailable; rebuilding archive without persistent cache");
            archiveInterval = -1;
            requireFullArchiveRefresh();
            return;
        }
        if (archiveInterval != -1 && archiveInterval != observedInterval) {
            LOG.info("Logger interval changed; discarding old archive checkpoint");
            requireFullArchiveRefresh();
        }
        archiveInterval = observedInterval;
        if (diskCache != null && !fullArchiveRequired && store.latestArchive() == null) {
            try {
                var saved = diskCache.load(archiveInterval);
                if (!saved.isEmpty()) {
                    store.restoreArchive(saved);
                    LOG.info("Loaded " + saved.size() + " archive record(s) from " + config.archiveCache().file());
                }
            } catch (IOException e) {
                LOG.warning("Ignoring persistent archive cache; full download required: " + e.getMessage());
                requireFullArchiveRefresh();
            }
        }
        if (lastConsoleTime != null && store.latestArchive() != null
                && store.latestArchive().isAfter(lastConsoleTime.plusMinutes(1))) {
            LOG.warning("Archive checkpoint is ahead of console clock; rebuilding");
            requireFullArchiveRefresh();
        }
    }

    private void collect(ConsoleLink console, int count) throws IOException {
        console.collectLoop(0, count, raw -> {
            store.publishLoop(0, raw);
            nextRecord = u16(raw, 5);
        });
        if (config.loop2()) console.collectLoop(1, 1, raw -> store.publishLoop(1, raw));
    }

    private void maintain(ConsoleLink console) throws IOException {
        // A single maintenance operation between batches avoids stacking long pauses.
        // Clock has priority because clients use GETTIME to correct archive timestamps.
        if (elapsed(clockAt, 60)) {
            refreshClock(console);
        } else if (config.archiveEnabled() && archiveRefreshDue()) {
            tryRefreshArchive(console, fullArchiveRequired);
        } else if (elapsed(rxAt, 300)) {
            refreshRx(console);
        } else if (elapsed(hilowsAt, 300)) {
            refreshHilows(console);
        }
    }

    private void refreshClock(ConsoleLink console) throws IOException {
        LocalDateTime time = console.getTime();
        publishClock(time);

        var startup = clockSync.checkAtStartup(time);
        var check = startup.isPresent() ? startup : clockSync.check(time);
        if (check.isEmpty()) return;
        String reason = startup.isPresent() ? "Startup" : "Daily";
        Duration drift = check.orElseThrow();
        if (!clockSync.needsAdjustment(drift)) {
            LOG.info(reason + " clock check: drift " + drift.toSeconds() + " seconds; no adjustment needed");
            return;
        }
        var target = clockSync.targetTime();
        if (target.getYear() < 2000 || target.getYear() > 2127) {
            LOG.warning(reason + " clock sync skipped: host year is outside the Davis archive range");
            return;
        }
        LOG.info(reason + " clock sync: console " + time + ", host " + target
                + " (" + config.clockSync().zone() + "), adjustment " + drift.toSeconds() + " seconds");
        // The console can take a few seconds to settle. Do not serve an old clock
        // during a write; if an ACK is lost, the actual outcome may be unknown.
        store.clearClock();
        if (config.archiveEnabled() && drift.isNegative()
                && drift.abs().compareTo(Duration.ofMinutes(1)) >= 0) {
            requireFullArchiveRefresh();
        }
        try {
            console.setTime(clockSync::targetTime);
            Transport.sleep(5000);
            LocalDateTime readback = console.getTime();
            publishClock(readback);
            Duration remaining = Duration.between(readback, clockSync.targetTime());
            if (remaining.abs().compareTo(Duration.ofSeconds(5)) <= 0)
                LOG.info(reason + " clock sync verified: " + readback + ", residual drift "
                        + remaining.toSeconds() + " seconds");
            else
                LOG.warning("SETTIME acknowledged but readback differs by " + remaining.toSeconds()
                        + " seconds; not retrying this adjustment");
        } catch (IOException e) {
            throw new IOException(reason + " SETTIME could not be verified; console may have changed. "
                    + "No automatic retry of this check; reconnecting to read actual time.", e);
        }
    }

    private void publishClock(LocalDateTime time) {
        store.setClock(time);
        // A large backward clock adjustment requires a new archive snapshot once,
        // rather than repeatedly requesting full downloads during a DST overlap.
        long now = System.nanoTime();
        LocalDateTime expected = lastConsoleTime == null ? null
                : lastConsoleTime.plusNanos(now - lastConsoleTimeAt);
        if (expected != null && time.isBefore(expected.minusMinutes(1))) requireFullArchiveRefresh();
        if (lastConsoleTime == null && store.latestArchive() != null
                && store.latestArchive().isAfter(time.plusMinutes(1))) requireFullArchiveRefresh();
        lastConsoleTime = time;
        lastConsoleTimeAt = now;
        clockAt = now;
    }

    private void requireFullArchiveRefresh() {
        if (!config.archiveEnabled()) return;
        fullArchiveRequired = true;
        fullArchiveRetryDelayed = false;
        catchUpPending = false;
        rolloverGuard.reset();
        store.clearArchive();
        if (diskCache != null) {
            try { diskCache.invalidate(); }
            catch (IOException e) { LOG.warning("Could not invalidate disk archive cache: " + e.getMessage()); }
        }
    }

    private boolean archiveRefreshDue() {
        boolean fallbackDue = elapsed(archiveAt, config.archiveRefreshSeconds());
        // A failed full rebuild must not fall back to the old (possibly future)
        // checkpoint, but repeating a full download every batch is also harmful.
        if (fullArchiveRequired) return !fullArchiveRetryDelayed || fallbackDue;
        if (rolloverGuard.waiting())
            return rolloverGuard.retryDue(nextRecord, archiveInterval, System.nanoTime());
        // If the pass limit or a catch-up read failed, resume soon, but give
        // normal live polling a chance between attempts.
        if (catchUpPending) return elapsed(archiveAt, CATCH_UP_RETRY_SECONDS);
        return (nextRecord != archivedPointer && ArchiveCatchUp.validPointer(nextRecord)) || fallbackDue;
    }

    private void tryRefreshArchive(ConsoleLink console, boolean full) throws IOException {
        fullArchiveRequired |= full;
        if (rolloverGuard.waiting()) {
            rolloverGuard.beginRetry();
            LOG.info("Retrying deferred rollover archive refresh; observed logger pointer " + nextRecord);
        }
        store.archiveUnavailable();
        try {
            var result = ArchiveCatchUp.run(() -> sampleArchivePointer(console),
                    pointer -> archivePass(console, pointer));
            archiveAt = System.nanoTime();
            catchUpPending = !result.caughtUp();
            if (result.caughtUp()) {
                archivedPointer = result.pointer();
                rolloverGuard.reset();
                store.archiveCaughtUp();
                LOG.info("Archive caught up after " + result.passes() + " pass(es); "
                        + store.archiveSnapshot().size() + " retained record(s), next record " + archivedPointer);
            } else {
                LOG.warning("Archive catch-up could not confirm a stable logger pointer after "
                        + result.passes() + " passes; retaining checkpoint and retrying after live polling");
            }
        } catch (ConsoleLink.ArchiveDeferred e) {
            archiveAt = System.nanoTime();
            rolloverGuard.deferred(archiveAt);
            catchUpPending = true;
            // The checkpoint in memory and on disk is unchanged. Archive
            // service stays unavailable until verified catch-up; LOOP stays live.
            LOG.warning("Deferred incremental archive at logger pointer 0 (" + e.getMessage()
                    + "); keeping checkpoint and live polling; retry after pointer advances or timeout");
        } catch (IOException e) {
            LOG.warning("Archive unavailable; live polling will continue: " + e.getMessage());
            store.archiveUnavailable();
            archiveAt = System.nanoTime();
            // A failed full download still needs a full retry. A completed full
            // pass followed by a failed catch-up has a valid incremental checkpoint.
            fullArchiveRetryDelayed = fullArchiveRequired;
            catchUpPending = !fullArchiveRequired;
            console.recover();
        }
    }

    /** Read the logger pointer from a NEW, CRC-valid LOOP1, never a stale cached packet. */
    private int sampleArchivePointer(ConsoleLink console) throws IOException {
        int[] pointer = {-1};
        console.collectLoop(0, 1, raw -> {
            store.publishLoop(0, raw);
            int candidate = u16(raw, 5);
            if (ArchiveCatchUp.validPointer(candidate)) {
                pointer[0] = candidate;
                nextRecord = candidate;
            }
        });
        return pointer[0];
    }

    private void archivePass(ConsoleLink console, int beforePointer) throws IOException {
        var previous = store.archiveSnapshot();
        int pageLimit = rolloverGuard.pageLimit(store.ready(), !fullArchiveRequired && previous.size() >= 2,
                beforePointer);
        var result = ArchiveSync.refresh(previous, fullArchiveRequired,
                after -> console.download(after, pageLimit), () -> {
            LOG.warning("Archive checkpoint not confirmed by console; rebuilding from scratch");
            requireFullArchiveRefresh();
        });
        var records = result.received();
        if (result.full() && lastConsoleTime != null) {
            LocalDateTime limit = lastConsoleTime.plusNanos(System.nanoTime() - lastConsoleTimeAt).plusMinutes(1);
            records = records.stream().filter(r -> !r.time().isAfter(limit)).toList();
        }
        // Each successful complete transfer is durable, but do not offer an
        // archive to clients until the before/after pointer confirms catch-up.
        var known = new HashSet<LocalDateTime>();
        previous.forEach(r -> known.add(r.time()));
        long newTimestamps = records.stream().filter(r -> known.add(r.time())).count();
        store.stageArchive(records, result.full());
        fullArchiveRequired = false;
        fullArchiveRetryDelayed = false;
        if (diskCache != null && validLoggerInterval(archiveInterval)) {
            try {
                var snapshot = store.archiveSnapshot();
                if (diskCache.save(snapshot, archiveInterval))
                    LOG.info("Saved " + snapshot.size() + " archive record(s) to " + config.archiveCache().file());
            } catch (IOException e) {
                LOG.warning("Could not persist archive cache; continuing in RAM: " + e.getMessage());
            }
        }
        LOG.info("Archive pass (" + (result.full() ? "full" : "incremental") + "): " + records.size()
                + " received, " + newTimestamps + " new timestamp(s), "
                + store.archiveSnapshot().size() + " retained record(s)");
    }

    private void refreshRx(ConsoleLink console) throws IOException {
        optional(console, () -> store.put("RXCHECK", ascii(console.textCommand("RXCHECK"))));
        rxAt = System.nanoTime();
    }
    private void refreshHilows(ConsoleLink console) throws IOException {
        optional(console, () -> store.put("HILOWS", console.binaryCommand("HILOWS", 438, true)));
        hilowsAt = System.nanoTime();
    }

    @FunctionalInterface private interface IOAction { void run() throws IOException; }
    private void optional(ConsoleLink console, IOAction action) throws IOException {
        try { action.run(); }
        catch (IOException e) {
            LOG.warning("Optional station query failed: " + e.getMessage());
            console.recover();
        }
    }

    private static boolean elapsed(long since, int seconds) {
        return System.nanoTime() - since >= TimeUnit.SECONDS.toNanos(seconds);
    }
}
