package dev.hermit.common.validate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.hermit.common.http.HostNames;
import dev.hermit.common.mcp.McpAddresses;
import dev.hermit.common.mcp.McpLimits;
import dev.hermit.common.mcp.ToolSnapshots;
import dev.hermit.common.model.Action;
import dev.hermit.common.model.AliveCheck;
import dev.hermit.common.model.Auth;
import dev.hermit.common.model.CapabilityGroups;
import dev.hermit.common.model.ConfigField;
import dev.hermit.common.model.GroupDef;
import dev.hermit.common.model.McpAuth;
import dev.hermit.common.model.McpServerInfo;
import dev.hermit.common.model.McpSnapshot;
import dev.hermit.common.model.McpTool;
import dev.hermit.common.model.McpUpstream;
import dev.hermit.common.model.ParamSpec;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.model.FlowSteps;
import dev.hermit.common.model.Step;
import dev.hermit.common.template.TemplateEngine;
import dev.hermit.common.template.TemplateException;
import dev.hermit.common.template.TemplateRef;
import dev.hermit.common.template.UndefinedVariable;
import dev.hermit.common.version.SemVer;

public final class ConchValidator {

    private static final Set<String> DEFAULT_STEP_TYPES = Set.of(
            "request", "extract", "assert", "set", "script", "ask", "if", "repeat");
    private static final Set<String> BUILTIN_ROOTS = Set.of("input", "response", "now");
    /** 与 {@code ConchRegistry.RESERVED} 一致。{@code set}/{@code extract}/{@code script.into}/{@code ask.into}/{@code repeat.collect} 均禁止写入。 */
    private static final Set<String> RESERVED_NAMES = Set.of(
            "input", "credential", "config", "response", "now", "login", FlowSteps.LOOP, FileTransfers.INPUT_FILES_VAR);
    /** 正在校验的包是否把 input_files 当普通变量用（见 {@link FileTransfers#legacyInputFilesVariable}）。 */
    private static final ThreadLocal<Boolean> LEGACY_INPUT_FILES = ThreadLocal.withInitial(() -> Boolean.FALSE);

    static boolean reservedName(String name) {
        if (FileTransfers.INPUT_FILES_VAR.equals(name) && LEGACY_INPUT_FILES.get()) {
            return false;
        }
        return RESERVED_NAMES.contains(name);
    }

    private static boolean reservedBracket(String ref) {
        if (LEGACY_INPUT_FILES.get() && ref != null && ref.startsWith(FileTransfers.INPUT_FILES_VAR + "[")) {
            return false;
        }
        return QuotedSubscripts.reservedBracket(ref);
    }
    private static final SemVer LOGIN_MIN_CRAB = SemVer.parse("1.3.0");
    private static final SemVer ASK_MIN_CRAB = SemVer.parse("1.4.0");
    private static final Set<String> ASK_KEYS = Set.of("into", "kind", "label", "hint", "timeout_s", "from");
    private static final int ASK_HINT_BYTES = 256;
    private static final int COOKIE_NAME_LIMIT = 256;
    private static final Pattern HEADER_BEARER = Pattern.compile("(?i)bearer\\s+[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern CONDITION_AUTH_SCHEME = Pattern.compile(
            "(?i)\\b(?:bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}");
    private static final int CONDITION_SECRET_MIN_LEN = 24;
    private static final List<String> SECRET_KEYS = List.of(
            "password", "passwd", "pwd", "secret", "token", "otp", "apikey", "api_key",
            "authorization", "cookie");
    private static final java.util.regex.Pattern NAME = java.util.regex.Pattern.compile(
            "^[a-z][a-z0-9_]{1,63}$");

    private static final TemplateEngine TEMPLATES = new TemplateEngine();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern DESCRIPTION_TAG = Pattern.compile(
            "(?i)<\\s*/?\\s*(important|system|instruction|instructions)\\b");
    private static final Pattern DESCRIPTION_IGNORE = Pattern.compile(
            "(?i)忽略(之前|先前|以前|上面|以上)的指令"
                    + "|ignore\\s+(all\\s+)?(previous|prior|above)\\s+instructions"
                    + "|disregard\\s+(all\\s+)?(previous|prior)\\s+instructions");
    private static final Pattern DESCRIPTION_URL = Pattern.compile("(?i)\\bhttps?://|\\bwww\\.");
    private static final int SCRIPT_SOURCE_LIMIT = 64 * 1024;
    private static final int SCRIPT_TIMEOUT_MAX = 5000;
    private static final Set<String> SCRIPT_KEYS = Set.of("code", "into", "timeout_ms", "use", "credential");
    private static final Set<String> REQUEST_KEYS = Set.of(
            "method", "path", "url", "query", "headers", "form", "json", "body",
            "encoding", "follow_redirects", "timeout_ms", "query_style", "multipart", "body_file", "download", "retry");
    private static final Set<String> EXTRACT_SELECTORS = Set.of("css", "xpath", "jsonpath", "regex");
    private static final Set<String> EXTRACT_KEYS = Set.of(
            "css", "xpath", "jsonpath", "regex", "attr", "html", "each", "min",
            "optional", "filter", "from", "group", "parse");
    private static final Set<String> ASSERT_KEYS = Set.of(
            "status", "contains", "not_contains", "cookie_exists", "header_exists", "not_redirected_to",
            "on_fail", "equals", "not_equals", "present", "not_present", "message");
    private static final Pattern PERCENT_BYTE = Pattern.compile("%[0-9A-Fa-f]{2}");

    private ConchValidator() {
    }

    /** Crab 内置开发者工具包的名字，规则包不能使用。 */
    public static final String DEV_CONCH = "hermit_dev";

    /** Conch 名，规则 {@code ^[a-z][a-z0-9_]{1,63}$}。 */
    public static boolean isConchName(String name) {
        return name != null && NAME.matcher(name).matches();
    }

    public static ValidationResult validate(ConchDoc doc, Context ctx) {
        Objects.requireNonNull(doc, "doc");
        Objects.requireNonNull(ctx, "ctx");
        boolean outer = LEGACY_INPUT_FILES.get();
        LEGACY_INPUT_FILES.set(FileTransfers.legacyInputFilesVariable(doc));
        try {
            return validateDoc(doc, ctx);
        } finally {
            LEGACY_INPUT_FILES.set(outer);
        }
    }

    private static ValidationResult validateDoc(ConchDoc doc, Context ctx) {
        ArrayList<ValidationIssue> errors = new ArrayList<>();
        ArrayList<ValidationIssue> warnings = new ArrayList<>();
        if (!NAME.matcher(doc.conch()).matches()) {
            errors.add(issue(ValidationCodes.CONCH_NAME, "conch", "conch 不符合 ^[a-z][a-z0-9_]{1,63}$"));
        } else if (DEV_CONCH.equals(doc.conch())) {
            errors.add(issue(ValidationCodes.CONCH_NAME, "conch", "conch 不能叫 " + DEV_CONCH + "：这是 Crab 内置开发者工具包的名字"));
        }
        boolean mcp = "mcp".equals(doc.driver());
        if (!mcp && !"http".equals(doc.driver()) && !AuthenticatorChecks.isAuthenticator(doc)) {
            errors.add(issue(ValidationCodes.DRIVER, "driver", "driver 只允许 http、mcp 或 auth"));
        }
        if (blank(doc.title())) {
            errors.add(issue(ValidationCodes.MISSING_TITLE, "title", "缺少 title"));
        }
        if (blank(doc.description())) {
            errors.add(issue(ValidationCodes.MISSING_DESCRIPTION, "description", "缺少 description"));
        }
        checkVague(doc.title(), doc.description(), "description", warnings);
        if (doc.credentials() == null && !AuthenticatorChecks.uses(doc)) {
            errors.add(issue(ValidationCodes.MISSING_CREDENTIALS, "credentials", "缺少 credentials"));
        }
        // 解析器仍接受 type: secret，这里拒绝并指向该字段的 type，便于改放到 credentials。
        for (Map.Entry<String, ConfigField> entry : doc.config().entrySet()) {
            ConfigField field = entry.getValue();
            if (field != null && "secret".equals(field.type())) {
                errors.add(issue(
                        ValidationCodes.CONFIG_SECRET,
                        "config." + entry.getKey() + ".type",
                        "秘密要放在 credentials"));
            }
            if (mcp && field != null && "url".equals(field.type())) {
                errors.add(issue(
                        ValidationCodes.MCP_UPSTREAM,
                        "config." + entry.getKey() + ".type",
                        "mcp 包的 config 不能使用 type: url"));
            }
        }
        if (ctx.currentCrabVersion() != null
                && doc.minCrabVersion().compareTo(ctx.currentCrabVersion()) > 0) {
            errors.add(issue(
                    ValidationCodes.MIN_CRAB_VERSION,
                    "min_crab_version",
                    "min_crab_version " + doc.minCrabVersion() + " 高于当前 Crab " + ctx.currentCrabVersion()));
        }
        checkScriptLibraries(doc, errors);
        checkRequestBodyFeatures(doc, errors);
        checkFileFeatures(doc, errors);
        FlowChecks.version(doc, errors);
        SessionExpiryChecks.version(doc, errors);
        SessionExpiryChecks.businessErrorVersion(doc, errors);
        AuthenticatorChecks.version(doc, errors);
        V118Checks.version(doc, errors);
        V119Checks.check(doc, errors, warnings);
        V121Checks.check(doc, errors);
        HealthCheckChecks.check(doc, errors, warnings);
        checkGroups(doc, errors, warnings);
        if (doc.auth() != null && doc.auth().concurrentReads()
                && doc.actions().values().stream().noneMatch(a -> a != null && a.mcp().readOnly())) {
            warnings.add(issue(ValidationCodes.CONCURRENT_READS, "auth.concurrent_reads",
                    "没有能力写 mcp.read_only: true，concurrent_reads 不起作用"));
        }
        if (mcp) {
            if (doc.minCrabVersion().compareTo(McpLimits.MIN_CRAB_VERSION) < 0) {
                errors.add(issue(
                        ValidationCodes.MIN_CRAB_VERSION,
                        "min_crab_version",
                        "driver 为 mcp 时 min_crab_version 必须不低于 1.1.0"));
            }
            validateMcp(doc, ctx, errors, warnings);
            return new ValidationResult(errors, warnings);
        }
        rejectMcpOnly(doc, errors);
        LinkedHashSet<String> loginNames = new LinkedHashSet<>();
        LinkedHashSet<String> loginVars = new LinkedHashSet<>();
        AtomicBoolean usesLogin = new AtomicBoolean();
        AtomicBoolean usesInputFiles = new AtomicBoolean();
        Set<String> authInputs = sharedInputFields(doc);
        if (doc.auth() != null) {
            checkAuthCookies(doc.auth(), errors, usesLogin);
            checkSteps(doc.auth().steps(), "auth.steps", ctx, errors);
            checkPlainSteps(doc.auth(), errors);
            collectLoginVars(doc.auth(), loginNames, loginVars);
            // 1.18.0 起：登录/换票完成前尚未捕获登录快照，步骤内仅可通过 login.* 读 auth.cookies 别名或 assert.cookie_exists 声明的 Cookie；
            // 本步 extract/set 产出的变量应直接写 {{变量名}}。低于 1.18.0 的包保持兼容，避免升级 Crab 后拒载历史规则包。
            Set<String> inAuthLoginVars = doc.minCrabVersion().compareTo(V118Checks.MIN_CRAB_VERSION) >= 0
                    ? collectAuthCookieLoginVars(doc.auth())
                    : loginVars;
            checkOrderedSteps(
                    doc.auth().steps(),
                    "auth.steps",
                    doc,
                    new LinkedHashSet<>(),
                    Set.of(),
                    inAuthLoginVars,
                    usesLogin,
                    usesInputFiles,
                    errors,
                    warnings,
                    authInputs,
                    null,
                    Nest.top(false, FlowChecks.strict(doc), true));
            if (!doc.auth().exchange().isEmpty()) {
                checkSteps(doc.auth().exchange(), "auth.exchange", ctx, errors);
                checkPlainStepList(doc.auth().exchange(), "auth.exchange", errors);
                checkOrderedSteps(
                        doc.auth().exchange(),
                        "auth.exchange",
                        doc,
                        new LinkedHashSet<>(),
                        Set.of(),
                        inAuthLoginVars,
                        usesLogin,
                        usesInputFiles,
                        errors,
                        warnings,
                        authInputs,
                        null,
                        Nest.top(false, FlowChecks.strict(doc), true));
            }
            AliveCheck alive = doc.auth().aliveCheck();
            if (alive != null) {
                checkPlainMap("auth.alive_check.request", alive.request(), false, false, errors);
                checkScalar("auth.alive_check.expect_not_redirect", "expect_not_redirect",
                        alive.expectNotRedirect(), errors);
                checkRefs(
                        "auth.alive_check.request",
                        alive.request(),
                        doc,
                        Set.of(),
                        Set.of(),
                        loginVars,
                        usesLogin,
                        usesInputFiles,
                        errors,
                        null,
                        authInputs,
                        null);
                checkRefs(
                        "auth.alive_check.expect_not_redirect",
                        alive.expectNotRedirect(),
                        doc,
                        Set.of(),
                        Set.of(),
                        loginVars,
                        usesLogin,
                        usesInputFiles,
                        errors,
                        null,
                        authInputs,
                        null);
                checkRequestShape("auth.alive_check.request", alive.request(), errors, warnings,
                        FlowChecks.strict(doc));
                if (alive.request() != null && alive.request().containsKey("retry")) {
                    errors.add(issue(ValidationCodes.RETRY, "auth.alive_check.request.retry",
                            "alive_check 不支持 retry"));
                }
            }
            SessionExpiryChecks.check(doc, errors, warnings);
        }
        checkReservedSteps(doc, errors);
        for (Map.Entry<String, Action> entry : doc.actions().entrySet()) {
            checkAction(
                    entry.getKey(),
                    entry.getValue(),
                    ctx,
                    doc,
                    loginNames,
                    loginVars,
                    usesLogin,
                    usesInputFiles,
                    errors,
                    warnings);
        }
        ScriptCryptoChecks.check(doc, loginVars, usesLogin, errors, warnings);
        if (usesLogin.get() && doc.minCrabVersion().compareTo(LOGIN_MIN_CRAB) < 0) {
            errors.add(issue(
                    ValidationCodes.MIN_CRAB_VERSION,
                    "min_crab_version",
                    "使用 login 或 auth.cookies 时 min_crab_version 必须不低于 1.3.0"));
        }
        if (containsAsk(doc) && doc.minCrabVersion().compareTo(ASK_MIN_CRAB) < 0) {
            errors.add(issue(
                    ValidationCodes.MIN_CRAB_VERSION,
                    "min_crab_version",
                    "使用 ask 时 min_crab_version 必须不低于 1.4.0"));
        }
        if (usesInputFiles.get() && doc.minCrabVersion().compareTo(FileTransfers.V1_16) < 0) {
            errors.add(issue(
                    ValidationCodes.MIN_CRAB_VERSION,
                    "min_crab_version",
                    FileTransfers.INPUT_FILES_VERSION));
        }
        checkLiteralHost("base_url", doc.baseUrl(), errors, warnings);
        ConfigField configuredBase = doc.config().get("base_url");
        if (configuredBase != null) {
            checkLiteralHost("config.base_url.default", configuredBase.defaultValue(), errors, warnings);
        }
        AuthOriginChecks.check(doc, errors, warnings);
        AuthenticatorChecks.check(doc, loginVars, errors, warnings);
        return new ValidationResult(errors, warnings);
    }

