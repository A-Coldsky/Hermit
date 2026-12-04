package dev.hermit.common.validate;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.version.SemVer;

/**
 * 1.18.0 规则校验回归：版本门槛、过滤器与参数个数、隐式 output 校验、auth.steps login.*、
 * extract.from / ask.from / repeat.delay_ms / retry.on 429 / 正则字面量扫描 / 裸变量告警。
 */
class V118ValidationTest {

    private static final ConchValidator.Context V118 = ConchValidator.Context.of(SemVer.parse("1.18.0"));

    private static String conch(
            String minCrabVersion,
            String extraTop,
            String authBlock,
            String inputBlock,
            String stepsBlock,
            String outputBlock
    ) {
        return """
                conch: v118_demo
                version: 1.0.0
                driver: http
                min_crab_version: %s
                base_url: https://oa.corp.example
                title: 1.18 规则校验示例
                description: 验证 1.18.0 各项规则校验与兼容边界。
                credentials:
                  username: { type: text, label: 账号, required: true, description: 账号 }
                  password: { type: secret, label: 密码, required: true, description: 密码 }
                %s
                %s
                actions:
                  run:
                    title: 执行
                    description: 执行一次测试流程。
                    method: GET
                %s
                    steps:
                %s
                    output:
                %s
                    examples:
                      - input: {}
                        output: { ok: ok }
                    notes: 仅测试用
                    related: []
                """.formatted(minCrabVersion, extraTop, authBlock, inputBlock, stepsBlock, outputBlock);
    }

    private static String simple(String minCrabVersion, String stepsBlock) {
        return conch(
                minCrabVersion,
                "",
                "",
                "",
                stepsBlock,
                "      ok: { type: string, description: 结果, value: ok }");
    }

    @Test
    void allSevenV118FeaturesRequireMinCrabVersion118() {
        List<String> gatedCases = List.of(
                // 1. extract.parse: xml
                simple("1.17.0", """
                              - request: { method: GET, path: /soap }
                              - extract:
                                  body_val: { xpath: "//ReturnData/text()", parse: xml }
                        """),
                // 2. extract.from dot/bracket path
                simple("1.17.0", """
                              - request: { method: GET, path: /redirect }
                              - extract:
                                  ticket: { regex: "ticket=([^&]+)", from: response.headers.location }
                        """),
                // 3. ask.from
                conch("1.17.0", "", """
                        auth:
                          steps:
                            - request: { method: GET, path: /captcha }
                            - extract:
                                captcha_img: { jsonpath: "$.image" }
                            - ask: { kind: image, from: captcha_img, into: code, label: 图形验证码 }
                            - request: { method: POST, path: /login, json: { code: "{{code}}" } }
                        """, "", """
                              - request: { method: GET, path: /me }
                        """, "      ok: { type: string, description: 结果, value: ok }"),
                // 4. repeat.delay_ms
                simple("1.17.0", """
                              - repeat:
                                  max: 5
                                  delay_ms: 500
                                  steps:
                                    - request: { method: GET, path: /poll }
                                    - extract: { done: { jsonpath: "$.done", optional: true } }
                                  until: { present: done }
                        """),
                // 5. retry.on 429
                simple("1.17.0", """
                              - request:
                                  method: GET
                                  path: /rate
                                  retry: { times: 2, delay_ms: 200, on: [429, 503] }
                        """),
                // 6. 过滤器布尔字面量（模板 + extract.filter）
                simple("1.17.0", """
                              - set: { raw: "" }
                              - set: { flag: "{{raw | default(false)}}" }
                        """),
                simple("1.17.0", """
                              - request: { method: GET, path: /item }
                              - extract:
                                  flag: { jsonpath: "$.flag", optional: true, filter: "default(true)" }
                        """),
                // 7. hermit DES / 3DES / AES NoPadding
                simple("1.17.0", """
                              - script:
                                  into: enc
                                  code: "return hermit.hex(hermit.desEncrypt('CBC', '12345678', '87654321', 'hi'));"
                        """),
                simple("1.17.0", """
                              - script:
                                  into: enc
                                  code: "return hermit.hex(hermit.des3Decrypt('ECB', '123456789012345678901234', null, hermit.utf8('12345678')));"
                        """),
                simple("1.17.0", """
                              - script:
                                  into: enc
                                  code: "return hermit.hex(hermit.aesEncrypt('AES/CBC/NoPadding', '0123456789abcdef', '0123456789abcdef', '0123456789abcdef'));"
                        """),
                conch("1.17.0", """
                        scripts:
                          cipher: |
                            function enc(x) {
                              return hermit.hex(hermit.aesDecrypt("ECB-NoPadding", "0123456789abcdef", null, hermit.utf8(x)));
                            }
                        """, "", "", """
                              - script: { use: [cipher], into: enc, code: "return enc('0123456789abcdef');" }
                        """, "      ok: { type: string, description: 结果, value: ok }")
        );

        for (String yaml : gatedCases) {
            ValidationResult on117 = ConchValidator.validate(ConchParser.parse(yaml), V118);
            assertThat(on117.errors())
                    .as("1.17.0 should reject:\n" + yaml)
                    .anyMatch(i -> ValidationCodes.MIN_CRAB_VERSION.equals(i.code())
                            && i.message().contains("1.18.0"));

            String on118Yaml = yaml.replace("min_crab_version: 1.17.0", "min_crab_version: 1.18.0");
            ValidationResult on118 = ConchValidator.validate(ConchParser.parse(on118Yaml), V118);
            assertThat(on118.errors())
                    .as("1.18.0 should accept:\n" + on118Yaml)
                    .isEmpty();
        }
    }

