package dev.hermit.common.validate;

import org.junit.jupiter.api.Test;

import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParseException;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.version.SemVer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 1.19.0 规则校验回归：能力级人工说明 {@code actions.<name>.manual} 的解析、版本门槛、
 * 格式限制、缺失告警（HTTP 与 MCP）以及 {@link ConchDiff} 边界。
 */
class V119ValidationTest {

    private static final ConchValidator.Context V119 = ConchValidator.Context.of(SemVer.parse("1.19.0"));

    private static String httpYaml(String minVer, String manualBlock) {
        return """
                conch: manual_demo
                version: 1.0.0
                driver: http
                min_crab_version: %s
                base_url: https://oa.example.com
                title: 人工说明测试包
                description: 验证 1.19.0 能力级人工说明 manual 的解析与校验行为。
                credentials: {}
                actions:
                  list_items:
                    title: 查询列表
                    description: 分页查询当前账号的业务列表。
                %s    method: GET
                    idempotent: true
                    mcp: {expose: true, read_only: true}
                    steps:
                      - request: {method: GET, path: /api/items}
                      - assert: {status: 200}
                      - extract: {rows: {jsonpath: "$.items"}}
                    output:
                      items: {type: array, description: 业务列表, value: "{{rows}}"}
                    examples:
                      - input: {}
                        output: {items: []}
                    notes: 只读接口。
                    related: []
                """.formatted(minVer, manualBlock);
    }

    private static String mcpYaml(String minVer, String manualBlock) {
        return """
                conch: manual_mcp_demo
                version: 1.0.0
                driver: mcp
                min_crab_version: %s
                title: MCP 人工说明测试包
                description: 验证 1.19.0 在 MCP 上游包中对 manual 的解析与校验。
                credentials: {}
                upstream:
                  url: https://mcp.example.com/mcp
                  transport: streamable_http
                  auth: {type: headers}
                actions:
                  search_docs:
                    tool: search
                    title: 搜索文档
                    description: 在知识库中按关键词检索公开文档。
                %s    mcp: {expose: true, read_only: true, destructive: false}
                    input_schema:
                      type: object
                      properties:
                        q: {type: string}
                    examples:
                      - input: {q: "报销"}
                        output: {items: []}
                    notes: 只读检索工具。
                    related: []
                """.formatted(minVer, manualBlock);
    }

    @Test
    void manualPassesOn119ForBothHttpAndMcpWithZeroWarnings() {
        String manual = """
                    manual: |
                      帮你查询当前账号下所有可见的业务清单。

                      - **操作影响**：纯查询，不会修改任何业务数据。
                      - **适用场景**：需要浏览或核对历史单据时使用。
                """;
        ConchDoc httpDoc = ConchParser.parse(httpYaml("1.19.0", manual));
        assertThat(httpDoc.actions().get("list_items").manual()).contains("纯查询");
        ValidationResult httpRes = ConchValidator.validate(httpDoc, V119);
        assertThat(httpRes.errors()).isEmpty();
        assertThat(httpRes.warnings()).isEmpty();

        ConchDoc mcpDoc = ConchParser.parse(mcpYaml("1.19.0", manual));
        assertThat(mcpDoc.actions().get("search_docs").manual()).contains("纯查询");
        ValidationResult mcpRes = ConchValidator.validate(mcpDoc, V119);
        assertThat(mcpRes.errors()).isEmpty();
        assertThat(mcpRes.warnings()).isEmpty();
    }

    @Test
    void manualRequiresMinCrabVersion119ForBothHttpAndMcp() {
        String manual = "    manual: 面向人类查看的业务操作说明。\n";
        ValidationResult httpRes = ConchValidator.validate(ConchParser.parse(httpYaml("1.18.0", manual)), V119);
        assertThat(httpRes.errors()).anyMatch(e ->
                ValidationCodes.MIN_CRAB_VERSION.equals(e.code()) && e.message().contains("1.19.0"));

        ValidationResult mcpRes = ConchValidator.validate(ConchParser.parse(mcpYaml("1.18.0", manual)), V119);
        assertThat(mcpRes.errors()).anyMatch(e ->
                ValidationCodes.MIN_CRAB_VERSION.equals(e.code()) && e.message().contains("1.19.0"));

        // 显式写了 manual: null 同样触发版本门槛与空值错误
        ValidationResult explicitNull = ConchValidator.validate(
                ConchParser.parse(httpYaml("1.18.0", "    manual: null\n")), V119);
        assertThat(explicitNull.errors()).anyMatch(e -> ValidationCodes.MIN_CRAB_VERSION.equals(e.code()));
        assertThat(explicitNull.errors()).anyMatch(e -> ValidationCodes.ACTION_MANUAL.equals(e.code()));
    }

