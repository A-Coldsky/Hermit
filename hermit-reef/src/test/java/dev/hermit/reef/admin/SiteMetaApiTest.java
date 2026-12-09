package dev.hermit.reef.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.hermit.reef.config.ReefProperties;
import dev.hermit.reef.security.AgentAccessFilter;
import dev.hermit.reef.testsupport.ReefTestConfig;
import dev.hermit.reef.testsupport.TestDataDirs;
import dev.hermit.reef.testsupport.TestSecrets;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest
@AutoConfigureMockMvc
@Import(ReefTestConfig.class)
class SiteMetaApiTest {

    private static final String INSTANCE = "123e4567-e89b-12d3-a456-426614174000";
    private static final String AGENT_TOKEN = "site-meta-test-agent-token";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hermit.reef.data-dir", () -> TestDataDirs.create("site-meta").toString());
        registry.add("hermit.reef.agent-token", () -> AGENT_TOKEN);
        registry.add("hermit.reef.author", () -> "  Hermit Creator  ");
        registry.add("hermit.reef.latest-crab-version", () -> "1.14.0");
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PasswordEncoder passwordEncoder;

    @Autowired
    ObjectMapper objectMapper;

    private String adminToken;
    private String userToken;

    @BeforeEach
    void resetUsersAndSettings() throws Exception {
        jdbc.update("DELETE FROM hermit_site_settings");
        jdbc.update("DELETE FROM hermit_audit_log");
        jdbc.update("DELETE FROM hermit_admin_login_failures");
        jdbc.update("DELETE FROM hermit_admin_users");
        jdbc.update(
                "INSERT INTO hermit_admin_users (username, password_hash, role, created_at, disabled) "
                        + "VALUES (?, ?, 'ADMIN', ?, FALSE)",
                TestSecrets.USERNAME,
                passwordEncoder.encode(TestSecrets.PASSWORD),
                Timestamp.from(ReefTestConfig.START));
        jdbc.update(
                "INSERT INTO hermit_admin_users (username, password_hash, role, created_at, disabled) "
                        + "VALUES ('member', ?, 'USER', ?, FALSE)",
                passwordEncoder.encode(TestSecrets.PASSWORD),
                Timestamp.from(ReefTestConfig.START));
        adminToken = login(TestSecrets.USERNAME);
        userToken = login("member");
    }

    /** 只改一项时不把另一项写进库：没改的那一项继续跟随启动配置（以前两项一起写，改个署名就把版本号固定住了）。 */
    @Test
    void savingOneSettingLeavesTheOtherFollowingStartupConfig() throws Exception {
        mockMvc.perform(put("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SiteSettingsRequest("New Author", "1.14.0"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.author").value("New Author"))
                .andExpect(jsonPath("$.data.latestCrabVersion").value("1.14.0"));
        assertThat(jdbc.queryForList("SELECT setting_key FROM hermit_site_settings", String.class))
                .containsExactly("author");

        mockMvc.perform(put("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SiteSettingsRequest("New Author", ""))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.latestCrabVersion").value(nullValue()));
        assertThat(jdbc.queryForList("SELECT setting_key FROM hermit_site_settings", String.class))
                .containsExactlyInAnyOrder("author", "latest_crab_version");
    }

