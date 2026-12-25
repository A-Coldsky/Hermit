# 配置与运维

## Crab 配置

原生 Java 的 `HERMIT_HOME` 默认是 `user.home` 下的 `.hermit`（文档里的 `~/.hermit` 是简称）。读取其中的 `config.yml`。缺文件使用默认值，未知键/错误类型/超过 1,000,000 字节的文件会拒绝。普通字符串会 trim；不支持环境变量插值或从 `.env` 自动导入。配置文件启动时加载。容器入口会先从环境变量生成配置；`.env` 由 Compose 读取，见下面的容器配置。

把 `HERMIT_HOME` 设成字面量 `~/.hermit` 时 Java 不会展开 `~`。Windows 上目录是 `%USERPROFILE%\.hermit` 这种盘符路径。本地 H2 用正斜杠，盘符写成 `jdbc:h2:file:C:/...`，盘符前面不加 `/`。路径里不能有分号 `;`，否则启动直接拒绝，stderr 说明数据目录路径含有分号，不会去连 H2。库文件打不开时，stderr 先写 `database operation failed`，下一行是根因里的路径，不打印堆栈，也不打印凭证。

| 键 | 默认值 | 行为 |
| --- | --- | --- |
| `reef.url` | 空 | 为空不创建同步/上报对象；有值必须有公钥 |
| `reef.token` | 空 | 发送为 `X-Hermit-Token`；当前 Reef 必须配置匹配的非空 token |
| `reef.public_key` | 空 | PEM 文本或文件路径；相对路径基于 HERMIT_HOME；已安装正式规则也需要公钥验证 |
| `server.host` | `127.0.0.1` | HTTP 监听地址，改为其他地址前确认访问边界 |
| `server.port` | `7777` | 0–65535；0 分配随机端口，主要用于测试 |
| `server.public_url` | 空 | 可选，文件暂存区下载链接、一次性免 Key 上传页与 `/openapi.json` `servers` 的前缀（如 `https://crab.example.com`），只接受 `http` 或 `https` 地址，不能含用户信息、查询串或片段，末尾斜杠自动去掉；不写时使用请求里受信任的 `Host`（监听 `0.0.0.0` 或 `::` 且未命中受信任 `Host` 时 `/openapi.json` 省略 `servers`） |
| `sync.interval_seconds` | `300` | 正整数，周期同步；启动另有一次异步同步 |
| `report.enabled` | `true` | 是否记录/发送运行上报；关闭不影响本地调用日志。控制台 `PUT /console/api/reports/settings` 写在 H2，覆盖这里的值 |
| `report.interval_seconds` | `1800` | 整数，最小 60；小于 60 拒绝加载。发送失败还有退避。控制台设置同样至少 60 秒，并覆盖这里的值。已经写在 config.yml 或 schema 13 里的间隔保持原值 |
| `capabilities.disabled` | `[]` | `conch.action` 列表，与数据库禁用状态取并集 |
| `aliases` | `{}` | URL 路径 → `conch.action`；不可占用 api/console/mcp/openapi 路径 |
| `mcp.allowed_origins` | `[]` | 额外允许访问 `/mcp` 的浏览器 Origin。没有 `Origin` 的客户端仍允许。本机源站见下方 |
| `mcp.direct_limit` | `0` | 整数 0–500。默认 `0`：`/mcp` 只给六个目录工具（`list_systems`、`search_capabilities`、`describe_capability` 和三个调用工具 `call_capability`、`call_write_capability`、`call_sensitive_capability`），能力按需查询，不占 AI 的上下文。设成 `1–500` 时，可见能力不超过此值就把每个能力直接作为一个工具，超过仍是目录模式；直接模式少 2–3 步调用，并且可以在 AI 客户端里对单个能力授权，但每个能力的完整定义都会进 AI 的上下文 |
| `mcp.max_output_bytes` | `131072`（128 KiB） | 整数 `4096–10485760`（4 KiB–10 MiB）。`/mcp` 单次业务能力输出（`driver: http` 与 `driver: mcp` 均适用）的 UTF-8 字节上限；超出时自动把完整 JSON 溢写进当前调用 API Key 的文件暂存区，仅向模型返回包含 `fileId`、`downloadUrl`、摘要与 UTF-8 安全前缀预览的紧凑 JSON，防止单次大查询撑爆大模型上下文 |
| `engine.capability_timeout_seconds` | `60` | 正整数。能力执行的总 deadline，到点返回 `TIMEOUT`。控制台「系统设置 → 运行与安全」（`PUT /console/api/engine/settings`）可在 1–3600 秒内在线覆盖并落库（schema 25 `engine_settings`），新发起的 HTTP 与 MCP 调用立即生效、无需重启，也可一键恢复 `config.yml` 默认值；调高超过 60 秒时请同时确认 MCP 客户端自身超时上限。未写步骤 `timeout_ms` 时，有长度或分块的上游空闲读也停在这个 deadline，不再先用 15 秒。规则写了更短的 `timeout_ms` 时，空闲读到点是 `UPSTREAM_ERROR`，message 为「步骤超时」。持续慢速输出会在 deadline 被取消。TCP 连接超时见 `engine.connect_timeout_ms` |
| `engine.session_idle_minutes` | `10` | 空闲超过此阈值且配置 alive_check 时检测会话。最小 1，对本机所有规则包生效，规则包里不能改；站点会话更短时的行为见 [规则包参考](conch-reference.md) 的「探活的时机」 |
| `engine.max_login_failures` | `3` | 正整数（`>= 1`）。连续登录失败后暂停该账号自动登录；只有测试登录成功才解除，失败不会清掉暂停 |
| `engine.mcp_max_concurrency_per_account` | `4` | 整数 1–32。每个 `(origin, conch, account)` 同时进行的上游 `tools/call` 上限。启动时读取，不热更新。排队也算进能力 deadline |
| `engine.connect_timeout_ms` | `15000` | 整数 1–600000。只作用于规则引擎建立 TCP 连接，步骤 `timeout_ms` 不缩短它。到点是 `UPSTREAM_ERROR`，message 为「连接上游超时：在 engine.connect_timeout_ms 内没有建立 TCP 连接」，不是 `TIMEOUT`。MCP 转发、MCP OAuth、同步、上报和引导仍是 10 秒，不读这个键 |
| `engine.body_idle_timeout_ms` | `5000` | 整数 1–600000。只作用于规则引擎里看起来会保持连接的响应：HTTP/1.1 且没有 `Connection: close`，或 HTTP/1.0 且有 `Connection: keep-alive`，并且没有 Content-Length、也不是分块编码。相邻两次读取的空闲到点就把已经读到的内容当作正文，开发追踪记 `body_ended_by_idle`，并打一行警告日志（方法、scheme、主机和端口；能拿到时再加规则包和能力。不含路径、查询、正文和请求头）。`Connection: close` 和没有 keep-alive 的 HTTP/1.0 一直读到对端关闭，仍受步骤 `timeout_ms` 或能力 deadline 约束。比步骤 `timeout_ms` 更短时按这里截断；步骤超时更短时仍是「步骤超时」。有长度或分块的正文不走这个计时 |
| `engine.max_header_line_bytes` | `65536` | 整数 256–1048576。响应头单行字节上限。规则 HTTP、MCP 转发和 MCP OAuth 共用 |
| `engine.max_header_count` | `500` | 整数 1–10000。响应头个数上限。同样三个客户端共用 |
| `files.ttl_seconds` | `3600` | 整数 `60–604800`（1 分钟到 7 天）。文件暂存区初始有效期；控制台「文件暂存区」写入 H2 `file_stage_settings`（schema 20）后优先于此项 |
| `files.max_file_bytes` | `52428800`（50 MiB） | 整数 `1024–1073741824`（1 KiB–1 GiB）。单文件大小初始上限；控制台落库设置优先 |
| `files.max_total_bytes` | `1073741824`（1 GiB） | 整数，须不小于 `files.max_file_bytes` 且不超过 `107374182400`（100 GiB）。暂存区总容量初始上限；控制台落库设置优先 |
| `files.upload_ticket_ttl_seconds` | `600` | 整数 `60–3600`（1 分钟到 1 小时）。MCP `_hermit__create_upload` 签发的一次性免 Key 上传票据有效期（纯内存，不落库） |
| `tls.system_trust` | `true` | 为 true 时，出站 HTTPS 在 JDK 默认信任库之外再合并操作系统信任库。false 只停用操作系统来源，JDK 信任库仍在。没有跳过证书校验的开关 |
| `tls.ca_dir` | `$HERMIT_HOME/trust/ca` | 附加 CA 目录。省略或空白用默认目录，启动时创建。相对路径相对 HERMIT_HOME。只读 `.pem`、`.crt`、`.cer`，坏文件跳过，不阻止启动 |

