package dev.hermit.crab.recorder;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.secure.Redactor;

/**
 * Classifies static noise and performs structural + secret-value redaction on captured HTTP exchanges.
 * Preserves Cookie and Set-Cookie names (replacing only values) so Conch authoring knows {@code auth.cookies}
 * without ever exposing live session tokens, passwords, or Authorization credentials.
 */
public final class CaptureRedactor {
    public static final String MASK = "***";
    public static final int DEFAULT_PREVIEW_BODY_CHARS = 32_768;
    /** 快照里单条请求体/响应体默认保留的字符数，和录制时保留的原始正文上限一致。 */
    public static final int DEFAULT_SNAPSHOT_BODY_CHARS = 512 * 1024;
    public static final int MIN_SNAPSHOT_BODY_CHARS = 8 * 1024;
    public static final int MAX_SNAPSHOT_BODY_CHARS = 512 * 1024;
    public static final int MAX_UNMASK_KEYS = 200;
    public static final int MAX_UNMASK_KEY_LENGTH = 128;
    private static final int MAX_SAMPLE_PATHS = 3;

    private static final Set<String> STATIC_RESOURCE_TYPES = Set.of(
            "image", "stylesheet", "font", "media", "manifest", "script",
            "websocket", "eventsource", "ping", "cspviolationreport", "preflight");

    private static final Set<String> STATIC_EXTENSIONS = Set.of(
            ".js", ".mjs", ".cjs", ".css", ".map",
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".bmp", ".avif",
            ".woff", ".woff2", ".ttf", ".otf", ".eot",
            ".mp4", ".mp3", ".webm", ".ogg", ".wav", ".wasm");

    private static final List<String> SENSITIVE_KEY_PARTS = List.of(
            "password", "passwd", "pwd", "passcode", "secret", "token", "otp",
            "apikey", "api_key", "api-key", "cookie", "authorization", "set-cookie",
            "session", "jwt", "ticket", "csrf", "xsrf", "credential", "private_key",
            "privatekey", "access_token", "refresh_token", "id_token", "bearer", "authcode",
            "verifycode", "smscode", "captcha");

    /** 即使控制台用户手动取消勾选也绝不允许放行的强凭据子串（硬红线）。 */
    private static final List<String> MANDATORY_KEY_PARTS = List.of(
            "password", "passwd", "pwd", "passcode",
            "apikey", "api_key", "api-key",
            "cookie", "authorization", "set-cookie",
            "jwt", "credential", "private_key", "privatekey",
            "access_token", "refresh_token", "id_token", "bearer");

