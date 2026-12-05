package dev.hermit.crab.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.List;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;

import com.fasterxml.jackson.databind.JsonNode;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.store.Actors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 文件暂存区：下载得到 fileId 和链接，上传用 fileId，文件只属于创建它的 Key。 */
class FileStageHttpTest {
    private static final String PASSWORD = "S3cr3t-files";
    private static final String ACTIONS = """
              export_report:
                title: 导出报表
                description: 导出报表文件。
                steps:
                  - request: { method: GET, path: /files/report.bin, download: true }
                  - set: { file: "{{ response.file }}" }
                output:
                  file: { type: object, description: 报表文件 }
                examples:
                  - input: {}
                    output: { file: { fileId: f_1 } }
                mcp: { read_only: true }
              upload_attachment:
                title: 上传附件
                description: 上传一个附件。
                method: POST
                input:
                  doc: { type: file, required: true, description: 附件 }
                  note: { type: string, default: none, description: 备注 }
                steps:
                  - request:
                      method: POST
                      path: /files/upload
                      multipart:
                        note: "{{ input.note }}"
                        attachment: { file: "{{ input.doc }}" }
                  - set: { ok: "{{ response.body }}" }
                output:
                  ok: { type: string, description: 结果 }
                examples:
                  - input: { doc: f_1 }
                    output: { ok: ok }
            """;

    @TempDir
    Path temp;

