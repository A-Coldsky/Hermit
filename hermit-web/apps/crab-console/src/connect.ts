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
    '1. 先看 tools/list。默认是目录模式，提供 list_systems、search_capabilities、describe_capability 和按类别区分的调用工具（只读 Key 只会出现 call_capability；读写 Key 还会有 call_write_capability 和 call_sensitive_capability）：先用 list_systems 看有哪些规则包，再用 search_capabilities 找能力，用 describe_capability 看参数、示例和类别，最后用它返回的 callWith 指明的工具调用——只读用 call_capability，会修改数据用 call_write_capability，敏感操作用 call_sensitive_capability（调用前先向我说明要做什么和参数，我同意后再调用）。若 describe_capability 返回 supportsIdempotencyKey 为 true，写/敏感操作超时断连后可用同一 idempotencyKey 重试以防重复提交，已收到失败结果后要重新执行请换新键。',
    '2. 如果 tools/list 直接列出了形如 规则包__能力 的工具（配了直接模式上限时），可直接查看其说明和 inputSchema 调用。',
    '3. 需要了解某个规则包的全貌时，读资源 hermit://conches/<规则包>/guide（带分组的包还可按需读 hermit://conches/<规则包>/groups/<分组>/guide）。',
    '4. 列表和目录里没有的能力就是这把 Key 不能用或已停用，不要猜工具名。调用失败时按返回里的 code 和 hint 处理。',
    '5. 一个规则包有多个账号时，用 account 参数指定账号（目录模式写在顶层与 arguments 并列，不要放进 arguments；直接模式若与能力自身入参重名则用 _account），或用请求头 X-Hermit-Account。',
    '6. 连接返回 401 说明 Key 还没填或填错了，提醒我去检查占位符的位置，不要让我把 Key 发给你，也不要转去发起 OAuth 登录。',
    '7. 收发文件：能力返回带 url 和 fileId 的文件时，给我保存直接把 url 发给我点击下载，转给另一个上传能力直接传 fileId；除非我明确要求分析内容或指定保存路径，否则不要自行下载或静默写入我的本地磁盘。需要上传文件（尤其超过 256 KiB 或需我在浏览器点选上传时），按参数说明传 fileId、≤256 KiB data URI，或先调用 _hermit__create_upload（目录模式经 call_write_capability）申请一次性免 Key 上传地址，绝不填本地路径，也不要向我索要 API Key。',
  ].join('\n')
}
