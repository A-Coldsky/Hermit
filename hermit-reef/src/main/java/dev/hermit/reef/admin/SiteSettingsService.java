package dev.hermit.reef.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.hermit.common.pkg.CrabLease;
import dev.hermit.common.version.SemVer;
import dev.hermit.reef.audit.AuditAction;
import dev.hermit.reef.audit.AuditService;
import dev.hermit.reef.config.ReefProperties;
import dev.hermit.reef.web.ApiException;
import dev.hermit.reef.web.ReefErrorCode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reef 站点与升级提示设置。数据库记录优先于启动配置（{@code hermit.reef.author}、
 * {@code hermit.reef.latest-crab-version}、{@code hermit.reef.min-crab-version}、
 * {@code hermit.reef.offline-grace-hours}）：未写入记录时回退到启动配置；管理员在页面保存空白值会写入空串，显式关闭该项展示或提示。
 * 保存时只写改过的那一项，没改的继续跟随启动配置。
 */
@Service
public class SiteSettingsService {

    static final String KEY_AUTHOR = "author";
    static final String KEY_LATEST_CRAB_VERSION = "latest_crab_version";
    static final String KEY_MIN_CRAB_VERSION = "min_crab_version";
    static final String KEY_OFFLINE_GRACE_HOURS = "offline_grace_hours";
    static final int MAX_VERSION_LENGTH = 64;
    static final int DEFAULT_IMPACT_ACTIVE_DAYS = 7;
    static final int MAX_IMPACT_ACTIVE_DAYS = 365;
    static final int MAX_AFFECTED_SAMPLES = 20;

    private final JdbcTemplate jdbc;
    private final ReefProperties properties;
    private final AuditService audit;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public SiteSettingsService(
            JdbcTemplate jdbc,
            ReefProperties properties,
            AuditService audit,
            ObjectMapper objectMapper,
            Clock clock) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public String currentAuthor() {
        return readOrFallback(KEY_AUTHOR, properties.authorOrNull());
    }

    public String currentLatestCrabVersion() {
        return readOrFallback(KEY_LATEST_CRAB_VERSION, properties.latestCrabVersionOrNull());
    }

    public String currentMinCrabVersion() {
        return readOrFallback(KEY_MIN_CRAB_VERSION, properties.minCrabVersionOrNull());
    }

    public int currentOfflineGraceHours() {
        String stored = readOrFallback(KEY_OFFLINE_GRACE_HOURS, null);
        if (stored != null) {
            try {
                int parsed = Integer.parseInt(stored);
                if (parsed >= CrabLease.MIN_OFFLINE_GRACE_HOURS && parsed <= CrabLease.MAX_OFFLINE_GRACE_HOURS) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // 回退启动配置
            }
        }
        return properties.getOfflineGraceHours();
    }

    public SiteSettingsResponse currentSettings() {
        return new SiteSettingsResponse(
                currentAuthor(),
                currentLatestCrabVersion(),
                currentMinCrabVersion(),
                currentOfflineGraceHours());
    }

