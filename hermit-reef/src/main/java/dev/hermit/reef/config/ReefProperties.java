package dev.hermit.reef.config;

import dev.hermit.common.pkg.CrabLease;
import dev.hermit.common.version.SemVer;
import jakarta.annotation.PostConstruct;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.scheduling.support.CronExpression;

@ConfigurationProperties(prefix = "hermit.reef")
public class ReefProperties {

    static final String BLANK_DATA_DIR_MESSAGE = "hermit.reef.data-dir must not be blank";
    public static final int MAX_AUTHOR_LENGTH = 64;
    public static final int MAX_RETENTION_DAYS = 3650;

    private String dataDir = "./reef-data";
    private String agentToken = "";
    private Duration jwtTtl = Duration.ofHours(8);
    private String latestCrabVersion = "";
    private String minCrabVersion = "";
    private int offlineGraceHours = CrabLease.DEFAULT_OFFLINE_GRACE_HOURS;
    private String crabDownloadUrl = "";
    private String crabJarFile = "";
    private String author = "";
    private int reportRetentionDays = 90;
    private int hourlyCountRetentionDays = 365;
    private int auditRetentionDays = 365;
    private int alertRetentionDays = 180;
    private int issueReportRetentionDays = 180;
    private String retentionCron = "0 0 3 * * *";

    @PostConstruct
    void validate() {
        if (dataDir == null || dataDir.isBlank()) {
            throw new IllegalStateException(BLANK_DATA_DIR_MESSAGE);
        }
        if (jwtTtl == null || jwtTtl.isZero() || jwtTtl.isNegative()) {
            throw new IllegalStateException("hermit.reef.jwt-ttl must be positive");
        }
        if (reportRetentionDays < 1 || reportRetentionDays > MAX_RETENTION_DAYS) {
            throw new IllegalStateException(
                    "hermit.reef.report-retention-days must be between 1 and " + MAX_RETENTION_DAYS);
        }
        validateOptionalRetentionDays("hermit.reef.hourly-count-retention-days", hourlyCountRetentionDays);
        validateOptionalRetentionDays("hermit.reef.audit-retention-days", auditRetentionDays);
        validateOptionalRetentionDays("hermit.reef.alert-retention-days", alertRetentionDays);
        validateOptionalRetentionDays("hermit.reef.issue-report-retention-days", issueReportRetentionDays);
        if (retentionCron == null || retentionCron.isBlank() || !CronExpression.isValidExpression(retentionCron)) {
            throw new IllegalStateException("hermit.reef.retention-cron must be a valid cron expression");
        }
        SemVer parsedLatest = null;
        if (latestCrabVersion != null && !latestCrabVersion.isBlank()) {
            try {
                parsedLatest = SemVer.parse(latestCrabVersion);
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException("hermit.reef.latest-crab-version must be a semver");
            }
        }
        SemVer parsedMin = null;
        if (minCrabVersion != null && !minCrabVersion.isBlank()) {
            try {
                parsedMin = SemVer.parse(minCrabVersion);
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException("hermit.reef.min-crab-version must be a semver");
            }
        }
        if (parsedMin != null && parsedLatest != null && parsedMin.compareTo(parsedLatest) > 0) {
            throw new IllegalStateException("hermit.reef.min-crab-version must not exceed latest-crab-version");
        }
        if (offlineGraceHours < CrabLease.MIN_OFFLINE_GRACE_HOURS
                || offlineGraceHours > CrabLease.MAX_OFFLINE_GRACE_HOURS) {
            throw new IllegalStateException("hermit.reef.offline-grace-hours must be between "
                    + CrabLease.MIN_OFFLINE_GRACE_HOURS + " and " + CrabLease.MAX_OFFLINE_GRACE_HOURS);
        }
        if (author != null && !author.isBlank()) {
            String trimmed = author.trim();
            if (trimmed.length() > MAX_AUTHOR_LENGTH || containsControlChar(trimmed)) {
                throw new IllegalStateException(
                        "hermit.reef.author must be at most " + MAX_AUTHOR_LENGTH
                                + " characters and contain no control characters");
            }
        }
        // 空配置令牌不在这里警告。库准备好之后由 AgentTokenWarnings 判断还有没有可用令牌。
    }

    public Path dataDirectory() {
        return Path.of(dataDir);
    }

    public String configuredAgentToken() {
        return blankToNull(agentToken);
    }

