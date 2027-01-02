package org.orchard.fence.acorn;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * File-backed secret hash store. Each line is {@code <groveId>:<base64url(sha256)>}.
 * Writes go to a temp file in the same directory with mode 0600, then atomically
 * replace the store file so a crash never leaves a truncated or world-readable file.
 */
@Component
public final class FileAgentSecretStore implements AgentSecretStore {
    private static final Set<PosixFilePermission> FILE_PERMS = Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    private static final Set<PosixFilePermission> DIR_PERMS = Set.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);

    private final Path file;
    private final Object lock = new Object();

    public FileAgentSecretStore(
            @Value("${orchard.fence.agent-secrets-path:${user.home}/.orchard/acorn-secrets}") String path) {
        this.file = Path.of(path);
    }

    @Override
    public void put(UUID groveId, byte[] sha256) {
        synchronized (lock) {
            Map<UUID, byte[]> entries = read();
            entries.put(groveId, sha256.clone());
            write(entries);
        }
    }

    @Override
    public Optional<byte[]> get(UUID groveId) {
        synchronized (lock) {
            return Optional.ofNullable(read().get(groveId)).map(byte[]::clone);
        }
    }

    @Override
    public void delete(UUID groveId) {
        synchronized (lock) {
            Map<UUID, byte[]> entries = read();
            if (entries.remove(groveId) != null) {
                write(entries);
            }
        }
    }

    private Map<UUID, byte[]> read() {
        Map<UUID, byte[]> entries = new HashMap<>();
        if (!Files.exists(file)) {
            return entries;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                int sep = line.indexOf(':');
                if (sep < 0) {
                    continue;
                }
                UUID id = UUID.fromString(line.substring(0, sep));
                byte[] hash = Base64.getUrlDecoder().decode(line.substring(sep + 1));
                entries.put(id, hash);
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException("read acorn secret store " + file + ": " + e.getMessage(), e);
        }
        return entries;
    }

    private void write(Map<UUID, byte[]> entries) {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
                try {
                    Files.setPosixFilePermissions(parent, DIR_PERMS);
                } catch (UnsupportedOperationException ignored) {
                    // Non-POSIX filesystems fall back to the OS default.
                }
            }
            StringBuilder out = new StringBuilder();
            entries.forEach((id, hash) -> out.append(id).append(':')
                    .append(Base64.getUrlEncoder().withoutPadding().encodeToString(hash)).append('\n'));
            Path tmp = Files.createTempFile(file.toAbsolutePath().getParent(), ".acorn-secrets-", ".tmp");
            try {
                Files.writeString(tmp, out.toString(), StandardCharsets.UTF_8);
                setFilePerms(tmp);
                try {
                    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new IllegalStateException("write acorn secret store " + file + ": " + e.getMessage(), e);
        }
    }

    private static void setFilePerms(Path path) throws IOException {
        try {
            Files.setPosixFilePermissions(path, FILE_PERMS);
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystems fall back to the OS default.
        }
    }

}
