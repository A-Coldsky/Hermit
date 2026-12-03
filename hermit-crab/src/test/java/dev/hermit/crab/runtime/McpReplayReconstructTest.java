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

    /** 回归：业务对象自己带 type 字段（不是 MCP 的 content 类型）时，回放曾把它当成 content 块，转 MCP 结果时抛异常。 */
    @Test
    void structuredContentWhoseItemsCarryABusinessTypeStaysStructured() {
        Map<String, Object> structured = Map.of("content", List.of(
                Map.of("type", "invoice", "no", "A-1"),
                Map.of("type", "receipt", "no", "B-2")));
        McpCallPayload original = new McpCallPayload(
                List.of(Map.of("type", "text", "text", "两张单据")), structured, false);
        McpCallPayload back = roundTrip(original);
        assertThat(back.structuredContent()).isEqualTo(structured);
        assertThat(back.content()).hasSize(1);
        assertThat(back.content().get(0)).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) back.content().get(0)).get("type")).isEqualTo("text");
    }

    @Test
    void everyMcpContentTypeIsStillRestoredAsContent() {
        List<Object> content = List.of(
                Map.of("type", "text", "text", "a"),
                Map.of("type", "image", "data", "AAAA", "mimeType", "image/png"),
                Map.of("type", "audio", "data", "AAAA", "mimeType", "audio/wav"),
                Map.of("type", "resource", "resource", Map.of("uri", "file:///a", "text", "x")),
                Map.of("type", "resource_link", "uri", "file:///a", "name", "a"));
        McpCallPayload back = roundTrip(new McpCallPayload(content, null, false));
        assertThat(back.structuredContent()).isNull();
        assertThat(back.content()).isEqualTo(content);
    }
}