上游 OAuth 的访问令牌和刷新令牌不写在这份文件里。它们在凭证库的 `oauth_token` 字段，按 `(origin, conch, account)` 分开保存，由控制台登录写入。源站若还要客户端机密，在规则包里声明 `credentials.client_secret`，值仍进凭证库，不进 YAML。

完整配置示例：

```yaml
reef:
  url: https://reef.example.com
  token: '替换为Agent令牌'
  public_key: reef.pub
server:
  host: 127.0.0.1
  port: 7777
  # public_url: https://crab.example.com
sync: {interval_seconds: 300}
report: {enabled: true, interval_seconds: 1800}
capabilities:
  disabled: [legacy_oa.submit_leave]
aliases:
  /oa/todos: legacy_oa.list_todo
engine:
  capability_timeout_seconds: 60
  session_idle_minutes: 10
  max_login_failures: 3
  mcp_max_concurrency_per_account: 4
  connect_timeout_ms: 15000
  body_idle_timeout_ms: 5000
  max_header_line_bytes: 65536
  max_header_count: 500
mcp:
  allowed_origins: []
  direct_limit: 0
  max_output_bytes: 131072
files:
  ttl_seconds: 3600
  max_file_bytes: 52428800
  max_total_bytes: 1073741824
  upload_ticket_ttl_seconds: 600
tls:
  system_trust: true
  ca_dir: trust/ca
```

Crab 位于容器或反向代理后面、调用方看到的地址与监听地址不一致时，可取消注释并填写 `server.public_url`（同时作用于文件暂存区链接与 `/openapi.json` 的 `servers`）。`files` 段落为可选配置：当 H2 `file_stage_settings` 尚无记录时使用 `config.yml` 中的 `ttl_seconds` / `max_file_bytes` / `max_total_bytes`；在控制台「文件暂存区」页热修改并落库后，控制台设置优先于 `config.yml`（与 `report` 段落模型一致）。

此例的 disabled 项是路径格式示意，示例 Conch 中不包含 submit_leave。别名仍使用相同的 API Key、账号和能力权限；重启后读取新别名。

规则 HTTP、MCP 转发和 MCP OAuth 的连接池在借出闲置超过 2 秒的连接前，会先确认它还活着。这个间隔是固定的，不写在 `config.yml` 里。规则 HTTP 每个账号的连接池每分钟检查一次，关掉闲置超过 1 分钟的连接和已过期的连接；Cookie、登录状态不受影响，下一次调用重新建连，这个时长同样是固定的。GET、HEAD、OPTIONS 只有在这条连接已经完成过请求、又遇到对端没有响应或连接重置时，才换一条连接再试一次。新建立的连接上的重置不重试。POST 和其他方法、503 和超时都不重试。OAuth 仍关闭自动重试。

`mcp.allowed_origins` 是 `/mcp` 的额外 Origin 允许列表，默认空。每一项必须是绝对的 `http` 或 `https` 源站，不能带路径、查询、用户信息或片段；写错会拒绝启动。没有 `Origin` 头的客户端仍然允许。本机始终允许 `http://127.0.0.1:<实际监听端口>`、`http://localhost:<实际监听端口>` 和 `http://[::1]:<实际监听端口>`，以及 `http://<server.host>:<实际监听端口>`。`server.host` 为 `0.0.0.0` 或 `::` 时不把通配地址当成源站；从局域网浏览器打开时，把浏览器地址栏对应的源站写进这个列表。反向代理的 `https://` 源站同样写在这里。比较时忽略 scheme 和主机的大小写，80 和 443 可以省略。请求如何被拒绝见[接口参考](api.md)的 MCP 一节。缺 `Origin` 是否拒绝、以及 `initialize` 遇到不认识的 `protocolVersion` 是协商还是拒绝，由 `McpTransportPolicy` 里的两个常量决定，当前分别是允许和协商。`mcp.direct_limit` 默认 `0`（**强烈推荐保持默认 `0`**），合法范围 `0` 到 `500`；超出范围或非整数拒绝启动。保持默认 `0` 时 `/mcp` 始终使用恒定目录模式（`list_systems` / `search_capabilities` / `describe_capability` / `call_capability` / `call_write_capability` / `call_sensitive_capability`），`tools/list` 永不变动且声明 `capabilities.tools.listChanged: false`——不仅避免注入过多工具 schema，还能在实时订阅、更新、停用规则包或开关开发者模式时**保持大模型 Prompt Cache 前缀稳定不失效**；设为 `1` 到 `500` 时，可见能力数不超过该上限走直接工具模式，超过则切回目录模式，但每次规则包增减或更新都会改动 `tools/list` 并推送 `notifications/tools/list_changed`，会导致客户端 Prompt Cache 失效，仅建议在极少数不支持目录探索的定制客户端下启用。`mcp.max_output_bytes` 默认 `131072`（128 KiB），合法范围 `4096` 到 `10485760`（4 KiB–10 MiB），超出范围或非整数拒绝启动；用于控制单次 `/mcp` 业务能力调用（含 HTTP 能力与 MCP 转发能力）回传给大模型的文本字节上限，超限时自动把完整 JSON 存入当前调用 API Key 的文件暂存区并返回紧凑摘要、预览与下载链接（暂存失败时优雅降级为前缀预览，不把已成功的调用变成报错）。

## 内网 HTTPS

规则 HTTP、MCP 转发、MCP OAuth、Reef 同步、上报和引导探测共用一个 TLS 上下文。信任材料是 JDK 默认信任库、操作系统信任库，再加上 `tls.ca_dir` 里的证书。重新加载只替换这份快照，不重建客户端，也不清 Cookie。删掉信任锚时清掉 TLS 会话，并关掉 Apache 的空闲连接。`java.net.http` 没有公开的空闲连接池，会话失效是它能用的手段。

操作系统来源：Windows 读 `Windows-ROOT` 和 `Windows-MY` 里的 CA，macOS 读钥匙串里的 CA，Linux 读系统 CA 包（`/etc/ssl/certs/ca-certificates.crt`、`/etc/pki/tls/certs/ca-bundle.crt`、`/etc/ssl/cert.pem` 中第一个存在的文件）。加载失败只打一条警告，Crab 仍启动。`tls.system_trust: false` 不再读操作系统来源。

附加目录只接受 `.pem`、`.crt`、`.cer`（大小写不限）。一个文件可以有多张证书。单文件最大 64 KiB，最多 64 个文件、256 张证书。含私钥的文件整份跳过。不是 CA 的证书也可以当信任锚，加载结果会标成非 CA。坏文件单独跳过。启动时加载一次，不监视目录，也不按 AIA 下载中间证书。

没有 `insecure_skip_verify`，规则包里也不能关校验。连不上时错误码仍是 `UPSTREAM_ERROR`（超时仍走原来的超时分支），message 会说明是 DNS、拒绝连接、证书不受信任、缺中间证书、主机名不符、过期或其它握手失败。

旧协议（TLS 1.0/1.1）、已禁用的套件（如 3DES、RC4、静态 RSA、弱 DH）和过短的证书密钥（如 RSA 512）现在不连。改 `java.security` 不能让规则引擎连上这些站点：规则 HTTP、MCP 转发和 OAuth 走 Apache HttpClient，不用 JDK `java.net.http` 那一份协议开关。这类失败的 message 分别是「对方只支持 TLS 1.0/1.1 等旧协议，Crab 默认不连。」、「TLS 握手失败，常见原因是对方只提供已禁用的加密套件（如 3DES、RC4、静态 RSA、弱 DH）。」和「对方证书使用被禁的算法或密钥过短（如 RSA 512），需要换证书。」`handshake_failure` 不把套件说成唯一原因，客户端证书或曲线不匹配也会走到这句。DH 不满足算法约束时仍是「对方只提供已禁用的加密套件（如 3DES、RC4、静态 RSA、弱 DH）。」对方拒绝 SNI 时是「对方拒绝了 SNI 主机名，可改用 IP 或单标签名。」上游接受了连接但没有 HTTP 响应、或响应头超过长度或个数上限，也各有一句，不再并进「上游连接失败」。拒绝连接会写上对端地址；`localhost` 解析到 `127.0.0.1` 和 `::1` 时两处都会出现。开发追踪里的 `cause` 是根因类名加原文，并按凭证打码。同步 Reef 时，拒绝连接和这些原因用同一句说明；无法解析和超时仍是原来的「再次同步」句子。

容器入口用 curl 取 Reef 签名公钥。CA 目录里有证书时，把系统 CA 包和这些证书拼成临时 bundle，再传 `--cacert`（这个参数会替换 curl 的默认信任库，所以必须带上系统包）。没有附加证书时不传 `--cacert`。首次取公钥时通常还没有 `config.yml`，这时用 `$HERMIT_HOME/trust/ca`。已经有配置且写了 `tls.ca_dir` 时，用那个目录。

