package dev.hermit.common.validate;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.version.SemVer;

class InputParamChecksTest {

    private static final ConchValidator.Context CTX_118 = ConchValidator.Context.of(SemVer.parse("1.18.0"));

    @Test
    void rejectsMismatchedDefaultTypesBoundsEnumAndArrayItemsOn118() {
        assertDefaultError("type: integer, default: abc", "actions.ping.input.p.default", "字符串");
        assertDefaultError("type: integer, default: \"5\"", "actions.ping.input.p.default", "字符串");
        assertDefaultError("type: string, default: off", "actions.ping.input.p.default", "加引号");
        assertDefaultError("type: string, default: yes", "actions.ping.input.p.default", "加引号");
        assertDefaultError("type: boolean, default: \"true\"", "actions.ping.input.p.default", "字符串");
        assertDefaultError("type: integer, default: \"{{input.q}}\"", "actions.ping.input.p.default", "字符串");
        assertDefaultError("type: integer, default: 0, minimum: 1", "actions.ping.input.p.default", "minimum");
        assertDefaultError("type: integer, default: 10, maximum: 5", "actions.ping.input.p.default", "maximum");
        assertDefaultError("type: string, default: z, enum: [a, b]", "actions.ping.input.p.default", "enum");
        assertDefaultError("type: array, items: { type: integer }, default: [\"a\"]",
                "actions.ping.input.p.default[0]", "字符串");
    }

    @Test
    void rejectsMismatchedEnumItemsIncludingYaml11BooleansOn118() {
        String yaml = actionYaml("1.18.0", "type: string, enum: [CN, NO, ON, yes, off, y, n]");
        ValidationResult result = ConchValidator.validate(ConchParser.parse(yaml), CTX_118);
        List<ValidationIssue> schemaErrors = result.errors().stream()
                .filter(i -> ValidationCodes.INPUT_SCHEMA.equals(i.code()))
                .toList();
        assertThat(schemaErrors).extracting(ValidationIssue::path).containsExactly(
                "actions.ping.input.p.enum[1]",
                "actions.ping.input.p.enum[2]",
                "actions.ping.input.p.enum[3]",
                "actions.ping.input.p.enum[4]");
        assertThat(schemaErrors).allSatisfy(issue -> assertThat(issue.message()).contains("加引号"));

        String intEnum = actionYaml("1.18.0", "type: integer, enum: [a, b]");
        ValidationResult intResult = ConchValidator.validate(ConchParser.parse(intEnum), CTX_118);
        assertThat(intResult.errors()).filteredOn(i -> ValidationCodes.INPUT_SCHEMA.equals(i.code()))
                .extracting(ValidationIssue::path)
                .containsExactly("actions.ping.input.p.enum[0]", "actions.ping.input.p.enum[1]");
    }

    @Test
    void warnsInsteadOfErroringForLegacyPackagesBelow118() {
        String legacyDefault = actionYaml("1.17.0", "type: integer, default: \"5\"");
        ValidationResult defaultResult = ConchValidator.validate(ConchParser.parse(legacyDefault), CTX_118);
        assertThat(defaultResult.errors()).noneMatch(i -> ValidationCodes.INPUT_SCHEMA.equals(i.code()));
        assertThat(defaultResult.warnings()).anySatisfy(i -> {
            assertThat(i.code()).isEqualTo(ValidationCodes.INPUT_SCHEMA);
            assertThat(i.path()).isEqualTo("actions.ping.input.p.default");
        });

        String legacyEnum = actionYaml("1.17.0", "type: string, enum: [CN, NO]");
        ValidationResult enumResult = ConchValidator.validate(ConchParser.parse(legacyEnum), CTX_118);
        assertThat(enumResult.errors()).noneMatch(i -> ValidationCodes.INPUT_SCHEMA.equals(i.code()));
        assertThat(enumResult.warnings()).anySatisfy(i -> {
            assertThat(i.code()).isEqualTo(ValidationCodes.INPUT_SCHEMA);
            assertThat(i.path()).isEqualTo("actions.ping.input.p.enum[1]");
        });
    }

    @Test
    void acceptsValidDefaultsAndEnumsOn118() {
        for (String spec : List.of(
                "type: integer, default: 1, minimum: 1, maximum: 10, enum: [1, 2, 5]",
                "type: number, default: 1.5, minimum: 1, maximum: 2.5",
                "type: number, default: 2, enum: [1, 2.0]",
                "type: string, default: \"NO\", enum: [CN, \"NO\", \"ON\", \"yes\", \"off\"]",
                "type: boolean, default: false, enum: [true, false]",
                "type: array, items: { type: integer, minimum: 1 }, default: [1, 2]"
        )) {
            ConchDoc doc = ConchParser.parse(actionYaml("1.18.0", spec));
            ValidationResult result = ConchValidator.validate(doc, CTX_118);
            assertThat(result.errors())
                    .as("spec: %s", spec)
                    .noneMatch(i -> ValidationCodes.INPUT_SCHEMA.equals(i.code()));
            assertThat(result.warnings())
                    .as("spec: %s", spec)
                    .noneMatch(i -> ValidationCodes.INPUT_SCHEMA.equals(i.code()));
        }
    }

    @Test
    void nonFiniteYamlFloatsReportInputSchemaIssuesInsteadOfCrashing() {
        assertDefaultError("type: number, maximum: 1e500, default: 1", "actions.ping.input.p.maximum", "有限数字");
        assertDefaultError("type: number, minimum: -1e500, default: 1", "actions.ping.input.p.minimum", "有限数字");
        assertDefaultError("type: number, enum: [1e500, 1], default: 1", "actions.ping.input.p.enum[0]", "不一致");
        assertDefaultError("default: 1e500, minimum: 0", "actions.ping.input.p.default", "有限数字");
        assertDefaultError("type: array, items: { type: number, maximum: 1e500 }, default: [1]",
                "actions.ping.input.p.items.maximum", "有限数字");
    }

    private static void assertDefaultError(String paramInline, String expectedPath, String messageFragment) {
        String yaml = actionYaml("1.18.0", paramInline);
        ValidationResult result = ConchValidator.validate(ConchParser.parse(yaml), CTX_118);
        assertThat(result.errors())
                .as("param: %s", paramInline)
                .anySatisfy(issue -> {
                    assertThat(issue.code()).isEqualTo(ValidationCodes.INPUT_SCHEMA);
                    assertThat(issue.path()).isEqualTo(expectedPath);
                    assertThat(issue.message()).contains(messageFragment);
                });
    }

    private static String actionYaml(String minCrabVersion, String paramInline) {
        return """
                conch: param_test
                version: 1.0.0
                driver: http
                min_crab_version: %s
                base_url: https://example.test
                title: 参数校验测试
                description: 用于测试入参默认值和枚举校验
                credentials: {}
                actions:
                  ping:
                    title: 测试能力
                    description: 用于测试入参默认值和枚举校验的能力
                    input:
                      q: { type: string, description: 辅助参数 }
                      p: { description: 被测参数, %s }
                    output:
                      ok: { type: string, description: 结果, value: ok }
                    examples:
                      - input: {}
                        output: { ok: ok }
                    notes: 说明
                    related: []
                    steps:
                      - request: { method: GET, path: /ping }
                """.formatted(minCrabVersion, paramInline);
    }
}
