package dev.hermit.crab.mcp;

import dev.hermit.common.validate.V118Checks;
import dev.hermit.crab.engine.CrabVersion;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Developer-mode authoring guide. The field reference is the current
 * {@code docs/conch-reference.md}, copied into the jar at build time.
 * Markdown links are removed so the text does not point at the repository or the web.
 */
final class AuthoringGuide {
    static final String URI = "hermit://conches/hermit_dev/guide";
    static final String ALL_SECTION = "all";
    static final String STARTER_SECTION = "starter";
    static final String STARTER_AUTH_SECTION = "starter_auth";
    static final String STARTER_AUTH_USE_SECTION = "starter_auth_use";
    static final String STARTER_MCP_SECTION = "starter_mcp";
    static final String QUICK_REFERENCE_ID = "quick_reference";
    private static final String RESOURCE = "authoring/conch-reference.md";
    private static final Pattern MARKDOWN_LINK = Pattern.compile("!?\\[([^\\]\\n]*)\\]\\(([^)\\n]*)\\)");
    private static final Pattern AUTOLINK = Pattern.compile("<https?://[^\\s>]+>");
    private static final int MAX_EXCERPTS_PER_SECTION = 3;
    private static final int MAX_EXCERPT_CHARS = 160;
    private static final Map<String, String> KNOWN_IDS = Map.ofEntries(
            Map.entry("步骤速查", QUICK_REFERENCE_ID),
            Map.entry("从 HAR 写规则", "from_har"),
            Map.entry("最小规则", "minimal"),
            Map.entry("字段与语义", "fields"),
            Map.entry("让其他 AI 找得到", "discoverability"),
            Map.entry("能力分组", "groups"),
            Map.entry("MCP 上游包", "mcp_upstream"),
            Map.entry("HTTP 方法、只读和幂等是不同概念", "http_semantics"),
            Map.entry("同一账号的只读能力并行", "concurrent_reads"),
            Map.entry("门户和 SSO 登录", "sso_login"),
            Map.entry("授权器", "auth_component"),
            Map.entry("上游响应怎么判", "session_expiry"),
            Map.entry("步骤", "steps"),
            Map.entry("模板、输出与脚本", "templates_scripts"),
            Map.entry("发布包与验收", "publish"),
            Map.entry("本地开发与导出", "local_dev"));

    private static final String STARTER_TEMPLATE = """
            conch: my_system
            version: 1.0.0
            driver: http
            min_crab_version: %CRAB_VERSION%
            base_url: http://127.0.0.1:8080
            title: 示例系统（请替换为实际系统名）
            description: 登录后查询业务数据。凭证只声明字段，真实值由用户在 Crab 控制台填写。
            credentials:
              username:
                type: text
                label: 用户名
                required: true
                description: 登录账号
              password:
                type: secret
                label: 密码
                required: true
                description: 登录密码
            auth:
              steps:
                - request:
                    method: POST
                    path: /api/login
                    json:
                      username: "{{credential.username}}"
                      password: "{{credential.password}}"
                - assert: {status: 200, cookie_exists: SESSIONID}
              alive_check:
                request: {method: GET, path: /api/me}
                expect: {status: 200}
            actions:
              list_items:
                title: 查询列表
                description: 分页查询当前账号的业务列表。
                manual: |
                  帮你按分类分页查看当前账号下的业务单据列表。

                  - **适用场景**：浏览、核对某个分类下的已有记录。
                  - **操作影响**：只读查询，不会修改系统里的任何数据。
                  - **需要提供**：分类编码（必填），可选指定页码。
                  - **返回结果**：当前页的业务条目列表。
                # 这个 method 是调用方调这个能力用的方法，只能写 GET 或 POST；上游接口用什么方法（含 DELETE、PUT）写在下面 request 里
                method: GET
                idempotent: true
                mcp: {expose: true, read_only: true}
                input:
                  category: {type: string, required: true, description: 分类编码，必填}
                  page: {type: integer, default: 1, minimum: 1, description: 页码，从 1 开始}
                steps:
                  - request:
                      method: GET
                      path: /api/items
                      query: {category: "{{input.category}}", page: "{{input.page}}"}
                  - assert: {status: 200}
                  - extract:
                      rows: {jsonpath: "$.data.items"}
                output:
                  items: {type: array, description: 业务列表, value: "{{rows}}"}
                examples:
                  - input: {category: notice, page: 1}
                    output:
                      items:
                        - {id: "1", title: 示例条目}
                notes: 返回空数组表示该分类下暂无记录；不确定 category 编码时请先向用户确认，再传入查询。
                related: []
            """.replace("%CRAB_VERSION%", String.valueOf(CrabVersion.CURRENT));

    private static final String STARTER_AUTH_TEMPLATE = """
            conch: corp_sso
            version: 1.0.0
            driver: auth
            min_crab_version: %CRAB_VERSION%
            title: 统一认证中心（请替换为实际 SSO 名称）
            description: 登录企业统一认证中心（SSO），为多个业务规则包提供共享会话 Cookie 与导出令牌。
            credentials:
              username:
                type: text
                label: 用户名
                required: true
                description: 统一认证账号
              password:
                type: secret
                label: 密码
                required: true
                description: 统一认证密码
            auth:
              origins:
                - https://sso.example.internal
              allow_hosts:
                - https://*.example.internal
              steps:
                - request:
                    method: POST
                    url: https://sso.example.internal/api/login
                    json:
                      username: "{{credential.username}}"
                      password: "{{credential.password}}"
                - assert: {status: 200}
                - extract:
                    access_token: {jsonpath: "$.data.access_token"}
              alive_check:
                request:
                  method: GET
                  url: https://sso.example.internal/api/session
                  headers:
                    Authorization: "Bearer {{login.access_token}}"
                expect: {status: 200}
              exports:
                access_token:
                  description: 统一认证签发的访问令牌
            """.replace("%CRAB_VERSION%", String.valueOf(CrabVersion.CURRENT));

