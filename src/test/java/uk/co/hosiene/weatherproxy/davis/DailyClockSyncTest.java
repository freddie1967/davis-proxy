// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import org.junit.jupiter.api.Test;
import java.time.*;
import static org.junit.jupiter.api.Assertions.*;

class DailyClockSyncTest {
    private static final ZoneId LONDON = ZoneId.of("Europe/London");
    private static final class MutableClock extends Clock {
        private Instant now;
        private final ZoneId zone;
        MutableClock(String at) { this(Instant.parse(at), ZoneOffset.UTC); }
        private MutableClock(Instant now, ZoneId zone) { this.now = now; this.zone = zone; }
        void at(String time) { now = Instant.parse(time); }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    private DailyClockSync sync(boolean enabled, Clock clock) {
        return new DailyClockSync(new Config.ClockSyncConfig(enabled, LocalTime.of(4, 10), LONDON, 15), clock);
    }

    @Test void disabledByDefaultAndOptIn() {
        assertFalse(Config.ClockSyncConfig.defaults().enabled());
        var clock = new MutableClock("2026-12-25T12:00:00Z");
        assertTrue(sync(false, clock).check(LocalDateTime.of(2026, 12, 25, 10, 0)).isEmpty());
    }

    @Test void schedulesOncePerLocalDateAndCatchesUpAfterTime() {
        var clock = new MutableClock("2026-12-25T04:09:00Z");
        var sync = sync(true, clock);
        assertTrue(sync.check(sync.targetTime()).isEmpty());
        clock.at("2026-12-25T04:12:00Z");
        assertEquals(Duration.ofSeconds(20), sync.check(sync.targetTime().minusSeconds(20)).orElseThrow());
        assertTrue(sync.check(sync.targetTime()).isEmpty());
        // A backward NTP adjustment to the prior date does not repeat a check.
        clock.at("2026-12-24T05:00:00Z");
        assertTrue(sync.check(sync.targetTime()).isEmpty());
        clock.at("2026-12-26T04:11:00Z");
        assertTrue(sync.check(sync.targetTime()).isPresent());
    }

    @Test void startupChecksBeforeScheduledTimeAndDailyCheckStillRuns() {
        var clock = new MutableClock("2026-12-25T01:00:00Z");
        var sync = sync(true, clock);
        assertEquals(Duration.ofSeconds(30),
                sync.checkAtStartup(sync.targetTime().minusSeconds(30)).orElseThrow());
        assertTrue(sync.checkAtStartup(sync.targetTime()).isEmpty()); // reconnect
        assertTrue(sync.check(sync.targetTime()).isEmpty());
        clock.at("2026-12-25T04:10:00Z");
        assertTrue(sync.check(sync.targetTime()).isPresent());
        assertTrue(sync.check(sync.targetTime()).isEmpty());
    }

    @Test void startupAfterScheduledTimeAlsoConsumesDailyCheck() {
        var clock = new MutableClock("2026-12-25T10:00:00Z");
        var sync = sync(true, clock);
        assertTrue(sync.checkAtStartup(sync.targetTime()).isPresent());
        assertTrue(sync.check(sync.targetTime()).isEmpty());
        assertTrue(sync.checkAtStartup(sync.targetTime()).isEmpty());
        clock.at("2026-12-26T04:10:00Z");
        assertTrue(sync.check(sync.targetTime()).isPresent());
    }

    @Test void disabledClockSyncAlsoSkipsStartup() {
        var clock = new MutableClock("2026-12-25T03:00:00Z");
        var sync = sync(false, clock);
        assertTrue(sync.checkAtStartup(sync.targetTime().plusHours(1)).isEmpty());
        assertTrue(sync.check(sync.targetTime()).isEmpty());
    }

    @Test void thresholdAppliesToBothClockDirections() {
        var sync = sync(true, Clock.systemUTC());
        assertFalse(sync.needsAdjustment(Duration.ofSeconds(14)));
        assertFalse(sync.needsAdjustment(Duration.ofSeconds(-14)));
        assertTrue(sync.needsAdjustment(Duration.ofSeconds(15)));
        assertTrue(sync.needsAdjustment(Duration.ofSeconds(-15)));
    }

    @Test void usesExplicitConsoleZoneIncludingSummerTime() {
        var clock = new MutableClock("2026-07-01T03:12:00Z");
        var sync = sync(true, clock);
        assertEquals(LocalDateTime.of(2026, 7, 1, 4, 12), sync.targetTime());
        assertTrue(sync.check(sync.targetTime()).isPresent());
    }
}
