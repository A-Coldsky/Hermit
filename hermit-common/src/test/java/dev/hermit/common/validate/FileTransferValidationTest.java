package dev.hermit.common.validate;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.version.SemVer;

/** type: file、multipart、download：1.8.0 起可用，写法不对或版本不够时报错。 */
class FileTransferValidationTest {
    private static final String UPLOAD = """
                  - request:
                      method: POST
                      path: /upload
                      multipart:
                        note: hello
                        attachment: {file: "{{input.fid}}", filename: a.pdf, content_type: application/pdf}
            """;
    private static final String DOWNLOAD = """
                  - request: {method: GET, path: /export, download: {filename: report.pdf}}
            """;

    @Test
    void eachFeatureRequiresOneEight() {
        assertThat(messages(validate(http("1.7.0", "", UPLOAD)))).containsExactly(FileTransfers.MULTIPART_VERSION);
        assertThat(messages(validate(http("1.7.0", "", DOWNLOAD)))).containsExactly(FileTransfers.DOWNLOAD_VERSION);
        assertThat(messages(validate(fileParam(http("1.7.0", "", UPLOAD)))))
                .contains(FileTransfers.FILE_PARAM_VERSION, FileTransfers.MULTIPART_VERSION);

        assertThat(validate(http("1.8.0", "", UPLOAD)).errors()).isEmpty();
        assertThat(validate(http("1.8.0", "", DOWNLOAD)).errors()).isEmpty();
        assertThat(validate(fileParam(http("1.8.0", "", UPLOAD))).errors()).isEmpty();
        // download: false 等于没写。
        assertThat(validate(http("1.7.0", "", """
                      - request: {method: GET, path: /export, download: false}
                """)).errors()).isEmpty();
    }

    @Test
    void anOlderCrabRefusesThePackage() {
        ValidationResult old = ConchValidator.validate(
                ConchParser.parse(http("1.8.0", "", DOWNLOAD)), ConchValidator.Context.of(SemVer.parse("1.7.0")));
        assertThat(old.errors()).isNotEmpty();
    }

    @Test
    void shapesAreChecked() {
        assertThat(messages(validate(http("1.8.0", "", """
                      - request:
                          method: POST
                          path: /upload
                          form: {a: b}
                          multipart: {note: hello}
                """)))).containsExactly(FileTransfers.EXCLUSIVE);
        assertThat(messages(validate(http("1.8.0", "", """
                      - request: {method: POST, path: /upload, multipart: nope}
                """)))).containsExactly(FileTransfers.MULTIPART_TYPE);
        assertThat(messages(validate(http("1.8.0", "", """
                      - request:
                          method: POST
                          path: /upload
                          multipart:
                            attachment: {file: "{{input.fid}}", path: /etc/passwd}
                """)))).containsExactly(FileTransfers.PART_TYPE);
        assertThat(messages(validate(http("1.8.0", "", """
                      - request: {method: GET, path: /export, download: {dir: /tmp}}
                """)))).containsExactly(FileTransfers.DOWNLOAD_TYPE);
    }

    @Test
    void loginStepsCannotTransferFiles() {
        assertThat(messages(validate(http("1.8.0", """
                auth:
                  steps:
                    - request: {method: GET, path: /login, download: true}
                """, DOWNLOAD)))).containsExactly(FileTransfers.AUTH_STEPS);
    }

    @Test
    void fileParamsAreStringsInTheSchema() {
        ConchDoc doc = ConchParser.parse(fileParam(http("1.8.0", "", UPLOAD)));
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> schema = (java.util.Map<String, Object>)
                ((java.util.Map<String, Object>) doc.actions().get("list").inputJsonSchema().get("properties")).get("fid");
        assertThat(schema).containsEntry("type", "string");
        assertThat(String.valueOf(schema.get("description")))
                .startsWith("文件夹")
                .contains("fileId", "base64", "_hermit__create_upload", "call_write_capability");
    }