    private static final String STARTER_AUTH_USE_TEMPLATE = """
            conch: corp_portal_app
            version: 1.0.0
            driver: http
            min_crab_version: %CRAB_VERSION%
            base_url: https://oa.example.internal
            title: 协同办公系统（请替换为实际业务系统名）
            description: 复用统一认证授权器登录，分页查询协同办公系统中的待办审批事项。
            auth:
              use: corp_sso
              min_version: 1.0.0
              # 若上游无需换票，可省略 exchange，直接在业务请求头写 Authorization: "Bearer {{auth.access_token}}"
              exchange:
                - request:
                    method: POST
                    path: /api/sso/exchange
                    headers:
                      Authorization: "Bearer {{auth.access_token}}"
                - assert: {status: 200}
            actions:
              list_todos:
                title: 查询待办事项
                description: 分页查询当前登录人在协同办公系统中的待办审批事项列表。
                manual: |
                  帮你查询当前账号在协同办公系统里的待办审批列表，方便快速了解有哪些单据等待处理。

                  - **适用场景**：查看待审批的请假、采购或报销等流程清单。
                  - **操作影响**：只读查询，不会审批或改动任何单据。
                  - **需要提供**：待办分类编码（必填），可选指定页码。
                  - **返回结果**：待办单据的编号与标题列表。
                # 这个 method 是调用方调这个能力用的方法，只能写 GET 或 POST；上游接口用什么方法（含 DELETE、PUT）写在下面 request 里
                method: GET
                idempotent: true
                mcp: {expose: true, read_only: true}
                input:
                  category: {type: string, required: true, description: 待办分类编码，必填}
                  page: {type: integer, default: 1, minimum: 1, description: 页码，从 1 开始}
                steps:
                  - request:
                      method: GET
                      path: /api/todos
                      query: {category: "{{input.category}}", page: "{{input.page}}"}
                  - assert: {status: 200}
                  - extract:
                      rows: {jsonpath: "$.data.items"}
                output:
                  items: {type: array, description: 待办事项列表, value: "{{rows}}"}
                examples:
                  - input: {category: approval, page: 1}
                    output:
                      items:
                        - {id: "101", title: 采购申请审批}
                notes: 返回空数组表示当前暂无待办；需要单据编号时先调用本能力，再配合审批等后续能力处理。
                related: []
            """.replace("%CRAB_VERSION%", String.valueOf(CrabVersion.CURRENT));

    private static final String STARTER_MCP_TEMPLATE = """
            conch: vendor_mcp
            version: 1.0.0
            driver: mcp
            min_crab_version: %CRAB_VERSION%
            title: 上游 MCP 服务（请替换为实际系统名）
            description: 连接上游 Streamable HTTP MCP 服务并按刷新后的工具快照对外暴露能力。
            credentials:
              api_token:
                type: secret
                label: 访问令牌
                required: true
                description: 上游 MCP 服务的 Bearer 访问令牌
            upstream:
              url: https://mcp.example.internal/mcp
              transport: streamable_http
              auth:
                type: headers
              headers:
                Authorization: "Bearer {{credential.api_token}}"
            actions: {}
            """.replace("%CRAB_VERSION%", String.valueOf(CrabVersion.CURRENT));

    /**
     * 写规则的完整流程，只此一份：initialize、list_systems 和控制台复制的提示词都只说「先调用 hermit_dev__guide」。
     * 每一步点名要用的工具；没有那个工具（只读 Key、没有抓包权限）时那一步跳过并告诉用户。
     */
    private static final List<String> WORKFLOW = List.of(
            "1. 先和用户确认要做哪些功能，只为确认过的功能写能力。用户在 Crab 控制台录制或导入过抓包时，用 hermit_dev__capture_list 看快照目录，"
                    + "按方法、路径和用途向用户列出候选业务请求（同一操作链的多条请求可归组说明），再用 hermit_dev__capture_get 按序号读登录链及确认功能涉及的全部请求。",
            "2. 涉及单点登录或多个系统共用登录时，先用 hermit_dev__auth_list 看本机有没有可复用的授权器（driver: auth）；有就在业务包里写 auth.use 引用它。",
            "3. 修改已有规则包前先用 hermit_dev__read_yaml 读原文。Reef 订阅的正式包只读，要改就另存为本地规则包。"
                    + "MCP 多工具包可传 omitSchemas=true 只看结构；省略了 schema 的这份不能拿去校验和保存，"
                    + "改它的分组、标题和类别用 hermit_dev__mcp_configure 在原地改。",
            "4. 复制本次返回的 starterTemplate（授权器、引用授权器、MCP 包按 section 取 starter_auth / starter_auth_use / starter_mcp）按确认过的业务功能编写能力"
                    + "（不必严格一接口一能力：同一 base_url 下的固定多步联动用 steps 串联，需中途人工选择、读写安全级别不同或跨站点时拆成多个能力/包并用 related 与 notes 衔接，详见 section=from_har），对照 pitfalls；"
                    + "拿不准的语法用 section 或 query 查对应章节。每个能力写清 title、description，并严格区分 notes 与 manual：notes 写给下游调用方 AI 看（会注入 MCP 工具说明与检索，用一两句话写清调用前约束、空结果含义或前置能力顺序，不要写给规则作者看的注释）；manual 写给人类在页面「使用说明」抽屉阅读（绝不注入 MCP，用通俗中文 Markdown 写清做什么、适用场景、会不会改数据和需要准备什么信息），并标类别："
                    + "不改数据写 mcp.read_only: true；撤不回、涉及钱、影响别人或一次影响很多条的写 mcp.destructive: true（其中极端高风险、需要真人在 Crab 控制台逐项核对入参再批准的额外加 mcp.console_confirm: true，详见指南）；其余写操作 driver: http 的包两个都不写，"
                    + "driver: mcp 的包要明确写 mcp.destructive: false（刷新出的工具默认是敏感）。",
            "5. 用 hermit_dev__validate 校验到没有错误，失败按 fixHints 和 suggestedSections 修正。"
                    + "写操作或不便重放的接口，可用 hermit_dev__dry_run_response 基于抓包或模拟响应离线验证 expired_when、extract、script（含 scripts 脚本库）、assert 和 output。",
            "6. 用 hermit_dev__save_local 保存成本地规则包。改已有包沿用原包名；覆盖已有包需要确认时，Crab 会向用户发起确认，由用户决定。",
            "7. 请用户在 Crab 控制台建账号并填凭证（或绑定授权器账号、连接 MCP OAuth）。不要向用户索要口令、Cookie 或令牌，也不要写进 YAML。",
            "8. HTTP 包和授权器用 hermit_dev__test_login 验证登录和导出变量；MCP 包用 hermit_dev__mcp_refresh 拉取上游工具，"
                    + "再用 hermit_dev__mcp_configure 整理分组、只读、敏感、给调用方 AI 看的 notes 以及仅在页面「使用说明」抽屉给人类看的 manual 说明。",
            "9. 用 hermit_dev__trial_run 试跑每个能力；要测文件上传（multipart / body_file / input_files）先用 hermit_dev__stage_text_file 生成 fileId。"
                    + "试跑会真实调用上游：会修改数据的能力先告诉用户，敏感能力先取得用户同意。"
                    + "目录模式下按被试跑能力的类别选调用工具：只读用 call_capability，普通写用 call_write_capability，"
                    + "敏感能力（mcp.destructive: true，或 driver: mcp 省略时按上游 destructiveHint / 非只读默认判为敏感）用 call_sensitive_capability，否则会先被拒绝一次。",
            "10. 失败时用 hermit_dev__debug_trace_list 找到追踪，再用 hermit_dev__debug_trace 看每一步的请求和响应，改完从第 5 步重来，只重新试跑失败的那个能力；已经成功的写能力不要重复试跑，免得重复写入。");