    /**
     * 汇总所有已上报 Crab 客户端的版本分布，并按候选 {@code rawMinVersion} 预演会被门禁锁定的实例数与样本列表。
     */
    public CrabVersionImpactResponse previewMinVersionImpact(String rawMinVersion, Integer rawActiveDays) {
        int activeDays = validateActiveDays(rawActiveDays);
        String normalizedMin = normalizeCrabVersion(rawMinVersion);
        String candidate = normalizedMin.isEmpty() ? null : normalizedMin;
        SemVer candidateSemVer = candidate == null ? null : SemVer.parse(candidate);
        Instant cutoff = clock.instant().minus(Duration.ofDays(activeDays));

        List<InstanceRow> rows = jdbc.query(
                "SELECT u.username AS owner, c.instance_id, t.name AS token_name, c.last_seen_at, c.crab_version "
                        + "FROM hermit_crab_instances c "
                        + "JOIN hermit_admin_users u ON u.id = c.user_id "
                        + "LEFT JOIN hermit_agent_tokens t ON t.id = c.token_id "
                        + "ORDER BY c.last_seen_at DESC, c.instance_id",
                (rs, rowNum) -> new InstanceRow(
                        rs.getString("owner"),
                        rs.getString("instance_id"),
                        rs.getString("token_name"),
                        rs.getTimestamp("last_seen_at").toInstant(),
                        rs.getString("crab_version")));

        int totalInstances = rows.size();
        int activeInstances = 0;
        int affectedActiveCount = 0;
        int affectedTotalCount = 0;
        int unknownVersionActiveCount = 0;
        int unknownVersionTotalCount = 0;

        Map<String, BucketAcc> knownBuckets = new LinkedHashMap<>();
        BucketAcc unknownBucket = new BucketAcc(null, null, false, true);
        List<CrabVersionImpactResponse.AffectedInstance> activeBelowMin = new ArrayList<>();
        List<CrabVersionImpactResponse.AffectedInstance> inactiveBelowMin = new ArrayList<>();
        List<CrabVersionImpactResponse.AffectedInstance> activeUnknown = new ArrayList<>();
        List<CrabVersionImpactResponse.AffectedInstance> inactiveUnknown = new ArrayList<>();

        for (InstanceRow row : rows) {
            boolean active = !row.lastSeenAt().isBefore(cutoff);
            if (active) {
                activeInstances++;
            }
            String trimmedVersion = row.crabVersion() == null ? "" : row.crabVersion().trim();
            SemVer parsed = tryParseSemVer(trimmedVersion);
            if (parsed == null) {
                unknownVersionTotalCount++;
                unknownBucket.totalCount++;
                if (active) {
                    unknownVersionActiveCount++;
                    unknownBucket.activeCount++;
                }
                if (candidateSemVer != null) {
                    CrabVersionImpactResponse.AffectedInstance sample = new CrabVersionImpactResponse.AffectedInstance(
                            row.owner(),
                            row.instanceId(),
                            row.tokenName(),
                            trimmedVersion.isEmpty() ? null : trimmedVersion,
                            row.lastSeenAt(),
                            active,
                            "UNKNOWN_VERSION");
                    (active ? activeUnknown : inactiveUnknown).add(sample);
                }
                continue;
            }
            boolean belowMin = candidateSemVer != null && parsed.compareTo(candidateSemVer) < 0;
            BucketAcc acc = knownBuckets.computeIfAbsent(
                    trimmedVersion, k -> new BucketAcc(trimmedVersion, parsed, belowMin, false));
            acc.totalCount++;
            if (active) {
                acc.activeCount++;
            }
            if (belowMin) {
                affectedTotalCount++;
                if (active) {
                    affectedActiveCount++;
                }
                CrabVersionImpactResponse.AffectedInstance sample = new CrabVersionImpactResponse.AffectedInstance(
                        row.owner(),
                        row.instanceId(),
                        row.tokenName(),
                        trimmedVersion,
                        row.lastSeenAt(),
                        active,
                        "BELOW_MIN");
                (active ? activeBelowMin : inactiveBelowMin).add(sample);
            }
        }

        List<BucketAcc> sortedKnown = new ArrayList<>(knownBuckets.values());
        sortedKnown.sort(Comparator.comparing((BucketAcc b) -> b.semVer).reversed()
                .thenComparing(b -> b.version));
        List<CrabVersionImpactResponse.VersionBucket> distribution = new ArrayList<>();
        for (BucketAcc acc : sortedKnown) {
            distribution.add(acc.toView());
        }
        if (unknownBucket.totalCount > 0) {
            distribution.add(unknownBucket.toView());
        }

        List<CrabVersionImpactResponse.AffectedInstance> samples = new ArrayList<>();
        appendBounded(samples, activeBelowMin, MAX_AFFECTED_SAMPLES);
        appendBounded(samples, inactiveBelowMin, MAX_AFFECTED_SAMPLES);
        appendBounded(samples, activeUnknown, MAX_AFFECTED_SAMPLES);
        appendBounded(samples, inactiveUnknown, MAX_AFFECTED_SAMPLES);

        return new CrabVersionImpactResponse(
                candidate,
                activeDays,
                totalInstances,
                activeInstances,
                affectedActiveCount,
                affectedTotalCount,
                unknownVersionActiveCount,
                unknownVersionTotalCount,
                List.copyOf(distribution),
                List.copyOf(samples));
    }

