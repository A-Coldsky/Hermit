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
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.common.model.ConchDoc;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.engine.LoginInputTickets;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CreatedApiKey;
import dev.hermit.crab.store.Origin;

class LoginInputTicketTest {
    private static final String PASSWORD = "HermitTicketPass-42!";
    private static final String IMG_CODE = "IMG88";
    private static final String SMS_CODE = "654321";

    @TempDir
    Path temp;

    private HttpServer upstream;
    private ExecutorService executor;
    private final HttpClient http = HttpClient.newHttpClient();
    private final AtomicInteger captchaHits = new AtomicInteger();
    private final AtomicInteger smsHits = new AtomicInteger();

    @AfterEach
    void stopUpstream() {
        if (upstream != null) {
            upstream.stop(0);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    @Test
    void httpOneTimeLinkWorksWithoutConsoleLoginAndProtectsSecurityBoundaries() throws Exception {
        startUpstream();
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp, PASSWORD, config)) {
            // 启用控制台口令，确认一次性验证链接仍免登控制台口令直接工作。
            server.runtime.saveConsolePassword(null, "ConsolePass-123!", Actors.CONSOLE);

            server.runtime.localConches().importBytes(singleCaptchaYaml(baseUrl()).getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            ConchDoc doc = server.runtime.registry().find("captcha_oa").orElseThrow();
            server.runtime.admin().createAccount("captcha_oa", "alice", Actors.CONSOLE);
            server.runtime.admin().writeCredentials(
                    doc, "alice", Map.of("username", "alice", "password", PASSWORD), Actors.CONSOLE);

            TestServer.Reply paused = server.call(
                    "POST", "/api/captcha_oa/tick", server.apiKey.plaintext(), "alice", null, "{}");
            assertThat(paused.status()).isEqualTo(409);
            assertThat(paused.json().path("error").path("code").asText()).isEqualTo("LOGIN_INPUT_REQUIRED");
            JsonNode data = paused.json().path("data");
            String url = data.path("loginInputUrl").asText();
            assertThat(url).startsWith(server.base() + LoginInputTickets.ROUTE_PREFIX);
            assertThat(data.path("kind").asText()).isEqualTo("image");
            assertThat(data.path("label").asText()).isEqualTo("图形验证码");
            assertThat(data.path("expiresAt").asText()).contains("T");
            String token = url.substring(url.lastIndexOf('/') + 1);

            // 重复调用复用同一条有效票据，且调用日志中不出现明文一次性 token。
            TestServer.Reply again = server.call(
                    "POST", "/api/captcha_oa/tick", server.apiKey.plaintext(), "alice", null, "{}");
            assertThat(again.json().path("data").path("loginInputUrl").asText()).isEqualTo(url);
            var logs = server.runtime.callLogs().list(null, null, 10);
            assertThat(logs).isNotEmpty();
            assertThat(logs).allSatisfy(entry -> assertThat(entry.errorMessage()).doesNotContain(token));

            // 拒绝携带 API Key 访问或提交一次性链接。
            HttpResponse<String> withKey = send(HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + server.apiKey.plaintext())
                    .GET().build());
            assertThat(withKey.statusCode()).isEqualTo(403);

            // 拒绝跨源 Origin 提交。
            HttpResponse<String> crossOrigin = send(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("Origin", "https://evil.example")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"value\":\"" + IMG_CODE + "\"}")).build());
            assertThat(crossOrigin.statusCode()).isEqualTo(403);

            // 正常免控制台口令打开验证页，检查安全头与无内联 style 属性。
            HttpResponse<String> page = send(HttpRequest.newBuilder(URI.create(url)).GET().build());
            assertThat(page.statusCode()).isEqualTo(200);
            assertThat(page.headers().firstValue("X-Frame-Options")).contains("DENY");
            assertThat(page.headers().firstValue("Cache-Control")).contains("no-store");
            assertThat(page.headers().firstValue("Referrer-Policy")).contains("no-referrer");
            assertThat(page.headers().firstValue("Content-Security-Policy")).get().asString()
                    .contains("frame-ancestors 'none'")
                    .contains("style-src 'nonce-");
            assertThat(page.body()).contains("OA 验证码示例").doesNotContain("style=\"");

