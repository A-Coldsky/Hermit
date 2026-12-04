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
    void non2xxIsOnlyExcusedWhenTheBranchThatRanActuallyAsserts() {
        ConchDoc doc = doc();
        try (SessionManager sessions = new SessionManager()) {
            RuleEngine engine = engine(sessions, doc);

            // 走到带断言的分支：由断言判断。
            ExecutionResult taken = run(engine, doc, "branch_taken");
            assertThat(taken.error().code()).isEqualTo(ErrorCode.INVALID_INPUT);
            assertThat(taken.error().message()).isEqualTo("上游拒绝了这次操作");

            // 走了另一个分支：没有断言接手，422 不能当成成功。
            ExecutionResult untaken = run(engine, doc, "branch_untaken");
            assertThat(untaken.success()).isFalse();
            assertThat(untaken.error().code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(untaken.error().failedStepType()).isEqualTo("request");

            // 后面还有请求时，在发出下一次请求之前就报错。
            hits.set(0);
            ExecutionResult next = run(engine, doc, "branch_untaken_then_request");
            assertThat(next.error().code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(hits.get()).isEqualTo(1);

            // session_expired 的断言同样处理。
            ExecutionResult expiry = run(engine, doc, "branch_untaken_expiry");
            assertThat(expiry.error().code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);

            // 2xx 走了没有断言的分支仍然成功。
            ExecutionResult fine = run(engine, doc, "branch_ok");
            assertThat(fine.success()).as(String.valueOf(fine.error())).isTrue();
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
        yaml.append(branch("branch_taken", "unprocessable", "NO_STOCK", "business_error", ""));
        yaml.append(branch("branch_untaken", "unprocessable", "NEVER", "business_error", ""));
        yaml.append(branch("branch_untaken_then_request", "unprocessable", "NEVER", "business_error",
                "- request: {method: POST, path: /api/ok}\n"));
        yaml.append(branch("branch_untaken_expiry", "unprocessable", "NEVER", "session_expired", ""));
        yaml.append(branch("branch_ok", "ok", "NEVER", "business_error", ""));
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

    private static String branch(String name, String path, String when, String onFail, String tail) {
        return """
                  %s:
                    title: 分支 %s
                    description: 提交一条记录，只有一个分支带断言
                    mcp: {expose: true}
                    steps:
                      - request: {method: POST, path: /api/%s}
                      - extract:
                          code: {jsonpath: "$.code"}
                      - if:
                          equals: {code: "%s"}
                          then:
                            - assert:
                                equals: {code: "0"}
                                on_fail: %s
                          else:
                            - set: {seen: "yes"}
                """.formatted(name, name, path, when, onFail)
                + tail.indent(6)
                + """
                    output: {ok: {type: string, description: 结果, value: ok}}
                    examples: [{input: {}, output: {ok: ok}}]
                    notes: 测试
                    related: []
                """;
    }

    @Test
    void businessMessageRuntimeStripsSecretRootsAndTaintedVars() {
        String yaml = """
                conch: biz_secret_guard
                version: 1.0.0
                driver: http
                min_crab_version: 1.15.0
                title: 业务拒绝秘密隔离
                description: 即使绕过静态校验，运行时 businessMessage 也剥离 credential/login/tainted 变量
                base_url: %s
                credentials:
                  password: {type: secret, required: true}
                actions:
                  tainted_msg:
                    title: 污点变量消息
                    description: 尝试在 message 引用经 set 派生的凭证
                    method: POST
                    input: {}
                    steps:
                      - request: {method: POST, path: /api/empty_title}
                      - set: {leaked: "{{credential.password | base64}}"}
                      - assert:
                          equals: {code: "0"}
                          on_fail: business_error
                          message: "{{leaked}}"
                    output: {ok: {type: string, description: 结果, value: ok}}
                    examples: [{input: {}, output: {ok: ok}}]
                    notes: 测试
                    related: []
                """.formatted(base);
        ConchDoc doc = ConchParser.parse(yaml);
        try (SessionManager sessions = new SessionManager()) {
            RuleEngine engine = engine(sessions, doc);
            ExecutionResult res = run(engine, doc, "tainted_msg");
            assertThat(res.success()).isFalse();
            assertThat(res.error().code()).isEqualTo(ErrorCode.INVALID_INPUT);
            String encoded = java.util.Base64.getEncoder()
                    .encodeToString("pass  word 1".getBytes(StandardCharsets.UTF_8));
            assertThat(res.error().message()).isEqualTo(RuleEngine.BUSINESS_REJECTED);
            assertThat(res.error().message()).doesNotContain(encoded).doesNotContain("pass  word 1");
        }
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
