package dev.hermit.common.pkg;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * 规则包面向人类使用者的 Markdown 说明（使用说明 / README）的校验与摘要工具。
 *
 * <p>与规则包 YAML 和签名 ZIP 独立存储，绝不注入 MCP 或 OpenAPI，仅用于 Reef 管理台与 Crab 订阅/详情页展示。
 */
public final class ConchReadme {

    public static final int MAX_BYTES = 64 * 1024;
    public static final int MAX_CHARS = 32_000;
    public static final String CONTENT_TYPE = "text/markdown; charset=utf-8";

    private ConchReadme() {
    }

    public record Validated(String markdown, byte[] bytes, String sha256) {
        public Validated {
            bytes = bytes == null ? new byte[0] : bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }

        public int sizeBytes() {
            return bytes.length;
        }
    }

    /**
     * 校验可选 Markdown 文本；为 {@code null} 或全空白时返回 {@link Optional#empty()}（表示未填写或清空）。
     */
    public static Optional<Validated> parseOptional(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.isBlank()) {
            return Optional.empty();
        }
        if (normalized.length() > MAX_CHARS) {
            throw new IllegalArgumentException("使用说明不能超过 " + MAX_CHARS + " 个字符");
        }
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if ((c < 0x20 && c != '\n' && c != '\t') || c == 0x7f) {
                throw new IllegalArgumentException("使用说明包含非法控制字符");
            }
        }
        byte[] bytes = normalized.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("使用说明大小不能超过 64 KiB");
        }
        return Optional.of(new Validated(normalized, bytes, ConchIcon.sha256Hex(bytes)));
    }

    /**
     * 严格按 UTF-8 解码磁盘或远端传回的原始字节并执行长度与控制字符校验。
     * 保留原始字节以严格比对内容寻址 SHA-256（不接受含 {@code \r} 的非规范字节）。
     */
    public static Validated validateBytes(byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            throw new IllegalArgumentException("使用说明不能为空");
        }
        if (rawBytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("使用说明大小不能超过 64 KiB");
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        String text;
        try {
            text = decoder.decode(ByteBuffer.wrap(rawBytes)).toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("使用说明不是有效的 UTF-8 文本", ex);
        }
        if (text.indexOf('\r') >= 0) {
            text = text.replace("\r\n", "\n").replace('\r', '\n');
        }
        if (text.isBlank()) {
            throw new IllegalArgumentException("使用说明不能为空");
        }
        if (text.length() > MAX_CHARS) {
            throw new IllegalArgumentException("使用说明不能超过 " + MAX_CHARS + " 个字符");
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c < 0x20 && c != '\n' && c != '\t') || c == 0x7f) {
                throw new IllegalArgumentException("使用说明包含非法控制字符");
            }
        }
        return new Validated(text, rawBytes, ConchIcon.sha256Hex(rawBytes));
    }

    public static boolean isValidSha256(String value) {
        return ConchIcon.isValidSha256(value);
    }
}
