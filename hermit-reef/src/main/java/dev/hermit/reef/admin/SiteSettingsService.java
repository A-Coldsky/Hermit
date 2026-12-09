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
