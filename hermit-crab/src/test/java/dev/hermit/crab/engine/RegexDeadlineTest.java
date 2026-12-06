package dev.hermit.crab.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.template.FilterRegistry;
import dev.hermit.common.template.TemplateEngine;
import dev.hermit.crab.store.Origin;

/**
 * JDK 17 对 {@code (a+)+$} 一次 find 就会返回。再套一层的 {@code ((a+)+)+$} 对一串 a
 * 再加一个匹配不上的字符，仍会在一次 find 里指数回溯。调用要在能力 deadline 附近结束，
 * 并放开这个账号的锁。
 */
class RegexDeadlineTest {

    private static final int BACKTRACK_AS = 26;
    private static final Duration BUDGET = Duration.ofMillis(200);

    private final FilterRegistry filters = FilterRegistry.defaults();
    private final TemplateEngine templates = new TemplateEngine(filters);

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void catastrophicRegexTimesOutAndReleasesTheAccountLock() {
        String payload = "a".repeat(BACKTRACK_AS) + "!";
        EngineSettings settings = new EngineSettings(BUDGET, Duration.ofMinutes(10), 3);
        try (SessionManager sessions = new SessionManager(new NopSessionPersistence(), settings, Clock.systemUTC())) {
            ConchRegistry registry = new ConchRegistry();
            registry.put(ConchParser.parse(conch(payload)));
            RuleEngine engine = new RuleEngine(registry, sessions, settings);
            AccountContext account = EngineTestSupport.account("alice", EngineTestSupport.PASSWORD, "http://127.0.0.1");
            warmUp(registry, account, "regex_lock");

            ExecutionResult stuck = engine.execute(EngineTestSupport.request(
                    Origin.OFFICIAL, "regex_lock", "stuck", "alice", Map.of(), account));
            assertThat(stuck.success()).isFalse();
            assertThat(stuck.data()).isNull();
            assertThat(stuck.error().code()).isEqualTo(ErrorCode.TIMEOUT);
            assertThat(stuck.error().message())
                    .startsWith("执行超时")
                    .contains("第 1 步")
                    .contains("extract")
                    .contains("能力超时上限");
            assertThat(stuck.error().failedStepIndex()).isEqualTo(1);
            assertThat(stuck.error().failedStepType()).isEqualTo("extract");
            assertThat(stuck.stepLogs()).hasSize(2);
            assertThat(stuck.stepLogs().get(1).index()).isEqualTo(1);
            assertThat(stuck.stepLogs().get(1).type()).isEqualTo("extract");
            assertThat(stuck.durationMillis()).isBetween(100L, 1_000L);

            ExecutionResult plain = engine.execute(EngineTestSupport.request(
                    Origin.OFFICIAL, "regex_lock", "plain", "alice", Map.of(), account));
            assertThat(plain.success()).as(plain.error() == null ? "" : plain.error().message()).isTrue();
            assertThat(plain.data()).isEqualTo(Map.of("value", "A1024"));
            assertThat(plain.durationMillis()).isLessThan(1_000L);
        }
    }