    private static final List<String> PITFALLS = List.of(
            "❌ 省略 min_crab_version，或照旧例子写更低的版本（新语法会报错） → ✅ 新规则包统一写 min_crab_version: " + CrabVersion.CURRENT + "。",
            "❌ 省略 credentials、把密钥放进 config(type: secret) 或把抓包里的密码/Cookie/Bearer 原文写进 YAML → ✅ 无登录写 credentials: {}；有秘密放 credentials(type: secret)，步骤里写 {{credential.xxx}}，绝不把真值写进 YAML。",
            "❌ 把各单位不同的地址、单位编号，或网站前端脚本里的加密常量（盐、固定密钥）写死在步骤或脚本里，或做成入参 → ✅ 属于系统或单位、所有账号都一样的值声明在 config（公开的常量写上 default），模板写 {{config.xxx}}，脚本写 vars.config.xxx；写法见 section=\"配置项 config\"。",
            "❌ 在能力步骤里直接写 {{token}} 引用登录提取值、在 auth.steps/auth.exchange 内部误写 {{login.token}} 引用前步变量，或手写 Cookie/Host/Content-Length 请求头 → ✅ 能力步骤跨登录读取写 {{login.token}}（带连字符 Cookie 先在 auth.cookies 映射），但登录/换票步骤内部引用前步变量直接写 {{token}}（min_crab_version >= " + V118Checks.MIN_CRAB_VERSION + " 误写 {{login.token}} 会报错）；Cookie 由 Crab 自动管理，不要写 Cookie/Host/Content-Length 头。",
            "❌ 写成 assert: {status: \"200\"}（带引号）或 if: \"{{count}} > 0\" / while / elif → ✅ status 写数字（200 或 [200, 302]）；分支和循环用 if / repeat + until，比较大小先用 script 算成变量再用 equals 判断。",
            "❌ 在 if/until/assert 的 equals/not_equals/present/not_present 里写 {{var}}（如 present: \"{{next}}\"） → ✅ 变量判断键直接写变量名，不加双花括号：present: next、equals: {code: \"0\"}；repeat 的 collect 也写变量名：collect: {all_rows: rows}。",
            "❌ 用点号读带连字符的响应头（{{response.headers.content-type}}）或在 credential/login/auth/input/input_files 后写方括号 → ✅ 带连字符用引号下标：{{response.headers['content-type']}}（[ 前不加点号）；credential/login/auth/config/input/input_files/now 一律用点号。",
            "❌ 同一 request 同时写 json 和 body/form/multipart/body_file，GBK 老系统错写 charset: GBK，或需 302 跳转时漏写 follow_redirects: true → ✅ body/form/json/multipart/body_file 五选一互斥；字符集写 encoding: GBK；需跟随跳转写 follow_redirects: true；两步上传需要文件名/大小/SHA-256 时直接读 {{input_files.<参数名>.name/size/mime/sha256}}。",
            "❌ HTTP 规则包漏写 actions.<name>.examples、output，省略 manual/notes/related 或把 notes 与 manual 写混/写重，或 output 省略 value 却未在前置步骤声明同名变量 → ✅ 每个 HTTP 能力必须写 title、description、output、examples、related: []，并严格区分 notes 与 manual：notes 会注入 MCP 与检索、专门给下游调用方 AI 看（简明写前置能力、边界和调用前约束，不写给作者看的备忘）；manual 仅在页面「使用说明」抽屉给人类看、绝不注入 MCP（用通俗 Markdown 写清做什么、适用场景和操作影响，MCP 包同样可用 hermit_dev__mcp_configure 分别补齐 notes 与 manual；min_crab_version >= " + V118Checks.MIN_CRAB_VERSION + " 下，步骤中没有无 into 脚本时，省略 value 的隐式 output 字段要求前面步骤已声明同名变量，否则显式写 value: \"{{变量名}}\"）；只读查询标 idempotent: true 与 mcp: {expose: true, read_only: true}，会修改数据但影响小、能撤回的（保存草稿、提交审查、打卡）标 mcp: {expose: true}（read_only 和 destructive 都不写），敏感操作（撤不回、涉及钱、影响别人或一次影响很多条）标 mcp: {expose: true, destructive: true}（不可重复的写与敏感能力保持默认 idempotent: false 且不要把外部 method 写成 GET，否则会关闭 Crab 网关的 supportsIdempotencyKey 幂等防重保护）。能力上不能写 confirm。",
            "❌ 在 script 里不写 credential: true 就读 vars.credential/vars.login/vars.auth，手写百行 RSA/AES/DES，或直接 return Uint8Array/Date → ✅ 读凭证/登录/授权器变量加 credential: true；md5/sha1/sha256/sha512/hmacSha1/hmacSha256/aesEncrypt/aesDecrypt/desEncrypt/desDecrypt/des3Encrypt/des3Decrypt/rsaEncrypt/gbk 均返回 Uint8Array，返回前必须包一层 hermit.hex(...)、hermit.base64(...)、hermit.fromUtf8(...) 或 hermit.fromGbk(...)。",
            "❌ 上游用 HTTP 200 加业务码表示掉线或拒绝操作时，只靠默认的 401/403 和普通 assert（或 download 把 200 JSON 报错误存成坏文件、把 JSON 里的 Base64 文件硬塞进 output） → ✅ 表示掉线的业务码或登录页写 auth.expired_when（如 json_equals: {\"$.code\": 40100}）；裸流下载易吐 200 报错文本时写 download.fallback_text_types: [application/json, text/html]，JSON 字段里包 Base64/Data URI 导出时直接用 download.from_json 流式落进暂存区；其余业务拒绝先 extract 再写 assert: {equals: {code: \"0\"}, on_fail: business_error, message: \"{{msg}}\"}。完整规则见 section=session_expiry 及「上传和下载文件」「上传下载：规则示例」「上传下载：规则编写与选型边界」。",
            "❌ 使用 YAML 锚点/别名（&/*/<<）或在同一映射里写重复键 → ✅ min_crab_version >= " + V118Checks.MIN_CRAB_VERSION + " 禁止 YAML 锚点/别名（PARSE）与重复键（DUPLICATE_KEY），请直接展开字段并删除重复键。",
            "❌ input 的 default/enum/minimum/maximum 与 type 或范围不符、字符串枚举未加引号写成 NO/ON/yes/off，或数值写 .inf/.nan → ✅ 保证 default/enum/minimum/maximum 满足 type 与范围约束（INPUT_SCHEMA）；YAML 1.1 中未加引号的 NO/ON/yes/off 会解析成布尔值，字符串请加引号，也不要写 .inf/.nan。");

