package dev.hermit.crab.recorder;

import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import dev.hermit.crab.runtime.ApiJson;

import static org.assertj.core.api.Assertions.assertThat;

class CaptureRedactorTest {

    @Test
    void redactsHeadersCookiesUrlFormJsonMultipartHtmlAndExtraSecrets() {
        String customPass = "MyOaPass#88";
        String gbkEncoded = URLEncoder.encode(customPass, Charset.forName("GBK"));
        RecordedEntry raw = new RecordedEntry(
                "e1",
                1,
                Instant.parse("2026-11-24T12:00:00Z"),
                42L,
                "POST",
                "https://sso.corp.local/auth;jsessionid=RAW_SID_123?ticket=ST-98765&user=alice&custom=" + gbkEncoded,
                "https://sso.corp.local",
                "/auth;jsessionid=RAW_SID_123",
                "XHR",
                false,
                302,
                "Found",
                "application/json; charset=utf-8",
                "https://oa.corp.local/cb?code=OAUTH_CODE_555&state=ok",
                false,
                null,
                128L,
                null,
                List.of(
                        new RecordedEntry.HeaderPair("Cookie", "JSESSIONID=LIVE_SESS_999; CASTGC=TGT_SECRET_111"),
                        new RecordedEntry.HeaderPair("Authorization", "Bearer eyJhbGciOiJIUzI1NiJ9.secret.sig"),
                        new RecordedEntry.HeaderPair("X-CSRF-Token", "csrf_live_value"),
                        new RecordedEntry.HeaderPair("Content-Type", "application/x-www-form-urlencoded"),
                        new RecordedEntry.HeaderPair("User-Agent", "Chrome")),
                "username=alice&password=PlainPassword123&mm=" + gbkEncoded + "&keep=hello",
                false,
                List.of(
                        new RecordedEntry.HeaderPair("Set-Cookie", "JSESSIONID=NEW_COOKIE_VAL; Path=/; HttpOnly; Secure"),
                        new RecordedEntry.HeaderPair("Location", "https://oa.corp.local/cb?code=OAUTH_CODE_555&state=ok"),
                        new RecordedEntry.HeaderPair("Content-Type", "application/json")),
                "{\"user\":\"alice\",\"access_token\":\"LIVE_ACCESS_777\",\"note\":\"echo " + customPass + "\"}",
                false);

        RecordedEntry redacted = CaptureRedactor.redactEntry(raw, 1, Set.of(customPass), 4096);

        // URL path session param, sensitive query param, and extraSecret GBK encoding all masked.
        assertThat(redacted.url())
                .contains(";jsessionid=***")
                .contains("ticket=***")
                .contains("user=alice")
                .doesNotContain("RAW_SID_123")
                .doesNotContain("ST-98765")
                .doesNotContain(gbkEncoded)
                .doesNotContain(customPass);
        assertThat(redacted.redirectTo())
                .contains("code=***")
                .contains("state=ok")
                .doesNotContain("OAUTH_CODE_555");

        // Cookie / Set-Cookie keep names and attributes while masking live values.
        assertThat(header(redacted.requestHeaders(), "Cookie"))
                .isEqualTo("JSESSIONID=***; CASTGC=***");
        assertThat(header(redacted.requestHeaders(), "Authorization"))
                .isEqualTo("Bearer ***");
        assertThat(header(redacted.requestHeaders(), "X-CSRF-Token"))
                .isEqualTo("***");
        assertThat(header(redacted.responseHeaders(), "Set-Cookie"))
                .isEqualTo("JSESSIONID=***; Path=/; HttpOnly; Secure");

        // Cookie name extraction works on redacted entries without ever leaking values.
        assertThat(CaptureRedactor.extractCookieNames(List.of(redacted)))
                .containsExactly("JSESSIONID", "CASTGC");
        assertThat(CaptureRedactor.extractOrigins(List.of(redacted)))
                .containsExactly("https://sso.corp.local", "https://oa.corp.local");

        // Form request body redacts standard password key AND custom field via extraSecrets.
        assertThat(redacted.requestBody())
                .contains("username=alice")
                .contains("password=***")
                .contains("keep=hello")
                .doesNotContain("PlainPassword123")
                .doesNotContain(gbkEncoded)
                .doesNotContain(customPass);

        // JSON response body keeps keys and non-sensitive fields while masking token + extraSecret.
        JsonNode respJson = ApiJson.tree(redacted.responseBody());
        assertThat(respJson.path("user").asText()).isEqualTo("alice");
        assertThat(respJson.path("access_token").asText()).isEqualTo("***");
        assertThat(respJson.path("note").asText()).doesNotContain(customPass).contains("***");
    }

