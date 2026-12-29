// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.time.LocalTime;
import java.time.ZoneId;

record Config(String serialPort, int baud, String bind, int port, int maxClients,
              boolean loop2, int loopBatch, boolean archiveEnabled,
              int archiveRefreshSeconds, int loop1AgeSeconds, int loop2AgeSeconds,
              int packetIntervalMs, ClockSyncConfig clockSync,
              ArchiveCacheConfig archiveCache) {
    static Config load(Path path) throws IOException {
        Properties p = new Properties();
        try (var in = Files.newInputStream(path)) {
            p.load(in);
        }
        return parse(p, path);
    }

    static Config parse(Properties p, Path path) {
        String serial = p.getProperty("serial.port", "").strip();
        if (serial.isEmpty()) throw new IllegalArgumentException("serial.port is required");
        return new Config(serial, number(p, "serial.baud", 19200, 1200, 19200),
                p.getProperty("tcp.bind", "127.0.0.1").strip(),
                number(p, "tcp.port", 22222, 1, 65535),
                number(p, "tcp.max-clients", 5, 1, 5),
                bool(p, "station.loop2", true),
                number(p, "station.loop-batch", 5, 1, 20),
                bool(p, "archive.enabled", true),
                number(p, "archive.refresh-seconds", 300, 30, 3600),
                number(p, "cache.loop1-max-age-seconds", 8, 3, 30),
                number(p, "cache.loop2-max-age-seconds", 30, 5, 120),
                number(p, "tcp.packet-interval-ms", 2000, 1000, 5000),
                new ClockSyncConfig(bool(p, "clock.sync.enabled", false),
                        LocalTime.parse(p.getProperty("clock.sync.time", "04:10").strip()),
                        clockZone(p.getProperty("clock.sync.zone", "system").strip()),
                        number(p, "clock.sync.threshold-seconds", 15, 5, 3600)),
                cacheConfig(p, path));
    }

    record ArchiveCacheConfig(boolean enabled, Path file) {}

    private static ArchiveCacheConfig cacheConfig(Properties p, Path config) {
        String value = p.getProperty("archive.cache.file", "archive-cache.bin").strip();
        if (value.isEmpty()) throw new IllegalArgumentException("archive.cache.file must not be empty");
        Path source = config.toAbsolutePath().normalize();
        Path file = source.getParent().resolve(value).normalize();
        if (file.equals(source))
            throw new IllegalArgumentException("archive.cache.file must not be the configuration file");
        return new ArchiveCacheConfig(bool(p, "archive.cache.enabled", true), file);
    }

    record ClockSyncConfig(boolean enabled, LocalTime time, ZoneId zone, int thresholdSeconds) {
        static ClockSyncConfig defaults() {
            return new ClockSyncConfig(false, LocalTime.of(4, 10), ZoneId.systemDefault(), 15);
        }
    }

    private static ZoneId clockZone(String value) {
        return value.equalsIgnoreCase("system") ? ZoneId.systemDefault() : ZoneId.of(value);
    }

    private static int number(Properties p, String key, int def, int min, int max) {
        int n = Integer.parseInt(p.getProperty(key, Integer.toString(def)).strip());
        if (n < min || n > max) throw new IllegalArgumentException(key + " out of range");
        return n;
    }

    private static boolean bool(Properties p, String key, boolean def) {
        return switch (p.getProperty(key, Boolean.toString(def)).strip().toLowerCase(java.util.Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + " must be true or false");
        };
    }
}
