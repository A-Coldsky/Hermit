package dev.hermit.reef.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JwtSecretStoreTest {

    @TempDir
    Path directory;

    @Test
    void createsOwnerOnlySecretAndReusesIt() throws Exception {
        Path file = directory.resolve("jwt.secret");

        byte[] first = JwtSecretStore.loadOrCreate(file);
        byte[] second = JwtSecretStore.loadOrCreate(file);

        assertThat(first).hasSize(JwtSecretStore.SECRET_LENGTH);
        assertThat(second).containsExactly(first);
        assertThat(Files.readAllBytes(file)).containsExactly(first);
        assertThat(Files.getPosixFilePermissions(file)).containsExactlyInAnyOrder(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE);
    }

    @Test
    void publishDoesNotOverwriteASecretWrittenByAnotherProcess() throws Exception {
        Path file = directory.resolve("jwt.secret");
        byte[] winner = new byte[JwtSecretStore.SECRET_LENGTH];
        winner[0] = 7;
        Files.write(file, winner);
        Path temporary = directory.resolve("jwt-late.tmp");
        Files.write(temporary, new byte[JwtSecretStore.SECRET_LENGTH]);

        assertThat(JwtSecretStore.publish(temporary, file)).isFalse();
        assertThat(Files.readAllBytes(file)).containsExactly(winner);
        assertThat(JwtSecretStore.loadOrCreate(file)).containsExactly(winner);
    }

    @Test
    void rejectsSymbolicLinkSecret() throws Exception {
        Path target = directory.resolve("elsewhere");
        Files.write(target, new byte[JwtSecretStore.SECRET_LENGTH]);
        Path file = directory.resolve("jwt.secret");
        Files.createSymbolicLink(file, target);

        assertThatThrownBy(() -> JwtSecretStore.loadOrCreate(file))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("jwt.secret must not be a symbolic link");
    }

    @Test
    void rejectsSecretWithWrongLengthWithoutEchoingContents() throws Exception {
        Path file = directory.resolve("jwt.secret");
        Files.writeString(file, "short-secret");

        assertThatThrownBy(() -> JwtSecretStore.loadOrCreate(file))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("jwt.secret must contain exactly 32 bytes")
                .hasMessageNotContaining("short-secret");
    }
}
