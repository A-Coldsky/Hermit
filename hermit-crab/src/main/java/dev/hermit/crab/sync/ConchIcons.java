package dev.hermit.crab.sync;

import dev.hermit.common.pkg.ConchIcon;
import dev.hermit.common.validate.ConchValidator;
import dev.hermit.crab.store.CrabPaths;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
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
 * 本机规则包图标存储与 Reef 图标内容寻址缓存。
 *
 * <ul>
 *   <li>Reef 正式包与商店目录图标内容寻址落盘于 {@code data/icons/blobs/<sha256>.bin}，
 *       各 Reef 已订阅正式包指针存于 {@code data/icons/refs/<reefKeyId>/<conch>.sha256}，
 *       不放在 {@code conches/<conch>/} 内以避免与版本清理冲突，且断开/切换 Reef 后离线包仍可展示图标。</li>
 *   <li>本地规则包图标存于 {@code local-conches/.icons/<conch>.bin}，自动被 {@link LocalConches} 扫描忽略。</li>
 * </ul>
 */
public final class ConchIcons {

    private static final Logger LOG = Logger.getLogger(ConchIcons.class.getName());
    private static final long PRUNE_GRACE_MILLIS = 5L * 60L * 1000L;

    private final CrabPaths paths;
    private final ConcurrentHashMap<String, Object> fetchLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LocalMeta> localCache = new ConcurrentHashMap<>();

    public ConchIcons(CrabPaths paths) {
        this.paths = paths;
    }

    public record StoredIcon(byte[] bytes, String contentType, String sha256) {
        public StoredIcon {
            bytes = bytes == null ? new byte[0] : bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }
    }

    public record UploadResult(
            String conch,
            String iconSha256,
            String contentType,
            int sizeBytes,
            int width,
            int height) {
    }

    private record LocalMeta(long lastModifiedMillis, long size, String sha256) {
    }

    public boolean hasBlob(String sha256) {
        if (!ConchIcon.isValidSha256(sha256)) {
            return false;
        }
        Path file = blobPath(sha256);
        return Files.isRegularFile(file) && !Files.isSymbolicLink(file);
    }

