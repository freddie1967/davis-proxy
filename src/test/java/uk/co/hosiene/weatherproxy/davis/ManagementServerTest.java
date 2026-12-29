// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only
package uk.co.hosiene.weatherproxy.davis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;

class ManagementServerTest {
    @Test void managementInterface(@TempDir Path dir) throws Exception {
        ManagementSmoke.run(dir);
    }
}
