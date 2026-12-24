package dev.hermit.common.parse;

import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ActionYamlExtractorTest {

    private static final String SAMPLE_YAML = """
            conch: demo_oa
            version: 1.0.0
            min_crab_version: 1.19.0
            title: 协同办公 OA
            actions:
              ping_status:
                title: 检查系统连通性
                # 内部注释应保留
                manual: |
                  # 检查连通性

                  仅做只读探活。
                steps:
                  - request:
                      method: GET
                      path: /ping

              # 下一个能力的注释不应被前一个吞掉
              "list_todo":
                title: 查询待办审批
                steps:
                  - request:
                      method: GET
                      path: /todo
              submit_leave:
                title: 提交请假申请
                steps:
                  - request:
                      method: POST
                      path: /leave""";

    @Test
    void extractsMiddleAndFirstActionPreservingCommentsAndLineNumbers() {
        Optional<ActionYamlExtractor.Slice> first = ActionYamlExtractor.extract(SAMPLE_YAML, "ping_status");
        assertThat(first).isPresent();
        assertThat(first.get().action()).isEqualTo("ping_status");
        assertThat(first.get().startLine()).isEqualTo(6);
        assertThat(first.get().endLine()).isEqualTo(16);
        assertThat(first.get().yaml())
                .startsWith("  ping_status:")
                .contains("# 内部注释应保留")
                .contains("# 检查连通性")
                .endsWith("path: /ping")
                .doesNotContain("下一个能力的注释")
                .doesNotContain("list_todo");

        Optional<ActionYamlExtractor.Slice> quoted = ActionYamlExtractor.extract(SAMPLE_YAML, "list_todo");
        assertThat(quoted).isPresent();
        assertThat(quoted.get().startLine()).isEqualTo(19);
        assertThat(quoted.get().endLine()).isEqualTo(24);
        assertThat(quoted.get().yaml())
                .startsWith("  \"list_todo\":")
                .endsWith("path: /todo")
                .doesNotContain("submit_leave");
    }

    @Test
    void extractsLastActionWithoutTrailingNewlineAndHandlesCrlf() {
        String crlf = SAMPLE_YAML.replace("\n", "\r\n");
        Optional<ActionYamlExtractor.Slice> last = ActionYamlExtractor.extract(crlf, "submit_leave");
        assertThat(last).isPresent();
        assertThat(last.get().startLine()).isEqualTo(25);
        assertThat(last.get().endLine()).isEqualTo(30);
        assertThat(last.get().yaml())
                .startsWith("  submit_leave:")
                .endsWith("path: /leave")
                .doesNotContain("\r");
    }

    @Test
    void extractsSingleEntryFromFlowMappingWithoutSiblingLeakage() {
        String flow = "conch: flow\nactions: { alpha: { title: A }, beta: { title: B } }\n";
        Optional<ActionYamlExtractor.Slice> alpha = ActionYamlExtractor.extract(flow, "alpha");
        assertThat(alpha).isPresent();
        assertThat(alpha.get().startLine()).isEqualTo(2);
        assertThat(alpha.get().endLine()).isEqualTo(2);
        assertThat(alpha.get().yaml()).isEqualTo("alpha: { title: A }");
    }

    @Test
    void extractsLastActionBeforeFollowingTopLevelSection() {
        String yaml = """
                conch: demo
                actions:
                  only_one:
                    title: 唯一能力
                    steps:
                      - set:
                          ok: true

                # 顶层分组说明
                groups:
                  ops:
                    title: 运维
                """;
        Optional<ActionYamlExtractor.Slice> slice = ActionYamlExtractor.extract(yaml, "only_one");
        assertThat(slice).isPresent();
        assertThat(slice.get().startLine()).isEqualTo(3);
        assertThat(slice.get().endLine()).isEqualTo(7);
        assertThat(slice.get().yaml())
                .startsWith("  only_one:")
                .endsWith("ok: true")
                .doesNotContain("groups")
                .doesNotContain("顶层分组说明");
    }

    @Test
    void returnsEmptyForMissingOrMalformedInput() {
        assertThat(ActionYamlExtractor.extract(SAMPLE_YAML, "no_such_action")).isEmpty();
        assertThat(ActionYamlExtractor.extract("conch: empty\nactions: {}\n", "ping")).isEmpty();
        assertThat(ActionYamlExtractor.extract("conch: [broken", "ping")).isEmpty();
        assertThat(ActionYamlExtractor.extract("", "ping")).isEmpty();
        assertThat(ActionYamlExtractor.extract(SAMPLE_YAML, "  ")).isEmpty();
    }
}
