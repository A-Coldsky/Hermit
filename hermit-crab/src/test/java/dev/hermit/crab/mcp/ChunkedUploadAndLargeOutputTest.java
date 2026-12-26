package dev.hermit.crab.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.crab.config.ConfigFileException;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.config.CrabConfigLoader;
import dev.hermit.crab.files.FileStage;
import dev.hermit.crab.files.FileStageSettings;
import dev.hermit.crab.files.StagedFile;
import dev.hermit.crab.gateway.CrabHttpServer;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.runtime.InvokeOutcome;
import dev.hermit.crab.runtime.InvokeRequest;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyPrincipal;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.CreatedApiKey;

class ChunkedUploadAndLargeOutputTest {

    @TempDir
    Path temp;

    @Test
    void bodyFileChunkedUploadWithRepeatAndFileSliceHashReassemblesExactBytes() throws Exception {
        byte[] original = new byte[10_000];
        for (int i = 0; i < original.length; i++) {
            original[i] = (byte) ((i * 73 + 19) & 0xFF);
        }

        List<byte[]> receivedChunks = new CopyOnWriteArrayList<>();
        List<String> receivedRanges = new CopyOnWriteArrayList<>();
        List<String> receivedMd5s = new CopyOnWriteArrayList<>();
        List<String> receivedSha256s = new CopyOnWriteArrayList<>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/chunks", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            receivedChunks.add(body);
            receivedRanges.add(exchange.getRequestHeaders().getFirst("X-Range"));
            receivedMd5s.add(exchange.getRequestHeaders().getFirst("Content-MD5"));
            receivedSha256s.add(exchange.getRequestHeaders().getFirst("X-Chunk-Sha256"));
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        upstream.start();
        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("chunk-run")), CrabConfig.defaults())) {
            String baseUrl = "http://127.0.0.1:" + upstream.getAddress().getPort();
            String yaml = """
                    conch: chunk_uploader
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.20.0
                    base_url: %s
                    title: 分片上传测试
                    description: 按 4096 字节分片上传并校验每片 MD5 与 SHA256。
                    credentials: {}
                    actions:
                      upload_chunks:
                        title: 分片上传
                        description: 分片上传大文件。
                        manual: 按 4096 字节分片上传暂存文件。
                        method: POST
                        input:
                          doc: {type: file, required: true, description: 文件}
                        steps:
                          - set: {chunk_size: "4096", offset: "0", done: "false"}
                          - repeat:
                              max: 10
                              steps:
                                - script:
                                    code: |
                                      var total = vars.input_files.doc.size;
                                      var off = Number(vars.offset);
                                      var cs = Number(vars.chunk_size);
                                      var len = Math.min(cs, total - off);
                                      var md5b64 = hermit.base64(hermit.fileSliceHash(vars.input.doc, off, len, "md5"));
                                      var shaHex = hermit.hex(hermit.fileSliceHash(vars.input.doc, off, len, "sha256"));
                                      var nextOff = off + len;
                                      return {
                                        cur_offset: off,
                                        cur_len: len,
                                        range_hdr: off + "-" + (off + len - 1) + "/" + total,
                                        chunk_md5: md5b64,
                                        chunk_sha256: shaHex,
                                        offset: nextOff,
                                        done: nextOff >= total ? "true" : "false"
                                      };
                                - request:
                                    method: PUT
                                    path: /chunks
                                    headers:
                                      X-Range: "{{range_hdr}}"
                                      Content-MD5: "{{chunk_md5}}"
                                      X-Chunk-Sha256: "{{chunk_sha256}}"
                                    body_file:
                                      file: "{{input.doc}}"
                                      offset: "{{cur_offset}}"
                                      length: "{{cur_len}}"
                                      content_type: application/octet-stream
                              until: {equals: {done: "true"}}
                        output:
                          rounds: {type: integer, description: 上传分片数, value: "{{loop.rounds}}"}
                        examples:
                          - input: {doc: f_1}
                            output: {rounds: 3}
                        notes: 测试
                        related: []
                      probe_hash:
                        title: 直接按字符串算切片哈希
                        description: 验证 fileSliceHash 自身强制按 API Key 隔离。
                        manual: 测试隔离。
                        mcp: {expose: true, read_only: true}
                        input:
                          raw_id: {type: string, required: true, description: 文件编号}
                        steps:
                          - script:
                              into: digest
                              code: |
                                return hermit.hex(hermit.fileSliceHash(vars.input.raw_id, 0, 4, "sha256"));
                        output: {digest: {type: string, description: 摘要, value: "{{digest}}"}}
                        examples: [{input: {raw_id: f_1}, output: {digest: abc}}]
                        notes: 测试
                        related: []
                    """.formatted(baseUrl);
            runtime.localConches().importBytes(yaml.getBytes(StandardCharsets.UTF_8), Actors.CONSOLE, true);
            runtime.admin().createAccount("chunk_uploader", "alice", Actors.CONSOLE);

            ApiKeyPrincipal ownerKey = principal("k_owner");
            StagedFile staged = runtime.fileStage().store(original, "big.bin", "application/octet-stream", "k_owner");
            StagedFile otherKeyFile = runtime.fileStage().store("secret".getBytes(StandardCharsets.UTF_8), "other.bin", "application/octet-stream", "k_other");

            InvokeOutcome exec = runtime.invoker().invoke(
                    InvokeRequest.of(ownerKey, "chunk_uploader", "upload_chunks", Map.of("doc", staged.fileId()), "trace-chunk-1")
                            .account(Optional.of("alice")));
            JsonNode okJson = ApiJson.tree(exec.body());
            assertThat(exec.status()).as(okJson.toString()).isEqualTo(200);
            assertThat(okJson.path("success").asBoolean()).isTrue();
            assertThat(okJson.path("data").path("rounds").asInt()).isEqualTo(3);

            assertThat(receivedChunks).hasSize(3);
            assertThat(receivedChunks.get(0)).hasSize(4096);
            assertThat(receivedChunks.get(1)).hasSize(4096);
            assertThat(receivedChunks.get(2)).hasSize(1808);
            assertThat(receivedRanges).containsExactly("0-4095/10000", "4096-8191/10000", "8192-9999/10000");

            ByteArrayOutputStream reassembled = new ByteArrayOutputStream();
            for (int i = 0; i < receivedChunks.size(); i++) {
                byte[] chunk = receivedChunks.get(i);
                reassembled.write(chunk);
                assertThat(receivedMd5s.get(i)).isEqualTo(
                        Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(chunk)));
                assertThat(receivedSha256s.get(i)).isEqualTo(
                        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(chunk)));
            }
            assertThat(reassembled.toByteArray()).isEqualTo(original);

            // Cross-key fileId MUST be rejected even when passed as plain string straight to hermit.fileSliceHash
            InvokeOutcome crossKey = runtime.invoker().invoke(
                    InvokeRequest.of(ownerKey, "chunk_uploader", "probe_hash", Map.of("raw_id", otherKeyFile.fileId()), "trace-chunk-cross")
                            .account(Optional.of("alice")));
            JsonNode crossJson = ApiJson.tree(crossKey.body());
            assertThat(crossJson.path("success").asBoolean()).isFalse();
            assertThat(crossJson.path("error").path("message").asText()).contains(FileStage.MISSING);
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void multipartSliceStreamsExactRangeAndClampsTailChunk() throws Exception {
        FileStage stage = new FileStage(temp.resolve("mp-files"), Clock.systemUTC(), FileStageSettings.defaults());
        byte[] content = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".getBytes(StandardCharsets.UTF_8);
        StagedFile staged = stage.store(content, "alpha.bin", "application/octet-stream", "k1");

        // Test FileStage.openSlice directly and via multipart through an HTTP server
        try (InputStream slice = stage.openSlice(staged, 10, 5)) {
            assertThat(new String(slice.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("ABCDE");
        }
        assertThatThrownBy(() -> stage.openSlice(staged, -1, 5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> stage.openSlice(staged, 30, 10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> stage.openSlice(staged, 10, Long.MAX_VALUE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> stage.hashSlice(staged, 10, Long.MAX_VALUE, "SHA-256", null))
                .isInstanceOf(IllegalArgumentException.class);

        List<byte[]> receivedMultipart = new CopyOnWriteArrayList<>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/mp", exchange -> {
            receivedMultipart.add(exchange.getRequestBody().readAllBytes());
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        upstream.start();
        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("mp-run")), CrabConfig.defaults())) {
            String baseUrl = "http://127.0.0.1:" + upstream.getAddress().getPort();
            String yaml = """
                    conch: mp_slice
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.20.0
                    base_url: %s
                    title: Multipart 分片
                    description: 测试 multipart 分片上传与尾片截齐。
                    credentials: {}
                    actions:
                      part:
                        title: 上传分片
                        description: 上传指定区间分片。
                        manual: 上传指定分片区间。
                        method: POST
                        input:
                          doc: {type: file, required: true, description: 文件}
                          off: {type: integer, required: true, description: 偏移}
                          len: {type: integer, required: true, description: 长度}
                        steps:
                          - request:
                              method: POST
                              path: /mp
                              multipart:
                                chunk: {file: "{{input.doc}}", offset: "{{input.off}}", length: "{{input.len}}"}
                        output: {ok: {type: string, description: ok, value: "yes"}}
                        examples: [{input: {doc: f_1, off: 0, len: 10}, output: {ok: yes}}]
                        notes: 测试
                        related: []
                    """.formatted(baseUrl);
            runtime.localConches().importBytes(yaml.getBytes(StandardCharsets.UTF_8), Actors.CONSOLE, true);
            runtime.admin().createAccount("mp_slice", "alice", Actors.CONSOLE);
            ApiKeyPrincipal k1 = principal("k1");
            StagedFile doc = runtime.fileStage().store(content, "alpha.bin", "application/octet-stream", "k1");

            // Tail chunk: offset=30, length=20 -> clamped to 6 bytes ("UVWXYZ")
            InvokeOutcome ok = runtime.invoker().invoke(
                    InvokeRequest.of(k1, "mp_slice", "part", Map.of("doc", doc.fileId(), "off", 30, "len", 20), "trace-mp-1")
                            .account(Optional.of("alice")));
            assertThat(ok.status()).as(new String(ok.body(), StandardCharsets.UTF_8)).isEqualTo(200);
            String body = new String(receivedMultipart.get(0), StandardCharsets.UTF_8);
            assertThat(body).contains("\r\n\r\nUVWXYZ\r\n--");
            assertThat(body).doesNotContain("0123456789");

            // Out-of-bounds offset rejected cleanly
            InvokeOutcome oob = runtime.invoker().invoke(
                    InvokeRequest.of(k1, "mp_slice", "part", Map.of("doc", doc.fileId(), "off", 36, "len", 5), "trace-mp-2")
                            .account(Optional.of("alice")));
            JsonNode oobJson = ApiJson.tree(oob.body());
            assertThat(oobJson.path("success").asBoolean()).isFalse();
            assertThat(oobJson.path("error").path("code").asText()).isEqualTo("RULE_MISMATCH");
            assertThat(oobJson.path("error").path("message").asText()).contains("超出文件大小");
        } finally {
            upstream.stop(0);
            stage.close();
        }
    }

    @Test
    void repeatCollectEnforcesItemAndByteCaps() throws Exception {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String bigItem = "X".repeat(200_000);
        String bigPageJson = "{\"items\":[\"" + bigItem + "\",\"" + bigItem + "\",\"" + bigItem + "\"]}";
        StringBuilder manyBuilder = new StringBuilder("{\"items\":[");
        for (int i = 0; i < 2500; i++) {
            if (i > 0) {
                manyBuilder.append(',');
            }
            manyBuilder.append(i);
        }
        manyBuilder.append("]}");
        String manyPageJson = manyBuilder.toString();

        upstream.createContext("/page-bytes", exchange -> replyJson(exchange, bigPageJson));
        upstream.createContext("/page-items", exchange -> replyJson(exchange, manyPageJson));
        upstream.start();
        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("collect-cap")), CrabConfig.defaults())) {
            String baseUrl = "http://127.0.0.1:" + upstream.getAddress().getPort();
            String yaml = """
                    conch: big_pages
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.20.0
                    base_url: %s
                    title: 大翻页测试
                    description: 验证 repeat.collect 条数与字节硬上限保护。
                    credentials: {}
                    actions:
                      dump_bytes:
                        title: 拉超大页
                        description: 拉多页大文本。
                        manual: 拉取测试大文本分页数据。
                        mcp: {expose: true, read_only: true}
                        steps:
                          - repeat:
                              max: 50
                              steps:
                                - request: {method: GET, path: /page-bytes}
                                - extract: {rows: {jsonpath: "$.items"}}
                              collect: {all_rows: rows}
                        output: {all_rows: {type: array, description: 列表}}
                        examples: [{input: {}, output: {all_rows: []}}]
                        notes: 测试
                        related: []
                      dump_items:
                        title: 拉超多条
                        description: 拉多页海量条目。
                        manual: 拉取测试海量条目分页数据。
                        mcp: {expose: true, read_only: true}
                        steps:
                          - repeat:
                              max: 50
                              steps:
                                - request: {method: GET, path: /page-items}
                                - extract: {rows: {jsonpath: "$.items"}}
                              collect: {all_rows: rows}
                        output: {all_rows: {type: array, description: 列表}}
                        examples: [{input: {}, output: {all_rows: []}}]
                        notes: 测试
                        related: []
                    """.formatted(baseUrl);
            runtime.localConches().importBytes(yaml.getBytes(StandardCharsets.UTF_8), Actors.CONSOLE, true);
            runtime.admin().createAccount("big_pages", "alice", Actors.CONSOLE);

            // 1. 50 rounds * 3 items * 200KB = ~30MB -> hits 16 MiB collect byte cap cleanly without OOM
            InvokeOutcome bytesExec = runtime.invoker().invoke(
                    InvokeRequest.of(principal("k1"), "big_pages", "dump_bytes", Map.of(), "trace-cap-bytes")
                            .account(Optional.of("alice")));
            JsonNode bytesErr = ApiJson.tree(bytesExec.body());
            assertThat(bytesErr.path("success").asBoolean()).isFalse();
            assertThat(bytesErr.path("error").path("code").asText()).isEqualTo("UPSTREAM_ERROR");
            assertThat(bytesErr.path("error").path("message").asText()).contains("repeat.collect").contains("16 MiB");

            // 2. 50 rounds * 2500 items = 125,000 items -> hits 100,000 item cap cleanly
            InvokeOutcome itemsExec = runtime.invoker().invoke(
                    InvokeRequest.of(principal("k1"), "big_pages", "dump_items", Map.of(), "trace-cap-items")
                            .account(Optional.of("alice")));
            JsonNode itemsErr = ApiJson.tree(itemsExec.body());
            assertThat(itemsErr.path("success").asBoolean()).isFalse();
            assertThat(itemsErr.path("error").path("code").asText()).isEqualTo("UPSTREAM_ERROR");
            assertThat(itemsErr.path("error").path("message").asText()).contains("repeat.collect").contains("100000");
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void configLoadsMcpMaxOutputBytesAndRejectsOutOfRange() throws Exception {
        Path cfg = temp.resolve("config.yml");
        assertThat(CrabConfig.defaults().mcpMaxOutputBytes()).isEqualTo(128 * 1024);

        Files.writeString(cfg, """
                mcp:
                  max_output_bytes: 16384
                """);
        assertThat(CrabConfigLoader.load(cfg).mcpMaxOutputBytes()).isEqualTo(16384);

        Files.writeString(cfg, """
                mcp:
                  max_output_bytes: 1024
                """);
        assertThatThrownBy(() -> CrabConfigLoader.load(cfg))
                .isInstanceOf(ConfigFileException.class)
                .hasMessageContaining("mcp.max_output_bytes");
    }

    @Test
    void mcpDirectoryModeDeduplicatesMediumPayloadAndSpillsOversizedOutputWithKeyIsolation() throws Exception {
        String mediumPayload = "M".repeat(20_000);
        String largePayload = "L".repeat(40_000) + "中文结尾测试";
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/small", exchange -> replyJson(exchange, "{\"text\":\"hi\"}"));
        upstream.createContext("/medium", exchange -> replyJson(exchange, "{\"text\":\"" + mediumPayload + "\"}"));
        upstream.createContext("/large", exchange -> replyJson(exchange, "{\"text\":\"" + largePayload + "\"}"));
        upstream.start();

        CrabConfig dirConfig = CrabConfig.defaults()
                .withListen("127.0.0.1", 0)
                .withMcpDirectLimit(0)
                .withMcpMaxOutputBytes(32 * 1024);
        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("mcp-spill")), dirConfig);
             CrabHttpServer http = new CrabHttpServer(runtime)) {
            http.start();
            String baseUrl = "http://127.0.0.1:" + upstream.getAddress().getPort();
            String yaml = """
                    conch: big_out
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.20.0
                    base_url: %s
                    title: 大输出测试
                    description: 验证小/中/大输出的 MCP 保护策略。
                    credentials: {}
                    actions:
                      small:
                        title: 小输出
                        description: 小输出。
                        manual: 返回简短文本。
                        mcp: {expose: true, read_only: true}
                        steps:
                          - request: {method: GET, path: /small}
                          - extract: {text: {jsonpath: "$.text"}}
                        output: {text: {type: string, description: 文本, value: "{{text}}"}}
                        examples: [{input: {}, output: {text: hi}}]
                        notes: 测试
                        related: []
                      medium:
                        title: 中输出
                        description: 20KB 输出。
                        manual: 返回 20KB 文本。
                        mcp: {expose: true, read_only: true}
                        steps:
                          - request: {method: GET, path: /medium}
                          - extract: {text: {jsonpath: "$.text"}}
                        output: {text: {type: string, description: 文本, value: "{{text}}"}}
                        examples: [{input: {}, output: {text: m}}]
                        notes: 测试
                        related: []
                      large:
                        title: 大输出
                        description: 40KB 超限输出。
                        manual: 返回超大文本。
                        mcp: {expose: true, read_only: true}
                        steps:
                          - request: {method: GET, path: /large}
                          - extract: {text: {jsonpath: "$.text"}}
                        output: {text: {type: string, description: 文本, value: "{{text}}"}}
                        examples: [{input: {}, output: {text: l}}]
                        notes: 测试
                        related: []
                    """.formatted(baseUrl);
            runtime.localConches().importBytes(yaml.getBytes(StandardCharsets.UTF_8), Actors.CONSOLE, true);
            runtime.admin().createAccount("big_out", "alice", Actors.CONSOLE);

            CreatedApiKey keyA = runtime.admin().createApiKey(
                    "keyA", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CONSOLE);
            CreatedApiKey keyB = runtime.admin().createApiKey(
                    "keyB", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CONSOLE);

            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            String mcpUrl = "http://127.0.0.1:" + http.port() + "/mcp";
            String sessionA = initSession(client, mcpUrl, keyA.plaintext());

            // 1. Small (< 16 KiB): keeps structuredContent for backward compatibility
            JsonNode smallRes = callDirectory(client, mcpUrl, keyA.plaintext(), sessionA, 2, "big_out__small");
            assertThat(smallRes.path("isError").asBoolean()).isFalse();
            assertThat(smallRes.path("structuredContent").path("text").asText()).isEqualTo("hi");

            // 2. Medium (> 16 KiB, <= 32 KiB): directory mode omits duplicate structuredContent!
            JsonNode mediumRes = callDirectory(client, mcpUrl, keyA.plaintext(), sessionA, 3, "big_out__medium");
            assertThat(mediumRes.path("isError").asBoolean()).isFalse();
            assertThat(mediumRes.has("structuredContent")).isFalse();
            JsonNode mediumBody = ApiJson.tree(mediumRes.path("content").get(0).path("text").asText());
            assertThat(mediumBody.path("text").asText()).isEqualTo(mediumPayload);

            // 3. Large (> 32 KiB): spills full JSON to FileStage owned by keyA, returns compact summary + downloadUrl
            JsonNode largeRes = callDirectory(client, mcpUrl, keyA.plaintext(), sessionA, 4, "big_out__large");
            assertThat(largeRes.path("isError").asBoolean()).isFalse();
            assertThat(largeRes.has("structuredContent")).isFalse();
            JsonNode spilled = ApiJson.tree(largeRes.path("content").get(0).path("text").asText());
            assertThat(spilled.path("truncated").asBoolean()).isTrue();
            assertThat(spilled.path("totalBytes").asInt()).isGreaterThan(40_000);
            assertThat(spilled.path("maxOutputBytes").asInt()).isEqualTo(32 * 1024);
            String fileId = spilled.path("fileId").asText();
            String downloadUrl = spilled.path("downloadUrl").asText();
            assertThat(fileId).startsWith("f_");
            assertThat(downloadUrl).contains("/api/-/files/");
            assertThat(spilled.path("preview").asText()).endsWith("...");

            // Verify downloadUrl serves exact full JSON
            HttpResponse<String> downloaded = client.send(
                    HttpRequest.newBuilder(URI.create(downloadUrl)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(downloaded.statusCode()).isEqualTo(200);
            assertThat(ApiJson.tree(downloaded.body()).path("text").asText()).isEqualTo(largePayload);

            // Verify API Key isolation on spilled fileId
            assertThat(runtime.fileStage().find(fileId, keyA.id())).isPresent();
            assertThat(runtime.fileStage().find(fileId, keyB.id())).isEmpty();

            // 4. Graceful degradation when FileStage maxFileBytes is smaller than the oversized output
            runtime.fileStage().updateSettings(new FileStageSettings(3600, 1024, 1024 * 1024));
            JsonNode degradedRes = callDirectory(client, mcpUrl, keyA.plaintext(), sessionA, 5, "big_out__large");
            assertThat(degradedRes.path("isError").asBoolean()).isFalse();
            JsonNode degraded = ApiJson.tree(degradedRes.path("content").get(0).path("text").asText());
            assertThat(degraded.path("truncated").asBoolean()).isTrue();
            assertThat(degraded.has("fileId")).isFalse();
            assertThat(degraded.path("spillError").asText()).contains("上限");
            assertThat(degraded.path("preview").asText()).endsWith("...");
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void directoryForwardingOnlyDeduplicatesActualCopiesAndSpillsIndependentDetails() throws Exception {
        var result = new AtomicReference<Map<String, Object>>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/mcp", exchange -> {
            JsonNode request = ApiJson.tree(exchange.getRequestBody().readAllBytes());
            if (!request.has("id")) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            Object body = switch (request.path("method").asText()) {
                case "initialize" -> Map.of("protocolVersion", "2025-11-25", "capabilities", Map.of("tools", Map.of()),
                        "serverInfo", Map.of("name", "reports", "version", "1.0"));
                case "tools/call" -> result.get();
                default -> Map.of();
            };
            replyJson(exchange, ApiJson.write(Map.of("jsonrpc", "2.0", "id", request.get("id"), "result", body)));
        });
        upstream.start();
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0).withMcpDirectLimit(0);
        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp), config, name -> null);
             CrabHttpServer http = new CrabHttpServer(runtime)) {
            String yaml = """
                    conch: reports
                    version: 1.0.0
                    driver: mcp
                    min_crab_version: 1.1.0
                    title: 报表
                    description: 报表演示。
                    credentials: {}
                    upstream:
                      url: http://127.0.0.1:%d/mcp
                      transport: streamable_http
                      auth: {type: headers}
                    actions:
                      read_report:
                        tool: getReport
                        title: 读取报表
                        description: 返回摘要和报表明细。
                        input_schema: {type: object}
                        mcp: {read_only: true}
                    """.formatted(upstream.getAddress().getPort());
            runtime.localConches().importBytes(yaml.getBytes(StandardCharsets.UTF_8), Actors.CONSOLE, true);
            runtime.admin().createAccount("reports", "alice", Actors.CONSOLE);
            CreatedApiKey key = runtime.admin().createApiKey(
                    "reader", new ApiKeyScope(Set.of(), Set.of(), true), Actors.CONSOLE);
            http.start();
            HttpClient client = HttpClient.newHttpClient();
            String url = "http://127.0.0.1:" + http.port() + "/mcp";
            String session = initSession(client, url, key.plaintext());
            String tool = "reports__read_report";
            var summary = List.of(Map.of("type", "text", "text", "报告已生成"));
            var details = Map.of("report", "明细".repeat(4000));
            result.set(Map.of("content", summary, "structuredContent", details));
            JsonNode medium = callDirectory(client, url, key.plaintext(), session, 2, tool);
            assertThat(medium.at("/content/0/text").asText()).isEqualTo("报告已生成");
            assertThat(medium.at("/structuredContent/report").asText()).isEqualTo(details.get("report"));

            String copy = ApiJson.write(details);
            result.set(Map.of("content", List.of(Map.of("type", "text", "text", copy)), "structuredContent", details));
            JsonNode repeated = callDirectory(client, url, key.plaintext(), session, 3, tool);
            assertThat(repeated.at("/content/0/text").asText()).isEqualTo(copy);
            assertThat(repeated.has("structuredContent")).isFalse();

            var large = Map.of("report", "明细".repeat(25000));
            result.set(Map.of("content", summary, "structuredContent", large));
            JsonNode response = callDirectory(client, url, key.plaintext(), session, 4, tool);
            JsonNode spilled = ApiJson.tree(response.at("/content/0/text").asText());
            assertThat(spilled.path("truncated").asBoolean()).isTrue();
            assertThat(runtime.fileStage().find(spilled.path("fileId").asText(), key.id())).isPresent();
            HttpResponse<String> downloaded = client.send(
                    HttpRequest.newBuilder(URI.create(spilled.path("downloadUrl").asText())).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(downloaded.statusCode()).isEqualTo(200);
            assertThat(ApiJson.tree(downloaded.body())).isEqualTo(ApiJson.tree(ApiJson.write(result.get())));
        } finally {
            upstream.stop(0);
        }
    }

    private static ApiKeyPrincipal principal(String id) {
        return new ApiKeyPrincipal(id, id, new ApiKeyScope(Set.of(), Set.of(), false));
    }

    private static void replyJson(com.sun.net.httpserver.HttpExchange exchange, String json) throws java.io.IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String initSession(HttpClient client, String mcpUrl, String apiKey) throws Exception {
        String init = ApiJson.write(Map.of(
                "jsonrpc", "2.0",
                "id", 1,
                "method", "initialize",
                "params", Map.of(
                        "protocolVersion", "2025-11-25",
                        "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "test", "version", "1.0"))));
        HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create(mcpUrl))
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString(init, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).isEqualTo(200);
        return resp.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    private static JsonNode callDirectory(
            HttpClient client, String mcpUrl, String apiKey, String sessionId, int id, String capName) throws Exception {
        String body = ApiJson.write(Map.of(
                "jsonrpc", "2.0",
                "id", id,
                "method", "tools/call",
                "params", Map.of(
                        "name", McpCatalog.CALL,
                        "arguments", Map.of("name", capName, "arguments", Map.of()))));
        HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create(mcpUrl))
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Mcp-Session-Id", sessionId)
                        .header("MCP-Protocol-Version", "2025-11-25")
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).isEqualTo(200);
        return ApiJson.tree(resp.body()).path("result");
    }
}
