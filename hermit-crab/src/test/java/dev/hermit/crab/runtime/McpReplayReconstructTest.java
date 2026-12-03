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

    /** 落库的完整结果：重启后回放要和第一次一样，包括信封还原不了的三种情况。 */
    private static McpCallPayload persistedRoundTrip(McpCallPayload payload, boolean success) {
        java.util.LinkedHashMap<String, Object> envelope = new java.util.LinkedHashMap<>();
        envelope.put("success", success);
        envelope.put("data", payload.httpData());
        String envelopeJson = ApiJson.write(envelope);
        String stored = Invoker.persistedMcpPayload(envelopeJson, payload);
        McpCallPayload back = Invoker.parseMcpPayload(stored);
        return back != null ? back : Invoker.reconstructMcpPayload(ApiJson.tree(envelopeJson));
    }

    @Test
    void contentPlusStructuredContentSurvivesViaPersistedPayload() {
        McpCallPayload original = new McpCallPayload(
                List.of(Map.of("type", "text", "text", "订单 A-1 已创建，预计明天发货。")),
                Map.of("orderId", "A-1", "status", "created"), false);
        McpCallPayload back = persistedRoundTrip(original, true);
        assertThat(back.content()).isEqualTo(original.content());
        assertThat(back.structuredContent()).isEqualTo(original.structuredContent());
        assertThat(back.upstreamToolError()).isFalse();
    }

    @Test
    void structuredContentShapedLikeMcpContentSurvivesViaPersistedPayload() {
        Map<String, Object> structured = Map.of("content", List.of(
                Map.of("type", "text", "text", "第一条"),
                Map.of("type", "image", "data", "AAAA", "mimeType", "image/png")));
        McpCallPayload original = new McpCallPayload(
                List.of(Map.of("type", "text", "text", "已创建 2 条消息")), structured, false);
        McpCallPayload back = persistedRoundTrip(original, true);
        assertThat(back.content()).isEqualTo(original.content());
        assertThat(back.structuredContent()).isEqualTo(structured);
    }

    @Test
    void upstreamToolErrorKeepsItsStructuredContentViaPersistedPayload() {
        McpCallPayload original = new McpCallPayload(
                List.of(Map.of("type", "text", "text", "库存不足")),
                Map.of("code", "OUT_OF_STOCK", "left", 0), true);
        McpCallPayload back = persistedRoundTrip(original, false);
        assertThat(back.content()).isEqualTo(original.content());
        assertThat(back.structuredContent()).isEqualTo(original.structuredContent());
        assertThat(back.upstreamToolError()).isTrue();
    }

    /** 信封自己能原样还原时不多存一份。 */
    @Test
    void nothingExtraIsPersistedWhenTheEnvelopeAlreadyRebuildsTheResult() {
        McpCallPayload contentOnly = new McpCallPayload(
                List.of(Map.of("type", "text", "text", "hi")), null, false);
        assertThat(Invoker.persistedMcpPayload(
                ApiJson.write(Map.of("success", true, "data", contentOnly.httpData())), contentOnly)).isNull();
        McpCallPayload plainError = new McpCallPayload(
                List.of(Map.of("type", "text", "text", "失败")), null, true);
        assertThat(Invoker.persistedMcpPayload(
                ApiJson.write(Map.of("success", false, "data", plainError.httpData())), plainError)).isNull();
        assertThat(Invoker.persistedMcpPayload("{\"success\":true,\"data\":{}}", null)).isNull();
    }

    /** 旧记录没有这一列，或内容读不出来：返回 null，由调用方按信封还原。 */
    @Test
    void missingOrUnreadablePersistedPayloadFallsBackToTheEnvelope() {
        assertThat(Invoker.parseMcpPayload(null)).isNull();
        assertThat(Invoker.parseMcpPayload("")).isNull();
        assertThat(Invoker.parseMcpPayload("not json")).isNull();
        assertThat(Invoker.parseMcpPayload("{\"structuredContent\":{}}")).isNull();
    }
}