    @Test
    void downloadGivesAFileIdAndLinkAndUploadSendsMultipart() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp.resolve("files"), PASSWORD, config)) {
            String key = server.apiKey.plaintext();
            String yaml = TestServer.conchYaml()
                    .replaceFirst("(?m)^conch:.*$", "conch: file_oa")
                    .replaceFirst("(?m)^min_crab_version:.*$", "min_crab_version: 1.8.0")
                    .replaceFirst("(?m)^actions:\\n", "actions:\n" + ACTIONS);
            try {
                server.runtime.localConches().importBytes(yaml.getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            } catch (dev.hermit.crab.sync.LocalConchException ex) {
                throw new AssertionError(String.valueOf(ex.errors()), ex);
            }
            server.runtime.admin().createAccount("file_oa", "alice", Actors.CONSOLE);
            server.runtime.admin().writeCredentials(
                    server.runtime.registry().find("file_oa").orElseThrow(),
                    "alice",
                    java.util.Map.of("username", "alice", "password", PASSWORD),
                    Actors.CONSOLE);
            server.runtime.admin().putConfig(
                    server.runtime.registry().find("file_oa").orElseThrow(),
                    "base_url", server.fixture.baseUrl(), Actors.CONSOLE);

            // 下载：返回 fileId 和带随机令牌的链接，链接不带 Key 也能取，可以取两次。
            TestServer.Reply exported = server.call("GET", "/api/file_oa/export_report", key, "alice", null, null);
            assertThat(exported.status()).as(exported.body()).isEqualTo(200);
            JsonNode file = exported.json().path("data").path("file");
            assertThat(file.path("name").asText()).isEqualTo("报表.pdf");
            assertThat(file.path("mime").asText()).isEqualTo("application/pdf");
            assertThat(file.path("size").asLong()).isEqualTo(4);
            String fileId = file.path("fileId").asText();
            String url = file.path("url").asText();
            assertThat(url).startsWith(server.base() + "/api/-/files/").doesNotContain(fileId);
            for (int i = 0; i < 2; i++) {
                HttpResponse<byte[]> got = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofByteArray());
                assertThat(got.statusCode()).isEqualTo(200);
                assertThat(got.body()).containsExactly(server.fixture.fileBytes);
                assertThat(got.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");
                assertThat(got.headers().firstValue("Content-Security-Policy").orElse(""))
                        .isEqualTo("default-src 'none'; sandbox");
                assertThat(got.headers().firstValue("Referrer-Policy").orElse(""))
                        .isEqualTo("no-referrer");
            }
            // fileId 不是下载凭据。
            assertThat(HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/api/-/files/" + fileId)).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(404);

            // 转存：下载得到的 fileId 直接作上传入参，上游收到同样的字节。
            TestServer.Reply uploaded = server.call(
                    "POST", "/api/file_oa/upload_attachment", key, "alice", null,
                    "{\"doc\":\"" + fileId + "\",\"note\":\"hello\"}");
            assertThat(uploaded.status()).as(uploaded.body()).isEqualTo(200);
            assertThat(server.fixture.uploadType).startsWith("multipart/form-data; boundary=");
            String sent = new String(server.fixture.uploadBody, StandardCharsets.ISO_8859_1);
            assertThat(sent).contains("name=\"note\"\r\n\r\nhello");
            assertThat(sent).contains("name=\"attachment\"; filename=\"");
            assertThat(sent).contains("Content-Type: application/pdf\r\n\r\n\u0000\u0001\u0002\u00ff\r\n");

            // 先用 HTTP 上传再调用。
            HttpResponse<String> staged = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/api/-/files?name=a.txt"))
                            .header("Authorization", "Bearer " + key)
                            .header("Content-Type", "text/plain")
                            .POST(HttpRequest.BodyPublishers.ofString("from-curl"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(staged.statusCode()).as(staged.body()).isEqualTo(200);
            String mine = ApiJsonReader.data(staged.body()).path("fileId").asText();
            assertThat(server.call("POST", "/api/file_oa/upload_attachment", key, "alice", null,
                    "{\"doc\":\"" + mine + "\"}").status()).isEqualTo(200);
            assertThat(new String(server.fixture.uploadBody, StandardCharsets.UTF_8))
                    .contains("filename=\"a.txt\"").contains("from-curl");
            // 不带 Key 不能上传。
            assertThat(HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/api/-/files?name=a.txt"))
                            .POST(HttpRequest.BodyPublishers.ofString("x")).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);

            // 小文件可以直接用 data URI。
            String inline = "data:text/plain;name=b.txt;base64,"
                    + Base64.getEncoder().encodeToString("inline-bytes".getBytes(StandardCharsets.UTF_8));
            assertThat(server.call("POST", "/api/file_oa/upload_attachment", key, "alice", null,
                    "{\"doc\":\"" + inline + "\"}").status()).isEqualTo(200);
            assertThat(new String(server.fixture.uploadBody, StandardCharsets.UTF_8))
                    .contains("filename=\"b.txt\"").contains("inline-bytes");

            // 别的 Key 用不了这个 fileId；控制台上传的文件所有 Key 都能用。
            String other = server.runtime.admin().createApiKey(
                    "other", new dev.hermit.crab.store.ApiKeyScope(java.util.Set.of(), java.util.Set.of(), false),
                    Actors.CONSOLE).plaintext();
            TestServer.Reply denied = server.call("POST", "/api/file_oa/upload_attachment", other, "alice", null,
                    "{\"doc\":\"" + mine + "\"}");
            assertThat(denied.status()).isEqualTo(400);
            assertThat(denied.json().path("error").path("code").asText()).isEqualTo("INVALID_INPUT");

            // 另一把 Key 不能借相同的 Idempotency-Key 绕过 fileId 归属检查读到缓存响应。
            String idemFileBody = "{\"doc\":\"" + mine + "\",\"note\":\"idem\"}";
            TestServer.Reply firstIdem = server.call(
                    "POST", "/api/file_oa/upload_attachment", key, "alice", "idem-file-owner-1", idemFileBody);
            assertThat(firstIdem.status()).as(firstIdem.body()).isEqualTo(200);
            TestServer.Reply hijacked = server.call(
                    "POST", "/api/file_oa/upload_attachment", other, "alice", "idem-file-owner-1", idemFileBody);
            assertThat(hijacked.status()).as(hijacked.body()).isEqualTo(400);
            assertThat(hijacked.json().path("error").path("code").asText()).isEqualTo("INVALID_INPUT");
            assertThat(hijacked.header("Idempotent-Replayed")).isNull();
            TestServer.Reply ownerReplay = server.call(
                    "POST", "/api/file_oa/upload_attachment", key, "alice", "idem-file-owner-1", idemFileBody);
            assertThat(ownerReplay.status()).as(ownerReplay.body()).isEqualTo(200);
            assertThat(ownerReplay.header("Idempotent-Replayed")).isEqualTo("true");

            // 内联 data URI 命中幂等缓存时不再重复落盘，不留孤儿暂存文件。
            long filesBeforeInlineIdem = countFiles(server);
            String inlineIdemBody = "{\"doc\":\"" + inline + "\",\"note\":\"inline-idem\"}";
            TestServer.Reply firstInline = server.call(
                    "POST", "/api/file_oa/upload_attachment", key, "alice", "idem-inline-1", inlineIdemBody);
            assertThat(firstInline.status()).as(firstInline.body()).isEqualTo(200);
            long filesAfterFirstInline = countFiles(server);
            assertThat(filesAfterFirstInline).isEqualTo(filesBeforeInlineIdem + 1);
            TestServer.Reply replayInline = server.call(
                    "POST", "/api/file_oa/upload_attachment", key, "alice", "idem-inline-1", inlineIdemBody);
            assertThat(replayInline.status()).as(replayInline.body()).isEqualTo(200);
            assertThat(replayInline.header("Idempotent-Replayed")).isEqualTo("true");
            assertThat(countFiles(server)).isEqualTo(filesAfterFirstInline);

            String shared = server.runtime.fileStage()
                    .store("shared".getBytes(StandardCharsets.UTF_8), "c.txt", "text/plain", null).fileId();
            assertThat(server.call("POST", "/api/file_oa/upload_attachment", other, "alice", null,
                    "{\"doc\":\"" + shared + "\"}").status()).isEqualTo(200);

            // 磁盘文件在打开前被删：返回干净的 404 JSON，不携带提前写入的 Content-Disposition 或错误 Content-Length。
            dev.hermit.crab.files.StagedFile vanished = server.runtime.fileStage()
                    .store("vanish-payload".getBytes(StandardCharsets.UTF_8), "vanish.txt", "text/plain", null);
            java.nio.file.Files.delete(vanished.path());
            HttpResponse<String> missingOnDisk = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/api/-/files/" + vanished.token())).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(missingOnDisk.statusCode()).isEqualTo(404);
            assertThat(missingOnDisk.headers().firstValue("Content-Disposition")).isEmpty();
            assertThat(missingOnDisk.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
            JsonNode missingJson = new com.fasterxml.jackson.databind.ObjectMapper().readTree(missingOnDisk.body());
            assertThat(missingJson.path("error").path("code").asText()).isEqualTo("NOT_FOUND");

            // 控制台：清单不带下载令牌，可以改设置；超过单文件上限的下载被拒。
            JsonNode listed = server.console("GET", "/console/api/files", null, true).json().path("data");
            assertThat(listed.path("settings").path("ttlSeconds").asInt()).isEqualTo(3600);
            assertThat(listed.path("files").size()).isGreaterThanOrEqualTo(4);
            assertThat(listed.toString()).doesNotContain(url.substring(url.lastIndexOf('/') + 1));
            TestServer.Reply changed = server.console("PUT", "/console/api/files/settings",
                    "{\"ttlSeconds\":600,\"maxFileBytes\":1024,\"maxTotalBytes\":1048576}", true);
            assertThat(changed.status()).as(changed.body()).isEqualTo(200);
            server.fixture.fileBytes = new byte[2048];
            TestServer.Reply tooLarge = server.call("GET", "/api/file_oa/export_report", key, "alice", null, null);
            assertThat(tooLarge.status()).isNotEqualTo(200);
            assertThat(tooLarge.body()).contains("单文件上限");

            // 没有 Content-Length 的超限文件收到一半才发现：半截文件不留在暂存区，也不占容量。
            JsonNode before = server.console("GET", "/console/api/files", null, true).json().path("data");
            long filesOnDisk = countFiles(server);
            server.fixture.fileChunked = true;
            TestServer.Reply chunkedTooLarge = server.call(
                    "GET", "/api/file_oa/export_report", key, "alice", null, null);
            assertThat(chunkedTooLarge.status()).isNotEqualTo(200);
            assertThat(chunkedTooLarge.body()).contains("单文件上限");
            // 声明了长度却提前断开的也一样。
            server.fixture.fileChunked = false;
            server.fixture.fileBytes = new byte[1000];
            server.fixture.fileCutAfter = 400;
            TestServer.Reply cut = server.call("GET", "/api/file_oa/export_report", key, "alice", null, null);
            assertThat(cut.status()).isNotEqualTo(200);
            JsonNode after = server.console("GET", "/console/api/files", null, true).json().path("data");
            assertThat(after.path("usage")).isEqualTo(before.path("usage"));
            assertThat(after.path("files").size()).isEqualTo(before.path("files").size());
            assertThat(countFiles(server)).isEqualTo(filesOnDisk);

            // 分块编码的大文件：字节、大小和摘要都对。
            server.console("PUT", "/console/api/files/settings",
                    "{\"ttlSeconds\":600,\"maxFileBytes\":1048576,\"maxTotalBytes\":4194304}", true);
            byte[] big = new byte[300 * 1024 + 7];
            new java.util.Random(7).nextBytes(big);
            server.fixture.fileBytes = big;
            server.fixture.fileCutAfter = -1;
            server.fixture.fileChunked = true;
            TestServer.Reply bigReply = server.call("GET", "/api/file_oa/export_report", key, "alice", null, null);
            assertThat(bigReply.status()).as(bigReply.body()).isEqualTo(200);
            JsonNode bigFile = bigReply.json().path("data").path("file");
            assertThat(bigFile.path("size").asLong()).isEqualTo(big.length);
            assertThat(server.runtime.fileStage().find(bigFile.path("fileId").asText(), null)
                    .map(dev.hermit.crab.files.StagedFile::sha256)
                    .or(() -> server.runtime.fileStage().list().stream()
                            .filter(f -> f.fileId().equals(bigFile.path("fileId").asText()))
                            .map(dev.hermit.crab.files.StagedFile::sha256).findFirst())
                    .orElseThrow()).isEqualTo(java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(big)));
            assertThat(HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(bigFile.path("url").asText())).build(),
                    HttpResponse.BodyHandlers.ofByteArray()).body()).isEqualTo(big);
            assertThat(countFiles(server)).isEqualTo(filesOnDisk + 1);
        }
    }

    @Test
    void configYmlFilesDefaultsApplyWhenDbEmptyAndConsoleOverrideWins() throws Exception {
        Path home = temp.resolve("config-files-home");
        CrabConfig custom = CrabConfig.defaults()
                .withListen("127.0.0.1", 0)
                .withFiles(new dev.hermit.crab.files.FileStageSettings(1200, 4096, 16384), 180);
        try (TestServer server = TestServer.open(home, PASSWORD, custom)) {
            JsonNode listed = server.console("GET", "/console/api/files", null, true).json().path("data");
            assertThat(listed.path("settings").path("ttlSeconds").asInt()).isEqualTo(1200);
            assertThat(listed.path("settings").path("maxFileBytes").asLong()).isEqualTo(4096);
            assertThat(listed.path("settings").path("maxTotalBytes").asLong()).isEqualTo(16384);
            assertThat(server.runtime.fileStage().uploadTicketTtlSeconds()).isEqualTo(180);

            // Console update writes to H2 and overrides config.yml across restart.
            TestServer.Reply updated = server.console("PUT", "/console/api/files/settings",
                    "{\"ttlSeconds\":900,\"maxFileBytes\":8192,\"maxTotalBytes\":32768}", true);
            assertThat(updated.status()).as(updated.body()).isEqualTo(200);
        }
        try (dev.hermit.crab.runtime.CrabRuntime reopened = dev.hermit.crab.runtime.CrabRuntime.open(
                new dev.hermit.crab.store.CrabPaths(home), custom)) {
            assertThat(reopened.fileStage().settings().ttlSeconds()).isEqualTo(900);
            assertThat(reopened.fileStage().settings().maxFileBytes()).isEqualTo(8192);
            assertThat(reopened.fileStage().settings().maxTotalBytes()).isEqualTo(32768);
        }
    }

    @Test
    void tieredKeyPermissionsAndPresignedUploadTicketEndpointsWorkEndToEnd() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp.resolve("tickets-http"), PASSWORD, config)) {
            // Before any type: file conch exists, full-scope writable Key is allowed while scoped non-file Key is denied.
            var fullKey = server.apiKey;
            var readOnlyKey = server.runtime.admin().createApiKey(
                    "ro", new dev.hermit.crab.store.ApiKeyScope(java.util.Set.of(), java.util.Set.of(), true),
                    Actors.CONSOLE);
            var legacyScopedKey = server.runtime.admin().createApiKey(
                    "legacy-only",
                    new dev.hermit.crab.store.ApiKeyScope(java.util.Set.of("legacy_oa"), java.util.Set.of(), false),
                    Actors.CONSOLE);
            var devScopedKey = server.runtime.admin().createApiKey(
                    "dev-only",
                    new dev.hermit.crab.store.ApiKeyScope(
                            java.util.Set.of("legacy_oa"), java.util.Set.of(), false, false, java.util.Set.of(), true),
                    Actors.CONSOLE);

            HttpClient client = HttpClient.newHttpClient();
            assertThat(postFile(client, server.base(), fullKey.plaintext(), "full.txt", "ok").statusCode())
                    .isEqualTo(200);
            assertThat(postFile(client, server.base(), readOnlyKey.plaintext(), "ro.txt", "no").statusCode())
                    .isEqualTo(403);
            HttpResponse<String> deniedScoped = postFile(
                    client, server.base(), legacyScopedKey.plaintext(), "no.txt", "no");
            assertThat(deniedScoped.statusCode()).isEqualTo(403);
            assertThat(deniedScoped.body()).contains("FORBIDDEN");

            // devTools key denied when devMode off, allowed once devMode turned on.
            assertThat(postFile(client, server.base(), devScopedKey.plaintext(), "dev.txt", "no").statusCode())
                    .isEqualTo(403);
            server.runtime.debug().setEnabled(true, Actors.CONSOLE);
            assertThat(postFile(client, server.base(), devScopedKey.plaintext(), "dev.txt", "yes").statusCode())
                    .isEqualTo(200);
            server.runtime.debug().setEnabled(false, Actors.CONSOLE);

            // Import file_oa and verify dynamic scope derivation + disable/enable flip.
            String yaml = TestServer.conchYaml()
                    .replaceFirst("(?m)^conch:.*$", "conch: file_oa")
                    .replaceFirst("(?m)^min_crab_version:.*$", "min_crab_version: 1.8.0")
                    .replaceFirst("(?m)^actions:\\n", "actions:\n" + ACTIONS);
            server.runtime.localConches().importBytes(yaml.getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            server.runtime.admin().createAccount("file_oa", "alice", Actors.CONSOLE);
            server.runtime.admin().writeCredentials(
                    server.runtime.registry().find("file_oa").orElseThrow(),
                    "alice", java.util.Map.of("username", "alice", "password", PASSWORD), Actors.CONSOLE);
            server.runtime.admin().putConfig(
                    server.runtime.registry().find("file_oa").orElseThrow(),
                    "base_url", server.fixture.baseUrl(), Actors.CONSOLE);

            var fileScopedKey = server.runtime.admin().createApiKey(
                    "file-scoped",
                    new dev.hermit.crab.store.ApiKeyScope(java.util.Set.of("file_oa"), java.util.Set.of(), false),
                    Actors.CONSOLE);
            assertThat(postFile(client, server.base(), fileScopedKey.plaintext(), "ok.txt", "yes").statusCode())
                    .isEqualTo(200);
            // Disabling the only type: file action immediately revokes upload permission dynamically!
            server.runtime.setCapabilityDisabled("file_oa", "upload_attachment", true, Actors.CONSOLE);
            assertThat(postFile(client, server.base(), fileScopedKey.plaintext(), "no.txt", "no").statusCode())
                    .isEqualTo(403);
            server.runtime.setCapabilityDisabled("file_oa", "upload_attachment", false, Actors.CONSOLE);
            assertThat(postFile(client, server.base(), fileScopedKey.plaintext(), "back.txt", "yes").statusCode())
                    .isEqualTo(200);

            // Presigned upload ticket: GET page (strict nonce CSP) + POST raw binary (no API key, no download url!).
            dev.hermit.crab.files.FileStage.UploadTicket rawTicket = server.runtime.fileStage()
                    .createUploadTicket(fileScopedKey.id(), "报销单.pdf", "application/pdf");
            String ticketUrl = server.base() + "/api/-/uploads/" + rawTicket.token();
            HttpResponse<String> page = client.send(
                    HttpRequest.newBuilder(URI.create(ticketUrl)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(page.statusCode()).isEqualTo(200);
            assertThat(page.headers().firstValue("Content-Security-Policy").orElse("")).contains("'nonce-");
            assertThat(page.headers().firstValue("X-Frame-Options").orElse("")).isEqualTo("DENY");
            assertThat(page.headers().firstValue("Cache-Control").orElse("")).isEqualTo("no-store");
            assertThat(page.headers().firstValue("Referrer-Policy").orElse("")).isEqualTo("no-referrer");
            assertThat(page.body()).contains("报销单.pdf").doesNotContain("/console/api");

            HttpResponse<String> rawResp = client.send(
                    HttpRequest.newBuilder(URI.create(ticketUrl))
                            .header("Content-Type", "application/pdf")
                            .POST(HttpRequest.BodyPublishers.ofString("raw-ticket-bytes"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(rawResp.statusCode()).as(rawResp.body()).isEqualTo(200);
            JsonNode rawData = ApiJsonReader.data(rawResp.body());
            assertThat(rawData.path("fileId").asText()).isEqualTo(rawTicket.fileId());
            assertThat(rawData.has("url")).isFalse();
            // Second use fails with 404.
            assertThat(client.send(
                    HttpRequest.newBuilder(URI.create(ticketUrl))
                            .POST(HttpRequest.BodyPublishers.ofString("again")).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(404);
            // GET on consumed ticket returns 404 HTML.
            assertThat(client.send(
                    HttpRequest.newBuilder(URI.create(ticketUrl)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).statusCode()).isEqualTo(404);

            // Ticket file belongs strictly to fileScopedKey (works for it, rejected for fullKey!).
            assertThat(server.call("POST", "/api/file_oa/upload_attachment", fileScopedKey.plaintext(), "alice", null,
                    "{\"doc\":\"" + rawTicket.fileId() + "\"}").status()).isEqualTo(200);
            assertThat(new String(server.fixture.uploadBody, StandardCharsets.UTF_8)).contains("raw-ticket-bytes");
            assertThat(server.call("POST", "/api/file_oa/upload_attachment", fullKey.plaintext(), "alice", null,
                    "{\"doc\":\"" + rawTicket.fileId() + "\"}").status()).isEqualTo(400);

            // Presigned upload ticket also accepts multipart/form-data (field "file", no API key).
            dev.hermit.crab.files.FileStage.UploadTicket mpTicket = server.runtime.fileStage()
                    .createUploadTicket(fileScopedKey.id(), null, null);
            String boundary = "----HermitTicketBoundary99";
            String mpBody = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"mp.txt\"\r\n"
                    + "Content-Type: text/plain\r\n\r\n"
                    + "multipart-ticket-content\r\n"
                    + "--" + boundary + "--\r\n";
            HttpResponse<String> mpResp = client.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/api/-/uploads/" + mpTicket.token()))
                            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                            .POST(HttpRequest.BodyPublishers.ofString(mpBody))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(mpResp.statusCode()).as(mpResp.body()).isEqualTo(200);
            JsonNode mpData = ApiJsonReader.data(mpResp.body());
            assertThat(mpData.path("fileId").asText()).isEqualTo(mpTicket.fileId());
            assertThat(mpData.path("name").asText()).isEqualTo("mp.txt");
            assertThat(mpData.has("url")).isFalse();
            assertThat(server.call("POST", "/api/file_oa/upload_attachment", fileScopedKey.plaintext(), "alice", null,
                    "{\"doc\":\"" + mpTicket.fileId() + "\"}").status()).isEqualTo(200);
            assertThat(new String(server.fixture.uploadBody, StandardCharsets.UTF_8))
                    .contains("multipart-ticket-content");
        }
    }

    /**
     * 回归：免 Key 上传链接收到 multipart 时，Crab 先把整个正文解析进系统临时目录再核对票据，也不设文件上限。
     * 现在票据无效直接 404、不解析正文；有效票据按暂存区单文件上限解析，超限 400 且票据可重试；临时文件不留在磁盘上。
     */
    @Test
    void multipartTicketUploadChecksTheTicketFirstAndEnforcesTheFileLimit() throws Exception {
        Path home = temp.resolve("multipart-ticket-home");
        CrabConfig custom = CrabConfig.defaults()
                .withListen("127.0.0.1", 0)
                .withFiles(new dev.hermit.crab.files.FileStageSettings(1200, 4096, 1 << 20), 180);
        try (TestServer server = TestServer.open(home, PASSWORD, custom)) {
            HttpClient client = HttpClient.newHttpClient();
            Path tmp = server.runtime.fileStage().multipartTempDir();
            assertThat(tmp).startsWith(home);
            String big = "x".repeat(200_000);

            HttpResponse<String> fake = postMultipart(client, server.base() + "/api/-/uploads/" + "a".repeat(43), big);
            assertThat(fake.statusCode()).as(fake.body()).isEqualTo(404);
            assertThat(listFiles(tmp)).isEmpty();

            dev.hermit.crab.files.FileStage.UploadTicket ticket = server.runtime.fileStage()
                    .createUploadTicket(null, null, null);
            String url = server.base() + "/api/-/uploads/" + ticket.token();
            HttpResponse<String> tooBig = postMultipart(client, url, big);
            assertThat(tooBig.statusCode()).as(tooBig.body()).isEqualTo(400);
            assertThat(tooBig.body()).contains("单文件上限");
            assertThat(listFiles(tmp)).isEmpty();
            assertThat(server.runtime.fileStage().list()).isEmpty();

            HttpResponse<String> ok = postMultipart(client, url, "y".repeat(3000));
            assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
            assertThat(ApiJsonReader.data(ok.body()).path("size").asLong()).isEqualTo(3000);
            assertThat(listFiles(tmp)).isEmpty();
            assertThat(postMultipart(client, url, "z").statusCode()).isEqualTo(404);

            // 超限的 multipart 也算票据的失败次数：到上限后票据作废，不能一直拿来灌正文。
            String spent = server.base() + "/api/-/uploads/"
                    + server.runtime.fileStage().createUploadTicket(null, null, null).token();
            for (int i = 0; i < dev.hermit.crab.files.FileStage.MAX_TICKET_FAILURES; i++) {
                assertThat(postMultipart(client, spent, big).statusCode()).isEqualTo(400);
            }
            assertThat(postMultipart(client, spent, "y").statusCode()).isEqualTo(404);
        }
    }

    /**
     * 回归：multipart 解析抛运行时异常（例如 Content-Type 里的字符集不认识）时曾返回 500 且不记失败次数，
     * 同一张票据可以无限次拿来灌正文。
     */
    @Test
    void multipartParseErrorsAreRejectedAsBadInputAndCountAgainstTheTicket() throws Exception {
        Path home = temp.resolve("multipart-charset-home");
        try (TestServer server = TestServer.open(home, PASSWORD, CrabConfig.defaults().withListen("127.0.0.1", 0))) {
            HttpClient client = HttpClient.newHttpClient();
            String token = server.runtime.fileStage().createUploadTicket(null, null, null).token();
            String url = server.base() + "/api/-/uploads/" + token;
            String type = "multipart/form-data; boundary=BBB; charset=bogus-cs";
            for (int i = 0; i < dev.hermit.crab.files.FileStage.MAX_TICKET_FAILURES; i++) {
                HttpResponse<String> bad = postMultipart(client, url, type, "BBB", "x");
                assertThat(bad.statusCode()).as(bad.body()).isEqualTo(400);
                assertThat(bad.body()).contains("INVALID_INPUT");
            }
            assertThat(postMultipart(client, url, "y").statusCode()).isEqualTo(404);
            assertThat(listFiles(server.runtime.fileStage().multipartTempDir())).isEmpty();
        }
    }

    @Test
    void consoleCanDownloadStagedFilesWithSecurityHeadersAndRejectsApiKeys() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp.resolve("console-download"), PASSWORD, config)) {
            String key = server.apiKey.plaintext();
            byte[] sharedBytes = "console-shared-content".getBytes(StandardCharsets.UTF_8);
            byte[] keyOwnedBytes = "<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8);
            dev.hermit.crab.files.StagedFile shared = server.runtime.fileStage()
                    .store(sharedBytes, "月度报表.pdf", "application/pdf", null);
            dev.hermit.crab.files.StagedFile owned = server.runtime.fileStage()
                    .store(keyOwnedBytes, "report.html", "text/html", "k_other");

            HttpClient client = HttpClient.newHttpClient();
            // 清单依旧不泄露任何文件的免鉴权下载令牌
            String listBody = server.console("GET", "/console/api/files", null, true).body();
            assertThat(listBody).doesNotContain(shared.token()).doesNotContain(owned.token());

            // 控制台可以下载共享文件与归属 API Key 的文件，并附带完整防 XSS/缓存响应头
            HttpResponse<byte[]> sharedResp = client.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/files/" + shared.fileId() + "/download"))
                            .header("X-Hermit-Console", "1")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(sharedResp.statusCode()).isEqualTo(200);
            assertThat(sharedResp.body()).isEqualTo(sharedBytes);
            assertThat(sharedResp.headers().firstValue("Content-Type")).hasValue("application/pdf");
            assertThat(sharedResp.headers().firstValue("Content-Disposition").orElse(""))
                    .startsWith("attachment; filename*=UTF-8''")
                    .contains("%E6%9C%88%E5%BA%A6%E6%8A%A5%E8%A1%A8.pdf");
            assertThat(sharedResp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
            assertThat(sharedResp.headers().firstValue("Content-Security-Policy"))
                    .hasValue("default-src 'none'; sandbox");
            assertThat(sharedResp.headers().firstValue("Referrer-Policy")).hasValue("no-referrer");
            assertThat(sharedResp.headers().firstValue("Cache-Control")).hasValue("no-store");

            HttpResponse<byte[]> ownedResp = client.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/files/" + owned.fileId() + "/download"))
                            .header("X-Hermit-Console", "1")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(ownedResp.statusCode()).isEqualTo(200);
            assertThat(ownedResp.body()).isEqualTo(keyOwnedBytes);
            assertThat(ownedResp.headers().firstValue("Content-Disposition").orElse(""))
                    .isEqualTo("attachment; filename*=UTF-8''report.html");
            assertThat(ownedResp.headers().firstValue("Content-Security-Policy"))
                    .hasValue("default-src 'none'; sandbox");

            // 缺少 X-Hermit-Console 头被拒绝（403）
            HttpResponse<String> noHeader = client.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/files/" + owned.fileId() + "/download"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(noHeader.statusCode()).isEqualTo(403);

            // 携带 API Key（无论 Authorization 还是 X-Hermit-Key）即使加上 X-Hermit-Console 也一律 403 拒绝
            HttpResponse<String> withBearer = client.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/files/" + owned.fileId() + "/download"))
                            .header("X-Hermit-Console", "1")
                            .header("Authorization", "Bearer " + key)
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(withBearer.statusCode()).isEqualTo(403);
            assertThat(withBearer.body()).contains("FORBIDDEN");

            HttpResponse<String> withHermitKey = client.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/files/" + owned.fileId() + "/download"))
                            .header("X-Hermit-Console", "1")
                            .header("X-Hermit-Key", key)
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(withHermitKey.statusCode()).isEqualTo(403);
            assertThat(withHermitKey.body()).contains("FORBIDDEN");

            // 不存在或磁盘文件已删均返回干净 404 JSON，不携带 Content-Disposition
            HttpResponse<String> missing = client.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/files/f_missing/download"))
                            .header("X-Hermit-Console", "1")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(missing.statusCode()).isEqualTo(404);
            assertThat(missing.headers().firstValue("Content-Disposition")).isEmpty();
            assertThat(missing.body()).contains("NOT_FOUND");

            java.nio.file.Files.delete(shared.path());
            HttpResponse<String> vanished = client.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/files/" + shared.fileId() + "/download"))
                            .header("X-Hermit-Console", "1")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(vanished.statusCode()).isEqualTo(404);
            assertThat(vanished.headers().firstValue("Content-Disposition")).isEmpty();
            assertThat(vanished.body()).contains("NOT_FOUND");

            // 启用控制台口令后，未登录会话返回 401，携带登录 Cookie 则正常下载
            HttpResponse<String> setPw = client.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/session/password"))
                            .header("X-Hermit-Console", "1")
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"next\":\"console-secret-pass\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(setPw.statusCode()).as(setPw.body()).isEqualTo(200);
            String cookieHeader = setPw.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];

            HttpResponse<String> unauth = client.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/files/" + owned.fileId() + "/download"))
                            .header("X-Hermit-Console", "1")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(unauth.statusCode()).isEqualTo(401);

            HttpResponse<byte[]> authed = client.send(
                    HttpRequest.newBuilder(URI.create(server.base() + "/console/api/files/" + owned.fileId() + "/download"))
                            .header("X-Hermit-Console", "1")
                            .header("Cookie", cookieHeader)
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(authed.statusCode()).isEqualTo(200);
            assertThat(authed.body()).isEqualTo(keyOwnedBytes);
        }
    }

    private static List<Path> listFiles(Path dir) throws Exception {
        try (java.util.stream.Stream<Path> entries = java.nio.file.Files.list(dir)) {
            return entries.toList();
        }
    }

    private static HttpResponse<String> postMultipart(HttpClient client, String url, String content) throws Exception {
        String boundary = "----HermitTicketBoundary77";
        return postMultipart(client, url, "multipart/form-data; boundary=" + boundary, boundary, content);
    }

    private static HttpResponse<String> postMultipart(
            HttpClient client, String url, String contentType, String boundary, String content) throws Exception {
        String body = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"mp.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\n"
                + content + "\r\n"
                + "--" + boundary + "--\r\n";
        return client.send(
                HttpRequest.newBuilder(URI.create(url))
                        .header("Content-Type", contentType)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static HttpResponse<String> postFile(
            HttpClient client, String base, String key, String name, String body) throws Exception {
        return client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/-/files?name=" + name))
                        .header("Authorization", "Bearer " + key)
                        .header("Content-Type", "text/plain")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private long countFiles(TestServer server) throws Exception {
        Path dir = temp.resolve("files").resolve("data").resolve("files");
        if (!java.nio.file.Files.isDirectory(dir)) {
            return 0;
        }
        try (java.util.stream.Stream<Path> entries = java.nio.file.Files.list(dir)) {
            return entries.count();
        }
    }

    /** 读 {@code data}，不依赖生产代码的包内工具。 */
    private static final class ApiJsonReader {
        static JsonNode data(String body) throws Exception {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).path("data");
        }
    }
}
