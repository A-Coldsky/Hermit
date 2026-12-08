package dev.hermit.crab.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.hermit.common.pkg.ConchIcon;
import dev.hermit.common.pkg.Ed25519Keys;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.gateway.CrabHttpServer;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.CreatedApiKey;
import dev.hermit.crab.testing.FakeReef;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Base64;
import java.util.Set;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConchIconSyncAndConsoleTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @TempDir
    Path temp;

    @Test
    void syncsSubscribedIconsCachesByHashLazilyFetchesCatalogAndRejectsTamperedIcon() throws Exception {
        byte[] iconA1 = renderPng(32, 32, new Color(0x25, 0x63, 0xEB));
        byte[] iconA2 = renderPng(48, 48, new Color(0x05, 0x96, 0x69));
        byte[] iconUnsub = renderPng(32, 32, new Color(0xD9, 0x77, 0x06));
        String shaA1 = ConchIcon.sha256Hex(iconA1);
        String shaA2 = ConchIcon.sha256Hex(iconA2);
        String shaUnsub = ConchIcon.sha256Hex(iconUnsub);

        try (FakeReef reef = new FakeReef()) {
            reef.expectToken("tok-a");
            reef.publish(sampleYaml("sub_oa", "1.0.0"));
            reef.publish(sampleYaml("unsub_oa", "1.0.0"));
            reef.publish(sampleYaml("tampered_oa", "1.0.0"));
            reef.setIcon("sub_oa", "image/png", iconA1);
            reef.setIcon("unsub_oa", "image/png", iconUnsub);
            reef.setTamperedIcon(
                    "tampered_oa",
                    "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                    "image/png",
                    iconUnsub);

            CrabPaths paths = new CrabPaths(temp.resolve("crab1"));
            try (CrabRuntime runtime = CrabRuntime.open(paths, CrabConfig.defaults().withListen("127.0.0.1", 0), n -> null);
                 CrabHttpServer server = startServer(runtime)) {
                String base = "http://127.0.0.1:" + server.port();

                // 连接 Reef A
                HttpResponse<String> boot = consoleText(
                        "POST", base + "/console/api/reef/bootstrap",
                        bootstrapJson(reef, "tok-a", reef.keys().getPublic()), "application/json");
                assertThat(boot.statusCode()).isEqualTo(200);

                // 未订阅前不主动拉取任何图标
                assertThat(reef.iconFetches("sub_oa")).isZero();
                assertThat(reef.iconFetches("unsub_oa")).isZero();

                // 订阅 sub_oa：主动拉取一次并落盘到 data/icons/blobs + refs
                HttpResponse<String> sub = consoleText("POST", base + "/console/api/conches/sub_oa/subscription", "", "application/json");
                assertThat(sub.statusCode()).isEqualTo(200);
                assertThat(reef.iconFetches("sub_oa")).isEqualTo(1);
                assertThat(reef.iconFetches("unsub_oa")).isZero();
                assertThat(Files.exists(paths.data().resolve("icons/blobs/" + shaA1 + ".bin"))).isTrue();

                // 列表与详情均返回 iconSha256
                JsonNode conches = JSON.readTree(consoleText("GET", base + "/console/api/conches", null, null).body())
                        .path("data").path("conches");
                assertThat(conches.get(0).path("iconSha256").asText()).isEqualTo(shaA1);
                JsonNode detail = JSON.readTree(consoleText("GET", base + "/console/api/conches/sub_oa", null, null).body())
                        .path("data");
                assertThat(detail.path("iconSha256").asText()).isEqualTo(shaA1);

                // GET /console/api/conches/sub_oa/icon?v=<sha> 返回正确字节、安全头与 ETag/304
                HttpResponse<byte[]> iconResp = consoleBytes("GET", base + "/console/api/conches/sub_oa/icon?v=" + shaA1, null);
                assertThat(iconResp.statusCode()).isEqualTo(200);
                assertThat(iconResp.body()).isEqualTo(iconA1);
                assertThat(iconResp.headers().firstValue("Content-Type")).contains("image/png");
                assertThat(iconResp.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
                assertThat(iconResp.headers().firstValue("Content-Security-Policy")).contains("default-src 'none'; sandbox");
                assertThat(iconResp.headers().firstValue("Cache-Control")).contains("private, max-age=31536000, immutable");
                assertThat(iconResp.headers().firstValue("ETag")).contains("\"" + shaA1 + "\"");

                HttpResponse<byte[]> notModified = consoleBytes(
                        "GET", base + "/console/api/conches/sub_oa/icon?v=" + shaA1, "\"" + shaA1 + "\"");
                assertThat(notModified.statusCode()).isEqualTo(304);

                // 清单 ETag 变化但 sub_oa 图标哈希未变：零重复下载
                reef.bustEtag();
                runtime.syncOnce(Actors.CONSOLE);
                assertThat(reef.iconFetches("sub_oa")).isEqualTo(1);

                // 商店未订阅包按需拉取并缓存；第二次请求零网络
                JsonNode catalog = JSON.readTree(consoleText("GET", base + "/console/api/catalog", null, null).body())
                        .path("data").path("conches");
                assertThat(catalog.toString()).contains(shaUnsub);
                HttpResponse<byte[]> cat1 = consoleBytes("GET", base + "/console/api/catalog/unsub_oa/icon?v=" + shaUnsub, null);
                assertThat(cat1.statusCode()).isEqualTo(200);
                assertThat(cat1.body()).isEqualTo(iconUnsub);
                assertThat(reef.iconFetches("unsub_oa")).isEqualTo(1);
                HttpResponse<byte[]> cat2 = consoleBytes("GET", base + "/console/api/catalog/unsub_oa/icon?v=" + shaUnsub, null);
                assertThat(cat2.statusCode()).isEqualTo(200);
                assertThat(reef.iconFetches("unsub_oa")).isEqualTo(1);

                // 哈希不匹配的篡改图标被拒绝，返回 404 且不写入 blobs
                HttpResponse<byte[]> bad = consoleBytes("GET", base + "/console/api/catalog/tampered_oa/icon", null);
                assertThat(bad.statusCode()).isEqualTo(404);
                assertThat(Files.exists(paths.data().resolve(
                        "icons/blobs/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.bin"))).isFalse();

                // Reef 更换图标（规则包版本未变）→ 同步更新哈希与字节
                reef.setIcon("sub_oa", "image/png", iconA2);
                runtime.syncOnce(Actors.CONSOLE);
                assertThat(reef.iconFetches("sub_oa")).isEqualTo(2);
                JsonNode detailUpdated = JSON.readTree(consoleText("GET", base + "/console/api/conches/sub_oa", null, null).body())
                        .path("data");
                assertThat(detailUpdated.path("iconSha256").asText()).isEqualTo(shaA2);
                assertThat(consoleBytes("GET", base + "/console/api/conches/sub_oa/icon", null).body()).isEqualTo(iconA2);

                // Reef 删除图标 → 同步清除本地引用，返回 404
                reef.removeIcon("sub_oa");
                runtime.syncOnce(Actors.CONSOLE);
                JsonNode detailCleared = JSON.readTree(consoleText("GET", base + "/console/api/conches/sub_oa", null, null).body())
                        .path("data");
                assertThat(detailCleared.path("iconSha256").isNull()).isTrue();
                assertThat(consoleBytes("GET", base + "/console/api/conches/sub_oa/icon", null).statusCode()).isEqualTo(404);
            }
        }
    }

    @Test
    void preservesOfficialIconOfflineAndIsolatesSameNameAcrossReefs() throws Exception {
        byte[] iconA = renderPng(32, 32, new Color(0x7C, 0x3A, 0xED));
        byte[] iconB = renderPng(32, 32, new Color(0xDC, 0x26, 0x26));
        String shaA = ConchIcon.sha256Hex(iconA);
        String shaB = ConchIcon.sha256Hex(iconB);

        try (FakeReef reefA = new FakeReef(); FakeReef reefB = new FakeReef()) {
            reefA.expectToken("tok-a");
            reefA.publish(sampleYaml("shared_oa", "1.0.0"));
            reefA.setIcon("shared_oa", "image/png", iconA);

            reefB.expectToken("tok-b");
            reefB.publish(sampleYaml("shared_oa", "1.0.0"));
            reefB.setIcon("shared_oa", "image/png", iconB);

            CrabPaths paths = new CrabPaths(temp.resolve("crab-multi"));
            try (CrabRuntime runtime = CrabRuntime.open(paths, CrabConfig.defaults().withListen("127.0.0.1", 0), n -> null);
                 CrabHttpServer server = startServer(runtime)) {
                String base = "http://127.0.0.1:" + server.port();

                assertThat(consoleText("POST", base + "/console/api/reef/bootstrap",
                        bootstrapJson(reefA, "tok-a", reefA.keys().getPublic()), "application/json").statusCode()).isEqualTo(200);
                assertThat(consoleText("POST", base + "/console/api/conches/shared_oa/subscription", "", "application/json").statusCode()).isEqualTo(200);

                // 断开 Reef A 后离线图标依然可读
                assertThat(consoleText("POST", base + "/console/api/reef/disconnect", "", "application/json").statusCode()).isEqualTo(200);
                HttpResponse<byte[]> offlineIcon = consoleBytes("GET", base + "/console/api/conches/shared_oa/icon", null);
                assertThat(offlineIcon.statusCode()).isEqualTo(200);
                assertThat(offlineIcon.body()).isEqualTo(iconA);

                // 切换到 Reef B（有同名 shared_oa 图标 B）
                assertThat(consoleText("POST", base + "/console/api/reef/bootstrap?mode=add",
                        bootstrapJson(reefB, "tok-b", reefB.keys().getPublic()), "application/json").statusCode()).isEqualTo(200);

                // 商店目录展示 Reef B 的图标 B，已装离线包依然展示 Reef A 的图标 A，互不污染
                HttpResponse<byte[]> catalogB = consoleBytes("GET", base + "/console/api/catalog/shared_oa/icon?v=" + shaB, null);
                assertThat(catalogB.statusCode()).isEqualTo(200);
                assertThat(catalogB.body()).isEqualTo(iconB);

                HttpResponse<byte[]> installedA = consoleBytes("GET", base + "/console/api/conches/shared_oa/icon?v=" + shaA, null);
                assertThat(installedA.statusCode()).isEqualTo(200);
                assertThat(installedA.body()).isEqualTo(iconA);
            }
        }
    }

    @Test
    void supportsLocalIconUploadValidationApiKeyGuardSubmissionAttachmentAndDeletion() throws Exception {
        byte[] png1 = renderPng(32, 32, new Color(0x0D, 0x94, 0x88));
        byte[] png2 = renderPng(64, 64, new Color(0xBE, 0x18, 0x5D));
        String sha1 = ConchIcon.sha256Hex(png1);
        String sha2 = ConchIcon.sha256Hex(png2);

        try (FakeReef reef = new FakeReef()) {
            reef.expectToken("tok-local");
            CrabPaths paths = new CrabPaths(temp.resolve("crab-local"));
            try (CrabRuntime runtime = CrabRuntime.open(paths, CrabConfig.defaults().withListen("127.0.0.1", 0), n -> null);
                 CrabHttpServer server = startServer(runtime)) {
                String base = "http://127.0.0.1:" + server.port();

                // 连接 Reef 以便测试本地提交审批附带图标
                assertThat(consoleText("POST", base + "/console/api/reef/bootstrap",
                        bootstrapJson(reef, "tok-local", reef.keys().getPublic()), "application/json").statusCode()).isEqualTo(200);

                // 导入本地规则包
                HttpResponse<String> imp = consoleText(
                        "POST", base + "/console/api/local-conches", sampleYaml("local_oa", "1.0.0"), "application/yaml");
                assertThat(imp.statusCode()).isEqualTo(200);

                // 1. multipart/form-data 上传本地图标
                HttpResponse<String> up1 = putMultipartIcon(base + "/console/api/local-conches/local_oa/icon", png1, "logo.png", "image/png", null);
                assertThat(up1.statusCode()).isEqualTo(200);
                assertThat(JSON.readTree(up1.body()).path("data").path("iconSha256").asText()).isEqualTo(sha1);
                assertThat(Files.exists(paths.localConches().resolve(".icons/local_oa.bin"))).isTrue();

                // local-conches 列表与 conches 详情均返回 iconSha256
                JsonNode locals = JSON.readTree(consoleText("GET", base + "/console/api/local-conches", null, null).body())
                        .path("data").path("conches");
                assertThat(locals.get(0).path("iconSha256").asText()).isEqualTo(sha1);
                assertThat(consoleBytes("GET", base + "/console/api/conches/local_oa/icon", null).body()).isEqualTo(png1);

                // 2. 原始 image/png 替换上传
                HttpRequest rawPut = HttpRequest.newBuilder(URI.create(base + "/console/api/local-conches/local_oa/icon"))
                        .header("X-Hermit-Console", "1")
                        .header("Content-Type", "image/png")
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(png2))
                        .build();
                HttpResponse<String> up2 = HTTP.send(rawPut, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertThat(up2.statusCode()).isEqualTo(200);
                assertThat(JSON.readTree(up2.body()).path("data").path("iconSha256").asText()).isEqualTo(sha2);

                // 3. 拒绝 SVG 与超 64 KiB
                byte[] svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".getBytes(StandardCharsets.UTF_8);
                assertThat(putMultipartIcon(base + "/console/api/local-conches/local_oa/icon", svg, "evil.svg", "image/svg+xml", null)
                        .statusCode()).isEqualTo(400);
                byte[] tooBig = new byte[ConchIcon.MAX_BYTES + 100];
                assertThat(putMultipartIcon(base + "/console/api/local-conches/local_oa/icon", tooBig, "big.png", "image/png", null)
                        .statusCode()).isEqualTo(400);

                // 4. 拒绝携带 API Key 修改/删除图标
                CreatedApiKey apiKey = runtime.admin().createApiKey(
                        "dev", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CLI);
                assertThat(putMultipartIcon(base + "/console/api/local-conches/local_oa/icon", png1, "logo.png", "image/png", apiKey.plaintext())
                        .statusCode()).isEqualTo(403);
                HttpRequest delWithKey = HttpRequest.newBuilder(URI.create(base + "/console/api/local-conches/local_oa/icon"))
                        .header("X-Hermit-Console", "1")
                        .header("Authorization", "Bearer " + apiKey.plaintext())
                        .DELETE()
                        .build();
                assertThat(HTTP.send(delWithKey, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

                // 5. 提交本地包到 Reef 审批：自动附带本地图标 Base64
                HttpResponse<String> submit = consoleText(
                        "POST", base + "/console/api/local-conches/local_oa/submit", "{\"note\":\"带图标提交\"}", "application/json");
                assertThat(submit.statusCode()).isEqualTo(200);
                assertThat(reef.submissionBodies()).hasSize(1);
                JsonNode sentToReef = JSON.readTree(reef.submissionBodies().get(0));
                assertThat(sentToReef.path("icon").asText()).isEqualTo(Base64.getEncoder().encodeToString(png2));

                // 6. 删除本地图标
                HttpResponse<String> del = consoleText("DELETE", base + "/console/api/local-conches/local_oa/icon", null, null);
                assertThat(del.statusCode()).isEqualTo(200);
                assertThat(JSON.readTree(del.body()).path("data").path("deleted").asBoolean()).isTrue();
                assertThat(consoleBytes("GET", base + "/console/api/conches/local_oa/icon", null).statusCode()).isEqualTo(404);

                // 7. 再次上传后直接删除本地包：同步清理 .icons/local_oa.bin
                assertThat(putMultipartIcon(base + "/console/api/local-conches/local_oa/icon", png1, "logo.png", "image/png", null)
                        .statusCode()).isEqualTo(200);
                assertThat(Files.exists(paths.localConches().resolve(".icons/local_oa.bin"))).isTrue();
                assertThat(consoleText("DELETE", base + "/console/api/local-conches/local_oa", null, null).statusCode()).isEqualTo(200);
                assertThat(Files.exists(paths.localConches().resolve(".icons/local_oa.bin"))).isFalse();
            }
        }
    }

    private static CrabHttpServer startServer(CrabRuntime runtime) {
        CrabHttpServer server = new CrabHttpServer(runtime);
        server.start();
        return server;
    }

    private static HttpResponse<String> consoleText(String method, String url, String body, String contentType) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("X-Hermit-Console", "1");
        if (contentType != null) {
            b.header("Content-Type", contentType);
        }
        if ("GET".equals(method) || "DELETE".equals(method)) {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b.method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body, StandardCharsets.UTF_8));
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static HttpResponse<byte[]> consoleBytes(String method, String url, String ifNoneMatch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("X-Hermit-Console", "1");
        if (ifNoneMatch != null) {
            b.header("If-None-Match", ifNoneMatch);
        }
        b.method(method, HttpRequest.BodyPublishers.noBody());
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static HttpResponse<String> putMultipartIcon(
            String url, byte[] fileBytes, String fileName, String fileContentType, String bearerKey) throws Exception {
        String boundary = "----HermitIconTestBoundary12345";
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(("Content-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(("Content-Type: " + fileContentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(fileBytes);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("X-Hermit-Console", "1")
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()));
        if (bearerKey != null) {
            b.header("Authorization", "Bearer " + bearerKey);
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String bootstrapJson(FakeReef reef, String token, PublicKey key) {
        ObjectNode root = JSON.createObjectNode();
        root.put("kind", "hermit-crab-bootstrap");
        root.put("version", 1);
        ObjectNode r = root.putObject("reef");
        r.put("url", reef.base().toString());
        r.put("token", token);
        r.put("publicKey", Ed25519Keys.writePublicPem(key));
        root.put("owner", "alice");
        root.put("tokenName", "test-pc");
        root.put("createdAt", "2026-11-04T04:00:00Z");
        return root.toString();
    }

    private static byte[] renderPng(int width, int height, Color color) throws Exception {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, width, height);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(ImageIO.write(img, "png", out)).isTrue();
        return out.toByteArray();
    }

    private static String sampleYaml(String conch, String version) {
        return """
                conch: %s
                version: %s
                driver: http
                min_crab_version: 1.0.0
                base_url: "https://oa.example.internal"
                title: 图标测试包
                description: 用于测试图标同步与本地图标管理
                credentials: {}
                actions:
                  ping:
                    title: 探测
                    description: 探测接口
                    output:
                      ok: { type: string, description: 结果, value: "{{ok}}" }
                    examples:
                      - input: {}
                        output: { ok: "true" }
                    notes: 只读探测
                    steps:
                      - request:
                          method: GET
                          path: /ping
                      - extract:
                          ok: { jsonpath: "$.ok" }
                """.formatted(conch, version);
    }
}