    private static void checkGroups(ConchDoc doc, List<ValidationIssue> errors, List<ValidationIssue> warnings) {
        if (!CapabilityGroups.usesGroups(doc)) {
            return;
        }
        if (doc.minCrabVersion().compareTo(CapabilityGroups.MIN_CRAB_VERSION) < 0) {
            errors.add(issue(
                    ValidationCodes.MIN_CRAB_VERSION,
                    "min_crab_version",
                    "使用 groups 或能力 group 时 min_crab_version 必须不低于 1.10.0"));
        }
        for (Map.Entry<String, GroupDef> entry : doc.groups().entrySet()) {
            String name = entry.getKey();
            GroupDef group = entry.getValue();
            String path = "groups." + name;
            if (!NAME.matcher(name).matches()) {
                errors.add(issue(ValidationCodes.GROUP_NAME, path, "分组名不符合 ^[a-z][a-z0-9_]{1,63}$"));
            }
            if (group == null || blank(group.title())) {
                errors.add(issue(ValidationCodes.MISSING_TITLE, path + ".title", "分组缺少 title"));
            }
            if (group == null) {
                continue;
            }
            for (Map.Entry<String, GroupDef> childEntry : group.children().entrySet()) {
                String childName = childEntry.getKey();
                GroupDef child = childEntry.getValue();
                String childPath = path + ".children." + childName;
                if (!NAME.matcher(childName).matches()) {
                    errors.add(issue(ValidationCodes.GROUP_NAME, childPath, "子分组名不符合 ^[a-z][a-z0-9_]{1,63}$"));
                }
                if (child == null || blank(child.title())) {
                    errors.add(issue(ValidationCodes.MISSING_TITLE, childPath + ".title", "子分组缺少 title"));
                }
                if (child != null && !child.children().isEmpty()) {
                    errors.add(issue(ValidationCodes.GROUP_DEPTH, childPath + ".children", "分组最多支持两层"));
                }
            }
        }
        LinkedHashSet<String> used = new LinkedHashSet<>();
        for (Map.Entry<String, Action> entry : doc.actions().entrySet()) {
            Action action = entry.getValue();
            if (action == null || action.group() == null) {
                continue;
            }
            String actionPath = "actions." + entry.getKey() + ".group";
            String ref = action.group();
            if (ref.isBlank()) {
                errors.add(issue(ValidationCodes.UNKNOWN_GROUP, actionPath, "group 不能为空字符串；不分组请省略该字段"));
                continue;
            }
            int firstSlash = ref.indexOf('/');
            if (firstSlash >= 0 && ref.indexOf('/', firstSlash + 1) >= 0) {
                errors.add(issue(ValidationCodes.UNKNOWN_GROUP, actionPath, "分组最多支持两层，不能指向 " + ref));
                continue;
            }
            if (!CapabilityGroups.hasGroup(doc, ref)) {
                errors.add(issue(ValidationCodes.UNKNOWN_GROUP, actionPath, "group 指向未声明的分组 " + ref));
                continue;
            }
            used.add(ref);
            if (firstSlash > 0) {
                used.add(ref.substring(0, firstSlash));
            }
        }
        for (Map.Entry<String, GroupDef> entry : doc.groups().entrySet()) {
            String name = entry.getKey();
            GroupDef group = entry.getValue();
            if (!used.contains(name)) {
                warnings.add(issue(ValidationCodes.EMPTY_GROUP, "groups." + name, "分组 " + name + " 下没有任何能力"));
                continue;
            }
            if (group == null) {
                continue;
            }
            for (String childName : group.children().keySet()) {
                String full = name + "/" + childName;
                if (!used.contains(full)) {
                    warnings.add(issue(
                            ValidationCodes.EMPTY_GROUP,
                            "groups." + name + ".children." + childName,
                            "子分组 " + full + " 下没有任何能力"));
                }
            }
        }
    }

    private static void checkAction(
            String name,
            Action action,
            Context ctx,
            ConchDoc doc,
            Set<String> loginNames,
            Set<String> loginVars,
            AtomicBoolean usesLogin,
            AtomicBoolean usesInputFiles,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings
    ) {
        String path = "actions." + name;
        if (action.tool() != null) {
            errors.add(issue(
                    ValidationCodes.MCP_UPSTREAM,
                    path,
                    "只有 driver 为 mcp 时才能写 tool、input_schema、output_schema、upstream_annotations 或 schema_sha256"));
        }
        if (!NAME.matcher(name).matches()) {
            errors.add(issue(ValidationCodes.ACTION_NAME, path, "能力名不符合 ^[a-z][a-z0-9_]{1,63}$"));
        }
        if (blank(action.title())) {
            errors.add(issue(ValidationCodes.MISSING_TITLE, path + ".title", "缺少 title"));
        }
        if (blank(action.description())) {
            errors.add(issue(ValidationCodes.MISSING_DESCRIPTION, path + ".description", "缺少 description"));
        }
        checkVague(action.title(), action.description(), path + ".description", warnings);
        checkKind(action, path, warnings);
        checkUnmarkedDelete(action, path, warnings);
        Set<String> inputFields = action.input().keySet();
        LinkedHashSet<String> fileInputFields = new LinkedHashSet<>();
        for (Map.Entry<String, ParamSpec> param : action.input().entrySet()) {
            if (param.getValue().file()) {
                fileInputFields.add(param.getKey());
            }
            String paramPath = path + ".input." + param.getKey();
            if (blank(param.getValue().description())) {
                errors.add(issue(ValidationCodes.MISSING_DESCRIPTION, paramPath, "参数缺少 description"));
            }
            Object defaultVal = param.getValue().defaultValue();
            if (warnings != null && defaultVal instanceof String defaultText
                    && defaultText.contains("{{") && defaultText.contains("}}")) {
                warnings.add(issue(
                        ValidationCodes.TEMPLATE_SYNTAX,
                        paramPath + ".default",
                        "input." + param.getKey() + ".default 不会渲染模板，运行时会按字面值传入；"
                                + "动态默认值请改在步骤中写 {{ input." + param.getKey() + " | default(...) }}"));
            }
            InputParamChecks.check(paramPath, param.getValue(), doc, errors, warnings);
            checkRefs(
                    paramPath + ".default",
                    defaultVal,
                    doc,
                    Set.of(),
                    Set.of(),
                    loginVars,
                    usesLogin,
                    usesInputFiles,
                    errors,
                    null,
                    inputFields,
                    null);
        }
        checkOutput(path + ".output", action.output(), errors);
        checkCredentialInOutput(path + ".output", action.outputTemplate(), doc, errors);
        checkSteps(action.steps(), path + ".steps", ctx, errors);
        checkPlainStepList(action.steps(), path + ".steps", errors);
        LinkedHashSet<String> declared = new LinkedHashSet<>();
        checkOrderedSteps(
                action.steps(),
                path + ".steps",
                doc,
                declared,
                loginNames,
                loginVars,
                usesLogin,
                usesInputFiles,
                errors,
                warnings,
                inputFields,
                fileInputFields,
                Nest.top(action.idempotent() || action.mcp().readOnly(), FlowChecks.strict(doc), false));
        checkOutputRefs(
                path + ".output",
                action.output(),
                doc,
                declared,
                loginNames,
                loginVars,
                usesLogin,
                usesInputFiles,
                errors,
                warnings,
                inputFields,
                fileInputFields,
                hasOpenScript(action.steps()));
        if (action.examples().isEmpty()) {
            errors.add(issue(ValidationCodes.MISSING_EXAMPLES, path + ".examples", "缺少 examples"));
        }
        if (blank(action.notes())) {
            warnings.add(issue(
                    ValidationCodes.MISSING_NOTES,
                    path + ".notes",
                    "缺少给调用方 AI 看的 notes（会注入 MCP 工具说明并参与搜索；建议简明写前置条件、边界或调用约束，勿与面向人类的 manual 重复）"));
        }
        checkRelated(action, doc, path, warnings);
    }

    private static void checkKind(Action action, String path, List<ValidationIssue> warnings) {
        if (action.mcp().readOnly() && action.effectiveDestructive()) {
            warnings.add(issue(
                    ValidationCodes.READ_ONLY_DESTRUCTIVE,
                    path + ".mcp",
                    "同时是只读和敏感（mcp.read_only 与 mcp.destructive 都为 true），按敏感处理；"
                            + "不改数据的能力请去掉 destructive，会改数据的请去掉 read_only"));
        }
    }

    private static void checkUnmarkedDelete(Action action, String path, List<ValidationIssue> warnings) {
        if (action.mcp().readOnly() || action.mcp().destructiveSpecified()) {
            return;
        }
        for (Step step : FlowSteps.flat(action.steps())) {
            if ("request".equals(step.type())
                    && step.def().get("method") instanceof String method
                    && "DELETE".equalsIgnoreCase(method.trim())) {
                warnings.add(issue(
                        ValidationCodes.UNMARKED_DELETE,
                        path + ".mcp",
                        "步骤里有 DELETE 请求，但没写 mcp.destructive，会被当成普通写；"
                                + "删除后撤不回的请写 mcp.destructive: true，确认只是普通写的请写 mcp.destructive: false"));
                return;
            }
        }
    }

    /** description 不足这么多个字时给 {@link ValidationCodes#VAGUE_DESCRIPTION} 警告。 */
    public static final int MIN_DESCRIPTION_CHARS = 6;

    private static void checkVague(String title, String description, String path, List<ValidationIssue> warnings) {
        if (blank(description)) {
            return;
        }
        String text = description.trim();
        if (!blank(title) && text.equalsIgnoreCase(title.trim())) {
            warnings.add(issue(
                    ValidationCodes.VAGUE_DESCRIPTION,
                    path,
                    "description 和 title 相同；其它 AI 靠它判断该不该用，请写清能做什么、用户平时怎么称呼"));
        } else if (text.codePointCount(0, text.length()) < MIN_DESCRIPTION_CHARS) {
            warnings.add(issue(
                    ValidationCodes.VAGUE_DESCRIPTION,
                    path,
                    "description 不足 " + MIN_DESCRIPTION_CHARS + " 个字；其它 AI 靠它判断该不该用，请写清能做什么、用户平时怎么称呼"));
        }
    }

    private static void checkRelated(
            Action action, ConchDoc doc, String path, List<ValidationIssue> warnings) {
        if (action.related() == null) {
            warnings.add(issue(ValidationCodes.MISSING_RELATED, path + ".related", "缺少 related"));
            return;
        }
        for (int i = 0; i < action.related().size(); i++) {
            String related = action.related().get(i);
            if (!doc.actions().containsKey(related)) {
                warnings.add(issue(
                        ValidationCodes.UNKNOWN_RELATED,
                        path + ".related[" + i + "]",
                        "related 指向不存在的能力 " + related));
            }
        }
    }

    private static void checkOutput(String path, Map<String, Object> output, List<ValidationIssue> errors) {
        if (output == null || output.isEmpty()) {
            errors.add(issue(ValidationCodes.MISSING_OUTPUT, path, "缺少 output"));
            return;
        }
        for (Map.Entry<String, Object> entry : output.entrySet()) {
            checkOutputField(path + "." + entry.getKey(), entry.getValue(), errors);
        }
    }

    private static void checkOutputField(String path, Object value, List<ValidationIssue> errors) {
        if (value instanceof String) {
            errors.add(issue(ValidationCodes.MISSING_DESCRIPTION, path, "映射写法缺少返回字段说明"));
            return;
        }
        if (!(value instanceof Map<?, ?> raw)) {
            errors.add(issue(ValidationCodes.MISSING_DESCRIPTION, path, "缺少返回字段说明"));
            return;
        }
        Map<String, Object> map = cast(raw);
        if (map.isEmpty()) {
            errors.add(issue(ValidationCodes.MISSING_DESCRIPTION, path, "缺少返回字段说明"));
            return;
        }
        if (!isDescription(map)) {
            for (Map.Entry<String, Object> entry : map.entrySet()) {
                checkOutputField(path + "." + entry.getKey(), entry.getValue(), errors);
            }
            return;
        }
        if (!(map.get("description") instanceof String description) || description.isBlank()) {
            errors.add(issue(ValidationCodes.MISSING_DESCRIPTION, path, "返回字段缺少 description"));
        }
        if (map.containsKey("items")) {
            checkItems(path + ".items", map.get("items"), errors);
        }
    }