控制台「系统设置 → HTTPS 信任」使用 `/console/api/tls/*`，只接受控制台登录，API Key 和 MCP 不能加信任。`GET /console/api/tls/trust` 返回 `sources`（JDK、操作系统、CA 目录各一条，含张数）、`caFiles`、`trustedHosts` 和 `loadErrors`。导入是 `POST /console/api/tls/ca`，正文 `{name, pem}`：页面上的「选择文件」先在浏览器里读成 PEM，再走这一个接口。`name` 匹配 `[A-Za-z0-9_.-]{1,64}`，并且必须以 `.pem`、`.crt` 或 `.cer` 结尾，否则目录加载会忽略它。私钥、超过 64 KiB、超过 64 个文件或 256 张证书都会拒绝，不留下新文件。删除和 `POST /console/api/tls/reload` 之后重新加载。删掉一张 CA 或一条主机指纹时，清掉 TLS 会话并关掉 Apache 的空闲连接；正在用的连接会把当前请求做完。`java.net.http` 仍然没有公开的空闲连接池。

按主机信任记在 Crab schema 17 的 `tls_trusted_hosts`（`host` 与 `port` 主键，另有指纹、主题、颁发者、到期时间、登记时间和登记人）。升级不回填，最多 256 行，同一地址再次登记会替换。登记前必须先探测，或在最近一小时内的 TLS 失败里见过这张 leaf，指纹要一致。过期或尚未生效的证书不能登记。探测只允许已加载规则包（含 `driver: auth` 授权器）的 `base_url`、认证地址（`auth.origins`，含本机配置值）、MCP 上游地址、OAuth 端点与 `upstream.allowed_hosts`，以及 Reef 地址，避免拿控制台扫内网。`GET /console/api/tls/failures` 是内存里的最近失败，每个 `host:port` 一条，最多 32 条，重启即失。每次导入、删除、重新加载、登记和取消都写配置审计，并且这几项串行执行：`TLS_CA_ADDED`、`TLS_CA_REMOVED`、`TLS_RELOADED`、`TLS_HOST_TRUSTED`、`TLS_HOST_REMOVED`。导入和删除的 detail 除了文件名，还有文件里每张证书的主题和 SHA-256；删除前先读出证书。`crab trust` 命令不在这一轮。

`HERMIT_MASTER_KEY` 优先于 `data/master.key`。值必须是 Base64，解码后恰好 32 字节。非法值在启动时报可读原因（不是合法 Base64，或长度不是 32 字节），不会改用文件里的密钥，也不会只打印异常类名。未设置环境变量、也没有 key-file 时：数据目录还没有凭证密文、也没有保存了令牌的 Reef 连接档案（`reef_profiles` 的令牌用同一主密钥加密），才会创建 `data/master.key`（POSIX 0600）；已经有凭证或 Reef 连接档案令牌但主密钥文件缺失，则拒绝启动并且不生成新密钥，避免旧密文变成无法打开的 500 或 Reef 档案变成不可读。恢复原来的 `data/master.key` 后重启即可。确认放弃旧凭证时，删除 `data` 目录中的数据库后再启动，这时才按全新安装生成主密钥，然后重新填写账号凭证。已有合法主密钥但解不开已存凭证时，进程仍会启动并在日志里提示；账号 `needsConfiguration` 为 true，`credentialsUnreadable` 为 true，调用返回 `NOT_CONFIGURED` 和「凭证无法解密，需重新配置」。把该账号的凭证字段重新写一遍后恢复。库内部支持 key-file 参数，但当前 CLI 没有暴露该选项；`HERMIT_MASTER_KEY_FILE` 是容器入口脚本的复制功能，不是 Java 配置项。不要更换密钥后期待旧凭证仍能解密。

`HERMIT_CONSOLE_PASSWORD` 是可选的控制台口令。只在 Crab 库里还没有口令哈希时，于进程启动时写入一次；已经有哈希则忽略，避免每次重启都改口令。空字符串视为未设置。长度是 8 到 256 个字符。哈希是 PBKDF2-HMAC-SHA256（16 字节盐、210000 次、32 字节结果），比较用常量时间。明文和哈希都不写入 `config.yml`。容器入口同样不把这个变量抄进 `config.yml`，只把它留在进程环境里；空白值视为未设置。同一操作系统用户看得到这个环境变量，和 `HERMIT_MASTER_KEY` 一样。

忘了口令时先停掉 Crab，再执行 `crab console password`。新口令从终端、无终端时的 stdin，或 `--from-env` 读入，覆盖哈希，不需要旧口令。口令不能写在命令行参数里。已设置口令时，`crab debug status`、`crab debug on`、`crab debug off`、`crab debug run`、`crab debug trace` 和 `crab mcp refresh` 先用同样的方式核对；未设置时不询问。导入、凭证、API Key 等既有命令不查这口令。

未设置口令时，控制台仍只认回环地址和 `X-Hermit-Console: 1`，并可在控制台顶栏或「系统设置 → 运行与安全」直接在线首次启用口令（`POST /console/api/session/password` 仅传 `{next}`，成功后立即为当前浏览器签发会话 Cookie、同时对其他未登录访问生效）。已设置时，除 `GET /console/api/session` 和 `POST /console/api/session` 外，`/console/api/**` 还要 Cookie `hermit_console`（HttpOnly、`SameSite=Strict`、`Path=/console`，不加 `Secure`）。会话在内存中，自签发起 12 小时绝对到期，进程重启即失效。`POST /console/api/session/password` 体为 `{current, next}`，修改成功后清掉本进程的内存会话，所有浏览器需重新登录。`POST /console/api/session/password/clear` 体为 `{current}`，核对当前口令后删除口令哈希、清空会话并恢复本机回环免密访问（若进程仍设置了 `HERMIT_CONSOLE_PASSWORD` 环境变量，下次重启仍会按环境变量重新写入，彻底关闭需同时移除该变量）。15 分钟内累计 5 次失败后锁定；第 5 次失败会记下，锁定期间不再追加失败行，因此窗口不会被继续往后推。错误口令和锁定都是 401 `AUTH_FAILED`，message 为「口令错误」。没有 Cookie 或会话过期是 401 `AUTH_FAILED`，message 为「需要控制台登录。」。`/api`、`/mcp` 和 `mcp-stdio` 不认这张 Cookie，仍只认 API Key；其中 `crab mcp-stdio` 必需且仅从环境变量 `HERMIT_API_KEY` 读取 API Key（缺失时报错并退出 1，不接受命令行参数传 Key）。`index.html` 和静态资源仍只认回环地址；测试或打包自定义前端时可通过 JVM 系统属性 `-Dhermit.web.crab-root=<classpath资源前缀>` 覆写 Crab 控制台静态资源的 classpath 前缀（默认 `hermit-web/crab-console/`，资源必须位于 JVM classpath 中，不支持直接填本地磁盘目录或 `file:` URL）。

## Crab 容器配置

[Dockerfile.crab](../Dockerfile.crab) 将普通 jar 与运行时依赖打包，交给 [crab-entrypoint.sh](../deploy/crab-entrypoint.sh) 初始化。根 Compose 的 `client` profile 用于同机部署；[独立 Compose](../docker-compose.crab.yml) 用于另一台客户端。两者都使用 host 网络，将 `crab-data` 挂到 `/var/lib/hermit`，并固定监听 `127.0.0.1`。

