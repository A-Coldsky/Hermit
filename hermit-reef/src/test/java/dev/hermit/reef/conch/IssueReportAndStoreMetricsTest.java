package dev.hermit.reef.conch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.hermit.reef.security.AgentAccessFilter;
import dev.hermit.reef.testsupport.ReefTestConfig;
import dev.hermit.reef.testsupport.TestDataDirs;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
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

@SpringBootTest(properties = "hermit.reef.agent-token=" + IssueReportAndStoreMetricsTest.CONFIG_TOKEN)
@AutoConfigureMockMvc
@Import(ReefTestConfig.class)
class IssueReportAndStoreMetricsTest {

    static final String CONFIG_TOKEN = "reef-agent-token-metrics-test";
    private static final String INSTANCE_A = "11111111-2222-3333-4444-555555555551";
    private static final String INSTANCE_B = "11111111-2222-3333-4444-555555555552";
    private static final Path DATA = TestDataDirs.create("issue-reports-metrics");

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

    @Autowired
    java.time.Clock clock;

    private String adminJwt;
    private String reporterJwt;
    private String maintainerJwt;
    private String bystanderJwt;

    @org.springframework.beans.factory.annotation.Autowired
    private IssueReportService issueReports;

    @BeforeEach
    void reset() throws Exception {
        issueReports.resetRateLimits();
        jdbc.update("DELETE FROM hermit_issue_reports");
        jdbc.update("DELETE FROM hermit_conch_pull_instances");
        jdbc.update("DELETE FROM hermit_hourly_counts");
        jdbc.update("DELETE FROM hermit_conch_owners");
        jdbc.update("DELETE FROM hermit_conch_readmes");
        jdbc.update("DELETE FROM hermit_conch_icons");
        jdbc.update("DELETE FROM hermit_conch_submissions");
        jdbc.update("DELETE FROM hermit_conch_versions");
        jdbc.update("DELETE FROM hermit_conch_availability");
        jdbc.update("DELETE FROM hermit_agent_tokens");
        jdbc.update("DELETE FROM hermit_audit_log");
        jdbc.update("DELETE FROM hermit_admin_login_failures");
        jdbc.update("DELETE FROM hermit_admin_users");

        deleteTree(DATA.resolve("conches"));
        deleteTree(DATA.resolve("submissions"));

        createUser("admin", "AdminPass!1", "ADMIN");
        createUser("reporter", "UserPass!1", "USER");
        createUser("maintainer", "UserPass!1", "USER");
        createUser("bystander", "UserPass!1", "USER");

        adminJwt = login("admin", "AdminPass!1");
        reporterJwt = login("reporter", "UserPass!1");
        maintainerJwt = login("maintainer", "UserPass!1");
        bystanderJwt = login("bystander", "UserPass!1");
    }

