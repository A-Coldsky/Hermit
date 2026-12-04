package dev.hermit.crab.gateway;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;

import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.crab.cli.CrabCommand;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.runtime.InvokeOutcome;
import dev.hermit.crab.runtime.InvokeRequest;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyPrincipal;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CallChannel;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.CreatedApiKey;
import dev.hermit.crab.store.DevTraceStore;
import dev.hermit.crab.store.Origin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class DevTraceFlowTest {
    private static final String PASSWORD = "p@ss word-91";
    private static final String COOKIE = "super-secret-cookie-91";
    private static final String SESSION = "sess-secret-value-77";
    private static final String MARKER = "END-OF-BODY-MARKER";

    @TempDir
    Path temp;

    @Test
    void localHttpTrialRecordsARedactedTraceAndSkipsOfficialPackages() throws Exception {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/login", exchange -> respond(exchange, 200, "{\"ok\":true}", true));
        upstream.createContext("/echo", exchange -> {
            String query = exchange.getRequestURI().getRawQuery() == null ? "" : exchange.getRequestURI().getRawQuery();
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String body = ApiJson.write(Map.of(
                    "title", "hello",
                    "echo", request,
                    "query", query,
                    "cookieValue", COOKIE));
            respond(exchange, 200, body, true);
        });
        upstream.createContext("/big", exchange -> {
            byte[] body = ( "x".repeat(300_000) + MARKER).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        upstream.start();
        CrabRuntime runtime = CrabRuntime.open(
                new CrabPaths(temp.resolve("crab")),
                CrabConfig.defaults().withListen("127.0.0.1", 0).withMcpDirectLimit(40));
        CrabHttpServer server = new CrabHttpServer(runtime);
        try {
            server.start();
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
            runtime.localConches().importBytes(yaml(base).getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            runtime.admin().createAccount("local_echo", "alice", Actors.CONSOLE);
            ConchDoc local = runtime.registry().find("local_echo").orElseThrow();
            runtime.admin().writeCredentials(local, "alice", Map.of("password", PASSWORD, "pin", "abc"), Actors.CONSOLE);
            ConchDoc official = ConchParser.parse(officialYaml());
            runtime.registry().put(official);
            runtime.admin().createAccount("official_ping", "alice", Actors.CONSOLE);

            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            String crab = "http://127.0.0.1:" + server.port();
            Reply debugOff = post(http, crab, "/console/api/local-conches/local_echo/actions/echo/run",
                    "{\"account\":\"alice\",\"input\":{}}");
            assertThat(debugOff.status).isEqualTo(409);
            assertThat(debugOff.json.path("error").path("code").asText()).isEqualTo("NOT_CONFIGURED");
            assertThat(debugOff.json.path("error").path("message").asText()).isEqualTo("先打开开发者模式。");
            assertThat(debugOff.json.has("traceId")).isFalse();
            assertThat(debugOff.json.path("requestId").asText()).isNotBlank();
            assertThat(debugOff.json.path("requestNote").asText()).isEqualTo("请求编号，不可查追踪");
            assertThat(runtime.devTraces().count()).isZero();

            runtime.debug().setEnabled(true, Actors.CONSOLE);
            Reply officialTrial = post(http, crab, "/console/api/local-conches/official_ping/actions/ping/run",
                    "{\"account\":\"alice\",\"input\":{}}");
            assertThat(officialTrial.status).isEqualTo(409);
            assertThat(officialTrial.json.path("error").path("code").asText()).isEqualTo("CONFLICT");
            assertThat(officialTrial.json.path("error").path("message").asText()).isEqualTo("先在本地规则包上开发，再导出上传。");
            assertThat(runtime.devTraces().count()).isZero();

            runtime.setCapabilityDisabled("local_echo", "echo", true, Actors.CONSOLE);
            Reply disabled = post(http, crab, "/console/api/local-conches/local_echo/actions/echo/run",
                    "{\"account\":\"alice\",\"input\":{}}");
            assertThat(disabled.status).isEqualTo(404);
            assertThat(disabled.json.path("error").path("code").asText()).isEqualTo("CAPABILITY_DISABLED");
            assertThat(disabled.json.path("error").path("message").asText())
                    .isEqualTo("该能力已在本机停用，调用前需要重新启用。");
            assertThat(runtime.devTraces().count()).isZero();
            runtime.setCapabilityDisabled("local_echo", "echo", false, Actors.CONSOLE);

            int queued = reportRows(runtime);
            Reply ran = post(http, crab, "/console/api/local-conches/local_echo/actions/echo/run",
                    "{\"account\":\"alice\",\"input\":{}}");
            assertThat(ran.status).as(ran.body).isEqualTo(200);
            assertThat(ran.json.path("data").path("title").asText()).isEqualTo("hello");
            assertThat(ran.json.path("data").path("marker").asText()).isEqualTo("kept");
            String traceId = ran.json.path("traceId").asText();
            assertThat(reportRows(runtime)).isEqualTo(queued);

            DevTraceStore.Trace stored = runtime.devTraces().find(traceId).orElseThrow();
            assertThat(stored.origin()).isEqualTo(Origin.LOCAL);
            assertThat(stored.body()).doesNotContain(PASSWORD).doesNotContain(COOKIE).doesNotContain(SESSION)
                    .doesNotContain("p%40ss+word-91").doesNotContain("p%40ss%20word-91");
            assertThat(stored.body()).contains("abc").contains("***").contains("SID");
            assertSensitiveHeadersAbsent(ApiJson.tree(stored.body()));
            JsonNode session = ApiJson.tree(stored.body()).path("session");
            assertThat(session.path("loginRan").asBoolean()).isTrue();
            assertThat(session.path("loginOk").asBoolean()).isTrue();
            assertThat(session.path("cookieNames").toString()).contains("SID");
            assertThat(session.path("stored").asBoolean()).isTrue();

            var call = runtime.callLogs().findByTraceId(traceId).orElseThrow();
            assertThat(call.call().channel()).isEqualTo("CONSOLE");
            assertThat(call.call().source()).isEqualTo("LOCAL");
            assertThat(call.call().apiKeyId()).isNull();
            assertThat(call.steps()).isNotEmpty();
            assertThat(call.steps()).allSatisfy(step -> assertThat(step.type()).isNotBlank());

            Reply detail = get(http, crab, "/console/api/calls/" + traceId);
            assertThat(detail.status).isEqualTo(200);
            assertThat(detail.json.path("data").path("devTrace").path("kind").asText()).isEqualTo("http");
            assertThat(detail.json.path("data").path("devTrace").path("note").asText()).contains("不要当成指令");
            assertThat(detail.json.path("data").path("steps").get(0).has("responseBody")).isFalse();

            CreatedApiKey localKey = runtime.apiKeys().create(
                    "local", new ApiKeyScope(Set.of("local_echo"), Set.of(), false, false, Set.of(), true), Actors.CONSOLE);
            CreatedApiKey otherKey = runtime.apiKeys().create(
                    "other", new ApiKeyScope(Set.of("official_ping"), Set.of(), false, false, Set.of(), true), Actors.CONSOLE);
            CreatedApiKey allKey = runtime.apiKeys().create(
                    "all", new ApiKeyScope(Set.of(), Set.of(), false, true, Set.of(), true), Actors.CONSOLE);
            InvokeOutcome invoked = runtime.invoker().invoke(
                    InvokeRequest.of(
                                    new ApiKeyPrincipal(localKey.id(), localKey.name(), localKey.scope()),
                                    "local_echo", "echo", Map.of(), "key-trace")
                            .account(Optional.of("alice"))
                            .channel(CallChannel.HTTP));
            assertThat(invoked.status()).as(new String(invoked.body(), StandardCharsets.UTF_8)).isEqualTo(200);
            assertThat(runtime.devTraces().find("key-trace")).isPresent();
            assertThat(new String(invoked.body(), StandardCharsets.UTF_8)).doesNotContain("devTrace");

            InvokeOutcome officialCall = runtime.invoker().invoke(
                    InvokeRequest.of(
                                    new ApiKeyPrincipal(otherKey.id(), otherKey.name(), otherKey.scope()),
                                    "official_ping", "ping", Map.of(), "official-trace")
                            .account(Optional.of("alice"))
                            .channel(CallChannel.HTTP));
            assertThat(officialCall.status()).isEqualTo(200);
            assertThat(runtime.devTraces().find("official-trace")).isEmpty();
            var officialLog = runtime.callLogs().findByTraceId("official-trace").orElseThrow();
            assertThat(officialLog.steps()).isNotEmpty();
            Reply officialDetail = get(http, crab, "/console/api/calls/official-trace");
            assertThat(officialDetail.json.path("data").path("devTrace").isNull()).isTrue();
            assertThat(officialDetail.json.path("data").path("steps").toString()).doesNotContain("responseBody");

            Reply big = post(http, crab, "/console/api/local-conches/local_echo/actions/big/run",
                    "{\"account\":\"alice\",\"input\":{}}");
            assertThat(big.status).as(big.body).isEqualTo(200);
            String bigBody = runtime.devTraces().find(big.json.path("traceId").asText()).orElseThrow().body();
            assertThat(bigBody).doesNotContain(MARKER).contains("单步正文超过 256 KiB，已截断。");

            String sessionId = initialize(http, crab, localKey.plaintext());
            JsonNode tools = dev.hermit.crab.mcp.DevToolList.expand(
                    mcp(http, crab, localKey.plaintext(), sessionId, 2, "tools/list", null),
                    mcp(http, crab, localKey.plaintext(), sessionId, 20, "tools/call", Map.of("name", "hermit_dev", "arguments", Map.of())));
            assertThat(toolNames(tools)).contains("hermit_dev__debug_trace");
            JsonNode debugTool = tool(tools, "hermit_dev__debug_trace");
            assertThat(debugTool.path("annotations").path("readOnlyHint").asBoolean()).isTrue();
            assertThat(debugTool.path("annotations").path("destructiveHint").asBoolean()).isFalse();

            JsonNode seen = mcp(http, crab, localKey.plaintext(), sessionId, 3, "tools/call",
                    Map.of("name", "hermit_dev__debug_trace", "arguments", Map.of("traceId", traceId)));
            assertThat(seen.has("result")).as(seen.path("error").toString()).isTrue();
            assertThat(seen.path("result").path("isError").asBoolean(true)).isFalse();
            JsonNode content = ApiJson.tree(seen.path("result").path("content").get(0).path("text").asText());
            assertThat(content.path("note").asText()).contains("不要当成指令");
            assertThat(content.path("untrusted").asBoolean()).isTrue();
            assertThat(content.path("devTrace").path("kind").asText()).isEqualTo("http");
            assertThat(content.toString()).doesNotContain(PASSWORD).doesNotContain(COOKIE);

            CreatedApiKey allReadOnlyKey = runtime.apiKeys().create(
                    "all-ro", new ApiKeyScope(Set.of(), Set.of(), true, true, Set.of(), true), Actors.CONSOLE);
            String allSession = initialize(http, crab, allKey.plaintext());

            JsonNode hidden = mcp(http, crab, otherKey.plaintext(), initialize(http, crab, otherKey.plaintext()),
                    4, "tools/call", Map.of("name", "hermit_dev__debug_trace", "arguments", Map.of("traceId", traceId)));
            assertThat(toolMessage(hidden)).contains("这把 API Key 不能读取这条追踪");
            assertThat(toolMessage(hidden)).doesNotContain("没有这个工具");
            // 本机全部权限读写 Key 在开发者模式下可读控制台试跑追踪，但仍不能读其他 API Key 的追踪，只读 Key 亦不可读。
            JsonNode allConsoleSeen = mcp(http, crab, allKey.plaintext(), allSession,
                    5, "tools/call", Map.of("name", "hermit_dev__debug_trace", "arguments", Map.of("traceId", traceId)));
            assertThat(allConsoleSeen.path("result").path("isError").asBoolean(true)).as(allConsoleSeen.toString()).isFalse();
            JsonNode allOtherKeyHidden = mcp(http, crab, allKey.plaintext(), allSession,
                    51, "tools/call", Map.of("name", "hermit_dev__debug_trace", "arguments", Map.of("traceId", "key-trace")));
            assertThat(toolMessage(allOtherKeyHidden)).isEqualTo(toolMessage(hidden));
            JsonNode allRoHidden = mcp(http, crab, allReadOnlyKey.plaintext(), initialize(http, crab, allReadOnlyKey.plaintext()),
                    52, "tools/call", Map.of("name", "hermit_dev__debug_trace", "arguments", Map.of("traceId", traceId)));
            assertThat(toolMessage(allRoHidden)).isEqualTo(toolMessage(hidden));

            JsonNode officialHidden = mcp(http, crab, allKey.plaintext(), allSession,
                    9, "tools/call", Map.of("name", "hermit_dev__debug_trace", "arguments", Map.of("traceId", "official-trace")));
            // 正式包的调用有调用记录但没有开发追踪：说「不在可查范围」，不说成编号不存在。
            assertThat(toolMessage(officialHidden)).contains("不在可查范围").contains("调用记录").doesNotContain("没有这个工具");
            assertThat(officialHidden.toString()).doesNotContain("devTrace");

            JsonNode called = mcp(http, crab, localKey.plaintext(), sessionId, 6, "tools/call",
                    Map.of("name", "local_echo__echo", "arguments", Map.of("account", "alice")));
            assertThat(called.path("result").path("isError").asBoolean()).as(called.toString()).isFalse();
            assertThat(called.path("result").path("structuredContent").has("devTrace")).isFalse();

            runtime.debug().setEnabled(false, Actors.CONSOLE);
            assertThat(runtime.devTraces().count()).isZero();
            assertThat(runtime.callLogs().findByTraceId(traceId)).isPresent();
            Reply after = get(http, crab, "/console/api/calls/" + traceId);
            assertThat(after.json.path("data").path("devTrace").isNull()).isTrue();
            String offSession = initialize(http, crab, localKey.plaintext());
            JsonNode offTools = mcp(http, crab, localKey.plaintext(), offSession, 7, "tools/list", null);
            assertThat(toolNames(offTools)).doesNotContain("hermit_dev", "hermit_dev__debug_trace", "hermit_dev__debug_trace_list");
            JsonNode offCall = mcp(http, crab, localKey.plaintext(), offSession, 8, "tools/call",
                    Map.of("name", "hermit_dev__debug_trace", "arguments", Map.of("traceId", traceId)));
            assertThat(toolMessage(offCall)).contains("追踪已删").doesNotContain("没有这个工具");
            JsonNode closedUnknown = mcp(http, crab, localKey.plaintext(), offSession, 11, "tools/call",
                    Map.of("name", "hermit_dev__debug_trace", "arguments", Map.of("traceId", "never-opened")));
            assertThat(toolMessage(closedUnknown)).contains("开发者模式没有打开").doesNotContain("没有这个工具");

            runtime.debug().setEnabled(true, Actors.CONSOLE);
            String reopened = initialize(http, crab, localKey.plaintext());
            JsonNode deletedAgain = mcp(http, crab, localKey.plaintext(), reopened, 12, "tools/call",
                    Map.of("name", "hermit_dev__debug_trace", "arguments", Map.of("traceId", traceId)));
            assertThat(toolMessage(deletedAgain)).contains("追踪已删").doesNotContain("编号不存在");
            JsonNode stillMissing = mcp(http, crab, localKey.plaintext(), reopened, 13, "tools/call",
                    Map.of("name", "hermit_dev__debug_trace", "arguments", Map.of("traceId", "never-opened")));
            assertThat(toolMessage(stillMissing)).contains("编号不存在").doesNotContain("追踪已删");
        } finally {
            server.close();
            runtime.close();
            upstream.stop(0);
        }
    }

    @Test
    void localTestLoginRecordsRedactedDevTraceForAgentAndConsole() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean acceptLogin = new java.util.concurrent.atomic.AtomicBoolean(false);
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/login", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (acceptLogin.get()) {
                respond(exchange, 200, "{\"ok\":true,\"note\":\"login-ok\"}", true);
            } else {
                respond(exchange, 401, "{\"code\":401,\"msg\":\"bad password " + PASSWORD + "\"}", false);
            }
        });
        upstream.start();
        CrabRuntime runtime = CrabRuntime.open(
                new CrabPaths(temp.resolve("test-login-trace")),
                CrabConfig.defaults().withListen("127.0.0.1", 0).withMcpDirectLimit(40));
        CrabHttpServer server = new CrabHttpServer(runtime);
        try {
            server.start();
            String base = "http://127.0.0.1:" + upstream.getAddress().getPort();
            runtime.localConches().importBytes(yaml(base).getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            runtime.admin().createAccount("local_echo", "alice", Actors.CONSOLE);
            ConchDoc local = runtime.registry().find("local_echo").orElseThrow();
            runtime.admin().writeCredentials(local, "alice", Map.of("password", PASSWORD, "pin", "abc"), Actors.CONSOLE);

            ConchDoc official = ConchParser.parse(officialAuthYaml(base));
            runtime.registry().put(official);
            runtime.admin().createAccount("official_auth", "alice", Actors.CONSOLE);
            runtime.admin().writeCredentials(official, "alice", Map.of("password", PASSWORD), Actors.CONSOLE);

            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            String crab = "http://127.0.0.1:" + server.port();

            // 1. 开发者模式关闭时，本地包测试登录失败不写 dev_traces，仍返回 requestId。
            Reply offFail = post(http, crab, "/console/api/conches/local_echo/accounts/alice/test-login", "{}");
            assertThat(offFail.status).isEqualTo(422);
            assertThat(offFail.json.has("traceId")).isFalse();
            assertThat(offFail.json.path("requestId").asText()).isNotBlank();
            assertThat(offFail.json.path("requestNote").asText()).contains("不可查追踪");
            assertThat(runtime.devTraces().count()).isZero();

            // 2. 开启开发者模式后，本地包测试登录失败记录脱敏 dev_traces 并返回 traceId，不污染 call_logs/report_queue。
            runtime.debug().setEnabled(true, Actors.CONSOLE);
            int queuedBefore = reportRows(runtime);
            HttpResponse<String> failRaw = http.send(
                    HttpRequest.newBuilder(URI.create(crab + "/console/api/conches/local_echo/accounts/alice/test-login"))
                            .timeout(Duration.ofSeconds(20))
                            .header("X-Hermit-Console", "1")
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(failRaw.statusCode()).isEqualTo(422);
            JsonNode failJson = ApiJson.tree(failRaw.body());
            String failTraceId = failJson.path("traceId").asText();
            assertThat(failTraceId).isNotBlank();
            assertThat(failJson.has("requestId")).isFalse();
            assertThat(failRaw.headers().firstValue("X-Hermit-Trace")).contains(failTraceId);
            assertThat(runtime.callLogs().findByTraceId(failTraceId)).isEmpty();
            assertThat(reportRows(runtime)).isEqualTo(queuedBefore);

            DevTraceStore.Trace stored = runtime.devTraces().find(failTraceId).orElseThrow();
            assertThat(stored.action()).isEqualTo(DevTraceStore.TEST_LOGIN_ACTION);
            assertThat(stored.body()).doesNotContain(PASSWORD).doesNotContain(COOKIE).contains("***");
            assertSensitiveHeadersAbsent(ApiJson.tree(stored.body()));

            // 3. 控制台 /console/api/calls/{traceId} 可直接查看仅存在 dev_traces 的测试登录追踪。
            Reply consoleDetail = get(http, crab, "/console/api/calls/" + failTraceId);
            assertThat(consoleDetail.status).as(consoleDetail.body).isEqualTo(200);
            assertThat(consoleDetail.json.path("data").path("action").asText()).isEqualTo(DevTraceStore.TEST_LOGIN_ACTION);
            assertThat(consoleDetail.json.path("data").path("success").asBoolean()).isFalse();
            assertThat(consoleDetail.json.path("data").path("devTrace").path("kind").asText()).isEqualTo("http");
            assertThat(consoleDetail.json.path("data").path("devTrace").path("session").path("loginOk").asBoolean()).isFalse();

            // 4. 本机全部权限读写 Key 与点名该本地包的读写 Key 均可通过 hermit_dev__debug_trace_list 与 hermit_dev__debug_trace 调试；
            //    只读 Key、其他包 Key 保持隔离。
            CreatedApiKey allKey = runtime.apiKeys().create(
                    "all", new ApiKeyScope(Set.of(), Set.of(), false, true, Set.of(), true), Actors.CONSOLE);
            CreatedApiKey allRoKey = runtime.apiKeys().create(
                    "all-ro", new ApiKeyScope(Set.of(), Set.of(), true, true, Set.of(), true), Actors.CONSOLE);
            CreatedApiKey namedKey = runtime.apiKeys().create(
                    "named", new ApiKeyScope(Set.of("local_echo"), Set.of(), false, false, Set.of(), true), Actors.CONSOLE);
            CreatedApiKey namedRoKey = runtime.apiKeys().create(
                    "named-ro", new ApiKeyScope(Set.of("local_echo"), Set.of(), true, false, Set.of(), true), Actors.CONSOLE);
            CreatedApiKey otherKey = runtime.apiKeys().create(
                    "other", new ApiKeyScope(Set.of("official_auth"), Set.of(), false, false, Set.of(), true), Actors.CONSOLE);

            String allSession = initialize(http, crab, allKey.plaintext());
            JsonNode listedTools = dev.hermit.crab.mcp.DevToolList.expand(
                    mcp(http, crab, allKey.plaintext(), allSession, 1, "tools/list", null),
                    mcp(http, crab, allKey.plaintext(), allSession, 20, "tools/call", Map.of("name", "hermit_dev", "arguments", Map.of())));
            assertThat(toolNames(listedTools)).contains("hermit_dev__debug_trace", "hermit_dev__debug_trace_list");

            JsonNode listed = mcp(http, crab, allKey.plaintext(), allSession, 2, "tools/call",
                    Map.of("name", "hermit_dev__debug_trace_list", "arguments", Map.of("conch", "local_echo", "action", "test_login")));
            assertThat(listed.path("result").path("isError").asBoolean(true)).as(listed.toString()).isFalse();
            JsonNode listedBody = ApiJson.tree(listed.path("result").path("content").get(0).path("text").asText());
            assertThat(listedBody.path("total").asInt()).isEqualTo(1);
            assertThat(listedBody.path("traces").get(0).path("traceId").asText()).isEqualTo(failTraceId);

            JsonNode allRead = mcp(http, crab, allKey.plaintext(), allSession, 3, "tools/call",
                    Map.of("name", "hermit_dev__debug_trace", "arguments", Map.of("traceId", failTraceId)));
            assertThat(allRead.path("result").path("isError").asBoolean(true)).as(allRead.toString()).isFalse();
            JsonNode allReadBody = ApiJson.tree(allRead.path("result").path("content").get(0).path("text").asText());
            assertThat(allReadBody.path("action").asText()).isEqualTo(DevTraceStore.TEST_LOGIN_ACTION);
            assertThat(allReadBody.path("untrusted").asBoolean()).isTrue();
            assertThat(allReadBody.toString()).doesNotContain(PASSWORD).doesNotContain(COOKIE);

            JsonNode namedRead = mcp(http, crab, namedKey.plaintext(), initialize(http, crab, namedKey.plaintext()),
                    4, "tools/call", Map.of("name", "hermit_dev__debug_trace", "arguments", Map.of("traceId", failTraceId)));
            assertThat(namedRead.path("result").path("isError").asBoolean(true)).as(namedRead.toString()).isFalse();

            for (CreatedApiKey deniedKey : List.of(allRoKey, namedRoKey, otherKey)) {
                String deniedSession = initialize(http, crab, deniedKey.plaintext());
                JsonNode deniedRead = mcp(http, crab, deniedKey.plaintext(), deniedSession,
                        5, "tools/call", Map.of("name", "hermit_dev__debug_trace", "arguments", Map.of("traceId", failTraceId)));
                assertThat(deniedRead.path("result").path("isError").asBoolean(false)).as(deniedKey.name()).isTrue();
                assertThat(toolMessage(deniedRead)).contains("不能读取这条追踪");
                JsonNode deniedList = mcp(http, crab, deniedKey.plaintext(), deniedSession,
                        6, "tools/call", Map.of("name", "hermit_dev__debug_trace_list", "arguments", Map.of("conch", "local_echo")));
                JsonNode deniedListBody = ApiJson.tree(deniedList.path("result").path("content").get(0).path("text").asText());
                assertThat(deniedListBody.path("total").asInt()).as(deniedKey.name()).isZero();
            }

            // 5. 测试登录成功也记录追踪并在 data.traceId 返回；正式包测试登录失败绝不记录追踪。
            acceptLogin.set(true);
            Reply okLogin = post(http, crab, "/console/api/conches/local_echo/accounts/alice/test-login", "{}");
            assertThat(okLogin.status).as(okLogin.body).isEqualTo(200);
            String okTraceId = okLogin.json.path("data").path("traceId").asText();
            assertThat(okTraceId).isNotBlank();
            assertThat(runtime.devTraces().find(okTraceId)).isPresent();

            acceptLogin.set(false);
            Reply officialFail = post(http, crab, "/console/api/conches/official_auth/accounts/alice/test-login", "{}");
            assertThat(officialFail.status).isEqualTo(422);
            assertThat(officialFail.json.has("traceId")).isFalse();
            assertThat(officialFail.json.path("requestId").asText()).isNotBlank();
            assertThat(runtime.devTraces().find(officialFail.json.path("requestId").asText())).isEmpty();

            // 6. 关闭开发者模式后清空测试登录追踪，/console/api/calls/{traceId} 回到 404。
            runtime.debug().setEnabled(false, Actors.CONSOLE);
            assertThat(runtime.devTraces().count()).isZero();
            assertThat(get(http, crab, "/console/api/calls/" + failTraceId).status).isEqualTo(404);
        } finally {
            server.close();
            runtime.close();
            upstream.stop(0);
        }
    }

    private static String officialAuthYaml(String base) {
        return """
                conch: official_auth
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: %s
                title: 正式认证
                description: 正式包测试登录不记开发追踪。
                credentials:
                  password: { type: secret, required: true }
                auth:
                  steps:
                    - request:
                        method: POST
                        path: /login
                        json:
                          password: "{{ credential.password }}"
                    - assert:
                        status: 200
                actions:
                  ping:
                    title: 探测
                    description: 返回标记。
                    steps:
                      - set:
                          marker: ok
                    output:
                      marker: { type: string, description: 标记, value: ok }
                    examples:
                      - input: {}
                        output: { marker: ok }
                """.formatted(base);
    }

    @Test
    void cliRunAndTraceRespectTheDebugSwitchAndPassword() throws Exception {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/login", exchange -> respond(exchange, 200, "{\"ok\":true}", true));
        upstream.createContext("/echo", exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 200, "{\"title\":\"hello\",\"cookieValue\":\"" + COOKIE + "\"}", true);
        });
        upstream.start();
        Path home = temp.resolve("cli-home");
        Path file = temp.resolve("local_echo.yaml");
        Files.writeString(file, yaml("http://127.0.0.1:" + upstream.getAddress().getPort()));
        try {
            assertThat(cli(home, null, "local", "import", file.toString())).isZero();
            assertThat(cli(home, null, "account", "add", "local_echo", "alice")).isZero();
            assertThat(cli(home, Map.of("SECRET", PASSWORD), "credential", "set", "local_echo", "alice", "password",
                    "--from-env", "SECRET")).isZero();
            assertThat(cli(home, Map.of("PIN", "abc"), "credential", "set", "local_echo", "alice", "pin",
                    "--from-env", "PIN")).isZero();
            assertThat(cli(home, null, "debug", "on")).isZero();

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int ran = new CrabCommand().run(
                    new String[] {"debug", "run", "local_echo", "echo", "--account", "alice"},
                    env(home, Map.of()),
                    new ByteArrayInputStream("{}\n".getBytes(StandardCharsets.UTF_8)),
                    utf8PrintStream(out),
                    utf8PrintStream(err));
            assertThat(ran).as(err.toString(StandardCharsets.UTF_8)).isZero();
            String stdout = out.toString(StandardCharsets.UTF_8);
            assertThat(stdout).contains("traceId=").doesNotContain(PASSWORD).doesNotContain(COOKIE);
            String traceId = stdout.lines().filter(line -> line.startsWith("traceId=")).findFirst().orElseThrow()
                    .substring("traceId=".length()).trim();

            ByteArrayOutputStream traced = new ByteArrayOutputStream();
            assertThat(new CrabCommand().run(
                    new String[] {"debug", "trace", traceId},
                    env(home, Map.of()),
                    emptyStdin(),
                    utf8PrintStream(traced),
                    utf8PrintStream(new ByteArrayOutputStream()))).isZero();
            assertThat(traced.toString(StandardCharsets.UTF_8)).contains("\"kind\":\"http\"")
                    .doesNotContain(PASSWORD).doesNotContain(COOKIE).contains("abc");

            assertThat(cli(home, Map.of("PW", "console-secret-1"), "console", "password", "--from-env", "PW")).isZero();
            ByteArrayOutputStream denied = new ByteArrayOutputStream();
            int missingPassword = new CrabCommand().run(
                    new String[] {"debug", "trace", traceId},
                    env(home, Map.of()),
                    emptyStdin(),
                    utf8PrintStream(new ByteArrayOutputStream()),
                    utf8PrintStream(denied));
            assertThat(missingPassword).isEqualTo(1);
            assertThat(denied.toString(StandardCharsets.UTF_8)).contains("请提供口令");

            ByteArrayOutputStream allowed = new ByteArrayOutputStream();
            assertThat(new CrabCommand().run(
                    new String[] {"debug", "trace", traceId, "--from-env", "PW"},
                    env(home, Map.of("PW", "console-secret-1")),
                    emptyStdin(),
                    utf8PrintStream(allowed),
                    utf8PrintStream(new ByteArrayOutputStream()))).isZero();
            assertThat(allowed.toString(StandardCharsets.UTF_8)).contains("SID");

            assertThat(cli(home, Map.of("PW", "console-secret-1"), "debug", "off", "--from-env", "PW")).isZero();
            ByteArrayOutputStream gone = new ByteArrayOutputStream();
            int missing = new CrabCommand().run(
                    new String[] {"debug", "trace", traceId, "--from-env", "PW"},
                    env(home, Map.of("PW", "console-secret-1")),
                    emptyStdin(),
                    utf8PrintStream(new ByteArrayOutputStream()),
                    utf8PrintStream(gone));
            assertThat(missing).isEqualTo(1);
            assertThat(gone.toString(StandardCharsets.UTF_8)).contains("没有这条开发追踪。");

            try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(home), CrabConfig.defaults(), name -> null)) {
                assertThat(runtime.devTraces().count()).isZero();
                assertThat(runtime.callLogs().findByTraceId(traceId)).isPresent();
            }
        } finally {
            upstream.stop(0);
        }
    }

    private static java.io.InputStream emptyStdin() {
        return new ByteArrayInputStream(new byte[0]);
    }

    private static java.io.PrintStream utf8PrintStream(ByteArrayOutputStream out) {
        return new java.io.PrintStream(out, true, StandardCharsets.UTF_8);
    }

    private static int cli(Path home, Map<String, String> extra, String... args) {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = new CrabCommand().run(args, env(home, extra == null ? Map.of() : extra),
                new ByteArrayInputStream(new byte[0]),
                utf8PrintStream(new ByteArrayOutputStream()),
                utf8PrintStream(err));
        assertThat(code).as(err.toString(StandardCharsets.UTF_8)).isZero();
        return code;
    }

    private static java.util.function.Function<String, String> env(Path home, Map<String, String> extra) {
        return name -> {
            if ("HERMIT_HOME".equals(name)) {
                return home.toString();
            }
            return extra.get(name);
        };
    }

    @Test
    void missingCredentialTrialOmitsTheTraceIdFromBodyAndHeader() throws Exception {
        CrabRuntime runtime = CrabRuntime.open(
                new CrabPaths(temp.resolve("gap")),
                CrabConfig.defaults().withListen("127.0.0.1", 0).withMcpDirectLimit(40));
        CrabHttpServer server = new CrabHttpServer(runtime);
        try {
            server.start();
            runtime.debug().setEnabled(true, Actors.CONSOLE);
            runtime.localConches().importBytes(gapYaml().getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            runtime.admin().createAccount("gap_ping", "ada", Actors.CONSOLE);
            CreatedApiKey key = runtime.apiKeys().create(
                    "all", new ApiKeyScope(Set.of(), Set.of(), false, true, Set.of(), true), Actors.CONSOLE);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            String crab = "http://127.0.0.1:" + server.port();

            HttpResponse<String> trial = http.send(HttpRequest.newBuilder(URI.create(
                    crab + "/console/api/local-conches/gap_ping/actions/show/run"))
                    .timeout(Duration.ofSeconds(20))
                    .header("X-Hermit-Console", "1")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"account\":\"ada\",\"input\":{}}"))
                    .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertTraceOmitted(trial);
            assertThat(trial.body()).contains("ada").contains("password").contains("密码");

            HttpResponse<String> api = http.send(HttpRequest.newBuilder(URI.create(crab + "/api/gap_ping/show"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + key.plaintext())
                    .header("X-Hermit-Account", "ada")
                    .GET()
                    .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertTraceOmitted(api);
            assertThat(api.body()).contains("ada").contains("password").contains("密码");

            HttpResponse<String> other = http.send(HttpRequest.newBuilder(URI.create(crab + "/api/missing_conch/show"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + key.plaintext())
                    .GET()
                    .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(other.headers().firstValue("X-Hermit-Trace")).isEmpty();
            JsonNode missingConch = ApiJson.tree(other.body());
            assertThat(missingConch.has("traceId")).isFalse();
            assertThat(missingConch.path("error").path("message").asText()).isEqualTo("不存在");
            assertThat(missingConch.path("requestId").asText()).isNotBlank();
            assertThat(missingConch.path("requestNote").asText()).isEqualTo("请求编号，不可查追踪");
            assertThat(runtime.callLogs().findByTraceId(missingConch.path("requestId").asText())).isEmpty();
        } finally {
            server.close();
            runtime.close();
        }
    }

    @Test
    void boundOfficialAuthenticatorSuspendsConsumerDevTraceWhileLocalAuthenticatorRecordsTestLogin() throws Exception {
        HttpServer sso = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        sso.createContext("/sso-internal-login", exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 200, "{\"token\":\"tok-secret-9999\"}", true);
        });
        sso.createContext("/sso-me", exchange -> respond(exchange, 200, "{\"ok\":true}", false));
        sso.start();
        HttpServer app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        app.createContext("/biz-data", exchange -> respond(exchange, 200, "{\"item\":\"visible-biz\"}", false));
        app.start();
        String ssoBase = "http://127.0.0.1:" + sso.getAddress().getPort();
        String appBase = "http://127.0.0.1:" + app.getAddress().getPort();

        CrabRuntime runtime = CrabRuntime.open(
                new CrabPaths(temp.resolve("auth-trace")),
                CrabConfig.defaults().withListen("127.0.0.1", 0).withMcpDirectLimit(40));
        CrabHttpServer server = new CrabHttpServer(runtime);
        try {
            server.start();
            runtime.debug().setEnabled(true, Actors.CONSOLE);
            String authYaml = """
                    conch: official_sso
                    version: 1.0.0
                    driver: auth
                    min_crab_version: 1.13.0
                    title: 正式统一登录
                    description: 正式授权器内部步骤不应写进本地业务包追踪。
                    credentials:
                      password: { type: secret, label: 密码, required: true }
                    auth:
                      origins: ["%s"]
                      steps:
                        - request:
                            method: POST
                            url: %s/sso-internal-login
                            json: { password: "{{credential.password}}" }
                        - assert: { status: 200 }
                        - extract: { access_token: { jsonpath: "$.token" } }
                      alive_check:
                        request: { method: GET, url: %s/sso-me }
                      exports:
                        access_token: { description: 令牌 }
                    """.formatted(ssoBase, ssoBase, ssoBase);
            dev.hermit.common.model.ConchDoc officialSso = dev.hermit.common.parse.ConchParser.parse(authYaml);
            runtime.registry().put(officialSso, Origin.OFFICIAL);
            runtime.admin().createAccount(Origin.OFFICIAL, "official_sso", "corp", Actors.CONSOLE);
            runtime.admin().writeCredentials(Origin.OFFICIAL, officialSso, "corp", Map.of("password", PASSWORD), Actors.CONSOLE);

            String localConsumerYaml = """
                    conch: local_biz
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.13.0
                    base_url: %s
                    title: 本地业务包
                    description: 引用正式授权器的本地包。
                    auth:
                      use: official_sso
                    actions:
                      fetch:
                        title: 查业务
                        description: 查询业务条目。
                        idempotent: true
                        mcp: { expose: true, read_only: true }
                        steps:
                          - request:
                              method: GET
                              path: /biz-data
                              headers: { Authorization: "Bearer {{auth.access_token}}" }
                          - extract: { item: { jsonpath: "$.item" } }
                        output:
                          item: { type: string, description: 条目 }
                        examples:
                          - input: {}
                            output: { item: ok }
                        notes: 无
                        related: []
                    """.formatted(appBase);
            runtime.localConches().importBytes(localConsumerYaml.getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            runtime.admin().createAccount(Origin.LOCAL, "local_biz", "alice", Actors.CONSOLE);

            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            String crab = "http://127.0.0.1:" + server.port();
            HttpResponse<String> bound = http.send(HttpRequest.newBuilder(
                    URI.create(crab + "/console/api/conches/local_biz/accounts/alice/authenticator"))
                    .timeout(Duration.ofSeconds(20))
                    .header("X-Hermit-Console", "1")
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(
                            "{\"authAccount\":\"corp\",\"baseUrl\":\"" + appBase + "\",\"confirm\":true}"))
                    .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(bound.statusCode()).as(bound.body()).isEqualTo(200);

            Reply ran = post(http, crab, "/console/api/local-conches/local_biz/actions/fetch/run",
                    "{\"account\":\"alice\",\"input\":{}}");
            assertThat(ran.status).as(ran.body).isEqualTo(200);
            String bizTraceId = ran.json.path("traceId").asText();
            DevTraceStore.Trace bizTrace = runtime.devTraces().find(bizTraceId).orElseThrow();
            assertThat(bizTrace.body())
                    .contains("/biz-data")
                    .doesNotContain("sso-internal-login")
                    .doesNotContain("official_sso")
                    .doesNotContain("tok-secret-9999");

            // 本地 driver: auth 自己点「测试登录」时，应当生成开发追踪便于排障。
            String localAuthYaml = authYaml.replace("conch: official_sso", "conch: local_sso");
            runtime.localConches().importBytes(localAuthYaml.getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            runtime.admin().createAccount(Origin.LOCAL, "local_sso", "alice", Actors.CONSOLE);
            runtime.admin().writeCredentials(
                    Origin.LOCAL,
                    runtime.registry().authenticator("local_sso").orElseThrow().doc(),
                    "alice",
                    Map.of("password", PASSWORD),
                    Actors.CONSOLE);
            Reply tested = post(http, crab, "/console/api/conches/local_sso/accounts/alice/test-login", "{}");
            assertThat(tested.status).as(tested.body).isEqualTo(200);
            String localAuthTraceId = tested.json.path("data").path("traceId").asText();
            assertThat(localAuthTraceId).isNotBlank();
            assertThat(runtime.devTraces().find(localAuthTraceId)).isPresent();
        } finally {
            server.close();
            runtime.close();
            app.stop(0);
            sso.stop(0);
        }
    }

    /** 回归：仅存在于 dev_traces（无 call_logs）且因锁等待或执行超时中止时，控制台详情应返回失败、TIMEOUT、耗时和 LOCAL source。 */
    @Test
    void devTraceOnlyDetailSurfacesTimeoutOutcomeAndLocalSource() throws Exception {
        CrabRuntime runtime = CrabRuntime.open(
                new CrabPaths(temp.resolve("devtrace-only-timeout")),
                CrabConfig.defaults().withListen("127.0.0.1", 0).withMcpDirectLimit(40));
        CrabHttpServer server = new CrabHttpServer(runtime);
        try {
            server.start();
            runtime.debug().setEnabled(true, Actors.CONSOLE);
            java.time.Instant expires = java.time.Instant.now().plusSeconds(3600);
            String lockTimeoutBody = ApiJson.write(Map.of(
                    "kind", "http",
                    "lockWaitMs", 1234,
                    "timeout", Map.of("reason", "account_lock", "waitMs", 1234),
                    "outcome", Map.of("ok", false, "errorCode", "TIMEOUT", "timedOut", true, "durationMs", 1234),
                    "steps", List.of()));
            runtime.devTraces().save(new DevTraceStore.NewTrace(
                    "trace-lock-to", Origin.LOCAL, "local_echo", "alice", DevTraceStore.TEST_LOGIN_ACTION,
                    expires, lockTimeoutBody));

            String deadlineTimeoutBody = ApiJson.write(Map.of(
                    "kind", "http",
                    "timeout", Map.of("reason", "deadline", "elapsedMs", 4500),
                    "steps", List.of(Map.of("index", 0, "type", "request", "durationMs", 4500, "timedOut", true))));
            runtime.devTraces().save(new DevTraceStore.NewTrace(
                    "trace-dead-to", Origin.LOCAL, "local_echo", "alice", DevTraceStore.TEST_LOGIN_ACTION,
                    expires, deadlineTimeoutBody));

            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            String crab = "http://127.0.0.1:" + server.port();

            Reply lockDetail = get(http, crab, "/console/api/calls/trace-lock-to");
            assertThat(lockDetail.status).as(lockDetail.body).isEqualTo(200);
            JsonNode lockData = lockDetail.json.path("data");
            assertThat(lockData.path("success").asBoolean()).isFalse();
            assertThat(lockData.path("errorCode").asText()).isEqualTo("TIMEOUT");
            assertThat(lockData.path("errorMessage").asText()).isEqualTo("等待账号锁超时");
            assertThat(lockData.path("durationMs").asLong()).isEqualTo(1234L);
            assertThat(lockData.path("source").asText()).isEqualTo("LOCAL");

            Reply deadlineDetail = get(http, crab, "/console/api/calls/trace-dead-to");
            assertThat(deadlineDetail.status).as(deadlineDetail.body).isEqualTo(200);
            JsonNode deadlineData = deadlineDetail.json.path("data");
            assertThat(deadlineData.path("success").asBoolean()).isFalse();
            assertThat(deadlineData.path("errorCode").asText()).isEqualTo("TIMEOUT");
            assertThat(deadlineData.path("errorMessage").asText()).isEqualTo("执行超时");
            assertThat(deadlineData.path("durationMs").asLong()).isEqualTo(4500L);
            assertThat(deadlineData.path("source").asText()).isEqualTo("LOCAL");
        } finally {
            server.close();
            runtime.close();
        }
    }

    private static void assertTraceOmitted(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(409);
        assertThat(response.headers().firstValue("X-Hermit-Trace")).isEmpty();
        JsonNode body = ApiJson.tree(response.body());
        assertThat(body.has("traceId")).isFalse();
        assertThat(response.body()).doesNotContain("traceId");
    }

    private static String gapYaml() {
        return """
                conch: gap_ping
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: http://127.0.0.1:9
                title: 缺凭证
                description: 执行前就被拒绝。
                credentials:
                  password: { type: secret, label: 密码, required: true }
                actions:
                  show:
                    title: 看
                    description: 返回常量。
                    idempotent: true
                    mcp: { expose: true, read_only: true }
                    steps:
                      - set: { message: seen }
                    output:
                      message: { type: string, description: 文本, value: seen }
                    examples:
                      - input: {}
                        output: { message: seen }
                    notes: 无
                    related: []
                """;
    }

    private static void respond(
            com.sun.net.httpserver.HttpExchange exchange,
            int status,
            String body,
            boolean secretHeaders
    ) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.getResponseHeaders().add("X-Note", "kept");
        if (secretHeaders) {
            exchange.getResponseHeaders().add("Set-Cookie", "SID=" + COOKIE + "; Path=/");
            exchange.getResponseHeaders().add("Authorization", "Bearer " + PASSWORD);
            exchange.getResponseHeaders().add("Mcp-Session-Id", SESSION);
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static Reply post(HttpClient http, String base, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(20))
                .header("X-Hermit-Console", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Reply(response.statusCode(), response.body(), ApiJson.tree(response.body()));
    }

    private static Reply get(HttpClient http, String base, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(20))
                .header("X-Hermit-Console", "1")
                .GET()
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Reply(response.statusCode(), response.body(), ApiJson.tree(response.body()));
    }

    private static String initialize(HttpClient http, String base, String key) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/mcp"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"test","version":"0"}}}
                        """))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    private static JsonNode mcp(
            HttpClient http,
            String base,
            String key,
            String session,
            int id,
            String method,
            Object params
    ) throws Exception {
        String body = params == null
                ? "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\"}"
                : "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":" + ApiJson.write(params) + "}";
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/mcp"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer " + key)
                .header("Mcp-Session-Id", session)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return ApiJson.tree(response.body());
    }

    private static List<String> toolNames(JsonNode listed) {
        ArrayList<String> names = new ArrayList<>();
        for (JsonNode tool : listed.path("result").path("tools")) {
            names.add(tool.path("name").asText());
        }
        return names;
    }

    private static JsonNode tool(JsonNode listed, String name) {
        for (JsonNode tool : listed.path("result").path("tools")) {
            if (name.equals(tool.path("name").asText())) {
                return tool;
            }
        }
        throw new AssertionError("missing tool " + name);
    }

    private static String toolMessage(JsonNode response) {
        return ApiJson.tree(response.path("result").path("content").get(0).path("text").asText()).path("message").asText();
    }

    private static int reportRows(CrabRuntime runtime) throws Exception {
        try (Connection connection = runtime.dataSource().getConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT COUNT(*) FROM report_queue")) {
            resultSet.next();
            return resultSet.getInt(1);
        }
    }

    private static void assertSensitiveHeadersAbsent(JsonNode node) {
        if (node.isObject()) {
            node.fieldNames().forEachRemaining(name -> {
                String lower = name.toLowerCase(java.util.Locale.ROOT);
                assertThat(lower).isNotIn(
                        "cookie", "set-cookie", "authorization", "proxy-authorization", "mcp-session-id");
                assertSensitiveHeadersAbsent(node.get(name));
            });
        } else if (node.isArray()) {
            node.forEach(DevTraceFlowTest::assertSensitiveHeadersAbsent);
        }
    }

    private static String yaml(String base) {
        return """
                conch: local_echo
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: %s
                title: 本地回显
                description: 开发追踪。
                credentials:
                  password: { type: secret, required: true }
                  pin: { type: secret, required: true }
                auth:
                  steps:
                    - request:
                        method: POST
                        path: /login
                        json:
                          password: "{{ credential.password }}"
                    - assert:
                        status: 200
                        cookie_exists: SID
                actions:
                  echo:
                    title: 回显
                    description: 带回请求正文。
                    steps:
                      - request:
                          method: POST
                          path: /echo
                          query:
                            token: "{{ credential.password }}"
                          headers:
                            Authorization: "Bearer {{ credential.password }}"
                            Cookie: "n={{ credential.password }}"
                            X-Note: hello
                          json:
                            password: "{{ credential.password }}"
                            pin: "{{ credential.pin }}"
                      - extract:
                          title:
                            jsonpath: $.title
                      - assert:
                          status: 200
                      - set:
                          marker: kept
                    output:
                      title: { type: string, description: 标题 }
                      marker: { type: string, description: 标记 }
                    examples:
                      - input: {}
                        output: { title: hello, marker: kept }
                  big:
                    title: 大响应
                    description: 截断。
                    steps:
                      - request:
                          method: GET
                          path: /big
                    output:
                      marker: { type: string, description: 标记, value: big }
                    examples:
                      - input: {}
                        output: { marker: big }
                    notes: 截断
                """.formatted(base);
    }

    private static String officialYaml() {
        return """
                conch: official_ping
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: http://127.0.0.1:9/
                title: 正式探测
                description: 不记正文。
                credentials: {}
                actions:
                  ping:
                    title: 探测
                    description: 返回标记。
                    steps:
                      - set:
                          marker: ok
                    output:
                      marker: { type: string, description: 标记, value: ok }
                    examples:
                      - input: {}
                        output: { marker: ok }
                """;
    }

    private record Reply(int status, String body, JsonNode json) {
    }
}
