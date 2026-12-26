package dev.hermit.crab.mcp;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.JsonNode;

import dev.hermit.common.model.Action;
import dev.hermit.common.model.CapabilityKind;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.crab.engine.DevTraceDraft;
import dev.hermit.crab.files.FileScope;
import dev.hermit.crab.files.FileStage;
import dev.hermit.crab.files.FileStageException;
import dev.hermit.crab.sync.DisabledConches;
import dev.hermit.crab.gateway.UserMessages;
import dev.hermit.crab.runtime.ApiEnvelope;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.runtime.CapabilityHttp;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.runtime.InvokeOutcome;
import dev.hermit.crab.runtime.InvokeRequest;
import dev.hermit.crab.runtime.Invoker;
import dev.hermit.crab.upstream.McpCallPayload;
import dev.hermit.crab.store.ApiKeyPrincipal;
import dev.hermit.crab.store.CallChannel;
import dev.hermit.crab.store.CallLogStore;
import dev.hermit.crab.store.DevTraceStore;
import dev.hermit.crab.store.Origin;
import io.modelcontextprotocol.spec.McpSchema;

final class McpCalls {
    static final String DIRECT_MODE_HINT = "当前是直接模式，工具列表里的每个工具就是一个能力，直接调用。";
    private static final List<String> SEARCH_FIELDS = List.of("query", "conch", "group", "ungrouped", "kind");
    private static final List<String> READ_CALL_FIELDS = List.of("name", "arguments", "account");
    static final String IDEMPOTENCY_UNSUPPORTED =
            "这个能力不支持 idempotencyKey（describe_capability 的 supportsIdempotencyKey 为 false），本次没有执行。"
                    + "请去掉该参数再调用；调用超时或断连后，先查询确认上一次是否已生效再重试。";
    private static final List<String> WRITE_CALL_FIELDS = List.of("name", "arguments", "account", "idempotencyKey");
    private static final List<String> SENSITIVE_CALL_FIELDS =
            List.of("name", "arguments", "account", "idempotencyKey", "reason");
    static final String REASON_UNSUPPORTED =
            "该能力不需要控制台强确认（consoleConfirm 为 false），日常调用请勿传 reason。";
    /** 入参里有 account 的开发者工具：目录调用的顶层 account 与请求头 X-Hermit-Account 转给它们。 */
    private static final Set<String> DEV_ACCOUNT_TOOLS =
            Set.of(McpCatalog.TRIAL_RUN, McpCatalog.TEST_LOGIN, McpCatalog.MCP_REFRESH);
    static final String ACCOUNT_MISMATCH = "顶层 account 和 arguments.account 不一致。账号只写一处。";
    private static final List<String> CREATE_UPLOAD_FIELDS = List.of("filename", "mimeType");
    private static final com.fasterxml.jackson.databind.ObjectMapper CANONICAL_JSON =
            com.fasterxml.jackson.databind.json.JsonMapper.builder()
                    .configure(com.fasterxml.jackson.databind.MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
                    .configure(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                    .build();
    private static final String REPLAYED_SUCCESS_NOTE =
            "注：本次结果来自同 idempotencyKey 上一次执行的幂等回放（replayed=true），未重复向系统提交。";
    private static final String REPLAYED_ERROR_HINT =
            "这是同 idempotencyKey 上一次执行缓存的失败结果（replayed=true），本次未重复提交上游；"
                    + "请先核实上次操作是否已生效，如需重新执行请更换新的 idempotencyKey。";
    private static final String CREATE_UPLOAD_NEXT =
            "一张票据仅限上传 1 个文件，且无需也不要附带 Authorization 或 X-Hermit-Key 请求头。按环境二选一："
                    + "(1) 有本机终端且文件在本机：执行 curl -X POST \"<uploadUrl>\" -H \"Content-Type: <MIME类型或application/octet-stream>\" --data-binary @<本地路径>"
                    + "（申请时未传 filename 可在 URL 后补 ?name=<URL编码文件名>），确认返回 HTTP 200 且 success=true 后，再把本响应里的 fileId 传给目标上传能力；"
                    + "(2) 纯对话客户端或文件在用户电脑上：把 uploadPageUrl 直接发给用户在浏览器点选上传（免登录控制台、免复制 fileId），"
                    + "然后停下来等用户回复「已上传」，再用同一个 fileId 调用目标上传能力——不要在上传完成前提前调用，也不要反复申请新链接。";
    /** 只读 Key 调用两个写入口，或经它们调写能力。 */
    static final String READ_ONLY_KEY = "这把 API Key 只允许调用只读能力。";
    static final String TRACE_DENIED =
            "这把 API Key 不能读取这条追踪。能力追踪按 Key 授权范围查看（只读 Key 仅限只读能力），测试登录、刷新工具列表及全部控制台本地调试追踪需要点名该本地包的整包读写 Key 或本机全部权限读写 Key。其他 API Key 和正式包的追踪不能读。";
    static final String TRACE_ABSENT = "没有这条追踪。编号不存在。";
    /** 编号对得上一条调用记录，但那次调用没有开发追踪（正式规则包，或开发者模式关着时的调用）。 */
    static final String TRACE_OUT_OF_SCOPE =
            "这条调用不在可查范围：它没有开发追踪（正式规则包和开发者模式关着时的调用都不记）。可以在 Crab 控制台的调用记录里按这个编号查看。";
    static final String TRACE_REJECTED = "试跑被拒，没有留下追踪。";
    static final String TRACE_DELETED = "追踪已删。关掉开发者模式时会删除全部追踪。";
    static final String CONFIRM_TIMEOUT = "等待确认超时。请重新发起，并在客户端确认。";

    private final CrabRuntime runtime;
    private final McpCatalog catalog;
    private final AuthoringCalls authoring;

    McpCalls(CrabRuntime runtime, McpCatalog catalog) {
        this.runtime = runtime;
        this.catalog = catalog;
        this.authoring = new AuthoringCalls(runtime);
    }

    /** 带幂等键的调用这一次失败、结果已按键存下时，接在按错误码推出的提示后面。不写字段名：直接工具里它可能叫 _idempotency_key。 */
    static final String FAILURE_SAVED_UNDER_KEY_HINT =
            "这次失败已按本次传的幂等键存下，再用同一个键只会拿回这次的失败；确认要重新执行时请换一个新的幂等键。";

    /** 调用记录、响应头和失败体共用的这一次编号。目录模式决定未知工具的 hint。 */
    /**
     * {@code traceId} 在执行前被拒时就是请求编号。{@code stored} 在真正执行（写了调用记录或追踪）后置为 true，
     * 只有这时编号才能拿去查，响应头才带 {@code X-Hermit-Trace}。
     */
    record Attempt(
            boolean directory,
            String traceId,
            AtomicBoolean stored,
            AtomicBoolean replayed,
            java.util.concurrent.atomic.AtomicReference<String> effectiveTraceId
    ) {
        Attempt(boolean directory, String traceId) {
            this(directory, traceId, new AtomicBoolean(), new AtomicBoolean(),
                    new java.util.concurrent.atomic.AtomicReference<>(traceId));
        }
    }

    /** 工具结果，以及这次调用有没有留下能查的记录、是否幂等回放、最终对外追踪编号。 */
    record Called(McpSchema.CallToolResult result, boolean traced, boolean replayed, String traceId) {
    }

    McpSchema.CallToolResult call(
            ApiKeyPrincipal principal,
            McpSession session,
            Optional<String> headerAccount,
            JsonNode params
    ) {
        return call(principal, session, headerAccount, params, UUID.randomUUID().toString());
    }

    McpSchema.CallToolResult call(
            ApiKeyPrincipal principal,
            McpSession session,
            Optional<String> headerAccount,
            JsonNode params,
            String traceId
    ) {
        return call(principal, session, headerAccount, params, traceId, true);
    }

    McpSchema.CallToolResult call(
            ApiKeyPrincipal principal,
            McpSession session,
            Optional<String> headerAccount,
            JsonNode params,
            String traceId,
            boolean localCaller
    ) {
        return callTraced(principal, session, headerAccount, params, traceId, localCaller).result();
    }

    Called callTraced(
            ApiKeyPrincipal principal,
            McpSession session,
            Optional<String> headerAccount,
            JsonNode params,
            String traceId,
            boolean localCaller
    ) {
        Attempt attempt = new Attempt(catalog.directory(principal), traceId == null || traceId.isBlank()
                ? UUID.randomUUID().toString()
                : traceId);
        McpSchema.CallToolResult result = dispatch(principal, session, headerAccount, params, localCaller, attempt);
        return new Called(result, attempt.stored().get(), attempt.replayed().get(), attempt.effectiveTraceId().get());
    }

    private McpSchema.CallToolResult dispatch(
            ApiKeyPrincipal principal,
            McpSession session,
            Optional<String> headerAccount,
            JsonNode params,
            boolean localCaller,
            Attempt attempt
    ) {
        McpSchema.CallToolRequest request;
        try {
            request = McpJson.convert(params, McpSchema.CallToolRequest.class);
        } catch (IllegalArgumentException ex) {
            throw new McpProtocolException();
        }
        String name = request.name() == null ? "" : request.name();
        if (name.isBlank()) {
            return fail(attempt, "INVALID_INPUT", "name is required");
        }
        try {
            runtime.requireUnlocked();
        } catch (dev.hermit.crab.runtime.ClientLockedException ex) {
            return fail(attempt, McpErrors.CLIENT_LOCKED, ex.getMessage());
        }
        Map<String, Object> arguments = request.arguments() == null ? Map.of() : request.arguments();
        if (attempt.directory()) {
            return directory(principal, session, headerAccount, name, arguments, localCaller, attempt);
        }
        if (McpCatalog.DEV_CONCH.equals(name)) {
            return devEntry(principal, session, headerAccount, arguments, localCaller, attempt);
        }
        if (McpCatalog.devToolName(name)) {
            return directDevNotDirect(principal, name, attempt);
        }
        if (McpCatalog.CREATE_UPLOAD.equals(name)) {
            return createUpload(principal, arguments, attempt, CapabilityKind.SENSITIVE);
        }
        Optional<McpCatalog.CapabilityRef> found = catalog.find(principal, name);
        if (found.isEmpty()) {
            if (McpCatalog.directoryToolName(name)) {
                return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null, DIRECT_MODE_HINT);
            }
            return missingTool(principal, attempt, name, true);
        }
        return invokeDirect(principal, session, headerAccount, found.get(), arguments, attempt);
    }

    /** 直接模式下开发者工具包的唯一入口：不带 tool 返回清单，带 tool 转给对应的开发者工具。 */
    private McpSchema.CallToolResult devEntry(
            ApiKeyPrincipal principal,
            McpSession session,
            Optional<String> headerAccount,
            Map<String, Object> arguments,
            boolean localCaller,
            Attempt attempt
    ) {
        if (principal != null && !principal.scope().devTools()) {
            return fail(attempt, "FORBIDDEN", AuthoringCalls.NEEDS_DEV_SCOPE);
        }
        for (String key : arguments.keySet()) {
            if (!"tool".equals(key) && !"arguments".equals(key)) {
                return fail(attempt, "INVALID_INPUT", "不认识的字段 " + key + "。只接受 tool 和 arguments。");
            }
        }
        Object tool = arguments.get("tool");
        if (tool == null) {
            if (!catalog.devModeEnabled()) {
                return fail(attempt, "NOT_CONFIGURED", AuthoringCalls.DEV_MODE_CLOSED);
            }
            return ok(catalog.devOverview(principal, localCaller));
        }
        if (!(tool instanceof String text) || !McpCatalog.devToolName(text)) {
            return fail(attempt, "INVALID_INPUT", "tool 不是开发者工具名。不带参数调用 hermit_dev 查看可用的工具。");
        }
        Object raw = arguments.get("arguments");
        Map<String, Object> input = copyObject(raw);
        if (raw != null && input == null) {
            return fail(attempt, "INVALID_INPUT", "arguments must be an object");
        }
        Map<String, Object> devInput = input == null ? new LinkedHashMap<>() : input;
        McpSchema.CallToolResult accountFailure = devAccount(attempt, text, devInput, null, headerAccount);
        if (accountFailure != null) {
            return accountFailure;
        }
        return devCall(principal, session, text, devInput, localCaller, attempt, CapabilityKind.SENSITIVE);
    }

    private McpSchema.CallToolResult directDevNotDirect(ApiKeyPrincipal principal, String name, Attempt attempt) {
        String tail = !catalog.devVisible(principal)
                ? "（需使用勾选了开发者工具的 API Key 并在 Crab 控制台打开开发者模式）。"
                : catalog.devModeEnabled()
                        ? "（不带参数调用 hermit_dev 可查看可用工具）。"
                        : "（请先在 Crab 控制台概览打开开发者模式后再调用）。";
        String hint = "开发者工具不平铺在工具列表里，不能直接以工具名调用。请通过入口工具 hermit_dev(tool=\""
                + name + "\", arguments={…}) 调用" + tail;
        return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null, hint);
    }

