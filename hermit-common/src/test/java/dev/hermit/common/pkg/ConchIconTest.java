package dev.hermit.common.pkg;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConchIconTest {

    @Test
    void validatesPngAndJpegWithinBounds() throws Exception {
        byte[] png = renderImage("png", 64, 48);
        ConchIcon.Validated validatedPng = ConchIcon.validate(png);
        assertThat(validatedPng.contentType()).isEqualTo(ConchIcon.CONTENT_TYPE_PNG);
        assertThat(validatedPng.extension()).isEqualTo("png");
        assertThat(validatedPng.width()).isEqualTo(64);
        assertThat(validatedPng.height()).isEqualTo(48);
        assertThat(ConchIcon.isValidSha256(validatedPng.sha256())).isTrue();
        assertThat(ConchIcon.detectContentType(png)).isEqualTo(ConchIcon.CONTENT_TYPE_PNG);

        byte[] jpeg = renderImage("jpeg", 256, 256);
        ConchIcon.Validated validatedJpeg = ConchIcon.validate(jpeg);
        assertThat(validatedJpeg.contentType()).isEqualTo(ConchIcon.CONTENT_TYPE_JPEG);
        assertThat(validatedJpeg.extension()).isEqualTo("jpg");
        assertThat(validatedJpeg.width()).isEqualTo(256);
        assertThat(validatedJpeg.height()).isEqualTo(256);
        assertThat(ConchIcon.detectContentType(jpeg)).isEqualTo(ConchIcon.CONTENT_TYPE_JPEG);
    }

    @Test
    void validatesWebpLossyLosslessAndVp8x() {
        byte[] vp8 = buildWebp("VP8 ", buildVp8Payload(120, 80));
        ConchIcon.Validated v1 = ConchIcon.validate(vp8);
        assertThat(v1.contentType()).isEqualTo(ConchIcon.CONTENT_TYPE_WEBP);
        assertThat(v1.extension()).isEqualTo("webp");
        assertThat(v1.width()).isEqualTo(120);
        assertThat(v1.height()).isEqualTo(80);

        byte[] vp8l = buildWebp("VP8L", buildVp8lPayload(96, 96));
        ConchIcon.Validated v2 = ConchIcon.validate(vp8l);
        assertThat(v2.width()).isEqualTo(96);
        assertThat(v2.height()).isEqualTo(96);

        byte[] vp8x = buildVp8xWebp(0x10, 128, 64, "VP8L", buildVp8lPayload(128, 64));
        ConchIcon.Validated v3 = ConchIcon.validate(vp8x);
        assertThat(v3.width()).isEqualTo(128);
        assertThat(v3.height()).isEqualTo(64);
    }

    @Test
    void rejectsUnsupportedFormatsOversizeAndAnimatedWebp() throws Exception {
        assertThatThrownBy(() -> ConchIcon.validate(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ConchIcon.validate(new byte[0])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ConchIcon.validate("<svg xmlns='http://www.w3.org/2000/svg'/>".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PNG、WebP 或 JPEG");

        byte[] gif = "GIF89a\u0001\u0000\u0001\u0000\u0000\u0000\u0000;".getBytes(StandardCharsets.ISO_8859_1);
        assertThatThrownBy(() -> ConchIcon.validate(gif))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PNG、WebP 或 JPEG");

        byte[] tooBig = new byte[ConchIcon.MAX_BYTES + 1];
        assertThatThrownBy(() -> ConchIcon.validate(tooBig))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("64 KiB");

        byte[] tooWidePng = renderImage("png", 257, 64);
        assertThatThrownBy(() -> ConchIcon.validate(tooWidePng))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("256×256");

        byte[] animatedWebp = buildVp8xWebp(0x02, 64, 64, "VP8L", buildVp8lPayload(64, 64));
        assertThatThrownBy(() -> ConchIcon.validate(animatedWebp))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("动态 WebP");

        // VP8X header without actual VP8/VP8L bitstream chunk must be rejected
        byte[] vp8xNoImage = buildWebp("VP8X", buildVp8xPayload(0x00, 64, 64));
        assertThatThrownBy(() -> ConchIcon.validate(vp8xNoImage))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺少图像数据块");

        // Truncated PNG
        byte[] validPng = renderImage("png", 32, 32);
        byte[] truncated = new byte[40];
        System.arraycopy(validPng, 0, truncated, 0, truncated.length);
        assertThatThrownBy(() -> ConchIcon.validate(truncated))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void decodesBase64AndDataUriAndRejectsSvgDataUri() throws Exception {
        byte[] png = renderImage("png", 32, 32);
        String b64 = Base64.getEncoder().encodeToString(png);

        assertThat(ConchIcon.decodeBase64(b64).sha256()).isEqualTo(ConchIcon.sha256Hex(png));
        assertThat(ConchIcon.decodeBase64("data:image/png;base64," + b64).width()).isEqualTo(32);

        assertThatThrownBy(() -> ConchIcon.decodeBase64("data:image/svg+xml;base64," + b64))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PNG、WebP 或 JPEG");

        String hugeB64 = "A".repeat(((ConchIcon.MAX_BYTES + 2) / 3) * 4 + 4);
        assertThatThrownBy(() -> ConchIcon.decodeBase64(hugeB64))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("64 KiB");
    }

    private static byte[] renderImage(String format, int width, int height) throws Exception {
        BufferedImage img = new BufferedImage(width, height,
                "jpeg".equals(format) ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(0x0F, 0x76, 0x6E));
        g.fillRect(0, 0, width, height);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(ImageIO.write(img, format, out)).isTrue();
        return out.toByteArray();
    }

    private static byte[] buildVp8Payload(int width, int height) {
        ByteBuffer buf = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN);
        buf.put((byte) 0x10).put((byte) 0x00).put((byte) 0x00); // keyframe tag (bit 0 == 0)
        buf.put((byte) 0x9D).put((byte) 0x01).put((byte) 0x2A); // VP8 start code
        buf.putShort((short) (width & 0x3FFF));
        buf.putShort((short) (height & 0x3FFF));
        return buf.array();
    }

    private static byte[] buildVp8lPayload(int width, int height) {
        ByteBuffer buf = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN);
        buf.put((byte) 0x2F);
        int bits = ((width - 1) & 0x3FFF) | (((height - 1) & 0x3FFF) << 14);
        buf.putInt(bits);
        return buf.array();
    }

    private static byte[] buildVp8xPayload(int flags, int width, int height) {
        byte[] payload = new byte[10];
        payload[0] = (byte) flags;
        int w = width - 1;
        int h = height - 1;
        payload[4] = (byte) (w & 0xFF);
        payload[5] = (byte) ((w >>> 8) & 0xFF);
        payload[6] = (byte) ((w >>> 16) & 0xFF);
        payload[7] = (byte) (h & 0xFF);
        payload[8] = (byte) ((h >>> 8) & 0xFF);
        payload[9] = (byte) ((h >>> 16) & 0xFF);
        return payload;
    }

    private static byte[] buildWebp(String fourcc, byte[] payload) {
        int padded = payload.length + (payload.length & 1);
        ByteBuffer buf = ByteBuffer.allocate(20 + padded).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(12 + padded);
        buf.put("WEBP".getBytes(StandardCharsets.US_ASCII));
        buf.put(fourcc.getBytes(StandardCharsets.US_ASCII));
        buf.putInt(payload.length);
        buf.put(payload);
        if ((payload.length & 1) == 1) {
            buf.put((byte) 0);
        }
        return buf.array();
    }

    private static byte[] buildVp8xWebp(int flags, int width, int height, String imgFourcc, byte[] imgPayload) {
        byte[] vp8xPayload = buildVp8xPayload(flags, width, height);
        int imgPadded = imgPayload.length + (imgPayload.length & 1);
        int riffSize = 4 + 8 + vp8xPayload.length + 8 + imgPadded;
        ByteBuffer buf = ByteBuffer.allocate(8 + riffSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(riffSize);
        buf.put("WEBP".getBytes(StandardCharsets.US_ASCII));
        buf.put("VP8X".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(vp8xPayload.length);
        buf.put(vp8xPayload);
        buf.put(imgFourcc.getBytes(StandardCharsets.US_ASCII));
        buf.putInt(imgPayload.length);
        buf.put(imgPayload);
        if ((imgPayload.length & 1) == 1) {
            buf.put((byte) 0);
        }
        return buf.array();
    }
}
