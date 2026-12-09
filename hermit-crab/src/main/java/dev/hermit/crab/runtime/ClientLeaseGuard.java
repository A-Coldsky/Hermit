package dev.hermit.crab.runtime;

import java.net.URI;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Logger;

import dev.hermit.common.pkg.CrabLease;
import dev.hermit.common.version.SemVer;
import dev.hermit.crab.engine.CrabVersion;
import dev.hermit.crab.store.ClientLeaseStore;
import dev.hermit.crab.store.ClientLeaseStore.StoredLease;
import dev.hermit.crab.sync.CrabRelease;
import dev.hermit.crab.sync.VersionLeaseResult;

/**
 * 受控模式（Managed Mode）客户端租约与最低版本门禁状态机：
 * <ul>
 *   <li>低频检查 {@code GET /agent/version}（健康态每 {@code min(2h, max(15m, grace/4))} 一次，默认 8 小时宽限下每 2 小时一次）；</li>
 *   <li>使用 Reef Ed25519 公钥验签 {@link CrabLease}，绑定本机 {@code instanceId}，并持久化单调时钟高水位防离线回拨；</li>
 *   <li>支持 5 种锁定原因：{@code UNACTIVATED}、{@code TOKEN_REVOKED}、{@code CLOCK_TAMPERED}、{@code VERSION_TOO_LOW}、{@code LEASE_EXPIRED}；</li>
 *   <li>非受控模式（单元测试、{@code hermit-it} 或显式关闭受控构建）不锁定功能，但仍低频拉取版本信息供概览页展示推荐升级。</li>
 * </ul>
 */
public final class ClientLeaseGuard {

    private static final Logger LOG = Logger.getLogger(ClientLeaseGuard.class.getName());

    public static final Duration CLOCK_SKEW_TOLERANCE = Duration.ofMinutes(5);
    static final Duration HEALTHY_MAX_INTERVAL = Duration.ofHours(2);
    static final Duration HEALTHY_MIN_INTERVAL = Duration.ofMinutes(15);
    static final Duration REVOKED_INTERVAL = Duration.ofHours(1);
    static final Duration DISCONNECTED_POLL_INTERVAL = Duration.ofMinutes(15);
    private static final Duration[] DEGRADED_BACKOFF = {
            Duration.ofMinutes(5),
            Duration.ofMinutes(10),
            Duration.ofMinutes(15)
    };

    public enum LockReason {
        UNACTIVATED,
        TOKEN_REVOKED,
        LEASE_EXPIRED,
        VERSION_TOO_LOW,
        CLOCK_TAMPERED
    }

    /** 当前活跃 Reef 连接的只读视图，由 {@link CrabRuntime} 提供。 */
    public record ActiveReef(
            String reefUrl,
            String publicKeyFp,
            PublicKey publicKey,
            Supplier<VersionLeaseResult> fetcher
    ) {
    }

    public record Status(
            boolean managed,
            boolean locked,
            LockReason reason,
            String message,
            String currentVersion,
            String minRequiredVersion,
            String latestVersion,
            boolean updateAvailable,
            String downloadUrl,
            String reefUrl,
            int offlineGraceHours,
            boolean reefConnected,
            boolean offlineWarning,
            Instant leaseExpiresAt,
            Long graceRemainingSeconds,
            Instant lastVerifiedAt,
            Instant lastCheckAt,
            String lastCheckError,
            Instant nextCheckAt
    ) {
    }

    private final boolean managed;
    private final String instanceId;
    private final ClientLeaseStore store;
    private final Clock clock;
    private final Supplier<ActiveReef> activeReefSupplier;
    private final Runnable onLocked;
    private final Object stateLock = new Object();
    private final Object checkLock = new Object();

    private StoredLease stored;
    private CrabRelease latestRelease;
    private int consecutiveFailures;
    private Instant lastCheckAt;
    private String lastCheckError;
    private Instant nextCheckAt;
    private boolean lastKnownLocked;
    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> scheduledTask;
    private boolean closed;

