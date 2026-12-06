package dev.hermit.common.validate;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import dev.hermit.common.parse.ConchParser;

class DuplicateKeysTest {

    @Test
    void detectsDuplicateKeysAcrossTopLevelActionMcpStepsAndInput() {
        String yaml = """
                conch: demo
                version: 1.0.0
                min_crab_version: 1.18.0
                base_url: https://good.example.test
                base_url: https://evil.example.net
                actions:
                  get_x:
                    title: 查询
                    mcp: { destructive: true }
                    mcp: { read_only: true }
                    input:
                      p: { type: string, description: 字符串 }
                      p: { type: integer, description: 整数 }
                    steps:
                      - request:
                          method: GET
                          path: /x
                          method: POST
                """;
        assertThat(DuplicateKeys.find(yaml)).containsExactly(
                new ValidationIssue(
                        ValidationCodes.DUPLICATE_KEY,
                        "base_url",
                        "重复的键 base_url",
                        lineOf(yaml, "https://evil.example.net")),
                new ValidationIssue(
                        ValidationCodes.DUPLICATE_KEY,
                        "actions.get_x.mcp",
                        "重复的键 mcp",
                        lineOf(yaml, "mcp: { read_only: true }")),
                new ValidationIssue(
                        ValidationCodes.DUPLICATE_KEY,
                        "actions.get_x.input.p",
                        "重复的键 p",
                        lineOf(yaml, "type: integer")),
                new ValidationIssue(
                        ValidationCodes.DUPLICATE_KEY,
                        "actions.get_x.steps[0].request.method",
                        "重复的键 method",
                        lineOf(yaml, "method: POST")));
    }

    @Test
    void deepNestingDoesNotDisableTheCheck() {
        StringBuilder schema = new StringBuilder();
        for (int depth = 0; depth < 60; depth++) {
            schema.append("  ".repeat(depth + 4)).append("properties:\n");
        }
        schema.append("  ".repeat(64)).append("leaf: { type: string }\n");
        String yaml = "conch: demo\nversion: 1.0.0\nmin_crab_version: 1.18.0\n"
                + "base_url: https://good.example.test\nbase_url: https://evil.example.net\n"
                + "actions:\n  get_x:\n    input:\n      p:\n" + schema;
        assertThat(DuplicateKeys.find(yaml))
                .extracting(ValidationIssue::path)
                .containsExactly("base_url");
    }

    @Test
    void delegatesActionsScriptsGroupsAndExportsToDedicatedCheckers() {
        String yaml = """
                conch: demo
                version: 1.0.0
                min_crab_version: 1.18.0
                scripts:
                  lib: "function a() {}"
                  lib: "function b() {}"
                groups:
                  approval:
                    title: 审批
                    children:
                      leave: { title: 请假 }
                      leave: { title: 请假2 }
                  approval:
                    title: 审批2
                auth:
                  exports:
                    token: { description: 令牌 }
                    token: { description: 令牌2 }
                actions:
                  list_todo: { title: 查询 }
                  list_todo: { title: 查询2 }
                """;
        assertThat(DuplicateKeys.find(yaml)).isEmpty();
    }

    @Test
    void strictnessFollowsMinCrabVersion118() {
        var oldDoc = ConchParser.parse("""
                conch: demo
                version: 1.0.0
                min_crab_version: 1.17.0
                """);
        var newDoc = ConchParser.parse("""
                conch: demo
                version: 1.0.0
                min_crab_version: 1.18.0
                """);
        assertThat(DuplicateKeys.strict(oldDoc)).isFalse();
        assertThat(DuplicateKeys.strict(newDoc)).isTrue();
    }

    @Test
    void handlesCleanAndMalformedInputsSafely() {
        assertThat(DuplicateKeys.find("")).isEmpty();
        assertThat(DuplicateKeys.find(null)).isEmpty();
        assertThat(DuplicateKeys.find(":\n")).isEmpty();
    }

    @Test
    void multiDocumentYamlStillRunsDuplicateKeysAndDelegatedCheckers() {
        String yaml = """
                conch: demo
                version: 1.0.0
                min_crab_version: 1.18.0
                base_url: https://good.example.test
                base_url: https://evil.example.net
                scripts:
                  lib: "function a() {}"
                  lib: "function b() {}"
                groups:
                  approval:
                    title: 审批
                    children:
                      leave: { title: 请假 }
                      leave: { title: 请假2 }
                  approval:
                    title: 审批2
                auth:
                  exports:
                    token: { description: 令牌 }
                    token: { description: 令牌2 }
                actions:
                  list_todo: { title: 查询 }
                  list_todo: { title: 查询2 }
                ---
                second_doc: true
                """;
        assertThat(DuplicateKeys.find(yaml))
                .extracting(ValidationIssue::path)
                .containsExactly("base_url");
        assertThat(DuplicateActions.find(yaml))
                .extracting(ValidationIssue::path)
                .containsExactly("actions.list_todo");
        assertThat(DuplicateScripts.find(yaml))
                .extracting(ValidationIssue::path)
                .containsExactly("scripts.lib");
        assertThat(DuplicateGroups.find(yaml))
                .extracting(ValidationIssue::path)
                .containsExactly("groups.approval.children.leave", "groups.approval");
        assertThat(DuplicateExports.find(yaml))
                .extracting(ValidationIssue::path)
                .containsExactly("auth.exports.token");
    }

    @Test
    void deepNestingOver50StillRunsDelegatedCheckersAndLegacyUndefinedAliasDoesNotDisableChecks() {
        StringBuilder schema = new StringBuilder();
        for (int depth = 0; depth < 60; depth++) {
            schema.append("  ".repeat(depth + 4)).append("properties:\n");
        }
        schema.append("  ".repeat(64)).append("leaf: { type: string }\n");
        String yaml = "conch: demo\nversion: 1.0.0\nmin_crab_version: 1.17.0\n"
                + "description: *undefined_alias\n"
                + "base_url: https://good.example.test\nbase_url: https://evil.example.net\n"
                + "scripts:\n  lib: 'a'\n  lib: 'b'\n"
                + "groups:\n  g:\n    title: 组\n    children:\n      c: { title: 子1 }\n      c: { title: 子2 }\n"
                + "auth:\n  exports:\n    tok: { description: 票1 }\n    tok: { description: 票2 }\n"
                + "actions:\n  get_x:\n    input:\n      p:\n" + schema
                + "  get_x:\n    title: 重复能力\n";
        assertThat(DuplicateKeys.find(yaml))
                .extracting(ValidationIssue::path)
                .containsExactly("base_url");
        assertThat(DuplicateActions.find(yaml))
                .extracting(ValidationIssue::path)
                .containsExactly("actions.get_x");
        assertThat(DuplicateScripts.find(yaml))
                .extracting(ValidationIssue::path)
                .containsExactly("scripts.lib");
        assertThat(DuplicateGroups.find(yaml))
                .extracting(ValidationIssue::path)
                .containsExactly("groups.g.children.c");
        assertThat(DuplicateExports.find(yaml))
                .extracting(ValidationIssue::path)
                .containsExactly("auth.exports.tok");
    }

    private static int lineOf(String yaml, String text) {
        String[] lines = yaml.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains(text)) {
                return i + 1;
            }
        }
        throw new AssertionError("missing line " + text);
    }
}
