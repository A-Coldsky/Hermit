package dev.hermit.common.validate;

public final class ValidationCodes {

    public static final String CONCH_NAME = "CONCH_NAME";
    /**
     * Reef 上传时：已发布的另一个规则包访问同一网站。警告，不阻止上传。
     * 只比较包里写的地址，每台 Crab 另填的地址由 Crab 控制台提示。
     */
    public static final String SAME_SITE = "SAME_SITE";
    /**
     * Reef 上传时：已发布的另一个规则包经同一个认证地址（{@code auth.origins}）登录，
     * 或它的站点就是这个包的认证地址。警告，不阻止上传。
     */
    public static final String SAME_AUTH = "SAME_AUTH";
    /**
     * Reef 上传时：这个版本的登录步骤会访问 {@code base_url} 之外的认证地址，当前发布的版本没有。
     * 凭证会提交到那里。警告，不阻止上传。
     */
    public static final String AUTH_ORIGIN_ADDED = "AUTH_ORIGIN_ADDED";
    public static final String ACTION_NAME = "ACTION_NAME";
    public static final String DRIVER = "DRIVER";
    public static final String MISSING_TITLE = "MISSING_TITLE";
    public static final String MISSING_DESCRIPTION = "MISSING_DESCRIPTION";
    public static final String MISSING_CREDENTIALS = "MISSING_CREDENTIALS";
    public static final String MISSING_OUTPUT = "MISSING_OUTPUT";
    public static final String MISSING_EXAMPLES = "MISSING_EXAMPLES";
    public static final String UNSUPPORTED_STEP = "UNSUPPORTED_STEP";
    public static final String UNDECLARED_CREDENTIAL = "UNDECLARED_CREDENTIAL";
    public static final String UNDECLARED_CONFIG = "UNDECLARED_CONFIG";
    public static final String UNDECLARED_VARIABLE = "UNDECLARED_VARIABLE";
    public static final String UNDECLARED_INPUT = "UNDECLARED_INPUT";
    public static final String DUPLICATE_ACTION = "DUPLICATE_ACTION";
    /** YAML 映射中出现重复的键。1.18.0 及以上为错误，更低版本为警告。 */
    public static final String DUPLICATE_KEY = "DUPLICATE_KEY";
    /** input 参数的 default 或 enum 与参数 type、范围或枚举约束不一致。1.18.0 及以上为错误，更低版本为警告。 */
    public static final String INPUT_SCHEMA = "INPUT_SCHEMA";
    public static final String LOGIN_VARIABLE_EMPTY = "LOGIN_VARIABLE_EMPTY";
    public static final String CONFIG_SECRET = "CONFIG_SECRET";
    public static final String PLAINTEXT_CREDENTIAL = "PLAINTEXT_CREDENTIAL";
    public static final String CREDENTIAL_IN_OUTPUT = "CREDENTIAL_IN_OUTPUT";
    public static final String LOGIN_IN_OUTPUT = "LOGIN_IN_OUTPUT";
    public static final String LOGIN_DEFAULT = "LOGIN_DEFAULT";
    public static final String AUTH_COOKIES = "AUTH_COOKIES";
    public static final String RESERVED_VARIABLE = "RESERVED_VARIABLE";
    public static final String MIN_CRAB_VERSION = "MIN_CRAB_VERSION";
    public static final String TEMPLATE_SYNTAX = "TEMPLATE_SYNTAX";
    public static final String MISSING_NOTES = "MISSING_NOTES";
    /** 1.19.0 及以上规则包的能力未填写面向人类阅读的 {@code manual} 说明（仅页面展示，不注入 MCP）。警告，不阻止保存。 */
    public static final String MISSING_MANUAL = "MISSING_MANUAL";
    /** 能力的 {@code manual} 人工说明为空字符串、超长或含非法控制字符。错误，阻止保存。 */
    public static final String ACTION_MANUAL = "ACTION_MANUAL";
    public static final String MISSING_RELATED = "MISSING_RELATED";
    /**
     * 规则包或能力的 description 和 title 相同，或不足 {@link ConchValidator#MIN_DESCRIPTION_CHARS} 个字。
     * 其它 AI 靠这些文字判断有没有对应的系统和能力。警告，不阻止保存。
     */
    public static final String VAGUE_DESCRIPTION = "VAGUE_DESCRIPTION";
    /** 能力又是只读又是敏感，两个标记互相矛盾。按敏感处理。警告，不阻止保存。 */
    public static final String READ_ONLY_DESTRUCTIVE = "READ_ONLY_DESTRUCTIVE";
    /**
     * HTTP 能力的步骤里有 DELETE 请求，却没标只读也没写 {@code mcp.destructive}，会被当成普通写。
     * 明确写 {@code mcp.destructive: true} 或 {@code false} 后不再提示。警告，不阻止保存。
     */
    public static final String UNMARKED_DELETE = "UNMARKED_DELETE";
    public static final String UNKNOWN_RELATED = "UNKNOWN_RELATED";
    public static final String SCRIPT_STEP = "SCRIPT_STEP";
    public static final String MCP_UPSTREAM = "MCP_UPSTREAM";
    public static final String MCP_SCHEMA_REF = "MCP_SCHEMA_REF";
    public static final String MCP_HEADER = "MCP_HEADER";
    public static final String MCP_DESCRIPTION = "MCP_DESCRIPTION";
    public static final String MCP_NO_ACTIONS = "MCP_NO_ACTIONS";
    /** 请求上的字段引擎不会发出去。警告，不阻止保存。 */
    public static final String IGNORED_REQUEST_FIELD = "IGNORED_REQUEST_FIELD";
    /** query 或 form 的值用了 urlencode，发出去时还会再编码。警告。 */
    public static final String DOUBLE_ENCODE = "DOUBLE_ENCODE";
    /** query 字面值里已经有 %xx。警告。 */
    public static final String PERCENT_ENCODED = "PERCENT_ENCODED";
    /** path 或 url 字面值里有 #。警告。 */
    public static final String FRAGMENT_DROPPED = "FRAGMENT_DROPPED";
    /** query_style 不是 url 或 form。错误，阻止保存。 */
    public static final String QUERY_STYLE = "QUERY_STYLE";
    /** body 不是字符串，或与 form、json 同时出现。错误，阻止保存。 */
    public static final String REQUEST_BODY = "REQUEST_BODY";
    /** body 没有声明 Content-Type。警告，不阻止保存。 */
    public static final String BODY_CONTENT_TYPE = "BODY_CONTENT_TYPE";
    /** 主机名含下划线，或含未转成 punycode 的非 ASCII。错误，阻止保存。 */
    public static final String HOSTNAME = "HOSTNAME";
    /** https 的单标签主机不会发送 SNI。警告，不阻止保存。 */
    public static final String SINGLE_LABEL_HOST = "SINGLE_LABEL_HOST";
    /**
     * 提取规格不是映射、没有选择器、选择器不止一种，或 {@code each} 不是映射。
     * 警告，不阻止保存。已发布的包里可能已经有这种形状，加载时不能因此失败。
     */
    public static final String EXTRACT_SPEC = "EXTRACT_SPEC";
    /** 提取规格里不认识的字段。警告，不阻止保存。 */
    public static final String EXTRACT_FIELD = "EXTRACT_FIELD";
    /** {@code optional} 不是布尔字面量。含模板时不报。警告，不阻止保存。 */
    public static final String EXTRACT_OPTIONAL = "EXTRACT_OPTIONAL";
    /** assert 里不认识的键。警告，不阻止保存。 */
    public static final String ASSERT_KEY = "ASSERT_KEY";
    /** {@code status} 的字面量不是数字。含模板时不报。警告，不阻止保存。 */
    public static final String ASSERT_STATUS = "ASSERT_STATUS";

