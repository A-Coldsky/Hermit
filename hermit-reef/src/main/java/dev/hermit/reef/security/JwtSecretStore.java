package dev.hermit.reef.security;

import dev.hermit.reef.config.ReefProperties;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class JwtSecretStore {

    static final int SECRET_LENGTH = 32;
    static final Set<PosixFilePermission> OWNER_READ_WRITE = Set.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE);

    private final byte[] secret;

    public JwtSecretStore(ReefProperties properties) {
        this.secret = loadOrCreate(properties.dataDirectory().resolve("keys").resolve("jwt.secret")).clone();
    }

    public byte[] secret() {
        return secret.clone();
    }

    static byte[] loadOrCreate(Path file) {
        try {
            Files.createDirectories(file.getParent());
            if (Files.isSymbolicLink(file)) {
                throw new IllegalStateException("jwt.secret must not be a symbolic link");
            }
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                requireRegularFile(file);
                restrict(file);
                return readRequired(file);
            }
            byte[] generated = new byte[SECRET_LENGTH];
            new SecureRandom().nextBytes(generated);
            Path temporary = Files.createTempFile(
                    file.getParent(),
                    "jwt-",
                    ".tmp",
                    PosixFilePermissions.asFileAttribute(OWNER_READ_WRITE));
            try {
                Files.write(temporary, generated);
                restrict(temporary);
                if (!publish(temporary, file)) {
                    requireRegularFile(file);
                    restrict(file);
                    return readRequired(file);
                }
                restrict(file);
                return generated.clone();
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Could not initialize jwt.secret", ex);
        }
    }

    /** 硬链接发布不覆盖已有文件；另一进程抢先写好时返回 false，由调用方读回它的密钥。 */
    static boolean publish(Path temporary, Path file) throws IOException {
        try {
            Files.createLink(file, temporary);
            return true;
        } catch (FileAlreadyExistsException ex) {
            return false;
        }
    }

    private static void requireRegularFile(Path file) {
        if (Files.isSymbolicLink(file)) {
            throw new IllegalStateException("jwt.secret must not be a symbolic link");
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("jwt.secret must be a regular file");
        }
    }

    private static byte[] readRequired(Path file) throws IOException {
        requireRegularFile(file);
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length != SECRET_LENGTH) {
            throw new IllegalStateException("jwt.secret must contain exactly 32 bytes");
        }
        return bytes;
    }

    private static void restrict(Path file) throws IOException {
        if (!file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            throw new IOException("POSIX permissions are required for jwt.secret");
        }
        Files.setPosixFilePermissions(file, OWNER_READ_WRITE);
    }
}