    @Test
    void extractParseAndFromAndAskFromAndDelayBoundsAreValidated() {
        // parse 非法值报错，parse: xml 用在 jsonpath 上给警告
        ValidationResult badParse = ConchValidator.validate(ConchParser.parse(simple("1.18.0", """
                      - request: { method: GET, path: /a }
                      - extract: { x: { xpath: "//a", parse: yaml } }
                """)), V118);
        assertThat(badParse.errors()).anyMatch(i -> i.path().endsWith(".parse"));

        ValidationResult warnParse = ConchValidator.validate(ConchParser.parse(simple("1.18.0", """
                      - request: { method: GET, path: /a }
                      - extract: { x: { jsonpath: "$.a", parse: xml } }
                """)), V118);
        assertThat(warnParse.errors()).isEmpty();
        assertThat(warnParse.warnings()).anyMatch(i -> i.path().endsWith(".parse") && i.message().contains("xpath"));

        // 普通单段 from: response 在 1.17.0 不触发 1.18.0 门槛
        ValidationResult plainFrom117 = ConchValidator.validate(ConchParser.parse(simple("1.17.0", """
                      - request: { method: GET, path: /a }
                      - extract: { status_val: { jsonpath: "$.status", from: response } }
                """)), V118);
        assertThat(plainFrom117.errors()).isEmpty();

        // ask.from 用于 kind: code / 含 {{ }} / 指向未声明变量均报错；无 from 且前一步非 request 仍保持原文案
        ValidationResult askBadKind = ConchValidator.validate(ConchParser.parse(conch("1.18.0", "", """
                auth:
                  steps:
                    - set: { img: "abc" }
                    - ask: { kind: code, from: img, into: c }
                """, "", "      - request: { method: GET, path: /ok }",
                "      ok: { type: string, description: 结果, value: ok }")), V118);
        assertThat(askBadKind.errors()).anyMatch(i -> i.path().endsWith(".ask.from"));

        ValidationResult askTemplateFrom = ConchValidator.validate(ConchParser.parse(conch("1.18.0", "", """
                auth:
                  steps:
                    - set: { img: "abc" }
                    - ask: { kind: image, from: "{{img}}", into: c }
                """, "", "      - request: { method: GET, path: /ok }",
                "      ok: { type: string, description: 结果, value: ok }")), V118);
        assertThat(askTemplateFrom.errors()).anyMatch(i -> i.message().contains("不要写 {{ }}"));

        ValidationResult askUndeclared = ConchValidator.validate(ConchParser.parse(conch("1.18.0", "", """
                auth:
                  steps:
                    - ask: { kind: image, from: missing_img, into: c }
                """, "", "      - request: { method: GET, path: /ok }",
                "      ok: { type: string, description: 结果, value: ok }")), V118);
        assertThat(askUndeclared.errors()).anyMatch(i -> ValidationCodes.UNDECLARED_VARIABLE.equals(i.code()));

        ValidationResult askNoFromAfterSet = ConchValidator.validate(ConchParser.parse(conch("1.18.0", "", """
                auth:
                  steps:
                    - set: { img: "abc" }
                    - ask: { kind: image, into: c }
                """, "", "      - request: { method: GET, path: /ok }",
                "      ok: { type: string, description: 结果, value: ok }")), V118);
        assertThat(askNoFromAfterSet.errors())
                .anyMatch(i -> "kind 为 image 且未写 from 时，前一步必须是 request（若图片来自变量，请写 from: <变量名>）".equals(i.message()));

        // repeat.delay_ms 范围 0..60000
        ValidationResult delayTooBig = ConchValidator.validate(ConchParser.parse(simple("1.18.0", """
                      - repeat:
                          max: 2
                          delay_ms: 60001
                          steps:
                            - request: { method: GET, path: /poll }
                """)), V118);
        assertThat(delayTooBig.errors()).anyMatch(i -> i.path().endsWith(".delay_ms"));

        ValidationResult delayNeg = ConchValidator.validate(ConchParser.parse(simple("1.18.0", """
                      - repeat:
                          max: 2
                          delay_ms: -1
                          steps:
                            - request: { method: GET, path: /poll }
                """)), V118);
        assertThat(delayNeg.errors()).anyMatch(i -> i.path().endsWith(".delay_ms"));
    }

