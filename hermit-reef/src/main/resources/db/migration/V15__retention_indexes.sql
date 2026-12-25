-- 长期数据保留清理与高频时间/状态查询索引（不改 V1–V14，仅新增索引，兼容 H2 MODE=REGULAR 与 MySQL 8.4）。
-- 所有索引使用 idx_hermit_ 前缀，不影响存量表数据。

CREATE INDEX idx_hermit_admin_login_failures_failed_at
    ON hermit_admin_login_failures (failed_at);

CREATE INDEX idx_hermit_hourly_counts_hour_start
    ON hermit_hourly_counts (hour_start);

CREATE INDEX idx_hermit_alerts_ack_created
    ON hermit_alerts (acknowledged_at, created_at);

CREATE INDEX idx_hermit_alerts_dedup
    ON hermit_alerts (kind, conch, created_at);

CREATE INDEX idx_hermit_issue_reports_status_resolved
    ON hermit_issue_reports (status, resolved_at);
