package dev.hermit.it;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.hermit.crab.engine.CrabVersion;
import dev.hermit.crab.runtime.CrabServer;
import dev.hermit.crab.runtime.ManagedMode;
import dev.hermit.crab.testing.LegacyOaFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * 跨进程验收测试：
 * <ol>
 *   <li>Crab API Key 在线修改权限范围：原明文不变、立即作用于 HTTP 与 MCP、拒绝 API Key 自我提权并落配置审计；</li>
 *   <li>Reef 调高「最低要求 Crab 版本」门禁前预演受影响活跃客户端，启用门禁后受控模式 Crab 立即锁定（423），清空后自动恢复。</li>
 * </ol>
 */
class ApiKeyEditAndReefVersionImpactAcceptanceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ADMIN_USER = "gate-admin";
    private static final String ADMIN_PASSWORD = "gate-admin-secret";
    private static final String AGENT_TOKEN = "gate-agent-token";
    private static final String OA_PASSWORD = "gate-oa-secret";
    private static final String MCP_PROTOCOL = "2025-11-25";
    private static final Duration POLL = Duration.ofSeconds(30);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final List<String> secrets = new ArrayList<>(List.of(ADMIN_PASSWORD, AGENT_TOKEN, OA_PASSWORD));

    @TempDir
    Path temp;

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void apiKeyLiveEditAndReefMinVersionGateImpactPreview() throws Exception {
        Path reefJar = Path.of(System.getProperty("hermit.reef.jar"));
        assertThat(reefJar).isRegularFile();

        try (LegacyOaFixture fixture = new LegacyOaFixture(OA_PASSWORD)) {
            int reefPort = freePort();
            Path reefData = temp.resolve("reef");
            Path reefLog = temp.resolve("reef.log");
            Process reef = startReef(reefJar, reefPort, reefData, reefLog);
            try {
                String reefBase = "http://127.0.0.1:" + reefPort;
                waitUntil(Duration.ofSeconds(90), () -> reef.isAlive() && loginStatus(reefBase) == 200, reef, reefLog);
                assertThat(reef.isAlive()).isTrue();
                String adminToken = login(reefBase);
                String publicPem = signingKey(reefBase, adminToken);
                Path pub = temp.resolve("reef.pub");
                Files.writeString(pub, publicPem);

                String yaml = sampleWithWriteAction();
                upload(reefBase, adminToken, "legacy_oa.yaml", yaml.getBytes(StandardCharsets.UTF_8));
                publish(reefBase, adminToken, "legacy_oa", "1.0.0");

                Path crabHome = temp.resolve("crab");
                Files.createDirectories(crabHome);
                Files.writeString(crabHome.resolve("config.yml"), """
                        reef:
                          url: %s
                          token: %s
                          public_key: %s
                        server:
                          host: 127.0.0.1
                          port: 0
                        sync:
                          interval_seconds: 60
                        """.formatted(reefBase, AGENT_TOKEN, pub.toAbsolutePath()));
                Function<String, String> env = name -> switch (name) {
                    case "HERMIT_HOME" -> crabHome.toString();
                    case ManagedMode.ENV -> "true";
                    default -> null;
                };
                try (CrabServer crab = CrabServer.start(env)) {
                    String crabBase = "http://127.0.0.1:" + crab.port();

                    // 先确认受控模式租约已激活且未锁定，且 Reef 记录了本台 Crab 实例与当前版本号
                    JsonNode initialLease = console(crabBase, "POST", "/console/api/lease/check", "{}");
                    assertThat(initialLease.path("data").path("managed").asBoolean()).isTrue();
                    assertThat(initialLease.path("data").path("locked").asBoolean()).isFalse();

                    JsonNode subscribed = console(
                            crabBase, "POST", "/console/api/conches/legacy_oa/subscription", "{}");
                    assertThat(subscribed.path("data").path("subscribed").asBoolean()).isTrue();
                    console(crabBase, "POST", "/console/api/conches/legacy_oa/accounts", "{\"name\":\"alice\"}");
                    console(crabBase, "PUT", "/console/api/conches/legacy_oa/config",
                            "{\"base_url\":\"" + fixture.baseUrl() + "\"}");
                    console(crabBase, "PUT", "/console/api/conches/legacy_oa/accounts/alice/credentials",
                            "{\"username\":\"alice\",\"password\":\"" + OA_PASSWORD + "\"}");

                    // --- 第一部分：API Key 在线编辑权限范围 ---
                    JsonNode created = console(crabBase, "POST", "/console/api/apikeys", """
                            {
                              "name": "readonly-caller",
                              "readOnly": true,
                              "all": false,
                              "conches": ["legacy_oa"],
                              "actions": ["legacy_oa.list_todo"]
                            }
                            """);
                    String keyId = created.path("data").path("id").asText();
                    String plaintext = created.path("data").path("plaintext").asText();
                    String prefix = created.path("data").path("prefix").asText();
                    secrets.add(plaintext);

                    // 初始：只读能力成功，写能力 403，MCP 只见只读工具
                    assertThat(get(crabBase, "/api/legacy_oa/list_todo", plaintext).statusCode()).isEqualTo(200);
                    assertThat(post(crabBase, "/api/legacy_oa/save_note", plaintext, "{\"text\":\"hi\"}").statusCode())
                            .isEqualTo(403);
                    String mcpSession = mcpInitialize(crabBase, plaintext);
                    assertThat(mcpToolNames(crabBase, plaintext, mcpSession))
                            .contains("call_capability")
                            .doesNotContain("call_write_capability");

                    // API Key 不能通过控制台接口自我提权
                    HttpResponse<String> selfEscalate = http.send(
                            HttpRequest.newBuilder(URI.create(crabBase + "/console/api/apikeys/" + keyId))
                                    .timeout(Duration.ofSeconds(20))
                                    .header("X-Hermit-Console", "1")
                                    .header("Authorization", "Bearer " + plaintext)
                                    .PUT(HttpRequest.BodyPublishers.ofString(
                                            "{\"name\":\"escalated\",\"readOnly\":false,\"all\":true}"))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    assertThat(selfEscalate.statusCode()).isEqualTo(403);

                    // 控制台在线放宽到可写，同一把 Key 原明文不改变、立即生效
                    JsonNode edited = console(crabBase, "PUT", "/console/api/apikeys/" + keyId, """
                            {
                              "name": "rw-caller",
                              "readOnly": false,
                              "all": false,
                              "conches": ["legacy_oa"],
                              "actions": []
                            }
                            """);
                    assertThat(edited.path("data").path("name").asText()).isEqualTo("rw-caller");
                    assertThat(edited.path("data").path("prefix").asText()).isEqualTo(prefix);
                    assertThat(edited.path("data").has("plaintext")).isFalse();
                    assertThat(post(crabBase, "/api/legacy_oa/save_note", plaintext, "{\"text\":\"hi\"}").statusCode())
                            .isEqualTo(200);
                    assertThat(mcpToolNames(crabBase, plaintext, mcpSession))
                            .contains("call_capability", "call_write_capability", "call_sensitive_capability");

                    JsonNode audit = console(crabBase, "GET", "/console/api/audit?limit=10", null);
                    assertThat(audit.toString()).contains("API_KEY_UPDATED").contains("readOnly");

                    // --- 第二部分：Reef 调高最低版本门禁前的受影响客户端预览 + 锁定与恢复 ---
                    String currentVersion = CrabVersion.CURRENT.toString();
                    waitUntil(POLL, () -> {
                        try {
                            HttpResponse<String> resp = get(
                                    reefBase,
                                    "/api/admin/settings/crab-version-impact?minVersion=9.0.0",
                                    adminToken);
                            return resp.statusCode() == 200
                                    && json(resp).path("data").path("affectedActiveCount").asInt() >= 1;
                        } catch (Exception ex) {
                            return false;
                        }
                    });

                    HttpResponse<String> highImpact = get(
                            reefBase, "/api/admin/settings/crab-version-impact?minVersion=9.0.0", adminToken);
                    assertThat(highImpact.statusCode()).isEqualTo(200);
                    JsonNode highData = json(highImpact).path("data");
                    assertThat(highData.path("activeInstances").asInt()).isEqualTo(1);
                    assertThat(highData.path("affectedActiveCount").asInt()).isEqualTo(1);
                    assertThat(highData.path("versionDistribution").get(0).path("version").asText())
                            .isEqualTo(currentVersion);
                    assertThat(highData.path("versionDistribution").get(0).path("belowMin").asBoolean()).isTrue();
                    assertThat(highData.path("affectedSamples").get(0).path("crabVersion").asText())
                            .isEqualTo(currentVersion);
                    assertThat(highData.path("affectedSamples").get(0).path("reason").asText()).isEqualTo("BELOW_MIN");

                    // 低于当前版本的候选门禁不影响活跃客户端
                    HttpResponse<String> safeImpact = get(
                            reefBase, "/api/admin/settings/crab-version-impact?minVersion=1.0.0", adminToken);
                    assertThat(safeImpact.statusCode()).isEqualTo(200);
                    assertThat(json(safeImpact).path("data").path("affectedActiveCount").asInt()).isZero();

                    // 正式调高 Reef 最低版本门禁 -> Crab 复检后立即进入 VERSION_TOO_LOW 锁定（423）
                    HttpResponse<String> raiseGate = put(
                            reefBase,
                            "/api/admin/settings",
                            adminToken,
                            "{\"minCrabVersion\":\"9.0.0\"}");
                    assertThat(raiseGate.statusCode()).isEqualTo(200);

                    JsonNode lockedLease = console(crabBase, "POST", "/console/api/lease/check", "{}");
                    assertThat(lockedLease.path("data").path("locked").asBoolean()).isTrue();
                    assertThat(lockedLease.path("data").path("reason").asText()).isEqualTo("VERSION_TOO_LOW");

                    HttpResponse<String> blockedCall = get(crabBase, "/api/legacy_oa/list_todo", plaintext);
                    assertThat(blockedCall.statusCode()).isEqualTo(423);
                    assertThat(json(blockedCall).path("error").path("code").asText()).isEqualTo("CLIENT_LOCKED");

                    // 清空最低版本门禁 -> Crab 复检后自动恢复可调用
                    HttpResponse<String> clearGate = put(
                            reefBase,
                            "/api/admin/settings",
                            adminToken,
                            "{\"minCrabVersion\":null}");
                    assertThat(clearGate.statusCode()).isEqualTo(200);

                    JsonNode unlockedLease = console(crabBase, "POST", "/console/api/lease/check", "{}");
                    assertThat(unlockedLease.path("data").path("locked").asBoolean()).isFalse();
                    assertThat(get(crabBase, "/api/legacy_oa/list_todo", plaintext).statusCode()).isEqualTo(200);
                }
            } finally {
                reef.destroyForcibly();
                reef.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    private Process startReef(Path jar, int port, Path dataDir, Path log) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(
                java,
                "-jar", jar.toString(),
                "--server.address=127.0.0.1",
                "--server.port=" + port,
                "--hermit.reef.data-dir=" + dataDir.toAbsolutePath(),
                "--spring.datasource.url=jdbc:h2:file:" + dataDir.resolve("reef").toAbsolutePath() + ";DB_CLOSE_DELAY=-1");
        Map<String, String> env = builder.environment();
        env.put("HERMIT_REEF_ADMIN_USER", ADMIN_USER);
        env.put("HERMIT_REEF_ADMIN_PASSWORD", ADMIN_PASSWORD);
        env.put("HERMIT_REEF_AGENT_TOKEN", AGENT_TOKEN);
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        return builder.start();
    }

    private int loginStatus(String base) {
        try {
            return post(base, "/api/admin/login", null,
                    "{\"username\":\"" + ADMIN_USER + "\",\"password\":\"" + ADMIN_PASSWORD + "\"}").statusCode();
        } catch (Exception ex) {
            return 0;
        }
    }

    private String login(String base) throws Exception {
        HttpResponse<String> response = post(base, "/api/admin/login", null,
                "{\"username\":\"" + ADMIN_USER + "\",\"password\":\"" + ADMIN_PASSWORD + "\"}");
        assertThat(response.statusCode()).as(safe(response.body())).isEqualTo(200);
        String token = json(response).path("data").path("token").asText();
        secrets.add(token);
        return token;
    }

    private String signingKey(String base, String token) throws Exception {
        HttpResponse<String> response = get(base, "/api/admin/signing-key", token);
        assertThat(response.statusCode()).as(safe(response.body())).isEqualTo(200);
        return json(response).path("data").path("publicKey").asText();
    }

    private void upload(String base, String token, String fileName, byte[] bytes) throws Exception {
        String boundary = "----HermitGateBoundary" + System.nanoTime();
        String head = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\n"
                + "Content-Type: text/yaml\r\n\r\n";
        byte[] prefix = head.getBytes(StandardCharsets.UTF_8);
        byte[] suffix = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[prefix.length + bytes.length + suffix.length];
        System.arraycopy(prefix, 0, body, 0, prefix.length);
        System.arraycopy(bytes, 0, body, prefix.length, bytes.length);
        System.arraycopy(suffix, 0, body, prefix.length + bytes.length, suffix.length);
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/api/admin/conches"))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).as(safe(response.body())).isEqualTo(200);
    }

    private void publish(String base, String token, String conch, String version) throws Exception {
        HttpResponse<String> response = post(
                base, "/api/admin/conches/" + conch + "/versions/" + version + "/publish", token, "");
        assertThat(response.statusCode()).as(safe(response.body())).isEqualTo(200);
    }

    private JsonNode console(String base, String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(20))
                .header("X-Hermit-Console", "1");
        if ("GET".equals(method)) {
            builder.GET();
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        }
        HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).as(safe(response.body())).isEqualTo(200);
        return json(response);
    }

    private String mcpInitialize(String base, String key) throws Exception {
        String body = """
                {
                  "jsonrpc": "2.0",
                  "id": 1,
                  "method": "initialize",
                  "params": {
                    "protocolVersion": "%s",
                    "capabilities": {},
                    "clientInfo": {"name": "it", "version": "1.0"}
                  }
                }
                """.formatted(MCP_PROTOCOL);
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(base + "/mcp"))
                        .timeout(Duration.ofSeconds(20))
                        .header("Authorization", "Bearer " + key)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).as(safe(response.body())).isEqualTo(200);
        return response.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    private List<String> mcpToolNames(String base, String key, String sessionId) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(base + "/mcp"))
                        .timeout(Duration.ofSeconds(20))
                        .header("Authorization", "Bearer " + key)
                        .header("Mcp-Session-Id", sessionId)
                        .header("MCP-Protocol-Version", MCP_PROTOCOL)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).as(safe(response.body())).isEqualTo(200);
        List<String> names = new ArrayList<>();
        for (JsonNode tool : json(response).path("result").path("tools")) {
            names.add(tool.path("name").asText());
        }
        return names;
    }

    private HttpResponse<String> get(String base, String path, String bearer) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(20))
                .GET();
        if (bearer != null) {
            builder.header("Authorization", "Bearer " + bearer);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> post(String base, String path, String bearer, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        if (bearer != null) {
            builder.header("Authorization", "Bearer " + bearer);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> put(String base, String path, String bearer, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        if (bearer != null) {
            builder.header("Authorization", "Bearer " + bearer);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private JsonNode json(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body());
    }

    private String safe(String body) {
        String text = body == null ? "" : body;
        for (String secret : secrets) {
            if (secret != null && secret.length() >= 4) {
                text = text.replace(secret, "[redacted]");
            }
        }
        return text;
    }

    private void waitUntil(Duration limit, BooleanSupplier condition) throws Exception {
        waitUntil(limit, condition, null, null);
    }

    private void waitUntil(Duration limit, BooleanSupplier condition, Process process, Path log) throws Exception {
        long end = System.nanoTime() + limit.toNanos();
        while (System.nanoTime() < end) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        String detail = "";
        if (log != null && Files.isRegularFile(log)) {
            String text = Files.readString(log);
            detail = safe(text.length() > 4000 ? text.substring(text.length() - 4000) : text);
        }
        if (process != null && !process.isAlive()) {
            detail = "reef exited " + process.exitValue() + "\n" + detail;
        }
        throw new AssertionError("timed out\n" + detail);
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String sampleWithWriteAction() throws Exception {
        String sample;
        try (InputStream in = ApiKeyEditAndReefVersionImpactAcceptanceTest.class.getClassLoader()
                .getResourceAsStream("samples/legacy_oa.yaml")) {
            if (in == null) {
                throw new IllegalStateException("classpath is missing samples/legacy_oa.yaml");
            }
            sample = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String writeAction = """
                save_note:
                  title: 保存备注
                  description: 保存一条备注，用于写权限在线编辑验收。
                  method: POST
                  input:
                    text: { type: string, description: 备注正文 }
                  steps:
                    - request:
                        method: GET
                        path: /todo/list.aspx
                    - set:
                        saved: true
                  output:
                    saved: { type: boolean, description: 是否已保存 }
                  examples:
                    - input: { text: hello }
                      output: { saved: true }
                  notes: 验收写能力。
                  mcp: { read_only: false }
                """.stripIndent().indent(2);
        return sample.replace("health_check:", writeAction + "health_check:");
    }
}
