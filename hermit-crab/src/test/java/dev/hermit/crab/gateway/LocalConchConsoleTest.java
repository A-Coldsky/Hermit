package dev.hermit.crab.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.runtime.Invoker;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CreatedApiKey;
import dev.hermit.crab.sync.LocalConchBehaviorTest;

class LocalConchConsoleTest {
    private static final String PASSWORD = "HermitLocalConsole-91ab";

    @TempDir
    Path temp;

    @Test
    void consoleImportSurfacesRequestEncodingWarnings() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp, PASSWORD, config)) {
            String yaml = """
                    conch: encode_warn
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.0.0
                    title: 标题
                    description: 说明
                    credentials: {}
                    actions:
                      ping:
                        title: 查询
                        description: 说明
                        steps:
                          - request:
                              method: GET
                              path: /p
                              payload: nope
                        output:
                          ok: {type: string, description: 结果}
                        examples:
                          - input: {}
                            output: {ok: yes}
                        notes: 注意
                        related: []
                    """;
            HttpResponse<String> imported = post(
                    server, "/console/api/local-conches", "text/yaml; charset=utf-8",
                    yaml.getBytes(StandardCharsets.UTF_8));
            assertThat(imported.statusCode()).isEqualTo(200);
            assertThat(imported.body())
                    .contains("\"code\":\"IGNORED_REQUEST_FIELD\"")
                    .contains("这个字段不会被发送");

            String bad = yaml.replace("conch: encode_warn", "conch: encode_bad").replace("payload: nope", "query_style: nope");
            HttpResponse<String> rejected = post(
                    server, "/console/api/local-conches", "text/yaml; charset=utf-8",
                    bad.getBytes(StandardCharsets.UTF_8));
            assertThat(rejected.statusCode()).isEqualTo(400);
            assertThat(rejected.body())
                    .contains("\"code\":\"QUERY_STYLE\"")
                    .contains("query_style 只允许 url 或 form");
        }
    }

    @Test
    void consoleImportExportAndExplicitKeyCall() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp, PASSWORD, config)) {
            byte[] yaml = LocalConchBehaviorTest.ping("local_ping", "1.0.0").getBytes(StandardCharsets.UTF_8);
            HttpResponse<String> imported = post(
                    server, "/console/api/local-conches", "text/yaml; charset=utf-8", yaml);
            assertThat(imported.statusCode()).isEqualTo(200);
            assertThat(imported.body()).contains("\"conch\":\"local_ping\"").contains("\"replaced\":false");

            HttpResponse<String> clash = post(
                    server,
                    "/console/api/local-conches",
                    "application/yaml",
                    LocalConchBehaviorTest.ping("legacy_oa", "1.0.0").getBytes(StandardCharsets.UTF_8));
            // 与正式包同名可以导入，正式那份继续生效；删掉本地那份后恢复原样。
            assertThat(clash.statusCode()).as(clash.body()).isEqualTo(200);
            assertThat(server.runtime.registry().origin("legacy_oa")).isEqualTo(dev.hermit.crab.store.Origin.OFFICIAL);
            assertThat(server.runtime.registry().has("legacy_oa", dev.hermit.crab.store.Origin.LOCAL)).isTrue();
            server.runtime.localConches().delete("legacy_oa", Actors.CONSOLE);
            assertThat(server.runtime.registry().has("legacy_oa", dev.hermit.crab.store.Origin.LOCAL)).isFalse();

            HttpResponse<String> invalid = post(
                    server, "/console/api/local-conches", "text/yaml", "conch: [\n".getBytes(StandardCharsets.UTF_8));
            assertThat(invalid.statusCode()).isEqualTo(400);
            assertThat(invalid.body()).contains("\"errors\"");

            String boundary = "----hermitlocal";
            byte[] other = LocalConchBehaviorTest.ping("local_two", "1.0.0").getBytes(StandardCharsets.UTF_8);
            byte[] multipart = multipart(boundary, "local_two.yaml", other);
            HttpResponse<String> uploaded = post(
                    server, "/console/api/local-conches", "multipart/form-data; boundary=" + boundary, multipart);
            assertThat(uploaded.statusCode()).isEqualTo(200);
            assertThat(uploaded.body()).contains("local_two");

            TestServer.Reply listed = server.console("GET", "/console/api/conches", null, true);
            assertThat(listed.status()).isEqualTo(200);
            assertThat(listed.body()).contains("\"conch\":\"legacy_oa\"").contains("\"source\":\"REEF\"");
            assertThat(listed.body()).contains("\"conch\":\"local_ping\"").contains("\"source\":\"LOCAL\"");

            HttpResponse<byte[]> exported = server.http.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/local-conches/local_ping/export"))
                            .header("X-Hermit-Console", "1")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(exported.statusCode()).isEqualTo(200);
            assertThat(exported.headers().firstValue("Content-Type").orElse("")).startsWith("application/yaml");
            assertThat(exported.headers().firstValue("Content-Disposition").orElse(""))
                    .isEqualTo("attachment; filename=\"local_ping-1.0.0.yaml\"");
            assertThat(exported.body()).isEqualTo(yaml);
            assertThat(exported.body()).isEqualTo(Files.readAllBytes(
                    server.paths.localConches().resolve("local_ping.yaml")));

            TestServer.Reply missing = server.console("DELETE", "/console/api/local-conches/legacy_oa", null, true);
            assertThat(missing.status()).isEqualTo(404);

            server.runtime.admin().createAccount("local_ping", "alice", Actors.CLI);
            CreatedApiKey named = server.runtime.admin().createApiKey(
                    "named", new ApiKeyScope(Set.of("local_ping"), Set.of(), false), Actors.CLI);
            CreatedApiKey narrow = server.runtime.admin().createApiKey(
                    "narrow", new ApiKeyScope(Set.of(server.conch.conch()), Set.of(), false), Actors.CLI);
            TestServer.Reply wide = server.call("GET", "/api/local_ping/ping", server.apiKey.plaintext(), null, null, null);
            TestServer.Reply denied = server.call("GET", "/api/local_ping/ping", narrow.plaintext(), null, null, null);
            TestServer.Reply allowed = server.call("GET", "/api/local_ping/ping", named.plaintext(), null, null, null);
            assertThat(wide.status()).isEqualTo(200);
            assertThat(denied.status()).isEqualTo(403);
            assertThat(denied.json().path("error").path("code").asText()).isEqualTo("FORBIDDEN");
            assertThat(allowed.status()).isEqualTo(200);

            TestServer.Reply calls = server.console("GET", "/console/api/calls?conch=local_ping", null, true);
            assertThat(calls.body()).contains("\"source\":\"LOCAL\"");

            TestServer.Reply removed = server.console("DELETE", "/console/api/local-conches/local_two", null, true);
            assertThat(removed.status()).isEqualTo(200);
            assertThat(removed.body()).contains("\"deleted\":true");
            assertThat(server.runtime.registry().find("local_two")).isEmpty();
        }
    }

    /** 停用的包要明说已停用：外部调用、MCP 工具和测试登录都不能和「不存在」混在一起。 */
    @Test
    void ruleDisabledPackageSaysDisabledNotMissing() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp, PASSWORD, config)) {
            Path file = server.paths.localConches().resolve("blocked_pkg.yaml");
            Files.createDirectories(file.getParent());
            Files.writeString(file, """
                    conch: blocked_pkg
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.0.0
                    base_url: http://127.0.0.1:9/
                    title: 停用探针
                    description: 能力引用了登录步骤的变量，当前校验不让载入。
                    credentials:
                      password: { type: secret, required: true, label: 密码 }
                    auth:
                      steps:
                        - extract:
                            token: { jsonpath: $.token }
                    actions:
                      list_todo:
                        title: 能力
                        description: 说明
                        output:
                          value: { type: string, description: 结果, value: ok }
                        examples:
                          - input: {}
                            output: { value: ok }
                        notes: 注意
                        steps:
                          - request:
                              method: GET
                              path: "/{{token}}"
                    """);
            TestServer.Reply reloaded = server.console("POST", "/console/api/local-conches/reload", "{}", true);
            assertThat(reloaded.status()).as(reloaded.body()).isEqualTo(200);
            assertThat(server.runtime.registry().find("blocked_pkg")).isEmpty();
            assertThat(server.runtime.ruleDisabled("blocked_pkg")).isTrue();
            server.runtime.admin().createAccount("blocked_pkg", "alice", Actors.CLI);

            TestServer.Reply call = server.call("GET", "/api/blocked_pkg/list_todo", server.apiKey.plaintext(), null, null, null);
            assertThat(call.status()).isEqualTo(409);
            assertThat(call.json().path("error").path("code").asText()).isEqualTo("CONCH_DISABLED");
            assertThat(call.json().path("error").path("message").asText()).isEqualTo(Invoker.RULE_DISABLED_CALL);
            assertThat(call.json().path("requestId").asText()).isNotBlank();
            assertThat(call.json().has("traceId")).isFalse();

            TestServer.Reply absent = server.call("GET", "/api/no_such_pkg/list_todo", server.apiKey.plaintext(), null, null, null);
            assertThat(absent.status()).isEqualTo(404);
            assertThat(absent.json().path("error").path("code").asText()).isEqualTo("NOT_FOUND");

            TestServer.Reply login = server.console(
                    "POST", "/console/api/conches/blocked_pkg/accounts/alice/test-login", "{}", true);
            assertThat(login.status()).isEqualTo(409);
            assertThat(login.json().path("error").path("code").asText()).isEqualTo("CONCH_DISABLED");
            assertThat(login.json().path("error").path("message").asText()).isEqualTo(ConsoleApi.TEST_LOGIN_DISABLED_LOCAL);
            assertThat(login.body()).doesNotContain("不存在").doesNotContain("not found");
        }
    }

    @Test
    void overwriteNeedsConfirmAndBrokenPackageStaysListedUntilDelete() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp.resolve("confirm"), PASSWORD, config)) {
            byte[] yaml = LocalConchBehaviorTest.ping("local_ping", "1.0.0").getBytes(StandardCharsets.UTF_8);
            HttpResponse<String> imported = post(
                    server, "/console/api/local-conches", "text/yaml; charset=utf-8", yaml);
            assertThat(imported.statusCode()).isEqualTo(200);
            Path installed = server.paths.localConches().resolve("local_ping.yaml");
            byte[] stored = Files.readAllBytes(installed);

            byte[] next = LocalConchBehaviorTest.ping("local_ping", "1.1.0").getBytes(StandardCharsets.UTF_8);
            HttpResponse<String> denied = post(
                    server, "/console/api/local-conches", "text/yaml", next);
            assertThat(denied.statusCode()).isEqualTo(409);
            assertThat(denied.body()).contains("\"success\":false");
            assertThat(denied.body()).contains("\"code\":\"CONFLICT\"");
            assertThat(denied.body()).contains("将覆盖已有的本地规则包 local_ping。确认后再导入。");
            assertThat(denied.body()).contains("\"conch\":\"local_ping\"");
            assertThat(denied.body()).contains("\"confirm\":true");
            assertThat(Files.readAllBytes(installed)).isEqualTo(stored);
            assertThat(server.runtime.registry().find("local_ping").orElseThrow().version().toString()).isEqualTo("1.0.0");

            HttpResponse<String> badFlag = post(
                    server, "/console/api/local-conches?confirm=yes", "text/yaml", next);
            assertThat(badFlag.statusCode()).isEqualTo(400);
            assertThat(badFlag.body()).contains("confirm 只能是 true 或 false。");
            assertThat(Files.readAllBytes(installed)).isEqualTo(stored);

            HttpResponse<String> confirmed = post(
                    server, "/console/api/local-conches?confirm=true", "text/yaml", next);
            assertThat(confirmed.statusCode()).isEqualTo(200);
            assertThat(confirmed.body()).contains("\"replaced\":true").contains("\"version\":\"1.1.0\"");
            assertThat(server.runtime.registry().find("local_ping").orElseThrow().version().toString()).isEqualTo("1.1.0");

            Files.writeString(installed, ":\n");
            TestServer.Reply reloaded = server.console("POST", "/console/api/local-conches/reload", "", true);
            assertThat(reloaded.status()).isEqualTo(200);
            assertThat(reloaded.body()).contains("\"file\":\"local_ping.yaml\"");
            assertThat(reloaded.body()).contains("\"ok\":false");
            assertThat(reloaded.body()).contains("文件 local_ping.yaml");
            assertThat(reloaded.body()).contains("规则包 local_ping");
            assertThat(reloaded.body()).contains("无法解析");
            assertThat(reloaded.body()).doesNotContain("conch validation failed");
            assertThat(reloaded.body()).doesNotContain("file name does not match conch");

            TestServer.Reply loaded = server.console("GET", "/console/api/conches", null, true);
            assertThat(loaded.status()).isEqualTo(200);
            assertThat(loaded.body()).doesNotContain("\"conch\":\"local_ping\"");
            assertThat(server.runtime.registry().find("local_ping")).isEmpty();

            TestServer.Reply listed = server.console("GET", "/console/api/local-conches", null, true);
            assertThat(listed.status()).isEqualTo(200);
            assertThat(listed.body()).contains("\"conch\":\"local_ping\"");
            assertThat(listed.body()).contains("\"file\":\"local_ping.yaml\"");
            assertThat(listed.body()).contains("\"version\":null");
            assertThat(listed.body()).contains("\"loaded\":false");
            assertThat(listed.body()).contains("\"broken\":true");
            assertThat(listed.body()).contains("文件 local_ping.yaml");
            assertThat(listed.body()).contains("规则包 local_ping");
            assertThat(listed.body()).contains("无法解析");

            TestServer.Reply exported = server.console("GET", "/console/api/local-conches/local_ping/export", null, true);
            assertThat(exported.status()).isEqualTo(404);

            TestServer.Reply removed = server.console("DELETE", "/console/api/local-conches/local_ping", null, true);
            assertThat(removed.status()).isEqualTo(200);
            assertThat(removed.body()).contains("\"conch\":\"local_ping\"").contains("\"deleted\":true");
            assertThat(installed).doesNotExist();
            TestServer.Reply afterDelete = server.console("GET", "/console/api/local-conches", null, true);
            assertThat(afterDelete.body()).doesNotContain("\"conch\":\"local_ping\"");

            HttpResponse<String> restored = post(
                    server, "/console/api/local-conches", "text/yaml", yaml);
            assertThat(restored.statusCode()).isEqualTo(200);
            assertThat(restored.body()).contains("\"replaced\":false").contains("\"version\":\"1.0.0\"");
            server.runtime.admin().createAccount("local_ping", "alice", Actors.CLI);
            CreatedApiKey named = server.runtime.admin().createApiKey(
                    "named", new ApiKeyScope(Set.of("local_ping"), Set.of(), false), Actors.CLI);
            TestServer.Reply allowed = server.call("GET", "/api/local_ping/ping", named.plaintext(), null, null, null);
            assertThat(allowed.status()).isEqualTo(200);

            TestServer.Reply missing = server.console("DELETE", "/console/api/local-conches/missing_ping", null, true);
            assertThat(missing.status()).isEqualTo(404);
        }
    }

    @Test
    void detailFlagsMatchTheListForSubscribedPendingAndLocalReady() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp.resolve("detail-flags"), PASSWORD, config)) {
            server.runtime.admin().createAccount("legacy_oa", "alice", Actors.CLI);
            try (Connection connection = server.runtime.dataSource().getConnection();
                 PreparedStatement statement = connection.prepareStatement(
                         "INSERT INTO subscriptions (conch, subscribed_at, actor) VALUES (?, CURRENT_TIMESTAMP, ?)")) {
                statement.setString(1, "legacy_oa");
                statement.setString(2, "test");
                statement.executeUpdate();
            }
            HttpResponse<String> imported = post(
                    server,
                    "/console/api/local-conches",
                    "text/yaml; charset=utf-8",
                    LocalConchBehaviorTest.ping("local_ping", "1.0.0").getBytes(StandardCharsets.UTF_8));
            assertThat(imported.statusCode()).as(imported.body()).isEqualTo(200);
            server.runtime.admin().createAccount("local_ping", "ada", Actors.CLI);

            TestServer.Reply listed = server.console("GET", "/console/api/conches", null, true);
            assertThat(listed.status()).isEqualTo(200);
            JsonNode rows = listed.json().path("data").path("conches");
            assertFlagsMatch(server, rows, "legacy_oa", true, true);
            assertFlagsMatch(server, rows, "local_ping", false, false);

            TestServer.Reply accounts = server.console("GET", "/console/api/conches/legacy_oa/accounts", null, true);
            JsonNode alice = null;
            for (JsonNode row : accounts.json().path("data").path("accounts")) {
                if ("alice".equals(row.path("name").asText())) {
                    alice = row;
                }
            }
            assertThat(alice).isNotNull();
            assertThat(alice.path("needsConfiguration").asBoolean()).isTrue();
            assertThat(alice.path("missingFields").size()).isPositive();
            assertThat(alice.path("loginPaused").asBoolean()).isFalse();
        }
    }

    @Test
    void importFailureIncludesALineWhenTheFieldExistsAndDoesNotStore() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp.resolve("lines"), PASSWORD, config)) {
            ObjectMapper mapper = new ObjectMapper();
            String marker = "zz_body_marker_should_not_leak";
            String missing = LocalConchBehaviorTest.ping("local_ping", "1.0.0")
                    .replace("min_crab_version: 1.0.0\n", "")
                    .replace("title: 本地探测", "title: " + marker);
            HttpResponse<String> rejected = post(
                    server, "/console/api/local-conches", "text/yaml", missing.getBytes(StandardCharsets.UTF_8));
            assertThat(rejected.statusCode()).isEqualTo(400);
            JsonNode issue = mapper.readTree(rejected.body()).path("data").path("errors").get(0);
            assertThat(issue.path("code").asText()).isEqualTo("PARSE");
            assertThat(issue.path("path").asText()).isEqualTo("min_crab_version");
            assertThat(issue.path("message").asText()).isEqualTo("min_crab_version: 缺少 min_crab_version");
            assertThat(issue.has("line")).isFalse();
            assertThat(rejected.body()).doesNotContain(marker).doesNotContain("com.fasterxml");
            assertThat(server.paths.localConches().resolve("local_ping.yaml")).doesNotExist();
            assertThat(server.runtime.registry().find("local_ping")).isEmpty();

            String driver = LocalConchBehaviorTest.ping("bad_driver", "1.0.0")
                    .replace("driver: http", "driver: shell")
                    .replace("title: 本地探测", "title: " + marker);
            HttpResponse<String> badDriver = post(
                    server, "/console/api/local-conches", "text/yaml", driver.getBytes(StandardCharsets.UTF_8));
            assertThat(badDriver.statusCode()).isEqualTo(400);
            JsonNode driverIssue = null;
            for (JsonNode row : mapper.readTree(badDriver.body()).path("data").path("errors")) {
                if ("DRIVER".equals(row.path("code").asText())) {
                    driverIssue = row;
                }
            }
            assertThat(driverIssue).isNotNull();
            assertThat(driverIssue.path("path").asText()).isEqualTo("driver");
            assertThat(driverIssue.path("message").asText()).isEqualTo("driver 只允许 http、mcp 或 auth");
            assertThat(driverIssue.path("line").asInt()).isEqualTo(sourceLine(driver, "driver:"));
            assertThat(badDriver.body()).doesNotContain(marker).doesNotContain("shell").doesNotContain("com.fasterxml");
            assertThat(server.paths.localConches().resolve("bad_driver.yaml")).doesNotExist();
        }
    }

    private static int sourceLine(String text, String token) {
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains(token)) {
                return i + 1;
            }
        }
        throw new AssertionError(token);
    }

    @Test
    void zeroAccountsNeedConfigurationUntilAnAccountExists() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp.resolve("no-account"), PASSWORD, config)) {
            TestServer.Reply listed = server.console("GET", "/console/api/conches", null, true);
            assertThat(listed.status()).isEqualTo(200);
            JsonNode rows = listed.json().path("data").path("conches");
            assertFlagsMatch(server, rows, "legacy_oa", false, true);
            assertThat(summary(rows, "legacy_oa").path("accountCount").asInt()).isZero();
            assertThat(accounts(server, "legacy_oa")).isEmpty();
            TestServer.Reply blocked = server.call(
                    "GET", "/api/legacy_oa/list_todo?page=1", server.apiKey.plaintext(), null, null, null);
            assertThat(blocked.status()).isEqualTo(409);
            assertThat(blocked.json().path("error").path("code").asText()).isEqualTo("NOT_CONFIGURED");
            assertThat(blocked.json().path("error").path("message").asText()).isEqualTo("还没有账号。请到控制台为这个规则包新建账号并填写凭证。");

            HttpResponse<String> optional = post(
                    server, "/console/api/local-conches", "text/yaml; charset=utf-8", optionalNote());
            assertThat(optional.statusCode()).as(optional.body()).isEqualTo(200);
            HttpResponse<String> bare = post(
                    server,
                    "/console/api/local-conches",
                    "text/yaml; charset=utf-8",
                    LocalConchBehaviorTest.ping("bare_ping", "1.0.0").getBytes(StandardCharsets.UTF_8));
            assertThat(bare.statusCode()).as(bare.body()).isEqualTo(200);

            CreatedApiKey key = server.runtime.admin().createApiKey(
                    "local", new ApiKeyScope(Set.of("optional_note", "bare_ping"), Set.of(), false), Actors.CLI);
            listed = server.console("GET", "/console/api/conches", null, true);
            rows = listed.json().path("data").path("conches");
            assertFlagsMatch(server, rows, "optional_note", false, true);
            assertFlagsMatch(server, rows, "bare_ping", false, true);
            assertThat(summary(rows, "optional_note").path("accountCount").asInt()).isZero();
            assertThat(summary(rows, "bare_ping").path("accountCount").asInt()).isZero();
            assertThat(accounts(server, "optional_note")).isEmpty();
            assertThat(accounts(server, "bare_ping")).isEmpty();

            TestServer.Reply optionalCall = server.call(
                    "GET", "/api/optional_note/ping", key.plaintext(), null, null, null);
            assertThat(optionalCall.status()).isEqualTo(409);
            assertThat(optionalCall.json().path("error").path("code").asText()).isEqualTo("NOT_CONFIGURED");
            assertThat(optionalCall.json().path("error").path("message").asText()).isEqualTo("还没有账号。请到控制台为这个规则包新建账号并填写凭证。");
            TestServer.Reply bareCall = server.call(
                    "GET", "/api/bare_ping/ping", key.plaintext(), null, null, null);
            assertThat(bareCall.status()).isEqualTo(409);
            assertThat(bareCall.json().path("error").path("message").asText()).isEqualTo("还没有账号。请到控制台为这个规则包新建账号并填写凭证。");

            server.runtime.admin().createAccount("optional_note", "ada", Actors.CLI);
            server.runtime.admin().createAccount("bare_ping", "ada", Actors.CLI);
            listed = server.console("GET", "/console/api/conches", null, true);
            rows = listed.json().path("data").path("conches");
            assertFlagsMatch(server, rows, "optional_note", false, false);
            assertFlagsMatch(server, rows, "bare_ping", false, false);
            assertThat(summary(rows, "optional_note").path("accountCount").asInt()).isEqualTo(1);
            JsonNode ada = account(accounts(server, "optional_note"), "ada");
            assertThat(ada.path("needsConfiguration").asBoolean()).isFalse();
            assertThat(ada.path("missingFields")).isEmpty();
            assertThat(ada.path("credentialsUnreadable").asBoolean()).isFalse();
            JsonNode bareAccount = account(accounts(server, "bare_ping"), "ada");
            assertThat(bareAccount.path("needsConfiguration").asBoolean()).isFalse();
            assertThat(bareAccount.path("missingFields")).isEmpty();

            TestServer.Reply ready = server.call(
                    "GET", "/api/optional_note/ping", key.plaintext(), null, null, null);
            assertThat(ready.status()).as(ready.body()).isEqualTo(200);
            TestServer.Reply bareReady = server.call(
                    "GET", "/api/bare_ping/ping", key.plaintext(), null, null, null);
            assertThat(bareReady.status()).as(bareReady.body()).isEqualTo(200);
        }
    }

    private static byte[] optionalNote() {
        return LocalConchBehaviorTest.ping("optional_note", "1.0.0")
                .replace(
                        "credentials: {}",
                        """
                        credentials:
                          note:
                            type: text
                            label: 备注
                            required: false
                        """)
                .getBytes(StandardCharsets.UTF_8);
    }

    private static JsonNode summary(JsonNode rows, String name) {
        for (JsonNode row : rows) {
            if (name.equals(row.path("conch").asText())) {
                return row;
            }
        }
        throw new AssertionError("missing " + name);
    }

    private static JsonNode accounts(TestServer server, String conch) throws Exception {
        TestServer.Reply listed = server.console("GET", "/console/api/conches/" + conch + "/accounts", null, true);
        assertThat(listed.status()).as(listed.body()).isEqualTo(200);
        return listed.json().path("data").path("accounts");
    }

    private static JsonNode account(JsonNode rows, String name) {
        for (JsonNode row : rows) {
            if (name.equals(row.path("name").asText())) {
                return row;
            }
        }
        throw new AssertionError("missing account " + name);
    }

    private static void assertFlagsMatch(
            TestServer server, JsonNode rows, String name, boolean subscribed, boolean needsConfiguration) throws Exception {
        JsonNode summary = null;
        for (JsonNode row : rows) {
            if (name.equals(row.path("conch").asText())) {
                summary = row;
            }
        }
        assertThat(summary).as(name).isNotNull();
        assertThat(summary.path("subscribed").isBoolean()).isTrue();
        assertThat(summary.path("needsConfiguration").isBoolean()).isTrue();
        assertThat(summary.path("subscribed").asBoolean()).isEqualTo(subscribed);
        assertThat(summary.path("needsConfiguration").asBoolean()).isEqualTo(needsConfiguration);

        TestServer.Reply detail = server.console("GET", "/console/api/conches/" + name, null, true);
        assertThat(detail.status()).as(detail.body()).isEqualTo(200);
        JsonNode body = detail.json().path("data");
        assertThat(body.path("subscribed").isBoolean()).isTrue();
        assertThat(body.path("needsConfiguration").isBoolean()).isTrue();
        assertThat(body.path("subscribed").asBoolean()).isEqualTo(summary.path("subscribed").asBoolean());
        assertThat(body.path("needsConfiguration").asBoolean()).isEqualTo(summary.path("needsConfiguration").asBoolean());
    }

    @Test
    void pendingConfirmRejectAndHistoryRestore() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp.resolve("pending"), PASSWORD, config)) {
            byte[] original = LocalConchBehaviorTest.ping("local_ping", "1.0.0").getBytes(StandardCharsets.UTF_8);
            assertThat(post(server, "/console/api/local-conches", "text/yaml", original).statusCode()).isEqualTo(200);
            Path installed = server.paths.localConches().resolve("local_ping.yaml");
            byte[] widened = LocalConchBehaviorTest.ping("local_ping", "1.1.0")
                    .replace("base_url: http://127.0.0.1:9/", "base_url: http://127.0.0.1:10/")
                    .getBytes(StandardCharsets.UTF_8);
            server.runtime.localConches().stagePending(widened, Actors.MCP, "agent-key").orElseThrow();

            TestServer.Reply listed = server.console("GET", "/console/api/local-conches/pending", null, true);
            assertThat(listed.status()).isEqualTo(200);
            assertThat(listed.body()).contains("\"conch\":\"local_ping\"")
                    .contains("\"fromVersion\":\"1.0.0\"")
                    .contains("\"toVersion\":\"1.1.0\"")
                    .contains("\"keyName\":\"agent-key\"")
                    .contains("\"addedDestinations\":[\"http://127.0.0.1:10\"]")
                    .contains("\"expiresAt\"");
            String sha = listed.json().path("data").path("pending").get(0).path("sha256").asText();

            TestServer.Reply badSha = server.console(
                    "POST", "/console/api/local-conches/local_ping/pending/confirm", "{\"sha256\":\"nope\"}", true);
            assertThat(badSha.status()).isEqualTo(400);
            assertThat(badSha.body()).contains("sha256 无效。");
            assertThat(Files.readAllBytes(installed)).isEqualTo(original);

            TestServer.Reply confirmed = server.console(
                    "POST", "/console/api/local-conches/local_ping/pending/confirm",
                    "{\"sha256\":\"" + sha + "\"}", true);
            assertThat(confirmed.status()).as(confirmed.body()).isEqualTo(200);
            assertThat(confirmed.body()).contains("\"version\":\"1.1.0\"").contains("\"replaced\":true");
            assertThat(Files.readString(installed)).contains("127.0.0.1:10");
            assertThat(server.console("GET", "/console/api/local-conches/pending", null, true).body())
                    .contains("\"pending\":[]");

            TestServer.Reply history = server.console("GET", "/console/api/local-conches/local_ping/history", null, true);
            assertThat(history.status()).isEqualTo(200);
            String id = history.json().path("data").path("history").get(0).path("id").asText();
            assertThat(history.json().path("data").path("history").get(0).path("version").asText()).isEqualTo("1.0.0");
            assertThat(id).contains(".").doesNotContain(".yaml");

            byte[] again = LocalConchBehaviorTest.ping("local_ping", "1.2.0")
                    .replace("base_url: http://127.0.0.1:9/", "base_url: http://127.0.0.1:12/")
                    .getBytes(StandardCharsets.UTF_8);
            server.runtime.localConches().stagePending(again, Actors.MCP, "agent-key").orElseThrow();
            Files.write(installed, original);
            TestServer.Reply stale = server.console(
                    "POST", "/console/api/local-conches/local_ping/pending/confirm",
                    "{\"sha256\":\"" + server.runtime.localConches().pending().get(0).sha256() + "\"}", true);
            assertThat(stale.status()).isEqualTo(409);
            assertThat(stale.body()).contains("规则包在等待确认期间被改过，请让 agent 重新保存。");
            assertThat(server.runtime.localConches().pending()).isEmpty();
            assertThat(Files.readAllBytes(installed)).isEqualTo(original);

            server.runtime.localConches().stagePending(again, Actors.MCP, "agent-key");
            TestServer.Reply rejected = server.console(
                    "DELETE", "/console/api/local-conches/local_ping/pending", null, true);
            assertThat(rejected.status()).isEqualTo(200);
            assertThat(rejected.body()).contains("\"rejected\":true");
            TestServer.Reply gone = server.console(
                    "DELETE", "/console/api/local-conches/local_ping/pending", null, true);
            assertThat(gone.status()).isEqualTo(404);
            assertThat(gone.body()).contains("没有待确认的覆盖。");

            TestServer.Reply restored = server.console(
                    "POST", "/console/api/local-conches/local_ping/history/" + id + "/restore", "{}", true);
            assertThat(restored.status()).as(restored.body()).isEqualTo(200);
            assertThat(restored.body()).contains("\"version\":\"1.0.0\"");
            assertThat(Files.readString(installed)).contains("version: 1.0.0").doesNotContain("127.0.0.1:12");

            TestServer.Reply missing = server.console(
                    "POST", "/console/api/local-conches/local_ping/history/missing/restore", "{}", true);
            assertThat(missing.status()).isEqualTo(404);
            assertThat(missing.body()).contains("没有这份历史。");
        }
    }

    @Test
    void consoleRememberIsPerConchAndApiKeysCannotGrantOrRevoke() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp.resolve("grant"), PASSWORD, config)) {
            server.runtime.debug().setEnabled(true, Actors.CONSOLE);
            byte[] original = LocalConchBehaviorTest.ping("local_ping", "1.0.0").getBytes(StandardCharsets.UTF_8);
            assertThat(post(server, "/console/api/local-conches", "text/yaml", original).statusCode()).isEqualTo(200);
            assertThat(post(
                    server,
                    "/console/api/local-conches",
                    "text/yaml",
                    LocalConchBehaviorTest.ping("local_two", "1.0.0").getBytes(StandardCharsets.UTF_8)).statusCode())
                    .isEqualTo(200);
            Path installed = server.paths.localConches().resolve("local_ping.yaml");
            byte[] widened = LocalConchBehaviorTest.ping("local_ping", "1.1.0")
                    .replace("base_url: http://127.0.0.1:9/", "base_url: http://127.0.0.1:10/")
                    .getBytes(StandardCharsets.UTF_8);
            server.runtime.localConches().stagePending(widened, Actors.MCP, "agent-key").orElseThrow();
            String sha = server.runtime.localConches().pending().get(0).sha256();
            String confirm = "/console/api/local-conches/local_ping/pending/confirm";

            TestServer.Reply badType = send(server, "POST", confirm, "{\"sha256\":\"" + sha + "\",\"remember\":\"yes\"}", true);
            assertThat(badType.status()).isEqualTo(400);
            assertThat(badType.body()).contains("remember 只能是 true 或 false。");
            assertThat(server.runtime.localConches().grants()).isEmpty();

            String remember = "{\"sha256\":\"" + sha + "\",\"remember\":true}";
            TestServer.Reply bearer = send(server, "POST", confirm, remember, true, "Authorization", "Bearer " + server.apiKey.plaintext());
            assertThat(bearer.status()).isEqualTo(403);
            assertThat(bearer.body()).contains(dev.hermit.crab.sync.LocalConches.GRANT_API_KEY);
            TestServer.Reply headerKey = send(server, "POST", confirm, remember, true, "X-Hermit-Key", server.apiKey.plaintext());
            assertThat(headerKey.status()).isEqualTo(403);
            assertThat(headerKey.body()).contains(dev.hermit.crab.sync.LocalConches.GRANT_API_KEY);
            TestServer.Reply keyOnly = server.call("POST", confirm, server.apiKey.plaintext(), null, null, remember);
            assertThat(keyOnly.status()).isEqualTo(403);
            assertThat(keyOnly.body()).contains("控制台只接受本机访问。");
            assertThat(Files.readAllBytes(installed)).isEqualTo(original);
            assertThat(server.runtime.localConches().pending()).hasSize(1);
            assertThat(server.runtime.localConches().grants()).isEmpty();

            TestServer.Reply confirmed = send(server, "POST", confirm, remember, true);
            assertThat(confirmed.status()).as(confirmed.body()).isEqualTo(200);
            TestServer.Reply listed = send(server, "GET", "/console/api/local-conches/grants", null, true);
            assertThat(listed.status()).isEqualTo(200);
            assertThat(listed.json().path("data").path("grants")).hasSize(1);
            assertThat(listed.json().path("data").path("grants").get(0).path("conch").asText()).isEqualTo("local_ping");
            assertThat(listed.json().path("data").path("grants").get(0).path("since").asText()).isNotBlank();
            assertThat(Files.readAllBytes(installed)).isEqualTo(widened);

            byte[] other = LocalConchBehaviorTest.ping("local_two", "1.2.0")
                    .replace("base_url: http://127.0.0.1:9/", "base_url: http://127.0.0.1:12/")
                    .getBytes(StandardCharsets.UTF_8);
            server.runtime.localConches().stagePending(other, Actors.MCP, "agent-key").orElseThrow();
            String otherSha = server.runtime.localConches().pending().get(0).sha256();
            TestServer.Reply plain = send(
                    server,
                    "POST",
                    "/console/api/local-conches/local_two/pending/confirm",
                    "{\"sha256\":\"" + otherSha + "\"}",
                    true);
            assertThat(plain.status()).as(plain.body()).isEqualTo(200);
            assertThat(listedGrants(server)).containsExactly("local_ping");

            byte[] next = LocalConchBehaviorTest.ping("local_ping", "1.3.0")
                    .replace("base_url: http://127.0.0.1:9/", "base_url: http://127.0.0.1:13/")
                    .getBytes(StandardCharsets.UTF_8);
            assertThat(server.runtime.localConches().applyIfGranted(next, Actors.MCP, "agent-key")).isPresent();
            assertThat(Files.readAllBytes(installed)).isEqualTo(next);
            byte[] otherNext = LocalConchBehaviorTest.ping("local_two", "1.4.0")
                    .replace("base_url: http://127.0.0.1:9/", "base_url: http://127.0.0.1:14/")
                    .getBytes(StandardCharsets.UTF_8);
            assertThat(server.runtime.localConches().applyIfGranted(otherNext, Actors.MCP, "agent-key")).isEmpty();
            assertThat(Files.readAllBytes(server.paths.localConches().resolve("local_two.yaml"))).isEqualTo(other);

            String revoke = "/console/api/local-conches/grants/local_ping";
            TestServer.Reply revokeBearer = send(server, "DELETE", revoke, null, true, "Authorization", "Bearer " + server.apiKey.plaintext());
            assertThat(revokeBearer.status()).isEqualTo(403);
            assertThat(revokeBearer.body()).contains(dev.hermit.crab.sync.LocalConches.GRANT_API_KEY);
            TestServer.Reply revokeHeader = send(server, "DELETE", revoke, null, true, "X-Hermit-Key", "not-a-real-key");
            assertThat(revokeHeader.status()).isEqualTo(403);
            assertThat(revokeHeader.body()).contains(dev.hermit.crab.sync.LocalConches.GRANT_API_KEY);
            TestServer.Reply revokeKeyOnly = server.call("DELETE", revoke, server.apiKey.plaintext(), null, null, null);
            assertThat(revokeKeyOnly.status()).isEqualTo(403);
            assertThat(revokeKeyOnly.body()).contains("控制台只接受本机访问。");
            assertThat(listedGrants(server)).containsExactly("local_ping");

            TestServer.Reply revoked = send(server, "DELETE", revoke, null, true);
            assertThat(revoked.status()).isEqualTo(200);
            assertThat(revoked.body()).contains("\"revoked\":true");
            TestServer.Reply missing = send(server, "DELETE", revoke, null, true);
            assertThat(missing.status()).isEqualTo(404);
            assertThat(missing.body()).contains("没有这项自动确认。");
            assertThat(listedGrants(server)).isEmpty();

            server.runtime.localConches().stagePending(widened, Actors.MCP, "agent-key");
            String again = server.runtime.localConches().pending().get(0).sha256();
            assertThat(send(server, "POST", confirm, "{\"sha256\":\"" + again + "\",\"remember\":true}", true).status()).isEqualTo(200);
            assertThat(listedGrants(server)).containsExactly("local_ping");
            server.runtime.debug().setEnabled(false, Actors.CONSOLE);
            assertThat(listedGrants(server)).isEmpty();
            server.runtime.debug().setEnabled(true, Actors.CONSOLE);
            assertThat(listedGrants(server)).isEmpty();
        }
    }

    private static java.util.List<String> listedGrants(TestServer server) throws Exception {
        TestServer.Reply listed = send(server, "GET", "/console/api/local-conches/grants", null, true);
        assertThat(listed.status()).isEqualTo(200);
        java.util.ArrayList<String> names = new java.util.ArrayList<>();
        for (JsonNode row : listed.json().path("data").path("grants")) {
            names.add(row.path("conch").asText());
        }
        return names;
    }

    private static TestServer.Reply send(
            TestServer server,
            String method,
            String path,
            String body,
            boolean console,
            String... headers
    ) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(server.base() + path))
                .timeout(java.time.Duration.ofSeconds(20));
        if (console) {
            builder.header("X-Hermit-Console", "1");
        }
        for (int i = 0; i + 1 < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        if ("GET".equals(method)) {
            builder.GET();
        } else if ("DELETE".equals(method)) {
            builder.DELETE();
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        }
        HttpResponse<String> response = server.http.send(
                builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new TestServer.Reply(response.statusCode(), response.body(), response.headers().map());
    }

    @Test
    void importLocalRejectsBodiesOverRequestBodyCap() throws Exception {
        try (TestServer server = TestServer.open(temp.resolve("cap"), PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            byte[] oversizedYaml = new byte[RequestBodies.MAX_BYTES + 1];
            java.util.Arrays.fill(oversizedYaml, (byte) 'a');

            HttpResponse<String> rawTooLarge = post(
                    server, "/console/api/local-conches", "text/yaml; charset=utf-8", oversizedYaml);
            assertThat(rawTooLarge.statusCode()).isEqualTo(400);
            assertThat(ApiJson.tree(rawTooLarge.body()).path("error").path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(ApiJson.tree(rawTooLarge.body()).path("error").path("message").asText()).contains("请求体太大");

            byte[] multipartTooLarge = multipart("CapBoundary123", "big.yaml", oversizedYaml);
            HttpResponse<String> partTooLarge = post(
                    server, "/console/api/local-conches", "multipart/form-data; boundary=CapBoundary123", multipartTooLarge);
            assertThat(partTooLarge.statusCode()).isEqualTo(400);
            assertThat(ApiJson.tree(partTooLarge.body()).path("error").path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(ApiJson.tree(partTooLarge.body()).path("error").path("message").asText()).contains("请求体太大");

            // 恰好 1,000,000 字节仍允许进入解析/校验流程，不报请求体太大。
            byte[] exactCap = new byte[RequestBodies.MAX_BYTES];
            java.util.Arrays.fill(exactCap, (byte) ' ');
            HttpResponse<String> atLimit = post(
                    server, "/console/api/local-conches", "text/yaml; charset=utf-8", exactCap);
            assertThat(atLimit.statusCode()).isEqualTo(400);
            assertThat(ApiJson.tree(atLimit.body()).path("error").path("message").asText()).doesNotContain("请求体太大");
        }
    }

    @Test
    void consoleTrashLifecycleConflictAndApiKeyRejection() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp.resolve("trash-http"), PASSWORD, config)) {
            byte[] v1 = LocalConchBehaviorTest.ping("trash_http", "1.0.0").getBytes(StandardCharsets.UTF_8);
            byte[] v2 = LocalConchBehaviorTest.ping("trash_http", "2.0.0").getBytes(StandardCharsets.UTF_8);
            assertThat(post(server, "/console/api/local-conches", "text/yaml; charset=utf-8", v1).statusCode())
                    .isEqualTo(200);

            // 删除进入回收站，返回 trashId 与 expiresAt
            TestServer.Reply deleted = server.console("DELETE", "/console/api/local-conches/trash_http", null, true);
            assertThat(deleted.status()).isEqualTo(200);
            JsonNode delData = ApiJson.tree(deleted.body()).path("data");
            assertThat(delData.path("deleted").asBoolean()).isTrue();
            String trashId = delData.path("trashId").asText();
            assertThat(trashId).isNotBlank();
            assertThat(delData.path("expiresAt").asText()).isNotBlank();

            // API Key 访问全部回收站接口一律返回 403
            CreatedApiKey key = server.runtime.admin().createApiKey(
                    "caller", new ApiKeyScope(Set.of(), Set.of(), true, true), Actors.CLI);
            HttpResponse<String> keyList = server.http.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/local-conches/trash"))
                            .header("X-Hermit-Console", "1")
                            .header("Authorization", "Bearer " + key.plaintext())
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(keyList.statusCode()).isEqualTo(403);
            HttpResponse<String> keyRestore = server.http.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/local-conches/trash/" + trashId + "/restore"))
                            .header("X-Hermit-Console", "1")
                            .header("X-Hermit-Key", key.plaintext())
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(keyRestore.statusCode()).isEqualTo(403);

            // 导出回收站 YAML 与原文一致
            HttpResponse<byte[]> exported = server.http.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/local-conches/trash/" + trashId + "/export"))
                            .header("X-Hermit-Console", "1")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(exported.statusCode()).isEqualTo(200);
            assertThat(exported.body()).isEqualTo(v1);

            // 导入同名 v2.0.0 制造冲突 -> GET /trash 标出冲突，POST /restore 未确认返回 409 带 baseSha
            assertThat(post(server, "/console/api/local-conches", "text/yaml; charset=utf-8", v2).statusCode())
                    .isEqualTo(200);
            TestServer.Reply listed = server.console("GET", "/console/api/local-conches/trash", null, true);
            assertThat(listed.status()).isEqualTo(200);
            JsonNode listData = ApiJson.tree(listed.body()).path("data");
            assertThat(listData.path("retentionDays").asInt()).isEqualTo(3);
            assertThat(listData.path("items").get(0).path("localConflict").asBoolean()).isTrue();
            assertThat(listData.path("items").get(0).path("currentLocalVersion").asText()).isEqualTo("2.0.0");

            TestServer.Reply conflict = server.console(
                    "POST", "/console/api/local-conches/trash/" + trashId + "/restore", "{}", true);
            assertThat(conflict.status()).isEqualTo(409);
            JsonNode conflictData = ApiJson.tree(conflict.body()).path("data");
            assertThat(conflictData.path("confirm").asBoolean()).isTrue();
            assertThat(conflictData.path("currentVersion").asText()).isEqualTo("2.0.0");
            assertThat(conflictData.path("restoreVersion").asText()).isEqualTo("1.0.0");
            String baseSha = conflictData.path("baseSha").asText();
            assertThat(baseSha).matches("[0-9a-f]{64}");

            // 确认恢复（带 expectedBaseSha）成功：v1.0.0 恢复，原本地 v2.0.0 自动移入回收站
            TestServer.Reply restored = server.console(
                    "POST",
                    "/console/api/local-conches/trash/" + trashId + "/restore",
                    "{\"confirm\":true,\"expectedBaseSha\":\"" + baseSha + "\"}",
                    true);
            assertThat(restored.status()).isEqualTo(200);
            JsonNode restoredData = ApiJson.tree(restored.body()).path("data");
            assertThat(restoredData.path("replaced").asBoolean()).isTrue();
            assertThat(restoredData.path("version").asText()).isEqualTo("1.0.0");
            assertThat(restoredData.path("previousVersion").asText()).isEqualTo("2.0.0");
            String replacedTrashId = restoredData.path("replacedTrashId").asText();
            assertThat(replacedTrashId).isNotBlank();
            assertThat(restoredData.path("replacedExpiresAt").asText()).isNotBlank();

            TestServer.Reply afterSwap = server.console("GET", "/console/api/local-conches/trash", null, true);
            assertThat(afterSwap.status()).isEqualTo(200);
            JsonNode swappedItems = ApiJson.tree(afterSwap.body()).path("data").path("items");
            assertThat(swappedItems).hasSize(1);
            assertThat(swappedItems.get(0).path("id").asText()).isEqualTo(replacedTrashId);
            assertThat(swappedItems.get(0).path("version").asText()).isEqualTo("2.0.0");

            // 再次删除 v1.0.0 后，测试单条彻底删除（删 v1）与一键清空（清掉剩下的 v2）
            TestServer.Reply delAgain = server.console("DELETE", "/console/api/local-conches/trash_http", null, true);
            String trashId2 = ApiJson.tree(delAgain.body()).path("data").path("trashId").asText();
            TestServer.Reply purged = server.console("DELETE", "/console/api/local-conches/trash/" + trashId2, null, true);
            assertThat(purged.status()).isEqualTo(200);
            assertThat(purged.body()).contains("\"purged\":true");

            TestServer.Reply emptied = server.console("DELETE", "/console/api/local-conches/trash", null, true);
            assertThat(emptied.status()).isEqualTo(200);
            assertThat(emptied.body()).contains("\"purgedCount\":1");
        }
    }

    private static HttpResponse<String> post(TestServer server, String path, String type, byte[] body) throws Exception {
        return server.http.send(
                HttpRequest.newBuilder(URI.create(server.base() + path))
                        .header("X-Hermit-Console", "1")
                        .header("Content-Type", type)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static byte[] multipart(String boundary, String filename, byte[] yaml) {
        String head = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n";
        String tail = "\r\n--" + boundary + "--\r\n";
        byte[] prefix = head.getBytes(StandardCharsets.UTF_8);
        byte[] suffix = tail.getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[prefix.length + yaml.length + suffix.length];
        System.arraycopy(prefix, 0, body, 0, prefix.length);
        System.arraycopy(yaml, 0, body, prefix.length, yaml.length);
        System.arraycopy(suffix, 0, body, prefix.length + yaml.length, suffix.length);
        return body;
    }
}
