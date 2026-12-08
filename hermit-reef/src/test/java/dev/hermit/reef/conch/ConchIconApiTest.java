package dev.hermit.reef.conch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.hermit.common.pkg.ConchIcon;
import dev.hermit.reef.security.AgentAccessFilter;
import dev.hermit.reef.testsupport.ReefTestConfig;
import dev.hermit.reef.testsupport.TestDataDirs;
import dev.hermit.reef.testsupport.TestSecrets;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = "hermit.reef.agent-token=" + ConchIconApiTest.AGENT_TOKEN)
@AutoConfigureMockMvc
@Import(ReefTestConfig.class)
class ConchIconApiTest {

    static final String AGENT_TOKEN = "icon-agent-token";
    private static final Path DATA = TestDataDirs.create("reef-icons");
    private static final String ALICE = "alice";
    private static final String BOB = "bob";
    private static final String USER_PASS = "UserPassword-1234";

    @DynamicPropertySource
    static void dataDirectory(DynamicPropertyRegistry registry) {
        registry.add("hermit.reef.data-dir", DATA::toString);
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PasswordEncoder passwordEncoder;

    private String adminToken;
    private String aliceToken;
    private String bobToken;

    @BeforeEach
    void reset() throws Exception {
        jdbc.update("DELETE FROM hermit_conch_owners");
        jdbc.update("DELETE FROM hermit_conch_readmes");
        jdbc.update("DELETE FROM hermit_conch_icons");
        jdbc.update("DELETE FROM hermit_conch_submissions");
        jdbc.update("DELETE FROM hermit_conch_versions");
        jdbc.update("DELETE FROM hermit_conch_availability");
        jdbc.update("DELETE FROM hermit_crab_instances");
        jdbc.update("DELETE FROM hermit_agent_tokens");
        jdbc.update("DELETE FROM hermit_audit_log");
        jdbc.update("DELETE FROM hermit_admin_login_failures");
        jdbc.update("DELETE FROM hermit_admin_users");
        jdbc.update(
                "INSERT INTO hermit_admin_users (username, password_hash, created_at, disabled, role) "
                        + "VALUES (?, ?, ?, FALSE, 'ADMIN')",
                TestSecrets.USERNAME,
                passwordEncoder.encode(TestSecrets.PASSWORD),
                Timestamp.from(ReefTestConfig.START));
        jdbc.update(
                "INSERT INTO hermit_admin_users (username, password_hash, created_at, disabled, role) "
                        + "VALUES (?, ?, ?, FALSE, 'USER')",
                ALICE,
                passwordEncoder.encode(USER_PASS),
                Timestamp.from(ReefTestConfig.START));
        jdbc.update(
                "INSERT INTO hermit_admin_users (username, password_hash, created_at, disabled, role) "
                        + "VALUES (?, ?, ?, FALSE, 'USER')",
                BOB,
                passwordEncoder.encode(USER_PASS),
                Timestamp.from(ReefTestConfig.START));
        cleanDir(DATA.resolve("conches"));
        cleanDir(DATA.resolve("submissions"));
        adminToken = login(TestSecrets.USERNAME, TestSecrets.PASSWORD);
        aliceToken = login(ALICE, USER_PASS);
        bobToken = login(BOB, USER_PASS);
    }

    @Test
    void uploadServeManifestEtagAgentPullAndDeleteLifecycle() throws Exception {
        byte[] yaml = sampleYaml("icon_oa", "1.0.0").getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(multipart("/api/admin/conches")
                        .file(new MockMultipartFile("file", "icon_oa.yaml", "text/yaml", yaml))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());

        byte[] pngA = renderPng(64, 64, new Color(0x0F, 0x76, 0x6E));
        byte[] pngB = renderPng(48, 48, new Color(0x1D, 0x4E, 0xD8));
        String shaA = ConchIcon.sha256Hex(pngA);
        String shaB = ConchIcon.sha256Hex(pngB);

        // 未发布前：ADMIN 可上传和查看，USER 拿 404，Agent 拿 404
        mockMvc.perform(multipart(HttpMethod.PUT, "/api/admin/conches/icon_oa/icon")
                        .file(new MockMultipartFile("file", "logo.png", "image/png", pngA))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.iconSha256").value(shaA))
                .andExpect(jsonPath("$.data.contentType").value("image/png"))
                .andExpect(jsonPath("$.data.width").value(64))
                .andExpect(jsonPath("$.data.height").value(64));

        mockMvc.perform(get("/api/admin/conches/icon_oa/icon")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/agent/conches/icon_oa/icon")
                        .header(AgentAccessFilter.INSTANCE_HEADER, UUID.randomUUID().toString())
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isNotFound());

        // 发布 1.0.0 后：清单包含 iconSha256，Agent 与 USER 均可读取，且 ETag/304 与安全头生效
        mockMvc.perform(post("/api/admin/conches/icon_oa/versions/1.0.0/publish")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());

        String instanceId = UUID.randomUUID().toString();
        MvcResult manifest1 = mockMvc.perform(get("/agent/conches/manifest")
                        .header(AgentAccessFilter.INSTANCE_HEADER, instanceId)
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].iconSha256").value(shaA))
                .andReturn();
        String etag1 = manifest1.getResponse().getHeader(HttpHeaders.ETAG);
        assertThat(etag1).isNotBlank();

        // 管理台带 ?v=<shaA> 走 immutable 缓存 + nosniff + sandbox CSP，If-None-Match 返回 304
        MvcResult iconGet = mockMvc.perform(get("/api/admin/conches/icon_oa/icon").param("v", shaA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, "image/png"))
                .andExpect(header().string(HttpHeaders.ETAG, "\"" + shaA + "\""))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'; sandbox"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, max-age=31536000, immutable"))
                .andReturn();
        assertThat(iconGet.getResponse().getContentAsByteArray()).isEqualTo(pngA);

        mockMvc.perform(get("/api/admin/conches/icon_oa/icon")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .header(HttpHeaders.IF_NONE_MATCH, "\"" + shaA + "\""))
                .andExpect(status().isNotModified());

        // Agent 拉取图标 + 304
        MvcResult agentIcon = mockMvc.perform(get("/agent/conches/icon_oa/icon")
                        .header(AgentAccessFilter.INSTANCE_HEADER, instanceId)
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ETAG, "\"" + shaA + "\""))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andReturn();
        assertThat(agentIcon.getResponse().getContentAsByteArray()).isEqualTo(pngA);

        mockMvc.perform(get("/agent/conches/icon_oa/icon")
                        .header(AgentAccessFilter.INSTANCE_HEADER, instanceId)
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN)
                        .header(HttpHeaders.IF_NONE_MATCH, "\"" + shaA + "\""))
                .andExpect(status().isNotModified());

        // 非维护者 USER 不可修改图标，canEditIcon 为 false
        mockMvc.perform(get("/api/admin/conches/icon_oa")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.iconSha256").value(shaA))
                .andExpect(jsonPath("$.data.canEditIcon").value(false));
        mockMvc.perform(multipart(HttpMethod.PUT, "/api/admin/conches/icon_oa/icon")
                        .file(new MockMultipartFile("file", "logo.png", "image/png", pngB))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isForbidden());

        // 更换图标：旧文件被清理、Manifest ETag 立即刷新（不返回旧 304）
        mockMvc.perform(multipart(HttpMethod.PUT, "/api/admin/conches/icon_oa/icon")
                        .file(new MockMultipartFile("file", "logo2.png", "image/png", pngB))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.iconSha256").value(shaB));
        assertThat(Files.exists(DATA.resolve("conches/icon_oa/icon-" + shaA + ".bin"))).isFalse();
        assertThat(Files.exists(DATA.resolve("conches/icon_oa/icon-" + shaB + ".bin"))).isTrue();

        MvcResult manifest2 = mockMvc.perform(get("/agent/conches/manifest")
                        .header(AgentAccessFilter.INSTANCE_HEADER, instanceId)
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN)
                        .header(HttpHeaders.IF_NONE_MATCH, etag1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].iconSha256").value(shaB))
                .andReturn();
        String etag2 = manifest2.getResponse().getHeader(HttpHeaders.ETAG);
        assertThat(etag2).isNotEqualTo(etag1);

        // 停用规则包后 Agent 图标返回 404
        mockMvc.perform(post("/api/admin/conches/icon_oa/disable")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"维护\"}")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/agent/conches/icon_oa/icon")
                        .header(AgentAccessFilter.INSTANCE_HEADER, instanceId)
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/admin/conches/icon_oa/enable")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"恢复\"}")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());

        // 拒绝 SVG 和超大尺寸
        mockMvc.perform(multipart(HttpMethod.PUT, "/api/admin/conches/icon_oa/icon")
                        .file(new MockMultipartFile("file", "xss.svg", "image/svg+xml",
                                "<svg xmlns='http://www.w3.org/2000/svg'><script>alert(1)</script></svg>"
                                        .getBytes(StandardCharsets.UTF_8)))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_INPUT"));

        // 删除图标：文件被清，Manifest 不再含 iconSha256 且 ETag 再次变化
        mockMvc.perform(delete("/api/admin/conches/icon_oa/icon")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted").value(true));
        assertThat(Files.exists(DATA.resolve("conches/icon_oa/icon-" + shaB + ".bin"))).isFalse();

        MvcResult manifest3 = mockMvc.perform(get("/agent/conches/manifest")
                        .header(AgentAccessFilter.INSTANCE_HEADER, instanceId)
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN)
                        .header(HttpHeaders.IF_NONE_MATCH, etag2))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].iconSha256").doesNotExist())
                .andReturn();
        assertThat(manifest3.getResponse().getHeader(HttpHeaders.ETAG)).isNotEqualTo(etag2);
    }

