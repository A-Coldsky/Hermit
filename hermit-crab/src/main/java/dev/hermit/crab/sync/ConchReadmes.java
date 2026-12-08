package dev.hermit.crab.sync;

import dev.hermit.common.pkg.ConchReadme;
import dev.hermit.common.validate.ConchValidator;
import dev.hermit.crab.store.CrabPaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * 本机规则包人工说明（Markdown README）内容寻址缓存与官方负责人（owner）缓存。
 *
 * <ul>
 *   <li>说明正文内容寻址落盘于 {@code data/readmes/blobs/<sha256>.md}，
 *       各 Reef 已订阅正式包说明指针存于 {@code data/readmes/refs/<reefKeyId>/<conch>.sha256}，
 *       负责人缓存存于 {@code data/readmes/owners/<reefKeyId>/<conch>.txt}；</li>
 *   <li>不进规则 YAML、不进签名包、不进 MCP/OpenAPI，仅在 Crab 控制台商店与规则包详情页展示，
 *       断开或切换 Reef 后离线包仍可查看说明与负责人。</li>
 * </ul>
 */
public final class ConchReadmes {

    private static final Logger LOG = Logger.getLogger(ConchReadmes.class.getName());
    private static final long PRUNE_GRACE_MILLIS = 5L * 60L * 1000L;
    private static final int MAX_OWNER_CHARS = 128;

    private final CrabPaths paths;
    private final ConcurrentHashMap<String, Object> fetchLocks = new ConcurrentHashMap<>();

    public ConchReadmes(CrabPaths paths) {
        this.paths = paths;
    }

    public record StoredReadme(String sha256, String markdown) {
    }

    public boolean hasBlob(String sha256) {
        if (!ConchReadme.isValidSha256(sha256)) {
            return false;
        }
        Path file = blobPath(sha256);
        return Files.isRegularFile(file) && !Files.isSymbolicLink(file);
    }

    public Optional<StoredReadme> readBlob(String sha256) {
        if (!ConchReadme.isValidSha256(sha256)) {
            return Optional.empty();
        }
        Path file = blobPath(sha256);
        try {
            if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
                return Optional.empty();
            }
            if (Files.size(file) > ConchReadme.MAX_BYTES) {
                return Optional.empty();
            }
            byte[] bytes = Files.readAllBytes(file);
            ConchReadme.Validated validated;
            try {
                validated = ConchReadme.validateBytes(bytes);
            } catch (IllegalArgumentException ex) {
                return Optional.empty();
            }
            if (!sha256.equals(validated.sha256())) {
                return Optional.empty();
            }
            return Optional.of(new StoredReadme(sha256, validated.markdown()));
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    public void storeBlob(ConchReadme.Validated validated) {
        Path dir = ensureDir(blobsRoot());
        Path target = dir.resolve(validated.sha256() + ".md");
        if (Files.isRegularFile(target) && !Files.isSymbolicLink(target)) {
            return;
        }
        writeAtomic(dir, target, validated.bytes());
    }

    /**
     * 按预期 SHA-256 命中本地内容寻址缓存；未命中时对同一哈希并发去重后向 Reef 拉取一次，
     * 校验 UTF-8 文本格式、大小与 SHA-256 一致后落盘。
     */
    public Optional<StoredReadme> fetchAndCache(String expectedSha256, Supplier<Optional<byte[]>> downloader) {
        if (!ConchReadme.isValidSha256(expectedSha256)) {
            return Optional.empty();
        }
        Optional<StoredReadme> cached = readBlob(expectedSha256);
        if (cached.isPresent()) {
            return cached;
        }
        Object lock = fetchLocks.computeIfAbsent(expectedSha256, k -> new Object());
        try {
            synchronized (lock) {
                Optional<StoredReadme> again = readBlob(expectedSha256);
                if (again.isPresent()) {
                    return again;
                }
                Optional<byte[]> downloaded = downloader.get();
                if (downloaded == null || downloaded.isEmpty()) {
                    return Optional.empty();
                }
                ConchReadme.Validated validated;
                try {
                    validated = ConchReadme.validateBytes(downloaded.get());
                } catch (IllegalArgumentException ex) {
                    LOG.log(Level.WARNING, "rejected invalid readme from Reef expectedSha={0}: {1}",
                            new Object[] {expectedSha256, ex.getMessage()});
                    return Optional.empty();
                }
                if (!expectedSha256.equals(validated.sha256())) {
                    LOG.log(Level.WARNING, "readme sha256 mismatch expected={0} actual={1}",
                            new Object[] {expectedSha256, validated.sha256()});
                    return Optional.empty();
                }
                storeBlob(validated);
                return Optional.of(new StoredReadme(validated.sha256(), validated.markdown()));
            }
        } finally {
            fetchLocks.remove(expectedSha256, lock);
        }
    }

    public void syncOfficialReadme(
            String reefKeyId,
            String conch,
            String expectedSha256,
            Supplier<Optional<byte[]>> downloader) {
        if (!ConchValidator.isConchName(conch)) {
            return;
        }
        if (expectedSha256 == null || expectedSha256.isBlank()) {
            clearOfficialRef(reefKeyId, conch);
            return;
        }
        if (!ConchReadme.isValidSha256(expectedSha256)) {
            return;
        }
        if (hasBlob(expectedSha256)) {
            setOfficialRef(reefKeyId, conch, expectedSha256);
            return;
        }
        try {
            Optional<StoredReadme> fetched = fetchAndCache(expectedSha256, downloader);
            if (fetched.isPresent()) {
                setOfficialRef(reefKeyId, conch, expectedSha256);
            }
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, "failed to sync official readme conch={0}: {1}",
                    new Object[] {conch, ex.getMessage()});
        }
    }