    public ClientLeaseGuard(
            boolean managed,
            String instanceId,
            ClientLeaseStore store,
            Clock clock,
            Supplier<ActiveReef> activeReefSupplier,
            Runnable onLocked
    ) {
        this.managed = managed;
        this.instanceId = Objects.requireNonNull(instanceId, "instanceId").trim().toLowerCase(Locale.ROOT);
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.activeReefSupplier = Objects.requireNonNull(activeReefSupplier, "activeReefSupplier");
        this.onLocked = onLocked == null ? () -> {} : onLocked;
        this.stored = store.read().orElse(null);
        if (this.stored != null && (this.stored.latestCrabVersion() != null || this.stored.downloadUrl() != null)) {
            this.latestRelease = new CrabRelease(
                    this.stored.latestCrabVersion(),
                    resolveDownloadUrl(this.stored.downloadUrl(), this.stored.reefUrl()));
        }
        this.lastKnownLocked = evaluateLocked(clock.instant()).locked();
    }

    public boolean managed() {
        return managed;
    }

    public Status status() {
        synchronized (stateLock) {
            return evaluateLocked(clock.instant());
        }
    }

    public void requireUnlocked() {
        Status current;
        boolean newlyLocked;
        synchronized (stateLock) {
            current = evaluateLocked(clock.instant());
            newlyLocked = current.locked() && !lastKnownLocked;
            lastKnownLocked = current.locked();
        }
        if (newlyLocked) {
            fireOnLocked();
        }
        if (current.locked()) {
            throw new ClientLockedException(current.reason(), current.message(), current.downloadUrl());
        }
    }

    public Optional<CrabRelease> cachedRelease() {
        synchronized (stateLock) {
            return Optional.ofNullable(latestRelease);
        }
    }

    public String storedReefUrl() {
        synchronized (stateLock) {
            return stored == null ? null : stored.reefUrl();
        }
    }

    public void start(ScheduledExecutorService executor) {
        Objects.requireNonNull(executor, "executor");
        synchronized (stateLock) {
            if (closed) {
                return;
            }
            this.scheduler = executor;
            scheduleLocked(Duration.ZERO);
        }
    }

    public void stop() {
        synchronized (stateLock) {
            if (scheduledTask != null) {
                scheduledTask.cancel(false);
                scheduledTask = null;
            }
            scheduler = null;
            nextCheckAt = null;
        }
    }

    public void close() {
        synchronized (stateLock) {
            closed = true;
            if (scheduledTask != null) {
                scheduledTask.cancel(false);
                scheduledTask = null;
            }
            scheduler = null;
            nextCheckAt = null;
        }
    }

    /** Reef 连接状态变更（断开、导入、切换档案）后刷新告警与调度计划。 */
    public void onReefConnectionChanged() {
        boolean newlyLocked;
        synchronized (stateLock) {
            if (activeReefSupplier.get() == null) {
                // 断开 Reef 时保留已有租约，但不再展示旧连接的无依据推荐版本（若已无租约）
                if (stored == null) {
                    latestRelease = null;
                }
            }
            Status current = evaluateLocked(clock.instant());
            newlyLocked = current.locked() && !lastKnownLocked;
            lastKnownLocked = current.locked();
            if (scheduler != null && !closed) {
                scheduleLocked(nextIntervalLocked(current));
            }
        }
        if (newlyLocked) {
            fireOnLocked();
        }
    }

    /** 每分钟例行心跳：向前推进单调时钟高水位，并在租约刚到期时触发锁定清理（如终止在途录屏）。 */
    public void onLocalClockTick() {
        boolean newlyLocked;
        boolean advanceDb = false;
        Instant now = clock.instant();
        synchronized (stateLock) {
            if (closed) {
                return;
            }
            if (stored != null && !isClockTampered(stored, now) && now.isAfter(stored.maxSeenLocalAt())) {
                stored = new StoredLease(
                        stored.reefKeyFp(),
                        stored.reefUrl(),
                        stored.minCrabVersion(),
                        stored.latestCrabVersion(),
                        stored.downloadUrl(),
                        stored.offlineGraceHours(),
                        stored.issuedAt(),
                        stored.expiresAt(),
                        now,
                        stored.revokedAt(),
                        stored.verifiedAt(),
                        now);
                advanceDb = true;
            }
            Status current = evaluateLocked(now);
            newlyLocked = current.locked() && !lastKnownLocked;
            lastKnownLocked = current.locked();
        }
        if (advanceDb) {
            try {
                store.advanceMaxSeenLocalAt(now, now);
            } catch (RuntimeException ex) {
                LOG.warning("advance client_lease high-water mark failed: " + ex.getClass().getName());
            }
        }
        if (newlyLocked) {
            fireOnLocked();
        }
    }

