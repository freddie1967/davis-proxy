// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import org.junit.jupiter.api.*;
import java.io.*;
import java.net.Socket;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static uk.co.hosiene.weatherproxy.davis.Protocol.*;

class ProxyServerTest {
    private ProxyServer proxy;
    private WeatherStore store;
    private Thread serverThread;
    private final List<Socket> sockets = new ArrayList<>();
    private static final LocalDateTime T = LocalDateTime.of(2026, 12, 24, 12, 0);

    @BeforeEach void start() throws Exception {
        // The server itself allows an ephemeral port for tests.
        Config config = new Config("fake", 19200, "127.0.0.1", 0, 5, true, 5,
                true, 300, 30, 30, 250, Config.ClockSyncConfig.defaults(),
                new Config.ArchiveCacheConfig(false, java.nio.file.Path.of("unused-cache.bin")));
        store = new WeatherStore();
        store.publishLoop(0, ProtocolTest.loop(0, 1));
        store.publishLoop(1, ProtocolTest.loop(1, 2));
        store.put("NVER", ascii("3.88"));
        store.put("INTERVAL", appendCrc(new byte[]{5}));
        store.setClock(T);
        store.publishArchive(List.of(ProtocolTest.record(T, 10),
                ProtocolTest.record(T.plusMinutes(5), 20)), true);
        store.ready(true);
        proxy = new ProxyServer(config, store);
        serverThread = Thread.ofPlatform().daemon().start(() -> {
            try { proxy.serve(); } catch (IOException e) { throw new UncheckedIOException(e); }
        });
    }

    @AfterEach void stop() throws Exception {
        for (Socket s : sockets) s.close();
        proxy.close();
        serverThread.join(1000);
    }

    private Socket connect() throws Exception {
        var socket = new Socket("127.0.0.1", proxy.localPort());
        socket.setSoTimeout(5000);
        sockets.add(socket);
        return socket;
    }

    private static void send(Socket s, byte[] data) throws IOException { s.getOutputStream().write(data); }
    private static void send(Socket s, String cmd) throws IOException { send(s, ascii(cmd)); }
    private static byte[] read(Socket s, int n) throws IOException {
        byte[] b = s.getInputStream().readNBytes(n);
        assertEquals(n, b.length);
        return b;
    }
    private static int read(Socket s) throws IOException { return s.getInputStream().read(); }
    private static void wake(Socket s) throws IOException {
        send(s, "\n"); assertArrayEquals(WAKE, read(s, 2));
    }

    @Test void fiveClientsStreamConcurrentlyAndSixthIsRefused() throws Exception {
        for (int i = 0; i < 5; i++) {
            Socket s = connect(); wake(s);
            send(s, "LOOP 3\n");
            assertEquals(ACK, read(s));
        }
        Socket sixth = connect();
        try { assertEquals(-1, read(sixth)); }
        catch (java.net.SocketException expected) { /* refusal may reset rather than FIN */ }

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Void>> jobs = new ArrayList<>();
            for (Socket s : sockets.subList(0, 5)) jobs.add(() -> {
                for (int k = 0; k < 3; k++) assertTrue(validLoop(read(s, LOOP_SIZE), 0));
                return null;
            });
            for (var future : pool.invokeAll(jobs)) future.get();
        }
        sockets.getFirst().close();
        // Wait for the server to notice EOF and release the slot.
        Thread.sleep(500);
        Socket replacement = connect();
        wake(replacement);
    }

    @Test void cancelOneStreamDoesNotInterruptAnotherAndLpsAlternates() throws Exception {
        Socket a = connect(), b = connect();
        send(a, "LOOP 50\n"); send(b, "LPS 3 4\n");
        assertEquals(ACK, read(a)); assertEquals(ACK, read(b));
        assertTrue(validLoop(read(a, LOOP_SIZE), 0));
        send(a, "\r");
        assertArrayEquals(WAKE, read(a, 2));
        for (int i = 0; i < 4; i++) assertTrue(validLoop(read(b, LOOP_SIZE), i % 2));
        send(a, "TEST\n"); assertArrayEquals(ascii("TEST\n\r"), read(a, 6));
    }

    @Test void startupCommandsReadCacheAndWritesAreDenied() throws Exception {
        Socket s = connect(); wake(s);
        send(s, "NVER\n"); assertArrayEquals(ascii("\n\rOK\n\r3.88\n\r"), read(s, 12));
        send(s, "EEBRD 2D 01\n");
        assertEquals(ACK, read(s)); assertArrayEquals(appendCrc(new byte[]{5}), read(s, 3));
        send(s, "GETTIME\n"); assertEquals(ACK, read(s)); assertTrue(crcOk(read(s, 8)));
        for (String cmd : List.of("CLRLOG", "SETTIME", "SETPER 1", "EEBWR 2D 01", "PUTRAIN 0", "LOOP 99999")) {
            send(s, cmd + "\n"); assertEquals(NAK, read(s));
        }
    }

    @Test void clientsHaveIndependentArchiveCursorsAndCanRetryFinalPage() throws Exception {
        Socket a = connect(), b = connect();
        send(a, "DMPAFT\n"); send(b, "DMPAFT\n");
        assertEquals(ACK, read(a)); assertEquals(ACK, read(b));
        send(a, dateRequest(null)); send(b, dateRequest(T));
        for (Socket s : List.of(a, b)) {
            assertEquals(ACK, read(s)); byte[] header = read(s, 6);
            assertEquals(1, u16(header, 0)); assertTrue(crcOk(header));
            send(s, new byte[]{ACK});
        }
        byte[] p1 = read(a, PAGE_SIZE), p2 = read(b, PAGE_SIZE);
        assertTrue(crcOk(p1)); assertTrue(crcOk(p2));
        assertEquals(T, archiveStamp(java.util.Arrays.copyOfRange(p1, 1, 53)));
        assertEquals(T.plusMinutes(5), archiveStamp(java.util.Arrays.copyOfRange(p2, 1, 53)));
        send(b, new byte[]{NAK}); assertArrayEquals(p2, read(b, PAGE_SIZE));
        send(a, "\n"); assertArrayEquals(WAKE, read(a, 2));
        send(b, new byte[]{ESC});
        send(b, "DMPAFT\n"); assertEquals(ACK, read(b));
        send(b, dateRequest(T.plusMinutes(5)));
        assertEquals(ACK, read(b)); assertEquals(0, u16(read(b, 6), 0));
    }

    @Test void rejectsBadArchiveCrcAndDoesNotServeOfflinePackets() throws Exception {
        Socket s = connect();
        send(s, "DMPAFT\n"); assertEquals(ACK, read(s));
        byte[] bad = dateRequest(T); bad[5] ^= 1;
        send(s, bad); assertEquals(BAD_CRC, read(s));
        send(s, "LOOP 50\n"); assertEquals(ACK, read(s)); read(s, LOOP_SIZE);
        store.offline();
        assertEquals(-1, read(s));
    }
}
