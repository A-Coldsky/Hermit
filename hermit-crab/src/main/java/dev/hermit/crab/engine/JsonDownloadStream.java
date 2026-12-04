package dev.hermit.crab.engine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.validate.JsonFilePath;
import dev.hermit.crab.files.FileStage;
import dev.hermit.crab.files.FileStageException;

/**
 * 单遍流式 JSON 文件提取器（v1.17.0 {@code request.download.from_json}）。
 * <p>
 * 边读 HTTP 响应流边解析 RFC 8259 JSON：
 * <ul>
 *   <li>当当前路径命中 {@code from_json} 且值为非空字符串时，直接把其中的原始 Base64（标准或 URL-safe）
 *       或 {@code data:<mime>[;name=...];base64,...} 按小块流式解码写入 {@link FileStage.Spool}，
 *       内存峰值保持在常数量级，不把数十 MiB 的 Base64 字符串整体读入堆；</li>
 *   <li>其余字段原样写入紧凑 JSON 缓冲（受 5 MB 响应体上限约束），目标字段位置替换为占位串
 *       {@value #PLACEHOLDER}，使后续 {@code auth.expired_when}、{@code assert}（含 {@code on_fail: business_error}）
 *       与 {@code extract} 照常工作，同时开发追踪不会膨胀；</li>
 *   <li>若响应不是 JSON（首非空白字符非 {@code &#123;} / {@code [}），则按普通文本读入（≤ 5 MB）且不落盘，
 *       便于 {@code auth.expired_when} 识别 HTTP 200 HTML 登录页；</li>
 *   <li>若 {@code from_json} 路径不存在、值为 {@code null} 或空白字符串，则不落盘，保留完整 JSON 供业务错误或会话失效判定。</li>
 * </ul>
 */
final class JsonDownloadStream {
    static final String PLACEHOLDER = "[downloaded]";
    private static final int MAX_DEPTH = 128;
    private static final int MAX_DATA_URI_HEADER = 512;
    private static final int MAX_META_VALUE_CHARS = 512;
    private static final int MAX_NUMBER_CHARS = 128;
    private static final JsonFactory JSON_FACTORY = new JsonFactory();

    private static final int[] BASE64_TABLE = new int[128];

    static {
        Arrays.fill(BASE64_TABLE, -1);
        for (int c = 'A'; c <= 'Z'; c++) {
            BASE64_TABLE[c] = c - 'A';
        }
        for (int c = 'a'; c <= 'z'; c++) {
            BASE64_TABLE[c] = c - 'a' + 26;
        }
        for (int c = '0'; c <= '9'; c++) {
            BASE64_TABLE[c] = c - '0' + 52;
        }
        BASE64_TABLE['+'] = 62;
        BASE64_TABLE['-'] = 62;
        BASE64_TABLE['/'] = 63;
        BASE64_TABLE['_'] = 63;
    }

    record Config(JsonFilePath fromJson, JsonFilePath filenameJson, JsonFilePath contentTypeJson) {
    }

    record Result(
            String compactBody,
            FileStage.Spool spool,
            String filenameFromJson,
            String contentTypeFromJson,
            String dataUriFilename,
            String dataUriContentType
    ) {
        boolean downloaded() {
            return spool != null;
        }
    }

    private final Reader reader;
    private final Config config;
    private final Supplier<FileStage.Spool> spoolFactory;
    private final int maxCompactBodyBytes;
    private final String method;
    private final String path;
    private final int status;

    private final char[] rbuf = new char[8192];
    private int rpos;
    private int rlen;
    private boolean eof;

    private final ArrayList<JsonFilePath.Segment> stack = new ArrayList<>();
    private FileStage.Spool spool;
    private boolean fileExtracted;
    private String filenameFromJson;
    private String contentTypeFromJson;
    private String dataUriFilename;
    private String dataUriContentType;

    private JsonDownloadStream(
            Reader reader,
            Config config,
            Supplier<FileStage.Spool> spoolFactory,
            int maxCompactBodyBytes,
            String method,
            String path,
            int status
    ) {
        this.reader = reader;
        this.config = config;
        this.spoolFactory = spoolFactory;
        this.maxCompactBodyBytes = maxCompactBodyBytes;
        this.method = method;
        this.path = path;
        this.status = status;
    }