    /**
     * 若本进程尚未检查过租约则立刻同步检查一次；已检查过则直接返回当前状态（避免启动同步与定时任务重复打 {@code /agent/version}）。
     */
    public Status checkIfNeverChecked() {
        synchronized (checkLock) {
            synchronized (stateLock) {
                if (lastCheckAt != null) {
                    return evaluateLocked(clock.instant());
                }
            }
            return checkNow();
        }
    }

    /**
     * 立即向当前活跃 Reef 请求 {@code GET /agent/version} 验证并续期租约。
     * 网络 I/O 不持有 {@code stateLock}，不会阻塞只读状态查询或门禁判定。
     */
    public Status checkNow() {
        synchronized (checkLock) {
            ActiveReef active = activeReefSupplier.get();
            if (active == null) {
                boolean newlyLocked;
                Status result;
                synchronized (stateLock) {
                    Instant now = clock.instant();
                    lastCheckAt = now;
                    lastCheckError = "尚未连接 Reef 服务。";
                    result = evaluateLocked(now);
                    newlyLocked = result.locked() && !lastKnownLocked;
                    lastKnownLocked = result.locked();
                    if (scheduler != null && !closed) {
                        scheduleLocked(nextIntervalLocked(result));
                    }
                }
                if (newlyLocked) {
                    fireOnLocked();
                }
                return result;
            }

            VersionLeaseResult fetched;
            try {
                fetched = active.fetcher().get();
            } catch (RuntimeException ex) {
                fetched = new VersionLeaseResult.TransportError(ex.getClass().getSimpleName());
            }

            Instant now = clock.instant();
            boolean newlyLocked;
            Status result;
            synchronized (stateLock) {
                applyFetchLocked(active, fetched, now);
                result = evaluateLocked(now);
                newlyLocked = result.locked() && !lastKnownLocked;
                lastKnownLocked = result.locked();
                if (scheduler != null && !closed) {
                    scheduleLocked(nextIntervalLocked(result));
                }
            }
            if (newlyLocked) {
                fireOnLocked();
            }
            return result;
        }
    }

    public Map<String, Object> statusView() {
        Status s = status();
        LinkedHashMap<String, Object> map = new LinkedHashMap<>();
        map.put("managed", s.managed());
        map.put("locked", s.locked());
        map.put("reason", s.reason() == null ? null : s.reason().name());
        map.put("message", s.message());
        map.put("currentVersion", s.currentVersion());
        map.put("minRequiredVersion", s.minRequiredVersion());
        map.put("latestVersion", s.latestVersion());
        map.put("updateAvailable", s.updateAvailable());
        map.put("downloadUrl", s.downloadUrl());
        map.put("reefUrl", s.reefUrl());
        map.put("offlineGraceHours", s.offlineGraceHours());
        map.put("reefConnected", s.reefConnected());
        map.put("offlineWarning", s.offlineWarning());
        map.put("leaseExpiresAt", s.leaseExpiresAt() == null ? null : s.leaseExpiresAt().toString());
        map.put("graceRemainingSeconds", s.graceRemainingSeconds());
        map.put("lastVerifiedAt", s.lastVerifiedAt() == null ? null : s.lastVerifiedAt().toString());
        map.put("lastCheckAt", s.lastCheckAt() == null ? null : s.lastCheckAt().toString());
        map.put("lastCheckError", s.lastCheckError());
        map.put("nextCheckAt", s.nextCheckAt() == null ? null : s.nextCheckAt().toString());
        return map;
    }

