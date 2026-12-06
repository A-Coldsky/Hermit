package dev.hermit.crab.upstream;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;

import dev.hermit.crab.gateway.RequestBodies;
import dev.hermit.crab.http.HttpMessageLimits;
import dev.hermit.crab.http.OutboundHttp;
import dev.hermit.crab.http.StaleConnectionRetry;
import dev.hermit.crab.tls.OutboundTls;
import dev.hermit.crab.tls.TransportFailure;

/**
 * Streamable HTTP。不跟随重定向，不发 {@code Origin}。
 * 版本和会话策略由调用方管理；这里负责安全收发、受限解压、SSE 解析和错误正文采集（仅限开发追踪）。
 */
public final class McpUpstreamClient implements AutoCloseable {

    static final int MAX_RESPONSE_BYTES = 5 * 1024 * 1024;
    static final int MAX_EVENT_BYTES = 1024 * 1024;
    /** 非 2xx 响应仅采集前 8 KiB 用于开发追踪（经脱敏后入库），绝不向外部调用方透出。 */
    static final int MAX_ERROR_BODY_BYTES = 8 * 1024;
    static final String ACCEPT = "application/json, text/event-stream";
    /** 读超时在定时取消之后多等的时间，让取消先到并记下原因。 */
    static final long SOCKET_GRACE_MS = 1_000;
    private static final int REPLY_THREADS = 16;
    private static final int REPLY_QUEUE = 128;
    private static final int CANCEL_THREADS = 16;
    private static final int CANCEL_QUEUE = 128;

