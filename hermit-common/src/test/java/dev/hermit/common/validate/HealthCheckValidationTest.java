package dev.hermit.common.validate;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.version.SemVer;

class HealthCheckValidationTest {

    private static final ConchValidator.Context V120 = ConchValidator.Context.of(SemVer.parse("1.20.0"));

    private static String baseYaml(String minCrabVersion, String extraActions, String healthBlock) {
        return """
                conch: health_demo
                version: 1.0.0
                driver: http
                min_crab_version: %s
                title: 健康检查演示
                description: 验证 1.20.0 健康检查规则校验与版本对比行为。
                base_url: https://oa.corp.example
                credentials: {}
                actions:
                  list_todo:
                    title: 查询待办
                    description: 按页码查询当前登录用户的待办审批列表。
                    manual: 查询待办列表，仅读取不修改任何业务数据。
                    method: GET
                    input:
                      page: { type: integer, required: false, default: 1, minimum: 1, maximum: 100, description: 页码 }
                      kind: { type: string, required: false, enum: [all, urgent], description: 分类 }
                    steps:
                      - request: { method: GET, path: /api/todo, query: { page: "{{input.page}}" } }
                      - assert: { status: 200 }
                      - extract: { count: { jsonpath: "$.count" } }
                    output:
                      count: { type: integer, description: 数量 }
                    examples:
                      - input: { page: 1 }
                        output: { count: 2 }
                    notes: 只读接口。
                    related: []
                    mcp: { read_only: true }
                  required_read:
                    title: 按部门查询
                    description: 按必填部门编号查询只读统计数据。
                    manual: 按部门查询统计数据，只读。
                    method: GET
                    input:
                      dept_id: { type: string, required: true, description: 部门编号 }
                    steps:
                      - request: { method: GET, path: /api/dept }
                      - assert: { status: 200 }
                      - extract: { ok: { jsonpath: "$.ok" } }
                    output:
                      ok: { type: boolean, description: 是否正常 }
                    examples:
                      - input: { dept_id: "D1" }
                        output: { ok: true }
                    notes: 只读接口。
                    related: []
                    mcp: { read_only: true }
                  write_action:
                    title: 提交审批
                    description: 提交一条新的审批记录到老系统。
                    manual: 创建审批记录。
                    method: POST
                    steps:
                      - request: { method: POST, path: /api/submit }
                      - assert: { status: 200 }
                      - extract: { ok: { jsonpath: "$.ok" } }
                    output:
                      ok: { type: boolean, description: 是否成功 }
                    examples:
                      - input: {}
                        output: { ok: true }
                    notes: 写操作。
                    related: []
                  upload_read:
                    title: 校验文件
                    description: 上传文件并只读校验文件内容格式。
                    manual: 校验文件格式。
                    method: POST
                    input:
                      doc: { type: file, required: false, description: 校验文件 }
                    steps:
                      - request: { method: POST, path: /api/check, body_file: "{{input.doc}}" }
                      - assert: { status: 200 }
                      - extract: { ok: { jsonpath: "$.ok" } }
                    output:
                      ok: { type: boolean, description: 是否通过 }
                    examples:
                      - input: {}
                        output: { ok: true }
                    notes: 带文件参数。
                    related: []
                    mcp: { read_only: true }
                %s
                %s
                """.formatted(minCrabVersion, extraActions, healthBlock);
    }

    @Test
    void acceptsValidReadOnlyHealthCheckWithAndWithoutStaticInput() {
        String yaml = baseYaml("1.20.0", "", """
                health_check:
                  - action: list_todo
                    input:
                      page: 2
                      kind: urgent
                  - action: required_read
                    input:
                      dept_id: "D100"
                """);
        ConchDoc doc = ConchParser.parse(yaml);
        ValidationResult result = ConchValidator.validate(doc, V120);
        assertThat(result.errors()).isEmpty();
        assertThat(result.warnings()).isEmpty();
        assertThat(HealthCheckChecks.entries(doc)).hasSize(2);
        assertThat(HealthCheckChecks.entries(doc).get(0).action()).isEqualTo("list_todo");
        assertThat(HealthCheckChecks.entries(doc).get(0).input()).containsEntry("page", 2).containsEntry("kind", "urgent");
    }

