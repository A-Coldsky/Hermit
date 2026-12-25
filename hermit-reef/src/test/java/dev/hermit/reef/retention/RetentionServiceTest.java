package dev.hermit.reef.retention;

import static org.assertj.core.api.Assertions.assertThat;

import dev.hermit.reef.config.ReefProperties;
import dev.hermit.reef.testsupport.AdjustableClock;
import dev.hermit.reef.testsupport.ReefTestConfig;
import dev.hermit.reef.testsupport.TestDataDirs;
import dev.hermit.reef.tide.TideProperties;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
@Import(ReefTestConfig.class)
class RetentionServiceTest {

    @DynamicPropertySource
    static void dataDirectory(DynamicPropertyRegistry registry) {
        registry.add("hermit.reef.data-dir", () -> TestDataDirs.create("retention-service").toString());
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AdjustableClock clock;

    @BeforeEach
    void cleanTables() {
        clock.setInstant(ReefTestConfig.START);
        jdbc.update("DELETE FROM hermit_failure_reports");
        jdbc.update("DELETE FROM hermit_rollback_events");
        jdbc.update("DELETE FROM hermit_admin_login_failures");
        jdbc.update("DELETE FROM hermit_hourly_counts");
        jdbc.update("DELETE FROM hermit_audit_log");
        jdbc.update("DELETE FROM hermit_alerts");
        jdbc.update("DELETE FROM hermit_issue_reports");
    }

    @Test
    void zeroRetentionDaysDisablesCleanupForEachOptionalTable() {
        Instant now = ReefTestConfig.START;
        Instant veryOld = now.minus(Duration.ofDays(1000));
        insertHourly(veryOld, "old-hour");
        insertAudit(veryOld, "old-audit");
        insertAlert(veryOld, veryOld);
        insertIssue("tr-old-closed", "RESOLVED", veryOld, veryOld);

        ReefProperties props = new ReefProperties();
        props.setHourlyCountRetentionDays(0);
        props.setAuditRetentionDays(0);
        props.setAlertRetentionDays(0);
        props.setIssueReportRetentionDays(0);
        RetentionService service = new RetentionService(jdbc, props, new TideProperties(), clock);

        PurgeCounts counts = service.purge();
        assertThat(counts).isEqualTo(new PurgeCounts(0, 0, 0, 0, 0, 0, 0));
        assertThat(count("hermit_hourly_counts")).isEqualTo(1);
        assertThat(count("hermit_audit_log")).isEqualTo(1);
        assertThat(count("hermit_alerts")).isEqualTo(1);
        assertThat(count("hermit_issue_reports")).isEqualTo(1);
    }

    @Test
    void respectsBoundaryEqualityClosedStatusesNullResolvedFallbackAndDedupQuietWindows() {
        Instant now = ReefTestConfig.START;
        ReefProperties props = new ReefProperties();
        props.setHourlyCountRetentionDays(30);
        props.setAuditRetentionDays(1);
        props.setAlertRetentionDays(1);
        props.setIssueReportRetentionDays(30);
        TideProperties tide = new TideProperties();
        // 设大静默期和去重窗口，验证不会误删仍处于窗口内的审计或告警。
        tide.setQuietHours(48);
        tide.setDedupHours(48);
        RetentionService service = new RetentionService(jdbc, props, tide, clock);

        // 1. 小时统计：早于 30 天删除，恰好等于 30 天保留
        Instant hourlyCutoff = now.minus(Duration.ofDays(30));
        insertHourly(hourlyCutoff.minusSeconds(1), "expired");
        insertHourly(hourlyCutoff, "boundary");

        // 2. 审计日志：虽已超过 1 天，但落在 48 小时 quiet-hours 内应保留；超过 48 小时才删
        insertAudit(now.minus(Duration.ofHours(30)), "inside-quiet");
        insertAudit(now.minus(Duration.ofHours(49)), "past-quiet");

        // 3. 告警：未确认永不删；已确认但 created_at 仍在 48h 去重窗口内不删；已确认且早于两个窗口才删
        insertAlert(now.minus(Duration.ofDays(10)), null);
        insertAlert(now.minus(Duration.ofHours(36)), now.minus(Duration.ofHours(30)));
        insertAlert(now.minus(Duration.ofHours(50)), now.minus(Duration.ofHours(25)));

        // 4. 故障报告：OPEN 不删；RESOLVED/WONT_FIX 超过 30 天删除（含 resolved_at 为 NULL 回退 created_at）；恰好等于边界保留
        Instant issueCutoff = now.minus(Duration.ofDays(30));
        insertIssue("tr-open", "OPEN", issueCutoff.minusSeconds(10), null);
        insertIssue("tr-resolved-old", "RESOLVED", issueCutoff.minusSeconds(10), issueCutoff.minusSeconds(1));
        insertIssue("tr-wontfix-null-resolved", "WONT_FIX", issueCutoff.minusSeconds(1), null);
        insertIssue("tr-resolved-boundary", "RESOLVED", issueCutoff.minusSeconds(10), issueCutoff);

        PurgeCounts counts = service.purge();
        assertThat(counts.hourlyCounts()).isEqualTo(1);
        assertThat(counts.auditLogs()).isEqualTo(1);
        assertThat(counts.alerts()).isEqualTo(1);
        assertThat(counts.issueReports()).isEqualTo(2);

        assertThat(jdbc.queryForList("SELECT action FROM hermit_hourly_counts", String.class))
                .containsExactly("boundary");
        assertThat(jdbc.queryForList("SELECT detail FROM hermit_audit_log", String.class))
                .containsExactly("inside-quiet");
        assertThat(count("hermit_alerts")).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT trace_id FROM hermit_issue_reports ORDER BY trace_id", String.class))
                .containsExactly("tr-open", "tr-resolved-boundary");
    }

    private int count(String table) {
        Integer value = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return value == null ? 0 : value;
    }

    private void insertHourly(Instant hourStart, String action) {
        jdbc.update(
                "INSERT INTO hermit_hourly_counts (conch, conch_version, action, hour_start, instance_id, "
                        + "success, failure, avg_millis, p95_millis) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "legacy_oa", "1.0.0", action, Timestamp.from(hourStart),
                "123e4567-e89b-12d3-a456-426614174000", 5L, 0L, 20L, 40L);
    }

    private void insertAudit(Instant at, String detail) {
        jdbc.update(
                "INSERT INTO hermit_audit_log (at, actor, action, conch, version, detail) VALUES (?, 'admin', 'ROLLBACK', 'legacy_oa', '1.0.0', ?)",
                Timestamp.from(at), detail);
    }

    private void insertAlert(Instant createdAt, Instant acknowledgedAt) {
        jdbc.update(
                "INSERT INTO hermit_alerts (created_at, kind, conch, conch_version, detail_json, acknowledged_at, acknowledged_by) "
                        + "VALUES (?, 'UPSTREAM_ERROR_SURGE', 'legacy_oa', NULL, '{}', ?, ?)",
                Timestamp.from(createdAt),
                acknowledgedAt == null ? null : Timestamp.from(acknowledgedAt),
                acknowledgedAt == null ? null : "admin");
    }

    private void insertIssue(String traceId, String status, Instant createdAt, Instant resolvedAt) {
        jdbc.update(
                "INSERT INTO hermit_issue_reports (conch, conch_version, action, trace_id, instance_id, crab_version, "
                        + "error_code, steps_json, status, resolved_by, resolved_at, occurred_at, created_at) "
                        + "VALUES ('legacy_oa', '1.0.0', 'list_todo', ?, '123e4567-e89b-12d3-a456-426614174000', "
                        + "'1.19.0', 'RULE_MISMATCH', '[]', ?, ?, ?, ?, ?)",
                traceId,
                status,
                "OPEN".equals(status) ? null : "admin",
                resolvedAt == null ? null : Timestamp.from(resolvedAt),
                Timestamp.from(createdAt),
                Timestamp.from(createdAt));
    }
}