    private static final String STARTER_SECTION_CONTENT = buildStarterSection();
    private static final String STARTER_AUTH_SECTION_CONTENT = buildStarterAuthSection();
    private static final String STARTER_AUTH_USE_SECTION_CONTENT = buildStarterAuthUseSection();
    private static final String STARTER_MCP_SECTION_CONTENT = buildStarterMcpSection();

    private static final byte[] REFERENCE = readReference();
    private static final String TEXT = stripDocLinks(new String(REFERENCE, StandardCharsets.UTF_8));
    private static final List<Section> SECTIONS = parseSections(TEXT);

    record Subsection(String title, String content, int bytes) {
    }

    record Section(String id, String title, String content, int bytes, List<Subsection> subsections) {
        List<String> subsectionTitles() {
            ArrayList<String> titles = new ArrayList<>(subsections.size());
            for (Subsection sub : subsections) {
                titles.add(sub.title());
            }
            return List.copyOf(titles);
        }
    }

    record SectionMatch(
            String id,
            String title,
            String parentId,
            String content,
            int bytes,
            List<String> subsections
    ) {
    }

    record SubsectionHit(String title, int bytes) {
    }

    record SearchHit(
            String id,
            String title,
            int bytes,
            List<String> subsections,
            List<SubsectionHit> matchedSubsections,
            List<String> excerpts
    ) {
    }

    private AuthoringGuide() {
    }

    static String text() {
        return TEXT;
    }

    static byte[] referenceBytes() {
        return REFERENCE.clone();
    }

    static String starterTemplate() {
        return STARTER_TEMPLATE;
    }

    static String starterAuthTemplate() {
        return STARTER_AUTH_TEMPLATE;
    }

    static String starterAuthUseTemplate() {
        return STARTER_AUTH_USE_TEMPLATE;
    }

    static String starterMcpTemplate() {
        return STARTER_MCP_TEMPLATE;
    }

    static List<Map<String, String>> starterSections() {
        return List.of(
                Map.of("id", STARTER_SECTION, "driver", "http", "title", "标准 HTTP 规则包起始模板（独立登录与业务查询）"),
                Map.of("id", STARTER_AUTH_SECTION, "driver", "auth", "title", "可复用授权器（driver: auth）起始模板"),
                Map.of("id", STARTER_AUTH_USE_SECTION, "driver", "http", "title", "引用授权器的 HTTP 业务包（auth.use）起始模板"),
                Map.of("id", STARTER_MCP_SECTION, "driver", "mcp", "title", "上游 MCP 规则包（driver: mcp）起始骨架模板"));
    }

    static List<String> workflow() {
        return WORKFLOW;
    }

    static List<String> pitfalls() {
        return PITFALLS;
    }

    static List<Section> sections() {
        return SECTIONS;
    }

    static Section quickReference() {
        for (Section section : SECTIONS) {
            if (QUICK_REFERENCE_ID.equals(section.id())) {
                return section;
            }
        }
        return SECTIONS.isEmpty() ? new Section(QUICK_REFERENCE_ID, "步骤速查", "", 0, List.of()) : SECTIONS.get(0);
    }

