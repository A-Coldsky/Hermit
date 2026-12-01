-- 能力商店独立拉取客户端统计（只按下载去重、不管退订）与 Crab 用户主动上报的规则故障报告。
-- 不改 V1–V11。两张新表从空开始，不影响存量管理员、规则包版本、pull_count 或 Tide 上报数据。
-- H2（MODE=REGULAR）和 MySQL 8.4 都接受这些语句。所有表与索引使用 hermit_ 前缀，没有外键。

CREATE TABLE hermit_conch_pull_instances (
    conch VARCHAR(128) NOT NULL,
    instance_id VARCHAR(64) NOT NULL,
    owner_user_id BIGINT,
    last_version VARCHAR(64) NOT NULL,
    first_pulled_at TIMESTAMP NOT NULL,
    last_pulled_at TIMESTAMP NOT NULL,
    PRIMARY KEY (conch, instance_id)
);

CREATE INDEX idx_hermit_conch_pull_instances_version
    ON hermit_conch_pull_instances (conch, last_version);

CREATE TABLE hermit_issue_reports (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    conch VARCHAR(128) NOT NULL,
    conch_version VARCHAR(64) NOT NULL,
    action VARCHAR(128) NOT NULL,
    trace_id VARCHAR(128) NOT NULL,
    instance_id VARCHAR(64) NOT NULL,
    crab_version VARCHAR(64) NOT NULL,
    reporter_user_id BIGINT,
    reporter_username VARCHAR(128),
    error_code VARCHAR(64) NOT NULL,
    error_message VARCHAR(500),
    step_index INT,
    step_type VARCHAR(64),
    steps_json TEXT NOT NULL,
    user_note VARCHAR(1000),
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    resolution_note VARCHAR(500),
    fixed_version VARCHAR(64),
    resolved_by VARCHAR(128),
    resolved_at TIMESTAMP,
    occurred_at TIMESTAMP NOT NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_hermit_issue_reports_instance_trace UNIQUE (instance_id, trace_id),
    CONSTRAINT chk_hermit_issue_reports_status CHECK (status IN ('OPEN', 'RESOLVED', 'WONT_FIX'))
);

CREATE INDEX idx_hermit_issue_reports_conch_status
    ON hermit_issue_reports (conch, status, created_at);

CREATE INDEX idx_hermit_issue_reports_status_at
    ON hermit_issue_reports (status, created_at);
