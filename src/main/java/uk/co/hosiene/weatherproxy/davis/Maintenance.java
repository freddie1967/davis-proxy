// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;

import static uk.co.hosiene.weatherproxy.davis.Protocol.validLoggerInterval;

/** Explicit offline serial maintenance. No TCP endpoint and no unattended SETPER. */
final class Maintenance {
    static final String GET = "--get-logger-interval";
    static final String SET = "--set-logger-interval";
    static final String CONFIRM = "--confirm-clear-archive";
    private static final String ALLOWED = "1, 5, 10, 15, 30, 60, 120";

    private Maintenance() {}

    record Request(Integer minutes, Path configuration) {}

    /** Validate all arguments, including destructive-operation consent, before opening hardware. */
    static Request parse(String[] args) {
        if (args.length > 0 && GET.equals(args[0]) && args.length <= 2)
            return new Request(null, configPath(args, 1));
        if (args.length >= 3 && args.length <= 4 && SET.equals(args[0])) {
            if (!CONFIRM.equals(args[2]))
                throw new IllegalArgumentException("SETPER erases the physical console archive. "
                        + "Explicit " + CONFIRM + " is required.");
            int value;
            try { value = Integer.parseInt(args[1]); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("Interval must be one of: " + ALLOWED); }
            if (!validLoggerInterval(value))
                throw new IllegalArgumentException("Interval must be one of: " + ALLOWED);
            return new Request(value, configPath(args, 3));
        }
        throw new IllegalArgumentException(
                "Invalid maintenance arguments. SETPER requires " + CONFIRM + ".");
    }

    private static Path configPath(String[] args, int index) {
        if (args.length <= index) return Path.of("proxy.properties");
        if (args[index].startsWith("--")) throw new IllegalArgumentException("Expected a configuration file path");
        return Path.of(args[index]);
    }

    static void run(Request request, PrintStream output) throws IOException {
        Config config = Config.load(request.configuration());
        // jSerialComm's default exclusive serial-port lock is left enabled.
        // Stop the running proxy and any other station software first.
        try (Transport transport = Transport.openSerial(config)) {
            ConsoleLink console = new ConsoleLink(transport);
            console.recover();
            if (request.minutes() == null) {
                output.println("Davis logger interval: " + console.getLoggerInterval() + " minutes");
            } else {
                changeInterval(console, request.minutes(), output, () -> Transport.sleep(2000), () -> {
                    new ArchiveCache(config.archiveCache().file(), config.serialPort()).invalidate();
                    output.println("Local archive cache invalidated.");
                });
            }
        }
    }

    @FunctionalInterface interface Settle { void await() throws IOException; }

    static void changeInterval(ConsoleLink console, int requested, PrintStream output, Settle settle)
            throws IOException {
        changeInterval(console, requested, output, settle, () -> {});
    }

    static void changeInterval(ConsoleLink console, int requested, PrintStream output, Settle settle,
                               Settle beforeWrite) throws IOException {
        if (!validLoggerInterval(requested)) throw new IllegalArgumentException("Invalid logger interval");
        // A failed/invalid read must not trigger any write.
        int current = console.getLoggerInterval();
        output.println("Current Davis logger interval: " + current + " minutes");
        if (current == requested) {
            output.println("Already set to " + requested + " minutes. No command sent; archive retained.");
            return;
        }
        output.println("Changing interval to " + requested + " minutes. Console archive will be erased.");
        // Invalidate before any destructive command, even if the ACK is subsequently lost.
        beforeWrite.await();
        try {
            // Exactly one SETPER, even if the acknowledgement or readback is lost.
            console.setLoggerInterval(requested);
            settle.await();
            int actual = console.getLoggerInterval();
            if (actual != requested)
                throw new IOException("Expected " + requested + " minutes but read " + actual + " minutes");
            output.println("Verified Davis logger interval: " + actual + " minutes. Console archive cleared.");
        } catch (IOException e) {
            throw new IOException("SETPER outcome not verified; the archive may already be erased. "
                    + "Do not blindly retry. Run " + GET + " to inspect the actual interval.", e);
        }
    }
}
