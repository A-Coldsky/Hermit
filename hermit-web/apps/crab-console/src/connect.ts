/**
 * 发给 Agent 的接入说明：让它自己把 Crab 加进 MCP 配置，Key 留占位符，最后告诉用户 Key 填在哪里。
 * 具体能力的说明在 MCP 里。不含 Key 明文。
 */
export function connectPrompt(endpoint: string): string {
  return [
    '请帮我把 Hermit Crab 接入为你的 MCP 服务，之后用它提供的工具访问内部系统。',
    '',
    '一、配置',
    `1. 在你的 MCP 配置里新增一个服务，名字用 hermit，地址是 ${endpoint}，请求头是 Authorization: Bearer <API Key>（静态 Bearer Key 认证，不需要 OAuth）。请按你自身客户端的远程 Streamable HTTP 原生格式配置，不要把显示名 "Streamable HTTP" 原样填进 type 字段：`,
    '   - Claude Code：JSON 中保留 "type": "http"（或用 claude mcp add --transport http）；',
    '   - OpenCode：写在 opencode.json / opencode.jsonc 的 mcp.servers.hermit（OpenCode v1 为 mcp.hermit，注意外层不是 mcpServers），"type": "remote"，并务必加上 "oauth": false 关闭 OAuth 探测；若曾出现 OAuth 报错，先清理该服务旧缓存（如 opencode mcp logout hermit）；',
    '   - Codex CLI：在 ~/.codex/config.toml 中配置 [mcp_servers.hermit]（url 与 http_headers 或 bearer_token_env_var）；',
    '   - Cursor：在 mcp.json 的 mcpServers.hermit 中填写 url 与 headers。',
    '2. Key 的位置先原样写占位符 <API Key>。不要向我索要 Key，也不要让我把 Key 发到对话里。',
    '3. 你能修改自己的配置就直接改；不能改，就给我完整的配置内容，并说明要放到哪个文件或哪个设置页。',
    '4. 写完配置后先停下来，明确告诉我三件事：配置写在哪个文件（完整路径）；占位符 <API Key> 在其中的哪个位置；我替换后需不需要重启或重新加载才生效。在我到 Crab 控制台的「API Key」页创建 Key 并替换占位符之前，不要拿占位符测试连接，也不要发起 OAuth 登录。',
    '',
    '二、接入后',
    '1. 先看 tools/list。默认是目录模式，固定提供 list_systems、search_capabilities、describe_capability 和按类别区分的调用工具（只读 Key 只会出现 call_capability；读写 Key 还会有 call_write_capability 和 call_sensitive_capability）：先用 list_systems 看有哪些规则包，再用 search_capabilities 找能力，用 describe_capability 看参数、示例和类别，最后用它返回的 callWith 指明的工具调用——只读用 call_capability，会修改数据用 call_write_capability，敏感操作用 call_sensitive_capability（调用前先向我说明要做什么和参数，我同意后再调用）。若 describe_capability 返回 supportsIdempotencyKey 为 true，特别是敏感写操作，强烈建议首次调用就主动生成一个唯一随机 idempotencyKey（如 UUID）传入，防止超时断连、并发误触或重试导致重复提交（超时断连或控制台强确认批准后重试时原样复用同一键；已收到失败结果要重新执行或发起全新操作必须换新键，切勿复用固定常量）。',
    '2. 注意命名与通道：客户端在会话内可能会在工具名前自动加上服务前缀（如 hermit_list_systems、mcp__hermit__call_capability），但协议原始工具名与传给 name 参数的能力名（形如 规则包__能力）都不带服务前缀；目录模式下所有能力都必须经目录工具调用，不能绕过目录工具直调能力名，也无需另写脚本直连 /mcp。',
    '3. 当这把 Key 勾选了「开发者工具」时，内置写规则工具包 hermit_dev 会固定出现在 list_systems 里（不平铺在 tools/list 中，不影响缓存），用 search_capabilities(conch="hermit_dev") 查看并按 callWith 经 call_capability / call_write_capability 调用（常用能力如 hermit_dev__guide、hermit_dev__read_yaml、hermit_dev__validate、hermit_dev__save_local、hermit_dev__trial_run、hermit_dev__debug_trace）；实际调用前需在 Crab 控制台开启开发者模式。',
    '4. 如果 tools/list 直接列出了形如 规则包__能力 的工具（配了直接模式上限时），可直接查看其说明和 inputSchema 调用；直接模式下开发者工具统一通过唯一入口 hermit_dev(tool=..., arguments={...}) 调用，不能直接以 hermit_dev__* 为工具名调用。',
    '5. 需要了解某个规则包的全貌时，读资源 hermit://conches/<规则包>/guide（带分组的包还可按需读 hermit://conches/<规则包>/groups/<分组>/guide）。',
    '6. 列表和目录里没有的能力就是这把 Key 不能用或已停用，不要猜工具名。调用失败时按返回里的 code 和 hint 处理。',
    '7. 一个规则包有多个账号时，用 account 参数指定账号（目录模式写在顶层与 arguments 并列，不要放进 arguments；直接模式若与能力自身入参重名则用 _account），或用请求头 X-Hermit-Account。',
    '8. 连接返回 401 说明 Key 还没填或填错了，提醒我去检查占位符的位置，不要让我把 Key 发给你，也不要转去发起 OAuth 登录。',
    '9. 收发文件：能力返回带 url 和 fileId 的文件时，给我保存直接把 url 发给我点击下载，转给另一个上传能力直接传 fileId；除非我明确要求分析内容或指定保存路径，否则不要自行下载或静默写入我的本地磁盘。需要上传文件（尤其超过 256 KiB 或需我在浏览器点选上传时），按参数说明传 fileId、≤256 KiB data URI，或先调用 _hermit__create_upload（目录模式经 call_write_capability）申请一次性免 Key 上传地址，绝不填本地路径，也不要向我索要 API Key。',
  ].join('\n')
}
