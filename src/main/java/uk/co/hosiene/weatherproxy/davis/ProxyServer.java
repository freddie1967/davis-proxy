// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.io.IOException;
import java.net.*;
import java.util.Set;
import java.util.concurrent.*;
import java.util.logging.Logger;

/** Socket admission control and per-client lifecycle. */
final class ProxyServer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(ProxyServer.class.getName());
    private final Config config;
    private final WeatherStore store;
    private final ServerSocket listener;
    private final Set<ClientSession> clients = ConcurrentHashMap.newKeySet();
    private final Semaphore slots;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("tcp-watchdog").factory());

    ProxyServer(Config config, WeatherStore store) throws IOException {
        this.config = config;
        this.store = store;
        slots = new Semaphore(config.maxClients());
        listener = new ServerSocket();
        try {
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(config.bind(), config.port()));
        } catch (IOException | RuntimeException e) {
            listener.close();
            workers.shutdownNow();
            watchdog.shutdownNow();
            throw e;
        }
        watchdog.scheduleAtFixedRate(() -> clients.forEach(ClientSession::checkWriteDeadline),
                1, 1, TimeUnit.SECONDS);
    }

    int localPort() { return listener.getLocalPort(); }
    int activeClients() { return clients.size(); }

    void serve() throws IOException {
        LOG.info("Listening on " + listener.getLocalSocketAddress() + "; max clients=" + config.maxClients());
        while (!listener.isClosed()) {
            Socket socket;
            try { socket = listener.accept(); }
            catch (SocketException e) { if (listener.isClosed()) return; throw e; }
            if (!store.ready() || !slots.tryAcquire()) {
                // No non-Davis plaintext on the wire; refuse by closing the extra connection.
                LOG.info("Connection refused (not ready or limit reached): " + socket.getRemoteSocketAddress());
                socket.close();
                continue;
            }
            // The enclosing task releases exactly one slot, including when shutdown races with submit.
            ClientSession session = new ClientSession(socket, config, store,
                    slots::release);
            clients.add(session);
            try {
                workers.execute(() -> {
                    try {
                        LOG.info("Client connected " + socket.getRemoteSocketAddress());
                        session.run();
                    } finally {
                        clients.remove(session);
                        LOG.info("Client disconnected " + socket.getRemoteSocketAddress());
                    }
                });
            } catch (RejectedExecutionException e) {
                clients.remove(session);
                session.close();
                slots.release();
            }
        }
    }

    @Override public void close() {
        try { listener.close(); } catch (IOException ignored) {}
        clients.forEach(ClientSession::close);
        watchdog.shutdownNow();
        workers.shutdownNow();
    }
}
