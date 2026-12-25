package dev.hermit.common.validate;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import dev.hermit.common.model.Action;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.model.FlowSteps;
import dev.hermit.common.model.Step;
import dev.hermit.common.version.SemVer;

/**
 * 文件入参（{@code type: file}）、request 的 {@code multipart} 和 {@code download} 从 1.8.0 起可以保存；
 * {@code body_file}、{@code input_files} 和 {@code download.fallback_text_types} 从 1.16.0 起可以保存；
 * {@code download.from_json}、{@code filename_json} 和 {@code content_type_json} 从 1.17.0 起可以保存。
 * 文件本身放在 Crab 的暂存区，规则和调用方之间只传 fileId。
 */
public final class FileTransfers {

    public static final SemVer MIN_CRAB_VERSION = SemVer.parse("1.8.0");
    public static final SemVer V1_16 = SemVer.parse("1.16.0");
    public static final SemVer V1_17 = SemVer.parse("1.17.0");
    public static final SemVer V1_20 = SemVer.parse("1.20.0");
    public static final String PARAM_TYPE = dev.hermit.common.model.ParamSpec.FILE_TYPE;
    public static final String INPUT_FILES_VAR = "input_files";
    public static final Set<String> INPUT_FILE_FIELDS = Set.of("id", "name", "size", "mime", "sha256");
    public static final Set<String> PART_KEYS = Set.of("file", "filename", "content_type", "offset", "length");
    public static final Set<String> BODY_FILE_KEYS = Set.of("file", "content_type", "offset", "length");
    public static final Set<String> DOWNLOAD_KEYS = Set.of(
            "filename", "fallback_text_types", "from_json", "filename_json", "content_type_json");
    private static final Pattern MIME_PATTERN = Pattern.compile(
            "^[a-z0-9!#$&^_.+-]+/(?:\\*|[a-z0-9!#$&^_.+-]+)$");

    public static final String FILE_PARAM_VERSION = "使用 type: file 的入参时 min_crab_version 必须不低于 1.8.0";
    public static final String MULTIPART_VERSION = "使用 multipart 时 min_crab_version 必须不低于 1.8.0";
    public static final String DOWNLOAD_VERSION = "使用 download 时 min_crab_version 必须不低于 1.8.0";
    public static final String BODY_FILE_VERSION = "使用 body_file 时 min_crab_version 必须不低于 1.16.0";
    public static final String INPUT_FILES_VERSION = "使用 input_files 时 min_crab_version 必须不低于 1.16.0";
    public static final String FALLBACK_TEXT_TYPES_VERSION =
            "使用 download.fallback_text_types 时 min_crab_version 必须不低于 1.16.0";
    public static final String FROM_JSON_VERSION =
            "使用 download.from_json 时 min_crab_version 必须不低于 1.17.0";
    public static final String FILE_SLICE_VERSION =
            "使用 body_file/multipart 分片（offset/length）或 hermit.fileSliceHash 时 min_crab_version 必须不低于 1.20.0";
    public static final String FILE_SLICE_AUTH =
            "登录步骤和 auth.exchange 不支持 hermit.fileSliceHash，只能写在能力的步骤里";
    public static final String EXCLUSIVE = "multipart 与 body、form、json 互斥";
    public static final String BODY_FILE_EXCLUSIVE = "body_file 与 body、form、json、multipart 互斥";
    public static final String MULTIPART_TYPE = "multipart 必须是「字段名: 值」的映射";
    public static final String BODY_FILE_TYPE =
            "body_file 必须是字符串（渲染出 fileId），或带 file 的映射（可选 content_type、offset、length；offset 须为非负整数或模板，length 须为正整数或模板）";
    public static final String PART_TYPE =
            "multipart 的字段要么是文本，要么是带 file 的映射（可选 filename、content_type、offset、length；offset 须为非负整数或模板，length 须为正整数或模板）";
    public static final String DOWNLOAD_TYPE =
            "download 只能是 true、false，或只带 filename、fallback_text_types、from_json、filename_json、content_type_json 的映射";
    public static final String FALLBACK_TEXT_TYPES_TYPE =
            "download.fallback_text_types 必须是非空 MIME 类型列表（如 application/json、text/html 或 text/*）";
    public static final String FROM_JSON_PATH_TYPE =
            "必须是以 $ 开头的确定性 JSON 路径（支持 .field、['field'] 和 [0]，不支持通配符、.. 或过滤表达式）";
    public static final String FROM_JSON_META_REQUIRES_SOURCE =
            "download.filename_json 和 download.content_type_json 只能与 download.from_json 一起使用";
    public static final String FROM_JSON_EXCLUSIVE =
            "download.from_json 与 download.fallback_text_types 不能同时使用（from_json 已保留紧凑 JSON 并在非 JSON 响应时自动回退为文本）";
    public static final String AUTH_STEPS = "登录步骤和 alive_check 不支持 multipart、body_file 和 download，只能写在能力的步骤里";
    public static final String MCP_DRIVER = "driver: mcp 的规则包不支持 type: file、multipart、body_file、input_files 和 download";
    public static final String INPUT_FILES_AUTH = "input_files 只能在能力步骤和返回值里使用";
    public static final String INPUT_FILES_SYNTAX =
            "input_files 要写成 input_files.<文件参数名> 或 input_files.<文件参数名>.<字段>（字段仅限 id、name、size、mime、sha256）";

