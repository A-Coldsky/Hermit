-- V14: 规则包权威作者归属（防非同人覆盖）与包级 Markdown 人工说明元数据（不进入 MCP/OpenAPI）。
-- 两张新表从空开始、不回填存量规则包：
--   * 存量规则包未登记作者时，首个对其进行更新发布（或直传）的用户将自动认领为作者；
--   * hermit_conch_submissions 新增 2 个可空列保存审批单附带 Markdown 说明的摘要与字节数，存量行均为 NULL。
-- Markdown 原文 UTF-8 字节落盘于 data-dir，避免 MySQL TEXT 64 KiB 限制与跨库大字段差异。

CREATE TABLE hermit_conch_owners (
    conch VARCHAR(64) NOT NULL,
    owner_username VARCHAR(128) NOT NULL,
    assigned_by VARCHAR(128) NOT NULL,
    assigned_at TIMESTAMP NOT NULL,
    PRIMARY KEY (conch)
);

CREATE TABLE hermit_conch_readmes (
    conch VARCHAR(64) NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    size_bytes INTEGER NOT NULL,
    updated_by VARCHAR(128) NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    PRIMARY KEY (conch)
);

ALTER TABLE hermit_conch_submissions ADD COLUMN readme_sha256 VARCHAR(64);
ALTER TABLE hermit_conch_submissions ADD COLUMN readme_size_bytes INTEGER;