    public Optional<StoredIcon> readBlob(String sha256) {
        if (!ConchIcon.isValidSha256(sha256)) {
            return Optional.empty();
        }
        Path file = blobPath(sha256);
        try {
            if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
                return Optional.empty();
            }
            if (Files.size(file) > ConchIcon.MAX_BYTES) {
                return Optional.empty();
            }
            byte[] bytes = Files.readAllBytes(file);
            if (!ConchIcon.sha256Hex(bytes).equals(sha256)) {
                return Optional.empty();
            }
            String contentType = ConchIcon.detectContentType(bytes);
            if (contentType == null) {
                return Optional.empty();
            }
            return Optional.of(new StoredIcon(bytes, contentType, sha256));
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    public void storeBlob(ConchIcon.Validated validated) {
        Path dir = ensureDir(blobsRoot());
        Path target = dir.resolve(validated.sha256() + ".bin");
        if (Files.isRegularFile(target) && !Files.isSymbolicLink(target)) {
            return;
        }
        writeAtomic(dir, target, validated.bytes());
    }

    /**
     * 按预期 SHA-256 命中本地内容寻址缓存；未命中时对同一哈希并发去重后拉取一次，
     * 校验格式、尺寸与 SHA-256 一致后落盘。
     */
    public Optional<StoredIcon> fetchAndCache(String expectedSha256, Supplier<Optional<byte[]>> downloader) {
        if (!ConchIcon.isValidSha256(expectedSha256)) {
            return Optional.empty();
        }
        Optional<StoredIcon> cached = readBlob(expectedSha256);
        if (cached.isPresent()) {
            return cached;
        }
        Object lock = fetchLocks.computeIfAbsent(expectedSha256, k -> new Object());
        try {
            synchronized (lock) {
                Optional<StoredIcon> again = readBlob(expectedSha256);
                if (again.isPresent()) {
                    return again;
                }
                Optional<byte[]> downloaded = downloader.get();
                if (downloaded == null || downloaded.isEmpty()) {
                    return Optional.empty();
                }
                ConchIcon.Validated validated;
                try {
                    validated = ConchIcon.validate(downloaded.get());
                } catch (IllegalArgumentException ex) {
                    LOG.log(Level.WARNING, "rejected invalid icon from Reef expectedSha={0}: {1}",
                            new Object[] {expectedSha256, ex.getMessage()});
                    return Optional.empty();
                }
                if (!expectedSha256.equals(validated.sha256())) {
                    LOG.log(Level.WARNING, "icon sha256 mismatch expected={0} actual={1}",
                            new Object[] {expectedSha256, validated.sha256()});
                    return Optional.empty();
                }
                storeBlob(validated);
                return Optional.of(new StoredIcon(validated.bytes(), validated.contentType(), validated.sha256()));
            }
        } finally {
            fetchLocks.remove(expectedSha256, lock);
        }
    }

    public void syncOfficialIcon(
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
        if (!ConchIcon.isValidSha256(expectedSha256)) {
            return;
        }
        if (hasBlob(expectedSha256)) {
            setOfficialRef(reefKeyId, conch, expectedSha256);
            return;
        }
        try {
            Optional<StoredIcon> fetched = fetchAndCache(expectedSha256, downloader);
            if (fetched.isPresent()) {
                setOfficialRef(reefKeyId, conch, expectedSha256);
            }
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, "failed to sync official icon conch={0}: {1}",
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
            if (!ConchIcon.isValidSha256(sha) || !hasBlob(sha)) {
                return Optional.empty();
            }
            return Optional.of(sha);
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    public Optional<StoredIcon> readOfficial(String reefKeyId, String conch) {
        return officialSha256(reefKeyId, conch).flatMap(this::readBlob);
    }

    public void setOfficialRef(String reefKeyId, String conch, String sha256) {
        if (!ConchValidator.isConchName(conch)) {
            return;
        }
        if (sha256 == null || !ConchIcon.isValidSha256(sha256)) {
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
        Path ref = refPath(reefKeyId, conch);
        try {
            if (Files.isSymbolicLink(ref)) {
                return;
            }
            Files.deleteIfExists(ref);
        } catch (IOException ignored) {
        }
    }

    public void pruneUnreferencedBlobs(Set<String> extraKeepShas) {
        Path blobs = blobsRoot();
        if (!Files.isDirectory(blobs)) {
            return;
        }
        Set<String> keep = new HashSet<>();
        if (extraKeepShas != null) {
            for (String sha : extraKeepShas) {
                if (ConchIcon.isValidSha256(sha)) {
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
                                if (ConchIcon.isValidSha256(sha)) {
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
                        if (!name.endsWith(".bin")) {
                            return;
                        }
                        String sha = name.substring(0, name.length() - 4);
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

    public Optional<String> localSha256(String conch) {
        if (!ConchValidator.isConchName(conch)) {
            return Optional.empty();
        }
        if (!safeExistingLocalIconsDir()) {
            localCache.remove(conch);
            return Optional.empty();
        }
        Path file = localIconPath(conch);
        try {
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                localCache.remove(conch);
                return Optional.empty();
            }
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || !attrs.isRegularFile() || attrs.size() <= 0 || attrs.size() > ConchIcon.MAX_BYTES) {
                localCache.remove(conch);
                return Optional.empty();
            }
            long mtime = attrs.lastModifiedTime().toMillis();
            LocalMeta cached = localCache.get(conch);
            if (cached != null && cached.lastModifiedMillis() == mtime && cached.size() == attrs.size()) {
                return Optional.of(cached.sha256());
            }
            byte[] bytes = readLimitedNoFollow(file);
            if (bytes == null || ConchIcon.detectContentType(bytes) == null) {
                localCache.remove(conch);
                return Optional.empty();
            }
            String sha = ConchIcon.sha256Hex(bytes);
            localCache.put(conch, new LocalMeta(mtime, attrs.size(), sha));
            return Optional.of(sha);
        } catch (IOException ex) {
            localCache.remove(conch);
            return Optional.empty();
        }
    }

    public Optional<StoredIcon> readLocal(String conch) {
        if (!ConchValidator.isConchName(conch)) {
            return Optional.empty();
        }
        if (!safeExistingLocalIconsDir()) {
            localCache.remove(conch);
            return Optional.empty();
        }
        Path file = localIconPath(conch);
        try {
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                localCache.remove(conch);
                return Optional.empty();
            }
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || !attrs.isRegularFile() || attrs.size() <= 0 || attrs.size() > ConchIcon.MAX_BYTES) {
                localCache.remove(conch);
                return Optional.empty();
            }
            byte[] bytes = readLimitedNoFollow(file);
            if (bytes == null) {
                return Optional.empty();
            }
            String contentType = ConchIcon.detectContentType(bytes);
            if (contentType == null) {
                return Optional.empty();
            }
            String sha = ConchIcon.sha256Hex(bytes);
            localCache.put(conch, new LocalMeta(attrs.lastModifiedTime().toMillis(), attrs.size(), sha));
            return Optional.of(new StoredIcon(bytes, contentType, sha));
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    public UploadResult saveLocal(String conch, byte[] rawBytes) {
        if (!ConchValidator.isConchName(conch)) {
            throw new IllegalArgumentException("conch not found");
        }
        ConchIcon.Validated validated = ConchIcon.validate(rawBytes);
        if (Files.isSymbolicLink(paths.localConches())) {
            throw new IllegalStateException("local conch directory must not be a symlink");
        }
        Path dir = ensureDir(localIconsRoot());
        Path target = dir.resolve(conch + ".bin");
        writeAtomic(dir, target, validated.bytes());
        try {
            BasicFileAttributes attrs = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            localCache.put(conch, new LocalMeta(attrs.lastModifiedTime().toMillis(), attrs.size(), validated.sha256()));
        } catch (IOException ignored) {
            localCache.remove(conch);
        }
        return new UploadResult(
                conch,
                validated.sha256(),
                validated.contentType(),
                validated.sizeBytes(),
                validated.width(),
                validated.height());
    }

    public boolean deleteLocal(String conch) {
        if (!ConchValidator.isConchName(conch)) {
            return false;
        }
        localCache.remove(conch);
        if (!safeExistingLocalIconsDir()) {
            return false;
        }
        Path file = localIconPath(conch);
        try {
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            return Files.deleteIfExists(file);
        } catch (IOException ex) {
            return false;
        }
    }

    private boolean safeExistingLocalIconsDir() {
        Path localConches = paths.localConches();
        Path dir = localIconsRoot();
        return !Files.isSymbolicLink(localConches)
                && !Files.isSymbolicLink(dir)
                && Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS);
    }

    private static byte[] readLimitedNoFollow(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(ConchIcon.MAX_BYTES + 1);
            return bytes.length == 0 || bytes.length > ConchIcon.MAX_BYTES ? null : bytes;
        }
    }

    private Path iconsRoot() {
        return paths.data().resolve("icons");
    }

    private Path blobsRoot() {
        return iconsRoot().resolve("blobs");
    }

    private Path refsRoot() {
        return iconsRoot().resolve("refs");
    }

    private Path localIconsRoot() {
        return paths.localConches().resolve(".icons");
    }

    private Path blobPath(String sha256) {
        return blobsRoot().resolve(sha256 + ".bin");
    }

    private Path refPath(String reefKeyId, String conch) {
        return refsRoot().resolve(safeKeyId(reefKeyId)).resolve(conch + ".sha256");
    }

    private Path localIconPath(String conch) {
        return localIconsRoot().resolve(conch + ".bin");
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
                throw new IllegalStateException("icon directory must not be a symlink");
            }
            Files.createDirectories(dir);
            return dir.toRealPath();
        } catch (IOException ex) {
            throw new IllegalStateException("icon directory unavailable", ex);
        }
    }

    private static void writeAtomic(Path dir, Path target, byte[] bytes) {
        Path temp = null;
        boolean moved = false;
        try {
            if (Files.isSymbolicLink(target)) {
                throw new IllegalStateException("icon path must not be a symlink");
            }
            temp = Files.createTempFile(dir, ".icon-", ".tmp");
            Files.write(temp, bytes);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } catch (IOException ex) {
            throw new IllegalStateException("icon write failed", ex);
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