    @Test
    void bodyFileValidationAndVersionGate() {
        String rawUpload = """
                      - request:
                          method: PUT
                          path: /upload/raw
                          body_file: "{{input.fid}}"
                """;
        String mapUpload = """
                      - request:
                          method: PUT
                          path: /upload/raw
                          body_file: {file: "{{input.fid}}", content_type: application/pdf}
                """;
        assertThat(messages(validate16(fileParam(http("1.15.0", "", rawUpload)))))
                .containsExactly(FileTransfers.BODY_FILE_VERSION);
        assertThat(validate16(fileParam(http("1.16.0", "", rawUpload))).errors()).isEmpty();
        assertThat(validate16(fileParam(http("1.16.0", "", mapUpload))).errors()).isEmpty();

        // Five-way mutual exclusion
        assertThat(messages(validate16(fileParam(http("1.16.0", "", """
                      - request:
                          method: PUT
                          path: /upload/raw
                          json: {a: 1}
                          body_file: "{{input.fid}}"
                """))))).containsExactly(FileTransfers.BODY_FILE_EXCLUSIVE);

        // Shape errors
        assertThat(messages(validate16(fileParam(http("1.16.0", "", """
                      - request: {method: PUT, path: /upload/raw, body_file: 123}
                """))))).containsExactly(FileTransfers.BODY_FILE_TYPE);
        assertThat(messages(validate16(fileParam(http("1.16.0", "", """
                      - request: {method: PUT, path: /upload/raw, body_file: {file: "{{input.fid}}", extra: 1}}
                """))))).containsExactly(FileTransfers.BODY_FILE_TYPE);
        assertThat(messages(validate16(fileParam(http("1.16.0", "", """
                      - request: {method: PUT, path: /upload/raw, body_file: {content_type: application/pdf}}
                """))))).containsExactly(FileTransfers.BODY_FILE_TYPE);

        // Disallowed in auth.steps
        assertThat(messages(validate16(fileParam(http("1.16.0", """
                auth:
                  steps:
                    - request: {method: PUT, path: /login, body_file: "f_1"}
                """, rawUpload))))).containsExactly(FileTransfers.AUTH_STEPS);
    }

    @Test
    void inputFilesMetadataValidationAndVersionGate() {
        String templateSteps = """
                      - request:
                          method: POST
                          path: /files/init
                          json:
                            name: "{{input_files.fid.name}}"
                            size: "{{input_files.fid.size}}"
                            mime: "{{input_files.fid.mime}}"
                            sha256: "{{input_files.fid.sha256}}"
                            id: "{{input_files.fid.id}}"
                """;
        assertThat(messages(validate16(fileParam(http("1.15.0", "", templateSteps)))))
                .containsExactly(FileTransfers.INPUT_FILES_VERSION);
        assertThat(validate16(fileParam(http("1.16.0", "", templateSteps))).errors()).isEmpty();

        // Script vars.input_files also gates on 1.16.0
        String scriptSteps = """
                      - script:
                          into: summary
                          code: "return vars.input_files.fid.name + ':' + vars.input_files.fid.size;"
                """;
        assertThat(messages(validate16(fileParam(http("1.15.0", "", scriptSteps)))))
                .containsExactly(FileTransfers.INPUT_FILES_VERSION);
        assertThat(validate16(fileParam(http("1.16.0", "", scriptSteps))).errors()).isEmpty();

        // Non-file input param rejected
        assertThat(messages(validate16(fileParam(http("1.16.0", "", """
                      - set: {n: "{{input_files.order.name}}"}
                """))))).anyMatch(m -> m.contains("不是已声明的 type: file 入参"));

        // Unknown metadata field rejected
        assertThat(messages(validate16(fileParam(http("1.16.0", "", """
                      - set: {n: "{{input_files.fid.bytes}}"}
                """))))).containsExactly(FileTransfers.INPUT_FILES_SYNTAX);

        // Reserved variable cannot be written
        assertThat(messages(validate16(fileParam(http("1.16.0", "", """
                      - set: {input_files: "x"}
                """))))).anyMatch(m -> m.contains("input_files"));

        // Bracket directly after input_files rejected
        assertThat(messages(validate16(fileParam(http("1.16.0", "", """
                      - set: {n: "{{input_files['fid'].name}}"}
                """))))).contains("这里请用点号");

        // Disallowed in auth.steps
        assertThat(messages(validate16(fileParam(http("1.16.0", """
                auth:
                  steps:
                    - set: {n: "{{input_files.fid.name}}"}
                """, templateSteps))))).contains(FileTransfers.INPUT_FILES_AUTH);
    }