    @Test
    void unknownFilterAndWrongArityAreErrorsAt118AndWarningsBelow118() {
        String badTpl = simple("1.18.0", """
                      - set: { a: "hi" }
                      - set: { b: "{{a | upper}}", c: "{{a | md5('extra')}}", d: "{{a | default}}" }
                """);
        ValidationResult res118 = ConchValidator.validate(ConchParser.parse(badTpl), V118);
        assertThat(res118.errors()).hasSize(3);
        assertThat(res118.errors()).allMatch(i -> ValidationCodes.TEMPLATE_SYNTAX.equals(i.code()));

        String badExtractFilter = simple("1.18.0", """
                      - request: { method: GET, path: /x }
                      - extract:
                          val: { jsonpath: "$.v", filter: "nope | date" }
                """);
        ValidationResult ef118 = ConchValidator.validate(ConchParser.parse(badExtractFilter), V118);
        assertThat(ef118.errors()).hasSize(2);

        // < 1.18.0 保持警告不阻断存量已发布包
        ValidationResult ef117 = ConchValidator.validate(
                ConchParser.parse(badExtractFilter.replace("min_crab_version: 1.18.0", "min_crab_version: 1.17.0")), V118);
        assertThat(ef117.errors()).isEmpty();
        assertThat(ef117.warnings()).hasSize(2);
    }

    @Test
    void extractFilterAndFromTrackVariablesAndAuthenticatorExports() {
        String undeclaredInFilter = simple("1.18.0", """
                      - request: { method: GET, path: /x }
                      - extract:
                          val: { jsonpath: "$.v", filter: "default(missing_fallback)" }
                """);
        ValidationResult res = ConchValidator.validate(ConchParser.parse(undeclaredInFilter), V118);
        assertThat(res.errors())
                .anyMatch(i -> ValidationCodes.UNDECLARED_VARIABLE.equals(i.code())
                        && i.message().contains("missing_fallback"));

        // auth.use 包里在 extract.filter 与 extract.from 引用的 auth.* 导出能被 AuthenticatorChecks 扫到
        String authUseYaml = """
                conch: app_using_auth
                version: 1.0.0
                driver: http
                min_crab_version: 1.18.0
                base_url: https://oa.corp.example
                title: 业务包
                description: 验证授权器导出扫描
                credentials: {}
                auth:
                  use: corp_sso
                actions:
                  read:
                    title: 读取
                    description: 读取
                    method: GET
                    steps:
                      - request: { method: GET, path: /a }
                      - extract:
                          fallback_tok: { jsonpath: "$.t", optional: true, filter: "default(auth.export_a)" }
                          from_export: { regex: 'id=(\\d+)', from: auth.export_b }
                    output:
                      a: { type: string, description: A, value: "{{fallback_tok}}" }
                      b: { type: string, description: B, value: "{{from_export}}" }
                    examples:
                      - input: {}
                        output: { a: x, b: "1" }
                    notes: 测试
                    related: []
                """;
        ConchDoc doc = ConchParser.parse(authUseYaml);
        assertThat(ConchValidator.validate(doc, V118).errors()).isEmpty();
        Set<String> exports = AuthenticatorChecks.referencedExports(doc);
        assertThat(exports).contains("export_a", "export_b");
    }

