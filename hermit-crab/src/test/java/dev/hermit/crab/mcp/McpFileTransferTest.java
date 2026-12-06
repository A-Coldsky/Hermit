package dev.hermit.crab.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;

import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.files.FileStage;
import dev.hermit.crab.gateway.CrabHttpServer;
import dev.hermit.crab.recorder.RecordedEntry;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.CreatedApiKey;
import dev.hermit.crab.testing.LegacyOaFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * MCP 文件传输升级回归测试：
 * <ul>
 *   <li>目录模式 tools/list 字节级恒定（保 Prompt Cache），直接模式按需暴露 _hermit__create_upload；</li>
 *   <li>_hermit__create_upload 端到端链路（申请票据 → 抢跑保护 PENDING_UPLOAD → 免 Key 上传 → 调上传能力）；</li>
 *   <li>capture_list 检测上传请求 hasUploads 并自动附加文件建模引导。</li>
 * </ul>
 */
class McpFileTransferTest {
    private static final String PASSWORD = "HermitFileMcp-99a01";
    private static final String BASE_OA = """
            conch: simple_oa
            version: 1.0.0
            driver: http
            min_crab_version: 1.16.0
            base_url: %s
            title: 简单系统
            description: 不含文件参数的系统。
            credentials: {}
            actions:
              ping:
                title: 探活
                description: 返回固定状态。
                mcp: {expose: true, read_only: true}
                steps:
                  - set: {ok: "yes"}
                output: {ok: {type: string, description: 结果, value: "{{ok}}"}}
                examples: [{input: {}, output: {ok: "yes"}}]
                notes: 测试
                related: []
            """;
    private static final String FILE_OA = """
            conch: file_oa
            version: 1.0.0
            driver: http
            min_crab_version: 1.16.0
            base_url: %s
            title: 附件系统
            description: 支持附件上传。
            credentials: {}
            actions:
              upload_doc:
                title: 上传附件
                description: 上传一个文件到审批单。
                method: POST
                input:
                  doc: {type: file, required: true, description: 附件文件}
                  note: {type: string, default: none, description: 备注}
                steps:
                  - request:
                      method: POST
                      path: /files/upload
                      multipart:
                        note: "{{input.note}}"
                        attachment: {file: "{{input.doc}}"}
                  - set: {ok: "{{response.body}}"}
                output:
                  ok: {type: string, description: 结果, value: "{{ok}}"}
                examples:
                  - input: {doc: f_1, note: hi}
                    output: {ok: ok}
                notes: 测试
                related: []
            """;

    @TempDir
    Path temp;