    @Test
    void redactsHtmlHiddenSensitiveInputsAndMultipartUploads() {
        RecordedEntry htmlEntry = new RecordedEntry(
                "e2", 1, Instant.EPOCH, 10L, "GET", "https://oa.corp.local/login",
                "https://oa.corp.local", "/login", "Document", false, 200, "OK", "text/html",
                null, false, null, 200L, null, List.of(), null, false, List.of(),
                "<form><input type=\"hidden\" name=\"csrf_token\" value=\"CSRF-SECRET-888\">"
                        + "<input type=\"text\" name=\"dept\" value=\"finance\"></form>",
                false);
        RecordedEntry cleanHtml = CaptureRedactor.redactEntry(htmlEntry, 1, Set.of(), 4096);
        assertThat(cleanHtml.responseBody())
                .contains("name=\"csrf_token\" value=\"***\"")
                .contains("name=\"dept\" value=\"finance\"")
                .doesNotContain("CSRF-SECRET-888");

        String multipart = "--BOUND\r\n"
                + "Content-Disposition: form-data; name=\"password\"\r\n\r\n"
                + "TopSecretPwd\r\n"
                + "--BOUND\r\n"
                + "Content-Disposition: form-data; name=\"attachment\"; filename=\"report.pdf\"\r\n"
                + "Content-Type: application/pdf\r\n\r\n"
                + "%PDF-1.7-RAW-BYTES\r\n"
                + "--BOUND--\r\n";
        RecordedEntry uploadEntry = new RecordedEntry(
                "e3", 1, Instant.EPOCH, 10L, "POST", "https://oa.corp.local/upload",
                "https://oa.corp.local", "/upload", "Fetch", false, 200, "OK", "application/json",
                null, false, null, 20L, null,
                List.of(new RecordedEntry.HeaderPair("Content-Type", "multipart/form-data; boundary=BOUND")),
                multipart, false, List.of(), "{\"ok\":true}", false);
        RecordedEntry cleanUpload = CaptureRedactor.redactEntry(uploadEntry, 1, Set.of(), 4096);
        assertThat(cleanUpload.requestBody())
                .contains("name=\"password\"")
                .contains("filename=\"report.pdf\"")
                .contains("[BINARY FILE CONTENT OMITTED")
                .doesNotContain("TopSecretPwd")
                .doesNotContain("%PDF-1.7-RAW-BYTES");
    }