    private void applyFetchLocked(ActiveReef active, VersionLeaseResult fetched, Instant now) {
        lastCheckAt = now;
        if (fetched instanceof VersionLeaseResult.Signed signed) {
            String verifyError = verifySignedLease(active, signed);
            if (verifyError != null) {
                consecutiveFailures++;
                lastCheckError = verifyError;
                LOG.warning("rejected Reef client lease: " + verifyError);
                return;
            }
            CrabLease lease = signed.lease();
            String safeDownload = sanitizeHttpUrl(signed.downloadUrl());
            Duration leaseDuration = Duration.between(lease.issuedAt(), lease.expiresAt());
            if (leaseDuration.isNegative()) {
                leaseDuration = Duration.ZERO;
            }
            Instant localExpiresAt = now.plus(leaseDuration);
            StoredLease next = new StoredLease(
                    active.publicKeyFp(),
                    sanitizeHttpUrl(active.reefUrl()),
                    lease.minCrabVersion(),
                    lease.latestCrabVersion(),
                    safeDownload,
                    lease.offlineGraceHours(),
                    lease.issuedAt(),
                    localExpiresAt,
                    now,
                    null,
                    now,
                    now);
            store.save(next);
            stored = next;
            consecutiveFailures = 0;
            lastCheckError = null;
            updateLatestReleaseLocked(lease.latestCrabVersion(), safeDownload, active.reefUrl());
            return;
        }

        if (fetched instanceof VersionLeaseResult.LegacyUnsigned legacy) {
            String safeDownload = sanitizeHttpUrl(legacy.downloadUrl());
            updateLatestReleaseLocked(legacy.latestVersion(), safeDownload, active.reefUrl());
            if (managed) {
                // 受控模式下绝不用无签名响应激活或续期，也绝不清除既有锁定态。
                consecutiveFailures++;
                lastCheckError = "当前 Reef 未返回有效签名的客户端租约，请升级 Reef 服务端或检查连接。";
            } else {
                consecutiveFailures = 0;
                lastCheckError = null;
            }
            return;
        }

        if (fetched instanceof VersionLeaseResult.Unauthorized unauth) {
            consecutiveFailures = 0;
            lastCheckError = "Reef 拒绝了当前客户端令牌（HTTP " + unauth.httpStatus() + "）。";
            if (managed) {
                Instant highWater = stored == null
                        ? now
                        : (now.isAfter(stored.maxSeenLocalAt()) ? now : stored.maxSeenLocalAt());
                StoredLease revoked = new StoredLease(
                        stored != null && stored.reefKeyFp() != null ? stored.reefKeyFp() : active.publicKeyFp(),
                        stored != null && stored.reefUrl() != null ? stored.reefUrl() : sanitizeHttpUrl(active.reefUrl()),
                        stored == null ? null : stored.minCrabVersion(),
                        stored == null ? null : stored.latestCrabVersion(),
                        stored == null ? null : stored.downloadUrl(),
                        stored == null ? CrabLease.DEFAULT_OFFLINE_GRACE_HOURS : stored.offlineGraceHours(),
                        stored == null ? null : stored.issuedAt(),
                        stored == null ? null : stored.expiresAt(),
                        highWater,
                        now,
                        stored == null ? null : stored.verifiedAt(),
                        now);
                store.save(revoked);
                stored = revoked;
            }
            return;
        }

        if (fetched instanceof VersionLeaseResult.HttpFailure failure) {
            consecutiveFailures++;
            lastCheckError = "Reef 返回了 HTTP " + failure.httpStatus() + "。";
            return;
        }

        if (fetched instanceof VersionLeaseResult.TransportError err) {
            consecutiveFailures++;
            lastCheckError = "无法连接 Reef 检查客户端租约。";
            if (err.detail() != null && !err.detail().isBlank()) {
                LOG.fine("client lease check failed: " + err.detail());
            }
        }
    }

    private String verifySignedLease(ActiveReef active, VersionLeaseResult.Signed signed) {
        if (active.publicKey() == null) {
            return "缺少 Reef 签名公钥，无法验证租约签名。";
        }
        CrabLease lease = signed.lease();
        if (lease == null || signed.leaseSignature() == null || signed.leaseSignature().isBlank()) {
            return "Reef 返回的租约内容不完整。";
        }
        if (!instanceId.equals(lease.instanceId())) {
            return "Reef 返回的租约实例号与本机不匹配。";
        }
        if (!lease.verifyBase64(signed.leaseSignature(), active.publicKey())) {
            return "Reef 返回的租约签名校验失败。";
        }
        // 防重放：租约必须签着这次请求发出的一次性随机数，旧响应原样送回来对不上
        if (signed.requestNonce() == null || !signed.requestNonce().equals(lease.nonce())) {
            return "Reef 返回的租约不是对本次请求签发的（随机数不匹配），已拒绝。请确认 Reef 已升级到支持租约随机数的版本。";
        }
        // 同公钥防重放：拒绝签发时间早于已接受租约的旧响应
        if (stored != null
                && active.publicKeyFp() != null
                && active.publicKeyFp().equals(stored.reefKeyFp())
                && stored.issuedAt() != null
                && lease.issuedAt().isBefore(stored.issuedAt())) {
            return "Reef 返回了早于当前记录的旧租约，已拒绝。";
        }
        return null;
    }

