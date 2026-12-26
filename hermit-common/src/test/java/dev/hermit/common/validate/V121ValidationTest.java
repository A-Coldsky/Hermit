package dev.hermit.common.validate;

import org.junit.jupiter.api.Test;

import dev.hermit.common.model.Action;
import dev.hermit.common.model.CapabilityKind;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParseException;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.version.SemVer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 1.21.0 规则校验回归：高风险能力控制台强确认 {@code actions.<name>.mcp.console_confirm} 的解析、
 * 版本门槛、与只读/非破坏性冲突检查、健康检查拦截以及 HTTP/MCP 差异比对。
 */
class V121ValidationTest {

    private static final ConchValidator.Context V121 = ConchValidator.Context.of(SemVer.parse("1.21.0"));

    private static String httpYaml(String minVer, String mcpBlock, String healthBlock) {
        return """
                conch: finance_ops
                version: 1.0.0
                driver: http
                min_crab_version: %s
                base_url: https://fin.example.com
                title: 财务付款系统
                description: 验证 1.21.0 高风险能力控制台强确认 console_confirm。
                credentials: {}
                %sactions:
                  wire_transfer:
                    title: 发起对公转账
                    description: 向指定对公账户发起正式打款，提交后不可撤回。
                    manual: |
                      执行真实资金划转，提交前请务必在 Crab 控制台核对收款账号与金额。
                    method: POST
                    mcp: %s
                    input:
                      amount: {type: number, required: true, description: 转账金额}
                    steps:
                      - request: {method: POST, path: /api/transfer, json: {amount: "{{input.amount}}"}}
                      - assert: {status: 200}
                      - extract: {receipt: {jsonpath: "$.receipt"}}
                    output:
                      receipt: {type: string, description: 回执号, value: "{{receipt}}"}
                    examples:
                      - input: {amount: 100}
                        output: {receipt: "R001"}
                    notes: 极端高风险操作。
                    related: []
                """.formatted(minVer, healthBlock, mcpBlock);
    }

    private static String mcpYaml(String minVer, String mcpBlock) {
        return """
                conch: db_admin_mcp
                version: 1.0.0
                driver: mcp
                min_crab_version: %s
                title: 生产库管理 MCP
                description: 验证 1.21.0 在 MCP 包中使用 console_confirm。
                credentials: {}
                upstream:
                  url: https://mcp.example.com/mcp
                  transport: streamable_http
                  auth: {type: headers}
                actions:
                  drop_table:
                    tool: drop_table
                    title: 删除数据表
                    description: 在生产库中删除指定表，不可恢复。
                    manual: 永久删除目标数据表，必须在控制台确认表名。
                    mcp: %s
                    input_schema:
                      type: object
                      properties:
                        table: {type: string}
                    examples:
                      - input: {table: "tmp_old"}
                        output: {ok: true}
                    notes: 极端高风险。
                    related: []
                """.formatted(minVer, mcpBlock);
    }

    @Test
    void consoleConfirmPassesAt121ForHttpAndMcpAndImplicitlyClassifiesAsSensitive() {
        ConchDoc httpExplicit = ConchParser.parse(httpYaml(
                "1.21.0", "{expose: true, destructive: true, console_confirm: true}", ""));
        Action httpAction = httpExplicit.actions().get("wire_transfer");
        assertThat(httpAction.mcp().consoleConfirm()).isTrue();
        assertThat(httpAction.effectiveDestructive()).isTrue();
        assertThat(httpAction.kind()).isEqualTo(CapabilityKind.SENSITIVE);
        assertThat(ConchValidator.validate(httpExplicit, V121).errors()).isEmpty();

        // 省略 destructive 时自动视为敏感能力，无需重复报错
        ConchDoc httpImplicit = ConchParser.parse(httpYaml(
                "1.21.0", "{expose: true, console_confirm: true}", ""));
        assertThat(httpImplicit.actions().get("wire_transfer").kind()).isEqualTo(CapabilityKind.SENSITIVE);
        assertThat(ConchValidator.validate(httpImplicit, V121).errors()).isEmpty();

        ConchDoc mcpDoc = ConchParser.parse(mcpYaml(
                "1.21.0", "{expose: true, destructive: true, console_confirm: true}"));
        Action mcpAction = mcpDoc.actions().get("drop_table");
        assertThat(mcpAction.mcp().consoleConfirm()).isTrue();
        assertThat(mcpAction.kind()).isEqualTo(CapabilityKind.SENSITIVE);
        assertThat(ConchValidator.validate(mcpDoc, V121).errors()).isEmpty();
    }

