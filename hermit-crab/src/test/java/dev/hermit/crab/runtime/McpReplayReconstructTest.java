package dev.hermit.crab.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import dev.hermit.crab.upstream.McpCallPayload;

/** 内存副本被淘汰或进程重启后，driver: mcp 的回放要从存下的 HTTP 信封还原。 */
class McpReplayReconstructTest {

    @Test
    void contentOnlyResultComesBackAsContent() {
        McpCallPayload original = new McpCallPayload(List.of(Map.of("type", "text", "text", "hi")), null, false);
        McpCallPayload back = roundTrip(original);
        assertThat(back.content()).isEqualTo(original.content());
        assertThat(back.structuredContent()).isNull();
    }

    /** 回归：上游的 structuredContent 恰好是 {content: [...]} 时，不能被当成 MCP 的 content 块。 */
    @Test
    void structuredContentShapedLikeTheWrapperStaysStructured() {
        Map<String, Object> structured = Map.of("content", List.of("第一段", "第二段"));
        McpCallPayload original = new McpCallPayload(
                List.of(Map.of("type", "text", "text", "两段")), structured, false);
        McpCallPayload back = roundTrip(original);
        assertThat(back.structuredContent()).isEqualTo(structured);
        assertThat(back.content()).allSatisfy(block -> assertThat(block).isInstanceOf(Map.class));
    }

    private static McpCallPayload roundTrip(McpCallPayload payload) {
        String envelope = ApiJson.write(Map.of("success", true, "data", payload.httpData()));
        return Invoker.reconstructMcpPayload(ApiJson.tree(envelope));
    }
}