    @Test
    void inputDefaultTemplateWarnsAndOutputChecksImplicitFieldsAt118() {
        // input.default 误写 {{...}} 给出警告；output.description 里的 {{...}} 不当模板报错
        String yaml = conch("1.18.0", "", "", """
                    input:
                      day: { type: string, default: "{{now | date('yyyy-MM-dd')}}", description: 日期 }
                """, """
                      - set: { real_val: "ok" }
                """, """
                      real_val: { type: string, description: "格式如 {{example_placeholder}}" }
                """);
        ValidationResult res = ConchValidator.validate(ConchParser.parse(yaml), V118);
        assertThat(res.errors()).isEmpty();
        assertThat(res.warnings())
                .anyMatch(i -> i.path().equals("actions.run.input.day.default")
                        && i.message().contains("不会渲染模板"));

        // 1.18.0 隐式 output（省略 value）指向未声明变量 -> 报错
        String missingImplicit = conch("1.18.0", "", "", "", """
                      - set: { actual: "ok" }
                """, """
                      typo_name: { type: string, description: 拼错了的变量名 }
                """);
        ValidationResult badImplicit = ConchValidator.validate(ConchParser.parse(missingImplicit), V118);
        assertThat(badImplicit.errors())
                .anyMatch(i -> ValidationCodes.UNDECLARED_VARIABLE.equals(i.code())
                        && i.path().equals("actions.run.output.typo_name"));

        // 有无 into 的 script 时放行隐式 output
        String openScriptImplicit = conch("1.18.0", "", "", "", """
                      - script: { code: "return { typo_name: 'from-script' };" }
                """, """
                      typo_name: { type: string, description: 脚本产出的字段 }
                """);
        assertThat(ConchValidator.validate(ConchParser.parse(openScriptImplicit), V118).errors()).isEmpty();

        // < 1.18.0 不强拦隐式 output
        ValidationResult legacyImplicit = ConchValidator.validate(
                ConchParser.parse(missingImplicit.replace("min_crab_version: 1.18.0", "min_crab_version: 1.17.0")), V118);
        assertThat(legacyImplicit.errors()).isEmpty();
    }

    @Test
    void authStepsRejectMidLoginVarsButAllowAuthCookies() {
        String midLogin = conch("1.18.0", "", """
                auth:
                  cookies:
                    xsrf: XSRF-TOKEN
                  steps:
                    - request: { method: GET, path: /login }
                    - extract: { csrf_tok: { jsonpath: "$.csrf" } }
                    - request: { method: POST, path: /login, headers: { X-Mid: "{{login.csrf_tok}}", X-Cookie: "{{login.xsrf}}" } }
                """, "", """
                      - request: { method: GET, path: /data, headers: { X-Csrf: "{{login.csrf_tok}}" } }
                """, "      ok: { type: string, description: 结果, value: ok }");
        ValidationResult res = ConchValidator.validate(ConchParser.parse(midLogin), V118);
        assertThat(res.errors())
                .anyMatch(i -> i.path().contains("auth.steps[2]") && i.message().contains("csrf_tok"))
                .noneMatch(i -> i.message().contains("xsrf"));
    }

    @Test
    void scriptScannerSkipsRegexLiteralsWithoutSwallowingSubsequentCode() {
        // 正则里的引号 /'/g 不得吞掉后面的 hermit.desEncrypt 调用
        String afterRegex = simple("1.17.0", """
                      - script:
                          into: out
                          code: |
                            var clean = "a'b".replace(/'/g, "").replace(/https?:\\/\\//g, "");
                            return hermit.hex(hermit.desEncrypt("CBC", "12345678", "87654321", clean));
                """);
        ValidationResult res = ConchValidator.validate(ConchParser.parse(afterRegex), V118);
        assertThat(res.errors())
                .anyMatch(i -> ValidationCodes.MIN_CRAB_VERSION.equals(i.code())
                        && i.message().contains("hermit 1.18"));

        // 正则字面量内部出现 hermit.desEncrypt 文本不误报
        String insideRegex = simple("1.17.0", """
                      - script:
                          into: matched
                          code: |
                            var re = /hermit\\.desEncrypt\\(/i;
                            return re.test("abc");
                """);
        assertThat(ConchValidator.validate(ConchParser.parse(insideRegex), V118).errors()).isEmpty();
    }

