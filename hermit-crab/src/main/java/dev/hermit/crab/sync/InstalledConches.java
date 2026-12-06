package dev.hermit.crab.sync;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

import dev.hermit.common.pkg.PackageVerificationException;
import dev.hermit.common.pkg.ConchPackage;
import dev.hermit.common.pkg.VerifiedConch;
import dev.hermit.common.validate.ValidationIssue;
import dev.hermit.crab.engine.ConchRegistry;
import dev.hermit.crab.engine.ConchRejectedException;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.Origin;

public final class InstalledConches {

    public record VerifiedYaml(String conch, String version, byte[] bytes) {
        public VerifiedYaml {
            bytes = bytes == null ? new byte[0] : bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }
    }

    private static final Logger LOG = Logger.getLogger(InstalledConches.class.getName());

    private InstalledConches() {
    }

    /**
     * Loads every package that still has a {@code current} pointer, including one Reef has
     * disabled. A tombstone does not unload the package. A package whose {@code current} was
     * already deleted (an older disable) stays unloaded.
     */
    public static LoadReport loadAll(CrabPaths paths, PublicKey key, ConchRegistry registry) {
        if (paths == null || key == null || registry == null) {
            throw new IllegalArgumentException("paths, key, and registry are required");
        }
        return loadAll(paths, conch -> key, registry);
    }

