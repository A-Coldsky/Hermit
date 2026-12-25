package dev.hermit.crab.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import dev.hermit.common.pkg.Ed25519Keys;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.engine.CrabVersion;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.CreatedApiKey;
import dev.hermit.crab.testing.FakeReef;
import dev.hermit.crab.testing.MutableClock;

/**
 * 受控模式（Managed Mode）客户端租约、8 小时离线宽限期、最低版本门禁、时钟回拨与全入口拦截回归测试。
 */
class ClientLeaseGateTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant T0 = Instant.parse("2026-12-09T08:00:00Z");

    @TempDir
    Path temp;

    @Test
    void unactivatedManagedCrabLocksAllBusinessAndDevEntrypointsUntilBootstrapped() throws Exception {
        MutableClock clock = new MutableClock(T0);
        try (FakeReef reef = new FakeReef().leaseClock(clock).latestVersion(CrabVersion.CURRENT.toString()).downloadUrl(null)) {
            CrabPaths paths = new CrabPaths(temp.resolve("unactivated"));
            CrabRuntime runtime = CrabRuntime.open(paths, localConfig(), name -> null, clock, true);
            CreatedApiKey key = runtime.apiKeys().create(
                    "caller", ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), false, true), Actors.CONSOLE);
            try (CrabServer server = CrabServer.start(runtime)) {
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

                // 1. 控制台只读租约状态：UNACTIVATED + locked=true
                HttpResponse<String> leaseResp = console(http, server.port(), "GET", "/console/api/lease", null);
                assertThat(leaseResp.statusCode()).isEqualTo(200);
                JsonNode lease = JSON.readTree(leaseResp.body()).path("data");
                assertThat(lease.path("managed").asBoolean()).isTrue();
                assertThat(lease.path("locked").asBoolean()).isTrue();
                assertThat(lease.path("reason").asText()).isEqualTo("UNACTIVATED");

                // 2. HTTP 网关全部返回 423 CLIENT_LOCKED（绝不 401）
                HttpResponse<String> apiCall = apiCall(http, server.port(), key.plaintext(), "GET", "/api/demo/ping", null);
                assertThat(apiCall.statusCode()).as(apiCall.body()).isEqualTo(423);
                assertThat(JSON.readTree(apiCall.body()).path("error").path("code").asText()).isEqualTo("CLIENT_LOCKED");

                HttpResponse<String> openApi = apiCall(http, server.port(), key.plaintext(), "GET", "/openapi.json", null);
                assertThat(openApi.statusCode()).as(openApi.body()).isEqualTo(423);
                assertThat(JSON.readTree(openApi.body()).path("error").path("code").asText()).isEqualTo("CLIENT_LOCKED");

                HttpResponse<String> fileUp = apiCall(http, server.port(), key.plaintext(), "POST", "/api/-/files?name=a.txt", "hi");
                assertThat(fileUp.statusCode()).as(fileUp.body()).isEqualTo(423);
                assertThat(JSON.readTree(fileUp.body()).path("error").path("code").asText()).isEqualTo("CLIENT_LOCKED");

                // 3. MCP initialize/ping/tools/list 保持 200，tools/call 与 resources/read 拦截且绝不返回 HTTP 401
                String sessionId = mcpInitialize(http, server.port(), key.plaintext());
                HttpResponse<String> toolsList = mcpPost(http, server.port(), key.plaintext(), sessionId,
                        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}");
                assertThat(toolsList.statusCode()).isEqualTo(200);

                HttpResponse<String> toolCall = mcpPost(http, server.port(), key.plaintext(), sessionId,
                        "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"hermit_dev__guide\",\"arguments\":{}}}");
                assertThat(toolCall.statusCode()).as(toolCall.body()).isEqualTo(200);
                JsonNode callResult = JSON.readTree(toolCall.body()).path("result");
                assertThat(callResult.path("isError").asBoolean()).isTrue();
                assertThat(callResult.path("structuredContent").path("error").path("code").asText()).isEqualTo("CLIENT_LOCKED");

                HttpResponse<String> readRes = mcpPost(http, server.port(), key.plaintext(), sessionId,
                        "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"resources/read\",\"params\":{\"uri\":\"hermit://guides/authoring\"}}");
                assertThat(readRes.statusCode()).as(readRes.body()).isEqualTo(200);
                assertThat(JSON.readTree(readRes.body()).path("error").path("data").path("code").asText())
                        .isEqualTo("CLIENT_LOCKED");

                // 4. 控制台本地包导入、开启开发者模式、上传文件、录屏开始均被 423 拦截；关闭开发者模式与连接 Reef 保持开放
                HttpResponse<String> importLocal = consoleYaml(http, server.port(), "/console/api/local-conches",
                        sampleLocalConch("local_app", "1.0.0"));
                assertThat(importLocal.statusCode()).as(importLocal.body()).isEqualTo(423);

                HttpResponse<String> debugOn = console(http, server.port(), "POST", "/console/api/debug", "{\"enabled\":true}");
                assertThat(debugOn.statusCode()).as(debugOn.body()).isEqualTo(423);

                HttpResponse<String> debugOff = console(http, server.port(), "POST", "/console/api/debug", "{\"enabled\":false}");
                assertThat(debugOff.statusCode()).as(debugOff.body()).isEqualTo(200);

                HttpResponse<String> recStart = console(http, server.port(), "POST", "/console/api/recorder/start", "{}");
                assertThat(recStart.statusCode()).as(recStart.body()).isEqualTo(423);

                // 5. 导入 Reef 初始化文件后立刻签发并验签租约解锁；同版本 updateAvailable 为 false
                HttpResponse<String> imported = console(http, server.port(), "POST", "/console/api/reef/bootstrap",
                        bootstrapJson(reef, "valid-token"));
                assertThat(imported.statusCode()).as(imported.body()).isEqualTo(200);

                JsonNode afterLease = JSON.readTree(console(http, server.port(), "GET", "/console/api/lease", null).body())
                        .path("data");
                assertThat(afterLease.path("locked").asBoolean()).isFalse();
                assertThat(afterLease.path("reason").isNull()).isTrue();
                assertThat(afterLease.path("updateAvailable").asBoolean()).isFalse();
                assertThat(afterLease.path("downloadUrl").asText())
                        .isEqualTo(reef.base().toString().replaceAll("/$", "") + "/crab");

                // 解锁后本地包导入与 OpenAPI 恢复正常
                HttpResponse<String> importedLocal = consoleYaml(http, server.port(), "/console/api/local-conches",
                        sampleLocalConch("local_app", "1.0.0"));
                assertThat(importedLocal.statusCode()).as(importedLocal.body()).isEqualTo(200);
                HttpResponse<String> openApiAfter = apiCall(http, server.port(), key.plaintext(), "GET", "/openapi.json", null);
                assertThat(openApiAfter.statusCode()).isEqualTo(200);
            }
        }
    }

    @Test
    void minVersionGateLocksWithReefDownloadLinkAndCannotBeBypassedByDisconnectOrUnsignedReef() throws Exception {
        MutableClock clock = new MutableClock(T0);
        try (FakeReef reef = new FakeReef()
                .leaseClock(clock)
                .latestVersion("9.9.9")
                .minRequiredVersion("9.9.9")
                .downloadUrl(null);
             FakeReef rogueUnsigned = new FakeReef().leaseClock(clock).signLease(false).latestVersion("1.0.0")) {
            CrabPaths paths = new CrabPaths(temp.resolve("min-ver"));
            CrabRuntime runtime = CrabRuntime.open(
                    paths, reefConfig(reef.base().toString(), Ed25519Keys.writePublicPem(reef.keys().getPublic()), "tok-1"),
                    name -> null, clock, true);
            CreatedApiKey key = runtime.apiKeys().create(
                    "caller", ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), false, true), Actors.CONSOLE);
            try (CrabServer server = CrabServer.start(runtime)) {
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                HttpResponse<String> checked = console(http, server.port(), "POST", "/console/api/lease/check", "{}");
                assertThat(checked.statusCode()).isEqualTo(200);
                JsonNode lease = JSON.readTree(checked.body()).path("data");
                String expectedCrabUrl = reef.base().toString().replaceAll("/$", "") + "/crab";
                assertThat(lease.path("locked").asBoolean()).isTrue();
                assertThat(lease.path("reason").asText()).isEqualTo("VERSION_TOO_LOW");
                assertThat(lease.path("minRequiredVersion").asText()).isEqualTo("9.9.9");
                assertThat(lease.path("downloadUrl").asText()).isEqualTo(expectedCrabUrl);
                assertThat(lease.path("message").asText()).contains("9.9.9").contains(expectedCrabUrl);

                // 断开 Reef 仍维持 VERSION_TOO_LOW 锁定
                HttpResponse<String> disc = console(http, server.port(), "POST", "/console/api/reef/disconnect", "{}");
                assertThat(disc.statusCode()).isEqualTo(200);
                JsonNode afterDisconnect = JSON.readTree(console(http, server.port(), "GET", "/console/api/lease", null).body())
                        .path("data");
                assertThat(afterDisconnect.path("locked").asBoolean()).isTrue();
                assertThat(afterDisconnect.path("reason").asText()).isEqualTo("VERSION_TOO_LOW");

                // 切换到不签发租约的旧版/自建 Reef 绝不能清除锁定态
                HttpResponse<String> rogueImport = console(http, server.port(), "POST", "/console/api/reef/bootstrap",
                        bootstrapJson(rogueUnsigned, "rogue-token"));
                assertThat(rogueImport.statusCode()).as(rogueImport.body()).isEqualTo(200);
                JsonNode afterRogue = JSON.readTree(console(http, server.port(), "GET", "/console/api/lease", null).body())
                        .path("data");
                assertThat(afterRogue.path("locked").asBoolean()).isTrue();
                assertThat(afterRogue.path("reason").asText()).isEqualTo("VERSION_TOO_LOW");

                // 管理员放宽原 Reef 最低版本后重新连回原 Reef -> 解锁
                reef.minRequiredVersion(null);
                HttpResponse<String> reconnected = console(http, server.port(), "POST", "/console/api/reef/bootstrap",
                        bootstrapJson(reef, "tok-1"));
                assertThat(reconnected.statusCode()).as(reconnected.body()).isEqualTo(200);
                JsonNode unlocked = JSON.readTree(console(http, server.port(), "GET", "/console/api/lease", null).body())
                        .path("data");
                assertThat(unlocked.path("locked").asBoolean()).isFalse();
                assertThat(apiCall(http, server.port(), key.plaintext(), "GET", "/openapi.json", null).statusCode())
                        .isEqualTo(200);
            }
        }
    }

    @Test
    void eightHourOfflineGraceExpiresOnBoundaryAndDetectsClockRollbackAndTokenRevocation() throws Exception {
        MutableClock clock = new MutableClock(T0);
        try (FakeReef reef = new FakeReef().leaseClock(clock).offlineGraceHours(8)) {
            reef.expectToken("good-token");
            CrabPaths paths = new CrabPaths(temp.resolve("grace"));
            CrabConfig cfg = reefConfig(reef.base().toString(), Ed25519Keys.writePublicPem(reef.keys().getPublic()), "good-token");
            CrabRuntime runtime = CrabRuntime.open(paths, cfg, name -> null, clock, true);
            try {
                // 启动激活一次
                runtime.prepare();
                ClientLeaseGuard.Status activated = runtime.leaseGuard().checkNow();
                assertThat(activated.locked()).isFalse();
                assertThat(activated.offlineGraceHours()).isEqualTo(8);
                int callsAfterActivate = reef.versionCalls();
                assertThat(callsAfterActivate).isEqualTo(1);

                // 常规 5 分钟同步不再频繁打 /agent/version
                runtime.conchSync().syncOnce();
                runtime.conchSync().syncOnce();
                assertThat(reef.versionCalls()).isEqualTo(callsAfterActivate);

                // 断网 7 小时 59 分：仍未锁定但触发黄色宽限预警
                reef.disconnect();
                clock.advance(Duration.ofHours(7).plusMinutes(59));
                runtime.leaseGuard().onLocalClockTick();
                ClientLeaseGuard.Status nearExpiry = runtime.leaseGuard().status();
                assertThat(nearExpiry.locked()).isFalse();
                assertThat(nearExpiry.graceRemainingSeconds()).isEqualTo(60L);

                // 触发一次失败检查 -> offlineWarning = true，仍未锁
                ClientLeaseGuard.Status failedCheck = runtime.leaseGuard().checkNow();
                assertThat(failedCheck.locked()).isFalse();
                assertThat(failedCheck.offlineWarning()).isTrue();

                // 再过 1 分钟到达 8 小时整 -> 立刻锁定 LEASE_EXPIRED
                clock.advance(Duration.ofMinutes(1));
                runtime.leaseGuard().onLocalClockTick();
                ClientLeaseGuard.Status expired = runtime.leaseGuard().status();
                assertThat(expired.locked()).isTrue();
                assertThat(expired.reason()).isEqualTo(ClientLeaseGuard.LockReason.LEASE_EXPIRED);

                // 离线把本机时间倒拨 2 小时不能续命，反而触发 CLOCK_TAMPERED
                clock.advance(Duration.ofHours(-2));
                ClientLeaseGuard.Status tampered = runtime.leaseGuard().status();
                assertThat(tampered.locked()).isTrue();
                assertThat(tampered.reason()).isEqualTo(ClientLeaseGuard.LockReason.CLOCK_TAMPERED);

                // 恢复系统时间并恢复 Reef 连通 -> 手动重检自动解锁
                clock.advance(Duration.ofHours(2));
                reef.listen();
                ClientLeaseGuard.Status recovered = runtime.leaseGuard().checkNow();
                assertThat(recovered.locked()).isFalse();
                assertThat(recovered.reason()).isNull();

                // 令牌被 Reef 401 拒绝 -> 无 8 小时宽限，立刻锁定 TOKEN_REVOKED
                reef.expectToken("rotated-token");
                ClientLeaseGuard.Status revoked = runtime.leaseGuard().checkNow();
                assertThat(revoked.locked()).isTrue();
                assertThat(revoked.reason()).isEqualTo(ClientLeaseGuard.LockReason.TOKEN_REVOKED);
            } finally {
                runtime.close();
            }

            // 重启后仍记住 TOKEN_REVOKED 锁定状态
            try (CrabRuntime reopened = CrabRuntime.open(paths, cfg, name -> null, clock, true)) {
                ClientLeaseGuard.Status persisted = reopened.leaseGuard().status();
                assertThat(persisted.locked()).isTrue();
                assertThat(persisted.reason()).isEqualTo(ClientLeaseGuard.LockReason.TOKEN_REVOKED);

                // 导入新令牌引导文件 -> 立刻解锁
                reopened.importBootstrap(bootstrapJson(reef, "rotated-token").getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
                assertThat(reopened.leaseGuard().status().locked()).isFalse();
            }
        }
    }

    @Test
    void replayedLeaseResponseDoesNotRenewTheLease() throws Exception {
        MutableClock crabClock = new MutableClock(T0);
        // Reef 端时钟冻结 + 同一个随机数：等同中间人把抓到的那份已签名响应原样送回
        MutableClock frozen = new MutableClock(T0);
        try (FakeReef reef = new FakeReef().leaseClock(frozen).offlineGraceHours(8)) {
            reef.expectToken("good-token");
            CrabConfig cfg = reefConfig(reef.base().toString(), Ed25519Keys.writePublicPem(reef.keys().getPublic()), "good-token");
            try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("replay")), cfg, name -> null, crabClock, true)) {
                runtime.prepare();
                assertThat(runtime.leaseGuard().checkNow().locked()).isFalse();
                Instant firstExpiry = runtime.leaseGuard().status().leaseExpiresAt();

                reef.replayLease();
                // 第一份带着当次随机数，正常续期；之后每次都是它的重放
                crabClock.advance(Duration.ofHours(1));
                ClientLeaseGuard.Status renewed = runtime.leaseGuard().checkNow();
                assertThat(renewed.locked()).isFalse();
                Instant renewedExpiry = renewed.leaseExpiresAt();
                assertThat(renewedExpiry).isAfter(firstExpiry);

                crabClock.advance(Duration.ofHours(7));
                ClientLeaseGuard.Status replayed = runtime.leaseGuard().checkNow();
                assertThat(replayed.lastCheckError()).contains("随机数不匹配");
                assertThat(replayed.leaseExpiresAt()).isEqualTo(renewedExpiry);
                assertThat(replayed.locked()).isFalse();

                crabClock.advance(Duration.ofHours(1));
                ClientLeaseGuard.Status expired = runtime.leaseGuard().checkNow();
                assertThat(expired.locked()).isTrue();
                assertThat(expired.reason()).isEqualTo(ClientLeaseGuard.LockReason.LEASE_EXPIRED);
            }
        }
    }

    @Test
    void lockedClientBlocksConsoleFileDownloadAndLocalConchWriteHelpers() throws Exception {
        MutableClock clock = new MutableClock(T0);
        CrabConfig cfg = localConfig();
        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("locked-defense")), cfg, name -> null, clock, true);
             dev.hermit.crab.gateway.CrabHttpServer server = new dev.hermit.crab.gateway.CrabHttpServer(runtime)) {
            server.start();
            assertThat(runtime.leaseGuard().status().locked()).isTrue();

            // 1. 即使暂存区已有文件，锁定态下 GET /console/api/files/{fileId}/download 也必须返回 423
            dev.hermit.crab.files.StagedFile staged = runtime.fileStage().store(
                    new java.io.ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)),
                    "demo.txt",
                    "text/plain",
                    null);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            HttpResponse<String> download = console(
                    http, server.port(), "GET", "/console/api/files/" + staged.fileId() + "/download", null);
            assertThat(download.statusCode()).isEqualTo(423);

            // 2. LocalConches 写辅助入口同样受 clientLockCheck 保护
            byte[] yaml = sampleLocalConch("locked_helper", "1.0.0").getBytes(StandardCharsets.UTF_8);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> runtime.localConches().replaceIfSameBoundary(yaml, Actors.MCP, "dev-key"))
                    .isInstanceOf(ClientLockedException.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> runtime.localConches().stagePending(yaml, Actors.MCP, "dev-key"))
                    .isInstanceOf(ClientLockedException.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> runtime.localConches().applyIfGranted(yaml, Actors.MCP, "dev-key"))
                    .isInstanceOf(ClientLockedException.class);
        }
    }

    private static String sampleLocalConch(String name, String version) {
        return """
                conch: %s
                version: "%s"
                min_crab_version: "1.0.0"
                driver: http
                title: 测试本地包
                description: 测试受控模式本地包导入。
                base_url: http://127.0.0.1/
                credentials: {}
                actions:
                  ping:
                    title: 探测
                    description: 返回固定文本。
                    method: GET
                    input: {}
                    output:
                      ok: { type: string, description: 结果 }
                    examples:
                      - input: {}
                        output: { ok: "true" }
                    notes: 测试
                    related: []
                    steps:
                      - set:
                          ok: "true"
                """.formatted(name, version);
    }

    private static String bootstrapJson(FakeReef reef, String token) throws Exception {
        ObjectNode root = JSON.createObjectNode();
        root.put("kind", "hermit-crab-bootstrap");
        root.put("version", 1);
        ObjectNode reefNode = root.putObject("reef");
        reefNode.put("url", reef.base().toString());
        reefNode.put("token", token);
        reefNode.put("publicKey", Ed25519Keys.writePublicPem(reef.keys().getPublic()));
        root.put("owner", "alice");
        root.put("tokenName", "test-pc");
        root.put("createdAt", T0.toString());
        return JSON.writeValueAsString(root);
    }

    private static CrabConfig localConfig() {
        return new CrabConfig(
                null, null, null, "127.0.0.1", 0, 300, false, 60,
                List.of(), Map.of(), 60, 10, 3, List.of(), 4, null, true, 15_000, 5_000, 65_536, 500);
    }

    private static CrabConfig reefConfig(String url, String pem, String token) {
        return new CrabConfig(
                url, token, pem, "127.0.0.1", 0, 300, false, 60,
                List.of(), Map.of(), 60, 10, 3, List.of(), 4, null, true, 15_000, 5_000, 65_536, 500);
    }

    private static HttpResponse<String> consoleYaml(HttpClient http, int port, String path, String yaml)
            throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("X-Hermit-Console", "1")
                .header("Content-Type", "text/yaml; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(yaml))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> console(HttpClient http, int port, String method, String path, String body)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("X-Hermit-Console", "1");
        if ("GET".equals(method)) {
            builder.GET();
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> apiCall(
            HttpClient http, int port, String apiKey, String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + apiKey);
        if ("GET".equals(method)) {
            builder.GET();
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String mcpInitialize(HttpClient http, int port, String apiKey) throws Exception {
        HttpResponse<String> resp = mcpPost(http, port, apiKey, null,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"clientInfo\":{\"name\":\"test\",\"version\":\"1.0\"}}}");
        assertThat(resp.statusCode()).as(resp.body()).isEqualTo(200);
        Optional<String> sid = resp.headers().firstValue("Mcp-Session-Id");
        assertThat(sid).isPresent();
        return sid.get();
    }

    private static HttpResponse<String> mcpPost(
            HttpClient http, int port, String apiKey, String sessionId, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (sessionId != null) {
            builder.header("Mcp-Session-Id", sessionId);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
