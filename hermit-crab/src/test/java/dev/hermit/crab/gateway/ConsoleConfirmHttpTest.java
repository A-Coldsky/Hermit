package dev.hermit.crab.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.runtime.Invoker;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CreatedApiKey;
import dev.hermit.crab.upstream.McpToolMerge;

/**
 * 1.21.0 高风险能力带外控制台强确认（{@code mcp.console_confirm: true}）全链路测试：
 * HTTP / MCP 调用拦截与去重、API Key 禁止自批、防参数/规则调包（TOCTOU）、一次性消费、
 * 拒绝与作废（改规则/停用能力/吊销 Key）、审计记录、OpenAPI 标注、AI 试跑防绕过以及 {@code mcp_configure} 支持。
 */
class ConsoleConfirmHttpTest {

    private static final String PASSWORD = "ConsoleConfirmSecret-3f8a9d1c";

    @TempDir
    Path temp;

    private static String highRiskConchYaml(String version) {
        return """
                conch: finance_ops
                version: %s
                driver: http
                min_crab_version: 1.21.0
                title: 财务打款系统
                description: 验证高风险能力控制台带外强确认。
                base_url: http://127.0.0.1:9
                credentials: {}
                actions:
                  wire_transfer:
                    title: 发起对公转账
                    description: 向收款账户划转资金，提交后不可撤回。
                    manual: |
                      执行真实资金划转，请在控制台逐项核对收款方与金额。
                    method: POST
                    mcp: { expose: true, destructive: true, console_confirm: true }
                    input:
                      recipient: { type: string, required: true, description: 收款户名 }
                      amount: { type: number, required: true, description: 金额 }
                    steps:
                      - set: { receipt: "RCPT-{{input.recipient}}-{{input.amount}}" }
                    output:
                      receipt: { type: string, description: 回执号, value: "{{receipt}}" }
                    examples:
                      - input: { recipient: "Acme", amount: 500 }
                        output: { receipt: "RCPT-Acme-500" }
                    notes: 极端高风险操作。
                    related: []
                """.formatted(version);
    }