    static Result parse(
            Reader reader,
            Config config,
            Supplier<FileStage.Spool> spoolFactory,
            int maxCompactBodyBytes,
            String method,
            String path,
            int status
    ) throws IOException {
        return new JsonDownloadStream(reader, config, spoolFactory, maxCompactBodyBytes, method, path, status).run();
    }

    private Result run() throws IOException {
        // 去掉开头的 UTF-8/UTF-16 BOM
        int first = peek();
        if (first == 0xFEFF) {
            next();
        }
        StringBuilder leadingWs = new StringBuilder();
        while (true) {
            int c = peek();
            if (c < 0) {
                return new Result(leadingWs.toString(), null, null, null, null, null);
            }
            if (isJsonWs(c)) {
                if (leadingWs.length() >= maxCompactBodyBytes) {
                    throw new RuleProblem(ErrorCode.UPSTREAM_ERROR, "响应体超过 5MB", method, path, status);
                }
                leadingWs.append((char) next());
            } else {
                break;
            }
        }
        int start = peek();
        if (start != '{' && start != '[') {
            // 非 JSON（例如上游会话过期返回 200 HTML 登录页）：按普通文本读入并交回 auth.expired_when / assert 判定。
            BoundedUtf8Writer textOut = new BoundedUtf8Writer(maxCompactBodyBytes, method, path, status);
            textOut.write(leadingWs.toString());
            while (true) {
                if (rpos >= rlen) {
                    if (!fill()) {
                        break;
                    }
                }
                textOut.write(rbuf, rpos, rlen - rpos);
                rpos = rlen;
            }
            return new Result(textOut.toUtf8String(), null, null, null, null, null);
        }

        BoundedUtf8Writer jsonOut = new BoundedUtf8Writer(maxCompactBodyBytes, method, path, status);
        try {
            try (JsonGenerator gen = JSON_FACTORY.createGenerator(jsonOut)) {
                parseValue(gen, 0);
                skipWs();
                if (peek() >= 0) {
                    throw invalidJson();
                }
                gen.flush();
            }
            return new Result(
                    jsonOut.toUtf8String(),
                    spool,
                    filenameFromJson,
                    contentTypeFromJson,
                    dataUriFilename,
                    dataUriContentType);
        } catch (RuntimeException | Error | IOException ex) {
            if (spool != null) {
                spool.discard();
            }
            throw ex;
        }
    }