    private void updateLatestReleaseLocked(String latestVersion, String configuredDownloadUrl, String activeReefUrl) {
        String effectiveDownload = resolveDownloadUrl(configuredDownloadUrl, activeReefUrl);
        if (latestVersion == null && effectiveDownload == null) {
            latestRelease = null;
        } else {
            latestRelease = new CrabRelease(latestVersion, effectiveDownload);
        }
    }

    private Status evaluateLocked(Instant now) {
        ActiveReef active = activeReefSupplier.get();
        boolean reefConnected = active != null;
        String effectiveReefUrl = active != null && active.reefUrl() != null
                ? sanitizeHttpUrl(active.reefUrl())
                : (stored == null ? null : sanitizeHttpUrl(stored.reefUrl()));
        String minRequired = stored == null ? null : stored.minCrabVersion();
        String latest = latestRelease != null
                ? latestRelease.latestVersion()
                : (stored == null ? null : stored.latestCrabVersion());
        String rawDownload = latestRelease != null
                ? latestRelease.downloadUrl()
                : (stored == null ? null : stored.downloadUrl());
        String downloadUrl = resolveDownloadUrl(rawDownload, effectiveReefUrl);
        int graceHours = stored == null ? CrabLease.DEFAULT_OFFLINE_GRACE_HOURS : stored.offlineGraceHours();
        Instant expiresAt = stored == null ? null : stored.expiresAt();
        Instant verifiedAt = stored == null ? null : stored.verifiedAt();
        Long remainingSeconds = expiresAt == null
                ? null
                : Math.max(0L, Duration.between(now, expiresAt).getSeconds());
        boolean updateAvailable = isNewerVersion(latest);

        if (!managed) {
            return new Status(
                    false,
                    false,
                    null,
                    null,
                    CrabVersion.CURRENT.toString(),
                    minRequired,
                    latest,
                    updateAvailable,
                    downloadUrl,
                    effectiveReefUrl,
                    graceHours,
                    reefConnected,
                    false,
                    expiresAt,
                    remainingSeconds,
                    verifiedAt,
                    lastCheckAt,
                    lastCheckError,
                    nextCheckAt);
        }

        LockReason reason = null;
        String message = null;
        if (stored != null && stored.revokedAt() != null) {
            reason = LockReason.TOKEN_REVOKED;
            message = "当前 Reef 客户端令牌已被拒绝或失效，本机功能已停用。请重新从 Reef 下载初始化文件并在 Crab 控制台「系统设置 → 连接 Reef」导入以恢复使用。";
        } else if (stored == null || stored.verifiedAt() == null) {
            reason = LockReason.UNACTIVATED;
            message = "当前 Crab 处于受控模式，尚未连接 Reef 激活，业务调用与本地开发功能已停用。请打开 Crab 控制台「系统设置 → 连接 Reef」导入初始化文件激活。";
        } else if (isClockTampered(stored, now)) {
            reason = LockReason.CLOCK_TAMPERED;
            message = "检测到本机系统时间异常回退，客户端已锁定。请校准系统时间后在 Crab 控制台点击「重新检查」以恢复使用。";
        } else if (isVersionTooLow(minRequired)) {
            reason = LockReason.VERSION_TOO_LOW;
            String linkPart = downloadUrl != null
                    ? "请前往 " + downloadUrl + " 下载新版 Crab 替换并重启。"
                    : "请前往 Reef 管理页下载新版 Crab 替换并重启。";
            message = "当前 Crab 版本（" + CrabVersion.CURRENT + "）低于 Reef 最低要求版本（" + minRequired
                    + "），本机功能已停用。" + linkPart;
        } else if (expiresAt == null || !now.isBefore(expiresAt)) {
            reason = LockReason.LEASE_EXPIRED;
            message = "已超过 " + graceHours + " 小时未成功连接 Reef 续期客户端租约，本机功能已停用。"
                    + "请检查网络或 Reef 连接状态，在 Crab 控制台点击「重新检查」以恢复使用。";
        }

        boolean locked = reason != null;
        boolean offlineWarning = !locked && (!reefConnected || consecutiveFailures > 0);
        if (offlineWarning) {
            String remainText = formatRemaining(remainingSeconds);
            message = reefConnected
                    ? "暂时无法连接 Reef 续期租约，当前处于离线宽限期（剩余约 " + remainText + "），到期后本机功能将自动停用。"
                    : "当前已断开 Reef 连接，处于离线宽限期（剩余约 " + remainText + "），到期后本机功能将自动停用。";
        }

        return new Status(
                true,
                locked,
                reason,
                message,
                CrabVersion.CURRENT.toString(),
                minRequired,
                latest,
                !locked && updateAvailable,
                downloadUrl,
                effectiveReefUrl,
                graceHours,
                reefConnected,
                offlineWarning,
                expiresAt,
                remainingSeconds,
                verifiedAt,
                lastCheckAt,
                lastCheckError,
                nextCheckAt);
    }