    @Test
    void downloadFallbackTextTypesValidationAndSessionExpiryWarning() {
        String downloadWithFallback = """
                      - request:
                          method: GET
                          path: /export
                          download:
                            filename: report.pdf
                            fallback_text_types: ["application/json", "text/*"]
                """;
        assertThat(messages(validate16(http("1.15.0", "", downloadWithFallback))))
                .containsExactly(FileTransfers.FALLBACK_TEXT_TYPES_VERSION);
        assertThat(validate16(http("1.16.0", "", downloadWithFallback)).errors()).isEmpty();

        // Bad fallback_text_types shapes
        assertThat(messages(validate16(http("1.16.0", "", """
                      - request:
                          method: GET
                          path: /export
                          download: {fallback_text_types: []}
                """)))).containsExactly(FileTransfers.FALLBACK_TEXT_TYPES_TYPE);
        assertThat(messages(validate16(http("1.16.0", "", """
                      - request:
                          method: GET
                          path: /export
                          download: {fallback_text_types: ["not-a-mime"]}
                """)))).containsExactly(FileTransfers.FALLBACK_TEXT_TYPES_TYPE);

        // Body-only expired_when warning fires on plain download, suppressed when fallback_text_types is set
        String authExpiredBody = """
                auth:
                  expired_when:
                    - {status: 200, contains: "请重新登录"}
                """;
        ValidationResult withoutFallback = validate16(http("1.16.0", authExpiredBody, DOWNLOAD));
        assertThat(withoutFallback.warnings()).extracting(ValidationIssue::message)
                .anyMatch(m -> m.contains("fallback_text_types"));
        ValidationResult withFallback = validate16(http("1.16.0", authExpiredBody, downloadWithFallback));
        assertThat(withFallback.warnings()).extracting(ValidationIssue::message)
                .noneMatch(m -> m.contains("download 请求不扫描"));
    }

    @Test
    void downloadFromJsonValidationVersionGatePathsAndRestrictions() {
        String fromJsonSteps = """
                      - request:
                          method: POST
                          path: /export-json
                          download:
                            from_json: "$.data.items[0]['raw.file']"
                            filename_json: "$.data.name"
                            content_type_json: "$['content-type']"
                            filename: fallback.xlsx
                """;
        // Version gate: 1.16.0 rejected, 1.17.0 accepted
        assertThat(messages(validate17(http("1.16.0", "", fromJsonSteps))))
                .containsExactly(FileTransfers.FROM_JSON_VERSION);
        assertThat(validate17(http("1.17.0", "", fromJsonSteps)).errors()).isEmpty();

        // from_json and fallback_text_types are mutually exclusive
        assertThat(messages(validate17(http("1.17.0", "", """
                      - request:
                          method: POST
                          path: /export
                          download:
                            from_json: "$.data.file"
                            fallback_text_types: ["application/json", "text/html"]
                """))))
                .containsExactly(FileTransfers.FROM_JSON_EXCLUSIVE);

        // filename_json / content_type_json without from_json rejected
        assertThat(messages(validate17(http("1.17.0", "", """
                      - request:
                          method: GET
                          path: /export
                          download: {filename_json: "$.name"}
                """))))
                .containsExactly(FileTransfers.FROM_JSON_META_REQUIRES_SOURCE);
        assertThat(messages(validate17(http("1.16.0", "", """
                      - request:
                          method: GET
                          path: /export
                          download: {content_type_json: "$.mime"}
                """))))
                .containsExactlyInAnyOrder(FileTransfers.FROM_JSON_META_REQUIRES_SOURCE, FileTransfers.FROM_JSON_VERSION);

        // Invalid JSON path syntax rejected (wildcards, recursive descent, filters, missing $, leading zero, non-string)
        for (String bad : java.util.List.of(
                "\"\"", "\"data.file\"", "\"$\"", "\"$..file\"", "\"$.data.*\"",
                "\"$.items[?(@.id==1)].file\"", "\"$.items[-1]\"", "\"$.items[01]\"", "123")) {
            assertThat(messages(validate17(http("1.17.0", "", """
                          - request:
                              method: GET
                              path: /export
                              download: {from_json: %s}
                    """.formatted(bad)))))
                    .as("bad from_json=%s", bad)
                    .containsExactly("download.from_json " + FileTransfers.FROM_JSON_PATH_TYPE);
        }

        // Disallowed in auth.steps & alive_check
        assertThat(messages(validate17(http("1.17.0", """
                auth:
                  steps:
                    - request: {method: GET, path: /login, download: {from_json: "$.file"}}
                """, "- request: {method: GET, path: /list}"))))
                .contains(FileTransfers.AUTH_STEPS);
        assertThat(messages(validate17(http("1.17.0", """
                auth:
                  alive_check:
                    request: {method: GET, path: /me, download: {from_json: "$.file"}}
                """, "- request: {method: GET, path: /list}"))))
                .contains(FileTransfers.AUTH_STEPS);

        // Body-only expired_when warning suppressed when download.from_json is configured
        String authExpiredBody = """
                auth:
                  expired_when:
                    - {status: 200, json_equals: {"$.code": 40100}}
                """;
        ValidationResult withFromJson = validate17(http("1.17.0", authExpiredBody, fromJsonSteps));
        assertThat(withFromJson.errors()).isEmpty();
        assertThat(withFromJson.warnings()).extracting(ValidationIssue::message)
                .noneMatch(m -> m.contains("download 请求不扫描"));

        // JsonFilePath parser unit sanity
        assertThat(JsonFilePath.parse("$.data.files[0]['a.b'][\"c\\\"d\"]").segments())
                .containsExactly(
                        new JsonFilePath.Field("data"),
                        new JsonFilePath.Field("files"),
                        new JsonFilePath.Index(0),
                        new JsonFilePath.Field("a.b"),
                        new JsonFilePath.Field("c\"d"));
    }

