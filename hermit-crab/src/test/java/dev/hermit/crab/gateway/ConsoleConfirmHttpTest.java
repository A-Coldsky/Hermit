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
                credentials:
                  api_secret: { type: secret, label: 密钥, required: false }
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
                  revoke_payout:
                    title: 撤销付款单
                    description: 撤销待发放付款单，自带业务字段 reason。
                    manual: 撤销已审批付款单，请在控制台核对单号和业务原因。
                    method: POST
                    mcp: { expose: true, destructive: true, console_confirm: true }
                    input:
                      payout_id: { type: string, required: true, description: 付款单号 }
                      reason: { type: string, required: true, description: 业务撤销原因 }
                    steps:
                      - set: { status: "REVOKED-{{input.payout_id}}-{{input.reason}}" }
                    output:
                      status: { type: string, description: 结果, value: "{{status}}" }
                    examples:
                      - input: { payout_id: "P1", reason: "duplicate" }
                        output: { status: "REVOKED-P1-duplicate" }
                    notes: 业务参数名为 reason，直接模式冲突降级测试。
                    related: []
                  delete_draft:
                    title: 删除草稿
                    description: 普通敏感能力，不启用 console_confirm。
                    manual: 删除未提交草稿。
                    method: POST
                    mcp: { expose: true, destructive: true }
                    input:
                      draft_id: { type: string, required: true, description: 草稿编号 }
                    steps:
                      - set: { deleted: "{{input.draft_id}}" }
                    output:
                      deleted: { type: string, description: 已删草稿, value: "{{deleted}}" }
                    examples:
                      - input: { draft_id: "D1" }
                        output: { deleted: "D1" }
                    notes: 普通敏感。
                    related: []
                  get_balance:
                    title: 查询余额
                    description: 只读查询。
                    manual: 只读余额查询。
                    method: GET
                    mcp: { expose: true, read_only: true }
                    input: {}
                    steps:
                      - set: { balance: "10000" }
                    output:
                      balance: { type: string, description: 余额, value: "{{balance}}" }
                    examples:
                      - input: {}
                        output: { balance: "10000" }
                    notes: 只读。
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
            assertThat(server.console("PUT", "/console/api/conches/finance_ops/accounts/treasury/credentials",
                    "{\"api_secret\":\"SuperSecretToken999\"}", true).status()).isEqualTo(200);

            ConchDoc doc = server.runtime.registry().active("finance_ops").orElseThrow().doc();
            String snap = Invoker.snapshotToken(doc);
            String payload = "{\"recipient\":\"Acme\",\"amount\":50000}";
            String rawReason = "依据工单 #2026-88 向 Acme 结清 12 月货款（附密钥 SuperSecretToken999 与 1+1）";
            String encodedReason = java.net.URLEncoder.encode(rawReason, StandardCharsets.UTF_8)
                    .replace("+", "%20");

            // 1. 即使带上 X-Hermit-Confirm: true 与有效快照令牌，依然拦截并返回 409 CONSOLE_CONFIRM_REQUIRED；
            //    同时支持 UTF-8 URL 编码的 X-Hermit-Reason（并脱敏已知密钥、保留字面量 '+'）
            HttpRequest firstReq = HttpRequest.newBuilder(URI.create(server.base() + "/api/finance_ops/wire_transfer"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + server.apiKey.plaintext())
                    .header("X-Hermit-Account", "treasury")
                    .header("X-Hermit-Confirm", "true")
                    .header("X-Hermit-Confirm-Token", snap)
                    .header("X-Hermit-Reason", encodedReason)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            HttpResponse<String> first = server.http.send(firstReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(first.statusCode()).isEqualTo(409);
            JsonNode firstJson = ApiJson.tree(first.body());
            assertThat(firstJson.path("error").path("code").asText()).isEqualTo("CONSOLE_CONFIRM_REQUIRED");
            String approvalId = firstJson.path("data").path("approvalId").asText();
            assertThat(approvalId).isNotBlank();
            assertThat(firstJson.path("data").path("tasksUrl").asText()).endsWith("/console/tasks?tab=realtime");

            // 2. 相同参数重复调用复用同一审批单（去重防刷屏），且已填说明不可被二次请求篡改
            HttpRequest dupReq = HttpRequest.newBuilder(URI.create(server.base() + "/api/finance_ops/wire_transfer"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + server.apiKey.plaintext())
                    .header("X-Hermit-Account", "treasury")
                    .header("X-Hermit-Reason", "Attempting+to+overwrite")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            HttpResponse<String> dup = server.http.send(dupReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(dup.statusCode()).isEqualTo(409);
            assertThat(ApiJson.tree(dup.body()).path("data").path("approvalId").asText()).isEqualTo(approvalId);

            // 3. 控制台待办事项包含该审批单并计入 realtime 与 badge，reason 已解码、保留 '+' 且已脱敏密钥
            TestServer.Reply tasks = server.console("GET", "/console/api/tasks", null, true);
            assertThat(tasks.status()).isEqualTo(200);
            JsonNode approvals = tasks.json().path("data").path("consoleApprovals");
            assertThat(approvals).hasSize(1);
            assertThat(approvals.get(0).path("id").asText()).isEqualTo(approvalId);
            assertThat(approvals.get(0).path("action").asText()).isEqualTo("wire_transfer");
            assertThat(approvals.get(0).path("input").path("amount").asInt()).isEqualTo(50000);
            String storedReason = approvals.get(0).path("reason").asText();
            assertThat(storedReason).contains("依据工单 #2026-88 向 Acme 结清 12 月货款").contains("1+1");
            assertThat(storedReason).doesNotContain("SuperSecretToken999");
            assertThat(tasks.json().path("data").path("counts").path("realtime").asInt()).isEqualTo(1);

            // 3.5 日常能力（非 console_confirm）不允许携带 X-Hermit-Reason（返回 400 INVALID_INPUT）
            HttpRequest dailyWithReason = HttpRequest.newBuilder(URI.create(server.base() + "/api/finance_ops/get_balance"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + server.apiKey.plaintext())
                    .header("X-Hermit-Account", "treasury")
                    .header("X-Hermit-Reason", "routine-check")
                    .GET()
                    .build();
            HttpResponse<String> dailyRes = server.http.send(
                    dailyWithReason, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(dailyRes.statusCode()).isEqualTo(400);
            assertThat(ApiJson.tree(dailyRes.body()).path("error").path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(ApiJson.tree(dailyRes.body()).path("error").path("message").asText()).contains("X-Hermit-Reason");

            // 4. 详情接口暴露 consoleConfirm: true；OpenAPI 仅在 console_confirm 操作上声明 X-Hermit-Reason
            TestServer.Reply detail = server.console("GET", "/console/api/conches/finance_ops", null, true);
            assertThat(detail.json().path("data").path("capabilities").get(0).path("consoleConfirm").asBoolean()).isTrue();
            TestServer.Reply openapi = server.call("GET", "/openapi.json", server.apiKey.plaintext(), null, null, null);
            assertThat(openapi.status()).isEqualTo(200);
            JsonNode op = openapi.json().path("paths").path("/api/finance_ops/wire_transfer").path("post");
            assertThat(op.path("x-hermit-console-confirm").asBoolean()).isTrue();
            assertThat(op.path("parameters").toString()).contains("X-Hermit-Reason");
            JsonNode normalOp = openapi.json().path("paths").path("/api/finance_ops/get_balance").path("get");
            assertThat(normalOp.path("parameters").toString()).doesNotContain("X-Hermit-Reason");
            JsonNode normalSensitiveOp = openapi.json().path("paths").path("/api/finance_ops/delete_draft").path("post");
            assertThat(normalSensitiveOp.path("parameters").toString()).doesNotContain("X-Hermit-Reason");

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

            // 8. 原样业务参数重试（即使不带 X-Hermit-Reason）-> 照常匹配并放行执行成功！
            TestServer.Reply executed = server.call(
                    "POST", "/api/finance_ops/wire_transfer", server.apiKey.plaintext(), "treasury", null, payload);
            assertThat(executed.status()).isEqualTo(200);
            assertThat(executed.json().path("data").path("receipt").asText()).isEqualTo("RCPT-Acme-50000");

            // 9. 一次性消费：再次以相同参数调用必须重新走控制台审批
            TestServer.Reply third = server.call(
                    "POST", "/api/finance_ops/wire_transfer", server.apiKey.plaintext(), "treasury", null, payload);
            assertThat(third.status()).isEqualTo(409);
            assertThat(third.json().path("error").path("code").asText()).isEqualTo("CONSOLE_CONFIRM_REQUIRED");

            // 10. 审计日志已记录 CONSOLE_CONFIRM_APPROVED，且不落库自由文本 reason
            TestServer.Reply audit = server.console("GET", "/console/api/audit?conch=finance_ops", null, true);
            assertThat(audit.status()).isEqualTo(200);
            assertThat(audit.body()).contains("CONSOLE_CONFIRM_APPROVED");
            assertThat(audit.body()).doesNotContain("依据工单 #2026-88");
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
    void mcpDirectoryModeAndMcpConfigureSupportConsoleConfirmAndApprovalOnlyReason() throws Exception {
        try (TestServer server = TestServer.open(temp, PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            server.runtime.localConches().importBytes(
                    highRiskConchYaml("1.0.0").getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            assertThat(server.console("POST", "/console/api/conches/finance_ops/accounts",
                    "{\"name\":\"treasury\"}", true).status()).isEqualTo(200);

            // 初始化 MCP 会话（目录模式）
            String sessionId = initMcp(server);

            // tools/list：只有 call_sensitive_capability 声明 reason，call_capability 与 call_write_capability 不声明
            JsonNode tools = mcpListTools(server, sessionId, 10);
            assertThat(findTool(tools, "call_capability").path("inputSchema").path("properties").has("reason")).isFalse();
            assertThat(findTool(tools, "call_write_capability").path("inputSchema").path("properties").has("reason")).isFalse();
            assertThat(findTool(tools, "call_sensitive_capability").path("inputSchema").path("properties").has("reason")).isTrue();

            // describe_capability 与 search_capabilities 均暴露 consoleConfirm: true
            JsonNode described = mcpToolCall(server, sessionId, 2, "describe_capability",
                    Map.of("name", "finance_ops__wire_transfer"));
            assertThat(described.path("structuredContent").path("consoleConfirm").asBoolean()).isTrue();
            assertThat(described.path("structuredContent").path("callWith").asText()).isEqualTo("call_sensitive_capability");

            JsonNode searched = mcpToolCall(server, sessionId, 3, "search_capabilities",
                    Map.of("conch", "finance_ops"));
            JsonNode wireMatch = null;
            for (JsonNode m : searched.path("structuredContent").path("matches")) {
                if ("finance_ops__wire_transfer".equals(m.path("name").asText())) {
                    wireMatch = m;
                    break;
                }
            }
            assertThat(wireMatch).isNotNull();
            assertThat(wireMatch.path("consoleConfirm").asBoolean()).isTrue();

            // 日常调用传 reason 一律拒绝（只读入口、普通写入口、以及非 consoleConfirm 的普通敏感能力）
            JsonNode readReasonErr = mcpToolCall(server, sessionId, 11, "call_capability", Map.of(
                    "name", "finance_ops__get_balance", "account", "treasury", "reason", "日常查余额"));
            assertThat(readReasonErr.path("isError").asBoolean()).isTrue();
            assertThat(readReasonErr.path("structuredContent").path("error").path("code").asText()).isEqualTo("INVALID_INPUT");

            JsonNode normalSensitiveReasonErr = mcpToolCall(server, sessionId, 12, "call_sensitive_capability", Map.of(
                    "name", "finance_ops__delete_draft", "account", "treasury",
                    "arguments", Map.of("draft_id", "D1"), "reason", "不需要审批的普通敏感操作"));
            assertThat(normalSensitiveReasonErr.path("isError").asBoolean()).isTrue();
            assertThat(normalSensitiveReasonErr.path("structuredContent").path("error").path("code").asText())
                    .isEqualTo("INVALID_INPUT");
            assertThat(normalSensitiveReasonErr.path("structuredContent").path("error").path("message").asText())
                    .contains("不需要控制台强确认");

            // 首次未带 reason 调用 -> 建单且提示可补交 reason；随后带 reason 重调 -> 复用同一审批单并原地补写说明
            Map<String, Object> callArgsNoReason = Map.of(
                    "name", "finance_ops__wire_transfer",
                    "account", "treasury",
                    "arguments", Map.of("recipient", "Gamma", "amount", 1234));
            JsonNode blocked = mcpToolCall(server, sessionId, 4, "call_sensitive_capability", callArgsNoReason);
            assertThat(blocked.path("isError").asBoolean()).isTrue();
            JsonNode err = blocked.path("structuredContent").path("error");
            assertThat(err.path("code").asText()).isEqualTo("CONSOLE_CONFIRM_REQUIRED");
            String approvalId = err.path("approvalId").asText();
            assertThat(approvalId).isNotBlank();
            assertThat(err.path("tasksUrl").asText()).endsWith("/console/tasks?tab=realtime");
            assertThat(err.path("hint").asText()).contains("批准").contains("reason");

            Map<String, Object> callArgsWithReason = Map.of(
                    "name", "finance_ops__wire_transfer",
                    "account", "treasury",
                    "reason", "用户要求根据合同 #998 支付尾款 1234 元",
                    "arguments", Map.of("recipient", "Gamma", "amount", 1234));
            JsonNode enriched = mcpToolCall(server, sessionId, 40, "call_sensitive_capability", callArgsWithReason);
            assertThat(enriched.path("structuredContent").path("error").path("approvalId").asText()).isEqualTo(approvalId);
            TestServer.Reply tasks = server.console("GET", "/console/api/tasks", null, true);
            assertThat(tasks.json().path("data").path("consoleApprovals").get(0).path("reason").asText())
                    .isEqualTo("用户要求根据合同 #998 支付尾款 1234 元");

            // 控制台批准后，原样业务参数重试（即使省略 reason）成功执行
            assertThat(server.console("POST", "/console/api/approvals/" + approvalId + "/approve", "{}", true).status())
                    .isEqualTo(200);
            JsonNode ok = mcpToolCall(server, sessionId, 5, "call_sensitive_capability", callArgsNoReason);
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

    @Test
    void mcpDirectModeExposesReasonOnlyForConsoleConfirmAndUsesHermitReasonOnConflict() throws Exception {
        CrabConfig directCfg = CrabConfig.defaults().withListen("127.0.0.1", 0).withMcpDirectLimit(20);
        try (TestServer server = TestServer.open(temp, PASSWORD, directCfg)) {
            server.runtime.localConches().importBytes(
                    highRiskConchYaml("1.0.0").getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            assertThat(server.console("POST", "/console/api/conches/finance_ops/accounts",
                    "{\"name\":\"treasury\"}", true).status()).isEqualTo(200);

            String sessionId = initMcp(server);
            JsonNode tools = mcpListTools(server, sessionId, 2);

            // 1. 普通能力（只读 / 普通敏感）不暴露 reason 也不暴露 hermit_reason
            JsonNode balanceProps = findTool(tools, "finance_ops__get_balance").path("inputSchema").path("properties");
            assertThat(balanceProps.has("reason")).isFalse();
            assertThat(balanceProps.has("hermit_reason")).isFalse();
            JsonNode draftProps = findTool(tools, "finance_ops__delete_draft").path("inputSchema").path("properties");
            assertThat(draftProps.has("reason")).isFalse();
            assertThat(draftProps.has("hermit_reason")).isFalse();

            // 2. console_confirm 能力无同名业务参数 -> 暴露 reason
            JsonNode wireProps = findTool(tools, "finance_ops__wire_transfer").path("inputSchema").path("properties");
            assertThat(wireProps.has("reason")).isTrue();
            assertThat(wireProps.has("hermit_reason")).isFalse();

            // 3. console_confirm 能力自带业务参数 reason -> 审批说明降级为 hermit_reason（不是 _reason）
            JsonNode revokeProps = findTool(tools, "finance_ops__revoke_payout").path("inputSchema").path("properties");
            assertThat(revokeProps.has("reason")).isTrue();
            assertThat(revokeProps.has("hermit_reason")).isTrue();
            assertThat(revokeProps.has("_reason")).isFalse();

            // 4. 调用 revoke_payout：业务 reason 与审批 hermit_reason 各自独立传递不冲突
            JsonNode blocked = mcpToolCall(server, sessionId, 3, "finance_ops__revoke_payout", Map.of(
                    "account", "treasury",
                    "payout_id", "P-2026-09",
                    "reason", "duplicate-invoice",
                    "hermit_reason", "财务总监口头确认该笔重复出款需立即撤销"));
            assertThat(blocked.path("isError").asBoolean()).isTrue();
            JsonNode err = blocked.path("structuredContent").path("error");
            assertThat(err.path("code").asText()).isEqualTo("CONSOLE_CONFIRM_REQUIRED");
            String approvalId = err.path("approvalId").asText();

            TestServer.Reply tasks = server.console("GET", "/console/api/tasks", null, true);
            JsonNode pending = tasks.json().path("data").path("consoleApprovals").get(0);
            assertThat(pending.path("reason").asText()).isEqualTo("财务总监口头确认该笔重复出款需立即撤销");
            assertThat(pending.path("input").path("reason").asText()).isEqualTo("duplicate-invoice");
            assertThat(pending.path("input").has("hermit_reason")).isFalse();

            // 批准后不带 hermit_reason 重试也能顺利执行，且业务 reason 原样到达上游步骤
            assertThat(server.console("POST", "/console/api/approvals/" + approvalId + "/approve", "{}", true).status())
                    .isEqualTo(200);
            JsonNode ok = mcpToolCall(server, sessionId, 4, "finance_ops__revoke_payout", Map.of(
                    "account", "treasury",
                    "payout_id", "P-2026-09",
                    "reason", "duplicate-invoice"));
            assertThat(ok.path("isError").asBoolean()).isFalse();
            assertThat(ok.path("structuredContent").path("status").asText())
                    .isEqualTo("REVOKED-P-2026-09-duplicate-invoice");
        }
    }

    @Test
    void consoleConfirmWithIdempotencyKeyReplaysCompletedResultWithoutDuplicateApproval() throws Exception {
        try (TestServer server = TestServer.open(temp, PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            byte[] yaml = highRiskConchYaml("1.0.0").getBytes(StandardCharsets.UTF_8);
            server.runtime.localConches().importBytes(yaml, Actors.CONSOLE);
            assertThat(server.console("POST", "/console/api/conches/finance_ops/accounts",
                    "{\"name\":\"treasury\"}", true).status()).isEqualTo(200);
            assertThat(server.console("PUT", "/console/api/conches/finance_ops/accounts/treasury/credentials",
                    "{\"api_secret\":\"SuperSecretToken999\"}", true).status()).isEqualTo(200);

            // --- A) HTTP 网关：Idempotency-Key + console_confirm ---
            String payload = "{\"recipient\":\"Acme\",\"amount\":50000}";
            TestServer.Reply first = server.call(
                    "POST", "/api/finance_ops/wire_transfer", server.apiKey.plaintext(), "treasury", "wire-key-1", payload);
            assertThat(first.status()).isEqualTo(409);
            assertThat(first.json().path("error").path("code").asText()).isEqualTo("CONSOLE_CONFIRM_REQUIRED");
            String approvalId = first.json().path("data").path("approvalId").asText();

            assertThat(server.console("POST", "/console/api/approvals/" + approvalId + "/approve", "{}", true).status())
                    .isEqualTo(200);

            TestServer.Reply executed = server.call(
                    "POST", "/api/finance_ops/wire_transfer", server.apiKey.plaintext(), "treasury", "wire-key-1", payload);
            assertThat(executed.status()).isEqualTo(200);
            assertThat(executed.json().path("data").path("receipt").asText()).isEqualTo("RCPT-Acme-50000");
            String firstTraceId = executed.json().path("traceId").asText();

            // 模拟回包断连后的原样重试：直接命中幂等缓存回放，不再重复挂审批单
            TestServer.Reply replayed = server.call(
                    "POST", "/api/finance_ops/wire_transfer", server.apiKey.plaintext(), "treasury", "wire-key-1", payload);
            assertThat(replayed.status()).isEqualTo(200);
            assertThat(replayed.json().path("data").path("receipt").asText()).isEqualTo("RCPT-Acme-50000");
            assertThat(replayed.json().path("traceId").asText()).isEqualTo(firstTraceId);
            assertThat(server.console("GET", "/console/api/tasks", null, true)
                    .json().path("data").path("consoleApprovals")).isEmpty();

            // 同键异参 -> 409 IDEMPOTENCY_CONFLICT，也不产生新审批单
            TestServer.Reply conflict = server.call(
                    "POST", "/api/finance_ops/wire_transfer", server.apiKey.plaintext(), "treasury", "wire-key-1",
                    "{\"recipient\":\"Acme\",\"amount\":60000}");
            assertThat(conflict.status()).isEqualTo(409);
            assertThat(conflict.json().path("error").path("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
            assertThat(server.console("GET", "/console/api/tasks", null, true)
                    .json().path("data").path("consoleApprovals")).isEmpty();

            // 换新键 -> 全新操作必须重新走控制台强确认
            TestServer.Reply fresh = server.call(
                    "POST", "/api/finance_ops/wire_transfer", server.apiKey.plaintext(), "treasury", "wire-key-2", payload);
            assertThat(fresh.status()).isEqualTo(409);
            assertThat(fresh.json().path("error").path("code").asText()).isEqualTo("CONSOLE_CONFIRM_REQUIRED");
            String freshId = fresh.json().path("data").path("approvalId").asText();
            assertThat(server.console("POST", "/console/api/approvals/" + freshId + "/reject", "{}", true).status())
                    .isEqualTo(200);

            // --- B) MCP 目录模式：call_sensitive_capability + idempotencyKey ---
            String sessionId = initMcp(server);
            JsonNode mcpPending = mcpToolCall(server, sessionId, 2, "call_sensitive_capability", Map.of(
                    "name", "finance_ops__wire_transfer",
                    "account", "treasury",
                    "idempotencyKey", "mcp-wire-001",
                    "reason", "季度结算打款",
                    "arguments", Map.of("recipient", "Beta", "amount", 8800)));
            assertThat(mcpPending.path("isError").asBoolean()).isTrue();
            assertThat(mcpPending.path("structuredContent").path("error").path("code").asText())
                    .isEqualTo("CONSOLE_CONFIRM_REQUIRED");
            String mcpApprovalId = mcpPending.path("structuredContent").path("error").path("approvalId").asText();

            assertThat(server.console("POST", "/console/api/approvals/" + mcpApprovalId + "/approve", "{}", true).status())
                    .isEqualTo(200);

            JsonNode mcpExecuted = mcpToolCall(server, sessionId, 3, "call_sensitive_capability", Map.of(
                    "name", "finance_ops__wire_transfer",
                    "account", "treasury",
                    "idempotencyKey", "mcp-wire-001",
                    "arguments", Map.of("recipient", "Beta", "amount", 8800)));
            assertThat(mcpExecuted.path("isError").asBoolean()).isFalse();
            assertThat(mcpExecuted.path("structuredContent").path("receipt").asText()).isEqualTo("RCPT-Beta-8800");

            // MCP 断连重试（同一 idempotencyKey，JSON 键顺序调换）：直接回放，不再触发第二次审批
            java.util.LinkedHashMap<String, Object> reorderedArgs = new java.util.LinkedHashMap<>();
            reorderedArgs.put("amount", 8800);
            reorderedArgs.put("recipient", "Beta");
            JsonNode mcpReplayed = mcpToolCall(server, sessionId, 4, "call_sensitive_capability", Map.of(
                    "name", "finance_ops__wire_transfer",
                    "account", "treasury",
                    "idempotencyKey", "mcp-wire-001",
                    "arguments", reorderedArgs));
            assertThat(mcpReplayed.path("isError").asBoolean()).isFalse();
            assertThat(mcpReplayed.path("structuredContent").path("receipt").asText()).isEqualTo("RCPT-Beta-8800");
            assertThat(mcpReplayed.path("content").toString())
                    .contains("idempotencyKey")
                    .contains("replayed=true");
            assertThat(server.console("GET", "/console/api/tasks", null, true)
                    .json().path("data").path("consoleApprovals")).isEmpty();
        }
    }

    private static JsonNode mcpListTools(TestServer server, String sessionId, int id) throws Exception {
        String body = ApiJson.write(Map.of(
                "jsonrpc", "2.0",
                "id", id,
                "method", "tools/list",
                "params", Map.of()));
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
        return ApiJson.tree(res.body()).path("result").path("tools");
    }

    private static JsonNode findTool(JsonNode tools, String name) {
        for (JsonNode tool : tools) {
            if (name.equals(tool.path("name").asText())) {
                return tool;
            }
        }
        throw new AssertionError("tool not found: " + name);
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
