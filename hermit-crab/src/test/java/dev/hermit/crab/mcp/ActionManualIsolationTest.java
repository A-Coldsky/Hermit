package dev.hermit.crab.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.validate.ConchValidator;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.engine.ConchRegistry;
import dev.hermit.crab.engine.CrabVersion;
import dev.hermit.crab.gateway.CrabHttpServer;
import dev.hermit.crab.gateway.OpenApiDocument;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyPrincipal;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.Origin;
import dev.hermit.crab.sync.LocalConches;
import dev.hermit.crab.upstream.McpToolMerge;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * 验证 1.19.0 能力级人工说明 {@code actions.<name>.manual}：
 * 1. 严格隔离，绝不泄漏到 MCP（direct tools/list、describe、search、resources/read）或 OpenAPI；
 * 2. MCP 上游包的 {@code mcp_configure} / {@code mcp_refresh} / {@code compactYaml} 全链路保留与自动抬高版本；
 * 3. Crab 控制台详情接口准确返回 {@code manual}（存量未写返回 {@code null}，不做降级）与 {@code kind}/{@code destructive}。
 */
class ActionManualIsolationTest {

    private static final String SENTINEL = "ZXQHUMANONLY918273";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ApiKeyPrincipal ALL_KEY = new ApiKeyPrincipal(
            "k-all", "all", ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), false));

    @TempDir
    Path temp;

    private static String httpPackageWithManual() {
        return """
                conch: manual_http
                version: 1.0.0
                driver: http
                min_crab_version: 1.19.0
                base_url: http://127.0.0.1:18080
                title: 报销示例
                description: 用于测试人工说明隔离的 HTTP 规则包。
                credentials: {}
                actions:
                  submit_claim:
                    title: 提交报销单
                    description: 为当前员工提交费用报销审批单。
                    manual: |
                      帮你正式发起一条报销审批申请。

                      - **标记**：%s
                      - **操作影响**：会生成正式审批单并触发财务审核。
                    method: POST
                    mcp: {expose: true, destructive: true}
                    input:
                      amount: {type: number, required: true, description: 金额}
                    steps:
                      - request: {method: POST, path: /api/claim, json: {amount: "{{input.amount}}"}}
                      - assert: {status: 200}
                    output:
                      ok: {type: boolean, description: 是否成功, value: "true"}
                    examples:
                      - input: {amount: 100}
                        output: {ok: true}
                    notes: 提交后不可自行删除。
                    related: []
                """.formatted(SENTINEL);
    }

    private static String mcpPackageWithManual() {
        return """
                conch: manual_mcp
                version: 1.0.0
                driver: mcp
                min_crab_version: 1.19.0
                title: 工单 MCP
                description: 用于测试人工说明隔离的上游 MCP 规则包。
                credentials: {}
                upstream:
                  url: https://mcp.example.com/mcp
                  transport: streamable_http
                  auth: {type: headers}
                actions:
                  search_ticket:
                    tool: search_tickets
                    title: 查询工单
                    description: 按编号或关键词查询客服工单。
                    manual: |
                      帮你查客服工单当前进度。%s
                    mcp: {expose: true, read_only: true, destructive: false}
                    input_schema:
                      type: object
                      properties:
                        q: {type: string, description: 关键词}
                    notes: 只读工具。
                    related: []
                """.formatted(SENTINEL);
    }

    @Test
    void manualNeverLeaksIntoMcpOrOpenApiForHttpAndMcpPackages() throws Exception {
        CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("home")), CrabConfig.defaults());
        try {
            ConchRegistry registry = runtime.registry();
            ConchDoc httpDoc = ConchParser.parse(httpPackageWithManual());
            ConchDoc mcpDoc = ConchParser.parse(mcpPackageWithManual());
            registry.put(httpDoc, Origin.OFFICIAL);
            registry.put(mcpDoc, Origin.OFFICIAL);

            // 1. 直接模式 tools/list
            McpCatalog directCatalog = new McpCatalog(registry, (c, a) -> false, () -> false, 40);
            List<McpSchema.Tool> directTools = directCatalog.tools(ALL_KEY, "2025-11-25");
            assertThat(directTools).hasSize(2);
            assertThat(ApiJson.write(directTools)).doesNotContain(SENTINEL);

            // 2. 目录模式 describe_capability
            McpCatalog dirCatalog = new McpCatalog(registry, (c, a) -> false, () -> false, 0);
            Map<String, Object> httpDesc = dirCatalog.describe(ALL_KEY, "manual_http__submit_claim").orElseThrow();
            Map<String, Object> mcpDesc = dirCatalog.describe(ALL_KEY, "manual_mcp__search_ticket").orElseThrow();
            assertThat(ApiJson.write(httpDesc)).doesNotContain(SENTINEL);
            assertThat(ApiJson.write(mcpDesc)).doesNotContain(SENTINEL);

            // 3. search_capabilities：既不能通过 manual 里的关键词搜到，也不出现在返回行里
            Map<String, Object> sentinelSearch = dirCatalog.search(ALL_KEY, SENTINEL, null, null, false);
            assertThat(sentinelSearch.get("total")).isEqualTo(0);
            Map<String, Object> normalSearch = dirCatalog.search(ALL_KEY, null, "manual_http", null, false);
            assertThat(ApiJson.write(normalSearch)).doesNotContain(SENTINEL);

            // 4. MCP resources/read（自动生成的系统指南）
            String httpGuide = dirCatalog.guide(ALL_KEY, "hermit://conches/manual_http/guide").orElseThrow();
            String mcpGuide = dirCatalog.guide(ALL_KEY, "hermit://conches/manual_mcp/guide").orElseThrow();
            assertThat(httpGuide).doesNotContain(SENTINEL);
            assertThat(mcpGuide).doesNotContain(SENTINEL);

            // 5. OpenAPI 3.1
            String openApi = ApiJson.write(OpenApiDocument.document(runtime, 7777, ALL_KEY));
            assertThat(openApi).doesNotContain(SENTINEL);
        } finally {
            runtime.close();
        }
    }

    @Test
    void mcpConfigureSetsAndClearsManualBumpsVersionAndRefreshPreservesIt() throws Exception {
        String baseMcp = """
                conch: crm_mcp
                version: 1.0.0
                driver: mcp
                min_crab_version: 1.1.0
                title: 客户管理
                description: 上游客户 MCP 服务。
                credentials: {}
                upstream:
                  url: https://crm.example.com/mcp
                  transport: streamable_http
                  auth: {type: headers}
                actions:
                  find_customer:
                    tool: findCustomer
                    title: 查找客户
                    description: 按名称检索客户基础资料。
                    mcp: {expose: true, read_only: true, destructive: false}
                    input_schema:
                      type: object
                      properties:
                        keyword: {type: string}
                    notes: 只读。
                    related: []
                """;

        // 1. mcp_configure 写入 manual，并自动把 min_crab_version 抬高到 1.19.0
        McpToolMerge.ConfigureOutcome configured = McpToolMerge.configure(
                baseMcp.getBytes(StandardCharsets.UTF_8),
                Map.of("actions", Map.of(
                        "find_customer", Map.of("manual", "帮你查客户资料。\n\n- **操作影响**：只读，不修改任何数据。"))));
        ConchDoc configuredDoc = ConchParser.parse(new String(configured.yaml(), StandardCharsets.UTF_8));
        assertThat(configuredDoc.minCrabVersion().toString()).isEqualTo("1.19.0");
        assertThat(configuredDoc.actions().get("find_customer").manual()).contains("帮你查客户资料");
        assertThat(ConchValidator.validate(configuredDoc, ConchValidator.Context.of(CrabVersion.CURRENT)).errors())
                .isEmpty();

        // 2. compactYaml 省略大 schema 时保留 manual
        String compact = McpToolMerge.compactYaml(configured.yaml());
        assertThat(compact).contains("帮你查客户资料").doesNotContain("input_schema");

        // 3. mcp_refresh 刷新上游工具 schema 后保留已有 manual
        ObjectNode upstreamTool = JSON.createObjectNode();
        upstreamTool.put("name", "findCustomer");
        upstreamTool.put("description", "upstream desc updated");
        ObjectNode schema = upstreamTool.putObject("inputSchema");
        schema.put("type", "object");
        schema.putObject("properties").putObject("keyword").put("type", "string");
        byte[] refreshed = McpToolMerge.rewrite(
                configured.yaml(),
                List.of(upstreamTool),
                "2025-11-25",
                "crm-mcp",
                "2.0.0",
                Instant.parse("2026-12-20T08:00:00Z"));
        ConchDoc refreshedDoc = ConchParser.parse(new String(refreshed, StandardCharsets.UTF_8));
        assertThat(refreshedDoc.actions().get("find_customer").manual()).contains("帮你查客户资料");

        // 4. mcp_configure 传 null 可清空 manual
        McpToolMerge.ConfigureOutcome cleared = McpToolMerge.configure(
                refreshed,
                Map.of("actions", Map.of("find_customer", Map.of("manual", ""))));
        ConchDoc clearedDoc = ConchParser.parse(new String(cleared.yaml(), StandardCharsets.UTF_8));
        assertThat(clearedDoc.actions().get("find_customer").manual()).isNull();
        assertThat(clearedDoc.actions().get("find_customer").manualDeclared()).isFalse();
    }

    @Test
    void consoleDetailReturnsManualOrNullWithoutFallbackAndWarnsLiteralBearerInManual() throws Exception {
        CrabRuntime runtime = CrabRuntime.open(
                new CrabPaths(temp.resolve("console")),
                CrabConfig.defaults().withListen("127.0.0.1", 0));
        CrabHttpServer server = new CrabHttpServer(runtime);
        server.start();
        try {
            runtime.localConches().importBytes(httpPackageWithManual().getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            String legacyWithoutManual = """
                    conch: legacy_http
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.18.0
                    base_url: http://127.0.0.1:18080
                    title: 存量旧包
                    description: 没有填写 manual 的存量能力包。
                    credentials: {}
                    actions:
                      ping:
                        title: 心跳查询
                        description: 存量能力描述，绝不降级成 manual。
                        method: GET
                        idempotent: true
                        mcp: {expose: true, read_only: true}
                        steps:
                          - set: {ok: "yes"}
                        output:
                          ok: {type: string, description: 状态}
                        examples:
                          - input: {}
                            output: {ok: "yes"}
                        notes: 存量备注。
                        related: []
                    """;
            runtime.localConches().importBytes(legacyWithoutManual.getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);

            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> withManualRes = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/console/api/conches/manual_http"))
                            .header("X-Hermit-Console", "1")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(withManualRes.statusCode()).isEqualTo(200);
            JsonNode withCap = JSON.readTree(withManualRes.body()).path("data").path("capabilities").get(0);
            assertThat(withCap.path("manual").asText()).contains(SENTINEL);
            assertThat(withCap.path("kind").asText()).isEqualTo("sensitive");
            assertThat(withCap.path("destructive").asBoolean()).isTrue();

            HttpResponse<String> legacyRes = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/console/api/conches/legacy_http"))
                            .header("X-Hermit-Console", "1")
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(legacyRes.statusCode()).isEqualTo(200);
            JsonNode legacyCap = JSON.readTree(legacyRes.body()).path("data").path("capabilities").get(0);
            assertThat(legacyCap.path("manual").isNull()).isTrue();
            assertThat(legacyCap.path("kind").asText()).isEqualTo("read");
            assertThat(legacyCap.path("destructive").asBoolean()).isFalse();

            // manual 里误写明文 Bearer 令牌触发 LITERAL_CREDENTIAL 警告
            String leakedBearer = httpPackageWithManual().replace(SENTINEL, "Authorization: Bearer sk_live_1234567890abcdef");
            LocalConches.CheckResult checked = runtime.localConches().check(leakedBearer.getBytes(StandardCharsets.UTF_8));
            assertThat(checked.warnings()).anyMatch(w ->
                    "LITERAL_CREDENTIAL".equals(w.code()) && "actions.submit_claim.manual".equals(w.path()));
        } finally {
            server.close();
            runtime.close();
        }
    }
}
