package dev.hermit.crab.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.validate.ConchValidator;
import dev.hermit.common.validate.JsonFilePath;
import dev.hermit.crab.files.FileScope;
import dev.hermit.crab.files.FileStage;
import dev.hermit.crab.files.FileStageSettings;
import dev.hermit.crab.files.StagedFile;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.store.Origin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * v1.17.0 流式 {@code request.download.from_json} 单元测试与端到端回归测试：
 * <ul>
 *   <li>原始 Base64（标准/URL-safe/无 padding/含换行与 PHP {@code \/} 转义）及 Data URI 精准解码；</li>
 *   <li>{@code filename_json} / {@code download.filename} / Data URI {@code name=} 与 MIME 优先级（不继承 application/json）；</li>
 *   <li>突破 5MB 正文上限：6 MiB 二进制（~8 MiB Base64 JSON）流式落盘校验字节与 SHA-256；</li>
 *   <li>超过暂存区 {@code maxFileBytes} 时流中截断并清理临时文件；</li>
 *   <li>HTTP 200 业务错误（空/null）、HTTP 200 JSON/HTML {@code auth.expired_when} 掉登录重放、以及后续断言失败时自动回滚暂存文件。</li>
 * </ul>
 */
class JsonDownloadStreamTest {

    @TempDir
    Path temp;

