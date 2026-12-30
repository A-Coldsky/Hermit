package dev.hermit.crab.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import dev.hermit.common.parse.ConchParser;
import dev.hermit.crab.engine.ConchRegistry;
import dev.hermit.crab.store.ApiKeyPrincipal;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.Origin;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;

class McpCatalogTest {

    private static final ApiKeyPrincipal ALL_KEY = new ApiKeyPrincipal(
            "k-all", "all", ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), false));

    @Test
    void parseGuideUriRejectsOverlappingPrefixAndSuffixWithoutThrowing() {
        ConchRegistry registry = new ConchRegistry();
        registry.put(ConchParser.parse(groupedYaml("oa", 1)), Origin.OFFICIAL);
        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, () -> false, 40);

        assertThat(catalog.guide(ALL_KEY, "hermit://conches/guide")).isEmpty();
        assertThat(catalog.guide(ALL_KEY, "hermit://conches//guide")).isEmpty();
        assertThat(catalog.guide(ALL_KEY, "hermit://conches/oa/guide")).isPresent();
    }

    @Test
    void directLimitZeroForcesDirectoryModeEvenWithZeroVisibleCapabilities() {
        ConchRegistry registry = new ConchRegistry();
        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, () -> false, 0);

        assertThat(catalog.directory(ALL_KEY)).isTrue();
        List<String> names = catalog.tools(ALL_KEY, "2025-11-25").stream()
                .map(McpSchema.Tool::name)
                .toList();
        assertThat(names).containsExactlyInAnyOrder(
                McpCatalog.LIST_SYSTEMS,
                McpCatalog.SEARCH,
                McpCatalog.DESCRIBE,
                McpCatalog.CALL,
                McpCatalog.CALL_WRITE,
                McpCatalog.CALL_SENSITIVE);
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchSplitsTheQueryIntoTermsAndAlsoMatchesTheConchAndCapabilityName() {
        ConchRegistry registry = new ConchRegistry();
        registry.put(ConchParser.parse("""
                conch: group_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: http://127.0.0.1:8080
                title: 集团 OA
                description: 办公自动化系统。
                credentials: {}
                actions:
                  list_todo:
                    title: 查询待办
                    description: 列出等我处理的事项。
                    mcp: {read_only: true}
                    steps: []
                    output:
                      ok: {type: string, description: 结果}
                    examples:
                      - input: {}
                        output: {ok: yes}
                  leave_apply:
                    title: 提交请假申请
                    description: 提交请假（休假、调休）申请，进入审批。
                    steps: []
                    output:
                      ok: {type: string, description: 结果}
                    examples:
                      - input: {}
                        output: {ok: yes}
                """), Origin.OFFICIAL);
        registry.put(ConchParser.parse("""
                conch: expense
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: http://127.0.0.1:8081
                title: 报销系统
                description: 费用报销。
                credentials: {}
                actions:
                  submit:
                    title: 提交报销单
                    description: 提交费用报销，进入审批。
                    steps: []
                    output:
                      ok: {type: string, description: 结果}
                    examples:
                      - input: {}
                        output: {ok: yes}
                """), Origin.OFFICIAL);
        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, () -> false, 0);
        java.util.function.Function<String, List<String>> names = query ->
                ((List<java.util.Map<String, Object>>) catalog.search(ALL_KEY, query, null, null, false).get("matches"))
                        .stream().map(row -> (String) row.get("name")).toList();

        // 只写在规则包标题、说明里的词也能搜到这个包的能力。
        assertThat(names.apply("OA")).containsExactly("group_oa__list_todo", "group_oa__leave_apply");
        assertThat(names.apply("办公自动化")).hasSize(2);
        // 多个词不必连在一起；全部命中的能力存在时只给这些。
        assertThat(names.apply("审批 休假")).containsExactly("group_oa__leave_apply");
        assertThat(names.apply("OA 待办")).containsExactly("group_oa__list_todo");
        // 中文输入法的全角空格也算分隔。
        assertThat(names.apply("　OA　待办 ")).containsExactly("group_oa__list_todo");
        // 没有能力命中全部词时退到部分命中，命中多的在前，同分时能力自己命中的在前。
        assertThat(names.apply("OA 审批 出差"))
                .containsExactly("group_oa__leave_apply", "expense__submit", "group_oa__list_todo");
        // 能力的英文名也可以搜。
        assertThat(names.apply("leave_apply")).containsExactly("group_oa__leave_apply");
        assertThat(names.apply("GROUP_OA__LEAVE_APPLY")).containsExactly("group_oa__leave_apply");
        assertThat(names.apply("不存在的词")).isEmpty();
        assertThat(catalog.search(ALL_KEY, "审批", null, null, false).get("total")).isEqualTo(2);
    }

    @Test
    void describeCarriesTheForwardedToolOutputSchemaAndGuideNamesTheDirectoryAccountSelector() {
        ConchRegistry registry = new ConchRegistry();
        registry.put(ConchParser.parse("""
                conch: vendor_crm
                version: 9.0.0
                driver: mcp
                min_crab_version: 1.1.0
                title: 客户
                description: 客户系统。
                credentials:
                  token: {type: secret, label: 令牌, required: true}
                upstream:
                  url: https://crm.example.com/mcp
                  transport: streamable_http
                  auth: {type: headers}
                actions:
                  search_customer:
                    tool: searchCustomer
                    title: 搜索客户
                    description: 按名称搜索。
                    mcp: {read_only: true}
                    input_schema: {type: object}
                    output_schema:
                      $schema: https://json-schema.org/draft/2020-12/schema
                      type: object
                      properties:
                        total: {type: integer}
                  ping:
                    tool: ping
                    title: 探测
                    description: 探测。
                    mcp: {read_only: true}
                    input_schema: {type: object}
                """), Origin.OFFICIAL);
        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, () -> false, 0);

        Object schema = catalog.describe(ALL_KEY, "vendor_crm__search_customer").orElseThrow().get("outputSchema");
        assertThat(schema).isInstanceOf(java.util.Map.class);
        assertThat(schema.toString()).contains("total").doesNotContain("$schema");
        assertThat(catalog.describe(ALL_KEY, "vendor_crm__ping").orElseThrow()).doesNotContainKey("outputSchema");

        assertThat(catalog.guide(ALL_KEY, "hermit://conches/vendor_crm/guide").orElseThrow())
                .contains("经 `call_capability`、`call_write_capability` 或 `call_sensitive_capability` 调用时，用它自己的 `account` 参数")
                .contains("不放进 `arguments`");
    }

    @Test
    void toolsScansVisibleCapabilitiesOnceToAvoidModeSplit() {
        ConchRegistry registry = new ConchRegistry();
        registry.put(ConchParser.parse(groupedYaml("oa", 1)), Origin.OFFICIAL);
        AtomicInteger checks = new AtomicInteger();
        McpCatalog catalog = new McpCatalog(
                registry,
                (c, a) -> {
                    checks.incrementAndGet();
                    return false;
                },
                () -> false,
                40);

        List<McpSchema.Tool> tools = catalog.tools(ALL_KEY, "2025-11-25");
        assertThat(tools).hasSize(2);
        // Each action is evaluated once during a single visible() scan (not once in directory() and again in tools()).
        assertThat(checks.get()).isEqualTo(2);
    }

    @Test
    void directModeGuideListsAllTopLevelAndAvoidsSearchCapabilitiesHint() {
        ConchRegistry registry = new ConchRegistry();
        // 12 ungrouped (> TOP_LEVEL_INLINE_LIMIT) + 1 grouped = 13 visible capabilities
        registry.put(ConchParser.parse(groupedYaml("oa", 12)), Origin.OFFICIAL);

        McpCatalog directCatalog = new McpCatalog(registry, (c, a) -> false, () -> false, 40);
        assertThat(directCatalog.directory(ALL_KEY)).isFalse();
        String directGuide = directCatalog.guide(ALL_KEY, "hermit://conches/oa/guide").orElseThrow();
        assertThat(directGuide)
                .contains("## 顶层能力")
                .contains("### oa__top_1")
                .contains("### oa__top_12")
                .contains("## 分组目录")
                .contains("tools/list")
                .doesNotContain(McpCatalog.SEARCH);

        McpCatalog directoryCatalog = new McpCatalog(registry, (c, a) -> false, () -> false, 0);
        assertThat(directoryCatalog.directory(ALL_KEY)).isTrue();
        String directoryGuide = directoryCatalog.guide(ALL_KEY, "hermit://conches/oa/guide").orElseThrow();
        assertThat(directoryGuide)
                .contains("共有 12 个未分组顶层能力")
                .contains(McpCatalog.SEARCH)
                .contains("ungrouped: true")
                .doesNotContain("### oa__top_12");
    }

    @Test
    @SuppressWarnings("unchecked")
    void devConchSearchListsAllOnEmptyQueryAndMatchesPackageTitle() {
        ConchRegistry registry = new ConchRegistry();
        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, () -> true, 0);
        ApiKeyPrincipal devKey = new ApiKeyPrincipal(
                "k-dev", "dev", ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), false, true));

        List<java.util.Map<String, Object>> allDev = (List<java.util.Map<String, Object>>)
                catalog.search(devKey, null, McpCatalog.DEV_CONCH, null, false, true).get("matches");
        assertThat(allDev).extracting(row -> (String) row.get("name"))
                .contains("hermit_dev__guide", "hermit_dev__auth_list", "hermit_dev__validate", "hermit_dev__save_local");

        List<java.util.Map<String, Object>> byTitle = (List<java.util.Map<String, Object>>)
                catalog.search(devKey, "开发工具", null, null, false, true).get("matches");
        assertThat(byTitle).isNotEmpty();
        // 完整流程只在 hermit_dev__guide 的 workflow 里：说明只留用途和第一步，标题各自写短
        assertThat(McpCatalog.DEV_DESCRIPTION).contains("hermit_dev__guide").doesNotContain("hermit_dev__auth_list");
        assertThat(McpCatalog.DEV_DESCRIPTION.length()).isLessThanOrEqualTo(240);
        // MCP 转发包不写 destructive 时按敏感算，流程里要说清普通写得明确写 false
        assertThat(AuthoringGuide.workflow().toString()).contains("driver: mcp 的包要明确写 mcp.destructive: false");
        assertThat(AuthoringGuide.workflow().toString()).contains(
                "hermit_dev__auth_list", "hermit_dev__capture_list", "hermit_dev__validate", "hermit_dev__save_local",
                "hermit_dev__test_login", "hermit_dev__mcp_refresh", "hermit_dev__trial_run", "hermit_dev__debug_trace");
        assertThat(AuthoringGuide.workflow().toString())
                .contains("敏感能力（mcp.destructive: true，或 driver: mcp 省略时按上游 destructiveHint / 非只读默认判为敏感）用 call_sensitive_capability");
        assertThat(allDev).hasSize(15).allSatisfy(row -> {
            String title = (String) row.get("title");
            assertThat(title).isNotBlank();
            assertThat(title.length()).as(title).isLessThanOrEqualTo(20);
        });
        List<java.util.Map<String, Object>> byWriting = (List<java.util.Map<String, Object>>)
                catalog.search(devKey, "写规则", null, null, false, true).get("matches");
        assertThat(byWriting).extracting(row -> (String) row.get("name")).contains("hermit_dev__guide");
        // 短标题也要能搜到：标题里的词不一定出现在说明里
        List<java.util.Map<String, Object>> byShortTitle = (List<java.util.Map<String, Object>>)
                catalog.search(devKey, "生成测试用文件", null, null, false, true).get("matches");
        assertThat(byShortTitle).extracting(row -> (String) row.get("name")).contains("hermit_dev__stage_text_file");

        McpSchema.Tool describeTool = catalog.tools(ALL_KEY, "2025-11-25").stream()
                .filter(t -> McpCatalog.DESCRIBE.equals(t.name()))
                .findFirst().orElseThrow();
        java.util.Map<String, Object> describeProps = (java.util.Map<String, Object>) describeTool.outputSchema().get("properties");
        assertThat(describeProps).containsKey("supportsIdempotencyKey");

        // 指南只在 content 里返回一份正文，不声明 outputSchema（声明了就必须再带一份 structuredContent）。
        McpSchema.Tool guideTool = catalog.devTools(devKey, true, true).stream()
                .filter(t -> McpCatalog.GUIDE.equals(t.name()))
                .findFirst().orElseThrow();
        assertThat(guideTool.outputSchema()).isNull();

        McpSchema.Tool captureGetTool = catalog.devTools(devKey, true, true).stream()
                .filter(t -> McpCatalog.CAPTURE_GET.equals(t.name()))
                .findFirst().orElseThrow();
        assertThat(captureGetTool.outputSchema()).isNull();
        assertThat(captureGetTool.description())
                .contains("前 10 条")
                .contains("128,000")
                .contains("truncated/remainingIndices")
                .contains("content");

        McpSchema.Tool trialRunTool = catalog.devTools(devKey, true, true).stream()
                .filter(t -> McpCatalog.TRIAL_RUN.equals(t.name()))
                .findFirst().orElseThrow();
        assertThat(trialRunTool.description()).contains("destructiveHint");

        McpSchema.Tool debugTraceList = catalog.devTools(devKey, true, true).stream()
                .filter(t -> McpCatalog.DEBUG_TRACE_LIST.equals(t.name()))
                .findFirst().orElseThrow();
        java.util.Map<String, Object> listOutProps = (java.util.Map<String, Object>) debugTraceList.outputSchema().get("properties");
        java.util.Map<String, Object> traceItemProps = (java.util.Map<String, Object>)
                ((java.util.Map<String, Object>) ((java.util.Map<String, Object>) listOutProps.get("traces")).get("items")).get("properties");
        assertThat(traceItemProps).containsKeys("ok", "errorCode", "timedOut", "durationMs");
        java.util.Map<String, Object> activeItemProps = (java.util.Map<String, Object>)
                ((java.util.Map<String, Object>) ((java.util.Map<String, Object>) listOutProps.get("activeCalls")).get("items")).get("properties");
        assertThat(activeItemProps).containsKey("waitingCount");

        // validate/save_local/mcp_configure 共用的 issueOutputSchema 补全所有实际返回字段
        McpSchema.Tool saveTool = catalog.devTools(devKey, true, true).stream()
                .filter(t -> McpCatalog.SAVE_LOCAL.equals(t.name()))
                .findFirst().orElseThrow();
        java.util.Map<String, Object> saveOutProps = (java.util.Map<String, Object>) saveTool.outputSchema().get("properties");
        assertThat(saveOutProps).containsKeys("previousVersion", "backupId", "removed", "requestId", "requestNote");

        // dry_run_response outputSchema.assert 展开 6 个子键，说明明确按当前 Crab 版本语义求值
        McpSchema.Tool dryRunTool = catalog.devTools(devKey, true, true).stream()
                .filter(t -> McpCatalog.DRY_RUN_RESPONSE.equals(t.name()))
                .findFirst().orElseThrow();
        assertThat(dryRunTool.description())
                .contains(dev.hermit.crab.engine.CrabVersion.CURRENT.toString())
                .contains("jsonpath");
        java.util.Map<String, Object> dryOutProps = (java.util.Map<String, Object>) dryRunTool.outputSchema().get("properties");
        java.util.Map<String, Object> assertProps = (java.util.Map<String, Object>)
                ((java.util.Map<String, Object>) dryOutProps.get("assert")).get("properties");
        assertThat(assertProps).containsKeys("passed", "sessionExpired", "businessError", "errorCode", "message", "failedIndex");

        // describe_capability 对内置工具声明 supportsIdempotencyKey: false
        assertThat(catalog.describe(devKey, McpCatalog.GUIDE, true).orElseThrow().get("supportsIdempotencyKey"))
                .isEqualTo(false);
        assertThat(catalog.describe(devKey, McpCatalog.CREATE_UPLOAD, true).orElseThrow().get("supportsIdempotencyKey"))
                .isEqualTo(false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void mcpGuideRendersInputAndOutputSchemasAndDirectIdempotencyOmitsDirectoryRefs() {
        ConchRegistry registry = new ConchRegistry();
        registry.put(ConchParser.parse("""
                conch: vendor_crm
                version: 1.0.0
                driver: mcp
                min_crab_version: 1.18.0
                title: 客户系统
                description: 源站 MCP。
                credentials: {}
                upstream:
                  url: https://crm.example.com/mcp
                  transport: streamable_http
                  auth: {type: headers}
                actions:
                  search_customer:
                    tool: searchCustomer
                    title: 搜索客户
                    description: 按关键字检索客户。
                    mcp: {read_only: true}
                    input_schema:
                      type: object
                      required: [keyword]
                      properties:
                        keyword: {type: string, description: 客户名称关键字}
                        limit: {type: integer, description: 返回条数}
                    output_schema:
                      type: object
                      properties:
                        total: {type: integer, description: 命中总数}
                  create_note:
                    tool: createNote
                    title: 新增跟进记录
                    description: 写一条客户跟进。
                    mcp: {read_only: false, destructive: false}
                    input_schema:
                      type: object
                      properties:
                        body: {type: string, description: 跟进内容}
                """), Origin.OFFICIAL);

        McpCatalog directCatalog = new McpCatalog(registry, (c, a) -> false, () -> false, 40);
        String guide = directCatalog.guide(ALL_KEY, "hermit://conches/vendor_crm/guide").orElseThrow();
        assertThat(guide)
                .contains("- `keyword` (string)，必填: 客户名称关键字")
                .contains("- `limit` (integer)，可选: 返回条数")
                .contains("- `total` (integer): 命中总数")
                .contains("- 由上游 MCP 工具返回（未声明固定 outputSchema）")
                .doesNotContain("参数:\n- 无")
                .doesNotContain("返回:\n- 无")
                .doesNotContain("\n示例:\n");

        McpSchema.Tool writeTool = directCatalog.tools(ALL_KEY, "2025-11-25").stream()
                .filter(t -> "vendor_crm__create_note".equals(t.name()))
                .findFirst().orElseThrow();
        java.util.Map<String, Object> writeProps = (java.util.Map<String, Object>)
                writeTool.inputSchema().get("properties");
        java.util.Map<String, Object> idem = (java.util.Map<String, Object>)
                writeProps.get("idempotencyKey");
        assertThat(idem).isNotNull();
        assertThat(String.valueOf(idem.get("description")))
                .doesNotContain("describe_capability")
                .doesNotContain("supportsIdempotencyKey");
    }

    @Test
    @SuppressWarnings("unchecked")
    void remoteDevReadOnlyTrialNarrowDryRunAndLocalMcpGuideMatchRuntimeBehavior() {
        ConchRegistry registry = new ConchRegistry();
        registry.put(ConchParser.parse("""
                conch: local_crm
                version: 1.0.0
                driver: mcp
                min_crab_version: 1.18.0
                title: 本地客户 MCP
                description: 本地测试 MCP。
                credentials: {}
                groups:
                  sales:
                    title: 销售
                upstream:
                  url: https://crm.example.com/mcp
                  transport: streamable_http
                  auth: {type: headers}
                actions:
                  complex_query:
                    group: sales
                    tool: complexQuery
                    title: 复杂查询
                    description: 含 oneOf 与附加字段。
                    mcp: {read_only: true}
                    input_schema:
                      type: object
                      oneOf:
                        - required: [id]
                      properties:
                        id: {type: string, description: 编号}
                    output_schema:
                      type: object
                      additionalProperties: true
                """), Origin.LOCAL);

        ApiKeyPrincipal allDev = new ApiKeyPrincipal(
                "k-all-dev", "all-dev",
                ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), false, true));
        ApiKeyPrincipal readOnlyDev = new ApiKeyPrincipal(
                "k-ro-dev", "ro-dev",
                ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), true, true));
        ApiKeyPrincipal narrowDev = new ApiKeyPrincipal(
                "k-narrow-dev", "narrow-dev",
                ApiKeyScope.explicit(false, Set.of("local_crm"), Set.of(), Set.of(), false, true));

        // 1. 远端连接不宣称不存在的 hermit_dev__guide，devEntryTool 声明 additionalProperties: false
        McpCatalog dirCatalog = new McpCatalog(registry, (c, a) -> false, () -> true, 0);
        McpCatalog directCatalog = new McpCatalog(registry, (c, a) -> false, () -> true, 40);

        List<java.util.Map<String, Object>> remoteSystems = (List<java.util.Map<String, Object>>)
                dirCatalog.listSystems(allDev, false).get("systems");
        java.util.Map<String, Object> remoteDevSys = remoteSystems.stream()
                .filter(s -> McpCatalog.DEV_CONCH.equals(s.get("conch")))
                .findFirst().orElseThrow();
        assertThat(String.valueOf(remoteDevSys.get("description")))
                .contains("hermit_dev__debug_trace")
                .doesNotContain("hermit_dev__guide");

        java.util.Map<String, Object> remoteOverview = directCatalog.devOverview(allDev, false);
        assertThat(String.valueOf(remoteOverview.get("description")))
                .contains("hermit_dev__debug_trace")
                .doesNotContain("hermit_dev__guide");

        McpSchema.Tool remoteEntry = directCatalog.tools(allDev, "2025-11-25", false).stream()
                .filter(t -> McpCatalog.DEV_CONCH.equals(t.name()))
                .findFirst().orElseThrow();
        assertThat(remoteEntry.description())
                .contains("hermit_dev__debug_trace")
                .doesNotContain("hermit_dev__guide");
        assertThat(remoteEntry.inputSchema().get("additionalProperties")).isEqualTo(false);
        assertThat(remoteEntry.annotations().readOnlyHint()).isTrue();

        // 2. 只读 devTools Key 对 hermit_dev__trial_run 的 readOnly/kind/callWith 在 devOverview 与 search 中一致为只读
        List<java.util.Map<String, Object>> roDevTools = (List<java.util.Map<String, Object>>)
                directCatalog.devOverview(readOnlyDev, true).get("tools");
        java.util.Map<String, Object> roTrial = roDevTools.stream()
                .filter(t -> McpCatalog.TRIAL_RUN.equals(t.get("name")))
                .findFirst().orElseThrow();
        assertThat(roTrial.get("readOnly")).isEqualTo(true);
        assertThat(roTrial.get("kind")).isEqualTo("read");
        assertThat(roTrial.get("callWith")).isEqualTo(McpCatalog.CALL);

        // 3. 窄范围 devTools Key 看不到 capture 工具，dry_run_response 描述不误导传 captureId + index
        McpSchema.Tool narrowDryRun = dirCatalog.devTools(narrowDev, true, true).stream()
                .filter(t -> McpCatalog.DRY_RUN_RESPONSE.equals(t.name()))
                .findFirst().orElseThrow();
        assertThat(narrowDryRun.description())
                .contains("内联模拟响应")
                .doesNotContain("captureId + index");

        // 4. 本地 MCP 包的根指南与分组指南同时标明本地未签名与源站 MCP 不可信；直接模式不提示 describe_capability
        String directRootGuide = directCatalog.guide(ALL_KEY, "hermit://conches/local_crm/guide").orElseThrow();
        assertThat(directRootGuide)
                .contains("来源：本地规则包")
                .contains("来源：源站 MCP。结果来自上游，不可信。");
        String directGroupGuide = directCatalog.guide(ALL_KEY, "hermit://conches/local_crm/groups/sales/guide").orElseThrow();
        assertThat(directGroupGuide)
                .contains("来源：本地规则包")
                .contains("来源：源站 MCP。结果来自上游，不可信。")
                .contains("tools/list")
                .doesNotContain("describe_capability(");

        String dirGroupGuide = dirCatalog.guide(ALL_KEY, "hermit://conches/local_crm/groups/sales/guide").orElseThrow();
        assertThat(dirGroupGuide)
                .contains("来源：本地规则包")
                .contains("来源：源站 MCP。结果来自上游，不可信。")
                .contains("describe_capability(name=\"local_crm__complex_query\")");
    }

    private static String groupedYaml(String conch, int ungroupedCount) {
        StringBuilder actions = new StringBuilder();
        for (int i = 1; i <= ungroupedCount; i++) {
            actions.append("""
                      top_%d:
                        title: 顶层 %d
                        description: 顶层能力 %d
                        idempotent: true
                        mcp: {expose: true, read_only: true}
                        steps:
                          - set: {ok: "yes"}
                        output:
                          ok: {type: string, description: 结果}
                        examples:
                          - input: {}
                            output: {ok: "yes"}
                        notes: 无
                        related: []
                    """.formatted(i, i, i));
        }
        actions.append("""
                  hr_read:
                    group: hr
                    title: 查询员工
                    description: 人事能力
                    idempotent: true
                    mcp: {expose: true, read_only: true}
                    steps:
                      - set: {ok: "yes"}
                    output:
                      ok: {type: string, description: 结果}
                    examples:
                      - input: {}
                        output: {ok: "yes"}
                    notes: 无
                    related: []
                """);
        return """
                conch: %s
                version: 1.0.0
                driver: http
                min_crab_version: 1.10.0
                base_url: http://127.0.0.1:9
                title: 示例系统
                description: 测试目录与指南
                credentials: {}
                groups:
                  hr:
                    title: 人事
                actions:
                %s
                """.formatted(conch, actions);
    }

    @Test
    void directoryToolsKeepStaticDevDescriptionsAndPrefixMatchersAvoidFalsePositives() {
        ConchRegistry registry = new ConchRegistry();
        java.util.concurrent.atomic.AtomicBoolean devMode = new java.util.concurrent.atomic.AtomicBoolean(false);
        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, devMode::get, 0);
        ApiKeyPrincipal devKey = new ApiKeyPrincipal(
                "k-dev", "dev", ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), false, true));

        List<McpSchema.Tool> toolsOff = catalog.tools(devKey, "2025-11-25");
        devMode.set(true);
        List<McpSchema.Tool> toolsOn = catalog.tools(devKey, "2025-11-25");
        // 目录模式 tools/list 不随开发者模式开关变动，保证大模型 Prompt Cache 命中率。
        assertThat(toolsOn).isEqualTo(toolsOff);
        assertThat(toolsOn).extracting(McpSchema.Tool::name).containsExactly(
                McpCatalog.LIST_SYSTEMS, McpCatalog.SEARCH, McpCatalog.DESCRIBE,
                McpCatalog.CALL, McpCatalog.CALL_WRITE, McpCatalog.CALL_SENSITIVE);

        java.util.Map<String, String> desc = new java.util.LinkedHashMap<>();
        for (McpSchema.Tool tool : toolsOn) {
            desc.put(tool.name(), tool.description());
        }
        assertThat(desc.get(McpCatalog.LIST_SYSTEMS)).contains("hermit_dev");
        assertThat(desc.get(McpCatalog.SEARCH)).contains("conch=\"hermit_dev\"");
        assertThat(desc.get(McpCatalog.DESCRIBE)).contains("hermit_dev__*").contains("不带客户端服务前缀");
        assertThat(desc.get(McpCatalog.CALL))
                .contains("hermit_dev__guide")
                .contains("hermit_dev__read_yaml")
                .contains("hermit_dev__validate")
                .contains("hermit_dev__debug_trace");
        assertThat(desc.get(McpCatalog.CALL_WRITE))
                .contains("hermit_dev__save_local")
                .contains("hermit_dev__trial_run")
                .contains("hermit_dev__test_login")
                .doesNotContain(McpCatalog.CREATE_UPLOAD);

        // 客户端服务名前缀识别：命中真实客户端前缀，不误伤业务包能力名。
        assertThat(McpCatalog.matchPrefixedDirectoryTool("hermit_list_systems")).isEqualTo(McpCatalog.LIST_SYSTEMS);
        assertThat(McpCatalog.matchPrefixedDirectoryTool("hermit__list_systems")).isEqualTo(McpCatalog.LIST_SYSTEMS);
        assertThat(McpCatalog.matchPrefixedDirectoryTool("mcp__hermit__call_capability")).isEqualTo(McpCatalog.CALL);
        assertThat(McpCatalog.matchPrefixedDirectoryTool("my_crab_search_capabilities")).isEqualTo(McpCatalog.SEARCH);
        assertThat(McpCatalog.matchPrefixedDirectoryTool("oa__list_systems")).isNull();
        assertThat(McpCatalog.matchPrefixedDirectoryTool("secret_conch__call_capability")).isNull();
        assertThat(McpCatalog.matchPrefixedDirectoryTool("list_systems")).isNull();

        assertThat(McpCatalog.matchPrefixedDevTool("hermit_hermit_dev__guide")).isEqualTo(McpCatalog.GUIDE);
        assertThat(McpCatalog.matchPrefixedDevTool("hermit__hermit_dev__guide")).isEqualTo(McpCatalog.GUIDE);
        assertThat(McpCatalog.matchPrefixedDevTool("mcp__hermit__hermit_dev__save_local")).isEqualTo(McpCatalog.SAVE_LOCAL);
        assertThat(McpCatalog.matchPrefixedDevTool("other_hermit_dev__guide")).isNull();
        assertThat(McpCatalog.matchPrefixedDevTool("hermit_dev__guide")).isNull();

        // 敏感写操作在指令、工具描述与参数 Schema 中均明确引导首次调用就带唯一随机 idempotencyKey
        assertThat(McpCatalog.INSTRUCTIONS)
                .contains("敏感写操作")
                .contains("首次调用")
                .contains("UUID")
                .contains("idempotencyKey");
        assertThat(desc.get(McpCatalog.CALL_SENSITIVE))
                .contains("首次调用")
                .contains("idempotencyKey");
        McpSchema.Tool sensitiveTool = toolsOn.stream()
                .filter(t -> McpCatalog.CALL_SENSITIVE.equals(t.name()))
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> sensitiveProps = (java.util.Map<String, Object>)
                sensitiveTool.inputSchema().get("properties");
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> sensitiveIdem = (java.util.Map<String, Object>)
                sensitiveProps.get("idempotencyKey");
        assertThat(String.valueOf(sensitiveIdem.get("description")))
                .contains("强烈建议填写")
                .contains("首次调用")
                .contains("切勿复用固定常量");

        ConchRegistry directReg = new ConchRegistry();
        directReg.put(ConchParser.parse("""
                conch: ops
                version: 1.0.0
                driver: http
                min_crab_version: 1.10.0
                base_url: http://127.0.0.1:9
                title: 运维系统
                description: 测试直接模式敏感能力幂等键指引
                credentials: {}
                actions:
                  purge:
                    title: 清理数据
                    description: 不可逆删除
                    method: POST
                    mcp: {expose: true, destructive: true}
                    input:
                      id: {type: string, required: true, description: 目标编号}
                    steps:
                      - set: {ok: "yes"}
                    output:
                      ok: {type: string, description: 结果, value: "{{ok}}"}
                    examples: [{input: {id: "1"}, output: {ok: "yes"}}]
                    notes: 不可逆
                    related: []
                """));
        McpCatalog directCatalog = new McpCatalog(directReg, (c, a) -> false, () -> false, 20);
        McpSchema.Tool directSensitive = directCatalog.tools(ALL_KEY, "2025-11-25").stream()
                .filter(t -> "ops__purge".equals(t.name()))
                .findFirst().orElseThrow();
        assertThat(directSensitive.description()).contains("首次调用").contains("UUID");
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> directProps = (java.util.Map<String, Object>)
                directSensitive.inputSchema().get("properties");
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> directIdem = (java.util.Map<String, Object>)
                directProps.get("idempotencyKey");
        assertThat(String.valueOf(directIdem.get("description")))
                .contains("强烈建议填写")
                .contains("首次调用")
                .doesNotContain("describe_capability")
                .doesNotContain("supportsIdempotencyKey");
    }
}