    /** 追加在文件入参的说明后面，Agent 从工具参数说明里读到。 */
    public static final String PARAM_HINT = dev.hermit.common.model.ParamSpec.FILE_HINT;

    private FileTransfers() {
    }

    public static boolean validBodyFile(Object value) {
        if (value instanceof String text) {
            return !text.isBlank();
        }
        if (value instanceof Map<?, ?> map) {
            return map.get("file") instanceof String text && !text.isBlank()
                    && BODY_FILE_KEYS.containsAll(map.keySet())
                    && (map.get("content_type") == null || map.get("content_type") instanceof String)
                    && validSliceBound(map.get("offset"), true)
                    && validSliceBound(map.get("length"), false);
        }
        return false;
    }

    public static boolean validSliceBound(Object value, boolean allowZero) {
        if (value == null) {
            return true;
        }
        if (value instanceof Integer || value instanceof Long) {
            long n = ((Number) value).longValue();
            return allowZero ? n >= 0L : n >= 1L;
        }
        if (value instanceof String text) {
            String trimmed = text.trim();
            if (trimmed.isEmpty()) {
                return false;
            }
            if (trimmed.contains("{{")) {
                return true;
            }
            try {
                long n = Long.parseLong(trimmed);
                return allowZero ? n >= 0L : n >= 1L;
            } catch (NumberFormatException ex) {
                return false;
            }
        }
        return false;
    }

    public static boolean usesFileSlice(Map<?, ?> request) {
        if (request == null) {
            return false;
        }
        if (request.get("body_file") instanceof Map<?, ?> bodyFile
                && (bodyFile.get("offset") != null || bodyFile.get("length") != null)) {
            return true;
        }
        if (request.get("multipart") instanceof Map<?, ?> parts) {
            for (Object value : parts.values()) {
                if (value instanceof Map<?, ?> part
                        && (part.get("offset") != null || part.get("length") != null)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean validFallbackTextTypes(Object value) {
        if (!(value instanceof List<?> list) || list.isEmpty()) {
            return false;
        }
        for (Object item : list) {
            if (!(item instanceof String text) || !validMimePattern(text)) {
                return false;
            }
        }
        return true;
    }

    public static boolean validMimePattern(String value) {
        if (value == null) {
            return false;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return MIME_PATTERN.matcher(normalized).matches();
    }

    public static boolean validJsonFilePath(Object value) {
        return value instanceof String text && JsonFilePath.parse(text) != null;
    }

    public static boolean hasFallbackTextTypes(Object download) {
        return download instanceof Map<?, ?> options && options.get("fallback_text_types") != null;
    }

    public static boolean hasFromJson(Object download) {
        return download instanceof Map<?, ?> options && options.get("from_json") != null;
    }

    public static boolean usesV17Download(Object download) {
        return download instanceof Map<?, ?> options
                && (options.get("from_json") != null
                || options.get("filename_json") != null
                || options.get("content_type_json") != null);
    }

    /**
     * 1.16.0 之前 {@code input_files} 只是普通变量名。声明更低版本、并且自己写过这个变量的旧包继续按普通变量处理，
     * 升级 Crab 后照常载入；声明 1.16.0 及以上的包里它是只读的文件元数据。
     */
    public static boolean legacyInputFilesVariable(ConchDoc doc) {
        if (doc == null || doc.minCrabVersion() == null || doc.minCrabVersion().compareTo(V1_16) >= 0) {
            return false;
        }
        if (doc.auth() != null
                && (writesInputFiles(doc.auth().steps()) || writesInputFiles(doc.auth().exchange()))) {
            return true;
        }
        for (Action action : doc.actions().values()) {
            if (writesInputFiles(action.steps())) {
                return true;
            }
        }
        return false;
    }

    private static boolean writesInputFiles(List<Step> steps) {
        if (steps == null) {
            return false;
        }
        for (Step step : FlowSteps.flat(steps)) {
            Map<String, Object> def = step.def();
            if (def == null) {
                continue;
            }
            switch (step.type()) {
                case "extract", "set" -> {
                    if (def.containsKey(INPUT_FILES_VAR)) {
                        return true;
                    }
                }
                case "script", "ask" -> {
                    if (INPUT_FILES_VAR.equals(def.get("into"))) {
                        return true;
                    }
                }
                case "repeat" -> {
                    if (def.get("collect") instanceof Map<?, ?> collect && collect.containsKey(INPUT_FILES_VAR)) {
                        return true;
                    }
                }
                default -> {
                }
            }
        }
        return false;
    }
}
