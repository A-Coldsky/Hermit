package dev.hermit.crab.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.hermit.common.pkg.ConchReadme;
import dev.hermit.common.pkg.Ed25519Keys;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.gateway.CrabHttpServer;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.CreatedApiKey;
import dev.hermit.crab.testing.FakeReef;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConchOwnerAndReadmeSyncTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final String README_SENTINEL = "HUMAN_ONLY_README_SENTINEL_99421";

    @TempDir
    Path temp;

    @Test
    void syncsOwnerAndReadmeLazilyFetchesCatalogRejectsTamperingAndNeverInjectsIntoMcpOrOpenApi() throws Exception {
        String md1 = "# 审批系统人工指南\n\n仅给订阅者查看：" + README_SENTINEL + "\n\n- 登录需先连接内网 VPN";
        String md2 = "# 更新后的指南\n\n" + README_SENTINEL + "_V2";
        String mdUnsub = "## 商店未订阅包说明\n\n订阅前先申请账号权限。";
        String sha1 = ConchReadme.parseOptional(md1).orElseThrow().sha256();
        String sha2 = ConchReadme.parseOptional(md2).orElseThrow().sha256();
        String shaUnsub = ConchReadme.parseOptional(mdUnsub).orElseThrow().sha256();

        try (FakeReef reef = new FakeReef()) {
            reef.expectToken("tok-readme");
            reef.publish(sampleYaml("sub_oa", "1.0.0"));
            reef.publish(sampleYaml("unsub_oa", "1.0.0"));
            reef.publish(sampleYaml("tampered_oa", "1.0.0"));
            reef.setOwner("sub_oa", "alice");
            reef.setOwner("unsub_oa", "bob");
            reef.setReadme("sub_oa", md1);
            reef.setReadme("unsub_oa", mdUnsub);
            reef.setTamperedReadme(
                    "tampered_oa",
                    "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                    "# 被篡改的说明");

            CrabPaths paths = new CrabPaths(temp.resolve("crab-readme-1"));
            try (CrabRuntime runtime = CrabRuntime.open(paths, CrabConfig.defaults().withListen("127.0.0.1", 0), n -> null);
                 CrabHttpServer server = startServer(runtime)) {
                String base = "http://127.0.0.1:" + server.port();

                HttpResponse<String> boot = consoleText(
                        "POST", base + "/console/api/reef/bootstrap",
                        bootstrapJson(reef, "tok-readme", reef.keys().getPublic()), "application/json");
                assertThat(boot.statusCode()).isEqualTo(200);

                // 未订阅前不主动拉取 README
                assertThat(reef.readmeFetches("sub_oa")).isZero();
                assertThat(reef.readmeFetches("unsub_oa")).isZero();

                // 订阅 sub_oa：同步落盘 README blob、ref 与 owner 缓存
                assertThat(consoleText("POST", base + "/console/api/conches/sub_oa/subscription", "", "application/json")
                        .statusCode()).isEqualTo(200);
                assertThat(reef.readmeFetches("sub_oa")).isEqualTo(1);
                assertThat(reef.readmeFetches("unsub_oa")).isZero();
                assertThat(Files.exists(paths.data().resolve("readmes/blobs/" + sha1 + ".md"))).isTrue();

                // 列表与详情暴露 owner 和 readmeSha256
                JsonNode conches = JSON.readTree(consoleText("GET", base + "/console/api/conches", null, null).body())
                        .path("data").path("conches");
                assertThat(conches.get(0).path("owner").asText()).isEqualTo("alice");
                assertThat(conches.get(0).path("readmeSha256").asText()).isEqualTo(sha1);

                JsonNode detail = JSON.readTree(consoleText("GET", base + "/console/api/conches/sub_oa", null, null).body())
                        .path("data");
                assertThat(detail.path("owner").asText()).isEqualTo("alice");
                assertThat(detail.path("readmeSha256").asText()).isEqualTo(sha1);

                // GET /console/api/conches/sub_oa/readme 返回 Markdown 正文
                JsonNode readmeResp = JSON.readTree(
                        consoleText("GET", base + "/console/api/conches/sub_oa/readme", null, null).body()).path("data");
                assertThat(readmeResp.path("sha256").asText()).isEqualTo(sha1);
                assertThat(readmeResp.path("markdown").asText()).isEqualTo(md1);

                // 清单 ETag 变化但 README 哈希未变：零重复下载
                reef.bustEtag();
                runtime.syncOnce(Actors.CONSOLE);
                assertThat(reef.readmeFetches("sub_oa")).isEqualTo(1);

                // 商店未订阅包暴露 owner/readmeSha256，按需拉取说明且二次零网络
                JsonNode catalog = JSON.readTree(consoleText("GET", base + "/console/api/catalog", null, null).body())
                        .path("data").path("conches");
                assertThat(catalog.toString()).contains("bob").contains(shaUnsub);
                HttpResponse<String> catReadme1 = consoleText("GET", base + "/console/api/catalog/unsub_oa/readme", null, null);
                assertThat(catReadme1.statusCode()).isEqualTo(200);
                assertThat(JSON.readTree(catReadme1.body()).path("data").path("markdown").asText()).isEqualTo(mdUnsub);
                assertThat(reef.readmeFetches("unsub_oa")).isEqualTo(1);
                HttpResponse<String> catReadme2 = consoleText("GET", base + "/console/api/catalog/unsub_oa/readme", null, null);
                assertThat(catReadme2.statusCode()).isEqualTo(200);
                assertThat(reef.readmeFetches("unsub_oa")).isEqualTo(1);

                // 哈希不匹配的篡改说明被拒绝
                assertThat(consoleText("GET", base + "/console/api/catalog/tampered_oa/readme", null, null).statusCode())
                        .isEqualTo(404);

                // 关键不变量：Markdown 说明绝不注入 OpenAPI 或 MCP（tools/list、list_systems、search_capabilities、describe_capability、resources/list）
                CreatedApiKey apiKey = runtime.admin().createApiKey(
                        "agent", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CLI);
                HttpResponse<String> openapi = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/openapi.json"))
                        .header("Authorization", "Bearer " + apiKey.plaintext())
                        .GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertThat(openapi.statusCode()).isEqualTo(200);
                assertThat(openapi.body()).doesNotContain(README_SENTINEL);

                String sessionId = mcpInitialize(base, apiKey.plaintext());
                String toolsList = mcpPost(base, apiKey.plaintext(), sessionId,
                        Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/list", "params", Map.of()));
                assertThat(toolsList).doesNotContain(README_SENTINEL);

                String listSystems = mcpPost(base, apiKey.plaintext(), sessionId,
                        Map.of("jsonrpc", "2.0", "id", 3, "method", "tools/call",
                                "params", Map.of("name", "list_systems", "arguments", Map.of())));
                assertThat(listSystems).contains("sub_oa").doesNotContain(README_SENTINEL);

                String search = mcpPost(base, apiKey.plaintext(), sessionId,
                        Map.of("jsonrpc", "2.0", "id", 4, "method", "tools/call",
                                "params", Map.of("name", "search_capabilities", "arguments", Map.of("query", "ping"))));
                assertThat(search).doesNotContain(README_SENTINEL);

                String describe = mcpPost(base, apiKey.plaintext(), sessionId,
                        Map.of("jsonrpc", "2.0", "id", 5, "method", "tools/call",
                                "params", Map.of("name", "describe_capability",
                                        "arguments", Map.of("name", "sub_oa__ping"))));
                assertThat(describe).contains("sub_oa__ping").doesNotContain(README_SENTINEL);

                String resources = mcpPost(base, apiKey.plaintext(), sessionId,
                        Map.of("jsonrpc", "2.0", "id", 6, "method", "resources/list", "params", Map.of()));
                assertThat(resources).doesNotContain(README_SENTINEL);

                // Reef 在线修改说明与转让负责人（包版本不变）→ 同步后立即生效
                reef.setOwner("sub_oa", "carol");
                reef.setReadme("sub_oa", md2);
                runtime.syncOnce(Actors.CONSOLE);
                assertThat(reef.readmeFetches("sub_oa")).isEqualTo(2);
                JsonNode detailUpdated = JSON.readTree(consoleText("GET", base + "/console/api/conches/sub_oa", null, null).body())
                        .path("data");
                assertThat(detailUpdated.path("owner").asText()).isEqualTo("carol");
                assertThat(detailUpdated.path("readmeSha256").asText()).isEqualTo(sha2);
                assertThat(JSON.readTree(consoleText("GET", base + "/console/api/conches/sub_oa/readme", null, null).body())
                        .path("data").path("markdown").asText()).isEqualTo(md2);

                // Reef 清空说明 → 同步后返回 404
                reef.removeReadme("sub_oa");
                runtime.syncOnce(Actors.CONSOLE);
                JsonNode detailCleared = JSON.readTree(consoleText("GET", base + "/console/api/conches/sub_oa", null, null).body())
                        .path("data");
                assertThat(detailCleared.path("readmeSha256").isNull()).isTrue();
                assertThat(consoleText("GET", base + "/console/api/conches/sub_oa/readme", null, null).statusCode())
                        .isEqualTo(404);
            }
        }
    }

    @Test
    void preservesCachedOwnerAndReadmeOfflineAndSubmitsLocalConchWithReadme() throws Exception {
        String mdA = "# Reef A 离线说明";
        String shaA = ConchReadme.parseOptional(mdA).orElseThrow().sha256();
        String mdLocalSubmit = "# 本地提交附带的 Markdown 说明\n\n- 仅供管理员审批与订阅者参考";

        try (FakeReef reefA = new FakeReef();
             FakeReef reefB = new FakeReef()) {
            reefA.expectToken("tok-a");
            reefA.publish(sampleYaml("shared_oa", "1.0.0"));
            reefA.setOwner("shared_oa", "alice_a");
            reefA.setReadme("shared_oa", mdA);

            reefB.expectToken("tok-b");
            reefB.publish(sampleYaml("shared_oa", "2.0.0"));
            reefB.setOwner("shared_oa", "bob_b");
            reefB.setReadme("shared_oa", "# Reef B 独立说明");

            CrabPaths paths = new CrabPaths(temp.resolve("crab-readme-2"));
            try (CrabRuntime runtime = CrabRuntime.open(paths, CrabConfig.defaults().withListen("127.0.0.1", 0), n -> null);
                 CrabHttpServer server = startServer(runtime)) {
                String base = "http://127.0.0.1:" + server.port();

                // 连接 Reef A 并订阅 shared_oa
                assertThat(consoleText("POST", base + "/console/api/reef/bootstrap",
                        bootstrapJson(reefA, "tok-a", reefA.keys().getPublic()), "application/json").statusCode()).isEqualTo(200);
                assertThat(consoleText("POST", base + "/console/api/conches/shared_oa/subscription", "", "application/json")
                        .statusCode()).isEqualTo(200);

                // 切换到 Reef B（同名包来自 Reef A 的离线缓存必须保留且不被 Reef B 覆盖）
                assertThat(consoleText("POST", base + "/console/api/reef/bootstrap",
                        bootstrapJson(reefB, "tok-b", reefB.keys().getPublic()), "application/json").statusCode()).isEqualTo(200);

                JsonNode detail = JSON.readTree(consoleText("GET", base + "/console/api/conches/shared_oa", null, null).body())
                        .path("data");
                assertThat(detail.path("owner").asText()).isEqualTo("alice_a");
                assertThat(detail.path("readmeSha256").asText()).isEqualTo(shaA);
                assertThat(JSON.readTree(consoleText("GET", base + "/console/api/conches/shared_oa/readme", null, null).body())
                        .path("data").path("markdown").asText()).isEqualTo(mdA);

                // 创建本地规则包并附带 Markdown 说明提交到当前 Reef B
                assertThat(consoleText(
                        "POST", base + "/console/api/local-conches",
                        sampleYaml("local_doc", "1.0.0"), "application/yaml").statusCode()).isEqualTo(200);

                String body = JSON.writeValueAsString(Map.of(
                        "note", "带说明提交",
                        "readme", mdLocalSubmit));
                HttpResponse<String> submit = consoleText(
                        "POST", base + "/console/api/local-conches/local_doc/submit", body, "application/json");
                assertThat(submit.statusCode()).isEqualTo(200);
                assertThat(reefB.submissionBodies()).hasSize(1);
                JsonNode sent = JSON.readTree(reefB.submissionBodies().get(0));
                assertThat(sent.path("note").asText()).isEqualTo("带说明提交");
                assertThat(sent.path("readme").asText()).isEqualTo(mdLocalSubmit);
            }
        }
    }

    private static String mcpInitialize(String base, String apiKey) throws Exception {
        String payload = JSON.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "id", 1,
                "method", "initialize",
                "params", Map.of(
                        "protocolVersion", "2025-11-25",
                        "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "test-client", "version", "1.0"))));
        HttpResponse<String> resp = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/mcp"))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).isEqualTo(200);
        return resp.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    private static String mcpPost(String base, String apiKey, String sessionId, Map<String, Object> body) throws Exception {
        HttpResponse<String> resp = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/mcp"))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Mcp-Session-Id", sessionId)
                .header("MCP-Protocol-Version", "2025-11-25")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body), StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).isEqualTo(200);
        return resp.body();
    }

    private static CrabHttpServer startServer(CrabRuntime runtime) {
        CrabHttpServer server = new CrabHttpServer(runtime);
        server.start();
        return server;
    }

    private static HttpResponse<String> consoleText(String method, String url, String body, String contentType) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("X-Hermit-Console", "1");
        if (contentType != null) {
            b.header("Content-Type", contentType);
        }
        if ("GET".equals(method) || "DELETE".equals(method)) {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b.method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body, StandardCharsets.UTF_8));
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String bootstrapJson(FakeReef reef, String token, PublicKey key) {
        ObjectNode root = JSON.createObjectNode();
        root.put("kind", "hermit-crab-bootstrap");
        root.put("version", 1);
        ObjectNode r = root.putObject("reef");
        r.put("url", reef.base().toString());
        r.put("token", token);
        r.put("publicKey", Ed25519Keys.writePublicPem(key));
        root.put("owner", "alice");
        root.put("tokenName", "test-pc");
        root.put("createdAt", "2026-11-04T04:00:00Z");
        return root.toString();
    }

    private static String sampleYaml(String conch, String version) {
        return """
                conch: %s
                version: %s
                driver: http
                min_crab_version: 1.0.0
                base_url: "https://oa.example.internal"
                title: 说明测试包
                description: 用于测试负责人与人工说明同步
                credentials: {}
                actions:
                  ping:
                    title: 探测
                    description: 探测接口
                    mcp:
                      read_only: true
                    output:
                      ok: { type: string, description: 结果, value: "{{ok}}" }
                    examples:
                      - input: {}
                        output: { ok: "true" }
                    notes: 只读探测
                    steps:
                      - request:
                          method: GET
                          path: /ping
                      - extract:
                          ok: { jsonpath: "$.ok" }
                """.formatted(conch, version);
    }
}
