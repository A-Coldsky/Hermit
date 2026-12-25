package dev.hermit.reef.retention;

import dev.hermit.reef.admin.LoginService;
import dev.hermit.reef.config.ReefProperties;
import dev.hermit.reef.tide.TideProperties;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class RetentionService {

    public static final String SCHEDULE_ZONE = "UTC";

    private final JdbcTemplate jdbc;
    private final ReefProperties properties;
    private final TideProperties tideProperties;
    private final Clock clock;

    public RetentionService(
            JdbcTemplate jdbc, ReefProperties properties, TideProperties tideProperties, Clock clock) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.tideProperties = tideProperties;
        this.clock = clock;
    }

    public RetentionPolicy policy() {
        return new RetentionPolicy(
                properties.getRetentionCron(),
                SCHEDULE_ZONE,
                properties.getReportRetentionDays(),
                properties.getHourlyCountRetentionDays(),
                properties.getAuditRetentionDays(),
                properties.getAlertRetentionDays(),
                properties.getIssueReportRetentionDays(),
                (int) LoginService.LOCK_WINDOW.toMinutes());
    }

    public PurgeCounts purge() {
        Instant now = clock.instant();
        Timestamp reportCutoff = Timestamp.from(now.minus(Duration.ofDays(properties.getReportRetentionDays())));
        int failures = jdbc.update("DELETE FROM hermit_failure_reports WHERE received_at < ?", reportCutoff);
        int rollbacks = jdbc.update("DELETE FROM hermit_rollback_events WHERE received_at < ?", reportCutoff);
        // 锁定窗口之外的失败记录不再参与计数。不删的话，对不存在用户名的猜测会让表一直涨。
        Timestamp loginCutoff = Timestamp.from(now.minus(LoginService.LOCK_WINDOW));
        int loginFailures = jdbc.update("DELETE FROM hermit_admin_login_failures WHERE failed_at < ?", loginCutoff);

        int hourlyCounts = 0;
        if (properties.getHourlyCountRetentionDays() > 0) {
            Timestamp hourlyCutoff = Timestamp.from(now.minus(Duration.ofDays(properties.getHourlyCountRetentionDays())));
            hourlyCounts = jdbc.update("DELETE FROM hermit_hourly_counts WHERE hour_start < ?", hourlyCutoff);
        }

        int auditLogs = 0;
        if (properties.getAuditRetentionDays() > 0) {
            Instant auditCutoff = now.minus(Duration.ofDays(properties.getAuditRetentionDays()));
            // 保护 Tide 发布静默期（quiet-hours）内的历史 ROLLBACK 审计行。
            Instant quietCutoff = now.minus(Duration.ofHours(tideProperties.getQuietHours()));
            Instant effectiveAuditCutoff = auditCutoff.isBefore(quietCutoff) ? auditCutoff : quietCutoff;
            auditLogs = jdbc.update("DELETE FROM hermit_audit_log WHERE at < ?", Timestamp.from(effectiveAuditCutoff));
        }

        int alerts = 0;
        if (properties.getAlertRetentionDays() > 0) {
            Instant alertCutoff = now.minus(Duration.ofDays(properties.getAlertRetentionDays()));
            // 仅清理已确认告警，且不早于告警去重窗口（dedup-hours），防止误打破去重抑制。
            Instant dedupCutoff = now.minus(Duration.ofHours(tideProperties.getDedupHours()));
            alerts = jdbc.update(
                    "DELETE FROM hermit_alerts WHERE acknowledged_at IS NOT NULL "
                            + "AND acknowledged_at < ? AND created_at <= ?",
                    Timestamp.from(alertCutoff),
                    Timestamp.from(dedupCutoff));
        }

        int issueReports = 0;
        if (properties.getIssueReportRetentionDays() > 0) {
            Timestamp issueCutoff = Timestamp.from(now.minus(Duration.ofDays(properties.getIssueReportRetentionDays())));
            // 仅清理已关闭（RESOLVED / WONT_FIX）的故障报告；OPEN 报告永不自动删除。
            // 拆为两条按索引范围扫描的语句，既命中 (status, resolved_at) 索引，又兼容历史/手工行的 NULL resolved_at。
            issueReports += jdbc.update(
                    "DELETE FROM hermit_issue_reports WHERE status IN ('RESOLVED', 'WONT_FIX') AND resolved_at < ?",
                    issueCutoff);
            issueReports += jdbc.update(
                    "DELETE FROM hermit_issue_reports WHERE status IN ('RESOLVED', 'WONT_FIX') "
                            + "AND resolved_at IS NULL AND created_at < ?",
                    issueCutoff);
        }

        return new PurgeCounts(failures, rollbacks, loginFailures, hourlyCounts, auditLogs, alerts, issueReports);
    }
}
