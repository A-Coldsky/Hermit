package dev.hermit.common.pkg;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Iterator;
import java.util.Locale;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;

/**
 * 规则包自定义图标的校验、嗅探与摘要工具。
 *
 * <p>只接受静态光栅格式 PNG、WebP、JPEG，明确拒绝 SVG/HTML/GIF 等格式以规避 XSS 与外链风险；
 * 严格按文件魔数和帧头解析宽高（1–256 px）后再解码，防止解压炸弹和伪造 Content-Type。
 */
public final class ConchIcon {

    public static final int MAX_BYTES = 64 * 1024;
    public static final int MIN_DIMENSION = 1;
    public static final int MAX_DIMENSION = 256;

    public static final String CONTENT_TYPE_PNG = "image/png";
    public static final String CONTENT_TYPE_WEBP = "image/webp";
    public static final String CONTENT_TYPE_JPEG = "image/jpeg";

    private static final byte[] PNG_MAGIC = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };

    private static final int MAX_BASE64_CHARS = ((MAX_BYTES + 2) / 3) * 4;

    private ConchIcon() {
    }

    public record Validated(
            byte[] bytes,
            String contentType,
            String extension,
            String sha256,
            int width,
            int height
    ) {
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

    /** 校验图标原始字节，返回规范化元数据与 SHA-256。 */
    public static Validated validate(byte[] raw) {
        if (raw == null || raw.length == 0) {
            throw new IllegalArgumentException("图标不能为空");
        }
        if (raw.length > MAX_BYTES) {
            throw new IllegalArgumentException("图标大小不能超过 64 KiB");
        }
        if (isPng(raw)) {
            return validatePng(raw);
        }
        if (isJpeg(raw)) {
            return validateJpeg(raw);
        }
        if (isWebp(raw)) {
            return validateWebp(raw);
        }
        throw new IllegalArgumentException("仅支持 PNG、WebP 或 JPEG 格式的图标");
    }

    /** 解码 Base64 或 data:image/(png|webp|jpeg);base64,... 并执行完整图标校验。 */
    public static Validated decodeBase64(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("图标不能为空");
        }
        String text = raw.trim();
        if (text.regionMatches(true, 0, "data:", 0, 5)) {
            int comma = text.indexOf(',');
            if (comma < 0) {
                throw new IllegalArgumentException("图标 Base64 格式不正确");
            }
            String meta = text.substring(5, comma).toLowerCase(Locale.ROOT).trim();
            if (!meta.endsWith(";base64")) {
                throw new IllegalArgumentException("仅支持 Base64 编码的 PNG、WebP 或 JPEG 图标");
            }
            String mime = meta.substring(0, meta.length() - ";base64".length()).trim();
            if (!CONTENT_TYPE_PNG.equals(mime)
                    && !CONTENT_TYPE_WEBP.equals(mime)
                    && !CONTENT_TYPE_JPEG.equals(mime)
                    && !"image/jpg".equals(mime)) {
                throw new IllegalArgumentException("仅支持 PNG、WebP 或 JPEG 格式的图标");
            }
            text = text.substring(comma + 1);
        }
        StringBuilder compact = new StringBuilder(Math.min(text.length(), MAX_BASE64_CHARS + 16));
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isWhitespace(ch)) {
                continue;
            }
            if (compact.length() >= MAX_BASE64_CHARS) {
                throw new IllegalArgumentException("图标大小不能超过 64 KiB");
            }
            compact.append(ch);
        }
        if (compact.isEmpty()) {
            throw new IllegalArgumentException("图标不能为空");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(compact.toString());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("图标 Base64 解码失败", ex);
        }
        return validate(decoded);
    }

    /** 基于文件魔数快速推断已落盘图标的 Content-Type；无法识别时返回 null。 */
    public static String detectContentType(byte[] raw) {
        if (raw == null || raw.length < 4) {
            return null;
        }
        if (isPng(raw)) {
            return CONTENT_TYPE_PNG;
        }
        if (isJpeg(raw)) {
            return CONTENT_TYPE_JPEG;
        }
        if (isWebp(raw)) {
            return CONTENT_TYPE_WEBP;
        }
        return null;
    }

    public static boolean isValidSha256(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            char ch = value.charAt(i);
            boolean ok = (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            char[] hex = new char[digest.length * 2];
            char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                hex[i * 2] = digits[v >>> 4];
                hex[i * 2 + 1] = digits[v & 0x0F];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static boolean isPng(byte[] raw) {
        if (raw.length < PNG_MAGIC.length) {
            return false;
        }
        for (int i = 0; i < PNG_MAGIC.length; i++) {
            if (raw[i] != PNG_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean isJpeg(byte[] raw) {
        return raw.length >= 4 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xD8;
    }

    private static boolean isWebp(byte[] raw) {
        return raw.length >= 12
                && matchAscii(raw, 0, "RIFF")
                && matchAscii(raw, 8, "WEBP");
    }

    private static Validated validatePng(byte[] raw) {
        if (raw.length < 33) {
            throw new IllegalArgumentException("PNG 图标内容不完整");
        }
        int ihdrLen = readIntBE(raw, 8);
        if (ihdrLen != 13 || !matchAscii(raw, 12, "IHDR")) {
            throw new IllegalArgumentException("PNG 图标缺少有效的 IHDR 文件头");
        }
        int width = readIntBE(raw, 16);
        int height = readIntBE(raw, 20);
        checkDimensions(width, height);
        decodeWithImageIo(raw, "png", width, height, "PNG");
        return new Validated(raw, CONTENT_TYPE_PNG, "png", sha256Hex(raw), width, height);
    }

    private static Validated validateJpeg(byte[] raw) {
        int[] dims = parseJpegDimensions(raw);
        checkDimensions(dims[0], dims[1]);
        decodeWithImageIo(raw, "jpeg", dims[0], dims[1], "JPEG");
        return new Validated(raw, CONTENT_TYPE_JPEG, "jpg", sha256Hex(raw), dims[0], dims[1]);
    }

    private static int[] parseJpegDimensions(byte[] raw) {
        int pos = 2;
        while (pos < raw.length) {
            if ((raw[pos] & 0xFF) != 0xFF) {
                throw new IllegalArgumentException("JPEG 图标结构损坏");
            }
            while (pos < raw.length && (raw[pos] & 0xFF) == 0xFF) {
                pos++;
            }
            if (pos >= raw.length) {
                break;
            }
            int marker = raw[pos++] & 0xFF;
            if (marker == 0xD9 || marker == 0xDA) {
                break;
            }
            if (marker == 0x00 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD8)) {
                continue;
            }
            if (pos + 2 > raw.length) {
                throw new IllegalArgumentException("JPEG 图标内容不完整");
            }
            int segLen = readUInt16BE(raw, pos);
            if (segLen < 2 || pos + segLen > raw.length) {
                throw new IllegalArgumentException("JPEG 图标分段长度非法");
            }
            if (isSofMarker(marker)) {
                if (segLen < 7) {
                    throw new IllegalArgumentException("JPEG 帧头长度不足");
                }
                int height = readUInt16BE(raw, pos + 3);
                int width = readUInt16BE(raw, pos + 5);
                return new int[] {width, height};
            }
            pos += segLen;
        }
        throw new IllegalArgumentException("JPEG 图标缺少有效的图像帧头");
    }

    private static boolean isSofMarker(int marker) {
        return (marker >= 0xC0 && marker <= 0xC3)
                || (marker >= 0xC5 && marker <= 0xC7)
                || (marker >= 0xC9 && marker <= 0xCB)
                || (marker >= 0xCD && marker <= 0xCF);
    }

    private static Validated validateWebp(byte[] raw) {
        if (raw.length < 20) {
            throw new IllegalArgumentException("WebP 图标内容不完整");
        }
        long riffSize = readUInt32LE(raw, 4);
        if (riffSize < 12 || 8L + riffSize != raw.length) {
            throw new IllegalArgumentException("WebP 文件长度与 RIFF 头不匹配");
        }
        String firstChunk = ascii(raw, 12, 4);
        long firstSize = readUInt32LE(raw, 16);
        if (20L + firstSize > raw.length) {
            throw new IllegalArgumentException("WebP 数据块长度越界");
        }
        int width;
        int height;
        if ("VP8 ".equals(firstChunk)) {
            if (firstSize < 10) {
                throw new IllegalArgumentException("WebP VP8 数据块不完整");
            }
            int frameTag0 = raw[20] & 0xFF;
            if ((frameTag0 & 0x01) != 0) {
                throw new IllegalArgumentException("WebP 图标必须是完整关键帧");
            }
            if ((raw[23] & 0xFF) != 0x9D || (raw[24] & 0xFF) != 0x01 || (raw[25] & 0xFF) != 0x2A) {
                throw new IllegalArgumentException("WebP VP8 帧头魔数无效");
            }
            width = readUInt16LE(raw, 26) & 0x3FFF;
            height = readUInt16LE(raw, 28) & 0x3FFF;
            validateTrailingRiffChunks(raw, 20 + firstSize + (firstSize & 1L), false);
        } else if ("VP8L".equals(firstChunk)) {
            if (firstSize < 5 || (raw[20] & 0xFF) != 0x2F) {
                throw new IllegalArgumentException("WebP VP8L 帧头无效");
            }
            long bits = readUInt32LE(raw, 21);
            width = (int) (bits & 0x3FFF) + 1;
            height = (int) ((bits >>> 14) & 0x3FFF) + 1;
            validateTrailingRiffChunks(raw, 20 + firstSize + (firstSize & 1L), false);
        } else if ("VP8X".equals(firstChunk)) {
            if (firstSize != 10) {
                throw new IllegalArgumentException("WebP VP8X 块长度无效");
            }
            int flags = raw[20] & 0xFF;
            if ((flags & 0x02) != 0) {
                throw new IllegalArgumentException("不支持动态 WebP 图标");
            }
            width = readUInt24LE(raw, 24) + 1;
            height = readUInt24LE(raw, 27) + 1;
            validateTrailingRiffChunks(raw, 20 + firstSize, true);
        } else {
            throw new IllegalArgumentException("WebP 图标缺少有效的图像数据块");
        }
        checkDimensions(width, height);
        return new Validated(raw, CONTENT_TYPE_WEBP, "webp", sha256Hex(raw), width, height);
    }

    private static void validateTrailingRiffChunks(byte[] raw, long startOffset, boolean requireImageChunk) {
        long offset = startOffset;
        boolean hasImageData = !requireImageChunk;
        while (offset < raw.length) {
            if (offset + 8 > raw.length) {
                throw new IllegalArgumentException("WebP 附加数据块截断");
            }
            int off = (int) offset;
            String tag = ascii(raw, off, 4);
            long size = readUInt32LE(raw, off + 4);
            long next = offset + 8 + size + (size & 1L);
            if (offset + 8 + size > raw.length || next > raw.length) {
                throw new IllegalArgumentException("WebP 附加数据块长度越界");
            }
            if ("ANIM".equals(tag) || "ANMF".equals(tag)) {
                throw new IllegalArgumentException("不支持动态 WebP 图标");
            }
            if ("VP8 ".equals(tag) || "VP8L".equals(tag)) {
                hasImageData = true;
            }
            offset = next;
        }
        if (!hasImageData) {
            throw new IllegalArgumentException("WebP VP8X 图标缺少图像数据块");
        }
    }

    private static void decodeWithImageIo(byte[] raw, String formatName, int expectedWidth, int expectedHeight,
            String label) {
        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName(formatName);
        if (!readers.hasNext()) {
            throw new IllegalStateException("JDK ImageIO missing reader for " + formatName);
        }
        ImageReader reader = readers.next();
        try (MemoryCacheImageInputStream in = new MemoryCacheImageInputStream(new ByteArrayInputStream(raw))) {
            reader.setInput(in, true, true);
            int readerWidth = reader.getWidth(0);
            int readerHeight = reader.getHeight(0);
            if (readerWidth != expectedWidth || readerHeight != expectedHeight) {
                throw new IllegalArgumentException(label + " 图标尺寸元数据不一致");
            }
            BufferedImage image = reader.read(0);
            if (image == null || image.getWidth() != expectedWidth || image.getHeight() != expectedHeight) {
                throw new IllegalArgumentException(label + " 图标解码失败");
            }
        } catch (IOException | RuntimeException ex) {
            if (ex instanceof IllegalArgumentException iae) {
                throw iae;
            }
            throw new IllegalArgumentException(label + " 图标已损坏或无法解析", ex);
        } finally {
            reader.dispose();
        }
    }

    private static void checkDimensions(int width, int height) {
        if (width < MIN_DIMENSION || height < MIN_DIMENSION) {
            throw new IllegalArgumentException("图标尺寸无效");
        }
        if (width > MAX_DIMENSION || height > MAX_DIMENSION) {
            throw new IllegalArgumentException("图标宽高不能超过 " + MAX_DIMENSION + "×" + MAX_DIMENSION + " 像素");
        }
    }

    private static boolean matchAscii(byte[] raw, int offset, String expected) {
        if (offset + expected.length() > raw.length) {
            return false;
        }
        for (int i = 0; i < expected.length(); i++) {
            if ((raw[offset + i] & 0xFF) != expected.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static String ascii(byte[] raw, int offset, int length) {
        return new String(raw, offset, length, StandardCharsets.US_ASCII);
    }

    private static int readIntBE(byte[] raw, int offset) {
        return ((raw[offset] & 0xFF) << 24)
                | ((raw[offset + 1] & 0xFF) << 16)
                | ((raw[offset + 2] & 0xFF) << 8)
                | (raw[offset + 3] & 0xFF);
    }

    private static int readUInt16BE(byte[] raw, int offset) {
        return ((raw[offset] & 0xFF) << 8) | (raw[offset + 1] & 0xFF);
    }

    private static int readUInt16LE(byte[] raw, int offset) {
        return (raw[offset] & 0xFF) | ((raw[offset + 1] & 0xFF) << 8);
    }

    private static int readUInt24LE(byte[] raw, int offset) {
        return (raw[offset] & 0xFF)
                | ((raw[offset + 1] & 0xFF) << 8)
                | ((raw[offset + 2] & 0xFF) << 16);
    }

    private static long readUInt32LE(byte[] raw, int offset) {
        return (raw[offset] & 0xFFL)
                | ((raw[offset + 1] & 0xFFL) << 8)
                | ((raw[offset + 2] & 0xFFL) << 16)
                | ((raw[offset + 3] & 0xFFL) << 24);
    }
}