    @Test
    void bareUndeclaredConditionVariablesProduceWarningsUnlessAfterOpenScript() {
        String yaml = simple("1.18.0", """
                      - set: { real_flag: "yes" }
                      - if:
                          present: ghost_flag
                          equals: { ghost_other: "1", real_flag: "yes" }
                          then:
                            - set: { x: "1" }
                      - assert: { not_present: ghost_assert }
                """);
        ValidationResult res = ConchValidator.validate(ConchParser.parse(yaml), V118);
        assertThat(res.errors()).isEmpty();
        assertThat(res.warnings())
                .anyMatch(w -> w.message().contains("ghost_flag"))
                .anyMatch(w -> w.message().contains("ghost_other"))
                .anyMatch(w -> w.message().contains("ghost_assert"))
                .noneMatch(w -> w.message().contains("real_flag"));

        // 有无 into 脚本时不误报裸变量警告
        String afterScript = simple("1.18.0", """
                      - script: { code: "return { dyn_flag: 'yes' };" }
                      - assert: { present: dyn_flag }
                """);
        assertThat(ConchValidator.validate(ConchParser.parse(afterScript), V118).warnings()).isEmpty();
    }

    @Test
    void reviewerEdgeCasesKeepBackwardsCompatAndCatchNestedMistakes() {
        // 1. 1.14–1.17 的 AES/GCM/NoPadding 与 RSA/ECB/NoPadding 不误触发 1.18.0 门槛；大小写不敏感匹配 CBC/ECB NoPadding
        String gcm117 = simple("1.17.0", """
                      - script:
                          into: enc
                          code: |
                            // AES/CBC/NoPadding in comment should be ignored
                            var c = hermit.aesEncrypt("AES/GCM/NoPadding", "0123456789abcdef", "0123456789ab", "hi");
                            return hermit.hex(c);
                """);
        assertThat(ConchValidator.validate(ConchParser.parse(gcm117), V118).errors()).isEmpty();

        String lowerNoPad117 = simple("1.17.0", """
                      - script:
                          into: enc
                          code: "return hermit.hex(hermit.aesEncrypt('cbc-nopadding', '0123456789abcdef', '0123456789abcdef', '0123456789abcdef'));"
                """);
        assertThat(ConchValidator.validate(ConchParser.parse(lowerNoPad117), V118).errors())
                .anyMatch(i -> ValidationCodes.MIN_CRAB_VERSION.equals(i.code()) && i.message().contains("1.18.0"));

        // 2. 非 auth.use 包允许普通变量名为 auth，允许同一 extract 步骤内顺序引用 from，允许已声明变量方括号下标 from
        String extractChains = simple("1.18.0", """
                      - request: { method: GET, path: /x }
                      - extract:
                          auth: { jsonpath: "$.auth" }
                          items: { jsonpath: "$.items" }
                          tok: { jsonpath: "$.token", from: auth }
                          first_html: { regex: "(.+)", from: "items[0].html" }
                """);
        assertThat(ConchValidator.validate(ConchParser.parse(extractChains), V118).errors()).isEmpty();

        // 3. 嵌套 output 对象恰好含子字段 value 时，不跳过同级字段校验
        String nestedValueChild = conch("1.18.0", "", "", "", """
                      - set: { v: "10" }
                """, """
                      metric:
                        value: { type: string, description: 数值, value: "{{v}}" }
                        unit: { type: string, description: 单位, value: "{{missing_unit}}" }
                """);
        assertThat(ConchValidator.validate(ConchParser.parse(nestedValueChild), V118).errors())
                .anyMatch(i -> ValidationCodes.UNDECLARED_VARIABLE.equals(i.code())
                        && i.path().equals("actions.run.output.metric.unit.value"));

        // 4. auth.steps 中 assert.cookie_exists 声明的 Cookie 允许后续步骤用 {{login.<cookie>}}；开放脚本传播进 if 与 ask.from
        String cookieAndOpenScript = conch("1.18.0", "", """
                auth:
                  steps:
                    - request: { method: GET, path: /login }
                    - assert: { cookie_exists: XSRF_TOKEN }
                    - script: { code: "return { dyn_img: 'abc', dyn_flag: '1' };" }
                    - if:
                        present: dyn_flag
                        then:
                          - set: { x: "{{dyn_flag}}" }
                    - ask: { kind: image, from: dyn_img, into: code, label: 验证码 }
                    - request: { method: POST, path: /login, headers: { X-XSRF: "{{login.XSRF_TOKEN}}" }, json: { code: "{{code}}" } }
                """, "", "      - request: { method: GET, path: /ok }",
                "      ok: { type: string, description: 结果, value: ok }");
        assertThat(ConchValidator.validate(ConchParser.parse(cookieAndOpenScript), V118).errors()).isEmpty();

        // 5. 裸条件中的 input.typo 发出 UNDECLARED_INPUT 警告
        String bareInputTypo = conch("1.18.0", "", "", """
                    input:
                      keyword: { type: string, description: 关键词 }
                """, """
                      - if:
                          present: input.keywrod
                          then:
                            - set: { x: "1" }
                """, "      ok: { type: string, description: 结果, value: ok }");
        assertThat(ConchValidator.validate(ConchParser.parse(bareInputTypo), V118).warnings())
                .anyMatch(w -> ValidationCodes.UNDECLARED_INPUT.equals(w.code())
                        && w.message().contains("keywrod"));

        // 6. driver: mcp upstream.headers 同样受 1.18.0 布尔参数门槛与未知过滤器检查约束
        String mcpHeaderBad = """
                conch: mcp_hdr
                version: 1.0.0
                driver: mcp
                min_crab_version: 1.17.0
                title: MCP 头校验
                description: 测试 MCP 请求头过滤器校验
                credentials:
                  token: { type: secret, label: 令牌, required: true, description: 令牌 }
                upstream:
                  url: https://mcp.example.com/mcp
                  transport: streamable_http
                  headers:
                    X-Flag: "{{credential.token | default(false)}}"
                  auth: { type: headers }
                actions:
                  ping:
                    title: 探测
                    description: 探测
                    tool: ping
                    input_schema: { type: object, properties: {} }
                """;
        assertThat(ConchValidator.validate(ConchParser.parse(mcpHeaderBad), V118).errors())
                .anyMatch(i -> ValidationCodes.MIN_CRAB_VERSION.equals(i.code()) && i.message().contains("1.18.0"));

        String mcpHeaderUnknownFilter = mcpHeaderBad
                .replace("min_crab_version: 1.17.0", "min_crab_version: 1.18.0")
                .replace("default(false)", "upper");
        assertThat(ConchValidator.validate(ConchParser.parse(mcpHeaderUnknownFilter), V118).errors())
                .anyMatch(i -> ValidationCodes.TEMPLATE_SYNTAX.equals(i.code())
                        && i.path().equals("upstream.headers.X-Flag"));
    }