    @Test
    void classifiesStaticAssetsAndRoundTripsHarSafely() {
        assertThat(CaptureRedactor.isStaticAsset("GET", 200, "Image", "https://oa.local/logo.png", "image/png")).isTrue();
        assertThat(CaptureRedactor.isStaticAsset("GET", 200, "Image", "https://oa.local/sso/captcha.jpg?t=1", "image/jpeg")).isFalse();
        assertThat(CaptureRedactor.isStaticAsset("GET", 200, "Image", "https://oa.local/kaptcha", "image/png")).isFalse();
        assertThat(CaptureRedactor.isStaticAsset("GET", 200, "Image", "https://oa.local/verifyCode?r=9", "image/gif")).isFalse();
        assertThat(CaptureRedactor.isStaticAsset("GET", 200, "Script", "https://oa.local/captcha-sdk.js", "application/javascript")).isTrue();
        assertThat(CaptureRedactor.isStaticAsset("GET", 200, "Stylesheet", "https://oa.local/captcha.css", "text/css")).isTrue();
        assertThat(CaptureRedactor.isStaticAsset("GET", 200, "Stylesheet", "https://oa.local/app.css", "text/css")).isTrue();
        assertThat(CaptureRedactor.isStaticAsset("GET", 200, "Script", "https://oa.local/app.js", "application/javascript")).isTrue();
        assertThat(CaptureRedactor.isStaticAsset("POST", 200, "XHR", "https://oa.local/api/login", "application/json")).isFalse();
        assertThat(CaptureRedactor.isStaticAsset("GET", 302, "Document", "https://oa.local/sso", "")).isFalse();
        assertThat(CaptureRedactor.isBinaryContent("application/pdf", "attachment; filename=\"a.pdf\"")).isTrue();
        assertThat(CaptureRedactor.isBinaryContent("application/json; charset=utf-8", null)).isFalse();

        String rawHar = """
                {
                  "log": {
                    "version": "1.2",
                    "entries": [
                      {
                        "startedDateTime": "2026-11-24T12:00:00Z",
                        "time": 18,
                        "_resourceType": "XHR",
                        "request": {
                          "method": "POST",
                          "url": "https://oa.corp.local/api/login",
                          "headers": [
                            {"name": "Cookie", "value": "SID=RAW_HAR_COOKIE"},
                            {"name": "Authorization", "value": "Bearer RAW_HAR_BEARER"},
                            {"name": "Content-Type", "value": "application/json"}
                          ],
                          "postData": {
                            "mimeType": "application/json",
                            "text": "{\\"user\\":\\"bob\\",\\"password\\":\\"HarSecret99\\",\\"code\\":\\"654321\\"}"
                          }
                        },
                        "response": {
                          "status": 200,
                          "statusText": "OK",
                          "headers": [
                            {"name": "Set-Cookie", "value": "OA_TOKEN=LIVE_OA_TOKEN; Path=/; HttpOnly"}
                          ],
                          "content": {
                            "size": 44,
                            "mimeType": "application/json",
                            "text": "{\\"code\\":0,\\"ok\\":true,\\"token\\":\\"LIVE_RESP_TOK\\"}"
                          }
                        }
                      }
                    ]
                  }
                }
                """;
        List<RecordedEntry> parsed = HarImporter.parse(rawHar.getBytes(StandardCharsets.UTF_8), 100);
        assertThat(parsed).hasSize(1);
        // Wire headers scrubbed immediately during HAR import!
        assertThat(header(parsed.get(0).requestHeaders(), "Cookie")).isEqualTo("SID=***");
        assertThat(header(parsed.get(0).requestHeaders(), "Authorization")).isEqualTo("Bearer ***");
        assertThat(header(parsed.get(0).responseHeaders(), "Set-Cookie")).isEqualTo("OA_TOKEN=***; Path=/; HttpOnly");

        RecordedEntry redacted = CaptureRedactor.redactEntry(parsed.get(0), 1, Set.of(), 4096);
        assertThat(redacted.requestBody()).contains("\"code\":\"***\"").doesNotContain("654321");
        assertThat(redacted.responseBody()).contains("\"code\":0");
        CaptureSnapshot snap = new CaptureSnapshot(
                "cap_12345678", "Test", Instant.parse("2026-11-24T12:00:00Z"), "har_import",
                CaptureRedactor.extractOrigins(List.of(redacted)),
                CaptureRedactor.extractCookieNames(List.of(redacted)),
                false, false, List.of(redacted));
        String exportedHar = new String(HarWriter.write(snap), StandardCharsets.UTF_8);
        assertThat(exportedHar)
                .doesNotContain("RAW_HAR_COOKIE")
                .doesNotContain("RAW_HAR_BEARER")
                .doesNotContain("HarSecret99")
                .doesNotContain("654321")
                .doesNotContain("LIVE_OA_TOKEN")
                .doesNotContain("LIVE_RESP_TOK")
                .contains("OA_TOKEN=***")
                .contains("\"version\":\"1.2\"");
    }

