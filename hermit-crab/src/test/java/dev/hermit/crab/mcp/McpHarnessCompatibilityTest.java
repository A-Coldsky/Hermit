package dev.hermit.crab.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.gateway.CrabHttpServer;
import dev.hermit.crab.gateway.RequestBodies;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.CreatedApiKey;
import io.javalin.Javalin;

/**
 * Compatibility tests for mainstream MCP Streamable HTTP harnesses
 * (Claude Code, OpenCode v1/v2, and {@code @modelcontextprotocol/sdk}).
 */
class McpHarnessCompatibilityTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @TempDir
    Path temp;

    @Test
    void activeSseStreamKeepsSessionAlivePastIdleLimitAndReapsAfterClose() throws Exception {
        MutableClock clock = new MutableClock();
        try (CrabRuntime runtime = CrabRuntime.open(
                new CrabPaths(temp.resolve("sse-keepalive")),
                CrabConfig.defaults().withListen("127.0.0.1", 0),
                name -> null)) {
            McpEndpoint endpoint = new McpEndpoint(
                    runtime, clock, McpEndpoint.IDLE_LIMIT, Duration.ofMillis(30), 10);
            Javalin app = Javalin.create(config -> {
                config.showJavalinBanner = false;
                config.http.maxRequestSize = RequestBodies.MAX_BYTES;
            });
            endpoint.register(app);
            try {
                CreatedApiKey key = runtime.admin().createApiKey(
                        "harness", new ApiKeyScope(Set.of(), Set.of(), false, false, Set.of(), true), Actors.CLI);
                app.start("127.0.0.1", 0);
                String base = "http://127.0.0.1:" + app.port();

                HttpResponse<String> init = postMcp(base, key.plaintext(), null,
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"clientInfo\":{\"name\":\"opencode\",\"version\":\"1.0\"}}}",
                        null);
                assertThat(init.statusCode()).isEqualTo(200);
                String sessionId = init.headers().firstValue("Mcp-Session-Id").orElseThrow();

                HttpRequest sseReq = HttpRequest.newBuilder(URI.create(base + "/mcp"))
                        .timeout(Duration.ofSeconds(5))
                        .header("Authorization", "Bearer " + key.plaintext())
                        .header("Mcp-Session-Id", sessionId)
                        .header("Accept", "text/event-stream")
                        .GET()
                        .build();
                HttpResponse<InputStream> sseResp = HTTP.send(sseReq, HttpResponse.BodyHandlers.ofInputStream());
                assertThat(sseResp.statusCode()).isEqualTo(200);

                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(sseResp.body(), StandardCharsets.UTF_8))) {
                    assertThat(reader.readLine()).isEqualTo(": open");
                    assertThat(reader.readLine()).isEmpty();

                    // Advance well past 1h idle limit (e.g. long coding session or laptop sleep/wake)
                    clock.advance(Duration.ofHours(2));
                    assertThat(reader.readLine()).isEqualTo(": keep-alive");
                    assertThat(reader.readLine()).isEmpty();

                    // Session stays alive because SSE stream is active and refreshed lastUsed
                    HttpResponse<String> ping = postMcp(base, key.plaintext(), sessionId,
                            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}", null);
                    assertThat(ping.statusCode()).isEqualTo(200);
                }

                // Wait until the server observes SSE close and removes the sink
                long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
                while (System.nanoTime() < deadline) {
                    clock.advance(Duration.ofHours(2));
                    HttpResponse<String> check = postMcp(base, key.plaintext(), sessionId,
                            "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}", null);
                    if (check.statusCode() == 404) {
                        JsonNode body = JSON.readTree(check.body());
                        assertThat(body.path("error").path("data").path("code").asText())
                                .isEqualTo(McpErrors.SESSION_NOT_FOUND);
                        return;
                    }
                    Thread.sleep(25);
                }
                throw new AssertionError("Expected session to be reaped after SSE stream closed and idle limit elapsed");
            } finally {
                endpoint.close();
                app.stop();
            }
        }
    }

    @Test
    void oauthDiscoveryAndRegistrationFallbackPreventOpenCodeNeedsAuthMisjudge() throws Exception {
        try (CrabRuntime runtime = CrabRuntime.open(
                new CrabPaths(temp.resolve("oauth-fallback")),
                CrabConfig.defaults().withListen("127.0.0.1", 0),
                name -> null);
             CrabHttpServer server = new CrabHttpServer(runtime)) {
            server.start();
            String base = "http://127.0.0.1:" + server.port();

            List<String> discoveryPaths = List.of(
                    "/.well-known/oauth-protected-resource",
                    "/.well-known/oauth-protected-resource/mcp",
                    "/.well-known/oauth-authorization-server",
                    "/.well-known/oauth-authorization-server/mcp",
                    "/.well-known/openid-configuration",
                    "/.well-known/openid-configuration/mcp",
                    "/mcp/.well-known/oauth-protected-resource",
                    "/mcp/.well-known/oauth-authorization-server",
                    "/mcp/.well-known/openid-configuration");
            for (String path : discoveryPaths) {
                HttpResponse<String> getResp = HTTP.send(
                        HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertThat(getResp.statusCode()).as("GET " + path).isEqualTo(404);
                assertThat(getResp.headers().firstValue("Content-Type").orElse(""))
                        .as("GET " + path + " content-type").startsWith("text/plain");
                assertThat(getResp.headers().firstValue("Cache-Control").orElse("")).isEqualTo("no-store");
                assertThat(getResp.body()).doesNotContain("\"success\":false");

                HttpResponse<String> headResp = HTTP.send(
                        HttpRequest.newBuilder(URI.create(base + path))
                                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertThat(headResp.statusCode()).as("HEAD " + path).isEqualTo(404);
                assertThat(headResp.body()).isEmpty();
            }

            // RFC 7591 /register fallback probed by @modelcontextprotocol/sdk when discovery returns 404
            HttpResponse<String> register = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/register"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"client_name\":\"opencode\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(register.statusCode()).isEqualTo(400);
            assertThat(register.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
            assertThat(register.headers().firstValue("Cache-Control").orElse("")).isEqualTo("no-store");
            JsonNode regJson = JSON.readTree(register.body());
            // Must conform to OAuthErrorResponseSchema (string `error`, NOT REST/JSON-RPC object)
            assertThat(regJson.path("error").isTextual()).isTrue();
            assertThat(regJson.path("error").asText()).isEqualTo("invalid_client_metadata");
            assertThat(regJson.path("error_description").isTextual()).isTrue();
            // Must NOT contain "OAuth" (OpenCode v1.x treats `message.includes("OAuth")` as needs_auth)
            assertThat(regJson.path("error_description").asText()).doesNotContain("OAuth");
            assertThat(regJson.path("error_description").asText()).contains("registration").contains("Bearer");

            // RFC 6749 /token fallback
            HttpResponse<String> token = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/token"))
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .POST(HttpRequest.BodyPublishers.ofString("grant_type=authorization_code&code=abc"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(token.statusCode()).isEqualTo(400);
            assertThat(token.headers().firstValue("Cache-Control").orElse("")).isEqualTo("no-store");
            JsonNode tokenJson = JSON.readTree(token.body());
            assertThat(tokenJson.path("error").isTextual()).isTrue();
            assertThat(tokenJson.path("error").asText()).isEqualTo("unsupported_grant_type");
            assertThat(tokenJson.path("error_description").asText()).doesNotContain("OAuth");
        }
    }

    @Test
    void mcpEndpointUnsupportedMethodsReturn405WithAllowHeader() throws Exception {
        try (CrabRuntime runtime = CrabRuntime.open(
                new CrabPaths(temp.resolve("mcp-405")),
                CrabConfig.defaults().withListen("127.0.0.1", 0),
                name -> null);
             CrabHttpServer server = new CrabHttpServer(runtime)) {
            server.start();
            String base = "http://127.0.0.1:" + server.port();

            for (String method : List.of("PUT", "PATCH", "HEAD", "OPTIONS")) {
                HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/mcp"))
                        .method(method, "PUT".equals(method) || "PATCH".equals(method)
                                ? HttpRequest.BodyPublishers.ofString("{}")
                                : HttpRequest.BodyPublishers.noBody())
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertThat(resp.statusCode()).as(method + " /mcp").isEqualTo(405);
                assertThat(resp.headers().firstValue("Allow").orElse("")).isEqualTo("GET, POST, DELETE");
                assertThat(resp.headers().firstValue("Cache-Control").orElse("")).isEqualTo("no-store");
                if ("HEAD".equals(method)) {
                    assertThat(resp.body()).isEmpty();
                }
            }
        }
    }

    @Test
    void supportsResourcesTemplatesListAutoDiscoverProbeAndCrossKeyReinit() throws Exception {
        try (CrabRuntime runtime = CrabRuntime.open(
                new CrabPaths(temp.resolve("harness-flow")),
                CrabConfig.defaults().withListen("127.0.0.1", 0),
                name -> null);
             CrabHttpServer server = new CrabHttpServer(runtime)) {
            server.start();
            String base = "http://127.0.0.1:" + server.port();
            CreatedApiKey keyA = runtime.admin().createApiKey(
                    "claude-code", new ApiKeyScope(Set.of(), Set.of(), false, false, Set.of(), true), Actors.CLI);
            CreatedApiKey keyB = runtime.admin().createApiKey(
                    "opencode", new ApiKeyScope(Set.of(), Set.of(), false, false, Set.of(), true), Actors.CLI);

            // MCP 2026-07-28 auto-negotiation probe (`server/discover` before `initialize`)
            // Must return HTTP 400 (never 401/500) so SDK v2 falls back cleanly to 2025 `initialize`.
            HttpResponse<String> probe = postMcp(base, keyA.plaintext(), null,
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\",\"params\":{}}",
                    "2026-07-28");
            assertThat(probe.statusCode()).isEqualTo(400);
            assertThat(JSON.readTree(probe.body()).path("error").path("data").path("code").asText())
                    .isEqualTo(McpErrors.UNSUPPORTED_PROTOCOL);

            // Legacy 2025-11-25 initialize + notifications/initialized + resources/templates/list
            HttpResponse<String> init = postMcp(base, keyA.plaintext(), null,
                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"clientInfo\":{\"name\":\"claude-code\",\"version\":\"2.1\"}}}",
                    null);
            assertThat(init.statusCode()).isEqualTo(200);
            String sessionId = init.headers().firstValue("Mcp-Session-Id").orElseThrow();

            HttpResponse<String> notif = postMcp(base, keyA.plaintext(), sessionId,
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", "2025-11-25");
            assertThat(notif.statusCode()).isEqualTo(202);

            HttpResponse<String> templates = postMcp(base, keyA.plaintext(), sessionId,
                    "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"resources/templates/list\"}", "2025-11-25");
            assertThat(templates.statusCode()).isEqualTo(200);
            JsonNode templatesJson = JSON.readTree(templates.body());
            assertThat(templatesJson.path("id").asInt()).isEqualTo(3);
            assertThat(templatesJson.path("result").path("resourceTemplates").isArray()).isTrue();
            assertThat(templatesJson.path("result").path("resourceTemplates")).isEmpty();

            // Key rotation / cross-key session use: returns 404 SESSION_NOT_FOUND (not 401)
            // so clients re-initialize instead of entering OAuth flows and cannot probe other keys' sessions.
            HttpResponse<String> crossKeyPost = postMcp(base, keyB.plaintext(), sessionId,
                    "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\"}", "2025-11-25");
            assertThat(crossKeyPost.statusCode()).isEqualTo(404);
            JsonNode crossJson = JSON.readTree(crossKeyPost.body());
            assertThat(crossJson.path("id").asInt()).isEqualTo(4);
            assertThat(crossJson.path("error").path("data").path("code").asText())
                    .isEqualTo(McpErrors.SESSION_NOT_FOUND);

            HttpResponse<String> crossKeyDelete = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/mcp"))
                            .header("Authorization", "Bearer " + keyB.plaintext())
                            .header("Mcp-Session-Id", sessionId)
                            .DELETE()
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(crossKeyDelete.statusCode()).isEqualTo(404);

            // Key A's session was NOT deleted by Key B's DELETE attempt
            HttpResponse<String> keyAPing = postMcp(base, keyA.plaintext(), sessionId,
                    "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"ping\"}", "2025-11-25");
            assertThat(keyAPing.statusCode()).isEqualTo(200);
        }
    }

    @Test
    void explicitUserAliasOnRegisterIsNotShadowedByOAuthFallback() throws Exception {
        CrabConfig config = CrabConfig.defaults()
                .withListen("127.0.0.1", 0)
                .withAliases(Map.of("/register", "demo.signup"));
        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("alias-register")), config, name -> null);
             CrabHttpServer server = new CrabHttpServer(runtime)) {
            server.start();
            String base = "http://127.0.0.1:" + server.port();

            // Without API key, the capability alias handler runs (401 REST envelope), not OAuth 400 fallback
            HttpResponse<String> resp = HTTP.send(
                    HttpRequest.newBuilder(URI.create(base + "/register"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(resp.statusCode()).isEqualTo(401);
            assertThat(JSON.readTree(resp.body()).path("error").path("code").asText()).isEqualTo("AUTH_FAILED");
        }
    }

    private static HttpResponse<String> postMcp(
            String base, String apiKey, String sessionId, String body, String protocolHeader) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + "/mcp"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream");
        if (apiKey != null) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        if (sessionId != null) {
            builder.header("Mcp-Session-Id", sessionId);
        }
        if (protocolHeader != null) {
            builder.header("MCP-Protocol-Version", protocolHeader);
        }
        builder.POST(HttpRequest.BodyPublishers.ofString(body));
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis = new AtomicLong(1_700_000_000_000L);

        void advance(Duration duration) {
            millis.addAndGet(duration.toMillis());
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }
}