    @Test
    void decodesStandardUrlSafeEscapedAndDataUriPayloadsAcrossAllLengths() throws Exception {
        FileStage stage = new FileStage(temp.resolve("unit-stage"), Clock.systemUTC(), FileStageSettings.defaults());
        Random rnd = new Random(20261202L);
        for (int len : new int[] {1, 2, 3, 4, 17, 1024, 65537}) {
            byte[] data = new byte[len];
            rnd.nextBytes(data);

            // 1) 标准 Base64 + 换行 + PHP 风格 \/ 转义
            String std = Base64.getEncoder().encodeToString(data);
            String withNoise = std.replace("/", "\\/");
            if (withNoise.length() > 12) {
                withNoise = withNoise.substring(0, 12) + "\\r\\n " + withNoise.substring(12);
            }
            String jsonStd = "{\"ok\":true,\"data\":{\"file\":\"" + withNoise + "\",\"rows\":" + len + "}}";
            JsonDownloadStream.Result rStd = JsonDownloadStream.parse(
                    new StringReader(jsonStd),
                    new JsonDownloadStream.Config(JsonFilePath.parse("$.data.file"), null, null),
                    stage::spool, HttpCalls.MAX_BODY_BYTES, "POST", "/exp", 200);
            try {
                assertThat(rStd.spool()).isNotNull();
                StagedFile saved = rStd.spool().commit("a.bin", null, "k1");
                assertThat(stage.read(saved)).isEqualTo(data);
                assertThat(ApiJson.tree(rStd.compactBody()).path("data").path("file").asText())
                        .isEqualTo(JsonDownloadStream.PLACEHOLDER);
                assertThat(ApiJson.tree(rStd.compactBody()).path("data").path("rows").asInt()).isEqualTo(len);
            } finally {
                if (rStd.spool() != null) {
                    rStd.spool().discard();
                }
            }

            // 2) URL-safe 无 padding Base64，带数组下标与引号路径
            String urlSafe = Base64.getUrlEncoder().withoutPadding().encodeToString(data);
            String jsonUrl = "{\"items\":[{},{\"raw.file\":\"" + urlSafe + "\"}]}";
            JsonDownloadStream.Result rUrl = JsonDownloadStream.parse(
                    new StringReader(jsonUrl),
                    new JsonDownloadStream.Config(JsonFilePath.parse("$.items[1]['raw.file']"), null, null),
                    stage::spool, HttpCalls.MAX_BODY_BYTES, "GET", "/exp", 200);
            try {
                assertThat(rUrl.spool()).isNotNull();
                StagedFile saved = rUrl.spool().commit("b.bin", null, "k1");
                assertThat(stage.read(saved)).isEqualTo(data);
            } finally {
                if (rUrl.spool() != null) {
                    rUrl.spool().discard();
                }
            }
        }

        // 3) 以 'd' 开头的短 Base64（"data" 与 "dA=="）不能误判成 Data URI
        for (String shortB64 : new String[] {"data", "dA==", "dGVzdA=="}) {
            byte[] expected = Base64.getDecoder().decode(shortB64);
            JsonDownloadStream.Result r = JsonDownloadStream.parse(
                    new StringReader("{\"f\":\"" + shortB64 + "\"}"),
                    new JsonDownloadStream.Config(JsonFilePath.parse("$.f"), null, null),
                    stage::spool, HttpCalls.MAX_BODY_BYTES, "GET", "/d", 200);
            StagedFile saved = r.spool().commit("d.bin", null, "k1");
            assertThat(stage.read(saved)).isEqualTo(expected);
        }

        // 4) 0 字节 Data URI 正常生成空文件，并解析 MIME 与 URL 编码中文名
        String emptyUri = "{\"f\":\"data:text\\/plain;name=%E7%A9%BA%E6%96%87%E4%BB%B6.txt;base64,\"}";
        JsonDownloadStream.Result rEmpty = JsonDownloadStream.parse(
                new StringReader(emptyUri),
                new JsonDownloadStream.Config(JsonFilePath.parse("$.f"), null, null),
                stage::spool, HttpCalls.MAX_BODY_BYTES, "GET", "/empty", 200);
        assertThat(rEmpty.spool()).isNotNull();
        assertThat(rEmpty.dataUriContentType()).isEqualTo("text/plain");
        assertThat(rEmpty.dataUriFilename()).isEqualTo("空文件.txt");
        StagedFile savedEmpty = rEmpty.spool().commit(rEmpty.dataUriFilename(), rEmpty.dataUriContentType(), "k1");
        assertThat(stage.read(savedEmpty)).isEmpty();
        // 5) 路径缺失、值为 null 或全空白字符串均不落盘，保留完整 JSON
        for (String noFileJson : new String[] {
                "{\"code\":4001,\"msg\":\"无文件\"}",
                "{\"code\":0,\"f\":null}",
                "{\"code\":0,\"f\":\"   \\r\\n\\t  \"}"
        }) {
            JsonDownloadStream.Result rNone = JsonDownloadStream.parse(
                    new StringReader(noFileJson),
                    new JsonDownloadStream.Config(JsonFilePath.parse("$.f"), null, null),
                    stage::spool, HttpCalls.MAX_BODY_BYTES, "GET", "/none", 200);
            assertThat(rNone.spool()).isNull();
            assertThat(rNone.downloaded()).isFalse();
            assertThat(ApiJson.tree(rNone.compactBody()).has("code")).isTrue();
        }

        // 6) 非 JSON 回退文本跨 8 KiB 缓冲边界的 4 字节 UTF-8 代理对不损坏
        String emoji = "\uD83D\uDE80"; // 🚀
        String htmlWithSplitSurrogate = "<html>" + "a".repeat(8192 - 6 - 1) + emoji + "请重新登录</html>";
        JsonDownloadStream.Result rHtml = JsonDownloadStream.parse(
                new StringReader(htmlWithSplitSurrogate),
                new JsonDownloadStream.Config(JsonFilePath.parse("$.f"), null, null),
                stage::spool, HttpCalls.MAX_BODY_BYTES, "GET", "/html", 200);
        assertThat(rHtml.spool()).isNull();
        assertThat(rHtml.compactBody()).isEqualTo(htmlWithSplitSurrogate);
    }