            // 拉取图片字节。
            HttpResponse<byte[]> img = http.send(
                    HttpRequest.newBuilder(URI.create(url + "/image")).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(img.statusCode()).isEqualTo(200);
            assertThat(img.body()).startsWith((byte) 0x89, (byte) 0x50, (byte) 0x4E, (byte) 0x47);

            // 提交非法空串返回 400 且票据仍然保留。
            HttpResponse<String> emptySubmit = send(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"value\":\"\"}")).build());
            assertThat(emptySubmit.statusCode()).isEqualTo(400);
            assertThat(send(HttpRequest.newBuilder(URI.create(url)).GET().build()).statusCode()).isEqualTo(200);

            // 提交正确验证码后立即完成登录并烧毁链接。
            HttpResponse<String> okSubmit = send(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"value\":\"" + IMG_CODE + "\"}")).build());
            assertThat(okSubmit.statusCode()).isEqualTo(200);
            assertThat(ApiJson.tree(okSubmit.body()).path("data").path("ok").asBoolean()).isTrue();
            assertThat(send(HttpRequest.newBuilder(URI.create(url)).GET().build()).statusCode()).isEqualTo(404);

            // 回到业务调用直接成功。
            TestServer.Reply done = server.call(
                    "POST", "/api/captcha_oa/tick", server.apiKey.plaintext(), "alice", null, "{}");
            assertThat(done.status()).isEqualTo(200);
            assertThat(done.json().path("data").path("ok").asBoolean()).isTrue();
        }
    }

    @Test
    void twoStepAskThroughBoundAuthenticatorRotatesTicketWithoutLeakingAuthIdentityViaMcp() throws Exception {
        startUpstream();
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp, PASSWORD, config)) {
            server.runtime.localConches().importBytes(authenticatorTwoStepYaml(baseUrl()).getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            server.runtime.localConches().importBytes(businessConsumerYaml(baseUrl()).getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);

            ConchDoc authDoc = server.runtime.registry().installed("secret_sso_auth").orElseThrow().doc();
            server.runtime.admin().createAccount(Origin.LOCAL, "secret_sso_auth", "sso_priv_acct", Actors.CONSOLE);
            server.runtime.admin().writeCredentials(
                    Origin.LOCAL, authDoc, "sso_priv_acct", Map.of("username", "alice", "password", PASSWORD), Actors.CONSOLE);

            server.runtime.admin().createAccount(Origin.LOCAL, "oa_portal", "work_acct", Actors.CONSOLE);
            server.runtime.authenticators().bind(
                    Origin.LOCAL, "oa_portal", "work_acct", "sso_priv_acct", baseUrl(), Actors.CONSOLE);

            // 通过 MCP 调用业务包，触发绑定授权器的第一步图形验证码。
            String sessionId = mcpInitialize(server, server.apiKey.plaintext());
            JsonNode call1 = mcpToolCall(server, server.apiKey.plaintext(), sessionId, "call_capability",
                    Map.of("name", "oa_portal__ping", "arguments", Map.of()));
            assertThat(call1.path("result").path("isError").asBoolean()).isTrue();
            JsonNode err = call1.path("result").path("structuredContent").path("error");
            assertThat(err.path("code").asText()).isEqualTo("LOGIN_INPUT_REQUIRED");
            String url1 = err.path("loginInputUrl").asText();
            assertThat(url1).startsWith(server.base() + LoginInputTickets.ROUTE_PREFIX);
            assertThat(err.path("hint").asText()).contains(url1);
            // 严格隐藏授权器名与授权器账号名。
            assertThat(call1.toString()).doesNotContain("secret_sso_auth").doesNotContain("sso_priv_acct");

            HttpResponse<String> page1 = send(HttpRequest.newBuilder(URI.create(url1)).GET().build());
            assertThat(page1.statusCode()).isEqualTo(200);
            assertThat(page1.body()).contains("OA 业务门户")
                    .doesNotContain("secret_sso_auth")
                    .doesNotContain("sso_priv_acct");

            // 提交第一步图形码 -> 自动进入第二步手机短信验证码并轮换新 token。
            HttpResponse<String> step1 = send(HttpRequest.newBuilder(URI.create(url1))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"value\":\"" + IMG_CODE + "\"}")).build());
            assertThat(step1.statusCode()).isEqualTo(200);
            JsonNode nextStep = ApiJson.tree(step1.body()).path("data").path("nextStep");
            String token2 = nextStep.path("token").asText();
            assertThat(token2).isNotBlank();
            assertThat(nextStep.path("kind").asText()).isEqualTo("code");
            assertThat(nextStep.path("label").asText()).isEqualTo("手机短信验证码");
            assertThat(nextStep.path("canResend").asBoolean()).isTrue();
            assertThat(smsHits).hasValue(1);
            // 第一步旧链接已立即失效。
            assertThat(send(HttpRequest.newBuilder(URI.create(url1)).GET().build()).statusCode()).isEqualTo(404);

            // 在新链接提交第二步短信验证码 -> 登录彻底完成。
            String url2 = server.base() + LoginInputTickets.ROUTE_PREFIX + token2;
            HttpResponse<String> step2 = send(HttpRequest.newBuilder(URI.create(url2))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"value\":\"" + SMS_CODE + "\"}")).build());
            assertThat(step2.statusCode()).isEqualTo(200);
            assertThat(ApiJson.tree(step2.body()).path("data").path("ok").asBoolean()).isTrue();
            assertThat(send(HttpRequest.newBuilder(URI.create(url2)).GET().build()).statusCode()).isEqualTo(404);

            // 再次通过 MCP 调用业务能力直接成功。
            JsonNode call2 = mcpToolCall(server, server.apiKey.plaintext(), sessionId, "call_capability",
                    Map.of("name", "oa_portal__ping", "arguments", Map.of()));
            assertThat(call2.path("result").path("isError").asBoolean()).isFalse();
            assertThat(call2.path("result").path("structuredContent").path("ok").asBoolean()).isTrue();
        }
    }

    @Test
    void keyRevocationWrongCodeAbandonAndDevTestLoginAllHonorTicketLifecycle() throws Exception {
        startUpstream();
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp, PASSWORD, config)) {
            server.runtime.localConches().importBytes(singleCaptchaYaml(baseUrl()).getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            ConchDoc doc = server.runtime.registry().find("captcha_oa").orElseThrow();
            server.runtime.admin().createAccount("captcha_oa", "alice", Actors.CONSOLE);
            server.runtime.admin().writeCredentials(
                    doc, "alice", Map.of("username", "alice", "password", PASSWORD), Actors.CONSOLE);

            // 1. 吊销签发 API Key 后，一次性验证链接立即失效。
            CreatedApiKey disposable = server.runtime.admin().createApiKey(
                    "temp", ApiKeyScope.explicit(true, java.util.Set.of(), java.util.Set.of(), java.util.Set.of(), false, false),
                    Actors.CONSOLE);
            TestServer.Reply paused1 = server.call("POST", "/api/captcha_oa/tick", disposable.plaintext(), "alice", null, "{}");
            String url1 = paused1.json().path("data").path("loginInputUrl").asText();
            assertThat(send(HttpRequest.newBuilder(URI.create(url1)).GET().build()).statusCode()).isEqualTo(200);
            server.runtime.admin().revokeApiKey(disposable.id(), Actors.CONSOLE);
            assertThat(send(HttpRequest.newBuilder(URI.create(url1)).GET().build()).statusCode()).isEqualTo(404);

            // 2. 输入错误验证码后立刻烧毁链接（防止暴力试错）。
            TestServer.Reply paused2 = server.call("POST", "/api/captcha_oa/tick", server.apiKey.plaintext(), "alice", null, "{}");
            String url2 = paused2.json().path("data").path("loginInputUrl").asText();
            HttpResponse<String> wrong = send(HttpRequest.newBuilder(URI.create(url2))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"value\":\"WRONG\"}")).build());
            assertThat(wrong.statusCode()).isEqualTo(422);
            assertThat(ApiJson.tree(wrong.body()).path("error").path("code").asText()).isEqualTo("AUTH_FAILED");
            assertThat(send(HttpRequest.newBuilder(URI.create(url2)).GET().build()).statusCode()).isEqualTo(404);

            // 3. DELETE 主动放弃等待并作废链接。
            TestServer.Reply paused3 = server.call("POST", "/api/captcha_oa/tick", server.apiKey.plaintext(), "alice", null, "{}");
            String url3 = paused3.json().path("data").path("loginInputUrl").asText();
            HttpResponse<String> abandoned = send(HttpRequest.newBuilder(URI.create(url3)).DELETE().build());
            assertThat(abandoned.statusCode()).isEqualTo(200);
            assertThat(send(HttpRequest.newBuilder(URI.create(url3)).GET().build()).statusCode()).isEqualTo(404);

            // 4. 开发者模式 hermit_dev__test_login 与 hermit_dev__trial_run 同样签发并返回直达链接，且冷却期内 resend 返 409 不作废链接。
            server.runtime.debug().setEnabled(true, Actors.CONSOLE);
            CreatedApiKey devKey = server.runtime.admin().createApiKey(
                    "dev", ApiKeyScope.explicit(true, java.util.Set.of(), java.util.Set.of(), java.util.Set.of(), false, true),
                    Actors.CONSOLE);
            String devSession = mcpInitialize(server, devKey.plaintext());
            JsonNode testLogin = mcpToolCall(server, devKey.plaintext(), devSession, "call_write_capability",
                    Map.of("name", "hermit_dev__test_login", "arguments", Map.of("conch", "captcha_oa", "account", "alice")));
            JsonNode devErr = testLogin.path("result").path("structuredContent").path("error");
            assertThat(devErr.path("code").asText()).isEqualTo("LOGIN_INPUT_REQUIRED");
            String devUrl = devErr.path("loginInputUrl").asText();
            assertThat(devUrl).startsWith(server.base() + LoginInputTickets.ROUTE_PREFIX);
            assertThat(devErr.path("hint").asText()).contains(devUrl);
            assertThat(send(HttpRequest.newBuilder(URI.create(devUrl)).GET().build()).statusCode()).isEqualTo(200);

            HttpResponse<String> tooFast = send(HttpRequest.newBuilder(URI.create(devUrl + "/resend"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build());
            assertThat(tooFast.statusCode()).isEqualTo(409);
            assertThat(send(HttpRequest.newBuilder(URI.create(devUrl)).GET().build()).statusCode()).isEqualTo(200);

            JsonNode trial = mcpToolCall(server, devKey.plaintext(), devSession, "call_write_capability",
                    Map.of("name", "hermit_dev__trial_run",
                            "arguments", Map.of("conch", "captcha_oa", "action", "tick", "account", "alice", "input", Map.of())));
            JsonNode trialErr = trial.path("result").path("structuredContent").path("error");
            assertThat(trialErr.path("code").asText()).isEqualTo("LOGIN_INPUT_REQUIRED");
            assertThat(trialErr.path("loginInputUrl").asText()).isEqualTo(devUrl);
        }
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String mcpInitialize(TestServer server, String apiKey) throws Exception {
        String body = ApiJson.write(Map.of(
                "jsonrpc", "2.0",
                "id", 1,
                "method", "initialize",
                "params", Map.of(
                        "protocolVersion", "2025-11-25",
                        "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "test", "version", "1.0"))));
        HttpResponse<String> resp = send(HttpRequest.newBuilder(URI.create(server.base() + "/mcp"))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());
        assertThat(resp.statusCode()).isEqualTo(200);
        return resp.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    private JsonNode mcpToolCall(
            TestServer server, String apiKey, String sessionId, String toolName, Map<String, Object> arguments
    ) throws Exception {
        String body = ApiJson.write(Map.of(
                "jsonrpc", "2.0",
                "id", 2,
                "method", "tools/call",
                "params", Map.of("name", toolName, "arguments", arguments)));
        HttpResponse<String> resp = send(HttpRequest.newBuilder(URI.create(server.base() + "/mcp"))
                .header("Authorization", "Bearer " + apiKey)
                .header("Mcp-Session-Id", sessionId)
                .header("MCP-Protocol-Version", "2025-11-25")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());
        assertThat(resp.statusCode()).isEqualTo(200);
        return ApiJson.tree(resp.body());
    }

    private void startUpstream() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        upstream.setExecutor(executor);
        upstream.createContext("/captcha.png", ex -> {
            int n = captchaHits.incrementAndGet();
            byte[] png = new byte[] {
                    (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                    0, 0, 0, 1, (byte) n
            };
            ex.getResponseHeaders().set("Content-Type", "image/png");
            ex.sendResponseHeaders(200, png.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(png);
            }
        });
        upstream.createContext("/login", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (body.contains("code=" + IMG_CODE)) {
                ex.getResponseHeaders().add("Set-Cookie", "SID=ok-single; Path=/");
                replyJson(ex, 200, "{\"ok\":true}");
            } else {
                replyJson(ex, 401, "{\"error\":\"bad captcha\"}");
            }
        });
        upstream.createContext("/sso/send-sms", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (body.contains("img=" + IMG_CODE)) {
                smsHits.incrementAndGet();
                replyJson(ex, 200, "{\"sent\":true}");
            } else {
                replyJson(ex, 401, "{\"error\":\"bad img\"}");
            }
        });
        upstream.createContext("/sso/verify-sms", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (body.contains("sms=" + SMS_CODE)) {
                ex.getResponseHeaders().add("Set-Cookie", "SSO_SID=sso-ok; Path=/");
                replyJson(ex, 200, "{\"ok\":true,\"sso_token\":\"tok-sso-12345\"}");
            } else {
                replyJson(ex, 401, "{\"error\":\"bad sms\"}");
            }
        });
        upstream.createContext("/sso/alive", ex -> {
            String cookie = ex.getRequestHeaders().getFirst("Cookie");
            if (cookie != null && cookie.contains("SSO_SID=sso-ok")) {
                replyJson(ex, 200, "{\"alive\":true}");
            } else {
                replyJson(ex, 401, "{\"alive\":false}");
            }
        });
        upstream.createContext("/api/tick", ex -> {
            String cookie = ex.getRequestHeaders().getFirst("Cookie");
            if (cookie != null && cookie.contains("SID=ok-single")) {
                replyJson(ex, 200, "{\"ok\":true}");
            } else {
                replyJson(ex, 401, "{\"error\":\"login required\"}");
            }
        });
        upstream.createContext("/biz/ping", ex -> {
            String cookie = ex.getRequestHeaders().getFirst("Cookie");
            if (cookie != null && cookie.contains("SSO_SID=sso-ok")) {
                replyJson(ex, 200, "{\"ok\":true}");
            } else {
                replyJson(ex, 401, "{\"error\":\"sso required\"}");
            }
        });
        upstream.start();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + upstream.getAddress().getPort();
    }

    private static void replyJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String singleCaptchaYaml(String baseUrl) {
        return """
                conch: captcha_oa
                version: 1.0.0
                title: OA 验证码示例
                description: 图形验证码登录测试
                driver: http
                min_crab_version: 1.4.0
                base_url: %s
                credentials:
                  username: { type: text, required: true, label: 用户名 }
                  password: { type: secret, required: true, label: 密码 }
                auth:
                  steps:
                    - request:
                        method: GET
                        path: /captcha.png
                    - ask:
                        into: captcha_code
                        kind: image
                        label: 图形验证码
                        hint: 请输入图中字符
                        timeout_s: 300
                    - request:
                        method: POST
                        path: /login
                        form:
                          username: "{{credential.username}}"
                          password: "{{credential.password}}"
                          code: "{{captcha_code}}"
                    - assert:
                        status: 200
                actions:
                  tick:
                    title: 打卡测试
                    description: 执行带验证码登录的写测试
                    method: POST
                    output:
                      ok: { type: boolean, description: 结果, value: "{{ok}}" }
                    examples:
                      - input: {}
                        output: { ok: true }
                    notes: 测试。
                    related: []
                    steps:
                      - request:
                          method: POST
                          path: /api/tick
                      - extract:
                          ok: { jsonpath: "$.ok" }
                """.formatted(baseUrl);
    }

    private static String authenticatorTwoStepYaml(String baseUrl) {
        return """
                conch: secret_sso_auth
                version: 1.0.0
                title: 内部统一认证中心
                description: 两步验证码授权器
                driver: auth
                min_crab_version: 1.13.0
                credentials:
                  username: { type: text, required: true, label: 用户名 }
                  password: { type: secret, required: true, label: 密码 }
                auth:
                  origins:
                    - %s
                  allow_hosts:
                    - %s
                  exports:
                    sso_token: { description: 统一认证令牌 }
                  alive_check:
                    request:
                      method: GET
                      url: %s/sso/alive
                  steps:
                    - request:
                        method: GET
                        url: %s/captcha.png
                    - ask:
                        into: img_code
                        kind: image
                        label: 图形验证码
                        hint: 第一步请输入图形码
                        timeout_s: 300
                    - request:
                        method: POST
                        url: %s/sso/send-sms
                        form:
                          username: "{{credential.username}}"
                          img: "{{img_code}}"
                    - ask:
                        into: sms_code
                        kind: code
                        label: 手机短信验证码
                        hint: 第二步请输入 6 位短信码
                        timeout_s: 300
                    - request:
                        method: POST
                        url: %s/sso/verify-sms
                        form:
                          username: "{{credential.username}}"
                          password: "{{credential.password}}"
                          sms: "{{sms_code}}"
                    - assert:
                        status: 200
                    - extract:
                        sso_token: { jsonpath: "$.sso_token" }
                """.formatted(baseUrl, baseUrl, baseUrl, baseUrl, baseUrl, baseUrl);
    }

    private static String businessConsumerYaml(String baseUrl) {
        return """
                conch: oa_portal
                version: 1.0.0
                title: OA 业务门户
                description: 复用统一认证的业务包
                driver: http
                min_crab_version: 1.13.0
                base_url: %s
                auth:
                  use: secret_sso_auth
                  min_version: 1.0.0
                actions:
                  ping:
                    title: 门户探活
                    description: 查询门户在线状态
                    method: GET
                    idempotent: true
                    mcp:
                      read_only: true
                    output:
                      ok: { type: boolean, description: 状态, value: "{{ok}}" }
                    examples:
                      - input: {}
                        output: { ok: true }
                    notes: 测试。
                    related: []
                    steps:
                      - request:
                          method: GET
                          path: /biz/ping
                      - extract:
                          ok: { jsonpath: "$.ok" }
                """.formatted(baseUrl);
    }
}