    @Test
    void legacyExtractFromFilterAndTrailingPipeAreWarningsBelow118AndErrorsAt118() {
        String yaml117 = simple("1.17.0", """
                      - request: { method: GET, path: /x }
                      - extract:
                          a: { jsonpath: "$.a", from: missing_source }
                          b: { jsonpath: "$.b", filter: "default(missing_arg)" }
                          c: { jsonpath: "$.c", filter: "trim |" }
                """);
        ValidationResult on117 = ConchValidator.validate(ConchParser.parse(yaml117), V118);
        assertThat(on117.errors()).isEmpty();
        assertThat(on117.warnings())
                .anyMatch(w -> ValidationCodes.UNDECLARED_VARIABLE.equals(w.code())
                        && w.path().endsWith(".a.from"))
                .anyMatch(w -> ValidationCodes.UNDECLARED_VARIABLE.equals(w.code())
                        && w.path().endsWith(".b.filter"))
                .anyMatch(w -> ValidationCodes.TEMPLATE_SYNTAX.equals(w.code())
                        && w.path().endsWith(".c.filter"));

        ValidationResult on118 = ConchValidator.validate(
                ConchParser.parse(yaml117.replace("min_crab_version: 1.17.0", "min_crab_version: 1.18.0")), V118);
        assertThat(on118.errors())
                .anyMatch(e -> ValidationCodes.UNDECLARED_VARIABLE.equals(e.code())
                        && e.path().endsWith(".a.from"))
                .anyMatch(e -> ValidationCodes.UNDECLARED_VARIABLE.equals(e.code())
                        && e.path().endsWith(".b.filter"))
                .anyMatch(e -> ValidationCodes.TEMPLATE_SYNTAX.equals(e.code())
                        && e.path().endsWith(".c.filter"));
    }
}
