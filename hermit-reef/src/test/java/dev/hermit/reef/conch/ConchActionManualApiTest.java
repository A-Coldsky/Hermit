package dev.hermit.reef.conch;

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
import org.hamcrest.Matchers;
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

@SpringBootTest(properties = "hermit.reef.agent-token=reef-manual-test-token")
@AutoConfigureMockMvc
@Import(ReefTestConfig.class)
class ConchActionManualApiTest {

    private static final Path DATA = TestDataDirs.create("conch-manual-api");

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
    void exposesManualInDetailForHttpAndMcpAndReturnsNullWhenOmitted() throws Exception {
        String httpYaml = """
                conch: manual_reef_http
                version: 1.0.0
                driver: http
                min_crab_version: 1.19.0
                base_url: https://oa.example.com
                title: 报销系统
                description: 报销查询与提交。
                credentials: {}
                actions:
                  with_manual:
                    title: 查询报销单
                    description: 按页查询当前账号报销记录。
                    manual: |
                      帮你查询当前账号历史报销审批进度。

                      - **操作影响**：只读，不会修改数据。
                    method: GET
                    idempotent: true
                    mcp: {expose: true, read_only: true}
                    steps:
                      - set: {ok: "1"}
                    output:
                      ok: {type: string, description: 状态}
                    examples:
                      - input: {}
                        output: {ok: "1"}
                    notes: 只读。
                    related: []
                  without_manual:
                    title: 辅助查询
                    description: 未写人工说明的能力。
                    method: GET
                    idempotent: true
                    mcp: {expose: true, read_only: true}
                    steps:
                      - set: {ok: "1"}
                    output:
                      ok: {type: string, description: 状态}
                    examples:
                      - input: {}
                        output: {ok: "1"}
                    notes: 只读。
                    related: []
                """;

        mockMvc.perform(multipart("/api/admin/conches")
                        .file(new MockMultipartFile(
                                "file", "conch.yaml", "application/x-yaml", httpYaml.getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.warnings[*].code", Matchers.hasItem("MISSING_MANUAL")))
                .andExpect(jsonPath("$.data.warnings[*].path", Matchers.hasItem("actions.without_manual.manual")));

        mockMvc.perform(get("/api/admin/conches/manual_reef_http")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.actions.with_manual.manual", Matchers.containsString("帮你查询当前账号历史报销审批进度")))
                .andExpect(jsonPath("$.data.actions.without_manual.manual").value(Matchers.nullValue()));

        String mcpYaml = """
                conch: manual_reef_mcp
                version: 1.0.0
                driver: mcp
                min_crab_version: 1.19.0
                title: 知识库 MCP
                description: 检索公司知识库文档。
                credentials: {}
                upstream:
                  url: https://kb.example.com/mcp
                  transport: streamable_http
                  auth: {type: headers}
                actions:
                  search_kb:
                    tool: search
                    title: 搜索知识库
                    description: 按关键词搜索内部文档。
                    manual: |
                      帮你按关键词搜索公司内部知识库文档，结果只读不改内容。
                    mcp: {expose: true, read_only: true, destructive: false}
                    input_schema:
                      type: object
                      properties:
                        q: {type: string}
                    notes: 只读。
                    related: []
                """;

        mockMvc.perform(multipart("/api/admin/conches")
                        .file(new MockMultipartFile(
                                "file", "conch.yaml", "application/x-yaml", mcpYaml.getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.warnings[*].code", Matchers.not(Matchers.hasItem("MISSING_MANUAL"))));

        mockMvc.perform(get("/api/admin/conches/manual_reef_mcp")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.actions.search_kb.manual", Matchers.containsString("帮你按关键词搜索公司内部知识库文档")));
    }
}