    @Test
    void redactsFormEncodedAndPlainTextFormResponsesLikeRequests() {
        RecordedEntry form = entry(List.of(), null, false,
                "application/x-www-form-urlencoded; charset=utf-8",
                List.of(new RecordedEntry.HeaderPair("Content-Type", "application/x-www-form-urlencoded")),
                "access_token=FAKE_FORM_RESP_TOKEN&scope=repo&token_type=bearer&code=0", false);
        RecordedEntry cleanForm = CaptureRedactor.redactEntry(form, 1, Set.of(), 4096);
        assertThat(cleanForm.responseBody())
                .isEqualTo("access_token=***&scope=repo&token_type=***&code=0");

        RecordedEntry plain = entry(List.of(), null, false, "text/plain", List.of(),
                "access_token=FAKE_PLAIN_RESP_TOKEN&scope=repo", false);
        assertThat(CaptureRedactor.redactEntry(plain, 1, Set.of(), 4096).responseBody())
                .isEqualTo("access_token=***&scope=repo");
    }

    @Test
    void redactsUrlQueriesInsideRefererContentLocationRefreshAndLinkHeaders() {
        RecordedEntry raw = entry(
                List.of(new RecordedEntry.HeaderPair("Referer",
                        "https://oa.example/cas/callback?ticket=ST-FAKE-REFERER&code=FAKECODE999&page=2")),
                null, false, "text/html",
                List.of(
                        new RecordedEntry.HeaderPair("Content-Location", "https://oa.example/a?access_token=FAKETOK1&x=1"),
                        new RecordedEntry.HeaderPair("Refresh", "0; url=https://oa.example/b?ticket=ST-FAKE-REFRESH"),
                        new RecordedEntry.HeaderPair("Link",
                                "<https://oa.example/c?token=FAKELINKTOK&p=2>; rel=next, <https://oa.example/d>; rel=prev")),
                "", false);
        RecordedEntry clean = CaptureRedactor.redactEntry(raw, 1, Set.of(), 4096);
        assertThat(header(clean.requestHeaders(), "Referer"))
                .isEqualTo("https://oa.example/cas/callback?ticket=***&code=***&page=2");
        assertThat(header(clean.responseHeaders(), "Content-Location"))
                .isEqualTo("https://oa.example/a?access_token=***&x=1");
        assertThat(header(clean.responseHeaders(), "Refresh"))
                .isEqualTo("0; url=https://oa.example/b?ticket=***");
        assertThat(header(clean.responseHeaders(), "Link"))
                .isEqualTo("<https://oa.example/c?token=***&p=2>; rel=next, <https://oa.example/d>; rel=prev");
        assertThat(header(CaptureRedactor.scrubWireHeaders(raw.requestHeaders()), "Referer"))
                .doesNotContain("ST-FAKE-REFERER");
    }

    @Test
    void masksScalarsNestedUnderSensitiveJsonKeys() {
        RecordedEntry raw = entry(
                List.of(new RecordedEntry.HeaderPair("Content-Type", "application/json")),
                "{\"user\":\"a\",\"password\":[\"FAKE_PWD_IN_ARRAY\"],\"credential\":{\"value\":\"FAKE_CRED\"}}",
                false, "application/json", List.of(),
                "{\"token\":{\"value\":\"FAKE_TOKEN_IN_OBJ\",\"expires\":1,\"renewable\":true,\"scope\":null},"
                        + "\"secret\":{\"key\":\"FAKE_SEC_KEY\"},\"data\":{\"access_token\":\"FAKE_NESTED\",\"name\":\"n\"}}",
                false);
        RecordedEntry clean = CaptureRedactor.redactEntry(raw, 1, Set.of(), 4096);
        JsonNode req = ApiJson.tree(clean.requestBody());
        assertThat(req.path("user").asText()).isEqualTo("a");
        assertThat(req.path("password").get(0).asText()).isEqualTo("***");
        assertThat(req.path("credential").path("value").asText()).isEqualTo("***");
        JsonNode resp = ApiJson.tree(clean.responseBody());
        assertThat(resp.path("token").path("value").asText()).isEqualTo("***");
        assertThat(resp.path("token").path("expires").asText()).isEqualTo("***");
        assertThat(resp.path("token").path("renewable").asBoolean()).isTrue();
        assertThat(resp.path("token").path("scope").isNull()).isTrue();
        assertThat(resp.path("secret").path("key").asText()).isEqualTo("***");
        assertThat(resp.path("data").path("access_token").asText()).isEqualTo("***");
        assertThat(resp.path("data").path("name").asText()).isEqualTo("n");
    }

