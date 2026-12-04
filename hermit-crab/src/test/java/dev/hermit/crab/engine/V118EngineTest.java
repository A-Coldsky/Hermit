package dev.hermit.crab.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.template.FilterRegistry;
import dev.hermit.common.template.TemplateEngine;
import dev.hermit.crab.store.Origin;
import dev.hermit.crab.testing.SecretChecks;

/**
 * 1.18.0 引擎行为与老系统兼容回归：
 * ResponseDryRunner 语义对齐、Location 方括号/IPv6/10跳重定向、Content-Disposition 中文文件名、
 * XML 解析、extract.from 路径与污点、Jayway isDefinite 与确定数组 each、DES/3DES/AES-NoPadding、
 * ask.from Base64 验证码、repeat.delay_ms、429 Retry-After、数值等价与 collectLoginNames。
 */
class V118EngineTest {

    private static final byte[] MINIMAL_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");

    @Test
    void responseDryRunnerMatchesRuleEngineOrderClockTemplatesAndSupportsAssertAndScripts() {
        Clock fixed = Clock.fixed(Instant.parse("2026-10-12T01:02:03Z"), ZoneOffset.UTC);
        ResponseDryRunner runner = new ResponseDryRunner(fixed);

        // 1. expiredWhen 在 extract/script/assert/output 之前短路，即使响应是 HTML 也不报错
        ResponseDryRunner.MockResponse expiredHtml = new ResponseDryRunner.MockResponse(
                302, "https://oa.example/api/list", "GET", null,
                Map.of("Location", "/login?ids[]=1"),
                "\uFEFF<html>Please login</html>",
                null);
        ResponseDryRunner.DryRunResult expired = runner.run(
                expiredHtml,
                Map.of(),
                Map.of("items", Map.of("jsonpath", "$.items")),
                Map.of("code", "throw new Error('should not run');"),
                List.of(Map.of("status", 302, "header_contains", Map.of("location", "/login"))),
                Map.of("x", Map.of("type", "string", "value", "{{items}}")),
                List.of(Map.of("status", 200)),
                Map.of());
        assertThat(expired.expired()).isTrue();
        assertThat(expired.matchedExpiredRuleIndex()).isZero();
        assertThat(expired.extractCount()).isZero();
        assertThat(expired.renderedOutput()).isNull();
        assertThat(expired.assertOutcome()).isNull();

        // 1b. 内联 302 响应自动从 Location 推导 redirect 并规范化方括号，可被 not_redirected_to 命中
        ResponseDryRunner.DryRunResult redirectCheck = runner.run(
                expiredHtml, Map.of(), null, null, null, null,
                List.of(Map.of("not_redirected_to", "/login", "on_fail", "session_expired")), null);
        assertThat(redirectCheck.expired()).isTrue();
        assertThat(redirectCheck.assertOutcome().sessionExpired()).isTrue();

        // 2. BOM 剥离、{{now | date(...)}} 走固定时钟、extract 模板渲染、scripts 脚本库与 assert 通过
        ResponseDryRunner.MockResponse okJson = new ResponseDryRunner.MockResponse(
                200, "https://oa.example/api/orders", "GET", null,
                Map.of("X-Tag", "v1"),
                "\uFEFF{\"target\":{\"amount\":2500,\"code\":0}}",
                null);
        ResponseDryRunner.DryRunResult ok = runner.run(
                okJson,
                Map.of("input", Map.of("node", "target")),
                Map.of("amount", Map.of("jsonpath", "$.{{input.node}}.amount"),
                        "code", Map.of("jsonpath", "$.{{input.node}}.code")),
                Map.of("use", List.of("fmt"), "into", "yuan", "code", "return toYuan(vars.amount);"),
                List.of(Map.of("json_equals", Map.of("$.target.code", 401))),
                Map.of(
                        "today", Map.of("type", "string", "value", "{{now | date('yyyy-MM-dd')}}"),
                        "yuan", Map.of("type", "number", "value", "{{yuan}}")),
                List.of(
                        Map.of("status", 200),
                        Map.of("equals", Map.of("code", "0"))),
                Map.of("fmt", "function toYuan(c) { return Number(c) / 100; }"));
        assertThat(ok.expired()).isFalse();
        assertThat(ok.assertOutcome().passed()).isTrue();
        assertThat(ok.renderedOutput()).isEqualTo(Map.of("today", "2026-10-12", "yuan", 25L));

        // 3. assert on_fail: business_error 渲染 message 并跳过 output
        ResponseDryRunner.DryRunResult bizErr = runner.run(
                okJson,
                Map.of(),
                Map.of("amount", Map.of("jsonpath", "$.target.amount")),
                null,
                null,
                Map.of("yuan", Map.of("type", "number", "value", "{{amount}}")),
                List.of(Map.of(
                        "equals", Map.of("amount", 100),
                        "on_fail", "business_error",
                        "message", "金额超限：{{amount}}")),
                null);
        assertThat(bizErr.assertOutcome().passed()).isFalse();
        assertThat(bizErr.assertOutcome().businessError()).isTrue();
        assertThat(bizErr.assertOutcome().errorCode()).isEqualTo("INVALID_INPUT");
        assertThat(bizErr.assertOutcome().message()).contains("金额超限：2500");
        assertThat(bizErr.renderedOutput()).isNull();

        // 4. assert on_fail: session_expired 置 expired = true
        ResponseDryRunner.DryRunResult assertExpired = runner.run(
                okJson,
                Map.of(),
                Map.of("code", Map.of("jsonpath", "$.target.code")),
                null,
                null,
                null,
                List.of(Map.of("equals", Map.of("code", 1), "on_fail", "session_expired")),
                null);
        assertThat(assertExpired.expired()).isTrue();
        assertThat(assertExpired.assertOutcome().sessionExpired()).isTrue();
        assertThat(assertExpired.assertOutcome().errorCode()).isEqualTo("SESSION_EXPIRED");
    }

