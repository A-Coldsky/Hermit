package dev.hermit.reef.conch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.hermit.common.pkg.ConchReadme;
import dev.hermit.reef.security.AgentAccessFilter;
import dev.hermit.reef.testsupport.ReefTestConfig;
import dev.hermit.reef.testsupport.TestDataDirs;
import dev.hermit.reef.testsupport.TestSecrets;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = "hermit.reef.agent-token=" + ConchOwnerAndReadmeApiTest.AGENT_TOKEN)
@AutoConfigureMockMvc
@Import(ReefTestConfig.class)
class ConchOwnerAndReadmeApiTest {

    static final String AGENT_TOKEN = "owner-readme-agent-token";
    private static final Path DATA = TestDataDirs.create("reef-owner-readme");
    private static final String ALICE = "alice";
    private static final String BOB = "bob";
    private static final String DISABLED_USER = "charlie";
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
        jdbc.update(
                "INSERT INTO hermit_admin_users (username, password_hash, created_at, disabled, role) "
                        + "VALUES (?, ?, ?, TRUE, 'USER')",
                DISABLED_USER,
                passwordEncoder.encode(USER_PASS),
                Timestamp.from(ReefTestConfig.START));

        cleanDir(DATA.resolve("conches"));
        cleanDir(DATA.resolve("submissions"));
        adminToken = login(TestSecrets.USERNAME, TestSecrets.PASSWORD);
        aliceToken = login(ALICE, USER_PASS);
        bobToken = login(BOB, USER_PASS);
    }

    @Test
    void agentPersonalTokenSubmissionClaimsOwnerAndBlocksUnauthorizedOverwrites() throws Exception {
        String aliceAgentToken = issuePersonalAgentToken(aliceToken, "alice-crab");
        String bobAgentToken = issuePersonalAgentToken(bobToken, "bob-crab");
        String yamlV1 = sampleYaml("oa_owned", "1.0.0", false);
        String readmeV1 = "# 审批系统使用说明\n\n- 账号使用工号登录\n- [帮助中心](https://oa.example.com/help)";
        String expectedSha = ConchReadme.parseOptional(readmeV1).orElseThrow().sha256();

        // 1. alice 通过个人 Crab 令牌提交新包并附带 Markdown 说明
        MvcResult submitRes = mockMvc.perform(post("/agent/submissions")
                        .header(AgentAccessFilter.INSTANCE_HEADER, UUID.randomUUID().toString())
                        .header(AgentAccessFilter.TOKEN_HEADER, aliceAgentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "yaml", yamlV1,
                                "note", "首次提交",
                                "readme", readmeV1))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.submittedBy").value(ALICE))
                .andExpect(jsonPath("$.data.readmeSha256").value(expectedSha))
                .andExpect(jsonPath("$.data.ownerConflict").value(false))
                .andReturn();
        long submissionId = objectMapper.readTree(submitRes.getResponse().getContentAsByteArray())
                .path("data").path("id").asLong();

        // 2. 审批人(ADMIN)与提交人(alice)可预览提交单说明，bob 无权查看(403)
        mockMvc.perform(get("/api/admin/submissions/" + submissionId + "/readme")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sha256").value(expectedSha))
                .andExpect(jsonPath("$.data.markdown").value(readmeV1));
        mockMvc.perform(get("/api/admin/submissions/" + submissionId + "/readme")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/admin/submissions/" + submissionId + "/readme")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isForbidden());

        // 3. 管理员审批发布：自动认领 alice 为规则包作者，并原子晋升 Markdown 说明
        mockMvc.perform(post("/api/admin/submissions/" + submissionId + "/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVED"));

        // 详情、列表与 Agent manifest 均暴露权威作者 alice 与 readmeSha256
        mockMvc.perform(get("/api/admin/conches/oa_owned")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.owner").value(ALICE))
                .andExpect(jsonPath("$.data.ownerClaimed").value(true))
                .andExpect(jsonPath("$.data.readmeSha256").value(expectedSha))
                .andExpect(jsonPath("$.data.canEditReadme").value(true))
                .andExpect(jsonPath("$.data.canEditIcon").value(true));

        mockMvc.perform(get("/api/admin/conches/oa_owned")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.owner").value(ALICE))
                .andExpect(jsonPath("$.data.canEditReadme").value(false))
                .andExpect(jsonPath("$.data.canEditIcon").value(false));

        mockMvc.perform(get("/api/admin/conches")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].conch").value("oa_owned"))
                .andExpect(jsonPath("$.data[0].owner").value(ALICE))
                .andExpect(jsonPath("$.data[0].ownerClaimed").value(true))
                .andExpect(jsonPath("$.data[0].readmeSha256").value(expectedSha));

        mockMvc.perform(get("/agent/conches/manifest")
                        .header(AgentAccessFilter.INSTANCE_HEADER, UUID.randomUUID().toString())
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].conch").value("oa_owned"))
                .andExpect(jsonPath("$.data[0].owner").value(ALICE))
                .andExpect(jsonPath("$.data[0].readmeSha256").value(expectedSha));

        // 4. 防恶意覆盖：bob 通过 Web 或 Crab 令牌提交均被 403 拦截
        String yamlV2 = sampleYaml("oa_owned", "1.1.0", false);
        mockMvc.perform(multipart("/api/admin/submissions")
                        .file(new MockMultipartFile("file", "oa_owned.yaml", "text/yaml",
                                yamlV2.getBytes(StandardCharsets.UTF_8)))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/agent/submissions")
                        .header(AgentAccessFilter.INSTANCE_HEADER, UUID.randomUUID().toString())
                        .header(AgentAccessFilter.TOKEN_HEADER, bobAgentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("yaml", yamlV2, "note", "越权"))))
                .andExpect(status().isForbidden());

        // 管理员直接上传覆盖他人包也必须先转让负责人，否则 403
        mockMvc.perform(multipart("/api/admin/conches")
                        .file(new MockMultipartFile("file", "oa_owned.yaml", "text/yaml",
                                yamlV2.getBytes(StandardCharsets.UTF_8)))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isForbidden());

        // 5. 原作者 alice 提交 1.1.0 不带 readme -> 审批后保留线上原说明
        MvcResult aliceV2 = mockMvc.perform(multipart("/api/admin/submissions")
                        .file(new MockMultipartFile("file", "oa_owned.yaml", "text/yaml",
                                yamlV2.getBytes(StandardCharsets.UTF_8)))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.readmeSha256").doesNotExist())
                .andExpect(jsonPath("$.data.currentReadmeSha256").value(expectedSha))
                .andReturn();
        long aliceV2Id = objectMapper.readTree(aliceV2.getResponse().getContentAsByteArray())
                .path("data").path("id").asLong();

        mockMvc.perform(post("/api/admin/submissions/" + aliceV2Id + "/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/admin/conches/oa_owned/readme")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sha256").value(expectedSha))
                .andExpect(jsonPath("$.data.markdown").value(readmeV1));
    }

    @Test
    void historicalUnclaimedPackageIsClaimedByFirstUpdaterAndDetectsConcurrentSubmissionConflict() throws Exception {
        // 先由 admin 上传并发布 1.0.0，再删除 hermit_conch_owners 行模拟 V14 升级前的历史存量包
        String yamlV1 = sampleYaml("legacy_hr", "1.0.0", false);
        mockMvc.perform(multipart("/api/admin/conches")
                        .file(new MockMultipartFile("file", "legacy_hr.yaml", "text/yaml",
                                yamlV1.getBytes(StandardCharsets.UTF_8)))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/admin/conches/legacy_hr/versions/1.0.0/publish")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());
        jdbc.update("DELETE FROM hermit_conch_owners WHERE conch = 'legacy_hr'");

        // 历史包当前 owner 为空、ownerClaimed = false
        mockMvc.perform(get("/api/admin/conches/legacy_hr")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.owner").doesNotExist())
                .andExpect(jsonPath("$.data.ownerClaimed").value(false));

        // 未认领时，alice 和 bob 都可以各自提交待审更新
        String yamlV11 = sampleYaml("legacy_hr", "1.1.0", false);
        String yamlV12 = sampleYaml("legacy_hr", "1.2.0", false);
        long aliceSubId = objectMapper.readTree(mockMvc.perform(multipart("/api/admin/submissions")
                        .file(new MockMultipartFile("file", "legacy_hr.yaml", "text/yaml",
                                yamlV11.getBytes(StandardCharsets.UTF_8)))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).path("data").path("id").asLong();

        long bobSubId = objectMapper.readTree(mockMvc.perform(multipart("/api/admin/submissions")
                        .file(new MockMultipartFile("file", "legacy_hr.yaml", "text/yaml",
                                yamlV12.getBytes(StandardCharsets.UTF_8)))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).path("data").path("id").asLong();

        // 审批 alice 的更新 -> alice 成为首位更新并认领该历史包的作者
        mockMvc.perform(post("/api/admin/submissions/" + aliceSubId + "/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/admin/conches/legacy_hr")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.owner").value(ALICE))
                .andExpect(jsonPath("$.data.ownerClaimed").value(true));

        // 此时查看 bob 的待审单：明确标记 ownerConflict=true 与 currentOwner=alice，审批被 409 拒绝
        mockMvc.perform(get("/api/admin/submissions/" + bobSubId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentOwner").value(ALICE))
                .andExpect(jsonPath("$.data.ownerConflict").value(true));

        mockMvc.perform(post("/api/admin/submissions/" + bobSubId + "/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isConflict());
    }

    @Test
    void adminTransferOwnerTransfersEditAndUpdatePermissionsAndUpdatesManifest() throws Exception {
        String yamlV1 = sampleYaml("xfer_oa", "1.0.0", false);
        long subId = objectMapper.readTree(mockMvc.perform(multipart("/api/admin/submissions")
                        .file(new MockMultipartFile("file", "xfer_oa.yaml", "text/yaml",
                                yamlV1.getBytes(StandardCharsets.UTF_8)))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).path("data").path("id").asLong();
        mockMvc.perform(post("/api/admin/submissions/" + subId + "/approve")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());

        String etagBefore = mockMvc.perform(get("/agent/conches/manifest")
                        .header(AgentAccessFilter.INSTANCE_HEADER, UUID.randomUUID().toString())
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].owner").value(ALICE))
                .andReturn().getResponse().getHeader(HttpHeaders.ETAG);

        // 普通用户无权转让
        mockMvc.perform(put("/api/admin/conches/xfer_oa/owner")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("owner", BOB))))
                .andExpect(status().isForbidden());

        // 不存在或已禁用用户返回 400
        mockMvc.perform(put("/api/admin/conches/xfer_oa/owner")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("owner", "nobody"))))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/admin/conches/xfer_oa/owner")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("owner", DISABLED_USER))))
                .andExpect(status().isBadRequest());

        // 管理员显式转让给 bob
        mockMvc.perform(put("/api/admin/conches/xfer_oa/owner")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("owner", BOB))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.owner").value(BOB))
                .andExpect(jsonPath("$.data.previousOwner").value(ALICE));

        // 审计日志已记录
        Integer transferAudits = jdbc.queryForObject(
                "SELECT COUNT(*) FROM hermit_audit_log WHERE action = 'CONCH_OWNER_TRANSFERRED' AND conch = 'xfer_oa'",
                Integer.class);
        assertThat(transferAudits).isEqualTo(1);

        // manifest 中 owner 变更且 ETag 刷新
        String etagAfter = mockMvc.perform(get("/agent/conches/manifest")
                        .header(AgentAccessFilter.INSTANCE_HEADER, UUID.randomUUID().toString())
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].owner").value(BOB))
                .andReturn().getResponse().getHeader(HttpHeaders.ETAG);
        assertThat(etagAfter).isNotEqualTo(etagBefore);

        // 权限立即切换：原负责人 alice 失去编辑说明与提交更新权限，bob 获得完整权限
        mockMvc.perform(put("/api/admin/conches/xfer_oa/readme")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("markdown", "# 无权"))))
                .andExpect(status().isForbidden());

        mockMvc.perform(put("/api/admin/conches/xfer_oa/readme")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("markdown", "# 新负责人说明"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.updatedBy").value(BOB));

        String yamlV2 = sampleYaml("xfer_oa", "1.1.0", false);
        mockMvc.perform(multipart("/api/admin/submissions")
                        .file(new MockMultipartFile("file", "xfer_oa.yaml", "text/yaml",
                                yamlV2.getBytes(StandardCharsets.UTF_8)))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(multipart("/api/admin/submissions")
                        .file(new MockMultipartFile("file", "xfer_oa.yaml", "text/yaml",
                                yamlV2.getBytes(StandardCharsets.UTF_8)))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobToken))
                .andExpect(status().isOk());
    }

    @Test
    void readmeOnlineEditAgentPullEtagClearAndDiscardOrphanCleanup() throws Exception {
        // 1. 管理员上传未发布版本 1.0.0
        String yamlV1 = sampleYaml("doc_oa", "1.0.0", false);
        mockMvc.perform(multipart("/api/admin/conches")
                        .file(new MockMultipartFile("file", "doc_oa.yaml", "text/yaml",
                                yamlV1.getBytes(StandardCharsets.UTF_8)))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());

        // 未发布前：ADMIN 可保存并查看，USER 和 Agent 均为 404
        String mdA = "## 使用前准备\r\n\r\n1. 先开启内网 VPN\r\n2. 准备好工号";
        ConchReadme.Validated parsedA = ConchReadme.parseOptional(mdA).orElseThrow();
        String normalizedA = parsedA.markdown();
        String shaA = parsedA.sha256();
        mockMvc.perform(put("/api/admin/conches/doc_oa/readme")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("markdown", mdA))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sha256").value(shaA))
                .andExpect(jsonPath("$.data.markdown").value(normalizedA));

        mockMvc.perform(get("/api/admin/conches/doc_oa/readme")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceToken))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/agent/conches/doc_oa/readme")
                        .header(AgentAccessFilter.INSTANCE_HEADER, UUID.randomUUID().toString())
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isNotFound());

        // 发布 1.0.0 后：Agent 拉取支持 ETag/304 与 nosniff；USER 只读可读、不可修改
        mockMvc.perform(post("/api/admin/conches/doc_oa/versions/1.0.0/publish")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());

        MvcResult agentRes = mockMvc.perform(get("/agent/conches/doc_oa/readme")
                        .header(AgentAccessFilter.INSTANCE_HEADER, UUID.randomUUID().toString())
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, ConchReadme.CONTENT_TYPE))
                .andExpect(header().string(HttpHeaders.ETAG, "\"" + shaA + "\""))
                .andReturn();
        assertThat(new String(agentRes.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8))
                .isEqualTo(normalizedA);

        mockMvc.perform(get("/agent/conches/doc_oa/readme")
                        .header(AgentAccessFilter.INSTANCE_HEADER, UUID.randomUUID().toString())
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN)
                        .header(HttpHeaders.IF_NONE_MATCH, "\"" + shaA + "\""))
                .andExpect(status().isNotModified());

        // 停用期间 Agent 拉取返回 404
        mockMvc.perform(post("/api/admin/conches/doc_oa/disable")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"维护\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/agent/conches/doc_oa/readme")
                        .header(AgentAccessFilter.INSTANCE_HEADER, UUID.randomUUID().toString())
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/admin/conches/doc_oa/enable")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"恢复\"}"))
                .andExpect(status().isOk());

        // 在线清空说明：落盘文件被清理、审计记录 CONCH_README_DELETED、Agent 返回 404
        mockMvc.perform(put("/api/admin/conches/doc_oa/readme")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("markdown", "   "))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sha256").doesNotExist())
                .andExpect(jsonPath("$.data.markdown").value(""));
        assertThat(Files.exists(DATA.resolve("conches/doc_oa/readme-" + shaA + ".md"))).isFalse();
        mockMvc.perform(get("/agent/conches/doc_oa/readme")
                        .header(AgentAccessFilter.INSTANCE_HEADER, UUID.randomUUID().toString())
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isNotFound());

        // 2. 丢弃唯一未发布版本时同步清理孤立的 owner 和 readme 记录与文件
        String orphanYaml = sampleYaml("orphan_doc", "1.0.0", false);
        mockMvc.perform(multipart("/api/admin/conches")
                        .file(new MockMultipartFile("file", "orphan_doc.yaml", "text/yaml",
                                orphanYaml.getBytes(StandardCharsets.UTF_8)))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/admin/conches/orphan_doc/readme")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("markdown", "# 临时说明"))))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM hermit_conch_owners WHERE conch = 'orphan_doc'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM hermit_conch_readmes WHERE conch = 'orphan_doc'", Integer.class)).isEqualTo(1);

        mockMvc.perform(delete("/api/admin/conches/orphan_doc/versions/1.0.0")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM hermit_conch_owners WHERE conch = 'orphan_doc'", Integer.class)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM hermit_conch_readmes WHERE conch = 'orphan_doc'", Integer.class)).isZero();
    }

    private String login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", username,
                                "password", password))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsByteArray())
                .path("data").path("token").asText();
    }

    private String issuePersonalAgentToken(String userJwt, String name) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/tokens")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", name))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        return root.path("data").path("secret").asText();
    }

    private static String sampleYaml(String conch, String version, boolean includeYamlOwner) {
        String ownerLine = includeYamlOwner ? "owner: legacy_yaml_author\n" : "";
        return """
                conch: %s
                version: %s
                driver: http
                min_crab_version: 1.0.0
                base_url: "https://oa.example.internal"
                title: %s
                description: 示例系统规则。
                %scredentials: {}
                actions:
                  ping:
                    title: 探测
                    description: 健康探活
                    mcp:
                      read_only: true
                    output:
                      ok: { type: string, description: 结果, value: "{{ok}}" }
                    examples:
                      - input: {}
                        output: { ok: "true" }
                    notes: 只读探测
                    steps:
                      - request:
                          method: GET
                          path: /health
                      - assert:
                          status: 200
                      - extract:
                          ok: { jsonpath: "$.ok" }
                """.formatted(conch, version, conch, ownerLine);
    }

    private static void cleanDir(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
                if (!path.equals(dir)) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }
}
