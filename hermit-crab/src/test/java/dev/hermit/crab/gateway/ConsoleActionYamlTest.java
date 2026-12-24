package dev.hermit.crab.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.common.pkg.Ed25519Keys;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.testing.FakeReef;

class ConsoleActionYamlTest {
    private static final String PASSWORD = "HermitActionYamlTest-77c2";

    private static final String MULTI_ACTION_YAML = """
            conch: %s
            version: 1.0.0
            driver: http
            min_crab_version: 1.0.0
            title: 演示系统
            description: 用于验证单能力只读 YAML 原文接口
            credentials: {}
            actions:
              ping_status:
                title: 检查连通性
                description: 检查上游是否可达
                # 仅探活
                steps:
                  - request:
                      method: GET
                      path: /ping
                output:
                  ok: {type: string, description: 状态}
                examples:
                  - input: {}
                    output: {ok: yes}
                notes: 只读
                related: []
              # 下一个能力
              submit_order:
                title: 提交工单
                description: 创建新工单
                steps:
                  - request:
                      method: POST
                      path: /orders
                output:
                  id: {type: string, description: 工单号}
                examples:
                  - input: {}
                    output: {id: "1"}
                notes: 写操作
                related: []
            """;

    @TempDir
    Path temp;

    @Test
    void gatesBehindDevModeAndReturnsExactReadOnlySliceForLocalConch() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp.resolve("local"), PASSWORD, config)) {
            String yaml = MULTI_ACTION_YAML.formatted("local_demo");
            HttpResponse<String> imported = server.http.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/local-conches"))
                            .header("X-Hermit-Console", "1")
                            .header("Content-Type", "text/yaml; charset=utf-8")
                            .POST(HttpRequest.BodyPublishers.ofString(yaml, StandardCharsets.UTF_8))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(imported.statusCode()).isEqualTo(200);

            // 常规详情接口不携带规则包原文，保证首屏零负担
            TestServer.Reply detail = server.console("GET", "/console/api/conches/local_demo", null, true);
            assertThat(detail.status()).isEqualTo(200);
            assertThat(detail.body()).doesNotContain("path: /ping").doesNotContain("path: /orders");

            // 未开启开发者模式时拒绝访问，绝不泄露原文
            TestServer.Reply closed = server.console(
                    "GET", "/console/api/conches/local_demo/actions/ping_status/yaml?source=LOCAL", null, true);
            assertThat(closed.status()).isEqualTo(403);
            assertThat(closed.json().path("error").path("code").asText()).isEqualTo("FORBIDDEN");
            assertThat(closed.body()).doesNotContain("path: /ping");

            // 缺少控制台请求头时拒绝访问
            TestServer.Reply noHeader = server.console(
                    "GET", "/console/api/conches/local_demo/actions/ping_status/yaml", null, false);
            assertThat(noHeader.status()).isEqualTo(403);

            // 开启开发者模式
            assertThat(server.console("POST", "/console/api/debug", "{\"enabled\":true}", true).status()).isEqualTo(200);

            // 带 API Key 请求同样拒绝
            HttpResponse<String> withApiKey = server.http.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/conches/local_demo/actions/ping_status/yaml"))
                            .header("X-Hermit-Console", "1")
                            .header("Authorization", "Bearer " + server.apiKey.plaintext())
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(withApiKey.statusCode()).isEqualTo(403);

            // 开启开发者模式后，按需精准返回目标能力原文切片
            TestServer.Reply slice = server.console(
                    "GET", "/console/api/conches/local_demo/actions/ping_status/yaml?source=LOCAL", null, true);
            assertThat(slice.status()).isEqualTo(200);
            var data = slice.json().path("data");
            assertThat(data.path("conch").asText()).isEqualTo("local_demo");
            assertThat(data.path("source").asText()).isEqualTo("LOCAL");
            assertThat(data.path("version").asText()).isEqualTo("1.0.0");
            assertThat(data.path("action").asText()).isEqualTo("ping_status");
            assertThat(data.path("readOnly").asBoolean()).isTrue();
            assertThat(data.path("startLine").asInt()).isEqualTo(9);
            assertThat(data.path("endLine").asInt()).isEqualTo(23);
            assertThat(data.path("yaml").asText())
                    .startsWith("  ping_status:")
                    .contains("# 仅探活")
                    .contains("path: /ping")
                    .doesNotContain("submit_order")
                    .doesNotContain("下一个能力");

            // 不存在的能力返回 404
            TestServer.Reply missing = server.console(
                    "GET", "/console/api/conches/local_demo/actions/no_such_action/yaml?source=LOCAL", null, true);
            assertThat(missing.status()).isEqualTo(404);
            assertThat(missing.json().path("error").path("code").asText()).isEqualTo("NOT_FOUND");
        }
    }

    @Test
    void returnsVerifiedReadOnlySliceForOfficialReefConchInDevMode() throws Exception {
        try (FakeReef reef = new FakeReef()) {
            reef.publish(MULTI_ACTION_YAML.formatted("official_demo"));
            Path pubKey = temp.resolve("reef-public.pem");
            Files.writeString(pubKey, Ed25519Keys.writePublicPem(reef.keys().getPublic()), StandardCharsets.UTF_8);

            CrabConfig config = CrabConfig.defaults()
                    .withListen("127.0.0.1", 0)
                    .withReef(reef.base().toString(), null, pubKey.toString());
            try (TestServer server = TestServer.open(temp.resolve("official"), PASSWORD, config)) {
                assertThat(server.console("POST", "/console/api/sync", "{}", true).status()).isEqualTo(200);
                assertThat(server.console("POST", "/console/api/conches/official_demo/subscription", "{}", true).status())
                        .isEqualTo(200);

                // 开发者模式关闭时不可读
                assertThat(server.console(
                        "GET", "/console/api/conches/official_demo/actions/submit_order/yaml?source=REEF", null, true).status())
                        .isEqualTo(403);

                // 开启开发者模式后，可只读查看正式包单个能力的验签原文切片
                assertThat(server.console("POST", "/console/api/debug", "{\"enabled\":true}", true).status()).isEqualTo(200);
                TestServer.Reply slice = server.console(
                        "GET", "/console/api/conches/official_demo/actions/submit_order/yaml?source=REEF", null, true);
                assertThat(slice.status()).isEqualTo(200);
                var data = slice.json().path("data");
                assertThat(data.path("conch").asText()).isEqualTo("official_demo");
                assertThat(data.path("source").asText()).isEqualTo("REEF");
                assertThat(data.path("version").asText()).isEqualTo("1.0.0");
                assertThat(data.path("action").asText()).isEqualTo("submit_order");
                assertThat(data.path("readOnly").asBoolean()).isTrue();
                assertThat(data.path("startLine").asInt()).isEqualTo(25);
                assertThat(data.path("endLine").asInt()).isEqualTo(38);
                assertThat(data.path("yaml").asText())
                        .startsWith("  submit_order:")
                        .contains("path: /orders")
                        .doesNotContain("ping_status");
            }
        }
    }
}
