// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.io.*;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import static uk.co.hosiene.weatherproxy.davis.Protocol.*;

/** A separate virtual Davis console for each TCP connection. No access to the serial port. */
final class ClientSession implements Runnable {
    private static final Logger LOG = Logger.getLogger(ClientSession.class.getName());
    private static final int IDLE_MS = 180_000, COMMAND_MS = 10_000, MAX_PACKETS = 255;
    private static final int FAIL = -2;
    private final Socket socket;
    private final Config config;
    private final WeatherStore store;
    private final Runnable onClose;
    private InputStream in;
    private OutputStream out;
    private volatile long writeDeadline;

    ClientSession(Socket socket, Config config, WeatherStore store, Runnable onClose) {
        this.socket = socket;
        this.config = config;
        this.store = store;
        this.onClose = onClose;
    }

    @Override public void run() {
        try (socket) {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.setSendBufferSize(16384);
            in = new BufferedInputStream(socket.getInputStream());
            out = socket.getOutputStream();
            while (!socket.isClosed()) {
                String cmd = readCommand();
                if (cmd == null) return;
                if (!store.ready()) throw new IOException("Physical station not ready");
                handle(cmd);
            }
        } catch (IOException | RuntimeException e) {
            LOG.fine(() -> socket.getRemoteSocketAddress() + ": " + e.getMessage());
        } finally {
            close();
            onClose.run();
        }
    }

    void close() { try { socket.close(); } catch (IOException ignored) {} }
    void checkWriteDeadline() {
        long deadline = writeDeadline;
        if (deadline != 0 && System.nanoTime() >= deadline) close();
    }

    private void send(byte[] data) throws IOException {
        writeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        try {
            out.write(data);
            out.flush();
        } finally { writeDeadline = 0; }
    }
    private void send(int b) throws IOException { send(new byte[]{(byte) b}); }

    private int readByte(int timeout) throws IOException {
        socket.setSoTimeout(Math.max(1, timeout));
        return in.read();
    }
    private int readBy(long deadline) throws IOException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new SocketTimeoutException("Client command deadline");
        return readByte((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
    }

    private String readCommand() throws IOException {
        ByteArrayOutputStream cmd = new ByteArrayOutputStream();
        int b;
        // Some archive clients send a final ACK or ESC after the last page.
        do {
            b = readByte(IDLE_MS);
            if (b == -1) return null;
        } while (b == ACK || b == ESC || b == NAK || b == 0x15);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(COMMAND_MS);
        while (b != '\n' && b != '\r') {
            if (b == -1) throw new EOFException();
            if (cmd.size() >= 100 || (b != 0x12 && (b < 32 || b > 126)))
                throw new IOException("Malformed command");
            cmd.write(b);
            b = readBy(deadline);
        }
        return text(cmd.toByteArray()).strip().toUpperCase(Locale.ROOT);
    }

    private byte[] readFixed(int count) throws IOException {
        byte[] data = new byte[count];
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(COMMAND_MS);
        for (int i = 0; i < count; i++) {
            int b = readBy(deadline);
            if (b < 0) throw new EOFException();
            data[i] = (byte) b;
        }
        return data;
    }

    private void handle(String command) throws IOException {
        if (command.isEmpty()) { send(WAKE); return; }
        String[] parts = command.split(" +");
        try {
            switch (parts[0]) {
                case "TEST" -> {
                    if (parts.length == 1) send(ascii("TEST\n\r")); else send(NAK);
                }
                case "LOOP" -> {
                    if (parts.length != 2) { send(NAK); return; }
                    stream(1, parseCount(parts[1]));
                }
                case "LPS" -> {
                    if (parts.length != 3) { send(NAK); return; }
                    int mask = Integer.parseInt(parts[1], 16);
                    if (mask < 1 || mask > 3 || ((mask & 2) != 0 && !config.loop2())) {
                        send(NAK); return;
                    }
                    stream(mask, parseCount(parts[2]));
                }
                case "NVER", "VER" -> {
                    if (parts.length == 1) replyText(store.get(parts[0], Integer.MAX_VALUE)); else send(NAK);
                }
                case "RXCHECK" -> {
                    if (parts.length == 1) replyText(store.get("RXCHECK", 360)); else send(NAK);
                }
                case "WRD\u0012M" -> {
                    if (parts.length == 1) replyBinary(store.get("WRD", Integer.MAX_VALUE)); else send(NAK);
                }
                case "GETTIME" -> {
                    if (parts.length == 1) replyBinary(store.clock()); else send(NAK);
                }
                case "HILOWS" -> {
                    if (parts.length == 1) replyBinary(store.get("HILOWS", 360)); else send(NAK);
                }
                case "GETEE" -> {
                    if (parts.length == 1) replyBinary(store.get("EEPROM", Integer.MAX_VALUE)); else send(NAK);
                }
                case "EEBRD", "EERD" -> readEeprom(parts);
                case "DMPAFT" -> {
                    if (parts.length == 1 && config.archiveEnabled()) archive(); else send(NAK);
                }
                default -> {
                    // No arbitrary forwarding: writes and unsupported commands never reach the hardware.
                    LOG.fine(() -> "Rejected Davis command " + parts[0] + " from " + socket.getRemoteSocketAddress());
                    send(NAK);
                }
            }
        } catch (NumberFormatException e) { send(NAK); }
    }

    private static int parseCount(String value) {
        int n = Integer.parseInt(value);
        if (n < 1 || n > MAX_PACKETS) throw new NumberFormatException("Packet count");
        return n;
    }

    private void replyBinary(byte[] data) throws IOException {
        if (data == null) { send(NAK); return; }
        send(ACK);
        send(data);
    }
    private void replyText(byte[] data) throws IOException {
        if (data == null) { send(NAK); return; }
        send(OK);
        send(data);
        send(WAKE);
    }

    private void readEeprom(String[] parts) throws IOException {
        if (parts.length != 3) { send(NAK); return; }
        int addr = Integer.parseInt(parts[1], 16), count = Integer.parseInt(parts[2], 16);
        if (addr < 0 || addr >= 4096 || count < 1 || count > 4096 - addr) { send(NAK); return; }
        byte[] ee = store.get("EEPROM", Integer.MAX_VALUE);
        byte[] payload;
        if (ee != null) {
            payload = Arrays.copyOfRange(ee, addr, addr + count);
        } else if (addr == 0x2d && count == 1) {
            byte[] interval = store.get("INTERVAL", Integer.MAX_VALUE);
            if (interval == null) { send(NAK); return; }
            payload = new byte[]{interval[0]};
        } else { send(NAK); return; }
        if (parts[0].equals("EEBRD")) {
            replyBinary(appendCrc(payload));
        } else {
            send(OK);
            for (byte b : payload) send(ascii(String.format(Locale.ROOT, "%02X\n\r", b & 0xff)));
        }
    }

    private byte[] packet(int type) {
        return store.loop(type, type == 0 ? config.loop1AgeSeconds() : config.loop2AgeSeconds());
    }

    private void stream(int mask, int count) throws IOException {
        if (((mask & 1) != 0 && packet(0) == null) || ((mask & 2) != 0 && packet(1) == null)) {
            LOG.fine(() -> socket.getRemoteSocketAddress() + ": refusing LOOP request; no sufficiently recent data");
            send(NAK);
            return;
        }
        send(ACK);
        long due = System.nanoTime();
        for (int i = 0; i < count; i++) {
            int type = mask == 1 ? 0 : mask == 2 ? 1 : i % 2;
            // Poll the socket while waiting so wake/cancel interrupts this client only.
            while (System.nanoTime() < due) {
                int b = pollUntil(due);
                if (b != FAIL) {
                    if (b == '\n' || b == '\r') { send(WAKE); return; }
                    if (b == ESC) return;
                    throw new IOException("Unexpected byte during LOOP");
                }
            }
            // Get just the latest validated real packet; never use an unbounded backlog.
            byte[] data = packet(type);
            if (data == null) {
                String reason = "No sufficiently recent LOOP" + (type + 1) + " data";
                LOG.warning(socket.getRemoteSocketAddress() + ": closing live stream: " + reason);
                throw new IOException(reason);
            }
            send(data);
            store.sentLoop(type);
            due = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.packetIntervalMs());
        }
    }