| 环境变量 | 容器入口行为 |
| --- | --- |
| `HERMIT_HOME` | 两份 Compose 都设置为 `/var/lib/hermit` |
| `HERMIT_REEF_URL` | 与令牌一起设置时，同机 profile 自动设为 `http://127.0.0.1:${HTTP_PORT:-80}`，独立部署自行填写。已有 `reef-bootstrap.json`，或 URL 与令牌都未设置时，不再要求它 |
| `HERMIT_REEF_AGENT_TOKEN` | 与 URL 一起设置时必须非空白且与 Reef 相同，写入 `reef.token`。只设置 URL 或只设置令牌、又没有引导文件时拒绝启动。引导文件存在时不把环境变量里的令牌写进新生成的 config.yml |
| `HERMIT_REEF_ADMIN_USER` / `HERMIT_REEF_ADMIN_PASSWORD` | 仅在用环境变量首次生成 config.yml、且还没有公钥时登录 Reef 取公钥；不是 Crab 日常调用的凭据。已有引导文件时不登录。`HERMIT_REEF_URL` 必须是 `https://`，或 `http://` 加 `127.0.0.1`、`localhost`、`[::1]`；其它明文 HTTP 地址拒绝启动，因为中间人可以换掉公钥（规则的信任根）并看到管理员口令 |
| `HERMIT_REEF_PUBLIC_KEY_FILE` | 可选，容器内 PEM 文件路径；独立 Compose 传入此变量，同机 profile 需额外 override。Reef 只有内网明文 HTTP 时推荐用它 |
| `HERMIT_REEF_ALLOW_INSECURE_KEY_FETCH` | 可选。设为 `1` 才允许经远端明文 HTTP 登录取公钥，并打印一行警告。只在确认是可信内网时使用 |
| `HERMIT_CRAB_PORT` | 默认 7777，容器入口要求 1–65535 |
| `HERMIT_CRAB_INSTANCE_ID` | 可选 UUID；已有实例 ID 不同则拒绝覆盖 |
| `HERMIT_MASTER_KEY` | 非空时优先使用环境主密钥，Java 不再读取或生成 `data/master.key`；容器入口将空白值视为未配置。非法值由 Java 拒绝并说明原因 |
| `HERMIT_MASTER_KEY_FILE` | 未使用环境主密钥时，将挂载文件复制到 `data/master.key`；已有内容不同则拒绝覆盖。目标文件不存在且卷里已有凭证或 Reef 连接档案令牌时，Java 不会另造一把新密钥 |
| `HERMIT_CONSOLE_PASSWORD` | 可选（**默认 `docker-compose.yml` 与 `docker-compose.crab.yml` 未透传此变量**，使用 Compose 需通过 override 或自行在 `environment` 中补加）。仅当库中还没有口令哈希时，启动时哈希入库一次。不写入 config.yml。容器入口不把它抄进文件，空白视为未设置。过短或过长由 Java 拒绝启动，错误信息里没有口令 |
| `HERMIT_API_KEY` | 仅供 CLI `crab mcp-stdio` 桥接使用（必需且仅从此环境变量读取 API Key，缺失报错退出 1）；`crab serve` 服务端不读此变量 |
| `HERMIT_CHROME_PATH` / `HERMIT_BROWSER_PATH` | 可选，**仅适用于原生本机运行**（容器镜像基于 `eclipse-temurin:17-jre`，不含浏览器）。覆盖开发者模式「浏览器录制」自动探测到的本机 Chrome / Edge / Chromium 可执行文件路径（也可在控制台页面临时手填） |
| `HERMIT_FILES_TTL_SECONDS` / `HERMIT_FILES_MAX_FILE_BYTES` / `HERMIT_FILES_MAX_TOTAL_BYTES` / `HERMIT_FILES_UPLOAD_TICKET_TTL_SECONDS` | 可选（**默认 `docker-compose.yml` 与 `docker-compose.crab.yml` 未透传这四个变量**，使用 Compose 需通过 override 或自行在 `environment` 中补加）。首次生成 `config.yml` 时写入 `files` 段落（暂存文件初始有效期、单文件上限、总容量上限与一次性上传票据有效期）；控制台在 H2 `file_stage_settings` 写入后仍以控制台设置为准 |
| `HERMIT_CRAB_MANAGED` | 受控模式开关。`Dockerfile.crab` 默认在构建期设为 `true`（也可 `--build-arg HERMIT_CRAB_MANAGED=false` 覆盖）；独立可执行 fat JAR `hermit-crab-<version>-all.jar` 通过构建属性 `-Dhermit.crab.managed=true`（默认开启）写入 `META-INF/MANIFEST.MF` 的 `Hermit-Managed-Mode: true`，且当 Manifest 已写 `true` 时运行时不可通过环境变量或配置文件关闭。本地开发 classpath 与普通 jar 默认关闭。开启受控模式后，Crab 必须连接 Reef 并持有 Ed25519 签名的有效租约（默认离线宽限 8 小时，并强制校验 Reef 下发的最低 Crab 版本），未激活、版本过低、令牌被吊销、超时未联机或时钟倒拨时统一锁定业务与本地开发能力，仅保留控制台只读查看与连接 Reef。**上线顺序**：Reef 必须先升级到能签发带 `nonce` 租约的版本，再升级受控模式的 Crab；连着旧版 Reef（响应没有签名租约，或租约没有 `nonce`）的受控 Crab 无法激活或续期，会停在锁定状态，控制台租约状态的 `lastCheckError` 会写明原因。没有连接 Reef、只用本地包的 Crab 在受控模式下同样锁定，这类部署要用 `--build-arg HERMIT_CRAB_MANAGED=false` 构建镜像，或用 `-Dhermit.crab.managed=false` 构建 fat JAR |
| `TZ` | 两份 Compose 均默认设置为 `UTC` |

路径变量不会自动挂载文件，需要 Compose override 的只读 bind mount 或 `docker run --mount`。主密钥文件格式沿用 `data/master.key` 的 Base64 文本，不能填原始二进制密钥。

`$HERMIT_HOME/reef-bootstrap.json` 存在时，入口把该文件设为 POSIX 0600，不要求 `HERMIT_REEF_URL` / `HERMIT_REEF_AGENT_TOKEN`，也不为公钥做管理员登录。缺少 `config.yml` 时只写入 server、sync 和 report（上报间隔 1800 秒），不把环境变量中的 URL 或令牌复制进去。Java 启动时的 schema 24 行为为：仅在 H2 `reef_connection_state` 为空（全新实例或首次升级至 schema 24）时，才自动将其迁移导入为初始 `PROFILE` 连接档案并优先于 `config.yml` 里的 Reef 配置；库内已有连接状态后遵循库内记录（`CONFIG`/`PROFILE`/`DISCONNECTED`），后续变更须经控制台或 `crab reef import`。无论库内是否已有状态，磁盘上的损坏文件、非普通文件或超 64 KiB 文件仍会在启动校验阶段阻断启动。

URL 与令牌都已设置、且没有引导文件时，行为与以前相同：仅在缺少 `config.yml` 时初始化公钥和配置。先保留现有 `reef.pub`，其次复制指定公钥，否则用管理员登录取得 `/api/admin/signing-key`。从远端引导公钥需要可信的 HTTPS 连接；后续启动不自动轮换公钥。已有配置但缺少/损坏公钥时，应恢复可信公钥，不能期待脚本重新登录修复。新生成的 `report.interval_seconds` 为 1800。已有 config.yml 里的间隔不会被入口改写。

URL 与令牌都没设、也没有引导文件时，入口仍会启动。缺少 `config.yml` 时生成一份不含 `reef` 的配置，控制台之后可以导入引导文件。已经写过 `reef` 的旧 `config.yml` 会保留，Java 继续使用其中的 URL、令牌和公钥；入口只检查 `server.host` 与 `server.port`。

入口不会覆盖已有配置。环境变量提供了 URL 和令牌、且没有引导文件时，按整行文本检查 URL、token、host 和 port；手写 YAML 即使语义相同，缩进/引号不同也可能不通过。有引导文件，或两者都没设时，不再对照 URL 和 token 行。变更这些环境变量前停止 Crab 并备份实例目录；同步修改对应配置行，或备份并移走 `config.yml` 后让入口重新生成，再恢复自定义 aliases/engine 等选项。保留 `reef.pub`、`reef-bootstrap.json` 和 `data/`，不要为改配置删除数据卷。`reef.token` 还需与 Reef 同步变更。

## Reef 配置

除初始管理员环境变量外，使用 Spring 配置机制：命令行 `--hermit.reef.*`、配置文件或对应环境变量；默认值见 [application.yml](../hermit-reef/src/main/resources/application.yml) 和 [ReefProperties](../hermit-reef/src/main/java/dev/hermit/reef/config/ReefProperties.java)。`HERMIT_REEF_ADMIN_USER` 与 `HERMIT_REEF_ADMIN_PASSWORD` 直接读取 `System.getenv`，不走 Spring `--hermit.reef.*` 或 `application.yml`。

