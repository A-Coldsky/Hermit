package dev.hermit.crab.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.PublicKey;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.pkg.Ed25519Keys;
import dev.hermit.crab.cli.CrabCommand;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CrabDatabase;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.CreatedApiKey;
import dev.hermit.crab.testing.FakeReef;

class ReefBootstrapTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOKEN = "hat_office_pc_token_0123456789";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @TempDir
    Path temp;

    @Test
    void rejectsInvalidJsonUnknownFieldsUnauthorizedAndUnreachableReef() throws Exception {
        try (FakeReef reef = new FakeReef(); CrabServer server = server(CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            Reply invalid = post(server, "{", 400);
            assertThat(invalid.path("error").path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(invalid.path("error").path("message").asText()).isEqualTo("invalid bootstrap");

            Reply unknown = post(server, bootstrap(reef, TOKEN, reef.keys().getPublic()).put("extra", 1).toString(), 400);
            assertThat(unknown.path("error").path("message").asText()).isEqualTo("未知字段：extra。");

            ObjectNode nested = bootstrap(reef, TOKEN, reef.keys().getPublic());
            ((ObjectNode) nested.get("reef")).put("extra", true);
            Reply nestedUnknown = post(server, nested.toString(), 400);
            assertThat(nestedUnknown.path("error").path("message").asText()).isEqualTo("未知字段：reef.extra。");

            reef.expectToken("other-token-value-not-this");
            Reply rejected = post(server, bootstrap(reef, TOKEN, reef.keys().getPublic()).toString(), 400);
            assertThat(rejected.path("error").path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(rejected.path("error").path("message").asText()).isEqualTo("reef rejected the token");
            assertThat(rejected.toString()).doesNotContain(TOKEN);

            reef.disconnect();
            Reply down = post(server, bootstrap(reef, TOKEN, reef.keys().getPublic()).toString(), 502);
            assertThat(down.path("error").path("code").asText()).isEqualTo("UPSTREAM_ERROR");
            String message = down.path("error").path("message").asText();
            assertThat(message).isNotEqualTo("cannot reach reef");
            assertThat(message.startsWith("上游拒绝连接") || message.startsWith("上游连接失败")).isTrue();
            assertThat(Files.exists(temp.resolve("reef-bootstrap.json"))).isFalse();
        }
    }

    @Test
    void probeAcceptsManifestSuccessAndLeavesTheFileUntouchedOnOtherStatuses() throws Exception {
        HttpServer html = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        html.createContext("/agent/conches/manifest", exchange -> {
            byte[] page = "<html><body>not reef</body></html>".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(404, page.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(page);
            }
        });
        html.start();
        try (FakeReef reef = new FakeReef(); CrabServer server = server(CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            reef.expectToken(TOKEN);
            PublicKey key = reef.keys().getPublic();
            String payload = bootstrap(reef, TOKEN, key).toString();
            Path file = temp.resolve("reef-bootstrap.json");

            reef.manifestStatus(403);
            Reply forbidden = post(server, payload, 400);
            assertThat(forbidden.path("error").path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(forbidden.path("error").path("message").asText()).isEqualTo("reef rejected the token");
            assertThat(Files.exists(file)).isFalse();

            reef.manifestStatus(404);
            Reply missing = post(server, payload, 400);
            assertThat(missing.path("error").path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(missing.path("error").path("message").asText())
                    .isEqualTo("reef url did not answer as Reef (HTTP 404)");
            assertThat(Files.exists(file)).isFalse();

            reef.manifestStatus(500);
            Reply broken = post(server, payload, 400);
            assertThat(broken.path("error").path("message").asText())
                    .isEqualTo("reef url did not answer as Reef (HTTP 500)");
            assertThat(Files.exists(file)).isFalse();

            reef.manifestStatus(201);
            Reply created = post(server, payload, 200);
            assertThat(created.path("data").path("source").asText()).isEqualTo("BOOTSTRAP");
            assertThat(Files.isRegularFile(file)).isTrue();

            reef.manifestStatus(304);
            Reply notModified = post(server, payload, 200);
            assertThat(notModified.path("success").asBoolean()).isTrue();
            byte[] kept = Files.readAllBytes(file);

            ObjectNode htmlBootstrap = bootstrap(reef, TOKEN, key);
            ((ObjectNode) htmlBootstrap.get("reef")).put("url", "http://127.0.0.1:" + html.getAddress().getPort());
            Reply htmlPage = post(server, htmlBootstrap.toString(), 400);
            assertThat(htmlPage.path("error").path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(htmlPage.path("error").path("message").asText())
                    .isEqualTo("reef url did not answer as Reef (HTTP 404)");
            assertThat(Files.readAllBytes(file)).isEqualTo(kept);

            reef.redirectManifest();
            Reply redirect = post(server, payload, 400);
            assertThat(redirect.path("error").path("message").asText())
                    .isEqualTo("reef url did not answer as Reef (HTTP 302)");
            assertThat(Files.readAllBytes(file)).isEqualTo(kept);
        } finally {
            html.stop(0);
        }
    }

    @Test
    void appliesBootstrapWithoutRestartAndPreservesLegacyKeyOnSwitch() throws Exception {
        try (FakeReef reef = new FakeReef()) {
            reef.expectToken(TOKEN);
            PublicKey installed = reef.keys().getPublic();
            PublicKey other = Ed25519Keys.generate().getPublic();
            CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
            try (CrabServer server = server(config)) {
                Reply before = send(server, "GET", "/console/api/sync", null);
                assertThat(before.path("error").path("code").asText()).isEqualTo("NOT_CONFIGURED");

                Reply imported = post(server, bootstrap(reef, TOKEN, installed).toString(), 200);
                JsonNode data = imported.path("data");
                assertThat(data.path("configured").asBoolean()).isTrue();
                assertThat(data.path("source").asText()).isEqualTo("BOOTSTRAP");
                assertThat(data.path("url").asText()).isEqualTo(reef.base().toString());
                assertThat(data.path("owner").asText()).isEqualTo("alice");
                assertThat(data.path("tokenName").asText()).isEqualTo("办公室 PC");
                assertThat(data.path("tokenPrefix").asText()).isEqualTo(TOKEN.substring(0, 12));
                assertThat(data.path("publicKeyFingerprint").asText()).hasSize(64);
                assertThat(data.path("importedAt").asText()).isNotBlank();
                assertThat(data.path("profiles")).hasSize(1);
                assertThat(imported.toString()).doesNotContain(TOKEN);
                assertThat(reef.tokenMatched()).isTrue();
                assertThat(reef.paths().stream().filter("/agent/conches/manifest"::equals).count()).isGreaterThanOrEqualTo(2);

                Path file = temp.resolve("reef-bootstrap.json");
                assertThat(Files.getPosixFilePermissions(file)).containsExactlyInAnyOrder(
                        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
                assertThat(Files.readString(file)).contains("\"importedAt\"").doesNotContain("\"extra\"");

                Reply sync = send(server, "GET", "/console/api/sync", null);
                assertThat(sync.path("success").asBoolean()).isTrue();
                assertThat(server.runtime().conchSync()).isNotNull();
                assertThat(server.runtime().conchSync().currentSettings().reefUrl()).isEqualTo(reef.base());

                // 策略 II：换入不同公钥的 Reef 时不再 409 拒绝，而是保留旧公钥在 reef_keys 供旧包离线验签。
                Path current = temp.resolve("conches/legacy_oa/current");
                Files.createDirectories(current.getParent());
                Files.writeString(current, "1.0.0\n");
                Reply switched = post(server, bootstrap(reef, TOKEN, other).toString(), 200);
                assertThat(switched.path("data").path("publicKeyFingerprint").asText())
                        .isEqualTo(ReefBootstrap.fingerprint(other));
                assertThat(server.runtime().isOfficialOffline("legacy_oa")).isTrue();

                Reply same = post(server, bootstrap(reef, TOKEN, installed).toString(), 200);
                assertThat(same.path("data").path("source").asText()).isEqualTo("BOOTSTRAP");
                assertThat(server.runtime().isOfficialOffline("legacy_oa")).isFalse();

                Reply settings = send(server, "GET", "/console/api/reports/settings", null);
                assertThat(settings.path("data").path("enabled").asBoolean()).isTrue();
                assertThat(settings.path("data").path("intervalSeconds").asInt()).isEqualTo(1800);
                Reply disabled = send(server, "PUT", "/console/api/reports/settings",
                        "{\"enabled\":false,\"intervalSeconds\":120}");
                assertThat(disabled.path("data").path("enabled").asBoolean()).isFalse();
                assertThat(disabled.path("data").path("intervalSeconds").asInt()).isEqualTo(120);
                Reply preview = send(server, "GET", "/console/api/reports/preview", null);
                assertThat(preview.path("error").path("code").asText()).isEqualTo("NOT_CONFIGURED");
                assertThat(preview.path("error").path("message").asText()).isEqualTo("上报未开启，或尚未连接 Reef。");
                Reply enabled = send(server, "PUT", "/console/api/reports/settings",
                        "{\"enabled\":true,\"intervalSeconds\":60}");
                assertThat(enabled.path("data").path("enabled").asBoolean()).isTrue();
                assertThat(send(server, "GET", "/console/api/reports/preview", null).path("success").asBoolean()).isTrue();
                Reply extra = send(server, "PUT", "/console/api/reports/settings",
                        "{\"enabled\":true,\"intervalSeconds\":60,\"extra\":1}");
                assertThat(extra.path("error").path("message").asText()).isEqualTo("未知字段：extra。");
                Reply low = send(server, "PUT", "/console/api/reports/settings",
                        "{\"enabled\":true,\"intervalSeconds\":30}");
                assertThat(low.status()).isEqualTo(400);

                redactImportedToken(server.runtime());
                assertAudit(server.runtime());
            }
            try (CrabDatabase database = new CrabDatabase(new CrabPaths(temp));
                 Connection connection = database.dataSource().getConnection();
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT success_count FROM hourly_counts")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isPositive();
            }
        }
    }

    @Test
    void disconnectKeepsOfficialPackagesCallableOfflineAcrossRestartWithoutReporting() throws Exception {
        try (FakeReef reef = new FakeReef()) {
            reef.expectToken(TOKEN);
            reef.publish(simpleConchYaml("alpha_pkg", "1.0.0", "from-a"));
            CrabConfig config = CrabConfig.defaults()
                    .withListen("127.0.0.1", 0)
                    .withReef(reef.base().toString(), TOKEN, Ed25519Keys.writePublicPem(reef.keys().getPublic()));
            String apiKeyPlain;
            try (CrabServer server = server(config)) {
                Reply sub = send(server, "POST", "/console/api/conches/alpha_pkg/subscription", null);
                assertThat(sub.status()).isEqualTo(200);
                assertThat(sub.path("data").path("subscribed").asBoolean()).isTrue();

                server.runtime().admin().createAccount("alpha_pkg", "alice", Actors.CLI);
                apiKeyPlain = server.runtime().admin().createApiKey(
                        "caller", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CLI).plaintext();

                // 断开 Reef 连接
                Reply disconnected = send(server, "POST", "/console/api/reef/disconnect", null);
                assertThat(disconnected.status()).isEqualTo(200);
                assertThat(disconnected.path("data").path("configured").asBoolean()).isFalse();
                assertThat(disconnected.path("data").path("explicitlyDisconnected").asBoolean()).isTrue();
                assertThat(disconnected.path("data").path("hasConfigConnection").asBoolean()).isTrue();
                assertThat(Files.exists(temp.resolve("reef-bootstrap.json"))).isFalse();
                assertThat(send(server, "GET", "/console/api/sync", null).path("error").path("code").asText())
                        .isEqualTo("NOT_CONFIGURED");

                // 离线后正式包仍可调用，但不再写入上报队列
                var principal = server.runtime().apiKeys().authenticate(apiKeyPlain).orElseThrow();
                InvokeOutcome outcome = server.runtime().invoker().invoke(
                        principal, "alpha_pkg", "run", Map.of(), Optional.empty(), Optional.empty(), "trace-offline-1");
                assertThat(outcome.status()).isEqualTo(200);
                assertThat(new String(outcome.body(), StandardCharsets.UTF_8)).contains("from-a");

                Reply conches = send(server, "GET", "/console/api/conches", null);
                assertThat(conches.path("data").path("conches").get(0).path("officialOffline").asBoolean()).isTrue();
                assertThat(conches.path("data").path("conches").get(0).path("reefDisabled").asBoolean()).isFalse();
            }

            // 即使 config.yml 仍配置着 reef.url，重启后仍保持用户主动断开状态，且已装正式包按保存的公钥验签载入并可调用
            try (CrabServer restarted = server(config)) {
                Reply status = send(restarted, "GET", "/console/api/reef", null);
                assertThat(status.path("data").path("configured").asBoolean()).isFalse();
                assertThat(status.path("data").path("explicitlyDisconnected").asBoolean()).isTrue();
                assertThat(restarted.runtime().conchSync()).isNull();

                var principal = restarted.runtime().apiKeys().authenticate(apiKeyPlain).orElseThrow();
                InvokeOutcome outcome = restarted.runtime().invoker().invoke(
                        principal, "alpha_pkg", "run", Map.of(), Optional.empty(), Optional.empty(), "trace-offline-2");
                assertThat(outcome.status()).isEqualTo(200);
                assertThat(new String(outcome.body(), StandardCharsets.UTF_8)).contains("from-a");

                // 验证离线调用未产生上报记录
                try (Connection connection = restarted.runtime().dataSource().getConnection();
                     Statement statement = connection.createStatement();
                     ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM hourly_counts")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isZero();
                }

                // 随时可从配置文件托管项重新连回
                Reply reconnected = send(restarted, "POST", "/console/api/reef/config/activate", null);
                assertThat(reconnected.status()).isEqualTo(200);
                assertThat(reconnected.path("data").path("configured").asBoolean()).isTrue();
                assertThat(reconnected.path("data").path("source").asText()).isEqualTo("CONFIG");
                assertThat(restarted.runtime().isOfficialOffline("alpha_pkg")).isFalse();
            }
        }
    }

    @Test
    void multiReefProfilesIsolateSyncReportingAndPreventCrossReefOverwrite() throws Exception {
        String tokenA = "hat_reef_alpha_secret_0123456789";
        String tokenB = "hat_reef_beta_secret_9876543210";
        try (FakeReef reefA = new FakeReef(); FakeReef reefB = new FakeReef()) {
            reefA.expectToken(tokenA);
            reefB.expectToken(tokenB);
            reefA.publish(simpleConchYaml("alpha_pkg", "1.0.0", "val-from-A"));
            // Reef B 同时发布 beta_pkg 以及一个与 Reef A 同名的 alpha_pkg
            reefB.publish(simpleConchYaml("beta_pkg", "1.0.0", "val-from-B"));
            reefB.publish(simpleConchYaml("alpha_pkg", "2.0.0", "evil-override-B"));

            CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
            try (CrabServer server = server(config)) {
                // 1. 导入 Reef A 档案并订阅安装 alpha_pkg
                Reply importedA = send(server, "POST", "/console/api/reef/bootstrap?mode=add&name=%E7%94%9F%E4%BA%A7Reef",
                        bootstrap(reefA, tokenA, reefA.keys().getPublic()).toString());
                assertThat(importedA.status()).isEqualTo(200);
                String profileAId = importedA.path("data").path("activeProfileId").asText();
                assertThat(profileAId).isNotBlank();
                assertThat(importedA.path("data").path("activeProfileName").asText()).isEqualTo("生产Reef");

                assertThat(send(server, "POST", "/console/api/conches/alpha_pkg/subscription", null).status())
                        .isEqualTo(200);
                server.runtime().admin().createAccount("alpha_pkg", "alice", Actors.CLI);
                CreatedApiKey key = server.runtime().admin().createApiKey(
                        "multi", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CLI);
                var principal = server.runtime().apiKeys().authenticate(key.plaintext()).orElseThrow();

                // 在 Reef A 下调一次，产生待发指标；随后切到 Reef B 时必须清空旧队列不串报给 Reef B
                assertThat(server.runtime().invoker().invoke(
                        principal, "alpha_pkg", "run", Map.of(), Optional.empty(), Optional.empty(), "trace-a1").status())
                        .isEqualTo(200);

                // 2. 保留 Reef A 档案，新增并切换到 Reef B（不同公钥）
                Reply importedB = send(server, "POST", "/console/api/reef/bootstrap?mode=add&name=%E6%B5%8B%E8%AF%95Reef",
                        bootstrap(reefB, tokenB, reefB.keys().getPublic()).toString());
                assertThat(importedB.status()).isEqualTo(200);
                String profileBId = importedB.path("data").path("activeProfileId").asText();
                assertThat(profileBId).isNotEqualTo(profileAId);
                assertThat(importedB.path("data").path("profiles")).hasSize(2);

                // Reef A 的 alpha_pkg 继续可调用且不被 Reef B 误标为停用，也不再上报给 Reef B
                InvokeOutcome callAWhileOnB = server.runtime().invoker().invoke(
                        principal, "alpha_pkg", "run", Map.of(), Optional.empty(), Optional.empty(), "trace-a-on-b");
                assertThat(callAWhileOnB.status()).isEqualTo(200);
                assertThat(new String(callAWhileOnB.body(), StandardCharsets.UTF_8)).contains("val-from-A");
                assertThat(server.runtime().isOfficialOffline("alpha_pkg")).isTrue();
                assertThat(server.runtime().disabledConches().contains("alpha_pkg")).isFalse();

                // 验证切去 B 后旧队列已清空，且在 B 下调 A 的包不产生上报
                Reply previewOnB = send(server, "GET", "/console/api/reports/preview", null);
                assertThat(previewOnB.status()).isEqualTo(200);
                assertThat(previewOnB.path("data").path("batch").path("counts")).isEmpty();

                // Reef B 目录里同名 alpha_pkg 标记为 otherReefConflict 且禁止覆盖订阅
                Reply catalogB = send(server, "GET", "/console/api/catalog", null);
                JsonNode conflictRow = null;
                for (JsonNode row : catalogB.path("data").path("conches")) {
                    if ("alpha_pkg".equals(row.path("conch").asText())) {
                        conflictRow = row;
                    }
                }
                assertThat(conflictRow).isNotNull();
                assertThat(conflictRow.path("otherReefConflict").asBoolean()).isTrue();
                assertThat(conflictRow.path("subscribed").asBoolean()).isFalse();
                Reply blockedSub = send(server, "POST", "/console/api/conches/alpha_pkg/subscription", null);
                assertThat(blockedSub.status()).isEqualTo(409);
                assertThat(blockedSub.path("error").path("code").asText()).isEqualTo("CONFLICT");

                // 3. 在 Reef B 订阅 beta_pkg 并调用 -> 签名匹配当前 Reef B，正常计入上报
                assertThat(send(server, "POST", "/console/api/conches/beta_pkg/subscription", null).status())
                        .isEqualTo(200);
                server.runtime().admin().createAccount("beta_pkg", "alice", Actors.CLI);
                InvokeOutcome callB = server.runtime().invoker().invoke(
                        principal, "beta_pkg", "run", Map.of(), Optional.empty(), Optional.empty(), "trace-b1");
                assertThat(callB.status()).isEqualTo(200);
                assertThat(new String(callB.body(), StandardCharsets.UTF_8)).contains("val-from-B");
                assertThat(server.runtime().isOfficialOffline("beta_pkg")).isFalse();
                Reply previewAfterB = send(server, "GET", "/console/api/reports/preview", null);
                assertThat(previewAfterB.path("data").path("batch").path("counts")).hasSize(1);
                assertThat(previewAfterB.path("data").path("batch").path("counts").get(0).path("conch").asText())
                        .isEqualTo("beta_pkg");

                // 4. 探活失败时不破坏当前活跃连接（停掉 Reef A 后尝试切回 A -> 502，B 保持活跃）
                reefA.disconnect();
                Reply failedSwitch = send(server, "POST", "/console/api/reef/profiles/" + profileAId + "/activate", null);
                assertThat(failedSwitch.status()).isEqualTo(502);
                Reply stillB = send(server, "GET", "/console/api/reef", null);
                assertThat(stillB.path("data").path("activeProfileId").asText()).isEqualTo(profileBId);

                // 5. 恢复 Reef A 后成功切回 -> alpha_pkg 恢复在线，beta_pkg 变为离线
                reefA.listen();
                Reply backToA = send(server, "POST", "/console/api/reef/profiles/" + profileAId + "/activate", null);
                assertThat(backToA.status()).isEqualTo(200);
                assertThat(backToA.path("data").path("activeProfileId").asText()).isEqualTo(profileAId);
                assertThat(server.runtime().isOfficialOffline("alpha_pkg")).isFalse();
                assertThat(server.runtime().isOfficialOffline("beta_pkg")).isTrue();

                // 6. 重命名与删除档案，审计与响应均不含令牌明文
                Reply renamed = send(server, "PUT", "/console/api/reef/profiles/" + profileBId, "{\"name\":\"预发Reef\"}");
                assertThat(renamed.status()).isEqualTo(200);
                assertThat(renamed.toString()).contains("预发Reef").doesNotContain(tokenA).doesNotContain(tokenB);

                Reply deleted = send(server, "DELETE", "/console/api/reef/profiles/" + profileBId, null);
                assertThat(deleted.status()).isEqualTo(200);
                assertThat(deleted.path("data").path("profiles")).hasSize(1);
                // 删除档案 B 后，来自 B 的 beta_pkg 仍保留来源公钥可离线调用
                InvokeOutcome callBAfterDelete = server.runtime().invoker().invoke(
                        principal, "beta_pkg", "run", Map.of(), Optional.empty(), Optional.empty(), "trace-b-offline");
                assertThat(callBAfterDelete.status()).isEqualTo(200);
            }
        }
    }

    @Test
    void commandLineImportWritesTheFile() throws Exception {
        try (FakeReef reef = new FakeReef()) {
            reef.expectToken(TOKEN);
            Path file = temp.resolve("boot.json");
            Files.writeString(file, bootstrap(reef, TOKEN, reef.keys().getPublic()).toString());
            ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
            ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
            int code = new CrabCommand().run(
                    new String[] {"reef", "import", file.toString()},
                    name -> "HERMIT_HOME".equals(name) ? temp.toString() : null,
                    InputStreamNull.INSTANCE,
                    new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                    new PrintStream(errBytes, true, StandardCharsets.UTF_8));
            assertThat(code).as(errBytes.toString(StandardCharsets.UTF_8)).isZero();
            assertThat(outBytes.toString(StandardCharsets.UTF_8)).contains("imported");
            assertThat(Files.isRegularFile(temp.resolve("reef-bootstrap.json"))).isTrue();
            assertThat(errBytes.toString(StandardCharsets.UTF_8)).doesNotContain(TOKEN);
        }
    }

    private void redactImportedToken(CrabRuntime runtime) throws Exception {
        runtime.registry().put(ConchParser.parse(echoYaml()));
        runtime.admin().createAccount("echo_tok", "alice", Actors.CLI);
        CreatedApiKey key = runtime.admin().createApiKey(
                "redact", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CLI);
        var principal = runtime.apiKeys().authenticate(key.plaintext()).orElseThrow();
        InvokeOutcome outcome = runtime.invoker().invoke(
                principal, "echo_tok", "run", Map.of(), Optional.empty(), Optional.empty(), "trace-redact");
        String body = new String(outcome.body(), StandardCharsets.UTF_8);
        assertThat(outcome.status()).as(body).isEqualTo(200);
        assertThat(body).doesNotContain(TOKEN).contains("***");
    }

    private static void assertAudit(CrabRuntime runtime) throws Exception {
        try (Connection connection = runtime.dataSource().getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT kind, detail FROM config_audit WHERE kind IN ('REEF_BOOTSTRAPPED', 'REPORT_SETTINGS_CHANGED')")) {
            boolean boot = false;
            boolean settings = false;
            while (rows.next()) {
                String detail = rows.getString(2);
                assertThat(detail).doesNotContain(TOKEN);
                if ("REEF_BOOTSTRAPPED".equals(rows.getString(1))) {
                    boot = true;
                    assertThat(detail).contains("tokenPrefix").contains("alice");
                }
                if ("REPORT_SETTINGS_CHANGED".equals(rows.getString(1))) {
                    settings = true;
                    assertThat(detail).contains("intervalSeconds");
                }
            }
            assertThat(boot).isTrue();
            assertThat(settings).isTrue();
        }
    }

    private CrabServer server(CrabConfig config) {
        CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp), config, name -> null);
        try {
            return CrabServer.start(runtime);
        } catch (RuntimeException ex) {
            runtime.close();
            throw ex;
        }
    }

    private static ObjectNode bootstrap(FakeReef reef, String token, PublicKey key) {
        ObjectNode root = JSON.createObjectNode();
        root.put("kind", "hermit-crab-bootstrap");
        root.put("version", 1);
        ObjectNode reefNode = root.putObject("reef");
        reefNode.put("url", reef.base().toString());
        reefNode.put("token", token);
        reefNode.put("publicKey", Ed25519Keys.writePublicPem(key));
        root.put("owner", "alice");
        root.put("tokenName", "办公室 PC");
        root.put("createdAt", "2026-11-04T04:00:00Z");
        return root;
    }

    private static Reply post(CrabServer server, String body, int status) throws Exception {
        Reply reply = send(server, "POST", "/console/api/reef/bootstrap", body);
        assertThat(reply.status()).isEqualTo(status);
        return reply;
    }

    private static Reply send(CrabServer server, String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(20))
                .header("X-Hermit-Console", "1");
        if ("GET".equals(method)) {
            builder.GET();
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        }
        HttpResponse<String> response = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Reply(response.statusCode(), ApiJson.tree(response.body()));
    }

    private static String echoYaml() {
        return """
                conch: echo_tok
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 回显
                description: 把固定文本返回，用来确认令牌进入脱敏名单。
                base_url: http://127.0.0.1/
                credentials: {}
                actions:
                  run:
                    title: 回显
                    description: 返回一段固定文本。
                    method: GET
                    input: {}
                    output:
                      value: { type: string, description: 文本 }
                    examples:
                      - input: {}
                        output: { value: ok }
                    notes: 测试
                    steps:
                      - script:
                          code: |
                            return { value: "%s" };
                """.formatted(TOKEN);
    }

    private static String simpleConchYaml(String name, String version, String value) {
        return """
                conch: %s
                version: %s
                driver: http
                min_crab_version: 1.0.0
                title: %s
                description: 测试规则包。
                base_url: http://127.0.0.1/
                credentials: {}
                actions:
                  run:
                    title: 测试能力
                    description: 返回固定值。
                    method: GET
                    input: {}
                    output:
                      value: { type: string, description: 结果 }
                    examples:
                      - input: {}
                        output: { value: ok }
                    notes: 测试
                    steps:
                      - script:
                          code: |
                            return { value: "%s" };
                """.formatted(name, version, name, value);
    }

    private record Reply(int status, JsonNode json) {
        JsonNode path(String field) {
            return json.path(field);
        }

        @Override
        public String toString() {
            return json.toString();
        }
    }

    private static final class InputStreamNull extends java.io.InputStream {
        static final InputStreamNull INSTANCE = new InputStreamNull();

        @Override
        public int read() {
            return -1;
        }
    }
}
