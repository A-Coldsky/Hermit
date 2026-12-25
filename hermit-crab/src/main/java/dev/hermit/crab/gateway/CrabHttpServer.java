package dev.hermit.crab.gateway;

import java.io.IOException;
import java.net.URI;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import com.fasterxml.jackson.databind.JsonNode;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.model.Action;
import dev.hermit.common.model.HttpMethod;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.mcp.McpEndpoint;
import dev.hermit.crab.files.FileRoutes;
import dev.hermit.crab.files.FileScope;
import dev.hermit.crab.files.FileStage;
import dev.hermit.crab.files.FileStageException;
import dev.hermit.crab.files.StagedFile;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.runtime.BodyDigests;
import dev.hermit.crab.runtime.CapabilityHttp;
import dev.hermit.crab.runtime.ConsoleSessions;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.runtime.IdempotencyKeys;
import dev.hermit.crab.runtime.InvokeOutcome;
import dev.hermit.crab.runtime.InvokeRequest;
import dev.hermit.crab.runtime.Invoker;
import dev.hermit.crab.store.ApiKeyPrincipal;
import dev.hermit.crab.store.CallChannel;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import io.javalin.http.HttpResponseException;

/**
 * Local HTTP server. {@code /mcp} is the caller-side MCP endpoint. Unmatched routes use the same
 * envelope as capability calls and do not echo the request path.
 */
public final class CrabHttpServer implements AutoCloseable {
    static final String READ_ONLY_UPLOAD = "这把 API Key 只允许调用只读能力，不能上传暂存文件。";
    private static final Logger LOG = Logger.getLogger(CrabHttpServer.class.getName());
    /**
     * 不是合法账号名。头和查询参数冲突时用它走一遍 Invoker：权限、能力停用和未加载墓碑会先返回；
     * 这些检查都通过时停在账号名校验，不执行规则，也不打上游。
     */
    private static final String ACCOUNT_ADMISSION_PROBE = "*";
    private static final HandlerType[] METHODS = {
            HandlerType.GET,
            HandlerType.POST,
            HandlerType.PUT,
            HandlerType.PATCH,
            HandlerType.DELETE,
            HandlerType.HEAD,
            HandlerType.OPTIONS
    };

    private final CrabRuntime runtime;
    private final McpEndpoint mcp;
    private final Javalin app;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile java.util.function.BiFunction<String, String, Optional<Action>> actionLookup;

    public CrabHttpServer(CrabRuntime runtime) {
        this.runtime = runtime;
        this.actionLookup = runtime::enabledAction;
        checkAliases(runtime.config().aliases());
        this.mcp = new McpEndpoint(runtime);
        this.app = build();
    }

    /** Package-visible for gateway TOCTOU regression tests. */
    void setActionLookup(java.util.function.BiFunction<String, String, Optional<Action>> lookup) {
        this.actionLookup = lookup == null ? runtime::enabledAction : lookup;
    }

    public void start() {
        app.start(runtime.config().serverHost(), runtime.config().serverPort());
        started.set(true);
    }

    public int port() {
        return app.port();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        mcp.close();
        if (started.get()) {
            app.stop();
        }
    }