    private static String fileParam(String yaml) {
        return yaml.replace("fid: {type: integer, description: 文件夹}", "fid: {type: file, description: 文件夹}")
                .replace("input: {fid: 1, order: receiveDate}", "input: {fid: f_1, order: receiveDate}");
    }

    /** 回归：没写过 input_files 的旧版本包引用它，仍然提示要升到 1.16.0；自己写过它的旧包当普通变量。 */
    @Test
    void inputFilesIsOnlyReservedFromOneSixteen() {
        String steps = """
                      - request: {method: GET, path: /files}
                      - extract:
                          input_files: {jsonpath: "$.data"}
                      - set:
                          first: "{{input_files.name}}"
                """;
        assertThat(validate16(http("1.15.0", "", steps)).errors()).isEmpty();
        assertThat(validate16(http("1.16.0", "", steps)).errors())
                .extracting(ValidationIssue::code)
                .contains(ValidationCodes.RESERVED_VARIABLE);
        String onlyReads = """
                      - request: {method: GET, path: /files}
                      - set:
                          first: "{{input_files.doc.name}}"
                """;
        assertThat(validate16(http("1.15.0", "", onlyReads)).errors())
                .extracting(ValidationIssue::message)
                .contains(FileTransfers.INPUT_FILES_VERSION);
    }

    private static ValidationResult validate(String yaml) {
        return ConchValidator.validate(ConchParser.parse(yaml), ConchValidator.Context.of(SemVer.parse("1.8.0")));
    }

    private static ValidationResult validate16(String yaml) {
        return ConchValidator.validate(ConchParser.parse(yaml), ConchValidator.Context.of(SemVer.parse("1.16.0")));
    }

    private static ValidationResult validate17(String yaml) {
        return ConchValidator.validate(ConchParser.parse(yaml), ConchValidator.Context.of(SemVer.parse("1.17.0")));
    }

    private static java.util.List<String> messages(ValidationResult result) {
        return result.errors().stream().map(ValidationIssue::message).toList();
    }

    private static String http(String version, String auth, String steps) {
        return http(version, auth, steps, "value: {type: string, description: 结果, value: ok}");
    }

    private static String http(String version, String auth, String steps, String output) {
        String authBlock = auth == null || auth.isBlank() ? "" : auth.stripIndent();
        return """
                conch: mail_box
                version: 1.0.0
                driver: http
                min_crab_version: %s
                title: 标题
                description: 说明
                credentials:
                  password: {type: secret, required: true, label: 密码}
                %s
                actions:
                  list:
                    title: 查询
                    description: 说明
                    input:
                      fid: {type: integer, description: 文件夹}
                      order: {type: string, description: 排序}
                    output:
                      %s
                    examples:
                      - input: {fid: 1, order: receiveDate}
                        output: {value: ok}
                    notes: 注意
                    related: []
                    steps:
                %s
                """.formatted(version, authBlock, output.stripIndent().strip(), steps.stripIndent().indent(6).stripTrailing());
    }
}
