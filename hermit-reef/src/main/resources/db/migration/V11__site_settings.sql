-- Reef 站点展示设置（管理员在管理端页面可配置，如作者署名）。
-- 不改 V1–V10。新表从空开始，不影响存量管理员、规则包或上报数据；未写入记录时回退到启动配置（如 hermit.reef.author）。
-- H2（MODE=REGULAR）和 MySQL 8.4 都接受这些语句。所有表使用 hermit_ 前缀，没有外键。

CREATE TABLE hermit_site_settings (
    setting_key VARCHAR(64) NOT NULL PRIMARY KEY,
    setting_value VARCHAR(256) NOT NULL,
    updated_by VARCHAR(128) NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
