// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.*;
import static java.nio.file.StandardCopyOption.*;
import static java.nio.file.StandardOpenOption.*;
import static uk.co.hosiene.weatherproxy.davis.Protocol.*;

/** Durable, bounded checkpoint containing only validated raw Davis archive records. */
final class ArchiveCache {
    private static final long MAGIC = 0x4441564953415243L; // DAVISARC
    private static final int VERSION = 1, DIGEST_SIZE = 32, MAX_BYTES = 200_000;
    private final Path file;
    private final String serial;
    private byte[] savedDigest;

    ArchiveCache(Path file, String serial) {
        this.file = file.toAbsolutePath().normalize();
        this.serial = serial;
    }

    List<ArchiveRecord> load(int interval) throws IOException {
        byte[] all;
        try (var in = Files.newInputStream(file)) {
            all = in.readNBytes(MAX_BYTES + 1);
        } catch (NoSuchFileException e) {
            return List.of();
        }
        if (all.length <= DIGEST_SIZE || all.length > MAX_BYTES)
            throw new IOException("Invalid archive cache length");
        byte[] payload = Arrays.copyOf(all, all.length - DIGEST_SIZE);
        byte[] digest = sha256(payload);
        if (!MessageDigest.isEqual(digest, Arrays.copyOfRange(all, payload.length, all.length)))
            throw new IOException("Archive cache checksum mismatch");
        try (var in = new DataInputStream(new ByteArrayInputStream(payload))) {
            if (in.readLong() != MAGIC || in.readInt() != VERSION)
                throw new IOException("Unsupported archive cache format");
            if (!serial.equals(in.readUTF()) || !validLoggerInterval(interval) || interval != in.readInt())
                throw new IOException("Archive cache belongs to a different serial port or logger interval");
            int count = in.readInt();
            if (count < 0 || count > WeatherStore.MAX_ARCHIVE_RECORDS || in.available() != count * RECORD_SIZE)
                throw new IOException("Invalid archive cache record count");
            var records = new ArrayList<ArchiveRecord>(count);
            LocalDateTime previous = null;
            for (int i = 0; i < count; i++) {
                byte[] raw = in.readNBytes(RECORD_SIZE);
                LocalDateTime time = archiveStamp(raw);
                if (time == null || (previous != null && !time.isAfter(previous)))
                    throw new IOException("Invalid archive cache record timestamp/order");
                records.add(new ArchiveRecord(time, raw));
                previous = time;
            }
            savedDigest = digest;
            return List.copyOf(records);
        }
    }

    /** Return true only when a new durable snapshot has been written. */
    boolean save(List<ArchiveRecord> records, int interval) throws IOException {
        if (!validLoggerInterval(interval) || records.size() > WeatherStore.MAX_ARCHIVE_RECORDS)
            throw new IOException("Invalid archive cache metadata");
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeLong(MAGIC);
            out.writeInt(VERSION);
            out.writeUTF(serial);
            out.writeInt(interval);
            out.writeInt(records.size());
            LocalDateTime previous = null;
            for (ArchiveRecord r : records) {
                byte[] raw = r.bytes();
                if (!r.time().equals(archiveStamp(raw)) || (previous != null && !r.time().isAfter(previous)))
                    throw new IOException("Invalid archive record for persistence");
                out.write(raw);
                previous = r.time();
            }
        }
        byte[] payload = buffer.toByteArray(), digest = sha256(payload);
        if (payload.length + DIGEST_SIZE > MAX_BYTES) throw new IOException("Archive cache exceeds size limit");
        if (Arrays.equals(savedDigest, digest) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            return false;
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Archive cache path is not a regular file: " + file);
        Path parent = file.getParent();
        Files.createDirectories(parent);
        Path temp = Files.createTempFile(parent, "davis-archive-", ".tmp");
        try {
            try (var channel = FileChannel.open(temp, WRITE, TRUNCATE_EXISTING)) {
                writeFully(channel, ByteBuffer.wrap(payload));
                writeFully(channel, ByteBuffer.wrap(digest));
                channel.force(true);
            }
            // Never fall back to a non-atomic replacement: the old checkpoint is
            // still useful if the new write or atomic rename cannot be completed.
            Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING);
            syncDirectory(parent);
            savedDigest = digest;
            return true;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    void invalidate() throws IOException {
        savedDigest = null;
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Archive cache path is not a regular file: " + file);
        if (Files.deleteIfExists(file)) syncDirectory(file.getParent());
    }

    private static void writeFully(FileChannel channel, ByteBuffer data) throws IOException {
        while (data.hasRemaining()) channel.write(data);
    }

    private static void syncDirectory(Path parent) {
        // Directory fsync is supported on typical Linux filesystems, not every platform.
        try (var channel = FileChannel.open(parent, READ)) { channel.force(true); }
        catch (IOException | UnsupportedOperationException ignored) { /* best effort */ }
    }

    private static byte[] sha256(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
}