| 配置 | 默认/说明 |
| --- | --- |
| `hermit.reef.data-dir` / `HERMIT_REEF_DATA_DIR` | `./reef-data`，存数据库文件、包与密钥。未配置时用这个默认值。空串或纯空白在创建 `db`、`conches`、`keys` 之前拒绝启动，message 为 `hermit.reef.data-dir must not be blank`，不会把空串解析成进程工作目录 |
| `hermit.reef.agent-token` / `HERMIT_REEF_AGENT_TOKEN` | 默认空。空表示没有配置令牌；库里还有未吊销令牌时，Agent 请求用那些令牌。两者都没有时启动打一条警告，并拒绝所有 `/agent/**` |
| `HERMIT_REEF_ADMIN_USER` / `HERMIT_REEF_ADMIN_PASSWORD` | 直接读取 `System.getenv`（不走 Spring `--hermit.reef.*` 或 `application.yml`）。首次空库且两者同时非空时创建管理员；只设其一或均未设时不创建管理员并输出警告；已有管理员不重设口令 |
| `hermit.reef.jwt-ttl` | `8h`，须严格大于 0（≤ 0 拒绝启动）；JWT 有 60 秒时钟容差 |
| `hermit.reef.latest-crab-version` / `crab-download-url` / `crab-jar-file` | 默认空。空的 `latest-crab-version` 表示不提示升级；非空时必须是 semver。管理员也可在管理端「系统设置」页在线更新或清空「客户端最新版本提示」（落库 `hermit_site_settings`，立即生效且优先于此启动配置，同步作用于 `GET /agent/version` 与「下载 Crab」页推荐版本）。正式打包的 Reef JAR 默认已内置同版本独立可执行 Crab JAR（`BUNDLED`），开箱即可在「下载 Crab」页下载；管理员亦可在页面直接上传新版 Crab JAR 覆盖（保存在 `${hermit.reef.data-dir}/downloads/managed/`，仅保留当前与上一版本，支持一键回退或恢复内置默认，无需重启）。`crab-jar-file` / `HERMIT_REEF_CRAB_JAR_FILE` 仅接受 `${hermit.reef.data-dir}/downloads/` 下的 `.jar` 纯文件名（匹配 `[A-Za-z0-9._-]{1,128}`、无路径/斜杠/`..`、非符号链接）；配置该项后即锁定来源，文件缺失或非法时**不回退**管理员上传、目录扫描或内置默认包（直跳 `crab-download-url`，未配外部链接则返回 404），且锁定期间管理端上传/回退接口返回 409 `CONFLICT`。未配置 `crab-jar-file` 时的回退优先级：管理员页面上传 > 手动放入 `downloads/` 目录的 `.jar` > Reef 内置默认包 > `crab-download-url`（仅接受 http/https） |
| `hermit.reef.min-crab-version` / `HERMIT_REEF_MIN_CRAB_VERSION` | 默认空（不强制最低版本）。非空时必须是合法 semver，且当同时设置了 `latest-crab-version` 时不得高于后者。管理员可在管理端「系统设置」页在线修改或清空（复用 `hermit_site_settings`，无需重启）；低于该版本的受控模式 Crab 将被锁定并附带 `<reefUrl>/crab`（或 `crab-download-url`）提示手工更新 |
| `hermit.reef.offline-grace-hours` / `HERMIT_REEF_OFFLINE_GRACE_HOURS` | 默认 `8`（小时），合法范围 `1–720`。定义受控模式 Crab 离线无法连通 Reef 时的最长宽限期；管理员可在管理端「系统设置」页在线修改（复用 `hermit_site_settings`，立即作用于之后签发的 Ed25519 签名客户端租约） |
| `hermit.reef.author` / `HERMIT_REEF_AUTHOR` | 默认空。可选的默认作者署名，用于在 Reef 管理端登录页、侧边栏底部与右上角「关于 Hermit」弹窗展示。管理员也可在管理端「系统设置」页在线修改或清空（落库 `hermit_site_settings`，立即生效且优先于此启动配置；留空并保存会显式隐藏署名）。非空启动值去掉首尾空白后最多 64 个字符且不能含控制字符，超限或含控制字符拒绝启动 |
| `hermit.reef.report-retention-days` | `90`，范围 `1–3650`（越界拒绝启动），用于 `hermit_failure_reports` / `hermit_rollback_events` 的清理 |
| `hermit.reef.hourly-count-retention-days` / `audit-retention-days` / `alert-retention-days` / `issue-report-retention-days` | 长期数据保留天数，范围 `0–3650`（`0` 表示该表不自动清理，负数或超过 `3650` 拒绝启动）。默认值分别为：`hourly-count-retention-days: 365`（`hermit_hourly_counts`）、`audit-retention-days: 365`（`hermit_audit_log`，同时保留 `quiet-hours` 内的历史记录）、`alert-retention-days: 180`（仅清理已确认且超出 `dedup-hours` 窗口的 `hermit_alerts`，未确认告警永不清理）、`issue-report-retention-days: 180`（仅清理已关闭 `RESOLVED`/`WONT_FIX` 的 `hermit_issue_reports`，`OPEN` 报告永不清理） |
| `hermit.reef.retention-cron` / `HERMIT_REEF_RETENTION_CRON` | `0 0 3 * * *`。Spring 六段 cron（含秒），时区固定 UTC，默认每天 03:00。空白或无法解析的表达式拒绝启动。管理端「系统设置 → 数据保留与清理」展示当前生效策略并支持手动触发（`GET /api/admin/retention/policy`、`POST /api/admin/retention/purge`） |
| `hermit.web.reef-root` | 默认 `classpath:/hermit-web/reef-admin/`。前端开发或测试时覆写管理端静态资源根目录（如 `file:/path/to/dist/`） |
| `logging.pattern.level` | `%5p [%X{traceId}]`。请求处理期间 MDC 的 `traceId` 会出现在每条日志上，与响应里的值相同 |
| `spring.datasource.url` | 默认 `jdbc:h2:file:${hermit.reef.data-dir}/db/reef;MODE=REGULAR` |
| `spring.datasource.username` / `password` | H2 默认 `sa` / 空密码；部署 MySQL 时覆盖 |
| `spring.flyway.table` / `SPRING_FLYWAY_TABLE` | `hermit_flyway_schema_history`。Compose 的 Reef 服务写了同一环境变量，MySQL 与默认 H2 共用这张历史表 |
| `server.port` | Spring Boot 默认 8080 |
| `server.compression.*` / 反代上限 | 原生 Tomcat 与 Compose `deploy/nginx.conf` 均仅压缩静态资源（HTML/CSS/JS/SVG，Nginx 另含 XML，Tomcat ≥ 2KB），不压缩接口 JSON（避免带令牌响应被压缩）；Crab 由 Javalin 默认 gzip（≥ 1500 字节）。请求体上限：Reef Spring multipart 限制 `1MB`；`deploy/nginx.conf` 全局 `client_max_body_size 2m`，`/agent/submissions` 放宽至 `3m`（对应应用层 3 MiB 上限），`/api/admin/crab/upload` 放宽至 `64m` 并关闭请求缓冲（`proxy_request_buffering off`）与 `120s` 超时（`/api/admin/crab/download` 同样关闭响应缓冲与 `120s` 超时）；自建反向代理需保留对应例外 |

`hermit.reef.data-dir` 的空白检查发生在创建子目录之前，与 `ReefProperties` 使用同一句 `hermit.reef.data-dir must not be blank`。未设置该配置时仍是 `./reef-data`。

`latest-crab-version` 为空白时，`GET /agent/version` 不带升级提示。`min-crab-version` 与 `latest-crab-version` 的非空值均按规则包同一套 semver 解析：`1.2.3` 与 `1.2.3-alpha.1` 可以通过，`abc`、`1.2`、`v1.0.0` 和 `1.2.3+build` 会拒绝启动；当两者同时非空时要求 `min-crab-version <= latest-crab-version`。`offline-grace-hours` 必须是 `1–720` 的整数。

配置令牌归 id 最小的 `ADMIN`（含已禁用的账号）。该账号已禁用，或这个配置值的 SHA-256 已在 `hermit_voided_config_tokens` 里，令牌都不再通过。禁用这个管理员会写入当前值的摘要；重新启用不删这行，配置值不变则仍然 401。管理端 `POST /api/admin/tokens/config/revoke` 写入同一张表。把 `HERMIT_REEF_AGENT_TOKEN` 改成另一个非空字符串后，新值可用，旧值仍 401。只把这个管理员降成 `USER`、且没有作废当前值时，归属改到下一个 id 最小的 `ADMIN`，原值仍可用。禁用用户会吊销他名下未吊销的库内令牌，重新启用不恢复。库内令牌的明文只在 `POST /api/admin/tokens` 的响应里出现一次，丢失后吊销再签发。Reef 保存 SHA-256 十六进制，`token_prefix` 是明文的前 12 个字符。同一（令牌，实例）60 秒内只更新一次 `last_used_at` 和 `hermit_crab_instances.last_seen_at`，节流表在进程内存里，重启后重新计。这 60 秒内不会把实例行改到另一个用户；换一把令牌会。同一 `instance_id` 只留最后一次写出的用户。实例上的 `crab_version` 最长 32 个字符，上报里更长的版本只在这一列截断。

启动警告只在配置令牌为空白，并且 `hermit_agent_tokens` 里没有 `revoked_at IS NULL` 的行时出现。已经吊销的行不算可用令牌。已经作废的配置值仍然算「配置了令牌」，不会因此触发这条警告；Agent 请求会 401，直到改成新值或另有未吊销的库内令牌。`docker-compose.yml` 里 Reef 的入口仍会在 `HERMIT_REEF_AGENT_TOKEN` 去掉空白后为空时直接退出；那是容器入口的检查，Java 进程本身允许只靠库内令牌启动。

