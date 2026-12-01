package dev.hermit.crab.gateway;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

import com.sun.net.httpserver.HttpServer;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.store.AuditLog;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.EngineSettingsStore;
import dev.hermit.crab.store.Origin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class EngineSettingsHttpTest {
    private static final String ACCOUNT_PASSWORD = "HermitEngineSecret-7b1e4d9a3f";

    @TempDir
    Path temp;

    @Test
    void consoleUpdatesLiveCapabilityTimeoutPersistsAndResetsToConfigDefault() throws Exception {
        HttpServer slowUpstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowUpstream.createContext("/slow", exchange -> {
            try {
                Thread.sleep(1600);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        slowUpstream.start();
        int port = slowUpstream.getAddress().getPort();
        Path home = temp.resolve("live-timeout");
        try {
            CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0).withLimits(5, 4);
            try (TestServer server = TestServer.open(home, ACCOUNT_PASSWORD, config)) {
                String yaml = """
                        conch: slow_demo
                        driver: http
                        version: "1.0.0"
                        min_crab_version: "1.0.0"
                        title: "慢接口测试"
                        description: "用于验证单个能力执行超时热更新的测试规则包"
                        base_url: "http://127.0.0.1:%d"
                        credentials: {}
                        actions:
                          ping:
                            title: "慢速请求"
                            description: "等待慢速上游返回"
                            method: GET
                            mcp:
                              read_only: true
                            steps:
                              - request:
                                  method: GET
                                  path: /slow
                                  timeout_ms: 10000
                              - set:
                                  ok: true
                            output:
                              ok: { type: boolean, description: 是否成功 }
                            examples:
                              - input: {}
                                output: { ok: true }
                        """.formatted(port);
                dev.hermit.common.model.ConchDoc doc = dev.hermit.common.parse.ConchParser.parse(yaml);
                server.runtime.registry().scoped(Origin.LOCAL).put(doc);
                server.runtime.admin().createAccount(Origin.LOCAL, "slow_demo", "default", "console");

                // 初始沿用 config.yml（5 秒），未覆盖
                TestServer.Reply initial = server.console("GET", "/console/api/engine/settings", null, true);
                assertThat(initial.status()).isEqualTo(200);
                assertThat(initial.json().path("data").path("capabilityTimeoutSeconds").asInt()).isEqualTo(5);
                assertThat(initial.json().path("data").path("configDefaultSeconds").asInt()).isEqualTo(5);
                assertThat(initial.json().path("data").path("overridden").asBoolean()).isFalse();
                assertThat(initial.json().path("data").path("minSeconds").asInt())
                        .isEqualTo(EngineSettingsStore.MIN_CAPABILITY_TIMEOUT_SECONDS);
                assertThat(initial.json().path("data").path("maxSeconds").asInt())
                        .isEqualTo(EngineSettingsStore.MAX_CAPABILITY_TIMEOUT_SECONDS);
                assertThat(initial.json().path("data").path("updatedAt").isNull()).isTrue();

                // 在线调低为 1 秒：无需重启，立刻让 1.6s 的慢接口触发 TIMEOUT
                TestServer.Reply lowered = server.console(
                        "PUT", "/console/api/engine/settings", "{\"capabilityTimeoutSeconds\":1}", true);
                assertThat(lowered.status()).isEqualTo(200);
                assertThat(lowered.json().path("data").path("capabilityTimeoutSeconds").asInt()).isEqualTo(1);
                assertThat(lowered.json().path("data").path("overridden").asBoolean()).isTrue();
                assertThat(lowered.json().path("data").path("updatedAt").asText()).isNotBlank();
                assertThat(server.runtime.settings().capabilityTimeout()).isEqualTo(Duration.ofSeconds(1));

                TestServer.Reply timedOut = server.call(
                        "GET", "/api/slow_demo/ping", server.apiKey.plaintext(), null, null, null);
                assertThat(timedOut.status()).isEqualTo(504);
                assertThat(timedOut.json().path("error").path("code").asText()).isEqualTo("TIMEOUT");

                // 在线调高为 5 秒（自定义覆盖值 8 秒）：无需重启，同一慢接口立刻成功
                TestServer.Reply raised = server.console(
                        "PUT", "/console/api/engine/settings", "{\"capabilityTimeoutSeconds\":8}", true);
                assertThat(raised.status()).isEqualTo(200);
                assertThat(raised.json().path("data").path("capabilityTimeoutSeconds").asInt()).isEqualTo(8);
                assertThat(raised.json().path("data").path("overridden").asBoolean()).isTrue();

                TestServer.Reply ok = server.call(
                        "GET", "/api/slow_demo/ping", server.apiKey.plaintext(), null, null, null);
                assertThat(ok.status()).isEqualTo(200);
                assertThat(ok.json().path("data").path("ok").asBoolean()).isTrue();

                // 校验越界与非法请求体
                assertThat(server.console("PUT", "/console/api/engine/settings",
                        "{\"capabilityTimeoutSeconds\":0}", true).status()).isEqualTo(400);
                assertThat(server.console("PUT", "/console/api/engine/settings",
                        "{\"capabilityTimeoutSeconds\":3601}", true).status()).isEqualTo(400);
                assertThat(server.console("PUT", "/console/api/engine/settings",
                        "{\"capabilityTimeoutSeconds\":\"60\"}", true).status()).isEqualTo(400);
                assertThat(server.console("PUT", "/console/api/engine/settings",
                        "{\"capabilityTimeoutSeconds\":60,\"unknown\":1}", true).status()).isEqualTo(400);
                assertThat(server.console("PUT", "/console/api/engine/settings", "{}", true).status()).isEqualTo(400);

                // 配置审计记录修改
                AuditLog.Page audits = server.runtime.configAudit(null, null, 1, 50);
                assertThat(audits.entries().stream().filter(e -> "ENGINE_SETTINGS_CHANGED".equals(e.action())))
                        .isNotEmpty()
                        .allSatisfy(e -> {
                            assertThat(e.fields()).contains("capabilityTimeoutSeconds");
                            assertThat(e.conch()).isNull();
                        });
            }

            // 重启 CrabRuntime 后，持久化覆盖（8 秒）依然生效
            try (CrabRuntime reopened = CrabRuntime.open(new CrabPaths(home), config)) {
                assertThat(reopened.settings().capabilityTimeout()).isEqualTo(Duration.ofSeconds(8));
                assertThat(reopened.engineSettings().capabilityTimeoutSeconds()).isEqualTo(8);
                assertThat(reopened.engineSettings().overridden()).isTrue();
            }

            // 通过控制台传 null 恢复 config.yml 默认值（5 秒）
            try (TestServer server = TestServer.open(home, ACCOUNT_PASSWORD, config)) {
                TestServer.Reply reset = server.console(
                        "PUT", "/console/api/engine/settings", "{\"capabilityTimeoutSeconds\":null}", true);
                assertThat(reset.status()).isEqualTo(200);
                assertThat(reset.json().path("data").path("capabilityTimeoutSeconds").asInt()).isEqualTo(5);
                assertThat(reset.json().path("data").path("overridden").asBoolean()).isFalse();
                assertThat(reset.json().path("data").path("updatedAt").isNull()).isTrue();
                assertThat(server.runtime.settings().capabilityTimeout()).isEqualTo(Duration.ofSeconds(5));
            }
        } finally {
            slowUpstream.stop(0);
        }
    }
}
