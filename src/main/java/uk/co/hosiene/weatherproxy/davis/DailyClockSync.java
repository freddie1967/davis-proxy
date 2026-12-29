// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.Optional;

/** A daily scheduler owned by the single serial worker. Never called by TCP clients. */
final class DailyClockSync {
    private final Config.ClockSyncConfig config;
    private final Clock clock;
    private LocalDate lastChecked;
    private boolean startupChecked;

    DailyClockSync(Config.ClockSyncConfig config, Clock clock) {
        this.config = config;
        this.clock = clock;
    }

    /**
     * Check once per process on its first successful clock read. If startup
     * is at/after the scheduled time, this also satisfies today's daily check.
     * A reconnect never re-arms the startup check, even after an uncertain write.
     */
    Optional<Duration> checkAtStartup(LocalDateTime consoleTime) {
        if (!config.enabled() || startupChecked) return Optional.empty();
        ZonedDateTime now = ZonedDateTime.now(clock.withZone(config.zone()));
        startupChecked = true;
        if (!now.toLocalTime().isBefore(config.time())
                && (lastChecked == null || now.toLocalDate().isAfter(lastChecked)))
            lastChecked = now.toLocalDate();
        return Optional.of(Duration.between(consoleTime, now.toLocalDateTime().withNano(0)));
    }

    /**
     * Consume today's check when due, even if a subsequent write fails.
     * A reconnect does not create a new scheduler or cause another write.
     * The first successful clock read after a missed scheduled time catches up that day.
     */
    Optional<Duration> check(LocalDateTime consoleTime) {
        ZonedDateTime now = ZonedDateTime.now(clock.withZone(config.zone()));
        if (!config.enabled()
                || now.toLocalTime().isBefore(config.time())
                || (lastChecked != null && !now.toLocalDate().isAfter(lastChecked)))
            return Optional.empty();

        lastChecked = now.toLocalDate();
        return Optional.of(Duration.between(consoleTime, now.toLocalDateTime().withNano(0)));
    }

    boolean needsAdjustment(Duration drift) {
        return drift.abs().compareTo(Duration.ofSeconds(config.thresholdSeconds())) >= 0;
    }

    LocalDateTime targetTime() {
        return LocalDateTime.now(clock.withZone(config.zone())).withNano(0);
    }
}
