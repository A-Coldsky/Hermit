package dev.hermit.crab.mcp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.common.validate.ValidationIssue;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.engine.CrabVersion;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.sync.LocalConches;

import static org.assertj.core.api.Assertions.assertThat;

class AuthoringGuideTest {
    private static final Pattern FENCE = Pattern.compile("(?s)```yaml\\R(.*?)```");

    @TempDir
    Path temp;

    @Test
    void guideIsTheReferenceWithLinksRemovedAndExamplesThatValidate() throws Exception {
        byte[] repo = Files.readAllBytes(Path.of("..", "docs", "conch-reference.md"));
        assertThat(AuthoringGuide.referenceBytes()).isEqualTo(repo);
        String source = new String(repo, StandardCharsets.UTF_8);
        String guide = AuthoringGuide.text();
        assertThat(guide).isEqualTo(AuthoringGuide.stripDocLinks(source));
        assertThat(guide).contains("从 HAR 写规则").contains("conch: demo_status").contains("conch: sample_oa");
        assertThat(guide.indexOf("先和用户确定要做哪些功能"))
                .as("先确认功能，再分析 HAR")
                .isPositive()
                .isLessThan(guide.indexOf("按时间看 HAR"));
        int quick = guide.indexOf("## 步骤速查");
        int har = guide.indexOf("## 从 HAR 写规则");
        assertThat(quick).as("速查在最前面").isPositive().isLessThan(har);
        assertThat(guide.substring(quick, har).getBytes(StandardCharsets.UTF_8).length)
                .as("速查不超过 3 KB")
                .isLessThanOrEqualTo(3 * 1024);
        assertThat(guide.substring(quick, har)).contains("- if:", "- repeat:", "retry:", "`" + CrabVersion.CURRENT + "`");
        assertThat(guide).doesNotContain("](").doesNotContain("github.com");
        assertThat(guide).doesNotContain(
                "legacy_oa",
                "api.md",
                "Extractors",
                "LegacyOaEngineTest",
                "BuiltinFilters",
                "ConchParser",
                "ConchValidator",
                "InputPreparer",
                "Invoker",
                "RuleEngine",
                "ToolSnapshots",
                "OutputMask",
                "Redactor",
                "CrabVersion",
                "调试开关",
                "打开调试");

        String prose = guide.replaceAll("(?s)```.*?```", "");
        assertThat(prose).doesNotContain("http://").doesNotContain("https://").doesNotContain("](").doesNotContain("github.com");

        CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("home")), CrabConfig.defaults());
        try {
            Matcher matcher = FENCE.matcher(guide);
            int packages = 0;
            int starters = 0;
            while (matcher.find()) {
                String yaml = matcher.group(1);
                if (!yaml.lines().anyMatch(line -> line.startsWith("conch:"))) {
                    continue;
                }
                packages++;
                LocalConches.CheckResult checked = runtime.localConches().check(yaml.getBytes(StandardCharsets.UTF_8));
                assertThat(codes(checked.errors()))
                        .as(yaml.lines().filter(line -> line.startsWith("conch:")).findFirst().orElse(""))
                        .isEmpty();
                assertThat(codes(checked.warnings())).doesNotContain("LITERAL_CREDENTIAL");
                if (yaml.contains("conch: demo_status") || yaml.contains("conch: sample_oa")
                        || yaml.contains("conch: sample_csrf") || yaml.contains("conch: sample_config")) {
                    assertThat(checked.warnings()).isEmpty();
                    // 给 AI 照抄的完整示例：版本要和避坑清单要求的一致，否则照抄后用新语法会报错
                    assertThat(yaml).contains("min_crab_version: " + CrabVersion.CURRENT + "\n");
                    starters++;
                }
            }
            assertThat(packages).isGreaterThanOrEqualTo(4);
            assertThat(starters).isEqualTo(4);
            assertThat(AuthoringGuide.search("csrf").toString()).contains("X-CSRF-Token");
            // 按章节取时看不到别的章节
            assertThat(prose).doesNotContain("上一节").doesNotContain("上面的例子").doesNotContain("文首");
        } finally {
            runtime.close();
        }
    }

    @Test
    void sectionsSubsectionsAndSearchWorkAndIgnoreFencedCodeHeadings() {
        List<AuthoringGuide.Section> sections = AuthoringGuide.sections();
        assertThat(sections).isNotEmpty();
        assertThat(sections).extracting(AuthoringGuide.Section::id)
                .contains("quick_reference", "from_har", "fields", "discoverability", "groups", "mcp_upstream",
                        "sso_login", "session_expiry", "steps", "templates_scripts", "local_dev");
        assertThat(AuthoringGuide.quickReference().id()).isEqualTo("quick_reference");
        assertThat(AuthoringGuide.quickReference().bytes()).isLessThanOrEqualTo(3 * 1024);

        // 代码块内的 # 注释不得被当成章节
        assertThat(sections).extracting(AuthoringGuide.Section::title)
                .noneMatch(title -> title.startsWith("request：") || title.startsWith("assert："));

        AuthoringGuide.SectionMatch byId = AuthoringGuide.findSection("session_expiry").orElseThrow();
        assertThat(byId.title()).isEqualTo("上游响应怎么判");
        assertThat(byId.parentId()).isNull();
        assertThat(byId.content()).contains("expired_when").doesNotContain("](");

        AuthoringGuide.SectionMatch byChineseTitle = AuthoringGuide.findSection("步骤").orElseThrow();
        assertThat(byChineseTitle.id()).isEqualTo("steps");
        assertThat(byChineseTitle.subsections()).contains(
                "ask（登录验证码）",
                "request（请求与编码）",
                "条件、循环和重试",
                "上传和下载文件",
                "请求超时、重定向与状态码处理",
                "extract 与 assert（提取与断言）");

        AuthoringGuide.SectionMatch templates = AuthoringGuide.findSection("templates_scripts").orElseThrow();
        assertThat(templates.subsections()).contains(
                "模板与过滤器",
                "保留变量与作用域",
                "输出与自动脱敏",
                "脚本与脚本库");

        AuthoringGuide.SectionMatch bySubsection = AuthoringGuide.findSection("上传和下载文件").orElseThrow();
        assertThat(bySubsection.parentId()).isEqualTo("steps");
        assertThat(bySubsection.content()).contains("multipart").contains("download");
        assertThat(bySubsection.bytes()).isLessThan(byChineseTitle.bytes());

        AuthoringGuide.SectionMatch byParentSub = AuthoringGuide.findSection("steps/条件、循环和重试").orElseThrow();
        assertThat(byParentSub.parentId()).isEqualTo("steps");
        assertThat(byParentSub.content()).contains("repeat");

        AuthoringGuide.SectionMatch starter = AuthoringGuide.findSection("starter").orElseThrow();
        assertThat(starter.id()).isEqualTo(AuthoringGuide.STARTER_SECTION);
        assertThat(starter.content()).contains("conch: my_system").contains("min_crab_version: " + CrabVersion.CURRENT);
        assertThat(AuthoringGuide.findSection("auth_component")).isPresent();
        assertThat(AuthoringGuide.findSection("授权器")).isPresent();
        assertThat(AuthoringGuide.findSection("starter_template")).isPresent();
        assertThat(AuthoringGuide.findSection("起始模板")).isPresent();

        AuthoringGuide.SectionMatch all = AuthoringGuide.findSection("ALL").orElseThrow();
        assertThat(all.id()).isEqualTo("all");
        assertThat(all.content()).isEqualTo(AuthoringGuide.text());

        assertThat(AuthoringGuide.findSection("not_a_real_section")).isEmpty();

        List<AuthoringGuide.SearchHit> hits = AuthoringGuide.search("expired_when");
        assertThat(hits).isNotEmpty();
        assertThat(hits.get(0).id()).isEqualTo("session_expiry");
        assertThat(hits.get(0).excerpts()).isNotEmpty();

        // 独立测试围栏代码块内的 ## 标题不被切章
        List<AuthoringGuide.Section> synthetic = AuthoringGuide.parseSections("""
                # 标题

                ## 第一章

                ```yaml
                ## 这不是章节
                ### 也不是子章节
                ```

                ### 真实子章节

                正文
                """);
        assertThat(synthetic).hasSize(1);
        assertThat(synthetic.get(0).title()).isEqualTo("第一章");
        assertThat(synthetic.get(0).subsectionTitles()).containsExactly("真实子章节");
    }

    /**
     * AI 一次读到的最小一段不能太大：没有子标题的章节按整章算，有子标题的章节按章节开头和每个小节算。
     * 超了就在 docs/conch-reference.md 里给这一段加 {@code ###} 子标题拆开，不要调大上限。
     */
    @Test
    void everyReadableUnitOfTheGuideStaysUnderTenKilobytes() {
        int limit = 10 * 1024;
        ArrayList<String> tooBig = new ArrayList<>();
        for (AuthoringGuide.Section section : AuthoringGuide.sections()) {
            if (section.subsections().isEmpty()) {
                if (section.bytes() > limit) {
                    tooBig.add(section.id() + "（整章，没有子标题）" + section.bytes());
                }
                continue;
            }
            int first = section.content().indexOf(section.subsections().get(0).content());
            assertThat(first).as("章节 %s 的第一个小节应能在章节正文里找到", section.id()).isNotNegative();
            int intro = section.content().substring(0, first).getBytes(StandardCharsets.UTF_8).length;
            if (intro > limit) {
                tooBig.add(section.id() + "（第一个子标题之前）" + intro);
            }
            for (AuthoringGuide.Subsection sub : section.subsections()) {
                if (sub.bytes() > limit) {
                    tooBig.add(section.id() + " / " + sub.title() + " " + sub.bytes());
                }
            }
        }
        assertThat(tooBig)
                .as("这些段超过 %d 字节，请在 docs/conch-reference.md 里加 ### 子标题拆开", limit)
                .isEmpty();

        // 「上传和下载文件」拆成四小节后，报错和抓包提示指向的这一节要能把人带到后面三节。
        AuthoringGuide.SectionMatch files = AuthoringGuide.findSection("上传和下载文件").orElseThrow();
        assertThat(files.content()).contains(
                "上传下载：规则示例", "上传下载：规则编写与选型边界", "上传下载：调用方与 AI 传输约定");
        assertThat(AuthoringGuide.findSection("上传下载：规则示例").orElseThrow().content())
                .contains("body_file").contains("from_json");
        assertThat(AuthoringGuide.findSection("上传下载：规则编写与选型边界").orElseThrow().parentId())
                .isEqualTo("steps");
        assertThat(AuthoringGuide.findSection("上传下载：调用方与 AI 传输约定").orElseThrow().content())
                .contains("_hermit__create_upload");
    }

    @Test
    void starterTemplateValidatesCleanlyWithZeroWarningsAndAllRecoverySectionsExist() {
        assertThat(AuthoringGuide.pitfalls()).hasSize(13);
        assertThat(AuthoringGuide.pitfalls()).allSatisfy(item -> assertThat(item).contains("❌").contains("✅"));

        CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("starter")), CrabConfig.defaults());
        try {
            for (String yaml : List.of(
                    AuthoringGuide.starterTemplate(),
                    AuthoringGuide.starterAuthTemplate(),
                    AuthoringGuide.starterAuthUseTemplate())) {
                LocalConches.CheckResult checked = runtime.localConches().check(yaml.getBytes(StandardCharsets.UTF_8));
                assertThat(checked.ok()).isTrue();
                assertThat(codes(checked.errors())).isEmpty();
                assertThat(codes(checked.warnings())).isEmpty();
            }
            runtime.debug().setEnabled(true, dev.hermit.crab.store.Actors.CONSOLE);
            LocalConches.CheckResult mcpStarter = runtime.localConches().check(
                    AuthoringGuide.starterMcpTemplate().getBytes(StandardCharsets.UTF_8));
            assertThat(mcpStarter.ok()).isTrue();
            assertThat(codes(mcpStarter.errors())).isEmpty();
            assertThat(AuthoringGuide.starterSections()).hasSize(4);
            for (var entry : AuthoringGuide.starterSections()) {
                assertThat(AuthoringGuide.findSection(entry.get("id"))).isPresent();
            }
        } finally {
            runtime.close();
        }

        List<String> allCodes = List.of(
                "PARSE",
                "LITERAL_CREDENTIAL",
                "UNKNOWN_FUTURE_CODE",
                dev.hermit.common.validate.ValidationCodes.MIN_CRAB_VERSION,
                dev.hermit.common.validate.ValidationCodes.CONCH_NAME,
                dev.hermit.common.validate.ValidationCodes.DRIVER,
                dev.hermit.common.validate.ValidationCodes.DUPLICATE_KEY,
                dev.hermit.common.validate.ValidationCodes.INPUT_SCHEMA,
                dev.hermit.common.validate.ValidationCodes.MISSING_TITLE,
                dev.hermit.common.validate.ValidationCodes.MISSING_NOTES,
                dev.hermit.common.validate.ValidationCodes.MISSING_MANUAL,
                dev.hermit.common.validate.ValidationCodes.ACTION_MANUAL,
                dev.hermit.common.validate.ValidationCodes.MISSING_CREDENTIALS,
                dev.hermit.common.validate.ValidationCodes.MISSING_OUTPUT,
                dev.hermit.common.validate.ValidationCodes.MISSING_EXAMPLES,
                dev.hermit.common.validate.ValidationCodes.PLAINTEXT_CREDENTIAL,
                dev.hermit.common.validate.ValidationCodes.CONFIG_SECRET,
                dev.hermit.common.validate.ValidationCodes.UNDECLARED_CREDENTIAL,
                dev.hermit.common.validate.ValidationCodes.UNDECLARED_CONFIG,
                dev.hermit.common.validate.ValidationCodes.UNDECLARED_INPUT,
                dev.hermit.common.validate.ValidationCodes.UNDECLARED_VARIABLE,
                dev.hermit.common.validate.ValidationCodes.LOGIN_DEFAULT,
                dev.hermit.common.validate.ValidationCodes.CREDENTIAL_IN_OUTPUT,
                dev.hermit.common.validate.ValidationCodes.RESERVED_VARIABLE,
                dev.hermit.common.validate.ValidationCodes.TEMPLATE_SYNTAX,
                dev.hermit.common.validate.ValidationCodes.FLOW_STEP,
                dev.hermit.common.validate.ValidationCodes.REQUEST_BODY,
                dev.hermit.common.validate.ValidationCodes.SCRIPT_STEP,
                dev.hermit.common.validate.ValidationCodes.SESSION_EXPIRY,
                dev.hermit.common.validate.ValidationCodes.AUTH_ORIGIN,
                dev.hermit.common.validate.ValidationCodes.UNKNOWN_GROUP,
                dev.hermit.common.validate.ValidationCodes.HOSTNAME,
                dev.hermit.common.validate.ValidationCodes.DUPLICATE_ACTION,
                dev.hermit.common.validate.ValidationCodes.MCP_UPSTREAM);
        // 起步模板的 notes 只写给下游调用方 AI，不混入写给规则作者的 YAML 备注
        String authUseNotes = AuthoringGuide.starterAuthUseTemplate().lines()
                .filter(line -> line.trim().startsWith("notes:"))
                .findFirst()
                .orElseThrow();
        assertThat(authUseNotes).doesNotContain("auth.exchange").doesNotContain("{{auth.");
        assertThat(AuthoringGuide.workflow().toString()).contains("notes").contains("manual").contains("使用说明");
        assertThat(AuthoringGuide.pitfalls().toString()).contains("idempotent: false").contains("supportsIdempotencyKey");
        AuthoringCalls.Recovery missingNotesRec = AuthoringCalls.recoveryFor(List.of(
                new ValidationIssue(dev.hermit.common.validate.ValidationCodes.MISSING_NOTES, "actions.a.notes", "缺少 notes")));
        assertThat(missingNotesRec.fixHints().toString()).contains("MCP").contains("manual");
        assertThat(missingNotesRec.suggestedSections()).contains("discoverability", "能力与入参字段");
        for (String code : allCodes) {
            AuthoringCalls.Recovery recovery = AuthoringCalls.recoveryFor(
                    List.of(new ValidationIssue(code, "path", "msg")));
            assertThat(recovery.fixHints()).as("fixHints for %s", code).isNotEmpty();
            assertThat(recovery.suggestedSections()).as("suggestedSections for %s", code).isNotEmpty();
            for (String section : recovery.suggestedSections()) {
                assertThat(AuthoringGuide.findSection(section))
                        .as("section %s suggested for %s", section, code)
                        .isPresent();
            }
        }

        // 文件类校验报错应精准导向「上传和下载文件」子章节
        assertThat(AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.REQUEST_BODY,
                "actions.up.steps[0].request.body_file",
                "body_file 与 body、form、json、multipart 互斥"))).suggestedSections())
                .contains("上传和下载文件");
        assertThat(AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.UNDECLARED_INPUT,
                "actions.up.steps[0]",
                "order 不是已声明的 type: file 入参"))).suggestedSections())
                .contains("上传和下载文件");
        assertThat(AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.TEMPLATE_SYNTAX,
                "actions.up.steps[0]",
                "input_files 要写成 input_files.<文件参数名>.<字段>"))).suggestedSections())
                .contains("上传和下载文件");

        // 明文凭证修正提示应同时指出公开应用常量可走顶层 config + default
        assertThat(AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.PLAINTEXT_CREDENTIAL,
                "auth.steps[0].request.form.client_secret",
                "疑似明文凭证"))).fixHints().toString())
                .contains("credentials")
                .contains("config")
                .contains("default");

        assertThat(AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.REQUEST_BODY,
                "actions.exp.steps[0].request.download.from_json",
                "download.from_json 必须是以 $ 开头的确定性 JSON 路径"))).suggestedSections())
                .contains("上传和下载文件", "上传下载：规则示例", "上传下载：规则编写与选型边界");

        // retry 恢复提示不误导 AI 写 "5xx"，并涵盖 mcp.read_only
        AuthoringCalls.Recovery retryRec = AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.RETRY,
                "actions.list.steps[0].request.retry.on[0]",
                "on 里只能写 timeout、connect、429 或 500 到 599 的状态码")));
        assertThat(retryRec.fixHints().toString())
                .doesNotContain("5xx")
                .contains("500–599")
                .contains("mcp.read_only: true");

        // driver: mcp 的 action 报错不能被误诊成 driver: http 错误
        AuthoringCalls.Recovery mcpActionRec = AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.MCP_UPSTREAM,
                "actions.search.input_schema",
                "缺少 input_schema")));
        assertThat(mcpActionRec.suggestedSections())
                .contains("mcp_upstream", AuthoringGuide.STARTER_MCP_SECTION)
                .doesNotContain("http_semantics");
        AuthoringCalls.Recovery httpMisuseRec = AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.MCP_UPSTREAM,
                "actions.search.tool",
                "只有 driver 为 mcp 时才能写 tool、input_schema、output_schema、upstream_annotations 或 schema_sha256")));
        assertThat(httpMisuseRec.suggestedSections()).contains("http_semantics");

        // UNDECLARED_VARIABLE 区分登录步骤内部、隐式 output 与普通能力步骤
        assertThat(AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.UNDECLARED_VARIABLE,
                "auth.steps[1].request.headers.X-Csrf",
                "引用了未声明的登录变量 csrf"))).fixHints().toString())
                .contains("直接写 {{var}}");
        assertThat(AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.UNDECLARED_VARIABLE,
                "actions.run.output.total",
                "引用了未定义的变量 total"))).fixHints().toString())
                .contains("省略 value");

        // actions.<name>.confirm 解析报错同样命中去 confirm 提示
        assertThat(AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                "PARSE",
                "actions.delete_order.confirm",
                "confirm 字段已删除"))).fixHints().toString())
                .contains("mcp.destructive: true")
                .contains("YAML 锚点/别名");

        // DUPLICATE_KEY、INPUT_SCHEMA、CONCH_NAME 与 RESERVED_VARIABLE 精准恢复提示
        AuthoringCalls.Recovery dupRec = AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.DUPLICATE_KEY,
                "actions.run.steps[0].request",
                "重复的键")));
        assertThat(dupRec.fixHints().toString())
                .contains("重复键")
                .contains(dev.hermit.common.validate.V118Checks.MIN_CRAB_VERSION.toString());
        AuthoringCalls.Recovery inputSchemaRec = AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.INPUT_SCHEMA,
                "actions.run.input.flag.enum[0]",
                "解析为布尔值")));
        assertThat(inputSchemaRec.fixHints().toString())
                .contains("NO/ON/yes/off")
                .contains(".inf")
                .contains(".nan");
        assertThat(inputSchemaRec.suggestedSections()).contains("能力与入参字段");
        assertThat(AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.CONCH_NAME,
                "conch",
                "conch 不能叫 hermit_dev"))).fixHints().toString())
                .contains("hermit_dev");
        assertThat(AuthoringCalls.recoveryFor(List.of(new ValidationIssue(
                dev.hermit.common.validate.ValidationCodes.RESERVED_VARIABLE,
                "actions.run.steps[0].extract",
                "业务包里不能写入保留变量 auth"))).fixHints().toString())
                .contains("声明了 auth.use 的业务包中 auth 同样是保留变量名");
    }

    /** 盲测：多个关键词曾被当成一个词，必然 0 条；必填入参和输出改名只在 AI 不一定读的章节里。 */
    @Test
    void searchSplitsKeywordsAndStarterShowsRequiredInputAndRenamedOutput() {
        assertThat(AuthoringGuide.search("可选 入参 省略 query")).isNotEmpty();
        assertThat(AuthoringGuide.search("  csrf   不存在的词xyz ").toString()).contains("X-CSRF-Token");
        assertThat(AuthoringGuide.search("不存在的词xyz 另一个不存在qwe")).isEmpty();
        List<AuthoringGuide.SearchHit> both = AuthoringGuide.search("expired_when business_error");
        assertThat(both.get(0).id()).isEqualTo("session_expiry");
        assertThat(AuthoringGuide.search("expired_when").stream().map(AuthoringGuide.SearchHit::id))
                .containsExactlyInAnyOrderElementsOf(AuthoringGuide.search("EXPIRED_WHEN 不存在的词xyz").stream()
                        .map(AuthoringGuide.SearchHit::id)
                        .toList());

        for (String id : List.of("starter", "starter_auth_use")) {
            assertThat(AuthoringGuide.findSection(id).orElseThrow().content())
                    .as(id)
                    .contains("required: true, description:", "value: \"{{rows}}\"", "只能写 GET 或 POST");
        }
    }

    /** 指南里推荐的 assert 键和引用的报错文字要和校验器一致；幂等键的说法要和失败回放一致。 */
    @Test
    void authenticatorNotesSayExportsAreOptionalAndConfigHasItsOwnSection() {
        String auth = AuthoringGuide.findSection("starter_auth").orElseThrow().content();
        // 只靠共享 Cookie 的授权器不写 exports；一次性票据不导出；禁止字段清单与校验器一致
        assertThat(auth).contains("`auth.exports` 可以不写").contains("`auth.exchange`")
                .contains("`config.base_url`", "`health_check`", "`auth.use`", "`auth.min_version`", "`auth.concurrent_reads`")
                .contains("声明了的 `auth.exports` 全部非空")
                .doesNotContain("导出的令牌或票据在 `auth.exports` 声明");

        String config = AuthoringGuide.findSection("配置项 `config`").orElseThrow().content();
        assertThat(config).contains("conch: sample_config").contains("vars.config.password_salt")
                .contains("{{config.tenant_id}}").contains("缺少必填配置").contains("先问用户");
        assertThat(AuthoringGuide.findSection("配置项 config")).isPresent();
        String allPitfalls = String.join("\n", AuthoringGuide.pitfalls());
        assertThat(allPitfalls)
                .contains("section=\"配置项 config\"")
                .contains("DUPLICATE_KEY")
                .contains("INPUT_SCHEMA")
                .contains("auth.steps/auth.exchange")
                .contains("省略 value");
    }

    @Test
    void guideNamesRealAssertKeysAndIdempotencyRetryMatchesFailureReplay() {
        String guide = AuthoringGuide.text();
        assertThat(guide).doesNotContain("body_not_contains");
        assertThat(guide).contains("`assert` 不认 `json_equals`");
        assertThat(guide).contains("「使用 groups 或能力 group 时 min_crab_version 必须不低于 1.10.0」");
        assertThat(guide).contains("「mcp 包还没有 action，刷新工具列表后才能调用」");
        assertThat(McpCatalog.INSTRUCTIONS)
                .contains("没收到结果就超时或断连时，用同一个随机键重试")
                .contains("已经收到失败结果后要重新执行就换新键")
                .doesNotContain("重试时复用同一个随机键");
    }

    /** 同一条规则只写一处：给 AI 的文字不手写版本号，引用的章节要存在，响应判定只在「判定顺序」里讲。 */
    @Test
    void agentFacingTextKeepsOneSourceOfTruth() throws Exception {
        Pattern version = Pattern.compile("\\b1\\.[1-9]\\d?\\.\\d+\\b");
        for (String name : List.of("AuthoringGuide.java", "AuthoringCalls.java", "McpErrors.java", "McpCatalog.java")) {
            String java = Files.readString(Path.of("src", "main", "java", "dev", "hermit", "crab", "mcp", name));
            Matcher literal = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(java);
            while (literal.find()) {
                assertThat(version.matcher(literal.group(1)).find())
                        .as(name + " 里手写了版本号，改用 CrabVersion.CURRENT 或指向指南章节：" + literal.group(1))
                        .isFalse();
            }
        }
        assertThat(AuthoringGuide.starterTemplate()).contains("min_crab_version: " + CrabVersion.CURRENT + "\n");
        assertThat(AuthoringGuide.pitfalls().get(0)).contains("min_crab_version: " + CrabVersion.CURRENT);

        Matcher section = Pattern.compile("section=\\\\?\"?([a-z_]+)").matcher(String.join("\n", AuthoringGuide.pitfalls())
                + String.join("\n", AuthoringGuide.workflow())
                + Files.readString(Path.of("src", "main", "java", "dev", "hermit", "crab", "mcp", "AuthoringCalls.java")));
        int referenced = 0;
        while (section.find()) {
            assertThat(AuthoringGuide.findSection(section.group(1))).as(section.group(1)).isPresent();
            referenced++;
        }
        assertThat(referenced).isPositive();

        AuthoringGuide.SectionMatch responses = AuthoringGuide.findSection("session_expiry").orElseThrow();
        // 正文里用「章节名」指路的，章节名要能直接传给 section
        assertThat(AuthoringGuide.findSection("上游响应怎么判")).isPresent();
        assertThat(AuthoringGuide.findSection("判定顺序")).isPresent();
        assertThat(AuthoringGuide.findSection("把 HAR 写成规则")).isPresent();
        assertThat(AuthoringGuide.findSection("能力怎么划分：多接口合并还是拆开")).isPresent();
        assertThat(AuthoringGuide.search("多接口 合并 拆开").stream().map(AuthoringGuide.SearchHit::id))
                .contains("from_har");
        assertThat(AuthoringGuide.workflow().toString())
                .contains("不必严格一接口一能力")
                .contains("section=from_har");
        assertThat(responses.content()).contains("### 判定顺序", "实际走到的分支", "business_error", "SESSION_EXPIRED");
        String guide = AuthoringGuide.text();
        assertThat(guide).doesNotContain("对应的那一次请求");
        // 状态码怎么映射只在「判定顺序」里写一遍
        assertThat(guide.split("没有步骤接手", -1).length - 1).isLessThanOrEqualTo(3);
        assertThat(guide.replace(responses.content(), "")).doesNotContain("其它非 2xx");
        assertThat(guide).contains("新规则包的 `min_crab_version` 直接写当前版本 `" + CrabVersion.CURRENT + "`");
    }

    /**
     * 指南里不带 {@code conch:} 的片段也要能用：补成完整规则包后过同一套校验。
     * 只放过「片段本来就没写全」的错误（缺标题、说明、输出、示例这类 MISSING_*）。
     */
    @Test
    void guideFragmentsValidateOnceCompletedIntoAPackage() throws Exception {
        CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("home")), CrabConfig.defaults());
        try {
            Matcher matcher = FENCE.matcher(AuthoringGuide.text());
            int fragments = 0;
            String previous = "";
            ArrayList<String> failures = new ArrayList<>();
            while (matcher.find()) {
                String yaml = matcher.group(1);
                if (yaml.lines().anyMatch(line -> line.startsWith("conch:"))) {
                    continue;
                }
                fragments++;
                // 「repeat 结束之后」的那一行要接在前一个片段的 repeat 后面才有 loop
                if (yaml.contains("loop.") && !yaml.contains("repeat:")) {
                    yaml = previous + yaml;
                }
                previous = yaml;
                String completed = completeFragment(yaml);
                LocalConches.CheckResult checked =
                        runtime.localConches().check(completed.getBytes(StandardCharsets.UTF_8));
                List<String> errors = codes(checked.errors()).stream()
                        .filter(error -> !error.startsWith("MISSING_"))
                        .toList();
                if (!errors.isEmpty()) {
                    failures.add(errors + "\n" + completed);
                }
            }
            assertThat(failures).as("片段补全后校验不过").isEmpty();
            assertThat(fragments).isGreaterThanOrEqualTo(14);
        } finally {
            runtime.close();
        }
    }

    private static final String FRAGMENT_HEADER = """
            conch: fragment_probe
            version: 1.0.0
            driver: http
            base_url: https://app.example.com
            title: 片段校验
            description: 把指南里的片段补成完整规则包再校验。
            """;
    private static final String FRAGMENT_CREDENTIALS = """
            credentials:
              username: {type: text, label: 用户名, required: true, description: 登录账号}
              password: {type: secret, label: 密码, required: true, description: 登录密码}
            """;
    private static final String FRAGMENT_ACTION = """
            actions:
              probe:
                title: 片段里的步骤
                description: 指南片段补成的能力。
                method: POST
            """;

    /** 按片段的第一行判断它是步骤列表、auth 段还是顶层字段，补上缺的包头、凭证和能力。 */
    private static String completeFragment(String fragment) {
        String first = fragment.lines()
                .filter(line -> !line.isBlank() && !line.stripLeading().startsWith("#"))
                .findFirst()
                .orElseThrow();
        String version = "min_crab_version: " + CrabVersion.CURRENT + "\n";
        if (first.startsWith("min_crab_version:")) {
            return FRAGMENT_HEADER + fragment;
        }
        if (first.startsWith("auth:")) {
            String auth = fragment.replace("steps: [...]", "steps: [{request: {method: GET, path: /login}}]");
            String credentials = auth.contains("\n  use:") ? "" : FRAGMENT_CREDENTIALS;
            String actions = auth.contains("\nactions:")
                    ? ""
                    : FRAGMENT_ACTION + "    steps:\n      - request: {method: GET, path: /probe}\n";
            return FRAGMENT_HEADER + version + credentials + auth + actions;
        }
        String top = "";
        String steps = fragment;
        int at = fragment.indexOf("steps:\n");
        if (at >= 0 && (at == 0 || fragment.charAt(at - 1) == '\n')) {
            top = fragment.substring(0, at);
            steps = fragment.substring(at + "steps:\n".length()).lines()
                    .map(line -> line.startsWith("  ") ? line.substring(2) : line)
                    .collect(java.util.stream.Collectors.joining("\n"));
        }
        StringBuilder input = new StringBuilder();
        java.util.TreeSet<String> files = new java.util.TreeSet<>();
        Matcher file = Pattern.compile("input_files\\.([a-z_]+)").matcher(steps);
        while (file.find()) {
            files.add(file.group(1));
        }
        java.util.TreeSet<String> names = new java.util.TreeSet<>(files);
        Matcher name = Pattern.compile("\\binput\\.([a-z_]+)").matcher(steps);
        while (name.find()) {
            names.add(name.group(1));
        }
        for (String each : names) {
            input.append("      ").append(each).append(": {type: ")
                    .append(files.contains(each) ? "file" : "string")
                    .append(", required: true, description: 片段用到的入参}\n");
        }
        String body = steps.lines().map(line -> "      " + line).collect(java.util.stream.Collectors.joining("\n"));
        return FRAGMENT_HEADER + version + FRAGMENT_CREDENTIALS + top + FRAGMENT_ACTION
                + (input.isEmpty() ? "" : "    input:\n" + input)
                + "    steps:\n" + body + "\n";
    }

    @Test
    void recoveryRoutesToExactSubsectionsSearchReturnsMatchedSubsectionsAndAllCrossRefsResolve() {
        // 1. recoveryFor 步骤类错误指向具体 ### 子节，不再把整章 steps 塞给 AI
        List<ValidationIssue> stepErrors = List.of(
                new ValidationIssue("EXTRACT_SPEC", "actions.run.steps[0].extract.x", "提取规格必须且只能有一种选择器", null),
                new ValidationIssue("ASSERT_STATUS", "actions.run.steps[1].assert.status", "status 要写数字", null),
                new ValidationIssue("FLOW_STEP", "actions.run.steps[2].repeat.delay_ms", "delay_ms 范围不对", null),
                new ValidationIssue("RETRY", "actions.run.steps[3].request.retry", "retry 配置有误", null),
                new ValidationIssue("IGNORED_REQUEST_FIELD", "actions.run.steps[0].request.charset", "未知字段", null),
                new ValidationIssue("UNSUPPORTED_STEP", "auth.steps[1].ask.from", "ask from 无效", null));
        AuthoringCalls.Recovery recovery = AuthoringCalls.recoveryFor(stepErrors);
        assertThat(recovery.suggestedSections())
                .doesNotContain("steps")
                .contains("extract 与 assert（提取与断言）", "条件、循环和重试", "request（请求与编码）", "ask（登录验证码）");
        for (String section : recovery.suggestedSections()) {
            assertThat(AuthoringGuide.findSection(section)).as("suggestedSection=" + section).isPresent();
        }

        // 2. search 返回命中的子节标题和字节数
        List<AuthoringGuide.SearchHit> hits = AuthoringGuide.search("from_json");
        assertThat(hits).isNotEmpty();
        assertThat(hits.stream().flatMap(h -> h.matchedSubsections().stream()))
                .anySatisfy(sub -> {
                    assertThat(sub.title()).contains("上传和下载文件");
                    assertThat(sub.bytes()).isPositive();
                });

        // 3. findSection 归一化兜底（去反引号、去编号前缀）
        assertThat(AuthoringGuide.findSection("配置项 config")).isPresent();
        assertThat(AuthoringGuide.findSection("探活的时机")).isPresent();
        assertThat(AuthoringGuide.findSection("fields/配置项 config")).isPresent();
        assertThat(AuthoringGuide.findSection("session_expiry/探活的时机")).isPresent();

        // 4. 正文里所有「见「...」」跨章节引用必须能被 AuthoringGuide.findSection 精确或归一化命中
        String prose = AuthoringGuide.text().replaceAll("(?s)```.*?```", "");
        Matcher refMatcher = Pattern.compile("见「([^」]+)」").matcher(prose);
        int checked = 0;
        ArrayList<String> broken = new ArrayList<>();
        while (refMatcher.find()) {
            String target = refMatcher.group(1);
            checked++;
            if (AuthoringGuide.findSection(target).isEmpty()) {
                broken.add(target);
            }
        }
        assertThat(checked).isGreaterThanOrEqualTo(15);
        assertThat(broken).as("docs/conch-reference.md 中无法解析的 见「...」 引用").isEmpty();

        // 5. PARSE 路径 confirm 提示只命中 actions.<name>.confirm / mcp.confirm / mcp.readOnly，不误伤 input/config 同名字段
        for (String matchedPath : List.of("actions.approve.confirm", "actions.approve.mcp.confirm", "actions.approve.mcp.readOnly")) {
            AuthoringCalls.Recovery rec = AuthoringCalls.recoveryFor(List.of(
                    new ValidationIssue("PARSE", matchedPath, "confirm 字段已删除", null)));
            assertThat(rec.fixHints()).as(matchedPath).anyMatch(h -> h.contains("能力上没有 confirm 字段"));
        }
        for (String otherPath : List.of("actions.approve.input.confirm", "config.confirm", "actions.approve.output.confirm")) {
            AuthoringCalls.Recovery rec = AuthoringCalls.recoveryFor(List.of(
                    new ValidationIssue("PARSE", otherPath, "类型无效", null)));
            assertThat(rec.fixHints()).as(otherPath).noneMatch(h -> h.contains("能力上没有 confirm 字段"));
        }

        // 6. 给 Agent 的 MCP 说明书（starter_mcp 与 mcp_upstream）应写明上游兼容与 debug_trace 排障路径
        AuthoringGuide.SectionMatch starterMcp = AuthoringGuide.findSection(AuthoringGuide.STARTER_MCP_SECTION).orElseThrow();
        assertThat(starterMcp.content())
                .contains("Mcp-Session-Id")
                .contains("MCP-Protocol-Version")
                .contains("2025-11-25")
                .contains("gzip")
                .contains("hermit_dev__debug_trace")
                .contains("error.body")
                .contains("mcp_upstream");
        AuthoringGuide.SectionMatch mcpUpstream = AuthoringGuide.findSection("mcp_upstream").orElseThrow();
        assertThat(mcpUpstream.content())
                .contains("不带 `MCP-Protocol-Version` 头")
                .contains("无状态")
                .contains("204")
                .contains("hermit_dev__debug_trace");
    }

    private static List<String> codes(List<ValidationIssue> issues) {
        ArrayList<String> codes = new ArrayList<>();
        for (ValidationIssue issue : issues) {
            codes.add(issue.code() + " " + issue.path() + " " + issue.message());
        }
        return codes;
    }
}
