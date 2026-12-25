package dev.hermit.crab.store;

public enum AuditKind {
    ACCOUNT_CREATED,
    ACCOUNT_DELETED,
    DEFAULT_CHANGED,
    CREDENTIALS_WRITTEN,
    CONFIG_PUT,
    CONFIG_DELETED,
    API_KEY_CREATED,
    /** 修改了 API Key 的名称或权限范围。detail 只记变更字段与前后范围摘要，不含明文或哈希。 */
    API_KEY_UPDATED,
    API_KEY_REVOKED,
    CAPABILITY_ENABLED,
    CAPABILITY_DISABLED,
    /** 整个规则包在本机停用。目标是 {@code origin/conch}。 */
    CONCH_SWITCHED_OFF,
    /** 整个规则包在本机重新启用。 */
    CONCH_SWITCHED_ON,
    /** 同名的本地包和正式包之间切换了生效来源。目标是切换后的 {@code origin/conch}。 */
    CONCH_SOURCE_SWITCHED,
    FILE_SETTINGS_UPDATED,
    DEBUG_CHANGED,
    /** Console password accepted or rejected. Detail is {@code {"ok":true|false}} and has no password. */
    CONSOLE_LOGIN,
    TEST_LOGIN,
    SYNC_REQUESTED,
    CREDENTIAL_DECLARATION,
    CONCH_SUBSCRIBED,
    CONCH_UNSUBSCRIBED,
    /** A console or CLI user installed a higher catalog version. Detail has {@code from} and {@code to}. */
    CONCH_UPDATED,
    /**
     * Sync refused to download a previously installed conch that is not loaded.
     * Detail is {@code {"reason":"..."}} with no secrets. One row per reason until the conch
     * loads again or is unsubscribed.
     */
    CONCH_REPAIR_REQUIRED,
    LOCAL_CONCH_IMPORTED,
    LOCAL_CONCH_DELETED,
    /** 覆盖已有本地规则包。详情含新旧版本、摘要、边界、新增地址和备份编号。 */
    LOCAL_CONCH_REPLACED,
    /**
     * 开发者模式下，控制台已经授权的包被自动确认覆盖。
     * 详情在覆盖字段之外还有 {@code autoApproved: true} 和 {@code grantedBy}（授权的控制台 actor）。
     */
    LOCAL_CONCH_AUTO_APPROVED,
    /** 地址扩大、客户端不能当场确认，记一条待确认覆盖。拒绝和到期不记。 */
    LOCAL_CONCH_REPLACE_PENDING,
    /** 用人保存的历史把本地规则包换回去。 */
    LOCAL_CONCH_RESTORED,
    /** Reef first dropped a subscribed official conch from the manifest. */
    REEF_CONCH_DISABLED,
    /** Reef listed that conch again and the disable tombstone was cleared. */
    REEF_CONCH_ENABLED,
    /** A console or CLI import wrote {@code reef-bootstrap.json} and applied it. Detail has no token. */
    REEF_BOOTSTRAPPED,
    /** Console disconnected from Reef while keeping installed official packages callable offline. */
    REEF_DISCONNECTED,
    /** Console switched the active Reef connection profile (or back to config.yml). Detail has no token. */
    REEF_SWITCHED,
    /** Console renamed a saved Reef connection profile. */
    REEF_PROFILE_RENAMED,
    /** Console deleted a saved Reef connection profile. */
    REEF_PROFILE_DELETED,
    /** Console changed report enabled/interval. Detail is the new settings, with no secrets. */
    REPORT_SETTINGS_CHANGED,
    /** A PEM file was written into the CA directory. Detail names the file. */
    TLS_CA_ADDED,
    /** A file was removed from the CA directory. Detail names the file. */
    TLS_CA_REMOVED,
    /** The console reloaded the CA directory and the OS trust store. */
    TLS_RELOADED,
    /** A host:port leaf fingerprint was saved. Detail has the host, port and sha256. */
    TLS_HOST_TRUSTED,
    /** A host:port fingerprint was removed. Detail has the host and port. */
    TLS_HOST_REMOVED,
    /** 建了一个身份。target 是身份 id，detail 有名称。 */
    IDENTITY_CREATED,
    IDENTITY_RENAMED,
    /** 删掉身份，成员回到各自的会话。detail 有成员个数。 */
    IDENTITY_DELETED,
    /** 一个账号绑到身份，从此和其它成员共用 Cookie。detail 的 member 是「来源/包/账号」。 */
    IDENTITY_BOUND,
    /** 一个账号离开身份。不是使用者手动解除时 detail 有 reason。 */
    IDENTITY_UNBOUND,
    /** 业务包的一个账号绑到授权器账号。target 是「来源/包/账号」，detail 有授权器那一边和确认过的地址。 */
    AUTH_BOUND,
    /** 解除授权器绑定。不是使用者手动解除时 detail 有 reason。 */
    AUTH_UNBOUND,
    /** 控制台用户主动向 Reef 上报一条脱敏后的官方规则包故障报告。detail 仅含报告号、规则包、版本与 traceId。 */
    ISSUE_REPORTED,
    /** 控制台修改或恢复了引擎运行参数（如单个能力超时上限）。detail 不含秘密。 */
    ENGINE_SETTINGS_CHANGED,
    /** 控制台或 CLI 首次设置了控制台口令。detail 不含口令。 */
    CONSOLE_PASSWORD_SET,
    /** 控制台或 CLI 修改了控制台口令。detail 不含口令。 */
    CONSOLE_PASSWORD_CHANGED,
    /** 控制台取消了控制台口令保护。detail 不含口令。 */
    CONSOLE_PASSWORD_CLEARED,
    /** 控制台为本地规则包上传或更换了图标。 */
    LOCAL_CONCH_ICON_UPDATED,
    /** 控制台删除了本地规则包的自定义图标（恢复默认首字母头像）。 */
    LOCAL_CONCH_ICON_DELETED,
    /** 从本地规则包回收站恢复。 */
    LOCAL_CONCH_TRASH_RESTORED,
    /** 彻底删除或清空本地规则包回收站。 */
    LOCAL_CONCH_TRASH_PURGED,
    /** 控制台人工批准了一次标记 {@code mcp.console_confirm: true} 的高风险能力调用。 */
    CONSOLE_CONFIRM_APPROVED,
    /** 控制台人工拒绝了一次标记 {@code mcp.console_confirm: true} 的高风险能力调用。 */
    CONSOLE_CONFIRM_REJECTED
}