    /** {@code if} 或 {@code repeat} 写法不对：缺 then / steps / max、未知的键、嵌套过深等。阻止保存。 */
    public static final String FLOW_STEP = "FLOW_STEP";
    /** request 的 {@code retry} 写法不对，或用在了不能重复提交的请求上。阻止保存。 */
    public static final String RETRY = "RETRY";
    public static final String CONCURRENT_READS = "CONCURRENT_READS";
    /** 授权器（{@code driver: auth}）或引用它的 {@code auth.use} 写法不对。错误阻止保存，警告不阻止。 */
    public static final String AUTHENTICATOR = "AUTHENTICATOR";
    /** 分组或子分组名称不符合标识符规则。错误，阻止保存。 */
    public static final String GROUP_NAME = "GROUP_NAME";
    /** 分组嵌套超过两层。错误，阻止保存。 */
    public static final String GROUP_DEPTH = "GROUP_DEPTH";
    /** 能力的 group 为空串或指向未声明的分组。错误，阻止保存。 */
    public static final String UNKNOWN_GROUP = "UNKNOWN_GROUP";
    /** 声明了分组，但其自身和下属子分组均没有任何能力。警告，不阻止保存。 */
    public static final String EMPTY_GROUP = "EMPTY_GROUP";
    /**
     * {@code auth.origins} 写法不对，或能力步骤、探活指向认证地址：错误，阻止保存。
     * 登录步骤指向没声明的地址、不带条件就向认证地址提交凭证：警告。
     */
    public static final String AUTH_ORIGIN = "AUTH_ORIGIN";
    /** {@code auth.expired_when}、{@code auth.alive_check.expect} 或 {@code assert} 的 1.12.0 会话失效/变量断言写法有误。错误，阻止保存。 */
    public static final String SESSION_EXPIRY = "SESSION_EXPIRY";
    /** {@code health_check} 声明有误（未知键、指向不存在/非只读/含文件参数的能力、缺少必填参数、静态 input 非法或超过项数上限）。1.20.0 及以上报错，更低版本警告。 */
    public static final String HEALTH_CHECK = "HEALTH_CHECK";
    /** {@code actions.<name>.mcp.console_confirm} 写法冲突（如与 {@code read_only: true} 或 {@code destructive: false} 同时声明）。错误，阻止保存。 */
    public static final String CONSOLE_CONFIRM = "CONSOLE_CONFIRM";

    private ValidationCodes() {
    }
}