    private void scheduleLocked(Duration delay) {
        if (scheduler == null || closed) {
            return;
        }
        if (scheduledTask != null) {
            scheduledTask.cancel(false);
        }
        long millis = Math.max(0L, delay.toMillis());
        nextCheckAt = clock.instant().plusMillis(millis);
        scheduledTask = scheduler.schedule(this::runScheduledCheck, millis, TimeUnit.MILLISECONDS);
    }

    private void runScheduledCheck() {
        try {
            checkNow();
        } catch (RuntimeException ex) {
            LOG.warning("scheduled client lease check failed: " + ex.getClass().getName());
            synchronized (stateLock) {
                if (scheduler != null && !closed) {
                    scheduleLocked(Duration.ofMinutes(15));
                }
            }
        }
    }

    private Duration nextIntervalLocked(Status current) {
        if (!current.reefConnected()) {
            return DISCONNECTED_POLL_INTERVAL;
        }
        if (current.reason() == LockReason.TOKEN_REVOKED) {
            return REVOKED_INTERVAL;
        }
        if (consecutiveFailures > 0) {
            int idx = Math.min(consecutiveFailures - 1, DEGRADED_BACKOFF.length - 1);
            return DEGRADED_BACKOFF[idx];
        }
        if (current.locked()) {
            return DEGRADED_BACKOFF[DEGRADED_BACKOFF.length - 1];
        }
        int graceHours = Math.max(CrabLease.MIN_OFFLINE_GRACE_HOURS, current.offlineGraceHours());
        long quarterMinutes = Math.max(HEALTHY_MIN_INTERVAL.toMinutes(), (graceHours * 60L) / 4L);
        Duration healthy = Duration.ofMinutes(Math.min(HEALTHY_MAX_INTERVAL.toMinutes(), quarterMinutes));
        if (current.graceRemainingSeconds() != null
                && current.graceRemainingSeconds() <= (graceHours * 3600L) / 2L) {
            return healthy.compareTo(DEGRADED_BACKOFF[DEGRADED_BACKOFF.length - 1]) <= 0
                    ? healthy
                    : DEGRADED_BACKOFF[DEGRADED_BACKOFF.length - 1];
        }
        return healthy;
    }

    private void fireOnLocked() {
        try {
            onLocked.run();
        } catch (RuntimeException ex) {
            LOG.warning("onLocked handler failed: " + ex.getClass().getName());
        }
    }

    private static boolean isClockTampered(StoredLease stored, Instant now) {
        return now.isBefore(stored.maxSeenLocalAt().minus(CLOCK_SKEW_TOLERANCE));
    }

    public static boolean isVersionTooLow(String minRequiredVersion) {
        if (minRequiredVersion == null || minRequiredVersion.isBlank()) {
            return false;
        }
        try {
            return CrabVersion.CURRENT.compareTo(SemVer.parse(minRequiredVersion.trim())) < 0;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public static boolean isNewerVersion(String latestVersion) {
        if (latestVersion == null || latestVersion.isBlank()) {
            return false;
        }
        try {
            return SemVer.parse(latestVersion.trim()).compareTo(CrabVersion.CURRENT) > 0;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public static String resolveDownloadUrl(String configuredDownloadUrl, String reefUrl) {
        String direct = sanitizeHttpUrl(configuredDownloadUrl);
        if (direct != null) {
            return direct;
        }
        String base = sanitizeHttpUrl(reefUrl);
        if (base == null) {
            return null;
        }
        String trimmed = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        return trimmed + "/crab";
    }

    public static String sanitizeHttpUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return null;
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                return null;
            }
            return trimmed;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String formatRemaining(Long remainingSeconds) {
        if (remainingSeconds == null || remainingSeconds <= 0) {
            return "不足 1 分钟";
        }
        long minutes = (remainingSeconds + 59) / 60;
        long hours = minutes / 60;
        long remMinutes = minutes % 60;
        if (hours > 0 && remMinutes > 0) {
            return hours + " 小时 " + remMinutes + " 分钟";
        }
        if (hours > 0) {
            return hours + " 小时";
        }
        return minutes + " 分钟";
    }
}
