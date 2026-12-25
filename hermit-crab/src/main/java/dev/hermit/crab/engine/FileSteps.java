package dev.hermit.crab.engine;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.AbstractHttpEntity;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.http.UrlComponents;
import dev.hermit.common.validate.FileTransfers;
import dev.hermit.crab.files.FileScope;
import dev.hermit.crab.files.FileStage;
import dev.hermit.crab.files.FileStageException;
import dev.hermit.crab.files.StagedFile;

/** request 步骤里和文件有关的事：把暂存区的文件组装成 multipart 或原始二进制 body_file，把响应正文存进暂存区。 */
final class FileSteps {
    static final String NO_SCOPE = "这次请求不在能力调用里，不能传文件（测试登录和保活请求不支持 multipart、body_file 和 download）";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern STAR = Pattern.compile("filename\\*\\s*=\\s*\"?([^'\";]*)'[^']*'([^;\"]+)\"?", Pattern.CASE_INSENSITIVE);
    private static final Pattern QUOTED = Pattern.compile("filename\\s*=\\s*\"([^\"]*)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern BARE = Pattern.compile("filename\\s*=\\s*([^;\"]+)", Pattern.CASE_INSENSITIVE);
    private static final Charset GBK = Charset.forName("GBK");

    private FileSteps() {
    }

    /** {@code entity} 按确切长度流式写出；{@code wire} 是写进追踪的请求体摘要，没有文件内容。 */
    record Multipart(HttpEntity entity, String contentType, String wire) {
    }

    /** {@code body_file} 原始二进制流式上传。 */
    record BodyFile(HttpEntity entity, String contentType, String wire) {
    }

    static boolean downloads(Map<String, Object> spec) {
        Object download = spec.get("download");
        return Boolean.TRUE.equals(download) || download instanceof Map<?, ?>;
    }

    static List<String> fallbackTextTypes(Map<String, Object> spec) {
        if (!(spec.get("download") instanceof Map<?, ?> options)) {
            return List.of();
        }
        Object raw = options.get("fallback_text_types");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        ArrayList<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof String text && !text.isBlank()) {
                out.add(text.trim().toLowerCase(java.util.Locale.ROOT));
            }
        }
        return List.copyOf(out);
    }

    static JsonDownloadStream.Config jsonDownload(Map<String, Object> spec) {
        if (!(spec.get("download") instanceof Map<?, ?> options)) {
            return null;
        }
        Object rawFrom = options.get("from_json");
        if (!(rawFrom instanceof String fromText) || fromText.isBlank()) {
            return null;
        }
        dev.hermit.common.validate.JsonFilePath fromPath = dev.hermit.common.validate.JsonFilePath.parse(fromText);
        if (fromPath == null) {
            throw new RuleProblem(
                    ErrorCode.RULE_MISMATCH, "download.from_json " + FileTransfers.FROM_JSON_PATH_TYPE, null, null, null);
        }
        dev.hermit.common.validate.JsonFilePath filenamePath = parseOptionalJsonPath(
                options.get("filename_json"), "download.filename_json");
        dev.hermit.common.validate.JsonFilePath contentTypePath = parseOptionalJsonPath(
                options.get("content_type_json"), "download.content_type_json");
        return new JsonDownloadStream.Config(fromPath, filenamePath, contentTypePath);
    }