    @Test
    void redactsJsonBehindXssiPrefixAndJsonp() {
        RecordedEntry xssi = entry(List.of(), null, false, "application/json", List.of(),
                ")]}',\n{\"access_token\":\"FAKE_XSSI_SECRET\",\"user\":\"u\",\"code\":0}", false);
        String body = CaptureRedactor.redactEntry(xssi, 1, Set.of(), 4096).responseBody();
        assertThat(body).startsWith(")]}',\n").doesNotContain("FAKE_XSSI_SECRET");
        JsonNode tree = ApiJson.tree(body.substring(body.indexOf('{')));
        assertThat(tree.path("access_token").asText()).isEqualTo("***");
        assertThat(tree.path("user").asText()).isEqualTo("u");
        assertThat(tree.path("code").asInt()).isZero();

        RecordedEntry loop = entry(List.of(), null, false, "application/json", List.of(),
                "while(1);{\"password\":\"FAKE_LOOP_PWD\"}", false);
        assertThat(CaptureRedactor.redactEntry(loop, 1, Set.of(), 4096).responseBody())
                .startsWith("while(1);").contains("\"password\":\"***\"").doesNotContain("FAKE_LOOP_PWD");

        RecordedEntry jsonp = entry(List.of(), null, false, "application/javascript", List.of(),
                "cb({\"token\":\"FAKE_JSONP_SECRET\",\"items\":[1,2],\"pwd\":123456});", false);
        assertThat(CaptureRedactor.redactEntry(jsonp, 1, Set.of(), 4096).responseBody())
                .isEqualTo("cb({\"token\":\"***\",\"items\":[1,2],\"pwd\":\"***\"});");
    }

    @Test
    void redactsSensitiveKeysInTruncatedJsonBodies() {
        String pad = "A".repeat(2000);
        String truncatedReq = "{\"user\":\"a\",\"password\":\"FAKE_TRUNC_PWD\",\"pad\":\"" + pad;
        String truncatedResp = "{\"code\":0,\"data\":{\"token\":{\"v\":\"FAKE_TRUNC_TOK\"},\"list\":[\"" + pad;
        RecordedEntry raw = entry(List.of(), truncatedReq, true, "application/json", List.of(), truncatedResp, true);
        RecordedEntry clean = CaptureRedactor.redactEntry(raw, 1, Set.of(), 0);
        assertThat(clean.requestBody())
                .startsWith("{\"user\":\"a\",\"password\":\"***\",\"pad\":\"AAAA")
                .doesNotContain("FAKE_TRUNC_PWD");
        assertThat(clean.requestBodyTruncated()).isTrue();
        assertThat(clean.responseBody())
                .startsWith("{\"code\":0,\"data\":{\"token\":{\"v\":\"***\"},\"list\":[\"AAAA")
                .doesNotContain("FAKE_TRUNC_TOK");

        RecordedEntry viaHar = HarImporter.parse(("""
                {"log":{"version":"1.2","entries":[{"startedDateTime":"2026-11-24T12:00:00Z","time":1,
                "request":{"method":"POST","url":"https://oa.local/api","headers":[],
                "postData":{"text":"{\\"user\\":\\"a\\",\\"password\\":\\"FAKE_HAR_TRUNC_PWD\\",\\"pad\\":\\"%s\\"}"}},
                "response":{"status":200,"statusText":"OK","headers":[],"content":{"mimeType":"text/plain","text":"ok"}}}]}}
                """.formatted("B".repeat(600_000))).getBytes(StandardCharsets.UTF_8), 10).get(0);
        assertThat(viaHar.requestBodyTruncated()).isTrue();
        assertThat(CaptureRedactor.redactEntry(viaHar, 1, Set.of(), CaptureRedactor.DEFAULT_SNAPSHOT_BODY_CHARS)
                .requestBody())
                .contains("\"password\":\"***\"")
                .doesNotContain("FAKE_HAR_TRUNC_PWD");
    }

