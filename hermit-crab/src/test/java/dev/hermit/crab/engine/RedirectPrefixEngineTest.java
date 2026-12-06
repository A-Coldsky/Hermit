package dev.hermit.crab.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.crab.store.Origin;

/** expect_not_redirect 与 assert.not_redirected_to 按路径段匹配，只认同源或 auth.origins 里的跳转目标。 */
class RedirectPrefixEngineTest {

    private HttpServer server;
    private ExecutorService executor;
    private String base;
    private final AtomicInteger logins = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/", this::serve);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void serve(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String location = switch (path) {
            case "/login" -> null;
            case "/history" -> "/login_history.do?id=1";
            case "/info" -> "/loginfo";
            case "/external" -> "http://other.example.com/login";
            case "/query" -> "/login?from=report";
            case "/jsp" -> "/login.jsp";
            case "/sub" -> "/login/index.do";
            default -> null;
        };
        if (path.equals("/login")) {
            logins.incrementAndGet();
            exchange.getResponseHeaders().add("Set-Cookie", "sid=s1; Path=/");
        }
        if (location != null) {
            exchange.getResponseHeaders().add("Location", location);
        }
        exchange.sendResponseHeaders(location == null ? 200 : 302, -1);
        exchange.close();
    }

    @Test
    void expectNotRedirectIgnoresPathsThatOnlyShareTheTextPrefix() {
        // 能力 GET 不跟随的 302 是「上游状态码 302」，不是会话失效，也不重新登录。
        assertNotExpired(alive("/history"), "/login_history.do");
        assertNotExpired(alive("/info"), "/loginfo");
        assertThat(logins.get()).isEqualTo(2);
    }

    @Test
    void expectNotRedirectIgnoresOtherHosts() {
        assertNotExpired(alive("/external"), "other.example.com/login");
        assertThat(logins.get()).isEqualTo(1);
    }

    private static void assertNotExpired(ExecutionResult result, String location) {
        assertThat(result.error()).as(location).isNotNull();
        assertThat(result.error().code()).as(location).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(result.error().message()).as(location).isEqualTo("上游状态码 302");
    }

    @Test
    void expectNotRedirectStillCatchesTheLoginPage() {
        assertThat(alive("/query").error().code()).as("/login?from=").isEqualTo(ErrorCode.SESSION_EXPIRED);
        assertThat(alive("/jsp").error().code()).as("/login.jsp").isEqualTo(ErrorCode.SESSION_EXPIRED);
        assertThat(alive("/sub").error().code()).as("/login/index.do").isEqualTo(ErrorCode.SESSION_EXPIRED);
    }

    @Test
    void notRedirectedToUsesTheSameMatching() {
        assertThat(asserted("/history").success()).isTrue();
        assertThat(asserted("/external").success()).isTrue();
        ExecutionResult hit = asserted("/query");
        assertThat(hit.error().code()).isEqualTo(ErrorCode.RULE_MISMATCH);
        assertThat(hit.error().message()).startsWith(StepRunner.REDIRECT_FORBIDDEN);
    }

    @Test
    void pathUnderMatchesWholeSegments() {
        assertThat(HttpCalls.pathUnder("/login", "/login")).isTrue();
        assertThat(HttpCalls.pathUnder("/login/x", "/login")).isTrue();
        assertThat(HttpCalls.pathUnder("/login.do", "/login")).isTrue();
        assertThat(HttpCalls.pathUnder("/login;jsessionid=1", "/login")).isTrue();
        assertThat(HttpCalls.pathUnder("/login_history.do", "/login")).isFalse();
        assertThat(HttpCalls.pathUnder("/login-log", "/login")).isFalse();
        assertThat(HttpCalls.pathUnder("/cas/x", "/cas/")).isTrue();
        URI current = URI.create("http://oa.example/report");
        assertThat(HttpCalls.redirectsUnder("https://oa.example/login", current, "/login", null)).isTrue();
        assertThat(HttpCalls.redirectsUnder("http://evil.example/login", current, "/login", null)).isFalse();
        assertThat(HttpCalls.redirectsUnder("https://oa.example./login", current, "/login", null)).isTrue();
        // 离线试算不知道真实主机和 auth.origins，只比路径
        URI placeholder = URI.create("https://dry-run.local/");
        assertThat(HttpCalls.redirectsUnder("https://oa.example/login", placeholder, "/login", AuthReach.OFFLINE))
                .isTrue();
        assertThat(HttpCalls.redirectsUnder("https://oa.example/loginfo", placeholder, "/login", AuthReach.OFFLINE))
                .isFalse();
        assertThat(HttpCalls.redirectsUnder("https://oa.example/login", placeholder, "/login", AuthReach.NONE))
                .isFalse();

        // 1. 从 auth.origins 跳回包自己的 base_url/login 必须命中（即使 base_url 不在 auth.origins 集合里）。
        URI baseUri = URI.create("https://oa.example");
        URI ssoCurrent = URI.create("https://sso.example/do-login");
        AuthReach ssoOnly = AuthReach.of(java.util.Set.of("https://sso.example:443"), true);
        assertThat(HttpCalls.redirectsUnder("https://oa.example/login?err=1", ssoCurrent, baseUri, "/login", ssoOnly))
                .isTrue();
        assertThat(HttpCalls.redirectsUnder("https://evil.example/login", ssoCurrent, baseUri, "/login", ssoOnly))
                .isFalse();

        // 2. 路径段里的 . 与 .. 折叠：/./login、/app/../login、/../login 命中；/login/../home 不误命中。
        assertThat(HttpCalls.redirectsUnder("/./login", baseUri, baseUri, "/login", AuthReach.NONE)).isTrue();
        assertThat(HttpCalls.redirectsUnder("/app/../login", baseUri, baseUri, "/login", AuthReach.NONE)).isTrue();
        assertThat(HttpCalls.redirectsUnder("/../login", baseUri, baseUri, "/login", AuthReach.NONE)).isTrue();
        assertThat(HttpCalls.redirectsUnder("/login/../home", baseUri, baseUri, "/login", AuthReach.NONE)).isFalse();

        // 3. 回退路径（含非法字符无法 URI.resolve）也要去掉 # 片段再匹配路径段。
        dev.hermit.common.template.FilterRegistry filters = dev.hermit.common.template.FilterRegistry.defaults();
        StepRunner runner = new StepRunner(new dev.hermit.common.template.TemplateEngine(filters), filters);
        java.util.Map<String, Object> vars = new java.util.HashMap<>();
        vars.put("response", java.util.Map.of("status", 302, "redirect", "/login#tab with space", "url", "https://oa.example/a"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> runner.dryCheck(
                java.util.Map.of("not_redirected_to", "/login"),
                vars,
                new org.apache.hc.client5.http.cookie.BasicCookieStore(),
                baseUri))
                .hasMessageContaining(StepRunner.REDIRECT_FORBIDDEN);
    }

    private ExecutionResult alive(String path) {
        return execute("""
                - request: { method: GET, path: %s }
                """.formatted(path), "auth:\n  steps:\n    - request: {method: POST, path: /login}\n"
                + "  alive_check:\n    request: {method: GET, path: /me}\n    expect_not_redirect: /login\n");
    }

    private ExecutionResult asserted(String path) {
        return execute("""
                - request: { method: POST, path: %s }
                - assert: { not_redirected_to: /login }
                """.formatted(path), "");
    }

    private ExecutionResult execute(String steps, String auth) {
        String yaml = EngineTestSupport.actionConch("redir_conch", "run", steps, true)
                .replace("min_crab_version: 1.0.0", "min_crab_version: 1.12.0")
                .replace("actions:\n", auth + "actions:\n");
        EngineSettings settings = new EngineSettings(Duration.ofSeconds(20), Duration.ofMinutes(10), 3);
        try (SessionManager sessions = new SessionManager(new NopSessionPersistence(), settings, Clock.systemUTC())) {
            ConchRegistry registry = new ConchRegistry();
            registry.put(ConchParser.parse(yaml));
            RuleEngine engine = new RuleEngine(registry, sessions, settings);
            return engine.execute(EngineTestSupport.request(
                    Origin.OFFICIAL, "redir_conch", "run", "alice", Map.of(),
                    EngineTestSupport.account("alice", EngineTestSupport.PASSWORD, base)));
        }
    }
}