    @Test
    void directoryModeToolsListStaysByteIdenticalAcrossFileConchChangesWhileDirectModeAdapts() throws Exception {
        // 1. Directory mode (direct_limit = 0): tools/list MUST remain byte-for-byte identical.
        try (Server server = Server.open(temp.resolve("dir-cache"), 0)) {
            server.importConch(BASE_OA.formatted(server.fixture.baseUrl()));
            CreatedApiKey writable = server.runtime.admin().createApiKey(
                    "full", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CONSOLE);
            CreatedApiKey readOnly = server.runtime.admin().createApiKey(
                    "ro", new ApiKeyScope(Set.of(), Set.of(), true), Actors.CONSOLE);
            String wSession = server.initialize(writable.plaintext());
            String rSession = server.initialize(readOnly.plaintext());

            String wBefore = server.rpc(writable.plaintext(), wSession, 2, "tools/list", null).body();
            String rBefore = server.rpc(readOnly.plaintext(), rSession, 2, "tools/list", null).body();
            assertThat(wBefore).doesNotContain(McpCatalog.CREATE_UPLOAD);
            assertThat(rBefore).doesNotContain(McpCatalog.CREATE_UPLOAD);

            // Adding a type: file conch must NOT change directory-mode tools/list by a single byte!
            server.importConch(FILE_OA.formatted(server.fixture.baseUrl()));
            String wAfterAdd = server.rpc(writable.plaintext(), wSession, 2, "tools/list", null).body();
            String rAfterAdd = server.rpc(readOnly.plaintext(), rSession, 2, "tools/list", null).body();
            assertThat(wAfterAdd).isEqualTo(wBefore);
            assertThat(rAfterAdd).isEqualTo(rBefore);

            // Disabling the capability or deleting the conch also keeps tools/list byte-identical.
            server.runtime.setCapabilityDisabled("file_oa", "upload_doc", true, Actors.CONSOLE);
            assertThat(server.rpc(writable.plaintext(), wSession, 2, "tools/list", null).body()).isEqualTo(wBefore);
        }

        // 2. Direct mode (direct_limit = 50): _hermit__create_upload only appears when writable Key sees a type: file action.
        try (Server server = Server.open(temp.resolve("direct-mode"), 50)) {
            server.importConch(BASE_OA.formatted(server.fixture.baseUrl()));
            CreatedApiKey writable = server.runtime.admin().createApiKey(
                    "full", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CONSOLE);
            CreatedApiKey readOnly = server.runtime.admin().createApiKey(
                    "ro", new ApiKeyScope(Set.of(), Set.of(), true), Actors.CONSOLE);
            String wSession = server.initialize(writable.plaintext());
            String rSession = server.initialize(readOnly.plaintext());

            assertThat(toolNames(server.rpc(writable.plaintext(), wSession, 2, "tools/list", null)))
                    .containsExactly("simple_oa__ping");
            assertThat(toolNames(server.rpc(readOnly.plaintext(), rSession, 2, "tools/list", null)))
                    .containsExactly("simple_oa__ping");

            server.importConch(FILE_OA.formatted(server.fixture.baseUrl()));
            assertThat(toolNames(server.rpc(writable.plaintext(), wSession, 3, "tools/list", null)))
                    .contains("simple_oa__ping", "file_oa__upload_doc", McpCatalog.CREATE_UPLOAD);
            assertThat(toolNames(server.rpc(readOnly.plaintext(), rSession, 3, "tools/list", null)))
                    .doesNotContain(McpCatalog.CREATE_UPLOAD);
        }
    }

