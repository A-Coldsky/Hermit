package dev.hermit.crab.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.validate.ConchValidator;
import dev.hermit.crab.store.Origin;

/** 1.15.0 assert 的 on_fail: business_error 与 message：上游按业务规则拒绝时把原因带给调用方。 */
class BusinessErrorEngineTest {

    private HttpServer server;
    private String base;
    private final AtomicInteger loginCount = new AtomicInteger();
    private final AtomicInteger hits = new AtomicInteger();
    private String lastTrace;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void serve(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if ("/login".equals(path)) {
            loginCount.incrementAndGet();
            exchange.getResponseHeaders().add("Set-Cookie", "SID=s1; Path=/");
            write(exchange, 200, "{\"code\":0,\"token\":\"secret-login-tok-1\"}");
            return;
        }
        hits.incrementAndGet();
        switch (path) {
            case "/api/ok" -> write(exchange, 200, "{\"code\":0,\"id\":\"T-1\"}");
            case "/api/empty_title" -> write(exchange, 200, "{\"code\":\"TITLE_EMPTY\",\"msg\":\"标题不能为空\"}");
            case "/api/unprocessable" -> write(exchange, 422, "{\"code\":\"NO_STOCK\",\"msg\":\"库存不足\"}");
            case "/api/no_msg" -> write(exchange, 200, "{\"code\":\"X\"}");
            case "/api/echo_secret" -> write(exchange, 200,
                    "{\"code\":\"BAD\",\"msg\":\"令牌 secret-login-tok-1 已被\\n  拒绝\"}");
            case "/api/echo_spaced" -> write(exchange, 200,
                    "{\"code\":\"BAD\",\"msg\":\"口令 pass  word 1 不对\"}");
            case "/api/long" -> write(exchange, 200, "{\"code\":\"BAD\",\"msg\":\"" + "长".repeat(1000) + "\"}");
            case "/api/padded" -> write(exchange, 200,
                    "{\"code\":\"BAD\",\"msg\":\"第一行" + " ".repeat(9000) + "第二行\"}");
            case "/api/straddle" -> write(exchange, 200,
                    "{\"code\":\"BAD\",\"msg\":\"" + "长".repeat(295) + "secret-login-tok-1 尾巴\"}");
            default -> write(exchange, 404, "{}");
        }
    }