    @Test
    void masksXmlCdataSensitiveTagsInBothDirections() {
        RecordedEntry raw = entry(
                List.of(new RecordedEntry.HeaderPair("Content-Type", "text/xml; charset=utf-8")),
                "<Envelope><password><![CDATA[FAKE_CDATA_REQ<x>]]></password><token>FAKE_PLAIN_TOK</token>"
                        + "<user><![CDATA[alice]]></user></Envelope>",
                false, "application/soap+xml", List.of(),
                "<r><sessionToken>\n  <![CDATA[FAKE_CDATA_RESP]]>\n</sessionToken></r>", false);
        RecordedEntry clean = CaptureRedactor.redactEntry(raw, 1, Set.of(), 4096);
        assertThat(clean.requestBody())
                .isEqualTo("<Envelope><password>***</password><token>***</token>"
                        + "<user><![CDATA[alice]]></user></Envelope>");
        assertThat(clean.responseBody()).isEqualTo("<r><sessionToken>***</sessionToken></r>");
    }

    @Test
    void masksSensitiveHtmlMetaContent() {
        RecordedEntry raw = entry(List.of(), null, false, "text/html", List.of(),
                "<head><meta name=\"csrf-token\" content=\"FAKE_META_CSRF\"><meta content='FAKE_SPRING_CSRF' name='_csrf'>"
                        + "<meta property=\"og:title\" content=\"Portal\"><meta name=\"viewport\" content=\"width=device-width\">"
                        + "</head><input type=\"hidden\" name=\"lt\" value=\"FAKE_LT\">", false);
        assertThat(CaptureRedactor.redactEntry(raw, 1, Set.of(), 4096).responseBody())
                .isEqualTo("<head><meta name=\"csrf-token\" content=\"***\"><meta content=\"***\" name='_csrf'>"
                        + "<meta property=\"og:title\" content=\"Portal\"><meta name=\"viewport\" content=\"width=device-width\">"
                        + "</head><input type=\"hidden\" name=\"lt\" value=\"***\">");
    }

    @Test
    void masksXssiPlainTextJsonJsSyntaxMixedXmlCdataAndRefreshMeta() {
        // 1. XSSI 前缀的 JSON 配合 text/plain 或空 Content-Type
        RecordedEntry xssiPlain = entry(List.of(), null, false, "text/plain; charset=utf-8", List.of(),
                ")]}',\n{\"access_token\":\"REAL_JWT_SECRET\",\"user\":\"alice\"}", false);
        assertThat(CaptureRedactor.redactEntry(xssiPlain, 1, Set.of(), 4096).responseBody())
                .contains("\"access_token\":\"***\"")
                .contains("\"user\":\"alice\"")
                .doesNotContain("REAL_JWT_SECRET");

        // 2. JS/JSONP 含无引号键、单引号值、单引号内的双引号及注释中的双引号
        RecordedEntry js = entry(List.of(), null, false, "application/javascript", List.of(),
                "// comment with \"\nvar q = '\"'; cb({token: \"REAL_TOKEN_ABC\", \"password\": 'REAL_PASS_XYZ', user: 'alice'});",
                false);
        String cleanJs = CaptureRedactor.redactEntry(js, 1, Set.of(), 4096).responseBody();
        assertThat(cleanJs)
                .contains("token: \"***\"")
                .contains("\"password\": '***'")
                .contains("user: 'alice'")
                .doesNotContain("REAL_TOKEN_ABC")
                .doesNotContain("REAL_PASS_XYZ");

        // 3. XML 混合文本+CDATA 以及不跨同级敏感标签吞噬中间节点
        RecordedEntry xml = entry(List.of(), null, false, "application/xml", List.of(),
                "<r><token>Bearer <![CDATA[REAL_XML_MIXED]]></token>"
                        + "<token><![CDATA[S1]]>x</token><user>alice</user><token><![CDATA[S2]]></token></r>",
                false);
        assertThat(CaptureRedactor.redactEntry(xml, 1, Set.of(), 4096).responseBody())
                .isEqualTo("<r><token>***</token><token>***</token><user>alice</user><token>***</token></r>");

        // 4. Refresh 头（无 url= 与双引号 URL 内含单引号）及 HTML <meta http-equiv="refresh">
        RecordedEntry refresh = entry(List.of(), null, false, "text/html",
                List.of(
                        new RecordedEntry.HeaderPair("Refresh", "0; https://oa.example/cb?ticket=ST-NOURL"),
                        new RecordedEntry.HeaderPair("Refresh", "0; url=\"https://oa.example/cb?note=o'clock&ticket=ST-QUOTED\"")),
                "<head><meta http-equiv=\"refresh\" content=\"0;url=https://oa.example/cb?ticket=ST-META&token=JWT-META\"></head>",
                false);
        RecordedEntry cleanRefresh = CaptureRedactor.redactEntry(refresh, 1, Set.of(), 4096);
        assertThat(cleanRefresh.responseHeaders().get(0).value())
                .contains("ticket=***").doesNotContain("ST-NOURL");
        assertThat(cleanRefresh.responseHeaders().get(1).value())
                .contains("ticket=***").doesNotContain("ST-QUOTED");
        assertThat(cleanRefresh.responseBody())
                .contains("ticket=***").contains("token=***")
                .doesNotContain("ST-META").doesNotContain("JWT-META");
    }