Flyway `V6__users_and_agent_tokens.sql` 给 `hermit_admin_users` 增加 `role`（已有行默认为 `ADMIN`，检查约束 `ck_hermit_admin_users_role` 只允许 `ADMIN` / `USER`），并新建 `hermit_agent_tokens`、`hermit_crab_instances`。失败报告、小时计数和版本切换各增加可空的 `owner_user_id`。没有外键。`V7__voided_config_tokens.sql` 新建 `hermit_voided_config_tokens`，只存配置令牌的 SHA-256 和作废时间。`V8__admin_token_version.sql` 给 `hermit_admin_users` 增加 `token_version`（非空默认 0），修改口令或由管理员重置口令时加一，让旧 JWT 立即 401（不含 `tv` 的旧令牌按 0 处理）。`V9__notices_and_submissions.sql` 新建 `hermit_announcements`（公共公告）与 `hermit_conch_submissions`（独立规则审批单，YAML 原文落在 `submissions/<id>/conch.yaml`，避免 MySQL `TEXT` 64 KiB 限制），两张表从空开始、不影响存量数据。`V10__conch_auth_use.sql` 给 `hermit_conch_versions` 增加可空列 `auth_use` 与索引，存量行是 NULL。`V11__site_settings.sql` 新建 `hermit_site_settings` 保存管理员在页面配置的站点与客户端策略设置（作者署名、客户端推荐/最低版本与离线宽限小时数），从空开始、不影响存量数据。`V12__store_metrics_and_issue_reports.sql` 新建 `hermit_conch_pull_instances`（按 `(conch, instance_id)` 去重记录独立拉取客户端与最近拉取版本，不因退订扣减）与 `hermit_issue_reports`（Crab 控制台用户主动上报的脱敏故障报告），两张表从空开始、不影响存量数据。`V13__conch_icons.sql` 新建 `hermit_conch_icons` 并在审批表补可空图标摘要列；`V14__conch_owners_and_readmes.sql` 新建 `hermit_conch_owners` 与 `hermit_conch_readmes` 并在审批表补可空说明摘要列；`V15__retention_indexes.sql` 仅补充登录失败时间、小时统计时间、告警确认/去重与已关闭故障报告解决时间五组索引（兼容 H2 与 MySQL 8.4），不影响存量数据。已经跑过旧迁移的库启动时补这些对象，不必为 V6–V15 重建。V1–V4 的就地改写仍然要求重建更早的库，见下面。

Tide 配置位于 `hermit.reef.tide`：

| 键 | 默认 |
| --- | --- |
| `new-version-min-calls` | 20 |
| `regression-delta` | 0.20 |
| `no-baseline-failure-rate` | 0.50 |
| `baseline-window-days` | 7 |
| `surge-window-minutes` / `surge-min-count` | 15 / 10。按 Reef 收到失败明细的时间（`received_at`）落在最近 `surge-window-minutes` 内计数，不看 Crab 端发生时间；Crab 默认每 `report.interval_seconds`（1800 秒）才批量上报一次，同一批里早发生的失败也会算进去。发生时间早于 2 小时（窗口比 2 小时长时取窗口长度）的补报不计入突增 |
| `quiet-hours` / `dedup-hours` | 24 / 6 |
| `webhook-url` | 空。空字符串不推送。非空时协议必须是 `http` 或 `https`，并且必须是带主机名的合法 URI；`ftp://`、没有协议、`https://`、`https://bad host/hook`、`http://:80/x` 这类值拒绝启动，异常信息点名 `hermit.reef.tide.webhook-url` |
| `evaluate-cron` | `0 */5 * * * *`，Spring 六段 cron（含秒），时区固定 `UTC`，默认每 5 分钟评估 |

启动时校验这些数。`new-version-min-calls`、`baseline-window-days`、`surge-window-minutes`、`surge-min-count`、`dedup-hours` 必须 ≥ 1，写成 0 或负数会拒绝启动，异常信息带对应配置键。`regression-delta`、`no-baseline-failure-rate`、`quiet-hours` 必须 ≥ 0；负数拒绝，0 合法。`quiet-hours=0` 表示没有发布静默。静默看最近的发布时间，也看历史审计里 `action='ROLLBACK'` 的旧行。新的管理操作不再写 `ROLLBACK`。

具体阈值比较和发布静默以 `AlertService` 为准。去重按 `(kind, conch, conch_version)`，窗口从告警 `created_at` 起算 `dedup-hours`。窗口内已有告警（不论是否已确认）就不再新建，也不再发 webhook。确认不重新计时，也不把剩余时间清掉。失败次数在窗口内继续上涨不会提前再报。`created_at` 早于或等于 `now - dedup-hours` 之后，条件仍然成立才新建下一条并再次通知。未确认但已超出窗口的旧告警同样不再抑制。

`webhook-url` 为空白时不发送。非空值的协议必须是 `http` 或 `https`（忽略大小写），例如 `https://hooks.example/tide`。还要能按 URI 解析并带主机名。`ftp://example`、`example.com`、`https://`、`https://bad host/hook` 和 `http://:80/x` 会拒绝启动，异常信息包含 `hermit.reef.tide.webhook-url`。

Webhook 在新建告警并提交后 POST JSON，字段为 `id`、`kind`、`conch`、`version`、`detail`、`createdAt`、`adminUrl`。`id` 是 `hermit_alerts` 主键。`adminUrl` 是管理端告警页路径。Reef 自身没有对外源站配置：Crab 的 `reef.url` / `HERMIT_REEF_URL` 只存在于 Crab，不会传进 Reef，因此这里只写相对路径 `/alerts`。接收方按自己打开 Reef 的源站拼接，例如源站是 `https://reef.example` 时链接为 `https://reef.example/alerts`。超时 5 秒，失败只记日志，不重试，不影响告警落库。没有独立持久化重试队列。

### Compose 公共环境变量

| 环境变量 | 说明 |
| --- | --- |
| `HTTP_PORT` | 宿主机映射到 Nginx 的端口，默认 `80`；同机 `client` profile 的 Crab 同步以此端口访问 Reef |
| `MYSQL_PASSWORD` / `MYSQL_ROOT_PASSWORD` | Compose MySQL 的 `hermit` 库用户密码与 root 密码（`reef` 复用 `MYSQL_PASSWORD` 连接库），生产必须替换 `.env.example` 示例值 |
| `JAVA_TOOL_OPTIONS` | JVM 启动附加参数；`docker-compose.yml` 中 `reef` 默认设为 `-Xmx512m` |
| `TZ` | 容器时区；`docker-compose.yml` 与 `docker-compose.crab.yml` 中的 `reef` 与 `crab` 均默认设为 `UTC` |

## 数据目录与备份

```text
Reef data-dir/
  db/                    # 默认 H2（使用 MySQL 时数据库在外部）
  keys/signing.key       # Ed25519 私钥（0600，启动时与 signing.pub 验签核对配对）
  keys/signing.pub       # 对应公钥（0644；仅有崩溃残留公钥且无私钥时自动清理重建）
  keys/jwt.secret        # JWT HMAC 密钥（恰好 32 字节，0600）
  conches/               # 上传 YAML 与发布包
  submissions/           # 规则审批单 YAML（submissions/<id>/conch.yaml）
  downloads/             # 可选：手工放置或管理员通过页面上传的 Crab JAR 覆盖版本（downloads/managed/ 仅保留当前与上一版）

Crab HERMIT_HOME/
  config.yml
  reef-bootstrap.json    # 可选。仅在 H2 reef_connection_state 为空时自动导入为初始 PROFILE；已有状态后遵循库内记录，损坏仍阻断启动
  reef.pub               # 示例公钥位置，路径可自定
  data/crab.mv.db
  data/master.key        # 使用环境主密钥时需另行保管该密钥
  data/instance-id
  data/files/            # 文件暂存区（含 multipart-tmp/），不进数据库，重启清空、到期删除
  conches/<conch>/current   # 已安装版本指针；订阅记录在 H2，不在此目录
  conches/<conch>/<version>/
  local-conches/          # 本机未签名规则，文件名 {conch}.yaml；启动加载，reload 与目录对齐
  trust/ca/               # 附加 CA，默认目录；tls.ca_dir 可以改到别处
  logs/                 # 预留目录；调用日志实际存 H2
```

Reef 的 `keys/jwt.secret`（32 字节）与 `keys/signing.key`/`keys/signing.pub`（启动时验签核对配对，若仅存在崩溃残留公钥则等待并发写入后清理重建）均强制要求 POSIX 文件系统权限（私钥与 JWT 密钥 0600），拒绝符号链接与非普通文件，并发初始化使用临时文件加硬链接原子发布，不覆盖已有密钥。