    private static void write(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Test
    void failedBusinessAssertReturnsInvalidInputWithTheUpstreamReasonAndNeverReplays() {
        ConchDoc doc = doc();
        try (SessionManager sessions = new SessionManager()) {
            RuleEngine engine = engine(sessions, doc);

            ExecutionResult ok = run(engine, doc, "ok");
            assertThat(ok.success()).as(String.valueOf(ok.error())).isTrue();

            hits.set(0);
            ExecutionResult rejected = run(engine, doc, "empty_title");
            assertThat(rejected.success()).isFalse();
            assertThat(rejected.error().code()).isEqualTo(ErrorCode.INVALID_INPUT);
            assertThat(rejected.error().message()).isEqualTo("上游拒绝了这次操作：标题不能为空");
            assertThat(rejected.error().failedStepType()).isEqualTo("assert");
            // 幂等能力也不重放、不重新登录：这不是会话问题，重试结果一样。
            assertThat(hits.get()).isEqualTo(1);
            assertThat(loginCount.get()).isEqualTo(1);
            assertThat(lastTrace).contains("\"onFail\":\"business_error\"");

            // 非 2xx（除 401/403）也交给这条断言，不再直接报 UPSTREAM_ERROR。
            ExecutionResult unprocessable = run(engine, doc, "unprocessable");
            assertThat(unprocessable.error().code()).isEqualTo(ErrorCode.INVALID_INPUT);
            assertThat(unprocessable.error().message()).isEqualTo("上游拒绝了这次操作：库存不足");
        }
    }

    @Test
    void messageIsOptionalRedactedFlattenedAndClipped() {
        ConchDoc doc = doc();
        try (SessionManager sessions = new SessionManager()) {
            RuleEngine engine = engine(sessions, doc);

            // 没写 message，或 message 引用的变量取不到：只给固定说明，仍是 INVALID_INPUT。
            ExecutionResult plain = run(engine, doc, "no_message");
            assertThat(plain.error().code()).isEqualTo(ErrorCode.INVALID_INPUT);
            assertThat(plain.error().message()).isEqualTo("上游拒绝了这次操作");
            ExecutionResult missing = run(engine, doc, "no_msg");
            assertThat(missing.error().code()).isEqualTo(ErrorCode.INVALID_INPUT);
            assertThat(missing.error().message()).isEqualTo("上游拒绝了这次操作");

            ExecutionResult secret = run(engine, doc, "echo_secret");
            assertThat(secret.error().code()).isEqualTo(ErrorCode.INVALID_INPUT);
            assertThat(secret.error().message())
                    .doesNotContain("secret-login-tok-1")
                    .doesNotContain("\n")
                    .isEqualTo("上游拒绝了这次操作：令牌 *** 已被 拒绝");

            // 秘密自己带连续空白：先脱敏再压空白，否则对不上。
            ExecutionResult spaced = run(engine, doc, "echo_spaced");
            assertThat(spaced.error().message()).isEqualTo("上游拒绝了这次操作：口令 *** 不对");

            ExecutionResult longText = run(engine, doc, "long");
            assertThat(longText.error().message())
                    .isEqualTo("上游拒绝了这次操作：" + "长".repeat(300) + "…");

            // 大段空白先压掉再截断，后面的文字不丢。
            assertThat(run(engine, doc, "padded").error().message()).isEqualTo("上游拒绝了这次操作：第一行 第二行");

            // 秘密跨在截断点上：先脱敏再截断，不留半截。
            ExecutionResult straddle = run(engine, doc, "straddle");
            assertThat(straddle.error().message())
                    .doesNotContain("secret")
                    .isEqualTo("上游拒绝了这次操作：" + "长".repeat(295) + "*** 尾…");
        }
    }

    private ConchDoc doc() {
        StringBuilder yaml = new StringBuilder("""
                conch: demo_business
                version: 1.0.0
                driver: http
                min_crab_version: 1.15.0
                base_url: %s
                title: 业务错误
                description: 上游用 HTTP 200 加业务码拒绝操作
                credentials:
                  password: {type: secret, description: 口令, required: true}
                auth:
                  steps:
                    - request: {method: POST, path: /login}
                    - assert: {status: 200, cookie_exists: SID}
                    - extract: {tok: {jsonpath: "$.token"}}
                actions:
                """.formatted(base));
        for (String name : new String[] {"ok", "empty_title", "unprocessable", "no_msg", "echo_secret", "long", "straddle", "echo_spaced", "padded"}) {
            yaml.append(action(name, name, "message: \"{{msg}}\""));
        }
        yaml.append(action("no_message", "empty_title", ""));
        ConchDoc doc = ConchParser.parse(yaml.toString());
        assertThat(ConchValidator.validate(doc, ConchValidator.Context.of(CrabVersion.CURRENT)).errors()).isEmpty();
        return doc;
    }

    private static String action(String name, String path, String message) {
        return """
                  %s:
                    title: 提交 %s
                    description: 提交一条记录并返回上游结果
                    idempotent: true
                    mcp: {expose: true}
                    steps:
                      - request: {method: POST, path: /api/%s}
                      - extract:
                          code: {jsonpath: "$.code"}
                          msg: {jsonpath: "$.msg", optional: true}
                      - assert:
                          equals: {code: "0"}
                          on_fail: business_error
                          %s
                    output: {ok: {type: string, description: 结果, value: ok}}
                    examples: [{input: {}, output: {ok: ok}}]
                    notes: 测试
                    related: []
                """.formatted(name, name, path, message);
    }

    private RuleEngine engine(SessionManager sessions, ConchDoc doc) {
        ConchRegistry registry = new ConchRegistry();
        registry.put(doc, Origin.LOCAL);
        RuleEngine engine = new RuleEngine(registry, sessions, EngineSettings.defaults());
        engine.bindDevTraceSink(new DevTraceSink() {
            @Override
            public DevTraceDraft open(ExecutionRequest request) {
                return new DevTraceDraft(Instant.parse("2026-11-23T01:00:00Z"));
            }

            @Override
            public void save(ExecutionRequest request, Instant expiresAt, String body) {
                lastTrace = body;
            }
        });
        return engine;
    }

    private ExecutionResult run(RuleEngine engine, ConchDoc doc, String action) {
        return engine.execute(EngineTestSupport.request(
                Origin.LOCAL,
                doc.conch(),
                action,
                "default",
                Map.of(),
                new AccountContext() {
                    @Override
                    public Map<String, String> credentials() {
                        return Map.of("password", "pass  word 1");
                    }

                    @Override
                    public Map<String, String> config() {
                        return Map.of();
                    }
                }));
    }
}
