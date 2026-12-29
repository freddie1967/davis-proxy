// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only
package uk.co.hosiene.weatherproxy.davis;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Logger;

/** Loopback-only management plane. Does not access the serial connection. */
final class ManagementServer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(ManagementServer.class.getName());
    private final HttpServer http;
    private final ExecutorService workers;
    private final WebConfig web;
    private final Config config;
    private final WeatherStore store;
    private final ProxyServer proxy;
    private final ConfigEditor editor;
    private final byte[] credentials;

    ManagementServer(WebConfig web, Config config, WeatherStore store, ProxyServer proxy, Path path) throws IOException {
        this.web = web; this.config = config; this.store = store; this.proxy = proxy;
        editor = new ConfigEditor(path);
        if (web.tokenFile().toAbsolutePath().normalize().equals(config.archiveCache().file()))
            throw new IOException("Management token and archive cache must be separate files.");
        String token = ManagementToken.loadOrCreate(web.tokenFile());
        credentials = ("admin:" + token).getBytes(StandardCharsets.US_ASCII);
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", web.port()), 16);
        workers = new ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32),
                Thread.ofPlatform().daemon().name("davis-web-", 0).factory());
        http.setExecutor(workers);
        http.createContext("/", this::handle);
    }

    void start() {
        http.start();
        LOG.info("Management dashboard listening on http://127.0.0.1:" + http.getAddress().getPort()
                + " (configuration editing " + (web.edit() ? "enabled" : "disabled") + ")");
    }
    int port() { return http.getAddress().getPort(); }

    private void handle(HttpExchange x) throws IOException {
        try {
            var h = x.getResponseHeaders();
            h.set("Cache-Control", "no-store");
            h.set("X-Content-Type-Options", "nosniff");
            h.set("X-Frame-Options", "DENY");
            h.set("Referrer-Policy", "no-referrer");
            h.set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
            String host = x.getRequestHeaders().getFirst("Host");
            if (!x.getRemoteAddress().getAddress().isLoopbackAddress() || host == null ||
                    !host.matches("(?i)(127\\.0\\.0\\.1|localhost)(:[0-9]{1,5})?")) {
                reply(x, 403, "Forbidden"); return;
            }
            if (!authorized(x)) {
                h.set("WWW-Authenticate", "Basic realm=\"Davis Proxy\", charset=\"UTF-8\"");
                reply(x, 401, "Authentication required"); return;
            }
            String path = x.getRequestURI().getRawPath();
            String method = x.getRequestMethod();
            if (method.equals("GET")) {
                switch (path) {
                    case "/" -> resource(x, "index.html", "text/html; charset=UTF-8");
                    case "/app.css" -> resource(x, "app.css", "text/css; charset=UTF-8");
                    case "/app.js" -> resource(x, "app.js", "text/javascript; charset=UTF-8");
                    case "/api/status" -> json(x, 200, status());
                    case "/api/config" -> json(x, 200, snapshot(editor.snapshot()));
                    default -> reply(x, 404, "Not found");
                }
            } else if (method.equals("POST") && path.equals("/api/config")) {
                if (!web.edit()) { reply(x, 403, "Configuration editing is disabled"); return; }
                // Browser write request must be same-origin with a non-simple header; no CORS.
                if (!("http://" + host).equals(x.getRequestHeaders().getFirst("Origin")) ||
                        !"1".equals(x.getRequestHeaders().getFirst("X-Davis-Config")) ||
                        !Optional.ofNullable(x.getRequestHeaders().getFirst("Content-Type")).orElse("")
                            .startsWith("application/x-www-form-urlencoded")) {
                    reply(x, 403, "Same-origin configuration request required"); return;
                }
                byte[] body = x.getRequestBody().readNBytes(ConfigEditor.MAX_BYTES + 1);
                if (body.length > ConfigEditor.MAX_BYTES) { reply(x, 413, "Request too large"); return; }
                Map<String,String> fields = form(new String(body, StandardCharsets.UTF_8));
                String revision = fields.remove("revision");
                if (revision == null || fields.isEmpty()) { reply(x, 400, "Missing revision or settings"); return; }
                json(x, 200, snapshot(editor.save(revision, fields)));
            } else reply(x, 405, "Method not allowed");
        } catch (ConfigEditor.Conflict e) { safeError(x, 409, e.getMessage()); }
        catch (IllegalArgumentException | java.time.DateTimeException e) { safeError(x, 400, "Invalid configuration: " + e.getMessage()); }
        catch (IOException e) {
            // Do not log request contents or credentials.
            LOG.warning("Management request failed: " + e.getClass().getSimpleName());
            safeError(x, 500, "Management operation failed. Check file permissions and service log.");
        } finally { x.close(); }
    }
    private boolean authorized(HttpExchange x) {
        String auth = x.getRequestHeaders().getFirst("Authorization");
        if (auth == null || !auth.startsWith("Basic ") || auth.length() > 512) return false;
        try { return MessageDigest.isEqual(credentials, Base64.getDecoder().decode(auth.substring(6))); }
        catch (IllegalArgumentException e) { return false; }
    }
    private static Map<String,String> form(String body) {
        Map<String,String> fields = new LinkedHashMap<>();
        for (String pair : body.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length != 2) throw new IllegalArgumentException("Malformed form");
            String key = URLDecoder.decode(kv[0], StandardCharsets.UTF_8);
            if (fields.putIfAbsent(key, URLDecoder.decode(kv[1], StandardCharsets.UTF_8)) != null)
                throw new IllegalArgumentException("Duplicate setting");
        }
        return fields;
    }
    private String snapshot(ConfigEditor.Snapshot s) {
        return object(Map.of("revision", s.revision(), "editable", web.edit(), "fields", s.fields()));
    }
    private String status() {
        var s = store.status();
        Map<String,Object> values = new LinkedHashMap<>();
        values.put("version", DavisProxy.version());
        values.put("serialPort", config.serialPort());
        values.put("connected", s.connected());
        values.put("ready", s.ready());
        values.put("started", s.started().toString());
        values.put("activeClients", proxy.activeClients());
        values.put("maxClients", config.maxClients());
        values.put("tcpPort", config.port());
        values.put("physicalLoop1", s.physical1());
        values.put("physicalLoop2", s.physical2());
        values.put("sentLoop1", s.sent1());
        values.put("sentLoop2", s.sent2());
        values.put("archiveRequests", s.archiveRequests());
        values.put("nextRecord", s.nextRecord());
        values.put("loop1AgeMs", s.loop1AgeMs());
        values.put("loop2AgeMs", s.loop2AgeMs());
        values.put("archiveEnabled", config.archiveEnabled());
        values.put("archiveCount", s.archiveCount());
        values.put("archiveCapacity", WeatherStore.MAX_ARCHIVE_RECORDS);
        values.put("archiveAvailable", s.archiveAvailable());
        values.put("lastArchiveRefresh", s.lastArchiveRefresh());
        values.put("oldest", s.oldest());
        values.put("newest", s.newest());
        values.put("loggerInterval", s.loggerInterval());
        return object(values);
    }
    // Strict JSON string escaping, including control characters; no reflection/dependencies.
    static String quote(String value) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                default -> { if (c < 32) b.append(String.format("\\u%04x", (int)c)); else b.append(c); }
            }
        }
        return b.append('"').toString();
    }
    private static String object(Map<?,?> values) {
        StringJoiner out = new StringJoiner(",", "{", "}");
        values.forEach((key,value) -> out.add(quote(key.toString()) + ":" +
                (value == null ? "null" : value instanceof Number || value instanceof Boolean ? value.toString()
                : value instanceof Map<?,?> map ? object(map) : quote(value.toString()))));
        return out.toString();
    }
    private static void resource(HttpExchange x, String name, String type) throws IOException {
        try (InputStream in = ManagementServer.class.getResourceAsStream("/web/" + name)) {
            if (in == null) { reply(x, 404, "Not found"); return; }
            send(x, 200, type, in.readAllBytes());
        }
    }
    private static void json(HttpExchange x, int status, String body) throws IOException {
        send(x, status, "application/json; charset=UTF-8", body.getBytes(StandardCharsets.UTF_8));
    }
    private static void reply(HttpExchange x, int status, String body) throws IOException {
        send(x, status, "text/plain; charset=UTF-8", body.getBytes(StandardCharsets.UTF_8));
    }
    private static void safeError(HttpExchange x, int status, String body) {
        try { reply(x, status, body); } catch (IOException ignored) {}
    }
    private static void send(HttpExchange x, int status, String contentType, byte[] bytes) throws IOException {
        x.getResponseHeaders().set("Content-Type", contentType);
        x.sendResponseHeaders(status, bytes.length);
        try (var out = x.getResponseBody()) { out.write(bytes); }
    }
    @Override public void close() { http.stop(0); workers.shutdownNow(); }
}