    @Test
    void rejectsMalformedJsonNonStringBadBase64AndNonBase64DataUri() {
        FileStage stage = new FileStage(temp.resolve("err-stage"), Clock.systemUTC(), FileStageSettings.defaults());
        JsonDownloadStream.Config cfg = new JsonDownloadStream.Config(JsonFilePath.parse("$.file"), null, null);

        // 非字符串字段
        assertThatThrownBy(() -> JsonDownloadStream.parse(
                new StringReader("{\"file\":123}"), cfg, stage::spool, HttpCalls.MAX_BODY_BYTES, "GET", "/e", 200))
                .isInstanceOf(RuleProblem.class)
                .satisfies(ex -> assertThat(((RuleProblem) ex).code).isEqualTo(ErrorCode.RULE_MISMATCH));

        // 同一对象中重复命中的 from_json 字段
        assertThatThrownBy(() -> JsonDownloadStream.parse(
                new StringReader("{\"file\":\"SGVsbG8=\",\"file\":\"V29ybGQ=\"}"), cfg, stage::spool,
                HttpCalls.MAX_BODY_BYTES, "GET", "/e", 200))
                .isInstanceOf(RuleProblem.class)
                .satisfies(ex -> assertThat(((RuleProblem) ex).code).isEqualTo(ErrorCode.RULE_MISMATCH));

        // 非法 Base64 字符 / 残缺长度 / 等号后多字符
        for (String bad : new String[] {"!!!notbase64!!!", "ABCDE", "Zg==A"}) {
            assertThatThrownBy(() -> JsonDownloadStream.parse(
                    new StringReader("{\"file\":\"" + bad + "\"}"), cfg, stage::spool,
                    HttpCalls.MAX_BODY_BYTES, "GET", "/e", 200))
                    .as("bad=" + bad)
                    .isInstanceOf(RuleProblem.class)
                    .satisfies(ex -> assertThat(((RuleProblem) ex).code).isEqualTo(ErrorCode.RULE_MISMATCH));
        }

        // 非 base64 Data URI
        assertThatThrownBy(() -> JsonDownloadStream.parse(
                new StringReader("{\"file\":\"data:text/plain,hello\"}"), cfg, stage::spool,
                HttpCalls.MAX_BODY_BYTES, "GET", "/e", 200))
                .isInstanceOf(RuleProblem.class)
                .satisfies(ex -> assertThat(((RuleProblem) ex).code).isEqualTo(ErrorCode.RULE_MISMATCH));

        // 截断的 JSON 与尾部多余垃圾字符（此时 spool 已打开，必须自动丢弃 0 泄漏）
        for (String broken : new String[] {"{\"file\":\"SGVsbG8=\"", "{\"file\":\"SGVsbG8=\"} trailing"}) {
            assertThatThrownBy(() -> JsonDownloadStream.parse(
                    new StringReader(broken), cfg, stage::spool,
                    HttpCalls.MAX_BODY_BYTES, "GET", "/e", 200))
                    .as("broken=" + broken)
                    .isInstanceOf(RuleProblem.class)
                    .satisfies(ex -> assertThat(((RuleProblem) ex).code).isEqualTo(ErrorCode.UPSTREAM_ERROR));
        }
        assertThat(stage.list()).isEmpty();
        assertThat(((Number) stage.usage().get("bytes")).longValue()).isZero();
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void endToEndMetadataPrecedenceDevTraceCompactionAndSixMibStreamingBeyond5MbBodyLimit() throws Exception {
        byte[] smallBytes = "PDF-JSON-EMBEDDED-DATA-0123456789".getBytes(StandardCharsets.UTF_8);
        String smallB64 = Base64.getEncoder().encodeToString(smallBytes).replace("/", "\\/");
        // 6 MiB 真实随机负载 -> Base64 JSON 约 8 MiB，远超普通响应 5MB 上限
        byte[] largeBytes = new byte[6 * 1024 * 1024];
        new Random(777L).nextBytes(largeBytes);
        String largeSha256 = sha256(largeBytes);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/export-precedence", exchange -> {
            // file 字段故意写在 name/mime 之前，验证流式解析完再提交时仍能拿到后面的元数据字段
            String payload = "{\"code\":0,\"meta\":{\"rows\":42},"
                    + "\"data\":{\"file\":\"data:application\\/pdf;name=from-uri.pdf;base64," + smallB64 + "\","
                    + "\"name\":\"from-json.xlsx\",\"mime\":\"application/vnd.ms-excel\"}}";
            replyJson(exchange, 200, payload);
        });
        server.createContext("/export-uri-fallback", exchange -> {
            String payload = "{\"code\":0,\"data\":{\"file\":\"data:application/pdf;name=uri-only.pdf;base64,"
                    + smallB64 + "\",\"name\":null}}";
            replyJson(exchange, 200, payload);
        });
        server.createContext("/export-raw-base64", exchange -> {
            String payload = "{\"code\":0,\"data\":{\"file\":\"" + smallB64 + "\"}}";
            replyJson(exchange, 200, payload);
        });
        server.createContext("/export-6mb", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, 0); // chunked streaming
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("{\"code\":0,\"data\":{\"name\":\"big-6mb.bin\",\"file\":\"".getBytes(StandardCharsets.UTF_8));
                Base64.Encoder enc = Base64.getEncoder();
                int chunk = 3 * 16 * 1024; // 3 的倍数，块间无 '=' 填充
                for (int off = 0; off < largeBytes.length; off += chunk) {
                    int n = Math.min(chunk, largeBytes.length - off);
                    byte[] slice = new byte[n];
                    System.arraycopy(largeBytes, off, slice, 0, n);
                    out.write(enc.encode(slice));
                }
                out.write("\"}}".getBytes(StandardCharsets.UTF_8));
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String yaml = """
                    conch: json_exporter
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.17.0
                    base_url: %s
                    title: JSON 文件导出
                    description: 验证 download.from_json 端到端流式解码
                    credentials: {}
                    actions:
                      exp_full:
                        title: 导出含元数据
                        description: 同时配置 filename_json、content_type_json 与兜底 filename
                        mcp: { read_only: true }
                        steps:
                          - request:
                              method: POST
                              path: /export-precedence
                              download:
                                from_json: "$.data.file"
                                filename_json: "$.data.name"
                                content_type_json: "$.data.mime"
                                filename: fallback.bin
                          - extract:
                              rows: { jsonpath: "$.meta.rows" }
                              placeholder: { jsonpath: "$.data.file" }
                          - set: { file: "{{response.file}}" }
                        output:
                          file: { type: object, description: 导出文件 }
                          rows: { type: integer, description: 行数 }
                          placeholder: { type: string, description: 占位值 }
                        examples: [{ input: {}, output: { file: { fileId: f_1 }, rows: 1, placeholder: "[downloaded]" } }]
                        notes: 测试
                        related: []
                      exp_fallback:
                        title: 兜底文件名与 Data URI MIME
                        description: filename_json 为 null 时回退 download.filename，MIME 走 Data URI
                        mcp: { read_only: true }
                        steps:
                          - request:
                              method: GET
                              path: /export-uri-fallback
                              download:
                                from_json: "$.data.file"
                                filename_json: "$.data.name"
                                filename: rule-fallback.pdf
                          - set: { file: "{{response.file}}" }
                        output: { file: { type: object, description: 导出文件 } }
                        examples: [{ input: {}, output: { file: { fileId: f_1 } } }]
                        notes: 测试
                        related: []
                      exp_raw:
                        title: 裸 Base64 无 MIME
                        description: 验证不沿用外壳 application/json
                        mcp: { read_only: true }
                        steps:
                          - request:
                              method: GET
                              path: /export-raw-base64
                              download:
                                from_json: "$.data.file"
                                filename: raw.dat
                          - set: { file: "{{response.file}}" }
                        output: { file: { type: object, description: 导出文件 } }
                        examples: [{ input: {}, output: { file: { fileId: f_1 } } }]
                        notes: 测试
                        related: []
                      exp_big:
                        title: 导出 6 MiB 大文件
                        description: 突破 5MB 正文上限，验证单遍流式落盘
                        mcp: { read_only: true }
                        steps:
                          - request:
                              method: GET
                              path: /export-6mb
                              download:
                                from_json: "$.data.file"
                                filename_json: "$.data.name"
                          - set: { file: "{{response.file}}" }
                        output: { file: { type: object, description: 导出文件 } }
                        examples: [{ input: {}, output: { file: { fileId: f_1 } } }]
                        notes: 测试
                        related: []
                    """.formatted(base);
            ConchDoc doc = ConchParser.parse(yaml);
            assertThat(ConchValidator.validate(doc, ConchValidator.Context.of(CrabVersion.CURRENT)).errors()).isEmpty();

