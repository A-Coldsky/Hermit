package dev.hermit.crab.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.management.ManagementFactory;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.template.FilterRegistry;
import dev.hermit.common.template.TemplateEngine;
import dev.hermit.crab.store.Origin;

/**
 * CSS {@code :matches*}/{@code [attr~=]}、JSONPath {@code =~} 里的正则也受能力 deadline 约束；
 * 超时的 regex 匹配真正停下、放开匹配池；不带 each 的 regex 提取不收集全部匹配；
 * XPath 函数表达式的报错和非法语法区分开。
 */
class ExtractorGuardsTest {

    /** {@code ((a+)+)+$} 对 25 个 a 加一个 ! 在本机要回溯几秒，远超下面的 deadline。 */
    private static final String SLOW = "a".repeat(25) + "!";
    private static final String BACKTRACK = "((a+)+)+$";

    private final FilterRegistry filters = FilterRegistry.defaults();
    private final TemplateEngine templates = new TemplateEngine(filters);

    @ParameterizedTest
    @ValueSource(strings = {
            "p:matches(" + BACKTRACK + ")",
            "p:matchesOwn(" + BACKTRACK + ")",
            "p:matchesWholeText(" + BACKTRACK + ")",
            "p[title~=" + BACKTRACK + "]"
    })
    @Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void cssRegexStopsWaitingAtTheDeadline(String css) {
        Map<String, Object> vars = response("<p title='" + SLOW + "'>" + SLOW + "</p>");
        long started = System.nanoTime();
        assertThatThrownBy(() -> Extractors.apply(
                Map.of("hit", Map.of("css", css)), vars, filters, templates,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)))
                .isInstanceOf(DeadlineExceeded.class)
                .satisfies(ex -> assertThat(((DeadlineExceeded) ex).type).isEqualTo("extract"));
        assertThat(elapsedMillis(started)).isLessThan(1_000L);
        assertThat(vars).doesNotContainKey("hit");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void jsonPathRegexFilterStopsWaitingAtTheDeadline() {
        Map<String, Object> vars = response("{\"items\":[{\"n\":\"" + SLOW + "\"}]}");
        long started = System.nanoTime();
        assertThatThrownBy(() -> Extractors.apply(
                Map.of("hit", Map.of("jsonpath", "$.items[?(@.n =~ /" + BACKTRACK + "/)].n")), vars, filters, templates,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)))
                .isInstanceOf(DeadlineExceeded.class);
        assertThat(elapsedMillis(started)).isLessThan(1_000L);
    }

    @Test
    void cssAndJsonPathRegexStillSelect() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        Map<String, Object> html = response("<p title='x-12'>A</p><p title='y'>B</p><p>C9</p>");
        Extractors.apply(Map.of(
                "byAttr", Map.of("css", "p[title~=^x-\\d+$]"),
                "byText", Map.of("css", "p:matches(C\\d)"),
                "none", Map.of("css", "p:matchesOwn(^Z$)", "optional", true)), html, filters, templates, deadline);
        assertThat(html).containsEntry("byAttr", "A").containsEntry("byText", "C9").containsEntry("none", null);

        Map<String, Object> json = response("{\"items\":[{\"n\":\"a1\"},{\"n\":\"b22\"}]}");
        Extractors.apply(Map.of("n", Map.of("jsonpath", "$.items[?(@.n =~ /b\\d+/)].n")), json, filters, templates,
                deadline);
        assertThat(json).containsEntry("n", "b22");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void cssRegexTimesOutAndReleasesTheAccountLock() {
        EngineSettings settings = new EngineSettings(Duration.ofMillis(200), Duration.ofMinutes(10), 3);
        try (SessionManager sessions = new SessionManager(new NopSessionPersistence(), settings, Clock.systemUTC())) {
            ConchRegistry registry = new ConchRegistry();
            registry.put(ConchParser.parse(conch()));
            RuleEngine engine = new RuleEngine(registry, sessions, settings);
            AccountContext account = EngineTestSupport.account("alice", EngineTestSupport.PASSWORD, "http://127.0.0.1");
            warmUp(registry, account, "css_lock");

            ExecutionResult stuck = engine.execute(EngineTestSupport.request(
                    Origin.OFFICIAL, "css_lock", "stuck", "alice", Map.of(), account));
            assertThat(stuck.success()).isFalse();
            assertThat(stuck.error().code()).isEqualTo(ErrorCode.TIMEOUT);
            assertThat(stuck.error().failedStepType()).isEqualTo("extract");
            assertThat(stuck.durationMillis()).isLessThan(1_000L);

            ExecutionResult plain = engine.execute(EngineTestSupport.request(
                    Origin.OFFICIAL, "css_lock", "plain", "alice", Map.of(), account));
            assertThat(plain.success()).as(plain.error() == null ? "" : plain.error().message()).isTrue();
            assertThat(plain.data()).isEqualTo(Map.of("value", "A1024"));
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void sessionExpiryJsonPathRegexStopsWaitingAtTheDeadline() {
        HttpResult slow = json("{\"items\":[{\"n\":\"" + SLOW + "\"}]}");
        Map<String, Object> rule = Map.of("json_exists", "$.items[?(@.n =~ /" + BACKTRACK + "/)]");
        long started = System.nanoTime();
        assertThatThrownBy(() -> SessionExpiry.matchExpired(List.of(rule), slow, null, null,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)))
                .isInstanceOf(DeadlineExceeded.class)
                .satisfies(ex -> assertThat(((DeadlineExceeded) ex).type).isEqualTo("request"));
        assertThat(elapsedMillis(started)).isLessThan(1_000L);

        HttpResult expired = json("{\"code\":\"E401\"}");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        assertThat(SessionExpiry.matchExpired(
                List.of(Map.of("json_exists", "$[?(@.code =~ /E4\\d+/)]")), expired, null, null, deadline))
                .isZero();
        assertThat(SessionExpiry.matchExpired(
                List.of(Map.of("json_equals", Map.of("$[?(@.code =~ /E5\\d+/)].code", "E401"))),
                expired, null, null, deadline))
                .isEqualTo(-1);
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void timedOutRegexFindsReleaseTheSharedMatchPool() throws Exception {
        // 30 个 a 不加保护要回溯几分钟。并发占满全部 32 个池槽，到点后应各自停下。
        String payload = "a".repeat(30) + "!";
        ExecutorService callers = Executors.newFixedThreadPool(32);
        try {
            List<Future<Throwable>> pending = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                pending.add(callers.submit(() -> {
                    try {
                        Extractors.apply(Map.of("hit", Map.of("regex", BACKTRACK, "from", "raw")),
                                raw(payload), filters, templates,
                                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300));
                        return null;
                    } catch (Throwable ex) {
                        return ex;
                    }
                }));
            }
            for (Future<Throwable> each : pending) {
                assertThat(each.get(10, TimeUnit.SECONDS)).isInstanceOf(DeadlineExceeded.class);
            }
        } finally {
            callers.shutdownNow();
        }
        Thread.sleep(1_000);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Map<String, Object> vars = raw("id=12345");
        Extractors.apply(Map.of("x", Map.of("regex", "(\\d+)", "from", "raw")), vars, filters, templates, deadline);
        assertThat(vars).containsEntry("x", "12345");
        assertThat(Extractors.regexFind("err\\w+", "errcode", deadline)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"(.)", "(x)"})
    void regexWithoutEachStopsAtTheFirstMatch(String regex) {
        Map<String, Object> vars = response("x".repeat(5 * 1024 * 1024));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        Extractors.apply(Map.of("x", Map.of("regex", regex)), vars, filters, templates, deadline);
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;
        assertThat(vars).containsEntry("x", "x");
        assertThat(allocated).isLessThan(16L * 1024 * 1024);
    }

    @Test
    void regexWithEachIsCappedAndStillCollectsEveryRowBelowTheCap() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        Map<String, Object> each = Map.of("c", Map.of("regex", "(x)"));

        Map<String, Object> small = response("x1 x2 x3");
        Extractors.apply(Map.of("rows", Map.of("regex", "x(\\d)", "each", Map.of("d", Map.of("regex", "(\\d)")))),
                small, filters, templates, deadline);
        assertThat(small.get("rows")).isEqualTo(List.of(Map.of("d", "1"), Map.of("d", "2"), Map.of("d", "3")));

        Map<String, Object> atCap = response("x".repeat(Extractors.MAX_REGEX_MATCHES));
        Extractors.apply(Map.of("rows", Map.of("regex", "(x)", "each", each)), atCap, filters, templates, deadline);
        assertThat((List<?>) atCap.get("rows")).hasSize(Extractors.MAX_REGEX_MATCHES);

        Map<String, Object> overCap = response("x".repeat(Extractors.MAX_REGEX_MATCHES + 1));
        assertThatThrownBy(() -> Extractors.apply(Map.of("rows", Map.of("regex", "(x)", "each", each)),
                overCap, filters, templates, deadline))
                .isInstanceOf(RuleProblem.class)
                .satisfies(ex -> assertThat(((RuleProblem) ex).summary)
                        .isEqualTo("提取 rows 失败：正则匹配超过 " + Extractors.MAX_REGEX_MATCHES + " 条（正则 (x)）"));
    }

    @Test
    void regexMissingGroupStillReportsTheGroup() {
        assertThatThrownBy(() -> Extractors.apply(Map.of("x", Map.of("regex", "x")), response("xx"), filters,
                templates, System.nanoTime() + TimeUnit.SECONDS.toNanos(5)))
                .isInstanceOf(RuleProblem.class)
                .satisfies(ex -> assertThat(((RuleProblem) ex).summary).contains("这个正则没有第 1 组"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"count(//p)", "string(//p/@title)", "concat(//p[1],'-')"})
    void xpathFunctionResultIsNotReportedAsSyntaxError(String xpath) {
        assertThatThrownBy(() -> Extractors.apply(Map.of("c", Map.of("xpath", xpath)),
                response("<p title='t'>A</p><p>B</p>"), filters, templates,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(5)))
                .isInstanceOf(RuleProblem.class)
                .satisfies(ex -> assertThat(((RuleProblem) ex).summary)
                        .startsWith("提取 c 失败：XPath 结果必须是节点集（XPath "));
    }

    @Test
    void invalidXpathAndNodeSetsKeepTheirBehavior() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        assertThatThrownBy(() -> Extractors.apply(Map.of("c", Map.of("xpath", "//p[")),
                response("<p>A</p>"), filters, templates, deadline))
                .isInstanceOf(RuleProblem.class)
                .satisfies(ex -> assertThat(((RuleProblem) ex).summary)
                        .isEqualTo("提取 c 失败：XPath 无法解析（XPath //p[）"));

        Map<String, Object> vars = response("<p title='t'>A</p>");
        Extractors.apply(Map.of("t", Map.of("xpath", "//p/@title")), vars, filters, templates, deadline);
        assertThat(vars).containsEntry("t", "t");
    }

    private static long elapsedMillis(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    /** 冷 JVM 第一次调用的类加载可能就超过 200ms 的能力上限，先用宽松上限的另一套会话预热一次。 */
    private static void warmUp(ConchRegistry registry, AccountContext account, String conch) {
        EngineSettings relaxed = new EngineSettings(Duration.ofSeconds(30), Duration.ofMinutes(10), 3);
        try (SessionManager warm = new SessionManager(new NopSessionPersistence(), relaxed, Clock.systemUTC())) {
            ExecutionResult result = new RuleEngine(registry, warm, relaxed).execute(EngineTestSupport.request(
                    Origin.OFFICIAL, conch, "plain", "alice", Map.of(), account));
            assertThat(result.success()).isTrue();
        }
    }

    @Test
    void cssBackslashEscapesStillTriggerRegexPoolAndDomClone() {
        assertThat(Extractors.cssRunsRegex("p:\\matches(a+)")).isTrue();
        assertThat(Extractors.cssRunsRegex("p:\\6d atches(a+)")).isTrue();
        assertThat(Extractors.cssRunsRegex("p:\\00006datches(a+)")).isTrue();
        assertThat(Extractors.cssRunsRegex("p:\\4d atchesOwn(a+)")).isTrue();
        assertThat(Extractors.cssRunsRegex("::text:\\matches(a+)")).isTrue();
        assertThat(Extractors.cssRunsRegex("p.plain")).isFalse();

        assertThat(Extractors.rewritesDocument("p:\\matchText")).isTrue();
        assertThat(Extractors.rewritesDocument("p:\\6d atchText")).isTrue();
        assertThat(Extractors.rewritesDocument("p.plain")).isFalse();

        long deadline = System.nanoTime() + Duration.ofMillis(200).toNanos();
        assertThatThrownBy(() -> Extractors.apply(
                Map.of("hit", Map.of("from", "raw", "css", "p:\\6d atches(" + BACKTRACK + ")")),
                raw("<p>" + SLOW + "</p>"),
                filters,
                templates,
                deadline))
                .isInstanceOf(DeadlineExceeded.class);
    }

    private static Map<String, Object> response(String body) {
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("response", Map.of("body", body));
        return vars;
    }

    private static Map<String, Object> raw(String text) {
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("raw", text);
        return vars;
    }

    private static HttpResult json(String body) {
        return new HttpResult(200, "http://127.0.0.1/api", "GET", "/api",
                Map.of("content-type", "application/json"), body, null, false,
                body.getBytes(java.nio.charset.StandardCharsets.UTF_8), List.of(), null, null);
    }

    private static String conch() {
        return """
                conch: css_lock
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 说明
                credentials:
                  username: { type: text, required: true }
                  password: { type: secret, required: true }
                actions:
                  stuck:
                    title: 能力
                    description: 说明
                    output:
                      value: { type: string, description: 结果, value: ok }
                    examples:
                      - input: {}
                        output: { value: ok }
                    notes: 注意
                    steps:
                      - set:
                          raw: "<p>%s</p>"
                      - extract:
                          hit:
                            from: raw
                            css: 'p:matches(%s)'
                  plain:
                    title: 能力
                    description: 说明
                    output:
                      value: { type: string, description: 结果 }
                    examples:
                      - input: {}
                        output: { value: A1024 }
                    notes: 注意
                    steps:
                      - set:
                          raw: ">A1024<"
                      - extract:
                          value:
                            from: raw
                            regex: '>(A\\d+)<'
                """.formatted(SLOW, BACKTRACK);
    }
}
