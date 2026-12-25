package dev.hermit.crab.files;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * 文件暂存区。规则和调用方之间只传 fileId，文件本身放在 Crab 数据目录下，到期删除。
 * 清单只在内存里：进程重启后目录被清空，旧的 fileId、上传票据和下载链接一起失效。
 *
 * <p>fileId 用来在调用里指代文件，只有创建它的 API Key 能用（控制台上传的所有 Key 都能用）。
 * 下载令牌与上传票据令牌是独立的随机数，只返回给当次调用方。
 */
public final class FileStage implements AutoCloseable {

    /** 小文件可以直接用 data URI 传进来，解码后的上限。 */
    public static final int INLINE_LIMIT = 256 * 1024;
    /** 暂存区里最多同时放这么多个文件。 */
    public static final int MAX_FILES = 10_000;
    /** 单把 API Key 最多同时保有的未消费上传票据数。 */
    public static final int MAX_TICKETS_PER_OWNER = 20;
    /** 单实例最多同时保有的未消费上传票据总数。 */
    public static final int MAX_TOTAL_TICKETS = 2_000;
    /** 同一张上传票据因超限/网络中断允许重试的最大失败次数，超出后自动作废防刷。 */
    public static final int MAX_TICKET_FAILURES = 5;
    /** 控制台/CLI 本地试跑时使用的归属标记：隔离真实 API Key，同时仍可读控制台显式上传（owner 为 null）的文件。 */
    public static final String CONSOLE_TRIAL_OWNER = "__console_trial__";
    public static final String TOO_LARGE = "文件超过暂存区的单文件上限";
    public static final String FULL = "文件暂存区已满，等已有文件过期后再试，或在 Crab 控制台「文件暂存区」调大总容量";
    public static final String MISSING = "文件不存在、已过期，或不属于这个 API Key";
    public static final String PENDING_UPLOAD = "文件尚未上传完成，请先通过上传链接完成上传后再重试";
    public static final String TICKET_MISSING = "上传链接不存在、已过期或已使用";
    public static final String TICKET_CONFLICT = "这个上传链接正在上传中，请稍候";
    public static final String TOO_MANY_TICKETS = "待上传的临时链接过多，请先完成已有上传或等待过期后再试";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int NAME_LIMIT = 200;

    private static final String MULTIPART_TMP = "multipart-tmp";
    private final Path dir;
    private final Clock clock;
    private final Map<String, StagedFile> byId = new ConcurrentHashMap<>();
    private final Map<String, StagedFile> byToken = new ConcurrentHashMap<>();
    private final Map<String, TicketEntry> ticketsByToken = new ConcurrentHashMap<>();
    private final Map<String, TicketEntry> ticketsByFileId = new ConcurrentHashMap<>();
    private final Object capacity = new Object();
    private final int uploadTicketTtlSeconds;
    private final Predicate<String> ownerActive;
    private volatile FileStageSettings settings;
    private long reserved;
    private int activeSpools;

    public FileStage(Path dir, Clock clock, FileStageSettings settings) {
        this(dir, clock, settings, FileStageSettings.DEFAULT_UPLOAD_TICKET_TTL_SECONDS, owner -> true);
    }

    public FileStage(
            Path dir,
            Clock clock,
            FileStageSettings settings,
            int uploadTicketTtlSeconds,
            Predicate<String> ownerActive
    ) {
        this.dir = dir;
        this.clock = clock;
        this.settings = settings;
        this.uploadTicketTtlSeconds = FileStageSettings.requireUploadTicketTtl(uploadTicketTtlSeconds);
        this.ownerActive = ownerActive == null ? owner -> true : ownerActive;
        clearDirectory();
    }

    public FileStageSettings settings() {
        return settings;
    }

    public int uploadTicketTtlSeconds() {
        return uploadTicketTtlSeconds;
    }

    public void updateSettings(FileStageSettings next) {
        this.settings = next;
    }