    public Optional<String> officialSha256(String reefKeyId, String conch) {
        if (!ConchValidator.isConchName(conch)) {
            return Optional.empty();
        }
        Path ref = refPath(reefKeyId, conch);
        try {
            if (!Files.isRegularFile(ref) || Files.isSymbolicLink(ref)) {
                return Optional.empty();
            }
            String sha = Files.readString(ref, StandardCharsets.UTF_8).trim();
            if (!ConchReadme.isValidSha256(sha) || !hasBlob(sha)) {
                return Optional.empty();
            }
            return Optional.of(sha);
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    public Optional<StoredReadme> readOfficial(String reefKeyId, String conch) {
        return officialSha256(reefKeyId, conch).flatMap(this::readBlob);
    }

    public void setOfficialRef(String reefKeyId, String conch, String sha256) {
        if (!ConchValidator.isConchName(conch)) {
            return;
        }
        if (sha256 == null || !ConchReadme.isValidSha256(sha256)) {
            clearOfficialRef(reefKeyId, conch);
            return;
        }
        Path dir = ensureDir(refsRoot().resolve(safeKeyId(reefKeyId)));
        Path target = dir.resolve(conch + ".sha256");
        writeAtomic(dir, target, (sha256 + "\n").getBytes(StandardCharsets.UTF_8));
    }

    public void clearOfficialRef(String reefKeyId, String conch) {
        if (!ConchValidator.isConchName(conch)) {
            return;
        }
        deleteFileQuietly(refPath(reefKeyId, conch));
    }

    public void syncOfficialOwner(String reefKeyId, String conch, String rawOwner) {
        if (!ConchValidator.isConchName(conch)) {
            return;
        }
        String sanitized = sanitizeOwner(rawOwner);
        if (sanitized == null) {
            clearOfficialOwner(reefKeyId, conch);
            return;
        }
        Path dir = ensureDir(ownersRoot().resolve(safeKeyId(reefKeyId)));
        Path target = dir.resolve(conch + ".txt");
        writeAtomic(dir, target, (sanitized + "\n").getBytes(StandardCharsets.UTF_8));
    }

    public Optional<String> officialOwner(String reefKeyId, String conch) {
        if (!ConchValidator.isConchName(conch)) {
            return Optional.empty();
        }
        Path file = ownerPath(reefKeyId, conch);
        try {
            if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
                return Optional.empty();
            }
            if (Files.size(file) > MAX_OWNER_CHARS * 4L) {
                return Optional.empty();
            }
            return Optional.ofNullable(sanitizeOwner(Files.readString(file, StandardCharsets.UTF_8)));
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    public void clearOfficialOwner(String reefKeyId, String conch) {
        if (!ConchValidator.isConchName(conch)) {
            return;
        }
        deleteFileQuietly(ownerPath(reefKeyId, conch));
    }

    public void clearOfficial(String reefKeyId, String conch) {
        clearOfficialRef(reefKeyId, conch);
        clearOfficialOwner(reefKeyId, conch);
    }

    public void pruneUnreferencedBlobs(Set<String> extraKeepShas) {
        Path blobs = blobsRoot();
        if (!Files.isDirectory(blobs)) {
            return;
        }
        Set<String> keep = new HashSet<>();
        if (extraKeepShas != null) {
            for (String sha : extraKeepShas) {
                if (ConchReadme.isValidSha256(sha)) {
                    keep.add(sha);
                }
            }
        }
        Path refs = refsRoot();
        if (Files.isDirectory(refs)) {
            try (Stream<Path> walk = Files.walk(refs, 2)) {
                walk.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p)
                                && p.getFileName().toString().endsWith(".sha256"))
                        .forEach(p -> {
                            try {
                                String sha = Files.readString(p, StandardCharsets.UTF_8).trim();
                                if (ConchReadme.isValidSha256(sha)) {
                                    keep.add(sha);
                                }
                            } catch (IOException ignored) {
                            }
                        });
            } catch (IOException ignored) {
            }
        }
        long cutoff = Instant.now().toEpochMilli() - PRUNE_GRACE_MILLIS;
        try (Stream<Path> list = Files.list(blobs)) {
            list.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p))
                    .forEach(p -> {
                        String name = p.getFileName().toString();
                        if (!name.endsWith(".md")) {
                            return;
                        }
                        String sha = name.substring(0, name.length() - 3);
                        if (keep.contains(sha)) {
                            return;
                        }
                        try {
                            if (Files.getLastModifiedTime(p).toMillis() < cutoff) {
                                Files.deleteIfExists(p);
                            }
                        } catch (IOException ignored) {
                        }
                    });
        } catch (IOException ignored) {
        }
    }

    private Path readmesRoot() {
        return paths.data().resolve("readmes");
    }

    private Path blobsRoot() {
        return readmesRoot().resolve("blobs");
    }

    private Path refsRoot() {
        return readmesRoot().resolve("refs");
    }

    private Path ownersRoot() {
        return readmesRoot().resolve("owners");
    }

    private Path blobPath(String sha256) {
        return blobsRoot().resolve(sha256 + ".md");
    }

    private Path refPath(String reefKeyId, String conch) {
        return refsRoot().resolve(safeKeyId(reefKeyId)).resolve(conch + ".sha256");
    }

    private Path ownerPath(String reefKeyId, String conch) {
        return ownersRoot().resolve(safeKeyId(reefKeyId)).resolve(conch + ".txt");
    }

    private static String sanitizeOwner(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_OWNER_CHARS) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                return null;
            }
        }
        return trimmed;
    }

    private static String safeKeyId(String reefKeyId) {
        if (reefKeyId == null || reefKeyId.isBlank()) {
            return "default";
        }
        StringBuilder sb = new StringBuilder(reefKeyId.length());
        for (int i = 0; i < reefKeyId.length(); i++) {
            char ch = reefKeyId.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z')
                    || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '_' || ch == '-';
            sb.append(ok ? ch : '_');
        }
        String sanitized = sb.toString();
        return sanitized.isEmpty() || ".".equals(sanitized) || "..".equals(sanitized) ? "default" : sanitized;
    }

    private static Path ensureDir(Path dir) {
        try {
            if (Files.isSymbolicLink(dir)) {
                throw new IllegalStateException("readme directory must not be a symlink");
            }
            Files.createDirectories(dir);
            return dir.toRealPath();
        } catch (IOException ex) {
            throw new IllegalStateException("readme directory unavailable", ex);
        }
    }

    private static void deleteFileQuietly(Path file) {
        try {
            if (Files.isSymbolicLink(file)) {
                return;
            }
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
        }
    }

    private static void writeAtomic(Path dir, Path target, byte[] bytes) {
        Path temp = null;
        boolean moved = false;
        try {
            if (Files.isSymbolicLink(target)) {
                throw new IllegalStateException("readme path must not be a symlink");
            }
            temp = Files.createTempFile(dir, ".readme-", ".tmp");
            Files.write(temp, bytes);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } catch (IOException ex) {
            throw new IllegalStateException("readme write failed", ex);
        } finally {
            if (!moved && temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                }
            }
        }
    }
}
