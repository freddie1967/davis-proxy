// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only

package uk.co.hosiene.weatherproxy.davis;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LicenseResourcesTest {
    @Test
    void legalResourcesMatchTheCanonicalSourceFiles() throws IOException {
        var documents = List.of(
                "LICENSE", "COPYRIGHT.txt", "THIRD-PARTY-NOTICES.txt", "RELEASING.md",
                "licenses/jSerialComm/LICENSE-APACHE-2.0",
                "licenses/jSerialComm/NOTICE",
                "licenses/jSerialComm/COPYING",
                "licenses/jSerialComm/COPYING.LESSER",
                "licenses/jSerialComm/AUTHORS.md");
        for (var name : documents) {
            try (var in = DavisProxy.class.getResourceAsStream("/META-INF/davis-proxy/" + name)) {
                assertNotNull(in, "Missing embedded licence resource: " + name);
                assertArrayEquals(Files.readAllBytes(Path.of(name)), in.readAllBytes(),
                        "Embedded licence resource differs: " + name);
            }
        }
    }
}