    @Test
    void rejectsMinCrabVersionBelow121IncludingExplicitFalse() {
        ConchDoc docTrue = ConchParser.parse(httpYaml(
                "1.20.0", "{expose: true, destructive: true, console_confirm: true}", ""));
        assertThat(ConchValidator.validate(docTrue, V121).errors())
                .anySatisfy(e -> {
                    assertThat(e.code()).isEqualTo(ValidationCodes.MIN_CRAB_VERSION);
                    assertThat(e.path()).isEqualTo("min_crab_version");
                });

        ConchDoc docFalse = ConchParser.parse(mcpYaml(
                "1.20.0", "{expose: true, destructive: true, console_confirm: false}"));
        assertThat(ConchValidator.validate(docFalse, V121).errors())
                .anySatisfy(e -> assertThat(e.code()).isEqualTo(ValidationCodes.MIN_CRAB_VERSION));
    }

    @Test
    void rejectsConflictsWithReadOnlyOrDestructiveFalseAndRejectsNonBoolean() {
        ConchDoc readOnlyConflict = ConchParser.parse(httpYaml(
                "1.21.0", "{expose: true, read_only: true, console_confirm: true}", ""));
        assertThat(ConchValidator.validate(readOnlyConflict, V121).errors())
                .anySatisfy(e -> {
                    assertThat(e.code()).isEqualTo(ValidationCodes.CONSOLE_CONFIRM);
                    assertThat(e.path()).isEqualTo("actions.wire_transfer.mcp.console_confirm");
                });

        ConchDoc nonDestructiveConflict = ConchParser.parse(mcpYaml(
                "1.21.0", "{expose: true, destructive: false, console_confirm: true}"));
        assertThat(ConchValidator.validate(nonDestructiveConflict, V121).errors())
                .anySatisfy(e -> {
                    assertThat(e.code()).isEqualTo(ValidationCodes.CONSOLE_CONFIRM);
                    assertThat(e.path()).isEqualTo("actions.drop_table.mcp.console_confirm");
                });

        assertThatThrownBy(() -> ConchParser.parse(httpYaml(
                "1.21.0", "{expose: true, destructive: true, console_confirm: \"yes\"}", "")))
                .isInstanceOf(ConchParseException.class);
    }

    @Test
    void healthCheckCannotTargetConsoleConfirmAction() {
        ConchDoc doc = ConchParser.parse(httpYaml(
                "1.21.0",
                "{expose: true, destructive: true, console_confirm: true}",
                "health_check:\n  - action: wire_transfer\n"));
        assertThat(ConchValidator.validate(doc, V121).errors())
                .anySatisfy(e -> assertThat(e.code()).isEqualTo(ValidationCodes.HEALTH_CHECK));
    }

    @Test
    void diffDetectsConsoleConfirmAddedAndRemovedForHttpAndMcp() {
        ConchDoc httpV1 = ConchParser.parse(httpYaml("1.21.0", "{expose: true, destructive: true}", ""));
        ConchDoc httpV2 = ConchParser.parse(httpYaml("1.21.0", "{expose: true, destructive: true, console_confirm: true}", ""));
        ConchDiff httpAdded = ConchDiff.between(httpV1, httpV2);
        assertThat(httpAdded.changedActions()).singleElement().satisfies(ch -> {
            assertThat(ch.name()).isEqualTo("wire_transfer");
            assertThat(ch.mcp()).isTrue();
            assertThat(ch.previousConsoleConfirm()).isFalse();
            assertThat(ch.consoleConfirm()).isTrue();
        });
        ConchDiff httpRemoved = ConchDiff.between(httpV2, httpV1);
        assertThat(httpRemoved.changedActions()).singleElement().satisfies(ch -> {
            assertThat(ch.previousConsoleConfirm()).isTrue();
            assertThat(ch.consoleConfirm()).isFalse();
        });

        ConchDoc mcpV1 = ConchParser.parse(mcpYaml("1.21.0", "{expose: true, destructive: true, console_confirm: true}"));
        ConchDoc mcpV2 = ConchParser.parse(mcpYaml("1.21.0", "{expose: true, destructive: true, console_confirm: false}"));
        ConchDiff mcpDiff = ConchDiff.between(mcpV1, mcpV2);
        assertThat(mcpDiff.toolChanges()).singleElement().satisfies(tc -> {
            assertThat(tc.name()).isEqualTo("drop_table");
            assertThat(tc.kind()).isEqualTo(ToolChange.CHANGED);
            assertThat(tc.previousConsoleConfirm()).isTrue();
            assertThat(tc.consoleConfirm()).isFalse();
        });
    }
}
