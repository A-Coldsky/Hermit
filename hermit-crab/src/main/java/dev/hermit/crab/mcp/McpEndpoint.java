package dev.hermit.crab.mcp;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import dev.hermit.crab.engine.CrabVersion;
import dev.hermit.crab.gateway.Loopback;
import dev.hermit.crab.gateway.RequestBodies;
import dev.hermit.crab.runtime.ApiEnvelope;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.store.ApiKeyPrincipal;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * Streamable HTTP on Javalin. The SDK servlet transport is compiled against Jakarta Servlet 6.1,
 * which Jetty 11 (Javalin 6) does not provide, and its tool list is global, so it cannot hide
 * capabilities outside an API key. Tool definitions still use the SDK schema types.
 */
public final class McpEndpoint {
    static final Duration IDLE_LIMIT = Duration.ofHours(1);
    static final Duration KEEP_ALIVE_INTERVAL = Duration.ofSeconds(15);
    static final int MAX_SESSIONS = 1000;

    private static final Logger LOG = Logger.getLogger(McpEndpoint.class.getName());
    private static final String SESSION_HEADER = "Mcp-Session-Id";
    private static final String TRACE = "hermit.mcp.traceId";
    private static final String OAUTH_DISCOVERY_BODY =
            "OAuth discovery is not enabled on this server. Configure a static Hermit API Key via Authorization: Bearer <API Key>.";
    private static final String REGISTER_ERROR_BODY = McpJson.write(Map.of(
            "error", "invalid_client_metadata",
            "error_description",
            "Dynamic client registration is not supported. Configure a static Hermit API Key in Authorization: Bearer <API Key> and disable oauth in your MCP client."));
    private static final String TOKEN_ERROR_BODY = McpJson.write(Map.of(
            "error", "unsupported_grant_type",
            "error_description",
            "Token issuance is not supported. Configure a static Hermit API Key in Authorization: Bearer <API Key> and disable oauth in your MCP client."));
    /** 恒定目录模式（mcp.direct_limit == 0）下 tools/list 永不变动，声明 listChanged=false 避免扰动客户端缓存。 */
    private static final McpSchema.ServerCapabilities CAPABILITIES_DIRECTORY = McpSchema.ServerCapabilities.builder()
            .tools(false)
            .resources(false, true)
            .build();
    private static final McpSchema.ServerCapabilities CAPABILITIES_DIRECT = McpSchema.ServerCapabilities.builder()
            .tools(true)
            .resources(false, true)
            .build();
    private static final McpSchema.Implementation SERVER_INFO = McpSchema.Implementation.builder(
            "hermit-crab", CrabVersion.CURRENT.toString()).build();

    private final CrabRuntime runtime;
    private final McpCatalog catalog;
    private final McpCalls calls;
    private final Clock clock;
    private final long idleMillis;
    private final long keepAliveMillis;
    private final int maxSessions;
    private final Map<String, McpSession> sessions = new ConcurrentHashMap<>();
    private final Object sessionLock = new Object();
    private final AtomicLong useSequence = new AtomicLong();
    private final ScheduledExecutorService sweeper;
    private final AtomicBoolean closed = new AtomicBoolean();

    public McpEndpoint(CrabRuntime runtime) {
        this(runtime, Clock.systemUTC(), IDLE_LIMIT, KEEP_ALIVE_INTERVAL, MAX_SESSIONS);
    }

    McpEndpoint(CrabRuntime runtime, Clock clock, Duration idleLimit, int maxSessions) {
        this(runtime, clock, idleLimit, KEEP_ALIVE_INTERVAL, maxSessions);
    }