    private static int validateActiveDays(Integer raw) {
        if (raw == null) {
            return DEFAULT_IMPACT_ACTIVE_DAYS;
        }
        if (raw < 1 || raw > MAX_IMPACT_ACTIVE_DAYS) {
            throw new ApiException(
                    400,
                    ReefErrorCode.INVALID_INPUT,
                    "活跃统计天数必须是 1 到 " + MAX_IMPACT_ACTIVE_DAYS + " 之间的整数");
        }
        return raw;
    }

    private static SemVer tryParseSemVer(String trimmed) {
        if (trimmed == null || trimmed.isEmpty() || trimmed.length() > MAX_VERSION_LENGTH) {
            return null;
        }
        try {
            return SemVer.parse(trimmed);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static <T> void appendBounded(List<T> target, List<T> source, int max) {
        for (T item : source) {
            if (target.size() >= max) {
                return;
            }
            target.add(item);
        }
    }

    private record InstanceRow(
            String owner,
            String instanceId,
            String tokenName,
            Instant lastSeenAt,
            String crabVersion) {
    }

    private static final class BucketAcc {
        final String version;
        final SemVer semVer;
        final boolean belowMin;
        final boolean unknown;
        int activeCount;
        int totalCount;

        BucketAcc(String version, SemVer semVer, boolean belowMin, boolean unknown) {
            this.version = version;
            this.semVer = semVer;
            this.belowMin = belowMin;
            this.unknown = unknown;
        }

        CrabVersionImpactResponse.VersionBucket toView() {
            return new CrabVersionImpactResponse.VersionBucket(version, activeCount, totalCount, belowMin, unknown);
        }
    }

    @Transactional
    public SiteSettingsResponse updateSettings(SiteSettingsRequest request, String actor) {
        return updateSettings(request, true, request != null && request.offlineGraceHours() != null, actor);
    }

    @Transactional
    public SiteSettingsResponse updateSettings(
            SiteSettingsRequest request,
            boolean minCrabVersionPresent,
            boolean offlineGraceHoursPresent,
            String actor) {
        if (request == null) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, "输入无效");
        }
        String normalizedAuthor = normalizeAuthor(request.author());
        String normalizedLatest = normalizeCrabVersion(request.latestCrabVersion());
        String currentMin = currentMinCrabVersion();
        String normalizedMin = minCrabVersionPresent
                ? normalizeCrabVersion(request.minCrabVersion())
                : orEmpty(currentMin);
        int currentGrace = currentOfflineGraceHours();
        int effectiveGrace;
        boolean resetGraceToConfigDefault = false;
        if (!offlineGraceHoursPresent) {
            effectiveGrace = currentGrace;
        } else if (request.offlineGraceHours() == null) {
            resetGraceToConfigDefault = true;
            effectiveGrace = properties.getOfflineGraceHours();
        } else {
            effectiveGrace = validateOfflineGraceHours(request.offlineGraceHours());
        }

        if (!normalizedMin.isEmpty() && !normalizedLatest.isEmpty()
                && SemVer.parse(normalizedMin).compareTo(SemVer.parse(normalizedLatest)) > 0) {
            throw new ApiException(
                    400,
                    ReefErrorCode.INVALID_INPUT,
                    "最低要求 Crab 版本不能高于推荐版本");
        }

        Timestamp now = Timestamp.from(clock.instant());
        // 各项各存各的：提交的值和现在生效的值一样就不写库，没改的那一项继续跟随启动配置。
        if (!normalizedAuthor.equals(orEmpty(currentAuthor()))) {
            upsert(KEY_AUTHOR, normalizedAuthor, actor, now);
        }
        if (!normalizedLatest.equals(orEmpty(currentLatestCrabVersion()))) {
            upsert(KEY_LATEST_CRAB_VERSION, normalizedLatest, actor, now);
        }
        if (minCrabVersionPresent && !normalizedMin.equals(orEmpty(currentMin))) {
            upsert(KEY_MIN_CRAB_VERSION, normalizedMin, actor, now);
        }
        if (resetGraceToConfigDefault) {
            jdbc.update("DELETE FROM hermit_site_settings WHERE setting_key = ?", KEY_OFFLINE_GRACE_HOURS);
        } else if (offlineGraceHoursPresent && effectiveGrace != currentGrace) {
            upsert(KEY_OFFLINE_GRACE_HOURS, Integer.toString(effectiveGrace), actor, now);
        }

        String effectiveAuthor = normalizedAuthor.isEmpty() ? null : normalizedAuthor;
        String effectiveLatest = normalizedLatest.isEmpty() ? null : normalizedLatest;
        String effectiveMin = normalizedMin.isEmpty() ? null : normalizedMin;
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("author", effectiveAuthor);
        detail.put("latestCrabVersion", effectiveLatest);
        detail.put("minCrabVersion", effectiveMin);
        detail.put("offlineGraceHours", effectiveGrace);
        audit.record(actor, AuditAction.SITE_SETTINGS_UPDATED, null, null, writeJson(detail));
        return new SiteSettingsResponse(effectiveAuthor, effectiveLatest, effectiveMin, effectiveGrace);
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private String readOrFallback(String key, String fallback) {
        List<String> rows = jdbc.query(
                "SELECT setting_value FROM hermit_site_settings WHERE setting_key = ?",
                (rs, rowNum) -> rs.getString("setting_value"),
                key);
        if (!rows.isEmpty()) {
            String stored = rows.get(0);
            if (stored == null || stored.isBlank()) {
                return null;
            }
            return stored.trim();
        }
        return fallback;
    }

    private static String normalizeAuthor(String rawAuthor) {
        if (rawAuthor == null || rawAuthor.isBlank()) {
            return "";
        }
        String trimmed = rawAuthor.trim();
        if (trimmed.length() > ReefProperties.MAX_AUTHOR_LENGTH || ReefProperties.containsControlChar(trimmed)) {
            throw new ApiException(
                    400,
                    ReefErrorCode.INVALID_INPUT,
                    "作者署名最多 " + ReefProperties.MAX_AUTHOR_LENGTH + " 个字符，且不能包含控制字符");
        }
        return trimmed;
    }

    private static String normalizeCrabVersion(String rawVersion) {
        if (rawVersion == null || rawVersion.isBlank()) {
            return "";
        }
        String trimmed = rawVersion.trim();
        if (trimmed.length() > MAX_VERSION_LENGTH || ReefProperties.containsControlChar(trimmed)) {
            throw invalidVersion();
        }
        try {
            SemVer.parse(trimmed);
        } catch (IllegalArgumentException ex) {
            throw invalidVersion();
        }
        return trimmed;
    }

    private static int validateOfflineGraceHours(int hours) {
        if (hours < CrabLease.MIN_OFFLINE_GRACE_HOURS || hours > CrabLease.MAX_OFFLINE_GRACE_HOURS) {
            throw new ApiException(
                    400,
                    ReefErrorCode.INVALID_INPUT,
                    "离线宽限时间必须是 " + CrabLease.MIN_OFFLINE_GRACE_HOURS
                            + " 到 " + CrabLease.MAX_OFFLINE_GRACE_HOURS + " 之间的整数（小时）");
        }
        return hours;
    }

    private static ApiException invalidVersion() {
        return new ApiException(
                400,
                ReefErrorCode.INVALID_INPUT,
                "客户端版本号必须是合法的语义化版本（如 1.15.0 或 1.15.0-alpha.1）");
    }

    private void upsert(String key, String value, String actor, Timestamp now) {
        int updated = jdbc.update(
                "UPDATE hermit_site_settings SET setting_value = ?, updated_by = ?, updated_at = ? WHERE setting_key = ?",
                value,
                actor,
                now,
                key);
        if (updated == 0) {
            try {
                jdbc.update(
                        "INSERT INTO hermit_site_settings (setting_key, setting_value, updated_by, updated_at) "
                                + "VALUES (?, ?, ?, ?)",
                        key,
                        value,
                        actor,
                        now);
            } catch (DuplicateKeyException race) {
                jdbc.update(
                        "UPDATE hermit_site_settings SET setting_value = ?, updated_by = ?, updated_at = ? "
                                + "WHERE setting_key = ?",
                        value,
                        actor,
                        now,
                        key);
            }
        }
    }

    private String writeJson(Map<String, Object> detail) {
        try {
            return objectMapper.writeValueAsString(detail);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("failed to serialize site settings audit detail", ex);
        }
    }
}