    private int pollUntil(long deadline) throws IOException {
        if (deadline <= System.nanoTime()) return FAIL;
        long remaining = Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
        try {
            int b = readByte((int) Math.min(remaining, 200));
            if (b == -1) throw new EOFException();
            return b;
        } catch (SocketTimeoutException e) { return FAIL; }
    }

    private void archive() throws IOException {
        int maxAge = config.archiveRefreshSeconds() + 120;
        // Reject unavailable data, rather than claiming the station's archive is empty.
        if (store.archiveAfter(null, maxAge) == null) { send(NAK); return; }
        send(ACK);
        byte[] request = readFixed(6);
        if (!crcOk(request)) { send(BAD_CRC); return; }
        LocalDateTime after = zeroRequest(request) ? null : archiveStamp(request);
        if (after == null && !zeroRequest(request)) { send(NAK); return; }
        List<ArchiveRecord> snapshot = store.archiveAfter(after, maxAge);
        if (snapshot == null) { send(NAK); return; }

        // Repage actual station records for this client's cursor. Padding is unused FF records.
        int pages = (snapshot.size() + 4) / 5;
        send(ACK);
        send(pageHeader(pages, 0));
        if (pages == 0) { store.servedArchive(); return; }
        int page = 0, repeats = 0;
        byte[] last = null;
        while (page < pages) {
            int b = readByte(COMMAND_MS);
            if (b == ESC || b == -1) return;
            if (b == NAK || b == 0x15) {
                if (last == null || ++repeats > 5) throw new IOException("Invalid archive retry");
                send(last);
            } else if (b == ACK) {
                last = archivePage(page++, snapshot);
                send(last);
                repeats = 0;
            } else throw new IOException("Unexpected archive response");
        }
        store.servedArchive();
        // Clients may retry the last page as well. A subsequent line command is handled normally.
        // Buffer one lookahead byte with mark/reset, preserving a new command in its entirety.
        in.mark(1);
        while (true) {
            int b;
            b = readByte(IDLE_MS);
            if (b == -1 || b == ESC || b == ACK) return;
            if (b == NAK || b == 0x15) {
                if (++repeats > 5) throw new IOException("Too many final page retries");
                send(last);
                in.mark(1);
            } else {
                in.reset();
                return;
            }
        }
    }
}