    McpEndpoint(CrabRuntime runtime, Clock clock, Duration idleLimit, Duration keepAliveInterval, int maxSessions) {
        this.runtime = runtime;
        this.catalog = new McpCatalog(runtime.registry(), runtime::disabled,
                () -> runtime.debug().get().enabled(), runtime.config().mcpDirectLimit());
        this.calls = new McpCalls(runtime, catalog);
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.idleMillis = (idleLimit == null ? IDLE_LIMIT : idleLimit).toMillis();
        long interval = (keepAliveInterval == null ? KEEP_ALIVE_INTERVAL : keepAliveInterval).toMillis();
        this.keepAliveMillis = Math.max(1L, interval);
        this.maxSessions = maxSessions;
        runtime.registry().addListener(this::broadcastChanges);
        runtime.addCatalogListener(this::broadcastChanges);
        runtime.addApiKeyListener(this::onApiKeyChanged);
        this.sweeper = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "mcp-session-sweep");
            thread.setDaemon(true);
            return thread;
        });
        this.sweeper.scheduleWithFixedDelay(this::sweepQuietly, 1, 1, TimeUnit.MINUTES);
    }

    public void register(Javalin http) {
        http.post("/mcp", this::post);
        http.get("/mcp", this::get);
        http.delete("/mcp", this::delete);
        http.put("/mcp", this::methodNotAllowed);
        http.patch("/mcp", this::methodNotAllowed);
        http.head("/mcp", this::methodNotAllowed);
        http.options("/mcp", this::methodNotAllowed);

        // RFC 9728 / RFC 8414 / OIDC discovery: return plain-text 404 (not Crab REST JSON)
        // so MCP SDK clients recognize OAuth is not enabled instead of failing OAuth schema parsing.
        registerOAuthDiscovery(http, "/.well-known/oauth-protected-resource");
        registerOAuthDiscovery(http, "/.well-known/oauth-protected-resource/<path>");
        registerOAuthDiscovery(http, "/.well-known/oauth-authorization-server");
        registerOAuthDiscovery(http, "/.well-known/oauth-authorization-server/<path>");
        registerOAuthDiscovery(http, "/.well-known/openid-configuration");
        registerOAuthDiscovery(http, "/.well-known/openid-configuration/<path>");
        registerOAuthDiscovery(http, "/mcp/.well-known/oauth-protected-resource");
        registerOAuthDiscovery(http, "/mcp/.well-known/oauth-authorization-server");
        registerOAuthDiscovery(http, "/mcp/.well-known/openid-configuration");

        // RFC 7591 / RFC 6749 fallback endpoints probed by MCP SDK clients when discovery is absent:
        // answer with standard string-error OAuth JSON (never Crab REST object error) unless shadowed by user alias.
        Map<String, String> aliases = runtime.config().aliases();
        if (!aliases.containsKey("/register")) {
            http.post("/register", ctx -> oauthEndpointUnsupported(ctx, REGISTER_ERROR_BODY));
        }
        if (!aliases.containsKey("/token")) {
            http.post("/token", ctx -> oauthEndpointUnsupported(ctx, TOKEN_ERROR_BODY));
        }
    }

    private void registerOAuthDiscovery(Javalin http, String path) {
        http.get(path, this::oauthDiscoveryNotEnabled);
        http.head(path, this::oauthDiscoveryNotEnabled);
    }

    int openSessions() {
        synchronized (sessionLock) {
            return sessions.size();
        }
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        sweeper.shutdownNow();
        synchronized (sessionLock) {
            for (McpSession session : sessions.values()) {
                session.wake();
            }
            sessions.clear();
        }
    }

    private void broadcastChanges() {
        if (closed.get() || sessions.isEmpty()) {
            return;
        }
        boolean notifyTools = runtime.config().mcpDirectLimit() > 0;
        String tools = notifyTools ? notification(McpSchema.METHOD_NOTIFICATION_TOOLS_LIST_CHANGED) : null;
        String resources = notification(McpSchema.METHOD_NOTIFICATION_RESOURCES_LIST_CHANGED);
        for (McpSession session : sessions.values()) {
            for (McpSession.Sink sink : snapshotSinks(session)) {
                if (tools != null) {
                    sink.queue.offer(tools);
                }
                sink.queue.offer(resources);
            }
        }
    }

    private void onApiKeyChanged(dev.hermit.crab.runtime.ConchAdmin.ApiKeyChange change) {
        if (closed.get() || change == null || change.apiKeyId() == null) {
            return;
        }
        if (change.revoked()) {
            ArrayList<McpSession> evicted = new ArrayList<>();
            synchronized (sessionLock) {
                for (McpSession session : List.copyOf(sessions.values())) {
                    if (change.apiKeyId().equals(session.apiKeyId) && sessions.remove(session.id, session)) {
                        evicted.add(session);
                    }
                }
            }
            for (McpSession session : evicted) {
                session.wake();
            }
            return;
        }
        if (!change.scopeChanged() || sessions.isEmpty()) {
            return;
        }
        boolean notifyTools = runtime.config().mcpDirectLimit() > 0 || change.readOnlyChanged();
        String tools = notifyTools ? notification(McpSchema.METHOD_NOTIFICATION_TOOLS_LIST_CHANGED) : null;
        String resources = notification(McpSchema.METHOD_NOTIFICATION_RESOURCES_LIST_CHANGED);
        for (McpSession session : sessions.values()) {
            if (!change.apiKeyId().equals(session.apiKeyId)) {
                continue;
            }
            for (McpSession.Sink sink : snapshotSinks(session)) {
                if (tools != null) {
                    sink.queue.offer(tools);
                }
                sink.queue.offer(resources);
            }
        }
    }

    private void post(Context ctx) {
        if (closed.get()) {
            return;
        }
        if (!acceptOrigin(ctx)) {
            return;
        }
        sweep();
        Optional<ApiKeyPrincipal> principal = authenticate(ctx);
        if (principal.isEmpty()) {
            return;
        }
        JsonNode message;
        try {
            message = McpJson.tree(RequestBodies.read(ctx.req()));
        } catch (RequestBodies.BodyTooLargeException ex) {
            writeRpcError(ctx, null, McpErrors.requestTooLarge(), null);
            return;
        } catch (IllegalArgumentException ex) {
            writeRpcError(ctx, null, McpErrors.parseError(), null);
            return;
        } catch (IOException ex) {
            writeRpcError(ctx, null, McpErrors.parseError(), null);
            return;
        }
        try {
            dispatch(ctx, principal.get(), message);
        } catch (RuntimeException ex) {
            LOG.warning("mcp request failed: " + ex.getClass().getName());
            if (!ctx.res().isCommitted()) {
                writeRpcError(ctx, id(message), McpErrors.internalError(), null);
            }
        }
    }

    private void dispatch(Context ctx, ApiKeyPrincipal principal, JsonNode message) {
        if (!isInitialize(message) && !acceptProtocolHeader(ctx, id(message))) {
            return;
        }
        if (!message.isObject() || !"2.0".equals(message.path("jsonrpc").asText())) {
            writeRpcError(ctx, id(message), McpErrors.invalidRequest(), null);
            return;
        }
        boolean hasMethod = message.hasNonNull("method");
        JsonNode id = id(message);
        boolean hasId = id != null;
        if (!hasMethod && hasId && (message.has("result") || message.has("error"))) {
            McpSession session = requireSession(ctx, principal, id);
            if (session == null) {
                return;
            }
            session.complete(id, message.get("result"), message.hasNonNull("error"));
            accepted(ctx, session);
            return;
        }
        if (!hasMethod) {
            writeRpcError(ctx, id, McpErrors.invalidRequest(), null);
            return;
        }
        String method = message.path("method").asText();
        if (!hasId) {
            McpSession session = requireSession(ctx, principal, null);
            if (session == null) {
                return;
            }
            accepted(ctx, session);
            return;
        }
        if ("initialize".equals(method)) {
            initialize(ctx, principal, id, message.get("params"));
            return;
        }
        McpSession session = requireSession(ctx, principal, id);
        if (session == null) {
            return;
        }
        switch (method) {
            case "ping" -> writeResult(ctx, id, Map.of(), session);
            case "tools/list" -> writeResult(ctx, id,
                    McpSchema.ListToolsResult.builder(catalog.tools(
                            principal, session.protocolVersion, Loopback.address(ctx.req().getRemoteAddr()))).build(),
                    session);
            case "tools/call" -> callTool(ctx, principal, id, message.get("params"), session);
            case "resources/list" -> writeResult(ctx, id,
                    McpSchema.ListResourcesResult.builder(catalog.resources(
                            principal, Loopback.address(ctx.req().getRemoteAddr()))).build(),
                    session);
            case "resources/templates/list" -> writeResult(ctx, id, Map.of("resourceTemplates", List.of()), session);
            case "resources/read" -> readResource(ctx, principal, id, message.get("params"), session);
            default -> writeRpcError(ctx, id, McpErrors.methodNotFound(), session);
        }
    }

    private void initialize(Context ctx, ApiKeyPrincipal principal, JsonNode id, JsonNode params) {
        McpSchema.InitializeRequest request;
        try {
            request = McpJson.convert(params, McpSchema.InitializeRequest.class);
        } catch (IllegalArgumentException ex) {
            writeRpcError(ctx, id, McpErrors.invalidParams(), null);
            return;
        }
        String protocol = McpTransportPolicy.negotiate(request.protocolVersion());
        if (protocol == null) {
            writeRpcError(ctx, id, McpErrors.unsupportedProtocolVersion(), null);
            return;
        }
        McpSession session = new McpSession(UUID.randomUUID().toString(), principal.id(), protocol, request.capabilities());
        synchronized (sessionLock) {
            reap(clock.millis());
            session.touch(clock.millis(), useSequence.incrementAndGet());
            sessions.put(session.id, session);
            trim();
        }
        McpSchema.ServerCapabilities capabilities =
                runtime.config().mcpDirectLimit() == 0 ? CAPABILITIES_DIRECTORY : CAPABILITIES_DIRECT;
        McpSchema.InitializeResult result = McpSchema.InitializeResult.builder(protocol, capabilities, SERVER_INFO)
                .instructions(McpCatalog.INSTRUCTIONS)
                .build();
        writeResult(ctx, id, result, session);
    }

    private void readResource(Context ctx, ApiKeyPrincipal principal, JsonNode id, JsonNode params, McpSession session) {
        McpSchema.ReadResourceRequest request;
        try {
            request = McpJson.convert(params, McpSchema.ReadResourceRequest.class);
        } catch (IllegalArgumentException ex) {
            writeRpcError(ctx, id, McpErrors.invalidParams(), session);
            return;
        }
        try {
            runtime.requireUnlocked();
        } catch (dev.hermit.crab.runtime.ClientLockedException ex) {
            writeRpcError(ctx, id, McpErrors.clientLocked(ex.getMessage()), session);
            return;
        }
        if (AuthoringGuide.URI.equals(request.uri()) && (principal == null || !principal.scope().devTools())) {
            writeRpcError(ctx, id, McpErrors.resourceNotFound(), session);
            return;
        }
        if (AuthoringGuide.URI.equals(request.uri()) && !Loopback.address(ctx.req().getRemoteAddr())) {
            writeRpcError(ctx, id, McpErrors.authoringRemote(), session);
            return;
        }
        if (AuthoringGuide.URI.equals(request.uri()) && !runtime.debug().get().enabled()) {
            writeRpcError(ctx, id, McpErrors.devModeClosed(), session);
            return;
        }
        Optional<String> guide = catalog.guide(principal, request.uri());
        if (guide.isEmpty()) {
            writeRpcError(ctx, id, McpErrors.resourceNotFound(), session);
            return;
        }
        McpSchema.TextResourceContents contents = McpSchema.TextResourceContents.builder(request.uri(), guide.get())
                .mimeType("text/markdown")
                .build();
        writeResult(ctx, id, McpSchema.ReadResourceResult.builder(java.util.List.of(contents)).build(), session);
    }

    private void get(Context ctx) {
        if (closed.get()) {
            return;
        }
        if (!acceptOrigin(ctx) || !acceptProtocolHeader(ctx, null)) {
            return;
        }
        sweep();
        Optional<ApiKeyPrincipal> principal = authenticate(ctx);
        if (principal.isEmpty()) {
            return;
        }
        McpSession session = requireSession(ctx, principal.get(), null);
        if (session == null) {
            return;
        }
        McpSession.Sink sink = session.openSink();
        if (sink == null) {
            boolean gone = session.closed.get();
            writeRpcError(ctx, null, gone ? McpErrors.sessionNotFound() : McpErrors.tooManyStreams(),
                    gone ? null : session);
            return;
        }
        try {
            ctx.status(200);
            ctx.contentType("text/event-stream; charset=utf-8");
            ctx.header("Cache-Control", "no-cache");
            ctx.header(SESSION_HEADER, session.id);
            OutputStream out = ctx.res().getOutputStream();
            writeEvent(ctx, out, ": open\n\n");
            touchLive(session);
            while (!closed.get() && !session.closed.get() && !sink.closed.get()) {
                String json = sink.queue.poll(keepAliveMillis, TimeUnit.MILLISECONDS);
                if (closed.get() || session.closed.get() || sink.closed.get()) {
                    break;
                }
                if (json == null) {
                    writeEvent(ctx, out, ": keep-alive\n\n");
                    touchLive(session);
                } else if (!json.isBlank()) {
                    writeEvent(ctx, out, "event: message\ndata: " + json + "\n\n");
                    touchLive(session);
                }
            }
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        } finally {
            session.closeSink(sink);
        }
    }

    private void delete(Context ctx) {
        if (closed.get()) {
            return;
        }
        if (!acceptOrigin(ctx) || !acceptProtocolHeader(ctx, null)) {
            return;
        }
        sweep();
        Optional<ApiKeyPrincipal> principal = authenticate(ctx);
        if (principal.isEmpty()) {
            return;
        }
        McpSession session = requireSession(ctx, principal.get(), null);
        if (session == null) {
            return;
        }
        synchronized (sessionLock) {
            sessions.remove(session.id, session);
        }
        session.wake();
        ctx.status(200);
        ctx.result("");
    }

    private void methodNotAllowed(Context ctx) {
        if (closed.get()) {
            return;
        }
        ctx.status(405);
        ctx.header("Allow", "GET, POST, DELETE");
        ctx.header("Cache-Control", "no-store");
        if ("HEAD".equalsIgnoreCase(ctx.method().name())) {
            ctx.result("");
            return;
        }
        ctx.contentType("text/plain; charset=utf-8");
        ctx.result("Method not allowed. Use POST, GET, or DELETE on /mcp.");
    }

    private void oauthDiscoveryNotEnabled(Context ctx) {
        if (closed.get()) {
            return;
        }
        ctx.status(404);
        ctx.header("Cache-Control", "no-store");
        if ("HEAD".equalsIgnoreCase(ctx.method().name())) {
            ctx.result("");
            return;
        }
        ctx.contentType("text/plain; charset=utf-8");
        ctx.result(OAUTH_DISCOVERY_BODY);
    }

    private void oauthEndpointUnsupported(Context ctx, String body) {
        if (closed.get()) {
            return;
        }
        ctx.status(400);
        ctx.contentType("application/json; charset=utf-8");
        ctx.header("Cache-Control", "no-store");
        ctx.result(body);
    }

    private McpSession requireSession(Context ctx, ApiKeyPrincipal principal, JsonNode requestId) {
        String id = ctx.header(SESSION_HEADER);
        if (id == null || id.isBlank()) {
            writeRpcError(ctx, requestId, McpErrors.sessionRequired(), null);
            return null;
        }
        McpSession session = sessions.get(id.trim());
        if (session == null || session.closed.get()) {
            writeRpcError(ctx, requestId, McpErrors.sessionNotFound(), null);
            return null;
        }
        if (!session.apiKeyId.equals(principal.id())) {
            // Do not disclose another API key's session and do not emit HTTP 401
            // (which would push Streamable HTTP clients into OAuth discovery instead of re-initializing).
            writeRpcError(ctx, requestId, McpErrors.sessionNotFound(), null);
            return null;
        }
        synchronized (sessionLock) {
            if (session.closed.get() || !sessions.containsKey(session.id)) {
                writeRpcError(ctx, requestId, McpErrors.sessionNotFound(), null);
                return null;
            }
            session.touch(clock.millis(), useSequence.incrementAndGet());
        }
        return session;
    }

    private void touchLive(McpSession session) {
        synchronized (sessionLock) {
            if (!session.closed.get() && sessions.get(session.id) == session) {
                session.touch(clock.millis(), useSequence.incrementAndGet());
            }
        }
    }

    private void sweep() {
        synchronized (sessionLock) {
            reap(clock.millis());
        }
    }

    private void sweepQuietly() {
        try {
            sweep();
        } catch (RuntimeException ex) {
            LOG.warning("mcp session sweep failed: " + ex.getClass().getName());
        }
    }

    /** Caller holds {@code sessionLock}. Drops non-streaming sessions idle for an hour, then LRU past the cap. */
    private void reap(long now) {
        long cutoff = now - idleMillis;
        for (McpSession session : List.copyOf(sessions.values())) {
            if (!session.streaming() && session.lastUsed() <= cutoff) {
                drop(session);
            }
        }
        trim();
    }

    private void trim() {
        int extra = sessions.size() - maxSessions;
        if (extra <= 0) {
            return;
        }
        ArrayList<McpSession> ranked = new ArrayList<>(sessions.values());
        ranked.sort(Comparator.comparingLong(McpSession::lastUsed).thenComparingLong(McpSession::sequence));
        for (int i = 0; i < extra; i++) {
            drop(ranked.get(i));
        }
    }

    private void drop(McpSession session) {
        if (sessions.remove(session.id, session)) {
            session.wake();
        }
    }

    private boolean acceptOrigin(Context ctx) {
        if (McpTransportPolicy.originAllowed(
                headerValues(ctx, "Origin"),
                runtime.config().serverHost(),
                ctx.req().getLocalPort(),
                runtime.config().mcpAllowedOrigins())) {
            return true;
        }
        writeRpcError(ctx, null, McpErrors.originRejected(), null);
        return false;
    }

    private boolean acceptProtocolHeader(Context ctx, JsonNode requestId) {
        if (McpTransportPolicy.protocolHeaderAllowed(headerValues(ctx, McpTransportPolicy.PROTOCOL_HEADER))) {
            return true;
        }
        writeRpcError(ctx, requestId, McpErrors.unsupportedProtocolHeader(), null);
        return false;
    }

    private static boolean isInitialize(JsonNode message) {
        return message != null && message.isObject() && "initialize".equals(message.path("method").asText());
    }

    private static List<String> headerValues(Context ctx, String name) {
        Enumeration<String> values = ctx.req().getHeaders(name);
        if (values == null || !values.hasMoreElements()) {
            return List.of();
        }
        ArrayList<String> collected = new ArrayList<>();
        while (values.hasMoreElements()) {
            collected.add(values.nextElement());
        }
        return List.copyOf(collected);
    }

    private Optional<ApiKeyPrincipal> authenticate(Context ctx) {
        String token = token(ctx);
        if (token == null) {
            writeAuthFailure(ctx, McpErrors.authMissing());
            return Optional.empty();
        }
        Optional<ApiKeyPrincipal> principal = runtime.apiKeys().authenticate(token);
        if (principal.isEmpty()) {
            writeAuthFailure(ctx, McpErrors.authInvalid());
        }
        return principal;
    }

    private static Optional<String> headerAccount(Context ctx) {
        String account = ctx.header("X-Hermit-Account");
        if (account == null || account.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(account.trim());
    }

    private static String token(Context ctx) {
        String authorization = ctx.header("Authorization");
        if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String bearer = authorization.substring(7).trim();
            if (!bearer.isEmpty()) {
                return bearer;
            }
        }
        String header = ctx.header("X-Hermit-Key");
        if (header == null) {
            return null;
        }
        String value = header.trim();
        return value.isEmpty() ? null : value;
    }

    private void callTool(Context ctx, ApiKeyPrincipal principal, JsonNode id, JsonNode params, McpSession session) {
        String traceId = trace(ctx);
        try {
            McpCalls.Called called = calls.callTraced(
                    principal,
                    session,
                    headerAccount(ctx),
                    params,
                    traceId,
                    Loopback.address(ctx.req().getRemoteAddr()));
            writeResult(ctx, id, called.result(), session, called.traced(), called.traceId(), called.replayed());
        } catch (McpProtocolException ex) {
            writeRpcError(ctx, id, McpErrors.invalidParams(), session);
        }
    }

    private static void writeAuthFailure(Context ctx, McpErrors.Failure failure) {
        writeRpcError(ctx, null, failure, null);
    }

    /** 同一次 MCP HTTP 请求的调用编号，和 HTTP 网关的 {@code X-Hermit-Trace} 是同一类标识。 */
    private static String trace(Context ctx) {
        Object value = ctx.attribute(TRACE);
        if (value instanceof String text && !text.isBlank()) {
            return text;
        }
        String created = UUID.randomUUID().toString();
        ctx.attribute(TRACE, created);
        return created;
    }

    /** initialize、ping、各种 list/read：不执行能力，不留记录，响应头不带追踪编号。 */
    private static void writeResult(Context ctx, JsonNode id, Object result, McpSession session) {
        writeResult(ctx, id, result, session, false, null, false);
    }

    private static void writeResult(
            Context ctx,
            JsonNode id,
            Object result,
            McpSession session,
            boolean traced,
            String responseTraceId,
            boolean replayed
    ) {
        ObjectNode envelope = McpJson.mapper().createObjectNode();
        envelope.put("jsonrpc", "2.0");
        if (id == null) {
            envelope.putNull("id");
        } else {
            envelope.set("id", id);
        }
        JsonNode tree = McpJson.mapper().valueToTree(result);
        envelope.set("result", tree);
        writeJson(ctx, 200, envelope, session, traced && !requestOnly(tree), responseTraceId, replayed);
    }

    private static void writeRpcError(Context ctx, JsonNode id, McpErrors.Failure failure, McpSession session) {
        ObjectNode envelope = McpJson.mapper().createObjectNode();
        envelope.put("jsonrpc", "2.0");
        if (id == null) {
            envelope.putNull("id");
        } else {
            envelope.set("id", id);
        }
        ObjectNode error = McpJson.mapper().createObjectNode();
        error.put("code", failure.rpcCode());
        error.put("message", failure.message());
        ObjectNode data = McpJson.mapper().createObjectNode();
        data.put("code", failure.code());
        data.put("hint", failure.hint());
        // 协议层的错误（Key 无效、会话不对、方法不存在、开发者模式关着…）都发生在执行之前，
        // 没有调用记录可查：只给请求编号，响应头也不带 X-Hermit-Trace。
        data.put("requestId", trace(ctx));
        data.put("requestNote", ApiEnvelope.REQUEST_NOTE);
        error.set("data", data);
        envelope.set("error", error);
        writeJson(ctx, failure.status(), envelope, session, false, null, false);
    }

    private static void writeJson(
            Context ctx,
            int status,
            ObjectNode envelope,
            McpSession session,
            boolean includeTrace,
            String responseTraceId,
            boolean replayed
    ) {
        ctx.status(status);
        ctx.contentType("application/json; charset=utf-8");
        if (includeTrace) {
            ctx.header("X-Hermit-Trace",
                    responseTraceId != null && !responseTraceId.isBlank() ? responseTraceId : trace(ctx));
        }
        if (replayed) {
            ctx.header("Idempotent-Replayed", "true");
        }
        if (session != null) {
            ctx.header(SESSION_HEADER, session.id);
        }
        ctx.result(McpJson.write(envelope));
    }

    /** A tool result that carries a request id and no trace id must not set {@code X-Hermit-Trace}. */
    private static boolean requestOnly(JsonNode tree) {
        JsonNode structured = tree.path("structuredContent");
        return requestNumber(structured) || requestNumber(structured.path("error"));
    }

    private static boolean requestNumber(JsonNode node) {
        return node.isObject() && node.hasNonNull("requestId") && !node.has("traceId");
    }

    private static void accepted(Context ctx, McpSession session) {
        ctx.status(202);
        if (session != null) {
            ctx.header(SESSION_HEADER, session.id);
        }
        ctx.result("");
    }

    private static JsonNode id(JsonNode message) {
        if (message == null || !message.has("id") || message.get("id").isNull()) {
            return null;
        }
        return message.get("id");
    }

    private static String notification(String method) {
        return McpJson.write(new McpSchema.JSONRPCNotification(method));
    }

    private static java.util.List<McpSession.Sink> snapshotSinks(McpSession session) {
        // Sinks are added only through openSink; broadcast offers onto the same queues.
        return java.util.List.copyOf(sessionSinks(session));
    }

    private static java.util.List<McpSession.Sink> sessionSinks(McpSession session) {
        return session.copySinks();
    }

    private static void writeEvent(Context ctx, OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
        ctx.res().flushBuffer();
    }
}
