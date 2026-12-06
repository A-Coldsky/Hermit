package dev.hermit.crab.sync;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.common.pkg.Ed25519Keys;
import dev.hermit.crab.engine.ConchRegistry;
import dev.hermit.crab.testing.FakeReef;

class InstalledConchesTest {

    @TempDir
    Path temp;

    @Test
    void loadAllRefusesATamperedPackageAndStillLoadsTheOthers() throws Exception {
        try (FakeReef reef = new FakeReef(); OpenCrab crab = OpenCrab.open(temp)) {
            reef.publish(ConchTexts.standard("legacy_oa", "1.0.0"));
            reef.publish(ConchTexts.standard("other_sys", "1.0.0"));
            TestSubscriptions.grantKnown(crab.dataSource);
            ConchRegistry installed = new ConchRegistry();
            new ConchSync(
                    new SyncSettings(
                            reef.base(),
                            Optional.empty(),
                            reef.keys().getPublic(),
                            Duration.ofMinutes(5),
                            UUID.fromString("123e4567-e89b-12d3-a456-426614174000")),
                    crab.paths,
                    installed,
                    crab.vault,
                    crab.dataSource,
                    Clock.systemUTC()).syncOnce();

            Path zip = crab.paths.conches().resolve("legacy_oa/1.0.0/package.zip");
            byte[] bytes = Files.readAllBytes(zip);
            bytes[bytes.length / 2] ^= 0x01;
            Files.write(zip, bytes);

            ConchRegistry registry = new ConchRegistry();
            LoadReport report = InstalledConches.loadAll(crab.paths, reef.keys().getPublic(), registry);

            assertThat(report.loaded()).containsExactly("other_sys");
            assertThat(report.failures()).singleElement().satisfies(failure -> {
                assertThat(failure.conch()).isEqualTo("legacy_oa");
                assertThat(failure.kind()).isEqualTo(OutcomeKind.REJECTED);
            });
            assertThat(registry.find("legacy_oa")).isEmpty();
            assertThat(registry.find("other_sys")).isPresent();

            ConchRegistry wrongKey = new ConchRegistry();
            LoadReport rejected = InstalledConches.loadAll(crab.paths, Ed25519Keys.generate().getPublic(), wrongKey);
            assertThat(rejected.loaded()).isEmpty();
            assertThat(wrongKey.snapshot()).isEmpty();

            Optional<InstalledConches.VerifiedYaml> ok =
                    InstalledConches.readVerifiedYaml(crab.paths, reef.keys().getPublic(), "other_sys");
            assertThat(ok).isPresent();
            assertThat(ok.get().conch()).isEqualTo("other_sys");
            assertThat(ok.get().version()).isEqualTo("1.0.0");
            assertThat(new String(ok.get().bytes(), java.nio.charset.StandardCharsets.UTF_8))
                    .isEqualTo(ConchTexts.standard("other_sys", "1.0.0"));

            // 篡改后的包、错误公钥和非法路径段一律返回 empty
            assertThat(InstalledConches.readVerifiedYaml(crab.paths, reef.keys().getPublic(), "legacy_oa")).isEmpty();
            assertThat(InstalledConches.readVerifiedYaml(crab.paths, Ed25519Keys.generate().getPublic(), "other_sys")).isEmpty();
            assertThat(InstalledConches.readVerifiedYaml(crab.paths, reef.keys().getPublic(), "../other_sys")).isEmpty();
        }
    }

    @Test
    void loadAllAndReadVerifiedYamlRejectSymlinkedConchDirectoryCurrentAndZip() throws Exception {
        try (FakeReef reef = new FakeReef(); OpenCrab crab = OpenCrab.open(temp.resolve("symlinks"))) {
            reef.publish(ConchTexts.standard("legacy_oa", "1.0.0"));
            reef.publish(ConchTexts.standard("other_sys", "1.0.0"));
            TestSubscriptions.grantKnown(crab.dataSource);
            ConchRegistry installed = new ConchRegistry();
            new ConchSync(
                    new SyncSettings(
                            reef.base(),
                            Optional.empty(),
                            reef.keys().getPublic(),
                            Duration.ofMinutes(5),
                            UUID.fromString("123e4567-e89b-12d3-a456-426614174000")),
                    crab.paths,
                    installed,
                    crab.vault,
                    crab.dataSource,
                    Clock.systemUTC()).syncOnce();

            // 1. Symlinked conch directory
            Path conchDir = crab.paths.conches().resolve("legacy_oa");
            Path outsideDir = temp.resolve("outside-conch");
            Files.move(conchDir, outsideDir);
            Files.createSymbolicLink(conchDir, outsideDir.toAbsolutePath());

            ConchRegistry reg1 = new ConchRegistry();
            LoadReport rep1 = InstalledConches.loadAll(crab.paths, reef.keys().getPublic(), reg1);
            assertThat(rep1.loaded()).containsExactly("other_sys");
            assertThat(rep1.failures()).singleElement().satisfies(failure -> {
                assertThat(failure.conch()).isEqualTo("legacy_oa");
                assertThat(failure.kind()).isEqualTo(OutcomeKind.REJECTED);
                assertThat(failure.reason()).isEqualTo(SyncReasons.PATH_UNSAFE);
            });
            assertThat(reg1.find("legacy_oa")).isEmpty();
            assertThat(InstalledConches.readVerifiedYaml(crab.paths, reef.keys().getPublic(), "legacy_oa")).isEmpty();

            // Restore conchDir, then test symlinked current file
            Files.delete(conchDir);
            Files.move(outsideDir, conchDir);
            Path current = conchDir.resolve("current");
            Path outsideCurrent = temp.resolve("outside-current");
            Files.move(current, outsideCurrent);
            Files.createSymbolicLink(current, outsideCurrent.toAbsolutePath());

            ConchRegistry reg2 = new ConchRegistry();
            LoadReport rep2 = InstalledConches.loadAll(crab.paths, reef.keys().getPublic(), reg2);
            assertThat(rep2.loaded()).containsExactly("other_sys");
            assertThat(rep2.failures()).singleElement().satisfies(failure -> {
                assertThat(failure.conch()).isEqualTo("legacy_oa");
                assertThat(failure.reason()).isEqualTo(SyncReasons.PATH_UNSAFE);
            });
            assertThat(InstalledConches.readVerifiedYaml(crab.paths, reef.keys().getPublic(), "legacy_oa")).isEmpty();

            // Restore current, then test symlinked package.zip
            Files.delete(current);
            Files.move(outsideCurrent, current);
            Path zip = conchDir.resolve("1.0.0/package.zip");
            Path outsideZip = temp.resolve("outside.zip");
            Files.move(zip, outsideZip);
            Files.createSymbolicLink(zip, outsideZip.toAbsolutePath());

            ConchRegistry reg3 = new ConchRegistry();
            LoadReport rep3 = InstalledConches.loadAll(crab.paths, reef.keys().getPublic(), reg3);
            assertThat(rep3.loaded()).containsExactly("other_sys");
            assertThat(rep3.failures()).singleElement().satisfies(failure -> {
                assertThat(failure.conch()).isEqualTo("legacy_oa");
                assertThat(failure.reason()).isEqualTo(SyncReasons.PATH_UNSAFE);
            });
            assertThat(InstalledConches.readVerifiedYaml(crab.paths, reef.keys().getPublic(), "legacy_oa")).isEmpty();
        }
    }
}