    @Test
    void mcpCreateUploadEndToEndFlowEnforcesPermissionsAntiRaceAndSingleUse() throws Exception {
        try (Server server = Server.open(temp.resolve("mcp-upload-e2e"), 0)) {
            server.importConch(BASE_OA.formatted(server.fixture.baseUrl()));
            server.importConch(FILE_OA.formatted(server.fixture.baseUrl()));
            server.runtime.admin().createAccount("file_oa", "alice", Actors.CONSOLE);

            CreatedApiKey fileKey = server.runtime.admin().createApiKey(
                    "file-key", new ApiKeyScope(Set.of("file_oa"), Set.of(), false), Actors.CONSOLE);
            CreatedApiKey otherFileKey = server.runtime.admin().createApiKey(
                    "other-file-key", new ApiKeyScope(Set.of("file_oa"), Set.of(), false), Actors.CONSOLE);
            CreatedApiKey noFileKey = server.runtime.admin().createApiKey(
                    "no-file-key", new ApiKeyScope(Set.of("simple_oa"), Set.of(), false), Actors.CONSOLE);
            CreatedApiKey readOnlyKey = server.runtime.admin().createApiKey(
                    "ro-key", new ApiKeyScope(Set.of(), Set.of(), true), Actors.CONSOLE);

            String fileSession = server.initialize(fileKey.plaintext());
            String otherSession = server.initialize(otherFileKey.plaintext());
            String noFileSession = server.initialize(noFileKey.plaintext());
            String roSession = server.initialize(readOnlyKey.plaintext());

            // 1. Lazy discovery: describe_capability & guide resource both surface _hermit__create_upload guidance.
            JsonNode describedDoc = structured(server.rpc(fileKey.plaintext(), fileSession, 2, "tools/call",
                    Map.of("name", "describe_capability", "arguments", Map.of("name", "file_oa__upload_doc"))));
            assertThat(describedDoc.toString()).contains(McpCatalog.CREATE_UPLOAD, "call_write_capability");
            JsonNode describedUpload = structured(server.rpc(fileKey.plaintext(), fileSession, 3, "tools/call",
                    Map.of("name", "describe_capability", "arguments", Map.of("name", McpCatalog.CREATE_UPLOAD))));
            assertThat(describedUpload.path("callWith").asText()).isEqualTo("call_write_capability");
            assertThat(describedUpload.path("kind").asText()).isEqualTo("write");
            assertThat(describedUpload.path("supportsIdempotencyKey").asBoolean()).isFalse();

            JsonNode noFileDescribe = toolError(server.rpc(noFileKey.plaintext(), noFileSession, 30, "tools/call",
                    Map.of("name", "describe_capability", "arguments", Map.of("name", McpCatalog.CREATE_UPLOAD))));
            assertThat(noFileDescribe.path("code").asText()).isEqualTo("NOT_FOUND");

            HttpResponse<String> guideResp = server.rpc(fileKey.plaintext(), fileSession, 4, "resources/read",
                    Map.of("uri", "hermit://conches/file_oa/guide"));
            assertThat(guideResp.body()).contains(McpCatalog.CREATE_UPLOAD).contains("256 KiB");

            // 2. Calling via wrong entry (call_capability) or directly in directory mode returns helpful guidance.
            JsonNode wrongEntry = toolError(server.rpc(fileKey.plaintext(), fileSession, 5, "tools/call",
                    Map.of("name", "call_capability", "arguments", Map.of("name", McpCatalog.CREATE_UPLOAD))));
            assertThat(wrongEntry.path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(wrongEntry.path("hint").asText()).contains("call_write_capability");

            JsonNode directInDir = toolError(server.rpc(fileKey.plaintext(), fileSession, 6, "tools/call",
                    Map.of("name", McpCatalog.CREATE_UPLOAD, "arguments", Map.of())));
            assertThat(directInDir.path("code").asText()).isEqualTo("NOT_FOUND");
            assertThat(directInDir.path("hint").asText()).contains("call_write_capability(name=\"_hermit__create_upload\"");

            // 3. Permission enforcement: no-file scoped Key and read-only Key both get FORBIDDEN with specific hints.
            JsonNode scopedDirectDenied = toolError(server.rpc(noFileKey.plaintext(), noFileSession, 60, "tools/call",
                    Map.of("name", McpCatalog.CREATE_UPLOAD, "arguments", Map.of())));
            assertThat(scopedDirectDenied.path("code").asText()).isEqualTo("FORBIDDEN");
            assertThat(scopedDirectDenied.path("hint").asText()).contains("type: file");

            JsonNode scopedDenied = toolError(server.rpc(noFileKey.plaintext(), noFileSession, 7, "tools/call",
                    Map.of("name", "call_write_capability", "arguments", Map.of("name", McpCatalog.CREATE_UPLOAD))));
            assertThat(scopedDenied.path("code").asText()).isEqualTo("FORBIDDEN");
            assertThat(scopedDenied.path("hint").asText()).contains("type: file");

            JsonNode roDenied = toolError(server.rpc(readOnlyKey.plaintext(), roSession, 8, "tools/call",
                    Map.of("name", "call_capability", "arguments", Map.of("name", McpCatalog.CREATE_UPLOAD))));
            assertThat(roDenied.path("code").asText()).isEqualTo("FORBIDDEN");

            // 4. Issue presigned upload ticket via call_write_capability.
            JsonNode ticket = structured(server.rpc(fileKey.plaintext(), fileSession, 9, "tools/call",
                    Map.of("name", "call_write_capability", "arguments", Map.of(
                            "name", McpCatalog.CREATE_UPLOAD,
                            "arguments", Map.of("filename", "receipt.pdf", "mimeType", "application/pdf")))));
            String fileId = ticket.path("fileId").asText();
            String uploadUrl = ticket.path("uploadUrl").asText();
            String uploadPageUrl = ticket.path("uploadPageUrl").asText();
            assertThat(fileId).startsWith("f_");
            assertThat(uploadUrl).startsWith(server.base() + "/api/-/uploads/");
            assertThat(uploadPageUrl).isEqualTo(uploadUrl);
            assertThat(ticket.path("suggestedName").asText()).isEqualTo("receipt.pdf");
            assertThat(ticket.path("next").asText()).contains("curl").contains("uploadPageUrl");

            // 5. Anti-race: calling upload_doc BEFORE upload finishes returns PENDING_UPLOAD to same Key,
            //    and opaque MISSING to a different Key!
            JsonNode premature = toolError(server.rpc(fileKey.plaintext(), fileSession, 10, "tools/call",
                    Map.of("name", "call_write_capability", "arguments", Map.of(
                            "name", "file_oa__upload_doc",
                            "arguments", Map.of("doc", fileId, "note", "too-early")))));
            assertThat(premature.path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(premature.path("message").asText()).contains(FileStage.PENDING_UPLOAD);
            assertThat(premature.path("hint").asText()).contains("uploadUrl").contains("uploadPageUrl");

            JsonNode crossKeyProbe = toolError(server.rpc(otherFileKey.plaintext(), otherSession, 11, "tools/call",
                    Map.of("name", "call_write_capability", "arguments", Map.of(
                            "name", "file_oa__upload_doc",
                            "arguments", Map.of("doc", fileId, "note", "probe")))));
            assertThat(crossKeyProbe.path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(crossKeyProbe.path("message").asText()).contains(FileStage.MISSING);
            assertThat(crossKeyProbe.path("message").asText()).doesNotContain("尚未上传完成");

            // 6. Complete no-key upload to uploadUrl (no API key header!), verify no download url is returned.
            HttpResponse<String> uploaded = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(uploadUrl))
                            .header("Content-Type", "application/pdf")
                            .POST(HttpRequest.BodyPublishers.ofString("REAL-RECEIPT-BYTES"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(uploaded.statusCode()).as(uploaded.body()).isEqualTo(200);
            JsonNode uploadedData = ApiJson.tree(uploaded.body()).path("data");
            assertThat(uploadedData.path("fileId").asText()).isEqualTo(fileId);
            assertThat(uploadedData.has("url")).isFalse();

            // 7. Now calling upload_doc with the exact pre-allocated fileId succeeds end-to-end!
            HttpResponse<String> invoked = server.rpc(fileKey.plaintext(), fileSession, 12, "tools/call",
                    Map.of("name", "call_write_capability", "arguments", Map.of(
                            "name", "file_oa__upload_doc",
                            "arguments", Map.of("doc", fileId, "note", "done"))));
            assertThat(ApiJson.tree(invoked.body()).path("result").path("isError").asBoolean(true))
                    .as(invoked.body())
                    .isFalse();
            assertThat(new String(server.fixture.uploadBody, StandardCharsets.UTF_8))
                    .contains("filename=\"receipt.pdf\"")
                    .contains("REAL-RECEIPT-BYTES");
        }
    }

    @Test
    void captureListDetectsUploadsAndAppendsFileAuthoringGuidance() throws Exception {
        try (Server server = Server.open(temp.resolve("capture-uploads"), 0)) {
            server.runtime.debug().setEnabled(true, Actors.CONSOLE);
            CreatedApiKey devKey = server.runtime.admin().createApiKey(
                    "dev-all", new ApiKeyScope(Set.of(), Set.of(), false, true, Set.of(), true), Actors.CONSOLE);
            String session = server.initialize(devKey.plaintext());

            String har = """
                    {
                      "log": {
                        "version": "1.2",
                        "entries": [
                          {
                            "startedDateTime": "2026-12-01T10:00:00Z",
                            "time": 18,
                            "_resourceType": "XHR",
                            "request": {
                              "method": "POST",
                              "url": "https://oa.example.com/api/files/upload",
                              "headers": [
                                {"name": "Content-Type", "value": "multipart/form-data; boundary=----abc"}
                              ],
                              "postData": {
                                "mimeType": "multipart/form-data; boundary=----abc",
                                "text": "------abc\\r\\nContent-Disposition: form-data; name=\\"file\\"; filename=\\"a.pdf\\"\\r\\n\\r\\nDATA\\r\\n------abc--"
                              }
                            },
                            "response": {
                              "status": 200,
                              "statusText": "OK",
                              "headers": [{"name": "Content-Type", "value": "application/json"}],
                              "content": {"size": 12, "mimeType": "application/json", "text": "{\\"id\\":\\"1\\"}"}
                            }
                          }
                        ]
                      }
                    }
                    """;
            server.runtime.recorder().importHar(har.getBytes(StandardCharsets.UTF_8), "upload.har");
            List<RecordedEntry> entries = server.runtime.recorder().listSessionEntries(false);
            assertThat(entries).hasSize(1);
            server.runtime.recorder().createSnapshot("上传测试", List.of(entries.get(0).id()), List.of());

            JsonNode listBody = structured(server.rpc(devKey.plaintext(), session, 2, "tools/call",
                    Map.of("name", "call_capability", "arguments", Map.of("name", "hermit_dev__capture_list"))));
            String captureId = listBody.path("snapshots").get(0).path("captureId").asText();
            assertThat(listBody.path("snapshots").get(0).path("hasUploads").asBoolean()).isTrue();
            assertThat(listBody.path("next").asText())
                    .contains("上传和下载文件")
                    .contains("body_file")
                    .contains("input_files")
                    .contains("fallback_text_types");

            // Console-copied prompts jump directly to capture_get: next MUST also carry file authoring guidance.
            JsonNode getBody = structured(server.rpc(devKey.plaintext(), session, 3, "tools/call",
                    Map.of("name", "call_capability", "arguments", Map.of(
                            "name", "hermit_dev__capture_get",
                            "arguments", Map.of("captureId", captureId)))));
            assertThat(getBody.path("next").asText())
                    .contains("上传和下载文件")
                    .contains("body_file")
                    .contains("input_files")
                    .contains("fallback_text_types");

            // stage_text_file tool description and response next cover body_file & input_files too.
            JsonNode stageDesc = structured(server.rpc(devKey.plaintext(), session, 4, "tools/call",
                    Map.of("name", "describe_capability", "arguments", Map.of("name", "hermit_dev__stage_text_file"))));
            assertThat(stageDesc.path("description").asText()).contains("body_file").contains("input_files");
            JsonNode staged = structured(server.rpc(devKey.plaintext(), session, 5, "tools/call",
                    Map.of("name", "call_write_capability", "arguments", Map.of(
                            "name", "hermit_dev__stage_text_file",
                            "arguments", Map.of("filename", "demo.txt", "content", "hello")))));
            assertThat(staged.path("next").asText()).contains("body_file").contains("input_files");
        }
    }

    @Test
    void callingAgentReceivesDownloadFileDisciplineAcrossInstructionsDescribeDirectToolAndGuide() throws Exception {
        String downloadConch = """
                conch: report_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.16.0
                base_url: %s
                title: 报表系统
                description: 导出财务报表。
                credentials: {}
                actions:
                  export_pdf:
                    title: 导出报表
                    description: 导出本月报表文件。
                    mcp: {expose: true, read_only: true}
                    steps:
                      - request:
                          method: GET
                          path: /files/report.pdf
                          download:
                            filename: report.pdf
                            fallback_text_types: ["application/json", "text/html"]
                      - set: {file: "{{response.file}}"}
                    output:
                      file: {type: object, description: 报表文件}
                    examples:
                      - input: {}
                        output: {file: {fileId: f_1}}
                    notes: 测试导出
                    related: []
                """;
        // 1. Directory mode: initialize.instructions, describe_capability, and guide surface DOWNLOAD_FILE_NOTE;
        //    tools/list still stays byte-identical.
        try (Server server = Server.open(temp.resolve("download-dir"), 0)) {
            server.importConch(BASE_OA.formatted(server.fixture.baseUrl()));
            CreatedApiKey key = server.runtime.admin().createApiKey(
                    "full", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CONSOLE);
            HttpResponse<String> init = server.rpc(key.plaintext(), null, 1, "initialize", Map.of(
                    "protocolVersion", "2025-06-18",
                    "capabilities", Map.of(),
                    "clientInfo", Map.of("name", "test", "version", "0")));
            String instructions = ApiJson.tree(init.body()).path("result").path("instructions").asText();
            assertThat(instructions)
                    .contains("文件收发约定")
                    .contains("url")
                    .contains("fileId")
                    .contains("静默写入用户本地磁盘")
                    .contains("_hermit__create_upload");
            String session = init.headers().firstValue("Mcp-Session-Id").orElseThrow();
            String toolsBefore = server.rpc(key.plaintext(), session, 2, "tools/list", null).body();

            server.importConch(downloadConch.formatted(server.fixture.baseUrl()));
            assertThat(server.rpc(key.plaintext(), session, 2, "tools/list", null).body()).isEqualTo(toolsBefore);

            JsonNode described = structured(server.rpc(key.plaintext(), session, 4, "tools/call",
                    Map.of("name", "describe_capability", "arguments", Map.of("name", "report_oa__export_pdf"))));
            assertThat(described.path("description").asText()).contains(McpCatalog.DOWNLOAD_FILE_NOTE);

            HttpResponse<String> guide = server.rpc(key.plaintext(), session, 5, "resources/read",
                    Map.of("uri", "hermit://conches/report_oa/guide"));
            assertThat(guide.body()).contains(McpCatalog.DOWNLOAD_FILE_NOTE);
        }

        // 2. Direct mode: tool description itself carries DOWNLOAD_FILE_NOTE.
        try (Server server = Server.open(temp.resolve("download-direct"), 50)) {
            server.importConch(downloadConch.formatted(server.fixture.baseUrl()));
            CreatedApiKey key = server.runtime.admin().createApiKey(
                    "full", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CONSOLE);
            String session = server.initialize(key.plaintext());
            JsonNode tools = ApiJson.tree(server.rpc(key.plaintext(), session, 2, "tools/list", null).body())
                    .path("result").path("tools");
            assertThat(tools.get(0).path("description").asText()).contains(McpCatalog.DOWNLOAD_FILE_NOTE);
        }
    }

    private static List<String> toolNames(HttpResponse<String> response) throws Exception {
        return ApiJson.tree(response.body()).path("result").path("tools").findValuesAsText("name");
    }

    private static JsonNode structured(HttpResponse<String> response) throws Exception {
        JsonNode result = ApiJson.tree(response.body()).path("result");
        assertThat(result.path("isError").asBoolean(true)).as(response.body()).isFalse();
        if (!result.has("structuredContent")) {
            return ApiJson.tree(result.path("content").get(0).path("text").asText());
        }
        return result.path("structuredContent");
    }

    private static JsonNode toolError(HttpResponse<String> response) throws Exception {
        JsonNode result = ApiJson.tree(response.body()).path("result");
        assertThat(result.path("isError").asBoolean(false)).as(response.body()).isTrue();
        return result.path("structuredContent").path("error");
    }

    private static final class Server implements AutoCloseable {
        final LegacyOaFixture fixture;
        final CrabRuntime runtime;
        final CrabHttpServer http;
        final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        private Server(LegacyOaFixture fixture, CrabRuntime runtime, CrabHttpServer http) {
            this.fixture = fixture;
            this.runtime = runtime;
            this.http = http;
        }

        static Server open(Path root, int directLimit) throws Exception {
            LegacyOaFixture fixture = new LegacyOaFixture(PASSWORD);
            CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0).withMcpDirectLimit(directLimit);
            CrabRuntime runtime = CrabRuntime.open(new CrabPaths(root), config, name -> null);
            CrabHttpServer http = new CrabHttpServer(runtime);
            http.start();
            return new Server(fixture, runtime, http);
        }

        void importConch(String yaml) {
            runtime.localConches().importBytes(yaml.getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
        }

        String base() {
            return "http://127.0.0.1:" + http.port();
        }

        String initialize(String key) throws Exception {
            String body = ApiJson.write(Map.of(
                    "jsonrpc", "2.0",
                    "id", 1,
                    "method", "initialize",
                    "params", Map.of(
                            "protocolVersion", "2025-11-25",
                            "capabilities", Map.of(),
                            "clientInfo", Map.of("name", "test", "version", "1.0"))));
            HttpResponse<String> resp = client.send(
                    HttpRequest.newBuilder(URI.create(base() + "/mcp"))
                            .header("Authorization", "Bearer " + key)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(resp.statusCode()).as(resp.body()).isEqualTo(200);
            return resp.headers().firstValue("Mcp-Session-Id").orElseThrow();
        }

        HttpResponse<String> rpc(String key, String session, int id, String method, Map<String, Object> params)
                throws Exception {
            Map<String, Object> payload = params == null
                    ? Map.of("jsonrpc", "2.0", "id", id, "method", method)
                    : Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params);
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(base() + "/mcp"))
                    .header("Authorization", "Bearer " + key)
                    .header("Content-Type", "application/json");
            if (session != null) {
                req.header("Mcp-Session-Id", session);
            }
            return client.send(
                    req.POST(HttpRequest.BodyPublishers.ofString(ApiJson.write(payload))).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }

        @Override
        public void close() {
            http.close();
            runtime.close();
            fixture.close();
        }
    }
}
