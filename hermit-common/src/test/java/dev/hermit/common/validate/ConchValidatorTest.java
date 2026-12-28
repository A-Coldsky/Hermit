package dev.hermit.common.validate;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import dev.hermit.common.model.CapabilityKind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.hermit.common.Fixtures;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.version.SemVer;

class ConchValidatorTest {

    @Test
    void requestEncodingWarningsDoNotBlockSave() {
        ValidationResult result = validate("""
                conch: encode_warn
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials: {}
                auth:
                  steps:
                    - request:
                        method: GET
                        path: /login
                        payload: nope
                  alive_check:
                    request: {method: GET, path: "/home#gone"}
                    expect_not_redirect: /login
                actions:
                  ping:
                    title: 查询
                    description: 用于校验测试的说明文字
                    output:
                      ok: {type: string, description: 结果}
                    examples:
                      - input: {}
                        output: {ok: yes}
                    notes: 注意
                    related: []
                    steps:
                      - request:
                          method: GET
                          path: /p
                          query:
                            q: "{{now | urlencode}}"
                            raw: pre%2Fpost
                          form:
                            f: "{{now | urlencode}}"
                            already: pre%2Fpost
                          attachment: nope
                      - request:
                          method: GET
                          url: "/next#frag"
                      - request:
                          method: GET
                          path: /form
                          query_style: form
                          query: {page: 1}
                """);
        assertThat(result.errors()).isEmpty();
        assertThat(result.warnings())
                .extracting(ValidationIssue::code, ValidationIssue::path, ValidationIssue::message)
                .containsExactlyInAnyOrder(
                        tuple(ValidationCodes.IGNORED_REQUEST_FIELD, "auth.steps[0].request.payload", "这个字段不会被发送"),
                        tuple(ValidationCodes.FRAGMENT_DROPPED, "auth.alive_check.request.path", "# 后面的内容不会发出去"),
                        tuple(ValidationCodes.DOUBLE_ENCODE, "actions.ping.steps[0].request.query.q",
                                "这个值用了 urlencode，发出去时会被再编码一次"),
                        tuple(ValidationCodes.PERCENT_ENCODED, "actions.ping.steps[0].request.query.raw",
                                "字面值里的百分号编码会被再编码一次。需要原样发送时，写进 path。"),
                        tuple(ValidationCodes.DOUBLE_ENCODE, "actions.ping.steps[0].request.form.f",
                                "这个值用了 urlencode，发出去时会被再编码一次"),
                        tuple(ValidationCodes.IGNORED_REQUEST_FIELD, "actions.ping.steps[0].request.attachment",
                                "这个字段不会被发送"),
                        tuple(ValidationCodes.FRAGMENT_DROPPED, "actions.ping.steps[1].request.url",
                                "# 后面的内容不会发出去"));
    }

    @Test
    void extractAndAssertShapeWarningsDoNotBlockSave() {
        ValidationResult result = validate("""
                conch: shape_warn
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials: {}
                auth:
                  steps:
                    - extract:
                        token: { optional: true }
                    - assert: { statu: "s3cret-value" }
                actions:
                  ping:
                    title: 查询
                    description: 用于校验测试的说明文字
                    input:
                      expected: { type: string, description: 期望状态 }
                      flag: { type: boolean, description: 是否可选 }
                    output:
                      ok: { type: string, description: 结果 }
                    examples:
                      - input: {}
                        output: { ok: yes }
                    notes: 注意
                    related: []
                    steps:
                      - extract:
                          name:
                            css: h1
                            jsonpath: $.name
                            typo: "s3cret-value"
                            optional: "s3cret-value"
                          bare: true
                          row:
                            css: tr
                            each:
                              id: { optional: 1 }
                              title: { css: td, extra: 1 }
                          bad_each:
                            css: h1
                            each: "s3cret-value"
                          word:
                            css: h1
                            optional: "true"
                      - assert:
                          status: "200"
                          header_exists: Content-Type
                      - assert:
                          status: "{{input.expected}}"
                      - assert:
                          status: [200, "201"]
                      - assert:
                          status: true
                      - assert:
                          status: []
                      - extract:
                          kept:
                            css: h1
                            attr: href
                            html: false
                            min: 1
                            optional: true
                            filter: trim
                            from: response
                            group: 1
                            each:
                              id: { css: td }
                      - assert: { status: 200 }
                      - assert: { status: [200, 201] }
                      - extract:
                          flag: { css: h1, optional: "{{input.flag}}" }
                """);
        assertThat(result.errors()).isEmpty();
        assertThat(result.warnings())
                .extracting(ValidationIssue::code, ValidationIssue::path, ValidationIssue::message)
                .containsExactlyInAnyOrder(
                        tuple(ValidationCodes.EXTRACT_SPEC, "auth.steps[0].extract.token",
                                "提取规格必须且只能有一种选择器"),
                        tuple(ValidationCodes.ASSERT_KEY, "auth.steps[1].assert.statu", "未知的 assert 键 statu"),
                        tuple(ValidationCodes.EXTRACT_SPEC, "actions.ping.steps[0].extract.name",
                                "提取规格必须且只能有一种选择器"),
                        tuple(ValidationCodes.EXTRACT_FIELD, "actions.ping.steps[0].extract.name.typo",
                                "未知的提取字段 typo"),
                        tuple(ValidationCodes.EXTRACT_OPTIONAL, "actions.ping.steps[0].extract.name.optional",
                                "optional 必须是 true 或 false"),
                        tuple(ValidationCodes.EXTRACT_SPEC, "actions.ping.steps[0].extract.bare", "提取规格必须是映射"),
                        tuple(ValidationCodes.EXTRACT_SPEC, "actions.ping.steps[0].extract.row.each.id",
                                "提取规格必须且只能有一种选择器"),
                        tuple(ValidationCodes.EXTRACT_OPTIONAL, "actions.ping.steps[0].extract.row.each.id.optional",
                                "optional 必须是 true 或 false"),
                        tuple(ValidationCodes.EXTRACT_FIELD, "actions.ping.steps[0].extract.row.each.title.extra",
                                "未知的提取字段 extra"),
                        tuple(ValidationCodes.EXTRACT_SPEC, "actions.ping.steps[0].extract.bad_each.each",
                                "each 必须是映射"),
                        tuple(ValidationCodes.EXTRACT_OPTIONAL, "actions.ping.steps[0].extract.word.optional",
                                "optional 必须是 true 或 false"),
                        tuple(ValidationCodes.ASSERT_STATUS, "actions.ping.steps[1].assert.status",
                                "status 要写数字，不要加引号"),
                        tuple(ValidationCodes.ASSERT_STATUS, "actions.ping.steps[3].assert.status[1]",
                                "status 要写数字，不要加引号"),
                        tuple(ValidationCodes.ASSERT_STATUS, "actions.ping.steps[4].assert.status", "status 要写数字"),
                        tuple(ValidationCodes.ASSERT_STATUS, "actions.ping.steps[5].assert.status", "status 要写数字"));
        assertThat(result.warnings())
                .extracting(ValidationIssue::message)
                .noneMatch(message -> message.contains("s3cret-value") || message.contains("201"));

        ValidationResult blocked = validate("""
                conch: shape_block
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials: {}
                actions:
                  ping:
                    title: 查询
                    description: 用于校验测试的说明文字
                    output:
                      ok: { type: string, description: 结果 }
                    examples:
                      - input: {}
                        output: { ok: yes }
                    notes: 注意
                    related: []
                    steps:
                      - assert: { statu: 200, status: "{{" }
                """);
        assertThat(blocked.errors()).extracting(ValidationIssue::code)
                .containsExactly(ValidationCodes.TEMPLATE_SYNTAX);
        assertThat(blocked.warnings()).extracting(ValidationIssue::code, ValidationIssue::message)
                .containsExactly(tuple(ValidationCodes.ASSERT_KEY, "未知的 assert 键 statu"));
    }