规则包订阅是 Crab H2 表 `subscriptions`（schema 8）里的行，不是 `config.yml` 的字段。新装 Crab 不订阅任何包。`conches/<conch>/current` 仍表示已安装版本。

schema 10 给 `idempotency` 增加可空列 `body_sha256`（原始请求体的 SHA-256，小写十六进制）。schema 11 给 `call_logs` 增加 `channel`，旧行默认 `HTTP`。两列分属两张表，所以没有并进同一次迁移。`channel` 是调用入口（`HTTP` / `MCP` / `CONSOLE`），`source` 仍是规则包来源（`LOCAL` / `REEF`）。调用记录列表不传 `limit` 时返回 100 条，最多 500 条。控制台调用记录页与概览页均显式传 100；CLI 没有这条列表。

schema 12 删除 `pinned_rollbacks`。判断依据是版本 12 这一行是否已经记下，不看 `MAX(version)`，因此已经记下更高号码、却没有版本 12 的库启动时仍会删表。版本 3 里创建这张表的语句不改写：新库先建再删。规则失配不再切换版本。`mismatch_streak` 还在，不再写入。`rollback_queue` 仍上报版本变化；手动更新成功且上报开启时 reason 为 `MANUAL_UPDATE`。

schema 13 增加 `report_settings`（`id`、`enabled`、`interval_seconds`、`updated_at`）。判断依据是版本 13 这一行是否已经记下，不看 `MAX(version)`。没有 `id = 1` 的行时，`report.enabled` 与 `report.interval_seconds` 仍来自 config.yml。控制台 PUT 写入这一行后覆盖配置文件，并在本进程立即生效。关闭上报不清空 `report_queue` 或 `rollback_queue`。

schema 14 增加 `console_password`（一行：`id`、`salt`、`hash`、`iterations`、`updated_at`）和 `console_login_failures`（只有 `failed_at`）。判断依据是版本 14 这一行是否已经记下，不看 `MAX(version)`，也不改 1–13 的语句。口令不在 `config.yml`。没有 `id = 1` 的行表示尚未设置口令。

schema 15 增加 `dev_traces`（`trace_id`、`origin`、`conch`、`account`、`action`、`created_at`、`expires_at`、`body`）。判断依据是版本 15 这一行是否已经记下，不改 schema 14 的语句。`body` 是已经脱敏的 JSON，不进 `config.yml`，也不上报 Tide。单步正文截断到 256 KiB，整条截断到 2 MiB。`Cookie`、`Set-Cookie`、`Authorization`、`Proxy-Authorization`、`Mcp-Session-Id` 整头不入库。

schema 16 增加 `session_login`（`origin`、`conch`、`account`、`ciphertext`、`updated_at`，主键是前三列）。判断依据是版本 16 这一行是否已经记下，不改 schema 15，也不改 `schema/crab-v15.sql`。升级不回填。密文是一个账号的登录快照，AAD 字段是 `login`，和 Cookie 的 `session` 分开。空快照不插行。解密失败只删这一行。不进 `config.yml`，也不进 `config_audit`。

schema 17 增加 `tls_trusted_hosts`（按主机和端口记录站点证书指纹，见上方「内网 HTTPS」），空表启动，不回填。schema 18 增加 `conch_switches`（`conch`、`disabled`、`updated_at`，本机整包停用开关），空表启动，存量规则包保持启用。schema 19 增加 `conch_active_origin`（`conch`、`origin`、`updated_at`，记录同名本地包和正式包哪一份生效），空表启动，没有记录时正式包生效。schema 20 增加 `file_stage_settings`（单行 `id = 1`：`ttl_seconds`、`max_file_bytes`、`max_total_bytes`、`updated_at`），空表启动，未写入时使用 `config.yml` 的 `files` 配置（均未配置时默认有效期 1 小时、单文件 50 MiB、总容量 1 GiB）；暂存文件本身存在 `$HERMIT_HOME/data/files`，不进数据库，重启清空。schema 21 增加 `identities`、`identity_members`、`identity_sessions`（共享身份与共用 Cookie 密文），空表启动，不回填。schema 22 给 `idempotency` 增加 `api_key_id VARCHAR(64) NOT NULL DEFAULT ''` 并重建联合主键 `(origin, conch, account, action, api_key_id, "key")`，存量行回填空串、不与真实 Key 请求碰撞并按原 TTL 过期。schema 23 增加 `auth_bindings`（业务包账号绑定的授权器账号及确认时的 `base_url`），空表启动，不回填。schema 24 增加 `reef_keys`、`reef_profiles`、`reef_connection_state` 与 `official_conch_sources`（已信任 Reef 公钥、AES-256-GCM 加密的多 Reef 连接档案、显式连接/断开状态及正式包来源公钥指纹），四张表空表启动、DDL 不回填，运行时按已有引导文件或配置自动登记。schema 25 增加 `engine_settings`（单行运行参数覆盖表，当前保存控制台热修改的 `capability_timeout_seconds`，空表启动、不回填，无记录或列为 NULL 时沿用 `config.yml`）。schema 26 给 `idempotency` 增加可空的 `mcp_payload BLOB`（密文存 `driver: mcp` 能力上游 `tools/call` 完整结果，仅在 HTTP 信封还原不出原结果时写入，存量行是 NULL、不回填，回放时仍按信封还原并按原 TTL 过期）。schema 27 增加 `client_lease`（单行 `id = 1`，保存受控模式下已通过 Ed25519 验签的 Reef 客户端租约元信息与单调本机时钟高水位 `max_seen_local_at`，不含令牌或秘密，空表启动、不回填）。这些步骤同样按各自版本号是否已记下执行，不改写之前的步骤和 `schema/crab-v15.sql`。

小时成功/失败计数和失败明细先留在内存。每 30 秒、每次发送前，以及进程正常关闭时，一起写入 H2。批次为空时不向 Reef 发 HTTP。发送的小时统计是合并后的全量，不是增量。异常退出可能丢掉尚未刷盘的最近 30 秒计数，以及还在内存里的失败明细。回滚事件仍在入队时立即写入 H2。导入的 Reef 令牌和 config.yml 里的令牌都会进入脱敏用的已知秘密列表（长度至少 4，并包含其 URL 编码）。签名校验和公钥信任根不变：已安装的正式包在下载时用当前 Reef 公钥验签，离线断开或切换至其他公钥的 Reef 后仍按其在 `reef_keys` 中记录的原来源公钥验签加载，且同步与 Tide 上报仅限签名公钥匹配当前活跃 Reef 的正式包。

`local-conches/` 只放这一台机器的未签名规则。文件名是 `{conch}.yaml`，不递归，不跟随符号链接。进程启动时加载；`crab local reload` 或 `POST /console/api/local-conches/reload` 让目录里的增删改生效。单个文件上限 1 MiB。控制台上传还受现有请求体上限（1_000_000 字节）约束。允许与已订阅或已安装的正式包同名导入；两份各自保留账号、凭证和配置，导入后原来生效的正式包继续生效，可通过控制台或 `POST /console/api/conches/{conch}/source` 切换生效来源。解析失败、读失败或文件名与包名不符时不另存上一份，该包不能调用；合法文件名仍留在 `GET /console/api/local-conches` 和 `crab local list`，删掉后才能不经确认再导入。控制台同名覆盖要 `confirm=true`，CLI 要 `--replace`。加载和 reload 跳过以 `.` 开头的目录，所以 `local-conches/.history/` 里的备份不会被当成规则包。每次覆盖前把上一份复制进去。正在使用的 `{conch}.yaml` 不占名额，`.history` 里每个包只保留最近 2 份（连当前一共 3 份）；多出来的在写入时、同一把锁里删掉最旧的，启动和 reload 也修剪。和当前内容相同的保存不进历史，回退后被取回的那一份不再留在历史里。`crab local history` 和 `crab local restore` 可以查看和回退仍保留的那几份。开发者模式下，同源、同认证且未绑定共享身份或正式授权器的 `hermit_dev__save_local` 可以直接覆盖并保留已有的本地授权器绑定；需要确认而客户端不能 elicitation 确认时，要到控制台确认待覆盖，不要换包名。控制台确认或客户端 elicitation 确认时可以勾选「本次开发者模式内不再询问」（仅对已绑定正式授权器的同源同授权器迭代，或未绑定共享身份/授权器的目标变化生效；一旦已绑定共享身份、新增/更换/移除授权器、扩大本地授权器 `auth.origins`/`allow_hosts`，或对已绑定授权器的包扩大目的地/触发自动解绑，即便有免确认授权也仍须重新确认）。这项授权按包名记在内存里，没有全局开关，也没有新的 schema 或规则字段；自动写入时仍做校验、大小、摘要和路径检查，并写历史。审计种类是 `LOCAL_CONCH_AUTO_APPROVED`，详情有 `autoApproved` 和 `grantedBy`（控制台勾选记控制台 actor，客户端弹窗勾选记 `mcp_elicitation`）。提交这次覆盖的 actor 仍是原来的调用方。关掉开发者模式、24 小时到期、在控制台撤销，或进程重启，授权都消失。`Authorization: Bearer` 或 `X-Hermit-Key`、MCP 参数和 CLI 不能创建或撤销。文件从目录消失则卸载，不再留下坏包记录。

