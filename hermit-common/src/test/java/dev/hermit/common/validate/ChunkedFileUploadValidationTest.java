package dev.hermit.common.validate;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.version.SemVer;

class ChunkedFileUploadValidationTest {

    private static final SemVer V1_20 = SemVer.parse("1.20.0");

    @Test
    void bodyFileAndMultipartSlicesRequire120AndRejectInvalidBounds() {
        String bodySlice = conch("1.19.0", """
                  - request:
                      method: PUT
                      path: /upload/chunk
                      body_file:
                        file: "{{input.fid}}"
                        offset: "{{offset}}"
                        length: 4096
                """, """
                  - set: {offset: "0"}
                """);
        assertThat(messages(validate(bodySlice))).contains(FileTransfers.FILE_SLICE_VERSION);
        assertThat(validate(bodySlice.replace("min_crab_version: 1.19.0", "min_crab_version: 1.20.0")).errors()).isEmpty();

        String multipartSlice = conch("1.19.0", """
                  - request:
                      method: POST
                      path: /upload/part
                      multipart:
                        chunk: {file: "{{input.fid}}", offset: 0, length: 1024}
                """, "");
        assertThat(messages(validate(multipartSlice))).contains(FileTransfers.FILE_SLICE_VERSION);
        assertThat(validate(multipartSlice.replace("min_crab_version: 1.19.0", "min_crab_version: 1.20.0")).errors())
                .isEmpty();

        // Invalid offset/length shapes rejected
        String negOffset = conch("1.20.0", """
                  - request:
                      method: PUT
                      path: /upload/chunk
                      body_file: {file: "{{input.fid}}", offset: -1, length: 10}
                """, "");
        assertThat(messages(validate(negOffset))).contains(FileTransfers.BODY_FILE_TYPE);

        String zeroLength = conch("1.20.0", """
                  - request:
                      method: POST
                      path: /upload/part
                      multipart:
                        chunk: {file: "{{input.fid}}", offset: 0, length: 0}
                """, "");
        assertThat(messages(validate(zeroLength))).contains(FileTransfers.PART_TYPE);

        String floatOffset = conch("1.20.0", """
                  - request:
                      method: PUT
                      path: /upload/chunk
                      body_file: {file: "{{input.fid}}", offset: 1.5}
                """, "");
        assertThat(messages(validate(floatOffset))).contains(FileTransfers.BODY_FILE_TYPE);
    }

    @Test
    void fileSliceHashRequires120AndIsForbiddenInAuthSteps() {
        String actionHash = conch("1.19.0", """
                  - script:
                      into: digest
                      code: "return hermit.hex(hermit.fileSliceHash(vars.input.fid, 0, 1024, 'sha256'));"
                """, "");
        assertThat(messages(validate(actionHash))).contains(FileTransfers.FILE_SLICE_VERSION);
        assertThat(validate(actionHash.replace("min_crab_version: 1.19.0", "min_crab_version: 1.20.0")).errors())
                .isEmpty();

        String authHash = """
                conch: auth_hash_bad
                version: 1.0.0
                driver: http
                min_crab_version: 1.20.0
                base_url: https://upload.example.com
                title: 登录分片哈希
                description: 校验登录步骤禁止调用 fileSliceHash。
                credentials: {}
                auth:
                  steps:
                    - script:
                        into: h
                        code: "return hermit.hex(hermit.fileSliceHash('f_1', 0, 10, 'md5'));"
                actions:
                  ping:
                    title: 探活
                    description: 测试能力。
                    manual: 测试用能力说明。
                    mcp: {expose: true, read_only: true}
                    steps:
                      - set: {ok: "1"}
                    output: {ok: {type: string, description: 结果, value: "{{ok}}"}}
                    examples: [{input: {}, output: {ok: "1"}}]
                    notes: 测试
                    related: []
                """;
        assertThat(messages(validate(authHash))).contains(FileTransfers.FILE_SLICE_AUTH);
    }

    private static ValidationResult validate(String yaml) {
        ConchDoc doc = ConchParser.parse(yaml);
        return ConchValidator.validate(doc, ConchValidator.Context.of(V1_20));
    }

    private static List<String> messages(ValidationResult result) {
        return result.errors().stream().map(ValidationIssue::message).toList();
    }

    private static String conch(String minVer, String bodyStep, String preStep) {
        String prefix = indentSteps(preStep);
        String body = indentSteps(bodyStep);
        return """
                conch: chunk_demo
                version: 1.0.0
                driver: http
                min_crab_version: %s
                base_url: https://upload.example.com
                title: 分片上传示例
                description: 分片上传与切片哈希测试。
                credentials: {}
                actions:
                  upload:
                    title: 分片上传
                    description: 分片上传文件。
                    manual: 将已暂存的大文件按指定分片上传至上游接口。
                    method: POST
                    input:
                      fid: {type: file, required: true, description: 文件}
                    steps:
                %s%s      - set: {ok: "done"}
                    output: {ok: {type: string, description: 结果, value: "{{ok}}"}}
                    examples: [{input: {fid: f_1}, output: {ok: done}}]
                    notes: 测试
                    related: []
                """.formatted(minVer, prefix, body);
    }

    private static String indentSteps(String snippet) {
        if (snippet == null || snippet.isBlank()) {
            return "";
        }
        return snippet.stripTrailing().stripIndent().indent(6);
    }
}
