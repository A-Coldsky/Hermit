package dev.hermit.crab.engine;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.apache.hc.client5.http.cookie.BasicCookieStore;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.model.OutputShapes;
import dev.hermit.common.template.FilterRegistry;
import dev.hermit.common.template.TemplateEngine;
import dev.hermit.common.template.TemplateException;

/**
 * 纯离线响应试炼器（供 {@code hermit_dev__dry_run_response} 调用）：
 * 不发起任何网络请求，也不读取任何真实账号凭证或 Cookie，只用与 {@link RuleEngine} 完全一致的
 * {@link Extractors}、{@link ScriptStep}、{@link SessionExpiry}、{@link StepRunner} 与 {@link TemplateEngine}
 * 对抓包快照响应或内联模拟响应执行会话失效判断、提取、脚本、断言与输出模板渲染。
 */
public final class ResponseDryRunner {

    private static final long DRY_RUN_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final FilterRegistry filters;
    private final TemplateEngine templates;
    private final ScriptStep scripts;
    private final StepRunner stepRunner;
    private final Clock clock;

    public ResponseDryRunner(Clock clock) {
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
        this.filters = FilterRegistry.defaults(RuleEngine.dateClock(this.clock));
        this.templates = new TemplateEngine(this.filters);
        this.scripts = new ScriptStep(this.clock);
        this.stepRunner = new StepRunner(this.templates, this.filters, this.clock);
    }

    public record MockResponse(
            int status,
            String url,
            String method,
            String path,
            Map<String, String> headers,
            String body,
            String redirect
    ) {
    }

    public record AssertOutcome(
            boolean passed,
            boolean sessionExpired,
            boolean businessError,
            String errorCode,
            String message,
            Integer failedIndex
    ) {
    }

    public record DryRunResult(
            int extractCount,
            Map<String, Object> extracted,
            boolean expired,
            Integer matchedExpiredRuleIndex,
            Object renderedOutput,
            AssertOutcome assertOutcome
    ) {
        public DryRunResult(
                int extractCount,
                Map<String, Object> extracted,
                boolean expired,
                Integer matchedExpiredRuleIndex,
                Object renderedOutput
        ) {
            this(extractCount, extracted, expired, matchedExpiredRuleIndex, renderedOutput, null);
        }
    }

    public DryRunResult run(
            MockResponse response,
            Map<String, Object> initialVars,
            Map<String, Object> extractSpec,
            Map<String, Object> scriptSpec,
            List<Map<String, Object>> expiredWhenRules,
            Map<String, Object> outputSpec
    ) {
        return run(response, initialVars, extractSpec, scriptSpec, expiredWhenRules, outputSpec, null, null);
    }

