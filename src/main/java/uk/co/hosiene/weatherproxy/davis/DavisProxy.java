// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.nio.file.Path;
import java.util.logging.Logger;

/** Run with: java -jar davis-proxy.jar proxy.properties */
public final class DavisProxy {
    private static final Logger LOG = Logger.getLogger(DavisProxy.class.getName());

    private DavisProxy() {}

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].startsWith("--")) {
            if (args.length == 1 && args[0].equals("--version")) {
                System.out.println("Davis proxy " + version());
                return;
            }
            if (args.length == 1 && args[0].equals("--help")) {
                usage();
                return;
            }
            if (args[0].equals("--check-config") && args.length <= 2) {
                Path path = Path.of(args.length == 2 ? args[1] : "proxy.properties");
                Config.load(path);
                WebConfig.load(path);
                System.out.println("Configuration is valid");
                return;
            }
            try {
                Maintenance.run(Maintenance.parse(args), System.out);
            } catch (IllegalArgumentException e) {
                System.err.println(e.getMessage());
                usage();
                System.exit(2);
            } catch (java.io.IOException e) {
                System.err.println("Maintenance failed: " + e.getMessage());
                if (e.getCause() != null) System.err.println("Cause: " + e.getCause().getMessage());
                System.exit(1);
            }
            return;
        }
        if (args.length > 1) {
            usage();
            System.exit(2);
        }
        Path path = Path.of(args.length == 1 ? args[0] : "proxy.properties");
        Config config = Config.load(path);
        LOG.info("Starting Davis proxy " + version());
        WeatherStore store = new WeatherStore();
        try (ProxyServer server = new ProxyServer(config, store)) {
            Thread station = Thread.ofPlatform().name("davis-serial-owner").daemon().unstarted(
                    new StationWorker(config, store));
            Thread shutdown = Thread.ofPlatform().unstarted(() -> {
                LOG.info("Stopping proxy");
                server.close();
                station.interrupt();
                try { station.join(3000); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            Runtime.getRuntime().addShutdownHook(shutdown);
            station.start();
            try (ManagementServer management = startManagement(path, config, store, server)) { server.serve(); }
            finally {
                station.interrupt();
                try { Runtime.getRuntime().removeShutdownHook(shutdown); }
                catch (IllegalStateException ignored) { /* JVM shutting down */ }
            }
        }
    }
    private static ManagementServer startManagement(Path path, Config config, WeatherStore store, ProxyServer server) {
        try {
            WebConfig web = WebConfig.load(path);
            if (!web.enabled()) return null;
            ManagementServer management = new ManagementServer(web, config, store, server, path);
            management.start();
            return management;
        } catch (java.io.IOException | RuntimeException e) {
            LOG.warning("Management interface unavailable (weather proxy will continue): " + e.getMessage());
            return null;
        }
    }

    static String version() {
        String version = DavisProxy.class.getPackage().getImplementationVersion();
        return version == null ? "development" : version;
    }

    private static void usage() {
        System.out.println("""
                Usage (Davis proxy %s):
                  java -jar davis-proxy.jar --version
                  java -jar davis-proxy.jar [proxy.properties]
                  java -jar davis-proxy.jar --check-config [proxy.properties]
                  java -jar davis-proxy.jar --get-logger-interval [proxy.properties]
                  java -jar davis-proxy.jar --set-logger-interval MINUTES --confirm-clear-archive [proxy.properties]
                For offline maintenance, stop the proxy and all other software using the serial port.
                Valid archive intervals: 1, 5, 10, 15, 30, 60, 120 minutes.
                Changing the interval permanently erases the console archive.
                """.formatted(version()));
    }
}
