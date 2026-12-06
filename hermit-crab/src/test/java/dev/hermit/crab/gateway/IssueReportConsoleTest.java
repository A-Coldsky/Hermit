package dev.hermit.crab.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import dev.hermit.common.pkg.Ed25519Keys;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.engine.StepLog;
import dev.hermit.crab.store.AuditKind;
import dev.hermit.crab.store.CallChannel;
import dev.hermit.crab.store.CallLogStore;
import dev.hermit.crab.store.Origin;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 控制台用户主动向 Reef 上报脱敏后的官方规则包调用故障：
 * 校验预览内容零敏感信息、仅官方失败调用可报、策略二离线拦截、重复上报 409、API Key 拒绝及审计落库。
 */
class IssueReportConsoleTest {

    private static final String PASSWORD = "S3cr3t-issue-report";

    @TempDir
    Path temp;

    @Test
    void previewAndSubmitSanitizedOfficialFailureAndEnforceSecurityBoundaries() throws Exception {
        HttpServer reef = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> receivedBody = new AtomicReference<>("");
        AtomicReference<String> receivedToken = new AtomicReference<>("");
        AtomicInteger callCount = new AtomicInteger();

        reef.createContext("/agent/version", exchange -> {
            byte[] resp = "{\"success\":true,\"data\":{\"latestVersion\":\"1.15.0\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        reef.createContext("/agent/issue-reports", exchange -> {
            receivedToken.set(exchange.getRequestHeaders().getFirst("X-Hermit-Token"));
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int n = callCount.incrementAndGet();
            byte[] resp;
            int status;
            if (n == 1) {
                status = 200;
                resp = """
                        {"success":true,"data":{"id":901,"conch":"legacy_oa","conchVersion":"1.0.0","action":"list_todo","traceId":"trace-fail-001","status":"OPEN","createdAt":"2026-06-01T00:05:00Z"}}
                        """.getBytes(StandardCharsets.UTF_8);
            } else if (n == 2) {
                status = 409;
                resp = """
                        {"success":false,"error":{"code":"CONFLICT","message":"这条调用记录已经上报过故障报告，无需重复提交。"}}
                        """.getBytes(StandardCharsets.UTF_8);
            } else {
                status = 429;
                resp = """
                        {"success":false,"error":{"code":"RATE_LIMITED","message":"故障报告提交太频繁，请稍后再试。"}}
                        """.getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        reef.start();
        try {
            String reefUrl = "http://127.0.0.1:" + reef.getAddress().getPort();
            KeyPair kp = Ed25519Keys.generate();
            Path pubFile = temp.resolve("reef-pub.pem");
            Files.writeString(pubFile, Ed25519Keys.writePublicPem(kp.getPublic()));
            CrabConfig config = CrabConfig.defaults()
                    .withListen("127.0.0.1", 0)
                    .withReef(reefUrl, "user-agent-tok", pubFile.toString());
            try (TestServer server = TestServer.open(temp.resolve("issue-console"), PASSWORD, config)) {
                // Seed a failed OFFICIAL call with a sneaky query string in step path and sensitive account/apiKeyId.
                server.runtime.callLogs().append(
                        new CallLogStore.NewCall(
                                "trace-fail-001",
                                Origin.OFFICIAL,
                                "legacy_oa",
                                "list_todo",
                                "secret_account_alice",
                                "1.0.0",
                                false,
                                "RULE_MISMATCH",
                                "jsonpath $.rows not found",
                                312L,
                                "secret_api_key_id",
                                CallChannel.MCP),
                        List.of(
                                new StepLog(0, "request", 180L, "GET", "/api/todo?token=supersecret#top", 200, 0),
                                new StepLog(1, "request", 90L, "GET",
                                        "/oa/list.do;jsessionid=Free-QQQQ-7777;foo=bar?x=1#frag", 500, 0)));

                // Seed a successful OFFICIAL call and a failed LOCAL call.
                server.runtime.callLogs().append(
                        new CallLogStore.NewCall(
                                "trace-ok-001",
                                Origin.OFFICIAL,
                                "legacy_oa",
                                "list_todo",
                                "alice",
                                "1.0.0",
                                true,
                                null,
                                null,
                                50L,
                                "key1",
                                CallChannel.HTTP),
                        List.of());
                server.runtime.callLogs().append(
                        new CallLogStore.NewCall(
                                "trace-local-001",
                                Origin.LOCAL,
                                "legacy_oa",
                                "list_todo",
                                "alice",
                                "9.9.9",
                                false,
                                "RULE_MISMATCH",
                                "local boom",
                                80L,
                                "key1",
                                CallChannel.HTTP),
                        List.of());

                // 1. API Key and missing X-Hermit-Console header cannot access preview or report.
                assertThat(server.call("GET", "/console/api/calls/trace-fail-001/issue-preview",
                        server.apiKey.plaintext(), null, null, null).status()).isIn(401, 403);
                assertThat(server.call("POST", "/console/api/calls/trace-fail-001/report-issue",
                        server.apiKey.plaintext(), null, "{\"userNote\":\"try\"}", null).status()).isIn(401, 403);
                assertThat(server.console("GET", "/console/api/calls/trace-fail-001/issue-preview", null, false).status())
                        .isEqualTo(403);
                assertThat(callCount.get()).isZero();

                // 2. Preview for eligible failed official call omits account, apiKeyId, and query strings.
                TestServer.Reply preview = server.console("GET", "/console/api/calls/trace-fail-001/issue-preview", null, true);
                assertThat(preview.status()).as(preview.body()).isEqualTo(200);
                JsonNode pData = preview.json().path("data");
                assertThat(pData.path("canReport").asBoolean()).as(preview.body()).isTrue();
                assertThat(pData.path("alreadyReported").asBoolean()).isFalse();
                assertThat(pData.path("reportedIssueId").isNull()).isTrue();
                assertThat(pData.path("payload").path("conch").asText()).isEqualTo("legacy_oa");
                assertThat(pData.path("payload").path("errorCode").asText()).isEqualTo("RULE_MISMATCH");
                assertThat(pData.path("payload").path("steps").get(0).path("path").asText()).isEqualTo("/api/todo");
                assertThat(pData.path("payload").path("steps").get(1).path("path").asText())
                        .isEqualTo("/oa/list.do;jsessionid=***;foo=bar");
                assertThat(preview.body())
                        .doesNotContain("secret_account_alice")
                        .doesNotContain("secret_api_key_id")
                        .doesNotContain("supersecret")
                        .doesNotContain("Free-QQQQ-7777");

                // 3. Successful call & local call are marked ineligible.
                TestServer.Reply okPreview = server.console("GET", "/console/api/calls/trace-ok-001/issue-preview", null, true);
                assertThat(okPreview.json().path("data").path("canReport").asBoolean()).isFalse();
                TestServer.Reply localPreview = server.console("GET", "/console/api/calls/trace-local-001/issue-preview", null, true);
                assertThat(localPreview.json().path("data").path("canReport").asBoolean()).isFalse();
                assertThat(server.console("POST", "/console/api/calls/trace-local-001/report-issue", "{}", true).status())
                        .isEqualTo(400);

                // 4. Unknown traceId returns 404.
                assertThat(server.console("GET", "/console/api/calls/no-such-trace/issue-preview", null, true).status())
                        .isEqualTo(404);

                // 5. Overlong userNote rejected with 400.
                String longNote = "x".repeat(501);
                assertThat(server.console("POST", "/console/api/calls/trace-fail-001/report-issue",
                        "{\"userNote\":\"" + longNote + "\"}", true).status()).isEqualTo(400);

                // 6. Valid console submit forwards sanitized payload to Reef and records audit without userNote.
                TestServer.Reply submitted = server.console("POST", "/console/api/calls/trace-fail-001/report-issue",
                        "{\"userNote\":\"今天 OA 改版了\"}", true);
                assertThat(submitted.status()).as(submitted.body()).isEqualTo(200);
                assertThat(submitted.json().path("data").path("id").asLong()).isEqualTo(901L);
                assertThat(submitted.json().path("data").path("status").asText()).isEqualTo("OPEN");
                assertThat(receivedToken.get()).isEqualTo("user-agent-tok");
                assertThat(receivedBody.get())
                        .contains("trace-fail-001")
                        .contains("今天 OA 改版了")
                        .contains("/api/todo")
                        .contains("/oa/list.do;jsessionid=***;foo=bar")
                        .doesNotContain("supersecret")
                        .doesNotContain("Free-QQQQ-7777")
                        .doesNotContain("secret_account_alice")
                        .doesNotContain("secret_api_key_id");

                // Audit entry recorded without userNote text and filterable by conch in /console/api/audit.
                try (Connection conn = server.runtime.dataSource().getConnection();
                     PreparedStatement ps = conn.prepareStatement(
                             "SELECT target, detail FROM config_audit WHERE kind = ?")) {
                    ps.setString(1, AuditKind.ISSUE_REPORTED.name());
                    try (ResultSet rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getString("target")).isEqualTo("OFFICIAL/legacy_oa");
                        assertThat(rs.getString("detail"))
                                .contains("trace-fail-001")
                                .doesNotContain("今天 OA 改版了");
                    }
                }
                TestServer.Reply auditReply = server.console("GET", "/console/api/audit?conch=legacy_oa", null, true);
                assertThat(auditReply.status()).isEqualTo(200);
                assertThat(auditReply.body()).contains("ISSUE_REPORTED").contains("legacy_oa");

                // 6b. Re-fetching preview after submit persists alreadyReported + reportedIssueId across reloads.
                TestServer.Reply afterPreview = server.console("GET", "/console/api/calls/trace-fail-001/issue-preview", null, true);
                assertThat(afterPreview.status()).isEqualTo(200);
                assertThat(afterPreview.json().path("data").path("alreadyReported").asBoolean()).isTrue();
                assertThat(afterPreview.json().path("data").path("reportedIssueId").asLong()).isEqualTo(901L);

                // 7. Duplicate submit propagates Reef 409 CONFLICT message.
                TestServer.Reply duplicate = server.console("POST", "/console/api/calls/trace-fail-001/report-issue", "{}", true);
                assertThat(duplicate.status()).isEqualTo(409);
                assertThat(duplicate.json().path("error").path("code").asText()).isEqualTo("CONFLICT");
                assertThat(duplicate.json().path("error").path("message").asText()).contains("已经上报过故障报告");

                // 7b. 回归：Reef 限速返回 429 时不能显示成「老系统错误」。
                TestServer.Reply limited = server.console("POST", "/console/api/calls/trace-fail-001/report-issue", "{}", true);
                assertThat(limited.status()).isEqualTo(429);
                assertThat(limited.json().path("error").path("code").asText()).isEqualTo("CONFLICT");
                assertThat(limited.json().path("error").path("message").asText()).contains("太频繁");

                // 8. Strategy II: official conch recorded under a different Reef fingerprint is blocked.
                try (Connection conn = server.runtime.dataSource().getConnection();
                     PreparedStatement ps = conn.prepareStatement(
                             "MERGE INTO official_conch_sources (conch, public_key_fp, updated_at) KEY (conch) VALUES (?, ?, CURRENT_TIMESTAMP)")) {
                    ps.setString(1, "legacy_oa");
                    ps.setString(2, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
                    ps.executeUpdate();
                }
                TestServer.Reply wrongReefPreview = server.console("GET", "/console/api/calls/trace-fail-001/issue-preview", null, true);
                assertThat(wrongReefPreview.status()).isEqualTo(200);
                assertThat(wrongReefPreview.json().path("data").path("canReport").asBoolean()).isFalse();
                assertThat(wrongReefPreview.json().path("data").path("reason").asText()).contains("其他 Reef");
                assertThat(server.console("POST", "/console/api/calls/trace-fail-001/report-issue", "{}", true).status())
                        .isEqualTo(409);
            }
        } finally {
            reef.stop(0);
        }
    }

    @Test
    void disconnectedReefBlocksIssueReportWithClearReason() throws Exception {
        CrabConfig config = CrabConfig.defaults().withListen("127.0.0.1", 0);
        try (TestServer server = TestServer.open(temp.resolve("issue-disconnected"), PASSWORD, config)) {
            server.runtime.callLogs().append(
                    new CallLogStore.NewCall(
                            "trace-offline-001",
                            Origin.OFFICIAL,
                            "legacy_oa",
                            "list_todo",
                            "alice",
                            "1.0.0",
                            false,
                            "RULE_MISMATCH",
                            "boom",
                            100L,
                            "key1",
                            CallChannel.HTTP),
                    List.of());

            TestServer.Reply preview = server.console("GET", "/console/api/calls/trace-offline-001/issue-preview", null, true);
            assertThat(preview.status()).isEqualTo(200);
            assertThat(preview.json().path("data").path("canReport").asBoolean()).isFalse();
            assertThat(preview.json().path("data").path("reason").asText()).contains("未连接 Reef");

            TestServer.Reply submit = server.console("POST", "/console/api/calls/trace-offline-001/report-issue", "{}", true);
            assertThat(submit.status()).isEqualTo(409);
            assertThat(submit.json().path("error").path("code").asText()).isEqualTo("NOT_CONFIGURED");
        }
    }
}