    private static final ObjectMapper JSON = new ObjectMapper();
    /** SSE 里的方括号哨兵文本，例如 [DONE]；不是 JSON-RPC 消息。 */
    private static final int MAX_SENTINEL_CHARS = 64;
    private static final java.util.regex.Pattern SENTINEL_LABEL =
            java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_ .-]*");
    private static final ThreadLocal<Boolean> ALLOW_LOOPBACK = new ThreadLocal<>();

    private final CloseableHttpClient http;
    private final PoolingHttpClientConnectionManager pool;
    private final OutboundTls tls;
    private final ScheduledThreadPoolExecutor deadlines;
    private final ExecutorService replies;
    private final ExecutorService cancellations;
    private final AtomicBoolean closed = new AtomicBoolean();

    public McpUpstreamClient() {
        this(HttpMessageLimits.defaults());
    }

    public McpUpstreamClient(HttpMessageLimits headers) {
        this.tls = OutboundTls.current();
        this.pool = OutboundHttp.connectionManager(
                tls, headers, OutboundHttp.OTHER_CONNECT, null, checkedDns(), 8, 32);
        this.http = HttpClients.custom()
                .setConnectionManager(pool)
                .disableRedirectHandling()
                .setRetryStrategy(StaleConnectionRetry.INSTANCE)
                .disableContentCompression()
                .build();
        this.deadlines = newDeadlineExecutor();
        this.replies = newBoundedExecutor(REPLY_THREADS, REPLY_QUEUE, "hermit-mcp-reply");
        this.cancellations = newBoundedExecutor(CANCEL_THREADS, CANCEL_QUEUE, "hermit-mcp-cancel");
    }

    public RpcResult exchange(Post post) {
        if (post.body() != null && post.body().length > RequestBodies.MAX_BYTES) {
            return RpcResult.status(0, "request-too-large");
        }
        long now = System.nanoTime();
        if (now >= post.deadlineNanos()) {
            return RpcResult.deadline();
        }
        long upstreamNanos = post.timeoutMs() == null
                ? Long.MAX_VALUE
                : now + TimeUnit.MILLISECONDS.toNanos(Math.max(1, post.timeoutMs()));
        boolean upstreamFirst = upstreamNanos < post.deadlineNanos();
        long cancelAt = Math.min(upstreamNanos, post.deadlineNanos());
        HttpUriRequestBase request = new HttpUriRequestBase(post.httpMethod(), post.uri());
        long remainingMs = Math.max(1, TimeUnit.NANOSECONDS.toMillis(cancelAt - now));
        // 读超时比定时取消晚一点。两者同一时刻到期时，读超时可能先抛，此时还没记下原因，
        // 会被当成连接失败，也发不出 notifications/cancelled。
        request.setConfig(RequestConfig.custom()
                .setResponseTimeout(Timeout.ofMilliseconds(remainingMs + SOCKET_GRACE_MS))
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(Math.min(remainingMs, 15_000)))
                .setRedirectsEnabled(false)
                .build());
        applyHeaders(request, post);
        if (post.body() != null) {
            request.setEntity(new ByteArrayEntity(post.body(), org.apache.hc.core5.http.ContentType.APPLICATION_JSON));
        }
        AtomicBoolean completed = new AtomicBoolean();
        AtomicReference<String> stop = new AtomicReference<>();
        ScheduledFuture<?> cancellation = deadlines.schedule(() -> {
            if (completed.get()) {
                return;
            }
            String reason = upstreamFirst && System.nanoTime() < post.deadlineNanos() ? "upstream" : "deadline";
            boolean recorded = stop.compareAndSet(null, reason);
            request.cancel();
            if (recorded && "deadline".equals(reason) && post.notifyCancel() && post.awaitId() != null) {
                dispatchCancelled(post);
            }
        }, Math.max(1, cancelAt - System.nanoTime()), TimeUnit.NANOSECONDS);
        ALLOW_LOOPBACK.set(post.allowLoopback());
        try {
            return http.execute(request, response -> {
                int status = response.getCode();
                String session = header(response, "mcp-session-id");
                String contentType = header(response, "content-type");
                String media = mediaType(contentType);
                String contentEncoding = header(response, "content-encoding");
                boolean acceptedStatus = status == 200
                        || status == 202
                        || (status == 204 && post.awaitId() == null);
                if (!acceptedStatus) {
                    String errorBody = readErrorBody(
                            response.getEntity() == null ? null : response.getEntity().getContent(),
                            contentEncoding,
                            contentType);
                    completed.set(true);
                    return new RpcResult(RpcKind.MESSAGE, status, session, null, null, null, errorBody);
                }
                if (post.awaitId() == null || response.getEntity() == null || status == 204) {
                    drain(response.getEntity() == null ? null : response.getEntity().getContent(), 64 * 1024);
                    completed.set(true);
                    return new RpcResult(RpcKind.EMPTY, status, session, null, null);
                }
                try (InputStream rawIn = response.getEntity().getContent();
                        InputStream in = decodeContentStream(rawIn, contentEncoding)) {
                    if ("text/event-stream".equals(media)) {
                        JsonNode message = readSse(in, post, charsetOf(contentType));
                        completed.set(true);
                        return new RpcResult(RpcKind.MESSAGE, status, session, message, null);
                    }
                    byte[] bytes = readLimited(in, MAX_RESPONSE_BYTES);
                    completed.set(true);
                    if (bytes.length == 0) {
                        return new RpcResult(RpcKind.EMPTY, status, session, null, null);
                    }
                    JsonNode parsed = parseJson(bytes, contentType);
                    JsonNode matched = unwrapResponse(parsed, post);
                    return new RpcResult(
                            RpcKind.MESSAGE, status, session, matched, matched == null ? "incomplete" : null);
                }
            });
        } catch (TooLarge ex) {
            return RpcResult.tooLarge();
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            return new RpcResult(RpcKind.MESSAGE, 200, null, null, "invalid-json");
        } catch (IOException ex) {
            if (causedBy(ex, TooLarge.class)) {
                return RpcResult.tooLarge();
            }
            if (causedBy(ex, ZipException.class)) {
                return new RpcResult(RpcKind.MESSAGE, 200, null, null, "invalid-encoding");
            }
            if ("sse-ended".equals(ex.getMessage()) || causedMessage(ex, "sse-ended")) {
                return new RpcResult(RpcKind.MESSAGE, 200, null, null, "incomplete");
            }
            if ("hermit-rejected-address".equals(ex.getMessage())
                    || (ex.getCause() != null && "hermit-rejected-address".equals(ex.getCause().getMessage()))) {
                return RpcResult.address();
            }
            if (causedBy(ex, SocketTimeoutException.class)) {
                // 读超时抢在定时取消之前：按到期的是哪一个记原因，截止时间到了照样通知上游取消。
                stopped(stop, upstreamFirst ? "upstream" : "deadline", post);
            }
            if ("upstream".equals(stop.get())) {
                return RpcResult.upstreamTimeout();
            }
            if ("deadline".equals(stop.get()) || System.nanoTime() >= post.deadlineNanos()) {
                return RpcResult.deadline();
            }
            TransportFailure.View view = TransportFailure.observe(
                    ex, post.uri().getHost(), TransportFailure.portOf(post.uri()));
            return RpcResult.connect(view.message(), view.fields());
        } catch (RuntimeException ex) {
            if (causedBy(ex, TooLarge.class)) {
                return RpcResult.tooLarge();
            }
            if ("upstream".equals(stop.get())) {
                return RpcResult.upstreamTimeout();
            }
            if ("deadline".equals(stop.get()) || System.nanoTime() >= post.deadlineNanos()) {
                return RpcResult.deadline();
            }
            throw ex;
        } finally {
            completed.set(true);
            cancellation.cancel(false);
            ALLOW_LOOPBACK.remove();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        replies.shutdownNow();
        cancellations.shutdownNow();
        deadlines.shutdownNow();
        tls.untrack(pool);
        try {
            http.close();
        } catch (IOException ignored) {
            // 关闭失败不影响进程退出。
        }
    }

    private JsonNode readSse(InputStream in, Post post, Charset charset) throws IOException {
        Charset effective = charset == null ? StandardCharsets.UTF_8 : charset;
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        String eventType = "";
        boolean sawData = false;
        boolean firstLine = true;
        int total = 0;
        byte[] buf = new byte[8192];
        int read;
        while ((read = in.read(buf)) != -1) {
            for (int i = 0; i < read; i++) {
                total++;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new TooLarge();
                }
                int value = buf[i] & 0xff;
                if (value != '\n') {
                    line.write(value);
                    if (line.size() > MAX_EVENT_BYTES + 64) {
                        throw new TooLarge();
                    }
                    continue;
                }
                String text = line.toString(effective);
                line.reset();
                if (firstLine) {
                    firstLine = false;
                    if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
                        text = text.substring(1);
                    }
                }
                if (text.endsWith("\r")) {
                    text = text.substring(0, text.length() - 1);
                }
                if (!text.isEmpty()) {
                    String updatedEvent = parseSseField(text, data, sawData, effective);
                    if (updatedEvent != null) {
                        eventType = updatedEvent;
                    } else if (isDataField(text)) {
                        sawData = true;
                    }
                    continue;
                }
                if (!sawData) {
                    data.reset();
                    eventType = "";
                    continue;
                }
                byte[] payload = data.toByteArray();
                data.reset();
                String currentEvent = eventType;
                eventType = "";
                sawData = false;
                JsonNode matched = dispatchSseEvent(currentEvent, payload, post, effective);
                if (matched != null) {
                    return matched;
                }
            }
        }
        // 流结束前未补空行时，仍派发最后一条已完整收到的事件（不少简写 SSE 服务端会在发送 data 后直接关闭连接）。
        if (line.size() > 0) {
            String text = line.toString(effective);
            if (firstLine && !text.isEmpty() && text.charAt(0) == '\uFEFF') {
                text = text.substring(1);
            }
            if (text.endsWith("\r")) {
                text = text.substring(0, text.length() - 1);
            }
            if (!text.isEmpty()) {
                String updatedEvent = parseSseField(text, data, sawData, effective);
                if (updatedEvent != null) {
                    eventType = updatedEvent;
                } else if (isDataField(text)) {
                    sawData = true;
                }
            }
        }
        if (sawData) {
            JsonNode matched = dispatchSseEvent(eventType, data.toByteArray(), post, effective);
            if (matched != null) {
                return matched;
            }
        }
        throw new IOException("sse-ended");
    }

    private static boolean isDataField(String text) {
        if (text.isEmpty() || text.charAt(0) == ':') {
            return false;
        }
        int colon = text.indexOf(':');
        String field = colon < 0 ? text : text.substring(0, colon);
        return "data".equals(field);
    }

    /** 解析单行 SSE 字段：返回非 null 表示更新了 {@code event} 类型，{@code data} 直接追加进缓冲。 */
    private static String parseSseField(
            String text,
            ByteArrayOutputStream data,
            boolean sawData,
            Charset charset
    ) throws IOException {
        if (text.isEmpty() || text.charAt(0) == ':') {
            return null;
        }
        int colon = text.indexOf(':');
        String field = colon < 0 ? text : text.substring(0, colon);
        String raw = colon < 0 ? "" : text.substring(colon + 1);
        if (raw.startsWith(" ")) {
            raw = raw.substring(1);
        }
        if ("event".equals(field)) {
            return raw.trim();
        }
        if ("data".equals(field)) {
            if (sawData) {
                data.write('\n');
            }
            byte[] encoded = raw.getBytes(charset);
            if (data.size() + encoded.length > MAX_EVENT_BYTES) {
                throw new TooLarge();
            }
            data.write(encoded);
        }
        return null;
    }

    private JsonNode dispatchSseEvent(String eventType, byte[] payload, Post post, Charset charset) throws IOException {
        if (payload == null || payload.length == 0) {
            return null;
        }
        // 非默认、非 message 的命名事件（如 event: ping / keepalive / endpoint）不是 JSON-RPC 消息。
        if (eventType != null && !eventType.isEmpty() && !"message".equalsIgnoreCase(eventType)) {
            return null;
        }
        String text = new String(payload, charset).strip();
        if (text.isEmpty()) {
            return null;
        }
        char first = text.charAt(0);
        // 跳过非 JSON 心跳或哨兵文本（例如 data: ping / data: [DONE]），避免中断整次调用。
        if (first != '{' && first != '[') {
            return null;
        }
        JsonNode node;
        try {
            node = JSON.readTree(text);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            if (isBracketSentinel(text)) {
                // [DONE] 这类方括号哨兵不是 JSON，跳过；其它读不出的仍算坏响应。
                return null;
            }
            throw ex;
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                if (serverRequest(item)) {
                    replyMethodNotFound(post, item.get("id"));
                } else if (matches(item, post.awaitId())) {
                    return item;
                }
            }
            return null;
        }
        if (serverRequest(node)) {
            replyMethodNotFound(post, node.get("id"));
            return null;
        }
        return matches(node, post.awaitId()) ? node : null;
    }

    static boolean isBracketSentinel(String text) {
        if (text == null || text.length() < 3 || text.length() > MAX_SENTINEL_CHARS) {
            return false;
        }
        if (text.charAt(0) != '[' || text.charAt(text.length() - 1) != ']') {
            return false;
        }
        String inner = text.substring(1, text.length() - 1).strip();
        return !inner.isEmpty() && SENTINEL_LABEL.matcher(inner).matches();
    }

    private static boolean isNullIdError(JsonNode node) {
        return node != null && node.isObject() && node.has("error")
                && (!node.has("id") || node.get("id").isNull());
    }

    private JsonNode unwrapResponse(JsonNode parsed, Post post) {
        if (parsed == null) {
            return null;
        }
        if (!parsed.isArray()) {
            // 单个对象也要对上本次请求的 id；id 为 null 的错误（如解析错误）照常交回。
            if (serverRequest(parsed)) {
                replyMethodNotFound(post, parsed.get("id"));
                return null;
            }
            return matches(parsed, post.awaitId()) || isNullIdError(parsed) ? parsed : null;
        }
        JsonNode fallbackError = null;
        for (JsonNode item : parsed) {
            if (serverRequest(item)) {
                replyMethodNotFound(post, item.get("id"));
            } else if (matches(item, post.awaitId())) {
                return item;
            } else if (fallbackError == null && isNullIdError(item)) {
                fallbackError = item;
            }
        }
        return fallbackError;
    }

    private void replyMethodNotFound(Post post, JsonNode id) {
        if (closed.get() || id == null || id.isNull()) {
            return;
        }
        replies.execute(() -> {
            if (closed.get()) {
                return;
            }
            ObjectNode body = JSON.createObjectNode();
            body.put("jsonrpc", "2.0");
            body.set("id", id.deepCopy());
            ObjectNode error = body.putObject("error");
            error.put("code", -32601);
            error.put("message", "Method not found");
            byte[] bytes;
            try {
                bytes = JSON.writeValueAsBytes(body);
            } catch (IOException ex) {
                return;
            }
            Post reply = new Post(
                    "POST",
                    post.uri(),
                    post.headers(),
                    post.sessionId(),
                    post.protocol(),
                    bytes,
                    null,
                    Math.min(post.deadlineNanos(), System.nanoTime() + TimeUnit.SECONDS.toNanos(5)),
                    5_000L,
                    post.allowLoopback(),
                    false);
            try {
                exchange(reply);
            } catch (RuntimeException ignored) {
                // 反向请求答不上时，原调用会以工具错误或超时结束。
            }
        });
    }

    private void dispatchCancelled(Post post) {
        if (closed.get() || post.sessionId() == null || post.awaitId() == null) {
            return;
        }
        cancellations.execute(() -> {
            if (!closed.get()) {
                sendCancelled(post);
            }
        });
    }

    private void sendCancelled(Post post) {
        if (post.sessionId() == null || post.awaitId() == null) {
            return;
        }
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("method", "notifications/cancelled");
        ObjectNode params = body.putObject("params");
        params.put("requestId", post.awaitId());
        params.put("reason", "deadline");
        byte[] bytes;
        try {
            bytes = JSON.writeValueAsBytes(body);
        } catch (IOException ex) {
            return;
        }
        Post notice = new Post(
                "POST",
                post.uri(),
                post.headers(),
                post.sessionId(),
                post.protocol(),
                bytes,
                null,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(2),
                2_000L,
                post.allowLoopback(),
                false);
        try {
            exchange(notice);
        } catch (RuntimeException ignored) {
            // 取消通知失败时仍然结束这次读取。
        }
    }

    /** 只有第一次记下的原因算数；截止时间到期的那一次负责发 {@code notifications/cancelled}。 */
    private void stopped(AtomicReference<String> stop, String reason, Post post) {
        if (!stop.compareAndSet(null, reason)) {
            return;
        }
        if ("deadline".equals(reason) && post.notifyCancel() && post.awaitId() != null) {
            dispatchCancelled(post);
        }
    }

    private static boolean causedBy(Throwable error, Class<? extends Throwable> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean causedMessage(Throwable error, String message) {
        Throwable current = error;
        while (current != null) {
            if (message.equals(current.getMessage())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean serverRequest(JsonNode node) {
        return node != null
                && node.isObject()
                && node.hasNonNull("method")
                && node.has("id")
                && !node.get("id").isNull()
                && !node.has("result")
                && !node.has("error");
    }

    private static boolean matches(JsonNode node, long awaitId) {
        if (node == null || !node.isObject() || !node.has("id") || node.get("id").isNull()) {
            return false;
        }
        if (!node.has("result") && !node.has("error")) {
            return false;
        }
        JsonNode id = node.get("id");
        return (id.isIntegralNumber() && id.longValue() == awaitId)
                || (id.isTextual() && String.valueOf(awaitId).equals(id.asText()));
    }

    private static void applyHeaders(HttpUriRequestBase request, Post post) {
        request.setHeader("Accept", ACCEPT);
        if (post.body() != null) {
            request.setHeader("Content-Type", "application/json");
        }
        if (post.sessionId() != null && !post.sessionId().isBlank()) {
            request.setHeader("Mcp-Session-Id", post.sessionId());
        }
        if (post.protocol() != null && !post.protocol().isBlank()) {
            request.setHeader("MCP-Protocol-Version", post.protocol());
        }
        if (post.headers() != null) {
            for (Map.Entry<String, String> entry : post.headers().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    request.setHeader(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    private static String header(org.apache.hc.core5.http.HttpResponse response, String name) {
        for (Header header : response.getHeaders()) {
            if (header.getName() != null && header.getName().equalsIgnoreCase(name)) {
                return header.getValue();
            }
        }
        return null;
    }

    static String mediaType(String header) {
        if (header == null) {
            return "";
        }
        int semi = header.indexOf(';');
        String value = semi < 0 ? header : header.substring(0, semi);
        return value.trim().toLowerCase(Locale.ROOT);
    }

    static Charset charsetOf(String contentType) {
        if (contentType == null) {
            return null;
        }
        String[] parts = contentType.split(";");
        for (int i = 1; i < parts.length; i++) {
            String param = parts[i].trim();
            if (param.regionMatches(true, 0, "charset=", 0, "charset=".length())) {
                String value = param.substring("charset=".length()).trim();
                if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    value = value.substring(1, value.length() - 1).trim();
                }
                if (value.isEmpty()) {
                    return null;
                }
                try {
                    return Charset.forName(value);
                } catch (IllegalCharsetNameException | UnsupportedCharsetException ex) {
                    return null;
                }
            }
        }
        return null;
    }

    private static JsonNode parseJson(byte[] bytes, String contentType) throws IOException {
        Charset charset = charsetOf(contentType);
        if (charset != null
                && !StandardCharsets.UTF_8.equals(charset)
                && !StandardCharsets.UTF_16.equals(charset)
                && !StandardCharsets.UTF_16BE.equals(charset)
                && !StandardCharsets.UTF_16LE.equals(charset)) {
            return JSON.readTree(new String(bytes, charset));
        }
        return JSON.readTree(bytes);
    }

    /**
     * 即使客户端未主动发 {@code Accept-Encoding}，部分反代或网关仍可能强行返回 gzip/deflate。
     * 这里在读取上限（{@link #MAX_RESPONSE_BYTES}）约束下安全流式解压，避免把压缩字节直接送进 JSON/SSE 解析器。
     */
    private static InputStream decodeContentStream(InputStream rawIn, String contentEncoding) throws IOException {
        if (rawIn == null || contentEncoding == null || contentEncoding.isBlank()) {
            return rawIn;
        }
        String normalized = contentEncoding.trim().toLowerCase(Locale.ROOT);
        int comma = normalized.indexOf(',');
        if (comma >= 0) {
            normalized = normalized.substring(0, comma).trim();
        }
        if (normalized.isEmpty() || "identity".equals(normalized)) {
            return rawIn;
        }
        if ("gzip".equals(normalized) || "x-gzip".equals(normalized)) {
            PushbackInputStream peek = new PushbackInputStream(rawIn, 2);
            byte[] head = new byte[2];
            int count = peek.read(head);
            if (count <= 0) {
                return peek;
            }
            peek.unread(head, 0, count);
            return new GZIPInputStream(peek, 8192);
        }
        if ("deflate".equals(normalized)) {
            PushbackInputStream peek = new PushbackInputStream(rawIn, 2);
            byte[] head = new byte[2];
            int count = peek.read(head);
            if (count <= 0) {
                return peek;
            }
            peek.unread(head, 0, count);
            boolean zlibHeader = count == 2
                    && (head[0] & 0x0f) == 8
                    && ((((head[0] & 0xff) << 8) | (head[1] & 0xff)) % 31) == 0;
            Inflater inflater = new Inflater(!zlibHeader);
            return new InflaterInputStream(peek, inflater, 8192) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        inflater.end();
                    }
                }
            };
        }
        return rawIn;
    }

    private static String readErrorBody(InputStream rawIn, String contentEncoding, String contentType) throws IOException {
        if (rawIn == null) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        InputStream decoded = null;
        try (InputStream stream = rawIn) {
            try {
                decoded = decodeContentStream(stream, contentEncoding);
                byte[] buf = new byte[4096];
                int read;
                while (out.size() < MAX_ERROR_BODY_BYTES && (read = decoded.read(buf)) != -1) {
                    int keep = Math.min(read, MAX_ERROR_BODY_BYTES - out.size());
                    out.write(buf, 0, keep);
                }
            } catch (ZipException | EOFException ignored) {
                // 异常错误页声明了压缩头但实际为空、明文或被截断时，保留已解码前缀且不影响按原状态码结束。
            } finally {
                try {
                    byte[] skip = new byte[4096];
                    int drained = 0;
                    int read;
                    while (drained < 64 * 1024 && (read = stream.read(skip)) != -1) {
                        drained += read;
                    }
                } catch (IOException ignored) {
                    // 排空阶段发生提前断连不应覆盖已拿到的 HTTP 状态码，也不应阻断解码流释放。
                } finally {
                    if (decoded != null && decoded != stream) {
                        try {
                            decoded.close();
                        } catch (IOException ignored) {
                            // 关闭解码包装流以释放底层 Inflater 句柄。
                        }
                    }
                }
            }
        }
        return decodeErrorText(out.toByteArray(), contentType);
    }

    static String decodeErrorText(byte[] bytes, String contentType) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        Charset declared = charsetOf(contentType);
        String text;
        if (declared != null) {
            text = new String(bytes, declared);
        } else {
            try {
                CharsetDecoder strictUtf8 = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
                text = strictUtf8.decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException ex) {
                // 国内企业内网服务常见未声明 charset 的 GBK/GB18030 错误报文。
                text = new String(bytes, Charset.forName("GB18030"));
            }
        }
        String trimmed = text.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static byte[] readLimited(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int read;
        while ((read = in.read(buf)) != -1) {
            if (out.size() + read > max) {
                throw new TooLarge();
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    private static void drain(InputStream in, int max) throws IOException {
        if (in == null) {
            return;
        }
        try (InputStream stream = in) {
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = stream.read(buf)) != -1) {
                total += read;
                if (total > max) {
                    return;
                }
            }
        }
    }

    private static DnsResolver checkedDns() {
        return new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                InetAddress[] all = InetAddress.getAllByName(host);
                boolean allow = Boolean.TRUE.equals(ALLOW_LOOPBACK.get());
                for (InetAddress address : all) {
                    if (McpAddressGuard.rejected(address, allow)) {
                        throw new UnknownHostException("hermit-rejected-address");
                    }
                }
                return all;
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };
    }

    private static ScheduledThreadPoolExecutor newDeadlineExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(2, task -> {
            Thread thread = new Thread(task, "hermit-mcp-deadline");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private static ThreadPoolExecutor newBoundedExecutor(int maxThreads, int queueCapacity, String threadName) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                maxThreads,
                maxThreads,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queueCapacity),
                task -> {
                    Thread thread = new Thread(task, threadName);
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.DiscardPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    public record Post(
            String httpMethod,
            URI uri,
            Map<String, String> headers,
            String sessionId,
            String protocol,
            byte[] body,
            Long awaitId,
            long deadlineNanos,
            Long timeoutMs,
            boolean allowLoopback,
            boolean notifyCancel
    ) {
    }

    public enum RpcKind {
        MESSAGE,
        EMPTY,
        DEADLINE,
        UPSTREAM_TIMEOUT,
        TOO_LARGE,
        CONNECT,
        ADDRESS
    }

    public record RpcResult(
            RpcKind kind,
            int status,
            String sessionId,
            JsonNode message,
            String detail,
            Map<String, Object> transport,
            String errorBody
    ) {
        public RpcResult(RpcKind kind, int status, String sessionId, JsonNode message, String detail) {
            this(kind, status, sessionId, message, detail, null, null);
        }

        public RpcResult(
                RpcKind kind,
                int status,
                String sessionId,
                JsonNode message,
                String detail,
                Map<String, Object> transport
        ) {
            this(kind, status, sessionId, message, detail, transport, null);
        }

        static RpcResult deadline() {
            return new RpcResult(RpcKind.DEADLINE, 0, null, null, null);
        }

        static RpcResult upstreamTimeout() {
            return new RpcResult(RpcKind.UPSTREAM_TIMEOUT, 0, null, null, null);
        }

        static RpcResult tooLarge() {
            return new RpcResult(RpcKind.TOO_LARGE, 0, null, null, null);
        }

        static RpcResult connect() {
            return new RpcResult(RpcKind.CONNECT, 0, null, null, null);
        }

        static RpcResult connect(String detail, Map<String, Object> transport) {
            return new RpcResult(RpcKind.CONNECT, 0, null, null, detail, transport);
        }

        static RpcResult address() {
            return new RpcResult(RpcKind.ADDRESS, 0, null, null, null);
        }

        static RpcResult status(int status, String detail) {
            return new RpcResult(RpcKind.MESSAGE, status, null, null, detail);
        }
    }

    private static final class TooLarge extends IOException {
    }
}