    static Optional<SectionMatch> findSection(String target) {
        if (target == null || target.isBlank()) {
            return Optional.empty();
        }
        String needle = target.trim();
        if (ALL_SECTION.equalsIgnoreCase(needle)) {
            return Optional.of(new SectionMatch(
                    ALL_SECTION,
                    "规则包（Conch）参考",
                    null,
                    TEXT,
                    utf8Bytes(TEXT),
                    List.of()));
        }
        if (STARTER_SECTION.equalsIgnoreCase(needle)
                || "starter_template".equalsIgnoreCase(needle)
                || "起始模板".equals(needle)) {
            return Optional.of(new SectionMatch(
                    STARTER_SECTION,
                    "可直接复制的 HTTP 规则起始模板与避坑清单",
                    null,
                    STARTER_SECTION_CONTENT,
                    utf8Bytes(STARTER_SECTION_CONTENT),
                    List.of()));
        }
        if (STARTER_AUTH_SECTION.equalsIgnoreCase(needle)
                || "授权器模板".equals(needle)) {
            return Optional.of(new SectionMatch(
                    STARTER_AUTH_SECTION,
                    "可直接复制的授权器（driver: auth）起始模板",
                    null,
                    STARTER_AUTH_SECTION_CONTENT,
                    utf8Bytes(STARTER_AUTH_SECTION_CONTENT),
                    List.of()));
        }
        if (STARTER_AUTH_USE_SECTION.equalsIgnoreCase(needle)
                || "引用授权器模板".equals(needle)) {
            return Optional.of(new SectionMatch(
                    STARTER_AUTH_USE_SECTION,
                    "可直接复制的引用授权器（auth.use）业务包起始模板",
                    null,
                    STARTER_AUTH_USE_SECTION_CONTENT,
                    utf8Bytes(STARTER_AUTH_USE_SECTION_CONTENT),
                    List.of()));
        }
        if (STARTER_MCP_SECTION.equalsIgnoreCase(needle)
                || "mcp模板".equalsIgnoreCase(needle)
                || "MCP起始模板".equalsIgnoreCase(needle)) {
            return Optional.of(new SectionMatch(
                    STARTER_MCP_SECTION,
                    "可直接复制的 MCP 上游包（driver: mcp）起始骨架模板",
                    null,
                    STARTER_MCP_SECTION_CONTENT,
                    utf8Bytes(STARTER_MCP_SECTION_CONTENT),
                    List.of()));
        }
        for (Section section : SECTIONS) {
            if (section.id().equalsIgnoreCase(needle) || section.title().equalsIgnoreCase(needle)) {
                return Optional.of(new SectionMatch(
                        section.id(),
                        section.title(),
                        null,
                        section.content(),
                        section.bytes(),
                        section.subsectionTitles()));
            }
        }
        int slash = needle.indexOf('/');
        if (slash > 0 && slash < needle.length() - 1) {
            String parentKey = needle.substring(0, slash).trim();
            String subKey = needle.substring(slash + 1).trim();
            Optional<SectionMatch> exactParentSub = findParentSub(parentKey, subKey, false);
            if (exactParentSub.isPresent()) {
                return exactParentSub;
            }
            Optional<SectionMatch> normalizedParentSub = findParentSub(parentKey, subKey, true);
            if (normalizedParentSub.isPresent()) {
                return normalizedParentSub;
            }
        }
        for (Section section : SECTIONS) {
            for (Subsection sub : section.subsections()) {
                if (sub.title().equalsIgnoreCase(needle)) {
                    return Optional.of(new SectionMatch(
                            section.id() + "/" + sub.title(),
                            sub.title(),
                            section.id(),
                            sub.content(),
                            sub.bytes(),
                            List.of()));
                }
            }
        }
        // 规范化兜底：去反引号、去前导数字编号（如 "5. 探活的时机" -> "探活的时机"、"配置项 `config`" -> "配置项 config"）。
        String norm = normalizeHeading(needle);
        if (!norm.isEmpty()) {
            for (Section section : SECTIONS) {
                if (normalizeHeading(section.title()).equals(norm)) {
                    return Optional.of(new SectionMatch(
                            section.id(),
                            section.title(),
                            null,
                            section.content(),
                            section.bytes(),
                            section.subsectionTitles()));
                }
            }
            for (Section section : SECTIONS) {
                for (Subsection sub : section.subsections()) {
                    if (normalizeHeading(sub.title()).equals(norm)) {
                        return Optional.of(new SectionMatch(
                                section.id() + "/" + sub.title(),
                                sub.title(),
                                section.id(),
                                sub.content(),
                                sub.bytes(),
                                List.of()));
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<SectionMatch> findParentSub(String parentKey, String subKey, boolean normalize) {
        String normParent = normalize ? normalizeHeading(parentKey) : parentKey;
        String normSub = normalize ? normalizeHeading(subKey) : subKey;
        if (normParent.isEmpty() || normSub.isEmpty()) {
            return Optional.empty();
        }
        for (Section section : SECTIONS) {
            boolean parentMatch = normalize
                    ? section.id().equalsIgnoreCase(parentKey) || normalizeHeading(section.title()).equals(normParent)
                    : section.id().equalsIgnoreCase(parentKey) || section.title().equalsIgnoreCase(parentKey);
            if (!parentMatch) {
                continue;
            }
            for (Subsection sub : section.subsections()) {
                boolean subMatch = normalize
                        ? normalizeHeading(sub.title()).equals(normSub)
                        : sub.title().equalsIgnoreCase(subKey);
                if (subMatch) {
                    return Optional.of(new SectionMatch(
                            section.id() + "/" + sub.title(),
                            sub.title(),
                            section.id(),
                            sub.content(),
                            sub.bytes(),
                            List.of()));
                }
            }
        }
        return Optional.empty();
    }

    private static String normalizeHeading(String text) {
        if (text == null) {
            return "";
        }
        String stripped = text.replace("`", "").trim();
        stripped = stripped.replaceFirst("^\\d+\\.\\s*", "");
        return stripped.replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    /** 按空白拆成关键词，任意一个命中就返回；命中关键词多的排前，同样多时标题命中的排前。和 search_capabilities 的拆词一致。 */
    static List<SearchHit> search(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        List<String> terms = Arrays.stream(query.toLowerCase(Locale.ROOT).split("[\\s\\p{Z}]+"))
                .filter(term -> !term.isEmpty())
                .distinct()
                .toList();
        record Ranked(SearchHit hit, int matched, boolean heading) {}
        record RankedSub(SubsectionHit hit, int matched, boolean heading) {}
        ArrayList<Ranked> ranked = new ArrayList<>();
        for (Section section : SECTIONS) {
            String headings = (section.id() + "\n" + section.title() + "\n" + String.join("\n", section.subsectionTitles()))
                    .toLowerCase(Locale.ROOT);
            String body = section.content().toLowerCase(Locale.ROOT);
            boolean headingMatch = terms.stream().anyMatch(headings::contains);
            int matched = (int) terms.stream()
                    .filter(term -> headings.contains(term) || body.contains(term))
                    .count();
            if (matched == 0) {
                continue;
            }
            ArrayList<RankedSub> subHits = new ArrayList<>();
            for (Subsection sub : section.subsections()) {
                String subTitle = sub.title().toLowerCase(Locale.ROOT);
                String subBody = sub.content().toLowerCase(Locale.ROOT);
                boolean subHeading = terms.stream().anyMatch(subTitle::contains);
                int subMatched = (int) terms.stream()
                        .filter(term -> subTitle.contains(term) || subBody.contains(term))
                        .count();
                if (subMatched > 0) {
                    subHits.add(new RankedSub(new SubsectionHit(sub.title(), sub.bytes()), subMatched, subHeading));
                }
            }
            subHits.sort(Comparator.comparingInt(RankedSub::matched)
                    .reversed()
                    .thenComparing(item -> item.heading() ? 0 : 1));
            List<SubsectionHit> matchedSubs = subHits.stream().map(RankedSub::hit).toList();
            ArrayList<String> excerpts = new ArrayList<>();
            for (String line : section.content().split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("```")) {
                    continue;
                }
                String lower = trimmed.toLowerCase(Locale.ROOT);
                if (terms.stream().anyMatch(lower::contains)) {
                    excerpts.add(truncate(trimmed));
                    if (excerpts.size() >= MAX_EXCERPTS_PER_SECTION) {
                        break;
                    }
                }
            }
            ranked.add(new Ranked(
                    new SearchHit(
                            section.id(),
                            section.title(),
                            section.bytes(),
                            section.subsectionTitles(),
                            matchedSubs,
                            List.copyOf(excerpts)),
                    matched,
                    headingMatch));
        }
        ranked.sort(Comparator.comparingInt(Ranked::matched)
                .reversed()
                .thenComparing(item -> item.heading() ? 0 : 1));
        return ranked.stream().map(Ranked::hit).toList();
    }

    static String stripDocLinks(String markdown) {
        String withoutLinks = MARKDOWN_LINK.matcher(markdown == null ? "" : markdown).replaceAll("$1");
        return AUTOLINK.matcher(withoutLinks).replaceAll("");
    }

    static List<Section> parseSections(String markdown) {
        if (markdown == null || markdown.isEmpty()) {
            return List.of();
        }
        String[] lines = markdown.split("(?<=\\n)");
        ArrayList<RawSection> rawSections = new ArrayList<>();
        RawSection current = null;
        char fenceChar = 0;
        int fenceLen = 0;
        for (String line : lines) {
            String trimmedStart = stripLeadingSpaces(line);
            int nextFence = fenceLength(trimmedStart);
            if (nextFence >= 3) {
                char ch = trimmedStart.charAt(0);
                if (fenceChar == 0) {
                    fenceChar = ch;
                    fenceLen = nextFence;
                } else if (fenceChar == ch && nextFence >= fenceLen && trimmedStart.substring(nextFence).trim().isEmpty()) {
                    fenceChar = 0;
                    fenceLen = 0;
                }
            }
            if (fenceChar == 0 && line.startsWith("## ")) {
                String title = line.substring(3).trim();
                current = new RawSection(title);
                rawSections.add(current);
            }
            if (current != null) {
                current.body.append(line);
            }
        }
        LinkedHashMap<String, Integer> usedIds = new LinkedHashMap<>();
        ArrayList<Section> parsed = new ArrayList<>(rawSections.size());
        for (int i = 0; i < rawSections.size(); i++) {
            RawSection raw = rawSections.get(i);
            String baseId = KNOWN_IDS.getOrDefault(raw.title, "section_" + (i + 1));
            int seen = usedIds.merge(baseId, 1, Integer::sum);
            String id = seen == 1 ? baseId : baseId + "_" + seen;
            String content = raw.body.toString().stripTrailing();
            List<Subsection> subsections = parseSubsections(content);
            parsed.add(new Section(id, raw.title, content, utf8Bytes(content), subsections));
        }
        return List.copyOf(parsed);
    }

    private static List<Subsection> parseSubsections(String sectionMarkdown) {
        String[] lines = sectionMarkdown.split("(?<=\\n)");
        ArrayList<RawSection> rawSubs = new ArrayList<>();
        RawSection current = null;
        char fenceChar = 0;
        int fenceLen = 0;
        for (String line : lines) {
            String trimmedStart = stripLeadingSpaces(line);
            int nextFence = fenceLength(trimmedStart);
            if (nextFence >= 3) {
                char ch = trimmedStart.charAt(0);
                if (fenceChar == 0) {
                    fenceChar = ch;
                    fenceLen = nextFence;
                } else if (fenceChar == ch && nextFence >= fenceLen && trimmedStart.substring(nextFence).trim().isEmpty()) {
                    fenceChar = 0;
                    fenceLen = 0;
                }
            }
            if (fenceChar == 0 && line.startsWith("### ")) {
                String title = line.substring(4).trim();
                current = new RawSection(title);
                rawSubs.add(current);
            }
            if (current != null) {
                current.body.append(line);
            }
        }
        ArrayList<Subsection> subs = new ArrayList<>(rawSubs.size());
        for (RawSection raw : rawSubs) {
            String content = raw.body.toString().stripTrailing();
            subs.add(new Subsection(raw.title, content, utf8Bytes(content)));
        }
        return List.copyOf(subs);
    }

    private static String stripLeadingSpaces(String line) {
        int i = 0;
        while (i < line.length() && i < 3 && line.charAt(i) == ' ') {
            i++;
        }
        return line.substring(i);
    }

    private static int fenceLength(String text) {
        if (text.isEmpty()) {
            return 0;
        }
        char first = text.charAt(0);
        if (first != '`' && first != '~') {
            return 0;
        }
        int i = 0;
        while (i < text.length() && text.charAt(i) == first) {
            i++;
        }
        return i;
    }

    private static String truncate(String line) {
        if (line.length() <= MAX_EXCERPT_CHARS) {
            return line;
        }
        return line.substring(0, MAX_EXCERPT_CHARS) + "…";
    }

    private static int utf8Bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    private static final class RawSection {
        final String title;
        final StringBuilder body = new StringBuilder();

        RawSection(String title) {
            this.title = title;
        }
    }

    private static String buildStarterSection() {
        StringBuilder sb = new StringBuilder();
        sb.append("## 可直接复制的 HTTP 规则起始模板\n\n");
        sb.append("下面是一份能直接通过 `hermit_dev__validate`（0 错误、0 警告）的完整 HTTP 规则包骨架，可直接复制后按抓包结果修改：\n\n");
        sb.append("```yaml\n");
        sb.append(STARTER_TEMPLATE);
        if (!STARTER_TEMPLATE.endsWith("\n")) {
            sb.append('\n');
        }
        sb.append("```\n\n");
        sb.append("## 高频避坑清单\n\n");
        for (int i = 0; i < PITFALLS.size(); i++) {
            sb.append(i + 1).append(". ").append(PITFALLS.get(i)).append('\n');
        }
        sb.append("\n## 其它类型规则包起始模板\n\n");
        sb.append("- 可复用统一登录授权器（`driver: auth`）：`hermit_dev__guide(section=\"starter_auth\")`\n");
        sb.append("- 引用授权器的业务包（`driver: http` + `auth.use`）：`hermit_dev__guide(section=\"starter_auth_use\")`\n");
        sb.append("- 上游 MCP 规则包（`driver: mcp`）：`hermit_dev__guide(section=\"starter_mcp\")`\n");
        sb.append("\n## 写完后确认别的 AI 找得到\n\n");
        sb.append("其它 AI 的工具列表里看不到你写的能力，只能用 `list_systems` 和 `search_capabilities` 按文字查找。");
        sb.append("包和能力的 `title`、`description` 要用用户平时的叫法并带上同义说法，");
        sb.append("写法见章节 `discoverability`（让其他 AI 找得到）。\n");
        return sb.toString().stripTrailing();
    }

    private static String buildStarterAuthSection() {
        StringBuilder sb = new StringBuilder();
        sb.append("## 可直接复制的授权器（driver: auth）起始模板\n\n");
        sb.append("下面是一份能直接通过 `hermit_dev__validate`（0 错误、0 警告）的完整可复用授权器骨架：\n\n");
        sb.append("```yaml\n");
        sb.append(STARTER_AUTH_TEMPLATE);
        if (!STARTER_AUTH_TEMPLATE.endsWith("\n")) {
            sb.append('\n');
        }
        sb.append("```\n\n");
        sb.append("## 授权器开发与验收要点\n\n");
        sb.append("1. 授权器只负责登录：必须写 `auth.origins`、`auth.steps`、`auth.alive_check`（请求写完整 `url`），**不能**写 `base_url`、`config.base_url`、`actions`、`groups`、`health_check`、`auth.use`、`auth.min_version`、`auth.exchange`、`auth.concurrent_reads`、`auth.expired_when`。\n");
        sb.append("2. `auth.exports` 可以不写。业务站点只靠登录后的 Cookie 就能用时，删掉模板里的 `exports`、提取 `access_token` 的 `extract` 和 `alive_check` 里的 `Authorization` 头：绑到这个授权器的业务包自动共用它的 Cookie。业务包的请求要带令牌（如 `Authorization` 头）时才写 `exports`，并在 `auth.alive_check.request` 中引用至少一个 `{{login.导出名}}`，避免令牌早于会话过期时探活误判通过。只能用一次的票据（如 CAS 的 ticket）不导出，由业务包在自己的 `auth.exchange` 里带着授权器的 Cookie 去换。\n");
        sb.append("3. 用 `hermit_dev__save_local` 保存后，让用户在 Crab 控制台「规则包与账号」（筛选「授权器」）或「授权与身份」点进该授权器详情的「账号」页签新建账号并填写凭证，随后调用 `hermit_dev__test_login`（或在控制台点「测试登录」）：Crab 会依次验证 `auth.steps`、`auth.alive_check`，以及声明了的 `auth.exports` 全部非空。\n");
        sb.append("4. 编写和调试 `driver: auth` 需要勾选了「开发者工具（写规则包用）」的全部权限 API Key。\n");
        return sb.toString().stripTrailing();
    }

    private static String buildStarterAuthUseSection() {
        StringBuilder sb = new StringBuilder();
        sb.append("## 可直接复制的引用授权器（auth.use）业务包起始模板\n\n");
        sb.append("下面是一份复用统一认证授权器的 `driver: http` 业务规则包骨架（0 错误、0 警告）：\n\n");
        sb.append("```yaml\n");
        sb.append(STARTER_AUTH_USE_TEMPLATE);
        if (!STARTER_AUTH_USE_TEMPLATE.endsWith("\n")) {
            sb.append('\n');
        }
        sb.append("```\n\n");
        sb.append("## 引用授权器的业务包开发要点\n\n");
        sb.append("1. 先调用 `hermit_dev__auth_list` 查看本机已安装的授权器名称、版本、`allowHosts` 与 `exports` 导出变量名。\n");
        sb.append("2. 写了 `auth.use` 的业务包**不能**声明顶层 `credentials`，也**不能**写 `auth.steps` 或 `auth.origins`；读取授权器导出值统一写 `{{auth.导出名}}`。\n");
        sb.append("3. 若业务系统直接认授权器的同域 Cookie 或 `Bearer {{auth.xxx}}`，可省略 `auth.exchange`；若需用导出票据换取本系统独立会话，写在 `auth.exchange` 中。\n");
        sb.append("4. 用 `hermit_dev__save_local` 保存后，请用户在 Crab 控制台「规则包与账号」打开该业务包详情的「账号」页签新建账号并点「绑定授权器」确认站点地址，随后可用 `hermit_dev__test_login` 测换票、用 `hermit_dev__trial_run` 试跑业务能力。\n");
        return sb.toString().stripTrailing();
    }

    private static String buildStarterMcpSection() {
        StringBuilder sb = new StringBuilder();
        sb.append("## 可直接复制的 MCP 上游包（driver: mcp）起始骨架模板\n\n");
        sb.append("开发者模式开启时，本地 MCP 规则包允许先以空 `actions: {}` 保存骨架，再连接上游拉取工具快照：\n\n");
        sb.append("```yaml\n");
        sb.append(STARTER_MCP_TEMPLATE);
        if (!STARTER_MCP_TEMPLATE.endsWith("\n")) {
            sb.append('\n');
        }
        sb.append("```\n\n");
        sb.append("## MCP 规则包开发流程\n\n");
        sb.append("1. **鉴权选择**：请求头令牌写 `upstream.auth: {type: headers}` 并在 `upstream.headers` 写请求头模板，同时在顶层 `credentials` 声明秘密字段；OAuth 2.1 PKCE 写 `credentials: {}` 与 `upstream.auth: {type: oauth, client_id: \"...\"}`（端点支持 RFC 9728/8414 自动发现或显式填写）。无需鉴权时写 `credentials: {}` 与 `upstream.auth: {type: headers}`。\n");
        sb.append("2. **过滤工具（可选）**：可在顶层加 `tools: {include: [\"search_*\"], exclude: [\"admin_*\"]}` 控制刷新保留哪些上游工具。\n");
        sb.append("3. **保存与建号**：校验通过后调用 `hermit_dev__save_local` 保存，让用户在 Crab 控制台为该包新建账号（填写凭证，或 OAuth 点「连接上游」完成浏览器授权）。\n");
        sb.append("4. **刷新快照、整理权限与试跑**：调用 `hermit_dev__mcp_refresh`（或用户在控制台点「刷新工具列表」）将上游 `tools/list` 写入本地 YAML 的 `actions` 与 `snapshot`。新加入的工具默认按保守策略设为 `read_only: false`、`destructive: true`（敏感，不直接采信上游注解）；请先用 `hermit_dev__read_yaml(conch=..., omitSchemas=true)` 轻量查看能力清单，再用 `hermit_dev__mcp_configure` 在原地批量整理分组、`readOnly`/`destructive` 标志，分别为调用方 AI 补充简短调用约束 `notes`（会注入 MCP 与检索），以及仅在页面「使用说明」抽屉给人类查看的 `manual` 说明（绝不注入 MCP，无需手改整份巨型 schema YAML，且后续刷新工具列表会自动保留已有 `notes` 与 `manual`），最后用 `hermit_dev__trial_run` 试跑验证。注意：必须在刷新出至少一个工具后才能关闭开发者模式或导出发布到 Reef。\n");
        sb.append("5. **协议兼容与排障**：Crab 仅支持 `transport: streamable_http`（不支持 `stdio` 与旧版纯 SSE `GET /sse` 端点），会自动处理协议版本协商与向旧版回退（`initialize` 不带 `MCP-Protocol-Version` 头，优先提 `2025-11-25`，遇老服务端拒绝版本时自动降序回退至 `2025-06-18`/`2025-03-26`/`2024-11-05`）、有状态与无状态（无 `Mcp-Session-Id`）上游、`200`/`202`/`204` 通知响应、受限 `gzip`/`deflate` 解压、显式非 UTF-8 字符集及 SSE 响应；**不要**在 `upstream.headers` 中手写 `Mcp-Session-Id`、`MCP-Protocol-Version`、`Accept`、`Content-Type`（会被校验拒绝）。若 `hermit_dev__mcp_refresh` 或 `hermit_dev__trial_run` 报 `上游返回 HTTP 4xx/5xx`，对外报错不会透出原始正文，请用报错里的 `traceId`（或 `hermit_dev__debug_trace_list(action=\"mcp_refresh\")`）调用 `hermit_dev__debug_trace`，在脱敏后的 `error.body` 与 `error.protocolHeader` 中查看上游实际报错原因；完整细节见 `hermit_dev__guide(section=\"mcp_upstream\")`。\n");
        return sb.toString().stripTrailing();
    }

    private static byte[] readReference() {
        ClassLoader loader = AuthoringGuide.class.getClassLoader();
        try (InputStream in = loader == null ? null : loader.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(
                        "构建期没有把 docs/conch-reference.md 收进 classpath：" + RESOURCE);
            }
            return in.readAllBytes();
        } catch (IOException ex) {
            throw new IllegalStateException("构建期没有把 docs/conch-reference.md 收进 classpath：" + RESOURCE);
        }
    }
}
