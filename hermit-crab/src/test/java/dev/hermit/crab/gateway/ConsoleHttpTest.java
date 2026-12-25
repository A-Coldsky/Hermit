package dev.hermit.crab.gateway;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.sync.SubscriptionException;
import dev.hermit.crab.testing.SecretChecks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class ConsoleHttpTest {
    private static final String PASSWORD = "HermitConsoleSecret-a91c0e77b2";

    @TempDir
    Path temp;

    @Test
    void requiresLoopbackHeaderAndHidesSecrets() throws Exception {
        CrabConfig config = CrabConfig.defaults()
                .withListen("127.0.0.1", 0)
                .withDisabled(List.of("legacy_oa.list_todo"));
        try (TestServer server = TestServer.open(temp, PASSWORD, config)) {
            TestServer.Reply denied = server.console("GET", "/console/api/conches", null, false);
            assertThat(denied.status()).isEqualTo(403);
            assertThat(denied.json().path("error").path("code").asText()).isEqualTo("FORBIDDEN");
            assertThat(denied.json().path("error").path("message").asText()).isEqualTo("控制台只接受本机访问。");

            server.configureAccount("alice");
            TestServer.Reply names = server.console(
                    "GET", "/console/api/conches/legacy_oa/accounts/alice/credentials", null, true);
            assertThat(names.status()).isEqualTo(200);
            assertThat(names.json().path("data").path("fields").toString()).contains("password");
            SecretChecks.absent(names.body(), PASSWORD);

            TestServer.Reply created = server.console(
                    "POST", "/console/api/apikeys", "{\"name\":\"desk\",\"readOnly\":true,\"all\":true}", true);
            assertThat(created.status()).isEqualTo(200);
            assertThat(created.json().path("data").path("scope").path("all").asBoolean()).isTrue();
            assertThat(created.json().path("data").path("scope").path("readOnly").asBoolean()).isTrue();
            String plaintext = created.json().path("data").path("plaintext").asText();
            if (!plaintext.startsWith("hk_") || plaintext.length() < 20) {
                throw new AssertionError("create response did not include an api key plaintext");
            }
            TestServer.Reply listed = server.console("GET", "/console/api/apikeys", null, true);
            SecretChecks.absent(listed.body(), plaintext);
            assertThat(listed.json().path("data").path("apiKeys").get(0).path("scope").path("all").asBoolean()).isTrue();
            assertThat(listed.json().path("data").path("apiKeys").get(1).path("prefix").asText()).hasSize(8);
            assertThat(listed.json().path("data").path("apiKeys").get(1).path("scope").path("all").asBoolean()).isTrue();

            TestServer.Reply sync = server.console("POST", "/console/api/sync", "{}", true);
            assertThat(sync.status()).isEqualTo(409);
            assertThat(sync.json().path("error").path("code").asText()).isEqualTo("NOT_CONFIGURED");
            assertThat(sync.json().path("error").path("message").asText())
                    .isEqualTo(SubscriptionException.NOT_CONFIGURED);
            TestServer.Reply syncStatus = server.console("GET", "/console/api/sync", null, true);
            assertThat(syncStatus.status()).isEqualTo(409);
            assertThat(syncStatus.json().path("error").path("message").asText())
                    .isEqualTo(SubscriptionException.NOT_CONFIGURED);
            TestServer.Reply preview = server.console("GET", "/console/api/reports/preview", null, true);
            assertThat(preview.status()).isEqualTo(409);
            assertThat(preview.json().path("error").path("code").asText()).isEqualTo("NOT_CONFIGURED");
            assertThat(preview.json().path("error").path("message").asText())
                    .isEqualTo(ConsoleApi.REPORTS_NOT_CONFIGURED);
            TestServer.Reply send = server.console("POST", "/console/api/reports/send", "{}", true);
            assertThat(send.status()).isEqualTo(409);
            assertThat(send.json().path("error").path("message").asText())
                    .isEqualTo(ConsoleApi.REPORTS_NOT_CONFIGURED);

            TestServer.Reply enabled = server.console(
                    "POST", "/console/api/capabilities/legacy_oa/list_todo/enable", "{}", true);
            assertThat(enabled.status()).isEqualTo(200);
            assertThat(enabled.json().path("data").path("disabled").asBoolean()).isTrue();
            TestServer.Reply hidden = server.call(
                    "GET", "/api/legacy_oa/list_todo", server.apiKey.plaintext(), "alice", null, null);
            assertThat(hidden.status()).isEqualTo(404);
            assertThat(hidden.json().path("error").path("code").asText()).isEqualTo("CAPABILITY_DISABLED");
            assertThat(hidden.json().path("error").path("message").asText())
                    .isEqualTo("该能力已在本机停用，调用前需要重新启用。");
            TestServer.Reply missingAction = server.call(
                    "GET", "/api/legacy_oa/no_such_action", server.apiKey.plaintext(), "alice", null, null);
            assertThat(missingAction.status()).isEqualTo(404);
            assertThat(missingAction.json().path("error").path("code").asText()).isEqualTo("NOT_FOUND");
            assertThat(missingAction.json().path("error").path("message").asText()).isEqualTo("不存在");
            assertThat(missingAction.json().has("traceId")).isFalse();
            assertThat(missingAction.header("X-Hermit-Trace")).isNull();
            assertThat(missingAction.json().path("requestId").asText()).isNotBlank();
            assertThat(missingAction.json().path("requestNote").asText()).isEqualTo("请求编号，不可查追踪");

            TestServer.Reply debug = server.console("POST", "/console/api/debug", "{\"enabled\":true}", true);
            assertThat(debug.status()).isEqualTo(200);
            assertThat(debug.json().path("data").path("enabled").asBoolean()).isTrue();
            assertThat(server.console("GET", "/console/api/debug", null, true).json().path("data").path("enabled").asBoolean())
                    .isTrue();

            TestServer.Reply login = server.console(
                    "POST", "/console/api/conches/legacy_oa/accounts/alice/test-login", "{}", true);
            assertThat(login.status()).isEqualTo(200);
            assertThat(login.json().path("data").path("ok").asBoolean()).isTrue();
            SecretChecks.absent(login.body(), PASSWORD);
        }
    }

    @Test
    void conchSwitchCanDisableACapability() throws Exception {
        try (TestServer server = TestServer.open(temp.resolve("switch"), PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            server.configureAccount("alice");
            server.runtime.setCapabilityDisabled("legacy_oa", "save_note", true, Actors.CONSOLE);
            TestServer.Reply missing = server.call(
                    "POST", "/api/legacy_oa/save_note", server.apiKey.plaintext(), "alice", null, "{\"text\":\"hello\"}");
            assertThat(missing.status()).isEqualTo(404);
            assertThat(missing.json().path("error").path("code").asText()).isEqualTo("CAPABILITY_DISABLED");
            assertThat(missing.json().path("error").path("message").asText())
                    .isEqualTo("该能力已在本机停用，调用前需要重新启用。");
            TestServer.Reply openapi = server.call("GET", "/openapi.json", null, null, null, null);
            assertThat(openapi.body()).doesNotContain("save_note");
        }
    }

    @Test
    void clientMessageKeepsTheFirstLineAndStillHidesStacks() throws Exception {
        assertThat(UserMessages.zh(ConsoleApi.clientMessage(new IllegalArgumentException("字".repeat(201)))))
                .isEqualTo("字".repeat(200) + "…");
        assertThat(UserMessages.zh(ConsoleApi.clientMessage(new IllegalArgumentException("第一行\n第二行：字段 page"))))
                .isEqualTo("第一行");
        String stack = """
                java.lang.IllegalStateException: boom
                \tat dev.hermit.crab.gateway.ConsoleApi.clientMessage(ConsoleApi.java:1)""";
        assertThat(ConsoleApi.clientMessage(new IllegalStateException(stack))).isEqualTo("invalid input");
        assertThat(UserMessages.zh(ConsoleApi.clientMessage(new IllegalStateException(stack)))).isEqualTo("输入无效");

        try (TestServer server = TestServer.open(
                temp.resolve("lines"), PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            TestServer.Reply kept = server.console(
                    "POST",
                    "/console/api/apikeys",
                    "{\"name\":\"desk\",\"all\":true,\"page\\n第二行：字段 page\":true}",
                    true);
            assertThat(kept.status()).isEqualTo(400);
            assertThat(kept.json().path("error").path("message").asText()).isEqualTo("未知字段：page。");
            assertThat(kept.body()).doesNotContain("第二行");

            TestServer.Reply hidden = server.console(
                    "POST",
                    "/console/api/apikeys",
                    "{\"name\":\"desk\",\"all\":true,\"IllegalArgumentException: x\\n\\tat F.m(F.java:1)\":true}",
                    true);
            assertThat(hidden.status()).isEqualTo(400);
            assertThat(hidden.json().path("error").path("message").asText()).isEqualTo("输入无效");
            assertThat(hidden.body()).doesNotContain("F.java").doesNotContain("IllegalArgument");
        }
    }

    @Test
    void unloadedDisabledConchExplainsInChineseAndStaysNotFoundWhenTheTombstoneIsAbsent() throws Exception {
        try (TestServer server = TestServer.open(temp.resolve("gone"), PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            server.configureAccount("alice");
            server.runtime.registry().remove("legacy_oa");
            TestServer.Reply absent = server.call(
                    "GET", "/api/legacy_oa/list_todo", server.apiKey.plaintext(), "alice", null, null);
            assertThat(absent.status()).isEqualTo(404);
            assertThat(absent.json().path("error").path("code").asText()).isEqualTo("NOT_FOUND");

            server.runtime.disabledConches().mark("legacy_oa", "1.0.0", Instant.parse("2026-10-30T00:00:00Z"));
            TestServer.Reply blocked = server.call(
                    "GET", "/api/legacy_oa/list_todo", server.apiKey.plaintext(), "alice", null, null);
            assertThat(blocked.status()).isEqualTo(409);
            assertThat(blocked.json().path("error").path("code").asText()).isEqualTo("CONCH_DISABLED");
            assertThat(blocked.json().path("error").path("message").asText())
                    .isEqualTo("Reef 已停用该规则包，本机没有可调用的副本。");
        }
    }

    @Test
    void deleteSessionLogsOutAndExpiresCookie() throws Exception {
        try (TestServer server = TestServer.open(
                temp.resolve("logout"), PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            String consolePassword = "console-logout-secret";
            server.runtime.consolePassword().set(consolePassword);

            // 未登录直接登出被 401 拒绝，不能清掉别人正在用的会话。
            assertThat(server.console("DELETE", "/console/api/session", null, true).status()).isEqualTo(401);

            TestServer.Reply login = server.console(
                    "POST", "/console/api/session", "{\"password\":\"" + consolePassword + "\"}", true);
            assertThat(login.status()).isEqualTo(200);
            String setCookie = login.header("Set-Cookie");
            assertThat(setCookie).contains("hermit_console=");
            String token = setCookie.substring("hermit_console=".length(), setCookie.indexOf(';'));

            java.net.http.HttpResponse<String> authed = server.http.send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(server.base() + "/console/api/debug"))
                            .header("X-Hermit-Console", "1")
                            .header("Cookie", "hermit_console=" + token)
                            .GET()
                            .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
            assertThat(authed.statusCode()).isEqualTo(200);

            java.net.http.HttpResponse<String> loggedOut = server.http.send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(server.base() + "/console/api/session"))
                            .header("X-Hermit-Console", "1")
                            .header("Cookie", "hermit_console=" + token)
                            .DELETE()
                            .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
            assertThat(loggedOut.statusCode()).isEqualTo(200);
            assertThat(loggedOut.body()).contains("\"ok\":true");
            assertThat(loggedOut.headers().firstValue("Set-Cookie").orElse(""))
                    .contains("hermit_console=").contains("Max-Age=0").contains("HttpOnly").contains("SameSite=Strict");

            java.net.http.HttpResponse<String> afterLogout = server.http.send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(server.base() + "/console/api/debug"))
                            .header("X-Hermit-Console", "1")
                            .header("Cookie", "hermit_console=" + token)
                            .GET()
                            .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
            assertThat(afterLogout.statusCode()).isEqualTo(401);

            java.net.http.HttpResponse<String> probe = server.http.send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(server.base() + "/console/api/session"))
                            .header("X-Hermit-Console", "1")
                            .header("Cookie", "hermit_console=" + token)
                            .GET()
                            .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
            assertThat(probe.statusCode()).isEqualTo(200);
            assertThat(dev.hermit.crab.runtime.ApiJson.tree(probe.body())
                    .path("data").path("authenticated").asBoolean()).isFalse();
        }
    }

    @Test
    void bindIdentityMemberValidatesOptionalExpectedOrigin() throws Exception {
        try (TestServer server = TestServer.open(
                temp.resolve("expected-origin"), PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            server.configureAccount("alice");
            server.runtime.registry().put(server.conch, dev.hermit.crab.store.Origin.LOCAL);
            server.runtime.admin().createAccount(dev.hermit.crab.store.Origin.LOCAL, "legacy_oa", "alice", Actors.CONSOLE);
            assertThat(server.runtime.registry().origin("legacy_oa")).isEqualTo(dev.hermit.crab.store.Origin.OFFICIAL);

            TestServer.Reply created = server.console("POST", "/console/api/identities", "{\"name\":\"OA\"}", true);
            assertThat(created.status()).isEqualTo(200);
            String id = created.json().path("data").path("id").asText();

            // /check 应返回服务端本次实际检查的生效来源，供前端作为 expectedOrigin 回传防 TOCTOU。
            TestServer.Reply checked = server.console("POST", "/console/api/identities/" + id + "/check",
                    "{\"conch\":\"legacy_oa\",\"account\":\"alice\"}", true);
            assertThat(checked.status()).as(checked.body()).isEqualTo(200);
            assertThat(checked.json().path("data").path("origin").asText()).isEqualTo("OFFICIAL");

            // expectedOrigin 与当前生效来源不一致返回 409 CONFLICT。
            TestServer.Reply mismatch = server.console("POST", "/console/api/identities/" + id + "/members",
                    "{\"conch\":\"legacy_oa\",\"account\":\"alice\",\"confirm\":true,\"expectedOrigin\":\"LOCAL\"}", true);
            assertThat(mismatch.status()).isEqualTo(409);
            assertThat(mismatch.json().path("error").path("code").asText()).isEqualTo("CONFLICT");

            // 非法 expectedOrigin 返回 400。
            TestServer.Reply invalid = server.console("POST", "/console/api/identities/" + id + "/members",
                    "{\"conch\":\"legacy_oa\",\"account\":\"alice\",\"confirm\":true,\"expectedOrigin\":\"OTHER\"}", true);
            assertThat(invalid.status()).isEqualTo(400);

            // 匹配 expectedOrigin 成功绑定；省略 expectedOrigin 仍向后兼容。
            TestServer.Reply matched = server.console("POST", "/console/api/identities/" + id + "/members",
                    "{\"conch\":\"legacy_oa\",\"account\":\"alice\",\"confirm\":true,\"expectedOrigin\":\"OFFICIAL\"}", true);
            assertThat(matched.status()).as(matched.body()).isEqualTo(200);
            assertThat(matched.json().path("data").path("origin").asText()).isEqualTo("OFFICIAL");

            TestServer.Reply compat = server.console("POST", "/console/api/identities/" + id + "/members",
                    "{\"conch\":\"legacy_oa\",\"account\":\"alice\",\"confirm\":true}", true);
            assertThat(compat.status()).as(compat.body()).isEqualTo(200);
        }
    }

    @Test
    void consoleApiRejectsApiKeyAcrossAllRoutesAndMultiHeaders() throws Exception {
        try (TestServer server = TestServer.open(
                temp.resolve("console-apikey-block"), PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            String key = server.apiKey.plaintext();
            String keyId = server.apiKey.id();

            // 1. 此前未逐个路由加守卫的高危控制台路由，携带 Bearer 或 X-Hermit-Key 时即使带 X-Hermit-Console: 1 也一律 403
            record Probe(String method, String path, String body) {}
            java.util.List<Probe> routes = java.util.List.of(
                    new Probe("POST", "/console/api/apikeys", "{\"name\":\"escalate\",\"all\":true}"),
                    new Probe("DELETE", "/console/api/apikeys/" + keyId, null),
                    new Probe("GET", "/console/api/tls/trust", null),
                    new Probe("POST", "/console/api/identities", "{\"name\":\"id1\"}"),
                    new Probe("POST", "/console/api/debug", "{\"enabled\":true}"),
                    new Probe("POST", "/console/api/conches/legacy_oa/source", "{\"source\":\"REEF\",\"copy\":false}")
            );
            for (Probe route : routes) {
                java.net.http.HttpResponse<String> withBearer = sendWithHeaders(
                        server, route.method(), route.path(), route.body(),
                        "X-Hermit-Console", "1", "Authorization", "Bearer " + key);
                assertThat(withBearer.statusCode()).as(route.method() + " " + route.path() + " bearer").isEqualTo(403);
                assertThat(dev.hermit.crab.runtime.ApiJson.tree(withBearer.body()).path("error").path("code").asText())
                        .isEqualTo("FORBIDDEN");

                java.net.http.HttpResponse<String> withHeaderKey = sendWithHeaders(
                        server, route.method(), route.path(), route.body(),
                        "X-Hermit-Console", "1", "X-Hermit-Key", key);
                assertThat(withHeaderKey.statusCode()).as(route.method() + " " + route.path() + " x-hermit-key").isEqualTo(403);
            }

            // 2. 多值 Authorization 头（首个 Basic + 第二个 Bearer）同样拦截，防止多头绕过
            java.net.http.HttpResponse<String> multiAuth = server.http.send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(server.base() + "/console/api/apikeys"))
                            .header("X-Hermit-Console", "1")
                            .header("Authorization", "Basic dXNlcjpwYXNz")
                            .header("Authorization", "Bearer " + key)
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"name\":\"smuggle\",\"all\":true}"))
                            .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
            assertThat(multiAuth.statusCode()).isEqualTo(403);

            // 3. pending/confirm 即使 remember=false 也拒绝 API Key，且保持 GRANT_API_KEY 文案
            java.net.http.HttpResponse<String> confirmNoRemember = sendWithHeaders(
                    server, "POST", "/console/api/local-conches/legacy_oa/pending/confirm",
                    "{\"sha256\":\"" + "0".repeat(64) + "\",\"remember\":false}",
                    "X-Hermit-Console", "1", "Authorization", "Bearer " + key);
            assertThat(confirmNoRemember.statusCode()).isEqualTo(403);
            assertThat(confirmNoRemember.body()).contains(dev.hermit.crab.sync.LocalConches.GRANT_API_KEY);

            // 确认上面的尝试未创建任何新 API Key 也未吊销已有 Key
            assertThat(server.runtime.admin().listApiKeys()).hasSize(1);
            assertThat(server.runtime.admin().listApiKeys().get(0).id()).isEqualTo(keyId);
            assertThat(server.runtime.debug().get().enabled()).isFalse();
        }
    }

    private static java.net.http.HttpResponse<String> sendWithHeaders(
            TestServer server, String method, String path, String body, String... headers) throws Exception {
        java.net.http.HttpRequest.Builder builder = java.net.http.HttpRequest.newBuilder(
                java.net.URI.create(server.base() + path));
        for (int i = 0; i + 1 < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        if ("GET".equals(method)) {
            builder.GET();
        } else if ("DELETE".equals(method)) {
            builder.DELETE();
        } else {
            builder.method(method, java.net.http.HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        }
        return server.http.send(builder.build(), java.net.http.HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
    }
}