    private static final Set<String> SENSITIVE_EXACT_KEYS = Set.of(
            "code", "lt", "execution", "samlresponse", "samlrequest", "st", "tgc");

    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization", "proxy-authorization", "cookie", "set-cookie",
            "x-api-key", "x-hermit-key", "x-hermit-api-key", "x-auth-token",
            "x-access-token", "x-refresh-token", "x-csrf-token", "x-xsrf-token",
            "csrf-token", "xsrf-token", "x-session-id", "x-session-token",
            "mcp-session-id", "token");

    private static final Pattern PATH_SESSION_PARAM = Pattern.compile(
            "(?i)(;(?:jsessionid|phpsessid|aspsessionid|sid|sessionid)=)([^;/?#]+)");

    private static final Pattern XML_SENSITIVE_TAG = Pattern.compile(
            "(?is)<([a-zA-Z0-9_:-]*(?:password|passwd|pwd|secret|token|ticket|session|cookie|credential|otp)[a-zA-Z0-9_:-]*)([^>]*)>((?:[^<]|<!\\[CDATA\\[(?:(?!\\]\\]>).)*\\]\\]>)++)</\\1>");

    private static final Pattern HTML_SENSITIVE_INPUT = Pattern.compile(
            "(?is)<input\\b([^>]*?)>");

    private static final Pattern HTML_META = Pattern.compile(
            "(?is)<meta\\b([^>]*?)>");

    private static final Pattern HTML_ATTR_PROPERTY = Pattern.compile(
            "(?i)\\bproperty\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))");

    private static final Pattern HTML_ATTR_HTTP_EQUIV = Pattern.compile(
            "(?i)\\bhttp-equiv\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))");

    private static final Pattern HTML_ATTR_CONTENT = Pattern.compile(
            "(?i)(\\bcontent\\s*=\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s\"'=<>`]+)");

    private static final Pattern HTML_ATTR_CONTENT_VALUE = Pattern.compile(
            "(?i)(\\bcontent\\s*=\\s*)(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))");

    private static final Pattern XSSI_PREFIX = Pattern.compile(
            "^\\s*(?:\\)\\]\\}'\\s*,?|while\\s*\\(\\s*1\\s*\\)\\s*;|for\\s*\\(\\s*;\\s*;\\s*\\)\\s*;)\\s*");

    private static final Set<String> URL_HEADERS = Set.of("location", "referer", "content-location");

    private static final Pattern LINK_TARGET = Pattern.compile("<([^>]*)>");

    private static final Pattern HTML_ATTR_NAME = Pattern.compile(
            "(?i)\\bname\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))");

    private static final Pattern HTML_ATTR_TYPE = Pattern.compile(
            "(?i)\\btype\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+))");

    private static final Pattern HTML_ATTR_VALUE = Pattern.compile(
            "(?i)(\\bvalue\\s*=\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s\"'=<>`]+)");

    private CaptureRedactor() {
    }

    public static String extractOrigin(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return "";
            }
            String lowerScheme = scheme.toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            boolean defaultPort = ("http".equals(lowerScheme) && port == 80)
                    || ("https".equals(lowerScheme) && port == 443);
            if (port > 0 && !defaultPort) {
                return lowerScheme + "://" + host.toLowerCase(Locale.ROOT) + ":" + port;
            }
            return lowerScheme + "://" + host.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }

    public static String extractPath(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(url);
            String rawPath = uri.getRawPath();
            return (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
        } catch (IllegalArgumentException ex) {
            return url;
        }
    }

    public static boolean isStaticAsset(String method, int status, String resourceType, String url, String mimeType) {
        if (method != null) {
            String m = method.toUpperCase(Locale.ROOT);
            if (!"GET".equals(m) && !"HEAD".equals(m) && !"OPTIONS".equals(m)) {
                return false;
            }
        }
        if (status >= 300 && status < 400) {
            return false;
        }
        String resType = resourceType == null ? "" : resourceType.trim().toLowerCase(Locale.ROOT);
        String mime = mimeType == null ? "" : baseMime(mimeType);
        if (!resType.isEmpty() && !"image".equals(resType) && STATIC_RESOURCE_TYPES.contains(resType)) {
            return true;
        }
        if (!mime.isEmpty()
                && (mime.startsWith("font/") || mime.startsWith("audio/") || mime.startsWith("video/")
                        || "text/css".equals(mime)
                        || "application/javascript".equals(mime)
                        || "text/javascript".equals(mime)
                        || "application/x-javascript".equals(mime)
                        || "application/wasm".equals(mime))) {
            return true;
        }
        String path = extractPath(url).toLowerCase(Locale.ROOT);
        int semi = path.indexOf(';');
        if (semi >= 0) {
            path = path.substring(0, semi);
        }
        boolean imageCandidate = "image".equals(resType) || mime.startsWith("image/");
        if (!imageCandidate) {
            for (String ext : STATIC_EXTENSIONS) {
                if (path.endsWith(ext)) {
                    if (isImageExtension(ext)) {
                        imageCandidate = true;
                        break;
                    }
                    return true;
                }
            }
        }
        if (imageCandidate) {
            return !isLikelyCaptchaImageUrl(url, path);
        }
        return false;
    }

    private static boolean isImageExtension(String ext) {
        return ".png".equals(ext) || ".jpg".equals(ext) || ".jpeg".equals(ext)
                || ".gif".equals(ext) || ".webp".equals(ext) || ".svg".equals(ext)
                || ".ico".equals(ext) || ".bmp".equals(ext) || ".avif".equals(ext);
    }

    private static boolean isLikelyCaptchaImageUrl(String url, String lowerPath) {
        String lowerUrl = url == null ? lowerPath : url.toLowerCase(Locale.ROOT);
        return lowerUrl.contains("captcha")
                || lowerUrl.contains("kaptcha")
                || lowerUrl.contains("valicode")
                || lowerUrl.contains("validcode")
                || lowerUrl.contains("verifycode")
                || lowerUrl.contains("verify_code")
                || lowerUrl.contains("verify-code")
                || lowerUrl.contains("vcode")
                || lowerUrl.contains("checkcode")
                || lowerUrl.contains("check_code")
                || lowerUrl.contains("authcode")
                || lowerUrl.contains("auth_code")
                || lowerUrl.contains("randcode")
                || lowerUrl.contains("yzm")
                || lowerPath.contains("/verify")
                || lowerPath.endsWith("verify");
    }

    public static boolean isBinaryContent(String mimeType, String contentDisposition) {
        if (contentDisposition != null && contentDisposition.toLowerCase(Locale.ROOT).contains("attachment")) {
            return true;
        }
        if (mimeType == null || mimeType.isBlank()) {
            return false;
        }
        String base = baseMime(mimeType);
        if (base.startsWith("text/")) {
            return false;
        }
        if ("application/json".equals(base)
                || base.endsWith("+json")
                || "application/xml".equals(base)
                || base.endsWith("+xml")
                || "application/x-www-form-urlencoded".equals(base)
                || "application/javascript".equals(base)
                || "application/x-javascript".equals(base)
                || "application/xhtml+xml".equals(base)
                || "application/soap+xml".equals(base)) {
            return false;
        }
        return true;
    }

    /**
     * 是否算一次文件下载：带 {@code attachment} 的响应，或图片、字体、音视频以外的二进制响应。
     * 验证码图片、网页字体这类页面资源是二进制，但不是下载。
     */
    public static boolean looksLikeDownload(String mimeType, String contentDisposition) {
        if (contentDisposition != null && contentDisposition.toLowerCase(Locale.ROOT).contains("attachment")) {
            return true;
        }
        if (!isBinaryContent(mimeType, contentDisposition)) {
            return false;
        }
        String base = baseMime(mimeType);
        return !(base.startsWith("image/") || base.startsWith("font/") || base.startsWith("audio/")
                || base.startsWith("video/") || base.startsWith("application/font")
                || "application/vnd.ms-fontobject".equals(base) || "application/x-font-ttf".equals(base)
                || "application/x-font-woff".equals(base));
    }

    /**
     * Immediately scrubs raw Cookie, Set-Cookie, Authorization, and sensitive headers right on capture/import
     * so live credentials never remain even in the transient active session buffer.
     */
    public static List<RecordedEntry.HeaderPair> scrubWireHeaders(List<RecordedEntry.HeaderPair> headers) {
        if (headers == null || headers.isEmpty()) {
            return List.of();
        }
        ArrayList<RecordedEntry.HeaderPair> out = new ArrayList<>(headers.size());
        for (RecordedEntry.HeaderPair pair : headers) {
            out.add(redactHeader(pair, Redactor.of(Set.of())));
        }
        return List.copyOf(out);
    }

    public static List<String> extractCookieNames(Collection<RecordedEntry> entries) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        if (entries == null) {
            return List.of();
        }
        for (RecordedEntry entry : entries) {
            for (RecordedEntry.HeaderPair header : entry.responseHeaders()) {
                if ("set-cookie".equalsIgnoreCase(header.name())) {
                    String name = parseSetCookieName(header.value());
                    if (!name.isEmpty()) {
                        names.add(name);
                    }
                }
            }
            for (RecordedEntry.HeaderPair header : entry.requestHeaders()) {
                if ("cookie".equalsIgnoreCase(header.name())) {
                    for (String name : parseCookieHeaderNames(header.value())) {
                        names.add(name);
                    }
                }
            }
        }
        return List.copyOf(names);
    }

    public static List<String> extractOrigins(Collection<RecordedEntry> entries) {
        LinkedHashSet<String> origins = new LinkedHashSet<>();
        if (entries == null) {
            return List.of();
        }
        for (RecordedEntry entry : entries) {
            if (!entry.origin().isEmpty()) {
                origins.add(entry.origin());
            }
            if (entry.redirectTo() != null && !entry.redirectTo().isBlank()) {
                String redirectOrigin = extractOrigin(entry.redirectTo());
                if (!redirectOrigin.isEmpty()) {
                    origins.add(redirectOrigin);
                }
            }
        }
        return List.copyOf(origins);
    }

    public static RecordedEntry redactEntry(
            RecordedEntry raw,
            int newIndex,
            Collection<String> extraSecrets,
            int maxBodyChars
    ) {
        return redactEntry(raw, newIndex, extraSecrets, Set.of(), maxBodyChars);
    }

    public static RecordedEntry redactEntry(
            RecordedEntry raw,
            int newIndex,
            Collection<String> extraSecrets,
            Collection<String> unmaskKeys,
            int maxBodyChars
    ) {
        Set<String> allowedUnmask = sanitizeUnmaskKeys(unmaskKeys);
        return redactEntryInternal(raw, newIndex, extraSecrets, allowedUnmask, maxBodyChars, null);
    }

    public static RedactionResult redactEntryWithReport(
            RecordedEntry raw,
            int newIndex,
            Collection<String> extraSecrets,
            Collection<String> unmaskKeys,
            int maxBodyChars
    ) {
        Set<String> allowedUnmask = sanitizeUnmaskKeys(unmaskKeys);
        HitCollector collector = new HitCollector();
        RecordedEntry entry = redactEntryInternal(raw, newIndex, extraSecrets, allowedUnmask, maxBodyChars, collector);
        List<RedactionField> fields = collector.toFields();
        ArrayList<String> applied = new ArrayList<>();
        for (RedactionField field : fields) {
            if (!field.mandatory() && allowedUnmask.contains(field.normalizedKey())) {
                applied.add(field.normalizedKey());
            }
        }
        return new RedactionResult(entry, fields, List.copyOf(applied));
    }

    /** 扫描一批原始录制记录，汇总实际命中脱敏规则的字段清单（区分可调整项与强制脱敏红线）。 */
    public static RedactionPreview inspectEntries(Collection<RecordedEntry> rawEntries) {
        if (rawEntries == null || rawEntries.isEmpty()) {
            return new RedactionPreview(0, 0, 0, List.of());
        }
        HitCollector collector = new HitCollector();
        int idx = 0;
        for (RecordedEntry raw : rawEntries) {
            idx++;
            redactEntryInternal(raw, idx, Set.of(), Set.of(), DEFAULT_SNAPSHOT_BODY_CHARS, collector);
        }
        List<RedactionField> fields = collector.toFields();
        int toggleable = 0;
        int mandatory = 0;
        for (RedactionField field : fields) {
            if (field.mandatory()) {
                mandatory++;
            } else {
                toggleable++;
            }
        }
        return new RedactionPreview(idx, toggleable, mandatory, fields);
    }

    private static RecordedEntry redactEntryInternal(
            RecordedEntry raw,
            int newIndex,
            Collection<String> extraSecrets,
            Set<String> unmaskKeys,
            int maxBodyChars,
            HitCollector hits
    ) {
        Set<String> secrets = cleanSecrets(extraSecrets);
        Redactor secretRedactor = Redactor.of(secrets);
        String entryId = raw.id();
        String samplePath = formatSamplePath(raw.method(), raw.path());

        String redactedUrl = redactUrl(raw.url(), secretRedactor, unmaskKeys, hits, entryId, samplePath, false);
        String redactedPath = redactPath(raw.path(), secretRedactor, null, null, null);
        String redactedRedirect = raw.redirectTo() == null
                ? null
                : redactUrl(raw.redirectTo(), secretRedactor, Set.of(), null, null, null, true);

        ArrayList<RecordedEntry.HeaderPair> reqHeaders = new ArrayList<>(raw.requestHeaders().size());
        String reqContentType = "";
        for (RecordedEntry.HeaderPair header : raw.requestHeaders()) {
            if ("content-type".equalsIgnoreCase(header.name())) {
                reqContentType = header.value();
            }
            reqHeaders.add(redactHeader(header, secretRedactor, hits, entryId, samplePath));
        }

        ArrayList<RecordedEntry.HeaderPair> respHeaders = new ArrayList<>(raw.responseHeaders().size());
        for (RecordedEntry.HeaderPair header : raw.responseHeaders()) {
            respHeaders.add(redactHeader(header, secretRedactor, hits, entryId, samplePath));
        }

        TruncatedText reqBody = redactBody(raw.requestBody(), reqContentType, false,
                raw.requestBodyTruncated(), secretRedactor, unmaskKeys, maxBodyChars, hits, entryId, samplePath);
        TruncatedText respBody = raw.binary()
                ? new TruncatedText(null, false)
                : redactBody(raw.responseBody(), raw.mimeType(), true,
                        raw.responseBodyTruncated(), secretRedactor, unmaskKeys, maxBodyChars, hits, entryId, samplePath);

        String redactedDisposition = raw.contentDisposition() == null
                ? null
                : secretRedactor.redact(raw.contentDisposition());
        String redactedError = raw.errorText() == null
                ? null
                : secretRedactor.redact(raw.errorText());

        return new RecordedEntry(
                raw.id(),
                newIndex,
                raw.startedAt(),
                raw.durationMs(),
                raw.method(),
                redactedUrl,
                raw.origin(),
                redactedPath,
                raw.resourceType(),
                raw.staticAsset(),
                raw.status(),
                raw.statusText(),
                raw.mimeType(),
                redactedRedirect,
                raw.binary(),
                redactedDisposition,
                raw.responseBytes(),
                redactedError,
                reqHeaders,
                reqBody.text(),
                raw.requestBodyTruncated() || reqBody.truncated(),
                respHeaders,
                respBody.text(),
                raw.responseBodyTruncated() || respBody.truncated());
    }

    private static String formatSamplePath(String method, String path) {
        String safePath = redactPath(path == null ? "/" : path, EMPTY_SECRET_REDACTOR, null, null, null);
        if (safePath.length() > 80) {
            safePath = safePath.substring(0, 77) + "...";
        }
        String m = (method == null || method.isBlank()) ? "GET" : method.toUpperCase(Locale.ROOT);
        return m + " " + safePath;
    }

    private static final Redactor EMPTY_SECRET_REDACTOR = Redactor.of(Set.of());

    public static String redactUrlPreview(String url) {
        return redactUrl(url, EMPTY_SECRET_REDACTOR);
    }

    public static String redactPathPreview(String path) {
        return redactPath(path, EMPTY_SECRET_REDACTOR);
    }

    public static String redactUrl(String url, Redactor secretRedactor) {
        return redactUrl(url, secretRedactor, Set.of(), null, null, null, false);
    }

    private static String redactUrl(
            String url,
            Redactor secretRedactor,
            Set<String> unmaskKeys,
            HitCollector hits,
            String entryId,
            String samplePath,
            boolean forceMandatory
    ) {
        if (url == null || url.isEmpty()) {
            return url;
        }
        String withoutFragment = url;
        String fragment = null;
        int hash = url.indexOf('#');
        if (hash >= 0) {
            withoutFragment = url.substring(0, hash);
            fragment = url.substring(hash + 1);
        }
        String basePart = withoutFragment;
        String query = null;
        int q = withoutFragment.indexOf('?');
        if (q >= 0) {
            basePart = withoutFragment.substring(0, q);
            query = withoutFragment.substring(q + 1);
        }
        StringBuilder out = new StringBuilder();
        out.append(redactPath(basePart, secretRedactor, hits, entryId, samplePath));
        if (query != null) {
            out.append('?').append(redactFormLike(
                    query, false, secretRedactor, forceMandatory ? Set.of() : unmaskKeys,
                    hits, entryId, samplePath, forceMandatory ? "HEADER" : "QUERY", forceMandatory));
        }
        if (fragment != null) {
            out.append('#').append(redactFormLike(
                    fragment, false, secretRedactor, forceMandatory ? Set.of() : unmaskKeys,
                    hits, entryId, samplePath, forceMandatory ? "HEADER" : "FRAGMENT", forceMandatory));
        }
        return out.toString();
    }

    private static String redactPath(String path, Redactor secretRedactor) {
        return redactPath(path, secretRedactor, null, null, null);
    }

    private static String redactPath(
            String path,
            Redactor secretRedactor,
            HitCollector hits,
            String entryId,
            String samplePath
    ) {
        if (path == null || path.isEmpty()) {
            return path;
        }
        Matcher matcher = PATH_SESSION_PARAM.matcher(path);
        StringBuffer sb = new StringBuffer(path.length());
        while (matcher.find()) {
            if (hits != null) {
                String paramPrefix = matcher.group(1);
                String keyName = paramPrefix.endsWith("=")
                        ? paramPrefix.substring(0, paramPrefix.length() - 1)
                        : paramPrefix;
                hits.record(keyName, keyName.toLowerCase(Locale.ROOT), true, "路径会话参数",
                        "URL_PATH", false, entryId, samplePath);
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(1) + MASK));
        }
        matcher.appendTail(sb);
        return secretRedactor.redact(sb.toString());
    }

    private static RecordedEntry.HeaderPair redactHeader(RecordedEntry.HeaderPair header, Redactor secretRedactor) {
        return redactHeader(header, secretRedactor, null, null, null);
    }

    private static RecordedEntry.HeaderPair redactHeader(
            RecordedEntry.HeaderPair header,
            Redactor secretRedactor,
            HitCollector hits,
            String entryId,
            String samplePath
    ) {
        String name = header.name();
        String lower = name.toLowerCase(Locale.ROOT);
        String value = header.value();
        if ("cookie".equals(lower)) {
            if (hits != null && value != null && !value.isBlank()) {
                hits.record("Cookie", "header:cookie", true, "认证/会话请求头", "HEADER", false, entryId, samplePath);
            }
            return new RecordedEntry.HeaderPair(name, redactCookieHeader(value));
        }
        if ("set-cookie".equals(lower)) {
            if (hits != null && value != null && !value.isBlank()) {
                hits.record("Set-Cookie", "header:set-cookie", true, "认证/会话响应头", "HEADER", false, entryId, samplePath);
            }
            return new RecordedEntry.HeaderPair(name, redactSetCookieHeader(value, secretRedactor));
        }
        if ("authorization".equals(lower) || "proxy-authorization".equals(lower)) {
            if (hits != null && value != null && !value.isBlank()) {
                hits.record(name, "header:" + lower, true, "认证请求头", "HEADER", false, entryId, samplePath);
            }
            return new RecordedEntry.HeaderPair(name, redactAuthorization(value));
        }
        if (URL_HEADERS.contains(lower)) {
            return new RecordedEntry.HeaderPair(name, redactUrl(value, secretRedactor, Set.of(), null, null, null, true));
        }
        if ("link".equals(lower)) {
            return new RecordedEntry.HeaderPair(name, redactEmbeddedUrls(LINK_TARGET, value, secretRedactor));
        }
        if ("refresh".equals(lower)) {
            return new RecordedEntry.HeaderPair(name, redactRefreshValue(value, secretRedactor));
        }
        if (isSensitiveHeader(lower)) {
            if (hits != null && value != null && !value.isEmpty()) {
                hits.record(name, "header:" + lower, true, "敏感请求/响应头", "HEADER", false, entryId, samplePath);
            }
            return new RecordedEntry.HeaderPair(name, value.isEmpty() ? "" : MASK);
        }
        return new RecordedEntry.HeaderPair(name, secretRedactor.redact(value));
    }

    /**
     * 脱敏 {@code Refresh} 头与 {@code <meta http-equiv="refresh">} 的目标 URL：
     * 兼容 {@code 0;url=...}、{@code 0; https://...}（无 {@code url=}）以及带单双引号且 URL 内含另一类引号的写法。
     */
    private static String redactRefreshValue(String value, Redactor secretRedactor) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        int sep = -1;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == ';' || c == ',') {
                sep = i;
                break;
            }
        }
        if (sep < 0) {
            return secretRedactor.redact(value);
        }
        int n = value.length();
        int pos = sep + 1;
        while (pos < n && Character.isWhitespace(value.charAt(pos))) {
            pos++;
        }
        // 可选的 url= 前缀（不区分大小写）
        if (pos + 3 <= n && value.regionMatches(true, pos, "url", 0, 3)) {
            int afterUrl = pos + 3;
            while (afterUrl < n && Character.isWhitespace(value.charAt(afterUrl))) {
                afterUrl++;
            }
            if (afterUrl < n && value.charAt(afterUrl) == '=') {
                pos = afterUrl + 1;
                while (pos < n && Character.isWhitespace(value.charAt(pos))) {
                    pos++;
                }
            }
        }
        if (pos >= n) {
            return secretRedactor.redact(value);
        }
        int urlStart = pos;
        int urlEnd = n;
        char first = value.charAt(pos);
        if (first == '"' || first == '\'') {
            urlStart = pos + 1;
            int close = value.indexOf(first, urlStart);
            urlEnd = close >= 0 ? close : n;
        }
        String prefix = secretRedactor.redact(value.substring(0, urlStart));
        String url = redactUrl(value.substring(urlStart, urlEnd), secretRedactor);
        String suffix = urlEnd < n ? secretRedactor.redact(value.substring(urlEnd)) : "";
        return prefix + url + suffix;
    }

    private static String redactEmbeddedUrls(Pattern pattern, String value, Redactor secretRedactor) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        Matcher m = pattern.matcher(value);
        StringBuilder out = new StringBuilder(value.length());
        int last = 0;
        while (m.find()) {
            int start = m.start(m.groupCount());
            int end = m.end(m.groupCount());
            out.append(secretRedactor.redact(value.substring(last, start)));
            out.append(redactUrl(value.substring(start, end), secretRedactor));
            last = end;
        }
        out.append(secretRedactor.redact(value.substring(last)));
        return out.toString();
    }

    private static String redactCookieHeader(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String[] parts = value.split(";");
        ArrayList<String> out = new ArrayList<>(parts.length);
        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq > 0) {
                out.add(trimmed.substring(0, eq).trim() + "=" + MASK);
            } else {
                out.add(MASK);
            }
        }
        return String.join("; ", out);
    }

    private static String redactSetCookieHeader(String value, Redactor secretRedactor) {
        if (value == null || value.isBlank()) {
            return "";
        }
        int semi = value.indexOf(';');
        String first = semi >= 0 ? value.substring(0, semi) : value;
        String rest = semi >= 0 ? value.substring(semi) : "";
        int eq = first.indexOf('=');
        String head;
        if (eq > 0) {
            head = first.substring(0, eq).trim() + "=" + MASK;
        } else {
            head = MASK;
        }
        if (rest.isEmpty()) {
            return head;
        }
        return head + secretRedactor.redact(rest);
    }

    private static String redactAuthorization(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String trimmed = value.trim();
        int space = trimmed.indexOf(' ');
        if (space > 0 && space <= 16) {
            String scheme = trimmed.substring(0, space);
            if (scheme.matches("[A-Za-z0-9_-]+")) {
                return scheme + " " + MASK;
            }
        }
        return MASK;
    }

    private static String parseSetCookieName(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        int semi = value.indexOf(';');
        String first = semi >= 0 ? value.substring(0, semi) : value;
        int eq = first.indexOf('=');
        if (eq <= 0) {
            return "";
        }
        return first.substring(0, eq).trim();
    }

    private static List<String> parseCookieHeaderNames(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        ArrayList<String> names = new ArrayList<>();
        for (String part : value.split(";")) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq > 0) {
                String name = trimmed.substring(0, eq).trim();
                if (!name.isEmpty()) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    private static TruncatedText redactBody(
            String body,
            String contentType,
            boolean isResponse,
            boolean alreadyTruncated,
            Redactor secretRedactor,
            Set<String> unmaskKeys,
            int maxBodyChars,
            HitCollector hits,
            String entryId,
            String samplePath
    ) {
        if (body == null) {
            return new TruncatedText(null, false);
        }
        String location = isResponse ? "RESPONSE_BODY" : "REQUEST_BODY";
        String mime = baseMime(contentType);
        String redacted;
        if ("application/json".equals(mime) || mime.endsWith("+json") || looksLikeJson(body)
                || (alreadyTruncated && looksLikeJsonStart(body))) {
            redacted = redactJsonOrFallback(body, isResponse, secretRedactor, unmaskKeys, hits, entryId, samplePath, location);
        } else if ("application/x-www-form-urlencoded".equals(mime)) {
            redacted = redactFormLike(body, isResponse, secretRedactor, unmaskKeys, hits, entryId, samplePath, location, false);
        } else if (!isResponse && mime.startsWith("multipart/")) {
            redacted = redactMultipart(body, contentType, secretRedactor, unmaskKeys, hits, entryId, samplePath);
        } else if ("text/html".equals(mime) || "application/xhtml+xml".equals(mime)) {
            redacted = redactHtml(body, secretRedactor, unmaskKeys, hits, entryId, samplePath);
        } else if ("application/xml".equals(mime) || "text/xml".equals(mime) || mime.endsWith("+xml")) {
            redacted = redactXml(body, secretRedactor, unmaskKeys, hits, entryId, samplePath);
        } else if ("application/javascript".equals(mime) || "text/javascript".equals(mime)
                || "application/x-javascript".equals(mime)) {
            redacted = secretRedactor.redact(redactJsonLikeText(
                    body, isResponse, unmaskKeys, hits, entryId, samplePath, location));
        } else {
            String temp = redactXml(body, secretRedactor, unmaskKeys, hits, entryId, samplePath);
            if (looksLikeForm(temp)) {
                temp = redactFormLike(temp, isResponse, secretRedactor, unmaskKeys, hits, entryId, samplePath, location, false);
            }
            redacted = secretRedactor.redact(temp);
        }
        if (maxBodyChars > 0 && redacted.length() > maxBodyChars) {
            return new TruncatedText(redacted.substring(0, maxBodyChars), true);
        }
        return new TruncatedText(redacted, false);
    }

    private static String redactJsonOrFallback(
            String body,
            boolean isResponse,
            Redactor secretRedactor,
            Set<String> unmaskKeys,
            HitCollector hits,
            String entryId,
            String samplePath,
            String location
    ) {
        Matcher xssi = XSSI_PREFIX.matcher(body);
        String prefix = xssi.find() ? body.substring(0, xssi.end()) : "";
        try {
            JsonNode tree = ApiJson.tree(body.substring(prefix.length()));
            JsonNode clean = redactJsonNode(tree, isResponse, false, secretRedactor, unmaskKeys, hits, entryId, samplePath, location);
            return prefix + ApiJson.write(clean);
        } catch (RuntimeException ex) {
            return secretRedactor.redact(redactJsonLikeText(body, isResponse, unmaskKeys, hits, entryId, samplePath, location));
        }
    }

    /**
     * Masks values of sensitive keys in text that is not parseable JSON (truncated JSON, JSONP, JS literals,
     * unknown prefixes) with a linear scan over comments, single/double-quoted strings, unquoted JS keys,
     * numbers and brackets; everything else is copied as-is.
     */
    static String redactJsonLikeText(String text, boolean isResponse) {
        return redactJsonLikeText(text, isResponse, Set.of(), null, null, null, null);
    }

    private static String redactJsonLikeText(
            String text,
            boolean isResponse,
            Set<String> unmaskKeys,
            HitCollector hits,
            String entryId,
            String samplePath,
            String location
    ) {
        StringBuilder out = new StringBuilder(text.length());
        ArrayList<Boolean> sensitiveScopes = new ArrayList<>();
        boolean pendingMask = false;
        String pendingMatchedKey = null;
        char prevNonSpace = '{';
        int n = text.length();
        int i = 0;
        while (i < n) {
            char c = text.charAt(i);
            boolean inSensitive = !sensitiveScopes.isEmpty() && sensitiveScopes.get(sensitiveScopes.size() - 1);
            if (c == '/' && i + 1 < n && text.charAt(i + 1) == '/') {
                int end = text.indexOf('\n', i + 2);
                int after = end < 0 ? n : end + 1;
                out.append(text, i, after);
                i = after;
                continue;
            }
            if (c == '/' && i + 1 < n && text.charAt(i + 1) == '*') {
                int end = text.indexOf("*/", i + 2);
                int after = end < 0 ? n : end + 2;
                out.append(text, i, after);
                i = after;
                continue;
            }
            if (c == '"' || c == '\'') {
                char quote = c;
                int end = i + 1;
                while (end < n && text.charAt(end) != quote) {
                    end += text.charAt(end) == '\\' ? 2 : 1;
                }
                boolean closed = end < n;
                int after = closed ? end + 1 : n;
                int look = after;
                while (look < n && Character.isWhitespace(text.charAt(look))) {
                    look++;
                }
                boolean isKey = look < n && text.charAt(look) == ':'
                        && !(look + 1 < n && text.charAt(look + 1) == ':')
                        && (prevNonSpace == '{' || prevNonSpace == ',');
                if (isKey) {
                    String key = text.substring(i + 1, Math.min(end, n));
                    boolean responseStatusCode = isResponse && "code".equalsIgnoreCase(key);
                    boolean matched = !responseStatusCode && isSensitiveKey(key);
                    pendingMatchedKey = matched ? key : null;
                    pendingMask = matched && shouldMaskKey(key, unmaskKeys);
                    out.append(text, i, after);
                } else {
                    if (pendingMatchedKey != null && hits != null) {
                        recordKeyHit(hits, pendingMatchedKey, location, false, entryId, samplePath);
                    }
                    if (pendingMask || inSensitive) {
                        out.append(quote).append(MASK);
                        if (closed) {
                            out.append(quote);
                        }
                    } else {
                        out.append(text, i, after);
                    }
                    pendingMask = false;
                    pendingMatchedKey = null;
                }
                prevNonSpace = quote;
                i = after;
            } else if ((Character.isLetter(c) || c == '_' || c == '$')
                    && (prevNonSpace == '{' || prevNonSpace == ',')) {
                int end = i + 1;
                while (end < n && (Character.isLetterOrDigit(text.charAt(end))
                        || text.charAt(end) == '_' || text.charAt(end) == '$')) {
                    end++;
                }
                int look = end;
                while (look < n && Character.isWhitespace(text.charAt(look))) {
                    look++;
                }
                if (look < n && text.charAt(look) == ':'
                        && !(look + 1 < n && text.charAt(look + 1) == ':')) {
                    String key = text.substring(i, end);
                    boolean responseStatusCode = isResponse && "code".equalsIgnoreCase(key);
                    boolean matched = !responseStatusCode && isSensitiveKey(key);
                    pendingMatchedKey = matched ? key : null;
                    pendingMask = matched && shouldMaskKey(key, unmaskKeys);
                } else {
                    pendingMask = false;
                    pendingMatchedKey = null;
                }
                out.append(text, i, end);
                prevNonSpace = text.charAt(end - 1);
                i = end;
            } else if (c == '{' || c == '[') {
                if (pendingMatchedKey != null && hits != null) {
                    recordKeyHit(hits, pendingMatchedKey, location, true, entryId, samplePath);
                }
                sensitiveScopes.add(inSensitive || pendingMask);
                pendingMask = false;
                pendingMatchedKey = null;
                out.append(c);
                prevNonSpace = c;
                i++;
            } else if (c == '}' || c == ']') {
                if (!sensitiveScopes.isEmpty()) {
                    sensitiveScopes.remove(sensitiveScopes.size() - 1);
                }
                pendingMask = false;
                pendingMatchedKey = null;
                out.append(c);
                prevNonSpace = c;
                i++;
            } else if (c == '-' || (c >= '0' && c <= '9')) {
                int end = i + 1;
                while (end < n && "0123456789.eE+-".indexOf(text.charAt(end)) >= 0) {
                    end++;
                }
                if (pendingMatchedKey != null && hits != null) {
                    recordKeyHit(hits, pendingMatchedKey, location, false, entryId, samplePath);
                }
                if (pendingMask || inSensitive) {
                    out.append('"').append(MASK).append('"');
                    prevNonSpace = '"';
                } else {
                    out.append(text, i, end);
                    prevNonSpace = text.charAt(end - 1);
                }
                pendingMask = false;
                pendingMatchedKey = null;
                i = end;
            } else {
                if (c != ':' && !Character.isWhitespace(c)) {
                    pendingMask = false;
                    pendingMatchedKey = null;
                }
                if (!Character.isWhitespace(c)) {
                    prevNonSpace = c;
                }
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static JsonNode redactJsonNode(
            JsonNode node,
            boolean isResponse,
            boolean underSensitive,
            Redactor secretRedactor,
            Set<String> unmaskKeys,
            HitCollector hits,
            String entryId,
            String samplePath,
            String location
    ) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (underSensitive && (node.isTextual() || node.isNumber())) {
            return TextNode.valueOf(MASK);
        }
        if (node.isObject()) {
            ObjectNode copy = ((ObjectNode) node).objectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                boolean responseStatusCode = isResponse && "code".equalsIgnoreCase(key);
                boolean matchedSensitive = !responseStatusCode && isSensitiveKey(key);
                if (matchedSensitive && hits != null && hasMaskableJsonValue(value)) {
                    recordKeyHit(hits, key, location, value.isContainerNode(), entryId, samplePath);
                }
                boolean maskField = matchedSensitive && shouldMaskKey(key, unmaskKeys);
                boolean sensitive = underSensitive || maskField;
                if (sensitive && !value.isNull() && !value.isContainerNode() && !value.isBoolean()) {
                    copy.set(key, TextNode.valueOf(MASK));
                } else {
                    copy.set(key, redactJsonNode(
                            value, isResponse, sensitive, secretRedactor, unmaskKeys, hits, entryId, samplePath, location));
                }
            }
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = ((ArrayNode) node).arrayNode();
            for (JsonNode item : node) {
                copy.add(redactJsonNode(
                        item, isResponse, underSensitive, secretRedactor, unmaskKeys, hits, entryId, samplePath, location));
            }
            return copy;
        }
        if (node.isTextual()) {
            return TextNode.valueOf(secretRedactor.redact(node.asText()));
        }
        return node;
    }

    private static boolean hasMaskableJsonValue(JsonNode value) {
        if (value == null || value.isNull() || value.isBoolean()) {
            return false;
        }
        if (value.isTextual() || value.isNumber()) {
            return true;
        }
        if (value.isObject()) {
            Iterator<JsonNode> it = value.elements();
            while (it.hasNext()) {
                if (hasMaskableJsonValue(it.next())) {
                    return true;
                }
            }
            return false;
        }
        if (value.isArray()) {
            for (JsonNode item : value) {
                if (hasMaskableJsonValue(item)) {
                    return true;
                }
            }
            return false;
        }
        return true;
    }

    private static String redactFormLike(String raw, Redactor secretRedactor) {
        return redactFormLike(raw, false, secretRedactor, Set.of(), null, null, null, null, false);
    }

    private static String redactFormLike(
            String raw,
            boolean isResponse,
            Redactor secretRedactor,
            Set<String> unmaskKeys,
            HitCollector hits,
            String entryId,
            String samplePath,
            String location,
            boolean forceMandatory
    ) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        String[] pairs = raw.split("&", -1);
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) {
                out.append('&');
            }
            String pair = pairs[i];
            int eq = pair.indexOf('=');
            if (eq < 0) {
                out.append(secretRedactor.redact(pair));
                continue;
            }
            String rawKey = pair.substring(0, eq);
            String rawValue = pair.substring(eq + 1);
            String decodedKey = safeUrlDecode(rawKey);
            boolean responseStatusCode = isResponse && "code".equalsIgnoreCase(decodedKey.trim());
            if (!responseStatusCode && isSensitiveKey(decodedKey) && !rawValue.isEmpty()) {
                if (hits != null) {
                    if (forceMandatory) {
                        String trimmed = decodedKey.trim();
                        hits.record(trimmed, "header:" + trimmed.toLowerCase(Locale.ROOT), true,
                                "重定向/引用头参数", location, false, entryId, samplePath);
                    } else {
                        recordKeyHit(hits, decodedKey.trim(), location, false, entryId, samplePath);
                    }
                }
                if (forceMandatory || shouldMaskKey(decodedKey, unmaskKeys)) {
                    out.append(rawKey).append('=').append(MASK);
                } else {
                    out.append(rawKey).append('=').append(secretRedactor.redact(rawValue));
                }
            } else {
                out.append(rawKey).append('=').append(secretRedactor.redact(rawValue));
            }
        }
        return out.toString();
    }

    private static String redactMultipart(
            String body,
            String contentType,
            Redactor secretRedactor,
            Set<String> unmaskKeys,
            HitCollector hits,
            String entryId,
            String samplePath
    ) {
        String boundary = extractBoundary(contentType);
        if (boundary == null || boundary.isEmpty()) {
            return secretRedactor.redact(body);
        }
        String delimiter = "--" + boundary;
        String[] parts = body.split(Pattern.quote(delimiter), -1);
        if (parts.length <= 1) {
            return secretRedactor.redact(body);
        }
        StringBuilder out = new StringBuilder(Math.min(body.length(), 4096));
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                out.append(delimiter);
            }
            String part = parts[i];
            if (part.isEmpty() || part.startsWith("--")) {
                out.append(part);
                continue;
            }
            String sep = "\r\n\r\n";
            int headerEnd = part.indexOf(sep);
            if (headerEnd < 0) {
                sep = "\n\n";
                headerEnd = part.indexOf(sep);
            }
            if (headerEnd < 0) {
                out.append(secretRedactor.redact(part));
                continue;
            }
            String headers = part.substring(0, headerEnd);
            String payload = part.substring(headerEnd + sep.length());
            String lineBreak = payload.endsWith("\r\n") ? "\r\n" : (payload.endsWith("\n") ? "\n" : "");
            String content = lineBreak.isEmpty() ? payload : payload.substring(0, payload.length() - lineBreak.length());
            String lowerHeaders = headers.toLowerCase(Locale.ROOT);
            boolean hasFilename = lowerHeaders.contains("filename=");
            String fieldName = extractDispositionName(headers);

            out.append(secretRedactor.redact(headers)).append(sep);
            if (hasFilename) {
                out.append("[BINARY FILE CONTENT OMITTED, ").append(content.length()).append(" chars]");
            } else if (fieldName != null && isSensitiveKey(fieldName) && !content.isEmpty()) {
                if (hits != null) {
                    recordKeyHit(hits, fieldName.trim(), "REQUEST_BODY", false, entryId, samplePath);
                }
                if (shouldMaskKey(fieldName, unmaskKeys)) {
                    out.append(MASK);
                } else {
                    out.append(secretRedactor.redact(content));
                }
            } else {
                out.append(secretRedactor.redact(content));
            }
            out.append(lineBreak);
        }
        return out.toString();
    }

    private static String redactHtml(
            String body,
            Redactor secretRedactor,
            Set<String> unmaskKeys,
            HitCollector hits,
            String entryId,
            String samplePath
    ) {
        Matcher m = HTML_SENSITIVE_INPUT.matcher(body);
        StringBuilder out = new StringBuilder(body.length());
        while (m.find()) {
            String attrs = m.group(1);
            String name = firstGroup(HTML_ATTR_NAME, attrs);
            String type = firstGroup(HTML_ATTR_TYPE, attrs);
            boolean isPasswordInput = type != null && "password".equalsIgnoreCase(type);
            boolean sensitiveName = name != null && isSensitiveKey(name);
            boolean hasValueAttr = HTML_ATTR_VALUE.matcher(attrs).find();
            if (isPasswordInput) {
                if (hits != null && hasValueAttr) {
                    String displayKey = (name != null && !name.isBlank()) ? name.trim() : "input[type=password]";
                    hits.record(displayKey, "html:password:" + displayKey.toLowerCase(Locale.ROOT),
                            true, "密码输入框（红线）", "HTML", false, entryId, samplePath);
                }
                String maskedAttrs = HTML_ATTR_VALUE.matcher(attrs).replaceAll("$1\"" + MASK + "\"");
                m.appendReplacement(out, Matcher.quoteReplacement("<input" + maskedAttrs + ">"));
            } else if (sensitiveName) {
                if (hits != null && hasValueAttr) {
                    recordKeyHit(hits, name.trim(), "HTML", false, entryId, samplePath);
                }
                if (shouldMaskKey(name, unmaskKeys)) {
                    String maskedAttrs = HTML_ATTR_VALUE.matcher(attrs).replaceAll("$1\"" + MASK + "\"");
                    m.appendReplacement(out, Matcher.quoteReplacement("<input" + maskedAttrs + ">"));
                } else {
                    m.appendReplacement(out, Matcher.quoteReplacement(m.group(0)));
                }
            } else {
                m.appendReplacement(out, Matcher.quoteReplacement(m.group(0)));
            }
        }
        m.appendTail(out);
        Matcher meta = HTML_META.matcher(out.toString());
        StringBuilder metaOut = new StringBuilder(out.length());
        while (meta.find()) {
            String attrs = meta.group(1);
            String name = firstGroup(HTML_ATTR_NAME, attrs);
            String property = firstGroup(HTML_ATTR_PROPERTY, attrs);
            String httpEquiv = firstGroup(HTML_ATTR_HTTP_EQUIV, attrs);
            String matchedMetaKey = (name != null && isSensitiveKey(name))
                    ? name.trim()
                    : ((property != null && isSensitiveKey(property)) ? property.trim() : null);
            if (matchedMetaKey != null) {
                if (hits != null && HTML_ATTR_CONTENT.matcher(attrs).find()) {
                    recordKeyHit(hits, matchedMetaKey, "HTML", false, entryId, samplePath);
                }
                if (shouldMaskKey(matchedMetaKey, unmaskKeys)) {
                    String maskedAttrs = HTML_ATTR_CONTENT.matcher(attrs).replaceAll("$1\"" + MASK + "\"");
                    meta.appendReplacement(metaOut, Matcher.quoteReplacement("<meta" + maskedAttrs + ">"));
                } else {
                    meta.appendReplacement(metaOut, Matcher.quoteReplacement(meta.group(0)));
                }
            } else if ("refresh".equalsIgnoreCase(httpEquiv)) {
                String maskedAttrs = redactMetaRefreshContent(attrs, secretRedactor);
                meta.appendReplacement(metaOut, Matcher.quoteReplacement("<meta" + maskedAttrs + ">"));
            } else {
                meta.appendReplacement(metaOut, Matcher.quoteReplacement(meta.group(0)));
            }
        }
        meta.appendTail(metaOut);
        return secretRedactor.redact(metaOut.toString());
    }

    private static String redactMetaRefreshContent(String attrs, Redactor secretRedactor) {
        Matcher content = HTML_ATTR_CONTENT_VALUE.matcher(attrs);
        StringBuilder out = new StringBuilder(attrs.length());
        while (content.find()) {
            String prefix = content.group(1);
            String doubleQuoted = content.group(2);
            String singleQuoted = content.group(3);
            String unquoted = content.group(4);
            String replacement;
            if (doubleQuoted != null) {
                replacement = prefix + "\"" + redactRefreshValue(doubleQuoted, secretRedactor) + "\"";
            } else if (singleQuoted != null) {
                replacement = prefix + "'" + redactRefreshValue(singleQuoted, secretRedactor) + "'";
            } else {
                replacement = prefix + redactRefreshValue(unquoted, secretRedactor);
            }
            content.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        content.appendTail(out);
        return out.toString();
    }

    private static String redactXml(
            String body,
            Redactor secretRedactor,
            Set<String> unmaskKeys,
            HitCollector hits,
            String entryId,
            String samplePath
    ) {
        Matcher m = XML_SENSITIVE_TAG.matcher(body);
        StringBuilder out = new StringBuilder(body.length());
        while (m.find()) {
            String tagName = m.group(1);
            String attrs = m.group(2);
            String inner = m.group(3);
            if (hits != null) {
                recordKeyHit(hits, tagName, "XML", false, entryId, samplePath);
            }
            if (shouldMaskKey(tagName, unmaskKeys)) {
                m.appendReplacement(out, Matcher.quoteReplacement("<" + tagName + attrs + ">" + MASK + "</" + tagName + ">"));
            } else {
                m.appendReplacement(out, Matcher.quoteReplacement("<" + tagName + attrs + ">" + inner + "</" + tagName + ">"));
            }
        }
        m.appendTail(out);
        return secretRedactor.redact(out.toString());
    }

    private static void recordKeyHit(
            HitCollector hits,
            String rawKey,
            String location,
            boolean nestedContainer,
            String entryId,
            String samplePath
    ) {
        if (hits == null || rawKey == null || rawKey.isBlank()) {
            return;
        }
        String trimmed = rawKey.trim();
        String normalized = trimmed.toLowerCase(Locale.ROOT);
        boolean mandatory = isMandatoryKey(trimmed);
        hits.record(trimmed, normalized, mandatory, reasonForKey(trimmed, mandatory),
                location, nestedContainer, entryId, samplePath);
    }

    private static boolean shouldMaskKey(String key, Set<String> unmaskKeys) {
        if (isMandatoryKey(key)) {
            return true;
        }
        if (unmaskKeys == null || unmaskKeys.isEmpty() || key == null) {
            return true;
        }
        return !unmaskKeys.contains(key.trim().toLowerCase(Locale.ROOT));
    }

    private static String reasonForKey(String key, boolean mandatory) {
        if (mandatory) {
            return "强凭据红线";
        }
        String lower = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
        if (SENSITIVE_EXACT_KEYS.contains(lower)) {
            return "精确敏感键名";
        }
        for (String part : SENSITIVE_KEY_PARTS) {
            if (lower.contains(part)) {
                return "命中关键词 " + part;
            }
        }
        return "敏感字段规则";
    }

    public static boolean isMandatoryKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        String lower = key.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("header:") || lower.startsWith("html:") || lower.startsWith(";")) {
            return true;
        }
        for (String part : MANDATORY_KEY_PARTS) {
            if (lower.contains(part)) {
                return true;
            }
        }
        return false;
    }

    /** 校验快照创建请求传入的 {@code unmaskKeys}：拒绝超限或试图放行强制脱敏红线的字段。 */
    public static List<String> validateUnmaskKeys(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        ArrayList<String> forbidden = new ArrayList<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) {
                continue;
            }
            String trimmed = item.trim();
            if (trimmed.length() > MAX_UNMASK_KEY_LENGTH) {
                throw new IllegalArgumentException("放行字段名过长（上限 " + MAX_UNMASK_KEY_LENGTH + " 字符）。");
            }
            if (isMandatoryKey(trimmed)) {
                forbidden.add(trimmed);
                continue;
            }
            normalized.add(trimmed.toLowerCase(Locale.ROOT));
            if (normalized.size() > MAX_UNMASK_KEYS) {
                throw new IllegalArgumentException("放行字段数量不能超过 " + MAX_UNMASK_KEYS + " 个。");
            }
        }
        if (!forbidden.isEmpty()) {
            throw new IllegalArgumentException("以下字段属于强制脱敏红线，不能放行：" + String.join("、", forbidden));
        }
        return List.copyOf(normalized);
    }

    /** 预览查询时的安全清理版本：静默丢弃空白、超长或属于强制脱敏红线的字段。 */
    public static Set<String> sanitizeUnmaskKeys(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> cleaned = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) {
                continue;
            }
            String trimmed = item.trim();
            if (trimmed.length() > MAX_UNMASK_KEY_LENGTH || isMandatoryKey(trimmed)) {
                continue;
            }
            cleaned.add(trimmed.toLowerCase(Locale.ROOT));
            if (cleaned.size() >= MAX_UNMASK_KEYS) {
                break;
            }
        }
        return Set.copyOf(cleaned);
    }

    private static String extractBoundary(String contentType) {
        if (contentType == null) {
            return null;
        }
        for (String param : contentType.split(";")) {
            String trimmed = param.trim();
            if (trimmed.toLowerCase(Locale.ROOT).startsWith("boundary=")) {
                String value = trimmed.substring("boundary=".length()).trim();
                if (value.startsWith("\"") && value.endsWith("\"") && value.length() >= 2) {
                    value = value.substring(1, value.length() - 1);
                }
                return value;
            }
        }
        return null;
    }

    private static String extractDispositionName(String headers) {
        Matcher m = Pattern.compile("(?i)\\bname\\s*=\\s*\"([^\"]+)\"").matcher(headers);
        return m.find() ? m.group(1) : null;
    }

    private static String firstGroup(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        if (!m.find()) {
            return null;
        }
        for (int i = 1; i <= m.groupCount(); i++) {
            if (m.group(i) != null) {
                return m.group(i);
            }
        }
        return null;
    }

    private static String stripXssi(String body) {
        Matcher xssi = XSSI_PREFIX.matcher(body);
        return xssi.find() ? body.substring(xssi.end()) : body;
    }

    private static boolean looksLikeJson(String body) {
        String trimmed = stripXssi(body).trim();
        return (trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]"));
    }

    private static boolean looksLikeJsonStart(String body) {
        String trimmed = stripXssi(body).trim();
        return trimmed.startsWith("{") || trimmed.startsWith("[");
    }

    private static boolean looksLikeForm(String body) {
        if (body.isEmpty() || body.contains("\n") || body.contains("<")) {
            return false;
        }
        return body.contains("=");
    }

    static boolean isSensitiveHeader(String lowerName) {
        if (SENSITIVE_HEADERS.contains(lowerName)) {
            return true;
        }
        for (String part : SENSITIVE_KEY_PARTS) {
            if (lowerName.contains(part)) {
                return true;
            }
        }
        return false;
    }

    static boolean isSensitiveKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        String lower = key.trim().toLowerCase(Locale.ROOT);
        if (SENSITIVE_EXACT_KEYS.contains(lower)) {
            return true;
        }
        for (String part : SENSITIVE_KEY_PARTS) {
            if (lower.contains(part)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> cleanSecrets(Collection<String> extraSecrets) {
        if (extraSecrets == null || extraSecrets.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> cleaned = new LinkedHashSet<>();
        for (String secret : extraSecrets) {
            if (secret != null && !secret.isBlank()) {
                cleaned.add(secret.trim());
            }
        }
        return cleaned;
    }

    private static String baseMime(String contentType) {
        if (contentType == null) {
            return "";
        }
        int semi = contentType.indexOf(';');
        String base = semi >= 0 ? contentType.substring(0, semi) : contentType;
        return base.trim().toLowerCase(Locale.ROOT);
    }

    private static String safeUrlDecode(String raw) {
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return raw;
        }
    }

    private record TruncatedText(String text, boolean truncated) {
    }

    public record RedactionField(
            String key,
            String normalizedKey,
            boolean mandatory,
            String reason,
            int hitCount,
            int entryCount,
            boolean nestedContainer,
            List<String> locations,
            List<String> samplePaths
    ) {
    }

    public record RedactionResult(
            RecordedEntry entry,
            List<RedactionField> fields,
            List<String> appliedUnmaskKeys
    ) {
    }

    public record RedactionPreview(
            int entryCount,
            int toggleableCount,
            int mandatoryCount,
            List<RedactionField> fields
    ) {
    }

    private static final class HitCollector {
        private final LinkedHashMap<String, HitAcc> byKey = new LinkedHashMap<>();

        void record(
                String displayKey,
                String normalizedKey,
                boolean mandatory,
                String reason,
                String location,
                boolean nestedContainer,
                String entryId,
                String samplePath
        ) {
            if (normalizedKey == null || normalizedKey.isBlank()) {
                return;
            }
            HitAcc acc = byKey.computeIfAbsent(
                    normalizedKey,
                    k -> new HitAcc(displayKey, normalizedKey, mandatory, reason));
            acc.mandatory = acc.mandatory || mandatory;
            if (acc.mandatory && !"认证/会话请求头".equals(acc.reason) && !"认证/会话响应头".equals(acc.reason)
                    && !"认证请求头".equals(acc.reason) && !"敏感请求/响应头".equals(acc.reason)
                    && !"路径会话参数".equals(acc.reason) && !"密码输入框（红线）".equals(acc.reason)) {
                acc.reason = "强凭据红线";
            }
            acc.hitCount++;
            if (nestedContainer) {
                acc.nestedContainer = true;
            }
            if (location != null && !location.isBlank()) {
                acc.locations.add(location);
            }
            if (entryId != null && !entryId.isBlank()) {
                acc.entryIds.add(entryId);
            }
            if (samplePath != null && !samplePath.isBlank() && acc.samplePaths.size() < MAX_SAMPLE_PATHS) {
                acc.samplePaths.add(samplePath);
            }
        }

        List<RedactionField> toFields() {
            ArrayList<HitAcc> list = new ArrayList<>(byKey.values());
            list.sort(Comparator
                    .comparing((HitAcc a) -> a.mandatory)
                    .thenComparing(Comparator.comparingInt((HitAcc a) -> a.entryIds.size()).reversed())
                    .thenComparing(Comparator.comparingInt((HitAcc a) -> a.hitCount).reversed())
                    .thenComparing(a -> a.normalizedKey));
            ArrayList<RedactionField> out = new ArrayList<>(list.size());
            for (HitAcc acc : list) {
                out.add(new RedactionField(
                        acc.displayKey,
                        acc.normalizedKey,
                        acc.mandatory,
                        acc.reason,
                        acc.hitCount,
                        acc.entryIds.size(),
                        acc.nestedContainer,
                        List.copyOf(acc.locations),
                        List.copyOf(acc.samplePaths)));
            }
            return List.copyOf(out);
        }
    }

    private static final class HitAcc {
        final String displayKey;
        final String normalizedKey;
        boolean mandatory;
        String reason;
        int hitCount;
        boolean nestedContainer;
        final LinkedHashSet<String> locations = new LinkedHashSet<>();
        final LinkedHashSet<String> entryIds = new LinkedHashSet<>();
        final LinkedHashSet<String> samplePaths = new LinkedHashSet<>();

        HitAcc(String displayKey, String normalizedKey, boolean mandatory, String reason) {
            this.displayKey = displayKey;
            this.normalizedKey = normalizedKey;
            this.mandatory = mandatory;
            this.reason = reason;
        }
    }
}