            FileStage stage = new FileStage(temp.resolve("e2e-stage"), Clock.systemUTC(), FileStageSettings.defaults());
            AtomicReference<String> traceRef = new AtomicReference<>();
            try (SessionManager sessions = new SessionManager()) {
                ConchRegistry registry = new ConchRegistry();
                registry.put(doc, Origin.LOCAL);
                RuleEngine engine = new RuleEngine(registry, sessions);
                engine.bindDevTraceSink(new DevTraceSink() {
                    @Override
                    public DevTraceDraft open(ExecutionRequest request) {
                        return new DevTraceDraft(Instant.parse("2026-12-02T00:00:00Z"));
                    }

                    @Override
                    public void save(ExecutionRequest request, Instant expiresAt, String body) {
                        traceRef.set(body);
                    }
                });

                FileScope prev = FileScope.begin(stage, "k1", "http://127.0.0.1:7777");
                try {
                    // 1) filename_json + content_type_json 优先，compactBody 保留其他字段，DevTrace 不含 Base64 原文
                    ExecutionResult r1 = call(engine, "json_exporter", "exp_full");
                    assertThat(r1.success()).as(String.valueOf(r1.error())).isTrue();
                    Map<?, ?> d1 = (Map<?, ?>) r1.data();
                    Map<?, ?> f1 = (Map<?, ?>) d1.get("file");
                    assertThat(d1.get("rows")).isEqualTo(42);
                    assertThat(d1.get("placeholder")).isEqualTo(JsonDownloadStream.PLACEHOLDER);
                    assertThat(f1.get("name")).isEqualTo("from-json.xlsx");
                    assertThat(f1.get("mime")).isEqualTo("application/vnd.ms-excel");
                    StagedFile staged1 = stage.find(String.valueOf(f1.get("fileId")), "k1").orElseThrow();
                    assertThat(stage.read(staged1)).isEqualTo(smallBytes);
                    String trace1 = traceRef.get();
                    assertThat(trace1)
                            .contains(JsonDownloadStream.PLACEHOLDER)
                            .contains("from-json.xlsx")
                            .doesNotContain(smallB64)
                            .doesNotContain(staged1.token());

                    // 2) filename_json=null 时回退 download.filename；MIME 取 Data URI
                    ExecutionResult r2 = call(engine, "json_exporter", "exp_fallback");
                    assertThat(r2.success()).as(String.valueOf(r2.error())).isTrue();
                    Map<?, ?> f2 = (Map<?, ?>) ((Map<?, ?>) r2.data()).get("file");
                    assertThat(f2.get("name")).isEqualTo("rule-fallback.pdf");
                    assertThat(f2.get("mime")).isEqualTo("application/pdf");

                    // 3) 裸 Base64 无 MIME 时默认 application/octet-stream，绝不沿用 application/json
                    ExecutionResult r3 = call(engine, "json_exporter", "exp_raw");
                    assertThat(r3.success()).as(String.valueOf(r3.error())).isTrue();
                    Map<?, ?> f3 = (Map<?, ?>) ((Map<?, ?>) r3.data()).get("file");
                    assertThat(f3.get("name")).isEqualTo("raw.dat");
                    assertThat(f3.get("mime")).isEqualTo("application/octet-stream");

                    // 4) 6 MiB 文件（~8 MiB Base64 JSON 响应）突破 5MB 正文上限并精确匹配 SHA-256
                    traceRef.set(null);
                    ExecutionResult r4 = call(engine, "json_exporter", "exp_big");
                    assertThat(r4.success()).as(String.valueOf(r4.error())).isTrue();
                    Map<?, ?> f4 = (Map<?, ?>) ((Map<?, ?>) r4.data()).get("file");
                    assertThat(f4.get("name")).isEqualTo("big-6mb.bin");
                    assertThat(((Number) f4.get("size")).longValue()).isEqualTo(largeBytes.length);
                    StagedFile staged4 = stage.find(String.valueOf(f4.get("fileId")), "k1").orElseThrow();
                    assertThat(staged4.size()).isEqualTo(largeBytes.length);
                    assertThat(staged4.sha256()).isEqualTo(largeSha256);
                    assertThat(traceRef.get()).contains(largeSha256);
                    assertThat(traceRef.get().length()).isLessThan(10_000);
                } finally {
                    FileScope.restore(prev);
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void handlesBusinessErrorSessionExpiryJsonAndHtmlRollbackAndMaxFileBytesOverflow() throws Exception {
        AtomicInteger logins = new AtomicInteger();
        AtomicInteger exportHits = new AtomicInteger();
        AtomicReference<String> mode = new AtomicReference<>("biz_empty");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/login", exchange -> {
            logins.incrementAndGet();
            exchange.getResponseHeaders().add("Set-Cookie", "SID=s-" + logins.get() + "; Path=/");
            replyJson(exchange, 200, "{\"ok\":true}");
        });
        server.createContext("/export", exchange -> {
            int hit = exportHits.incrementAndGet();
            String m = mode.get();
            switch (m) {
                case "biz_empty" -> replyJson(exchange, 200, "{\"code\":4001,\"msg\":\"导出超出限额\",\"data\":{\"file\":\"\"}}");
                case "expired_json_once" -> {
                    if (hit == 1) {
                        // 即使响应里带了 file 字段，命中 expired_when 后必须丢弃 spool 并重登重放
                        replyJson(exchange, 200, "{\"code\":40100,\"msg\":\"登录已过期\",\"data\":{\"file\":\"SGVsbG8=\"}}");
                    } else {
                        replyJson(exchange, 200, "{\"code\":0,\"data\":{\"file\":\"T0stRklMRQ==\",\"name\":\"after-relogin.txt\"}}");
                    }
                }
                case "expired_html_once" -> {
                    if (hit == 1) {
                        byte[] html = "<html><body>请重新登录</body></html>".getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
                        exchange.sendResponseHeaders(200, html.length);
                        try (OutputStream out = exchange.getResponseBody()) {
                            out.write(html);
                        } finally {
                            exchange.close();
                        }
                    } else {
                        replyJson(exchange, 200, "{\"code\":0,\"data\":{\"file\":\"SFRNTC1PSw==\",\"name\":\"after-html.txt\"}}");
                    }
                }
                case "downstream_assert_fail" ->
                        replyJson(exchange, 200, "{\"code\":5001,\"msg\":\"校验未通过\",\"data\":{\"file\":\"TEVBSw==\"}}");
                case "too_large" -> {
                    byte[] big = new byte[100 * 1024];
                    new Random(9L).nextBytes(big);
                    replyJson(exchange, 200, "{\"code\":0,\"data\":{\"file\":\"" + Base64.getEncoder().encodeToString(big) + "\"}}");
                }
                default -> replyJson(exchange, 200, "{\"code\":0,\"data\":{\"file\":\"T0s=\"}}");
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String yaml = """
                    conch: json_guard
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.17.0
                    base_url: %s
                    title: JSON 导出兜底与回滚
                    description: 验证 expired_when、business_error、回滚与单文件上限
                    credentials: {}
                    auth:
                      steps:
                        - request: { method: POST, path: /login }
                        - assert: { status: 200, cookie_exists: SID }
                      expired_when:
                        - { status: 200, json_equals: { "$.code": 40100 } }
                        - { status: 200, contains: "请重新登录" }
                    actions:
                      export:
                        title: 导出
                        description: 幂等只读 JSON 包装导出
                        idempotent: true
                        mcp: { read_only: true }
                        steps:
                          - request:
                              method: GET
                              path: /export
                              download:
                                from_json: "$.data.file"
                                filename_json: "$.data.name"
                          - extract:
                              code: { jsonpath: "$.code", optional: true }
                              msg: { jsonpath: "$.msg", optional: true }
                          - assert:
                              equals: { code: "0" }
                              on_fail: business_error
                              message: "{{msg | default('导出失败')}}"
                          - assert:
                              present: response.file
                              on_fail: business_error
                              message: "{{msg | default('未返回文件')}}"
                          - set: { file: "{{response.file}}" }
                        output: { file: { type: object, description: 文件 } }
                        examples: [{ input: {}, output: { file: { fileId: f_1 } } }]
                        notes: 测试
                        related: []
                    """.formatted(base);
            ConchDoc doc = ConchParser.parse(yaml);
            assertThat(ConchValidator.validate(doc, ConchValidator.Context.of(CrabVersion.CURRENT)).errors()).isEmpty();

            // 单文件上限 64 KiB，用于验证流中超限拦截
            FileStageSettings smallLimit = new FileStageSettings(3600, 64 * 1024L, 1024 * 1024L);
            FileStage stage = new FileStage(temp.resolve("guard-stage"), Clock.systemUTC(), smallLimit);
            try (SessionManager sessions = new SessionManager(
                    new NopSessionPersistence(), new EngineSettings(Duration.ofSeconds(10), Duration.ofMinutes(10), 3),
                    Clock.systemUTC())) {
                ConchRegistry registry = new ConchRegistry();
                registry.put(doc, Origin.LOCAL);
                RuleEngine engine = new RuleEngine(registry, sessions);

                FileScope prev = FileScope.begin(stage, "k1", "http://127.0.0.1:7777");
                try {
                    // 1) 空字符串 -> 不落盘，on_fail: business_error 返回清晰上游原因
                    mode.set("biz_empty");
                    ExecutionResult biz = call(engine, "json_guard", "export");
                    assertThat(biz.success()).isFalse();
                    assertThat(biz.error().code()).isEqualTo(ErrorCode.INVALID_INPUT);
                    assertThat(biz.error().message()).contains("导出超出限额");
                    assertThat(stage.list()).isEmpty();

                    // 2) JSON code=40100 命中 auth.expired_when -> 丢弃首次 spool、重登并重放成功，暂存区仅 1 个文件
                    exportHits.set(0);
                    mode.set("expired_json_once");
                    ExecutionResult expJson = call(engine, "json_guard", "export");
                    assertThat(expJson.success()).as(String.valueOf(expJson.error())).isTrue();
                    assertThat(exportHits.get()).isEqualTo(2);
                    assertThat(stage.list()).hasSize(1);
                    assertThat(stage.read(stage.list().get(0))).isEqualTo("OK-FILE".getBytes(StandardCharsets.UTF_8));
                    stage.delete(stage.list().get(0).fileId());

                    // 3) 非 JSON HTML 登录页 -> 不需 fallback_text_types 也能被 expired_when 捕获并重登重放成功
                    exportHits.set(0);
                    mode.set("expired_html_once");
                    ExecutionResult expHtml = call(engine, "json_guard", "export");
                    assertThat(expHtml.success()).as(String.valueOf(expHtml.error())).isTrue();
                    assertThat(exportHits.get()).isEqualTo(2);
                    assertThat(stage.list()).hasSize(1);
                    assertThat(stage.read(stage.list().get(0))).isEqualTo("HTML-OK".getBytes(StandardCharsets.UTF_8));
                    stage.delete(stage.list().get(0).fileId());

                    // 4) 后续 assert(on_fail: business_error) 失败 -> 自动回滚已提交暂存文件，0 泄漏
                    mode.set("downstream_assert_fail");
                    ExecutionResult rollback = call(engine, "json_guard", "export");
                    assertThat(rollback.success()).isFalse();
                    assertThat(rollback.error().code()).isEqualTo(ErrorCode.INVALID_INPUT);
                    assertThat(rollback.error().message()).contains("校验未通过");
                    assertThat(stage.list()).isEmpty();
                    assertThat(((Number) stage.usage().get("bytes")).longValue()).isZero();

                    // 5) 超过 maxFileBytes (64 KiB) -> 流中拒绝 UPSTREAM_ERROR，0 残留、容量全退
                    mode.set("too_large");
                    ExecutionResult tooLarge = call(engine, "json_guard", "export");
                    assertThat(tooLarge.success()).isFalse();
                    assertThat(tooLarge.error().code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
                    assertThat(tooLarge.error().message()).isEqualTo(FileStage.TOO_LARGE);
                    assertThat(stage.list()).isEmpty();
                    assertThat(((Number) stage.usage().get("bytes")).longValue()).isZero();
                } finally {
                    FileScope.restore(prev);
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void leadingWhitespaceExceedingCompactLimitIsRejected() {
        JsonDownloadStream.Config cfg = new JsonDownloadStream.Config(
                JsonFilePath.parse("$.file"), null, null);
        String hugeWs = " ".repeat(2048) + "{\"file\":\"QQ==\"}";
        assertThatThrownBy(() -> JsonDownloadStream.parse(
                new StringReader(hugeWs),
                cfg,
                () -> {
                    throw new AssertionError("should not open spool");
                },
                1024,
                "GET",
                "/export",
                200))
                .isInstanceOf(RuleProblem.class)
                .satisfies(ex -> {
                    RuleProblem p = (RuleProblem) ex;
                    assertThat(p.code).isEqualTo(ErrorCode.UPSTREAM_ERROR);
                    assertThat(p.summary).contains("5MB");
                });
    }

    private static ExecutionResult call(RuleEngine engine, String conch, String action) {
        return engine.execute(EngineTestSupport.request(
                Origin.LOCAL, conch, action, "alice", Map.of(),
                new EngineTestSupport.MapAccount(Map.of(), Map.of())));
    }

    private static void replyJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        } finally {
            exchange.close();
        }
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