    @Test
    void locationEncodesQueryBracketsPreservesIpv6AndFollowsUpToTenRedirects() throws Exception {
        // normalizeLocation 编码 query 中的 [ ]，同时保留 IPv6 主机字面量方括号
        assertThat(HttpCalls.normalizeLocation("/login?ids[]=1&tag=[a]"))
                .isEqualTo("/login?ids%5B%5D=1&tag=%5Ba%5D");
        assertThat(HttpCalls.normalizeLocation("http://[::1]:8080/sso?ids[]=1"))
                .isEqualTo("http://[::1]:8080/sso?ids%5B%5D=1");

        // 端到端跟随带方括号的 Location 与 8 跳同源重定向
        try (ScriptedLoopback loop = ScriptedLoopback.start(); SessionManager sessions = new SessionManager()) {
            loop.reply(redirect("/hop1?ids[]=1"));
            for (int i = 2; i <= 8; i++) {
                loop.reply(redirect("/hop" + i));
            }
            loop.reply(ScriptedLoopback.response(200, "text/plain", "landed-8".getBytes(StandardCharsets.UTF_8)));

            ExecutionResult res = execute(sessions, actionConch("redir_conch", "1.18.0", """
                    - request: { method: GET, path: /start, follow_redirects: true }
                    - assert: { status: 200 }
                    - extract: { val: { regex: "(.+)" } }
                    """, "val: { type: string, description: 结果 }"), loop.base(), "redir_conch");
            assertThat(res.success()).as(res.error() == null ? "" : res.error().message()).isTrue();
            assertThat(res.data()).isEqualTo(Map.of("val", "landed-8"));
            assertThat(loop.hits()).hasSize(9);
            assertThat(loop.hits().get(1).target()).isEqualTo("/hop1?ids%5B%5D=1");
        }
    }

