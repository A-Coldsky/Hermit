package dev.hermit.crab.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.testing.SecretChecks;

class HealthCheckHttpTest {

    private static final String PASSWORD = "HealthCheckSecret-9a4e1c7b20";

    @TempDir
    Path temp;

    @Test
    void executesDeclaredReadOnlyHealthCheckLogsToConsoleAndExposesDetail() throws Exception {
        try (TestServer server = TestServer.open(temp, PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            server.configureAccount("alice");

            // 详情接口暴露声明的 healthChecks
            TestServer.Reply detail = server.console("GET", "/console/api/conches/legacy_oa", null, true);
            assertThat(detail.status()).isEqualTo(200);
            JsonNode healthChecks = detail.json().path("data").path("healthChecks");
            assertThat(healthChecks.isArray()).isTrue();
            assertThat(healthChecks).hasSize(1);
            assertThat(healthChecks.get(0).path("action").asText()).isEqualTo("list_todo");

            // API Key 不可调用控制台 health-check（缺控制台头返回 403）
            TestServer.Reply denied = server.console(
                    "POST", "/console/api/conches/legacy_oa/accounts/alice/health-check", "{}", false);
            assertThat(denied.status()).isEqualTo(403);

            // 控制台触发健康检查 -> 全部通过并写入 CONSOLE 调用日志
            TestServer.Reply run = server.console(
                    "POST", "/console/api/conches/legacy_oa/accounts/alice/health-check", "{}", true);
            assertThat(run.status()).isEqualTo(200);
            JsonNode data = run.json().path("data");
            assertThat(data.path("conch").asText()).isEqualTo("legacy_oa");
            assertThat(data.path("account").asText()).isEqualTo("alice");
            assertThat(data.path("passed").asBoolean()).isTrue();
            assertThat(data.path("loginInputRequired").asBoolean()).isFalse();
            assertThat(data.path("passedCount").asInt()).isEqualTo(1);
            assertThat(data.path("failedCount").asInt()).isZero();
            assertThat(data.path("skippedCount").asInt()).isZero();
            JsonNode item = data.path("items").get(0);
            assertThat(item.path("action").asText()).isEqualTo("list_todo");
            assertThat(item.path("status").asText()).isEqualTo("PASSED");
            String traceId = item.path("traceId").asText();
            assertThat(traceId).isNotBlank();
            SecretChecks.absent(run.body(), PASSWORD);

            // 验证已记入本地 CONSOLE 调用记录且按 traceId 可查
            TestServer.Reply call = server.console("GET", "/console/api/calls/" + traceId, null, true);
            assertThat(call.status()).isEqualTo(200);
            assertThat(call.json().path("data").path("channel").asText()).isEqualTo("CONSOLE");
            assertThat(call.json().path("data").path("action").asText()).isEqualTo("list_todo");
            assertThat(call.json().path("data").path("success").asBoolean()).isTrue();
        }
    }

    @Test
    void respectsDisabledCapabilityAndConchSwitchAndMissingAccount() throws Exception {
        CrabConfig config = CrabConfig.defaults()
                .withListen("127.0.0.1", 0)
                .withDisabled(List.of("legacy_oa.list_todo"));
        try (TestServer server = TestServer.open(temp, PASSWORD, config)) {
            server.configureAccount("alice");

            // 不存在的账号返回 404
            TestServer.Reply missing = server.console(
                    "POST", "/console/api/conches/legacy_oa/accounts/bob/health-check", "{}", true);
            assertThat(missing.status()).isEqualTo(404);

            // 单能力本机停用时不得绕过，报告 CAPABILITY_DISABLED
            TestServer.Reply capDisabled = server.console(
                    "POST", "/console/api/conches/legacy_oa/accounts/alice/health-check", "{}", true);
            assertThat(capDisabled.status()).isEqualTo(200);
            JsonNode data = capDisabled.json().path("data");
            assertThat(data.path("passed").asBoolean()).isFalse();
            assertThat(data.path("failedCount").asInt()).isEqualTo(1);
            assertThat(data.path("items").get(0).path("status").asText()).isEqualTo("FAILED");
            assertThat(data.path("items").get(0).path("errorCode").asText()).isEqualTo("CAPABILITY_DISABLED");

            // 整包本机停用时返回 409 CONCH_DISABLED
            TestServer.Reply disableConch = server.console(
                    "POST", "/console/api/conches/legacy_oa/disable", "{}", true);
            assertThat(disableConch.status()).isEqualTo(200);
            TestServer.Reply switchedOff = server.console(
                    "POST", "/console/api/conches/legacy_oa/accounts/alice/health-check", "{}", true);
            assertThat(switchedOff.status()).isEqualTo(409);
            assertThat(switchedOff.json().path("error").path("code").asText()).isEqualTo("CONCH_DISABLED");
        }
    }

    @Test
    void rejectsConchWithoutHealthCheckAndShortCircuitsOnAuthFailure() throws Exception {
        try (TestServer server = TestServer.open(temp, PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            // 导入一个不声明 health_check 的本地包 -> 400 INVALID_INPUT
            String noHealthYaml = """
                    conch: no_health
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.20.0
                    title: 无健康检查包
                    description: 未声明 health_check 的本地 HTTP 规则包。
                    base_url: http://127.0.0.1:9
                    credentials: {}
                    actions:
                      ping:
                        title: 探测
                        description: 只读探测接口。
                        manual: 只读探测。
                        method: GET
                        steps:
                          - set: { ok: "1" }
                        output:
                          ok: { type: string, description: 状态 }
                        examples:
                          - input: {}
                            output: { ok: "1" }
                        notes: 只读。
                        related: []
                        mcp: { read_only: true }
                    """;
            server.runtime.localConches().importBytes(
                    noHealthYaml.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    dev.hermit.crab.store.Actors.CONSOLE);
            assertThat(server.console("POST", "/console/api/conches/no_health/accounts",
                    "{\"name\":\"a1\"}", true).status()).isEqualTo(200);

            TestServer.Reply noHealth = server.console(
                    "POST", "/console/api/conches/no_health/accounts/a1/health-check", "{}", true);
            assertThat(noHealth.status()).isEqualTo(400);
            assertThat(noHealth.json().path("error").path("code").asText()).isEqualTo("INVALID_INPUT");

            // 密码错误时返回 FAILED（AUTH_FAILED），且不泄露密码明文
            server.configureAccount("alice");
            String wrongPassword = "WrongPasswordSecret-778899";
            assertThat(server.console("POST", "/console/api/conches/legacy_oa/accounts",
                    "{\"name\":\"bad\"}", true).status()).isEqualTo(200);
            assertThat(server.console("PUT", "/console/api/conches/legacy_oa/accounts/bad/credentials",
                    "{\"username\":\"alice\",\"password\":\"" + wrongPassword + "\"}", true).status()).isEqualTo(200);
            TestServer.Reply badRun = server.console(
                    "POST", "/console/api/conches/legacy_oa/accounts/bad/health-check", "{}", true);
            assertThat(badRun.status()).isEqualTo(200);
            assertThat(badRun.json().path("data").path("passed").asBoolean()).isFalse();
            assertThat(badRun.json().path("data").path("items").get(0).path("status").asText()).isEqualTo("FAILED");
            assertThat(badRun.json().path("data").path("items").get(0).path("errorCode").asText()).isEqualTo("AUTH_FAILED");
            SecretChecks.absent(badRun.body(), wrongPassword);
        }
    }
}