    public DryRunResult run(
            MockResponse response,
            Map<String, Object> initialVars,
            Map<String, Object> extractSpec,
            Map<String, Object> scriptSpec,
            List<Map<String, Object>> expiredWhenRules,
            Map<String, Object> outputSpec,
            List<Map<String, Object>> assertSpecs,
            Map<String, String> scriptLibraries
    ) {
        long deadline = System.nanoTime() + DRY_RUN_TIMEOUT_NANOS;
        Map<String, String> lowerHeaders = new LinkedHashMap<>();
        if (response.headers() != null) {
            response.headers().forEach((k, v) -> {
                if (k != null && v != null) {
                    lowerHeaders.putIfAbsent(k.toLowerCase(Locale.ROOT), v);
                }
            });
        }
        String body = stripBom(response.body() == null ? "" : response.body());
        String url = response.url() == null || response.url().isBlank() ? "https://dry-run.local/" : response.url();
        String method = response.method() == null || response.method().isBlank() ? "GET" : response.method();
        String path = response.path() == null || response.path().isBlank() ? pathOf(url) : response.path();
        String redirect = response.redirect();
        if (redirect == null && isRedirect(response.status())) {
            String loc = lowerHeaders.get("location");
            if (loc != null && !loc.isBlank()) {
                redirect = HttpCalls.normalizeLocation(loc);
            }
        }

        HttpResult httpResult = new HttpResult(
                response.status(),
                url,
                method,
                path,
                lowerHeaders,
                body,
                redirect,
                false,
                body.getBytes(StandardCharsets.UTF_8),
                List.of(),
                null,
                null);

        LinkedHashMap<String, Object> vars = new LinkedHashMap<>();
        vars.put("input", Map.of());
        vars.put("config", Map.of());
        if (initialVars != null) {
            for (Map.Entry<String, Object> entry : initialVars.entrySet()) {
                String key = entry.getKey();
                if (!"credential".equals(key) && !"login".equals(key) && !"response".equals(key) && !"now".equals(key)) {
                    vars.put(key, entry.getValue());
                }
            }
        }
        vars.put("response", FileSteps.view(httpResult, null));

        URI baseUri;
        try {
            baseUri = URI.create(url);
        } catch (IllegalArgumentException ex) {
            baseUri = URI.create("https://dry-run.local/");
        }

        LinkedHashMap<String, Object> before = new LinkedHashMap<>(vars);
        int extractCount = 0;
        try {
            // 与 RuleEngine 一致：先判定 auth.expired_when，命中时直接返回失效结果，不再执行后续 extract/script/assert/output。
            boolean expired = false;
            Integer matchedRule = null;
            if (expiredWhenRules != null && !expiredWhenRules.isEmpty()) {
                int idx = SessionExpiry.matchExpired(
                        expiredWhenRules, httpResult, new BasicCookieStore(), baseUri, deadline);
                if (idx >= 0) {
                    expired = true;
                    matchedRule = idx;
                    return new DryRunResult(0, Map.of(), true, matchedRule, null, null);
                }
            }
            if (extractSpec != null && !extractSpec.isEmpty()) {
                Map<String, Object> renderedExtract = Values.map(templates.render(extractSpec, vars));
                if (renderedExtract == null) {
                    throw new IllegalArgumentException("extract 必须是映射");
                }
                extractCount = Extractors.apply(renderedExtract, vars, filters, templates, deadline);
            }
            if (scriptSpec != null && !scriptSpec.isEmpty()) {
                Map<String, Object> renderedScript = renderScript(scriptSpec, vars);
                // 离线试炼没有真实凭证，强制走非凭证沙箱。
                renderedScript.remove("credential");
                Map<String, String> libs = scriptLibraries == null ? Map.of() : scriptLibraries;
                scripts.run(renderedScript, vars, deadline, libs, Set.of());
            }
            AssertOutcome assertOutcome = null;
            if (assertSpecs != null && !assertSpecs.isEmpty()) {
                assertOutcome = runAsserts(assertSpecs, vars, baseUri);
                if (assertOutcome.sessionExpired()) {
                    expired = true;
                }
            }
            Object renderedOutput = null;
            if (outputSpec != null && !outputSpec.isEmpty()
                    && (assertOutcome == null || assertOutcome.passed())) {
                renderedOutput = templates.render(OutputShapes.template(outputSpec), vars);
            }
            LinkedHashMap<String, Object> produced = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : vars.entrySet()) {
                String k = entry.getKey();
                if ("response".equals(k)) {
                    continue;
                }
                if (!before.containsKey(k) || !java.util.Objects.equals(before.get(k), entry.getValue())) {
                    produced.put(k, entry.getValue());
                }
            }
            return new DryRunResult(extractCount, produced, expired, matchedRule, renderedOutput, assertOutcome);
        } catch (RuleProblem ex) {
            throw new IllegalArgumentException(ex.summary);
        } catch (DeadlineExceeded ex) {
            throw new IllegalArgumentException("离线试炼超时");
        } catch (TemplateException ex) {
            throw new IllegalArgumentException(ex.getMessage());
        }
    }

    private AssertOutcome runAsserts(List<Map<String, Object>> assertSpecs, Map<String, Object> vars, URI baseUri) {
        BasicCookieStore cookies = new BasicCookieStore();
        for (int i = 0; i < assertSpecs.size(); i++) {
            Map<String, Object> raw = assertSpecs.get(i);
            if (raw == null || raw.isEmpty()) {
                continue;
            }
            try {
                Outcome outcome = stepRunner.dryCheck(raw, vars, cookies, baseUri);
                if (outcome.sessionLost()) {
                    return new AssertOutcome(false, true, false, ErrorCode.SESSION_EXPIRED.name(),
                            "断言未通过（on_fail: session_expired），按会话失效处理", i);
                }
            } catch (RuleProblem ex) {
                boolean business = ex.code == ErrorCode.INVALID_INPUT && "business_error".equals(raw.get("on_fail"));
                return new AssertOutcome(false, false, business, ex.code.name(), ex.summary, i);
            }
        }
        return new AssertOutcome(true, false, false, null, null, null);
    }

    private Map<String, Object> renderScript(Map<String, Object> def, Map<String, Object> vars) {
        LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : def.entrySet()) {
            if ("code".equals(entry.getKey()) || "use".equals(entry.getKey()) || "credential".equals(entry.getKey())) {
                copy.put(entry.getKey(), entry.getValue());
            } else {
                copy.put(entry.getKey(), templates.render(entry.getValue(), vars));
            }
        }
        return copy;
    }

    private static String stripBom(String text) {
        return !text.isEmpty() && text.charAt(0) == '\uFEFF' ? text.substring(1) : text;
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static String pathOf(String url) {
        try {
            String p = URI.create(url).getRawPath();
            return p == null || p.isEmpty() ? "/" : p;
        } catch (IllegalArgumentException ex) {
            return "/";
        }
    }
}