    /** {@code owner} 是创建者的 API Key 编号；{@code null} 表示控制台上传，所有 Key 可用。 */
    public StagedFile store(byte[] bytes, String name, String mime, String owner) {
        return store(new ByteArrayInputStream(bytes), name, mime, owner);
    }

    public StagedFile store(InputStream in, String name, String mime, String owner) {
        Spool spool = spool();
        try {
            byte[] buffer = new byte[64 * 1024];
            while (true) {
                int read = in.read(buffer);
                if (read < 0) {
                    break;
                }
                spool.write(buffer, 0, read);
            }
            return spool.commit(name, mime, owner);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        } finally {
            spool.discard();
        }
    }

    /** 开始收一个文件。内容边到边写盘，{@link Spool#commit} 之前别人看不到它。 */
    public Spool spool() {
        return spoolWithId("f_" + random(12));
    }

    private Spool spoolWithId(String fixedFileId) {
        sweep();
        // 空文件不占字节数，另按个数拦；正在收的文件也算名额，避免并发越过上限。
        synchronized (capacity) {
            if (byId.size() + activeSpools >= MAX_FILES) {
                throw new FileStageException(FULL);
            }
            activeSpools++;
        }
        try {
            return new Spool(fixedFileId);
        } catch (Throwable ex) {
            synchronized (capacity) {
                activeSpools = Math.max(0, activeSpools - 1);
            }
            throw ex;
        }
    }

    /**
     * 一个还在收的文件。只给一个线程用。没有 {@code commit} 的必须 {@code discard}，
     * 否则占着的容量和磁盘上的半截文件要等到重启才清。
     */
    public final class Spool {
        private final FileStageSettings limits = settings;
        private final String fileId;
        private final Path target;
        private final MessageDigest digest = sha256();
        private OutputStream out;
        private long written;
        private boolean finished;

        private Spool(String fileId) {
            this.fileId = fileId;
            this.target = dir.resolve(fileId);
        }

