package dev.hermit.reef.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * {@code hermit.reef.latest-crab-version}）：未写入记录时回退到启动配置；管理员在页面保存空白值会写入空串，显式关闭该项展示或提示。
 * 保存时只写改过的那一项，没改的继续跟随启动配置。
 */
@Service
public class SiteSettingsService {

    static final String KEY_AUTHOR = "author";
    static final String KEY_LATEST_CRAB_VERSION = "latest_crab_version";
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

    public SiteSettingsResponse currentSettings() {
        return new SiteSettingsResponse(currentAuthor(), currentLatestCrabVersion());
    }

    @Transactional
    public SiteSettingsResponse updateSettings(SiteSettingsRequest request, String actor) {
        if (request == null) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, "输入无效");
        }
        String normalizedAuthor = normalizeAuthor(request.author());
        String normalizedVersion = normalizeLatestCrabVersion(request.latestCrabVersion());

        Timestamp now = Timestamp.from(clock.instant());
        // 两项各存各的：提交的值和现在生效的值一样就不写库，没改的那一项继续跟随启动配置。
        if (!normalizedAuthor.equals(orEmpty(currentAuthor()))) {
            upsert(KEY_AUTHOR, normalizedAuthor, actor, now);
        }
        if (!normalizedVersion.equals(orEmpty(currentLatestCrabVersion()))) {
            upsert(KEY_LATEST_CRAB_VERSION, normalizedVersion, actor, now);
        }

        String effectiveAuthor = normalizedAuthor.isEmpty() ? null : normalizedAuthor;
        String effectiveVersion = normalizedVersion.isEmpty() ? null : normalizedVersion;
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("author", effectiveAuthor);
        detail.put("latestCrabVersion", effectiveVersion);
        audit.record(actor, AuditAction.SITE_SETTINGS_UPDATED, null, null, writeJson(detail));
        return new SiteSettingsResponse(effectiveAuthor, effectiveVersion);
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

    private static String normalizeLatestCrabVersion(String rawVersion) {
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
