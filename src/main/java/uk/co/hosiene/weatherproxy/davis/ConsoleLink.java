// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;
import static uk.co.hosiene.weatherproxy.davis.Protocol.*;

/** The only component that speaks to the physical console. */
final class ConsoleLink {
    private static final Logger LOG = Logger.getLogger(ConsoleLink.class.getName());
    private final Transport transport;

    ConsoleLink(Transport transport) { this.transport = transport; }

    private byte[] read(int count, long timeoutMs) throws IOException {
        byte[] result = new byte[count];
        int offset = 0;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (offset < count) {
            if (System.nanoTime() >= deadline || Thread.currentThread().isInterrupted())
                throw new SocketTimeoutException("Console read: " + offset + "/" + count + " bytes");
            int n = transport.read(result, offset, count - offset);
            offset += n;
            if (n == 0) Transport.sleep(5);
        }
        return result;
    }

    private void send(int b) throws IOException { transport.write(new byte[]{(byte) b}); }

    void recover() throws IOException {
        // ESC exits an archive transfer. LF also stops a running LOOP sequence.
        transport.purge();
        send(ESC);
        send('\n');
        // A prior process may have stopped in mid-LOOP batch. A partly emitted
        // packet itself ends in LF/CR, which must not be mistaken for a wake ACK.
        // Drain across a complete expected packet interval, then require quiet.
        drainUntilQuiet(2600, 250, 6000);
        wake();
        // Wake retries can leave an additional late LF/CR in the serial queue.
        drainUntilQuiet(200, 150, 1500);
    }

    private void drainUntilQuiet(long minimumMs, long quietMs, long maxMs) throws IOException {
        byte[] discard = new byte[256];
        long start = System.nanoTime(), lastData = start;
        long min = TimeUnit.MILLISECONDS.toNanos(minimumMs);
        long quiet = TimeUnit.MILLISECONDS.toNanos(quietMs);
        long max = TimeUnit.MILLISECONDS.toNanos(maxMs);
        while (true) {
            long now = System.nanoTime();
            if (Thread.currentThread().isInterrupted() || now - start > max)
                throw new IOException("Serial input did not become quiet after cancellation");
            int count = transport.read(discard, 0, discard.length);
            if (count > 0) {
                lastData = System.nanoTime();
            } else {
                if (now - start >= min && now - lastData >= quiet) return;
                Transport.sleep(10);
            }
        }
    }