    /**
     * 按规则包各自的来源 Reef 公钥逐一验签载入磁盘上的正式包；支持断开连接或切换至其他 Reef 后
     * 仍继续安全载入旧来源的已安装正式包。
     */
    public static LoadReport loadAll(CrabPaths paths, Function<String, PublicKey> keyResolver, ConchRegistry registry) {
        if (paths == null || keyResolver == null || registry == null) {
            throw new IllegalArgumentException("paths, keyResolver, and registry are required");
        }
        List<String> loaded = new ArrayList<>();
        List<ConchOutcome> failures = new ArrayList<>();
        try (Stream<Path> children = Files.list(paths.conches())) {
            for (Path child : children.sorted().toList()) {
                if (Files.isSymbolicLink(child)) {
                    String conch = child.getFileName().toString();
                    failures.add(new ConchOutcome(conch, null, OutcomeKind.REJECTED, SyncReasons.PATH_UNSAFE));
                    LOG.log(Level.WARNING, "skip installed conch {0} because path contains a symlink", conch);
                    continue;
                }
                if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String conch = child.getFileName().toString();
                if (!ConchFiles.safeSegment(conch)) {
                    failures.add(new ConchOutcome(conch, null, OutcomeKind.REJECTED, SyncReasons.PATH_UNSAFE));
                    continue;
                }
                synchronized (ConchFileLocks.of(conch)) {
                    PublicKey key = keyResolver.apply(conch);
                    loadOne(paths, key, registry, conch, loaded, failures);
                }
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return new LoadReport(loaded, failures);
    }

    private static void loadOne(
            CrabPaths paths,
            PublicKey key,
            ConchRegistry registry,
            String conch,
            List<String> loaded,
            List<ConchOutcome> failures
    ) {
        Path current = ConchFiles.conchDir(paths, conch).resolve("current");
        try {
            ConchFiles.requireNoSymlink(paths, current);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            failures.add(failure(conch, null, SyncReasons.PATH_UNSAFE));
            return;
        }
        if (!Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        String version;
        try {
            version = Files.readString(current).trim();
        } catch (IOException ex) {
            failures.add(failure(conch, null, SyncReasons.PACKAGE_MISSING));
            return;
        }
        if (!ConchFiles.safeSegment(version)) {
            failures.add(failure(conch, version, SyncReasons.PATH_UNSAFE));
            return;
        }
        if (key == null) {
            failures.add(failure(conch, version, SyncReasons.NOT_LOADED));
            LOG.log(Level.WARNING, "skip installed conch {0} version {1} because no trusted Reef public key matches",
                    new Object[] {conch, version});
            return;
        }
        Path zip = ConchFiles.versionDir(paths, conch, version).resolve("package.zip");
        try {
            ConchFiles.requireNoSymlink(paths, zip);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            failures.add(failure(conch, version, SyncReasons.PATH_UNSAFE));
            return;
        }
        if (!Files.isRegularFile(zip, LinkOption.NOFOLLOW_LINKS)) {
            failures.add(failure(conch, version, SyncReasons.PACKAGE_MISSING));
            return;
        }
        byte[] zipBytes = null;
        try {
            if (Files.size(zip) > ConchFiles.MAX_ZIP_BYTES) {
                failures.add(failure(conch, version, SyncReasons.ZIP_TOO_LARGE));
                return;
            }
            zipBytes = ConchFiles.readZip(paths, zip);
            VerifiedConch verified = ConchPackage.readVerified(zipBytes, key);
            if (!conch.equals(verified.manifest().conch()) || !version.equals(verified.manifest().version())) {
                failures.add(failure(conch, version, SyncReasons.MANIFEST_ENTRY_MISMATCH));
                return;
            }
            if (registry.origin(conch) == Origin.LOCAL) {
                failures.add(failure(conch, version, SyncReasons.LOCAL_KEPT));
                LOG.log(Level.WARNING, "skip installed conch {0} because a local conch uses that name", conch);
                return;
            }
            registry.put(verified.conchDoc(), Origin.OFFICIAL);
            loaded.add(conch);
        } catch (PackageVerificationException ex) {
            failures.add(failure(conch, version, ex.reason().name()));
            LOG.log(Level.WARNING, "skip installed conch {0} version {1} reason {2}",
                    new Object[] {conch, version, ex.reason().name()});
        } catch (ConchRejectedException ex) {
            String reason = SyncReasons.REGISTRY_REJECTED;
            failures.add(failure(conch, version, reason));
            String yaml = "";
            try {
                VerifiedConch verified = ConchPackage.readVerified(zipBytes, key);
                yaml = new String(verified.conchYaml(), StandardCharsets.UTF_8);
            } catch (RuntimeException ignored) {
                yaml = "";
            }
            List<ValidationIssue> located = ImportIssueLines.locate(yaml, ex.issues());
            LOG.warning("skip installed conch " + conch + " version " + version
                    + " reason " + reason
                    + " codes=" + RuleDisabled.codes(located)
                    + " lines=" + RuleDisabled.lines(located));
        } catch (IllegalArgumentException | IllegalStateException ex) {
            failures.add(failure(conch, version, SyncReasons.PATH_UNSAFE));
        } catch (IOException ex) {
            failures.add(failure(conch, version, SyncReasons.PACKAGE_MISSING));
        }
    }

    /**
     * 只读读取本机已安装的 Reef 正式规则包原始 YAML。读取前按 Reef 公钥重新验签并核对清单，
     * 绝不修改文件，也不返回未通过验签的内容。
     */
    public static Optional<VerifiedYaml> readVerifiedYaml(CrabPaths paths, PublicKey key, String conch) {
        if (paths == null || key == null || !ConchFiles.safeSegment(conch)) {
            return Optional.empty();
        }
        synchronized (ConchFileLocks.of(conch)) {
            Path current = ConchFiles.conchDir(paths, conch).resolve("current");
            try {
                ConchFiles.requireNoSymlink(paths, current);
            } catch (IllegalArgumentException | IllegalStateException ex) {
                return Optional.empty();
            }
            if (Files.isSymbolicLink(current) || !Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }
            String version;
            try {
                version = Files.readString(current, StandardCharsets.UTF_8).trim();
            } catch (IOException ex) {
                return Optional.empty();
            }
            if (!ConchFiles.safeSegment(version)) {
                return Optional.empty();
            }
            Path zip = ConchFiles.versionDir(paths, conch, version).resolve("package.zip");
            try {
                byte[] bytes = ConchFiles.readZip(paths, zip);
                VerifiedConch verified = ConchPackage.readVerified(bytes, key);
                if (!conch.equals(verified.manifest().conch()) || !version.equals(verified.manifest().version())) {
                    return Optional.empty();
                }
                return Optional.of(new VerifiedYaml(conch, version, verified.conchYaml()));
            } catch (PackageVerificationException | IllegalArgumentException | IllegalStateException | IOException ex) {
                return Optional.empty();
            }
        }
    }

    private static ConchOutcome failure(String conch, String version, String reason) {
        return new ConchOutcome(conch, version, OutcomeKind.REJECTED, reason);
    }
}