    @Test
    void ordinaryRegexStillExtracts() {
        Map<String, Object> vars = response(">A1024<");
        int count = Extractors.apply(
                Map.of("code", Map.of("regex", ">(A\\d+)<")),
                vars,
                filters,
                templates,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
        assertThat(vars.get("code")).isEqualTo("A1024");
        assertThat(count).isEqualTo(1);
    }

    @Test
    void regexDoesNotSucceedAfterTheDeadline() {
        Map<String, Object> vars = response(">A1024<");
        assertThatThrownBy(() -> Extractors.apply(
                Map.of("code", Map.of("regex", ">(A\\d+)<")),
                vars,
                filters,
                templates,
                System.nanoTime() - 1))
                .isInstanceOf(DeadlineExceeded.class);
        assertThat(vars).doesNotContainKey("code");
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void repeatedFindsStopAtTheDeadline() {
        // 不带 each 取到第一条就停；带 each 才会一次次 find。这个正则没有量词，在调用线程上匹配，
        // 每次 find 都要在几千个位置上试二十多个分支。
        String alternatives = "(?:bc|cd|de|ef|fg|gh|hi|ij|jk|kl|lm|mn|no|op|pq|qr|rs|st|tu|uv|vw|wx|xy)z";
        assertThat(Extractors.callerSafeRegex(alternatives)).isTrue();
        Map<String, Object> spec = Map.of("bit", Map.of(
                "regex", alternatives, "group", 0, "each", Map.of("v", Map.of("regex", "(z)"))));
        Map<String, Object> warm = response("aabcz");
        Extractors.apply(spec, warm, filters, templates, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
        assertThat(warm.get("bit")).isEqualTo(java.util.List.of(Map.of("v", "z")));

        Map<String, Object> vars = response(("a".repeat(3_997) + "bcz").repeat(1_000));
        long started = System.nanoTime();
        assertThatThrownBy(() -> Extractors.apply(
                spec, vars, filters, templates, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(20)))
                .isInstanceOf(DeadlineExceeded.class);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(1_000L);
        assertThat(vars).doesNotContainKey("bit");
    }

    @Test
    void singleQuantifierAndBackreferenceRegexesAreNotCallerSafe() {
        assertThat(Extractors.callerSafeRegex("abc")).isTrue();
        assertThat(Extractors.callerSafeRegex("login|signin")).isTrue();
        assertThat(Extractors.callerSafeRegex("^token=[0-9]$")).isTrue();

        assertThat(Extractors.callerSafeRegex(".*X")).isFalse();
        assertThat(Extractors.callerSafeRegex("[a-z]+X")).isFalse();
        assertThat(Extractors.callerSafeRegex(".*+X")).isFalse();
        assertThat(Extractors.callerSafeRegex("a{2}")).isFalse();
        assertThat(Extractors.callerSafeRegex("(a)\\1")).isFalse();
        assertThat(Extractors.callerSafeRegex("(a)\\9")).isFalse();
        assertThat(Extractors.callerSafeRegex("(?<g>a)\\k<g>")).isFalse();
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void deadlineExceededCarriesRequestForRegexFindAndExtractForExtractors() {
        assertThatThrownBy(() -> Extractors.regexFind("abc", "abc", System.nanoTime() - 1))
                .isInstanceOf(DeadlineExceeded.class)
                .satisfies(ex -> assertThat(((DeadlineExceeded) ex).type).isEqualTo("request"));

        assertThatThrownBy(() -> Extractors.regexFind(".*X", "abc", System.nanoTime() - 1))
                .isInstanceOf(DeadlineExceeded.class)
                .satisfies(ex -> assertThat(((DeadlineExceeded) ex).type).isEqualTo("request"));

        assertThatThrownBy(() -> Extractors.apply(
                Map.of("code", Map.of("regex", "abc", "group", 0)),
                response("abc"),
                filters,
                templates,
                System.nanoTime() - 1))
                .isInstanceOf(DeadlineExceeded.class)
                .satisfies(ex -> assertThat(((DeadlineExceeded) ex).type).isEqualTo("extract"));

        String payload = "a".repeat(BACKTRACK_AS) + "!";
        long started = System.nanoTime();
        assertThatThrownBy(() -> Extractors.regexFind(
                "((a+)+)+$", payload, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150)))
                .isInstanceOf(DeadlineExceeded.class)
                .satisfies(ex -> assertThat(((DeadlineExceeded) ex).type).isEqualTo("request"));
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(1_000L);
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

    private static Map<String, Object> response(String body) {
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("response", Map.of("body", body));
        return vars;
    }

    private static String conch(String payload) {
        return """
                conch: regex_lock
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
                          raw: "%s"
                      - extract:
                          hit:
                            from: raw
                            regex: '((a+)+)+$'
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
                """.formatted(payload);
    }
}
