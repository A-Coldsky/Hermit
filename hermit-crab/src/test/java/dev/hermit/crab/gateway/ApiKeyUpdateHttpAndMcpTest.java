package dev.hermit.crab.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.files.FileStage;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CreatedApiKey;

class ApiKeyUpdateHttpAndMcpTest {
    private static final String PASSWORD = "UpdateKeyPass-42!";
    private static final String MCP_PROTOCOL = "2025-11-25";

    @TempDir
    Path temp;

    @Test
    void liveUpdateEnforcesGuardsUpdatesHttpAndMcpAndInvalidatesTickets() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp, PASSWORD, config)) {
            server.configureAccount("alice");

            // 创建一把仅限 legacy_oa.list_todo 且只读的 Key
            TestServer.Reply createdReply = server.console("POST", "/console/api/apikeys", """
                    {
                      "name": "readonly-reader",
                      "readOnly": true,
                      "all": false,
                      "conches": ["legacy_oa"],
                      "actions": ["legacy_oa.list_todo"]
                    }
                    """, true);
            assertThat(createdReply.status()).isEqualTo(200);
            String keyId = createdReply.json().path("data").path("id").asText();
            String plaintext = createdReply.json().path("data").path("plaintext").asText();
            String prefix = createdReply.json().path("data").path("prefix").asText();

            // 初始：只读能力可调，写能力 save_note 被拒 403
            assertThat(server.call("GET", "/api/legacy_oa/list_todo", plaintext, "alice", null, null).status())
                    .isEqualTo(200);
            assertThat(server.call("POST", "/api/legacy_oa/save_note", plaintext, "alice", null, "{\"text\":\"hello\"}")
                    .status()).isEqualTo(403);

            // 禁止携带 API Key（Authorization: Bearer 或 X-Hermit-Key）自我提权
            HttpResponse<String> withBearer = server.http.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/apikeys/" + keyId))
                            .header("X-Hermit-Console", "1")
                            .header("Authorization", "Bearer " + plaintext)
                            .PUT(HttpRequest.BodyPublishers.ofString("""
                                    {"name":"pwned","readOnly":false,"all":true,"conches":[],"actions":[]}
                                    """))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(withBearer.statusCode()).isEqualTo(403);
            assertThat(ApiJson.tree(withBearer.body()).path("error").path("code").asText()).isEqualTo("FORBIDDEN");

            HttpResponse<String> withHeaderKey = server.http.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/apikeys/" + keyId))
                            .header("X-Hermit-Console", "1")
                            .header("X-Hermit-Key", plaintext)
                            .PUT(HttpRequest.BodyPublishers.ofString("""
                                    {"name":"pwned","readOnly":false,"all":true,"conches":[],"actions":[]}
                                    """))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(withHeaderKey.statusCode()).isEqualTo(403);

            // 建立 MCP 会话并开启 SSE 监听，同时创建另一把 Key 的会话验证不会误推通知
            CreatedApiKey otherKey = server.runtime.admin().createApiKey(
                    "other", ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), true, false), Actors.CONSOLE);
            String sessionId = mcpInitialize(server, plaintext);
            String otherSessionId = mcpInitialize(server, otherKey.plaintext());

            // 初始 MCP tools/list 只读 Key 看不到 call_write_capability
            List<String> initialTools = mcpToolNames(server, plaintext, sessionId);
            assertThat(initialTools).contains("call_capability").doesNotContain("call_write_capability");

            // 导入一个带 ask 的本地包，触发真实的一次性验证码链接；同时签发一张上传票据
            String askYaml = """
                    conch: ask_oa
                    version: 1.0.0
                    min_crab_version: 1.4.0
                    title: 验证码测试系统
                    description: 用于验证权限变更后一次性登录链接失效的测试包
                    driver: http
                    base_url: %s
                    credentials:
                      username: { type: text, required: true, label: 用户名 }
                    auth:
                      alive_check:
                        request:
                          method: GET
                          path: /todo/list.aspx
                      steps:
                        - ask:
                            into: sms_code
                            kind: code
                            label: 短信验证码
                            timeout_s: 300
                        - request:
                            method: POST
                            path: /login
                            form:
                              username: "{{credential.username}}"
                              code: "{{sms_code}}"
                    actions:
                      ping:
                        title: 探活
                        description: 验证连通性
                        method: GET
                        idempotent: true
                        mcp:
                          read_only: true
                        steps:
                          - request:
                              method: GET
                              path: /todo/list.aspx
                          - set:
                              ok: true
                        output:
                          ok: { type: boolean, description: 是否成功, value: "{{ok}}" }
                        examples:
                          - input: {}
                            output: { ok: true }
                        notes: 测试。
                        related: []
                    """.formatted(server.fixture.baseUrl());
            server.runtime.localConches().importBytes(askYaml.getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            server.runtime.admin().createAccount("ask_oa", "alice", Actors.CONSOLE);
            server.runtime.admin().writeCredentials(
                    server.runtime.registry().find("ask_oa").orElseThrow(),
                    "alice",
                    Map.of("username", "alice"),
                    Actors.CONSOLE);

            // 把 ask_oa 加进初始 Key 范围前先验证：先签发一张上传票据，再放进 ask_oa 触发真实登录票据
            TestServer.Reply allowAsk = server.console("PUT", "/console/api/apikeys/" + keyId, """
                    {
                      "name": "readonly-reader",
                      "readOnly": true,
                      "all": false,
                      "conches": ["legacy_oa", "ask_oa"],
                      "actions": ["legacy_oa.list_todo", "ask_oa.ping"]
                    }
                    """, true);
            assertThat(allowAsk.status()).isEqualTo(200);
            TestServer.Reply paused = server.call("GET", "/api/ask_oa/ping", plaintext, "alice", null, null);
            assertThat(paused.status()).isEqualTo(409);
            String loginUrl = paused.json().path("data").path("loginInputUrl").asText();
            assertThat(loginUrl).startsWith(server.base() + "/api/-/login-inputs/");
            String loginToken = loginUrl.substring(loginUrl.lastIndexOf('/') + 1);
            assertThat(server.runtime.loginInputTickets().inspect(loginToken)).isPresent();

            FileStage.UploadTicket uploadTicket = server.runtime.fileStage()
                    .createUploadTicket(keyId, "report.txt", "text/plain");
            assertThat(server.runtime.fileStage().inspectUploadTicket(uploadTicket.token())).isPresent();

            // 开启 SSE 监听
            CompletableFuture<List<String>> editedSse = readSseEvents(server, plaintext, sessionId, 2);
            CompletableFuture<List<String>> otherSse = readSseEvents(server, otherKey.plaintext(), otherSessionId, 1);
            // 等待 SSE : open 建好
            Thread.sleep(150);

            // 在线更新：收窄去掉 ask_oa、放开只读并扩大到 legacy_oa 全部能力，且改名
            TestServer.Reply updatedReply = server.console("PUT", "/console/api/apikeys/" + keyId, """
                    {
                      "name": "oa-full",
                      "readOnly": false,
                      "all": false,
                      "conches": ["legacy_oa"],
                      "actions": [],
                      "devTools": false
                    }
                    """, true);
            assertThat(updatedReply.status()).isEqualTo(200);
            JsonNode updatedData = updatedReply.json().path("data");
            assertThat(updatedData.path("id").asText()).isEqualTo(keyId);
            assertThat(updatedData.path("name").asText()).isEqualTo("oa-full");
            assertThat(updatedData.path("prefix").asText()).isEqualTo(prefix);
            assertThat(updatedData.has("plaintext")).isFalse();
            assertThat(updatedData.has("hash")).isFalse();
            assertThat(updatedData.path("scope").path("readOnly").asBoolean()).isFalse();
            assertThat(updatedData.path("scope").path("actions")).isEmpty();

            // 原明文立即生效：HTTP 写能力通过，已移除的 ask_oa 立刻 403，MCP tools/list 出现写入口
            assertThat(server.call("POST", "/api/legacy_oa/save_note", plaintext, "alice", null, "{\"text\":\"hello\"}")
                    .status()).isEqualTo(200);
            assertThat(server.call("GET", "/api/ask_oa/ping", plaintext, "alice", null, null).status())
                    .isEqualTo(403);
            List<String> updatedTools = mcpToolNames(server, plaintext, sessionId);
            assertThat(updatedTools).contains("call_capability", "call_write_capability", "call_sensitive_capability");

            // 权限变更后旧上传票据与旧登录票据立即失效（HTTP 访问直达链接亦失效）
            assertThat(server.runtime.fileStage().inspectUploadTicket(uploadTicket.token())).isEmpty();
            assertThat(server.runtime.loginInputTickets().inspect(loginToken)).isEmpty();
            HttpResponse<String> deadLoginLink = server.http.send(
                    HttpRequest.newBuilder(URI.create(loginUrl)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(deadLoginLink.statusCode()).isEqualTo(404);

            // 被编辑 Key 的 MCP SSE 收到 tools/list_changed 与 resources/list_changed，另一把 Key 没收到
            List<String> events = editedSse.get(5, TimeUnit.SECONDS);
            assertThat(events).anyMatch(e -> e.contains("notifications/tools/list_changed"));
            assertThat(events).anyMatch(e -> e.contains("notifications/resources/list_changed"));
            assertThat(otherSse.isDone()).isFalse();
            otherSse.cancel(true);

            // 未知字段、不存在的规则包、不存在的 ID 均被拒绝
            assertThat(server.console("PUT", "/console/api/apikeys/" + keyId, """
                    {"name":"x","readOnly":true,"all":true,"extraField":1}
                    """, true).status()).isEqualTo(400);
            assertThat(server.console("PUT", "/console/api/apikeys/" + keyId, """
                    {"name":"x","readOnly":true,"all":false,"conches":["no_such_conch"],"actions":[]}
                    """, true).status()).isEqualTo(400);
            assertThat(server.console("PUT", "/console/api/apikeys/no-such-id", """
                    {"name":"x","readOnly":true,"all":true}
                    """, true).status()).isEqualTo(404);

            // 审计页能看到 API_KEY_UPDATED 及变更字段
            TestServer.Reply auditReply = server.console("GET", "/console/api/audit?limit=10", null, true);
            assertThat(auditReply.status()).isEqualTo(200);
            assertThat(auditReply.body()).contains("API_KEY_UPDATED").contains("readOnly");

            // 吊销后禁止修改（409 CONFLICT），且活跃 MCP 会话立即驱逐
            assertThat(server.console("DELETE", "/console/api/apikeys/" + keyId, null, true).status()).isEqualTo(200);
            TestServer.Reply afterRevoke = server.console("PUT", "/console/api/apikeys/" + keyId, """
                    {"name":"revive","readOnly":false,"all":true}
                    """, true);
            assertThat(afterRevoke.status()).isEqualTo(409);
            assertThat(afterRevoke.json().path("error").path("code").asText()).isEqualTo("CONFLICT");
        }
    }

    private static String mcpInitialize(TestServer server, String key) throws Exception {
        String body = """
                {
                  "jsonrpc": "2.0",
                  "id": 1,
                  "method": "initialize",
                  "params": {
                    "protocolVersion": "%s",
                    "capabilities": {},
                    "clientInfo": {"name": "test", "version": "1.0"}
                  }
                }
                """.formatted(MCP_PROTOCOL);
        HttpResponse<String> response = server.http.send(
                HttpRequest.newBuilder(URI.create(server.base() + "/mcp"))
                        .header("Authorization", "Bearer " + key)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).isEqualTo(200);
        return response.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    private static List<String> mcpToolNames(TestServer server, String key, String sessionId) throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}
                """;
        HttpResponse<String> response = server.http.send(
                HttpRequest.newBuilder(URI.create(server.base() + "/mcp"))
                        .header("Authorization", "Bearer " + key)
                        .header("Mcp-Session-Id", sessionId)
                        .header("MCP-Protocol-Version", MCP_PROTOCOL)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode tools = ApiJson.tree(response.body()).path("result").path("tools");
        ArrayList<String> names = new ArrayList<>();
        for (JsonNode tool : tools) {
            names.add(tool.path("name").asText());
        }
        return names;
    }

    private static CompletableFuture<List<String>> readSseEvents(
            TestServer server, String key, String sessionId, int expectedCount) {
        HttpClient sseClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(server.base() + "/mcp"))
                .header("Authorization", "Bearer " + key)
                .header("Mcp-Session-Id", sessionId)
                .header("MCP-Protocol-Version", MCP_PROTOCOL)
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        return CompletableFuture.supplyAsync(() -> {
            List<String> dataLines = new ArrayList<>();
            try {
                HttpResponse<InputStream> resp = sseClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith("data: ")) {
                            dataLines.add(line.substring(6));
                            if (dataLines.size() >= expectedCount) {
                                break;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // canceled or closed
            }
            return dataLines;
        });
    }
}