    @Test
    void pullInstancesDeduplicatePerConchAndTrackLatestVersionAdoptionAnd7dStats() throws Exception {
        uploadAndPublish("oa", "1.0.0", adminJwt);
        uploadAndPublish("oa", "1.1.0", adminJwt);

        // Instance A downloads 1.0.0 twice, then upgrades to 1.1.0.
        download("oa", "1.0.0", INSTANCE_A, CONFIG_TOKEN);
        download("oa", "1.0.0", INSTANCE_A, CONFIG_TOKEN);
        download("oa", "1.1.0", INSTANCE_A, CONFIG_TOKEN);
        // Instance B downloads 1.0.0 once.
        download("oa", "1.0.0", INSTANCE_B, CONFIG_TOKEN);

        // Seed 7-day call stats (one recent row + one >7d old row that must be excluded).
        Instant now = clock.instant().truncatedTo(ChronoUnit.HOURS);
        jdbc.update(
                "INSERT INTO hermit_hourly_counts "
                        + "(conch, conch_version, action, hour_start, instance_id, success, failure, avg_millis, p95_millis) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "oa", "1.1.0", "list_tasks", Timestamp.from(now.minus(2, ChronoUnit.HOURS)), INSTANCE_A, 18, 2, 120, 210);
        jdbc.update(
                "INSERT INTO hermit_hourly_counts "
                        + "(conch, conch_version, action, hour_start, instance_id, success, failure, avg_millis, p95_millis) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "oa", "1.0.0", "list_tasks", Timestamp.from(now.minus(10, ChronoUnit.DAYS)), INSTANCE_B, 50, 5, 100, 180);

        mockMvc.perform(get("/api/admin/conches")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bystanderJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].conch").value("oa"))
                .andExpect(jsonPath("$.data[0].pullCount").value(4))
                .andExpect(jsonPath("$.data[0].pullInstanceCount").value(2))
                .andExpect(jsonPath("$.data[0].calls7d").value(20))
                .andExpect(jsonPath("$.data[0].failures7d").value(2))
                .andExpect(jsonPath("$.data[0].openIssueCount").value(0));

        mockMvc.perform(get("/api/admin/conches/oa")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bystanderJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.pullCount").value(4))
                .andExpect(jsonPath("$.data.pullInstanceCount").value(2))
                .andExpect(jsonPath("$.data.calls7d").value(20))
                .andExpect(jsonPath("$.data.failures7d").value(2))
                .andExpect(jsonPath("$.data.openIssueCount").value(0));

        // Version adoption reflects each instance's latest pulled version: A -> 1.1.0, B -> 1.0.0.
        mockMvc.perform(get("/api/admin/conches/oa/versions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bystanderJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].version").value("1.1.0"))
                .andExpect(jsonPath("$.data[0].pullCount").value(1))
                .andExpect(jsonPath("$.data[0].pullInstanceCount").value(1))
                .andExpect(jsonPath("$.data[1].version").value("1.0.0"))
                .andExpect(jsonPath("$.data[1].pullCount").value(3))
                .andExpect(jsonPath("$.data[1].pullInstanceCount").value(1));
    }

    @Test
    void oversizedHourlyCountsDoNotBreakTheCatalog() throws Exception {
        uploadAndPublish("oa", "1.0.0", adminJwt);
        Instant hour = clock.instant().truncatedTo(ChronoUnit.HOURS);
        jdbc.update(
                "INSERT INTO hermit_hourly_counts "
                        + "(conch, conch_version, action, hour_start, instance_id, success, failure, avg_millis, p95_millis) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "oa", "1.0.0", "list_tasks", Timestamp.from(hour), INSTANCE_A,
                4_000_000_000_000_000_000L, 6_000_000_000_000_000_000L, 10, 20);

        mockMvc.perform(get("/api/admin/conches")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bystanderJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].calls7d").value(Long.MAX_VALUE))
                .andExpect(jsonPath("$.data[0].failures7d").value(6_000_000_000_000_000_000L));
        mockMvc.perform(get("/api/admin/conches/oa")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bystanderJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.calls7d").value(Long.MAX_VALUE))
                .andExpect(jsonPath("$.data.failures7d").value(6_000_000_000_000_000_000L));
    }

    @Test
    void issueReportPageThatOverflowsTheOffsetIsInvalidInput() throws Exception {
        mockMvc.perform(get("/api/admin/issue-reports?page=21474838&limit=100")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bystanderJwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_INPUT"));
        mockMvc.perform(get("/api/admin/issue-reports?page=2147483647&limit=1")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bystanderJwt))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/admin/issue-reports?page=0&limit=20")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bystanderJwt))
                .andExpect(status().isOk());
    }

    @Test
    void issueReportLifecycleSanitizationDeduplicationAndPermissions() throws Exception {
        // Maintainer submits oa 1.0.0 and admin approves & publishes it -> maintainer becomes conch maintainer.
        MockMultipartFile file = new MockMultipartFile(
                "file", "oa.yml", MediaType.TEXT_PLAIN_VALUE, sampleYaml("oa", "1.0.0").getBytes(StandardCharsets.UTF_8));
        MvcResult submitRes = mockMvc.perform(multipart("/api/admin/submissions")
                        .file(file)
                        .param("note", "initial submission")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + maintainerJwt))
                .andExpect(status().isOk())
                .andReturn();
        long submissionId = objectMapper.readTree(submitRes.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        mockMvc.perform(post("/api/admin/submissions/{id}/approve", submissionId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"comment\":\"approved\"}"))
                .andExpect(status().isOk());

        // Issue a personal agent token for reporter.
        String reporterAgentToken = issueAgentToken(reporterJwt, "reporter-crab");

        // Submit issue report with a sneaky query string in step path — Reef must strip ?token=...#frag.
        Map<String, Object> reportBody = Map.ofEntries(
                Map.entry("traceId", "trace-oa-001"),
                Map.entry("conch", "oa"),
                Map.entry("conchVersion", "1.0.0"),
                Map.entry("action", "list_tasks"),
                Map.entry("crabVersion", "1.15.0"),
                Map.entry("errorCode", "RULE_MISMATCH"),
                Map.entry("errorMessage", "jsonpath $.data.items returned empty"),
                Map.entry("stepIndex", 1),
                Map.entry("stepType", "request"),
                Map.entry("steps", List.of(
                        Map.of(
                                "index", 0,
                                "type", "request",
                                "durationMillis", 120,
                                "method", "get",
                                "path", "/api/tasks?secret=leak123#frag",
                                "status", 200,
                                "extractCount", 0),
                        Map.of(
                                "index", 1,
                                "type", "request",
                                "durationMillis", 80,
                                "method", "get",
                                "path", "/oa/list.do;JSESSIONID=RawSess-9999;sid=S-8888?k=v#h",
                                "status", 500,
                                "extractCount", 0))),
                Map.entry("userNote", "今天 OA 更新了前端，接口结构好像变了"),
                Map.entry("occurredAt", clock.instant().minus(5, ChronoUnit.MINUTES).toString()));

        MvcResult created = mockMvc.perform(post("/agent/issue-reports")
                        .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE_A)
                        .header(AgentAccessFilter.TOKEN_HEADER, reporterAgentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(reportBody)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.conch").value("oa"))
                .andExpect(jsonPath("$.data.status").value("OPEN"))
                .andReturn();
        long reportId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        // Duplicate submission for same (instanceId, traceId) returns 409 CONFLICT.
        mockMvc.perform(post("/agent/issue-reports")
                        .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE_A)
                        .header(AgentAccessFilter.TOKEN_HEADER, reporterAgentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(reportBody)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("CONFLICT"))
                .andExpect(jsonPath("$.error.message").value(IssueReportService.DUPLICATE_REPORT));

        // Static config token can also submit a report for a distinct traceId (reporterUsername is null).
        Map<String, Object> configTokenBody = new java.util.LinkedHashMap<>(reportBody);
        configTokenBody.put("traceId", "trace-oa-002");
        mockMvc.perform(post("/agent/issue-reports")
                        .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE_B)
                        .header(AgentAccessFilter.TOKEN_HEADER, CONFIG_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(configTokenBody)))
                .andExpect(status().isOk());

        // Non-existent conch is rejected with 404.
        Map<String, Object> unknownConchBody = new java.util.LinkedHashMap<>(reportBody);
        unknownConchBody.put("traceId", "trace-unknown-001");
        unknownConchBody.put("conch", "nonexistent_conch");
        mockMvc.perform(post("/agent/issue-reports")
                        .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE_A)
                        .header(AgentAccessFilter.TOKEN_HEADER, reporterAgentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(unknownConchBody)))
                .andExpect(status().isNotFound());

        // Timestamp outside MySQL 8.4 TIMESTAMP range (1970-01-01T00:00:00Z) is rejected with 400.
        Map<String, Object> epochBody = new java.util.LinkedHashMap<>(reportBody);
        epochBody.put("traceId", "trace-epoch-001");
        epochBody.put("occurredAt", Instant.EPOCH.toString());
        mockMvc.perform(post("/agent/issue-reports")
                        .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE_A)
                        .header(AgentAccessFilter.TOKEN_HEADER, reporterAgentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(epochBody)))
                .andExpect(status().isBadRequest());

        // Open count reflects both reports and path query string was stripped.
        mockMvc.perform(get("/api/admin/issue-reports")
                        .param("conch", "oa")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bystanderJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.openCount").value(2))
                .andExpect(jsonPath("$.data.items[?(@.id == " + reportId + ")].steps[0].path").value("/api/tasks"))
                .andExpect(jsonPath("$.data.items[?(@.id == " + reportId + ")].steps[1].path")
                        .value("/oa/list.do;JSESSIONID=***;sid=***"))
                .andExpect(jsonPath("$.data.items[?(@.id == " + reportId + ")].steps[0].method").value("GET"))
                .andExpect(jsonPath("$.data.items[?(@.id == " + reportId + ")].reporterUsername").value("reporter"))
                .andExpect(jsonPath("$.data.items[?(@.id == " + reportId + ")].canManage").value(false));

        // Bystander cannot update status -> 403.
        mockMvc.perform(post("/api/admin/issue-reports/{id}/status", reportId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bystanderJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"RESOLVED\",\"resolutionNote\":\"nope\"}"))
                .andExpect(status().isForbidden());

        // Maintainer (approved submitter of oa) CAN resolve with fixedVersion.
        mockMvc.perform(post("/api/admin/issue-reports/{id}/status", reportId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + maintainerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"RESOLVED\",\"resolutionNote\":\"已适配新字段\",\"fixedVersion\":\"1.0.1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RESOLVED"))
                .andExpect(jsonPath("$.data.fixedVersion").value("1.0.1"))
                .andExpect(jsonPath("$.data.resolvedBy").value("maintainer"))
                .andExpect(jsonPath("$.data.resolutionNote").value("已适配新字段"))
                .andExpect(jsonPath("$.data.canManage").value(true));

        // ConchDetail openIssueCount drops to 1.
        mockMvc.perform(get("/api/admin/conches/oa")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bystanderJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.openIssueCount").value(1));

        // Reporter can reopen their own report; resolvedBy/fixedVersion clear.
        mockMvc.perform(post("/api/admin/issue-reports/{id}/status", reportId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + reporterJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"OPEN\",\"resolutionNote\":\"1.0.1 仍复现\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("OPEN"))
                .andExpect(jsonPath("$.data.fixedVersion").isEmpty())
                .andExpect(jsonPath("$.data.resolvedBy").isEmpty());

        // Admin can mark WONT_FIX and audit log records ISSUE_REPORT_STATUS_UPDATED.
        mockMvc.perform(post("/api/admin/issue-reports/{id}/status", reportId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"WONT_FIX\",\"resolutionNote\":\"上游临时故障\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("WONT_FIX"))
                .andExpect(jsonPath("$.data.resolvedBy").value("admin"));

        Integer auditCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM hermit_audit_log WHERE action = 'ISSUE_REPORT_STATUS_UPDATED' AND conch = 'oa'",
                Integer.class);
        assertThat(auditCount).isEqualTo(3);
    }

    /**
     * 回归：故障上报以前没有限速，持有连接令牌的客户端可以不停写表。
     * 现在每个实例每小时 20 条；换实例编号绕不过提交人的每小时 60 条；超限返回 429，不入库。
     */
    @Test
    void issueReportsAreRateLimitedPerInstanceAndPerReporter() throws Exception {
        uploadAndPublish("oa", "1.0.0", adminJwt);
        String token = issueAgentToken(reporterJwt, "reporter-crab");
        int sent = 0;
        for (int i = 0; i < IssueReportRateLimiter.PER_INSTANCE; i++) {
            submitReport(INSTANCE_A, token, "trace-limit-" + sent++).andExpect(status().isOk());
        }
        submitReport(INSTANCE_A, token, "trace-limit-over")
                .andExpect(status().is(429))
                .andExpect(jsonPath("$.error.message").value(IssueReportRateLimiter.LIMITED));
        // 重复提交照旧是 409，不占额度。
        submitReport(INSTANCE_B, token, "trace-limit-0").andExpect(status().isOk());
        sent++;
        submitReport(INSTANCE_B, token, "trace-limit-0").andExpect(status().isConflict());

        // 不停更换实例编号：到提交人的额度为止。
        while (sent < IssueReportRateLimiter.PER_REPORTER) {
            submitReport(java.util.UUID.randomUUID().toString(), token, "trace-limit-" + sent++)
                    .andExpect(status().isOk());
        }
        submitReport(java.util.UUID.randomUUID().toString(), token, "trace-limit-user-over")
                .andExpect(status().is(429));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hermit_issue_reports", Integer.class))
                .isEqualTo(IssueReportRateLimiter.PER_REPORTER);

        // 别的提交方不受影响。
        submitReport(java.util.UUID.randomUUID().toString(), CONFIG_TOKEN, "trace-limit-config")
                .andExpect(status().isOk());
    }

    /** 回归：配置令牌是共用的，报告不记到初始管理员名下，也不占他每小时 60 条的额度。 */
    @Test
    void configTokenReportsAreUnownedAndDoNotUseTheInitialAdminQuota() throws Exception {
        uploadAndPublish("oa", "1.0.0", adminJwt);
        for (int i = 0; i <= IssueReportRateLimiter.PER_REPORTER; i++) {
            submitReport(java.util.UUID.randomUUID().toString(), CONFIG_TOKEN, "trace-config-" + i)
                    .andExpect(status().isOk());
        }
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM hermit_issue_reports WHERE reporter_user_id IS NULL"
                                + " AND reporter_username IS NULL",
                        Integer.class))
                .isEqualTo(IssueReportRateLimiter.PER_REPORTER + 1);
    }

    /** 回归：chunked 传输（Content-Length=-1）且实际字节超过 64 KiB 时，必须在反序列化前流式拒绝。 */
    @Test
    void chunkedOversizedIssueReportIsRejectedBeforeParsing() throws Exception {
        uploadAndPublish("oa", "1.0.0", adminJwt);
        byte[] oversized = ("{\"userNote\":\"" + "a".repeat(IssueReportService.MAX_BODY_BYTES + 1024) + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(servletContext -> {
                    org.springframework.mock.web.MockHttpServletRequest req =
                            new org.springframework.mock.web.MockHttpServletRequest(
                                    servletContext, "POST", "/agent/issue-reports") {
                                @Override
                                public long getContentLengthLong() {
                                    return -1L;
                                }

                                @Override
                                public int getContentLength() {
                                    return -1;
                                }
                            };
                    req.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    req.addHeader(AgentAccessFilter.INSTANCE_HEADER, INSTANCE_A);
                    req.addHeader(AgentAccessFilter.TOKEN_HEADER, CONFIG_TOKEN);
                    req.setContent(oversized);
                    return req;
                })
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_INPUT"))
                .andExpect(jsonPath("$.error.message").value("请求体超出上限"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM hermit_issue_reports", Integer.class)).isZero();
    }

    private org.springframework.test.web.servlet.ResultActions submitReport(
            String instanceId, String token, String traceId) throws Exception {
        Map<String, Object> body = Map.of(
                "traceId", traceId,
                "conch", "oa",
                "conchVersion", "1.0.0",
                "action", "list_tasks",
                "crabVersion", "1.17.0",
                "errorCode", "RULE_MISMATCH",
                "occurredAt", clock.instant().minus(5, ChronoUnit.MINUTES).toString());
        return mockMvc.perform(post("/agent/issue-reports")
                .header(AgentAccessFilter.INSTANCE_HEADER, instanceId)
                .header(AgentAccessFilter.TOKEN_HEADER, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)));
    }

    private void uploadAndPublish(String conch, String version, String jwt) throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", conch + ".yml", MediaType.TEXT_PLAIN_VALUE, sampleYaml(conch, version).getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/admin/conches")
                        .file(file)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/admin/conches/{conch}/versions/{version}/publish", conch, version)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt))
                .andExpect(status().isOk());
    }

    private void download(String conch, String version, String instanceId, String token) throws Exception {
        mockMvc.perform(get("/agent/conches/{conch}/{version}", conch, version)
                        .header(AgentAccessFilter.INSTANCE_HEADER, instanceId)
                        .header(AgentAccessFilter.TOKEN_HEADER, token))
                .andExpect(status().isOk());
    }

    private String issueAgentToken(String jwt, String name) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/tokens")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("secret").asText();
    }

    private void createUser(String username, String password, String role) {
        jdbc.update(
                "INSERT INTO hermit_admin_users (username, password_hash, role, created_at, disabled) VALUES (?, ?, ?, ?, FALSE)",
                username,
                passwordEncoder.encode(password),
                role,
                Timestamp.from(Instant.now()));
    }

    private String login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/admin/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        return root.path("data").path("token").asText();
    }

    private static String sampleYaml(String conch, String version) {
        return """
                conch: %s
                version: %s
                driver: http
                min_crab_version: 1.0.0
                title: OA 办公系统
                description: 内部审批与待办查询
                owner: 效能团队
                base_url: https://oa.example.com
                credentials: {}
                actions:
                  list_tasks:
                    title: 查询待办
                    description: 拉取当前待办列表
                    mcp:
                      read_only: true
                    steps:
                      - request:
                          method: GET
                          path: /api/tasks
                    output:
                      status:
                        type: string
                        description: 查询状态
                        value: ok
                    examples:
                      - input: {}
                        output:
                          status: ok
                """.formatted(conch, version);
    }

    private static void deleteTree(Path dir) throws Exception {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
            });
        }
    }
}