    private void parseValue(JsonGenerator gen, int depth) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new RuleProblem(
                    ErrorCode.UPSTREAM_ERROR, "无法从 JSON 响应提取文件：JSON 嵌套层级过深", method, path, status);
        }
        skipWs();
        int c = peek();
        if (c < 0) {
            throw invalidJson();
        }
        boolean atFile = matches(config.fromJson());
        if (atFile) {
            if (c == 'n') {
                consumeLiteral("null");
                gen.writeNull();
                return;
            }
            if (c != '"') {
                throw new RuleProblem(
                        ErrorCode.RULE_MISMATCH,
                        "download.from_json 指向的字段不是字符串（Base64 或 Data URI）",
                        method, path, status);
            }
            if (fileExtracted) {
                throw new RuleProblem(
                        ErrorCode.RULE_MISMATCH,
                        "download.from_json 命中了多个重复字段，无法确定唯一文件",
                        method, path, status);
            }
            streamTargetString(gen);
            return;
        }
        boolean atFilename = config.filenameJson() != null && matches(config.filenameJson());
        boolean atContentType = config.contentTypeJson() != null && matches(config.contentTypeJson());
        switch (c) {
            case '{' -> parseObject(gen, depth + 1);
            case '[' -> parseArray(gen, depth + 1);
            case '"' -> {
                String val = readPlainString();
                if (atFilename && filenameFromJson == null && !val.isBlank() && val.length() <= MAX_META_VALUE_CHARS) {
                    filenameFromJson = val.trim();
                }
                if (atContentType && contentTypeFromJson == null && !val.isBlank()
                        && val.length() <= MAX_META_VALUE_CHARS) {
                    contentTypeFromJson = val.trim();
                }
                gen.writeString(val);
            }
            case 't' -> {
                consumeLiteral("true");
                gen.writeBoolean(true);
            }
            case 'f' -> {
                consumeLiteral("false");
                gen.writeBoolean(false);
            }
            case 'n' -> {
                consumeLiteral("null");
                gen.writeNull();
            }
            default -> {
                if (c == '-' || (c >= '0' && c <= '9')) {
                    gen.writeRawValue(readNumber());
                } else {
                    throw invalidJson();
                }
            }
        }
    }

    private void parseObject(JsonGenerator gen, int depth) throws IOException {
        expect('{');
        gen.writeStartObject();
        skipWs();
        if (peek() == '}') {
            next();
            gen.writeEndObject();
            return;
        }
        while (true) {
            skipWs();
            if (peek() != '"') {
                throw invalidJson();
            }
            String key = readPlainString();
            skipWs();
            expect(':');
            gen.writeFieldName(key);
            stack.add(new JsonFilePath.Field(key));
            try {
                parseValue(gen, depth);
            } finally {
                stack.remove(stack.size() - 1);
            }
            skipWs();
            int sep = peek();
            if (sep == ',') {
                next();
            } else if (sep == '}') {
                next();
                gen.writeEndObject();
                return;
            } else {
                throw invalidJson();
            }
        }
    }

    private void parseArray(JsonGenerator gen, int depth) throws IOException {
        expect('[');
        gen.writeStartArray();
        skipWs();
        if (peek() == ']') {
            next();
            gen.writeEndArray();
            return;
        }
        int idx = 0;
        while (true) {
            stack.add(new JsonFilePath.Index(idx));
            try {
                parseValue(gen, depth);
            } finally {
                stack.remove(stack.size() - 1);
            }
            idx++;
            skipWs();
            int sep = peek();
            if (sep == ',') {
                next();
            } else if (sep == ']') {
                next();
                gen.writeEndArray();
                return;
            } else {
                throw invalidJson();
            }
        }
    }

    private boolean matches(JsonFilePath target) {
        if (target == null) {
            return false;
        }
        List<JsonFilePath.Segment> segs = target.segments();
        if (segs.size() != stack.size()) {
            return false;
        }
        for (int i = 0; i < segs.size(); i++) {
            if (!segs.get(i).equals(stack.get(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 单遍流式读取并解码目标字符串：支持原始 Base64（标准/URL-safe、含空白或 JSON 转义）
     * 及 {@code data:<mime>[;name=...];base64,<payload>}。全空白或空字符串视为无文件。
     */
    private void streamTargetString(JsonGenerator gen) throws IOException {
        expect('"');
        TargetDecoder decoder = new TargetDecoder();
        while (true) {
            int ch = readStringChar();
            if (ch < 0) {
                break;
            }
            decoder.accept((char) ch);
        }
        boolean produced = decoder.finish();
        if (produced) {
            fileExtracted = true;
            gen.writeString(PLACEHOLDER);
        } else {
            gen.writeString("");
        }
    }

    private String readPlainString() throws IOException {
        expect('"');
        StringBuilder sb = new StringBuilder();
        while (true) {
            int ch = readStringChar();
            if (ch < 0) {
                return sb.toString();
            }
            sb.append((char) ch);
            if (sb.length() > maxCompactBodyBytes) {
                throw new RuleProblem(ErrorCode.UPSTREAM_ERROR, "响应体超过 5MB", method, path, status);
            }
        }
    }

    /** 读取 JSON 字符串里的下一个逻辑字符；遇到结束引号返回 -1。 */
    private int readStringChar() throws IOException {
        int c = next();
        if (c < 0) {
            throw invalidJson();
        }
        if (c == '"') {
            return -1;
        }
        if (c < 0x20) {
            throw invalidJson();
        }
        if (c != '\\') {
            return c;
        }
        int esc = next();
        if (esc < 0) {
            throw invalidJson();
        }
        return switch (esc) {
            case '"', '\\', '/' -> esc;
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'u' -> readHex4();
            default -> throw invalidJson();
        };
    }

    private int readHex4() throws IOException {
        int val = 0;
        for (int i = 0; i < 4; i++) {
            int c = next();
            int digit = hexDigit(c);
            if (digit < 0) {
                throw invalidJson();
            }
            val = (val << 4) | digit;
        }
        return val;
    }

    private static int hexDigit(int c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    private String readNumber() throws IOException {
        StringBuilder sb = new StringBuilder();
        if (peek() == '-') {
            sb.append((char) next());
        }
        int first = peek();
        if (first == '0') {
            sb.append((char) next());
        } else if (first >= '1' && first <= '9') {
            while (peek() >= '0' && peek() <= '9') {
                appendNum(sb, (char) next());
            }
        } else {
            throw invalidJson();
        }
        if (peek() == '.') {
            appendNum(sb, (char) next());
            if (!(peek() >= '0' && peek() <= '9')) {
                throw invalidJson();
            }
            while (peek() >= '0' && peek() <= '9') {
                appendNum(sb, (char) next());
            }
        }
        int exp = peek();
        if (exp == 'e' || exp == 'E') {
            appendNum(sb, (char) next());
            int sign = peek();
            if (sign == '+' || sign == '-') {
                appendNum(sb, (char) next());
            }
            if (!(peek() >= '0' && peek() <= '9')) {
                throw invalidJson();
            }
            while (peek() >= '0' && peek() <= '9') {
                appendNum(sb, (char) next());
            }
        }
        return sb.toString();
    }

    private void appendNum(StringBuilder sb, char c) {
        if (sb.length() >= MAX_NUMBER_CHARS) {
            throw invalidJson();
        }
        sb.append(c);
    }

    private void consumeLiteral(String expected) throws IOException {
        for (int i = 0; i < expected.length(); i++) {
            if (next() != expected.charAt(i)) {
                throw invalidJson();
            }
        }
    }

    private void expect(char expected) throws IOException {
        if (next() != expected) {
            throw invalidJson();
        }
    }

    private void skipWs() throws IOException {
        while (true) {
            int c = peek();
            if (c >= 0 && isJsonWs(c)) {
                next();
            } else {
                return;
            }
        }
    }

    private static boolean isJsonWs(int c) {
        return c == ' ' || c == '\t' || c == '\r' || c == '\n';
    }

    private int peek() throws IOException {
        if (rpos >= rlen && !fill()) {
            return -1;
        }
        return rbuf[rpos];
    }

    private int next() throws IOException {
        if (rpos >= rlen && !fill()) {
            return -1;
        }
        return rbuf[rpos++];
    }

    private boolean fill() throws IOException {
        if (eof) {
            return false;
        }
        rpos = 0;
        rlen = reader.read(rbuf, 0, rbuf.length);
        if (rlen <= 0) {
            rlen = 0;
            eof = true;
            return false;
        }
        return true;
    }

    private RuleProblem invalidJson() {
        return new RuleProblem(
                ErrorCode.UPSTREAM_ERROR, "无法从 JSON 响应提取文件：响应 JSON 格式无效或未完整返回", method, path, status);
    }

    private FileStage.Spool openSpool() {
        if (spool == null) {
            try {
                spool = spoolFactory.get();
            } catch (FileStageException ex) {
                throw new RuleProblem(ErrorCode.UPSTREAM_ERROR, ex.getMessage(), method, path, status);
            }
        }
        return spool;
    }

    /**
     * 针对目标字符串的流式解码状态机：自动区分空白（忽略/空值）、Data URI 前缀与原始 Base64，
     * 解码后按 8 KiB 分块写入 {@link FileStage.Spool}。
     */
    private final class TargetDecoder {
        private static final int STATE_LEAD = 0;
        private static final int STATE_SNIFF_DATA = 1;
        private static final int STATE_DATA_HEADER = 2;
        private static final int STATE_BASE64 = 3;

        private int state = STATE_LEAD;
        private final StringBuilder header = new StringBuilder();
        private final int[] quantum = new int[4];
        private int qLen;
        private int padSeen;
        private boolean terminated;
        private final byte[] outBuf = new byte[8192];
        private int outLen;
        private boolean hasFile;

        void accept(char c) throws IOException {
            switch (state) {
                case STATE_LEAD -> {
                    if (isJsonWs(c)) {
                        return;
                    }
                    header.append(c);
                    if (c == 'd' || c == 'D') {
                        state = STATE_SNIFF_DATA;
                    } else {
                        enterBase64FromHeader();
                    }
                }
                case STATE_SNIFF_DATA -> {
                    header.append(c);
                    int len = header.length();
                    if (!"data:".regionMatches(true, 0, header.toString(), 0, len)) {
                        enterBase64FromHeader();
                    } else if (len == 5) {
                        header.setLength(0);
                        state = STATE_DATA_HEADER;
                    }
                }
                case STATE_DATA_HEADER -> {
                    if (c == ',') {
                        parseDataUriMeta(header.toString());
                        header.setLength(0);
                        openSpool();
                        hasFile = true;
                        state = STATE_BASE64;
                        return;
                    }
                    if (header.length() >= MAX_DATA_URI_HEADER) {
                        throw new RuleProblem(
                                ErrorCode.RULE_MISMATCH,
                                "download.from_json 的 Data URI 头部过长或缺少逗号分隔符",
                                method, path, status);
                    }
                    header.append(c);
                }
                case STATE_BASE64 -> decodeBase64Char(c);
                default -> throw new IllegalStateException();
            }
        }

        private void enterBase64FromHeader() throws IOException {
            String buffered = header.toString();
            header.setLength(0);
            openSpool();
            hasFile = true;
            state = STATE_BASE64;
            for (int i = 0; i < buffered.length(); i++) {
                decodeBase64Char(buffered.charAt(i));
            }
        }

        private void parseDataUriMeta(String meta) {
            String[] parts = meta.split(";", -1);
            boolean base64 = false;
            String mime = null;
            String name = null;
            for (int i = 0; i < parts.length; i++) {
                String piece = parts[i].trim();
                if (piece.isEmpty()) {
                    continue;
                }
                if ("base64".equalsIgnoreCase(piece)) {
                    base64 = true;
                } else if (i == 0 && piece.indexOf('=') < 0 && piece.indexOf('/') > 0) {
                    mime = piece;
                } else if (piece.regionMatches(true, 0, "name=", 0, 5)) {
                    String rawName = piece.substring(5).trim();
                    if (!rawName.isEmpty()) {
                        try {
                            name = URLDecoder.decode(rawName.replace("+", "%2B"), StandardCharsets.UTF_8);
                        } catch (IllegalArgumentException ex) {
                            name = rawName;
                        }
                    }
                }
            }
            if (!base64) {
                throw new RuleProblem(
                        ErrorCode.RULE_MISMATCH,
                        "download.from_json 的 Data URI 必须使用 base64 编码",
                        method, path, status);
            }
            if (mime != null && !mime.isBlank()) {
                dataUriContentType = mime;
            }
            if (name != null && !name.isBlank()) {
                dataUriFilename = name;
            }
        }

        private void decodeBase64Char(char c) throws IOException {
            if (isJsonWs(c)) {
                return;
            }
            if (c == '=') {
                if (terminated || (qLen < 2 && padSeen == 0)) {
                    throw invalidBase64();
                }
                padSeen++;
                if (qLen + padSeen > 4) {
                    throw invalidBase64();
                }
                if (qLen + padSeen == 4) {
                    emitTail(qLen);
                    qLen = 0;
                    padSeen = 0;
                    terminated = true;
                }
                return;
            }
            if (terminated || padSeen > 0) {
                throw invalidBase64();
            }
            int val = c < 128 ? BASE64_TABLE[c] : -1;
            if (val < 0) {
                throw invalidBase64();
            }
            quantum[qLen++] = val;
            if (qLen == 4) {
                if (outLen > outBuf.length - 3) {
                    flushOut();
                }
                outBuf[outLen++] = (byte) ((quantum[0] << 2) | (quantum[1] >>> 4));
                outBuf[outLen++] = (byte) (((quantum[1] & 0x0F) << 4) | (quantum[2] >>> 2));
                outBuf[outLen++] = (byte) (((quantum[2] & 0x03) << 6) | quantum[3]);
                qLen = 0;
            }
        }

        private void emitTail(int count) throws IOException {
            if (outLen > outBuf.length - 2) {
                flushOut();
            }
            if (count == 2) {
                outBuf[outLen++] = (byte) ((quantum[0] << 2) | (quantum[1] >>> 4));
            } else if (count == 3) {
                outBuf[outLen++] = (byte) ((quantum[0] << 2) | (quantum[1] >>> 4));
                outBuf[outLen++] = (byte) (((quantum[1] & 0x0F) << 4) | (quantum[2] >>> 2));
            } else {
                throw invalidBase64();
            }
        }

        private void flushOut() throws IOException {
            if (outLen == 0) {
                return;
            }
            try {
                openSpool().write(outBuf, 0, outLen);
            } catch (FileStageException ex) {
                throw new RuleProblem(ErrorCode.UPSTREAM_ERROR, ex.getMessage(), method, path, status);
            }
            outLen = 0;
        }

        boolean finish() throws IOException {
            if (state == STATE_LEAD) {
                // 空字符串或全空白：视为未返回文件（例如上游 200 业务失败包）
                return false;
            }
            if (state == STATE_SNIFF_DATA) {
                enterBase64FromHeader();
            } else if (state == STATE_DATA_HEADER) {
                throw new RuleProblem(
                        ErrorCode.RULE_MISMATCH,
                        "download.from_json 的 Data URI 缺少逗号后的 Base64 内容",
                        method, path, status);
            }
            if (padSeen > 0 || qLen == 1) {
                throw invalidBase64();
            }
            if (qLen == 2 || qLen == 3) {
                emitTail(qLen);
                qLen = 0;
            }
            flushOut();
            return hasFile;
        }

        private RuleProblem invalidBase64() {
            return new RuleProblem(
                    ErrorCode.RULE_MISMATCH,
                    "download.from_json 指向的字段不是合法的 Base64 数据",
                    method, path, status);
        }
    }

    /** 把紧凑 JSON 文本按 UTF-8 写入有界内存缓冲，超过 5 MB 立即终止。 */
    private static final class BoundedUtf8Writer extends Writer {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final int limit;
        private final String method;
        private final String path;
        private final int status;
        private char pendingHigh;

        private BoundedUtf8Writer(int limit, String method, String path, int status) {
            this.limit = limit;
            this.method = method;
            this.path = path;
            this.status = status;
        }

        @Override
        public void write(char[] cbuf, int off, int len) {
            if (len <= 0) {
                return;
            }
            int start = off;
            int count = len;
            if (pendingHigh != 0) {
                if (Character.isLowSurrogate(cbuf[start])) {
                    emit(new String(new char[]{pendingHigh, cbuf[start]}));
                    start++;
                    count--;
                } else {
                    emit(String.valueOf(pendingHigh));
                }
                pendingHigh = 0;
            }
            if (count <= 0) {
                return;
            }
            if (Character.isHighSurrogate(cbuf[start + count - 1])) {
                pendingHigh = cbuf[start + count - 1];
                count--;
            }
            if (count > 0) {
                emit(new String(cbuf, start, count));
            }
        }

        private void emit(String text) {
            byte[] encoded = text.getBytes(StandardCharsets.UTF_8);
            if (bytes.size() + encoded.length > limit) {
                throw new RuleProblem(ErrorCode.UPSTREAM_ERROR, "响应体超过 5MB", method, path, status);
            }
            bytes.write(encoded, 0, encoded.length);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }

        String toUtf8String() {
            if (pendingHigh != 0) {
                emit(String.valueOf(pendingHigh));
                pendingHigh = 0;
            }
            return bytes.toString(StandardCharsets.UTF_8);
        }
    }
}