    @Test
    void healthCheckInputRequiresMinCrabVersion120() {
        String yaml = baseYaml("1.19.0", "", """
                health_check:
                  - action: list_todo
                    input:
                      page: 1
                """);
        ValidationResult result = ConchValidator.validate(ConchParser.parse(yaml), V120);
        assertThat(result.errors()).anyMatch(e ->
                ValidationCodes.MIN_CRAB_VERSION.equals(e.code()) && e.message().contains("1.20.0"));
    }

    @Test
    void strictAt120RejectsUnknownNonReadFileMissingRequiredTemplateAndInvalidSchema() {
        String yaml = baseYaml("1.20.0", "", """
                health_check:
                  - action: missing_action
                    extra_key: 1
                  - action: write_action
                  - action: upload_read
                  - action: required_read
                  - action: list_todo
                    input:
                      page: 999
                      kind: "{{credential.token}}"
                      undeclared: true
                """);
        ValidationResult result = ConchValidator.validate(ConchParser.parse(yaml), V120);
        assertThat(result.errors())
                .filteredOn(e -> ValidationCodes.HEALTH_CHECK.equals(e.code()))
                .extracting(ValidationIssue::path)
                .contains(
                        "health_check[0].extra_key",
                        "health_check[0].action",
                        "health_check[1].action",
                        "health_check[2].action",
                        "health_check[3].input",
                        "health_check[4].input.page",
                        "health_check[4].input.kind",
                        "health_check[4].input.undeclared");
    }

    @Test
    void rejectsMoreThanTenHealthCheckItemsAt120() {
        StringBuilder block = new StringBuilder("health_check:\n");
        for (int i = 0; i < HealthCheckChecks.MAX_ITEMS + 1; i++) {
            block.append("  - action: list_todo\n");
        }
        ValidationResult result = ConchValidator.validate(ConchParser.parse(baseYaml("1.20.0", "", block.toString())), V120);
        assertThat(result.errors()).anyMatch(e ->
                ValidationCodes.HEALTH_CHECK.equals(e.code()) && "health_check".equals(e.path()));
    }

    @Test
    void legacyVersionDowngradesNonInputHealthCheckIssuesToWarnings() {
        String yaml = baseYaml("1.19.0", "", """
                health_check:
                  - action: write_action
                  - action: required_read
                """);
        ValidationResult result = ConchValidator.validate(ConchParser.parse(yaml), V120);
        assertThat(result.errors()).isEmpty();
        assertThat(result.warnings())
                .filteredOn(w -> ValidationCodes.HEALTH_CHECK.equals(w.code()))
                .hasSize(2);
    }

    @Test
    void diffTracksAddedRemovedAndChangedHealthChecks() {
        ConchDoc oldDoc = ConchParser.parse(baseYaml("1.20.0", "", """
                health_check:
                  - action: list_todo
                    input: { page: 1 }
                  - action: required_read
                    input: { dept_id: "D1" }
                """));
        ConchDoc newDoc = ConchParser.parse(baseYaml("1.20.0", "", """
                health_check:
                  - action: list_todo
                    input: { page: 2 }
                """));
        ConchDiff diff = ConchDiff.between(oldDoc, newDoc);
        assertThat(diff.addedHealthChecks()).isEmpty();
        assertThat(diff.removedHealthChecks()).containsExactly("required_read");
        assertThat(diff.changedHealthChecks()).containsExactly("list_todo");

        ConchDiff reverse = ConchDiff.between(newDoc, oldDoc);
        assertThat(reverse.addedHealthChecks()).containsExactly("required_read");
        assertThat(reverse.removedHealthChecks()).isEmpty();
        assertThat(reverse.changedHealthChecks()).containsExactly("list_todo");
    }
}
