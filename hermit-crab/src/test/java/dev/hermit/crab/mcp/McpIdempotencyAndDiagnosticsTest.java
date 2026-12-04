package dev.hermit.crab.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.gateway.CrabHttpServer;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.CreatedApiKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * MCP 写/敏感调用可选幂等键（idempotencyKey）与开发诊断元数据（engine、activeCalls、group schema）回归测试。
 */
class McpIdempotencyAndDiagnosticsTest {

    @TempDir
    Path temp;

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void directoryModeIdempotencyKeyReplaysAcrossKeyOrderRejectsConflictsInvalidKeysAndBuiltins() throws Exception {
        AtomicInteger sendHits = new AtomicInteger();
        AtomicInteger purgeHits = new AtomicInteger();
        AtomicBoolean failSend = new AtomicBoolean(false);
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/send", exchange -> {
            int n = sendHits.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (failSend.get()) {
                reply(exchange, 500, "upstream broke");
                return;
            }
            reply(exchange, 200, "{\"seq\":" + n + ",\"echo\":" + ApiJson.write(body) + "}");
        });
        upstream.createContext("/purge", exchange -> {
            int n = purgeHits.incrementAndGet();
            reply(exchange, 200, "{\"purged\":" + n + "}");
        });
        upstream.start();
        try (Server server = Server.open(temp.resolve("dir-idem"), 0)) {
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
            server.importConch(mailConch(base));
            server.runtime.admin().createAccount("mail_sys", "alice", Actors.CONSOLE);
            server.runtime.debug().setEnabled(true, Actors.CONSOLE);

            CreatedApiKey devKey = server.runtime.admin().createApiKey(
                    "dev", ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), false, true), Actors.CONSOLE);
            String session = server.initialize(devKey.plaintext());

            // 1) 目录模式 schema：call_write_capability 与 call_sensitive_capability 暴露 idempotencyKey，
            //    call_capability 不暴露；search_capabilities.group 明确禁止带规则包名前缀。
            JsonNode tools = ApiJson.tree(server.rpc(devKey.plaintext(), session, 2, "tools/list", null).body())
                    .path("result").path("tools");
            assertThat(tool(tools, McpCatalog.CALL).path("inputSchema").path("properties").has("idempotencyKey")).isFalse();
            assertThat(tool(tools, McpCatalog.CALL_WRITE).path("inputSchema").path("properties").has("idempotencyKey")).isTrue();
            assertThat(tool(tools, McpCatalog.CALL_SENSITIVE).path("inputSchema").path("properties").has("idempotencyKey")).isTrue();
            assertThat(tool(tools, McpCatalog.SEARCH).path("inputSchema").path("properties").path("group").path("description").asText())
                    .contains("不要带规则包名前缀");

            // 1.5) describe_capability 暴露 supportsIdempotencyKey 并剥离内部 output.*.value 模板。
            JsonNode sendDesc = structured(server.rpc(devKey.plaintext(), session, 201, "tools/call", Map.of(
                    "name", McpCatalog.DESCRIBE,
                    "arguments", Map.of("name", "mail_sys__send"))));
            assertThat(sendDesc.path("supportsIdempotencyKey").asBoolean()).isTrue();
            assertThat(sendDesc.path("output").path("seq").has("value")).isFalse();
            assertThat(sendDesc.path("output").path("seq").path("type").asText()).isEqualTo("integer");
            JsonNode pingDesc = structured(server.rpc(devKey.plaintext(), session, 202, "tools/call", Map.of(
                    "name", McpCatalog.DESCRIBE,
                    "arguments", Map.of("name", "mail_sys__ping"))));
            assertThat(pingDesc.path("supportsIdempotencyKey").asBoolean()).isFalse();

            // 2) call_capability 传 idempotencyKey 给出专用中文提示直接拒绝。
            JsonNode readReject = toolError(server.rpc(devKey.plaintext(), session, 3, "tools/call", Map.of(
                    "name", McpCatalog.CALL,
                    "arguments", Map.of("name", "mail_sys__ping", "idempotencyKey", "k-read-1"))));
            assertThat(readReject.path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(readReject.path("message").asText()).contains("只读调用").contains("idempotencyKey");

            // 2.5) 回归：对外方法是 GET 的写类能力不支持幂等键，以前传了被接受但不生效；现在明确拒绝、不执行，
            //      不带键照常可调。
            JsonNode markDesc = structured(server.rpc(devKey.plaintext(), session, 203, "tools/call", Map.of(
                    "name", McpCatalog.DESCRIBE,
                    "arguments", Map.of("name", "mail_sys__mark_read"))));
            assertThat(markDesc.path("supportsIdempotencyKey").asBoolean()).isFalse();
            JsonNode getWriteReject = toolError(server.rpc(devKey.plaintext(), session, 204, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of("name", "mail_sys__mark_read", "idempotencyKey", "k-get-1"))));
            assertThat(getWriteReject.path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(getWriteReject.path("field").asText()).isEqualTo("idempotencyKey");
            assertThat(getWriteReject.path("message").asText()).contains("不支持 idempotencyKey").contains("没有执行");
            assertThat(structured(server.rpc(devKey.plaintext(), session, 205, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of("name", "mail_sys__mark_read")))).path("ok").asText()).isEqualTo("yes");

            // 3) 首次写调用执行一次，无 Idempotent-Replayed 头。
            LinkedHashMap<String, Object> args1 = new LinkedHashMap<>();
            args1.put("to", "bob@example.com");
            args1.put("subject", "Hello");
            HttpResponse<String> first = server.rpc(devKey.plaintext(), session, 4, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of(
                            "name", "mail_sys__send",
                            "arguments", args1,
                            "idempotencyKey", "mail-key-001")));
            assertThat(first.headers().firstValue("Idempotent-Replayed")).isEmpty();
            String originalTrace = first.headers().firstValue("X-Hermit-Trace").orElseThrow();
            JsonNode firstResult = ApiJson.tree(first.body()).path("result");
            assertThat(firstResult.path("isError").asBoolean()).isFalse();
            assertThat(firstResult.path("structuredContent").path("seq").asInt()).isEqualTo(1);
            assertThat(sendHits.get()).isEqualTo(1);

            // 4) 同一 idempotencyKey + 键顺序调换的相同 arguments → 命中幂等回放，不再次打上游！
            LinkedHashMap<String, Object> argsSwapped = new LinkedHashMap<>();
            argsSwapped.put("subject", "Hello");
            argsSwapped.put("to", "bob@example.com");
            HttpResponse<String> replay = server.rpc(devKey.plaintext(), session, 5, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of(
                            "name", "mail_sys__send",
                            "arguments", argsSwapped,
                            "idempotencyKey", "mail-key-001")));
            assertThat(sendHits.get()).isEqualTo(1);
            assertThat(replay.headers().firstValue("Idempotent-Replayed")).contains("true");
            assertThat(replay.headers().firstValue("X-Hermit-Trace")).contains(originalTrace);
            JsonNode replayResult = ApiJson.tree(replay.body()).path("result");
            assertThat(replayResult.path("isError").asBoolean()).isFalse();
            assertThat(replayResult.path("structuredContent")).isEqualTo(firstResult.path("structuredContent"));
            assertThat(replayResult.path("content")).hasSize(2);
            assertThat(replayResult.path("content").get(1).path("text").asText()).contains("幂等回放");

            // 5) 同一 idempotencyKey + 不同 arguments → IDEMPOTENCY_CONFLICT（中文主消息），且不打上游。
            JsonNode conflict = toolError(server.rpc(devKey.plaintext(), session, 6, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of(
                            "name", "mail_sys__send",
                            "arguments", Map.of("to", "bob@example.com", "subject", "Changed"),
                            "idempotencyKey", "mail-key-001"))));
            assertThat(sendHits.get()).isEqualTo(1);
            assertThat(conflict.path("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
            assertThat(conflict.path("message").asText()).contains("同一个 idempotencyKey");
            assertThat(conflict.path("hint").asText()).contains("idempotencyKey");

            // 6) call_sensitive_capability 同样支持幂等键并安全回放。
            HttpResponse<String> sens1 = server.rpc(devKey.plaintext(), session, 7, "tools/call", Map.of(
                    "name", McpCatalog.CALL_SENSITIVE,
                    "arguments", Map.of(
                            "name", "mail_sys__purge",
                            "arguments", Map.of("folder", "trash"),
                            "idempotencyKey", "purge-key-1")));
            assertThat(ApiJson.tree(sens1.body()).path("result").path("structuredContent").path("purged").asInt()).isEqualTo(1);
            HttpResponse<String> sens2 = server.rpc(devKey.plaintext(), session, 8, "tools/call", Map.of(
                    "name", McpCatalog.CALL_SENSITIVE,
                    "arguments", Map.of(
                            "name", "mail_sys__purge",
                            "arguments", Map.of("folder", "trash"),
                            "idempotencyKey", "purge-key-1")));
            assertThat(purgeHits.get()).isEqualTo(1);
            assertThat(sens2.headers().firstValue("Idempotent-Replayed")).contains("true");

            // 7) 非法 idempotencyKey 与内置工具（_hermit__create_upload / hermit_dev__*）拒绝。
            for (String bad : List.of("", "has space", "中文键", "k".repeat(129))) {
                JsonNode err = toolError(server.rpc(devKey.plaintext(), session, 9, "tools/call", Map.of(
                        "name", McpCatalog.CALL_WRITE,
                        "arguments", Map.of("name", "mail_sys__send", "arguments", args1, "idempotencyKey", bad))));
                assertThat(err.path("code").asText()).as("bad=" + bad).isEqualTo("INVALID_INPUT");
                assertThat(err.path("field").asText()).isEqualTo("idempotencyKey");
            }
            JsonNode uploadWithKey = toolError(server.rpc(devKey.plaintext(), session, 10, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of(
                            "name", McpCatalog.CREATE_UPLOAD,
                            "arguments", Map.of(),
                            "idempotencyKey", "up-1"))));
            assertThat(uploadWithKey.path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(uploadWithKey.path("field").asText()).isEqualTo("idempotencyKey");

            JsonNode devWithKey = toolError(server.rpc(devKey.plaintext(), session, 11, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of(
                            "name", "hermit_dev__validate",
                            "arguments", Map.of("yaml", "conch: x"),
                            "idempotencyKey", "dev-1"))));
            assertThat(devWithKey.path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(devWithKey.path("field").asText()).isEqualTo("idempotencyKey");

            // 8) 缓存的失败结果回放时带 error.replayed=true 与专用换键提示，不再次打上游。
            failSend.set(true);
            HttpResponse<String> fail1 = server.rpc(devKey.plaintext(), session, 12, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of(
                            "name", "mail_sys__send",
                            "arguments", args1,
                            "idempotencyKey", "mail-fail-001")));
            assertThat(sendHits.get()).isEqualTo(2);
            assertThat(toolError(fail1).path("code").asText()).isEqualTo("UPSTREAM_ERROR");
            assertThat(toolError(fail1).path("replayed").asBoolean(false)).isFalse();
            // 第一次失败就要说明结果已按键存下：照「没生效再重试」沿用同一个键只会拿回这次的失败。
            assertThat(toolError(fail1).path("hint").asText()).endsWith(McpCalls.FAILURE_SAVED_UNDER_KEY_HINT);
            assertThat(ApiJson.tree(fail1.body()).path("result").path("content").get(0).path("text").asText())
                    .contains("换一个新的幂等键");
            HttpResponse<String> failNoKey = server.rpc(devKey.plaintext(), session, 120, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of("name", "mail_sys__send", "arguments", args1)));
            assertThat(sendHits.get()).isEqualTo(3);
            assertThat(toolError(failNoKey).path("hint").asText()).doesNotContain("幂等键");

            HttpResponse<String> failReplay = server.rpc(devKey.plaintext(), session, 13, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of(
                            "name", "mail_sys__send",
                            "arguments", args1,
                            "idempotencyKey", "mail-fail-001")));
            assertThat(sendHits.get()).isEqualTo(3);
            assertThat(failReplay.headers().firstValue("Idempotent-Replayed")).contains("true");
            JsonNode failReplayErr = toolError(failReplay);
            assertThat(failReplayErr.path("code").asText()).isEqualTo("UPSTREAM_ERROR");
            assertThat(failReplayErr.path("replayed").asBoolean()).isTrue();
            assertThat(failReplayErr.path("hint").asText()).contains("更换新的 idempotencyKey");
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void directModeInjectsIdempotencyKeyAndRenamesOnBusinessInputCollision() throws Exception {
        AtomicInteger sendHits = new AtomicInteger();
        AtomicInteger customHits = new AtomicInteger();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/send", exchange -> {
            int n = sendHits.incrementAndGet();
            reply(exchange, 200, "{\"seq\":" + n + "}");
        });
        upstream.createContext("/custom", exchange -> {
            int n = customHits.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            reply(exchange, 200, "{\"seq\":" + n + ",\"bizKey\":" + ApiJson.write(body) + "}");
        });
        upstream.start();
        try (Server server = Server.open(temp.resolve("direct-idem"), 50)) {
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
            server.importConch(mailConch(base));
            server.runtime.admin().createAccount("mail_sys", "alice", Actors.CONSOLE);
            CreatedApiKey full = server.runtime.admin().createApiKey(
                    "full", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CONSOLE);
            String session = server.initialize(full.plaintext());

            JsonNode tools = ApiJson.tree(server.rpc(full.plaintext(), session, 2, "tools/list", null).body())
                    .path("result").path("tools");
            // 只读工具不注入幂等键；普通写注入 idempotencyKey；业务入参已占 idempotencyKey 时改注 _idempotency_key。
            assertThat(tool(tools, "mail_sys__ping").path("inputSchema").path("properties").has("idempotencyKey")).isFalse();
            assertThat(tool(tools, "mail_sys__send").path("inputSchema").path("properties").has("idempotencyKey")).isTrue();
            JsonNode customProps = tool(tools, "mail_sys__custom_key").path("inputSchema").path("properties");
            assertThat(customProps.has("idempotencyKey")).isTrue();
            assertThat(customProps.has("_idempotency_key")).isTrue();

            // 直接模式写调用 + 幂等回放
            HttpResponse<String> s1 = server.rpc(full.plaintext(), session, 3, "tools/call", Map.of(
                    "name", "mail_sys__send",
                    "arguments", Map.of("to", "a@b.c", "subject", "hi", "idempotencyKey", "direct-k-1")));
            HttpResponse<String> s2 = server.rpc(full.plaintext(), session, 4, "tools/call", Map.of(
                    "name", "mail_sys__send",
                    "arguments", Map.of("subject", "hi", "to", "a@b.c", "idempotencyKey", "direct-k-1")));
            assertThat(sendHits.get()).isEqualTo(1);
            assertThat(s1.headers().firstValue("Idempotent-Replayed")).isEmpty();
            assertThat(s2.headers().firstValue("Idempotent-Replayed")).contains("true");

            // 碰撞字段：业务 idempotencyKey 透传给上游，_idempotency_key 驱动 Crab 幂等缓存
            HttpResponse<String> c1 = server.rpc(full.plaintext(), session, 5, "tools/call", Map.of(
                    "name", "mail_sys__custom_key",
                    "arguments", Map.of("idempotencyKey", "biz-val-99", "_idempotency_key", "crab-k-1")));
            HttpResponse<String> c2 = server.rpc(full.plaintext(), session, 6, "tools/call", Map.of(
                    "name", "mail_sys__custom_key",
                    "arguments", Map.of("idempotencyKey", "biz-val-99", "_idempotency_key", "crab-k-1")));
            assertThat(customHits.get()).isEqualTo(1);
            assertThat(ApiJson.tree(c1.body()).path("result").path("structuredContent").path("bizKey").asText())
                    .contains("biz-val-99");
            assertThat(c2.headers().firstValue("Idempotent-Replayed")).contains("true");
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void devGuideAndDebugTraceListExposeLiveEngineTimeoutAndScopeFilteredActiveCalls() throws Exception {
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "mcp-active-calls");
            t.setDaemon(true);
            return t;
        });
        upstream.setExecutor(pool);
        upstream.createContext("/hold", exchange -> {
            slowEntered.countDown();
            try {
                releaseSlow.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            reply(exchange, 200, "{\"ok\":\"done\"}");
        });
        upstream.start();
        try (Server server = Server.open(temp.resolve("dev-diag"), 0)) {
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
            server.importConch("""
                    conch: slow_oa
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.16.0
                    base_url: %s
                    title: 慢系统
                    description: 在途调用测试
                    credentials: {}
                    actions:
                      slow_op:
                        title: 慢操作
                        description: 阻塞测试
                        mcp: { read_only: true }
                        steps:
                          - request: { method: GET, path: /hold }
                          - set: { ok: "yes" }
                        output: { ok: { type: string, description: 结果 } }
                        examples: [{ input: {}, output: { ok: yes } }]
                        notes: 测试
                        related: []
                    """.formatted(base));
            server.importConch("""
                    conch: other_oa
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.16.0
                    base_url: %s
                    title: 另一个系统
                    description: 隔离测试
                    credentials: {}
                    actions:
                      ping:
                        title: 探活
                        description: 快速返回
                        mcp: { read_only: true }
                        steps:
                          - set: { ok: "yes" }
                        output: { ok: { type: string, description: 结果 } }
                        examples: [{ input: {}, output: { ok: yes } }]
                        notes: 测试
                        related: []
                    """.formatted(base));
            server.runtime.admin().createAccount("slow_oa", "alice", Actors.CONSOLE);
            server.runtime.debug().setEnabled(true, Actors.CONSOLE);
            server.runtime.updateEngineSettings(42, Actors.CONSOLE);

            CreatedApiKey fullDev = server.runtime.admin().createApiKey(
                    "full-dev", ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), false, true), Actors.CONSOLE);
            CreatedApiKey scopedDev = server.runtime.admin().createApiKey(
                    "scoped-dev", ApiKeyScope.explicit(false, Set.of("other_oa"), Set.of(), Set.of(), false, true), Actors.CONSOLE);
            String fullSession = server.initialize(fullDev.plaintext());
            String scopedSession = server.initialize(scopedDev.plaintext());

            // 1) hermit_dev__guide 概览暴露生效中的 engine.capabilityTimeoutSeconds=42 和 source=override
            // 指南正文只在 content 的文本里，没有 structuredContent。
            JsonNode guideResult = ApiJson.tree(server.rpc(fullDev.plaintext(), fullSession, 2, "tools/call", Map.of(
                    "name", McpCatalog.CALL,
                    "arguments", Map.of("name", "hermit_dev__guide", "arguments", Map.of()))).body()).path("result");
            assertThat(guideResult.has("structuredContent")).isFalse();
            JsonNode guide = ApiJson.tree(guideResult.path("content").get(0).path("text").asText());
            assertThat(guide.path("engine").path("capabilityTimeoutSeconds").asInt()).isEqualTo(42);
            assertThat(guide.path("engine").path("capabilityTimeoutSource").asText()).isEqualTo("override");

            // 2) 发起阻塞调用并排起第 2 个等待调用，验证 activeCalls.waitingCount >= 1，
            //    而只授权了 other_oa 的 scopedDev 看不到 slow_oa（但仍能看到 engine 配置）。
            Future<HttpResponse<String>> running = pool.submit(() -> server.rpc(fullDev.plaintext(), fullSession, 3, "tools/call",
                    Map.of("name", McpCatalog.CALL, "arguments", Map.of("name", "slow_oa__slow_op", "arguments", Map.of()))));
            assertThat(slowEntered.await(5, TimeUnit.SECONDS)).isTrue();
            Future<HttpResponse<String>> queued = pool.submit(() -> server.rpc(fullDev.plaintext(), fullSession, 31, "tools/call",
                    Map.of("name", McpCatalog.CALL, "arguments", Map.of("name", "slow_oa__slow_op", "arguments", Map.of()))));

            JsonNode fullList = null;
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < waitDeadline) {
                fullList = structured(server.rpc(fullDev.plaintext(), fullSession, 4, "tools/call", Map.of(
                        "name", McpCatalog.CALL,
                        "arguments", Map.of("name", "hermit_dev__debug_trace_list", "arguments", Map.of()))));
                if (fullList.path("activeCalls").size() == 1
                        && fullList.path("activeCalls").get(0).path("waitingCount").asInt() >= 1) {
                    break;
                }
                Thread.sleep(30);
            }
            assertThat(fullList.path("engine").path("capabilityTimeoutSeconds").asInt()).isEqualTo(42);
            assertThat(fullList.path("activeCalls")).hasSize(1);
            JsonNode active = fullList.path("activeCalls").get(0);
            assertThat(active.path("conch").asText()).isEqualTo("slow_oa");
            assertThat(active.path("action").asText()).isEqualTo("slow_op");
            assertThat(active.path("account").asText()).isEqualTo("alice");
            assertThat(active.path("phase").asText()).isEqualTo("action");
            assertThat(active.path("exclusive").asBoolean()).isTrue();
            assertThat(active.path("waitingCount").asInt()).isGreaterThanOrEqualTo(1);
            // 自己发起的在途调用可见 traceId。
            assertThat(active.path("traceId").asText()).isNotBlank();

            // 另一把全权限开发 Key 可见锁争用摘要以排查排队，但看不到别人的 traceId。
            CreatedApiKey otherFullDev = server.runtime.apiKeys().create(
                    "other-full-dev", new ApiKeyScope(Set.of(), Set.of(), false, true, Set.of(), true), Actors.CONSOLE);
            String otherFullSession = server.initialize(otherFullDev.plaintext());
            JsonNode otherFullList = structured(server.rpc(otherFullDev.plaintext(), otherFullSession, 51, "tools/call", Map.of(
                    "name", McpCatalog.CALL,
                    "arguments", Map.of("name", "hermit_dev__debug_trace_list", "arguments", Map.of()))));
            assertThat(otherFullList.path("activeCalls")).hasSize(1);
            assertThat(otherFullList.path("activeCalls").get(0).path("conch").asText()).isEqualTo("slow_oa");
            assertThat(otherFullList.path("activeCalls").get(0).has("traceId")).isFalse();

            JsonNode scopedList = structured(server.rpc(scopedDev.plaintext(), scopedSession, 5, "tools/call", Map.of(
                    "name", McpCatalog.CALL,
                    "arguments", Map.of("name", "hermit_dev__debug_trace_list", "arguments", Map.of()))));
            assertThat(scopedList.path("engine").path("capabilityTimeoutSeconds").asInt()).isEqualTo(42);
            assertThat(scopedList.path("activeCalls")).isEmpty();

            releaseSlow.countDown();
            assertThat(running.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            assertThat(queued.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);

            // 3) 完成后 debug_trace_list 摘要包含 ok / timedOut / durationMs
            JsonNode afterList = structured(server.rpc(fullDev.plaintext(), fullSession, 6, "tools/call", Map.of(
                    "name", McpCatalog.CALL,
                    "arguments", Map.of("name", "hermit_dev__debug_trace_list", "arguments", Map.of("conch", "slow_oa")))));
            assertThat(afterList.path("traces").size()).isGreaterThanOrEqualTo(2);
            JsonNode latestTrace = afterList.path("traces").get(0);
            assertThat(latestTrace.path("ok").asBoolean()).isTrue();
            assertThat(latestTrace.path("timedOut").asBoolean()).isFalse();
            assertThat(latestTrace.path("durationMs").asLong()).isGreaterThanOrEqualTo(0L);
        } finally {
            releaseSlow.countDown();
            upstream.stop(0);
            pool.shutdownNow();
        }
    }

    /** 回归：只读开发 Key 不能看到 test_login 在途诊断；按 actions 授权的 Key 可见其有权调用的正式包在途动作（不泄露 traceId）。 */
    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void activeCallsEnforcesReadOnlyAndActionScopedVisibility() throws Exception {
        CountDownLatch loginEntered = new CountDownLatch(1);
        CountDownLatch releaseLogin = new CountDownLatch(1);
        CountDownLatch officialEntered = new CountDownLatch(1);
        CountDownLatch releaseOfficial = new CountDownLatch(1);
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "mcp-active-visibility");
            t.setDaemon(true);
            return t;
        });
        upstream.setExecutor(pool);
        upstream.createContext("/slow-login", exchange -> {
            loginEntered.countDown();
            try {
                releaseLogin.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            reply(exchange, 200, "{\"ok\":true}");
        });
        upstream.createContext("/official-hold", exchange -> {
            officialEntered.countDown();
            try {
                releaseOfficial.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            reply(exchange, 200, "{\"ok\":\"yes\"}");
        });
        upstream.start();
        try (Server server = Server.open(temp.resolve("active-vis"), 0)) {
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
            server.importConch("""
                    conch: local_login_oa
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.16.0
                    base_url: %s
                    title: 本地登录测试
                    description: 登录在途可见性测试
                    credentials: {}
                    auth:
                      steps:
                        - request: { method: POST, path: /slow-login }
                        - assert: { status: 200 }
                    actions:
                      ping:
                        title: 探测
                        description: 只读
                        mcp: { read_only: true }
                        steps:
                          - set: { ok: "yes" }
                        output: { ok: { type: string, description: 结果 } }
                        examples: [{ input: {}, output: { ok: yes } }]
                        notes: 测试
                        related: []
                    """.formatted(base));
            server.runtime.admin().createAccount("local_login_oa", "alice", Actors.CONSOLE);

            dev.hermit.common.model.ConchDoc officialDoc = dev.hermit.common.parse.ConchParser.parse("""
                    conch: official_oa
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.16.0
                    base_url: %s
                    title: 正式系统
                    description: 按动作授权在途可见性测试
                    credentials: {}
                    actions:
                      read_slow:
                        title: 慢只读
                        description: 阻塞只读
                        mcp: { read_only: true }
                        steps:
                          - request: { method: GET, path: /official-hold }
                          - set: { ok: "yes" }
                        output: { ok: { type: string, description: 结果 } }
                        examples: [{ input: {}, output: { ok: yes } }]
                        notes: 测试
                        related: []
                    """.formatted(base));
            server.runtime.registry().put(officialDoc, dev.hermit.crab.store.Origin.OFFICIAL);
            server.runtime.admin().createAccount(dev.hermit.crab.store.Origin.OFFICIAL, "official_oa", "bob", Actors.CONSOLE);
            server.runtime.debug().setEnabled(true, Actors.CONSOLE);

            CreatedApiKey readOnlyDev = server.runtime.admin().createApiKey(
                    "ro-dev", ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), true, true), Actors.CONSOLE);
            CreatedApiKey actionScopedDev = server.runtime.admin().createApiKey(
                    "act-dev", ApiKeyScope.explicit(false, Set.of(), Set.of(), Set.of("official_oa.read_slow"), true, true), Actors.CONSOLE);
            CreatedApiKey callerKey = server.runtime.admin().createApiKey(
                    "caller", ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), false, false), Actors.CONSOLE);

            String roSession = server.initialize(readOnlyDev.plaintext());
            String actSession = server.initialize(actionScopedDev.plaintext());
            String callerSession = server.initialize(callerKey.plaintext());

            dev.hermit.common.model.ConchDoc localDoc = server.runtime.registry()
                    .find("local_login_oa", dev.hermit.crab.store.Origin.LOCAL).orElseThrow();
            Future<?> loginTask = pool.submit(() -> server.runtime.admin().testLogin(
                    dev.hermit.crab.store.Origin.LOCAL, localDoc, "alice", "trace-login-vis", Actors.CONSOLE));
            Future<HttpResponse<String>> officialTask = pool.submit(() -> server.rpc(
                    callerKey.plaintext(), callerSession, 10, "tools/call",
                    Map.of("name", McpCatalog.CALL, "arguments", Map.of("name", "official_oa__read_slow", "arguments", Map.of()))));

            assertThat(loginEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(officialEntered.await(5, TimeUnit.SECONDS)).isTrue();

            // 只读开发 Key 不应看到 test_login（无具体只读动作），但可见只读 official_oa__read_slow（无 traceId）。
            JsonNode roList = structured(server.rpc(readOnlyDev.plaintext(), roSession, 2, "tools/call", Map.of(
                    "name", McpCatalog.CALL,
                    "arguments", Map.of("name", "hermit_dev__debug_trace_list", "arguments", Map.of()))));
            assertThat(roList.path("activeCalls")).hasSize(1);
            assertThat(roList.path("activeCalls").get(0).path("conch").asText()).isEqualTo("official_oa");
            assertThat(roList.path("activeCalls").get(0).path("action").asText()).isEqualTo("read_slow");
            assertThat(roList.path("activeCalls").get(0).has("traceId")).isFalse();

            // 仅按 actions=["official_oa.read_slow"] 授权的 Key 同样可见 official_oa__read_slow，看不到 local_login_oa，且无 traceId。
            JsonNode actList = structured(server.rpc(actionScopedDev.plaintext(), actSession, 3, "tools/call", Map.of(
                    "name", McpCatalog.CALL,
                    "arguments", Map.of("name", "hermit_dev__debug_trace_list", "arguments", Map.of()))));
            assertThat(actList.path("activeCalls")).hasSize(1);
            assertThat(actList.path("activeCalls").get(0).path("conch").asText()).isEqualTo("official_oa");
            assertThat(actList.path("activeCalls").get(0).path("action").asText()).isEqualTo("read_slow");
            assertThat(actList.path("activeCalls").get(0).has("traceId")).isFalse();

            releaseLogin.countDown();
            releaseOfficial.countDown();
            loginTask.get(5, TimeUnit.SECONDS);
            assertThat(officialTask.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        } finally {
            releaseLogin.countDown();
            releaseOfficial.countDown();
            upstream.stop(0);
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void mcpDriverWriteToolIdempotencyReplayPreservesRawContentAndUpstreamToolError() throws Exception {
        AtomicInteger createHits = new AtomicInteger();
        AtomicInteger failHits = new AtomicInteger();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/mcp", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = ApiJson.tree(body);
            String method = req.path("method").asText();
            JsonNode id = req.get("id");
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            if ("initialize".equals(method)) {
                exchange.getResponseHeaders().add("Mcp-Session-Id", "up-sess-1");
                reply(exchange, 200, ApiJson.write(Map.of(
                        "jsonrpc", "2.0",
                        "id", id,
                        "result", Map.of(
                                "protocolVersion", "2025-11-25",
                                "capabilities", Map.of("tools", Map.of()),
                                "serverInfo", Map.of("name", "mock-up", "version", "1.0")))));
                return;
            }
            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if ("tools/call".equals(method)) {
                String toolName = req.path("params").path("name").asText();
                if ("create_ticket".equals(toolName)) {
                    int n = createHits.incrementAndGet();
                    reply(exchange, 200, ApiJson.write(Map.of(
                            "jsonrpc", "2.0",
                            "id", id,
                            "result", Map.of(
                                    "content", List.of(Map.of("type", "text", "text", "ticket #" + n)),
                                    "isError", false))));
                    return;
                }
                if ("bad_ticket".equals(toolName)) {
                    int n = failHits.incrementAndGet();
                    reply(exchange, 200, ApiJson.write(Map.of(
                            "jsonrpc", "2.0",
                            "id", id,
                            "result", Map.of(
                                    "content", List.of(Map.of("type", "text", "text", "invalid dept #" + n)),
                                    "isError", true))));
                    return;
                }
            }
            reply(exchange, 404, "{}");
        });
        upstream.start();
        try (Server server = Server.open(temp.resolve("mcp-driver-idem"), 0)) {
            int port = upstream.getAddress().getPort();
            String mcpYaml = """
                    conch: ticket_mcp
                    version: 1.0.0
                    driver: mcp
                    min_crab_version: 1.17.0
                    title: 工单 MCP
                    description: 上游 MCP 幂等回放测试
                    upstream:
                      url: http://127.0.0.1:%d/mcp
                      transport: streamable_http
                      auth: { type: headers }
                      headers: {}
                    credentials: {}
                    actions:
                      create_ticket:
                        tool: create_ticket
                        title: 创建工单
                        description: 创建一张工单
                        mcp: { expose: true, destructive: false }
                        input_schema:
                          type: object
                          properties:
                            title: { type: string }
                          required: [title]
                        notes: 测试
                        related: []
                      bad_ticket:
                        tool: bad_ticket
                        title: 失败工单
                        description: 触发上游工具错误
                        mcp: { expose: true, destructive: false }
                        input_schema:
                          type: object
                          properties:
                            dept: { type: string }
                          required: [dept]
                        notes: 测试
                        related: []
                    """.formatted(port);
            server.importConch(mcpYaml);
            server.runtime.admin().createAccount("ticket_mcp", "alice", Actors.CONSOLE);
            CreatedApiKey key = server.runtime.admin().createApiKey(
                    "caller", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CONSOLE);
            String session = server.initialize(key.plaintext());

            // 1) 成功无 structuredContent 的 MCP 工具首次与回放：保持 content 原形态 + 回放附注，不伪造 structuredContent
            HttpResponse<String> r1 = server.rpc(key.plaintext(), session, 2, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of(
                            "name", "ticket_mcp__create_ticket",
                            "arguments", Map.of("title", "hello"),
                            "idempotencyKey", "mcp-k-1")));
            JsonNode res1 = ApiJson.tree(r1.body()).path("result");
            assertThat(res1.path("isError").asBoolean()).isFalse();
            assertThat(res1.path("content").get(0).path("text").asText()).isEqualTo("ticket #1");
            assertThat(res1.has("structuredContent")).isFalse();

            HttpResponse<String> r2 = server.rpc(key.plaintext(), session, 3, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of(
                            "name", "ticket_mcp__create_ticket",
                            "arguments", Map.of("title", "hello"),
                            "idempotencyKey", "mcp-k-1")));
            assertThat(createHits.get()).isEqualTo(1);
            assertThat(r2.headers().firstValue("Idempotent-Replayed")).contains("true");
            JsonNode res2 = ApiJson.tree(r2.body()).path("result");
            assertThat(res2.path("isError").asBoolean()).isFalse();
            assertThat(res2.has("structuredContent")).isFalse();
            assertThat(res2.path("content")).hasSize(2);
            assertThat(res2.path("content").get(0).path("text").asText()).isEqualTo("ticket #1");
            assertThat(res2.path("content").get(1).path("text").asText()).contains("幂等回放");

            // 2) 上游工具级错误（isError=true）回放：保持 upstreamToolError=true、replayed=true 与原始 content
            HttpResponse<String> e1 = server.rpc(key.plaintext(), session, 4, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of(
                            "name", "ticket_mcp__bad_ticket",
                            "arguments", Map.of("dept", "unknown"),
                            "idempotencyKey", "mcp-err-1")));
            JsonNode errRes1 = ApiJson.tree(e1.body()).path("result");
            assertThat(errRes1.path("isError").asBoolean()).isTrue();
            assertThat(errRes1.path("structuredContent").path("error").path("upstreamToolError").asBoolean()).isTrue();
            assertThat(errRes1.path("content").get(0).path("text").asText()).isEqualTo("invalid dept #1");
            assertThat(errRes1.path("content").get(1).path("text").asText())
                    .isEqualTo(McpCalls.FAILURE_SAVED_UNDER_KEY_HINT);

            HttpResponse<String> e2 = server.rpc(key.plaintext(), session, 5, "tools/call", Map.of(
                    "name", McpCatalog.CALL_WRITE,
                    "arguments", Map.of(
                            "name", "ticket_mcp__bad_ticket",
                            "arguments", Map.of("dept", "unknown"),
                            "idempotencyKey", "mcp-err-1")));
            assertThat(failHits.get()).isEqualTo(1);
            assertThat(e2.headers().firstValue("Idempotent-Replayed")).contains("true");
            JsonNode errRes2 = ApiJson.tree(e2.body()).path("result");
            assertThat(errRes2.path("isError").asBoolean()).isTrue();
            assertThat(errRes2.path("structuredContent").path("error").path("upstreamToolError").asBoolean()).isTrue();
            assertThat(errRes2.path("structuredContent").path("error").path("replayed").asBoolean()).isTrue();
            assertThat(errRes2.path("content").get(0).path("text").asText()).isEqualTo("invalid dept #1");
            assertThat(errRes2.path("content").get(1).path("text").asText()).contains("更换新的 idempotencyKey");
        } finally {
            upstream.stop(0);
        }
    }

    private static String mailConch(String base) {
        return """
                conch: mail_sys
                version: 1.0.0
                driver: http
                min_crab_version: 1.16.0
                base_url: %s
                title: 邮件系统
                description: 幂等键测试系统
                credentials: {}
                actions:
                  ping:
                    title: 状态
                    description: 只读查询
                    mcp: { read_only: true }
                    steps:
                      - set: { ok: "yes" }
                    output: { ok: { type: string, description: 结果 } }
                    examples: [{ input: {}, output: { ok: yes } }]
                    notes: 测试
                    related: []
                  mark_read:
                    title: 标记已读
                    description: 把收件箱标记为已读
                    method: GET
                    steps:
                      - set: { ok: "yes" }
                    output: { ok: { type: string, description: 结果 } }
                    examples: [{ input: {}, output: { ok: yes } }]
                    notes: 测试
                    related: []
                  send:
                    title: 发送邮件
                    description: 发送一封业务邮件
                    method: POST
                    input:
                      to: { type: string, required: true, description: 收件人 }
                      subject: { type: string, required: true, description: 主题 }
                    steps:
                      - request: { method: POST, path: /send, json: { to: "{{input.to}}", subject: "{{input.subject}}" } }
                      - extract: { seq: { jsonpath: "$.seq" }, echo: { jsonpath: "$.echo" } }
                    output:
                      seq: { type: integer, description: 序号, value: "{{seq}}" }
                      echo: { type: string, description: 回显 }
                    examples: [{ input: { to: a@b.c, subject: hi }, output: { seq: 1, echo: "{}" } }]
                    notes: 测试
                    related: []
                  purge:
                    title: 清空回收站
                    description: 不可撤回清空
                    method: POST
                    mcp: { destructive: true }
                    input:
                      folder: { type: string, required: true, description: 目录 }
                    steps:
                      - request: { method: POST, path: /purge, json: { folder: "{{input.folder}}" } }
                      - extract: { purged: { jsonpath: "$.purged" } }
                    output:
                      purged: { type: integer, description: 次数 }
                    examples: [{ input: { folder: trash }, output: { purged: 1 } }]
                    notes: 测试
                    related: []
                  custom_key:
                    title: 自带幂等参数
                    description: 测试业务入参名冲突时改用 _idempotency_key
                    method: POST
                    input:
                      idempotencyKey: { type: string, required: true, description: 上游自带参数 }
                    steps:
                      - request: { method: POST, path: /custom, json: { k: "{{input.idempotencyKey}}" } }
                      - extract: { seq: { jsonpath: "$.seq" }, bizKey: { jsonpath: "$.bizKey" } }
                    output:
                      seq: { type: integer, description: 序号 }
                      bizKey: { type: string, description: 业务键 }
                    examples: [{ input: { idempotencyKey: x }, output: { seq: 1, bizKey: "{}" } }]
                    notes: 测试
                    related: []
                """.formatted(base);
    }

    private static JsonNode tool(JsonNode tools, String name) {
        for (JsonNode t : tools) {
            if (name.equals(t.path("name").asText())) {
                return t;
            }
        }
        throw new AssertionError("tool not found: " + name);
    }

    private static JsonNode structured(HttpResponse<String> response) {
        JsonNode root = ApiJson.tree(response.body()).path("result");
        assertThat(root.path("isError").asBoolean(false)).as(response.body()).isFalse();
        return root.path("structuredContent");
    }

    private static JsonNode toolError(HttpResponse<String> response) {
        JsonNode root = ApiJson.tree(response.body()).path("result");
        assertThat(root.path("isError").asBoolean(false)).as(response.body()).isTrue();
        return root.path("structuredContent").path("error");
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        } finally {
            exchange.close();
        }
    }

    private static final class Server implements AutoCloseable {
        final CrabRuntime runtime;
        final CrabHttpServer http;
        final HttpClient client = HttpClient.newHttpClient();

        private Server(CrabRuntime runtime, CrabHttpServer http) {
            this.runtime = runtime;
            this.http = http;
        }

        static Server open(Path home, int directLimit) {
            CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0).withMcpDirectLimit(directLimit);
            CrabRuntime runtime = CrabRuntime.open(new CrabPaths(home), config, name -> null);
            CrabHttpServer http = new CrabHttpServer(runtime);
            http.start();
            return new Server(runtime, http);
        }

        void importConch(String yaml) {
            runtime.localConches().importBytes(yaml.getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
        }

        String initialize(String apiKey) throws Exception {
            HttpResponse<String> resp = post(apiKey, null, Map.of(
                    "jsonrpc", "2.0",
                    "id", 1,
                    "method", "initialize",
                    "params", Map.of(
                            "protocolVersion", "2025-11-25",
                            "capabilities", Map.of(),
                            "clientInfo", Map.of("name", "test", "version", "1"))));
            assertThat(resp.statusCode()).as(resp.body()).isEqualTo(200);
            return resp.headers().firstValue("Mcp-Session-Id").orElseThrow();
        }

        HttpResponse<String> rpc(String apiKey, String session, int id, String method, Map<String, Object> params) throws Exception {
            LinkedHashMap<String, Object> body = new LinkedHashMap<>();
            body.put("jsonrpc", "2.0");
            body.put("id", id);
            body.put("method", method);
            if (params != null) {
                body.put("params", params);
            }
            return post(apiKey, session, body);
        }

        private HttpResponse<String> post(String apiKey, String session, Map<String, Object> body) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http.port() + "/mcp"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("Authorization", "Bearer " + apiKey);
            if (session != null) {
                req.header("Mcp-Session-Id", session);
            }
            req.POST(HttpRequest.BodyPublishers.ofString(ApiJson.write(body), StandardCharsets.UTF_8));
            return client.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }

        @Override
        public void close() {
            http.close();
            runtime.close();
        }
    }
}