    @Test
    void settingsFallbackToPropertiesAndAdminUpdatesApplyToMetaDownloadAndAgentVersion() throws Exception {
        // 匿名 GET /meta 仅返回作者署名，不暴露客户端版本等内部信息
        mockMvc.perform(get("/api/admin/meta"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.author").value("Hermit Creator"))
                .andExpect(jsonPath("$.data.latestCrabVersion").doesNotExist())
                .andExpect(jsonPath("$.error").value(nullValue()))
                .andExpect(jsonPath("$.traceId").isString());

        // 未登录和普通用户不能读写 /api/admin/settings
        mockMvc.perform(get("/api/admin/settings"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        mockMvc.perform(put("/api/admin/settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"author\":\"Anon\",\"latestCrabVersion\":\"1.15.0\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
        mockMvc.perform(get("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        mockMvc.perform(put("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"author\":\"Member\",\"latestCrabVersion\":\"1.15.0\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        // 管理员读取初始值回退到启动配置；/agent/version 与下载信息同步返回 1.14.0
        mockMvc.perform(get("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.author").value("Hermit Creator"))
                .andExpect(jsonPath("$.data.latestCrabVersion").value("1.14.0"));
        mockMvc.perform(get("/agent/version")
                        .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE)
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.latestVersion").value("1.14.0"));
        mockMvc.perform(get("/api/admin/crab/download-info")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.latestCrabVersion").value("1.14.0"));

        // 管理员在页面更新作者署名与客户端升级提示版本，立即生效并写审计
        mockMvc.perform(put("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new SiteSettingsRequest("  A-Coldsky  ", "  1.15.0-rc.1  "))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.author").value("A-Coldsky"))
                .andExpect(jsonPath("$.data.latestCrabVersion").value("1.15.0-rc.1"));

        mockMvc.perform(get("/api/admin/meta"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.author").value("A-Coldsky"));
        mockMvc.perform(get("/agent/version")
                        .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE)
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.latestVersion").value("1.15.0-rc.1"));
        mockMvc.perform(get("/api/admin/crab/download-info")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.latestCrabVersion").value("1.15.0-rc.1"));

        // 校验非法作者名与非法版本号
        String tooLong = "x".repeat(ReefProperties.MAX_AUTHOR_LENGTH + 1);
        mockMvc.perform(put("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SiteSettingsRequest(tooLong, "1.15.0"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_INPUT"));
        mockMvc.perform(put("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SiteSettingsRequest("Line1\nLine2", "1.15.0"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_INPUT"));
        for (String badVersion : new String[] {"v1.15.0", "1.2", "abc", "1.15.0+build"}) {
            mockMvc.perform(put("/api/admin/settings")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(new SiteSettingsRequest("A-Coldsky", badVersion))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("INVALID_INPUT"));
        }

        // 非法请求不破坏当前值
        mockMvc.perform(get("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.author").value("A-Coldsky"))
                .andExpect(jsonPath("$.data.latestCrabVersion").value("1.15.0-rc.1"));

        // 管理员清空并保存时显式关闭署名与升级提示（不再回退启动配置）
        mockMvc.perform(put("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SiteSettingsRequest("   ", ""))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.author").value(nullValue()))
                .andExpect(jsonPath("$.data.latestCrabVersion").value(nullValue()));

        mockMvc.perform(get("/api/admin/meta"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.author").value(nullValue()));
        mockMvc.perform(get("/agent/version")
                        .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE)
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.latestVersion").value(nullValue()));
        mockMvc.perform(get("/api/admin/crab/download-info")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.latestCrabVersion").value(nullValue()));

        List<String> actions = jdbc.queryForList(
                "SELECT action FROM hermit_audit_log WHERE action = 'SITE_SETTINGS_UPDATED' ORDER BY id",
                String.class);
        assertThat(actions).hasSize(2);
    }

    @Test
    void minCrabVersionAndOfflineGraceHoursValidatePartialSaveAndFlowToAgentVersion() throws Exception {
        // 默认未设置最低版本，宽限期默认 8 小时
        mockMvc.perform(get("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.minCrabVersion").value(nullValue()))
                .andExpect(jsonPath("$.data.offlineGraceHours").value(8));

        // 仅修改 minCrabVersion 与 offlineGraceHours，不把 author / latest_crab_version 写死到库
        mockMvc.perform(put("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new SiteSettingsRequest("Hermit Creator", "1.14.0", "1.13.0", 24))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.minCrabVersion").value("1.13.0"))
                .andExpect(jsonPath("$.data.offlineGraceHours").value(24));
        assertThat(jdbc.queryForList("SELECT setting_key FROM hermit_site_settings", String.class))
                .containsExactlyInAnyOrder("min_crab_version", "offline_grace_hours");

        mockMvc.perform(get("/agent/version")
                        .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE)
                        .header(AgentAccessFilter.TOKEN_HEADER, AGENT_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.minRequiredVersion").value("1.13.0"))
                .andExpect(jsonPath("$.data.offlineGraceHours").value(24))
                .andExpect(jsonPath("$.data.lease.minCrabVersion").value("1.13.0"))
                .andExpect(jsonPath("$.data.lease.offlineGraceHours").value(24))
                .andExpect(jsonPath("$.data.leaseSignature").isString());

        // 最低版本高于推荐版本 -> 400
        mockMvc.perform(put("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new SiteSettingsRequest("Hermit Creator", "1.14.0", "1.15.0", 24))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_INPUT"));

        // 宽限期越界 -> 400
        for (int badGrace : new int[] {0, -1, 721}) {
            mockMvc.perform(put("/api/admin/settings")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    new SiteSettingsRequest("Hermit Creator", "1.14.0", "1.13.0", badGrace))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("INVALID_INPUT"));
        }

        // 旧版双字段 PUT（省略 minCrabVersion 与 offlineGraceHours）保留已配置的最低版本与宽限期
        mockMvc.perform(put("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"author\":\"Hermit Creator\",\"latestCrabVersion\":\"1.14.0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.minCrabVersion").value("1.13.0"))
                .andExpect(jsonPath("$.data.offlineGraceHours").value(24));

        // 显式传 null 清空最低版本并恢复宽限期为启动默认值 8（与前端 SettingsView.vue 提交格式一致）
        mockMvc.perform(put("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"author\":\"Hermit Creator\",\"latestCrabVersion\":\"1.14.0\",\"minCrabVersion\":null,\"offlineGraceHours\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.minCrabVersion").value(nullValue()))
                .andExpect(jsonPath("$.data.offlineGraceHours").value(8));
        mockMvc.perform(get("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.minCrabVersion").value(nullValue()))
                .andExpect(jsonPath("$.data.offlineGraceHours").value(8));

        // 也可传空白字符串清空最低版本并设置自定义宽限期
        mockMvc.perform(put("/api/admin/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new SiteSettingsRequest("Hermit Creator", "1.14.0", "  ", 12))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.minCrabVersion").value(nullValue()))
                .andExpect(jsonPath("$.data.offlineGraceHours").value(12));
    }

    private String login(String username) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest(username, TestSecrets.PASSWORD))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("data")
                .get("token")
                .asText();
    }
}