Reef 业务表、索引、唯一约束和检查约束都以 `hermit_` 开头，Flyway 历史表是 `hermit_flyway_schema_history`。V1–V4 在发布前就地改写，没有把旧表改名的迁移。V1 在投产前还给 `hermit_admin_login_failures` 补了自增主键，生产执行的就是这一版 V1–V7。之后一律新增迁移（V8 `admin_token_version`、V9 `notices_and_submissions`、V10 `conch_auth_use`、V11 `site_settings` 新建 `hermit_site_settings`、V12 `store_metrics_and_issue_reports` 新建 `hermit_conch_pull_instances` 与 `hermit_issue_reports`），已执行的迁移不再改动，生产升级不需要重建库。投产前用旧 V1 建的开发库启动时会报 V1 校验和不一致，只能重建：删除 `reef-data/db` 下的 H2 文件，或删除并重建 Compose 的 MySQL 卷 `reef-mysql`。`reef-data` 里的 `keys/` 和 `conches/` 可以留下；整卷删除会同时丢掉密钥和已发布包。Crab 的 `crab-data` 不在这次变更里。

之后的升级要一致备份数据库、conches、keys。Compose 的 `reef-mysql` 与 `reef-data` 分别保存 MySQL 与 `/data`，升级必须保留两个卷。容器 Crab 的 `crab-data` 保存整个实例目录；要同时备份外部主密钥（如有），不能只备份数据库。实际卷名通常带 Compose 项目前缀，切换部署目录/项目名时要核对卷，避免意外创建新实例。恢复主密钥、公钥和实例 ID 时保持对应关系。H2 文件复制前停止所属进程，MySQL 使用数据库一致性备份；恢复应先在隔离实例验证。本次审计未实际做生产备份恢复演练。

保留策略：Crab 调用/步骤日志 30 天、幂等响应 24 小时、配置审计 180 天，启动及每小时清理；debug 状态 24 小时自动过期。关掉开发者模式，或这次到期，会立刻删除全部 `dev_traces`。保留任务再删 `expires_at` 已过的追踪。`call_logs` 仍按 30 天清理，不随开关删除。Reef 每日 UTC 03:00（北京时间 11:00，可配 `hermit.reef.retention-cron`）及管理员在「系统设置 → 数据保留与清理」手动触发时，按配置清理过期失败报告/回滚事件（默认 90 天）、锁定窗口外登录失败记录（15 分钟）、Tide 小时统计（默认 365 天，0 关闭）、管理审计日志（默认 365 天，0 关闭）、已确认告警（默认 180 天，0 关闭，未确认不删）与已关闭故障报告（默认 180 天，0 关闭，`OPEN` 不删）。Crab 本机小时统计队列在发送成功后自动清空，没有独立长期保留表。Crab 的 `config_audit` 可以由 `GET /console/api/audit` 和 CLI `audit list` 读取，内容限于操作者、动作、origin、Conch、账号、时间和字段名，不含凭证或配置值；超过 180 天的记录会在启动及每小时清理。

## 部署边界

- Compose 默认 Nginx 仅 HTTP，部署到不可信网络前配置 HTTPS 入口；管理员口令、JWT、Agent token 需要传输保护。
- Crab 控制台按连接回环地址授权，并要求 `Host`（以及带了的 `Origin`）是 `localhost`、`127.0.0.1` 或 `[::1]`，挡住 DNS rebinding：恶意网页把自己的域名解析到 127.0.0.1 后，浏览器发来的 `Host` 仍是那个域名。端口不比较，`ssh -L 9000:127.0.0.1:7777` 后访问 `http://localhost:9000/console/` 仍可用；用自定义主机名访问控制台会是 403。`/openapi.json` 的回环无 Key 兼容分支同样校验 `Host`/`Origin` 为回环名字，不满足时按远端处理返回 401（带有效 API Key 仍按 Key 范围返回）。不能将 `/console/**` 无保护转发到公网，回环反向代理会改变实际来源的信任含义。
- 仓库 Crab 容器方案按 Linux host 网络使用；不应改成普通端口映射来绕过控制台的回环校验。macOS/Windows 可直接运行 Java，本次未验证 Docker Desktop 网络行为。
- Reef 的配置令牌是可选的共享令牌，另外每个用户可以签发自己的 Agent 令牌。实例 UUID 是标识，不能替代鉴权；Crab 的身份是用户加上 `instanceId`。
- 规则签名证明发布来源与完整性，不证明规则业务正确；上线新规则仍要针对老系统验收。
- `config` 的 `type: secret` 会被校验拒绝；秘密必须放 `credentials`。

## 排障

| 现象 | 检查 |
| --- | --- |
| 构建提示 release 17/类版本不支持 | `JAVA_HOME`、`java -version`、`./mvnw -version` |
| Crab classpath 找不到本项目依赖 | 先 `install` web/common/crab 依赖链，不能仅 package |
| 页面是占位页 | 是否使用 web.skip；不带该参数重新构建 |
| Reef 登录成功但 Crab 同步 401 | Reef token 是否非空，Crab `reef.token` 是否匹配 |
| Agent 请求 400 | 是否有合法 UUID 格式的 `X-Hermit-Instance` |
| Crab 已监听但没有 Conch | 公钥、网络、同步报告；首次同步后台执行 |
| Crab 容器提示配置不一致 | 环境变量与持久化 config.yml 的 URL/token/host/port 行是否一致；入口按文本检查 |
| Crab 容器首次获取公钥失败 | 可信 Reef 地址、管理员凭据/锁定、网络；或改用已挂载的可信 PEM 公钥 |
| `NOT_CONFIGURED` | 默认账号、必填凭证和配置是否齐全；也包括主密钥对不上、凭证无法解密 |
| 启动提示主密钥文件缺失 / 凭证无法解密 | 恢复原来的 `data/master.key` 或原来的 `HERMIT_MASTER_KEY`。确认放弃旧凭证时删除 `data` 里的数据库后再启动，全新安装才会重新生成主密钥 |
| `ACCOUNT_NOT_FOUND` | 请求点名账号是否存在，是否有默认账号 |
| `AUTH_FAILED` / 暂停登录 | 老系统凭证、验证码等变化；修正后测试登录成功才恢复 |
| 新版本没有装上 | 同步只刷新目录。已安装的包要手动 `update`。同时看 `min_crab_version`、Reef 是否停用、默认账号是否缺新增必填凭证 |
| CLI 报数据库占用 | serve 已持有 H2；使用本机控制台 API 或停止 serve 后操作 |
| 启动打印 `database operation failed` 和下一行路径 | 看下一行根因。Windows 盘符路径应是 `C:/...`，不能是 `/C:/...`。数据目录路径含分号时，这一行是「数据目录路径含有分号，无法打开本地数据库。」，不会去连 H2 |
| `RULE_MISMATCH` | 通过 traceId 查步骤信息，核对页面选择器/输出。已安装版本保持不动，用更高版本修复后再手动更新 |
| `SESSION_EXPIRED` 反复出现，或调用时快时慢 | 概览页有没有「访问同一网站或同一个认证中心的两个规则包可能在互相顶掉登录：」。有的话，网站多半同一账号只允许一个会话：可在控制台「授权与身份」页将相关账号绑定到同一个**共享身份**（共用 Cookie、HTTP 客户端与账号锁），或使用**可复用授权器（`driver: auth`）**统一登录并由业务包通过 `auth.use` 复用；若不适合共用会话，则让两个包使用不同的网站账号，或只保留一个包 |
| 上游 HTTP 400，或会话 401/403 | 分别是 `INVALID_INPUT` 与 `SESSION_EXPIRED`。核对参数或凭证；页面结构变化才是 `RULE_MISMATCH` |

Reef 日志：`docker compose logs -f reef` 或 Java 进程输出。Crab 日志查看进程输出与控制台调用详情；同机容器用 `docker compose --profile client logs -f crab`，独立容器用 `docker compose -f docker-compose.crab.yml logs -f crab`。不要把敏感配置直接附入问题报告。