    @Test
    void inspectsAndSelectivelyUnmasksNonMandatoryFieldsWhileEnforcingRedlines() {
        RecordedEntry jsonEntry = new RecordedEntry(
                "e-biz", 1, Instant.EPOCH, 12L, "POST",
                "https://oa.example/api/workorder;jsessionid=RAW_JSID?code=DEPT01&st=OPEN",
                "https://oa.example", "/api/workorder;jsessionid=RAW_JSID",
                "XHR", false, 200, "OK", "application/json",
                null, false, null, 200L, null,
                CaptureRedactor.scrubWireHeaders(List.of(
                        new RecordedEntry.HeaderPair("Cookie", "SID=LIVE_COOKIE"),
                        new RecordedEntry.HeaderPair("Authorization", "Bearer LIVE_BEARER"),
                        new RecordedEntry.HeaderPair("Content-Type", "application/json"))),
                "{\"code\":\"REQ_CODE\",\"password\":\"REQ_PWD\",\"tokenExpired\":false}",
                false,
                List.of(),
                "{\"code\":0,\"ticket\":{\"id\":1001,\"title\":\"出差报销单\",\"password\":\"INNER_PWD\"},"
                        + "\"tickets\":[],\"emptyTicket\":null}",
                false);
        RecordedEntry xmlEntry = new RecordedEntry(
                "e-xml", 2, Instant.EPOCH, 8L, "POST",
                "https://oa.example/soap/order",
                "https://oa.example", "/soap/order",
                "XHR", false, 200, "OK", "application/xml",
                null, false, null, 120L, null,
                List.of(new RecordedEntry.HeaderPair("Content-Type", "application/xml")),
                "<req><ticketNo>TK-2026</ticketNo><password>XML_PWD</password></req>",
                false,
                List.of(),
                "<resp><ok>true</ok></resp>",
                false);

        CaptureRedactor.RedactionPreview preview = CaptureRedactor.inspectEntries(List.of(jsonEntry, xmlEntry));
        assertThat(preview.entryCount()).isEqualTo(2);
        assertThat(preview.toggleableCount()).isEqualTo(4); // code, st, ticket, ticketno
        assertThat(preview.mandatoryCount()).isGreaterThanOrEqualTo(4); // Cookie, Authorization, ;jsessionid, password

        CaptureRedactor.RedactionField ticketField = preview.fields().stream()
                .filter(f -> "ticket".equals(f.normalizedKey()))
                .findFirst()
                .orElseThrow();
        assertThat(ticketField.mandatory()).isFalse();
        assertThat(ticketField.nestedContainer()).isTrue();
        assertThat(ticketField.locations()).containsExactly("RESPONSE_BODY");
        assertThat(ticketField.samplePaths()).containsExactly("POST /api/workorder;jsessionid=***");

        // 布尔/空数组/null 字段不会误列进待核对清单
        assertThat(preview.fields().stream().map(CaptureRedactor.RedactionField::normalizedKey))
                .doesNotContain("tokenexpired", "tickets", "emptyticket");

        // 强红线校验：尝试放行 password / access_token / header:cookie 均被拒绝
        assertThat(CaptureRedactor.validateUnmaskKeys(List.of(" ticket ", "CODE", "ticket")))
                .containsExactly("ticket", "code");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> CaptureRedactor.validateUnmaskKeys(List.of("ticket", "password")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("强制脱敏红线")
                .hasMessageContaining("password");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> CaptureRedactor.validateUnmaskKeys(List.of("access_token")))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> CaptureRedactor.validateUnmaskKeys(List.of("header:cookie")))
                .isInstanceOf(IllegalArgumentException.class);