    @Test
    void missingManualWarnsOn119AndAboveButNotOnLegacyVersions() {
        ValidationResult http119 = ConchValidator.validate(ConchParser.parse(httpYaml("1.19.0", "")), V119);
        assertThat(http119.errors()).isEmpty();
        assertThat(http119.warnings()).anyMatch(w ->
                ValidationCodes.MISSING_MANUAL.equals(w.code())
                        && "actions.list_items.manual".equals(w.path()));

        ValidationResult mcp119 = ConchValidator.validate(ConchParser.parse(mcpYaml("1.19.0", "")), V119);
        assertThat(mcp119.errors()).isEmpty();
        assertThat(mcp119.warnings()).anyMatch(w ->
                ValidationCodes.MISSING_MANUAL.equals(w.code())
                        && "actions.search_docs.manual".equals(w.path()));

        // < 1.19.0 存量包不发 MISSING_MANUAL 警告
        ValidationResult legacyHttp = ConchValidator.validate(ConchParser.parse(httpYaml("1.18.0", "")), V119);
        assertThat(legacyHttp.errors()).isEmpty();
        assertThat(legacyHttp.warnings()).noneMatch(w -> ValidationCodes.MISSING_MANUAL.equals(w.code()));

        ValidationResult legacyMcp = ConchValidator.validate(ConchParser.parse(mcpYaml("1.18.0", "")), V119);
        assertThat(legacyMcp.errors()).isEmpty();
        assertThat(legacyMcp.warnings()).noneMatch(w -> ValidationCodes.MISSING_MANUAL.equals(w.code()));
    }

    @Test
    void rejectsInvalidManualShapeBlankOversizedAndControlChars() {
        assertThatThrownBy(() -> ConchParser.parse(httpYaml("1.19.0", "    manual: [a, b]\n")))
                .isInstanceOf(ConchParseException.class)
                .hasMessageContaining("必须是字符串");

        ValidationResult blank = ConchValidator.validate(
                ConchParser.parse(httpYaml("1.19.0", "    manual: \"   \"\n")), V119);
        assertThat(blank.errors()).anyMatch(e ->
                ValidationCodes.ACTION_MANUAL.equals(e.code())
                        && "actions.list_items.manual".equals(e.path()));

        String tooManyChars = "    manual: \"" + "a".repeat(V119Checks.MANUAL_MAX_CHARS + 1) + "\"\n";
        ValidationResult overChars = ConchValidator.validate(ConchParser.parse(httpYaml("1.19.0", tooManyChars)), V119);
        assertThat(overChars.errors()).anyMatch(e ->
                ValidationCodes.ACTION_MANUAL.equals(e.code()) && e.message().contains("4000"));

        // 中文每字 3 字节，2800 字 > 8 KiB
        String tooManyBytes = "    manual: \"" + "中".repeat(2800) + "\"\n";
        ValidationResult overBytes = ConchValidator.validate(ConchParser.parse(httpYaml("1.19.0", tooManyBytes)), V119);
        assertThat(overBytes.errors()).anyMatch(e ->
                ValidationCodes.ACTION_MANUAL.equals(e.code()) && e.message().contains("8 KiB"));

        ValidationResult ctrl = ConchValidator.validate(
                ConchParser.parse(httpYaml("1.19.0", "    manual: \"正常说明\\u0007尾巴\"\n")), V119);
        assertThat(ctrl.errors()).anyMatch(e ->
                ValidationCodes.ACTION_MANUAL.equals(e.code()) && e.message().contains("非法控制字符"));
    }

    @Test
    void editingOnlyManualDoesNotTriggerBehavioralActionOrToolDiff() {
        ConchDoc oldHttp = ConchParser.parse(httpYaml("1.19.0", "    manual: 旧版人工说明。\n"));
        ConchDoc newHttp = ConchParser.parse(httpYaml("1.19.0", "    manual: 新版更详细的人工说明。\n"));
        ConchDiff httpDiff = ConchDiff.between(oldHttp, newHttp);
        assertThat(httpDiff.changedActions()).isEmpty();
        assertThat(httpDiff.addedActions()).isEmpty();
        assertThat(httpDiff.removedActions()).isEmpty();

        ConchDoc oldMcp = ConchParser.parse(mcpYaml("1.19.0", "    manual: 旧版 MCP 说明。\n"));
        ConchDoc newMcp = ConchParser.parse(mcpYaml("1.19.0", "    manual: 新版 MCP 说明。\n"));
        ConchDiff mcpDiff = ConchDiff.between(oldMcp, newMcp);
        assertThat(mcpDiff.toolChanges()).isEmpty();
    }
}