    @Test
    void submissionWithIconSupportsPreviewPromotesOnApproveAndPreservesExistingIconWhenOmitted() throws Exception {
        byte[] v1Yaml = sampleYaml("sub_oa", "1.0.0").getBytes(StandardCharsets.UTF_8);
        byte[] png1 = renderPng(48, 48, new Color(0x7C, 0x3A, 0xED));
        String sha1 = ConchIcon.sha256Hex(png1);

        // Alice 提交 1.0.0 并附带图标
        MvcResult created = mockMvc.perform(multipart("/api/admin/submissions")
                        .file(new MockMultipartFile("file", "sub_oa.yaml", "text/yaml", v1Yaml))
                        .file(new MockMultipartFile("icon", "sub_oa.png", "image/png", png1))
                        .param("note", "首版带图标")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.iconSha256").value(sha1))
                .andExpect(jsonPath("$.data.currentIconSha256").isEmpty())
                .andReturn();
        long subId1 = objectMapper.readTree(created.getResponse().getContentAsString()).path("data").path("id").asLong();

        // 提交人 Alice 和管理员均可预览待审图标，无关用户 Bob 拿 403
        MvcResult adminPreview = mockMvc.perform(get("/api/admin/submissions/" + subId1 + "/icon")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, "image/png"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andReturn();
        assertThat(adminPreview.getResponse().getContentAsByteArray()).isEqualTo(png1);

        mockMvc.perform(get("/api/admin/submissions/" + subId1 + "/icon")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/admin/submissions/" + subId1 + "/icon")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isForbidden());

        // 审批通过后图标自动提升为正式规则包图标，且 Alice 成为维护者拥有 canEditIcon = true
        mockMvc.perform(post("/api/admin/submissions/" + subId1 + "/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"comment\":\"通过\"}")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.iconSha256").value(sha1))
                .andExpect(jsonPath("$.data.currentIconSha256").value(sha1));

        mockMvc.perform(get("/api/admin/conches/sub_oa")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.iconSha256").value(sha1))
                .andExpect(jsonPath("$.data.canEditIcon").value(true));

        // 随后提交 1.0.1 但不传图标：批准后保留已有线上图标 sha1，不被清掉
        byte[] v2Yaml = sampleYaml("sub_oa", "1.0.1").getBytes(StandardCharsets.UTF_8);
        MvcResult sub2 = mockMvc.perform(multipart("/api/admin/submissions")
                        .file(new MockMultipartFile("file", "sub_oa.yaml", "text/yaml", v2Yaml))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.iconSha256").isEmpty())
                .andExpect(jsonPath("$.data.currentIconSha256").value(sha1))
                .andReturn();
        long subId2 = objectMapper.readTree(sub2.getResponse().getContentAsString()).path("data").path("id").asLong();
        mockMvc.perform(post("/api/admin/submissions/" + subId2 + "/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentIconSha256").value(sha1));

        // 经 /agent/submissions 携带 Base64 图标提交 1.0.2（Crab 控制台提交审批路径）
        MvcResult tokenRes = mockMvc.perform(post("/api/admin/tokens")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"alice-crab\"}")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andReturn();
        String personalToken = objectMapper.readTree(tokenRes.getResponse().getContentAsString())
                .path("data").path("secret").asText();

        byte[] png2 = renderPng(64, 64, new Color(0xBE, 0x18, 0x5D));
        String sha2 = ConchIcon.sha256Hex(png2);
        String agentPayload = objectMapper.writeValueAsString(new AgentSubmissionController.SubmitRequest(
                sampleYaml("sub_oa", "1.0.2"),
                "Crab 提交带新图标",
                Base64.getEncoder().encodeToString(png2)));
        MvcResult agentSub = mockMvc.perform(post("/agent/submissions")
                        .header(AgentAccessFilter.INSTANCE_HEADER, UUID.randomUUID().toString())
                        .header(AgentAccessFilter.TOKEN_HEADER, personalToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(agentPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.iconSha256").value(sha2))
                .andExpect(jsonPath("$.data.currentIconSha256").value(sha1))
                .andReturn();
        long subId3 = objectMapper.readTree(agentSub.getResponse().getContentAsString()).path("data").path("id").asLong();
        mockMvc.perform(post("/api/admin/submissions/" + subId3 + "/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentIconSha256").value(sha2));
        mockMvc.perform(get("/api/admin/conches/sub_oa")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.iconSha256").value(sha2));

        // 维护者 Alice 可直接删除图标
        mockMvc.perform(delete("/api/admin/conches/sub_oa/icon")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted").value(true));
    }

    @Test
    void discardingSoleUnpublishedVersionCleansUpOrphanIcon() throws Exception {
        byte[] yaml = sampleYaml("orphan_oa", "1.0.0").getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(multipart("/api/admin/conches")
                        .file(new MockMultipartFile("file", "orphan_oa.yaml", "text/yaml", yaml))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());
        byte[] png = renderPng(32, 32, new Color(0x03, 0x69, 0xA1));
        String sha = ConchIcon.sha256Hex(png);
        mockMvc.perform(multipart(HttpMethod.PUT, "/api/admin/conches/orphan_oa/icon")
                        .file(new MockMultipartFile("file", "logo.png", "image/png", png))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());
        assertThat(Files.exists(DATA.resolve("conches/orphan_oa/icon-" + sha + ".bin"))).isTrue();

        mockMvc.perform(delete("/api/admin/conches/orphan_oa/versions/1.0.0")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());
        assertThat(Files.exists(DATA.resolve("conches/orphan_oa/icon-" + sha + ".bin"))).isFalse();
        Integer remaining = jdbc.queryForObject(
                "SELECT COUNT(*) FROM hermit_conch_icons WHERE conch = 'orphan_oa'", Integer.class);
        assertThat(remaining).isZero();
    }

    private String login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("username", username, "password", password))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        return root.path("data").path("token").asText();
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
                title: 图标测试系统
                description: 规则包图标测试。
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

    private static void cleanDir(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
                if (!path.equals(dir)) {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                    }
                }
            });
        }
    }
}
