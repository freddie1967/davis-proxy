// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only
package uk.co.hosiene.weatherproxy.davis;

import java.io.IOException;
import java.nio.file.*;
import java.util.Properties;

record WebConfig(boolean enabled, int port, boolean edit, Path tokenFile) {
    static WebConfig load(Path path) throws IOException {
        Properties p = new Properties();
        try (var in = Files.newInputStream(path)) { p.load(in); }
        boolean enabled = bool(p, "web.enabled", false);
        boolean edit = bool(p, "web.edit-enabled", false);
        int port = Integer.parseInt(p.getProperty("web.port", "8088").strip());
        if (port < 1 || port > 65535) throw new IllegalArgumentException("web.port out of range");
        String token = p.getProperty("web.token-file", "web-token").strip();
        if (token.isEmpty()) throw new IllegalArgumentException("web.token-file must not be empty");
        Path source = path.toAbsolutePath().normalize();
        Path file = source.getParent().resolve(token).normalize();
        if (file.equals(source) || file.equals(source.resolveSibling(source.getFileName() + ".bak")))
            throw new IllegalArgumentException("web.token-file must not be the configuration or its backup");
        return new WebConfig(enabled, port, edit, file);
    }

    private static boolean bool(Properties p, String key, boolean fallback) {
        return switch (p.getProperty(key, String.valueOf(fallback)).strip().toLowerCase(java.util.Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + " must be true or false");
        };
    }
}
