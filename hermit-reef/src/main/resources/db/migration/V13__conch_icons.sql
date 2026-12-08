-- V13: 包级自定义图标元数据与规则审批单可选图标字段。
-- hermit_conch_icons 从空开始、不回填，无记录时回退为默认首字母头像；
-- hermit_conch_submissions 新增 5 个可空列，存量审批行全部为 NULL（无附带图标）。
-- 图标字节落盘于 data-dir，避免 MySQL BLOB 65535 字节边界与跨库大字段差异。

CREATE TABLE hermit_conch_icons (
    conch VARCHAR(64) NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    content_type VARCHAR(32) NOT NULL,
    size_bytes INTEGER NOT NULL,
    width INTEGER NOT NULL,
    height INTEGER NOT NULL,
    updated_by VARCHAR(64) NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (conch)
);

ALTER TABLE hermit_conch_submissions ADD COLUMN icon_sha256 VARCHAR(64);
ALTER TABLE hermit_conch_submissions ADD COLUMN icon_content_type VARCHAR(32);
ALTER TABLE hermit_conch_submissions ADD COLUMN icon_size_bytes INTEGER;
ALTER TABLE hermit_conch_submissions ADD COLUMN icon_width INTEGER;
ALTER TABLE hermit_conch_submissions ADD COLUMN icon_height INTEGER;
