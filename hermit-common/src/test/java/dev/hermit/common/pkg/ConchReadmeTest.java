package dev.hermit.common.pkg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ConchReadmeTest {

    @Test
    void normalizesLineEndingsComputesSha256AndTreatsBlankAsEmpty() {
        assertThat(ConchReadme.parseOptional(null)).isEmpty();
        assertThat(ConchReadme.parseOptional("   \r\n\t  ")).isEmpty();

        ConchReadme.Validated validated = ConchReadme.parseOptional("# 标题\r\n\r\n- 项目一\r- 项目二").orElseThrow();
        assertThat(validated.markdown()).isEqualTo("# 标题\n\n- 项目一\n- 项目二");
        assertThat(validated.bytes()).isEqualTo(validated.markdown().getBytes(StandardCharsets.UTF_8));
        assertThat(ConchReadme.isValidSha256(validated.sha256())).isTrue();

        ConchReadme.Validated fromBytes = ConchReadme.validateBytes(validated.bytes());
        assertThat(fromBytes.sha256()).isEqualTo(validated.sha256());
        assertThat(fromBytes.markdown()).isEqualTo(validated.markdown());
    }

    @Test
    void rejectsOversizedControlCharsAndInvalidUtf8() {
        assertThatThrownBy(() -> ConchReadme.parseOptional("a".repeat(ConchReadme.MAX_CHARS + 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32000");

        // 22000 个中文字符约 66 KiB（超过 64 KiB 字节上限，但字符数未超 32000）
        assertThatThrownBy(() -> ConchReadme.parseOptional("中".repeat(22_000)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("64 KiB");

        assertThatThrownBy(() -> ConchReadme.parseOptional("hello\u0007world"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("控制字符");

        assertThatThrownBy(() -> ConchReadme.validateBytes(new byte[] {(byte) 0xFF, (byte) 0xFE}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("UTF-8");
    }
}
