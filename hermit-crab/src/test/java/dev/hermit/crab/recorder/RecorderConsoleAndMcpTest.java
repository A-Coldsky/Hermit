package dev.hermit.crab.recorder;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.gateway.CrabHttpServer;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.CreatedApiKey;

import static org.assertj.core.api.Assertions.assertThat;

class RecorderConsoleAndMcpTest {
    @TempDir
    Path temp;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void importHarCreateSnapshotDownloadAndReadViaMcpWithStrictGates() throws Exception {
        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("har-flow")), CrabConfig.defaults());
             CrabHttpServer server = new CrabHttpServer(runtime)) {
            server.start();
            String base = "http://127.0.0.1:" + server.port();

            CreatedApiKey fullKey = runtime.apiKeys().create(
                    "full", new ApiKeyScope(Set.of(), Set.of(), false, true, Set.of(), true), Actors.CONSOLE);
            CreatedApiKey narrowKey = runtime.apiKeys().create(
                    "narrow", new ApiKeyScope(Set.of("only_one"), Set.of(), false, false, Set.of(), true), Actors.CONSOLE);

            // Developer mode OFF: status reports devMode=false; mutating endpoints & MCP tools blocked.
            HttpResponse<String> offStatus = consoleGet(base + "/console/api/recorder/status");
            assertThat(offStatus.statusCode()).isEqualTo(200);
            assertThat(ApiJson.tree(offStatus.body()).path("data").path("devMode").asBoolean()).isFalse();

            HttpResponse<String> offImport = consolePostRaw(base + "/console/api/recorder/import-har?name=test.har", "{}");
            assertThat(offImport.statusCode()).isEqualTo(409);

            String offSession = mcpInit(base, fullKey.plaintext());
            JsonNode offTools = mcpCall(base, fullKey.plaintext(), offSession, "tools/list", null);
            assertThat(toolNames(offTools)).doesNotContain("hermit_dev", "hermit_dev__capture_list", "hermit_dev__capture_get");
            JsonNode offDirect = mcpCall(base, fullKey.plaintext(), offSession, "tools/call",
                    Map.of("name", "hermit_dev__capture_list", "arguments", Map.of()));
            assertThat(toolErrorCode(offDirect)).isEqualTo("NOT_FOUND");
            JsonNode offListCall = mcpCall(base, fullKey.plaintext(), offSession, "tools/call",
                    Map.of("name", "call_capability", "arguments", Map.of("name", "hermit_dev__capture_list", "arguments", Map.of())));
            assertThat(offListCall.path("result").path("isError").asBoolean()).isTrue();
            assertThat(toolErrorCode(offListCall)).isEqualTo("NOT_CONFIGURED");

            // Enable developer mode.
            runtime.debug().setEnabled(true, Actors.CONSOLE);

            // Import a raw HAR containing static noise + login redirect + secret cookie + custom secret field.
            String sampleHar = """
                    {
                      "log": {
                        "version": "1.2",
                        "entries": [
                          {
                            "startedDateTime": "2026-11-24T12:00:00Z",
                            "time": 5,
                            "_resourceType": "Image",
                            "request": { "method": "GET", "url": "https://oa.example.com/static/logo.png", "headers": [] },
                            "response": { "status": 200, "statusText": "OK", "headers": [], "content": { "size": 100, "mimeType": "image/png" } }
                          },
                          {
                            "startedDateTime": "2026-11-24T12:00:01Z",
                            "time": 25,
                            "_resourceType": "Document",
                            "request": {
                              "method": "POST",
                              "url": "https://sso.example.com/do-login",
                              "headers": [
                                {"name": "Content-Type", "value": "application/x-www-form-urlencoded"}
                              ],
                              "postData": {
                                "mimeType": "application/x-www-form-urlencoded",
                                "text": "uid=alice&mm=CustomOaPass88!"
                              }
                            },
                            "response": {
                              "status": 302,
                              "statusText": "Found",
                              "headers": [
                                {"name": "Set-Cookie", "value": "OA_SESSION=SECRET_SESS_777; Path=/; HttpOnly"},
                                {"name": "Location", "value": "https://oa.example.com/api/todos?ticket=ST-SECRET-1"}
                              ],
                              "content": { "size": 0, "mimeType": "text/html" }
                            }
                          },
                          {
                            "startedDateTime": "2026-11-24T12:00:02Z",
                            "time": 12,
                            "_resourceType": "XHR",
                            "request": {
                              "method": "GET",
                              "url": "https://oa.example.com/api/todos",
                              "headers": [
                                {"name": "Cookie", "value": "OA_SESSION=SECRET_SESS_777"},
                                {"name": "Authorization", "value": "Bearer LIVE_JWT_TOKEN_999"}
                              ]
                            },
                            "response": {
                              "status": 200,
                              "statusText": "OK",
                              "headers": [
                                {"name": "Content-Type", "value": "application/json"}
                              ],
                              "content": {
                                "size": 58,
                                "mimeType": "application/json",
                                "text": "{\\"items\\":[{\\"id\\":101,\\"title\\":\\"请假审批\\"}],\\"token\\":\\"LIVE_BODY_TOK\\"}"
                              }
                            }
                          }
                        ]
                      }
                    }
                    """;
            HttpResponse<String> imported = consolePostRaw(base + "/console/api/recorder/import-har?name=oa.har", sampleHar);
            assertThat(imported.statusCode()).isEqualTo(200);
            JsonNode importData = ApiJson.tree(imported.body()).path("data");
            assertThat(importData.path("state").asText()).isEqualTo("STOPPED");
            assertThat(importData.path("totalEntries").asInt()).isEqualTo(3);
            assertThat(importData.path("businessEntries").asInt()).isEqualTo(2);

            // Business-only list excludes /static/logo.png.
            HttpResponse<String> entriesResp = consoleGet(base + "/console/api/recorder/entries");
            assertThat(entriesResp.statusCode()).isEqualTo(200);
            JsonNode entries = ApiJson.tree(entriesResp.body()).path("data").path("entries");
            assertThat(entries).hasSize(2);
            List<String> ids = new ArrayList<>();
            entries.forEach(e -> ids.add(e.path("id").asText()));

            // Preview detail already masks wire Cookie & Authorization.
            HttpResponse<String> previewResp = consoleGet(base + "/console/api/recorder/entries/" + ids.get(1));
            assertThat(previewResp.statusCode()).isEqualTo(200);
            assertThat(previewResp.body())
                    .doesNotContain("SECRET_SESS_777")
                    .doesNotContain("LIVE_JWT_TOKEN_999")
                    .contains("OA_SESSION=***")
                    .contains("Bearer ***");

            // Confirm snapshot with extraSecret for custom field 'mm'.
            HttpResponse<String> snapResp = consolePostJson(base + "/console/api/recorder/snapshots", Map.of(
                    "title", "OA 审批流",
                    "entryIds", ids,
                    "extraSecrets", List.of("CustomOaPass88!")));
            assertThat(snapResp.statusCode()).isEqualTo(200);
            JsonNode snapData = ApiJson.tree(snapResp.body()).path("data");
            String captureId = snapData.path("id").asText();
            assertThat(captureId).startsWith("cap_");
            assertThat(snapData.path("entryCount").asInt()).isEqualTo(2);
            assertThat(snapData.path("hasRedirects").asBoolean()).isTrue();
            assertThat(textList(snapData.path("origins"))).containsExactly("https://sso.example.com", "https://oa.example.com");
            assertThat(textList(snapData.path("cookieNames"))).containsExactly("OA_SESSION");

            // Download redacted HAR 1.2 and verify zero leaked secrets.
            HttpResponse<String> harResp = consoleGet(base + "/console/api/recorder/snapshots/" + captureId + "/har");
            assertThat(harResp.statusCode()).isEqualTo(200);
            assertThat(harResp.body())
                    .doesNotContain("SECRET_SESS_777")
                    .doesNotContain("LIVE_JWT_TOKEN_999")
                    .doesNotContain("CustomOaPass88!")
                    .doesNotContain("ST-SECRET-1")
                    .doesNotContain("LIVE_BODY_TOK")
                    .contains("OA_SESSION=***")
                    .contains("请假审批");

            // Full-permission MCP key sees and reads the snapshot cleanly with UNTRUSTED marker.
            String fullSession = mcpInit(base, fullKey.plaintext());
            JsonNode fullSearch = mcpCall(base, fullKey.plaintext(), fullSession, "tools/call",
                    Map.of("name", "search_capabilities", "arguments", Map.of("conch", "hermit_dev")));
            assertThat(fullSearch.path("result").path("structuredContent").path("matches").findValuesAsText("name"))
                    .contains("hermit_dev__capture_list", "hermit_dev__capture_get");

            JsonNode listResult = mcpCall(base, fullKey.plaintext(), fullSession, "tools/call",
                    Map.of("name", "call_capability", "arguments", Map.of("name", "hermit_dev__capture_list", "arguments", Map.of())));
            JsonNode listStruct = listResult.path("result").path("structuredContent");
            assertThat(listStruct.path("total").asInt()).isEqualTo(1);
            assertThat(listStruct.path("untrusted").asBoolean()).isTrue();
            assertThat(listStruct.path("next").asText()).contains("hermit_dev__capture_get").contains("hermit_dev__guide");
            assertThat(listStruct.path("snapshots").get(0).path("captureId").asText()).isEqualTo(captureId);
            assertThat(textList(listStruct.path("snapshots").get(0).path("cookieNames"))).containsExactly("OA_SESSION");

            JsonNode getResult = mcpCall(base, fullKey.plaintext(), fullSession, "tools/call",
                    Map.of("name", "call_capability", "arguments", Map.of(
                            "name", "hermit_dev__capture_get",
                            "arguments", Map.of("captureId", captureId, "indices", List.of(1, 2)))));
            String getJson = ApiJson.write(getResult);
            assertThat(getJson)
                    .doesNotContain("SECRET_SESS_777")
                    .doesNotContain("LIVE_JWT_TOKEN_999")
                    .doesNotContain("CustomOaPass88!")
                    .doesNotContain("ST-SECRET-1")
                    .doesNotContain("LIVE_BODY_TOK")
                    .contains("OA_SESSION=***")
                    .contains("请假审批");
            assertThat(getResult.path("result").has("structuredContent")).isFalse();
            JsonNode getStruct = ApiJson.tree(getResult.path("result").path("content").get(0).path("text").asText());
            assertThat(getStruct.path("untrusted").asBoolean()).isTrue();
            assertThat(getStruct.path("next").asText()).contains("hermit_dev__guide").contains("hermit_dev__validate");

            // Narrow-scoped API key must NOT see or read capture snapshots.
            String narrowSession = mcpInit(base, narrowKey.plaintext());
            JsonNode narrowSearch = mcpCall(base, narrowKey.plaintext(), narrowSession, "tools/call",
                    Map.of("name", "search_capabilities", "arguments", Map.of("conch", "hermit_dev")));
            List<String> narrowDevNames = narrowSearch.path("result").path("structuredContent").path("matches").findValuesAsText("name");
            assertThat(narrowDevNames).contains("hermit_dev__validate");
            assertThat(narrowDevNames).doesNotContain("hermit_dev__capture_list", "hermit_dev__capture_get");
            JsonNode narrowCall = mcpCall(base, narrowKey.plaintext(), narrowSession, "tools/call",
                    Map.of("name", "call_capability", "arguments", Map.of("name", "hermit_dev__capture_list", "arguments", Map.of())));
            assertThat(narrowCall.path("result").path("isError").asBoolean()).isTrue();
            assertThat(toolErrorCode(narrowCall)).isEqualTo("FORBIDDEN");

            // Console recorder routes must reject API Key headers even with X-Hermit-Console: 1.
            HttpResponse<String> bearerBlocked = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/console/api/recorder/status"))
                            .header("X-Hermit-Console", "1")
                            .header("Authorization", "Bearer " + fullKey.plaintext())
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(bearerBlocked.statusCode()).isEqualTo(403);
            HttpResponse<String> keyHeaderBlocked = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/console/api/recorder/start"))
                            .header("X-Hermit-Console", "1")
                            .header("X-Hermit-Key", fullKey.plaintext())
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"mode\":\"launch\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(keyHeaderBlocked.statusCode()).isEqualTo(403);

            // Turning developer mode OFF immediately wipes all snapshots and session buffer.
            runtime.debug().setEnabled(false, Actors.CONSOLE);
            assertThat(runtime.recorder().listSnapshots()).isEmpty();
            runtime.debug().setEnabled(true, Actors.CONSOLE);
            assertThat(runtime.recorder().listSnapshots()).isEmpty();
        }
    }

    @Test
    void capturesRealHeadlessChromeCdpTrafficEndToEnd() throws Exception {
        List<BrowserDetector.DetectedBrowser> browsers = BrowserDetector.detect();
        Assumptions.assumeFalse(browsers.isEmpty(), "No local Chrome/Chromium installed; skipping live CDP test");

        // Local mock OA: /login loads HTML + static logo + triggers form POST -> 302 Set-Cookie -> /api/me JSON.
        HttpServer mockOa = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockOa.createContext("/logo.png", ex -> {
            byte[] png = new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
            ex.getResponseHeaders().add("Content-Type", "image/png");
            ex.sendResponseHeaders(200, png.length);
            ex.getResponseBody().write(png);
            ex.close();
        });
        mockOa.createContext("/login", ex -> {
            String html = """
                    <!doctype html><html><body>
                    <img src="/logo.png">
                    <form id="f" method="POST" action="/do-login">
                      <input type="hidden" name="csrf_token" value="LIVE_CSRF_TOKEN_9876">
                      <input type="text" name="user" value="alice">
                      <input type="password" name="mm" value="LiveChromeSecret42!">
                    </form>
                    <script>setTimeout(() => document.getElementById('f').submit(), 120);</script>
                    </body></html>
                    """;
            byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        mockOa.createContext("/do-login", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Set-Cookie", "OA_LIVE_SID=CHROME_COOKIE_SECRET_555; Path=/; HttpOnly");
            ex.getResponseHeaders().add("Location", "/api/me");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        mockOa.createContext("/api/me", ex -> {
            String cookie = ex.getRequestHeaders().getFirst("Cookie");
            String body = "{\"user\":\"alice\",\"cookieSeen\":" + (cookie != null && cookie.contains("OA_LIVE_SID")) + ",\"access_token\":\"LIVE_API_TOK_333\"}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        mockOa.start();

        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("chrome-cdp")), CrabConfig.defaults());
             CrabHttpServer server = new CrabHttpServer(runtime)) {
            server.start();
            runtime.debug().setEnabled(true, Actors.CONSOLE);
            String base = "http://127.0.0.1:" + server.port();
            String oaBase = "http://127.0.0.1:" + mockOa.getAddress().getPort();
            CreatedApiKey fullKey = runtime.apiKeys().create(
                    "cdp", new ApiKeyScope(Set.of(), Set.of(), false, true, Set.of(), true), Actors.CONSOLE);

            HttpResponse<String> started = consolePostJson(base + "/console/api/recorder/start", Map.of(
                    "mode", "launch",
                    "startUrl", oaBase + "/login",
                    "headless", true));
            assertThat(started.statusCode()).isEqualTo(200);
            assertThat(ApiJson.tree(started.body()).path("data").path("state").asText()).isEqualTo("RECORDING");

            // Wait until real Chrome completes /login -> /do-login (302) -> /api/me (200).
            JsonNode entries = null;
            long deadline = System.currentTimeMillis() + 12_000L;
            while (System.currentTimeMillis() < deadline) {
                HttpResponse<String> resp = consoleGet(base + "/console/api/recorder/entries");
                entries = ApiJson.tree(resp.body()).path("data").path("entries");
                boolean sawMe = false;
                for (JsonNode e : entries) {
                    if ("/api/me".equals(e.path("path").asText()) && e.path("status").asInt() == 200) {
                        sawMe = true;
                        break;
                    }
                }
                if (sawMe) {
                    break;
                }
                Thread.sleep(150);
            }
            assertThat(entries).isNotNull();

            HttpResponse<String> stopped = consolePostJson(base + "/console/api/recorder/stop", Map.of());
            assertThat(stopped.statusCode()).isEqualTo(200);
            assertThat(ApiJson.tree(stopped.body()).path("data").path("state").asText()).isEqualTo("STOPPED");

            HttpResponse<String> businessResp = consoleGet(base + "/console/api/recorder/entries");
            JsonNode businessEntries = ApiJson.tree(businessResp.body()).path("data").path("entries");
            List<String> paths = new ArrayList<>();
            List<String> entryIds = new ArrayList<>();
            for (JsonNode e : businessEntries) {
                paths.add(e.path("path").asText());
                entryIds.add(e.path("id").asText());
            }
            assertThat(paths).containsExactly("/login", "/do-login", "/api/me");

            HttpResponse<String> snapResp = consolePostJson(base + "/console/api/recorder/snapshots", Map.of(
                    "title", "Chrome 实录 OA",
                    "entryIds", entryIds,
                    "extraSecrets", List.of("LiveChromeSecret42!")));
            assertThat(snapResp.statusCode()).isEqualTo(200);
            JsonNode snap = ApiJson.tree(snapResp.body()).path("data");
            String captureId = snap.path("id").asText();
            assertThat(textList(snap.path("cookieNames"))).contains("OA_LIVE_SID");
            assertThat(snap.path("hasRedirects").asBoolean()).isTrue();

            String session = mcpInit(base, fullKey.plaintext());
            JsonNode detail = mcpCall(base, fullKey.plaintext(), session, "tools/call",
                    Map.of("name", "call_capability", "arguments", Map.of(
                            "name", "hermit_dev__capture_get", "arguments", Map.of("captureId", captureId))));
            JsonNode detailEntries = ApiJson.tree(detail.path("result").path("content").get(0).path("text").asText())
                    .path("entries");
            assertThat(detailEntries).hasSize(3);
            // Hop 2 (/do-login 302) owns Set-Cookie, hop 3 (/api/me 200) sends Cookie and gets boolean cookieSeen=true.
            JsonNode meEntry = detailEntries.get(2);
            assertThat(meEntry.path("path").asText()).isEqualTo("/api/me");
            assertThat(meEntry.path("redirectTo").isNull()).isTrue();
            JsonNode meBody = ApiJson.tree(meEntry.path("responseBody").asText());
            assertThat(meBody.path("user").asText()).isEqualTo("alice");
            assertThat(meBody.path("cookieSeen").asBoolean()).isTrue();
            assertThat(meBody.path("access_token").asText()).isEqualTo("***");

            String serialized = ApiJson.write(detail);
            assertThat(serialized)
                    .contains("OA_LIVE_SID=***")
                    .doesNotContain("CHROME_COOKIE_SECRET_555")
                    .doesNotContain("LiveChromeSecret42!")
                    .doesNotContain("LIVE_CSRF_TOKEN_9876")
                    .doesNotContain("LIVE_API_TOK_333");
        } finally {
            mockOa.stop(0);
        }
    }

    @Test
    void attachesToExistingLocalDebuggingChromeWithoutKillingIt() throws Exception {
        List<BrowserDetector.DetectedBrowser> browsers = BrowserDetector.detect();
        Assumptions.assumeFalse(browsers.isEmpty(), "No local Chrome/Chromium installed; skipping live attach CDP test");

        HttpServer mockSite = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockSite.createContext("/ping", ex -> {
            byte[] bytes = "{\"ok\":true,\"service\":\"attach-demo\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        mockSite.start();

        Path externalProfile = temp.resolve("external-chrome-profile");
        try (BrowserLauncher.LaunchedBrowser externalChrome = BrowserLauncher.launch(
                Path.of(browsers.get(0).path()), externalProfile, "about:blank", true);
             CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("chrome-attach")), CrabConfig.defaults());
             CrabHttpServer server = new CrabHttpServer(runtime)) {
            server.start();
            runtime.debug().setEnabled(true, Actors.CONSOLE);
            String base = "http://127.0.0.1:" + server.port();
            String debugHttpEndpoint = "http://127.0.0.1:" + externalChrome.wsUri().getPort();
            String pingUrl = "http://127.0.0.1:" + mockSite.getAddress().getPort() + "/ping";

            HttpResponse<String> started = consolePostJson(base + "/console/api/recorder/start", Map.of(
                    "mode", "attach",
                    "debugEndpoint", debugHttpEndpoint,
                    "startUrl", pingUrl));
            assertThat(started.statusCode()).isEqualTo(200);
            assertThat(ApiJson.tree(started.body()).path("data").path("source").asText()).isEqualTo("chrome_attach");

            long deadline = System.currentTimeMillis() + 10_000L;
            boolean sawPing = false;
            while (System.currentTimeMillis() < deadline) {
                HttpResponse<String> resp = consoleGet(base + "/console/api/recorder/entries");
                for (JsonNode e : ApiJson.tree(resp.body()).path("data").path("entries")) {
                    if ("/ping".equals(e.path("path").asText()) && e.path("status").asInt() == 200) {
                        sawPing = true;
                        break;
                    }
                }
                if (sawPing) {
                    break;
                }
                Thread.sleep(150);
            }
            assertThat(sawPing).isTrue();

            HttpResponse<String> stopped = consolePostJson(base + "/console/api/recorder/stop", Map.of());
            assertThat(stopped.statusCode()).isEqualTo(200);
            // Stopping attach mode must NOT terminate the user's external Chrome process.
            assertThat(externalChrome.isAlive()).isTrue();
        } finally {
            mockSite.stop(0);
        }
    }

    @Test
    void capturesPopupsBlankLinksFormPostCrossOriginIframeAndCoopNavigationInRealChrome() throws Exception {
        List<BrowserDetector.DetectedBrowser> browsers = BrowserDetector.detect();
        Assumptions.assumeFalse(browsers.isEmpty(), "No local Chrome/Chromium installed; skipping live popup/OOPIF CDP test");

        HttpServer originA = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer originB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int portA = originA.getAddress().getPort();
        int portB = originB.getAddress().getPort();
        // 127.0.0.1 and localhost are distinct origins so Chrome creates real OOPIF iframes & cross-origin COOP swaps.
        String hostB = "http://localhost:" + portB;

        originA.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            if ("/".equals(path)) {
                String html = """
                        <!doctype html><html><body>
                        <iframe src="%1$s/iframe"></iframe>
                        <a id="l1" href="%1$s/blank-opener" target="_blank">opener</a>
                        <a id="l2" href="%1$s/blank-noopener" target="_blank" rel="noopener">noopener</a>
                        <form id="f1" method="POST" action="%1$s/form-post" target="_blank">
                          <input name="ticket" value="sso_ticket_1"/>
                        </form>
                        <script>
                          setTimeout(() => {
                            const w = window.open("%1$s/popup", "_blank");
                            fetch('/opened?ok=' + (w ? '1' : '0'));
                            document.getElementById('l1').click();
                            document.getElementById('l2').click();
                            document.getElementById('f1').submit();
                            setTimeout(() => { location.href = "%1$s/coop-jump"; }, 250);
                          }, 150);
                        </script>
                        </body></html>
                        """.formatted(hostB);
                byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
                ex.getResponseHeaders().add("Cross-Origin-Opener-Policy", "same-origin");
                ex.sendResponseHeaders(200, bytes.length);
                ex.getResponseBody().write(bytes);
                ex.close();
                return;
            }
            byte[] ok = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, ok.length);
            ex.getResponseBody().write(ok);
            ex.close();
        });

        originB.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getRequestBody().readAllBytes();
            }
            if ("/iframe".equals(path) || "/popup".equals(path) || "/blank-opener".equals(path)
                    || "/blank-noopener".equals(path) || "/form-post".equals(path) || "/coop-jump".equals(path)) {
                String apiPath = "/coop-jump".equals(path) ? "/after-coop-api" : path + "-api";
                String html = "<!doctype html><script>fetch('" + apiPath + "')</script>ok";
                byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
                if ("/coop-jump".equals(path)) {
                    ex.getResponseHeaders().add("Cross-Origin-Opener-Policy", "same-origin");
                }
                ex.sendResponseHeaders(200, bytes.length);
                ex.getResponseBody().write(bytes);
                ex.close();
                return;
            }
            byte[] ok = ("{\"path\":\"" + path + "\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, ok.length);
            ex.getResponseBody().write(ok);
            ex.close();
        });

        originA.start();
        originB.start();
        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("chrome-popups-oopif")), CrabConfig.defaults());
             CrabHttpServer server = new CrabHttpServer(runtime)) {
            server.start();
            runtime.debug().setEnabled(true, Actors.CONSOLE);
            String base = "http://127.0.0.1:" + server.port();

            HttpResponse<String> started = consolePostJson(base + "/console/api/recorder/start", Map.of(
                    "mode", "launch",
                    "startUrl", "http://127.0.0.1:" + portA + "/",
                    "headless", true,
                    "ignoreCertErrors", true));
            assertThat(started.statusCode()).isEqualTo(200);

            Set<String> expectedPaths = Set.of(
                    "/opened",
                    "/popup", "/popup-api",
                    "/blank-opener", "/blank-opener-api",
                    "/blank-noopener", "/blank-noopener-api",
                    "/form-post", "/form-post-api",
                    "/iframe", "/iframe-api",
                    "/coop-jump", "/after-coop-api");
            Set<String> seenPaths = new java.util.HashSet<>();
            boolean popupSucceeded = false;

            long deadline = System.currentTimeMillis() + 15_000L;
            while (System.currentTimeMillis() < deadline) {
                HttpResponse<String> resp = consoleGet(base + "/console/api/recorder/entries");
                seenPaths.clear();
                for (JsonNode e : ApiJson.tree(resp.body()).path("data").path("entries")) {
                    String p = e.path("path").asText();
                    seenPaths.add(p);
                    if ("/opened".equals(p) && e.path("url").asText().contains("ok=1")) {
                        popupSucceeded = true;
                    }
                }
                if (popupSucceeded && seenPaths.containsAll(expectedPaths)) {
                    break;
                }
                Thread.sleep(150);
            }

            HttpResponse<String> stopped = consolePostJson(base + "/console/api/recorder/stop", Map.of());
            assertThat(stopped.statusCode()).isEqualTo(200);
            assertThat(popupSucceeded)
                    .as("async window.open() must not be blocked or stalled during recording")
                    .isTrue();
            assertThat(seenPaths)
                    .as("all popup, target=_blank, form POST, cross-origin OOPIF iframe, and COOP requests must be captured")
                    .containsAll(expectedPaths);
        } finally {
            originA.stop(0);
            originB.stop(0);
        }
    }

    @Test
    void paginationFilteringConfigurableLimitAndIndependentStaticQuotaWorkEndToEnd() throws Exception {
        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("recorder-page")), CrabConfig.defaults());
             CrabHttpServer server = new CrabHttpServer(runtime)) {
            server.start();
            runtime.debug().setEnabled(true, Actors.CONSOLE);
            String base = "http://127.0.0.1:" + server.port();

            // 越界上限校验（100..5000）
            assertThat(consolePostJson(base + "/console/api/recorder/start", Map.of("mode", "launch", "maxEntries", 99))
                    .statusCode()).isEqualTo(400);
            assertThat(consolePostJson(base + "/console/api/recorder/start", Map.of("mode", "launch", "maxEntries", 5001))
                    .statusCode()).isEqualTo(400);
            assertThat(consolePostRaw(base + "/console/api/recorder/import-har?name=x.har&maxEntries=99", "{}")
                    .statusCode()).isEqualTo(400);
            assertThat(consolePostRaw(base + "/console/api/recorder/import-har?name=x.har&maxEntries=5001", "{}")
                    .statusCode()).isEqualTo(400);

            // 构造包含 60 条静态资源 + 110 条业务请求（分布在 2 个 origin）的 HAR，按 maxEntries=100 导入
            StringBuilder entriesJson = new StringBuilder();
            for (int i = 1; i <= 60; i++) {
                if (entriesJson.length() > 0) {
                    entriesJson.append(',');
                }
                entriesJson.append("""
                        {
                          "startedDateTime": "2026-12-09T08:00:00Z",
                          "time": 2,
                          "_resourceType": "Image",
                          "request": { "method": "GET", "url": "https://oa.example.com/static/icon-%d.png", "headers": [] },
                          "response": { "status": 200, "statusText": "OK", "headers": [], "content": { "size": 10, "mimeType": "image/png" } }
                        }
                        """.formatted(i));
            }
            for (int i = 1; i <= 110; i++) {
                entriesJson.append(',');
                String host = (i <= 70) ? "https://oa.example.com" : "https://sso.example.com";
                String method = (i % 10 == 0) ? "POST" : "GET";
                entriesJson.append("""
                        {
                          "startedDateTime": "2026-12-09T08:01:00Z",
                          "time": 10,
                          "_resourceType": "XHR",
                          "request": { "method": "%s", "url": "%s/api/item-%03d?token=RAW_SECRET_TOKEN_%d", "headers": [] },
                          "response": { "status": 200, "statusText": "OK", "headers": [{"name":"Content-Type","value":"application/json"}], "content": { "size": 20, "mimeType": "application/json", "text": "{\\"ok\\":true}" } }
                        }
                        """.formatted(method, host, i, i));
            }
            String bigHar = "{\"log\":{\"version\":\"1.2\",\"entries\":[" + entriesJson + "]}}";

            HttpResponse<String> imported = consolePostRaw(
                    base + "/console/api/recorder/import-har?name=big.har&maxEntries=100", bigHar);
            assertThat(imported.statusCode()).as(imported.body()).isEqualTo(200);
            JsonNode status = ApiJson.tree(imported.body()).path("data");
            // 静态资源不挤占 100 条业务请求额度：60 条静态 + 100 条业务保留，仅丢弃超出上限的 10 条业务请求
            assertThat(status.path("maxEntries").asInt()).isEqualTo(100);
            assertThat(status.path("businessEntries").asInt()).isEqualTo(100);
            assertThat(status.path("totalEntries").asInt()).isEqualTo(160);
            assertThat(status.path("droppedEntries").asInt()).isEqualTo(10);

            // 服务端分页：默认第 1 页每页 50 条，返回聚合 origins 与 total
            JsonNode defaultPage = ApiJson.tree(consoleGet(base + "/console/api/recorder/entries").body()).path("data");
            assertThat(defaultPage.path("entries")).hasSize(50);
            assertThat(defaultPage.path("total").asInt()).isEqualTo(100);
            assertThat(defaultPage.path("totalBeforeFilter").asInt()).isEqualTo(100);
            assertThat(defaultPage.path("page").asInt()).isEqualTo(1);
            assertThat(defaultPage.path("pageSize").asInt()).isEqualTo(50);
            assertThat(defaultPage.path("origins")).hasSize(2);
            assertThat(defaultPage.path("origins").get(0).path("origin").asText()).isEqualTo("https://oa.example.com");
            assertThat(defaultPage.path("origins").get(0).path("count").asInt()).isEqualTo(70);
            assertThat(defaultPage.path("origins").get(1).path("origin").asText()).isEqualTo("https://sso.example.com");
            assertThat(defaultPage.path("origins").get(1).path("count").asInt()).isEqualTo(30);
            assertThat(defaultPage.path("entries").get(0).path("url").asText()).doesNotContain("RAW_SECRET_TOKEN_1");

            // 第 5 页每页 20 条
            JsonNode page5 = ApiJson.tree(consoleGet(base + "/console/api/recorder/entries?page=5&pageSize=20").body()).path("data");
            assertThat(page5.path("entries")).hasSize(20);
            assertThat(page5.path("entries").get(0).path("index").asInt()).isEqualTo(81);
            assertThat(page5.path("entries").get(19).path("index").asInt()).isEqualTo(100);

            // 越界页码校验与超出范围页返回空列表
            assertThat(consoleGet(base + "/console/api/recorder/entries?page=0").statusCode()).isEqualTo(400);
            assertThat(consoleGet(base + "/console/api/recorder/entries?pageSize=201").statusCode()).isEqualTo(400);
            JsonNode emptyPage = ApiJson.tree(consoleGet(base + "/console/api/recorder/entries?page=6&pageSize=20").body()).path("data");
            assertThat(emptyPage.path("entries")).isEmpty();
            assertThat(emptyPage.path("total").asInt()).isEqualTo(100);

            // 按站点与关键词服务端筛选；搜索未脱敏密钥原文不得命中
            JsonNode ssoOnly = ApiJson.tree(consoleGet(
                    base + "/console/api/recorder/entries?origin=https%3A%2F%2Fsso.example.com&q=POST&page=1&pageSize=20").body())
                    .path("data");
            assertThat(ssoOnly.path("total").asInt()).isEqualTo(3);
            assertThat(ssoOnly.path("entries")).hasSize(3);
            assertThat(ssoOnly.path("totalBeforeFilter").asInt()).isEqualTo(100);
            assertThat(ssoOnly.path("origins")).hasSize(2);

            JsonNode secretSearch = ApiJson.tree(consoleGet(
                    base + "/console/api/recorder/entries?q=RAW_SECRET_TOKEN_1").body()).path("data");
            assertThat(secretSearch.path("total").asInt()).isEqualTo(0);

            // 轻量 IDs 接口支持跨页全选（含筛选）
            JsonNode allBusinessIds = ApiJson.tree(consoleGet(base + "/console/api/recorder/entries/ids").body()).path("data");
            assertThat(allBusinessIds.path("total").asInt()).isEqualTo(100);
            assertThat(allBusinessIds.path("ids")).hasSize(100);

            JsonNode ssoIds = ApiJson.tree(consoleGet(
                    base + "/console/api/recorder/entries/ids?origin=https%3A%2F%2Fsso.example.com").body()).path("data");
            assertThat(ssoIds.path("total").asInt()).isEqualTo(30);
            assertThat(ssoIds.path("ids")).hasSize(30);

            // 开启 includeStatic 可查全部 160 条
            JsonNode withStatic = ApiJson.tree(consoleGet(
                    base + "/console/api/recorder/entries?includeStatic=1&page=1&pageSize=20").body()).path("data");
            assertThat(withStatic.path("total").asInt()).isEqualTo(160);
            assertThat(withStatic.path("entries")).hasSize(20);
        }
    }

    @Test
    void redactionPreviewAndSelectiveUnmaskFlowEnforcesRedlinesAndRejectsApiKey() throws Exception {
        String har = """
                {
                  "log": {
                    "version": "1.2",
                    "entries": [
                      {
                        "startedDateTime": "2026-12-14T10:00:00Z",
                        "time": 18,
                        "request": {
                          "method": "POST",
                          "url": "https://oa.example/api/workorder/query?code=DEPT01&st=OPEN",
                          "headers": [
                            {"name": "Cookie", "value": "SID=LIVE_SESSION_999"},
                            {"name": "Content-Type", "value": "application/json"}
                          ],
                          "postData": {
                            "mimeType": "application/json",
                            "text": "{\\"code\\":\\"LEAVE_FLOW\\",\\"password\\":\\"USER_RAW_PWD\\"}"
                          }
                        },
                        "response": {
                          "status": 200,
                          "statusText": "OK",
                          "headers": [{"name": "Content-Type", "value": "application/json"}],
                          "content": {
                            "size": 120,
                            "mimeType": "application/json",
                            "text": "{\\"code\\":0,\\"ticket\\":{\\"id\\":42,\\"title\\":\\"年假申请\\",\\"password\\":\\"NESTED_PWD\\"}}"
                          }
                        }
                      }
                    ]
                  }
                }
                """;

        try (CrabRuntime runtime = CrabRuntime.open(new CrabPaths(temp.resolve("selective-unmask")), CrabConfig.defaults());
             CrabHttpServer server = new CrabHttpServer(runtime)) {
            server.start();
            runtime.debug().setEnabled(true, Actors.CONSOLE);
            String base = "http://127.0.0.1:" + server.port();
            CreatedApiKey devKey = runtime.apiKeys().create(
                    "dev", new ApiKeyScope(Set.of(), Set.of(), false, true, Set.of(), true), Actors.CONSOLE);

            HttpResponse<String> imported = consolePostRaw(base + "/console/api/recorder/import-har?name=workorder.har", har);
            assertThat(imported.statusCode()).isEqualTo(200);
            JsonNode entries = ApiJson.tree(consoleGet(base + "/console/api/recorder/entries").body())
                    .path("data").path("entries");
            assertThat(entries).hasSize(1);
            String entryId = entries.get(0).path("id").asText();

            // 1. API Key 禁止调用 redaction-preview
            HttpResponse<String> apiKeyForbidden = http.send(HttpRequest.newBuilder(
                            URI.create(base + "/console/api/recorder/redaction-preview"))
                    .header("X-Hermit-Console", "1")
                    .header("Authorization", "Bearer " + devKey.plaintext())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            ApiJson.write(Map.of("entryIds", List.of(entryId))), StandardCharsets.UTF_8))
                    .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(apiKeyForbidden.statusCode()).isEqualTo(403);

            // 2. 控制台预览命中脱敏字段（区分可调整项与强制红线）
            HttpResponse<String> previewResp = consolePostJson(
                    base + "/console/api/recorder/redaction-preview", Map.of("entryIds", List.of(entryId)));
            assertThat(previewResp.statusCode()).isEqualTo(200);
            JsonNode preview = ApiJson.tree(previewResp.body()).path("data");
            assertThat(preview.path("entryCount").asInt()).isEqualTo(1);
            assertThat(preview.path("toggleableCount").asInt()).isEqualTo(3); // code, st, ticket
            assertThat(preview.path("mandatoryCount").asInt()).isGreaterThanOrEqualTo(2); // Cookie, password
            List<String> toggleableKeys = new ArrayList<>();
            List<String> mandatoryKeys = new ArrayList<>();
            for (JsonNode field : preview.path("fields")) {
                if (field.path("mandatory").asBoolean()) {
                    mandatoryKeys.add(field.path("normalizedKey").asText());
                } else {
                    toggleableKeys.add(field.path("normalizedKey").asText());
                }
            }
            assertThat(toggleableKeys).containsExactlyInAnyOrder("code", "st", "ticket");
            assertThat(mandatoryKeys).contains("password", "header:cookie");

            // 3. 单条详情默认脱敏，带 unmaskKeys 时实时放行业务字段但守住红线
            JsonNode defaultDetail = ApiJson.tree(consoleGet(base + "/console/api/recorder/entries/" + entryId).body())
                    .path("data");
            assertThat(defaultDetail.path("url").asText()).contains("code=***").contains("st=***");
            assertThat(defaultDetail.path("responseBody").asText()).contains("\"id\":\"***\"").doesNotContain("年假申请");
            assertThat(defaultDetail.path("redactionFields")).isNotEmpty();

            JsonNode unmaskedDetail = ApiJson.tree(consoleGet(
                    base + "/console/api/recorder/entries/" + entryId + "?unmaskKeys=ticket,code,password").body())
                    .path("data");
            assertThat(unmaskedDetail.path("url").asText()).contains("code=DEPT01").contains("st=***");
            assertThat(unmaskedDetail.path("responseBody").asText())
                    .contains("\"id\":42")
                    .contains("\"title\":\"年假申请\"")
                    .contains("\"password\":\"***\"")
                    .doesNotContain("NESTED_PWD");
            assertThat(unmaskedDetail.path("requestBody").asText())
                    .contains("\"code\":\"LEAVE_FLOW\"")
                    .contains("\"password\":\"***\"")
                    .doesNotContain("USER_RAW_PWD");
            assertThat(textList(unmaskedDetail.path("unmaskedKeys"))).containsExactlyInAnyOrder("ticket", "code");

            // 4. 创建快照时试图放行强红线 password 返回 400
            HttpResponse<String> badSnap = consolePostJson(base + "/console/api/recorder/snapshots", Map.of(
                    "entryIds", List.of(entryId),
                    "unmaskKeys", List.of("ticket", "password")));
            assertThat(badSnap.statusCode()).isEqualTo(400);
            assertThat(badSnap.body()).contains("强制脱敏红线");

            // 5. 创建快照放行 ticket + code，同时额外脱敏词覆盖业务文本；MCP 读取生效且红线绝不泄露
            HttpResponse<String> okSnap = consolePostJson(base + "/console/api/recorder/snapshots", Map.of(
                    "title", "工单放行测试",
                    "entryIds", List.of(entryId),
                    "unmaskKeys", List.of("ticket", "code"),
                    "extraSecrets", List.of("年假申请")));
            assertThat(okSnap.statusCode()).isEqualTo(200);
            JsonNode snapData = ApiJson.tree(okSnap.body()).path("data");
            String captureId = snapData.path("id").asText();
            assertThat(textList(snapData.path("unmaskedKeys"))).containsExactlyInAnyOrder("ticket", "code");

            String session = mcpInit(base, devKey.plaintext());
            JsonNode mcpDetail = mcpCall(base, devKey.plaintext(), session, "tools/call",
                    Map.of("name", "call_capability", "arguments", Map.of(
                            "name", "hermit_dev__capture_get", "arguments", Map.of("captureId", captureId))));
            String payloadText = mcpDetail.path("result").path("content").get(0).path("text").asText();
            assertThat(payloadText)
                    .contains("code=DEPT01")
                    .contains("LEAVE_FLOW")
                    .contains("42")
                    .contains("SID=***")
                    .doesNotContain("LIVE_SESSION_999")
                    .doesNotContain("USER_RAW_PWD")
                    .doesNotContain("NESTED_PWD")
                    .doesNotContain("年假申请");
        }
    }

    private HttpResponse<String> consoleGet(String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url))
                .header("X-Hermit-Console", "1")
                .GET()
                .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> consolePostJson(String url, Map<String, Object> body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url))
                .header("X-Hermit-Console", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(ApiJson.write(body), StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> consolePostRaw(String url, String raw) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url))
                .header("X-Hermit-Console", "1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(raw, StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String mcpInit(String base, String key) throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}
                """;
        HttpResponse<String> resp = http.send(HttpRequest.newBuilder(URI.create(base + "/mcp"))
                .header("Authorization", "Bearer " + key)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).isEqualTo(200);
        return resp.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    private JsonNode mcpCall(String base, String key, String session, String method, Map<String, Object> params) throws Exception {
        Map<String, Object> payload = params == null
                ? Map.of("jsonrpc", "2.0", "id", 2, "method", method)
                : Map.of("jsonrpc", "2.0", "id", 2, "method", method, "params", params);
        HttpResponse<String> resp = http.send(HttpRequest.newBuilder(URI.create(base + "/mcp"))
                .header("Authorization", "Bearer " + key)
                .header("Mcp-Session-Id", session)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(ApiJson.write(payload), StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).isEqualTo(200);
        return ApiJson.tree(resp.body());
    }

    private static String toolErrorCode(JsonNode call) {
        JsonNode structured = call.path("result").path("structuredContent");
        if (structured.has("error")) {
            return structured.path("error").path("code").asText("");
        }
        String text = call.path("result").path("content").path(0).path("text").asText("");
        if (!text.isBlank()) {
            try {
                return ApiJson.tree(text).path("error").path("code").asText("");
            } catch (RuntimeException ignored) {
                return "";
            }
        }
        return "";
    }

    private static List<String> toolNames(JsonNode listResp) {
        List<String> names = new ArrayList<>();
        for (JsonNode tool : listResp.path("result").path("tools")) {
            names.add(tool.path("name").asText());
        }
        return names;
    }

    private static List<String> textList(JsonNode array) {
        List<String> out = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode item : array) {
                out.add(item.asText());
            }
        }
        return out;
    }
}