    @Test
    void invalidQueryStyleBlocksSave() {
        ValidationResult result = validate("""
                conch: encode_warn
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials: {}
                actions:
                  ping:
                    title: 查询
                    description: 用于校验测试的说明文字
                    output:
                      ok: {type: string, description: 结果}
                    examples:
                      - input: {}
                        output: {ok: yes}
                    notes: 注意
                    related: []
                    steps:
                      - request:
                          method: GET
                          path: /p
                          query_style: nope
                """);
        assertThat(result.errors())
                .extracting(ValidationIssue::code, ValidationIssue::path, ValidationIssue::message)
                .containsExactly(tuple(
                        ValidationCodes.QUERY_STYLE,
                        "actions.ping.steps[0].request.query_style",
                        "query_style 只允许 url 或 form"));
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void legacyOaHasNoErrorsAndWarnsWhenRelatedIsOmitted() {
        ValidationResult result = Fixtures.validate("legacy_oa_valid.yaml");
        assertThat(result.errors()).isEmpty();
        assertThat(result.warnings()).singleElement().satisfies(issue -> {
            assertThat(issue.code()).isEqualTo(ValidationCodes.MISSING_RELATED);
            assertThat(issue.path()).isEqualTo("actions.list_todo.related");
            assertThat(issue.message()).isEqualTo("缺少 related");
        });
    }

    @Test
    void explicitEmptyRelatedIsNotMissingForHttp() {
        String yaml = explicitEmptyRelatedYaml();
        assertThat(yaml).contains("    related: []\n");
        ValidationResult empty = validate(yaml);
        assertThat(empty.errors()).isEmpty();
        assertThat(empty.warnings()).extracting(ValidationIssue::code)
                .doesNotContain(ValidationCodes.MISSING_RELATED);
        assertThat(ConchParser.parse(yaml).actions().get("list_todo").related()).isEmpty();

        String omitted = yaml.replace("    related: []\n", "");
        assertThat(omitted).doesNotContain("related:");
        ValidationResult missing = validate(omitted);
        assertThat(missing.errors()).isEmpty();
        assertThat(missing.warnings()).singleElement().satisfies(issue -> {
            assertThat(issue.code()).isEqualTo(ValidationCodes.MISSING_RELATED);
            assertThat(issue.path()).isEqualTo("actions.list_todo.related");
            assertThat(issue.message()).isEqualTo("缺少 related");
        });
        assertThat(ConchParser.parse(omitted).actions().get("list_todo").related()).isNull();

        ValidationResult nulled = validate(yaml.replace("    related: []\n", "    related: null\n"));
        assertThat(nulled.errors()).isEmpty();
        assertThat(nulled.warnings()).extracting(ValidationIssue::code)
                .containsExactly(ValidationCodes.MISSING_RELATED);
        assertThat(nulled.warnings().get(0).message()).isEqualTo("缺少 related");
        assertThat(ConchParser.parse(yaml.replace("    related: []\n", "    related: null\n"))
                .actions().get("list_todo").related()).isNull();
    }

    @Test
    void explicitEmptyRelatedIsNotMissingForMcp() {
        ValidationResult empty = validate(mcpRelated("    related: []\n"));
        assertThat(empty.errors()).isEmpty();
        assertThat(empty.warnings()).extracting(ValidationIssue::code)
                .doesNotContain(ValidationCodes.MISSING_RELATED);
        assertThat(ConchParser.parse(mcpRelated("    related: []\n"))
                .actions().get("search_customer").related()).isEmpty();

        ValidationResult missing = validate(mcpRelated(""));
        assertThat(missing.errors()).isEmpty();
        assertThat(missing.warnings()).singleElement().satisfies(issue -> {
            assertThat(issue.code()).isEqualTo(ValidationCodes.MISSING_RELATED);
            assertThat(issue.path()).isEqualTo("actions.search_customer.related");
            assertThat(issue.message()).isEqualTo("缺少 related");
        });
        assertThat(ConchParser.parse(mcpRelated(""))
                .actions().get("search_customer").related()).isNull();

        ValidationResult nulled = validate(mcpRelated("    related: null\n"));
        assertThat(nulled.errors()).isEmpty();
        assertThat(nulled.warnings()).extracting(ValidationIssue::code)
                .containsExactly(ValidationCodes.MISSING_RELATED);

        ValidationResult unknown = validate(mcpRelated("    related: [approve]\n"));
        assertThat(unknown.errors()).isEmpty();
        assertThat(unknown.warnings()).singleElement().satisfies(issue -> {
            assertThat(issue.code()).isEqualTo(ValidationCodes.UNKNOWN_RELATED);
            assertThat(issue.path()).isEqualTo("actions.search_customer.related[0]");
            assertThat(issue.message()).isEqualTo("related 指向不存在的能力 approve");
        });
    }

    @Test
    void danglingRelatedStaysAWarning() {
        ValidationResult result = ConchValidator.validate(ConchParser.parse("""
                conch: legacy_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials: {}
                actions:
                  list_todo:
                    title: 查询
                    description: 用于校验测试的说明文字
                    input:
                      page: { type: integer, description: 页码 }
                    output:
                      items: { type: string, description: 结果 }
                    examples:
                      - input: { page: 1 }
                        output: { items: ok }
                    notes: 注意
                    related: [approve, list_done]
                """), ConchValidator.Context.of(null));
        assertThat(result.errors()).isEmpty();
        assertThat(result.warnings()).extracting(ValidationIssue::code)
                .containsExactly(ValidationCodes.UNKNOWN_RELATED, ValidationCodes.UNKNOWN_RELATED);
        assertThat(result.warnings()).extracting(ValidationIssue::path)
                .containsExactly("actions.list_todo.related[0]", "actions.list_todo.related[1]");
        assertThat(result.warnings()).extracting(ValidationIssue::message)
                .containsExactly("related 指向不存在的能力 approve", "related 指向不存在的能力 list_done");
    }

    @Test
    void vagueDescriptionsWarnWithoutBlockingSave() {
        ValidationResult result = ConchValidator.validate(ConchParser.parse("""
                conch: sample_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: http://127.0.0.1:8080
                title: 集团 OA
                description: 集团 oa
                credentials: {}
                actions:
                  list_todo:
                    title: 查询待办
                    description: 待办。
                    input: {}
                    output:
                      items: { type: string, description: 结果 }
                    examples:
                      - input: {}
                        output: { items: ok }
                    notes: 注意
                    related: []
                  list_done:
                    title: 查询已办
                    description: 查询已办列表
                    input: {}
                    output:
                      items: { type: string, description: 结果 }
                    examples:
                      - input: {}
                        output: { items: ok }
                    notes: 注意
                    related: []
                """), ConchValidator.Context.of(null));
        assertThat(result.errors()).isEmpty();
        assertThat(result.warnings()).extracting(ValidationIssue::code, ValidationIssue::path)
                .containsExactly(
                        tuple(ValidationCodes.VAGUE_DESCRIPTION, "description"),
                        tuple(ValidationCodes.VAGUE_DESCRIPTION, "actions.list_todo.description"));
        assertThat(result.warnings()).extracting(ValidationIssue::message)
                .containsExactly(
                        "description 和 title 相同；其它 AI 靠它判断该不该用，请写清能做什么、用户平时怎么称呼",
                        "description 不足 6 个字；其它 AI 靠它判断该不该用，请写清能做什么、用户平时怎么称呼");
    }

    @Test
    void readOnlyTogetherWithDestructiveWarnsWithoutBlockingSave() {
        String yaml = """
                conch: sample_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: http://127.0.0.1:8080
                title: 集团 OA
                description: 集团办公系统的待办查询
                credentials: {}
                actions:
                  list_todo:
                    title: 查询待办
                    description: 查询当前用户的待办列表
                    mcp: %s
                    input: {}
                    output:
                      items: { type: string, description: 结果 }
                    examples:
                      - input: {}
                        output: { items: ok }
                    notes: 注意
                    related: []
                """;
        ValidationResult both = ConchValidator.validate(
                ConchParser.parse(yaml.formatted("{read_only: true, destructive: true}")),
                ConchValidator.Context.of(null));
        assertThat(both.errors()).isEmpty();
        assertThat(both.warnings()).extracting(ValidationIssue::code, ValidationIssue::path)
                .containsExactly(tuple(ValidationCodes.READ_ONLY_DESTRUCTIVE, "actions.list_todo.mcp"));
        assertThat(ConchParser.parse(yaml.formatted("{read_only: true, destructive: true}"))
                .actions().get("list_todo").kind()).isEqualTo(CapabilityKind.SENSITIVE);

        for (String mcp : List.of("{read_only: true}", "{read_only: false}", "{read_only: false, destructive: true}")) {
            assertThat(ConchValidator.validate(ConchParser.parse(yaml.formatted(mcp)), ConchValidator.Context.of(null))
                    .warnings()).as(mcp).isEmpty();
        }
        assertThat(ConchParser.parse(yaml.formatted("{read_only: true}")).actions().get("list_todo").kind())
                .isEqualTo(CapabilityKind.READ);
        assertThat(ConchParser.parse(yaml.formatted("{read_only: false}")).actions().get("list_todo").kind())
                .isEqualTo(CapabilityKind.WRITE);
    }

    /** HTTP 包不写 destructive 就是普通写：步骤里有 DELETE 时提醒作者表态，写了 true 或 false 都不再提示。 */
    @Test
    void deleteRequestWithoutDestructiveWarnsUntilTheAuthorDecides() {
        String yaml = """
                conch: sample_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.9.0
                base_url: http://127.0.0.1:8080
                title: 集团 OA
                description: 集团办公系统的待办管理
                credentials: {}
                actions:
                  remove_todo:
                    title: 删除待办
                    description: 按编号删除一条待办
                    %s
                    input:
                      id: { type: string, description: 待办编号 }
                    steps:
                      - request: { method: GET, path: "/todo/{{input.id}}" }
                      - if:
                          status: 200
                          then:
                            - request: { method: %s, path: "/todo/{{input.id}}" }
                    output:
                      ok: { type: string, description: 结果 }
                    examples:
                      - input: { id: "1" }
                        output: { ok: ok }
                    notes: 注意
                    related: []
                """;
        for (String mcp : List.of("", "mcp: {expose: true}", "mcp: {read_only: false}")) {
            for (String method : List.of("DELETE", "delete")) {
                ValidationResult result = ConchValidator.validate(
                        ConchParser.parse(yaml.formatted(mcp, method)), ConchValidator.Context.of(null));
                assertThat(result.errors()).as(mcp).isEmpty();
                assertThat(result.warnings()).as(mcp).extracting(ValidationIssue::code, ValidationIssue::path)
                        .containsExactly(tuple(ValidationCodes.UNMARKED_DELETE, "actions.remove_todo.mcp"));
                assertThat(result.warnings().get(0).message()).contains("mcp.destructive: true", "mcp.destructive: false");
            }
        }
        for (String mcp : List.of("mcp: {destructive: true}", "mcp: {destructive: false}", "mcp: {read_only: true}")) {
            assertThat(ConchValidator.validate(
                    ConchParser.parse(yaml.formatted(mcp, "DELETE")), ConchValidator.Context.of(null)).warnings())
                    .as(mcp).isEmpty();
        }
        assertThat(ConchValidator.validate(
                ConchParser.parse(yaml.formatted("", "POST")), ConchValidator.Context.of(null)).warnings()).isEmpty();
    }

    @Test
    void httpActionWithConfirmIsRejected() {
        assertThatThrownBy(() -> ConchParser.parse("""
                conch: sample_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: http://127.0.0.1:8080
                title: 集团 OA
                description: 集团办公系统
                credentials: {}
                actions:
                  list_todo:
                    title: 查询待办
                    description: 查询当前用户的待办列表
                    confirm: true
                    input: {}
                """)).hasMessageContaining(ConchParser.CONFIRM_REMOVED);
    }

    @Test
    void rejectsTheIllegalFixtures() {
        assertThat(codes(Fixtures.validate("missing_description.yaml")))
                .containsExactly(ValidationCodes.MISSING_DESCRIPTION);
        assertThat(Fixtures.validate("missing_description.yaml").errors().get(0).path())
                .isEqualTo("actions.list_todo.description");

        ValidationResult mapping = Fixtures.validate("mapping_output.yaml");
        assertThat(codes(mapping)).containsExactly(ValidationCodes.MISSING_DESCRIPTION);
        assertThat(mapping.errors().get(0).path()).isEqualTo("actions.list_todo.output.items");

        ValidationResult plaintext = Fixtures.validate("plaintext_password.yaml");
        assertThat(codes(plaintext)).containsExactly(ValidationCodes.PLAINTEXT_CREDENTIAL);
        assertThat(plaintext.errors().get(0).message())
                .startsWith("疑似明文凭证。")
                .contains("credentials")
                .contains("config")
                .contains("default");
        assertThat(plaintext.errors().get(0).path()).isEqualTo("auth.steps[2].request.form.password");

        ValidationResult undeclared = Fixtures.validate("undeclared_credential.yaml");
        assertThat(codes(undeclared)).containsExactly(ValidationCodes.UNDECLARED_CREDENTIAL);
        assertThat(undeclared.errors().get(0).path()).isEqualTo("auth.steps[2].request.form.username");
        assertThat(undeclared.errors().get(0).message()).contains("token");

        ValidationResult unknown = Fixtures.validate("unknown_step.yaml");
        assertThat(codes(unknown)).containsExactly(ValidationCodes.UNSUPPORTED_STEP);
        assertThat(unknown.errors().get(0).path()).isEqualTo("actions.list_todo.steps[1]");
    }

    @Test
    void section54MappingOutputCannotBePublished() {
        ValidationResult result = ConchValidator.validate(ConchParser.parse("""
                connector: legacy_oa
                version: 1.0.0
                driver: http
                min_agent_version: 1.0.0
                base_url: "http://oa.intranet.local"
                auth:
                  steps:
                    - request: { method: GET, path: /login.aspx }
                actions:
                  list_todo:
                    description: 查询待办列表，用于校验测试
                    input:
                      page: { type: integer, default: 1 }
                    output:
                      items: "{{items}}"
                    idempotent: true
                """), ConchValidator.Context.of(null));
        assertThat(codes(result)).contains(
                ValidationCodes.MISSING_TITLE,
                ValidationCodes.MISSING_DESCRIPTION,
                ValidationCodes.MISSING_CREDENTIALS,
                ValidationCodes.MISSING_EXAMPLES);
        assertThat(result.errors()).anyMatch(issue ->
                issue.path().equals("actions.list_todo.output.items")
                        && issue.code().equals(ValidationCodes.MISSING_DESCRIPTION));
    }

    @Test
    void checksNamesDriverCredentialsVersionAndMetadata() {
        ConchDoc doc = ConchParser.parse("""
                conch: A
                version: 2.0.0
                driver: browser
                min_crab_version: 1.2.0
                credentials:
                  username: { type: text, required: false }
                actions:
                  Bad:
                    input:
                      page: { type: integer }
                    output: {}
                    steps:
                      - script: { source: "1" }
                """);
        ValidationResult result = ConchValidator.validate(doc, ConchValidator.Context.of(SemVer.parse("1.0.0")));
        assertThat(codes(result)).contains(
                ValidationCodes.CONCH_NAME,
                ValidationCodes.DRIVER,
                ValidationCodes.MISSING_TITLE,
                ValidationCodes.MISSING_DESCRIPTION,
                ValidationCodes.MIN_CRAB_VERSION,
                ValidationCodes.ACTION_NAME,
                ValidationCodes.MISSING_OUTPUT,
                ValidationCodes.MISSING_EXAMPLES);
        assertThat(result.warnings()).extracting(ValidationIssue::code)
                .contains(ValidationCodes.MISSING_NOTES, ValidationCodes.MISSING_RELATED);
        assertThat(result.warnings()).anyMatch(issue ->
                ValidationCodes.MISSING_NOTES.equals(issue.code())
                        && issue.message().contains("MCP")
                        && issue.message().contains("manual"));
        assertThat(result.errors()).anyMatch(issue -> issue.path().equals("actions.Bad.input.page"));

        ValidationResult sameVersion = ConchValidator.validate(
                withVersion(doc, "1.0.0"),
                ConchValidator.Context.of(SemVer.parse("1.0.0")));
        assertThat(codes(sameVersion)).doesNotContain(ValidationCodes.MIN_CRAB_VERSION);

        ValidationResult skipped = ConchValidator.validate(doc, ConchValidator.Context.of(null));
        assertThat(codes(skipped)).doesNotContain(ValidationCodes.MIN_CRAB_VERSION);

        ValidationResult prerelease = ConchValidator.validate(
                ConchParser.parse(minimal("conch: ab\ndriver: http\nmin_crab_version: 1.0.0")),
                ConchValidator.Context.of(SemVer.parse("1.0.0-rc.1")));
        assertThat(codes(prerelease)).contains(ValidationCodes.MIN_CRAB_VERSION);
    }

    @Test
    void plaintextHeuristicSkipsTemplatesExtractNamesAndEmptyValues() {
        ValidationResult result = ConchValidator.validate(ConchParser.parse("""
                conch: legacy_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials:
                  password: { type: secret, required: true }
                actions:
                  list_todo:
                    title: 查询
                    description: 用于校验测试的说明文字
                    input:
                      page: { type: integer, description: 页码 }
                      token: { type: string, description: 令牌 }
                    output:
                      items: { type: string, description: 结果 }
                    examples:
                      - input: { page: "{{credential.not_declared}}" }
                        output: { items: x }
                    notes: 注意
                    related: [list_todo]
                    steps:
                      - extract:
                          password: "variable-name-not-a-value"
                          row:
                            css: "td"
                            token: "literal-token"
                      - request:
                          form:
                            Password: "{{credential.password}}"
                            api_key: ""
                            apiKey: "{{input.token}}"
                            secret: "literal-secret"
                """), ConchValidator.Context.of(null));
        assertThat(result.errors()).extracting(ValidationIssue::path).containsExactly(
                "actions.list_todo.steps[0].extract.row.token",
                "actions.list_todo.steps[1].request.form.secret");
        assertThat(result.errors()).extracting(ValidationIssue::code)
                .containsOnly(ValidationCodes.PLAINTEXT_CREDENTIAL);
    }

    @Test
    void plaintextCoversNumbersHeadersAndSkipsExtractSelectors() {
        ValidationResult result = ConchValidator.validate(ConchParser.parse("""
                conch: legacy_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials:
                  password: { type: secret, required: true }
                actions:
                  list_todo:
                    title: 查询
                    description: 用于校验测试的说明文字
                    input:
                      page: { type: integer, description: 页码 }
                    output:
                      items: { type: string, description: 结果 }
                    examples:
                      - input: { page: 1 }
                        output: { items: ok }
                    notes: 注意
                    related: [list_todo]
                    steps:
                      - request:
                          headers:
                            Authorization: "Basic xxx"
                            Cookie: "sid=1"
                          form:
                            password: 123456
                            token_enabled: true
                      - extract:
                          css: "div.password"
                          attr: "data-token"
                          row:
                            css: "#id"
                            attr: "href"
                            authorization: "Bearer literal"
                      - assert: { cookie_exists: ASP.NET_SessionId }
                """), ConchValidator.Context.of(null));
        assertThat(result.errors()).extracting(ValidationIssue::path).containsExactly(
                "actions.list_todo.steps[0].request.headers.Authorization",
                "actions.list_todo.steps[0].request.headers.Cookie",
                "actions.list_todo.steps[0].request.form.password",
                "actions.list_todo.steps[1].extract.row.authorization");
        assertThat(result.errors()).extracting(ValidationIssue::code)
                .containsOnly(ValidationCodes.PLAINTEXT_CREDENTIAL);
    }

    @Test
    void assertExistenceKeysAreNamesButCookiePrefixesElsewhereAreSecrets() {
        ValidationResult result = ConchValidator.validate(ConchParser.parse(referencing("""
                - assert:
                    cookie_exists: ASP.NET_SessionId
                    header_exists: X-Request-Id
                - request:
                    headers:
                      cookie_value: "abc"
                      authorization_token: "Bearer literal"
                    form:
                      cookie_exists: "not-a-name-here"
                """)), ConchValidator.Context.of(null));
        assertThat(result.errors()).extracting(ValidationIssue::path).containsExactly(
                "actions.list_todo.steps[1].request.headers.cookie_value",
                "actions.list_todo.steps[1].request.headers.authorization_token",
                "actions.list_todo.steps[1].request.form.cookie_exists");
        assertThat(result.errors()).extracting(ValidationIssue::code)
                .containsOnly(ValidationCodes.PLAINTEXT_CREDENTIAL);
    }

    @Test
    void outputTemplateMustNotReferenceCredentials() {
        ValidationResult leaked = ConchValidator.validate(ConchParser.parse(conchWithOutput("""
                      items:
                        type: string
                        description: 结果
                        value: "{{credential.password}}"
                """)), ConchValidator.Context.of(null));
        assertThat(leaked.errors()).extracting(ValidationIssue::code)
                .containsExactly(ValidationCodes.CREDENTIAL_IN_OUTPUT);
        assertThat(leaked.errors().get(0).path()).isEqualTo("actions.list_todo.output.items");

        ValidationResult viaDefault = ConchValidator.validate(ConchParser.parse(conchWithOutput("""
                      token:
                        type: string
                        description: 令牌
                        value: "id={{input.page | default(credential.password)}}"
                """)), ConchValidator.Context.of(null));
        assertThat(viaDefault.errors()).extracting(ValidationIssue::path)
                .containsExactly("actions.list_todo.output.token");

        ValidationResult allowed = ConchValidator.validate(ConchParser.parse(conchWithOutput("""
                      items:
                        type: string
                        description: 结果
                        value: "{{config.base_url}}"
                """)), ConchValidator.Context.of(null));
        assertThat(allowed.errors()).isEmpty();
    }

    @Test
    void rejectsConfigSecretAndAllowsCredentialSecret() {
        ValidationResult rejected = ConchValidator.validate(ConchParser.parse("""
                conch: legacy_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials:
                  password: { type: secret, required: true }
                config:
                  access_value: { type: secret, label: Access value }
                  page_size: { type: text, default: "20" }
                actions:
                  list_todo:
                    title: 查询
                    description: 用于校验测试的说明文字
                    input:
                      page: { type: integer, description: 页码 }
                    output:
                      items: { type: string, description: 结果 }
                    examples:
                      - input: { page: 1 }
                        output: { items: ok }
                    notes: 注意
                    related: [list_todo]
                    steps:
                      - request: { path: "{{credential.password}}" }
                """), ConchValidator.Context.of(null));
        assertThat(rejected.errors())
                .filteredOn(issue -> issue.code().equals(ValidationCodes.CONFIG_SECRET))
                .singleElement()
                .satisfies(issue -> {
                    assertThat(issue.path()).isEqualTo("config.access_value.type");
                    assertThat(issue.message()).isEqualTo("秘密要放在 credentials");
                });
        assertThat(rejected.warnings()).extracting(ValidationIssue::code)
                .doesNotContain(ValidationCodes.CONFIG_SECRET);

        ValidationResult credentialsOnly = ConchValidator.validate(ConchParser.parse("""
                conch: legacy_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials:
                  password: { type: secret, required: true }
                config:
                  page_size: { type: text, default: "20" }
                actions:
                  list_todo:
                    title: 查询
                    description: 用于校验测试的说明文字
                    input:
                      page: { type: integer, description: 页码 }
                    output:
                      items: { type: string, description: 结果 }
                    examples:
                      - input: { page: 1 }
                        output: { items: ok }
                    notes: 注意
                    related: [list_todo]
                    steps:
                      - request: { path: "{{credential.password}}" }
                """), ConchValidator.Context.of(null));
        assertThat(codes(credentialsOnly)).doesNotContain(ValidationCodes.CONFIG_SECRET);
        assertThat(credentialsOnly.errors()).isEmpty();
    }

    @Test
    void configBaseUrlIsAllowedWithoutADeclaration() {
        ValidationResult allowed = ConchValidator.validate(ConchParser.parse(referencing("""
                - request: { path: "{{config.base_url}}/home" }
                """)), ConchValidator.Context.of(null));
        assertThat(codes(allowed)).doesNotContain(ValidationCodes.UNDECLARED_CONFIG);

        ValidationResult missing = ConchValidator.validate(ConchParser.parse(referencing("""
                - request: { path: "{{config.page_size | default('20')}}" }
                """)), ConchValidator.Context.of(null));
        assertThat(missing.errors()).anyMatch(issue ->
                issue.code().equals(ValidationCodes.UNDECLARED_CONFIG) && issue.message().contains("page_size"));
    }

    @Test
    void scriptCodeIsLiteralAndBounded() {
        ValidationResult literal = ConchValidator.validate(ConchParser.parse(referencing("""
                - script:
                    code: |
                      var raw = "{{credential.not_a_field}}";
                      return { raw: raw };
                    timeout_ms: 5000
                """)), ConchValidator.Context.of(null));
        assertThat(literal.errors()).isEmpty();

        ValidationResult missing = ConchValidator.validate(ConchParser.parse(referencing("""
                - script: { into: value }
                """)), ConchValidator.Context.of(null));
        assertThat(missing.errors()).anyMatch(issue ->
                issue.code().equals(ValidationCodes.SCRIPT_STEP) && issue.path().endsWith(".code"));

        ValidationResult timeout = ConchValidator.validate(ConchParser.parse(referencing("""
                - script: { code: "return { ok: 1 };", timeout_ms: 5001 }
                """)), ConchValidator.Context.of(null));
        assertThat(timeout.errors()).anyMatch(issue ->
                issue.code().equals(ValidationCodes.SCRIPT_STEP)
                        && issue.path().endsWith(".timeout_ms")
                        && !issue.message().contains("5001"));

        String bulky = "a".repeat(64 * 1024 + 1);
        ValidationResult oversized = ConchValidator.validate(ConchParser.parse(referencing("""
                - script: { code: "%s" }
                """.formatted(bulky))), ConchValidator.Context.of(null));
        assertThat(oversized.errors()).anyMatch(issue ->
                issue.code().equals(ValidationCodes.SCRIPT_STEP)
                        && issue.message().equals("脚本源码超过 64KB")
                        && !issue.message().contains("aaa"));
    }

    @Test
    void customStepTypesAndTemplateSyntax() {
        ConchDoc doc = ConchParser.parse(referencing("""
                - browse: { url: /x }
                """));
        ValidationResult custom = ConchValidator.validate(
                doc, ConchValidator.Context.of(null, Set.of("browse")));
        assertThat(codes(custom)).doesNotContain(ValidationCodes.UNSUPPORTED_STEP);

        ValidationResult broken = ConchValidator.validate(ConchParser.parse(referencing("""
                - request: { path: "{{input.page" }
                """)), ConchValidator.Context.of(null));
        assertThat(codes(broken)).contains(ValidationCodes.TEMPLATE_SYNTAX);
    }

    @Test
    void developerPackageNameIsReserved() {
        ValidationResult result = ConchValidator.validate(
                ConchParser.parse(named(ConchValidator.DEV_CONCH, "list_todo")), ConchValidator.Context.of(null));
        assertThat(codes(result)).contains(ValidationCodes.CONCH_NAME);
        assertThat(codes(ConchValidator.validate(
                ConchParser.parse(named("hermit_dev2", "list_todo")), ConchValidator.Context.of(null))))
                .doesNotContain(ValidationCodes.CONCH_NAME);
    }

    @Test
    void nameLengthBoundaries() {
        assertThat(codes(ConchValidator.validate(
                ConchParser.parse(named("ab", "list_todo")), ConchValidator.Context.of(null))))
                .doesNotContain(ValidationCodes.CONCH_NAME, ValidationCodes.ACTION_NAME);
        String max = "a" + "b".repeat(63);
        assertThat(max).hasSize(64);
        assertThat(codes(ConchValidator.validate(
                ConchParser.parse(named(max, max)), ConchValidator.Context.of(null))))
                .doesNotContain(ValidationCodes.CONCH_NAME, ValidationCodes.ACTION_NAME);
        assertThat(codes(ConchValidator.validate(
                ConchParser.parse(named("a", "list-todo")), ConchValidator.Context.of(null))))
                .contains(ValidationCodes.CONCH_NAME, ValidationCodes.ACTION_NAME);
    }

    private static ConchDoc withVersion(ConchDoc ignored, String min) {
        return ConchParser.parse(minimal("min_crab_version: " + min + "\nconch: A\ndriver: browser"));
    }

    private static String minimal(String extra) {
        return """
                version: 1.0.0
                credentials: {}
                actions: {}
                """ + extra + "\n";
    }

    private static String named(String conch, String action) {
        return """
                conch: %s
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials: {}
                actions:
                  %s:
                    title: 标题
                    description: 用于校验测试的说明文字
                    input:
                      page: { type: integer, description: 页码 }
                    output:
                      items: { type: string, description: 结果 }
                    examples:
                      - input: { page: 1 }
                        output: { items: ok }
                    notes: 注意
                    related: [%s]
                """.formatted(conch, action, action);
    }

    private static String conchWithOutput(String output) {
        String base = """
                conch: legacy_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials:
                  password: { type: secret, required: true }
                actions:
                  list_todo:
                    title: 查询
                    description: 用于校验测试的说明文字
                    input:
                      page: { type: integer, description: 页码 }
                    examples:
                      - input: { page: 1 }
                        output: { items: ok }
                    notes: 注意
                    related: [list_todo]
                    steps:
                      - request: { path: "{{credential.password}}" }
                    output:
                """.stripIndent();
        String indented = output.stripIndent().stripTrailing().replace("\n", "\n      ");
        return base + "      " + indented + "\n";
    }

    @Test
    void undeclaredVariablesFailAndDeclaredOnesStillPass() {
        ValidationResult missing = ConchValidator.validate(ConchParser.parse("""
                conch: legacy_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials:
                  password: { type: secret, required: true }
                actions:
                  list_todo:
                    title: 查询
                    description: 用于校验测试的说明文字
                    input:
                      page: { type: integer, description: 页码 }
                    output:
                      items: { type: string, description: 结果 }
                    examples:
                      - input: { page: 1 }
                        output: { items: ok }
                    notes: 注意
                    related: [list_todo]
                    steps:
                      - request:
                          method: GET
                          path: "/{{vars.token}}"
                          headers:
                            X-A: "{{token}}"
                          query:
                            q: "{{auth.token}}"
                """), ConchValidator.Context.of(null));
        assertThat(missing.errors()).extracting(ValidationIssue::message).containsExactly(
                "引用了未定义的变量 vars.token。",
                "引用了未定义的变量 token。",
                "引用了未定义的变量 auth.token。");
        assertThat(missing.errors()).extracting(ValidationIssue::code)
                .containsOnly(ValidationCodes.UNDECLARED_VARIABLE);
        assertThat(missing.errors()).extracting(ValidationIssue::path).containsExactly(
                "actions.list_todo.steps[0].request.path",
                "actions.list_todo.steps[0].request.headers.X-A",
                "actions.list_todo.steps[0].request.query.q");

        ValidationResult declared = ConchValidator.validate(ConchParser.parse("""
                conch: legacy_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials:
                  password: { type: secret, required: true, label: 密码 }
                auth:
                  steps:
                    - extract:
                        viewstate: { jsonpath: $.view }
                    - request:
                        method: POST
                        path: /login
                        form:
                          state: "{{viewstate}}"
                          password: "{{credential.password}}"
                actions:
                  list_todo:
                    title: 查询
                    description: 用于校验测试的说明文字
                    input:
                      page: { type: integer, description: 页码 }
                    output:
                      items: { type: string, description: 结果 }
                    examples:
                      - input: { page: 1 }
                        output: { items: ok }
                    notes: 注意
                    related: [list_todo]
                    steps:
                      - request:
                          method: GET
                          path: /items
                          query: { p: "{{input.page}}" }
                      - extract:
                          items: { jsonpath: $.items }
                      - request:
                          method: GET
                          path: "/item/{{items}}"
                """), ConchValidator.Context.of(null));
        assertThat(declared.errors()).isEmpty();

        ValidationResult loginOnly = ConchValidator.validate(ConchParser.parse("""
                conch: legacy_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials:
                  password: { type: secret, required: true, label: 密码 }
                auth:
                  steps:
                    - extract:
                        token: { jsonpath: $.token }
                actions:
                  list_todo:
                    title: 查询
                    description: 用于校验测试的说明文字
                    output:
                      items: { type: string, description: 结果, value: ok }
                    examples:
                      - input: {}
                        output: { items: ok }
                    notes: 注意
                    related: [list_todo]
                    steps:
                      - request:
                          method: GET
                          path: "/{{token}}"
                      - request:
                          method: GET
                          path: "/{{token | default('')}}"
                      - request:
                          method: GET
                          path: "/{{missing | default('')}}"
                      - request:
                          method: GET
                          path: "/{{credential.absent | default('')}}"
                """), ConchValidator.Context.of(null));
        assertThat(loginOnly.errors()).extracting(ValidationIssue::message).containsExactly(
                "能力不能引用登录步骤里的变量。",
                "引用了未声明的凭证 absent");
        assertThat(loginOnly.errors()).extracting(ValidationIssue::code).containsExactly(
                ValidationCodes.UNDECLARED_VARIABLE,
                ValidationCodes.UNDECLARED_CREDENTIAL);
        assertThat(loginOnly.errors()).extracting(ValidationIssue::message)
                .noneMatch(message -> message.toString().contains("default"));
        assertThat(loginOnly.warnings()).extracting(ValidationIssue::message).contains(
                "能力引用登录步骤变量，运行时为空串；请改用 {{login.token}}，固定令牌才声明成凭证");
        assertThat(loginOnly.warnings()).extracting(ValidationIssue::code)
                .filteredOn(ValidationCodes.LOGIN_VARIABLE_EMPTY::equals)
                .hasSize(1);
    }

    @Test
    void undeclaredInputFieldsFailWithLineAndFieldAndDeclaredDefaultsStay() {
        String yaml = """
                conch: legacy_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials:
                  password: { type: secret, required: true }
                actions:
                  list_todo:
                    title: 查询
                    description: 用于校验测试的说明文字
                    input:
                      page: { type: integer, description: 页码, default: "{{input.other}}" }
                    output:
                      items: { type: string, description: 结果, value: "{{input.page}}" }
                    examples:
                      - input: { page: 1, extra: 2 }
                        output: { items: ok }
                    notes: 注意
                    related: [list_todo]
                    steps:
                      - set:
                          name: ready
                      - request:
                          method: GET
                          path: "/{{name | default('x')}}"
                          query:
                            q: "{{input.missing}}"
                            p: "{{input.page | default(1)}}"
                            d: "{{input.missing | default('')}}"
                            kept: "{{name | default(input.missing)}}"
                            z: "{{absent | default('ok')}}"
                """;
        ValidationResult result = ConchValidator.validate(
                ConchParser.parse(yaml), ConchValidator.Context.of(null));
        assertThat(result.errors()).extracting(ValidationIssue::code)
                .containsOnly(ValidationCodes.UNDECLARED_INPUT);
        assertThat(result.errors()).extracting(ValidationIssue::message).containsExactly(
                "引用了未声明的输入字段 other",
                "引用了未声明的输入字段 missing",
                "引用了未声明的输入字段 missing",
                "引用了未声明的输入字段 missing");
        assertThat(result.errors()).extracting(ValidationIssue::path).containsExactly(
                "actions.list_todo.input.page.default",
                "actions.list_todo.steps[1].request.query.q",
                "actions.list_todo.steps[1].request.query.d",
                "actions.list_todo.steps[1].request.query.kept");
        assertThat(result.errors()).extracting(ValidationIssue::message)
                .noneMatch(message -> message.toString().contains("name") || message.toString().contains("page"));
        assertThat(result.errors()).extracting(ValidationIssue::path)
                .noneMatch(path -> path.toString().contains("examples"));

        String[] lines = yaml.split("\n", -1);
        java.util.List<ValidationIssue> located = IssueLines.locate(yaml, result.errors());
        assertThat(located).extracting(ValidationIssue::line).doesNotContainNull();
        for (ValidationIssue issue : located) {
            String field = issue.message().substring("引用了未声明的输入字段 ".length());
            assertThat(lines[issue.line() - 1]).contains("input." + field);
        }
    }

    @Test
    void authInputFieldMustBeDeclaredOnEveryAction() {
        ValidationResult shared = ConchValidator.validate(ConchParser.parse(authUsing("page", true)),
                ConchValidator.Context.of(null));
        assertThat(shared.errors()).isEmpty();

        ValidationResult missing = ConchValidator.validate(ConchParser.parse(authUsing("page", false)),
                ConchValidator.Context.of(null));
        assertThat(missing.errors()).filteredOn(issue -> ValidationCodes.UNDECLARED_INPUT.equals(issue.code()))
                .singleElement()
                .satisfies(issue -> {
                    assertThat(issue.path()).isEqualTo("auth.steps[2].request.path");
                    assertThat(issue.message()).isEqualTo("引用了未声明的输入字段 page");
                });
        assertThat(missing.errors()).extracting(ValidationIssue::message)
                .noneMatch(message -> message.toString().contains("name"));
    }

    private static String authUsing(String field, boolean secondDeclares) {
        String secondInput = secondDeclares
                ? field + ": { type: string, description: 字段 }"
                : "other: { type: string, description: 其它 }";
        return """
                conch: legacy_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials: {}
                auth:
                  steps:
                    - set:
                        name: ready
                    - request:
                        method: GET
                        path: "/{{name | default('ok')}}"
                    - request:
                        method: GET
                        path: "/{{input.%s}}"
                actions:
                  first:
                    title: 甲
                    description: 用于校验测试的说明文字
                    input:
                      %s: { type: string, description: 字段 }
                    output:
                      items: { type: string, description: 结果, value: ok }
                    examples:
                      - input: { %s: a }
                        output: { items: ok }
                    notes: 注意
                    related: []
                  second:
                    title: 乙
                    description: 用于校验测试的说明文字
                    input:
                      %s
                    output:
                      items: { type: string, description: 结果, value: ok }
                    examples:
                      - input: {}
                        output: { items: ok }
                    notes: 注意
                    related: []
                """.formatted(field, field, field, secondInput);
    }

    private static String referencing(String steps) {
        String base = """
                conch: legacy_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials: {}
                actions:
                  list_todo:
                    title: 查询
                    description: 用于校验测试的说明文字
                    input:
                      page: { type: integer, description: 页码 }
                    output:
                      items: { type: string, description: 结果 }
                    examples:
                      - input: { page: 1 }
                        output: { items: ok }
                    notes: 注意
                    related: [list_todo]
                    steps:
                """.stripIndent();
        String indented = steps.stripIndent().stripTrailing().replace("\n", "\n      ");
        return base + "      " + indented + "\n";
    }

    @Test
    void literalHostnamesAreRejectedAndSingleLabelHttpsIsOnlyAWarning() {
        ValidationResult underscore = validate("""
                conch: host_lab
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                base_url: http://my_host.corp/a
                credentials: {}
                actions:
                  ping:
                    title: 查询
                    description: 用于校验测试的说明文字
                    output:
                      ok: {type: string, description: 结果}
                    examples:
                      - input: {}
                        output: {ok: yes}
                    notes: 注意
                    related: []
                    steps:
                      - request: {method: GET, path: /p}
                """);
        assertThat(underscore.errors())
                .extracting(ValidationIssue::code, ValidationIssue::path, ValidationIssue::message)
                .contains(tuple(
                        ValidationCodes.HOSTNAME,
                        "base_url",
                        "主机名 my_host.corp 含下划线，Java 客户端无法连接；请改用 IP 或 DNS 别名"));

        ValidationResult idn = validate("""
                conch: host_lab
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                base_url: https://例子.测试/
                credentials: {}
                actions:
                  ping:
                    title: 查询
                    description: 用于校验测试的说明文字
                    output:
                      ok: {type: string, description: 结果}
                    examples:
                      - input: {}
                        output: {ok: yes}
                    notes: 注意
                    related: []
                    steps:
                      - request: {method: GET, path: /p}
                """);
        assertThat(idn.errors()).anyMatch(issue ->
                issue.code().equals(ValidationCodes.HOSTNAME)
                        && issue.path().equals("base_url")
                        && issue.message().contains("xn--fsqu00a.xn--0zwm56d"));

        ValidationResult single = validate("""
                conch: host_lab
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                base_url: https://hr/
                credentials: {}
                config:
                  host: {type: text, default: hr}
                  base_url: {type: url, default: "http://oa.intranet.local"}
                auth:
                  steps:
                    - request: {method: GET, url: "http://{{config.host}}/login"}
                  alive_check:
                    request: {method: GET, path: "https://hr./health"}
                actions:
                  ping:
                    title: 查询
                    description: 用于校验测试的说明文字
                    output:
                      ok: {type: string, description: 结果}
                    examples:
                      - input: {}
                        output: {ok: yes}
                    notes: 注意
                    related: []
                    steps:
                      - request: {method: GET, url: "http://%E4%BE%8B%E5%AD%90.%E6%B5%8B%E8%AF%95/p"}
                """);
        assertThat(single.errors())
                .extracting(ValidationIssue::code, ValidationIssue::path)
                .contains(tuple(ValidationCodes.HOSTNAME, "actions.ping.steps[0].request.url"));
        assertThat(single.warnings())
                .extracting(ValidationIssue::code, ValidationIssue::path, ValidationIssue::message)
                .contains(
                        tuple(ValidationCodes.SINGLE_LABEL_HOST, "base_url",
                                "单标签主机名 hr 不会发送 SNI，虚拟主机可能返回别的证书"),
                        tuple(ValidationCodes.SINGLE_LABEL_HOST, "auth.alive_check.request.path",
                                "单标签主机名 hr 不会发送 SNI，虚拟主机可能返回别的证书"));
        assertThat(single.errors()).noneMatch(issue -> issue.path().equals("base_url"));
        assertThat(single.errors()).noneMatch(issue -> issue.path().equals("auth.alive_check.request.path"));
        assertThat(single.errors()).noneMatch(issue -> issue.path().equals("auth.steps[0].request.url"));
        assertThat(single.errors()).noneMatch(issue -> issue.path().equals("config.base_url.default"));

        ValidationResult dotted = validate("""
                conch: host_lab
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                title: 标题
                description: 用于校验测试的说明文字
                base_url: https://hr.corp./
                credentials: {}
                config:
                  base_url: {type: url, default: "http://my_host.corp"}
                actions:
                  ping:
                    title: 查询
                    description: 用于校验测试的说明文字
                    output:
                      ok: {type: string, description: 结果}
                    examples:
                      - input: {}
                        output: {ok: yes}
                    notes: 注意
                    related: []
                    steps:
                      - request: {method: GET, url: "http://hr/p"}
                """);
        assertThat(dotted.errors())
                .extracting(ValidationIssue::code, ValidationIssue::path, ValidationIssue::message)
                .containsExactly(tuple(
                        ValidationCodes.HOSTNAME,
                        "config.base_url.default",
                        "主机名 my_host.corp 含下划线，Java 客户端无法连接；请改用 IP 或 DNS 别名"));
        assertThat(dotted.warnings()).extracting(ValidationIssue::code).doesNotContain(ValidationCodes.SINGLE_LABEL_HOST);
    }

    private static java.util.List<String> codes(ValidationResult result) {
        return result.errors().stream().map(ValidationIssue::code).toList();
    }

    private static ValidationResult validate(String yaml) {
        return ConchValidator.validate(ConchParser.parse(yaml), ConchValidator.Context.of(null));
    }

    @Test
    void loginVariablesAreDeclaredBeforeUseAndStayOutOfOutput() {
        assertThat(ConchValidator.validate(ConchParser.parse(loginYaml("""
                auth:
                  steps:
                    - assert: { cookie_exists: sid }
                  cookies: { xsrf: XSRF-TOKEN }
                """, """
                    path: "/{{login.sid}}/{{login.xsrf}}"
                """)), ConchValidator.Context.of(SemVer.parse("1.3.0"))).errors()).isEmpty();

        ValidationResult missing = ConchValidator.validate(ConchParser.parse(loginYaml("""
                auth:
                  steps:
                    - assert: { cookie_exists: sid }
                """, """
                    path: "/{{login.nope}}"
                """)), ConchValidator.Context.of(SemVer.parse("1.3.0")));
        assertThat(missing.errors()).extracting(ValidationIssue::message)
                .contains("引用了未声明的登录变量 nope");
        assertThat(missing.errors()).extracting(ValidationIssue::message)
                .noneMatch(message -> message.toString().contains("引用了未定义的变量"));

        ValidationResult bare = ConchValidator.validate(ConchParser.parse(loginYaml("""
                auth:
                  steps:
                    - extract:
                        sid: { jsonpath: $.sid }
                """, """
                    path: "/{{sid}}"
                """)), ConchValidator.Context.of(SemVer.parse("1.3.0")));
        assertThat(bare.errors()).extracting(ValidationIssue::message)
                .contains("能力不能引用登录步骤里的变量。");

        ValidationResult output = ConchValidator.validate(ConchParser.parse(loginYaml("""
                auth:
                  steps:
                    - extract:
                        sid: { jsonpath: $.sid }
                """, """
                    path: /items
                """, """
                      sid: { type: string, description: 会话, value: "{{login.sid}}" }
                """)), ConchValidator.Context.of(SemVer.parse("1.3.0")));
        assertThat(output.errors()).extracting(ValidationIssue::code).contains(ValidationCodes.LOGIN_IN_OUTPUT);
        assertThat(output.errors()).extracting(ValidationIssue::message).contains("返回值不得引用登录变量");

        ValidationResult wrapped = ConchValidator.validate(ConchParser.parse(loginYaml("""
                auth:
                  steps:
                    - extract:
                        sid: { jsonpath: $.sid }
                """, """
                    path: "/{{login.sid | default('')}}"
                """)), ConchValidator.Context.of(SemVer.parse("1.3.0")));
        assertThat(wrapped.errors()).extracting(ValidationIssue::code).contains(ValidationCodes.LOGIN_DEFAULT);
        assertThat(wrapped.errors()).extracting(ValidationIssue::message)
                .contains("不能用 default 包裹登录变量 login.sid");

        ValidationResult reserved = ConchValidator.validate(ConchParser.parse(loginYaml("""
                auth:
                  steps:
                    - set: { login: "{{credential.password}}" }
                """, """
                    path: /items
                """)), ConchValidator.Context.of(SemVer.parse("1.3.0")));
        assertThat(reserved.errors()).extracting(ValidationIssue::code).contains(ValidationCodes.RESERVED_VARIABLE);
        assertThat(reserved.errors()).extracting(ValidationIssue::message).contains("不能写入保留变量 login");

        ValidationResult tooOld = ConchValidator.validate(ConchParser.parse(loginYaml("""
                auth:
                  steps:
                    - extract:
                        sid: { jsonpath: $.sid }
                """, """
                    path: "/{{login.sid}}"
                """).replace("min_crab_version: 1.3.0", "min_crab_version: 1.0.0")),
                ConchValidator.Context.of(SemVer.parse("1.3.0")));
        assertThat(tooOld.errors()).extracting(ValidationIssue::message)
                .contains("使用 login 或 auth.cookies 时 min_crab_version 必须不低于 1.3.0");

        ValidationResult alive = ConchValidator.validate(ConchParser.parse(loginYaml("""
                auth:
                  steps:
                    - extract:
                        sid: { jsonpath: $.sid }
                  alive_check:
                    request: { method: GET, path: "/ping/{{login.sid}}" }
                    expect_not_redirect: /login
                """, """
                    path: /items
                """)), ConchValidator.Context.of(SemVer.parse("1.3.0")));
        assertThat(alive.errors()).isEmpty();

        ValidationResult emptyCookies = ConchValidator.validate(ConchParser.parse(loginYaml("""
                auth:
                  steps:
                    - request: { method: POST, path: /login }
                  cookies: {}
                """, """
                    path: /items
                """).replace("min_crab_version: 1.3.0", "min_crab_version: 1.0.0")),
                ConchValidator.Context.of(SemVer.parse("1.3.0")));
        assertThat(emptyCookies.errors()).isEmpty();
    }

    private static String loginYaml(String auth, String request) {
        return loginYaml(auth, request, "value: { type: string, description: 结果, value: ok }");
    }

    private static String loginYaml(String auth, String request, String output) {
        return """
                conch: legacy_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.3.0
                title: 标题
                description: 用于校验测试的说明文字
                credentials:
                  password: { type: secret, required: true, label: 密码 }
                %s
                actions:
                  list_todo:
                    title: 查询
                    description: 用于校验测试的说明文字
                    output:
                      %s
                    examples:
                      - input: {}
                        output: { value: ok }
                    notes: 注意
                    steps:
                      - request:
                          method: GET
                          %s
                """.formatted(margin(auth), margin(output), margin(request));
    }

    /** 文本块的结束引号更靠左时，编译器会留下多余缩进；先去掉行尾再 stripIndent 才能消掉。 */
    private static String margin(String text) {
        return text.stripTrailing().stripIndent();
    }

    private static String explicitEmptyRelatedYaml() {
        try (InputStream in = ConchValidatorTest.class.getClassLoader()
                .getResourceAsStream("related/explicit-empty.yaml")) {
            if (in == null) {
                throw new IllegalStateException("missing related/explicit-empty.yaml");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static String mcpRelated(String relatedField) {
        return """
                conch: vendor_crm
                version: 1.0.0
                driver: mcp
                min_crab_version: 1.1.0
                title: 客户系统
                description: 源站提供的 MCP 服务。
                credentials: {}
                upstream:
                  url: https://crm.intra.example.com/mcp
                  transport: streamable_http
                  auth: {type: headers}
                actions:
                  search_customer:
                    tool: searchCustomer
                    title: 搜索客户
                    description: 按名称搜索客户。
                    input_schema: {type: object}
                    examples:
                      - input: {}
                        output: {}
                    notes: 只读查询。
                %s
                """.formatted(relatedField);
    }
}