    private McpSchema.CallToolResult directoryDevNotDirect(ApiKeyPrincipal principal, String name, Attempt attempt) {
        boolean readOnlyKey = principal != null && principal.scope().readOnlyOnly();
        CapabilityKind kind = McpCatalog.devKind(name, principal);
        if (readOnlyKey && kind != CapabilityKind.READ) {
            return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null,
                    "开发者工具不直接出现在工具列表里，且当前只读 API Key 只能调用只读能力"
                            + (catalog.devVisible(principal)
                                    ? "（可用 list_systems 或 search_capabilities(conch=\"hermit_dev\") 查看当前 Key 可用的开发者工具）。"
                                    : "（需先使用具备写权限且勾选开发者工具的 API Key 并在 Crab 控制台打开开发者模式）。"));
        }
        String callTool = McpCatalog.callWith(kind);
        String tail = !catalog.devVisible(principal)
                ? "（需使用勾选了开发者工具的 API Key 并在 Crab 控制台打开开发者模式）。"
                : catalog.devModeEnabled()
                        ? "（可用 list_systems 或 search_capabilities(conch=\"hermit_dev\") 查看全部开发者工具）。"
                        : "（可用 list_systems 或 search_capabilities(conch=\"hermit_dev\") 查看工具，调用前需在 Crab 控制台打开开发者模式）。";
        String hint = "开发者工具不直接出现在工具列表里，不能直接以工具名调用。请用 "
                + callTool + "(name=\"" + name + "\", arguments={…}) 调用" + tail;
        return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null, hint);
    }

    /**
     * {@code entry} 是调用方用的入口对应的类别：call_capability 是 READ，call_write_capability 是 WRITE，
     * 其余（call_sensitive_capability、直接调用、hermit_dev 入口）是 SENSITIVE。
     */
    private McpSchema.CallToolResult devCall(
            ApiKeyPrincipal principal,
            McpSession session,
            String name,
            Map<String, Object> arguments,
            boolean localCaller,
            Attempt attempt,
            CapabilityKind entry
    ) {
        if (principal != null && !principal.scope().devTools()) {
            return fail(attempt, "FORBIDDEN", AuthoringCalls.NEEDS_DEV_SCOPE);
        }
        // 试跑按被试跑能力的类别判断，在 AuthoringCalls.trial 里查。
        if (!McpCatalog.TRIAL_RUN.equals(name) && !McpCatalog.devKind(name).allowedBy(entry)) {
            // 只读 Key 没有写入口：不要让它换工具，直接说明这把 Key 不能写。
            if (principal != null && principal.scope().readOnlyOnly()) {
                return fail(attempt, "FORBIDDEN", READ_ONLY_KEY);
            }
            return wrongEntry(attempt, name, McpCatalog.devKind(name));
        }
        if (McpCatalog.DEBUG_TRACE.equals(name)) {
            return readTrace(principal, arguments, attempt, localCaller);
        }
        if (!McpCatalog.DEBUG_TRACE.equals(name)) {
            if (!localCaller) {
                return fail(attempt, "FORBIDDEN", AuthoringCalls.LOCAL_ONLY);
            }
        }
        if (McpCatalog.DEBUG_TRACE_LIST.equals(name)) {
            return listTraces(principal, arguments, attempt, localCaller);
        }
        if (McpCatalog.GUIDE.equals(name)) {
            return authoring.guide(arguments, attempt);
        }
        if (McpCatalog.READ_YAML.equals(name)) {
            return authoring.readYaml(principal, arguments, attempt);
        }
        if (McpCatalog.AUTH_LIST.equals(name)) {
            return authoring.authList(principal, arguments, attempt);
        }
        if (McpCatalog.CAPTURE_LIST.equals(name)) {
            return authoring.captureList(principal, arguments, attempt);
        }
        if (McpCatalog.CAPTURE_GET.equals(name)) {
            return authoring.captureGet(principal, arguments, attempt);
        }
        if (McpCatalog.VALIDATE.equals(name)) {
            return authoring.validate(arguments, attempt);
        }
        if (McpCatalog.SAVE_LOCAL.equals(name)) {
            return authoring.save(principal, session, arguments, attempt);
        }
        if (McpCatalog.TEST_LOGIN.equals(name)) {
            return authoring.testLogin(principal, arguments, attempt);
        }
        if (McpCatalog.MCP_REFRESH.equals(name)) {
            return authoring.mcpRefresh(principal, arguments, attempt);
        }
        if (McpCatalog.MCP_CONFIGURE.equals(name)) {
            return authoring.mcpConfigure(principal, arguments, attempt);
        }
        if (McpCatalog.DRY_RUN_RESPONSE.equals(name)) {
            return authoring.dryRunResponse(principal, arguments, attempt);
        }
        if (McpCatalog.STAGE_TEXT_FILE.equals(name)) {
            return authoring.stageTextFile(principal, arguments, attempt);
        }
        if (McpCatalog.TRIAL_RUN.equals(name)) {
            return authoring.trial(principal, arguments, attempt, entry);
        }
        return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL);
    }

    private McpSchema.CallToolResult directory(
            ApiKeyPrincipal principal,
            McpSession session,
            Optional<String> headerAccount,
            String name,
            Map<String, Object> arguments,
            boolean localCaller,
            Attempt attempt
    ) {
        return switch (name) {
            case McpCatalog.LIST_SYSTEMS -> ok(catalog.listSystems(principal, localCaller));
            case McpCatalog.SEARCH -> search(principal, arguments, localCaller, attempt);
            case McpCatalog.DESCRIBE -> describe(principal, arguments, localCaller, attempt);
            case McpCatalog.CALL -> callCapability(
                    principal, session, headerAccount, arguments, localCaller, attempt, CapabilityKind.READ);
            case McpCatalog.CALL_WRITE -> callCapability(
                    principal, session, headerAccount, arguments, localCaller, attempt, CapabilityKind.WRITE);
            case McpCatalog.CALL_SENSITIVE -> callCapability(
                    principal, session, headerAccount, arguments, localCaller, attempt, CapabilityKind.SENSITIVE);
            case McpCatalog.DEV_CONCH -> failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null,
                    "目录模式下没有 hermit_dev 入口工具，内置开发者工具已收进工具目录。"
                            + (!catalog.devVisible(principal)
                                    ? "需使用勾选了开发者工具的 API Key 并在 Crab 控制台打开开发者模式，"
                                            + "再通过 list_systems 或 search_capabilities(conch=\"hermit_dev\") 查看并按 callWith 调用。"
                                    : catalog.devModeEnabled()
                                            ? "请用 list_systems、search_capabilities(conch=\"hermit_dev\") 查看，"
                                                    + "再按 callWith 用 call_capability / call_write_capability / call_sensitive_capability 调用。"
                                            : "请用 list_systems 或 search_capabilities(conch=\"hermit_dev\") 查看，"
                                                    + "并在 Crab 控制台打开开发者模式后按 callWith 用 call_capability / call_write_capability / call_sensitive_capability 调用。"));
            case McpCatalog.CREATE_UPLOAD -> {
                String denied = runtime.fileUploadDeniedReason(principal);
                yield denied != null
                        ? failAsRequest(attempt, "FORBIDDEN", denied)
                        : failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null,
                                "能力不直接出现在工具列表里。请用 " + McpCatalog.CALL_WRITE
                                        + "(name=\"" + McpCatalog.CREATE_UPLOAD + "\", arguments={…}) 调用。");
            }
            default -> {
                if (McpCatalog.devToolName(name)) {
                    yield directoryDevNotDirect(principal, name, attempt);
                }
                Optional<McpCatalog.CapabilityRef> found = catalog.find(principal, name);
                if (found.isPresent()) {
                    // 目录模式下工具列表只有目录工具，业务能力必须经 callWith 指明的目录工具调用。
                    yield failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null,
                            "能力不直接出现在工具列表里。请用 "
                                    + McpCatalog.callWith(found.get().action().kind())
                                    + "(name=\"" + name + "\", arguments={…}) 调用。");
                }
                yield missingTool(principal, attempt, name, true);
            }
        };
    }

    /** 用更宽松的入口调更严的能力：不执行，告诉调用方该用哪个入口。 */
    static McpSchema.CallToolResult wrongEntry(Attempt attempt, String name, CapabilityKind kind) {
        return failAsRequest(attempt, "INVALID_INPUT", wrongEntryMessage(kind), "name",
                "请改用 " + McpCatalog.callWith(kind) + "(name=\"" + name + "\", arguments={…})。"
                        + (kind == CapabilityKind.SENSITIVE ? "调用前先向用户说明要做什么和参数，取得同意。" : ""));
    }

    static String wrongEntryMessage(CapabilityKind kind) {
        return kind == CapabilityKind.SENSITIVE
                ? "这个能力是敏感操作，没有执行。要用 " + McpCatalog.CALL_SENSITIVE + " 调用。"
                : "这个能力会修改数据，没有执行。要用 " + McpCatalog.CALL_WRITE + " 调用。";
    }

    /** 目录工具只认声明过的字段。多出来的字段悄悄丢掉会让调用方以为它生效了。 */
    private static McpSchema.CallToolResult unknownField(
            Map<String, Object> arguments, List<String> allowed, String advice, Attempt attempt) {
        for (String key : arguments.keySet()) {
            if (!allowed.contains(key)) {
                return fail(attempt, "INVALID_INPUT", "不认识的字段 " + key + "。" + advice, key);
            }
        }
        return null;
    }

    private McpSchema.CallToolResult search(
            ApiKeyPrincipal principal, Map<String, Object> arguments, boolean localCaller, Attempt attempt) {
        McpSchema.CallToolResult unknown = unknownField(
                arguments, SEARCH_FIELDS, "只接受 query、conch、group、ungrouped、kind。", attempt);
        if (unknown != null) {
            return unknown;
        }
        Object rawQuery = arguments.get("query");
        String query = null;
        if (rawQuery != null) {
            if (!(rawQuery instanceof String text)) {
                return fail(attempt, "INVALID_INPUT", "query 必须是字符串。", "query");
            }
            if (!text.isBlank()) {
                query = text;
            }
        }
        Object rawConch = arguments.get("conch");
        if (rawConch != null && !(rawConch instanceof String)) {
            return fail(attempt, "INVALID_INPUT", "conch 必须是字符串。", "conch");
        }
        String conch = rawConch instanceof String name && !name.isBlank() ? name : null;
        Object rawGroup = arguments.get("group");
        if (rawGroup != null && !(rawGroup instanceof String)) {
            return fail(attempt, "INVALID_INPUT", "group 必须是字符串。", "group");
        }
        String group = rawGroup instanceof String path && !path.isBlank() ? path : null;
        Object rawUngrouped = arguments.get("ungrouped");
        boolean ungrouped = false;
        if (rawUngrouped != null) {
            if (!(rawUngrouped instanceof Boolean flag)) {
                return fail(attempt, "INVALID_INPUT", "ungrouped 必须是布尔值。", "ungrouped");
            }
            ungrouped = flag;
        }
        Object rawKind = arguments.get("kind");
        CapabilityKind kind = null;
        if (rawKind != null) {
            if (!(rawKind instanceof String text)) {
                return fail(attempt, "INVALID_INPUT", "kind 必须是字符串（read、write 或 sensitive）。", "kind");
            }
            String trimmed = text.strip();
            if (!trimmed.isEmpty()) {
                kind = parseKind(trimmed);
                if (kind == null) {
                    return fail(attempt, "INVALID_INPUT", "kind 只能是 read、write 或 sensitive。", "kind");
                }
            }
        }
        if (group != null && ungrouped) {
            return fail(attempt, "INVALID_INPUT", "group 和 ungrouped 不能同时使用。", "group");
        }
        if (query == null && group == null && !ungrouped && conch == null && kind == null) {
            return fail(attempt, "INVALID_INPUT", "缺少 query。传 query 搜索，或传 conch、group、ungrouped、kind 浏览能力。", "query");
        }
        return ok(catalog.search(principal, query, conch, group, ungrouped, kind, localCaller));
    }

    private static CapabilityKind parseKind(String value) {
        return switch (value) {
            case "read" -> CapabilityKind.READ;
            case "write" -> CapabilityKind.WRITE;
            case "sensitive" -> CapabilityKind.SENSITIVE;
            default -> null;
        };
    }

    private McpSchema.CallToolResult describe(
            ApiKeyPrincipal principal, Map<String, Object> arguments, boolean localCaller, Attempt attempt) {
        McpSchema.CallToolResult unknown = unknownField(arguments, List.of("name"), "只接受 name。", attempt);
        if (unknown != null) {
            return unknown;
        }
        Object name = arguments.get("name");
        if (!(name instanceof String text) || text.isBlank()) {
            return fail(attempt, "INVALID_INPUT", "name is required");
        }
        return catalog.describe(principal, text, localCaller)
                .map(McpCalls::ok)
                .orElseGet(() -> hasClientPrefix(text)
                        ? failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null, CAPABILITY_NAME_PREFIX_HINT)
                        : failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL));
    }

    private McpSchema.CallToolResult callCapability(
            ApiKeyPrincipal principal,
            McpSession session,
            Optional<String> headerAccount,
            Map<String, Object> arguments,
            boolean localCaller,
            Attempt attempt,
            CapabilityKind entry
    ) {
        // 两个写入口不出现在只读 Key 的工具列表里；直接按名字调也拒绝。
        if (entry != CapabilityKind.READ && principal != null && principal.scope().readOnlyOnly()) {
            return fail(attempt, "FORBIDDEN", READ_ONLY_KEY);
        }
        // 先于开发者工具分流：否则 call_capability(name=hermit_dev__read_yaml, conch=…) 仍会丢参数。
        if (entry == CapabilityKind.READ && arguments.containsKey("idempotencyKey")) {
            return failAsRequest(
                    attempt,
                    "INVALID_INPUT",
                    "只读调用（call_capability）不需要也不接受 idempotencyKey，请省略该参数。",
                    "idempotencyKey");
        }
        if (entry != CapabilityKind.SENSITIVE && arguments.containsKey("reason")) {
            String msg = entry == CapabilityKind.READ
                    ? "只读调用（call_capability）不需要控制台强确认，日常调用请勿传 reason。"
                    : "普通写调用（call_write_capability）不需要控制台强确认，日常调用请勿传 reason。";
            return failAsRequest(attempt, "INVALID_INPUT", msg, "reason");
        }
        List<String> allowedFields = switch (entry) {
            case READ -> READ_CALL_FIELDS;
            case WRITE -> WRITE_CALL_FIELDS;
            case SENSITIVE -> SENSITIVE_CALL_FIELDS;
        };
        String fieldHint = switch (entry) {
            case READ -> "只接受 name、arguments、account；能力参数要放进 arguments。";
            case WRITE -> "只接受 name、arguments、account、idempotencyKey；能力参数要放进 arguments。";
            case SENSITIVE -> "只接受 name、arguments、account、idempotencyKey、reason（reason 仅限 consoleConfirm 能力）；能力参数要放进 arguments。";
        };
        McpSchema.CallToolResult unknown = unknownField(arguments, allowedFields, fieldHint, attempt);
        if (unknown != null) {
            return unknown;
        }
        Object name = arguments.get("name");
        if (!(name instanceof String text) || text.isBlank()) {
            return fail(attempt, "INVALID_INPUT", "name is required");
        }
        Optional<String> idempotencyKey = Optional.empty();
        if (entry != CapabilityKind.READ && arguments.containsKey("idempotencyKey")
                && arguments.get("idempotencyKey") != null) {
            idempotencyKey = parseIdempotencyKey(arguments.get("idempotencyKey"));
            if (idempotencyKey == null) {
                return failAsRequest(
                        attempt,
                        "INVALID_INPUT",
                        "idempotencyKey 格式不对：1 到 128 个可见 ASCII 字符。",
                        "idempotencyKey");
            }
        }
        String reason = null;
        if (entry == CapabilityKind.SENSITIVE && arguments.containsKey("reason")
                && arguments.get("reason") != null) {
            Object rawReason = arguments.get("reason");
            if (!(rawReason instanceof String str)) {
                return failAsRequest(attempt, "INVALID_INPUT", "reason 必须是字符串。", "reason");
            }
            try {
                reason = dev.hermit.crab.runtime.ConsoleApprovals.normalizeReason(str);
            } catch (IllegalArgumentException ex) {
                return failAsRequest(attempt, "INVALID_INPUT", ex.getMessage(), "reason");
            }
        }
        if (McpCatalog.devToolName(text)) {
            if (idempotencyKey.isPresent()) {
                return failAsRequest(
                        attempt, "INVALID_INPUT", "内置工具不支持 idempotencyKey，请省略该参数。", "idempotencyKey");
            }
            if (reason != null) {
                return failAsRequest(
                        attempt, "INVALID_INPUT", "内置工具不需要控制台强确认，请勿传 reason。", "reason");
            }
            Object raw = arguments.get("arguments");
            Map<String, Object> devInput = copyObject(raw);
            if (raw != null && devInput == null) {
                return fail(attempt, "INVALID_INPUT", "arguments must be an object");
            }
            if (devInput == null) {
                devInput = new LinkedHashMap<>();
            }
            McpSchema.CallToolResult accountFailure =
                    devAccount(attempt, text, devInput, arguments.get("account"), headerAccount);
            if (accountFailure != null) {
                return accountFailure;
            }
            return devCall(principal, session, text, devInput, localCaller, attempt, entry);
        }
        if (McpCatalog.CREATE_UPLOAD.equals(text)) {
            if (idempotencyKey.isPresent()) {
                return failAsRequest(
                        attempt, "INVALID_INPUT", "内置工具不支持 idempotencyKey，请省略该参数。", "idempotencyKey");
            }
            if (reason != null) {
                return failAsRequest(
                        attempt, "INVALID_INPUT", "内置工具不需要控制台强确认，请勿传 reason。", "reason");
            }
            Object raw = arguments.get("arguments");
            Map<String, Object> uploadInput = copyObject(raw);
            if (raw != null && uploadInput == null) {
                return fail(attempt, "INVALID_INPUT", "arguments must be an object");
            }
            McpSchema.CallToolResult accountFailure =
                    devAccount(attempt, text, new LinkedHashMap<>(), arguments.get("account"), headerAccount);
            if (accountFailure != null) {
                return accountFailure;
            }
            return createUpload(principal, uploadInput == null ? Map.of() : uploadInput, attempt, entry);
        }
        Optional<McpCatalog.CapabilityRef> found = catalog.find(principal, text);
        if (found.isEmpty()) {
            return missingTool(principal, attempt, text, false);
        }
        Object rawArguments = arguments.get("arguments");
        Map<String, Object> input = copyObject(rawArguments);
        if (rawArguments != null && input == null) {
            return fail(attempt, "INVALID_INPUT", "arguments must be an object");
        }
        if (input == null) {
            input = Map.of();
        }
        Optional<String> account = account(headerAccount, arguments.get("account"));
        if (account == null) {
            return failAsRequest(attempt, "INVALID_INPUT", Invoker.INVALID_ACCOUNT_NAME, "account");
        }
        CapabilityKind kind = found.get().action().kind();
        if (!kind.allowedBy(entry)) {
            if (principal != null && principal.scope().readOnlyOnly()) {
                return fail(attempt, "FORBIDDEN", READ_ONLY_KEY);
            }
            return wrongEntry(attempt, text, kind);
        }
        if (idempotencyKey.isPresent() && !McpCatalog.directSupportsIdempotency(found.get().action())) {
            // 不能接受了却不生效：调用方会以为带着同一个键重试是安全的。
            return failAsRequest(attempt, "INVALID_INPUT", IDEMPOTENCY_UNSUPPORTED, "idempotencyKey");
        }
        if (reason != null && !found.get().action().mcp().consoleConfirm()) {
            return failAsRequest(attempt, "INVALID_INPUT", REASON_UNSUPPORTED, "reason");
        }
        return invoke(principal, found.get(), input, account, idempotencyKey, reason, attempt);
    }

    /** 签发一次性免 Key 文件上传票据：与 POST /api/-/files 共用动态上传权限判定。 */
    private McpSchema.CallToolResult createUpload(
            ApiKeyPrincipal principal,
            Map<String, Object> arguments,
            Attempt attempt,
            CapabilityKind entry
    ) {
        if (!CapabilityKind.WRITE.allowedBy(entry)) {
            if (principal != null && principal.scope().readOnlyOnly()) {
                return fail(attempt, "FORBIDDEN", CrabRuntime.READ_ONLY_FILE_UPLOAD);
            }
            return wrongEntry(attempt, McpCatalog.CREATE_UPLOAD, CapabilityKind.WRITE);
        }
        String denied = runtime.fileUploadDeniedReason(principal);
        if (denied != null) {
            return fail(attempt, "FORBIDDEN", denied);
        }
        McpSchema.CallToolResult unknown = unknownField(
                arguments, CREATE_UPLOAD_FIELDS, "只接受 filename 和 mimeType。", attempt);
        if (unknown != null) {
            return unknown;
        }
        Object rawFilename = arguments.get("filename");
        if (rawFilename != null && !(rawFilename instanceof String)) {
            return fail(attempt, "INVALID_INPUT", "filename 必须是字符串。", "filename");
        }
        Object rawMime = arguments.get("mimeType");
        if (rawMime != null && !(rawMime instanceof String)) {
            return fail(attempt, "INVALID_INPUT", "mimeType 必须是字符串。", "mimeType");
        }
        String filename = rawFilename instanceof String s && !s.isBlank() ? s : null;
        String mimeType = rawMime instanceof String s && !s.isBlank() ? s : null;
        FileStage.UploadTicket ticket;
        try {
            ticket = runtime.fileStage().createUploadTicket(
                    principal == null ? null : principal.id(), filename, mimeType);
        } catch (FileStageException ex) {
            String code = ex.status() == 403 ? "FORBIDDEN"
                    : ex.status() == 429 ? "CONFLICT"
                    : "INVALID_INPUT";
            return fail(attempt, code, ex.getMessage());
        }
        String base = FileScope.currentPublicBase();
        if (base == null || base.isBlank()) {
            base = runtime.fileBase();
        }
        Map<String, Object> body = ticket.view(base);
        body.put("next", CREATE_UPLOAD_NEXT);
        return ok(body);
    }

    private McpSchema.CallToolResult invokeDirect(
            ApiKeyPrincipal principal,
            McpSession session,
            Optional<String> headerAccount,
            McpCatalog.CapabilityRef ref,
            Map<String, Object> arguments,
            Attempt attempt
    ) {
        LinkedHashMap<String, Object> input = new LinkedHashMap<>(arguments);
        // 账号选择、幂等键与审批说明不是能力入参。校验前先拿掉，避免被当成未声明字段。
        String selector = McpCatalog.hasAccountParam(ref.action()) ? "_account" : "account";
        Object rawAccount = input.remove(selector);
        Optional<String> account = account(headerAccount, rawAccount);
        if (account == null) {
            return failAsRequest(attempt, "INVALID_INPUT", Invoker.INVALID_ACCOUNT_NAME, selector);
        }
        Optional<String> idempotencyKey = Optional.empty();
        if (McpCatalog.directSupportsIdempotency(ref.action())) {
            String idemField = McpCatalog.hasIdempotencyKeyParam(ref.action()) ? "_idempotency_key" : "idempotencyKey";
            if (input.containsKey(idemField)) {
                Object rawKey = input.remove(idemField);
                if (rawKey != null) {
                    idempotencyKey = parseIdempotencyKey(rawKey);
                    if (idempotencyKey == null) {
                        return failAsRequest(
                                attempt,
                                "INVALID_INPUT",
                                idemField + " 格式不对：1 到 128 个可见 ASCII 字符。",
                                idemField);
                    }
                }
            }
        }
        String reason = null;
        if (ref.action().mcp().consoleConfirm()) {
            String reasonField = McpCatalog.directReasonField(ref.action());
            if (input.containsKey(reasonField)) {
                Object rawReason = input.remove(reasonField);
                if (rawReason != null) {
                    if (!(rawReason instanceof String str)) {
                        return failAsRequest(attempt, "INVALID_INPUT", reasonField + " 必须是字符串。", reasonField);
                    }
                    try {
                        reason = dev.hermit.crab.runtime.ConsoleApprovals.normalizeReason(str);
                    } catch (IllegalArgumentException ex) {
                        return failAsRequest(attempt, "INVALID_INPUT", ex.getMessage(), reasonField);
                    }
                }
            }
        }
        return invoke(principal, ref, input, account, idempotencyKey, reason, attempt);
    }

    private static final String CAPABILITY_NAME_PREFIX_HINT =
            "能力名（name）不带客户端服务前缀（如 hermit_ / hermit__ / mcp__），格式为「系统__能力」（内置开发者工具为 hermit_dev__工具名）。请用 list_systems 或 search_capabilities 核对准确的能力名。";

    private static boolean hasClientPrefix(String name) {
        return name != null && (name.startsWith("hermit__")
                || name.startsWith("mcp__")
                || name.endsWith("_hermit_dev"));
    }

    /**
     * A tool name is {@code conch__action}. A tombstoned conch that is not loaded is
     * {@code CONCH_DISABLED}. A loaded conch, including one Reef has stopped distributing,
     * is called through {@code Invoker} and is not handled here.
     */
    private McpSchema.CallToolResult missingTool(
            ApiKeyPrincipal principal, Attempt attempt, String toolName, boolean topLevelTool) {
        String disabled = longestConchPrefix(toolName, callableNames(runtime.disabledConches().names()));
        if (disabled != null && runtime.registry().find(disabled).isEmpty()) {
            String live = longestConchPrefix(toolName, runtime.registry().snapshot().keySet());
            if (live == null || live.length() <= disabled.length()) {
                return failAsRequest(attempt, "CONCH_DISABLED", DisabledConches.CALL_MESSAGE);
            }
        }
        // 整包在本机停用：工具不在列表里，说明原因而不是说没有这个工具。
        String switchedOff = longestConchPrefix(toolName, callableNames(runtime.conchSwitchedOffNames()));
        if (switchedOff != null && runtime.registry().find(switchedOff).isPresent()) {
            String live = longestConchPrefix(toolName, runtime.registry().snapshot().keySet());
            if (live == null || live.length() <= switchedOff.length()) {
                return failAsRequest(attempt, "CONCH_DISABLED", Invoker.CONCH_SWITCHED_OFF_CALL);
            }
        }
        // 装着、但当前校验不让载入的包：工具不在列表里，也不能说成没有这个工具。
        String rejected = longestConchPrefix(toolName, callableNames(runtime.ruleDisabledNames()));
        if (rejected != null) {
            String live = longestConchPrefix(toolName, runtime.registry().snapshot().keySet());
            if (live == null || live.length() <= rejected.length()) {
                return failAsRequest(attempt, "CONCH_DISABLED", Invoker.RULE_DISABLED_CALL);
            }
        }
        if (!topLevelTool) {
            if (McpCatalog.directoryToolName(toolName)) {
                return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null,
                        toolName + " 是目录工具本身，不是能力名；请直接调用工具 " + toolName + "。");
            }
            if (McpCatalog.DEV_CONCH.equals(toolName)) {
                return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null,
                        "hermit_dev 是内置开发者工具包的系统名，不是具体能力名。请先用 search_capabilities(conch=\"hermit_dev\") 查看具体的 hermit_dev__* 能力名及 callWith，再调用。");
            }
        }
        String prefixedDir = McpCatalog.matchPrefixedDirectoryTool(toolName);
        if (prefixedDir != null) {
            if (!topLevelTool) {
                return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null,
                        prefixedDir + " 是目录工具本身，不是业务能力名；请直接调用工具 " + prefixedDir + "（不带客户端服务前缀），不要传给 name 参数。");
            }
            if (attempt.directory()) {
                return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null,
                        "客户端展示工具时可能会自动加上服务名前缀，但协议原始工具名不带前缀。请直接调用 " + prefixedDir + "（不要加服务名前缀）。");
            }
            return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null,
                    "当前是直接模式，没有目录工具 " + prefixedDir + "，且协议原始工具名不带客户端服务前缀。请先核对 tools/list，直接调用其中的「系统__能力」（内置开发者工具通过 hermit_dev 入口调用）。");
        }
        String prefixedDev = McpCatalog.matchPrefixedDevTool(toolName);
        if (prefixedDev != null) {
            if (attempt.directory()) {
                String callTool = McpCatalog.callWith(McpCatalog.devKind(prefixedDev, principal));
                return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null,
                        "能力名不带客户端服务前缀，且开发者工具不平铺在工具列表里。请用 "
                                + callTool + "(name=\"" + prefixedDev + "\", arguments={…}) 调用（不要加服务名前缀）。");
            }
            return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null,
                    "协议工具名不带客户端服务前缀，且开发者工具不平铺在工具列表里。请通过 hermit_dev(tool=\""
                            + prefixedDev + "\", arguments={…}) 调用。");
        }
        if (hasClientPrefix(toolName)) {
            if (!topLevelTool) {
                return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null, CAPABILITY_NAME_PREFIX_HINT);
            }
            if (attempt.directory()) {
                return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null,
                        "协议原始工具名不带客户端服务前缀（如 hermit_ / hermit__ / mcp__）。"
                                + "目录模式下工具列表只有 list_systems、search_capabilities、describe_capability、call_capability、call_write_capability、call_sensitive_capability；"
                                + "请先用 list_systems 或 search_capabilities 查找真实能力名（形如 系统__能力 或 hermit_dev__工具名）。");
            }
            return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL, null,
                    "协议原始工具名不带客户端服务前缀（如 hermit_ / hermit__ / mcp__）。请先核对 tools/list，直接调用其中的「系统__能力」（内置开发者工具通过 hermit_dev 入口调用）。");
        }
        return failAsRequest(attempt, "NOT_FOUND", McpErrors.UNKNOWN_TOOL);
    }

    private java.util.Set<String> callableNames(java.util.Set<String> names) {
        if (names.isEmpty()) {
            return names;
        }
        java.util.LinkedHashSet<String> filtered = new java.util.LinkedHashSet<>();
        for (String name : names) {
            if (!runtime.isKnownAuthenticator(name)) {
                filtered.add(name);
            }
        }
        return filtered;
    }

    private McpSchema.CallToolResult readTrace(
            ApiKeyPrincipal principal,
            Map<String, Object> arguments,
            Attempt attempt,
            boolean localCaller
    ) {
        if (!runtime.debug().get().enabled()) {
            String id = arguments.get("traceId") instanceof String text ? text.trim() : "";
            if (runtime.deletedTrace(id)) {
                return fail(attempt, "NOT_FOUND", TRACE_DELETED);
            }
            return fail(attempt, "NOT_CONFIGURED", AuthoringCalls.DEV_MODE_CLOSED);
        }
        if (arguments.size() != 1 || !arguments.containsKey("traceId")) {
            return fail(attempt, "INVALID_INPUT", arguments.containsKey("traceId")
                    ? "unknown field"
                    : "traceId is required");
        }
        Object raw = arguments.get("traceId");
        if (!(raw instanceof String traceId) || traceId.isBlank()) {
            return fail(attempt, "INVALID_INPUT", "traceId is required");
        }
        DevTraceStore.Trace trace = runtime.devTraces().find(traceId).orElse(null);
        if (trace == null) {
            if (runtime.deletedTrace(traceId)) {
                return fail(attempt, "NOT_FOUND", TRACE_DELETED);
            }
            if (runtime.rejectedTrial(traceId)) {
                return fail(attempt, "NOT_FOUND", TRACE_REJECTED);
            }
            if (runtime.callLogs().findByTraceId(traceId).isPresent()) {
                return fail(attempt, "NOT_FOUND", TRACE_OUT_OF_SCOPE);
            }
            return fail(attempt, "NOT_FOUND", TRACE_ABSENT);
        }
        if (!visible(principal, trace.origin(), trace.conch(), trace.action(), trace.traceId(), localCaller)) {
            return fail(attempt, "FORBIDDEN", TRACE_DENIED);
        }
        Object devTrace;
        try {
            devTrace = ApiJson.objectMap(trace.body().getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException ex) {
            return fail(attempt, "NOT_FOUND", "not found");
        }
        String note = DevTraceDraft.UNTRUSTED_NOTE;
        if (hasCredentialBearingStep(devTrace)) {
            note = note + "（含 credentialBearing=true 步骤：携带凭证或 credential: true 脚本派生签名的请求，其响应正文是 JSON 对象或数组（含带 BOM 的和 JSONP）时保留结构、只把已知凭证、敏感字段名的值和形似令牌的长字符串换成 ***，其他正文整段隐藏；紧邻提取的变量摘要显示为 ***，不影响非敏感字段的正式返回结果。）";
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("traceId", trace.traceId());
        body.put("conch", trace.conch());
        body.put("account", trace.account());
        body.put("action", trace.action());
        body.put("note", note);
        body.put("untrusted", true);
        body.put("createdAt", trace.createdAt() == null ? null : trace.createdAt().toString());
        body.put("expiresAt", trace.expiresAt() == null ? null : trace.expiresAt().toString());
        body.put("devTrace", devTrace);
        return ok(body);
    }

    private static boolean hasCredentialBearingStep(Object devTrace) {
        if (!(devTrace instanceof Map<?, ?> map)) {
            return false;
        }
        if (!(map.get("steps") instanceof java.util.List<?> steps)) {
            return false;
        }
        for (Object item : steps) {
            if (item instanceof Map<?, ?> step && Boolean.TRUE.equals(step.get("credentialBearing"))) {
                return true;
            }
        }
        return false;
    }

    private static final Set<String> TRACE_LIST_FIELDS = Set.of("conch", "action", "limit");

    private McpSchema.CallToolResult listTraces(
            ApiKeyPrincipal principal,
            Map<String, Object> arguments,
            Attempt attempt,
            boolean localCaller
    ) {
        if (!runtime.debug().get().enabled()) {
            return fail(attempt, "NOT_CONFIGURED", AuthoringCalls.DEV_MODE_CLOSED);
        }
        for (String key : arguments.keySet()) {
            if (!TRACE_LIST_FIELDS.contains(key)) {
                return failAsRequest(attempt, "INVALID_INPUT", "未知字段 " + key + "。");
            }
        }
        String conch = null;
        if (arguments.containsKey("conch") && arguments.get("conch") != null) {
            if (!(arguments.get("conch") instanceof String text)) {
                return failAsRequest(attempt, "INVALID_INPUT", "conch 必须是字符串。", "conch");
            }
            if (!text.isBlank()) {
                conch = text.trim();
            }
        }
        String action = null;
        if (arguments.containsKey("action") && arguments.get("action") != null) {
            if (!(arguments.get("action") instanceof String text)) {
                return failAsRequest(attempt, "INVALID_INPUT", "action 必须是字符串。", "action");
            }
            if (!text.isBlank()) {
                action = text.trim();
            }
        }
        int limit = 10;
        if (arguments.containsKey("limit") && arguments.get("limit") != null) {
            Object rawLimit = arguments.get("limit");
            if (!(rawLimit instanceof Number number)
                    || rawLimit instanceof Double
                    || rawLimit instanceof Float) {
                return failAsRequest(attempt, "INVALID_INPUT", "limit 必须是 1 到 30 之间的整数。", "limit");
            }
            int parsed = number.intValue();
            if (parsed < 1 || parsed > 30) {
                return failAsRequest(attempt, "INVALID_INPUT", "limit 必须是 1 到 30 之间的整数。", "limit");
            }
            limit = parsed;
        }
        java.util.List<DevTraceStore.TraceSummary> candidates =
                runtime.devTraces().listRecent(conch, action, DevTraceStore.MAX_LIST_LIMIT);
        java.util.ArrayList<Map<String, Object>> traces = new java.util.ArrayList<>();
        for (DevTraceStore.TraceSummary row : candidates) {
            if (!visible(principal, row.origin(), row.conch(), row.action(), row.traceId(), localCaller)) {
                continue;
            }
            LinkedHashMap<String, Object> item = new LinkedHashMap<>();
            item.put("traceId", row.traceId());
            item.put("conch", row.conch());
            item.put("account", row.account());
            item.put("action", row.action());
            if (row.ok() != null) {
                item.put("ok", row.ok());
            }
            if (row.errorCode() != null) {
                item.put("errorCode", row.errorCode());
            }
            if (row.timedOut() != null) {
                item.put("timedOut", row.timedOut());
            }
            if (row.durationMs() != null) {
                item.put("durationMs", row.durationMs());
            }
            item.put("createdAt", row.createdAt() == null ? null : row.createdAt().toString());
            item.put("expiresAt", row.expiresAt() == null ? null : row.expiresAt().toString());
            traces.add(item);
            if (traces.size() >= limit) {
                break;
            }
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("traces", traces);
        body.put("total", traces.size());
        body.put("engine", authoring.engineSummary());
        body.put("activeCalls", visibleActiveCalls(principal, conch, action, localCaller));
        body.put("note", traces.isEmpty()
                ? "当前没有可见的本机开发追踪。请在控制台执行测试登录/试跑，或调用 hermit_dev__trial_run 后再查。"
                : "调用 hermit_dev__debug_trace(traceId=...) 查看完整脱敏步骤详情。");
        return ok(body);
    }

    private java.util.List<Map<String, Object>> visibleActiveCalls(
            ApiKeyPrincipal principal,
            String conchFilter,
            String actionFilter,
            boolean localCaller
    ) {
        if (principal == null || principal.scope() == null) {
            return java.util.List.of();
        }
        boolean fullLocalDev = localCaller
                && principal.scope().grantsAllOfficial()
                && !principal.scope().readOnlyOnly()
                && principal.scope().groups().isEmpty()
                && principal.scope().actions().isEmpty();
        java.util.ArrayList<Map<String, Object>> out = new java.util.ArrayList<>();
        for (dev.hermit.crab.engine.SessionManager.InFlight call : runtime.activeCalls()) {
            String conch = call.key().conch();
            if (conchFilter != null && !conchFilter.equals(conch)) {
                continue;
            }
            if (actionFilter != null && !actionFilter.equals(call.action())) {
                continue;
            }
            if (!activeCallVisible(principal, call, fullLocalDev)) {
                continue;
            }
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("origin", call.key().origin().name());
            row.put("conch", conch);
            row.put("account", call.key().account());
            row.put("action", call.action());
            row.put("phase", call.phase());
            row.put("exclusive", call.exclusive());
            row.put("elapsedMs", call.elapsedMs());
            row.put("waitingCount", call.waitingCount());
            if (exposeActiveTraceId(principal, call, fullLocalDev)) {
                row.put("traceId", call.traceId());
            }
            out.add(row);
        }
        return out;
    }

    private static boolean exposeActiveTraceId(
            ApiKeyPrincipal principal,
            dev.hermit.crab.engine.SessionManager.InFlight call,
            boolean fullLocalDev
    ) {
        if (call.traceId() == null || call.traceId().isBlank()) {
            return false;
        }
        if (call.apiKeyId() != null) {
            return call.apiKeyId().equals(principal.id());
        }
        // 控制台/内部触发的本地登录类诊断（test_login / login_input），仅对具备整包读写开发权限的 Key 暴露追踪编号。
        return call.key().origin() == Origin.LOCAL
                && (fullLocalDev || fullPackageReadWrite(principal, call.key().conch()));
    }

    private static boolean fullPackageReadWrite(ApiKeyPrincipal principal, String conch) {
        return !principal.scope().readOnlyOnly()
                && principal.scope().conches().contains(conch)
                && principal.scope().groups().isEmpty()
                && principal.scope().actions().isEmpty();
    }

    private boolean activeCallVisible(
            ApiKeyPrincipal principal,
            dev.hermit.crab.engine.SessionManager.InFlight call,
            boolean fullLocalDev
    ) {
        String conch = call.key().conch();
        Origin origin = call.key().origin();
        ConchDoc doc = runtime.registry().find(conch, origin).orElse(null);
        boolean isAuthenticator = (doc != null && "auth".equals(doc.driver()))
                || runtime.registry().authenticator(conch).isPresent();
        if (isAuthenticator) {
            return fullLocalDev;
        }
        if (origin == Origin.LOCAL && !principal.scope().allowsLocal(conch)) {
            return false;
        }
        Action action = doc == null || call.action() == null ? null : doc.actions().get(call.action());
        if (action != null) {
            return principal.permits(conch, call.action(), action.group(), CapabilityHttp.readOnly(action));
        }
        return fullLocalDev || fullPackageReadWrite(principal, conch);
    }

    /**
     * Local traces only. A call recorded under another API key always stays hidden.
     * A named key that lists the local conch can read console/CLI traces within its permission scope.
     * A full-scope key can read its own {@code hermit_dev__trial_run} traces, and when connecting locally
     * without read-only restriction in developer mode, can also read console/CLI local traces
     * ({@code test_login}, {@code login_input}, {@code mcp_refresh}, and console trials where {@code apiKeyId == null}).
     * Official traces are never stored and stay hidden.
     */
    private boolean visible(
            ApiKeyPrincipal principal,
            Origin traceOrigin,
            String conch,
            String actionName,
            String traceId,
            boolean localCaller
    ) {
        if (traceOrigin != Origin.LOCAL || principal == null || principal.scope() == null) {
            return false;
        }
        CallLogStore.CallDetail detail = runtime.callLogs().findByTraceId(traceId).orElse(null);
        if (detail != null && detail.call().apiKeyId() != null
                && !detail.call().apiKeyId().equals(principal.id())) {
            return false;
        }
        boolean fullPackageReadWrite = !principal.scope().readOnlyOnly()
                && principal.scope().groups().isEmpty()
                && principal.scope().actions().isEmpty();
        boolean namesConch = principal.scope().conches().contains(conch);
        boolean ownTrial = ownLocalTrial(principal, detail);
        boolean localConsoleTrace = localCaller
                && principal.scope().grantsAllOfficial()
                && fullPackageReadWrite
                && (detail == null || detail.call().apiKeyId() == null);
        if (!namesConch && !ownTrial && !localConsoleTrace) {
            return false;
        }
        if (DevTraceStore.MCP_REFRESH_ACTION.equals(actionName)
                || DevTraceStore.TEST_LOGIN_ACTION.equals(actionName)
                || DevTraceStore.LOGIN_INPUT_ACTION.equals(actionName)) {
            return (namesConch || localConsoleTrace) && fullPackageReadWrite;
        }
        ConchDoc doc = runtime.registry().find(conch, Origin.LOCAL).orElse(null);
        Action action = doc == null ? null : doc.actions().get(actionName);
        if (action == null) {
            return fullPackageReadWrite;
        }
        if (localConsoleTrace) {
            return true;
        }
        return principal.permits(conch, actionName, action.group(), CapabilityHttp.readOnly(action));
    }

    /** Full-scope key, and the call log is the trial that key started. */
    private static boolean ownLocalTrial(ApiKeyPrincipal principal, CallLogStore.CallDetail detail) {
        if (detail == null || principal.scope() == null || !principal.scope().grantsAllOfficial()) {
            return false;
        }
        String channel = detail.call().channel();
        return ("CONSOLE".equals(channel) || "MCP".equals(channel))
                && principal.id().equals(detail.call().apiKeyId());
    }

    private static String longestConchPrefix(String toolName, Set<String> conches) {
        if (toolName == null || conches == null) {
            return null;
        }
        String best = null;
        for (String conch : conches) {
            if (conch == null || conch.isEmpty()) {
                continue;
            }
            if (toolName.startsWith(conch + "__") && (best == null || conch.length() > best.length())) {
                best = conch;
            }
        }
        return best;
    }

    /** {@code null} 表示不是合法的 1..128 可见 ASCII 幂等键。 */
    private static Optional<String> parseIdempotencyKey(Object raw) {
        if (!(raw instanceof String text) || !dev.hermit.crab.runtime.IdempotencyKeys.valid(text)) {
            return null;
        }
        return Optional.of(text);
    }

    private static String canonicalInputSha256(Map<String, Object> input) {
        try {
            byte[] bytes = CANONICAL_JSON.writeValueAsBytes(input == null ? Map.of() : input);
            return dev.hermit.crab.runtime.BodyDigests.sha256(bytes);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("failed to serialize MCP arguments for idempotency digest", ex);
        }
    }

    private McpSchema.CallToolResult invoke(
            ApiKeyPrincipal principal,
            McpCatalog.CapabilityRef ref,
            Map<String, Object> input,
            Optional<String> account,
            Optional<String> idempotencyKey,
            String consoleConfirmReason,
            Attempt attempt
    ) {
        InvokeOutcome outcome;
        try {
            // 每次都带上按类别放行时看到的那份规则包和来源：之后换了版本或来源就拒绝（审计 A01），
            // 不会按只读放行、执行的却是写操作。
            InvokeRequest request = InvokeRequest.of(
                            principal, ref.conch().conch(), ref.action().name(), input, attempt.traceId())
                    .account(account)
                    .channel(CallChannel.MCP)
                    .confirmedAgainst(ref.conch(), ref.origin())
                    .consoleConfirmReason(consoleConfirmReason);
            if (idempotencyKey != null && idempotencyKey.isPresent()
                    && CapabilityHttp.method(ref.action()) == dev.hermit.common.model.HttpMethod.POST) {
                request = request.idempotency(idempotencyKey, canonicalInputSha256(input));
            }
            outcome = runtime.invoker().invoke(request);
        } catch (RuntimeException ex) {
            return fail(attempt, "INTERNAL", "internal error");
        }
        return fromOutcome(outcome, attempt, principal, ref);
    }

    /** 目录模式调用工具无固定 outputSchema：超过此大小仅放 content 一份文本，避免 structuredContent 翻倍占上下文。 */
    static final int DIRECTORY_STRUCTURED_LIMIT = 16 * 1024;
    private static final int SPILL_PREVIEW_BYTES = 2048;

    private McpSchema.CallToolResult fromOutcome(
            InvokeOutcome outcome,
            Attempt attempt,
            ApiKeyPrincipal principal,
            McpCatalog.CapabilityRef ref
    ) {
        if (!outcome.requestOnly()) {
            attempt.stored().set(true);
        }
        if (outcome.replayed()) {
            attempt.replayed().set(true);
            if (outcome.traceId() != null && !outcome.traceId().isBlank()) {
                attempt.effectiveTraceId().set(outcome.traceId());
            }
        }
        JsonNode envelope;
        try {
            envelope = ApiJson.tree(outcome.body());
        } catch (IllegalArgumentException ex) {
            return toolError("INTERNAL", "internal error", null, attempt.directory(), attempt.traceId());
        }
        if (outcome.mcpCall() != null) {
            return mcpPayload(outcome, envelope, attempt, principal, ref);
        }
        if (envelope.path("success").asBoolean(false)) {
            Object data = structured(envelope.get("data"));
            String json = ApiJson.write(data == null ? Map.of() : data);
            byte[] utf8 = json.getBytes(StandardCharsets.UTF_8);
            int maxOutputBytes = runtime.config().mcpMaxOutputBytes();
            if (utf8.length > maxOutputBytes) {
                return spillOutput(utf8, json, "application/json", ref, principal, attempt, outcome.replayed(), false);
            }
            if (attempt.directory() && utf8.length > DIRECTORY_STRUCTURED_LIMIT) {
                return okTextOnlyJson(json, outcome.replayed());
            }
            return outcome.replayed() ? okReplayed(data) : ok(data);
        }
        String code = envelope.path("error").path("code").asText("INTERNAL");
        String message = envelope.path("error").path("message").asText("");
        if ("IDEMPOTENCY_CONFLICT".equals(code) && Invoker.IDEMPOTENCY_CONFLICT.equals(message)) {
            message = "同一个 idempotencyKey（直接模式同名冲突时为 _idempotency_key）已用于另一组参数，无法重复使用。";
        }
        if (outcome.requestOnly()) {
            McpSchema.CallToolResult result = failAsRequest(attempt, code, message);
            if ("CONSOLE_CONFIRM_REQUIRED".equals(code)) {
                result = withConsoleConfirmDetails(result, envelope.get("data"));
            }
            return result;
        }
        String logged = envelope.path("traceId").asText("");
        String traceId = logged.isBlank() ? attempt.traceId() : logged;
        if (outcome.replayed()) {
            attempt.effectiveTraceId().set(traceId);
        }
        McpSchema.CallToolResult result =
                toolError(code, message, null, attempt.directory(), traceId, true, outcome.replayed());
        if ("LOGIN_INPUT_REQUIRED".equals(code)) {
            result = withLoginInputDetails(result, envelope.get("data"));
        }
        return outcome.isSavedUnderKey() && !outcome.replayed() ? withSavedUnderKeyHint(result) : result;
    }

    @SuppressWarnings("unchecked")
    private static McpSchema.CallToolResult withConsoleConfirmDetails(McpSchema.CallToolResult result, JsonNode data) {
        if (data == null || !data.isObject()) {
            return result;
        }
        if (!(result.structuredContent() instanceof Map<?, ?> structured)
                || !(structured.get("error") instanceof Map<?, ?> error)) {
            return result;
        }
        LinkedHashMap<String, Object> patched = new LinkedHashMap<>((Map<String, Object>) error);
        String tasksUrl = data.path("tasksUrl").asText("");
        String approvalId = data.path("approvalId").asText("");
        boolean hasReason = data.path("hasReason").asBoolean(false);
        patched.put("hint", McpErrors.consoleConfirmHint(tasksUrl, approvalId, hasReason));
        if (!approvalId.isBlank()) {
            patched.put("approvalId", approvalId);
        }
        if (!tasksUrl.isBlank()) {
            patched.put("tasksUrl", tasksUrl);
        }
        if (data.path("conch").isTextual()) {
            patched.put("conch", data.path("conch").asText());
        }
        if (data.path("action").isTextual()) {
            patched.put("action", data.path("action").asText());
        }
        if (data.path("account").isTextual()) {
            patched.put("account", data.path("account").asText());
        }
        if (data.path("expiresAt").isTextual()) {
            patched.put("expiresAt", data.path("expiresAt").asText());
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>((Map<String, Object>) structured);
        body.put("error", patched);
        return McpSchema.CallToolResult.builder()
                .addTextContent(ApiJson.write(patched))
                .structuredContent(body)
                .isError(true)
                .build();
    }

    @SuppressWarnings("unchecked")
    private static McpSchema.CallToolResult withLoginInputDetails(McpSchema.CallToolResult result, JsonNode data) {
        if (data == null || !data.isObject()) {
            return result;
        }
        String url = data.path("loginInputUrl").asText("");
        if (url.isBlank()) {
            return result;
        }
        if (!(result.structuredContent() instanceof Map<?, ?> structured)
                || !(structured.get("error") instanceof Map<?, ?> error)) {
            return result;
        }
        LinkedHashMap<String, Object> patched = new LinkedHashMap<>((Map<String, Object>) error);
        patched.put("hint", McpErrors.loginInputHint(url));
        patched.put("loginInputUrl", url);
        if (data.path("kind").isTextual()) {
            patched.put("kind", data.path("kind").asText());
        }
        if (data.path("label").isTextual()) {
            patched.put("label", data.path("label").asText());
        }
        if (data.path("expiresAt").isTextual()) {
            patched.put("expiresAt", data.path("expiresAt").asText());
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>((Map<String, Object>) structured);
        body.put("error", patched);
        return McpSchema.CallToolResult.builder()
                .addTextContent(ApiJson.write(patched))
                .structuredContent(body)
                .isError(true)
                .build();
    }

    @SuppressWarnings("unchecked")
    private static McpSchema.CallToolResult withSavedUnderKeyHint(McpSchema.CallToolResult result) {
        if (!(result.structuredContent() instanceof Map<?, ?> structured)
                || !(structured.get("error") instanceof Map<?, ?> error)) {
            return result;
        }
        LinkedHashMap<String, Object> patched = new LinkedHashMap<>((Map<String, Object>) error);
        Object hint = patched.get("hint");
        patched.put(
                "hint",
                hint == null || String.valueOf(hint).isBlank()
                        ? FAILURE_SAVED_UNDER_KEY_HINT
                        : hint + FAILURE_SAVED_UNDER_KEY_HINT);
        LinkedHashMap<String, Object> body = new LinkedHashMap<>((Map<String, Object>) structured);
        body.put("error", patched);
        return McpSchema.CallToolResult.builder()
                .addTextContent(ApiJson.write(patched))
                .structuredContent(body)
                .isError(true)
                .build();
    }

    private McpSchema.CallToolResult mcpPayload(
            InvokeOutcome outcome,
            JsonNode envelope,
            Attempt attempt,
            ApiKeyPrincipal principal,
            McpCatalog.CapabilityRef ref
    ) {
        McpCallPayload payload = outcome.mcpCall();
        try {
            if (envelope.path("success").asBoolean(false) && !payload.upstreamToolError()) {
                java.util.List<Object> content = payload.content();
                Object effectiveStructured = payload.structuredContent();
                String contentJson = ApiJson.write(content == null ? List.of() : content);
                int contentBytes = contentJson.getBytes(StandardCharsets.UTF_8).length;
                String structuredJson = effectiveStructured == null ? null : ApiJson.write(effectiveStructured);
                int structuredBytes = structuredJson == null ? 0 : structuredJson.getBytes(StandardCharsets.UTF_8).length;
                // 上游可能只在 text 写摘要。仅在单个文本块逐字包含同一份 JSON 时去重，
                // 否则独立的结构化明细也必须参与后续的大小判断和文件暂存。
                if (attempt.directory() && contentBytes + structuredBytes > DIRECTORY_STRUCTURED_LIMIT
                        && structuredJson != null && content != null && content.size() == 1
                        && content.get(0) instanceof Map<?, ?> block && "text".equals(block.get("type"))
                        && structuredJson.equals(block.get("text"))) {
                    effectiveStructured = null;
                    structuredBytes = 0;
                }
                int maxOutputBytes = runtime.config().mcpMaxOutputBytes();
                if (contentBytes + structuredBytes > maxOutputBytes) {
                    LinkedHashMap<String, Object> full = new LinkedHashMap<>();
                    full.put("content", content == null ? List.of() : content);
                    if (payload.structuredContent() != null) {
                        full.put("structuredContent", payload.structuredContent());
                    }
                    String fullJson = ApiJson.write(full);
                    byte[] utf8 = fullJson.getBytes(StandardCharsets.UTF_8);
                    boolean strictUpstreamSchema = !attempt.directory()
                            && ref != null
                            && ref.action() != null
                            && ref.action().tool() != null
                            && ref.action().tool().outputSchema() != null;
                    return spillOutput(
                            utf8, fullJson, "application/json", ref, principal, attempt, outcome.replayed(),
                            strictUpstreamSchema);
                }
                if (outcome.replayed()) {
                    java.util.ArrayList<Object> withNote = new java.util.ArrayList<>(content);
                    withNote.add(Map.of("type", "text", "text", REPLAYED_SUCCESS_NOTE));
                    content = withNote;
                }
                return mcpResult(content, effectiveStructured, false);
            }
            LinkedHashMap<String, Object> structured = new LinkedHashMap<>();
            if (payload.copyStructured() != null) {
                structured.putAll(payload.copyStructured());
            }
            LinkedHashMap<String, Object> error = new LinkedHashMap<>();
            error.put("code", envelope.path("error").path("code").asText("UPSTREAM_ERROR"));
            error.put("message", envelope.path("error").path("message").asText(""));
            error.put("upstreamToolError", true);
            if (outcome.replayed()) {
                error.put("replayed", true);
            }
            error.put("traceId", envelope.path("traceId").asText(attempt.traceId()));
            structured.put("error", error);
            java.util.List<Object> content = payload.content();
            if (outcome.replayed()) {
                java.util.ArrayList<Object> withNote = new java.util.ArrayList<>(content);
                withNote.add(Map.of("type", "text", "text", REPLAYED_ERROR_HINT));
                content = withNote;
            }
            if (outcome.isSavedUnderKey() && !outcome.replayed()) {
                java.util.ArrayList<Object> withNote = new java.util.ArrayList<>(content);
                withNote.add(Map.of("type", "text", "text", FAILURE_SAVED_UNDER_KEY_HINT));
                content = withNote;
            }
            return mcpResult(content, structured, true);
        } catch (RuntimeException ex) {
            return toolError("INTERNAL", "internal error", null, attempt.directory(), attempt.traceId());
        }
    }

    private McpSchema.CallToolResult spillOutput(
            byte[] utf8,
            String text,
            String mime,
            McpCatalog.CapabilityRef ref,
            ApiKeyPrincipal principal,
            Attempt attempt,
            boolean replayed,
            boolean omitStructured
    ) {
        int maxOutputBytes = runtime.config().mcpMaxOutputBytes();
        String conchName = ref != null && ref.conch() != null ? ref.conch().conch() : "output";
        String actionName = ref != null && ref.action() != null ? ref.action().name() : "result";
        String trace = attempt.effectiveTraceId().get();
        String shortTrace = trace != null && trace.length() > 8 ? trace.substring(0, 8) : (trace == null ? "0" : trace);
        String filename = conchName + "-" + actionName + "-" + shortTrace + ".json";
        int previewLimit = Math.min(SPILL_PREVIEW_BYTES, Math.max(512, maxOutputBytes / 4));
        String preview = utf8Prefix(text, previewLimit);

        LinkedHashMap<String, Object> summary = new LinkedHashMap<>();
        summary.put("truncated", Boolean.TRUE);
        summary.put("totalBytes", utf8.length);
        summary.put("maxOutputBytes", maxOutputBytes);
        String owner = principal == null ? null : principal.id();
        FileStage stage = runtime.fileStage();
        if (stage != null) {
            try {
                dev.hermit.crab.files.StagedFile saved = stage.store(utf8, filename, mime, owner);
                String base = FileScope.currentPublicBase();
                if (base == null || base.isBlank()) {
                    base = runtime.fileBase();
                }
                summary.put("fileId", saved.fileId());
                if (base != null && !base.isBlank()) {
                    summary.put("downloadUrl", base + dev.hermit.crab.files.FileRoutes.DOWNLOAD_PREFIX + saved.token());
                }
                summary.put("filename", saved.name());
                summary.put("mime", saved.mime());
                summary.put("sha256", saved.sha256());
                summary.put("expiresAt", saved.expiresAt().toString());
                summary.put("preview", preview);
                summary.put("hint", "结果过大（" + utf8.length + " 字节，超出 mcp.max_output_bytes=" + maxOutputBytes
                        + " 字节），完整 JSON 已自动存入当前 API Key 的文件暂存区。你可以将 downloadUrl 发给用户下载，"
                        + "或把 fileId 传给后续支持文件的能力，也可缩小筛选条件后重新查询。");
            } catch (FileStageException ex) {
                summary.put("spillError", ex.getMessage());
                summary.put("preview", preview);
                summary.put("hint", "结果过大（" + utf8.length + " 字节，超出 mcp.max_output_bytes=" + maxOutputBytes
                        + " 字节），且写入文件暂存区失败（" + ex.getMessage() + "），当前仅返回前缀预览；请缩小筛选条件或清理暂存区后重试。");
            }
        } else {
            summary.put("preview", preview);
            summary.put("hint", "结果过大（" + utf8.length + " 字节，超出 mcp.max_output_bytes=" + maxOutputBytes
                    + " 字节），当前仅返回前缀预览；请缩小筛选条件后重新查询。");
        }
        String summaryJson = ApiJson.write(summary);
        if (attempt.directory() || omitStructured) {
            return okTextOnlyJson(summaryJson, replayed);
        }
        return replayed ? okReplayed(summary) : ok(summary);
    }

    private static McpSchema.CallToolResult okTextOnlyJson(String json, boolean replayed) {
        McpSchema.CallToolResult.Builder builder = McpSchema.CallToolResult.builder()
                .addTextContent(json)
                .isError(false);
        if (replayed) {
            builder.addTextContent(REPLAYED_SUCCESS_NOTE);
        }
        return builder.build();
    }

    /** 按 UTF-8 字节预算截取安全前缀，不拆断多字节字符或代理对。 */
    private static String utf8Prefix(String text, int maxBytes) {
        if (text == null || text.isEmpty() || maxBytes <= 0) {
            return "";
        }
        int bytes = 0;
        int i = 0;
        int len = text.length();
        while (i < len) {
            int cp = text.codePointAt(i);
            int cpBytes = cp <= 0x7F ? 1 : cp <= 0x7FF ? 2 : cp <= 0xFFFF ? 3 : 4;
            if (bytes + cpBytes > maxBytes) {
                break;
            }
            bytes += cpBytes;
            i += Character.charCount(cp);
        }
        return i >= len ? text : text.substring(0, i) + "...";
    }

    private static McpSchema.CallToolResult mcpResult(java.util.List<Object> content, Object structured, boolean isError) {
        com.fasterxml.jackson.databind.node.ObjectNode node = McpJson.mapper().createObjectNode();
        node.set("content", McpJson.mapper().valueToTree(content == null ? java.util.List.of() : content));
        if (structured != null) {
            node.set("structuredContent", McpJson.mapper().valueToTree(structured));
        }
        node.put("isError", isError);
        return McpJson.mapper().convertValue(node, McpSchema.CallToolResult.class);
    }

    private static Object structured(JsonNode data) {
        if (data == null || data.isNull()) {
            return Map.of();
        }
        if (data.isObject()) {
            return McpJson.mapper().convertValue(data, Map.class);
        }
        return Map.of("value", McpJson.mapper().convertValue(data, Object.class));
    }

    /**
     * 内置工具的账号选择。要选账号的开发者工具（试跑、测试登录、刷新 MCP）：顶层 {@code account}
     * 等同 {@code arguments.account}，两处不一致时拒绝；都没写时用请求头。其它内置工具不选账号，
     * 顶层写了 account 就拒绝，免得调用方以为选中了账号。请求头是会话级默认值，对它们不报错。
     * 返回 {@code null} 表示通过，{@code input} 可能被补上 account。
     */
    private static McpSchema.CallToolResult devAccount(
            Attempt attempt, String tool, Map<String, Object> input, Object top, Optional<String> header) {
        if (top != null && !(top instanceof String)) {
            return failAsRequest(attempt, "INVALID_INPUT", Invoker.INVALID_ACCOUNT_NAME, "account");
        }
        String explicit = top instanceof String text && !text.isBlank() ? text : null;
        if (!DEV_ACCOUNT_TOOLS.contains(tool)) {
            if (explicit != null) {
                return failAsRequest(attempt, "INVALID_INPUT", tool + " 不选账号，请去掉 account。", "account");
            }
            return null;
        }
        Object inner = input.get("account");
        if (explicit != null) {
            if (inner != null && !explicit.equals(inner)) {
                return failAsRequest(attempt, "INVALID_INPUT", ACCOUNT_MISMATCH, "account");
            }
            input.put("account", explicit);
            return null;
        }
        if (inner == null && header != null && header.isPresent() && !header.get().isBlank()) {
            input.put("account", header.get());
        }
        return null;
    }

    /** {@code null} means the selector was not a string. Blank falls back to the header. */
    private static Optional<String> account(Optional<String> header, Object raw) {
        if (raw == null) {
            return header;
        }
        if (!(raw instanceof String text)) {
            return null;
        }
        if (text.isBlank()) {
            return header;
        }
        return Optional.of(text);
    }

    private static Map<String, Object> copyObject(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return copy;
    }

    static McpSchema.CallToolResult ok(Object structured) {
        Object body = structured == null ? Map.of() : structured;
        return McpSchema.CallToolResult.builder()
                .addTextContent(ApiJson.write(body))
                .structuredContent(body)
                .isError(false)
                .build();
    }

    /** 只放 content 一份（不带 structuredContent）：正文很大的工具两份都交给模型会多占一倍上下文。 */
    static McpSchema.CallToolResult okTextOnly(Object body) {
        return McpSchema.CallToolResult.builder()
                .addTextContent(ApiJson.write(body == null ? Map.of() : body))
                .isError(false)
                .build();
    }

    /** 幂等回放成功：保持 structuredContent 原样满足 outputSchema，在 content 附加一条中文回放提示。 */
    private static McpSchema.CallToolResult okReplayed(Object structured) {
        Object body = structured == null ? Map.of() : structured;
        return McpSchema.CallToolResult.builder()
                .addTextContent(ApiJson.write(body))
                .addTextContent(REPLAYED_SUCCESS_NOTE)
                .structuredContent(body)
                .isError(false)
                .build();
    }

    /**
     * 没有执行就失败：参数不对、开发者模式关着、确认没过、查不到追踪等。这些都没有留下记录，
     * 只给请求编号，不给查不到的追踪编号。执行过的失败走 {@link #fromOutcome}。
     */
    static McpSchema.CallToolResult fail(Attempt attempt, String code, String message) {
        return failAsRequest(attempt, code, message);
    }

    /** A trial rejected before execution has no trace. The response must not hand back an id. */
    static McpSchema.CallToolResult failWithoutTrace(Attempt attempt, String code, String message) {
        return toolError(code, message, null, attempt.directory(), null, false, false);
    }

    /** The id is a request number. It is not a trace and must not be opened in the call drawer. */
    static McpSchema.CallToolResult failAsRequest(Attempt attempt, String code, String message) {
        return failAsRequest(attempt, code, message, null);
    }

    static McpSchema.CallToolResult failAsRequest(Attempt attempt, String code, String message, String field) {
        return failAsRequest(attempt, code, message, field, null);
    }

    /** {@code hint} 非空时替换按错误码推出的默认提示。 */
    static McpSchema.CallToolResult failAsRequest(
            Attempt attempt, String code, String message, String field, String hint) {
        String resolved = code == null || code.isBlank() ? "INTERNAL" : code;
        String english = message == null ? "" : message;
        String text = UserMessages.zh(english);
        LinkedHashMap<String, String> error = new LinkedHashMap<>();
        error.put("code", resolved);
        error.put("message", text);
        error.put("hint", hint != null ? hint : McpErrors.toolHint(resolved, english, attempt.directory()));
        error.put("requestId", attempt.traceId());
        error.put("requestNote", ApiEnvelope.REQUEST_NOTE);
        String named = field == null || field.isBlank() ? McpErrors.fieldOf(english) : field;
        if (named != null && !named.isBlank()) {
            error.put("field", named);
        }
        LinkedHashMap<String, Object> structured = new LinkedHashMap<>();
        structured.put("error", error);
        structured.put("requestId", attempt.traceId());
        structured.put("requestNote", ApiEnvelope.REQUEST_NOTE);
        return McpSchema.CallToolResult.builder()
                .addTextContent(ApiJson.write(error))
                .structuredContent(structured)
                .isError(true)
                .build();
    }

    static McpSchema.CallToolResult fail(Attempt attempt, String code, String message, String field) {
        return failAsRequest(attempt, code, message, field);
    }

    static McpSchema.CallToolResult toolError(
            String code,
            String message,
            String field,
            boolean directory,
            String traceId
    ) {
        return toolError(code, message, field, directory, traceId, true, false);
    }

    static McpSchema.CallToolResult toolError(
            String code,
            String message,
            String field,
            boolean directory,
            String traceId,
            boolean includeTrace
    ) {
        return toolError(code, message, field, directory, traceId, includeTrace, false);
    }

    static McpSchema.CallToolResult toolError(
            String code,
            String message,
            String field,
            boolean directory,
            String traceId,
            boolean includeTrace,
            boolean replayed
    ) {
        String resolved = code == null || code.isBlank() ? "INTERNAL" : code;
        String text = message == null ? "" : message;
        if ("NOT_FOUND".equals(resolved) && (text.isBlank() || "not found".equals(text))) {
            text = McpErrors.UNKNOWN_TOOL;
        }
        LinkedHashMap<String, Object> error = new LinkedHashMap<>();
        error.put("code", resolved);
        error.put("message", text);
        error.put("hint", replayed ? REPLAYED_ERROR_HINT : McpErrors.toolHint(resolved, text, directory));
        if (replayed) {
            error.put("replayed", Boolean.TRUE);
        }
        if (includeTrace) {
            String id = traceId == null || traceId.isBlank() ? UUID.randomUUID().toString() : traceId;
            error.put("traceId", id);
        }
        String named = field == null || field.isBlank() ? McpErrors.fieldOf(text) : field;
        if (named != null && !named.isBlank()) {
            error.put("field", named);
        }
        LinkedHashMap<String, Object> structured = new LinkedHashMap<>();
        structured.put("error", error);
        return McpSchema.CallToolResult.builder()
                .addTextContent(ApiJson.write(error))
                .structuredContent(structured)
                .isError(true)
                .build();
    }
}
