// SPDX-FileCopyrightText: 2026 Niall Malpeli-Hosiene
// SPDX-License-Identifier: GPL-3.0-only
package uk.co.hosiene.weatherproxy.davis;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.SecureRandom;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

/** Generate a private initial management password, without replacing an existing one. */
final class ManagementToken {
    private static final Logger LOG = Logger.getLogger(ManagementToken.class.getName());
    private ManagementToken() {}

    static String loadOrCreate(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) create(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Management token must be a private regular file.");
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = in.readNBytes(257);
            if (data.length > 256) throw new IOException("Management token too long");
            String token = new String(data, StandardCharsets.US_ASCII).strip();
            if (!token.matches("[A-Za-z0-9_-]{32,128}"))
                throw new IOException("Management token must be 32–128 random URL-safe characters.");
            return token;
        }
    }

    private static void create(Path path) throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        if (parent == null || !Files.isDirectory(parent))
            throw new IOException("Create a private directory for the management token first.");
        // Establish private permissions at file creation, not after writing the secret.
        FileAttribute<?> permissions;
        FileStore fs = Files.getFileStore(parent);
        if (fs.supportsFileAttributeView(PosixFileAttributeView.class)) {
            permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        } else if (fs.supportsFileAttributeView(AclFileAttributeView.class)) {
            UserPrincipal user = parent.getFileSystem().getUserPrincipalLookupService()
                    .lookupPrincipalByName(System.getProperty("user.name"));
            var entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(user)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build();
            // On Windows, provide the DACL atomically as part of CREATE_NEW.
            permissions = new FileAttribute<List<AclEntry>>() {
                @Override public String name() { return "acl:acl"; }
                @Override public List<AclEntry> value() { return List.of(entry); }
            };
        } else {
            throw new IOException("Cannot establish private token permissions on this filesystem; configure a private token file manually.");
        }
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        byte[] data = (HexFormat.of().formatHex(random) + "\n").getBytes(StandardCharsets.US_ASCII);
        try (var channel = Files.newByteChannel(path,
                Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), permissions)) {
            var buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) channel.write(buffer);
        } catch (FileAlreadyExistsException e) {
            // A concurrent creator may have won. The existing value is validated by loadOrCreate.
            return;
        } catch (UnsupportedOperationException e) {
            throw new IOException("Cannot create a private management token; create the file manually with restricted permissions.", e);
        }
        LOG.info("Generated initial management password file: " + path.toAbsolutePath().normalize());
    }
}
