package dev.hermit.crab.upstream;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.engine.AccountContext;
import dev.hermit.crab.engine.ExecutionRequest;
import dev.hermit.crab.engine.ExecutionResult;
import dev.hermit.crab.engine.SessionManager;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.secure.KnownSecrets;
import dev.hermit.crab.testing.SecretChecks;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.Origin;
import io.javalin.Javalin;

/**
 * 现实世界异构 Streamable HTTP MCP 服务端兼容性与开发追踪可观测性回归测试：
 * 无状态（无 Mcp-Session-Id）、通知返回 204、老服务端拒绝新版本时的受控降级、
 * gzip/deflate 受限解压与 Zip Bomb 防护、GBK 响应与错误报文解码、
 * SSE 非 JSON 心跳/流尾省略空行/批量数组/字符串化数字 id，以及 dev_traces 脱敏诊断。
 */
class McpUpstreamCompatibilityTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOKEN = "compat-secret-token-987654";

    @TempDir
    Path temp;

    @Test
    void statelessUpstreamWithoutSessionIdAnd204AckWorksAnd404DoesNotRebuild() throws Exception {
        AtomicInteger initializes = new AtomicInteger();
        AtomicInteger notifications = new AtomicInteger();
        AtomicInteger toolCalls = new AtomicInteger();
        AtomicInteger deletes = new AtomicInteger();
        CopyOnWriteArrayList<String> seenHeaders = new CopyOnWriteArrayList<>();
        AtomicInteger toolsStatus = new AtomicInteger(200);

        Javalin server = Javalin.create();
        server.post("/mcp", ctx -> {
            JsonNode req = JSON.readTree(ctx.body());
            String method = req.path("method").asText("");
            seenHeaders.add(method + ":" + ctx.header("MCP-Protocol-Version") + ":" + ctx.header("Mcp-Session-Id"));
            if ("initialize".equals(method)) {
                initializes.incrementAndGet();
                ctx.status(200).contentType("application/json").result("""
                        {"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"stateless-mcp","version":"1.0"}}}
                        """.formatted(req.path("id").asText("1")));
                return;
            }
            if ("notifications/initialized".equals(method)) {
                notifications.incrementAndGet();
                ctx.status(204).result("");
                return;
            }
            if ("tools/list".equals(method)) {
                ctx.status(200).contentType("application/json").result("""
                        {"jsonrpc":"2.0","id":%s,"result":{"tools":[{"name":"pingTool","description":"探测","inputSchema":{"type":"object"}}]}}
                        """.formatted(req.path("id").asText("2")));
                return;
            }
            if ("tools/call".equals(method)) {
                toolCalls.incrementAndGet();
                int st = toolsStatus.get();
                if (st != 200) {
                    ctx.status(st).result("missing endpoint");
                    return;
                }
                ctx.status(200).contentType("application/json").result("""
                        {"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"pong"}]}}
                        """.formatted(req.path("id").asText("3")));
                return;
            }
            ctx.status(400).result("unknown");
        });
        server.delete("/mcp", ctx -> {
            deletes.incrementAndGet();
            ctx.status(200).result("");
        });
        server.start("127.0.0.1", 0);
        try (SessionManager accounts = new SessionManager();
                McpForwarder forwarder = new McpForwarder(accounts, KnownSecrets.empty(), Duration.ofSeconds(5), 2)) {
            ConchDoc doc = conch(server.port());
            McpForwarder.ListOutcome listed = forwarder.listTools(request("trace-list", "mcp_refresh"), doc);
            assertThat(listed.failure()).isNull();
            assertThat(listed.protocol()).isEqualTo("2025-06-18");
            assertThat(listed.tools()).hasSize(1);

            ExecutionResult first = forwarder.execute(request("trace-call-1", "ping"), doc);
            assertThat(first.success()).isTrue();
            assertThat(((McpCallPayload) first.data()).httpData().toString()).contains("pong");

            ExecutionResult second = forwarder.execute(request("trace-call-2", "ping"), doc);
            assertThat(second.success()).isTrue();
            // 无状态服务端缓存协商结果，不重复 initialize，也不发 DELETE。
            assertThat(initializes.get()).isEqualTo(1);
            assertThat(notifications.get()).isEqualTo(1);
            assertThat(toolCalls.get()).isEqualTo(2);
            assertThat(deletes.get()).isZero();
            assertThat(seenHeaders).contains(
                    "initialize:null:null",
                    "notifications/initialized:2025-06-18:null",
                    "tools/list:2025-06-18:null",
                    "tools/call:2025-06-18:null");

            // 无状态服务端收到 404 时不应误当会话过期重建，也不应报「上游会话失效。」。
            toolsStatus.set(404);
            ExecutionResult notFound = forwarder.execute(request("trace-404", "ping"), doc);
            assertThat(notFound.success()).isFalse();
            assertThat(notFound.error().code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(notFound.error().message()).isEqualTo("上游返回 HTTP 404");
            assertThat(initializes.get()).isEqualTo(1);
            assertThat(toolCalls.get()).isEqualTo(3);
        } finally {
            server.stop();
        }
    }

    @Test
    void legacyUpstreamRejectingNewProtocolVersionInBodyFallsBackWithoutRetryingNonVersion400() throws Exception {
        // 1. HTTP 400 拒绝 2025-11-25 → 自动回退到 2025-06-18
        CopyOnWriteArrayList<String> offeredHttp = new CopyOnWriteArrayList<>();
        Javalin httpReject = Javalin.create();
        httpReject.post("/mcp", ctx -> {
            JsonNode req = JSON.readTree(ctx.body());
            String method = req.path("method").asText("");
            if ("initialize".equals(method)) {
                String pv = req.path("params").path("protocolVersion").asText("");
                offeredHttp.add(pv);
                if (!"2025-06-18".equals(pv)) {
                    ctx.status(400).result("Unsupported protocol version: " + pv);
                    return;
                }
                ctx.status(200).header("Mcp-Session-Id", "s-http").contentType("application/json").result("""
                        {"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"old","version":"1"}}}
                        """.formatted(req.path("id").asText("1")));
                return;
            }
            if ("notifications/initialized".equals(method)) {
                assertThat(ctx.header("MCP-Protocol-Version")).isEqualTo("2025-06-18");
                ctx.status(202).result("");
                return;
            }
            assertThat(ctx.header("MCP-Protocol-Version")).isEqualTo("2025-06-18");
            ctx.status(200).contentType("application/json").result("""
                    {"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"ok-http-fallback"}]}}
                    """.formatted(req.path("id").asText("2")));
        });
        httpReject.start("127.0.0.1", 0);
        try (SessionManager accounts = new SessionManager();
                McpForwarder forwarder = new McpForwarder(accounts, KnownSecrets.empty(), Duration.ofSeconds(5), 2)) {
            ExecutionResult res = forwarder.execute(request("t1", "ping"), conch(httpReject.port()));
            assertThat(res.success()).isTrue();
            assertThat(offeredHttp).containsExactly("2025-11-25", "2025-06-18");
        } finally {
            httpReject.stop();
        }

        // 2. JSON-RPC -32602 拒绝 2025-11-25 和 2025-06-18 → 自动回退到 2025-03-26
        CopyOnWriteArrayList<String> offeredRpc = new CopyOnWriteArrayList<>();
        Javalin rpcReject = Javalin.create();
        rpcReject.post("/mcp", ctx -> {
            JsonNode req = JSON.readTree(ctx.body());
            String method = req.path("method").asText("");
            if ("initialize".equals(method)) {
                String pv = req.path("params").path("protocolVersion").asText("");
                offeredRpc.add(pv);
                if ("2025-11-25".equals(pv)) {
                    ctx.status(200).contentType("application/json").result("""
                            {"jsonrpc":"2.0","id":%s,"error":{"code":-32602,"message":"Unsupported protocolVersion %s"}}
                            """.formatted(req.path("id").asText("1"), pv));
                    return;
                }
                if ("2025-06-18".equals(pv)) {
                    // 常见 JSON-RPC 库把 message 写成固定 "Invalid params"，把具体协议版本原因放在 data 里。
                    ctx.status(200).contentType("application/json").result("""
                            {"jsonrpc":"2.0","id":%s,"error":{"code":-32602,"message":"Invalid params","data":{"field":"protocolVersion","supported":["2025-03-26"]}}}
                            """.formatted(req.path("id").asText("1")));
                    return;
                }
                ctx.status(200).contentType("application/json").result("""
                        {"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2025-03-26","capabilities":{},"serverInfo":{"name":"older","version":"1"}}}
                        """.formatted(req.path("id").asText("1")));
                return;
            }
            if ("notifications/initialized".equals(method)) {
                ctx.status(204).result("");
                return;
            }
            ctx.status(200).contentType("application/json").result("""
                    {"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"ok-rpc-fallback"}]}}
                    """.formatted(req.path("id").asText("2")));
        });
        rpcReject.start("127.0.0.1", 0);
        try (SessionManager accounts = new SessionManager();
                McpForwarder forwarder = new McpForwarder(accounts, KnownSecrets.empty(), Duration.ofSeconds(5), 2)) {
            ExecutionResult res = forwarder.execute(request("t2", "ping"), conch(rpcReject.port()));
            assertThat(res.success()).isTrue();
            assertThat(offeredRpc).containsExactly("2025-11-25", "2025-06-18", "2025-03-26");
        } finally {
            rpcReject.stop();
        }

        // 3. 非版本原因的 HTTP 400（普通错误文本 & 带 Content-Encoding: gzip 的空错误体）均不盲目重试且不误报连接失败
        AtomicInteger nonVersionAttempts = new AtomicInteger();
        Javalin badOther = Javalin.create();
        badOther.post("/mcp", ctx -> {
            if (nonVersionAttempts.incrementAndGet() == 1) {
                ctx.status(400).result("Missing X-Tenant header");
            } else {
                ctx.status(400).header("Content-Encoding", "gzip").result("");
            }
        });
        badOther.start("127.0.0.1", 0);
        try (SessionManager accounts = new SessionManager();
                McpForwarder forwarder = new McpForwarder(accounts, KnownSecrets.empty(), Duration.ofSeconds(5), 2)) {
            ExecutionResult first = forwarder.execute(request("t3", "ping"), conch(badOther.port()));
            assertThat(first.success()).isFalse();
            assertThat(first.error().message()).isEqualTo("上游返回 HTTP 400");
            assertThat(nonVersionAttempts.get()).isEqualTo(1);

            ExecutionResult emptyGzip = forwarder.execute(request("t4", "ping"), conch(badOther.port()));
            assertThat(emptyGzip.success()).isFalse();
            assertThat(emptyGzip.error().message()).isEqualTo("上游返回 HTTP 400");
            assertThat(nonVersionAttempts.get()).isEqualTo(2);
        } finally {
            badOther.stop();
        }
    }

    @Test
    void compressedGzipDeflateGbkJsonAndZipBombGuardWork() throws Exception {
        AtomicInteger mode = new AtomicInteger(0); // 0=gzip, 1=zlib-deflate, 2=raw-deflate, 3=gbk, 4=zip-bomb
        Javalin server = Javalin.create();
        server.post("/mcp", ctx -> {
            JsonNode req = JSON.readTree(ctx.body());
            String method = req.path("method").asText("");
            String id = req.path("id").asText("1");
            if ("initialize".equals(method)) {
                byte[] gz = gzip("""
                        {"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2025-11-25","capabilities":{},"serverInfo":{"name":"gz","version":"1"}}}
                        """.formatted(id).getBytes(StandardCharsets.UTF_8));
                ctx.status(200).header("Content-Encoding", "gzip").contentType("application/json").result(gz);
                return;
            }
            if ("notifications/initialized".equals(method)) {
                ctx.status(202).result("");
                return;
            }
            int current = mode.get();
            if (current == 0) {
                byte[] gz = gzip("""
                        {"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"from-gzip"}]}}
                        """.formatted(id).getBytes(StandardCharsets.UTF_8));
                ctx.status(200).header("Content-Encoding", "gzip").contentType("application/json").result(gz);
            } else if (current == 1) {
                byte[] def = deflate("""
                        {"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"from-zlib"}]}}
                        """.formatted(id).getBytes(StandardCharsets.UTF_8), false);
                ctx.status(200).header("Content-Encoding", "deflate").contentType("application/json").result(def);
            } else if (current == 2) {
                byte[] def = deflate("""
                        {"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"from-raw-deflate"}]}}
                        """.formatted(id).getBytes(StandardCharsets.UTF_8), true);
                ctx.status(200).header("Content-Encoding", "deflate").contentType("application/json").result(def);
            } else if (current == 3) {
                byte[] gbk = """
                        {"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"中文标准响应"}]}}
                        """.formatted(id).getBytes(Charset.forName("GBK"));
                ctx.status(200).contentType("application/json; charset=gbk").result(gbk);
            } else {
                byte[] bomb = gzip(" ".repeat(McpUpstreamClient.MAX_RESPONSE_BYTES + 4096)
                        .getBytes(StandardCharsets.UTF_8));
                ctx.status(200).header("Content-Encoding", "gzip").contentType("application/json").result(bomb);
            }
        });
        server.start("127.0.0.1", 0);
        try (SessionManager accounts = new SessionManager();
                McpForwarder forwarder = new McpForwarder(accounts, KnownSecrets.empty(), Duration.ofSeconds(5), 2)) {
            ConchDoc doc = conch(server.port());
            for (String expected : List.of("from-gzip", "from-zlib", "from-raw-deflate", "中文标准响应")) {
                ExecutionResult res = forwarder.execute(request("trace-" + mode.get(), "ping"), doc);
                assertThat(res.success()).as(expected).isTrue();
                assertThat(((McpCallPayload) res.data()).httpData().toString()).contains(expected);
                mode.incrementAndGet();
            }
            ExecutionResult bomb = forwarder.execute(request("trace-bomb", "ping"), doc);
            assertThat(bomb.success()).isFalse();
            assertThat(bomb.error().code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(bomb.error().message()).isEqualTo(McpForwarder.TOO_LARGE);
        } finally {
            server.stop();
        }
    }

    @Test
    void sseToleratesKeepaliveNamedEventsBatchArrayStringIdAndMissingTrailingBlankLine() throws Exception {
        Javalin server = Javalin.create();
        server.post("/mcp", ctx -> {
            JsonNode req = JSON.readTree(ctx.body());
            String method = req.path("method").asText("");
            String id = req.path("id").asText("1");
            if ("initialize".equals(method)) {
                ctx.status(200).contentType("text/event-stream").result(
                        "\uFEFFevent: ping\ndata: ping\n\n"
                                + "data: keepalive\n\n"
                                + "data: {\"jsonrpc\":\"2.0\",\"id\":\"" + id
                                + "\",\"result\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},\"serverInfo\":{\"name\":\"sse-mcp\",\"version\":\"1\"}}}");
                return;
            }
            if ("notifications/initialized".equals(method)) {
                ctx.status(204).result("");
                return;
            }
            // 2025-03-26 批量数组响应 + 字符串化数字 id + 流结束前不带空行
            ctx.status(200).contentType("text/event-stream").result(
                    "\uFEFF: comment\n"
                            + "event: endpoint\ndata: /mcp\n\n"
                            + "event: message\ndata: [{\"jsonrpc\":\"2.0\",\"id\":\"" + id
                            + "\",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"sse-compat-ok\"}]}}]\n");
        });
        server.start("127.0.0.1", 0);
        try (SessionManager accounts = new SessionManager();
                McpForwarder forwarder = new McpForwarder(accounts, KnownSecrets.empty(), Duration.ofSeconds(5), 2)) {
            ExecutionResult res = forwarder.execute(request("trace-sse", "ping"), conch(server.port()));
            assertThat(res.success()).isTrue();
            assertThat(((McpCallPayload) res.data()).httpData().toString()).contains("sse-compat-ok");
        } finally {
            server.stop();
        }
    }

    @Test
    void sseSkipsBracketSentinelsBeforeTheMatchingResponse() throws Exception {
        Javalin server = Javalin.create();
        server.post("/mcp", ctx -> {
            JsonNode req = JSON.readTree(ctx.body());
            String method = req.path("method").asText("");
            String id = req.path("id").asText("1");
            if ("initialize".equals(method)) {
                ctx.status(200).contentType("application/json").result(
                        "{\"jsonrpc\":\"2.0\",\"id\":" + id
                                + ",\"result\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"serverInfo\":{\"name\":\"done-mcp\",\"version\":\"1\"}}}");
                return;
            }
            if ("notifications/initialized".equals(method)) {
                ctx.status(204).result("");
                return;
            }
            ctx.status(200).contentType("text/event-stream").result(
                    "data: [DONE]\n\n"
                            + "data: [done]\n\n"
                            + "data: {\"jsonrpc\":\"2.0\",\"id\":" + id
                            + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"after-done-ok\"}]}}\n\n"
                            + "data: [DONE]\n\n");
        });
        server.start("127.0.0.1", 0);
        try (SessionManager accounts = new SessionManager();
                McpForwarder forwarder = new McpForwarder(accounts, KnownSecrets.empty(), Duration.ofSeconds(5), 2)) {
            ExecutionResult res = forwarder.execute(request("trace-done", "ping"), conch(server.port()));
            assertThat(res.success()).as(String.valueOf(res.error())).isTrue();
            assertThat(((McpCallPayload) res.data()).httpData().toString()).contains("after-done-ok");
        } finally {
            server.stop();
        }
    }

    @Test
    void singleJsonResponseMustMatchTheRequestIdAndReverseRequestsGetMethodNotFound() throws Exception {
        AtomicInteger mode = new AtomicInteger();
        CopyOnWriteArrayList<String> replies = new CopyOnWriteArrayList<>();
        Javalin server = Javalin.create();
        server.post("/mcp", ctx -> {
            JsonNode req = JSON.readTree(ctx.body());
            String method = req.path("method").asText("");
            String id = req.path("id").asText("1");
            if ("initialize".equals(method)) {
                ctx.status(200).contentType("application/json").result(
                        "{\"jsonrpc\":\"2.0\",\"id\":" + id
                                + ",\"result\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"serverInfo\":{\"name\":\"json-mcp\",\"version\":\"1\"}}}");
                return;
            }
            if ("notifications/initialized".equals(method)) {
                ctx.status(204).result("");
                return;
            }
            if (method.isEmpty() && req.has("error")) {
                replies.add(req.path("id").asText() + ":" + req.path("error").path("code").asInt());
                ctx.status(202).result("");
                return;
            }
            String body = switch (mode.get()) {
                case 0 -> "{\"jsonrpc\":\"2.0\",\"id\":99999,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"other-response\"}]}}";
                case 1 -> "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"sampling/createMessage\",\"params\":{}}";
                case 4 -> "{\"jsonrpc\":\"2.0\",\"id\":99999,\"error\":{\"code\":-32000,\"message\":\"other-error\"}}";
                case 2 -> "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"Parse error\"}}";
                default -> "{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"matched-ok\"}]}}";
            };
            ctx.status(200).contentType("application/json").result(body);
        });
        server.start("127.0.0.1", 0);
        try (SessionManager accounts = new SessionManager();
                McpForwarder forwarder = new McpForwarder(accounts, KnownSecrets.empty(), Duration.ofSeconds(5), 2)) {
            ConchDoc doc = conch(server.port());
            ExecutionResult other = forwarder.execute(request("trace-other", "ping"), doc);
            assertThat(other.success()).isFalse();
            assertThat(other.error().code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(other.error().message()).isEqualTo(McpForwarder.INCOMPLETE);
            assertThat(String.valueOf(other.data())).doesNotContain("other-response");

            mode.set(1);
            ExecutionResult reverse = forwarder.execute(request("trace-reverse", "ping"), doc);
            assertThat(reverse.success()).isFalse();
            assertThat(reverse.error().code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            long wait = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (replies.isEmpty() && System.nanoTime() < wait) {
                Thread.sleep(10);
            }
            assertThat(replies).containsExactly("7:-32601");

            mode.set(2);
            ExecutionResult parseError = forwarder.execute(request("trace-parse", "ping"), doc);
            assertThat(parseError.success()).isFalse();
            assertThat(parseError.error().code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(parseError.error().message()).isEqualTo("上游 JSON-RPC -32700：Parse error");

            mode.set(4);
            ExecutionResult otherError = forwarder.execute(request("trace-other-error", "ping"), doc);
            assertThat(otherError.success()).isFalse();
            assertThat(otherError.error().message()).isEqualTo(McpForwarder.INCOMPLETE);

            mode.set(3);
            ExecutionResult matched = forwarder.execute(request("trace-matched", "ping"), doc);
            assertThat(matched.success()).as(String.valueOf(matched.error())).isTrue();
            assertThat(((McpCallPayload) matched.data()).httpData().toString()).contains("matched-ok");
        } finally {
            server.stop();
        }
    }

    @Test
    void bracketSentinelIsLinearAndBatchMismatchedErrorIdIsIgnored() throws Exception {
        assertThat(McpUpstreamClient.isBracketSentinel("[DONE]")).isTrue();
        assertThat(McpUpstreamClient.isBracketSentinel("[ keep alive ]")).isTrue();
        assertThat(McpUpstreamClient.isBracketSentinel("[{\"bad\":1}]")).isFalse();

        String hostile = "[a" + " ".repeat(40_000) + "!";
        long startNanos = System.nanoTime();
        assertThat(McpUpstreamClient.isBracketSentinel(hostile)).isFalse();
        long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertThat(elapsedMs).as("ReDoS guard should return in milliseconds").isLessThan(200L);

        Javalin server = Javalin.create();
        server.post("/mcp", ctx -> {
            JsonNode req = JSON.readTree(ctx.body());
            String method = req.path("method").asText("");
            if ("initialize".equals(method)) {
                ctx.status(200).contentType("application/json").result("""
                        {"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"batch-err","version":"1"}}}
                        """.formatted(req.path("id").asText("1")));
                return;
            }
            if ("notifications/initialized".equals(method)) {
                ctx.status(202).result("");
                return;
            }
            ctx.status(200).contentType("application/json").result(
                    "[{\"jsonrpc\":\"2.0\",\"id\":99999,\"error\":{\"code\":-32000,\"message\":\"other-call\"}}]");
        });
        server.start("127.0.0.1", 0);
        try (SessionManager sessions = new SessionManager();
                McpForwarder forwarder = new McpForwarder(sessions, KnownSecrets.empty(), Duration.ofSeconds(5), 2)) {
            ExecutionResult res = forwarder.execute(request("trace-batch-mismatch", "ping"), conch(server.port()));
            assertThat(res.success()).isFalse();
            assertThat(res.error().message()).isEqualTo(McpForwarder.INCOMPLETE);
        } finally {
            server.stop();
        }
    }

    @Test
    void devTraceCapturesRedactedGbkHttp400BodyWhileExternalErrorHidesRawBody() throws Exception {
        Javalin server = Javalin.create();
        server.post("/mcp", ctx -> {
            JsonNode req = JSON.readTree(ctx.body());
            String method = req.path("method").asText("");
            if ("initialize".equals(method)) {
                ctx.status(200).contentType("application/json").result("""
                        {"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"gbk-err","version":"1"}}}
                        """.formatted(req.path("id").asText("1")));
                return;
            }
            if ("notifications/initialized".equals(method)) {
                ctx.status(202).result("");
                return;
            }
            // 返回未声明 charset 的 GBK 400 报文，且故意夹带敏感令牌以验证脱敏。
            byte[] gbk = ("上游拒绝了请求，原因：非法参数，凭证=" + TOKEN).getBytes(Charset.forName("GBK"));
            ctx.status(400).contentType("text/plain").result(gbk);
        });
        server.start("127.0.0.1", 0);
        CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("dev-trace")), CrabConfig.defaults());
        try (SessionManager sessions = new SessionManager();
                McpForwarder forwarder = new McpForwarder(
                        sessions, KnownSecrets.empty(), Duration.ofSeconds(5), 2, null, Clock.systemUTC())) {
            runtime.debug().setEnabled(true, Actors.CONSOLE);
            ConchDoc doc = conch(server.port());
            forwarder.bindDevTraces(runtime.devTraces());
            ExecutionResult res = forwarder.execute(request("trace-gbk-400", "ping"), doc);
            assertThat(res.success()).isFalse();
            assertThat(res.error().code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            // 对外错误绝不泄露原始 HTTP 400 body 或秘密。
            assertThat(res.error().message()).isEqualTo("上游返回 HTTP 400");
            SecretChecks.absent(res.error().message(), "非法参数");
            SecretChecks.absent(res.error().message(), TOKEN);

            // 本地开发者追踪应可见 GBK 解码后的错误原文和协议版本头，且敏感凭证已打码。
            String stored = runtime.devTraces().find("trace-gbk-400").orElseThrow().body();
            assertThat(stored).contains("非法参数").contains("2025-06-18").contains("\"httpStatus\":400");
            SecretChecks.absent(stored, TOKEN);
        } finally {
            runtime.close();
            server.stop();
        }
    }

    private static ConchDoc conch(int port) {
        return ConchParser.parse("""
                conch: compat_mcp
                version: 1.0.0
                driver: mcp
                min_crab_version: 1.1.0
                title: 兼容测试 MCP
                description: 验证各类真实 Streamable HTTP 上游兼容性。
                credentials:
                  token: {type: secret, label: 令牌, required: true}
                upstream:
                  url: http://127.0.0.1:%d/mcp
                  transport: streamable_http
                  auth: {type: headers}
                  headers:
                    Authorization: "Bearer {{credential.token}}"
                actions:
                  ping:
                    tool: pingTool
                    title: 探测
                    description: 探测上游。
                    mcp: {read_only: true, destructive: false}
                    input_schema: {type: object}
                """.formatted(port));
    }

    private static ExecutionRequest request(String traceId, String action) {
        return new ExecutionRequest(
                traceId,
                Origin.LOCAL,
                "compat_mcp",
                action,
                Map.of(),
                "alice",
                new AccountContext() {
                    @Override
                    public Map<String, String> credentials() {
                        return Map.of("token", TOKEN);
                    }

                    @Override
                    public Map<String, String> config() {
                        return Map.of();
                    }
                });
    }

    private static byte[] gzip(byte[] raw) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(raw);
        }
        return out.toByteArray();
    }

    private static byte[] deflate(byte[] raw, boolean nowrap) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, nowrap);
        try (DeflaterOutputStream dos = new DeflaterOutputStream(out, deflater)) {
            dos.write(raw);
        } finally {
            deflater.end();
        }
        return out.toByteArray();
    }
}