    public String latestCrabVersionOrNull() {
        return latestCrabVersion == null || latestCrabVersion.isBlank() ? null : latestCrabVersion.trim();
    }

    public String minCrabVersionOrNull() {
        return minCrabVersion == null || minCrabVersion.isBlank() ? null : minCrabVersion.trim();
    }

    public String crabJarFileOrNull() {
        return blankToNull(crabJarFile);
    }

    public String authorOrNull() {
        if (author == null || author.isBlank()) {
            return null;
        }
        return author.trim();
    }

    public String crabDownloadUrlOrNull() {
        String value = blankToNull(crabDownloadUrl);
        // 控制台会把这个地址放进链接。不是 http/https 就不下发，避免 javascript: 在源站执行。不因此拒绝启动。
        if (value == null || !httpDownloadUrl(value)) {
            return null;
        }
        return value;
    }

    public String getDataDir() {
        return dataDir;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = dataDir;
    }

    public String getAgentToken() {
        return agentToken;
    }

    public void setAgentToken(String agentToken) {
        this.agentToken = agentToken;
    }

    public Duration getJwtTtl() {
        return jwtTtl;
    }

    public void setJwtTtl(Duration jwtTtl) {
        this.jwtTtl = jwtTtl;
    }

    public String getLatestCrabVersion() {
        return latestCrabVersion;
    }

    public void setLatestCrabVersion(String latestCrabVersion) {
        this.latestCrabVersion = latestCrabVersion;
    }

    public String getMinCrabVersion() {
        return minCrabVersion;
    }

    public void setMinCrabVersion(String minCrabVersion) {
        this.minCrabVersion = minCrabVersion;
    }

    public int getOfflineGraceHours() {
        return offlineGraceHours;
    }

    public void setOfflineGraceHours(int offlineGraceHours) {
        this.offlineGraceHours = offlineGraceHours;
    }

    public String getCrabDownloadUrl() {
        return crabDownloadUrl;
    }

    public void setCrabDownloadUrl(String crabDownloadUrl) {
        this.crabDownloadUrl = crabDownloadUrl;
    }

    public String getCrabJarFile() {
        return crabJarFile;
    }

    public void setCrabJarFile(String crabJarFile) {
        this.crabJarFile = crabJarFile;
    }

    public String getAuthor() {
        return author;
    }

    public void setAuthor(String author) {
        this.author = author;
    }

    public int getReportRetentionDays() {
        return reportRetentionDays;
    }

    public void setReportRetentionDays(int reportRetentionDays) {
        this.reportRetentionDays = reportRetentionDays;
    }

    public int getHourlyCountRetentionDays() {
        return hourlyCountRetentionDays;
    }

    public void setHourlyCountRetentionDays(int hourlyCountRetentionDays) {
        this.hourlyCountRetentionDays = hourlyCountRetentionDays;
    }

    public int getAuditRetentionDays() {
        return auditRetentionDays;
    }

    public void setAuditRetentionDays(int auditRetentionDays) {
        this.auditRetentionDays = auditRetentionDays;
    }

    public int getAlertRetentionDays() {
        return alertRetentionDays;
    }

    public void setAlertRetentionDays(int alertRetentionDays) {
        this.alertRetentionDays = alertRetentionDays;
    }

    public int getIssueReportRetentionDays() {
        return issueReportRetentionDays;
    }

    public void setIssueReportRetentionDays(int issueReportRetentionDays) {
        this.issueReportRetentionDays = issueReportRetentionDays;
    }

    public String getRetentionCron() {
        return retentionCron;
    }

    public void setRetentionCron(String retentionCron) {
        this.retentionCron = retentionCron;
    }

    private static void validateOptionalRetentionDays(String property, int days) {
        if (days < 0 || days > MAX_RETENTION_DAYS) {
            throw new IllegalStateException(property + " must be between 0 and " + MAX_RETENTION_DAYS);
        }
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value;
    }

    public static boolean containsControlChar(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** 写成 scheme://，并且协议名是 http 或 https。 */
    private static boolean httpDownloadUrl(String value) {
        int separator = value.indexOf("://");
        if (separator <= 0) {
            return false;
        }
        String scheme = value.substring(0, separator);
        for (int i = 0; i < scheme.length(); i++) {
            char c = scheme.charAt(i);
            boolean letter = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
            if (!letter) {
                return false;
            }
        }
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }
}