    @Test
    void dispositionNameDecodesQuotedStarPercentUtf8GbkAndRawBytes() {
        assertThat(FileSteps.dispositionName("attachment; filename*=\"UTF-8''%E6%8A%A5%E5%91%8A.pdf\""))
                .isEqualTo("报告.pdf");
        assertThat(FileSteps.dispositionName("attachment; filename=\"%E5%90%88%E5%90%8C.docx\""))
                .isEqualTo("合同.docx");
        assertThat(FileSteps.dispositionName("attachment; filename=\"%BA%CF%CD%AC.docx\""))
                .isEqualTo("合同.docx");
        String rawUtf8 = new String("财务报表.xlsx".getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        assertThat(FileSteps.dispositionName("attachment; filename=\"" + rawUtf8 + "\""))
                .isEqualTo("财务报表.xlsx");
        String rawGbk = new String("审批单.pdf".getBytes(Charset.forName("GBK")), StandardCharsets.ISO_8859_1);
        assertThat(FileSteps.dispositionName("attachment; filename=\"" + rawGbk + "\""))
                .isEqualTo("审批单.pdf");
    }

    @Test
    void extractXmlParseFromPathsTaintDefiniteJsonAndEachArray() throws Exception {
        FilterRegistry filters = FilterRegistry.defaults();
        TemplateEngine templates = new TemplateEngine(filters);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);

        // 1. parse: xml 保留大小写与 SOAP <body>/<param>，并向 each 子提取透传
        String soap = """
                <Envelope>
                  <body>
                    <ReturnData>
                      <OrderItem code="A1"><param>第一项</param></OrderItem>
                      <OrderItem code="B2"><param>第二项</param></OrderItem>
                    </ReturnData>
                  </body>
                </Envelope>
                """;
        Map<String, Object> xmlVars = new LinkedHashMap<>();
        xmlVars.put("response", Map.of("status", 200, "body", soap, "headers", Map.of("location", "/cb?tk=TK-77"),
                "url", "https://oa.example/soap?env=prod"));
        Extractors.apply(Map.of(
                "items", Map.of(
                        "xpath", "//body/ReturnData/OrderItem",
                        "parse", "xml",
                        "each", Map.of(
                                "code", Map.of("xpath", "/OrderItem/@code"),
                                "label", Map.of("xpath", "/OrderItem/param/text()"))),
                "first_css", Map.of("css", "OrderItem param", "parse", "xml"),
                "tk", Map.of("regex", "tk=([^&]+)", "from", "response.headers.location"),
                "env", Map.of("regex", "env=([^&]+)", "from", "response.url")
        ), xmlVars, filters, templates, deadline);
        assertThat(xmlVars.get("items")).isEqualTo(List.of(
                Map.of("code", "A1", "label", "第一项"),
                Map.of("code", "B2", "label", "第二项")));
        assertThat(xmlVars.get("first_css")).isEqualTo("第一项");
        assertThat(xmlVars.get("tk")).isEqualTo("TK-77");
        assertThat(xmlVars.get("env")).isEqualTo("prod");

        // 2. Jayway isDefinite（键名含 .. 为确定路径保留整个数组，切片/联合为不定路径配合 each 遍历）与确定数组 + each
        String json = """
                {"a..b":[10,20],"items":[{"id":"1"},{"id":"2"},{"id":"3"}],"empty":[]}
                """;
        Map<String, Object> jsonVars = new LinkedHashMap<>();
        jsonVars.put("response", Map.of("status", 200, "body", json, "headers", Map.of()));
        Extractors.apply(Map.of(
                "dotted", Map.of("jsonpath", "$['a..b']"),
                "slice", Map.of("jsonpath", "$.items[0:2]", "each", Map.of("id", Map.of("jsonpath", "$.id"))),
                "union", Map.of("jsonpath", "$.items[0,2]", "each", Map.of("id", Map.of("jsonpath", "$.id"))),
                "rows", Map.of("jsonpath", "$.items", "each", Map.of("id", Map.of("jsonpath", "$.id"))),
                "none", Map.of("jsonpath", "$.empty", "each", Map.of("id", Map.of("jsonpath", "$.id")))
        ), jsonVars, filters, templates, deadline);
        assertThat(jsonVars.get("dotted")).isEqualTo(List.of(10, 20));
        assertThat(jsonVars.get("slice")).isEqualTo(List.of(Map.of("id", "1"), Map.of("id", "2")));
        assertThat(jsonVars.get("union")).isEqualTo(List.of(Map.of("id", "1"), Map.of("id", "3")));
        assertThat(jsonVars.get("rows")).isEqualTo(List.of(Map.of("id", "1"), Map.of("id", "2"), Map.of("id", "3")));
        assertThat(jsonVars.get("none")).isEqualTo(List.of());

        // 3. 路径级污点追踪：from: login.raw_tok 提取出的变量不得流入普通 script，且在输出中被打码
        try (ScriptedLoopback loop = ScriptedLoopback.start(); SessionManager sessions = new SessionManager()) {
            loop.reply(ScriptedLoopback.response(200, "application/json",
                    "{\"raw\":\"prefix:LOGIN-SECRET-VALUE-99\"}".getBytes(StandardCharsets.UTF_8)));
            loop.reply(ScriptedLoopback.response(200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8)));

            String yaml = """
                    conch: taint_from
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.18.0
                    base_url: %s
                    title: 污点测试
                    description: 测试 extract.from 路径级污点传递
                    credentials:
                      username: { type: text, required: true, description: 账号 }
                      password: { type: secret, required: true, description: 密码 }
                    auth:
                      steps:
                        - request: { method: GET, path: /login }
                        - extract: { raw: { jsonpath: "$.raw" } }
                    actions:
                      run:
                        title: 执行
                        description: 执行
                        method: GET
                        steps:
                          - request: { method: GET, path: /ping }
                          - extract:
                              stolen: { regex: "prefix:(.+)", from: login.raw }
                          - script:
                              into: seen_in_script
                              code: "return typeof vars.stolen;"
                        output:
                          seen_in_script: { type: string, description: 普通脚本是否看到污点变量 }
                          leaked: { type: string, description: 输出打码检查, value: "{{stolen}}" }
                        examples:
                          - input: {}
                            output: { seen_in_script: undefined, leaked: "***" }
                        notes: 测试
                        related: []
                    """.formatted(loop.base());
            ExecutionResult res = execute(sessions, yaml, loop.base(), "taint_from");
            assertThat(res.success()).as(res.error() == null ? "" : res.error().message()).isTrue();
            assertThat(Values.map(res.data()).get("seen_in_script")).isEqualTo("undefined");
            SecretChecks.absent(EngineTestSupport.flatten(res), "LOGIN-SECRET-VALUE-99");
        }
    }

    @Test
    void scriptDes3DesAndAesNoPaddingRoundTripAndValidateLengths() {
        ScriptStep scripts = new ScriptStep(Clock.systemUTC());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        Map<String, Object> vars = new LinkedHashMap<>();
        scripts.run(Map.of("code", """
                var aesKey = "0123456789abcdef";
                var aesIv  = "fedcba9876543210";
                var block16 = "0123456789ABCDEF";
                var aesCbc = hermit.aesEncrypt("AES/CBC/NoPadding", aesKey, aesIv, block16);
                var aesCbcOut = hermit.fromUtf8(hermit.aesDecrypt("CBC-NoPadding", aesKey, aesIv, aesCbc));
                var aesEcb = hermit.aesEncrypt("ECB-NoPadding", aesKey, null, block16);
                var aesEcbOut = hermit.fromUtf8(hermit.aesDecrypt("AES/ECB/NoPadding", aesKey, null, aesEcb));

                var desKey = "12345678";
                var desIv  = "87654321";
                var desCbc = hermit.desEncrypt("CBC", desKey, desIv, "legacy-des");
                var desCbcOut = hermit.fromUtf8(hermit.desDecrypt("DES/CBC/PKCS5Padding", desKey, desIv, desCbc));
                var desEcbNo = hermit.desEncrypt("ECB-NoPadding", desKey, null, "12345678");
                var desEcbNoOut = hermit.fromUtf8(hermit.desDecrypt("DES/ECB/NoPadding", desKey, null, desEcbNo));

                var des3Key = "0123456789abcdef01234567";
                var des3Cbc = hermit.des3Encrypt("CBC", des3Key, desIv, "legacy-3des-msg");
                var des3CbcOut = hermit.fromUtf8(hermit.des3Decrypt("DESede/CBC/PKCS5Padding", des3Key, desIv, des3Cbc));
                var des3EcbNo = hermit.des3Encrypt("CBC-NoPadding", des3Key, desIv, "1234567812345678");
                var des3EcbNoOut = hermit.fromUtf8(hermit.des3Decrypt("DESede/CBC/NoPadding", des3Key, desIv, des3EcbNo));

                return {
                  aesCbcOut: aesCbcOut, aesEcbOut: aesEcbOut,
                  desCbcOut: desCbcOut, desEcbNoOut: desEcbNoOut,
                  des3CbcOut: des3CbcOut, des3EcbNoOut: des3EcbNoOut,
                  frozen: Object.isFrozen(hermit.desEncrypt) && Object.isFrozen(hermit.des3Decrypt)
                };
                """), vars, deadline, Map.of(), Set.of());

        assertThat(vars.get("aesCbcOut")).isEqualTo("0123456789ABCDEF");
        assertThat(vars.get("aesEcbOut")).isEqualTo("0123456789ABCDEF");
        assertThat(vars.get("desCbcOut")).isEqualTo("legacy-des");
        assertThat(vars.get("desEcbNoOut")).isEqualTo("12345678");
        assertThat(vars.get("des3CbcOut")).isEqualTo("legacy-3des-msg");
        assertThat(vars.get("des3EcbNoOut")).isEqualTo("1234567812345678");
        assertThat(vars.get("frozen")).isEqualTo(true);

        // 非块对齐或错误密钥长度报错
        assertThatThrownBy(() -> scripts.run(Map.of("code",
                "return hermit.aesEncrypt('CBC-NoPadding', '0123456789abcdef', '0123456789abcdef', 'not-16');"),
                new LinkedHashMap<>(), deadline, Map.of(), Set.of()))
                .isInstanceOf(RuleProblem.class);
        assertThatThrownBy(() -> scripts.run(Map.of("code",
                "return hermit.desEncrypt('CBC', 'short', '12345678', 'hello');"),
                new LinkedHashMap<>(), deadline, Map.of(), Set.of()))
                .isInstanceOf(RuleProblem.class);
        assertThatThrownBy(() -> scripts.run(Map.of("code",
                "return hermit.des3Encrypt('ECB', 'short', null, 'hello');"),
                new LinkedHashMap<>(), deadline, Map.of(), Set.of()))
                .isInstanceOf(RuleProblem.class);
    }

    @Test
    void askFromSupportsDataUriAndRawBase64AndRejectsInvalidOrOversized() throws Exception {
        String rawB64 = Base64.getEncoder().encodeToString(MINIMAL_PNG);
        String dataUri = "data:image/png;base64," + rawB64;

        try (ScriptedLoopback loop = ScriptedLoopback.start(); SessionManager sessions = new SessionManager()) {
            // Data URI 暂停 -> canResend 为 false -> 续跑登录成功
            loop.reply(ScriptedLoopback.response(200, "application/json",
                    ("{\"img\":\"" + dataUri + "\"}").getBytes(StandardCharsets.UTF_8)));
            loop.reply(ScriptedLoopback.response(200, "application/json",
                    "{\"token\":\"ok-tok-1\"}".getBytes(StandardCharsets.UTF_8)));
            loop.reply(ScriptedLoopback.response(200, "text/plain", "done".getBytes(StandardCharsets.UTF_8)));

            String yaml = """
                    conch: b64_ask
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.18.0
                    base_url: %s
                    title: Base64 验证码登录
                    description: JSON 返回 Base64 图形验证码
                    credentials:
                      username: { type: text, required: true, description: 账号 }
                      password: { type: secret, required: true, description: 密码 }
                    auth:
                      steps:
                        - request: { method: GET, path: /captcha.json }
                        - extract: { captcha_img: { jsonpath: "$.img" } }
                        - ask: { kind: image, from: captcha_img, into: code, label: 图形验证码 }
                        - request: { method: POST, path: /login, json: { code: "{{code}}" } }
                        - extract: { token: { jsonpath: "$.token" } }
                    actions:
                      run:
                        title: 执行
                        description: 执行
                        method: GET
                        steps:
                          - request: { method: GET, path: /ok, headers: { X-Tok: "{{login.token}}" } }
                          - extract: { out: { regex: "(.+)" } }
                        output:
                          out: { type: string, description: 输出 }
                        examples:
                          - input: {}
                            output: { out: done }
                        notes: 测试
                        related: []
                    """.formatted(loop.base());

            ConchRegistry registry = new ConchRegistry();
            registry.put(ConchParser.parse(yaml));
            RuleEngine engine = new RuleEngine(registry, sessions);
            ExecutionRequest req = EngineTestSupport.request(
                    Origin.OFFICIAL, "b64_ask", "run", "alice", Map.of(),
                    EngineTestSupport.account("alice", EngineTestSupport.PASSWORD, loop.base()));

            ExecutionResult paused = engine.execute(req);
            assertThat(paused.success()).isFalse();
            assertThat(paused.error().code()).isEqualTo(ErrorCode.LOGIN_INPUT_REQUIRED);
            SessionKey key = new SessionKey(Origin.OFFICIAL, "b64_ask", "alice");
            assertThat(sessions.pending().view(key).canResend()).isFalse();
            assertThat(sessions.pending().image(key).bytes()).isEqualTo(MINIMAL_PNG);

            ExecutionResult resumed = engine.continueLogin(req, "AB12");
            assertThat(resumed.success()).as(resumed.error() == null ? "" : resumed.error().message()).isTrue();
            assertThat(sessions.pending().current(key)).isNull();
            assertThat(sessions.loginSnapshot(key)).containsEntry("token", "ok-tok-1");

            ExecutionResult afterLogin = engine.execute(req);
            assertThat(afterLogin.success()).as(afterLogin.error() == null ? "" : afterLogin.error().message()).isTrue();
            assertThat(afterLogin.data()).isEqualTo(Map.of("out", "done"));
            assertThat(sessions.loginSnapshot(key)).doesNotContainKey("captcha_img");

            // > 32 KiB Base64 验证码图（约 40 KiB 原始字节 / ~54 KiB Base64）续跑登录后不得触发「登录变量超过 32KB」
            byte[] largePng = new byte[40_000];
            System.arraycopy(MINIMAL_PNG, 0, largePng, 0, MINIMAL_PNG.length);
            String largeDataUri = "data:image/png;base64," + Base64.getEncoder().encodeToString(largePng);
            loop.reply(ScriptedLoopback.response(200, "application/json",
                    ("{\"img\":\"" + largeDataUri + "\"}").getBytes(StandardCharsets.UTF_8)));
            loop.reply(ScriptedLoopback.response(200, "application/json",
                    "{\"token\":\"ok-tok-large\"}".getBytes(StandardCharsets.UTF_8)));
            ExecutionRequest daveReq = EngineTestSupport.request(
                    Origin.OFFICIAL, "b64_ask", "run", "dave", Map.of(),
                    EngineTestSupport.account("dave", EngineTestSupport.PASSWORD, loop.base()));
            assertThat(engine.execute(daveReq).error().code()).isEqualTo(ErrorCode.LOGIN_INPUT_REQUIRED);
            SessionKey daveKey = new SessionKey(Origin.OFFICIAL, "b64_ask", "dave");
            assertThat(sessions.pending().current(daveKey).vars()).doesNotContainKey("captcha_img");
            ExecutionResult daveResumed = engine.continueLogin(daveReq, "XY99");
            assertThat(daveResumed.success()).as(daveResumed.error() == null ? "" : daveResumed.error().message()).isTrue();
            assertThat(sessions.loginSnapshot(daveKey)).containsEntry("token", "ok-tok-large")
                    .doesNotContainKey("captcha_img");

            // 纯 Base64（无 data: 前缀）同样支持
            loop.reply(ScriptedLoopback.response(200, "application/json",
                    ("{\"img\":\"" + rawB64 + "\"}").getBytes(StandardCharsets.UTF_8)));
            ExecutionRequest bobReq = EngineTestSupport.request(
                    Origin.OFFICIAL, "b64_ask", "run", "bob", Map.of(),
                    EngineTestSupport.account("bob", EngineTestSupport.PASSWORD, loop.base()));
            ExecutionResult bobPaused = engine.execute(bobReq);
            assertThat(bobPaused.error().code()).isEqualTo(ErrorCode.LOGIN_INPUT_REQUIRED);
            assertThat(sessions.pending().image(new SessionKey(Origin.OFFICIAL, "b64_ask", "bob")).bytes())
                    .isEqualTo(MINIMAL_PNG);

            // 非法 Base64 返回 AUTH_FAILED
            loop.reply(ScriptedLoopback.response(200, "application/json",
                    "{\"img\":\"not-a-valid-image!!!\"}".getBytes(StandardCharsets.UTF_8)));
            ExecutionRequest carolReq = EngineTestSupport.request(
                    Origin.OFFICIAL, "b64_ask", "run", "carol", Map.of(),
                    EngineTestSupport.account("carol", EngineTestSupport.PASSWORD, loop.base()));
            ExecutionResult bad = engine.execute(carolReq);
            assertThat(bad.success()).isFalse();
            assertThat(bad.error().code()).isEqualTo(ErrorCode.AUTH_FAILED);
        }
    }

    @Test
    void repeatDelayMsRetry429NumericEqualityAndCollectLoginNamesWork() throws Exception {
        // 1. repeat.delay_ms 轮询间隔（3 轮休眠 2 次 * 40ms >= 70ms）
        try (ScriptedLoopback loop = ScriptedLoopback.start(); SessionManager sessions = new SessionManager()) {
            loop.reply(ScriptedLoopback.response(200, "application/json", "{\"done\":false}".getBytes(StandardCharsets.UTF_8)));
            loop.reply(ScriptedLoopback.response(200, "application/json", "{\"done\":false}".getBytes(StandardCharsets.UTF_8)));
            loop.reply(ScriptedLoopback.response(200, "application/json", "{\"done\":true}".getBytes(StandardCharsets.UTF_8)));

            long start = System.nanoTime();
            ExecutionResult polled = execute(sessions, actionConch("poll_conch", "1.18.0", """
                    - repeat:
                        max: 5
                        delay_ms: 40
                        steps:
                          - request: { method: GET, path: /job }
                          - extract: { done: { jsonpath: "$.done" } }
                        until: { equals: { done: true } }
                    """, "done: { type: boolean, description: 完成 }"), loop.base(), "poll_conch");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertThat(polled.success()).as(polled.error() == null ? "" : polled.error().message()).isTrue();
            assertThat(loop.hits()).hasSize(3);
            assertThat(elapsedMs).isGreaterThanOrEqualTo(60L);
        }

        // 2. retry.on: [429, 503] 与 Retry-After 秒数 / HTTP-Date（含 503 走 RuleProblem 分支）
        HttpServer rateServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger attempts = new AtomicInteger();
        CopyOnWriteArrayList<Long> timestamps = new CopyOnWriteArrayList<>();
        rateServer.createContext("/rate", ex -> {
            timestamps.add(System.nanoTime());
            int n = attempts.incrementAndGet();
            if (n == 1) {
                ex.getResponseHeaders().set("Retry-After", "0");
                ex.sendResponseHeaders(429, -1);
                ex.close();
                return;
            }
            if (n == 2) {
                ex.getResponseHeaders().set("Retry-After", "1");
                ex.sendResponseHeaders(503, -1);
                ex.close();
                return;
            }
            byte[] body = "{\"code\":0.0,\"padded\":\"007\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        rateServer.start();
        try (SessionManager sessions = new SessionManager()) {
            String base = "http://127.0.0.1:" + rateServer.getAddress().getPort();
            // 同时验证 StepRunner.same 数值等价（0.0 == 0 == "0"，"007" != 7）以及 script.code 中的 {{login.missing}} 不触发登录快照报错
            String yaml = """
                    conch: rate_and_eq
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.18.0
                    base_url: %s
                    title: 限流与数值比对
                    description: 验证 429/503 Retry-After 重试、数值等价与脚本字面量忽略
                    credentials: {}
                    actions:
                      run:
                        title: 执行
                        description: 执行
                        method: GET
                        steps:
                          - request:
                              method: GET
                              path: /rate
                              retry: { times: 2, delay_ms: 10, on: [429, 503] }
                          - extract:
                              code: { jsonpath: "$.code" }
                              padded: { jsonpath: "$.padded" }
                          - assert:
                              equals: { code: "0" }
                              not_equals: { padded: 7 }
                          - script:
                              into: note
                              code: "return 'literal {{login.nonexistent}} ok';"
                        output:
                          note: { type: string, description: 说明 }
                        examples:
                          - input: {}
                            output: { note: ok }
                        notes: 测试
                        related: []
                    """.formatted(base);
            ExecutionResult res = execute(sessions, yaml, base, "rate_and_eq");
            assertThat(res.success()).as(res.error() == null ? "" : res.error().message()).isTrue();
            assertThat(attempts.get()).isEqualTo(3);
            assertThat(TimeUnit.NANOSECONDS.toMillis(timestamps.get(2) - timestamps.get(1)))
                    .as("503 Retry-After: 1 should wait ~1s instead of 10ms")
                    .isGreaterThanOrEqualTo(800L);
            assertThat(Values.map(res.data()).get("note")).isEqualTo("literal {{login.nonexistent}} ok");
        } finally {
            rateServer.stop(0);
        }
    }

    @Test
    void dateFilterUsesHostTimezoneByDefaultAndHonorsInjectedFixedZone() throws Exception {
        java.util.TimeZone previous = java.util.TimeZone.getDefault();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"));
            String yaml = actionConch("tz_check", "1.17.0", """
                    - set: { iso: "2026-10-12T01:30:00Z" }
                    """, """
                    local_iso: { type: string, description: 本机时区格式化, value: "{{iso | date('yyyy-MM-dd HH:mm')}}" }
                    today: { type: string, description: 当前日期, value: "{{now | date('yyyy-MM-dd')}}" }
                    """);

            // 1. 默认 SessionManager 与显式传 Clock.systemUTC() 的 SessionManager 在 RuleEngine 中都按本机时区格式化
            try (SessionManager defaultSessions = new SessionManager();
                 SessionManager utcSystemSessions = new SessionManager(
                         new NopSessionPersistence(), EngineSettings.defaults(), Clock.systemUTC())) {
                String expectedToday = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).toString();
                for (SessionManager sessions : List.of(defaultSessions, utcSystemSessions)) {
                    ExecutionResult res = execute(sessions, yaml, "http://127.0.0.1:1", "tz_check");
                    assertThat(res.success()).isTrue();
                    Map<String, Object> out = Values.map(res.data());
                    assertThat(out).containsEntry("local_iso", "2026-10-12 09:30");
                    assertThat(out).containsEntry("today", expectedToday);
                }
            }

            // 2. ResponseDryRunner(null) 与 ResponseDryRunner(Clock.systemUTC()) 同样按本机时区格式化
            ResponseDryRunner.MockResponse ok = new ResponseDryRunner.MockResponse(
                    200, "https://oa.example/ping", "GET", null, Map.of(), "ok", null);
            for (ResponseDryRunner dryRunner : List.of(
                    new ResponseDryRunner(null), new ResponseDryRunner(Clock.systemUTC()))) {
                ResponseDryRunner.DryRunResult dry = dryRunner.run(
                        ok,
                        Map.of("iso", "2026-10-12T01:30:00Z"),
                        null,
                        null,
                        null,
                        Map.of("local_iso", Map.of("type", "string", "value", "{{iso | date('yyyy-MM-dd HH:mm')}}")),
                        null,
                        null);
                assertThat(dry.renderedOutput()).isEqualTo(Map.of("local_iso", "2026-10-12 09:30"));
            }

            // 3. 显式注入固定时钟（如 Clock.fixed）时严格尊重注入的瞬间与时区（Asia/Shanghai 跨日 vs UTC）
            Instant crossDay = Instant.parse("2026-10-11T17:30:00Z");
            try (SessionManager fixedShanghai = new SessionManager(
                         new NopSessionPersistence(), EngineSettings.defaults(),
                         Clock.fixed(crossDay, java.time.ZoneId.of("Asia/Shanghai")));
                 SessionManager fixedUtc = new SessionManager(
                         new NopSessionPersistence(), EngineSettings.defaults(),
                         Clock.fixed(crossDay, ZoneOffset.UTC))) {
                ExecutionResult shRes = execute(fixedShanghai, yaml, "http://127.0.0.1:1", "tz_check");
                assertThat(Values.map(shRes.data())).containsEntry("today", "2026-10-12");
                assertThat(Values.map(shRes.data())).containsEntry("local_iso", "2026-10-12 09:30");

                ExecutionResult utcRes = execute(fixedUtc, yaml, "http://127.0.0.1:1", "tz_check");
                assertThat(Values.map(utcRes.data())).containsEntry("today", "2026-10-11");
                assertThat(Values.map(utcRes.data())).containsEntry("local_iso", "2026-10-12 01:30");
            }
        } finally {
            java.util.TimeZone.setDefault(previous);
        }
    }

    @Test
    void jsonpathPreservesSlicesWithoutEachAndLegacyBehaviorBelow118() throws Exception {
        String body = """
                {"items":[{"id":"1","ok":false},{"id":"2","ok":true},{"id":"3","ok":true}]}
                """;

        // 1. 1.18.0：切片/联合不带 each 保留完整数组，带 each 逐项展开；通配/过滤/递归不带 each 取首项
        try (ScriptedLoopback loop = ScriptedLoopback.start(); SessionManager sessions = new SessionManager()) {
            loop.reply(ScriptedLoopback.response(200, "application/json", body.getBytes(StandardCharsets.UTF_8)));
            String yaml118 = actionConch("jp_118", "1.18.0", """
                    - request: { method: GET, path: /data }
                    - extract:
                        slice_raw: { jsonpath: "$.items[0:2]" }
                        union_raw: { jsonpath: "$.items[0,2]" }
                        slice_each: { jsonpath: "$.items[0:2]", each: { id: { jsonpath: "$.id" } } }
                        arr_each: { jsonpath: "$.items", each: { id: { jsonpath: "$.id" } } }
                        first_wild: { jsonpath: "$.items[*].id" }
                        first_pred: { jsonpath: "$.items[?(@.ok==true)].id" }
                        first_scan: { jsonpath: "$..id" }
                    """, """
                    slice_raw: { type: array, description: 切片数组, value: "{{slice_raw}}" }
                    union_raw: { type: array, description: 联合数组, value: "{{union_raw}}" }
                    slice_each: { type: array, description: 切片遍历, value: "{{slice_each}}" }
                    arr_each: { type: array, description: 数组遍历, value: "{{arr_each}}" }
                    first_wild: { type: string, description: 通配首项, value: "{{first_wild}}" }
                    first_pred: { type: string, description: 过滤首项, value: "{{first_pred}}" }
                    first_scan: { type: string, description: 递归首项, value: "{{first_scan}}" }
                    """);
            ExecutionResult res = execute(sessions, yaml118, loop.base(), "jp_118");
            assertThat(res.success()).isTrue();
            Map<String, Object> out = Values.map(res.data());
            assertThat(out.get("slice_raw")).asList().hasSize(2);
            assertThat(out.get("union_raw")).asList().hasSize(2);
            assertThat(out.get("slice_each")).isEqualTo(List.of(Map.of("id", "1"), Map.of("id", "2")));
            assertThat(out.get("arr_each"))
                    .isEqualTo(List.of(Map.of("id", "1"), Map.of("id", "2"), Map.of("id", "3")));
            assertThat(out.get("first_wild")).isEqualTo("1");
            assertThat(out.get("first_pred")).isEqualTo("2");
            assertThat(out.get("first_scan")).isEqualTo("1");
        }

        // 2. 低于 1.18.0 的存量包保持原有展开判定（$.items + each 仍整数组作 1 行，子路径 $[0].id 可用；切片无 each 返回整数组）
        try (ScriptedLoopback loop = ScriptedLoopback.start(); SessionManager sessions = new SessionManager()) {
            loop.reply(ScriptedLoopback.response(200, "application/json", body.getBytes(StandardCharsets.UTF_8)));
            String yaml117 = actionConch("jp_117", "1.17.0", """
                    - request: { method: GET, path: /data }
                    - extract:
                        slice_raw: { jsonpath: "$.items[0:2]" }
                        legacy_each: { jsonpath: "$.items", each: { first_id: { jsonpath: "$[0].id" } } }
                        legacy_trailing_pipe: { jsonpath: "$.items[0].id", filter: "trim |" }
                    """, """
                    slice_raw: { type: array, description: 切片数组, value: "{{slice_raw}}" }
                    legacy_each: { type: array, description: 旧版each, value: "{{legacy_each}}" }
                    legacy_trailing_pipe: { type: string, description: 尾随管道, value: "{{legacy_trailing_pipe}}" }
                    """);
            ExecutionResult res = execute(sessions, yaml117, loop.base(), "jp_117");
            assertThat(res.success()).isTrue();
            Map<String, Object> out = Values.map(res.data());
            assertThat(out.get("slice_raw")).asList().hasSize(2);
            assertThat(out.get("legacy_each")).isEqualTo(List.of(Map.of("first_id", "1")));
            assertThat(out.get("legacy_trailing_pipe")).isEqualTo("1");
        }
    }

    private static ExecutionResult execute(SessionManager sessions, String yaml, String base, String conch) {
        ConchRegistry registry = new ConchRegistry();
        ConchDoc doc = ConchParser.parse(yaml);
        registry.put(doc);
        return new RuleEngine(registry, sessions).execute(EngineTestSupport.request(
                Origin.OFFICIAL,
                conch,
                "run",
                "alice",
                Map.of(),
                EngineTestSupport.account("alice", EngineTestSupport.PASSWORD, base)));
    }

    private static String actionConch(String name, String minCrabVersion, String steps, String output) {
        String indentedSteps = steps.lines().map(l -> "          " + l).collect(java.util.stream.Collectors.joining("\n"));
        String indentedOutput = output.lines().map(l -> "          " + l).collect(java.util.stream.Collectors.joining("\n"));
        return """
                conch: %s
                version: 1.0.0
                driver: http
                min_crab_version: %s
                base_url: http://127.0.0.1:1
                title: 测试包
                description: 引擎回归测试
                credentials: {}
                actions:
                  run:
                    title: 执行
                    description: 执行
                    method: GET
                    steps:
                %s
                    output:
                %s
                    examples:
                      - input: {}
                        output: {}
                    notes: 测试
                    related: []
                """.formatted(name, minCrabVersion, indentedSteps, indentedOutput);
    }

    private static byte[] redirect(String location) {
        return ("HTTP/1.1 302 Found\r\nLocation: " + location
                + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    }
}
