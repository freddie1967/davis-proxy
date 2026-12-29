// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only
package uk.co.hosiene.weatherproxy.davis;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.*;
import static java.nio.file.StandardCopyOption.*;

final class ConfigEditor {
    static final int MAX_BYTES = 65536;
    // Deliberately excludes paths used by the installer, the token, and the disk cache.
    static final Map<String,String> DEFAULTS;
    static {
        Map<String,String> fields = new LinkedHashMap<>();
        fields.put("serial.port", "");
        fields.put("serial.baud", "19200");
        fields.put("tcp.bind", "127.0.0.1");
        fields.put("tcp.port", "22222");
        fields.put("tcp.max-clients", "5");
        fields.put("station.loop2", "true");
        fields.put("station.loop-batch", "5");
        fields.put("tcp.packet-interval-ms", "2000");
        fields.put("cache.loop1-max-age-seconds", "8");
        fields.put("cache.loop2-max-age-seconds", "30");
        fields.put("archive.enabled", "true");
        fields.put("archive.refresh-seconds", "300");
        fields.put("archive.cache.enabled", "true");
        fields.put("clock.sync.enabled", "false");
        fields.put("clock.sync.time", "04:10");
        fields.put("clock.sync.zone", "system");
        fields.put("clock.sync.threshold-seconds", "15");
        DEFAULTS = Collections.unmodifiableMap(fields);
    }
    record Snapshot(String revision, Map<String,String> fields) {}
    static final class Conflict extends IOException {
        Conflict() { super("Configuration changed since it was loaded. Reload before saving."); }
    }
    private final Path path;
    ConfigEditor(Path path) { this.path = path.toAbsolutePath().normalize(); }

    private byte[] read() throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Configuration must be a regular file, not a symbolic link.");
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IOException("Configuration exceeds 64 KiB.");
            return bytes;
        }
    }
    private static Properties properties(byte[] bytes) throws IOException {
        Properties p = new Properties();
        p.load(new ByteArrayInputStream(bytes));
        return p;
    }
    private static String revision(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    synchronized Snapshot snapshot() throws IOException {
        byte[] bytes = read();
        Properties p = properties(bytes);
        Map<String,String> fields = new LinkedHashMap<>();
        DEFAULTS.forEach((k,v) -> fields.put(k, p.getProperty(k,v)));
        return new Snapshot(revision(bytes), fields);
    }
    synchronized Snapshot save(String expected, Map<String,String> changes) throws IOException {
        byte[] bytes = read();
        if (!revision(bytes).equals(expected)) throw new Conflict();
        Properties p = properties(bytes);
        for (var entry : changes.entrySet()) {
            String k = entry.getKey(), v = entry.getValue();
            if (!DEFAULTS.containsKey(k) || v.length() > 1024 || v.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("Unsupported or invalid setting: " + k);
            p.setProperty(k, v.strip());
        }
        Config parsed = Config.parse(p, path); // Same range/zone/time/path validation as startup.
        if (Boolean.parseBoolean(p.getProperty("web.enabled", "false").strip())
                && parsed.port() == Integer.parseInt(p.getProperty("web.port", "8088").strip()))
            throw new IllegalArgumentException("TCP client port and management port must differ");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        p.store(out, "Davis Proxy configuration (saved by the management interface). See proxy.properties template for comments.");
        // Back up the exact original before changing settings. Never follow a backup symlink.
        writeAtomic(path.resolveSibling(path.getFileName() + ".bak"), bytes);
        if (!revision(read()).equals(expected)) throw new Conflict();
        writeAtomic(path, out.toByteArray());
        return snapshot();
    }
    private static void writeAtomic(Path dest, byte[] bytes) throws IOException {
        Path temp = Files.createTempFile(dest.getParent(), ".davis-config-", ".tmp");
        try {
            try { Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-r-----")); }
            catch (UnsupportedOperationException ignored) { /* Windows: inherit private directory ACL */ }
            try (var channel = java.nio.channels.FileChannel.open(temp, StandardOpenOption.WRITE)) {
                var buffer = java.nio.ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temp, dest, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }
}
