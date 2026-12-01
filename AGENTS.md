# Hermit：AI 接手指南

## 阅读顺序

1. `README.md`：定位和文档导航。
2. `docs/architecture.md`：模块边界、核心流程与源码入口。
3. `docs/feature-status.md`：已实现的能力与预留结构。
4. `docs/audits/2026-10-16.md`：审计基线和未修复问题；历史观察需要结合后续代码重新判断。
5. 按任务查 `docs/development.md`、`docs/configuration.md`、`docs/conch-reference.md`、`docs/api.md`。

文档用中文，代码命名延续现有英文。文档与代码冲突时，以源码和可复现测试为准，同时更新文档。

## 项目事实

- Java 17 / Maven 多模块。`hermit-web` 的静态资源 jar 被 Reef 和 Crab 共同依赖。
- `hermit-common`：不可变规则模型、YAML 解析/校验、模板、SemVer、签名包、上报 DTO。
- `hermit-reef`：Spring Boot；Flyway + JDBC；默认 H2，Compose 使用 MySQL。
- `hermit-crab`：Javalin、CLI、HTTP 规则引擎、MCP、H2 本地存储、同步/上报。
- `hermit-it`：独立 Reef 进程、Crab 和模拟 OA 的跨模块验收。
- 前端使用 Vitest + Vue Test Utils + jsdom，`npm test`，也接入 Maven test 阶段。
- Crab 容器入口为 `deploy/crab-entrypoint.sh`；Compose `client` profile 用于同机部署，`docker-compose.crab.yml` 用于独立客户端。
- Maven 制品版本 `0.1.0-SNAPSHOT` 与规则兼容版本 `CrabVersion.CURRENT = 1.15.0` 用途不同。1.1.0 起可载入 `driver: mcp`；1.2.0 起可载入脚本库；1.3.0 起可载入 `login` 与非空 `auth.cookies`；1.4.0 起可载入登录步骤 `ask`。1.5.0 起 query 默认按 URL 编码，可用 `query_style: form` 退回。1.6.0 起可载入引号下标；模板里出现引号下标时 `min_crab_version` 必须不低于 1.6.0。1.7.0 起可载入 request 的原始 `body` 和 `xml_escape`；用了其中之一时 `min_crab_version` 必须不低于 1.7.0。headers 里的 Content-Type 覆盖 form/json 默认值不设门槛。1.8.0 起 `driver: http` 可载入 `type: file` 入参、request 的 `multipart` 和 `download`（文件走 Crab 文件暂存区）；用了其中之一时 `min_crab_version` 必须不低于 1.8.0，`driver: mcp` 的包不能用。1.9.0 起可载入步骤 `if`、`repeat`、request 的 `retry` 和 `auth.concurrent_reads`；用了其中之一时 `min_crab_version` 必须不低于 1.9.0，并且不低于 1.9.0 的包里 request、extract、assert 的未知键是错误（更低的包仍是警告）。1.10.0 起可载入顶层 `groups`（最多两级目录）与 action 的 `group`（`driver: http` 与 `driver: mcp` 均支持）；用了其中之一时 `min_crab_version` 必须不低于 1.10.0。未分组的动作保持平铺在顶层且不告警；不新增 Reef 或 Crab 数据库迁移。1.11.0 起 `driver: http` 可载入 `auth.origins`（登录步骤可以访问声明的门户、SSO 地址，并在 `base_url` 与这些地址之间跟随 301/302/303；能力步骤和 `alive_check` 仍只能访问 `base_url`）；用了它时 `min_crab_version` 必须不低于 1.11.0，`driver: mcp` 的包不能用。1.12.0 起 `driver: http` 可载入 `auth.expired_when`、`auth.alive_check.expect` 以及 `assert` 的 `on_fail: session_expired` 和变量断言键（`equals`/`not_equals`/`present`/`not_present`），用于识别 HTTP 200 业务错误码、JS/HTML 登录页、响应头或 419/440/400 等非 401/403 会话失效响应；用了其中之一时 `min_crab_version` 必须不低于 1.12.0，`driver: mcp` 不能用，不新增数据库迁移。1.13.0 起可载入授权器（`driver: auth`）和引用它的 `driver: http` 包（`auth.use`、`auth.min_version`、`auth.exchange`，以及授权器的 `auth.exports`、`auth.allow_hosts`）；用了其中之一时 `min_crab_version` 必须不低于 1.13.0。授权器没有能力，不能被调用，也不出现在规则包列表、OpenAPI、MCP、API Key 范围和 Tide 里（`ConchRegistry.active()`/`snapshot()` 只给可调用的包，授权器走 `authenticator()`/`authenticators()`，`installed()` 两者都给，只供管理、同步和引擎内部用）；Reef 在上传、发布、停用和提交审批时按已发布且未停用的版本做授权器依赖校验（`AuthDependencies`，Flyway V10 增加 `hermit_conch_versions.auth_use`）：业务包所指的授权器须已发布且满足最低版本、导出变量和 `allow_hosts`（提交待审时若匹配的授权器已在 `PENDING` 待审队列允许一并进队列，批准发布时仍须先批准授权器），仍有活跃依赖方的授权器禁止停用、改换 `driver` 或删减正在被使用的导出变量。1.14.0 起脚本沙箱提供 JDK 17 标准 JCE 与 GBK 辅助函数（`hermit.gbk`、`hermit.fromGbk`、`hermit.md5`、`hermit.sha1`、`hermit.sha256`、`hermit.sha512`、`hermit.hmacSha1`、`hermit.hmacSha256`、`hermit.aesEncrypt`、`hermit.aesDecrypt`、`hermit.rsaEncrypt`），并允许写了 `credential: true` 的 `script` 步骤读取 `vars.login` 与 `vars.auth` 的只读快照副本（衍生值照常打码并阻断流入普通 `script`）；用了其中之一时 `min_crab_version` 必须不低于 1.14.0，不新增外部依赖或数据库迁移。1.15.0 起能力步骤的 `assert` 可写 `on_fail: business_error` 和可选的 `message`：断言不成立时返回 `INVALID_INPUT`（不是 `RULE_MISMATCH`，不计入 Tide 的两种突增告警），`message` 渲染出的上游原因经脱敏后带给调用方，不重新登录也不重放；用了其中之一时 `min_crab_version` 必须不低于 1.15.0，`auth.steps` 里不能写，不新增数据库迁移。
- Conch 指 YAML 规则包。`driver: http` 走步骤引擎。`driver: mcp` 由 Crab 按 Streamable HTTP 转发：`headers` 用请求头模板；`oauth` 在控制台做 PKCE，令牌在凭证库。开发者模式打开时，本地 MCP 包可以试跑，也可以刷新上游 `tools/list`（OAuth 包复用已连接的令牌和 401 后的刷新）。Reef 管理 API 与 Agent 清单从包内读出上游和工具表，不连上游。它不是操作系统命令脚本，也不支持 stdio。