    private static dev.hermit.common.validate.JsonFilePath parseOptionalJsonPath(Object raw, String field) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof String text)) {
            throw new RuleProblem(ErrorCode.RULE_MISMATCH, field + " " + FileTransfers.FROM_JSON_PATH_TYPE, null, null, null);
        }
        if (text.isBlank()) {
            return null;
        }
        dev.hermit.common.validate.JsonFilePath parsed = dev.hermit.common.validate.JsonFilePath.parse(text);
        if (parsed == null) {
            throw new RuleProblem(ErrorCode.RULE_MISMATCH, field + " " + FileTransfers.FROM_JSON_PATH_TYPE, null, null, null);
        }
        return parsed;
    }

    /**
     * 2xx 响应若没有 {@code Content-Disposition: attachment} 且 {@code Content-Type} 命中
     * {@code download.fallback_text_types}，则不写进暂存区，改按普通文本读取（供 expired_when 与 business_error 使用）。
     */
    static boolean shouldFallbackToText(List<String> fallbackTypes, String contentDisposition, String contentType) {
        if (fallbackTypes == null || fallbackTypes.isEmpty()) {
            return false;
        }
        if (contentDisposition != null && contentDisposition.toLowerCase(java.util.Locale.ROOT).contains("attachment")) {
            return false;
        }
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        String base = contentType;
        int semi = base.indexOf(';');
        if (semi >= 0) {
            base = base.substring(0, semi);
        }
        base = base.trim().toLowerCase(java.util.Locale.ROOT);
        if (base.isEmpty()) {
            return false;
        }
        for (String pattern : fallbackTypes) {
            if (pattern.equals(base)) {
                return true;
            }
            if (pattern.endsWith("/*")) {
                String prefix = pattern.substring(0, pattern.length() - 1);
                if (base.startsWith(prefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    static Map<String, Object> inputFileMetadata(StagedFile file) {
        LinkedHashMap<String, Object> meta = new LinkedHashMap<>();
        meta.put("id", file.fileId());
        meta.put("name", file.name());
        meta.put("size", file.size());
        meta.put("mime", file.mime());
        meta.put("sha256", file.sha256());
        return java.util.Collections.unmodifiableMap(meta);
    }

    static BodyFile bodyFile(Object spec) {
        String fileId;
        String overrideType = null;
        Object rawOffset = null;
        Object rawLength = null;
        if (spec instanceof String text) {
            fileId = text;
        } else if (spec instanceof Map<?, ?> map) {
            Object raw = map.get("file");
            fileId = raw instanceof String text ? text : null;
            if (map.get("content_type") instanceof String given && !given.isBlank()) {
                overrideType = given;
            }
            rawOffset = map.get("offset");
            rawLength = map.get("length");
        } else {
            throw new RuleProblem(ErrorCode.RULE_MISMATCH, FileTransfers.BODY_FILE_TYPE, null, null, null);
        }
        if (fileId == null || fileId.isBlank()) {
            throw new RuleProblem(ErrorCode.RULE_MISMATCH, "body_file 没有渲染出 fileId", null, null, null);
        }
        FileScope current = scope();
        StagedFile file;
        try {
            file = current.require(fileId);
            if (!Files.isRegularFile(file.path())) {
                throw new FileStageException(FileStage.MISSING);
            }
        } catch (FileStageException ex) {
            throw new RuleProblem(ErrorCode.INVALID_INPUT, ex.getMessage(), null, null, null);
        }
        Slice slice = resolveSlice(file, rawOffset, rawLength, "body_file");
        String type = overrideType != null ? oneLine(overrideType) : file.mime();
        String wire = slice.partial()
                ? "<原始文件 " + file.name() + "，分片 " + slice.offset() + ".." + (slice.offset() + slice.length())
                        + "（" + slice.length() + " / " + file.size() + " 字节），" + type + "，sha256 " + file.sha256() + ">"
                : "<原始文件 " + file.name() + "，" + file.size() + " 字节，" + type + "，sha256 " + file.sha256() + ">";
        return new BodyFile(
                new MultipartEntity(List.of(new FileSegment(current.stage(), file, slice.offset(), slice.length())), slice.length()),
                type,
                wire);
    }

    static FileScope scope() {
        FileScope scope = FileScope.current();
        if (scope == null) {
            throw new RuleProblem(ErrorCode.RULE_MISMATCH, NO_SCOPE, null, null, null);
        }
        return scope;
    }

    static Multipart multipart(Object spec, Charset charset) {
        if (!(spec instanceof Map<?, ?> parts) || parts.isEmpty()) {
            throw new RuleProblem(ErrorCode.RULE_MISMATCH, FileTransfers.MULTIPART_TYPE, null, null, null);
        }
        byte[] seed = new byte[16];
        RANDOM.nextBytes(seed);
        String boundary = "----HermitCrab" + HexFormat.of().formatHex(seed);
        ArrayList<Segment> segments = new ArrayList<>();
        ByteArrayOutputStream pending = new ByteArrayOutputStream();
        ArrayList<String> summary = new ArrayList<>();
        for (Map.Entry<?, ?> part : parts.entrySet()) {
            String field = String.valueOf(part.getKey());
            Object value = part.getValue();
            if (value == null) {
                continue;
            }
            ascii(pending, "--" + boundary + "\r\n");
            if (value instanceof Map<?, ?> filePart) {
                Object id = filePart.get("file");
                if (!(id instanceof String fileId) || fileId.isBlank()) {
                    throw new RuleProblem(
                            ErrorCode.RULE_MISMATCH, "multipart." + field + ".file 没有渲染出 fileId", null, null, null);
                }
                FileScope current = scope();
                StagedFile file;
                try {
                    file = current.require(fileId);
                    if (!Files.isRegularFile(file.path())) {
                        throw new FileStageException(FileStage.MISSING);
                    }
                } catch (FileStageException ex) {
                    throw new RuleProblem(ErrorCode.INVALID_INPUT, ex.getMessage(), null, null, null);
                }
                Slice slice = resolveSlice(file, filePart.get("offset"), filePart.get("length"), "multipart." + field);
                String name = filePart.get("filename") instanceof String given && !given.isBlank()
                        ? given
                        : file.name();
                String type = filePart.get("content_type") instanceof String given && !given.isBlank()
                        ? given
                        : file.mime();
                ascii(pending, "Content-Disposition: form-data; name=\"");
                text(pending, quote(field), charset, field);
                ascii(pending, "\"; filename=\"");
                text(pending, quote(name), charset, field);
                ascii(pending, "\"\r\nContent-Type: ");
                text(pending, oneLine(type), charset, field);
                ascii(pending, "\r\n\r\n");
                flushBytes(pending, segments);
                segments.add(new FileSegment(current.stage(), file, slice.offset(), slice.length()));
                if (slice.partial()) {
                    summary.add(field + "=<文件 " + name + "，分片 " + slice.offset() + ".."
                            + (slice.offset() + slice.length()) + "（" + slice.length() + " / " + file.size()
                            + " 字节），" + type + "，sha256 " + file.sha256() + ">");
                } else {
                    summary.add(field + "=<文件 " + name + "，" + file.size() + " 字节，" + type
                            + "，sha256 " + file.sha256() + ">");
                }
            } else if (value instanceof String || value instanceof Number || value instanceof Boolean) {
                ascii(pending, "Content-Disposition: form-data; name=\"");
                text(pending, quote(field), charset, field);
                ascii(pending, "\"\r\n\r\n");
                text(pending, String.valueOf(value), charset, field);
                summary.add(field + "=" + value);
            } else {
                throw new RuleProblem(ErrorCode.RULE_MISMATCH, FileTransfers.PART_TYPE, null, null, null);
            }
            ascii(pending, "\r\n");
        }
        ascii(pending, "--" + boundary + "--\r\n");
        flushBytes(pending, segments);
        long total = 0;
        for (Segment segment : segments) {
            total = Math.addExact(total, segment.length());
        }
        return new Multipart(
                new MultipartEntity(List.copyOf(segments), total),
                "multipart/form-data; boundary=" + boundary,
                "multipart/form-data\n" + String.join("\n", summary));
    }

    private record Slice(long offset, long length, boolean partial) {
    }

    private static Slice resolveSlice(StagedFile file, Object rawOffset, Object rawLength, String context) {
        if (rawOffset == null && rawLength == null) {
            return new Slice(0L, file.size(), false);
        }
        long offset = parseSliceLong(rawOffset, 0L, context + ".offset", true);
        Long requestedLength = rawLength == null ? null : parseSliceLong(rawLength, -1L, context + ".length", false);
        long fileSize = file.size();
        if (offset > fileSize || (requestedLength != null && requestedLength > 0L && offset >= fileSize)) {
            throw new RuleProblem(
                    ErrorCode.RULE_MISMATCH,
                    context + ".offset（" + offset + "）超出文件大小（" + fileSize + " 字节）",
                    null, null, null);
        }
        long remaining = fileSize - offset;
        long actualLength;
        if (requestedLength == null) {
            actualLength = remaining;
        } else {
            if (requestedLength == 0L && fileSize > 0L) {
                throw new RuleProblem(
                        ErrorCode.RULE_MISMATCH, context + ".length 必须大于 0", null, null, null);
            }
            actualLength = Math.min(requestedLength, remaining);
        }
        boolean partial = offset > 0L || actualLength < fileSize;
        return new Slice(offset, actualLength, partial);
    }

    private static long parseSliceLong(Object raw, long defaultWhenNull, String field, boolean allowZero) {
        if (raw == null) {
            return defaultWhenNull;
        }
        long value;
        if (raw instanceof Integer || raw instanceof Long) {
            value = ((Number) raw).longValue();
        } else if (raw instanceof String text) {
            String trimmed = text.trim();
            if (trimmed.isEmpty()) {
                if (defaultWhenNull >= 0L) {
                    return defaultWhenNull;
                }
                throw new RuleProblem(ErrorCode.RULE_MISMATCH, field + " 不能为空", null, null, null);
            }
            try {
                value = Long.parseLong(trimmed);
            } catch (NumberFormatException ex) {
                throw new RuleProblem(ErrorCode.RULE_MISMATCH, field + " 必须是整数", null, null, null);
            }
        } else {
            throw new RuleProblem(ErrorCode.RULE_MISMATCH, field + " 必须是整数", null, null, null);
        }
        if (value < 0L) {
            throw new RuleProblem(ErrorCode.RULE_MISMATCH, field + " 不能为负数", null, null, null);
        }
        return value;
    }

    /** 把 2xx 响应的正文存进暂存区，返回 {@code response.file} 的内容；其它状态或 204 无正文返回 null。 */
    static StagedFile save(Map<String, Object> spec, HttpResult result) {
        try {
            if (result.status() < 200 || result.status() >= 300 || result.status() == 204 || result.bodyBytes() == null) {
                return null;
            }
            if (result.downloaded() && result.spool() == null) {
                return null;
            }
            JsonFileMeta jsonMeta = result.jsonFileMeta();
            String name = null;
            if (jsonMeta != null && jsonMeta.filenameFromJson() != null && !jsonMeta.filenameFromJson().isBlank()) {
                name = jsonMeta.filenameFromJson();
            }
            if (name == null && spec.get("download") instanceof Map<?, ?> options
                    && options.get("filename") instanceof String given && !given.isBlank()) {
                name = given;
            }
            if (name == null && jsonMeta != null && jsonMeta.dataUriFilename() != null
                    && !jsonMeta.dataUriFilename().isBlank()) {
                name = jsonMeta.dataUriFilename();
            }
            if (name == null) {
                name = dispositionName(result.headers().get("content-disposition"));
            }
            if (name == null) {
                name = pathName(result.url());
            }
            String type;
            if (jsonMeta != null) {
                if (jsonMeta.contentTypeFromJson() != null && !jsonMeta.contentTypeFromJson().isBlank()) {
                    type = jsonMeta.contentTypeFromJson();
                } else if (jsonMeta.dataUriContentType() != null && !jsonMeta.dataUriContentType().isBlank()) {
                    type = jsonMeta.dataUriContentType();
                } else {
                    // JSON 外壳的 Content-Type（application/json）不是内嵌文件类型，省略时交给暂存区默认 application/octet-stream。
                    type = null;
                }
            } else {
                type = result.headers().get("content-type");
            }
            FileScope current = scope();
            StagedFile saved = result.spool() != null
                    ? current.commit(result.spool(), name, type)
                    : current.store(result.bodyBytes(), name, type);
            current.recordCommitted(saved.fileId());
            current.recordToken(saved.token());
            return saved;
        } catch (FileStageException ex) {
            throw new RuleProblem(
                    ErrorCode.UPSTREAM_ERROR, ex.getMessage(), result.method(), result.path(), result.status());
        } finally {
            if (result.spool() != null) {
                result.spool().discard();
            }
        }
    }

    static Map<String, Object> view(HttpResult result, StagedFile file) {
        LinkedHashMap<String, Object> view = new LinkedHashMap<>(result.view());
        if (file != null) {
            view.put("file", scope().view(file));
        }
        return java.util.Collections.unmodifiableMap(view);
    }

    static String dispositionName(String header) {
        if (header == null) {
            return null;
        }
        Matcher star = STAR.matcher(header);
        if (star.find()) {
            try {
                Charset charset = star.group(1).isBlank() ? StandardCharsets.UTF_8 : Charset.forName(star.group(1).trim());
                String decoded = URLDecoder.decode(star.group(2).trim().replace("+", "%2B"), charset);
                if (!decoded.isBlank()) {
                    return decoded;
                }
            } catch (IllegalArgumentException ignored) {
                // 编码名或百分号转义不对时退回普通 filename。
            }
        }
        Matcher quoted = QUOTED.matcher(header);
        if (quoted.find()) {
            String decoded = decodeLegacyFilename(quoted.group(1));
            if (!decoded.isBlank()) {
                return decoded;
            }
        }
        Matcher bare = BARE.matcher(header);
        if (bare.find()) {
            String decoded = decodeLegacyFilename(bare.group(1).trim());
            if (!decoded.isBlank()) {
                return decoded;
            }
        }
        return null;
    }

    /**
     * 兼容传统 OA 在普通 {@code filename=} 里写入的百分号编码（UTF-8/GBK）或未转义裸 UTF-8/GBK 字节
     * （HTTP 客户端按 ISO-8859-1 读成 0x80..0xFF 字符）。都不合法时保持原样。
     */
    private static String decodeLegacyFilename(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        if (hasPercentHex(raw)) {
            byte[] decoded = decodePercentBytes(raw);
            String text = decodeStrict(decoded, StandardCharsets.UTF_8);
            if (text != null) {
                return text;
            }
            text = decodeStrict(decoded, GBK);
            if (text != null) {
                return text;
            }
            return raw;
        }
        boolean hasHigh = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c > 0xFF) {
                return raw;
            }
            if (c >= 0x80) {
                hasHigh = true;
            }
        }
        if (!hasHigh) {
            return raw;
        }
        byte[] bytes = raw.getBytes(StandardCharsets.ISO_8859_1);
        String utf8 = decodeStrict(bytes, StandardCharsets.UTF_8);
        if (utf8 != null) {
            return utf8;
        }
        String gbk = decodeStrict(bytes, GBK);
        return gbk != null ? gbk : raw;
    }

    private static boolean hasPercentHex(String text) {
        for (int i = 0; i + 2 < text.length(); i++) {
            if (text.charAt(i) == '%' && hexVal(text.charAt(i + 1)) >= 0 && hexVal(text.charAt(i + 2)) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static byte[] decodePercentBytes(String text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(text.length());
        for (int i = 0; i < text.length(); ) {
            char c = text.charAt(i);
            if (c == '%' && i + 2 < text.length()) {
                int hi = hexVal(text.charAt(i + 1));
                int lo = hexVal(text.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 3;
                    continue;
                }
            }
            if (c <= 0xFF) {
                out.write(c);
            } else {
                out.writeBytes(String.valueOf(c).getBytes(StandardCharsets.UTF_8));
            }
            i++;
        }
        return out.toByteArray();
    }

    private static int hexVal(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return 10 + (c - 'a');
        }
        if (c >= 'A' && c <= 'F') {
            return 10 + (c - 'A');
        }
        return -1;
    }

    private static String decodeStrict(byte[] bytes, Charset charset) {
        try {
            return charset.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes))
                    .toString();
        } catch (java.nio.charset.CharacterCodingException ex) {
            return null;
        }
    }

    private static String pathName(String url) {
        try {
            String path = URI.create(url).getPath();
            if (path == null) {
                return null;
            }
            String last = path.substring(path.lastIndexOf('/') + 1);
            return last.isBlank() ? null : last;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static void flushBytes(ByteArrayOutputStream pending, List<Segment> segments) {
        if (pending.size() > 0) {
            segments.add(new BytesSegment(pending.toByteArray()));
            pending.reset();
        }
    }

    /** 分隔符和头的语法固定按 ASCII 写，不跟步骤的 encoding 走。 */
    private static void ascii(ByteArrayOutputStream out, String text) {
        out.writeBytes(text.getBytes(StandardCharsets.US_ASCII));
    }

    /** 字段名、文件名和文本值按步骤的 encoding 写；表示不了的字符失败，不换成问号。 */
    private static void text(ByteArrayOutputStream out, String text, Charset charset, String field) {
        try {
            out.writeBytes(UrlComponents.encode(text, charset));
        } catch (UrlComponents.Unencodable ex) {
            throw new RuleProblem(
                    ErrorCode.RULE_MISMATCH, "multipart." + field + " 含有编码无法表示的字符", null, null, null);
        }
    }

    private static String quote(String value) {
        return oneLine(value).replace("\\", "%5C").replace("\"", "%22");
    }

    /** 去掉所有 ASCII 控制字符（含 CR、LF 和 DEL），避免注入 multipart 分段头。 */
    private static String oneLine(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 0x20 && c != 0x7f) {
                out.append(c);
            }
        }
        return out.toString();
    }

    private sealed interface Segment {
        long length();
    }

    private record BytesSegment(byte[] data) implements Segment {
        @Override
        public long length() {
            return data.length;
        }
    }

    private record FileSegment(FileStage stage, StagedFile file, long offset, long length) implements Segment {
        @Override
        public long length() {
            return length;
        }
    }

    /**
     * 按预先算好的确切 Content-Length 分段流式写出，不把整个文件读进内存。
     * 每次写出都重新打开文件流，支持 307/308 跳转或重试。
     */
    private static final class MultipartEntity extends AbstractHttpEntity {
        private static final int BUFFER_SIZE = 64 * 1024;

        private final List<Segment> segments;
        private final long contentLength;

        private MultipartEntity(List<Segment> segments, long contentLength) {
            super((String) null, null, false);
            this.segments = segments;
            this.contentLength = contentLength;
        }

        @Override
        public boolean isRepeatable() {
            return true;
        }

        @Override
        public long getContentLength() {
            return contentLength;
        }

        @Override
        public boolean isStreaming() {
            return false;
        }

        @Override
        public InputStream getContent() {
            return new SegmentInputStream(segments);
        }

        @Override
        public void writeTo(OutputStream out) throws IOException {
            byte[] buffer = null;
            for (Segment segment : segments) {
                if (segment instanceof BytesSegment bytes) {
                    out.write(bytes.data());
                    continue;
                }
                FileSegment file = (FileSegment) segment;
                long remaining = file.length();
                if (remaining == 0) {
                    continue;
                }
                if (buffer == null) {
                    buffer = new byte[BUFFER_SIZE];
                }
                try (InputStream in = file.stage().openSlice(file.file(), file.offset(), file.length())) {
                    while (remaining > 0) {
                        int want = (int) Math.min(buffer.length, remaining);
                        int read = in.read(buffer, 0, want);
                        if (read < 0) {
                            throw new IOException("staged file shorter than expected length");
                        }
                        out.write(buffer, 0, read);
                        remaining -= read;
                    }
                } catch (FileStageException ex) {
                    throw new IOException(ex.getMessage(), ex);
                }
            }
            out.flush();
        }

        @Override
        public void close() {
            // 文件流在每次 writeTo 或 getContent 结束后自行关闭。
        }
    }

    private static final class SegmentInputStream extends InputStream {
        private final List<Segment> segments;
        private int index;
        private InputStream current;
        private long remaining;

        private SegmentInputStream(List<Segment> segments) {
            this.segments = segments;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            int count = read(single, 0, 1);
            return count < 0 ? -1 : (single[0] & 0xFF);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, buffer.length);
            if (length == 0) {
                return 0;
            }
            while (true) {
                if (current == null && !advance()) {
                    return -1;
                }
                int want = (int) Math.min(length, remaining);
                int read = current.read(buffer, offset, want);
                if (read >= 0) {
                    remaining -= read;
                    if (remaining == 0) {
                        closeCurrent();
                    }
                    return read;
                }
                if (remaining > 0) {
                    closeCurrent();
                    throw new IOException("staged file shorter than expected length");
                }
                closeCurrent();
            }
        }

        private boolean advance() throws IOException {
            while (index < segments.size()) {
                Segment next = segments.get(index++);
                if (next.length() == 0) {
                    continue;
                }
                if (next instanceof BytesSegment bytes) {
                    current = new ByteArrayInputStream(bytes.data());
                    remaining = bytes.data().length;
                    return true;
                }
                FileSegment file = (FileSegment) next;
                try {
                    current = file.stage().openSlice(file.file(), file.offset(), file.length());
                } catch (FileStageException ex) {
                    throw new IOException(ex.getMessage(), ex);
                }
                remaining = file.length();
                return true;
            }
            return false;
        }

        private void closeCurrent() throws IOException {
            if (current != null) {
                InputStream closing = current;
                current = null;
                remaining = 0;
                closing.close();
            }
        }

        @Override
        public void close() throws IOException {
            index = segments.size();
            closeCurrent();
        }
    }
}
