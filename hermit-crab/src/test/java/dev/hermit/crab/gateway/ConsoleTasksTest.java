package dev.hermit.crab.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.pkg.Ed25519Keys;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.Origin;
import dev.hermit.crab.testing.FakeReef;

/**
 * 控制台「待办事项」聚合接口 {@code GET /console/api/tasks} 的行为与边界测试。
 */
class ConsoleTasksTest {

    private static final String PASSWORD = "HermitTasks-42ab";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final byte[] PNG = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
    };

    @TempDir
    Path temp;

    private HttpServer upstream;
    private ExecutorService executor;

    @AfterEach
    void tearDown() {
        if (upstream != null) {
            upstream.stop(0);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    @Test
    void accountChecksBatchQueriesAndRespectTheSelectedSource() throws Exception {
        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp), CrabConfig.defaults(), key -> null);
             var connection = runtime.dataSource().getConnection();
             var statement = connection.createStatement()) {
            for (int i = 0; i < 25; i++) {
                String name = "demo_" + i;
                var doc = ConchParser.parse(configOnlyConchYaml(name, "https://example.invalid"));
                runtime.registry().put(doc, Origin.OFFICIAL);
                runtime.admin().createAccount(Origin.OFFICIAL, name, "alice", Actors.CONSOLE);
                runtime.admin().putConfig(Origin.OFFICIAL, doc, "tenant_id", "official", Actors.CONSOLE);
            }
            var local = ConchParser.parse(configOnlyConchYaml("demo_0", "https://example.invalid"));
            runtime.registry().put(local, Origin.LOCAL);
            runtime.admin().createAccount(Origin.LOCAL, "demo_0", "alice", Actors.CONSOLE);
            assertThat(ConsoleTasks.build(runtime).get("accountIssues")).isEqualTo(List.of());
            runtime.registry().activate("demo_0", Origin.LOCAL);
            statement.execute("SET QUERY_STATISTICS TRUE");
            var tasks = JSON.valueToTree(ConsoleTasks.build(runtime));
            try (var counts = statement.executeQuery("""
                    SELECT SUM(EXECUTION_COUNT) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                    WHERE UPPER(TRIM(SQL_STATEMENT)) LIKE 'SELECT%'
                    AND UPPER(SQL_STATEMENT) NOT LIKE '%INFORMATION_SCHEMA%'
                    """)) {
                assertThat(counts.next()).isTrue();
                assertThat(counts.getLong(1)).isBetween(1L, 5L);
            } finally {
                statement.execute("SET QUERY_STATISTICS FALSE");
            }
            assertThat(tasks.path("accountIssues")).hasSize(1);
            assertThat(tasks.at("/accountIssues/0/source").asText()).isEqualTo("LOCAL");
            assertThat(tasks.at("/accountIssues/0/reasons/0").asText()).isEqualTo("MISSING_CONFIG");
            runtime.admin().putConfig(Origin.LOCAL, local, "tenant_id", "local", Actors.CONSOLE);
            assertThat(ConsoleTasks.build(runtime).get("accountIssues")).isEqualTo(List.of());
        }
    }

    @Test
    void batchSeparatesMissingCredentialsFromUnreadableCredentialsByOrigin() throws Exception {
        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp), CrabConfig.defaults(), key -> null);
             var connection = runtime.dataSource().getConnection();
             var statement = connection.createStatement()) {
            ConchDoc doc = ConchParser.parse(captchaConchYaml("shared", "https://example.invalid"));
            for (Origin source : Origin.values()) {
                runtime.registry().put(doc, source);
                runtime.admin().createAccount(source, "shared", "alice", Actors.CONSOLE);
            }
            runtime.admin().writeCredentials(Origin.OFFICIAL, doc, "alice",
                    Map.of("username", "alice", "password", PASSWORD), Actors.CONSOLE);
            assertThat(ConsoleTasks.build(runtime).get("accountIssues")).isEqualTo(List.of());
            runtime.registry().activate("shared", Origin.LOCAL);
            var missing = JSON.valueToTree(ConsoleTasks.build(runtime));
            assertThat(strings(missing.at("/accountIssues/0/reasons"))).containsExactly("MISSING_CREDENTIALS");
            runtime.admin().writeCredentials(Origin.LOCAL, doc, "alice",
                    Map.of("username", "alice", "password", PASSWORD), Actors.CONSOLE);
            assertThat(statement.executeUpdate("""
                    UPDATE credentials SET ciphertext = X'00'
                    WHERE origin = 'LOCAL' AND conch = 'shared' AND field = 'password'
                    """)).isOne();
            var broken = JSON.valueToTree(ConsoleTasks.build(runtime));
            assertThat(strings(broken.at("/accountIssues/0/reasons"))).containsExactly("CREDENTIALS_UNREADABLE");
            assertThat(broken.toString()).doesNotContain(PASSWORD);
            runtime.registry().activate("shared", Origin.OFFICIAL);
            assertThat(ConsoleTasks.build(runtime).get("accountIssues")).isEqualTo(List.of());
        }
    }

    @Test
    void aggregatesRealtimeAndAttentionTasksAcrossBusinessAndAuthenticatorConches() throws Exception {
        startUpstream();
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp.resolve("agg"), PASSWORD, config)) {
            // 先把 TestServer 自带的 legacy_oa 配齐，确保初始待办为空
            server.configureAccount("alice");

            JsonNode empty = tasks(server);
            assertThat(empty.path("counts").path("realtime").asInt()).isEqualTo(0);
            assertThat(empty.path("counts").path("attention").asInt()).isEqualTo(0);
            assertThat(empty.path("counts").path("updates").asInt()).isEqualTo(0);
            assertThat(empty.path("counts").path("badge").asInt()).isEqualTo(0);
            assertThat(empty.path("loginInputs")).isEmpty();
            assertThat(empty.path("localOverwrites")).isEmpty();
            assertThat(empty.path("accountIssues")).isEmpty();
            assertThat(empty.path("conchIssues")).isEmpty();

            // 1) 普通 HTTP 规则包触发图形验证码等待
            server.runtime.localConches().importBytes(
                    captchaConchYaml("captcha_oa", baseUrl()).getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            ConchDoc captchaDoc = server.runtime.registry().find("captcha_oa").orElseThrow();
            server.runtime.admin().createAccount(Origin.LOCAL, "captcha_oa", "alice", Actors.CONSOLE);
            server.runtime.admin().writeCredentials(
                    Origin.LOCAL, captchaDoc, "alice", Map.of("username", "alice", "password", PASSWORD), Actors.CONSOLE);
            TestServer.Reply paused = server.call(
                    "POST", "/api/captcha_oa/tick", server.apiKey.plaintext(), "alice", "t-1", "{}");
            assertThat(paused.status()).isEqualTo(409);

            // 2) driver: auth 授权器触发短信验证码等待（同时建一个未建账号的授权器验证 accountIssues 含授权器）
            server.runtime.localConches().importBytes(
                    captchaAuthYaml("corp_sso", baseUrl()).getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            ConchDoc authDoc = server.runtime.registry().authenticator("corp_sso").orElseThrow().doc();
            server.runtime.admin().createAccount(Origin.LOCAL, "corp_sso", "sso_alice", Actors.CONSOLE);
            server.runtime.admin().writeCredentials(
                    Origin.LOCAL, authDoc, "sso_alice", Map.of("username", "alice", "password", PASSWORD), Actors.CONSOLE);
            TestServer.Reply authTest = server.console(
                    "POST", "/console/api/conches/corp_sso/accounts/sso_alice/test-login", "{}", true);
            assertThat(authTest.status()).isEqualTo(409);

            server.runtime.localConches().importBytes(
                    captchaAuthYaml("empty_sso", baseUrl()).getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);

            // 3) 仅缺必填配置的本地规则包（targetTab 应指向 config），并验证整包停用后不计入待办
            server.runtime.localConches().importBytes(
                    configOnlyConchYaml("cfg_oa", baseUrl()).getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            server.runtime.admin().createAccount(Origin.LOCAL, "cfg_oa", "default", Actors.CONSOLE);

            // 4) 开发模式暂存一条待确认本地覆盖（增加新目标地址以触发待确认）
            server.runtime.debug().setEnabled(true, Actors.CONSOLE);
            String expandedYaml = configOnlyConchYaml("cfg_oa", "https://other-host.example.internal")
                    .replace("version: 1.0.0", "version: 1.1.0");
            assertThat(server.runtime.localConches().stagePending(
                    expandedYaml.getBytes(StandardCharsets.UTF_8), Actors.MCP, "dev-agent")).isPresent();

            // 5) 放一个损坏的本地 YAML 文件并重载，验证出现在 conchIssues（LOCAL_BROKEN）
            Files.writeString(server.runtime.paths().localConches().resolve("broken_draft.yaml"),
                    "conch: [broken: yaml", StandardCharsets.UTF_8);
            server.runtime.localConches().reload(Actors.CONSOLE);

            JsonNode full = tasks(server);
            // 实时等待：2 个验证码（1 个业务包 + 1 个授权器）+ 1 个待确认本地覆盖 = 3
            assertThat(full.path("loginInputs")).hasSize(2);
            List<String> captchaConches = new ArrayList<>();
            boolean sawBusinessCaptcha = false;
            boolean sawAuthCaptcha = false;
            for (JsonNode item : full.path("loginInputs")) {
                captchaConches.add(item.path("conch").asText());
                if ("captcha_oa".equals(item.path("conch").asText())) {
                    sawBusinessCaptcha = true;
                    assertThat(item.path("isAuthenticator").asBoolean()).isFalse();
                    assertThat(item.path("kind").asText()).isEqualTo("image");
                    assertThat(item.path("hasImage").asBoolean()).isTrue();
                    assertThat(item.path("account").asText()).isEqualTo("alice");
                }
                if ("corp_sso".equals(item.path("conch").asText())) {
                    sawAuthCaptcha = true;
                    assertThat(item.path("isAuthenticator").asBoolean()).isTrue();
                    assertThat(item.path("driver").asText()).isEqualTo("auth");
                    assertThat(item.path("kind").asText()).isEqualTo("code");
                    assertThat(item.path("account").asText()).isEqualTo("sso_alice");
                }
            }
            assertThat(sawBusinessCaptcha).isTrue();
            assertThat(sawAuthCaptcha).isTrue();

            assertThat(full.path("localOverwrites")).hasSize(1);
            JsonNode overwrite = full.path("localOverwrites").get(0);
            assertThat(overwrite.path("conch").asText()).isEqualTo("cfg_oa");
            assertThat(overwrite.path("toVersion").asText()).isEqualTo("1.1.0");
            assertThat(overwrite.path("keyName").asText()).isEqualTo("dev-agent");
            assertThat(overwrite.has("yaml")).isFalse();

            // 异常与待配置：empty_sso（缺账号）+ cfg_oa（缺配置）+ broken_draft.yaml（LOCAL_BROKEN）= 3
            assertThat(full.path("accountIssues")).hasSize(2);
            JsonNode cfgIssue = findByConch(full.path("accountIssues"), "cfg_oa");
            assertThat(cfgIssue).isNotNull();
            assertThat(cfgIssue.path("targetTab").asText()).isEqualTo("config");
            assertThat(strings(cfgIssue.path("reasons"))).containsExactly("MISSING_CONFIG");

            JsonNode emptyAuthIssue = findByConch(full.path("accountIssues"), "empty_sso");
            assertThat(emptyAuthIssue).isNotNull();
            assertThat(emptyAuthIssue.path("isAuthenticator").asBoolean()).isTrue();
            assertThat(emptyAuthIssue.path("targetTab").asText()).isEqualTo("accounts");
            assertThat(strings(emptyAuthIssue.path("reasons"))).containsExactly("NO_ACCOUNT");

            assertThat(full.path("conchIssues")).hasSize(1);
            assertThat(full.path("conchIssues").get(0).path("kind").asText()).isEqualTo("LOCAL_BROKEN");

            assertThat(full.path("counts").path("realtime").asInt()).isEqualTo(3);
            assertThat(full.path("counts").path("attention").asInt()).isEqualTo(3);
            assertThat(full.path("counts").path("updates").asInt()).isEqualTo(0);
            assertThat(full.path("counts").path("badge").asInt()).isEqualTo(6);

            // 本机整包停用 cfg_oa 后不再出现在 accountIssues 中
            assertThat(server.console("POST", "/console/api/conches/cfg_oa/disable", "{}", true).status()).isEqualTo(200);
            JsonNode afterDisable = tasks(server);
            assertThat(findByConch(afterDisable.path("accountIssues"), "cfg_oa")).isNull();
            assertThat(afterDisable.path("counts").path("attention").asInt()).isEqualTo(2);
            assertThat(afterDisable.path("counts").path("badge").asInt()).isEqualTo(5);
        }
    }

    @Test
    void optionalUpdatesAppearInUpdatesSectionWithoutInflatingBadge() throws Exception {
        try (FakeReef reef = new FakeReef()) {
            reef.expectToken("tok-tasks");
            reef.publish(simpleOfficialYaml("demo_oa", "1.0.0"));

            CrabPaths paths = new CrabPaths(temp.resolve("updates"));
            try (CrabRuntime runtime = CrabRuntime.open(paths, CrabConfig.defaults().withListen("127.0.0.1", 0), n -> null);
                 CrabHttpServer server = startServer(runtime)) {
                String base = "http://127.0.0.1:" + server.port();

                // 连接 FakeReef 并订阅 v1.0.0
                HttpResponse<String> boot = console(
                        "POST", base + "/console/api/reef/bootstrap", bootstrapJson(reef, "tok-tasks", reef.keys().getPublic()));
                assertThat(boot.statusCode()).as(boot.body()).isEqualTo(200);
                HttpResponse<String> sub = console("POST", base + "/console/api/conches/demo_oa/subscription", "{}");
                assertThat(sub.statusCode()).as(sub.body()).isEqualTo(200);

                // 给 demo_oa 建账号，使待配置清零
                runtime.admin().createAccount(Origin.OFFICIAL, "demo_oa", "default", Actors.CONSOLE);

                // Reef 发布 v2.0.0 并同步一次（手动更新策略：本机仍停在 v1.0.0，目录标 updateAvailable=true）
                reef.publish(simpleOfficialYaml("demo_oa", "2.0.0"));
                HttpResponse<String> sync = console("POST", base + "/console/api/sync", "{}");
                assertThat(sync.statusCode()).as(sync.body()).isEqualTo(200);

                HttpResponse<String> resp = console("GET", base + "/console/api/tasks", null);
                assertThat(resp.statusCode()).as(resp.body()).isEqualTo(200);
                JsonNode data = JSON.readTree(resp.body()).path("data");

                assertThat(data.path("updates")).hasSize(1);
                JsonNode upd = data.path("updates").get(0);
                assertThat(upd.path("conch").asText()).isEqualTo("demo_oa");
                assertThat(upd.path("installedVersion").asText()).isEqualTo("1.0.0");
                assertThat(upd.path("latestVersion").asText()).isEqualTo("2.0.0");
                assertThat(upd.path("isAuthenticator").asBoolean()).isFalse();

                // 关键不变量：可选更新不计入侧栏红点 badge
                assertThat(data.path("counts").path("realtime").asInt()).isEqualTo(0);
                assertThat(data.path("counts").path("attention").asInt()).isEqualTo(0);
                assertThat(data.path("counts").path("updates").asInt()).isEqualTo(1);
                assertThat(data.path("counts").path("badge").asInt()).isEqualTo(0);
            }
        }
    }

    private JsonNode tasks(TestServer server) throws Exception {
        TestServer.Reply reply = server.console("GET", "/console/api/tasks", null, true);
        assertThat(reply.status()).as(reply.body()).isEqualTo(200);
        return reply.json().path("data");
    }

    private static JsonNode findByConch(JsonNode arr, String conch) {
        for (JsonNode item : arr) {
            if (conch.equals(item.path("conch").asText())) {
                return item;
            }
        }
        return null;
    }

    private static List<String> strings(JsonNode arr) {
        ArrayList<String> out = new ArrayList<>();
        for (JsonNode node : arr) {
            out.add(node.asText());
        }
        return out;
    }

    private void startUpstream() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        upstream.setExecutor(executor);
        upstream.createContext("/captcha.png", ex -> writeBytes(ex, 200, "image/png", PNG));
        upstream.createContext("/sms", ex -> writeJson(ex, 200, "{\"sent\":true}"));
        upstream.createContext("/login", ex -> writeJson(ex, 200, "{\"ok\":true}"));
        upstream.createContext("/tick", ex -> writeJson(ex, 401, "{\"error\":\"unauth\"}"));
        upstream.start();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + upstream.getAddress().getPort();
    }

    private static void writeBytes(HttpExchange ex, int status, String contentType, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
        }
    }

    private static void writeJson(HttpExchange ex, int status, String json) throws IOException {
        writeBytes(ex, status, "application/json", json.getBytes(StandardCharsets.UTF_8));
    }

    private static CrabHttpServer startServer(CrabRuntime runtime) {
        CrabHttpServer server = new CrabHttpServer(runtime);
        server.start();
        return server;
    }

    private static HttpResponse<String> console(String method, String url, String jsonBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .header("X-Hermit-Console", "1");
        if (jsonBody != null) {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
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
        root.put("createdAt", "2026-12-10T00:00:00Z");
        return root.toString();
    }

    private static String captchaConchYaml(String name, String base) {
        return """
                conch: %s
                version: 1.0.0
                driver: http
                min_crab_version: 1.4.0
                base_url: "%s"
                title: 图形验证码 OA
                description: 测试图形验证码待办聚合
                credentials:
                  username: { type: text, label: 账号, required: true }
                  password: { type: secret, label: 密码, required: true }
                auth:
                  steps:
                    - request: { method: GET, path: /captcha.png }
                    - ask: { kind: image, into: captcha, label: 图形验证码, hint: 看图输入 }
                    - request:
                        method: POST
                        path: /login
                        json: { u: "{{credential.username}}", p: "{{credential.password}}", c: "{{captcha}}" }
                actions:
                  tick:
                    title: 探测
                    description: 触发登录
                    output:
                      ok: { type: string, description: 结果, value: "true" }
                    examples:
                      - input: {}
                        output: { ok: "true" }
                    notes: 探测
                    steps:
                      - request: { method: GET, path: /tick }
                """.formatted(name, base);
    }

    private static String captchaAuthYaml(String name, String base) {
        return """
                conch: %s
                version: 1.0.0
                driver: auth
                min_crab_version: 1.13.0
                title: 企业统一认证
                description: 测试授权器待办聚合
                credentials:
                  username: { type: text, label: 账号, required: true }
                  password: { type: secret, label: 密码, required: true }
                auth:
                  origins: ["%s"]
                  allow_hosts: ["%s"]
                  exports:
                    ticket: { description: 登录票据 }
                  alive_check:
                    request: { method: GET, url: "%s/tick" }
                  steps:
                    - request: { method: POST, url: "%s/sms" }
                    - ask: { kind: code, into: sms, label: 短信验证码, hint: 查看手机短信 }
                    - request:
                        method: POST
                        url: "%s/login"
                        json: { u: "{{credential.username}}", p: "{{credential.password}}", s: "{{sms}}" }
                    - set: { ticket: "ok-ticket" }
                """.formatted(name, base, base, base, base, base);
    }

    private static String configOnlyConchYaml(String name, String base) {
        return """
                conch: %s
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: "%s"
                title: 需配置系统
                description: 仅缺少必填配置
                config:
                  tenant_id: { type: text, label: 租户号, required: true }
                credentials: {}
                actions:
                  ping:
                    title: 探测
                    description: 探测
                    output:
                      ok: { type: string, description: 结果, value: "true" }
                    examples:
                      - input: {}
                        output: { ok: "true" }
                    notes: 探测
                    steps:
                      - request: { method: GET, path: /login }
                """.formatted(name, base);
    }

    private static String simpleOfficialYaml(String name, String version) {
        return """
                conch: %s
                version: %s
                driver: http
                min_crab_version: 1.0.0
                base_url: "https://oa.example.internal"
                title: 官方测试包
                description: 测试更新提醒不计入红点
                credentials: {}
                actions:
                  ping:
                    title: 探测
                    description: 探测
                    output:
                      ok: { type: string, description: 结果, value: "true" }
                    examples:
                      - input: {}
                        output: { ok: "true" }
                    notes: 探测
                    steps:
                      - request: { method: GET, path: /ping }
                """.formatted(name, version);
    }
}