        public void write(byte[] buffer, int offset, int length) {
            if (finished) {
                throw new IllegalStateException("spool is finished");
            }
            if (length <= 0) {
                return;
            }
            if (written + length > limits.maxFileBytes()) {
                throw new FileStageException(TOO_LARGE);
            }
            try {
                if (out == null) {
                    Files.createDirectories(dir);
                    out = Files.newOutputStream(target);
                }
                // 按块占用总容量，并发上传不会一起越过上限。
                synchronized (capacity) {
                    if (reserved + length > limits.maxTotalBytes()) {
                        throw new FileStageException(FULL);
                    }
                    reserved += length;
                }
                written += length;
                digest.update(buffer, offset, length);
                out.write(buffer, offset, length);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }

        public long written() {
            return written;
        }

        public StagedFile commit(String name, String mime, String owner) {
            if (finished) {
                throw new IllegalStateException("spool is finished");
            }
            try {
                if (out == null) {
                    Files.createDirectories(dir);
                    out = Files.newOutputStream(target);
                }
                out.close();
            } catch (IOException ex) {
                discard();
                throw new UncheckedIOException(ex);
            }
            Instant now = clock.instant();
            StagedFile file = new StagedFile(
                    fileId,
                    random(32),
                    cleanName(name),
                    cleanMime(mime),
                    written,
                    HexFormat.of().formatHex(digest.digest()),
                    now,
                    now.plus(Duration.ofSeconds(limits.ttlSeconds())),
                    owner,
                    target);
            synchronized (capacity) {
                byId.put(fileId, file);
                byToken.put(file.token(), file);
                activeSpools = Math.max(0, activeSpools - 1);
            }
            finished = true;
            return file;
        }

        /** 丢掉没有提交的内容。已经提交或已经丢掉的再调没有效果。 */
        public void discard() {
            if (finished) {
                return;
            }
            finished = true;
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                    // 反正要删。
                }
            }
            synchronized (capacity) {
                reserved = Math.max(0, reserved - written);
                activeSpools = Math.max(0, activeSpools - 1);
            }
            deleteQuietly(target);
        }
    }

    /** 签发一次性免 Key 上传票据：预分配 fileId 并绑定签发者 API Key。 */
    public UploadTicket createUploadTicket(String owner, String suggestedName, String suggestedMime) {
        if (owner != null && !ownerActive.test(owner)) {
            throw new FileStageException(403, "API Key 已吊销或无效");
        }
        sweep();
        Instant now = clock.instant();
        Instant expiresAt = now.plus(Duration.ofSeconds(uploadTicketTtlSeconds));
        String cleanedName = suggestedName == null || suggestedName.isBlank() ? null : cleanName(suggestedName);
        String cleanedMime = suggestedMime == null || suggestedMime.isBlank() ? null : cleanMime(suggestedMime);
        synchronized (capacity) {
            int total = 0;
            int owned = 0;
            for (TicketEntry existing : ticketsByToken.values()) {
                if (existing.state != TicketState.CONSUMED && existing.expiresAt.isAfter(now)) {
                    total++;
                    if (Objects.equals(existing.owner, owner)) {
                        owned++;
                    }
                }
            }
            if (total >= MAX_TOTAL_TICKETS || owned >= MAX_TICKETS_PER_OWNER) {
                throw new FileStageException(429, TOO_MANY_TICKETS);
            }
            String token = random(32);
            String fileId = "f_" + random(12);
            TicketEntry entry = new TicketEntry(token, fileId, owner, cleanedName, cleanedMime, now, expiresAt);
            ticketsByToken.put(token, entry);
            ticketsByFileId.put(fileId, entry);
            return entry.snapshot(settings.maxFileBytes());
        }
    }

    /** 供临时上传页 GET /api/-/uploads/{token} 查询票据状态。过期、已消费或所属 Key 已吊销时返回空。 */
    public Optional<UploadTicket> inspectUploadTicket(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        sweep();
        Instant now = clock.instant();
        TicketEntry found;
        UploadTicket snapshot;
        synchronized (capacity) {
            found = ticketsByToken.get(token);
            if (found == null || goneLocked(found, now)) {
                if (found != null) {
                    removeTicketLocked(found);
                }
                return Optional.empty();
            }
            snapshot = found.snapshot(settings.maxFileBytes());
        }
        if (found.owner != null && !ownerActive.test(found.owner)) {
            synchronized (capacity) {
                removeTicketLocked(found);
            }
            return Optional.empty();
        }
        return Optional.of(snapshot);
    }

    /**
     * multipart 要先把正文整体解析出来才拿得到文件：解析前先占住票据并核对暂存区是否尚有余量，
     * 同一张票据同时只有一个上传在读正文，其余返回 409。占住后必须以 {@link #finishUploadTicket}
     * 或 {@link #failUploadTicket} 收尾。
     */
    public UploadTicket beginUploadTicket(String token) {
        TicketEntry entry = begin(token);
        long remaining;
        synchronized (capacity) {
            FileStageSettings limits = settings;
            if (byId.size() + activeSpools >= MAX_FILES || reserved >= limits.maxTotalBytes()) {
                if (entry.state == TicketState.UPLOADING) {
                    entry.state = TicketState.PENDING;
                }
                throw new FileStageException(FULL);
            }
            remaining = Math.max(0L, limits.maxTotalBytes() - reserved);
        }
        long effectiveMax = Math.min(settings.maxFileBytes(), remaining);
        return entry.snapshot(effectiveMax);
    }

    /**
     * 已占住的票据没能解析出文件（超限、格式错）时记一次失败并放回，和 {@link #completeUploadTicket} 里的失败共用
     * {@link #MAX_TICKET_FAILURES} 这个额度，免得同一张票据被反复拿来灌正文。
     */
    public void failUploadTicket(String token) {
        synchronized (capacity) {
            TicketEntry entry = ticketsByToken.get(token);
            if (entry == null || entry.state != TicketState.UPLOADING) {
                return;
            }
            releaseFailedLocked(entry);
        }
    }

    /** 接着 {@link #beginUploadTicket} 写入文件；失败时的清理和计数与 {@link #completeUploadTicket} 相同。 */
    public StagedFile finishUploadTicket(String token, InputStream in, String overrideName, String overrideMime) {
        TicketEntry entry;
        synchronized (capacity) {
            entry = ticketsByToken.get(token);
            if (entry == null || entry.state != TicketState.UPLOADING) {
                throw new FileStageException(404, TICKET_MISSING);
            }
        }
        return write(entry, in, overrideName, overrideMime);
    }

    /**
     * 通过一次性票据上传文件。仅在上传成功提交后作废票据；若因超限或传输中断失败，会清理半截文件
     * 并允许在有效期内重试（最多 {@link #MAX_TICKET_FAILURES} 次）。并发双写返回 409。
     */
    public StagedFile completeUploadTicket(String token, InputStream in, String overrideName, String overrideMime) {
        return write(begin(token), in, overrideName, overrideMime);
    }

    private TicketEntry begin(String token) {
        if (token == null || token.isBlank()) {
            throw new FileStageException(404, TICKET_MISSING);
        }
        sweep();
        Instant now = clock.instant();
        TicketEntry entry;
        synchronized (capacity) {
            entry = ticketsByToken.get(token);
            if (entry == null || goneLocked(entry, now)) {
                if (entry != null) {
                    removeTicketLocked(entry);
                }
                throw new FileStageException(404, TICKET_MISSING);
            }
            if (entry.state == TicketState.UPLOADING) {
                throw new FileStageException(409, TICKET_CONFLICT);
            }
            entry.state = TicketState.UPLOADING;
        }
        if (entry.owner != null && !ownerActive.test(entry.owner)) {
            synchronized (capacity) {
                entry.state = TicketState.CONSUMED;
                removeTicketLocked(entry);
            }
            throw new FileStageException(404, TICKET_MISSING);
        }
        return entry;
    }

    private void releaseFailedLocked(TicketEntry entry) {
        entry.failures++;
        if (entry.failures >= MAX_TICKET_FAILURES || !entry.expiresAt.isAfter(clock.instant())) {
            entry.state = TicketState.CONSUMED;
            removeTicketLocked(entry);
        } else {
            entry.state = TicketState.PENDING;
        }
    }

    private StagedFile write(TicketEntry entry, InputStream in, String overrideName, String overrideMime) {
        boolean committed = false;
        Spool spool = null;
        try {
            spool = spoolWithId(entry.fileId);
            byte[] buffer = new byte[64 * 1024];
            while (true) {
                int read = in.read(buffer);
                if (read < 0) {
                    break;
                }
                spool.write(buffer, 0, read);
            }
            if (entry.owner != null && !ownerActive.test(entry.owner)) {
                synchronized (capacity) {
                    entry.state = TicketState.CONSUMED;
                    removeTicketLocked(entry);
                }
                throw new FileStageException(404, TICKET_MISSING);
            }
            String finalName = overrideName != null && !overrideName.isBlank() ? overrideName : entry.suggestedName;
            // curl --data-binary 未显式指定 -H "Content-Type" 时默认发 application/x-www-form-urlencoded，
            // 视为未指定 MIME，优先回落到票据声明的 suggestedMime（或最终默认 application/octet-stream）。
            String effectiveOverrideMime = overrideMime;
            if (effectiveOverrideMime != null && effectiveOverrideMime.trim().toLowerCase(java.util.Locale.ROOT)
                    .startsWith("application/x-www-form-urlencoded")) {
                effectiveOverrideMime = null;
            }
            String finalMime = effectiveOverrideMime != null && !effectiveOverrideMime.isBlank()
                    ? effectiveOverrideMime
                    : entry.suggestedMime;
            StagedFile saved = spool.commit(finalName, finalMime, entry.owner);
            synchronized (capacity) {
                entry.state = TicketState.CONSUMED;
                removeTicketLocked(entry);
            }
            committed = true;
            return saved;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        } finally {
            if (spool != null) {
                spool.discard();
            }
            if (!committed) {
                synchronized (capacity) {
                    if (entry.state == TicketState.UPLOADING) {
                        releaseFailedLocked(entry);
                    }
                }
            }
        }
    }

    /** 调用里按 fileId 取文件；同 Key 的未完成上传票据给出明确提示，跨 Key 一律返回不透明的 MISSING。 */
    public StagedFile require(String fileId, String owner) {
        Optional<StagedFile> existing = find(fileId, owner);
        if (existing.isPresent()) {
            return existing.get();
        }
        if (fileId != null) {
            Instant now = clock.instant();
            boolean pendingOwned = false;
            synchronized (capacity) {
                TicketEntry ticket = ticketsByFileId.get(fileId);
                if (ticket != null) {
                    if (goneLocked(ticket, now)) {
                        removeTicketLocked(ticket);
                    } else if (Objects.equals(ticket.owner, owner)) {
                        pendingOwned = true;
                    }
                }
            }
            if (pendingOwned && (owner == null || ownerActive.test(owner))) {
                throw new FileStageException(PENDING_UPLOAD);
            }
        }
        throw new FileStageException(MISSING);
    }

    /** 调用里按 fileId 取文件。别的 Key 创建的文件按不存在处理。 */
    public Optional<StagedFile> find(String fileId, String owner) {
        if (fileId == null) {
            return Optional.empty();
        }
        StagedFile file = live(byId.get(fileId));
        if (file == null || (file.owner() != null && !file.owner().equals(owner))) {
            return Optional.empty();
        }
        return Optional.of(file);
    }

    /** 按 fileId 取尚未过期的文件，不按 API Key 归属过滤（仅限本机控制台下载使用）。 */
    public Optional<StagedFile> byId(String fileId) {
        return fileId == null ? Optional.empty() : Optional.ofNullable(live(byId.get(fileId)));
    }

    public Optional<StagedFile> byToken(String token) {
        return token == null ? Optional.empty() : Optional.ofNullable(live(byToken.get(token)));
    }

    public byte[] read(StagedFile file) {
        try {
            return Files.readAllBytes(file.path());
        } catch (IOException ex) {
            throw new FileStageException(MISSING);
        }
    }

    public InputStream open(StagedFile file) {
        try {
            return Files.newInputStream(file.path());
        } catch (IOException ex) {
            throw new FileStageException(MISSING);
        }
    }

    /**
     * 按精确字节区间打开暂存文件的只读流（使用 {@link FileChannel} O(1) 定位，不将分片或整文件载入堆内存）。
     * 每次调用返回独立通道，支持 HTTP 重试与 307/308 重定向重发。
     */
    public InputStream openSlice(StagedFile file, long offset, long length) {
        if (offset < 0 || length < 0 || offset > file.size() || length > file.size() - offset) {
            throw new IllegalArgumentException("slice range out of bounds");
        }
        try {
            if (length == 0L) {
                if (!Files.isRegularFile(file.path())) {
                    throw new FileStageException(MISSING);
                }
                return InputStream.nullInputStream();
            }
            FileChannel channel = FileChannel.open(file.path(), StandardOpenOption.READ);
            try {
                channel.position(offset);
            } catch (IOException | RuntimeException ex) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                    // ignore close failure on error path
                }
                throw ex;
            }
            return new ChannelSliceInputStream(channel, length);
        } catch (IOException ex) {
            throw new FileStageException(MISSING);
        }
    }

    /**
     * 流式计算暂存文件指定字节区间的哈希摘要（固定 64 KiB 缓冲，不载入整片内容）。
     * {@code tick} 在每块读取前执行，用于检查脚本超时或能力 deadline。
     */
    public byte[] hashSlice(StagedFile file, long offset, long length, String jceAlgorithm, Runnable tick) {
        if (offset < 0 || length < 0 || offset > file.size() || length > file.size() - offset) {
            throw new IllegalArgumentException("slice range out of bounds");
        }
        MessageDigest md;
        try {
            md = MessageDigest.getInstance(jceAlgorithm);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalArgumentException("unsupported digest algorithm: " + jceAlgorithm, ex);
        }
        if (length == 0L) {
            if (!Files.isRegularFile(file.path())) {
                throw new FileStageException(MISSING);
            }
            return md.digest();
        }
        byte[] buf = new byte[64 * 1024];
        try (FileChannel channel = FileChannel.open(file.path(), StandardOpenOption.READ)) {
            channel.position(offset);
            long remaining = length;
            while (remaining > 0L) {
                if (tick != null) {
                    tick.run();
                }
                int want = (int) Math.min(buf.length, remaining);
                ByteBuffer bb = ByteBuffer.wrap(buf, 0, want);
                int read = channel.read(bb);
                if (read < 0) {
                    throw new FileStageException(MISSING);
                }
                if (read > 0) {
                    md.update(buf, 0, read);
                    remaining -= read;
                }
            }
            return md.digest();
        } catch (IOException ex) {
            throw new FileStageException(MISSING);
        }
    }

    private static final class ChannelSliceInputStream extends InputStream {
        private final FileChannel channel;
        private long remaining;

        private ChannelSliceInputStream(FileChannel channel, long length) {
            this.channel = channel;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return 0;
            }
            if (remaining <= 0L) {
                return -1;
            }
            int want = (int) Math.min(len, remaining);
            int read = channel.read(ByteBuffer.wrap(b, off, want));
            if (read > 0) {
                remaining -= read;
            }
            return read;
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }

    public List<StagedFile> list() {
        sweep();
        ArrayList<StagedFile> files = new ArrayList<>(byId.values());
        files.sort((a, b) -> b.createdAt().compareTo(a.createdAt()));
        return files;
    }

    public boolean delete(String fileId) {
        StagedFile file = byId.get(fileId);
        if (file == null) {
            return false;
        }
        drop(file);
        return true;
    }

    public Map<String, Object> usage() {
        sweep();
        LinkedHashMap<String, Object> usage = new LinkedHashMap<>();
        usage.put("files", byId.size());
        synchronized (capacity) {
            usage.put("bytes", reserved);
        }
        return usage;
    }

    /** 删掉到期的文件与过期上传票据。每次存取前都会调，另有定时任务兜底。 */
    public void sweep() {
        Instant now = clock.instant();
        for (StagedFile file : new ArrayList<>(byId.values())) {
            if (!file.expiresAt().isAfter(now)) {
                drop(file);
            }
        }
        synchronized (capacity) {
            for (TicketEntry ticket : new ArrayList<>(ticketsByToken.values())) {
                if (ticket.state == TicketState.CONSUMED
                        || (ticket.state == TicketState.PENDING && !ticket.expiresAt.isAfter(now))) {
                    removeTicketLocked(ticket);
                }
            }
        }
    }

    @Override
    public void close() {
        for (StagedFile file : new ArrayList<>(byId.values())) {
            drop(file);
        }
        synchronized (capacity) {
            ticketsByToken.clear();
            ticketsByFileId.clear();
        }
    }

    /** 作废指定 API Key 签发的未完成一次性上传票据，防止权限收窄或吊销后仍能提交旧票据。 */
    public int invalidateUploadTicketsForOwner(String owner) {
        if (owner == null || owner.isBlank()) {
            return 0;
        }
        synchronized (capacity) {
            ArrayList<TicketEntry> doomed = new ArrayList<>();
            for (TicketEntry entry : ticketsByToken.values()) {
                if (Objects.equals(entry.owner, owner)) {
                    doomed.add(entry);
                }
            }
            for (TicketEntry entry : doomed) {
                removeTicketLocked(entry);
            }
            return doomed.size();
        }
    }

    /** 正在上传的票据不按过期处理：正文读到一半跨过有效期时照常收完，和清扫的口径一致。 */
    private static boolean goneLocked(TicketEntry entry, Instant now) {
        return entry.state == TicketState.CONSUMED
                || (entry.state != TicketState.UPLOADING && !entry.expiresAt.isAfter(now));
    }

    private void removeTicketLocked(TicketEntry entry) {
        ticketsByToken.remove(entry.token, entry);
        ticketsByFileId.remove(entry.fileId, entry);
    }

    private enum TicketState {
        PENDING,
        UPLOADING,
        CONSUMED
    }

    private static final class TicketEntry {
        final String token;
        final String fileId;
        final String owner;
        final String suggestedName;
        final String suggestedMime;
        final Instant createdAt;
        final Instant expiresAt;
        TicketState state = TicketState.PENDING;
        int failures;

        TicketEntry(
                String token,
                String fileId,
                String owner,
                String suggestedName,
                String suggestedMime,
                Instant createdAt,
                Instant expiresAt
        ) {
            this.token = token;
            this.fileId = fileId;
            this.owner = owner;
            this.suggestedName = suggestedName;
            this.suggestedMime = suggestedMime;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }

        UploadTicket snapshot(long maxFileBytes) {
            return new UploadTicket(token, fileId, owner, suggestedName, suggestedMime, createdAt, expiresAt, maxFileBytes);
        }
    }

    /** 一次性免 Key 上传票据视图。 */
    public record UploadTicket(
            String token,
            String fileId,
            String owner,
            String suggestedName,
            String suggestedMime,
            Instant createdAt,
            Instant expiresAt,
            long maxFileBytes
    ) {
        public Map<String, Object> view(String baseUrl) {
            String url = (baseUrl == null ? "" : baseUrl) + FileRoutes.UPLOAD_TICKET_PREFIX + token;
            LinkedHashMap<String, Object> view = new LinkedHashMap<>();
            view.put("fileId", fileId);
            view.put("uploadUrl", url);
            view.put("uploadPageUrl", url);
            if (suggestedName != null) {
                view.put("suggestedName", suggestedName);
            }
            if (suggestedMime != null) {
                view.put("suggestedMime", suggestedMime);
            }
            view.put("maxFileBytes", maxFileBytes);
            view.put("expiresAt", expiresAt.toString());
            return view;
        }
    }

    /** 解析 {@code data:<类型>;name=<文件名>;base64,<内容>}。不是 data URI 时返回空。 */
    public static Optional<Inline> inline(String value) {
        if (value == null || !value.regionMatches(true, 0, "data:", 0, 5)) {
            return Optional.empty();
        }
        int comma = value.indexOf(',');
        if (comma < 0) {
            throw new FileStageException("data URI 缺少逗号后的内容");
        }
        String[] head = value.substring(5, comma).split(";", -1);
        String mime = head[0].isBlank() ? null : head[0].trim();
        String name = null;
        boolean base64 = false;
        for (int i = 1; i < head.length; i++) {
            String piece = head[i].trim();
            if ("base64".equalsIgnoreCase(piece)) {
                base64 = true;
            } else if (piece.regionMatches(true, 0, "name=", 0, 5)) {
                try {
                    name = java.net.URLDecoder.decode(piece.substring(5), java.nio.charset.StandardCharsets.UTF_8);
                } catch (IllegalArgumentException ex) {
                    throw new FileStageException("data URI 文件名编码无效");
                }
            }
        }
        if (!base64) {
            throw new FileStageException("data URI 只支持 base64");
        }
        String payload = value.substring(comma + 1).replaceAll("\\s", "");
        // 先按长度拦，不为超限的内容分配解码缓冲。
        if (payload.length() > (INLINE_LIMIT / 3 + 1) * 4L + 4) {
            throw new FileStageException("data URI 里的文件超过 256 KiB，请先上传到暂存区再传 fileId");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(payload);
        } catch (IllegalArgumentException ex) {
            throw new FileStageException("data URI 的 base64 无法解码");
        }
        if (bytes.length > INLINE_LIMIT) {
            throw new FileStageException("data URI 里的文件超过 256 KiB，请先上传到暂存区再传 fileId");
        }
        return Optional.of(new Inline(bytes, name, mime));
    }

    public record Inline(byte[] bytes, String name, String mime) {
    }

    private StagedFile live(StagedFile file) {
        if (file == null) {
            return null;
        }
        if (!file.expiresAt().isAfter(clock.instant())) {
            drop(file);
            return null;
        }
        return file;
    }

    private void drop(StagedFile file) {
        synchronized (capacity) {
            if (!byId.remove(file.fileId(), file)) {
                return;
            }
            byToken.remove(file.token(), file);
            reserved = Math.max(0, reserved - file.size());
        }
        deleteQuietly(file.path());
    }

    private void clearDirectory() {
        clearRegularFiles(dir);
        clearRegularFiles(dir.resolve(MULTIPART_TMP));
    }

    private static void clearRegularFiles(Path target) {
        if (!Files.isDirectory(target)) {
            return;
        }
        try (Stream<Path> entries = Files.list(target)) {
            entries.filter(Files::isRegularFile).forEach(FileStage::deleteQuietly);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    /**
     * multipart 上传解析时的临时目录：放在暂存区目录下而不是系统临时目录，
     * 半截文件随暂存区一起在启动时清空。
     */
    public Path multipartTempDir() {
        Path target = dir.resolve(MULTIPART_TMP);
        try {
            Files.createDirectories(target);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        return target;
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 删不掉的文件留给下次启动清空目录。
        }
    }

    /** 文件名只用于展示和 multipart 的 filename，不参与磁盘路径。 */
    static String cleanName(String name) {
        if (name == null) {
            return "file";
        }
        String cleaned = name.replace('\\', '/');
        cleaned = cleaned.substring(cleaned.lastIndexOf('/') + 1);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < cleaned.length() && out.length() < NAME_LIMIT; i++) {
            char c = cleaned.charAt(i);
            if (c >= 0x20 && c != 0x7f && c != '"') {
                out.append(c);
            }
        }
        // 截断不能留下半个代理对，也去掉本来就不成对的代理项：这样的名字没有编码能发出去。
        StringBuilder whole = new StringBuilder();
        for (int i = 0; i < out.length(); i++) {
            char c = out.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < out.length() && Character.isLowSurrogate(out.charAt(i + 1))) {
                whole.append(c).append(out.charAt(++i));
            } else if (!Character.isSurrogate(c)) {
                whole.append(c);
            }
        }
        String result = whole.toString().trim();
        return result.isEmpty() || ".".equals(result) || "..".equals(result) ? "file" : result;
    }

    static String cleanMime(String mime) {
        if (mime == null) {
            return "application/octet-stream";
        }
        String value = mime;
        int semi = value.indexOf(';');
        if (semi >= 0) {
            value = value.substring(0, semi);
        }
        value = value.trim().toLowerCase(java.util.Locale.ROOT);
        return value.matches("[a-z0-9!#$&^_.+-]{1,100}/[a-z0-9!#$&^_.+-]{1,100}")
                ? value
                : "application/octet-stream";
    }

    private static String random(int bytes) {
        byte[] raw = new byte[bytes];
        RANDOM.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
