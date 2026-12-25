package dev.hermit.reef.conch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.hermit.reef.testsupport.ReefTestConfig;
import dev.hermit.reef.testsupport.TestDataDirs;
import dev.hermit.reef.testsupport.TestSecrets;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = "hermit.reef.agent-token=reef-hc-test-token")
@AutoConfigureMockMvc
@Import(ReefTestConfig.class)
class ConchHealthCheckApiTest {

    private static final Path DATA = TestDataDirs.create("conch-health-check-api");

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

    @BeforeEach
    void reset() throws Exception {
        jdbc.update("DELETE FROM hermit_conch_versions");
        jdbc.update("DELETE FROM hermit_conch_owners");
        jdbc.update("DELETE FROM hermit_conch_readmes");
        jdbc.update("DELETE FROM hermit_conch_availability");
        jdbc.update("DELETE FROM hermit_audit_log");
        jdbc.update("DELETE FROM hermit_admin_login_failures");
        jdbc.update("DELETE FROM hermit_admin_users");
        jdbc.update(
                "INSERT INTO hermit_admin_users (username, password_hash, created_at, disabled) VALUES (?, ?, ?, FALSE)",
                TestSecrets.USERNAME,
                passwordEncoder.encode(TestSecrets.PASSWORD),
                Timestamp.from(ReefTestConfig.START));
        MvcResult login = mockMvc.perform(post("/api/admin/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", TestSecrets.USERNAME,
                                "password", TestSecrets.PASSWORD))))
                .andExpect(status().isOk())
                .andReturn();
        adminToken = objectMapper.readTree(login.getResponse().getContentAsString())
                .path("data").path("token").asText();
    }

    @Test
    void exposesHealthActionsInDetailAndTracksHealthCheckChangesInDiff() throws Exception {
        String v1 = yaml("1.0.0", """
                health_check:
                  - action: list_items
                    input:
                      page: 1
                """);
        String v2 = yaml("1.1.0", """
                health_check:
                  - action: list_items
                    input:
                      page: 2
                  - action: ping_status
                """);

        mockMvc.perform(multipart("/api/admin/conches")
                        .file(new MockMultipartFile("file", "hc.yaml", "application/yaml",
                                v1.getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/admin/conches/hc_demo/versions/1.0.0/publish")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());

        String detail = mockMvc.perform(get("/api/admin/conches/hc_demo")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.healthActions.length()").value(1))
                .andExpect(jsonPath("$.data.healthActions[0].action").value("list_items"))
                .andExpect(jsonPath("$.data.healthActions[0].input.page").value(1))
                .andReturn().getResponse().getContentAsString();
        assertThat(detail).doesNotContain("healthCheck");

        mockMvc.perform(multipart("/api/admin/conches")
                        .file(new MockMultipartFile("file", "hc.yaml", "application/yaml",
                                v2.getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.diff.addedHealthChecks[0]").value("ping_status"))
                .andExpect(jsonPath("$.data.diff.changedHealthChecks[0]").value("list_items"));

        mockMvc.perform(get("/api/admin/conches/hc_demo/diff")
                        .param("from", "1.0.0")
                        .param("to", "1.1.0")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.addedHealthChecks[0]").value("ping_status"))
                .andExpect(jsonPath("$.data.changedHealthChecks[0]").value("list_items"));
    }

    @Test
    void rejectsNonReadOnlyHealthCheckAt120OnUpload() throws Exception {
        String invalid = yaml("1.0.0", """
                health_check:
                  - action: write_item
                """);
        mockMvc.perform(multipart("/api/admin/conches")
                        .file(new MockMultipartFile("file", "hc.yaml", "application/yaml",
                                invalid.getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.data.errors[0].code").value("HEALTH_CHECK"));
    }

    private static String yaml(String version, String healthBlock) {
        return """
                conch: hc_demo
                version: %s
                driver: http
                min_crab_version: 1.20.0
                base_url: https://oa.example.com
                title: 健康检查示例
                description: 验证 Reef 展示与对比 1.20.0 health_check。
                credentials: {}
                actions:
                  list_items:
                    title: 查询列表
                    description: 分页查询只读业务条目列表。
                    manual: 查询列表，只读。
                    method: GET
                    input:
                      page: { type: integer, required: false, default: 1, minimum: 1, description: 页码 }
                    steps:
                      - set: { ok: "1" }
                    output:
                      ok: { type: string, description: 状态 }
                    examples:
                      - input: { page: 1 }
                        output: { ok: "1" }
                    notes: 只读。
                    related: []
                    mcp: { read_only: true }
                  ping_status:
                    title: 检查状态
                    description: 检查业务系统基础只读状态接口。
                    manual: 检查状态，只读。
                    method: GET
                    steps:
                      - set: { ok: "1" }
                    output:
                      ok: { type: string, description: 状态 }
                    examples:
                      - input: {}
                        output: { ok: "1" }
                    notes: 只读。
                    related: []
                    mcp: { read_only: true }
                  write_item:
                    title: 写入条目
                    description: 修改业务系统中的条目状态。
                    manual: 写入操作。
                    method: POST
                    steps:
                      - set: { ok: "1" }
                    output:
                      ok: { type: string, description: 状态 }
                    examples:
                      - input: {}
                        output: { ok: "1" }
                    notes: 写入。
                    related: []
                %s
                """.formatted(version, healthBlock);
    }
}