        // 放行 ticket + code（同时故意传入红线 password 与额外脱敏词 "出差报销单"）
        CaptureRedactor.RedactionResult unmasked = CaptureRedactor.redactEntryWithReport(
                jsonEntry, 1, Set.of("出差报销单"), List.of("ticket", "code", "password"), 4096);
        assertThat(unmasked.appliedUnmaskKeys()).containsExactlyInAnyOrder("ticket", "code");
        assertThat(unmasked.entry().url())
                .contains("code=DEPT01")
                .contains("st=***")
                .contains(";jsessionid=***")
                .doesNotContain("RAW_JSID");
        assertThat(unmasked.entry().requestBody())
                .contains("\"code\":\"REQ_CODE\"")
                .contains("\"password\":\"***\"")
                .doesNotContain("REQ_PWD");
        JsonNode respJson = ApiJson.tree(unmasked.entry().responseBody());
        assertThat(respJson.path("ticket").path("id").asInt()).isEqualTo(1001);
        assertThat(respJson.path("ticket").path("title").asText()).isEqualTo("***"); // extraSecrets 仍生效
        assertThat(respJson.path("ticket").path("password").asText()).isEqualTo("***"); // 嵌套红线仍脱敏
        assertThat(header(unmasked.entry().requestHeaders(), "Cookie")).isEqualTo("SID=***");
        assertThat(header(unmasked.entry().requestHeaders(), "Authorization")).isEqualTo("Bearer ***");

        // XML 放行 ticketNo，但 password 仍强制脱敏
        RecordedEntry unmaskedXml = CaptureRedactor.redactEntry(
                xmlEntry, 2, Set.of(), List.of("ticketNo", "password"), 4096);
        assertThat(unmaskedXml.requestBody())
                .contains("<ticketNo>TK-2026</ticketNo>")
                .contains("<password>***</password>")
                .doesNotContain("XML_PWD");
    }

    private static RecordedEntry entry(
            List<RecordedEntry.HeaderPair> requestHeaders,
            String requestBody,
            boolean requestTruncated,
            String mimeType,
            List<RecordedEntry.HeaderPair> responseHeaders,
            String responseBody,
            boolean responseTruncated
    ) {
        return new RecordedEntry(
                "e9", 1, Instant.EPOCH, 5L, requestBody == null ? "GET" : "POST", "https://oa.example/api",
                "https://oa.example", "/api", "XHR", false, 200, "OK", mimeType,
                null, false, null, 10L, null, requestHeaders, requestBody, requestTruncated,
                responseHeaders, responseBody, responseTruncated);
    }

    private static String header(List<RecordedEntry.HeaderPair> headers, String name) {
        return headers.stream()
                .filter(h -> h.name().equalsIgnoreCase(name))
                .map(RecordedEntry.HeaderPair::value)
                .findFirst()
                .orElse("");
    }
}