    private Javalin build() {
        Javalin http = Javalin.create(config -> {
            config.showJavalinBanner = false;
            config.http.maxRequestSize = RequestBodies.MAX_BYTES;
        });
        http.before(ctx -> {
            GatewayResponses.trace(ctx);
            FileScope.publicBase(publicBase(ctx));
            String path = ctx.path();
            if (consolePage(path)) {
                ctx.header("X-Frame-Options", "DENY");
                ctx.header("Content-Security-Policy", "frame-ancestors 'none'");
            }
            if (consolePage(path) && Loopback.address(ctx.req().getRemoteAddr()) && !ConsoleHosts.allowed(ctx.req())) {
                // 回环连接但浏览器解析的是别的名字：DNS rebinding。页面和 API 都挡。
                GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, ConsoleHosts.DENIED);
                ctx.skipRemainingHandlers();
            } else if (consoleApi(path)) {
                if (!Loopback.address(ctx.req().getRemoteAddr()) || !"1".equals(ctx.header("X-Hermit-Console"))) {
                    GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, "console access denied");
                    ctx.skipRemainingHandlers();
                } else if (ConsoleApi.apiKeyPresented(ctx)) {
                    String message = grantConsoleRoute(path)
                            ? dev.hermit.crab.sync.LocalConches.GRANT_API_KEY
                            : "API Key 不能调用控制台接口，请在 Crab 控制台操作。";
                    GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, message);
                    ctx.skipRemainingHandlers();
                } else if (consoleSessionRequired(ctx)) {
                    GatewayResponses.writeError(ctx, 401, ErrorCode.AUTH_FAILED, ConsoleSessions.LOGIN_REQUIRED);
                    ctx.skipRemainingHandlers();
                }
            } else if (consolePage(path) && !Loopback.address(ctx.req().getRemoteAddr())) {
                // 浏览器导航带不了 X-Hermit-Console，页面和静态资源只认套接字上的回环地址。
                GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, "console access denied");
                ctx.skipRemainingHandlers();
            }
        });
        http.after(ctx -> FileScope.publicBase(null));
        mcp.register(http);
        // 先于 /api/{conch}/{action} 注册；规则包名以小写字母开头，不会是 "-"。
        http.post(FileRoutes.UPLOAD, this::uploadFile);
        http.get(FileRoutes.DOWNLOAD_PREFIX + "{token}", this::downloadFile);
        http.get(FileRoutes.UPLOAD_TICKET_PREFIX + "{token}", this::uploadTicketPage);
        http.post(FileRoutes.UPLOAD_TICKET_PREFIX + "{token}", this::uploadByTicket);
        http.get(dev.hermit.crab.engine.LoginInputTickets.ROUTE_PREFIX + "{token}", this::loginInputTicketPage);
        http.get(dev.hermit.crab.engine.LoginInputTickets.ROUTE_PREFIX + "{token}/image", this::loginInputTicketImage);
        http.post(dev.hermit.crab.engine.LoginInputTickets.ROUTE_PREFIX + "{token}", this::submitLoginInputTicket);
        http.post(dev.hermit.crab.engine.LoginInputTickets.ROUTE_PREFIX + "{token}/resend", this::resendLoginInputTicket);
        http.delete(dev.hermit.crab.engine.LoginInputTickets.ROUTE_PREFIX + "{token}", this::abandonLoginInputTicket);
        http.get("/openapi.json", ctx -> openApi(ctx, http.port()));
        route(http, "/api/{conch}/{action}", ctx -> handleApi(ctx, ctx.pathParam("conch"), ctx.pathParam("action")));
        for (Map.Entry<String, String> alias : runtime.config().aliases().entrySet()) {
            int dot = alias.getValue().indexOf('.');
            String conch = alias.getValue().substring(0, dot);
            String action = alias.getValue().substring(dot + 1);
            route(http, alias.getKey(), ctx -> handleApi(ctx, conch, action));
        }
        ConsoleApi.register(http, runtime);
        ConsoleUi.register(http);
        http.exception(HttpResponseException.class, (exception, ctx) -> {
            if (GatewayResponses.written(ctx)) {
                return;
            }
            int status = exception.getStatus();
            if (status == 404) {
                GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "not found");
            } else if (status == 413) {
                GatewayResponses.writeError(ctx, 400, ErrorCode.INVALID_INPUT, "request body too large");
            } else {
                GatewayResponses.writeError(ctx, 500, ErrorCode.INTERNAL, "internal error");
            }
        });
        http.exception(dev.hermit.crab.runtime.ClientLockedException.class, (exception, ctx) -> {
            if (GatewayResponses.written(ctx)) {
                return;
            }
            GatewayResponses.writeError(ctx, exception.status(), exception.code(), exception.getMessage());
        });
        http.exception(Exception.class, (exception, ctx) -> {
            LOG.warning("request failed: " + exception.getClass().getName());
            GatewayResponses.writeError(ctx, 500, ErrorCode.INTERNAL, "internal error");
        });
        return http;
    }

    private boolean requireUnlocked(Context ctx) {
        try {
            runtime.requireUnlocked();
            return true;
        } catch (dev.hermit.crab.runtime.ClientLockedException ex) {
            GatewayResponses.writeError(ctx, ex.status(), ex.code(), ex.getMessage());
            return false;
        }
    }

    /**
     * OpenAPI 分级保护：
     * 带了 API Key 时必须有效且只返回该 Key 权限范围内的能力与标签；
     * 未带 Key 时仅回环连接且 Host/Origin 为回环名字（防 DNS rebinding）兼容返回全量目录，其余一律 401。
     */
    private void openApi(Context ctx, int listenPort) {
        String serverUrl = openApiServerUrl(ctx, listenPort);
        String token = token(ctx);
        if (token != null) {
            Optional<ApiKeyPrincipal> principal = runtime.apiKeys().authenticate(token);
            if (principal.isEmpty()) {
                GatewayResponses.writeError(ctx, 401, ErrorCode.AUTH_FAILED, UserMessages.INVALID_KEY);
                return;
            }
            if (!requireUnlocked(ctx)) {
                return;
            }
            byte[] body = OpenApiDocument.bytes(runtime, listenPort, principal.get(), serverUrl);
            GatewayResponses.write(ctx, 200, body, GatewayResponses.trace(ctx), false);
            return;
        }
        if (!Loopback.address(ctx.req().getRemoteAddr()) || !ConsoleHosts.allowed(ctx.req())) {
            GatewayResponses.writeError(ctx, 401, ErrorCode.AUTH_FAILED, UserMessages.MISSING_KEY);
            return;
        }
        if (!requireUnlocked(ctx)) {
            return;
        }
        byte[] body = OpenApiDocument.bytes(runtime, listenPort, null, serverUrl);
        GatewayResponses.write(ctx, 200, body, GatewayResponses.trace(ctx), false);
    }

    private String openApiServerUrl(Context ctx, int listenPort) {
        String configured = runtime.config().publicUrl();
        if (configured != null) {
            return configured;
        }
        String fallback = OpenApiDocument.serverUrl(runtime.config().serverHost(), listenPort);
        Enumeration<String> headers = ctx.req().getHeaders("Host");
        List<String> hosts = headers == null ? List.of() : Collections.list(headers);
        return resolvePublicBase(runtime.config(), fallback, ctx.scheme(), hosts);
    }

    /**
     * 下载链接的前缀：配置了 server.public_url 就用它；否则只接受主机部分属于配置监听主机、
     * 本机回环或 {@code runtime.fileBase()} 的单个合法 Host 头，其余回退 {@code runtime.fileBase()}。
     */
    private String publicBase(Context ctx) {
        Enumeration<String> headers = ctx.req().getHeaders("Host");
        List<String> hosts = headers == null ? List.of() : Collections.list(headers);
        return resolvePublicBase(runtime.config(), runtime.fileBase(), ctx.scheme(), hosts);
    }

    static String resolvePublicBase(CrabConfig config, String fallbackBase, String scheme, List<String> hostHeaders) {
        String configured = config.publicUrl();
        if (configured != null) {
            return configured;
        }
        if (hostHeaders == null || hostHeaders.size() != 1) {
            return fallbackBase;
        }
        String raw = hostHeaders.get(0);
        if (raw == null) {
            return fallbackBase;
        }
        String trimmed = raw.trim();
        String hostName = parseHostHeaderName(trimmed);
        if (hostName == null || !isTrustedHost(hostName, config.serverHost(), fallbackBase)) {
            return fallbackBase;
        }
        String effectiveScheme = "https".equalsIgnoreCase(scheme) ? "https" : "http";
        return effectiveScheme + "://" + trimmed;
    }

    private static String parseHostHeaderName(String header) {
        if (header.isEmpty() || !header.matches("[A-Za-z0-9.:\\-\\[\\]]{1,255}")) {
            return null;
        }
        String host;
        if (header.startsWith("[")) {
            int end = header.indexOf(']');
            if (end <= 1) {
                return null;
            }
            if (!validPortSuffix(header.substring(end + 1))) {
                return null;
            }
            host = header.substring(1, end);
        } else {
            int colon = header.indexOf(':');
            if (colon >= 0) {
                if (header.indexOf(':', colon + 1) >= 0 || !validPortSuffix(header.substring(colon))) {
                    return null;
                }
                host = header.substring(0, colon);
            } else {
                host = header;
            }
        }
        if (host.isEmpty()) {
            return null;
        }
        return normalizeHostName(host);
    }

    private static boolean validPortSuffix(String suffix) {
        if (suffix.isEmpty()) {
            return true;
        }
        if (suffix.charAt(0) != ':' || suffix.length() < 2 || suffix.length() > 6) {
            return false;
        }
        int port = 0;
        for (int i = 1; i < suffix.length(); i++) {
            char c = suffix.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
            port = port * 10 + (c - '0');
        }
        return port >= 1 && port <= 65535;
    }

    private static boolean isTrustedHost(String hostName, String listenHost, String fallbackBase) {
        if ("localhost".equals(hostName)
                || "127.0.0.1".equals(hostName)
                || "::1".equals(hostName)
                || "0:0:0:0:0:0:0:1".equals(hostName)) {
            return true;
        }
        String configuredListen = normalizeHostName(listenHost);
        if (configuredListen != null
                && !"0.0.0.0".equals(configuredListen)
                && !"::".equals(configuredListen)
                && !"0:0:0:0:0:0:0:0".equals(configuredListen)
                && configuredListen.equals(hostName)) {
            return true;
        }
        String fallbackHost = uriHost(fallbackBase);
        return fallbackHost != null && fallbackHost.equals(hostName);
    }

    private static String uriHost(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            return normalizeHostName(URI.create(url.trim()).getHost());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String normalizeHostName(String host) {
        if (host == null) {
            return null;
        }
        String value = host.trim().toLowerCase(Locale.ROOT);
        if (value.startsWith("[") && value.endsWith("]") && value.length() > 2) {
            value = value.substring(1, value.length() - 1);
        }
        while (value.endsWith(".")) {
            value = value.substring(0, value.length() - 1);
        }
        return value.isEmpty() ? null : value;
    }

    /** 请求体就是文件内容。文件只有这把 Key 能在调用里使用。 */
    private void uploadFile(Context ctx) throws IOException {
        String token = token(ctx);
        if (token == null) {
            GatewayResponses.writeError(ctx, 401, ErrorCode.AUTH_FAILED, UserMessages.MISSING_KEY);
            return;
        }
        Optional<ApiKeyPrincipal> principal = runtime.apiKeys().authenticate(token);
        if (principal.isEmpty()) {
            GatewayResponses.writeError(ctx, 401, ErrorCode.AUTH_FAILED, UserMessages.INVALID_KEY);
            return;
        }
        if (!requireUnlocked(ctx)) {
            return;
        }
        String denied = runtime.fileUploadDeniedReason(principal.get());
        if (denied != null) {
            GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, denied);
            return;
        }
        try {
            StagedFile file = runtime.fileStage().store(
                    ctx.req().getInputStream(), ctx.queryParam("name"), ctx.header("Content-Type"),
                    principal.get().id());
            String base = publicBase(ctx);
            GatewayResponses.writeData(ctx, file.view(base == null ? runtime.fileBase() : base));
        } catch (FileStageException ex) {
            GatewayResponses.writeError(ctx, 400, ErrorCode.INVALID_INPUT, ex.getMessage());
        }
    }

    /** 免登录控制台的极简一次性单文件上传页。 */
    private void uploadTicketPage(Context ctx) {
        if (!requireUnlocked(ctx)) {
            return;
        }
        Optional<FileStage.UploadTicket> ticket = runtime.fileStage().inspectUploadTicket(ctx.pathParam("token"));
        if (ticket.isEmpty()) {
            UploadTicketPage.renderMissing(ctx);
            return;
        }
        UploadTicketPage.renderValid(ctx, ticket.get());
    }

    /**
     * 通过一次性免 Key 票据上传文件：兼容原始二进制请求体与 multipart/form-data（字段 file）。
     * 返回中不包含免密下载 url，仅回传 fileId 与元数据，文件归属签发票据的那把 API Key。
     */
    /** multipart 除文件外的边界、表单字段允许的余量，以及解析时留在内存里的阈值。 */
    private static final long MULTIPART_OVERHEAD_BYTES = 64 * 1024;
    private static final int MULTIPART_MEMORY_BYTES = 64 * 1024;

    private void uploadByTicket(Context ctx) throws IOException {
        if (!requireUnlocked(ctx)) {
            return;
        }
        String ticketToken = ctx.pathParam("token");
        String contentType = ctx.header("Content-Type");
        try {
            StagedFile saved;
            if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("multipart/")) {
                // multipart 要先整体解析到磁盘才拿得到文件：先占住票据（无效 404、别的上传正在读 409，都不读正文），
                // 再按暂存区的单文件上限解析，临时文件放在暂存区目录下。
                FileStage.UploadTicket ticket;
                try {
                    ticket = runtime.fileStage().beginUploadTicket(ticketToken);
                } catch (FileStageException ex) {
                    ctx.header("Connection", "close");
                    throw ex;
                }
                boolean handedOver = false;
                try {
                    long maxFile = ticket.maxFileBytes();
                    ctx.req().setAttribute("org.eclipse.jetty.multipartConfig",
                            new jakarta.servlet.MultipartConfigElement(
                                    runtime.fileStage().multipartTempDir().toString(),
                                    maxFile,
                                    maxFile + MULTIPART_OVERHEAD_BYTES,
                                    MULTIPART_MEMORY_BYTES));
                    jakarta.servlet.http.Part uploaded;
                    try {
                        uploaded = ctx.req().getPart("file");
                    } catch (RuntimeException | jakarta.servlet.ServletException | IOException ex) {
                        // 字符集不认识之类的解析错误是运行时异常，同样算一次失败。
                        ctx.header("Connection", "close");
                        GatewayResponses.writeError(ctx, 400, ErrorCode.INVALID_INPUT,
                                "multipart 上传体无效或文件超过暂存区的单文件上限");
                        return;
                    }
                    if (uploaded == null) {
                        GatewayResponses.writeError(ctx, 400, ErrorCode.INVALID_INPUT, "multipart 请求缺少 file 字段");
                        return;
                    }
                    String name = ctx.queryParam("name");
                    if (name == null || name.isBlank()) {
                        name = uploaded.getSubmittedFileName();
                    }
                    try (java.io.InputStream in = uploaded.getInputStream()) {
                        handedOver = true;
                        saved = runtime.fileStage().finishUploadTicket(
                                ticketToken, in, name, uploaded.getContentType());
                    } finally {
                        try {
                            uploaded.delete();
                        } catch (IOException ignored) {
                            // 临时文件会在重启时由暂存区统一清理。
                        }
                    }
                } finally {
                    if (!handedOver) {
                        runtime.fileStage().failUploadTicket(ticketToken);
                    }
                }
            } else {
                saved = runtime.fileStage().completeUploadTicket(
                        ticketToken, ctx.req().getInputStream(), ctx.queryParam("name"), contentType);
            }
            ctx.header("Cache-Control", "no-store");
            ctx.header("Referrer-Policy", "no-referrer");
            GatewayResponses.writeData(ctx, saved.view(null));
        } catch (FileStageException ex) {
            int status = ex.status();
            ErrorCode code = status == 404 ? ErrorCode.NOT_FOUND
                    : status == 409 ? ErrorCode.CONFLICT
                    : ErrorCode.INVALID_INPUT;
            GatewayResponses.writeError(ctx, status, code, ex.getMessage());
        }
    }

    private record ResolvedLoginTicket(
            dev.hermit.crab.engine.LoginInputTickets.Live live,
            dev.hermit.common.model.ConchDoc doc
    ) {
    }

    /** 一次性验证码链接禁止携带 API Key，确保由用户在浏览器中直接完成而非 AI 代理提交。 */
    private boolean rejectApiKeyOnLoginTicket(Context ctx) {
        if (token(ctx) != null) {
            GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN,
                    "一次性登录验证链接不允许携带 API Key 调用，请在浏览器中直接打开。");
            return true;
        }
        return false;
    }

    /** 写操作携带 Origin 头时必须与当前 Host 同源，阻止跨站脚本滥用。 */
    private boolean rejectCrossOriginLoginTicket(Context ctx) {
        String origin = ctx.header("Origin");
        if (origin == null || origin.isBlank()) {
            return false;
        }
        String host = ctx.header("Host");
        if (host == null || host.isBlank()) {
            GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, "不允许跨源提交验证码。");
            return true;
        }
        try {
            URI originUri = URI.create(origin.trim());
            URI reqUri = URI.create(("https".equalsIgnoreCase(ctx.scheme()) ? "https://" : "http://") + host.trim());
            if (originUri.getHost() == null || reqUri.getHost() == null) {
                GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, "不允许跨源提交验证码。");
                return true;
            }
            int originPort = effectivePort(originUri.getScheme(), originUri.getPort());
            int reqPort = effectivePort(reqUri.getScheme(), reqUri.getPort());
            boolean sameHost = originUri.getHost().equalsIgnoreCase(reqUri.getHost());
            boolean sameScheme = originUri.getScheme() != null
                    && originUri.getScheme().equalsIgnoreCase(reqUri.getScheme());
            if (!sameHost || !sameScheme || originPort != reqPort) {
                GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, "不允许跨源提交验证码。");
                return true;
            }
            return false;
        } catch (IllegalArgumentException ex) {
            GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, "不允许跨源提交验证码。");
            return true;
        }
    }

    private static int effectivePort(String scheme, int port) {
        if (port > 0) {
            return port;
        }
        return "https".equalsIgnoreCase(scheme) ? 443 : 80;
    }

    private Optional<ResolvedLoginTicket> resolveLoginInputTicket(String ticketToken) {
        Optional<dev.hermit.crab.engine.LoginInputTickets.Live> found = runtime.loginInputTickets().inspect(ticketToken);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        dev.hermit.crab.engine.SessionKey target = found.get().ticket().targetKey();
        Optional<dev.hermit.crab.engine.ConchRegistry.Active> installed = runtime.registry().installed(target.conch());
        if (installed.isEmpty()
                || installed.get().origin() != target.origin()
                || runtime.conchSwitchedOff(target.conch())) {
            runtime.loginInputTickets().invalidate(ticketToken);
            return Optional.empty();
        }
        return Optional.of(new ResolvedLoginTicket(found.get(), installed.get().doc()));
    }

    private static String sanitizeLoginTicketError(
            ErrorCode code,
            String raw,
            dev.hermit.crab.engine.LoginInputTickets.Ticket ticket
    ) {
        String text = raw == null || raw.isBlank() ? "登录验证失败。" : raw;
        if (!ticket.viaAuthenticator()) {
            return text;
        }
        if (code == ErrorCode.NOT_CONFIGURED) {
            String mapped = dev.hermit.crab.runtime.Authenticators.publicBindingProblem(text);
            return mapped == null || mapped.isBlank()
                    ? "该规则包关联的认证信息尚未就绪，请前往 Crab 控制台检查。"
                    : mapped;
        }
        String authConch = ticket.targetKey().conch();
        String authAccount = ticket.targetKey().account();
        boolean leaksConch = authConch != null && !authConch.isBlank()
                && !authConch.equals(ticket.displayConch())
                && text.contains(authConch);
        boolean leaksAccount = authAccount != null && authAccount.length() >= 3 && text.contains(authAccount);
        if (leaksConch || leaksAccount) {
            return "登录验证失败，请返回对话重试或前往 Crab 控制台检查。";
        }
        return text;
    }

    /** 免登录控制台的极简一次性验证码验证页。 */
    private void loginInputTicketPage(Context ctx) {
        if (rejectApiKeyOnLoginTicket(ctx)) {
            return;
        }
        try {
            runtime.requireUnlocked();
        } catch (dev.hermit.crab.runtime.ClientLockedException ex) {
            LoginInputTicketPage.renderLocked(ctx, ex.getMessage());
            return;
        }
        Optional<ResolvedLoginTicket> resolved = resolveLoginInputTicket(ctx.pathParam("token"));
        if (resolved.isEmpty()) {
            LoginInputTicketPage.renderMissing(ctx);
            return;
        }
        LoginInputTicketPage.renderValid(ctx, resolved.get().live());
    }

    /** 一次性验证码页拉取验证码图片字节。 */
    private void loginInputTicketImage(Context ctx) {
        if (rejectApiKeyOnLoginTicket(ctx) || !requireUnlocked(ctx)) {
            return;
        }
        String ticketToken = ctx.pathParam("token");
        Optional<ResolvedLoginTicket> resolved = resolveLoginInputTicket(ticketToken);
        if (resolved.isEmpty()) {
            GatewayResponses.writeRequestError(ctx, 404, ErrorCode.NOT_FOUND,
                    dev.hermit.crab.engine.LoginInputMessages.NONE);
            return;
        }
        dev.hermit.crab.engine.SessionKey target = resolved.get().live().ticket().targetKey();
        dev.hermit.crab.engine.PendingLogins.Image image;
        try {
            image = runtime.admin().loginInputImage(target.origin(), target.conch(), target.account());
        } catch (java.util.NoSuchElementException ex) {
            runtime.loginInputTickets().invalidate(ticketToken);
            GatewayResponses.writeRequestError(ctx, 404, ErrorCode.NOT_FOUND,
                    dev.hermit.crab.engine.LoginInputMessages.NONE);
            return;
        }
        if (image == null) {
            GatewayResponses.writeRequestError(ctx, 404, ErrorCode.NOT_FOUND,
                    dev.hermit.crab.engine.LoginInputMessages.NO_IMAGE);
            return;
        }
        ctx.header("X-Content-Type-Options", "nosniff");
        ctx.header("Referrer-Policy", "no-referrer");
        GatewayResponses.writeBytes(ctx, 200, image.mediaType(), "no-store", image.bytes());
    }

    /** 一次性验证码页提交验证码并续跑登录；若命中第二步 ask，原地轮换新票据并返回下一步元数据。 */
    private void submitLoginInputTicket(Context ctx) {
        if (rejectApiKeyOnLoginTicket(ctx) || rejectCrossOriginLoginTicket(ctx) || !requireUnlocked(ctx)) {
            return;
        }
        String ticketToken = ctx.pathParam("token");
        Optional<ResolvedLoginTicket> resolved = resolveLoginInputTicket(ticketToken);
        if (resolved.isEmpty()) {
            GatewayResponses.writeRequestError(ctx, 404, ErrorCode.NOT_FOUND, "验证链接已失效或已过期。");
            return;
        }
        JsonNode body;
        try {
            body = ApiJson.tree(ctx.body());
        } catch (IllegalArgumentException ex) {
            GatewayResponses.writeRequestError(ctx, 400, ErrorCode.INVALID_INPUT, "请求体必须是合法 JSON 对象。");
            return;
        }
        if (body == null || !body.isObject()) {
            GatewayResponses.writeRequestError(ctx, 400, ErrorCode.INVALID_INPUT, "请求体必须是 JSON 对象。");
            return;
        }
        JsonNode valueNode = body.get("value");
        if (valueNode == null || !valueNode.isTextual()) {
            GatewayResponses.writeRequestError(ctx, 400, ErrorCode.INVALID_INPUT,
                    dev.hermit.crab.engine.LoginInputMessages.NOT_STRING);
            return;
        }
        dev.hermit.crab.engine.LoginInputTickets.Ticket ticket = resolved.get().live().ticket();
        dev.hermit.crab.engine.SessionKey target = ticket.targetKey();
        dev.hermit.crab.engine.ExecutionResult result;
        try {
            result = runtime.admin().submitLoginInput(
                    target.origin(), resolved.get().doc(), target.account(), GatewayResponses.trace(ctx), valueNode.textValue());
        } catch (java.util.NoSuchElementException ex) {
            runtime.loginInputTickets().invalidate(ticketToken);
            GatewayResponses.writeRequestError(ctx, 404, ErrorCode.NOT_FOUND, "验证链接已失效或已过期。");
            return;
        }
        ctx.header("Cache-Control", "no-store");
        ctx.header("Referrer-Policy", "no-referrer");
        if (result.success()) {
            runtime.loginInputTickets().invalidate(ticketToken);
            GatewayResponses.writeData(ctx, Map.of("ok", true));
            return;
        }
        ErrorCode code = result.error() == null ? ErrorCode.INTERNAL : result.error().code();
        if (code == ErrorCode.LOGIN_INPUT_REQUIRED) {
            Optional<dev.hermit.crab.engine.LoginInputTickets.Live> next =
                    runtime.loginInputTickets().advanceIfStepped(ticket);
            if (next.isPresent()) {
                GatewayResponses.writeData(ctx, Map.of(
                        "nextStep",
                        LoginInputTicketPage.stepStateJson(next.get().ticket().token(), next.get().view())));
                return;
            }
            runtime.loginInputTickets().invalidate(ticketToken);
            GatewayResponses.writeRequestError(ctx, 409, ErrorCode.LOGIN_INPUT_REQUIRED,
                    dev.hermit.crab.engine.LoginInputMessages.required(ticket.displayConch()));
            return;
        }
        if (code != ErrorCode.INVALID_INPUT) {
            runtime.loginInputTickets().invalidate(ticketToken);
        }
        String message = sanitizeLoginTicketError(code, result.error() == null ? null : result.error().message(), ticket);
        GatewayResponses.writeRequestError(ctx, dev.hermit.crab.runtime.StatusCodes.of(code), code, message);
    }

    /** 一次性验证码页换图或重发短信，复用原有冷却与次数上限。 */
    private void resendLoginInputTicket(Context ctx) {
        if (rejectApiKeyOnLoginTicket(ctx) || rejectCrossOriginLoginTicket(ctx) || !requireUnlocked(ctx)) {
            return;
        }
        String ticketToken = ctx.pathParam("token");
        Optional<ResolvedLoginTicket> resolved = resolveLoginInputTicket(ticketToken);
        if (resolved.isEmpty()) {
            GatewayResponses.writeRequestError(ctx, 404, ErrorCode.NOT_FOUND, "验证链接已失效或已过期。");
            return;
        }
        dev.hermit.crab.engine.LoginInputTickets.Ticket ticket = resolved.get().live().ticket();
        dev.hermit.crab.engine.SessionKey target = ticket.targetKey();
        dev.hermit.crab.engine.ExecutionResult result;
        try {
            result = runtime.admin().resendLoginInput(
                    target.origin(), resolved.get().doc(), target.account(), GatewayResponses.trace(ctx));
        } catch (java.util.NoSuchElementException ex) {
            runtime.loginInputTickets().invalidate(ticketToken);
            GatewayResponses.writeRequestError(ctx, 404, ErrorCode.NOT_FOUND, "验证链接已失效或已过期。");
            return;
        }
        ctx.header("Cache-Control", "no-store");
        ctx.header("Referrer-Policy", "no-referrer");
        if (!result.success()) {
            ErrorCode code = result.error() == null ? ErrorCode.INTERNAL : result.error().code();
            if (code == ErrorCode.NOT_FOUND) {
                runtime.loginInputTickets().invalidate(ticketToken);
            }
            String message = sanitizeLoginTicketError(
                    code, result.error() == null ? null : result.error().message(), ticket);
            GatewayResponses.writeRequestError(ctx, dev.hermit.crab.runtime.StatusCodes.of(code), code, message);
            return;
        }
        Optional<dev.hermit.crab.engine.LoginInputTickets.Live> refreshed =
                runtime.loginInputTickets().inspect(ticketToken);
        if (refreshed.isEmpty()) {
            GatewayResponses.writeData(ctx, Map.of("ok", true));
            return;
        }
        GatewayResponses.writeData(ctx, LoginInputTicketPage.stepStateJson(ticketToken, refreshed.get().view()));
    }

    /** 一次性验证码页主动放弃本次登录等待。 */
    private void abandonLoginInputTicket(Context ctx) {
        if (rejectApiKeyOnLoginTicket(ctx) || rejectCrossOriginLoginTicket(ctx) || !requireUnlocked(ctx)) {
            return;
        }
        String ticketToken = ctx.pathParam("token");
        Optional<ResolvedLoginTicket> resolved = resolveLoginInputTicket(ticketToken);
        if (resolved.isEmpty()) {
            GatewayResponses.writeRequestError(ctx, 404, ErrorCode.NOT_FOUND, "验证链接已失效或已过期。");
            return;
        }
        dev.hermit.crab.engine.SessionKey target = resolved.get().live().ticket().targetKey();
        try {
            runtime.admin().abandonLoginInput(target.origin(), target.conch(), target.account());
        } catch (java.util.NoSuchElementException ignored) {
            // 账号已删除视作等待已清理
        }
        runtime.loginInputTickets().invalidate(ticketToken);
        ctx.header("Cache-Control", "no-store");
        ctx.header("Referrer-Policy", "no-referrer");
        GatewayResponses.writeData(ctx, Map.of("abandoned", true));
    }

    /** 不要 API Key：链接里的随机令牌就是凭据，有效期内可以反复下载。 */
    private void downloadFile(Context ctx) throws IOException {
        if (!requireUnlocked(ctx)) {
            return;
        }
        Optional<StagedFile> found = runtime.fileStage().byToken(ctx.pathParam("token"));
        if (found.isEmpty()) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "文件不存在或已过期");
            return;
        }
        writeFile(ctx, runtime.fileStage(), found.get());
    }

    static void writeFile(Context ctx, FileStage stage, StagedFile file) throws IOException {
        try (java.io.InputStream in = stage.open(file)) {
            String encoded = java.net.URLEncoder.encode(file.name(), java.nio.charset.StandardCharsets.UTF_8)
                    .replace("+", "%20");
            ctx.status(200);
            ctx.header("Content-Type", file.mime());
            ctx.header("Content-Length", String.valueOf(file.size()));
            ctx.header("Content-Disposition", "attachment; filename*=UTF-8''" + encoded);
            ctx.header("X-Content-Type-Options", "nosniff");
            ctx.header("Content-Security-Policy", "default-src 'none'; sandbox");
            ctx.header("Referrer-Policy", "no-referrer");
            ctx.header("Cache-Control", "no-store");
            in.transferTo(ctx.res().getOutputStream());
        } catch (FileStageException ex) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "文件不存在或已过期");
        }
    }

    private void handleApi(Context ctx, String conch, String action) throws IOException {
        String token = token(ctx);
        if (token == null) {
            GatewayResponses.writeError(ctx, 401, ErrorCode.AUTH_FAILED, UserMessages.MISSING_KEY);
            return;
        }
        Optional<ApiKeyPrincipal> principal = runtime.apiKeys().authenticate(token);
        if (principal.isEmpty()) {
            GatewayResponses.writeError(ctx, 401, ErrorCode.AUTH_FAILED, UserMessages.INVALID_KEY);
            return;
        }
        String method = ctx.method().name();
        ApiKeyPrincipal caller = principal.get();
        Optional<Action> enabled = actionLookup.apply(conch, action);
        if (enabled.isEmpty()) {
            // 能力停用或不存在时先走 Invoker 准入探针：保留 404/409/403 优先于正文与幂等键校验，
            // 同时避免并发重新启用后跳过 POST 正文、Idempotency-Key 和 ?account= 直接执行。
            if (writeEarlierRejection(ctx, caller, conch, action, method)) {
                return;
            }
            enabled = actionLookup.apply(conch, action);
            if (enabled.isEmpty()) {
                if (writeEarlierRejection(ctx, caller, conch, action, method)) {
                    return;
                }
                GatewayResponses.writeError(ctx, 409, ErrorCode.CONFLICT, "能力状态正在切换，请重试。");
                return;
            }
        }
        Action target = enabled.get();
        if (!CapabilityHttp.method(target).name().equals(method)) {
            String expected = CapabilityHttp.method(target).name();
            ctx.header("Allow", expected);
            GatewayResponses.writeError(ctx, 405, ErrorCode.INVALID_INPUT, "这个能力要用 " + expected + " 调用。");
            return;
        }
        Map<String, Object> input = Map.of();
        Optional<String> idempotency = Optional.empty();
        String bodySha256 = null;
        Optional<String> queryAccount = Optional.empty();
        String selector = "account";
        if (CapabilityHttp.method(target) == HttpMethod.GET) {
            selector = accountQueryName(target, HttpMethod.GET);
            queryAccount = queryValue(ctx, selector);
            input = queryInput(ctx, selector);
        } else if (CapabilityHttp.method(target) == HttpMethod.POST) {
            byte[] raw;
            try {
                raw = RequestBodies.read(ctx.req());
                input = ApiJson.objectMap(raw);
            } catch (RequestBodies.BodyTooLargeException ex) {
                GatewayResponses.writeError(ctx, 400, ErrorCode.INVALID_INPUT, "request body too large");
                return;
            } catch (IllegalArgumentException ex) {
                GatewayResponses.writeError(ctx, 400, ErrorCode.INVALID_INPUT, bodyMessage(ex));
                return;
            }
            String key = ctx.header("Idempotency-Key");
            if (key != null) {
                if (!IdempotencyKeys.valid(key)) {
                    GatewayResponses.writeError(ctx, 400, ErrorCode.INVALID_INPUT, "invalid Idempotency-Key");
                    return;
                }
                idempotency = Optional.of(key);
                bodySha256 = BodyDigests.sha256(raw);
            }
            selector = accountQueryName(target, HttpMethod.POST);
            queryAccount = queryValue(ctx, selector);
        }
        Optional<String> headerAccount = headerAccount(ctx);
        if (headerAccount.isPresent() && queryAccount.isPresent() && !headerAccount.get().equals(queryAccount.get())) {
            if (writeEarlierRejection(ctx, caller, conch, action, method)) {
                return;
            }
            GatewayResponses.writeError(ctx, 400, ErrorCode.INVALID_INPUT, accountMismatch(selector));
            return;
        }
        Optional<String> accountName = headerAccount.isPresent() ? headerAccount : queryAccount;
        Optional<String> reason;
        try {
            reason = decodeReasonHeader(ctx.header(Invoker.REASON_HEADER));
        } catch (IllegalArgumentException ex) {
            if (writeEarlierRejection(ctx, caller, conch, action, method)) {
                return;
            }
            GatewayResponses.writeError(ctx, 400, ErrorCode.INVALID_INPUT, ex.getMessage());
            return;
        }
        InvokeOutcome outcome = runtime.invoker().invoke(
                InvokeRequest.of(caller, conch, action, input, GatewayResponses.trace(ctx))
                        .account(accountName)
                        .idempotency(idempotency, bodySha256)
                        .channel(CallChannel.HTTP)
                        .httpConfirm(confirmed(ctx), confirmToken(ctx))
                        .httpMethod(method)
                        .consoleConfirmReason(reason.orElse(null)));
        GatewayResponses.writeOutcome(ctx, outcome);
    }

    /**
     * 解析 {@code X-Hermit-Reason} 请求头：支持纯 ASCII 及 RFC 3986 UTF-8 百分号编码（用于中文说明）。
     * 保留字面量 {@code +}，拒绝非法百分号转义或非法 UTF-8 字节序列。
     */
    static Optional<String> decodeReasonHeader(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        if (raw.indexOf('%') < 0) {
            return Optional.of(raw);
        }
        StringBuilder out = new StringBuilder(raw.length());
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        java.nio.charset.CharsetDecoder utf8 = java.nio.charset.StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
        int i = 0;
        while (i < raw.length()) {
            char ch = raw.charAt(i);
            if (ch == '%') {
                if (i + 2 >= raw.length()) {
                    throw new IllegalArgumentException("请求头 " + Invoker.REASON_HEADER + " 的 URL 编码不合法。");
                }
                int hi = Character.digit(raw.charAt(i + 1), 16);
                int lo = Character.digit(raw.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    throw new IllegalArgumentException("请求头 " + Invoker.REASON_HEADER + " 的 URL 编码不合法。");
                }
                buf.write((hi << 4) | lo);
                i += 3;
            } else {
                flushUtf8Bytes(buf, utf8, out);
                out.append(ch);
                i++;
            }
        }
        flushUtf8Bytes(buf, utf8, out);
        String decoded = out.toString();
        return decoded.isBlank() ? Optional.empty() : Optional.of(decoded);
    }

    private static void flushUtf8Bytes(
            java.io.ByteArrayOutputStream buf,
            java.nio.charset.CharsetDecoder utf8,
            StringBuilder out
    ) {
        if (buf.size() == 0) {
            return;
        }
        try {
            utf8.reset();
            out.append(utf8.decode(java.nio.ByteBuffer.wrap(buf.toByteArray())));
            buf.reset();
        } catch (java.nio.charset.CharacterCodingException ex) {
            throw new IllegalArgumentException("请求头 " + Invoker.REASON_HEADER + " 不是合法的 UTF-8 编码。");
        }
    }

    /**
     * GET 入参已经占用 {@code account} 时，查询参数改用 {@code _account}，避免把业务字段当成账号选择。
     * POST 的正文和查询参数不在同一个位置，查询参数始终是 {@code account}。
     */
    static String accountQueryName(Action action, HttpMethod method) {
        if (method == HttpMethod.GET && action.input().containsKey("account")) {
            return "_account";
        }
        return "account";
    }

    /** 只有去空白后恰好是 {@code true} 才算确认。 */
    static boolean confirmed(io.javalin.http.Context ctx) {
        String header = ctx.header(Invoker.CONFIRM_HEADER);
        return header != null && "true".equals(header.trim());
    }

    /** 原文交给 Invoker，由它去掉首尾空白后再和当前快照比较。 */
    static String confirmToken(io.javalin.http.Context ctx) {
        return ctx.header(Invoker.CONFIRM_TOKEN_HEADER);
    }

    static String accountMismatch(String selector) {
        return "请求头 X-Hermit-Account 与查询参数 " + selector + " 不一致。";
    }

    /**
     * @return 已经写过更早的拒绝（权限、能力停用、不存在）时为 true。账号名探针被拒绝时为 false，调用方再写冲突 400。
     */
    private boolean writeEarlierRejection(
            Context ctx,
            ApiKeyPrincipal principal,
            String conch,
            String action,
            String method
    ) {
        InvokeOutcome gate = runtime.invoker().invoke(
                InvokeRequest.of(principal, conch, action, Map.of(), GatewayResponses.trace(ctx))
                        .account(Optional.of(ACCOUNT_ADMISSION_PROBE))
                        .channel(CallChannel.HTTP)
                        .httpMethod(method));
        if (invalidAccountName(gate)) {
            return false;
        }
        GatewayResponses.writeOutcome(ctx, gate);
        return true;
    }

    private static boolean invalidAccountName(InvokeOutcome outcome) {
        if (outcome.status() != 400) {
            return false;
        }
        JsonNode error = ApiJson.tree(outcome.body()).path("error");
        return ErrorCode.INVALID_INPUT.name().equals(error.path("code").asText())
                && Invoker.INVALID_ACCOUNT_NAME.equals(error.path("message").asText());
    }

    private static Optional<String> headerAccount(Context ctx) {
        String account = ctx.header("X-Hermit-Account");
        if (account == null || account.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(account);
    }

    private static Optional<String> queryValue(Context ctx, String name) {
        List<String> values = ctx.queryParamMap().get(name);
        if (values == null || values.isEmpty() || values.get(0) == null || values.get(0).isBlank()) {
            return Optional.empty();
        }
        return Optional.of(values.get(0));
    }

    private static Map<String, Object> queryInput(Context ctx, String skip) {
        LinkedHashMap<String, Object> input = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : ctx.queryParamMap().entrySet()) {
            if (skip != null && skip.equals(entry.getKey())) {
                continue;
            }
            if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                input.put(entry.getKey(), entry.getValue().get(0));
            }
        }
        return input;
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

    private static String bodyMessage(IllegalArgumentException ex) {
        String message = ex.getMessage();
        if ("invalid json".equals(message) || "request body must be a json object".equals(message)) {
            return message;
        }
        return "invalid json";
    }

    private static void route(Javalin http, String path, io.javalin.http.Handler handler) {
        for (HandlerType method : METHODS) {
            http.addHttpHandler(method, path, handler);
        }
    }

    private boolean consoleSessionRequired(Context ctx) {
        if (!runtime.consolePassword().isSet() || sessionProbe(ctx)) {
            return false;
        }
        return !runtime.consoleSessions().valid(ctx.cookie(ConsoleSessions.COOKIE));
    }

    /** Login and the session probe stay open so a browser can learn whether a password is set. */
    private static boolean sessionProbe(Context ctx) {
        if (!"/console/api/session".equals(ctx.path())) {
            return false;
        }
        String method = ctx.method().name();
        return "GET".equals(method) || "POST".equals(method);
    }

    private static boolean consoleApi(String path) {
        return "/console/api".equals(path) || path.startsWith("/console/api/");
    }

    private static boolean grantConsoleRoute(String path) {
        return (path.startsWith("/console/api/local-conches/") && path.endsWith("/pending/confirm"))
                || "/console/api/local-conches/grants".equals(path)
                || path.startsWith("/console/api/local-conches/grants/")
                || "/console/api/approvals".equals(path)
                || path.startsWith("/console/api/approvals/");
    }

    private static boolean consolePage(String path) {
        return "/console".equals(path) || path.startsWith("/console/");
    }

    static void checkAliases(Map<String, String> aliases) {
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        for (Map.Entry<String, String> alias : aliases.entrySet()) {
            CrabConfig.requireAlias(alias.getKey(), alias.getValue());
            if (alias.getKey().indexOf('{') >= 0 || alias.getKey().indexOf('}') >= 0) {
                throw new IllegalArgumentException("alias path cannot contain parameters");
            }
            if (!seen.add(alias.getKey())) {
                throw new IllegalStateException("alias conflict");
            }
        }
    }
}