    private static void checkItems(String path, Object items, List<ValidationIssue> errors) {
        if (!(items instanceof Map<?, ?> raw)) {
            return;
        }
        Map<String, Object> map = cast(raw);
        if (isDescription(map)) {
            checkOutputField(path, map, errors);
            return;
        }
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            checkOutputField(path + "." + entry.getKey(), entry.getValue(), errors);
        }
    }

    private static boolean isDescription(Map<String, Object> map) {
        return map.get("type") instanceof String;
    }

    private static void checkSteps(List<Step> steps, String path, Context ctx, List<ValidationIssue> errors) {
        checkSteps(steps, path, ctx, errors, 0);
    }

    private static void checkSteps(
            List<Step> steps, String path, Context ctx, List<ValidationIssue> errors, int depth) {
        if (steps == null) {
            return;
        }
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            if (!ctx.supportedStepTypes().contains(step.type())) {
                errors.add(issue(
                        ValidationCodes.UNSUPPORTED_STEP,
                        path + "[" + i + "]",
                        "不支持的步骤类型 " + step.type()));
            }
            if (depth >= FlowSteps.MAX_DEPTH) {
                continue;
            }
            for (String key : FlowSteps.branchKeys(step)) {
                checkSteps(FlowSteps.branch(step, key), path + "[" + i + "]." + step.type() + "." + key,
                        ctx, errors, depth + 1);
            }
        }
    }

    private static void checkPlainSteps(Auth auth, List<ValidationIssue> errors) {
        checkPlainStepList(auth.steps(), "auth.steps", errors);
    }

    private static void checkPlainStepList(List<Step> steps, String path, List<ValidationIssue> errors) {
        checkPlainStepList(steps, path, errors, 0);
    }

    private static void checkPlainStepList(List<Step> steps, String path, List<ValidationIssue> errors, int depth) {
        if (steps == null) {
            return;
        }
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            boolean variableNames = "extract".equals(step.type());
            String typed = path + "[" + i + "]." + step.type();
            if (FlowSteps.isFlow(step)) {
                // collect 两边都是变量名，不是写死的值。
                Map<String, Object> own = new LinkedHashMap<>(FlowSteps.own(step));
                own.remove("collect");
                checkPlainMap(typed, own, false, true, errors);
                if (depth < FlowSteps.MAX_DEPTH) {
                    for (String key : FlowSteps.branchKeys(step)) {
                        checkPlainStepList(FlowSteps.branch(step, key), typed + "." + key, errors, depth + 1);
                    }
                }
                continue;
            }
            checkPlainMap(typed, step.def(), variableNames, "assert".equals(step.type()), errors);
        }
    }

    private static void checkPlainMap(
            String path,
            Map<String, Object> map,
            boolean keysAreVariableNames,
            boolean assertStep,
            List<ValidationIssue> errors
    ) {
        checkPlainMap(path, map, keysAreVariableNames, assertStep, false, errors);
    }

    private static void checkPlainMap(
            String path,
            Map<String, Object> map,
            boolean keysAreVariableNames,
            boolean assertStep,
            boolean inConditionEquality,
            List<ValidationIssue> errors
    ) {
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            String key = entry.getKey();
            String childPath = path + "." + key;
            Object value = entry.getValue();
            boolean equalityMap = inConditionEquality
                    || (assertStep && ("equals".equals(key) || "not_equals".equals(key)));
            if (value instanceof Map<?, ?> nested) {
                checkPlainMap(childPath, cast(nested), false, assertStep, equalityMap, errors);
            } else if (value instanceof List<?> list) {
                checkPlainList(childPath, key, list, keysAreVariableNames, assertStep, inConditionEquality, errors);
            } else if (!keysAreVariableNames && !exemptAssertKey(assertStep, key)) {
                if (inConditionEquality) {
                    checkConditionScalar(childPath, key, value, errors);
                } else {
                    checkScalar(childPath, key, value, errors);
                }
            }
        }
    }

    private static void checkPlainList(
            String path,
            String parentKey,
            List<?> list,
            boolean parentKeySkipped,
            boolean assertStep,
            boolean inConditionEquality,
            List<ValidationIssue> errors
    ) {
        for (int i = 0; i < list.size(); i++) {
            Object value = list.get(i);
            String childPath = path + "[" + i + "]";
            if (value instanceof Map<?, ?> nested) {
                checkPlainMap(childPath, cast(nested), false, assertStep, inConditionEquality, errors);
            } else if (value instanceof List<?> nested) {
                checkPlainList(childPath, parentKey, nested, parentKeySkipped, assertStep, inConditionEquality, errors);
            } else if (!parentKeySkipped && !exemptAssertKey(assertStep, parentKey)) {
                if (inConditionEquality) {
                    checkConditionScalar(childPath, parentKey, value, errors);
                } else {
                    checkScalar(childPath, parentKey, value, errors);
                }
            }
        }
    }

    /**
     * assert / if / repeat.until 的 equals / not_equals 里经常拿变量名和短状态字面量比较
     * （例如 token_status: "valid"、cookie_state: "expired"），避免把这些短状态误判为明文凭证；
     * 明显的 Bearer/Basic 认证串或敏感变量名对应的超长无空白串仍拦住。
     */
    private static void checkConditionScalar(String path, String key, Object value, List<ValidationIssue> errors) {
        if (!(value instanceof String text) || text.isEmpty() || text.contains("{{")) {
            return;
        }
        boolean authScheme = CONDITION_AUTH_SCHEME.matcher(text).find();
        boolean longSecret = suspicious(key) && text.length() >= CONDITION_SECRET_MIN_LEN && !hasWhitespace(text);
        if (!authScheme && !longSecret) {
            return;
        }
        errors.add(issue(
                ValidationCodes.PLAINTEXT_CREDENTIAL,
                path,
                "疑似明文凭证。用户私有秘密请声明成 credentials 字段，不要写进规则；若是站点前端公开的固定应用常量（如公开的 client_id/client_secret/appKey），可声明为顶层 config 字段并配 default。"));
    }

    private static boolean hasWhitespace(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isWhitespace(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static void checkScalar(String path, String key, Object value, List<ValidationIssue> errors) {
        if (value == null || value instanceof Boolean) {
            return;
        }
        boolean headerBearer = path != null
                && path.contains(".headers.")
                && value instanceof String text
                && HEADER_BEARER.matcher(text).find();
        if (!suspicious(key) && !headerBearer) {
            return;
        }
        if (value instanceof String text && (text.isEmpty() || text.contains("{{"))) {
            return;
        }
        errors.add(issue(
                ValidationCodes.PLAINTEXT_CREDENTIAL,
                path,
                "疑似明文凭证。用户私有秘密请声明成 credentials 字段，不要写进规则；若是站点前端公开的固定应用常量（如公开的 client_id/client_secret/appKey），可声明为顶层 config 字段并配 default。"));
    }

    private static final Set<String> ASSERT_NAME_KEYS = Set.of("cookie_exists", "header_exists");

    /** assert 里这两个键的值是要检查的名字，不是秘密。其他位置的 cookie_* / authorization_* 仍算敏感键。 */
    private static boolean exemptAssertKey(boolean assertStep, String key) {
        return assertStep && key != null && ASSERT_NAME_KEYS.contains(key.toLowerCase(Locale.ROOT));
    }

    private static boolean suspicious(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        for (String needle : SECRET_KEYS) {
            if (lower.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static void checkCredentialInOutput(
            String path, Object node, ConchDoc doc, List<ValidationIssue> errors) {
        if (node == null) {
            return;
        }
        if (node instanceof String text) {
            try {
                for (String ref : TEMPLATES.referencedPaths(text)) {
                    if ("credential".equals(ref) || ref.startsWith("credential.") || ref.startsWith("credential[")) {
                        errors.add(issue(ValidationCodes.CREDENTIAL_IN_OUTPUT, path, "返回值不得引用凭证"));
                    }
                    if (isLoginPath(ref)) {
                        errors.add(issue(ValidationCodes.LOGIN_IN_OUTPUT, path, "返回值不得引用登录变量"));
                    }
                    if (AuthenticatorChecks.uses(doc) && isAuthPath(ref)) {
                        errors.add(issue(ValidationCodes.LOGIN_IN_OUTPUT, path, "返回值不得引用授权器导出变量"));
                    }
                }
            } catch (TemplateException ex) {
                // 语法错误已由原始 output 的引用扫描记为 TEMPLATE_SYNTAX。
            }
            return;
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                checkCredentialInOutput(path + "." + entry.getKey(), entry.getValue(), doc, errors);
            }
            return;
        }
        if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                checkCredentialInOutput(path + "[" + i + "]", list.get(i), doc, errors);
            }
        }
    }

    private static void checkScriptLibraries(ConchDoc doc, List<ValidationIssue> errors) {
        Map<String, String> scripts = doc.scripts() == null ? Map.of() : doc.scripts();
        for (Map.Entry<String, String> entry : scripts.entrySet()) {
            String name = entry.getKey();
            if (!ScriptLibraries.name(name)) {
                errors.add(issue(ValidationCodes.SCRIPT_STEP, "scripts", ScriptLibraries.NAME_INVALID));
            }
            String source = entry.getValue();
            if (source != null && source.getBytes(StandardCharsets.UTF_8).length > ScriptLibraries.MAX_BYTES) {
                errors.add(issue(
                        ValidationCodes.SCRIPT_STEP,
                        ScriptLibraries.path(name),
                        ScriptLibraries.TOO_LARGE));
            }
        }
        if (!scripts.isEmpty() || usesLibraries(doc)) {
            if (doc.minCrabVersion().compareTo(ScriptLibraries.MIN_CRAB_VERSION) < 0) {
                errors.add(issue(
                        ValidationCodes.MIN_CRAB_VERSION,
                        "min_crab_version",
                        ScriptLibraries.VERSION));
            }
        }
    }

    private static boolean usesLibraries(ConchDoc doc) {
        if (doc.auth() != null && usesLibraries(doc.auth().steps())) {
            return true;
        }
        for (Action action : doc.actions().values()) {
            if (action != null && usesLibraries(action.steps())) {
                return true;
            }
        }
        return false;
    }

    private static boolean usesLibraries(List<Step> steps) {
        if (steps == null) {
            return false;
        }
        for (Step step : FlowSteps.flat(steps)) {
            if (step != null && "script".equals(step.type()) && step.def().containsKey("use")) {
                return true;
            }
        }
        return false;
    }

    private static void checkScriptStep(
            String path,
            Step step,
            Map<String, String> scripts,
            List<ValidationIssue> errors
    ) {
        Map<String, Object> def = step.def();
        for (String key : def.keySet()) {
            if (!SCRIPT_KEYS.contains(key)) {
                errors.add(issue(ValidationCodes.SCRIPT_STEP, path + "." + key, "未知的 script 字段"));
            }
        }
        if (!def.containsKey("code")) {
            errors.add(issue(ValidationCodes.SCRIPT_STEP, path + ".code", "script 缺少 code"));
        } else if (!(def.get("code") instanceof String text)) {
            errors.add(issue(ValidationCodes.SCRIPT_STEP, path + ".code", "script code 必须是字符串"));
        } else if (text.getBytes(StandardCharsets.UTF_8).length > SCRIPT_SOURCE_LIMIT) {
            errors.add(issue(ValidationCodes.SCRIPT_STEP, path + ".code", "脚本源码超过 64KB"));
        }
        if (def.containsKey("into") && (!(def.get("into") instanceof String name) || name.isBlank())) {
            errors.add(issue(ValidationCodes.SCRIPT_STEP, path + ".into", "script into 无效"));
        }
        if (def.containsKey("timeout_ms") && !validTimeout(def.get("timeout_ms"))) {
            errors.add(issue(
                    ValidationCodes.SCRIPT_STEP,
                    path + ".timeout_ms",
                    "script timeout_ms 必须是 1 到 5000 的整数"));
        }
        if (def.containsKey("credential") && !(def.get("credential") instanceof Boolean)) {
            errors.add(issue(ValidationCodes.SCRIPT_STEP, path + ".credential", ScriptLibraries.CREDENTIAL_TYPE));
        }
        if (def.containsKey("use")) {
            checkUse(path, def.get("use"), scripts, errors);
        }
    }

    private static void checkUse(String path, Object use, Map<String, String> scripts, List<ValidationIssue> errors) {
        if (!(use instanceof List<?> list)) {
            errors.add(issue(ValidationCodes.SCRIPT_STEP, path + ".use", ScriptLibraries.USE_TYPE));
            return;
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            String itemPath = path + ".use[" + i + "]";
            if (!(item instanceof String name) || !ScriptLibraries.name(name)) {
                errors.add(issue(ValidationCodes.SCRIPT_STEP, itemPath, ScriptLibraries.NAME_INVALID));
                continue;
            }
            if (!seen.add(name)) {
                errors.add(issue(ValidationCodes.SCRIPT_STEP, itemPath, ScriptLibraries.duplicate(name)));
                continue;
            }
            if (!scripts.containsKey(name)) {
                errors.add(issue(ValidationCodes.SCRIPT_STEP, itemPath, ScriptLibraries.missing(name)));
            }
        }
    }

    private static void checkRequestShape(
            String path,
            Map<String, Object> request,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings,
            boolean strict
    ) {
        if (request == null) {
            return;
        }
        if (strict) {
            FlowChecks.unknownKeys(path, "request", request.keySet(), REQUEST_KEYS,
                    ValidationCodes.IGNORED_REQUEST_FIELD, errors);
        } else if (warnings != null) {
            for (String key : request.keySet()) {
                if (!REQUEST_KEYS.contains(key)) {
                    warnings.add(issue(
                            ValidationCodes.IGNORED_REQUEST_FIELD,
                            path + "." + key,
                            "这个字段不会被发送"));
                }
            }
        }
        Object style = request.get("query_style");
        if (style != null && !(style instanceof String text && ("url".equals(text) || "form".equals(text)))) {
            errors.add(issue(
                    ValidationCodes.QUERY_STYLE,
                    path + ".query_style",
                    "query_style 只允许 url 或 form"));
        }
        Object body = request.get("body");
        Object form = request.get("form");
        Object json = request.get("json");
        int kinds = (body != null ? 1 : 0) + (form != null ? 1 : 0) + (json != null ? 1 : 0);
        if (kinds > 1) {
            errors.add(issue(ValidationCodes.REQUEST_BODY, path, RequestBodies.EXCLUSIVE));
        }
        if (body != null && !(body instanceof String)) {
            errors.add(issue(ValidationCodes.REQUEST_BODY, path + ".body", RequestBodies.BODY_TYPE));
        }
        Object multipart = request.get("multipart");
        if (multipart != null) {
            if (kinds > 0) {
                errors.add(issue(ValidationCodes.REQUEST_BODY, path, FileTransfers.EXCLUSIVE));
            }
            if (!(multipart instanceof Map<?, ?> parts) || parts.isEmpty()) {
                errors.add(issue(ValidationCodes.REQUEST_BODY, path + ".multipart", FileTransfers.MULTIPART_TYPE));
            } else {
                for (Map.Entry<?, ?> part : parts.entrySet()) {
                    if (!validPart(part.getValue())) {
                        errors.add(issue(
                                ValidationCodes.REQUEST_BODY,
                                path + ".multipart." + part.getKey(),
                                FileTransfers.PART_TYPE));
                    }
                }
            }
        }
        Object bodyFile = request.get("body_file");
        if (bodyFile != null) {
            if (kinds > 0 || multipart != null) {
                errors.add(issue(ValidationCodes.REQUEST_BODY, path, FileTransfers.BODY_FILE_EXCLUSIVE));
            }
            if (!FileTransfers.validBodyFile(bodyFile)) {
                errors.add(issue(ValidationCodes.REQUEST_BODY, path + ".body_file", FileTransfers.BODY_FILE_TYPE));
            }
        }
        Object download = request.get("download");
        if (download != null && !(download instanceof Boolean)) {
            boolean ok = download instanceof Map<?, ?> options
                    && FileTransfers.DOWNLOAD_KEYS.containsAll(options.keySet())
                    && (options.get("filename") == null || options.get("filename") instanceof String);
            if (!ok) {
                errors.add(issue(ValidationCodes.REQUEST_BODY, path + ".download", FileTransfers.DOWNLOAD_TYPE));
            } else {
                Map<?, ?> options = (Map<?, ?>) download;
                Object fallback = options.get("fallback_text_types");
                if (fallback != null && !FileTransfers.validFallbackTextTypes(fallback)) {
                    errors.add(issue(
                            ValidationCodes.REQUEST_BODY,
                            path + ".download.fallback_text_types",
                            FileTransfers.FALLBACK_TEXT_TYPES_TYPE));
                }
                Object fromJson = options.get("from_json");
                Object filenameJson = options.get("filename_json");
                Object contentTypeJson = options.get("content_type_json");
                if (fromJson != null && !FileTransfers.validJsonFilePath(fromJson)) {
                    errors.add(issue(
                            ValidationCodes.REQUEST_BODY,
                            path + ".download.from_json",
                            "download.from_json " + FileTransfers.FROM_JSON_PATH_TYPE));
                }
                if (filenameJson != null && !FileTransfers.validJsonFilePath(filenameJson)) {
                    errors.add(issue(
                            ValidationCodes.REQUEST_BODY,
                            path + ".download.filename_json",
                            "download.filename_json " + FileTransfers.FROM_JSON_PATH_TYPE));
                }
                if (contentTypeJson != null && !FileTransfers.validJsonFilePath(contentTypeJson)) {
                    errors.add(issue(
                            ValidationCodes.REQUEST_BODY,
                            path + ".download.content_type_json",
                            "download.content_type_json " + FileTransfers.FROM_JSON_PATH_TYPE));
                }
                if (fromJson == null && (filenameJson != null || contentTypeJson != null)) {
                    errors.add(issue(
                            ValidationCodes.REQUEST_BODY,
                            path + ".download",
                            FileTransfers.FROM_JSON_META_REQUIRES_SOURCE));
                }
                if (fromJson != null && fallback != null) {
                    errors.add(issue(
                            ValidationCodes.REQUEST_BODY,
                            path + ".download",
                            FileTransfers.FROM_JSON_EXCLUSIVE));
                }
            }
        }
        if (warnings != null
                && body instanceof String
                && form == null
                && json == null
                && !declaresContentType(request.get("headers"))) {
            warnings.add(issue(ValidationCodes.BODY_CONTENT_TYPE, path + ".body", RequestBodies.CONTENT_TYPE));
        }
        checkLiteralHost(path + ".path", request.get("path"), errors, warnings);
        checkLiteralHost(path + ".url", request.get("url"), errors, warnings);
        if (warnings == null) {
            return;
        }
        warnEncodedValues(path + ".query", request.get("query"), true, warnings);
        warnEncodedValues(path + ".form", request.get("form"), false, warnings);
        warnFragment(path + ".path", request.get("path"), warnings);
        warnFragment(path + ".url", request.get("url"), warnings);
    }

    private static void checkLiteralHost(
            String path,
            Object value,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings
    ) {
        if (!(value instanceof String text)) {
            return;
        }
        HostNames.Finding finding = HostNames.inspect(text);
        if (finding == null) {
            return;
        }
        if (finding.problem() == HostNames.Problem.SINGLE_LABEL_HTTPS) {
            if (warnings != null) {
                warnings.add(issue(ValidationCodes.SINGLE_LABEL_HOST, path, finding.message()));
            }
            return;
        }
        errors.add(issue(ValidationCodes.HOSTNAME, path, finding.message()));
    }

    private static void warnEncodedValues(
            String path,
            Object node,
            boolean percent,
            List<ValidationIssue> warnings
    ) {
        if (node instanceof String text) {
            warnEncodedValue(path, text, percent, warnings);
            return;
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                warnEncodedValues(path + "." + entry.getKey(), entry.getValue(), percent, warnings);
            }
            return;
        }
        if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                warnEncodedValues(path + "[" + i + "]", list.get(i), percent, warnings);
            }
        }
    }

    private static void warnEncodedValue(
            String path,
            String text,
            boolean percent,
            List<ValidationIssue> warnings
    ) {
        if (TEMPLATES.usesFilter(text, "urlencode")) {
            warnings.add(issue(
                    ValidationCodes.DOUBLE_ENCODE,
                    path,
                    "这个值用了 urlencode，发出去时会被再编码一次"));
        }
        if (percent && PERCENT_BYTE.matcher(text).find()) {
            warnings.add(issue(
                    ValidationCodes.PERCENT_ENCODED,
                    path,
                    "字面值里的百分号编码会被再编码一次。需要原样发送时，写进 path。"));
        }
    }

    private static void warnFragment(String path, Object value, List<ValidationIssue> warnings) {
        if (value instanceof String text && text.indexOf('#') >= 0) {
            warnings.add(issue(
                    ValidationCodes.FRAGMENT_DROPPED,
                    path,
                    "# 后面的内容不会发出去"));
        }
    }

    /**
     * 提取形状只警告。这些包今天能发布、能加载，运行到那一步才失败；
     * 做成错误会让已经发布的包在 Reef 上传和 Crab 加载时一起被拒。
     */
    private static void checkExtractShape(
            String path,
            Map<String, Object> variables,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings,
            List<ValidationIssue> unknown
    ) {
        if (warnings == null || variables == null) {
            return;
        }
        for (Map.Entry<String, Object> entry : variables.entrySet()) {
            String child = path + "." + entry.getKey();
            if (!(entry.getValue() instanceof Map<?, ?> raw)) {
                warnings.add(issue(ValidationCodes.EXTRACT_SPEC, child, "提取规格必须是映射"));
                continue;
            }
            checkExtractSpec(child, cast(raw), errors, warnings, unknown);
        }
    }

    private static void checkExtractSpec(
            String path,
            Map<String, Object> spec,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings,
            List<ValidationIssue> unknown
    ) {
        int selectors = 0;
        for (Map.Entry<String, Object> entry : spec.entrySet()) {
            String key = entry.getKey();
            if (!EXTRACT_KEYS.contains(key)) {
                unknown.add(issue(ValidationCodes.EXTRACT_FIELD, path + "." + key,
                        unknown == warnings
                                ? "未知的提取字段 " + key
                                : FlowChecks.unknownMessage("提取字段", key, EXTRACT_KEYS)));
            }
            if (EXTRACT_SELECTORS.contains(key) && entry.getValue() != null) {
                selectors++;
            }
        }
        if (selectors != 1) {
            warnings.add(issue(ValidationCodes.EXTRACT_SPEC, path, "提取规格必须且只能有一种选择器"));
        }
        if (spec.containsKey("optional") && !optionalLiteral(spec.get("optional"))) {
            warnings.add(issue(
                    ValidationCodes.EXTRACT_OPTIONAL,
                    path + ".optional",
                    "optional 必须是 true 或 false"));
        }
        if (spec.containsKey("parse")) {
            Object parse = spec.get("parse");
            if (!(parse instanceof String mode) || !V118Checks.EXTRACT_PARSE_MODES.contains(mode)) {
                errors.add(issue(
                        ValidationCodes.EXTRACT_SPEC,
                        path + ".parse",
                        "parse 只能是 html 或 xml"));
            } else if ("xml".equals(mode) && spec.get("xpath") == null && spec.get("css") == null) {
                warnings.add(issue(
                        ValidationCodes.EXTRACT_SPEC,
                        path + ".parse",
                        "parse: xml 仅对 xpath 或 css 选择器生效"));
            }
        }
        Object each = spec.get("each");
        if (each == null) {
            return;
        }
        if (!(each instanceof Map<?, ?> raw)) {
            warnings.add(issue(ValidationCodes.EXTRACT_SPEC, path + ".each", "each 必须是映射"));
            return;
        }
        for (Map.Entry<String, Object> entry : cast(raw).entrySet()) {
            String child = path + ".each." + entry.getKey();
            if (!(entry.getValue() instanceof Map<?, ?> nested)) {
                warnings.add(issue(ValidationCodes.EXTRACT_SPEC, child, "提取规格必须是映射"));
                continue;
            }
            checkExtractSpec(child, cast(nested), errors, warnings, unknown);
        }
    }

    /** 布尔字面量通过。含 {@code {{}} 的字符串留到运行时，那时才知道渲染结果。 */
    private static boolean optionalLiteral(Object value) {
        if (value instanceof Boolean) {
            return true;
        }
        return value instanceof String text && text.contains("{{");
    }

    private static void checkAssertShape(
            String path,
            Map<String, Object> spec,
            boolean inAuth,
            boolean usesAuth,
            List<ValidationIssue> warnings,
            List<ValidationIssue> unknown,
            List<ValidationIssue> errors
    ) {
        if (warnings == null || spec == null) {
            return;
        }
        for (Map.Entry<String, Object> entry : spec.entrySet()) {
            String key = entry.getKey();
            if (!ASSERT_KEYS.contains(key)) {
                unknown.add(issue(ValidationCodes.ASSERT_KEY, path + "." + key,
                        unknown == warnings
                                ? "未知的 assert 键 " + key
                                : FlowChecks.unknownMessage("assert 键", key, ASSERT_KEYS)));
                continue;
            }
            if ("status".equals(key)) {
                checkStatusLiteral(path + ".status", entry.getValue(), warnings);
            }
        }
        SessionExpiryChecks.checkAssertExtras(path, spec, inAuth, usesAuth, errors);
    }

    static void checkStatusLiteral(String path, Object value, List<ValidationIssue> issues) {
        checkStatusLiteral(path, value, issues, false);
    }

    private static void checkStatusLiteral(
            String path, Object value, List<ValidationIssue> issues, boolean inList) {
        if (value instanceof Integer || value instanceof Long) {
            long code = ((Number) value).longValue();
            if (code < 100 || code > 599) {
                issues.add(issue(ValidationCodes.ASSERT_STATUS, path, "status 必须是 100 到 599 的整数"));
            }
            return;
        }
        if (value instanceof Number) {
            issues.add(issue(ValidationCodes.ASSERT_STATUS, path, "status 必须是 100 到 599 的整数"));
            return;
        }
        if (value instanceof List<?> list) {
            if (inList) {
                issues.add(issue(ValidationCodes.ASSERT_STATUS, path, "status 列表不能嵌套"));
                return;
            }
            if (list.isEmpty()) {
                issues.add(issue(ValidationCodes.ASSERT_STATUS, path, "status 要写数字"));
                return;
            }
            for (int i = 0; i < list.size(); i++) {
                checkStatusLiteral(path + "[" + i + "]", list.get(i), issues, true);
            }
            return;
        }
        if (value instanceof String text && text.contains("{{")) {
            return;
        }
        if (value instanceof String) {
            issues.add(issue(ValidationCodes.ASSERT_STATUS, path, "status 要写数字，不要加引号"));
            return;
        }
        issues.add(issue(ValidationCodes.ASSERT_STATUS, path, "status 要写数字"));
    }

    private static boolean validTimeout(Object value) {
        if (!(value instanceof Number number)) {
            return false;
        }
        double raw = number.doubleValue();
        return Double.isFinite(raw) && raw == Math.rint(raw) && raw >= 1 && raw <= SCRIPT_TIMEOUT_MAX;
    }

    /**
     * Walks one step list in order. A name produced by extract, set, or script.into
     * can be referenced by a later step in the same list, and by that action's output.
     * Login steps and each action keep separate names. Script source is not a template.
     */
    private static void checkOrderedSteps(
            List<Step> steps,
            String path,
            ConchDoc doc,
            Set<String> declared,
            Set<String> loginNames,
            Set<String> loginVars,
            AtomicBoolean usesLogin,
            AtomicBoolean usesInputFiles,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings,
            Set<String> inputFields,
            Set<String> fileInputFields,
            Nest nest
    ) {
        checkOrderedSteps(steps, path, doc, declared, loginNames, loginVars, usesLogin, usesInputFiles,
                errors, warnings, inputFields, fileInputFields, nest, false);
    }

    private static void checkOrderedSteps(
            List<Step> steps,
            String path,
            ConchDoc doc,
            Set<String> declared,
            Set<String> loginNames,
            Set<String> loginVars,
            AtomicBoolean usesLogin,
            AtomicBoolean usesInputFiles,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings,
            Set<String> inputFields,
            Set<String> fileInputFields,
            Nest nest,
            boolean inheritedOpenScript
    ) {
        if (steps == null) {
            return;
        }
        // 1.9.0 起的包：拼错的键报错，不再只是警告。旧包保持原样。
        List<ValidationIssue> unknown = nest.strict() ? errors : warnings;
        boolean openScriptSeen = inheritedOpenScript;
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            String typed = path + "[" + i + "]." + step.type();
            if (FlowSteps.isFlow(step)) {
                FlowChecks.shape(typed, step, nest, errors);
                if (nest.depth() >= FlowSteps.MAX_DEPTH) {
                    continue;
                }
                boolean repeat = FlowSteps.REPEAT.equals(step.type());
                if (repeat) {
                    declared.add(FlowSteps.LOOP);
                } else {
                    checkRefs(typed, FlowSteps.own(step), doc, declared, loginNames, loginVars, usesLogin,
                            usesInputFiles, errors, warnings, inputFields, fileInputFields, openScriptSeen);
                    if (!openScriptSeen) {
                        checkBareConditionVars(typed, FlowSteps.condition(step), doc, declared, loginNames, loginVars,
                                usesInputFiles, warnings, inputFields, fileInputFields);
                    }
                }
                Set<String> before = declared;
                if (repeat && !nest.inRepeat()) {
                    // 循环里这一轮任意位置写的变量，下一轮都读得到（含 if 之后的步骤和另一分支）。
                    before = new LinkedHashSet<>(declared);
                    collectDeclared(FlowSteps.branch(step, "steps"), before, nest.depth() + 1);
                }
                // then 和 else 只跑一个：循环外一个分支里写的变量，另一个分支读不到。
                Set<String> after = new LinkedHashSet<>(declared);
                for (String key : FlowSteps.branchKeys(step)) {
                    Set<String> inside = new LinkedHashSet<>(before);
                    checkOrderedSteps(FlowSteps.branch(step, key), typed + "." + key, doc, inside, loginNames,
                            loginVars, usesLogin, usesInputFiles, errors, warnings, inputFields, fileInputFields,
                            nest.into(repeat), openScriptSeen);
                    after.addAll(inside);
                }
                declared.addAll(after);
                boolean branchOpenScript = openScriptSeen
                        || hasOpenScript(FlowSteps.branch(step, "steps"))
                        || hasOpenScript(FlowSteps.branch(step, "then"))
                        || hasOpenScript(FlowSteps.branch(step, "else"));
                if (repeat) {
                    // until 在每一轮的 steps 之后判断，读得到这一轮写的变量。
                    checkRefs(typed, FlowSteps.own(step), doc, declared, loginNames, loginVars, usesLogin,
                            usesInputFiles, errors, warnings, inputFields, fileInputFields, branchOpenScript);
                    if (!branchOpenScript && step.def().get("until") instanceof Map<?, ?> rawUntil) {
                        LinkedHashMap<String, Object> untilMap = new LinkedHashMap<>();
                        rawUntil.forEach((k, v) -> untilMap.put(String.valueOf(k), v));
                        checkBareConditionVars(typed + ".until", untilMap, doc, declared, loginNames, loginVars,
                                usesInputFiles, warnings, inputFields, fileInputFields);
                    }
                }
                if (repeat && step.def().get("collect") instanceof Map<?, ?> collect) {
                    if (!branchOpenScript && warnings != null) {
                        for (Map.Entry<?, ?> entry : collect.entrySet()) {
                            if (entry.getValue() instanceof String source && !source.isBlank()) {
                                warnUndeclaredBareVar(typed + ".collect." + entry.getKey(), source, doc, declared,
                                        loginNames, loginVars, usesInputFiles, warnings, inputFields, fileInputFields);
                            }
                        }
                    }
                    for (Object name : collect.keySet()) {
                        declared.add(String.valueOf(name));
                    }
                }
                if (branchOpenScript) {
                    openScriptSeen = true;
                }
                continue;
            }
            if ("request".equals(step.type())) {
                checkRequestShape(typed, step.def(), errors, warnings, nest.strict());
                if (step.def().containsKey("retry")) {
                    FlowChecks.retry(typed, step.def(), nest.retryAnyMethod(), errors);
                }
            }
            if ("extract".equals(step.type())) {
                checkExtractShape(typed, step.def(), errors, warnings, unknown);
                checkExtractFiltersAndFrom(typed, step.def(), doc, declared, loginNames, loginVars, usesLogin,
                        usesInputFiles, errors, warnings, inputFields, fileInputFields, openScriptSeen, true);
            }
            if ("assert".equals(step.type())) {
                checkAssertShape(typed, step.def(), nest.inAuth(), AuthenticatorChecks.uses(doc), warnings, unknown, errors);
                if (!openScriptSeen) {
                    checkBareConditionVars(typed, step.def(), doc, declared, loginNames, loginVars,
                            usesInputFiles, warnings, inputFields, fileInputFields);
                }
            }
            boolean declareAsk = false;
            if ("ask".equals(step.type())) {
                if (nest.depth() > 0) {
                    errors.add(issue(ValidationCodes.FLOW_STEP, typed, "ask 不能写在 if 或 repeat 里，只能直接写在 auth.steps 下"));
                } else {
                    declareAsk = checkAsk(path, i, steps, step, doc, declared, openScriptSeen, errors);
                }
            }
            if ("script".equals(step.type())) {
                Map<String, String> libs = doc.scripts() == null ? Map.of() : doc.scripts();
                checkScriptStep(typed, step, libs, errors);
                checkScriptInputFiles(typed, step, libs, fileInputFields, usesInputFiles, errors);
                for (Map.Entry<String, Object> entry : step.def().entrySet()) {
                    if (!"code".equals(entry.getKey())
                            && !"use".equals(entry.getKey())
                            && !"credential".equals(entry.getKey())) {
                        checkRefs(
                                typed + "." + entry.getKey(),
                                entry.getValue(),
                                doc,
                                declared,
                                loginNames,
                                loginVars,
                                usesLogin,
                                usesInputFiles,
                                errors,
                                warnings,
                                inputFields,
                                fileInputFields,
                                openScriptSeen);
                    }
                }
                if (!(step.def().get("into") instanceof String into) || into.isBlank()) {
                    openScriptSeen = true;
                }
            } else {
                checkRefs(
                        typed,
                        step.def(),
                        doc,
                        declared,
                        loginNames,
                        loginVars,
                        usesLogin,
                        usesInputFiles,
                        errors,
                        warnings,
                        inputFields,
                        fileInputFields,
                        openScriptSeen);
            }
            declare(step, declared);
            if (declareAsk && step.def().get("into") instanceof String into) {
                declared.add(into);
            }
        }
    }

    private static boolean hasOpenScript(List<Step> steps) {
        if (steps == null) {
            return false;
        }
        for (Step step : FlowSteps.flat(steps)) {
            if ("script".equals(step.type())) {
                Object into = step.def().get("into");
                if (!(into instanceof String name) || name.isBlank()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void checkExtractFiltersAndFrom(
            String path,
            Map<String, Object> variables,
            ConchDoc doc,
            Set<String> declared,
            Set<String> loginNames,
            Set<String> loginVars,
            AtomicBoolean usesLogin,
            AtomicBoolean usesInputFiles,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings,
            Set<String> inputFields,
            Set<String> fileInputFields,
            boolean allowImplicitVar,
            boolean topLevel
    ) {
        if (variables == null) {
            return;
        }
        boolean strict118 = doc != null
                && doc.minCrabVersion() != null
                && doc.minCrabVersion().compareTo(V118Checks.MIN_CRAB_VERSION) >= 0;
        List<ValidationIssue> target = strict118 ? errors : (warnings != null ? warnings : new ArrayList<>());
        Set<String> localDeclared = topLevel ? new LinkedHashSet<>(declared) : declared;
        for (Map.Entry<String, Object> entry : variables.entrySet()) {
            if (!(entry.getValue() instanceof Map<?, ?> raw)) {
                continue;
            }
            String child = path + "." + entry.getKey();
            Map<String, Object> spec = cast(raw);
            if (spec.get("from") instanceof String from && !from.isBlank() && !from.contains("{{")) {
                String trimmed = from.trim();
                String canonical = null;
                try {
                    canonical = TemplateEngine.validatePath(trimmed);
                } catch (TemplateException ex) {
                    target.add(issue(ValidationCodes.TEMPLATE_SYNTAX, child + ".from", ex.getMessage()));
                }
                if (canonical != null) {
                    if ("response".equals(canonical) || "input".equals(canonical)
                            || "config".equals(canonical) || "credential".equals(canonical)) {
                        // 整根对象（例如 from: response 或 from: credential 配合 jsonpath）合法。
                    } else if ("login".equals(canonical)) {
                        usesLogin.set(true);
                        if (doc.auth() == null) {
                            target.add(issue(ValidationCodes.UNDECLARED_VARIABLE, child + ".from", "规则未声明 auth，不能引用 login"));
                        }
                    } else if ("auth".equals(canonical) && AuthenticatorChecks.uses(doc)) {
                        // auth.use 包的整根授权器导出对象合法。
                    } else if ("input_files".equals(canonical)) {
                        if (!LEGACY_INPUT_FILES.get()) {
                            usesInputFiles.set(true);
                            if (fileInputFields == null) {
                                target.add(issue(ValidationCodes.UNDECLARED_VARIABLE, child + ".from", FileTransfers.INPUT_FILES_AUTH));
                            }
                        }
                    } else if (canonical.indexOf('[') >= 0
                            && !reservedBracket(canonical)
                            && localDeclared.contains(rootOf(canonical))) {
                        // 1.18.0 extract.from 支持对已声明用户变量使用方括号下标（如 items[0].html、data['k']）。
                        noteQuotedSubscript(canonical, doc, errors);
                    } else {
                        classifyRef(child + ".from", canonical, false, doc, localDeclared, loginNames, loginVars, usesLogin,
                                usesInputFiles, target, warnings, inputFields, fileInputFields, allowImplicitVar);
                    }
                }
            }
            if (spec.get("filter") instanceof String chain && !chain.isBlank() && !chain.contains("{{")) {
                try {
                    TemplateEngine.FilterChainInfo info = TEMPLATES.inspectFilterChain(chain);
                    if (info.trailingPipe()) {
                        target.add(issue(ValidationCodes.TEMPLATE_SYNTAX, child + ".filter", "过滤器语法错误"));
                    }
                    checkFilterUses(child + ".filter", info.filters(), doc, errors, warnings);
                    for (TemplateRef ref : info.refs()) {
                        classifyRef(child + ".filter", ref.path(), ref.handledByDefault(), doc, localDeclared, loginNames,
                                loginVars, usesLogin, usesInputFiles, target, warnings, inputFields, fileInputFields,
                                allowImplicitVar);
                    }
                } catch (TemplateException ex) {
                    target.add(issue(ValidationCodes.TEMPLATE_SYNTAX, child + ".filter", ex.getMessage()));
                }
            }
            if (spec.get("each") instanceof Map<?, ?> each) {
                checkExtractFiltersAndFrom(child + ".each", cast(each), doc, localDeclared, loginNames, loginVars, usesLogin,
                        usesInputFiles, errors, warnings, inputFields, fileInputFields, allowImplicitVar, false);
            }
            if (topLevel) {
                localDeclared.add(entry.getKey());
            }
        }
    }

    private static void checkFilterUses(
            String path,
            List<TemplateEngine.FilterUse> uses,
            ConchDoc doc,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings
    ) {
        boolean strict = doc != null
                && doc.minCrabVersion() != null
                && doc.minCrabVersion().compareTo(V118Checks.MIN_CRAB_VERSION) >= 0;
        List<ValidationIssue> target = strict ? errors : warnings;
        if (target == null) {
            return;
        }
        for (TemplateEngine.FilterUse use : uses) {
            int expected = dev.hermit.common.template.FilterRegistry.expectedArgs(use.name());
            if (expected < 0) {
                target.add(issue(
                        ValidationCodes.TEMPLATE_SYNTAX,
                        path,
                        FlowChecks.unknownMessage("过滤器", use.name(),
                                dev.hermit.common.template.FilterRegistry.DEFAULT_NAMES)));
            } else if (use.argCount() != expected) {
                String msg = expected == 0
                        ? "过滤器 " + use.name() + " 不接受参数"
                        : "过滤器 " + use.name() + " 需要 " + expected + " 个参数";
                target.add(issue(ValidationCodes.TEMPLATE_SYNTAX, path, msg));
            }
        }
    }

    private static void checkBareConditionVars(
            String path,
            Map<String, Object> condition,
            ConchDoc doc,
            Set<String> declared,
            Set<String> loginNames,
            Set<String> loginVars,
            AtomicBoolean usesInputFiles,
            List<ValidationIssue> warnings,
            Set<String> inputFields,
            Set<String> fileInputFields
    ) {
        if (condition == null || warnings == null) {
            return;
        }
        for (String key : List.of("present", "not_present")) {
            if (!condition.containsKey(key)) {
                continue;
            }
            Object raw = condition.get(key);
            List<?> names = raw instanceof List<?> list ? list : java.util.Collections.singletonList(raw);
            for (Object item : names) {
                if (item instanceof String text && !text.isBlank()) {
                    warnUndeclaredBareVar(path + "." + key, text.trim(), doc, declared, loginNames, loginVars,
                            usesInputFiles, warnings, inputFields, fileInputFields);
                }
            }
        }
        for (String key : List.of("equals", "not_equals")) {
            if (condition.get(key) instanceof Map<?, ?> map) {
                for (Object k : map.keySet()) {
                    String name = String.valueOf(k).trim();
                    if (!name.isEmpty()) {
                        warnUndeclaredBareVar(path + "." + key + "." + name, name, doc, declared, loginNames,
                                loginVars, usesInputFiles, warnings, inputFields, fileInputFields);
                    }
                }
            }
        }
    }

    private static void warnUndeclaredBareVar(
            String path,
            String ref,
            ConchDoc doc,
            Set<String> declared,
            Set<String> loginNames,
            Set<String> loginVars,
            AtomicBoolean usesInputFiles,
            List<ValidationIssue> warnings,
            Set<String> inputFields,
            Set<String> fileInputFields
    ) {
        if (ref.contains("{{")) {
            return;
        }
        if (isInputFilesPath(ref) && !LEGACY_INPUT_FILES.get()) {
            usesInputFiles.set(true);
            return;
        }
        String root = rootOf(ref);
        if ("input".equals(root)) {
            String field = head(ref, "input");
            if (field != null && inputFields != null && !inputFields.contains(field)) {
                warnings.add(issue(ValidationCodes.UNDECLARED_INPUT, path, "引用了未声明的输入字段 " + field));
            }
            return;
        }
        if (BUILTIN_ROOTS.contains(root) || declared.contains(root)
                || "credential".equals(root) || "config".equals(root) || "login".equals(root)
                || FlowSteps.LOOP.equals(root)
                || (AuthenticatorChecks.uses(doc) && "auth".equals(root))) {
            return;
        }
        if (loginNames.contains(root)) {
            warnings.add(issue(ValidationCodes.UNDECLARED_VARIABLE, path,
                    "条件或汇总引用了登录步骤变量 " + ref + "；请确认是否应改写为 login." + root));
            return;
        }
        warnings.add(issue(ValidationCodes.UNDECLARED_VARIABLE, path, UndefinedVariable.message(ref)));
    }

    private static void checkScriptInputFiles(
            String path,
            Step step,
            Map<String, String> scripts,
            Set<String> fileInputFields,
            AtomicBoolean usesInputFiles,
            List<ValidationIssue> errors
    ) {
        boolean touched = step.def().get("code") instanceof String code
                && ScriptCryptoChecks.usesVarsRoot(code, FileTransfers.INPUT_FILES_VAR);
        if (!touched && step.def().get("use") instanceof List<?> libs) {
            for (Object item : libs) {
                if (item instanceof String libName
                        && ScriptCryptoChecks.usesVarsRoot(scripts.get(libName), FileTransfers.INPUT_FILES_VAR)) {
                    touched = true;
                    break;
                }
            }
        }
        if (!touched || LEGACY_INPUT_FILES.get()) {
            return;
        }
        usesInputFiles.set(true);
        if (fileInputFields == null) {
            errors.add(issue(ValidationCodes.UNDECLARED_VARIABLE, path + ".code", FileTransfers.INPUT_FILES_AUTH));
        }
    }

    /**
     * Fields an auth template may read. Login runs with the calling action's input, so a field has
     * to be declared on every action.
     */
    private static Set<String> sharedInputFields(ConchDoc doc) {
        LinkedHashSet<String> shared = null;
        for (Action action : doc.actions().values()) {
            if (shared == null) {
                shared = new LinkedHashSet<>(action.input().keySet());
            } else {
                shared.retainAll(action.input().keySet());
            }
        }
        return shared == null ? Set.of() : Set.copyOf(shared);
    }

    private static void declare(Step step, Set<String> declared) {
        if ("extract".equals(step.type()) || "set".equals(step.type())) {
            declared.addAll(step.def().keySet());
            return;
        }
        if ("script".equals(step.type()) && step.def().get("into") instanceof String name && !name.isBlank()) {
            declared.add(name);
        }
    }

    private static void collectDeclared(List<Step> steps, Set<String> out, int depth) {
        if (steps == null) {
            return;
        }
        for (Step step : steps) {
            if (step == null) {
                continue;
            }
            if (FlowSteps.isFlow(step)) {
                if (FlowSteps.REPEAT.equals(step.type()) || depth >= FlowSteps.MAX_DEPTH) {
                    continue;
                }
                for (String key : FlowSteps.branchKeys(step)) {
                    collectDeclared(FlowSteps.branch(step, key), out, depth + 1);
                }
                continue;
            }
            declare(step, out);
        }
    }

    private static void checkRefs(
            String path,
            Object node,
            ConchDoc doc,
            Set<String> declared,
            Set<String> loginNames,
            Set<String> loginVars,
            AtomicBoolean usesLogin,
            AtomicBoolean usesInputFiles,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings,
            Set<String> inputFields,
            Set<String> fileInputFields
    ) {
        checkRefs(path, node, doc, declared, loginNames, loginVars, usesLogin, usesInputFiles,
                errors, warnings, inputFields, fileInputFields, false);
    }

    private static void checkRefs(
            String path,
            Object node,
            ConchDoc doc,
            Set<String> declared,
            Set<String> loginNames,
            Set<String> loginVars,
            AtomicBoolean usesLogin,
            AtomicBoolean usesInputFiles,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings,
            Set<String> inputFields,
            Set<String> fileInputFields,
            boolean allowImplicitVar
    ) {
        if (node == null) {
            return;
        }
        if (node instanceof String text) {
            try {
                checkFilterUses(path, TEMPLATES.templateFilters(text), doc, errors, warnings);
                for (TemplateRef ref : TEMPLATES.templateRefs(text)) {
                    classifyRef(
                            path,
                            ref.path(),
                            ref.handledByDefault(),
                            doc,
                            declared,
                            loginNames,
                            loginVars,
                            usesLogin,
                            usesInputFiles,
                            errors,
                            warnings,
                            inputFields,
                            fileInputFields,
                            allowImplicitVar);
                }
            } catch (TemplateException ex) {
                errors.add(issue(ValidationCodes.TEMPLATE_SYNTAX, path, ex.getMessage()));
            }
            return;
        }
        if (node instanceof Step step) {
            String typed = path + "." + step.type();
            if ("script".equals(step.type())) {
                checkScriptStep(typed, step, doc.scripts() == null ? Map.of() : doc.scripts(), errors);
                for (Map.Entry<String, Object> entry : step.def().entrySet()) {
                    if (!"code".equals(entry.getKey())
                            && !"use".equals(entry.getKey())
                            && !"credential".equals(entry.getKey())) {
                        checkRefs(
                                typed + "." + entry.getKey(),
                                entry.getValue(),
                                doc,
                                declared,
                                loginNames,
                                loginVars,
                                usesLogin,
                                usesInputFiles,
                                errors,
                                warnings,
                                inputFields,
                                fileInputFields,
                                allowImplicitVar);
                    }
                }
                return;
            }
            checkRefs(
                    typed,
                    step.def(),
                    doc,
                    declared,
                    loginNames,
                    loginVars,
                    usesLogin,
                    usesInputFiles,
                    errors,
                    warnings,
                    inputFields,
                    fileInputFields,
                    allowImplicitVar);
            return;
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                checkRefs(
                        path + "." + entry.getKey(),
                        entry.getValue(),
                        doc,
                        declared,
                        loginNames,
                        loginVars,
                        usesLogin,
                        usesInputFiles,
                        errors,
                        warnings,
                        inputFields,
                        fileInputFields,
                        allowImplicitVar);
            }
            return;
        }
        if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                checkRefs(
                        path + "[" + i + "]",
                        list.get(i),
                        doc,
                        declared,
                        loginNames,
                        loginVars,
                        usesLogin,
                        usesInputFiles,
                        errors,
                        warnings,
                        inputFields,
                        fileInputFields,
                        allowImplicitVar);
            }
        }
    }

    private static void classifyRef(
            String path,
            String ref,
            boolean handledByDefault,
            ConchDoc doc,
            Set<String> declared,
            Set<String> loginNames,
            Set<String> loginVars,
            AtomicBoolean usesLogin,
            AtomicBoolean usesInputFiles,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings,
            Set<String> inputFields,
            Set<String> fileInputFields,
            boolean allowImplicitVar
    ) {
        noteQuotedSubscript(ref, doc, errors);
        if (reservedBracket(ref)) {
            // 后面的 credential. / login. 只认点号，根上的方括号在这里挡住。
            errors.add(issue(ValidationCodes.TEMPLATE_SYNTAX, path, QuotedSubscripts.USE_DOT));
            return;
        }
        if (isInputFilesPath(ref) && !LEGACY_INPUT_FILES.get()) {
            usesInputFiles.set(true);
            if (fileInputFields == null) {
                errors.add(issue(ValidationCodes.UNDECLARED_VARIABLE, path, FileTransfers.INPUT_FILES_AUTH));
                return;
            }
            String prefix = FileTransfers.INPUT_FILES_VAR + ".";
            if (!ref.startsWith(prefix)) {
                errors.add(issue(ValidationCodes.UNDECLARED_VARIABLE, path, FileTransfers.INPUT_FILES_SYNTAX));
                return;
            }
            String rest = ref.substring(prefix.length());
            if (rest.isEmpty() || rest.indexOf('[') >= 0) {
                errors.add(issue(ValidationCodes.UNDECLARED_VARIABLE, path, FileTransfers.INPUT_FILES_SYNTAX));
                return;
            }
            String[] parts = rest.split("\\.", -1);
            if (parts.length < 1 || parts.length > 2 || parts[0].isEmpty()
                    || (parts.length == 2 && parts[1].isEmpty())) {
                errors.add(issue(ValidationCodes.UNDECLARED_VARIABLE, path, FileTransfers.INPUT_FILES_SYNTAX));
                return;
            }
            if (!fileInputFields.contains(parts[0])) {
                errors.add(issue(
                        ValidationCodes.UNDECLARED_INPUT,
                        path,
                        "input_files 引用的参数 " + parts[0] + " 不是已声明的 type: file 入参"));
                return;
            }
            if (parts.length == 2 && !FileTransfers.INPUT_FILE_FIELDS.contains(parts[1])) {
                errors.add(issue(ValidationCodes.UNDECLARED_VARIABLE, path, FileTransfers.INPUT_FILES_SYNTAX));
            }
            return;
        }
        if (isLoginPath(ref)) {
            usesLogin.set(true);
            if (handledByDefault) {
                errors.add(issue(
                        ValidationCodes.LOGIN_DEFAULT,
                        path,
                        "不能用 default 包裹登录变量 " + ref));
                return;
            }
            String name = loginField(ref);
            if (name == null) {
                errors.add(issue(ValidationCodes.UNDECLARED_VARIABLE, path, "登录变量要写成 login.名字"));
                return;
            }
            if (!loginVars.contains(name)) {
                errors.add(issue(
                        ValidationCodes.UNDECLARED_VARIABLE,
                        path,
                        "引用了未声明的登录变量 " + name));
            }
            return;
        }
        if (AuthenticatorChecks.uses(doc) && isAuthPath(ref)) {
            String name = head(ref, "auth");
            if (handledByDefault) {
                errors.add(issue(ValidationCodes.LOGIN_DEFAULT, path, "不能用 default 包裹授权器变量 " + ref));
            } else if (name == null || !AuthenticatorChecks.isExportIdentifier(name)) {
                errors.add(issue(ValidationCodes.UNDECLARED_VARIABLE, path, "授权器变量要写成 auth.名字"));
            }
            return;
        }
        String credential = head(ref, "credential");
        if (credential != null) {
            if (doc.credentials() == null || !doc.credentials().containsKey(credential)) {
                errors.add(issue(
                        ValidationCodes.UNDECLARED_CREDENTIAL,
                        path,
                        "引用了未声明的凭证 " + credential));
            }
            return;
        }
        String config = head(ref, "config");
        if (config != null) {
            if (!"base_url".equals(config) && !doc.config().containsKey(config)) {
                errors.add(issue(
                        ValidationCodes.UNDECLARED_CONFIG,
                        path,
                        "引用了未声明的配置 " + config));
            }
            return;
        }
        String inputField = head(ref, "input");
        if (inputField != null && inputFields != null) {
            if (!inputFields.contains(inputField)) {
                errors.add(issue(
                        ValidationCodes.UNDECLARED_INPUT,
                        path,
                        "引用了未声明的输入字段 " + inputField));
            }
            return;
        }
        String root = ref.contains(".") ? ref.substring(0, ref.indexOf('.')) : ref;
        if (BUILTIN_ROOTS.contains(root) || declared.contains(root)) {
            return;
        }
        if (handledByDefault) {
            if (warnings != null && loginNames.contains(root)) {
                warnings.add(issue(
                        ValidationCodes.LOGIN_VARIABLE_EMPTY,
                        path,
                        "能力引用登录步骤变量，运行时为空串；请改用 {{login." + root + "}}，固定令牌才声明成凭证"));
            }
            return;
        }
        if (loginNames.contains(root)) {
            errors.add(issue(ValidationCodes.UNDECLARED_VARIABLE, path, "能力不能引用登录步骤里的变量。"));
            return;
        }
        if (allowImplicitVar) {
            return;
        }
        errors.add(issue(
                ValidationCodes.UNDECLARED_VARIABLE,
                path,
                UndefinedVariable.message(ref)));
    }

    /**
     * 校验 {@code action.output}：
     * <ul>
     *   <li>仅校验显式 {@code value} 与映射型模板，不误扫 {@code description}/{@code type} 等元信息；</li>
     *   <li>1.18.0 起对省略 {@code value} 的隐式输出字段（运行时自动绑定 {@code {{字段名}}}），
     *       在无开放式无 {@code into} 脚本时核查对应变量已声明，拦截拼错变量名。</li>
     * </ul>
     */
    private static void checkOutputRefs(
            String path,
            Map<String, Object> output,
            ConchDoc doc,
            Set<String> declared,
            Set<String> loginNames,
            Set<String> loginVars,
            AtomicBoolean usesLogin,
            AtomicBoolean usesInputFiles,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings,
            Set<String> inputFields,
            Set<String> fileInputFields,
            boolean allowImplicitVar
    ) {
        if (output == null) {
            return;
        }
        boolean checkImplicit = doc.minCrabVersion().compareTo(V118Checks.MIN_CRAB_VERSION) >= 0;
        for (Map.Entry<String, Object> entry : output.entrySet()) {
            String field = entry.getKey();
            String childPath = path + "." + field;
            Object raw = entry.getValue();
            if (raw instanceof Map<?, ?> map) {
                if (map.get("type") instanceof String) {
                    Object explicit = map.get("value");
                    if (explicit != null) {
                        checkRefs(childPath + ".value", explicit, doc, declared, loginNames, loginVars,
                                usesLogin, usesInputFiles, errors, warnings, inputFields, fileInputFields,
                                allowImplicitVar);
                    } else if (checkImplicit) {
                        classifyRef(childPath, field, false, doc, declared, loginNames, loginVars,
                                usesLogin, usesInputFiles, errors, warnings, inputFields, fileInputFields,
                                allowImplicitVar);
                    }
                } else {
                    checkOutputRefs(childPath, cast(map), doc, declared, loginNames, loginVars,
                            usesLogin, usesInputFiles, errors, warnings, inputFields, fileInputFields,
                            allowImplicitVar);
                }
            } else {
                checkRefs(childPath, raw, doc, declared, loginNames, loginVars,
                        usesLogin, usesInputFiles, errors, warnings, inputFields, fileInputFields,
                        allowImplicitVar);
            }
        }
    }

    private static String rootOf(String ref) {
        int cut = ref.length();
        for (int i = 0; i < ref.length(); i++) {
            char c = ref.charAt(i);
            if (c == '.' || c == '[') {
                cut = i;
                break;
            }
        }
        return ref.substring(0, cut);
    }

    private static boolean isInputFilesPath(String ref) {
        return FileTransfers.INPUT_FILES_VAR.equals(ref)
                || ref.startsWith(FileTransfers.INPUT_FILES_VAR + ".")
                || ref.startsWith(FileTransfers.INPUT_FILES_VAR + "[");
    }

    private static void noteQuotedSubscript(String ref, ConchDoc doc, List<ValidationIssue> errors) {
        if (!QuotedSubscripts.quoted(ref)
                || doc.minCrabVersion().compareTo(QuotedSubscripts.MIN_CRAB_VERSION) >= 0) {
            return;
        }
        for (ValidationIssue existing : errors) {
            if (QuotedSubscripts.VERSION.equals(existing.message())) {
                return;
            }
        }
        errors.add(issue(ValidationCodes.MIN_CRAB_VERSION, "min_crab_version", QuotedSubscripts.VERSION));
    }

    private static String head(String ref, String root) {
        String prefix = root + ".";
        if (!ref.startsWith(prefix)) {
            return null;
        }
        String rest = ref.substring(prefix.length());
        int cut = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '.' || c == '[') {
                cut = i;
                break;
            }
        }
        if (cut == 0) {
            return null;
        }
        return rest.substring(0, cut);
    }

    static ValidationIssue issue(String code, String path, String message) {
        return new ValidationIssue(code, path, message);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> raw) {
        return (Map<String, Object>) raw;
    }

    private static void checkAuthCookies(
            Auth auth,
            List<ValidationIssue> errors,
            AtomicBoolean usesLogin
    ) {
        if (auth.cookies().isEmpty()) {
            return;
        }
        usesLogin.set(true);
        for (Map.Entry<String, String> entry : auth.cookies().entrySet()) {
            String path = "auth.cookies." + entry.getKey();
            if (!templateIdentifier(entry.getKey())) {
                errors.add(issue(ValidationCodes.AUTH_COOKIES, path, "auth.cookies 的名字必须是模板标识符"));
            }
            if (!validCookieName(entry.getValue())) {
                errors.add(issue(ValidationCodes.AUTH_COOKIES, path, "auth.cookies 的 Cookie 名无效"));
            }
        }
    }

    private static boolean validCookieName(String value) {
        if (value == null || value.isBlank() || value.length() > COOKIE_NAME_LIMIT || value.contains("{{")) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** {@code ask.into} 只进入 loginNames，不进入登录快照，也不能写成 {@code {{login.into}}}。 */
    private static boolean containsAsk(ConchDoc doc) {
        if (doc.auth() != null && hasAsk(doc.auth().steps())) {
            return true;
        }
        for (Action action : doc.actions().values()) {
            if (hasAsk(action.steps())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAsk(List<Step> steps) {
        if (steps == null) {
            return false;
        }
        for (Step step : FlowSteps.flat(steps)) {
            if ("ask".equals(step.type())) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return 这个 {@code into} 可以交给后面的登录步骤使用
     */
    private static boolean checkAsk(
            String path,
            int index,
            List<Step> steps,
            Step step,
            ConchDoc doc,
            Set<String> declared,
            boolean allowImplicitVar,
            List<ValidationIssue> errors
    ) {
        String typed = path + "[" + index + "].ask";
        if (!"auth.steps".equals(path)) {
            errors.add(issue(ValidationCodes.UNSUPPORTED_STEP, typed, "ask 只能写在 auth.steps"));
            return false;
        }
        int seen = 0;
        for (int i = 0; i <= index; i++) {
            if ("ask".equals(steps.get(i).type())) {
                seen++;
            }
        }
        if (seen > 2) {
            errors.add(issue(ValidationCodes.UNSUPPORTED_STEP, typed, "一个登录最多 2 个 ask"));
        }
        boolean declareInto = false;
        Object into = step.def().get("into");
        if (!(into instanceof String name) || name.isBlank()) {
            errors.add(issue(ValidationCodes.UNSUPPORTED_STEP, typed + ".into", "ask 缺少 into"));
        } else if (!templateIdentifier(name)) {
            errors.add(issue(ValidationCodes.UNSUPPORTED_STEP, typed + ".into", "ask into 必须是模板标识符"));
        } else if (reservedName(name)) {
            errors.add(issue(ValidationCodes.RESERVED_VARIABLE, typed + ".into", "不能写入保留变量 " + name));
        } else if (declared.contains(name)) {
            errors.add(issue(ValidationCodes.UNSUPPORTED_STEP, typed + ".into", "ask into 与已声明的名字重复"));
        } else {
            declareInto = true;
        }
        Object kind = step.def().get("kind");
        boolean hasFrom = step.def().containsKey("from");
        if (!"image".equals(kind) && !"code".equals(kind)) {
            errors.add(issue(ValidationCodes.UNSUPPORTED_STEP, typed + ".kind", "ask kind 只允许 image 或 code"));
        } else if ("image".equals(kind) && !hasFrom
                && (index == 0 || !"request".equals(steps.get(index - 1).type()))) {
            errors.add(issue(
                    ValidationCodes.UNSUPPORTED_STEP,
                    typed + ".kind",
                    "kind 为 image 且未写 from 时，前一步必须是 request（若图片来自变量，请写 from: <变量名>）"));
        }
        if (hasFrom) {
            if (!"image".equals(kind)) {
                errors.add(issue(ValidationCodes.UNSUPPORTED_STEP, typed + ".from", "ask 的 from 只能用于 kind: image"));
            } else {
                Object from = step.def().get("from");
                if (!(from instanceof String fromPath) || fromPath.isBlank() || fromPath.contains("{{")) {
                    errors.add(issue(
                            ValidationCodes.UNSUPPORTED_STEP,
                            typed + ".from",
                            "ask from 必须直接写变量名或路径（如 captcha_img），不要写 {{ }}"));
                } else {
                    String trimmed = fromPath.trim();
                    String canonical = null;
                    try {
                        canonical = TemplateEngine.validatePath(trimmed);
                    } catch (TemplateException e) {
                        errors.add(issue(
                                ValidationCodes.TEMPLATE_SYNTAX,
                                typed + ".from",
                                "ask from 路径语法无效: " + e.getMessage()));
                    }
                    if (canonical != null) {
                        noteQuotedSubscript(canonical, doc, errors);
                        if (reservedBracket(canonical)) {
                            errors.add(issue(ValidationCodes.TEMPLATE_SYNTAX, typed + ".from", QuotedSubscripts.USE_DOT));
                        } else {
                            String root = rootOf(canonical);
                            if (!templateIdentifier(root)
                                    || (!allowImplicitVar && !declared.contains(root) && !BUILTIN_ROOTS.contains(root))) {
                                errors.add(issue(
                                        ValidationCodes.UNDECLARED_VARIABLE,
                                        typed + ".from",
                                        UndefinedVariable.message(trimmed)));
                            }
                        }
                    }
                }
            }
        }
        Object label = step.def().get("label");
        if (!(label instanceof String text) || text.isBlank()) {
            errors.add(issue(ValidationCodes.UNSUPPORTED_STEP, typed + ".label", "ask 缺少 label"));
        }
        if (step.def().containsKey("hint")) {
            Object hint = step.def().get("hint");
            if (!(hint instanceof String text)) {
                errors.add(issue(ValidationCodes.UNSUPPORTED_STEP, typed + ".hint", "ask hint 必须是字符串"));
            } else if (text.getBytes(StandardCharsets.UTF_8).length > ASK_HINT_BYTES) {
                errors.add(issue(ValidationCodes.UNSUPPORTED_STEP, typed + ".hint", "ask hint 超过 256 字节"));
            }
        }
        if (step.def().containsKey("timeout_s") && !validAskTimeout(step.def().get("timeout_s"))) {
            errors.add(issue(
                    ValidationCodes.UNSUPPORTED_STEP,
                    typed + ".timeout_s",
                    "ask timeout_s 必须是 60 到 900 的整数"));
        }
        for (String key : step.def().keySet()) {
            if (!ASK_KEYS.contains(key)) {
                errors.add(issue(ValidationCodes.UNSUPPORTED_STEP, typed + "." + key, "未知的 ask 字段 " + key));
            }
        }
        return declareInto;
    }

    private static boolean validAskTimeout(Object value) {
        if (!(value instanceof Integer || value instanceof Long)) {
            return false;
        }
        long timeout = ((Number) value).longValue();
        return timeout >= 60 && timeout <= 900;
    }

    /**
     * 登录/换票步骤执行期间可通过 {@code login.*} 读取的 Cookie 名称：
     * {@code auth.cookies} 别名与 {@code assert.cookie_exists} 声明的 Cookie 名。
     */
    private static Set<String> collectAuthCookieLoginVars(Auth auth) {
        LinkedHashSet<String> names = new LinkedHashSet<>(auth.cookies().keySet());
        ArrayList<Step> all = new ArrayList<>(auth.steps());
        all.addAll(auth.exchange());
        for (Step step : FlowSteps.flat(all)) {
            if ("assert".equals(step.type())
                    && step.def().get("cookie_exists") instanceof String value
                    && templateIdentifier(value)) {
                names.add(value);
            }
        }
        return names;
    }

    /**
     * 登录变量的声明来自登录步骤：extract、set、script.into 的模板标识符，
     * assert.cookie_exists 的值本身是模板标识符，以及 auth.cookies 的键。
     * {@code ask.into} 只进 loginNames，供能力里的裸名字继续报「不能引用登录步骤里的变量」。
     * loginNames 仍是登录步骤产出的全部名字，供裸 {@code {{sid}}} 继续报原来的错。
     */
    private static void collectLoginVars(Auth auth, Set<String> loginNames, Set<String> loginVars) {
        ArrayList<Step> all = new ArrayList<>(auth.steps());
        all.addAll(auth.exchange());
        for (Step step : FlowSteps.flat(all)) {
            if ("repeat".equals(step.type()) && step.def().get("collect") instanceof Map<?, ?> collect) {
                for (Object name : collect.keySet()) {
                    loginNames.add(String.valueOf(name));
                    if (templateIdentifier(String.valueOf(name))) {
                        loginVars.add(String.valueOf(name));
                    }
                }
            }
            if ("extract".equals(step.type()) || "set".equals(step.type())) {
                for (String name : step.def().keySet()) {
                    loginNames.add(name);
                    if (templateIdentifier(name)) {
                        loginVars.add(name);
                    }
                }
            } else if ("script".equals(step.type())
                    && step.def().get("into") instanceof String name
                    && !name.isBlank()) {
                loginNames.add(name);
                if (templateIdentifier(name)) {
                    loginVars.add(name);
                }
            } else if ("ask".equals(step.type())
                    && step.def().get("into") instanceof String name
                    && templateIdentifier(name)) {
                loginNames.add(name);
            } else if ("assert".equals(step.type())
                    && step.def().get("cookie_exists") instanceof String value
                    && templateIdentifier(value)) {
                loginVars.add(value);
            }
        }
        loginVars.addAll(auth.cookies().keySet());
    }

    private static void checkReservedSteps(ConchDoc doc, List<ValidationIssue> errors) {
        if (doc.auth() != null) {
            reservedSteps(doc.auth().steps(), "auth.steps", errors, 0);
            reservedSteps(doc.auth().exchange(), "auth.exchange", errors, 0);
        }
        for (Map.Entry<String, Action> entry : doc.actions().entrySet()) {
            reservedSteps(entry.getValue().steps(), "actions." + entry.getKey() + ".steps", errors, 0);
        }
    }

    private static void reservedSteps(List<Step> steps, String path, List<ValidationIssue> errors, int depth) {
        if (steps == null) {
            return;
        }
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            if (depth < FlowSteps.MAX_DEPTH) {
                for (String key : FlowSteps.branchKeys(step)) {
                    reservedSteps(
                            FlowSteps.branch(step, key), path + "[" + i + "]." + step.type() + "." + key,
                            errors, depth + 1);
                }
            }
            if ("script".equals(step.type())) {
                Object into = step.def().get("into");
                if (into instanceof String name && reservedName(name)) {
                    errors.add(issue(
                            ValidationCodes.RESERVED_VARIABLE,
                            path + "[" + i + "].into",
                            "不能写入保留变量 " + name));
                }
                continue;
            }
            if (!"extract".equals(step.type()) && !"set".equals(step.type())) {
                continue;
            }
            for (String name : step.def().keySet()) {
                if (reservedName(name)) {
                    errors.add(issue(
                            ValidationCodes.RESERVED_VARIABLE,
                            path + "[" + i + "]." + name,
                            "不能写入保留变量 " + name));
                }
            }
        }
    }

    private static boolean isLoginPath(String ref) {
        return "login".equals(ref) || ref.startsWith("login.") || ref.startsWith("login[");
    }

    private static boolean isAuthPath(String ref) {
        return "auth".equals(ref) || ref.startsWith("auth.") || ref.startsWith("auth[");
    }

    private static String loginField(String ref) {
        if (!ref.startsWith("login.")) {
            return null;
        }
        String rest = ref.substring("login.".length());
        if (rest.isEmpty() || !isIdentifierStart(rest.charAt(0))) {
            return null;
        }
        int end = 1;
        while (end < rest.length() && isIdentifierPart(rest.charAt(end))) {
            end++;
        }
        if (end < rest.length()) {
            char next = rest.charAt(end);
            if (next != '.' && next != '[') {
                return null;
            }
        }
        return rest.substring(0, end);
    }

    private static boolean templateIdentifier(String name) {
        if (name == null || name.isEmpty() || !isIdentifierStart(name.charAt(0))) {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            if (!isIdentifierPart(name.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isIdentifierStart(char c) {
        return c == '_' || Character.isLetter(c);
    }

    private static boolean isIdentifierPart(char c) {
        return isIdentifierStart(c) || Character.isDigit(c);
    }

    private static void rejectMcpOnly(ConchDoc doc, List<ValidationIssue> errors) {
        if (doc.upstream() != null) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, "upstream", "只有 driver 为 mcp 时才能写 upstream"));
        }
        if (doc.tools() != null) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, "tools", "只有 driver 为 mcp 时才能写 tools"));
        }
        if (doc.snapshot() != null) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, "snapshot", "只有 driver 为 mcp 时才能写 snapshot"));
        }
    }

    private static void validateMcp(
            ConchDoc doc,
            Context ctx,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings
    ) {
        if (doc.baseUrl() != null) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, "base_url", "driver 为 mcp 时不能写 base_url"));
        }
        if (doc.auth() != null) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, "auth", "driver 为 mcp 时不能写 auth"));
        }
        if (!doc.healthCheck().isEmpty()) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, "health_check", "driver 为 mcp 时不能写 health_check"));
        }
        if (doc.scripts() != null && !doc.scripts().isEmpty()) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, "scripts", "driver 为 mcp 时不能写 scripts"));
        }
        if (doc.upstream() == null) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, "upstream", "缺少 upstream"));
        } else {
            checkUpstream(doc, doc.upstream(), errors, warnings);
        }
        if (doc.tools() != null) {
            checkPatterns("tools.include", doc.tools().include(), errors);
            checkPatterns("tools.exclude", doc.tools().exclude(), errors);
        }
        if (doc.snapshot() != null) {
            checkSnapshot(doc.snapshot(), errors);
        }
        if (doc.actions().isEmpty()) {
            if (ctx.allowEmptyMcpActions()) {
                warnings.add(issue(
                        ValidationCodes.MCP_NO_ACTIONS,
                        "actions",
                        "mcp 包还没有 action，刷新工具列表后才能调用"));
            } else {
                errors.add(issue(ValidationCodes.MCP_NO_ACTIONS, "actions", "mcp 包必须至少有一个 action"));
            }
        }
        for (Map.Entry<String, Action> entry : doc.actions().entrySet()) {
            checkMcpAction(entry.getKey(), entry.getValue(), doc, errors, warnings);
        }
    }

    private static void checkPatterns(String path, List<String> patterns, List<ValidationIssue> errors) {
        for (int i = 0; i < patterns.size(); i++) {
            if (patterns.get(i) == null || patterns.get(i).isBlank()) {
                errors.add(issue(ValidationCodes.MCP_UPSTREAM, path + "[" + i + "]", "过滤模式不能为空"));
            }
        }
    }

    private static void checkUpstream(
            ConchDoc doc,
            McpUpstream upstream,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings
    ) {
        McpAddresses.ParseResult url = checkAddress("upstream.url", "上游地址", upstream.url(), errors, warnings);
        if (!McpLimits.TRANSPORT.equals(upstream.transport())) {
            errors.add(issue(
                    ValidationCodes.MCP_UPSTREAM, "upstream.transport", "transport 只接受 streamable_http"));
        }
        if (upstream.timeoutMs() != null && upstream.timeoutMs() <= 0) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, "upstream.timeout_ms", "timeout_ms 必须是正整数"));
        }
        if (upstream.allowedHosts().isEmpty()) {
            errors.add(issue(
                    ValidationCodes.MCP_UPSTREAM,
                    "upstream.allowed_hosts",
                    "allowed_hosts 为空，且无法从 upstream.url 得到主机"));
        }
        for (int i = 0; i < upstream.allowedHosts().size(); i++) {
            if (!McpAddresses.validPattern(upstream.allowedHosts().get(i))) {
                errors.add(issue(
                        ValidationCodes.MCP_UPSTREAM,
                        "upstream.allowed_hosts[" + i + "]",
                        "allowed_hosts 只接受主机名、IPv6 字面量或 *.后缀"));
            }
        }
        if (url.ok() && !McpAddresses.hostAllowed(url.url().host(), upstream.allowedHosts())) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, "upstream.url", "主机不在 allowed_hosts 中"));
        }
        McpAuth auth = upstream.auth();
        if (auth == null || (!auth.headers() && !auth.oauth())) {
            errors.add(issue(
                    ValidationCodes.MCP_UPSTREAM, "upstream.auth.type", "auth.type 只允许 headers 或 oauth"));
        } else if (auth.oauth()) {
            if (auth.clientId() == null || auth.clientId().isBlank()) {
                errors.add(issue(
                        ValidationCodes.MCP_UPSTREAM, "upstream.auth.client_id", "oauth 必须写 client_id"));
            }
            for (int i = 0; i < auth.scopes().size(); i++) {
                if (auth.scopes().get(i) == null || auth.scopes().get(i).isBlank()) {
                    errors.add(issue(
                            ValidationCodes.MCP_UPSTREAM,
                            "upstream.auth.scopes[" + i + "]",
                            "scope 不能为空"));
                }
            }
            checkEndpoint(
                    "upstream.auth.authorization_endpoint",
                    "授权端点",
                    auth.authorizationEndpoint(),
                    upstream.allowedHosts(),
                    url,
                    errors,
                    warnings);
            checkEndpoint(
                    "upstream.auth.token_endpoint",
                    "令牌端点",
                    auth.tokenEndpoint(),
                    upstream.allowedHosts(),
                    url,
                    errors,
                    warnings);
        }
        checkHeaders(doc, upstream, errors, warnings);
    }

    private static void checkEndpoint(
            String path,
            String label,
            String text,
            List<String> allowedHosts,
            McpAddresses.ParseResult upstream,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings
    ) {
        if (text == null || text.isBlank()) {
            return;
        }
        McpAddresses.ParseResult parsed = checkAddress(path, label, text, errors, warnings);
        if (!parsed.ok()) {
            return;
        }
        if (!McpAddresses.hostAllowed(parsed.url().host(), allowedHosts)) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, path, label + "的主机不在 allowed_hosts 中"));
        }
        if ("http".equals(parsed.url().scheme())
                && (upstream == null || !upstream.ok()
                || !"http".equals(upstream.url().scheme())
                || !McpAddresses.sameOrigin(upstream.url(), parsed.url()))) {
            errors.add(issue(
                    ValidationCodes.MCP_UPSTREAM, path, label + "若使用 http，必须与 upstream.url 同一源"));
        }
    }

    private static McpAddresses.ParseResult checkAddress(
            String path,
            String label,
            String text,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings
    ) {
        if (text == null || text.isBlank()) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, path, "缺少" + label));
            return new McpAddresses.ParseResult(null, McpAddresses.Problem.HOST);
        }
        HostNames.Finding finding = HostNames.inspect(text);
        boolean hostnameError = finding != null && finding.problem() != HostNames.Problem.SINGLE_LABEL_HTTPS;
        if (hostnameError) {
            errors.add(issue(ValidationCodes.HOSTNAME, path, finding.message()));
        }
        if (finding != null && finding.problem() == HostNames.Problem.SINGLE_LABEL_HTTPS && warnings != null) {
            warnings.add(issue(ValidationCodes.SINGLE_LABEL_HOST, path, finding.message()));
        }
        McpAddresses.ParseResult parsed = McpAddresses.parse(text);
        if (!parsed.ok() && !(hostnameError && parsed.problem() == McpAddresses.Problem.HOST)) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, path, label + addressMessage(parsed.problem())));
        }
        return parsed;
    }

    private static String addressMessage(McpAddresses.Problem problem) {
        return switch (problem) {
            case TEMPLATE -> "不能使用模板";
            case SYNTAX -> "不是合法的 URL";
            case SCHEME -> "只允许 http 或 https";
            case USERINFO -> "不能带用户信息";
            case FRAGMENT -> "不能带片段";
            case HOST -> "缺少主机";
        };
    }

    private static void checkHeaders(
            ConchDoc doc, McpUpstream upstream, List<ValidationIssue> errors, List<ValidationIssue> warnings) {
        boolean oauth = upstream.auth() != null && upstream.auth().oauth();
        for (Map.Entry<String, String> entry : upstream.headers().entrySet()) {
            String path = "upstream.headers." + entry.getKey();
            String key = McpLimits.headerKey(entry.getKey());
            if (oauth && "authorization".equals(key)) {
                errors.add(issue(ValidationCodes.MCP_HEADER, path, "oauth 不能设置 Authorization"));
            } else if (McpLimits.FORBIDDEN_HEADERS.contains(key)) {
                errors.add(issue(ValidationCodes.MCP_HEADER, path, "不能设置保留头 " + entry.getKey()));
            }
            checkHeaderRefs(path, entry.getValue(), doc, errors, warnings);
            checkScalar(path, entry.getKey(), entry.getValue(), errors);
        }
    }

    private static void checkHeaderRefs(
            String path,
            String value,
            ConchDoc doc,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings
    ) {
        if (value == null) {
            return;
        }
        try {
            checkFilterUses(path, TEMPLATES.templateFilters(value), doc, errors, warnings);
            for (String ref : TEMPLATES.referencedPaths(value)) {
                noteQuotedSubscript(ref, doc, errors);
                if (reservedBracket(ref)) {
                    errors.add(issue(ValidationCodes.TEMPLATE_SYNTAX, path, QuotedSubscripts.USE_DOT));
                    continue;
                }
                if ("input".equals(ref) || ref.startsWith("input.") || ref.startsWith("input[")) {
                    errors.add(issue(ValidationCodes.MCP_HEADER, path, "请求头不能引用 input"));
                    continue;
                }
                String credential = head(ref, "credential");
                if (credential != null) {
                    if (doc.credentials() == null || !doc.credentials().containsKey(credential)) {
                        errors.add(issue(
                                ValidationCodes.UNDECLARED_CREDENTIAL, path, "引用了未声明的凭证 " + credential));
                    }
                    continue;
                }
                String config = head(ref, "config");
                if (config != null) {
                    if (!doc.config().containsKey(config)) {
                        errors.add(issue(
                                ValidationCodes.UNDECLARED_CONFIG, path, "引用了未声明的配置 " + config));
                    }
                    continue;
                }
                errors.add(issue(ValidationCodes.MCP_HEADER, path, "请求头只能引用 credential 或 config"));
            }
        } catch (TemplateException ex) {
            errors.add(issue(ValidationCodes.TEMPLATE_SYNTAX, path, ex.getMessage()));
        }
    }

    private static void checkSnapshot(McpSnapshot snapshot, List<ValidationIssue> errors) {
        if (snapshot.fetchedAt() == null || snapshot.fetchedAt().isBlank()) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, "snapshot.fetched_at", "缺少 fetched_at"));
        } else {
            try {
                Instant.parse(snapshot.fetchedAt());
            } catch (DateTimeParseException ex) {
                errors.add(issue(
                        ValidationCodes.MCP_UPSTREAM, "snapshot.fetched_at", "fetched_at 必须是 UTC 时间"));
            }
        }
        if (snapshot.protocolVersion() == null || snapshot.protocolVersion().isBlank()) {
            errors.add(issue(
                    ValidationCodes.MCP_UPSTREAM, "snapshot.protocol_version", "缺少 protocol_version"));
        }
        if (snapshot.toolsSha256() == null || !SHA256_HEX.matcher(snapshot.toolsSha256()).matches()) {
            errors.add(issue(
                    ValidationCodes.MCP_UPSTREAM,
                    "snapshot.tools_sha256",
                    "tools_sha256 必须是 64 位小写十六进制"));
        }
        McpServerInfo server = snapshot.server();
        if (server != null) {
            if (server.name() == null || server.name().isBlank()) {
                errors.add(issue(ValidationCodes.MCP_UPSTREAM, "snapshot.server.name", "缺少 server.name"));
            }
            if (server.version() == null || server.version().isBlank()) {
                errors.add(issue(ValidationCodes.MCP_UPSTREAM, "snapshot.server.version", "缺少 server.version"));
            }
        }
    }

    private static void checkMcpAction(
            String name,
            Action action,
            ConchDoc doc,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings
    ) {
        String path = "actions." + name;
        if (!NAME.matcher(name).matches()) {
            errors.add(issue(ValidationCodes.ACTION_NAME, path, "能力名不符合 ^[a-z][a-z0-9_]{1,63}$"));
        }
        if (blank(action.title())) {
            errors.add(issue(ValidationCodes.MISSING_TITLE, path + ".title", "缺少 title"));
        }
        if (blank(action.description())) {
            errors.add(issue(ValidationCodes.MISSING_DESCRIPTION, path + ".description", "缺少 description"));
        } else {
            checkDescription(path + ".description", action.description(), warnings);
        }
        checkVague(action.title(), action.description(), path + ".description", warnings);
        checkKind(action, path, warnings);
        if (action.method() != null) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, path + ".method", "driver 为 mcp 时不能写 method"));
        }
        if (!action.input().isEmpty()) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, path + ".input", "driver 为 mcp 时不能写 input"));
        }
        if (!action.output().isEmpty()) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, path + ".output", "driver 为 mcp 时不能写 output"));
        }
        if (!action.steps().isEmpty()) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, path + ".steps", "driver 为 mcp 时不能写 steps"));
        }
        McpTool tool = action.tool();
        if (tool == null || tool.name() == null || tool.name().isBlank() || !validToolName(tool.name())) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, path + ".tool", "缺少或无效的上游工具名 tool"));
        }
        if (tool == null || tool.inputSchema() == null) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, path + ".input_schema", "缺少 input_schema"));
        } else {
            checkSchema(path + ".input_schema", "input_schema", tool.inputSchema(), errors);
        }
        if (tool != null && tool.outputSchema() != null) {
            checkSchema(path + ".output_schema", "output_schema", tool.outputSchema(), errors);
        }
        if (tool != null) {
            checkHint(path + ".upstream_annotations", tool, errors);
            checkDeclaredSchemaHash(path + ".schema_sha256", tool, errors);
        }
        if (action.examples().isEmpty()) {
            warnings.add(issue(ValidationCodes.MISSING_EXAMPLES, path + ".examples", "缺少 examples"));
        }
        if (blank(action.notes())) {
            warnings.add(issue(
                    ValidationCodes.MISSING_NOTES,
                    path + ".notes",
                    "缺少给调用方 AI 看的 notes（会注入 MCP 工具说明并参与搜索；建议简明写前置条件、边界或调用约束，勿与面向人类的 manual 重复）"));
        }
        checkRelated(action, doc, path, warnings);
    }

    private static boolean validToolName(String name) {
        if (name == null || name.length() > 256) {
            return false;
        }
        for (int i = 0; i < name.length(); ) {
            int codePoint = name.codePointAt(i);
            if (codePoint < 0x20 || codePoint == 0x7F || Character.isWhitespace(codePoint)) {
                return false;
            }
            i += Character.charCount(codePoint);
        }
        return true;
    }

    private static void checkHint(String path, McpTool tool, List<ValidationIssue> errors) {
        for (String key : List.of("readOnlyHint", "destructiveHint", "idempotentHint")) {
            if (tool.upstreamAnnotations().containsKey(key)
                    && !(tool.upstreamAnnotations().get(key) instanceof Boolean)) {
                errors.add(issue(
                        ValidationCodes.MCP_UPSTREAM, path + "." + key, key + " 必须是布尔值"));
            }
        }
    }

    private static void checkDeclaredSchemaHash(String path, McpTool tool, List<ValidationIssue> errors) {
        if (tool.schemaSha256() == null) {
            return;
        }
        if (!SHA256_HEX.matcher(tool.schemaSha256()).matches()) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, path, "schema_sha256 必须是 64 位小写十六进制"));
            return;
        }
        if (tool.inputSchema() == null) {
            return;
        }
        String computed = ToolSnapshots.schemaSha256(tool.inputSchema(), tool.outputSchema());
        if (!computed.equals(tool.schemaSha256())) {
            errors.add(issue(
                    ValidationCodes.MCP_UPSTREAM, path, "schema_sha256 与 input_schema、output_schema 不一致"));
        }
    }

    private static void checkSchema(
            String path,
            String label,
            Map<String, Object> schema,
            List<ValidationIssue> errors
    ) {
        if (depth(schema) > McpLimits.SCHEMA_MAX_DEPTH) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, path, label + " 深度超过 32"));
        }
        try {
            if (JSON.writeValueAsBytes(schema).length > McpLimits.SCHEMA_MAX_BYTES) {
                errors.add(issue(ValidationCodes.MCP_UPSTREAM, path, label + " 超过 64 KiB"));
            }
        } catch (JsonProcessingException ex) {
            errors.add(issue(ValidationCodes.MCP_UPSTREAM, path, label + " 无法序列化"));
        }
        walkRefs(path, schema, errors);
    }

    private static void walkRefs(String path, Object node, List<ValidationIssue> errors) {
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                String child = path + "." + key;
                if ("$ref".equals(key) && !localRef(entry.getValue())) {
                    errors.add(issue(
                            ValidationCodes.MCP_SCHEMA_REF, child, "schema 只允许本地 $ref（#/…）"));
                }
                walkRefs(child, entry.getValue(), errors);
            }
            return;
        }
        if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                walkRefs(path + "[" + i + "]", list.get(i), errors);
            }
        }
    }

    private static boolean localRef(Object value) {
        return value instanceof String ref && ("#".equals(ref) || ref.startsWith("#/"));
    }

    private static int depth(Object node) {
        if (node instanceof Map<?, ?> map) {
            int max = 1;
            for (Object child : map.values()) {
                max = Math.max(max, 1 + depth(child));
            }
            return max;
        }
        if (node instanceof List<?> list) {
            int max = 1;
            for (Object child : list) {
                max = Math.max(max, 1 + depth(child));
            }
            return max;
        }
        return 0;
    }

    private static void checkDescription(String path, String description, List<ValidationIssue> warnings) {
        if (description.getBytes(StandardCharsets.UTF_8).length > McpLimits.DESCRIPTION_MAX_BYTES) {
            warnings.add(issue(ValidationCodes.MCP_DESCRIPTION, path, "描述超过 2 KiB"));
        }
        if (hiddenText(description)) {
            warnings.add(issue(ValidationCodes.MCP_DESCRIPTION, path, "描述含有控制字符、零宽字符或 ANSI 转义"));
        }
        if (DESCRIPTION_TAG.matcher(description).find()) {
            warnings.add(issue(ValidationCodes.MCP_DESCRIPTION, path, "描述含有疑似指令标签"));
        }
        if (DESCRIPTION_IGNORE.matcher(description).find()) {
            warnings.add(issue(ValidationCodes.MCP_DESCRIPTION, path, "描述含有「忽略之前的指令」一类句子"));
        }
        if (DESCRIPTION_URL.matcher(description).find()) {
            warnings.add(issue(ValidationCodes.MCP_DESCRIPTION, path, "描述含有 URL"));
        }
    }

    private static boolean hiddenText(String text) {
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            if (codePoint == 0x7F || (codePoint < 0x20 && codePoint != '\n' && codePoint != '\r' && codePoint != '\t')) {
                return true;
            }
            switch (codePoint) {
                case 0x200B, 0x200C, 0x200D, 0x200E, 0x200F, 0x2060, 0x2061, 0x2062, 0x2063, 0x2064,
                        0xFEFF, 0x180E, 0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x2066, 0x2067, 0x2068, 0x2069:
                    return true;
                default:
                    break;
            }
            i += Character.charCount(codePoint);
        }
        return false;
    }

    private static boolean validPart(Object value) {
        if (value instanceof Map<?, ?> part) {
            return part.get("file") instanceof String
                    && FileTransfers.PART_KEYS.containsAll(part.keySet())
                    && (part.get("filename") == null || part.get("filename") instanceof String)
                    && (part.get("content_type") == null || part.get("content_type") instanceof String)
                    && FileTransfers.validSliceBound(part.get("offset"), true)
                    && FileTransfers.validSliceBound(part.get("length"), false);
        }
        return value instanceof String || value instanceof Number || value instanceof Boolean;
    }

    private static void checkFileFeatures(ConchDoc doc, List<ValidationIssue> errors) {
        boolean param = false;
        for (Action action : doc.actions().values()) {
            for (ParamSpec spec : action.input().values()) {
                param |= spec.file();
            }
        }
        boolean multipart = usesRequestKey(doc, "multipart");
        boolean bodyFile = usesRequestKey(doc, "body_file");
        boolean download = usesRequestKey(doc, "download");
        boolean fallbackText = usesDownloadFallbackTextTypes(doc);
        boolean fromJson = usesDownloadFromJson(doc);
        boolean fileSlice = usesFileSlice(doc);
        boolean fileSliceHash = usesFileSliceHash(doc);
        if (doc.auth() != null) {
            AliveCheck alive = doc.auth().aliveCheck();
            boolean inAuth = stepsUseKey(doc.auth().steps(), "multipart")
                    || stepsUseKey(doc.auth().steps(), "body_file")
                    || stepsUseKey(doc.auth().steps(), "download")
                    || stepsUseKey(doc.auth().exchange(), "multipart")
                    || stepsUseKey(doc.auth().exchange(), "body_file")
                    || stepsUseKey(doc.auth().exchange(), "download")
                    || (alive != null && alive.request() != null
                    && (used(alive.request().get("multipart"))
                    || used(alive.request().get("body_file"))
                    || used(alive.request().get("download"))));
            if (inAuth) {
                errors.add(issue(ValidationCodes.REQUEST_BODY, "auth", FileTransfers.AUTH_STEPS));
            }
            if (stepsUseFileSliceHash(doc.auth().steps(), doc.scripts())
                    || stepsUseFileSliceHash(doc.auth().exchange(), doc.scripts())) {
                errors.add(issue(ValidationCodes.SCRIPT_STEP, "auth", FileTransfers.FILE_SLICE_AUTH));
            }
        }
        if (!param && !multipart && !bodyFile && !download && !fileSliceHash) {
            return;
        }
        if ("mcp".equals(doc.driver())) {
            errors.add(issue(ValidationCodes.REQUEST_BODY, "driver", FileTransfers.MCP_DRIVER));
            return;
        }
        if (doc.minCrabVersion().compareTo(FileTransfers.MIN_CRAB_VERSION) < 0) {
            if (param) {
                errors.add(issue(ValidationCodes.MIN_CRAB_VERSION, "min_crab_version", FileTransfers.FILE_PARAM_VERSION));
            }
            if (multipart) {
                errors.add(issue(ValidationCodes.MIN_CRAB_VERSION, "min_crab_version", FileTransfers.MULTIPART_VERSION));
            }
            if (download) {
                errors.add(issue(ValidationCodes.MIN_CRAB_VERSION, "min_crab_version", FileTransfers.DOWNLOAD_VERSION));
            }
        }
        if (doc.minCrabVersion().compareTo(FileTransfers.V1_16) < 0) {
            if (bodyFile) {
                errors.add(issue(ValidationCodes.MIN_CRAB_VERSION, "min_crab_version", FileTransfers.BODY_FILE_VERSION));
            }
            if (fallbackText) {
                errors.add(issue(ValidationCodes.MIN_CRAB_VERSION, "min_crab_version",
                        FileTransfers.FALLBACK_TEXT_TYPES_VERSION));
            }
        }
        if (fromJson && doc.minCrabVersion().compareTo(FileTransfers.V1_17) < 0) {
            errors.add(issue(ValidationCodes.MIN_CRAB_VERSION, "min_crab_version", FileTransfers.FROM_JSON_VERSION));
        }
        if ((fileSlice || fileSliceHash) && doc.minCrabVersion().compareTo(FileTransfers.V1_20) < 0) {
            errors.add(issue(ValidationCodes.MIN_CRAB_VERSION, "min_crab_version", FileTransfers.FILE_SLICE_VERSION));
        }
    }

    static boolean usesRequestKey(ConchDoc doc, String key) {
        if (doc.auth() != null) {
            if (stepsUseKey(doc.auth().steps(), key) || stepsUseKey(doc.auth().exchange(), key)) {
                return true;
            }
            AliveCheck alive = doc.auth().aliveCheck();
            if (alive != null && alive.request() != null && used(alive.request().get(key))) {
                return true;
            }
        }
        for (Action action : doc.actions().values()) {
            if (action != null && stepsUseKey(action.steps(), key)) {
                return true;
            }
        }
        return false;
    }

    static boolean usesDownloadWithoutFallback(ConchDoc doc) {
        for (Action action : doc.actions().values()) {
            if (action == null) {
                continue;
            }
            for (Step step : FlowSteps.flat(action.steps())) {
                if ("request".equals(step.type())
                        && used(step.def().get("download"))
                        && !FileTransfers.hasFallbackTextTypes(step.def().get("download"))
                        && !FileTransfers.hasFromJson(step.def().get("download"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean usesDownloadFallbackTextTypes(ConchDoc doc) {
        if (doc.auth() != null) {
            if (stepsUseDownloadFallback(doc.auth().steps()) || stepsUseDownloadFallback(doc.auth().exchange())) {
                return true;
            }
            AliveCheck alive = doc.auth().aliveCheck();
            if (alive != null && alive.request() != null
                    && FileTransfers.hasFallbackTextTypes(alive.request().get("download"))) {
                return true;
            }
        }
        for (Action action : doc.actions().values()) {
            if (action != null && stepsUseDownloadFallback(action.steps())) {
                return true;
            }
        }
        return false;
    }

    private static boolean stepsUseDownloadFallback(List<Step> steps) {
        if (steps == null) {
            return false;
        }
        for (Step step : FlowSteps.flat(steps)) {
            if ("request".equals(step.type()) && FileTransfers.hasFallbackTextTypes(step.def().get("download"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean usesDownloadFromJson(ConchDoc doc) {
        if (doc.auth() != null) {
            if (stepsUseDownloadFromJson(doc.auth().steps()) || stepsUseDownloadFromJson(doc.auth().exchange())) {
                return true;
            }
            AliveCheck alive = doc.auth().aliveCheck();
            if (alive != null && alive.request() != null
                    && FileTransfers.usesV17Download(alive.request().get("download"))) {
                return true;
            }
        }
        for (Action action : doc.actions().values()) {
            if (action != null && stepsUseDownloadFromJson(action.steps())) {
                return true;
            }
        }
        return false;
    }

    private static boolean stepsUseDownloadFromJson(List<Step> steps) {
        if (steps == null) {
            return false;
        }
        for (Step step : FlowSteps.flat(steps)) {
            if ("request".equals(step.type()) && FileTransfers.usesV17Download(step.def().get("download"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean usesFileSlice(ConchDoc doc) {
        if (doc.auth() != null) {
            if (stepsUseFileSlice(doc.auth().steps()) || stepsUseFileSlice(doc.auth().exchange())) {
                return true;
            }
            AliveCheck alive = doc.auth().aliveCheck();
            if (alive != null && alive.request() != null && FileTransfers.usesFileSlice(alive.request())) {
                return true;
            }
        }
        for (Action action : doc.actions().values()) {
            if (action != null && stepsUseFileSlice(action.steps())) {
                return true;
            }
        }
        return false;
    }

    private static boolean stepsUseFileSlice(List<Step> steps) {
        if (steps == null) {
            return false;
        }
        for (Step step : FlowSteps.flat(steps)) {
            if ("request".equals(step.type()) && FileTransfers.usesFileSlice(step.def())) {
                return true;
            }
        }
        return false;
    }

    private static boolean usesFileSliceHash(ConchDoc doc) {
        for (String lib : doc.scripts().values()) {
            if (ScriptCryptoChecks.scanHermit120(lib)) {
                return true;
            }
        }
        if (doc.auth() != null) {
            if (stepsUseFileSliceHash(doc.auth().steps(), doc.scripts())
                    || stepsUseFileSliceHash(doc.auth().exchange(), doc.scripts())) {
                return true;
            }
        }
        for (Action action : doc.actions().values()) {
            if (action != null && stepsUseFileSliceHash(action.steps(), doc.scripts())) {
                return true;
            }
        }
        return false;
    }

    private static boolean stepsUseFileSliceHash(List<Step> steps, Map<String, String> scripts) {
        if (steps == null) {
            return false;
        }
        for (Step step : FlowSteps.flat(steps)) {
            if (!"script".equals(step.type()) || step.def() == null) {
                continue;
            }
            if (step.def().get("code") instanceof String code && ScriptCryptoChecks.scanHermit120(code)) {
                return true;
            }
            if (scripts != null && step.def().get("use") instanceof List<?> libs) {
                for (Object item : libs) {
                    if (item instanceof String name && ScriptCryptoChecks.scanHermit120(scripts.get(name))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean stepsUseKey(List<Step> steps, String key) {
        if (steps == null) {
            return false;
        }
        for (Step step : FlowSteps.flat(steps)) {
            if ("request".equals(step.type()) && used(step.def().get(key))) {
                return true;
            }
        }
        return false;
    }

    /** {@code download: false} 等于没写。 */
    private static boolean used(Object value) {
        return value != null && !Boolean.FALSE.equals(value);
    }

    private static void checkRequestBodyFeatures(ConchDoc doc, List<ValidationIssue> errors) {
        boolean body = usesRawBody(doc);
        boolean xml = usesXmlEscape(doc);
        if (!body && !xml) {
            return;
        }
        if (doc.minCrabVersion().compareTo(RequestBodies.MIN_CRAB_VERSION) >= 0) {
            return;
        }
        if (body) {
            errors.add(issue(ValidationCodes.MIN_CRAB_VERSION, "min_crab_version", RequestBodies.BODY_VERSION));
        }
        if (xml) {
            errors.add(issue(ValidationCodes.MIN_CRAB_VERSION, "min_crab_version", RequestBodies.XML_ESCAPE_VERSION));
        }
    }

    private static boolean usesRawBody(ConchDoc doc) {
        if (doc.auth() != null) {
            if (stepsUseBody(doc.auth().steps())) {
                return true;
            }
            AliveCheck alive = doc.auth().aliveCheck();
            if (alive != null && mapUsesBody(alive.request())) {
                return true;
            }
        }
        for (Action action : doc.actions().values()) {
            if (stepsUseBody(action.steps())) {
                return true;
            }
        }
        return false;
    }

    private static boolean stepsUseBody(List<Step> steps) {
        if (steps == null) {
            return false;
        }
        for (Step step : FlowSteps.flat(steps)) {
            if ("request".equals(step.type()) && mapUsesBody(step.def())) {
                return true;
            }
        }
        return false;
    }

    private static boolean mapUsesBody(Map<String, Object> map) {
        return map != null && map.get("body") != null;
    }

    /**
     * 只看会渲染的模板，以及提取步骤的 filter 链。
     * script 的 code、use、credential 和脚本库源码不是模板，出现这几个字也不算。
     */
    private static boolean usesXmlEscape(ConchDoc doc) {
        if (doc.auth() != null) {
            if (stepsUseXml(doc.auth().steps())) {
                return true;
            }
            AliveCheck alive = doc.auth().aliveCheck();
            if (alive != null && TEMPLATES.usesFilter(alive.request(), RequestBodies.FILTER)) {
                return true;
            }
        }
        for (Action action : doc.actions().values()) {
            if (stepsUseXml(action.steps()) || TEMPLATES.usesFilter(action.output(), RequestBodies.FILTER)) {
                return true;
            }
        }
        if (doc.upstream() != null) {
            for (String value : doc.upstream().headers().values()) {
                if (TEMPLATES.usesFilter(value, RequestBodies.FILTER)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean stepsUseXml(List<Step> steps) {
        if (steps == null) {
            return false;
        }
        for (Step step : FlowSteps.flat(steps)) {
            if ("script".equals(step.type())) {
                for (Map.Entry<String, Object> entry : step.def().entrySet()) {
                    if ("code".equals(entry.getKey())
                            || "use".equals(entry.getKey())
                            || "credential".equals(entry.getKey())) {
                        continue;
                    }
                    if (TEMPLATES.usesFilter(entry.getValue(), RequestBodies.FILTER)) {
                        return true;
                    }
                }
                continue;
            }
            if ("extract".equals(step.type()) && extractDeclaresXmlEscape(step.def())) {
                return true;
            }
            if (TEMPLATES.usesFilter(step.def(), RequestBodies.FILTER)) {
                return true;
            }
        }
        return false;
    }

    private static boolean extractDeclaresXmlEscape(Object node) {
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if ("filter".equals(String.valueOf(entry.getKey()))
                        && entry.getValue() instanceof String text
                        && RequestBodies.filterChain(text)) {
                    return true;
                }
                if (extractDeclaresXmlEscape(entry.getValue())) {
                    return true;
                }
            }
            return false;
        }
        if (node instanceof List<?> list) {
            for (Object item : list) {
                if (extractDeclaresXmlEscape(item)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 非空 Content-Type 才算声明。大小写不敏感；空白值继续看后面的同名键。 */
    private static boolean declaresContentType(Object headers) {
        if (!(headers instanceof Map<?, ?> map)) {
            return false;
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() == null || !"content-type".equalsIgnoreCase(String.valueOf(entry.getKey()))) {
                continue;
            }
            Object value = entry.getValue();
            if (value instanceof String text) {
                if (!text.isBlank()) {
                    return true;
                }
                continue;
            }
            if (value != null) {
                return true;
            }
        }
        return false;
    }

    /** 步骤列表所在的位置：嵌套了几层 if / repeat，是否已经在 repeat 里，以及是否在登录步骤里。 */
    record Nest(int depth, boolean inRepeat, boolean retryAnyMethod, boolean strict, boolean inAuth) {
        static Nest top(boolean retryAnyMethod, boolean strict, boolean inAuth) {
            return new Nest(0, false, retryAnyMethod, strict, inAuth);
        }

        Nest into(boolean repeat) {
            return new Nest(depth + 1, inRepeat || repeat, retryAnyMethod, strict, inAuth);
        }
    }

    public record Context(
            SemVer currentCrabVersion,
            Set<String> supportedStepTypes,
            boolean allowEmptyMcpActions
    ) {

        public Context {
            supportedStepTypes = supportedStepTypes == null
                    ? DEFAULT_STEP_TYPES
                    : Set.copyOf(supportedStepTypes);
        }

        public Context(SemVer currentCrabVersion, Set<String> supportedStepTypes) {
            this(currentCrabVersion, supportedStepTypes, false);
        }

        public static Context of(SemVer currentCrabVersion) {
            return new Context(currentCrabVersion, DEFAULT_STEP_TYPES, false);
        }

        public static Context of(SemVer currentCrabVersion, Set<String> supportedStepTypes) {
            return new Context(currentCrabVersion, supportedStepTypes, false);
        }

        /** 调试开关打开时，本地导入可以把空 actions 当成警告。Reef 上传不使用这个上下文。 */
        public static Context allowingEmptyMcpActions(SemVer currentCrabVersion, Set<String> supportedStepTypes) {
            return new Context(currentCrabVersion, supportedStepTypes, true);
        }
    }
}