## 修改入口

| 任务 | 优先查看 |
| --- | --- |
| 规则字段/步骤 | common `model`、`parse`、`validate`；crab `engine`；MCP/OpenAPI 投影 |
| 请求与权限 | `CrabHttpServer` → `Invoker` → `RuleEngine`；`ApiKeyPrincipal` |
| 同步/手动更新 | `ConchSync`、`InstalledConches`、`VersionSuccess`、`SyncStore` |
| 凭证与账号 | `ConchAdmin`、`AccountStore`、`CredentialVault`、`CredentialCipher` |
| Reef 发布 | `ConchUploadService`、`ConchPublishService`、`ConchDistributionService` |
| 上报/告警 | Crab `report`、Reef `tide`、common `report` DTO |
| 页面/API | `hermit-web/apps/*/src/api.ts` 及对应 Controller/ConsoleApi |

## 构建与约束

- 完整验证：`./mvnw -B verify`，先确认 `JAVA_HOME` 为 JDK 17。
- 模块验证示例：`./mvnw -pl hermit-crab -am test -Dhermit.web.skip=true`。
- `hermit-it` 依赖已打包 Reef jar 和 Crab test-jar；干净目录全量验证用 `verify`。
- Crab 构建产出普通 jar（供 `hermit-it` 与开发 classpath 使用）以及附加产物 `hermit-crab-<version>-all.jar`（独立可执行 fat JAR，仅需 JDK 17 运行，排除了 `hermit-web/reef-admin/**`）。`hermit-reef` 在 `prepare-package` 阶段将同版本 `hermit-crab-<version>-all.jar` 内置进 `BOOT-INF/classes/bundled-crab/`（仅通过 `pom` 依赖控制 Reactor 顺序，不污染 Reef 运行时 classpath），开箱即可在「下载 Crab」页下载；管理员亦可通过管理台上传新版覆盖（存在 `data-dir/downloads/managed/`，仅保留当前与上一版，支持回退与恢复内置默认）。
- 缺陷修复添加针对行为的回归测试；文档修改检查链接、命令与源码一致性。
- 不复制真实 `.env`、`~/.hermit`、`reef-data`、数据库、密钥或凭证到代码/文档/测试输出。测试用临时目录和模拟服务。
- 秘密放 `credentials`；`config` 不允许 `type: secret`。
- 保持验签、哈希、路径与大小限制；Reef 公钥是规则信任根。原生 Java 连接 Reef 或加载已安装正式规则时需预配公钥；容器首次运行可使用挂载公钥，或用管理员登录取得公钥，修改时保持这个初始化边界清晰。
- 输出脱敏替换已知凭证/Cookie 的字符串值及其 URL 编码形式，以及登录步骤、能力步骤里从凭证换来的值（extract，以及凭证请求之后的 script；能力步骤里引用 `login.*` 的 `set` 同样登记秘密并阻断流入普通 `script`，其余 `set` 除外）。长度需至少 4 个字符。不能假定敏感字段名、短秘密或其它派生值会自动屏蔽，详见规则包（Conch）参考。
- 账号/会话按 `(origin, conch, account)` 隔离；使用者在控制台把几个 `driver: http` 包的账号绑到同一个身份后，这些账号共用 Cookie、HTTP 客户端和账号锁（`identities`、`identity_members`、`identity_sessions`，schema 21，三张表从空开始、不回填），凭证、登录变量、验证码等待、登录失败计数和探活仍按账号，不同身份之间不共用。业务包的账号在控制台绑到一个授权器账号（`auth_bindings`，schema 23）后，和它共用 Cookie、HTTP 客户端和账号锁，凭证只在授权器账号上；登录失败计数、暂停和验证码等待归授权器账号，换票（`auth.exchange`）的状态和失败归业务包账号；绑定记下确认时的站点地址，地址、来源变化或授权器停用、删除后绑定作废；`auth.use` 的包和授权器都不能进身份。对外的错误不写授权器名和它的账号名。只有控制台能绑定，绑定要求地址有交集并带 `confirm`。已绑定共享身份的本地包覆盖（含同边界）必须经控制台或 elicitation 确认并自动移出共享身份；已绑定授权器的本地业务包或本地授权器在同源、同授权器修改时保留 `auth_bindings`（`ConchDestinations.between` 将已绑定授权器的生效 `auth.origins` 计入同源集合，忽略脚本中的孤立协议前缀与同配置 `config.base_url`）：绑定本地授权器时同源直接保存，绑定正式授权器时首次覆盖经控制台或 MCP elicitation 确认一次并可勾选 `remember`（「本次开发者模式内不再询问」），后续同源同授权器迭代免确认且保留绑定；一旦新增、更换或移除 `auth.use`、扩大本地授权器 `auth.origins` / `allow_hosts`、或改动 `base_url` / 新增未授权目标，即便已有免确认授权也必须重新确认，且仅在绑定实际失效（改 `base_url`、换/删 `auth.use`、改驱动、扩大授权器 `auth.origins` 或收紧 `allow_hosts` 排除已有业务包）时精确解绑。控制台切换来源支持双向显式传 `copy=true` 复制账号、凭证和配置，并支持在已连接 Reef 时手动提交本地包至 Reef `POST /agent/submissions` 待审批队列（要求有归属用户的库内 Agent 令牌，API Key 与 MCP 均不可触发）。HTTP/MCP 调用共用 `Invoker`，不得绕过权限和能力禁用检查。
- 能力分三类（`Action.kind()`）：只读（`mcp.read_only: true`）、普通写（两个都不写）、敏感（`mcp.destructive: true`；同时写了 `read_only` 的也算敏感并给 `READ_ONLY_DESTRUCTIVE` 警告；`driver: http` 的能力步骤里有 DELETE 请求却没标只读也没写 `mcp.destructive` 的给 `UNMARKED_DELETE` 警告）。只读 Key 只能看到和调用只读这一类（`CapabilityHttp.readOnly` 即 `kind() == READ`）。目录模式三个调用工具 `call_capability`、`call_write_capability`、`call_sensitive_capability` 各对应一类，更严的入口可以调更松的能力。业务能力的确认交给 MCP 客户端，Crab 不再为它发起 elicitation；能力上不能写 `confirm`，写了解析报错。`hermit_dev__save_local` 覆盖本地包的确认、HTTP 的 `X-Hermit-Confirm` 和控制台的确认不变。
- 规则快照/权限修改需检查审计 A01 的版本切换竞态。
- Reef 和 Crab 已经投产。生产基线：Reef Flyway V1–V12（V12 是 `store_metrics_and_issue_reports`，新增 `hermit_conch_pull_instances` 按 `(conch, instance_id)` 去重记录独立拉取客户端与最近拉取版本、不因退订扣减，以及 `hermit_issue_reports` 保存 Crab 控制台用户主动确认提交的脱敏故障报告，两张表从空开始不回填；V11 是 `site_settings`，新增 `hermit_site_settings` 保存管理员页面配置的站点展示设置，从空开始不回填，未写入时回退启动配置；V10 是 `conch_auth_use`，给 `hermit_conch_versions` 增加可空的 `auth_use` 和索引，存量行是 NULL、不回填；V1 含 `hermit_admin_login_failures` 的自增主键；V8 是 `admin_token_version`，给 `hermit_admin_users` 增加 `token_version`；V9 是 `notices_and_submissions`，新增 `hermit_announcements` 与 `hermit_conch_submissions`，两张表从空开始不回填），Crab `schema_version` 1–25（16 是 `session_login`，不回填；17 是 `tls_trusted_hosts`；18 是 `conch_switches`，空表，存量规则包保持启用；19 是 `conch_active_origin`，空表，没有记录时正式包生效；20 是 `file_stage_settings`，空表用默认值 1 小时、50 MiB、1 GiB；21 是 `identities`、`identity_members`、`identity_sessions`，空表不回填；22 给 `idempotency` 增加 `api_key_id VARCHAR(64) NOT NULL DEFAULT ''` 并重建联合主键 `(origin, conch, account, action, api_key_id, "key")`，存量行回填空串 `''`、不与带真实 Key 的请求碰撞并按原 TTL 自动过期；23 是 `auth_bindings`，空表不回填，存量账号都没有绑定授权器；24 是 `reef_keys`、`reef_profiles`、`reef_connection_state` 与 `official_conch_sources`，四张表从空开始、DDL 不回填，启动时若检测到已有 `reef-bootstrap.json` 或 `config.yml` Reef 配置则自动登记公钥、已装正式包来源指纹及初始连接配置；25 是 `engine_settings`，单行运行参数覆盖表，空表不回填，无记录或列为 NULL 时继续沿用 `config.yml` 中的 `engine.capability_timeout_seconds`；冻结的升级起点仍是 `schema/crab-v15.sql`）。已发布的迁移和升级步骤一律不改，结构变化只新增更高版本，并写清它对存量数据的效果（新列默认值、旧行回填、约束在已有数据上能否成立）。Flyway 校验已执行迁移的校验和，就地改过的迁移会让生产 Reef 起不来；Crab 就地改旧步骤只影响新装，已有客户端拿不到。Reef 的 `MigrationHistoryTest` 钉住已合入迁移的哈希并从 V7 带数据升级，新迁移合入时追加哈希、补上数据效果断言；Crab 的 `CrabSchemaHistoryTest` 从冻结的已发布结构（`schema/crab-v15.sql`）升级，结果须与全新安装一致，发布新版本时另存一份快照。需要按库现状判断的变更用 Java 迁移，并在 H2 和 MySQL 8.4 上验证。Crab 建表与升级在 `CrabDatabase`，不使用 Flyway。
- Crab 文件暂存区（`dev.hermit.crab.files`）：文件在 `$HERMIT_HOME/data/files`，重启清空、到期删除，不进数据库；设置在 `file_stage_settings`（schema 20，空表用默认值 1 小时、50 MiB、1 GiB）。`fileId` 只有创建它的 API Key 能用，控制台显式上传的所有 Key 可用，控制台试跑下载的文件仅归属内部试跑身份不对 API Key 共享；`POST /api/-/files` 拒绝只读 API Key；下载链接 `/api/-/files/{token}` 不要 Key。追踪、调用记录和上报只记文件名、大小、类型和 SHA-256；输出脱敏不扫描文件内容。
- Crab 开发者模式浏览器录制（`dev.hermit.crab.recorder`）：仅开发者模式开启且本机控制台显式启停可用，不暴露 AI 启动浏览器或抓包工具，不新增数据库迁移。基于 JDK 17 `WebSocket` 直连 CDP，支持「启动独立录制 Chrome/Edge（临时 `--user-data-dir` 与 `--remote-debugging-port=0`）」「连接本机回环调试端口 / Chrome 144+ `DevToolsActivePort`」以及「导入本地 `.har`」。捕获瞬间抹除 `Cookie`/`Set-Cookie`/`Authorization` 值（保留 Cookie 名称，默认过滤 JS/CSS/普通图片等静态资源但自动保留图形验证码请求），支持用户勾选请求并传入 `extraSecrets` 生成纯内存脱敏快照（最多 10 份，可下载脱敏 HAR 1.2 并通过 `hermit_dev__capture_list` / `hermit_dev__capture_get` 只读提供给本机全部权限开发者 MCP，附 `UNTRUSTED` 标记与多源站架构引导）；关闭开发者模式、到期或重启立即终止托管浏览器并清空临时目录与全部快照。
- 开发者 MCP 工具是内置规则包 `hermit_dev`（`McpCatalog.DEV_CONCH`，工具名 `hermit_dev__*`，指南 `hermit://conches/hermit_dev/guide`，含 `starter` / `starter_auth` / `starter_auth_use` / `starter_mcp` 四种起始模板）：不是 YAML 包，不进注册表、`/api`、OpenAPI 和 Tide；只有开发者模式打开且 API Key 范围带 `devTools` 时可见可调，`all: true` 和旧 Key 不包含；从不平铺在 `tools/list` 里（直接模式只有入口工具 `hermit_dev`，目录模式下收进 `list_systems`）；包名 `hermit_dev` 保留。除 `validate`/`save_local`/`trial_run` 外，提供 `hermit_dev__test_login`（测试本地 `http` 与 `auth` 包登录，`driver: auth` 同步验证 `alive_check` 探活与 `auth.exports` 非空）、`hermit_dev__mcp_refresh`（连接上游 `tools/list` 刷新本地 `mcp` 包快照）、`hermit_dev__mcp_configure`（原地整理本地 `mcp` 包分组、过滤与 `read_only`/`destructive` 元数据并保留 schema 快照，配合 `read_yaml(omitSchemas=true)` 使用）、`hermit_dev__dry_run_response`（基于抓包快照或内联响应离线试炼 `extract`/`script`/`expired_when`/`output`）和 `hermit_dev__stage_text_file`（生成纯文本测试文件写入暂存区返回 `fileId`）；编写、覆盖、读取或测试 `driver: auth` 要求 `all: true` 的读写 `devTools` Key。本机回环、只读、全部权限等原有限制照旧。
- `health_check`、debug 状态尚未接通完整执行链，不能标成完整可用功能。`local-conches` 可导入、调用和导出：无签名、只在本机。`all: true` 与旧的空范围 Key 可以调用；有限范围仍要在 `conches` 里点名。
- 对外行为变化同步更新文档、前端 API 类型和功能状态，报告验证结果及未验证边界。