    @Test
    void httpFlowRequiresConsoleApprovalEnforcesExactMatchSingleUseAndAudit() throws Exception {
        try (TestServer server = TestServer.open(temp, PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            byte[] yaml = highRiskConchYaml("1.0.0").getBytes(StandardCharsets.UTF_8);
            server.runtime.localConches().importBytes(yaml, Actors.CONSOLE);
            assertThat(server.console("POST", "/console/api/conches/finance_ops/accounts",
                    "{\"name\":\"treasury\"}", true).status()).isEqualTo(200);

            ConchDoc doc = server.runtime.registry().active("finance_ops").orElseThrow().doc();
            String snap = Invoker.snapshotToken(doc);
            String payload = "{\"recipient\":\"Acme\",\"amount\":50000}";

            // 1. 即使带上 X-Hermit-Confirm: true 与有效快照令牌，依然拦截并返回 409 CONSOLE_CONFIRM_REQUIRED
            HttpRequest firstReq = HttpRequest.newBuilder(URI.create(server.base() + "/api/finance_ops/wire_transfer"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + server.apiKey.plaintext())
                    .header("X-Hermit-Account", "treasury")
                    .header("X-Hermit-Confirm", "true")
                    .header("X-Hermit-Confirm-Token", snap)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            HttpResponse<String> first = server.http.send(firstReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(first.statusCode()).isEqualTo(409);
            JsonNode firstJson = ApiJson.tree(first.body());
            assertThat(firstJson.path("error").path("code").asText()).isEqualTo("CONSOLE_CONFIRM_REQUIRED");
            String approvalId = firstJson.path("data").path("approvalId").asText();
            assertThat(approvalId).isNotBlank();
            assertThat(firstJson.path("data").path("tasksUrl").asText()).endsWith("/console/tasks");

            // 2. 相同参数重复调用复用同一审批单（去重防刷屏）
            HttpResponse<String> dup = server.http.send(firstReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(dup.statusCode()).isEqualTo(409);
            assertThat(ApiJson.tree(dup.body()).path("data").path("approvalId").asText()).isEqualTo(approvalId);

            // 3. 控制台待办事项包含该审批单并计入 realtime 与 badge
            TestServer.Reply tasks = server.console("GET", "/console/api/tasks", null, true);
            assertThat(tasks.status()).isEqualTo(200);
            JsonNode approvals = tasks.json().path("data").path("consoleApprovals");
            assertThat(approvals).hasSize(1);
            assertThat(approvals.get(0).path("id").asText()).isEqualTo(approvalId);
            assertThat(approvals.get(0).path("action").asText()).isEqualTo("wire_transfer");
            assertThat(approvals.get(0).path("input").path("amount").asInt()).isEqualTo(50000);
            assertThat(tasks.json().path("data").path("counts").path("realtime").asInt()).isEqualTo(1);

            // 4. 详情接口暴露 consoleConfirm: true，OpenAPI 标注 x-hermit-console-confirm: true
            TestServer.Reply detail = server.console("GET", "/console/api/conches/finance_ops", null, true);
            assertThat(detail.json().path("data").path("capabilities").get(0).path("consoleConfirm").asBoolean()).isTrue();
            TestServer.Reply openapi = server.call("GET", "/openapi.json", server.apiKey.plaintext(), null, null, null);
            assertThat(openapi.status()).isEqualTo(200);
            JsonNode op = openapi.json().path("paths").path("/api/finance_ops/wire_transfer").path("post");
            assertThat(op.path("x-hermit-console-confirm").asBoolean()).isTrue();

            // 5. API Key 绝不能调用控制台批准接口（403）
            HttpRequest forged = HttpRequest.newBuilder(
                            URI.create(server.base() + "/console/api/approvals/" + approvalId + "/approve"))
                    .header("Authorization", "Bearer " + server.apiKey.plaintext())
                    .header("X-Hermit-Console", "1")
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build();
            HttpResponse<String> forgedRes = server.http.send(forged, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(forgedRes.statusCode()).isEqualTo(403);

            // 6. 控制台人工批准
            TestServer.Reply approve = server.console("POST", "/console/api/approvals/" + approvalId + "/approve", "{}", true);
            assertThat(approve.status()).isEqualTo(200);
            assertThat(approve.json().path("data").path("ok").asBoolean()).isTrue();

            // 7. 防调包：修改金额为 50001 后不能消费刚批准的票据，重新返回 409
            TestServer.Reply tampered = server.call(
                    "POST", "/api/finance_ops/wire_transfer", server.apiKey.plaintext(), "treasury", null,
                    "{\"recipient\":\"Acme\",\"amount\":50001}");
            assertThat(tampered.status()).isEqualTo(409);
            assertThat(tampered.json().path("error").path("code").asText()).isEqualTo("CONSOLE_CONFIRM_REQUIRED");

            // 8. 原样参数重试 -> 放行执行成功！
            TestServer.Reply executed = server.call(
                    "POST", "/api/finance_ops/wire_transfer", server.apiKey.plaintext(), "treasury", null, payload);
            assertThat(executed.status()).isEqualTo(200);
            assertThat(executed.json().path("data").path("receipt").asText()).isEqualTo("RCPT-Acme-50000");

            // 9. 一次性消费：再次以相同参数调用必须重新走控制台审批
            TestServer.Reply third = server.call(
                    "POST", "/api/finance_ops/wire_transfer", server.apiKey.plaintext(), "treasury", null, payload);
            assertThat(third.status()).isEqualTo(409);
            assertThat(third.json().path("error").path("code").asText()).isEqualTo("CONSOLE_CONFIRM_REQUIRED");

            // 10. 审计日志已记录 CONSOLE_CONFIRM_APPROVED
            TestServer.Reply audit = server.console("GET", "/console/api/audit?conch=finance_ops", null, true);
            assertThat(audit.status()).isEqualTo(200);
            assertThat(audit.body()).contains("CONSOLE_CONFIRM_APPROVED");
        }
    }

    @Test
    void rejectionAndInvalidationsDiscardTicketsAndBlockDevTrialBypass() throws Exception {
        try (TestServer server = TestServer.open(temp, PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            server.runtime.localConches().importBytes(
                    highRiskConchYaml("1.0.0").getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            assertThat(server.console("POST", "/console/api/conches/finance_ops/accounts",
                    "{\"name\":\"treasury\"}", true).status()).isEqualTo(200);

            String payload = "{\"recipient\":\"Beta\",\"amount\":888}";
            TestServer.Reply pending = server.call(
                    "POST", "/api/finance_ops/wire_transfer", server.apiKey.plaintext(), "treasury", null, payload);
            String id = pending.json().path("data").path("approvalId").asText();

            // 拒绝并记审计
            TestServer.Reply reject = server.console(
                    "POST", "/console/api/approvals/" + id + "/reject", "{\"reason\":\"金额核对不符\"}", true);
            assertThat(reject.status()).isEqualTo(200);
            TestServer.Reply afterReject = server.console("GET", "/console/api/tasks", null, true);
            assertThat(afterReject.json().path("data").path("consoleApprovals")).isEmpty();
            assertThat(server.console("GET", "/console/api/audit?conch=finance_ops", null, true).body())
                    .contains("CONSOLE_CONFIRM_REJECTED");

            // 批准后若规则包被覆盖升级，旧票据立即失效（TOCTOU 防护）
            TestServer.Reply pending2 = server.call(
                    "POST", "/api/finance_ops/wire_transfer", server.apiKey.plaintext(), "treasury", null, payload);
            String id2 = pending2.json().path("data").path("approvalId").asText();
            assertThat(server.console("POST", "/console/api/approvals/" + id2 + "/approve", "{}", true).status())
                    .isEqualTo(200);
            server.runtime.localConches().importBytes(
                    highRiskConchYaml("1.0.1").getBytes(StandardCharsets.UTF_8), Actors.CONSOLE, true);
            TestServer.Reply stale = server.call(
                    "POST", "/api/finance_ops/wire_transfer", server.apiKey.plaintext(), "treasury", null, payload);
            assertThat(stale.status()).isEqualTo(409);
            assertThat(stale.json().path("error").path("code").asText()).isEqualTo("CONSOLE_CONFIRM_REQUIRED");

            // 吊销 API Key 会作废该 Key 的待审批单
            CreatedApiKey ephemeral = server.runtime.admin().createApiKey(
                    "temp", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CONSOLE);
            TestServer.Reply p3 = server.call(
                    "POST", "/api/finance_ops/wire_transfer", ephemeral.plaintext(), "treasury", null, payload);
            assertThat(p3.status()).isEqualTo(409);
            assertThat(server.console("DELETE", "/console/api/apikeys/" + ephemeral.id(), null, true).status())
                    .isEqualTo(200);
            assertThat(server.runtime.consoleApprovals().listPending())
                    .noneMatch(e -> e.key().apiKeyId().equals(ephemeral.id()));

            // 开发者模式：AI 经 API Key 调 trialLocal 禁止绕过 console_confirm，控制台人类点击（principal=null）允许试跑
            assertThat(server.console("POST", "/console/api/debug", "{\"enabled\":true}", true).status())
                    .isEqualTo(200);
            CreatedApiKey devKey = server.runtime.admin().createApiKey(
                    "dev", new ApiKeyScope(Set.of(), Set.of(), false, true), Actors.CONSOLE);
            var principal = server.runtime.apiKeys().authenticate(devKey.plaintext()).orElseThrow();
            ConchDoc curDoc = server.runtime.registry().active("finance_ops").orElseThrow().doc();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> server.runtime.trialLocal(
                    "finance_ops", "wire_transfer", java.util.Optional.of("treasury"),
                    Map.of("recipient", "X", "amount", 1), "tr-ai-trial", devKey.id(),
                    curDoc, principal, true))
                    .isInstanceOf(dev.hermit.crab.runtime.TrialRejected.class)
                    .extracting(e -> ((dev.hermit.crab.runtime.TrialRejected) e).code())
                    .isEqualTo(dev.hermit.common.error.ErrorCode.CONSOLE_CONFIRM_REQUIRED);

            var consoleTrial = server.runtime.trialLocal(
                    "finance_ops", "wire_transfer", java.util.Optional.of("treasury"),
                    Map.of("recipient", "X", "amount", 1), "tr-console-trial");
            assertThat(consoleTrial.success()).isTrue();
        }
    }

    @Test
    void mcpDirectoryModeAndMcpConfigureSupportConsoleConfirm() throws Exception {
        try (TestServer server = TestServer.open(temp, PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            server.runtime.localConches().importBytes(
                    highRiskConchYaml("1.0.0").getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            assertThat(server.console("POST", "/console/api/conches/finance_ops/accounts",
                    "{\"name\":\"treasury\"}", true).status()).isEqualTo(200);

            // 初始化 MCP 会话
            String sessionId = initMcp(server);

            // describe_capability 与 search_capabilities 均暴露 consoleConfirm: true
            JsonNode described = mcpToolCall(server, sessionId, 2, "describe_capability",
                    Map.of("name", "finance_ops__wire_transfer"));
            assertThat(described.path("structuredContent").path("consoleConfirm").asBoolean()).isTrue();
            assertThat(described.path("structuredContent").path("callWith").asText()).isEqualTo("call_sensitive_capability");

            JsonNode searched = mcpToolCall(server, sessionId, 3, "search_capabilities",
                    Map.of("conch", "finance_ops"));
            assertThat(searched.path("structuredContent").path("matches").get(0).path("consoleConfirm").asBoolean())
                    .isTrue();

            // 通过 call_sensitive_capability 调用 -> 返回 CONSOLE_CONFIRM_REQUIRED 与审批单号/控制台链接
            Map<String, Object> callArgs = Map.of(
                    "name", "finance_ops__wire_transfer",
                    "account", "treasury",
                    "arguments", Map.of("recipient", "Gamma", "amount", 1234));
            JsonNode blocked = mcpToolCall(server, sessionId, 4, "call_sensitive_capability", callArgs);
            assertThat(blocked.path("isError").asBoolean()).isTrue();
            JsonNode err = blocked.path("structuredContent").path("error");
            assertThat(err.path("code").asText()).isEqualTo("CONSOLE_CONFIRM_REQUIRED");
            String approvalId = err.path("approvalId").asText();
            assertThat(approvalId).isNotBlank();
            assertThat(err.path("tasksUrl").asText()).endsWith("/console/tasks");
            assertThat(err.path("hint").asText()).contains("批准");

            // 控制台批准后，原样重试 call_sensitive_capability 成功
            assertThat(server.console("POST", "/console/api/approvals/" + approvalId + "/approve", "{}", true).status())
                    .isEqualTo(200);
            JsonNode ok = mcpToolCall(server, sessionId, 5, "call_sensitive_capability", callArgs);
            assertThat(ok.path("isError").asBoolean()).isFalse();
            assertThat(ok.path("structuredContent").path("receipt").asText()).isEqualTo("RCPT-Gamma-1234");
        }

        // McpToolMerge.configure 支持 consoleConfirm 并自动抬高 min_crab_version 至 1.21.0
        String mcpYaml = """
                conch: db_mcp
                version: 1.0.0
                driver: mcp
                min_crab_version: 1.19.0
                title: 数据库 MCP
                description: 测试 mcp_configure 配置 consoleConfirm。
                credentials: {}
                upstream:
                  url: https://mcp.example.com/mcp
                  transport: streamable_http
                  auth: { type: headers }
                actions:
                  drop_db:
                    tool: drop_db
                    title: 删除数据库
                    description: 删除目标库。
                    manual: 永久删除数据库。
                    mcp: { expose: true, read_only: false, destructive: true }
                    input_schema: { type: object, properties: { db: { type: string } } }
                    examples: []
                    notes: 高危。
                    related: []
                """;
        McpToolMerge.ConfigureOutcome configured = McpToolMerge.configure(
                mcpYaml.getBytes(StandardCharsets.UTF_8),
                Map.of("actions", Map.of("drop_db", Map.of("consoleConfirm", true))));
        ConchDoc parsed = ConchParser.parse(new String(configured.yaml(), StandardCharsets.UTF_8));
        assertThat(parsed.minCrabVersion().toString()).isEqualTo("1.21.0");
        assertThat(parsed.actions().get("drop_db").mcp().consoleConfirm()).isTrue();
    }

    private static String initMcp(TestServer server) throws Exception {
        String initBody = ApiJson.write(Map.of(
                "jsonrpc", "2.0",
                "id", 1,
                "method", "initialize",
                "params", Map.of(
                        "protocolVersion", "2025-11-25",
                        "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "test-client", "version", "1.0"))));
        HttpRequest req = HttpRequest.newBuilder(URI.create(server.base() + "/mcp"))
                .header("Authorization", "Bearer " + server.apiKey.plaintext())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(initBody))
                .build();
        HttpResponse<String> res = server.http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(res.statusCode()).isEqualTo(200);
        return res.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    private static JsonNode mcpToolCall(
            TestServer server, String sessionId, int id, String toolName, Map<String, Object> args) throws Exception {
        String body = ApiJson.write(Map.of(
                "jsonrpc", "2.0",
                "id", id,
                "method", "tools/call",
                "params", Map.of("name", toolName, "arguments", args)));
        HttpRequest req = HttpRequest.newBuilder(URI.create(server.base() + "/mcp"))
                .header("Authorization", "Bearer " + server.apiKey.plaintext())
                .header("Mcp-Session-Id", sessionId)
                .header("MCP-Protocol-Version", "2025-11-25")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> res = server.http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(res.statusCode()).isEqualTo(200);
        return ApiJson.tree(res.body()).path("result");
    }
}