    void wake() throws IOException {
        for (int attempt = 0; attempt < 3; attempt++) {
            send('\n');
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1200);
            int previous = -1;
            while (System.nanoTime() < end) {
                long ms = Math.max(1, TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime()));
                try {
                    int b = read(1, ms)[0] & 0xff;
                    if (previous == '\n' && b == '\r') return;
                    previous = b;
                } catch (SocketTimeoutException e) { break; }
            }
        }
        throw new IOException("No Davis wake-up response");
    }

    private void command(String command) throws IOException {
        wake();
        transport.write(ascii(command + "\n"));
    }

    private void ack(String context, long timeout) throws IOException {
        int b = read(1, timeout)[0] & 0xff;
        if (b != ACK) throw new IOException(context + ": expected ACK, got 0x" + Integer.toHexString(b));
    }

    String textCommand(String command) throws IOException {
        command(command);
        if (!Arrays.equals(read(OK.length, 3000), OK)) throw new IOException(command + ": missing OK");
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (line.size() < 256 && System.nanoTime() < end) {
            int b = read(1, Math.max(1, TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime())))[0] & 0xff;
            if (b == '\r') {
                byte[] response = line.toByteArray();
                if (response.length == 0 || response[response.length - 1] != '\n')
                    throw new IOException("Malformed text reply: " + command);
                return text(Arrays.copyOf(response, response.length - 1));
            }
            line.write(b);
        }
        throw new IOException("Incomplete text reply: " + command);
    }

    byte[] binaryCommand(String command, int size, boolean checkCrc) throws IOException {
        command(command);
        ack(command, 5000);
        byte[] data = read(size, 10000);
        return checkCrc ? checked(data, command) : data;
    }

    LocalDateTime getTime() throws IOException {
        return readClock(binaryCommand("GETTIME", 8, true));
    }

    /** SETTIME is a two-ACK transaction. Sample the host only after the first ACK. */
    void setTime(Supplier<LocalDateTime> target) throws IOException {
        command("SETTIME");
        ack("SETTIME command", 5000);
        LocalDateTime time = target.get();
        if (time.getYear() < 2000 || time.getYear() > 2127)
            throw new IOException("Host clock is outside the Davis archive year range (2000–2127)");
        transport.write(encodeClock(time));
        ack("SETTIME data", 5000);
    }

    int getLoggerInterval() throws IOException {
        int value = binaryCommand("EEBRD 2D 01", 3, true)[0] & 0xff;
        if (!validLoggerInterval(value))
            throw new IOException("Unrecognised Davis logger interval: " + value);
        return value;
    }

    /** Destructive: only the explicitly confirmed offline CLI may call this method. */
    void setLoggerInterval(int minutes) throws IOException {
        if (!validLoggerInterval(minutes)) throw new IllegalArgumentException("Invalid logger interval");
        command("SETPER " + minutes);
        ack("SETPER", 10000);
    }

    void collectLoop(int type, int count, Consumer<byte[]> sink) throws IOException {
        String cmd = type == 0 ? "LOOP " + count : "LPS 2 " + count;
        command(cmd);
        ack(cmd, 3000);
        for (int i = 0; i < count; i++) {
            byte[] data = read(LOOP_SIZE, 6000);
            if (data[0] != 'L' || data[1] != 'O' || data[2] != 'O' || data[4] != type)
                throw new IOException("Lost LOOP packet alignment/type: " + cmd);
            if (!crcOk(data)) {
                // A corrupt but aligned packet is not a reason to stop the complete physical stream.
                LOG.warning("Dropped CRC-invalid " + cmd + " packet");
                continue;
            }
            sink.accept(data);
        }
    }

    /** An intentional cancellation, before ACKing any archive pages. */
    static final class ArchiveDeferred extends IOException {
        ArchiveDeferred(int pages, int offset) {
            super("announced " + pages + " pages, offset " + offset);
        }
    }

    /** Pull a complete archive transaction into a private snapshot, publishing only on success. */
    List<ArchiveRecord> download(LocalDateTime after) throws IOException {
        return download(after, 513);
    }

    List<ArchiveRecord> download(LocalDateTime after, int incrementalPageLimit) throws IOException {
        long started = System.nanoTime();
        String checkpoint = after == null ? "full download" : after.toString();
        command("DMPAFT");
        ack("DMPAFT", 3500);
        transport.write(dateRequest(after));
        ack("DMPAFT timestamp", 8000);
        byte[] header = checked(read(6, 6000), "archive header");
        int pages = u16(header, 0), offset = u16(header, 2);
        if (pages > 513 || offset > 4 || (pages == 0 && offset != 0))
            throw new IOException("Invalid archive page count/offset " + pages + "/" + offset);
        LOG.info("DMPAFT checkpoint " + checkpoint + ": announced " + pages
                + " page(s), first-page offset " + offset);
        if (after != null && pages > incrementalPageLimit) {
            // The console is waiting for its first page ACK. ESC cancels it
            // without accepting any data, and the next command performs wake-up.
            // Propagate a failed ESC as a real serial failure, not a deferral.
            send(ESC);
            LOG.info("DMPAFT cancelled before first page ACK after "
                    + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) + " ms");
            throw new ArchiveDeferred(pages, offset);
        }
        if (pages == 0) {
            LOG.info("DMPAFT completed: 0 pages, 0 record slots, 0 accepted record(s), "
                    + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) + " ms");
            return List.of();
        }

        int examined = 0;
        List<ArchiveRecord> records = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(8);
        boolean finished = false;
        try {
            for (int page = 0; page < pages; page++) {
                if (System.nanoTime() >= deadline) throw new IOException("Archive transfer deadline exceeded");
                byte[] data = null;
                for (int attempt = 0; attempt < 3; attempt++) {
                    send(attempt == 0 ? ACK : NAK);
                    byte[] candidate = read(PAGE_SIZE, 6000);
                    if (crcOk(candidate) && (candidate[0] & 0xff) == (page & 0xff)) {
                        data = candidate;
                        break;
                    }
                }
                if (data == null) throw new IOException("Archive page " + page + " failed validation three times");
                for (int i = page == 0 ? offset : 0; i < 5; i++) {
                    examined++;
                    int start = 1 + i * RECORD_SIZE;
                    byte[] raw = Arrays.copyOfRange(data, start, start + RECORD_SIZE);
                    LocalDateTime stamp = archiveStamp(raw);
                    if (stamp != null && (after == null || stamp.isAfter(after)))
                        records.add(new ArchiveRecord(stamp, raw));
                }
            }
            finished = true;
            LOG.info("DMPAFT completed: " + pages + " page(s), " + examined
                    + " record slots examined, " + records.size() + " accepted record(s), "
                    + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) + " ms");
            return records;
        } finally {
            // The final requested page ends the transfer. ESC aborts a partial one.
            if (!finished) try { send(ESC); } catch (IOException ignored) { /* reconnect handles it */ }
        }
    }
}
