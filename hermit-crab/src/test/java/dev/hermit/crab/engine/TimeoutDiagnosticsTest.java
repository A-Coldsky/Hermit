package dev.hermit.crab.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.common.validate.ConchValidator;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.store.Origin;
import dev.hermit.crab.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * 超时可观测性与账号锁诊断回归测试：
 * <ul>
 *   <li>第 0 步 request 跑满能力 deadline 时，错误信息、StepLog 与 DevTrace 均保留步骤定位、耗时/上限与脱敏 wire；</li>
 *   <li>alive_check 超时记录探活失败状态与 alive_check 阶段；</li>
 *   <li>账号锁等待超时与步骤超时清晰区分，并按同账号/共享身份隔离，不泄露其他包或授权器信息；</li>
 *   <li>授权器内部超时对外不泄露授权器名、账号名或内部步骤。</li>
 * </ul>
 */
class TimeoutDiagnosticsTest {

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void stepZeroRequestTimeoutRecordsStepLogAndDevTraceWithRedactedWire() throws Exception {
        String secret = "S3cret-Timeout-Wire-9981";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = daemonPool("timeout-step0");
        server.setExecutor(executor);
        server.createContext("/slow", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                for (int i = 0; i < 40; i++) {
                    out.write('a');
                    out.flush();
                    Thread.sleep(60);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String yaml = """
                    conch: slow_export
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.16.0
                    base_url: %s
                    title: 慢导出
                    description: 模拟慢接口超时
                    credentials:
                      api_secret: { type: secret, label: 密钥, required: true }
                    actions:
                      export:
                        title: 导出报表
                        description: 慢导出接口
                        steps:
                          - request:
                              method: GET
                              path: /slow
                              query: { token: "{{credential.api_secret}}" }
                              headers: { X-Custom: "{{credential.api_secret}}" }
                        output:
                          ok: { type: string, description: 结果 }
                        examples: [{ input: {}, output: { ok: yes } }]
                        notes: 测试
                        related: []
                    """.formatted(base);
            ConchDoc doc = ConchParser.parse(yaml);
            assertThat(ConchValidator.validate(doc, ConchValidator.Context.of(CrabVersion.CURRENT)).errors()).isEmpty();

            EngineSettings settings = new EngineSettings(Duration.ofMillis(400), Duration.ofMinutes(10), 3);
            AtomicReference<String> traceRef = new AtomicReference<>();
            try (SessionManager sessions = new SessionManager(new NopSessionPersistence(), settings, Clock.systemUTC())) {
                ConchRegistry registry = new ConchRegistry();
                registry.put(doc, Origin.LOCAL);
                RuleEngine engine = new RuleEngine(registry, sessions, settings);
                engine.bindDevTraceSink(capturingSink(traceRef));

                ExecutionResult res = engine.execute(EngineTestSupport.request(
                        Origin.LOCAL, "slow_export", "export", "alice", Map.of(),
                        new EngineTestSupport.MapAccount(Map.of("api_secret", secret), Map.of())));

                assertThat(res.success()).isFalse();
                assertThat(res.error().code()).isEqualTo(ErrorCode.TIMEOUT);
                assertThat(res.error().message())
                        .startsWith("执行超时：停在第 0 步 request")
                        .contains("已耗时")
                        .contains("能力超时上限 400ms")
                        .doesNotContain(secret);
                assertThat(res.stepLogs()).hasSize(1);
                assertThat(res.stepLogs().get(0).index()).isEqualTo(0);
                assertThat(res.stepLogs().get(0).type()).isEqualTo("request");
                assertThat(res.stepLogs().get(0).method()).isEqualTo("GET");
                assertThat(res.stepLogs().get(0).path()).isEqualTo("/slow");

                String traceJson = traceRef.get();
                assertThat(traceJson).isNotNull().doesNotContain(secret);
                JsonNode root = ApiJson.tree(traceJson);
                assertThat(root.path("timeout").path("reason").asText()).isEqualTo("step_deadline");
                assertThat(root.path("timeout").path("phase").asText()).isEqualTo("action");
                assertThat(root.path("timeout").path("stepIndex").asInt()).isEqualTo(0);
                assertThat(root.path("timeout").path("stepType").asText()).isEqualTo("request");
                assertThat(root.path("timeout").path("deadlineMs").asLong()).isEqualTo(400L);
                assertThat(root.path("steps")).hasSize(1);
                JsonNode step = root.path("steps").get(0);
                assertThat(step.path("type").asText()).isEqualTo("request");
                assertThat(step.path("passed").asBoolean()).isFalse();
                assertThat(step.path("timedOut").asBoolean()).isTrue();
                assertThat(step.path("wire").path("target").asText()).contains("/slow").contains("***");
            }
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void aliveCheckTimeoutRecordsProbeFailureAndAliveCheckPhase() throws Exception {
        AtomicBoolean slowPing = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = daemonPool("timeout-alive");
        server.setExecutor(executor);
        server.createContext("/login", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Set-Cookie", "SID=ok-session-1234; Path=/");
            reply(exchange, 200, "ok");
        });
        server.createContext("/ping", exchange -> {
            if (slowPing.get()) {
                try (exchange) {
                    exchange.sendResponseHeaders(200, 0);
                    OutputStream out = exchange.getResponseBody();
                    for (int i = 0; i < 40; i++) {
                        out.write('p');
                        out.flush();
                        Thread.sleep(60);
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            reply(exchange, 200, "pong");
        });
        server.createContext("/data", exchange -> reply(exchange, 200, "{\"ok\":\"yes\"}"));
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String yaml = """
                    conch: alive_conch
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.16.0
                    base_url: %s
                    title: 探活测试
                    description: 验证探活超时记录
                    credentials:
                      username: { type: text, label: 账号, required: true }
                    auth:
                      steps:
                        - request: { method: POST, path: /login, form: { user: "{{credential.username}}" } }
                        - assert: { status: 200, cookie_exists: SID }
                      alive_check:
                        request: { method: GET, path: /ping }
                    actions:
                      read:
                        title: 读取
                        description: 读取数据
                        mcp: { read_only: true }
                        steps:
                          - request: { method: GET, path: /data }
                          - extract: { ok: { jsonpath: "$.ok" } }
                        output: { ok: { type: string, description: 结果 } }
                        examples: [{ input: {}, output: { ok: yes } }]
                        notes: 测试
                        related: []
                    """.formatted(base);
            ConchDoc doc = ConchParser.parse(yaml);
            MutableClock clock = new MutableClock(Instant.parse("2026-12-02T00:00:00Z"));
            EngineSettings settings = new EngineSettings(Duration.ofMillis(400), Duration.ofMinutes(5), 3);
            AtomicReference<String> traceRef = new AtomicReference<>();
            try (SessionManager sessions = new SessionManager(new NopSessionPersistence(), settings, clock)) {
                ConchRegistry registry = new ConchRegistry();
                registry.put(doc, Origin.LOCAL);
                RuleEngine engine = new RuleEngine(registry, sessions, settings);
                engine.bindDevTraceSink(capturingSink(traceRef));

                ExecutionRequest req = EngineTestSupport.request(
                        Origin.LOCAL, "alive_conch", "read", "alice", Map.of(),
                        new EngineTestSupport.MapAccount(Map.of("username", "alice"), Map.of()));
                ExecutionResult first = engine.execute(req);
                assertThat(first.success()).as(String.valueOf(first.error())).isTrue();

                // 跳过闲置窗口触发 alive_check，并让 /ping 挂起到超时。
                clock.advance(Duration.ofMinutes(6));
                slowPing.set(true);
                traceRef.set(null);

                ExecutionResult res = engine.execute(req);
                assertThat(res.success()).isFalse();
                assertThat(res.error().code()).isEqualTo(ErrorCode.TIMEOUT);
                assertThat(res.error().message())
                        .startsWith("执行超时：会话探活超时")
                        .contains("能力超时上限 400ms");

                JsonNode trace = ApiJson.tree(traceRef.get());
                assertThat(trace.path("session").path("aliveCheckRan").asBoolean()).isTrue();
                assertThat(trace.path("session").path("aliveCheckOk").asBoolean()).isFalse();
                assertThat(trace.path("timeout").path("reason").asText()).isEqualTo("step_deadline");
                assertThat(trace.path("timeout").path("phase").asText()).isEqualTo("alive_check");
            }
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void lockWaitTimeoutDistinguishesSameAccountAndProtectsSiblingAndAuthenticatorPrivacy() throws Exception {
        CountDownLatch holdEntered = new CountDownLatch(1);
        CountDownLatch releaseHold = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = daemonPool("timeout-lock");
        server.setExecutor(executor);
        server.createContext("/hold", exchange -> {
            holdEntered.countDown();
            try {
                releaseHold.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            reply(exchange, 200, "{\"ok\":\"done\"}");
        });
        server.createContext("/sso-slow", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                for (int i = 0; i < 40; i++) {
                    out.write('s');
                    out.flush();
                    Thread.sleep(60);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        server.createContext("/data", exchange -> reply(exchange, 200, "{\"ok\":\"done\"}"));
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            SessionKey oaA = new SessionKey(Origin.LOCAL, "oa_alpha", "alice_a");
            SessionKey oaB = new SessionKey(Origin.LOCAL, "oa_beta", "alice_b");
            SessionKey ssoKey = new SessionKey(Origin.LOCAL, "secret_corp_sso", "sso_admin");
            SessionKey bizKey = new SessionKey(Origin.LOCAL, "biz_consumer", "biz_user");

            Map<SessionKey, String> sharedMap = new ConcurrentHashMap<>();
            sharedMap.put(oaA, "id-1");
            sharedMap.put(oaB, "id-1");
            sharedMap.put(ssoKey, "auth:sso");
            sharedMap.put(bizKey, "auth:sso");
            SharedSessions shared = new SharedSessions() {
                @Override
                public String identityOf(SessionKey key) {
                    return sharedMap.get(key);
                }

                @Override
                public boolean borrows(SessionKey key) {
                    return bizKey.equals(key);
                }

                @Override
                public List<SessionKey> members(String identity) {
                    return sharedMap.entrySet().stream()
                            .filter(e -> identity.equals(e.getValue()))
                            .map(Map.Entry::getKey)
                            .toList();
                }

                @Override
                public List<StoredCookie> load(String identity) {
                    return List.of();
                }

                @Override
                public void save(String identity, List<StoredCookie> cookies) {
                }

                @Override
                public void delete(String identity) {
                }
            };

            ConchDoc alphaDoc = ConchParser.parse(simpleConch("oa_alpha", base, "/hold"));
            ConchDoc betaDoc = ConchParser.parse(simpleConch("oa_beta", base, "/data"));
            ConchDoc authDoc = ConchParser.parse("""
                    conch: secret_corp_sso
                    version: 1.0.0
                    driver: auth
                    min_crab_version: 1.16.0
                    title: 企业单点登录
                    description: 授权器
                    credentials:
                      username: { type: text, label: 账号, required: true }
                    auth:
                      origins: ["%s"]
                      allow_hosts: ["%s"]
                      exports:
                        tok: { description: 令牌 }
                      steps:
                        - request: { method: GET, url: "%s/sso-slow" }
                        - set: { tok: "secret-tok-value" }
                      alive_check:
                        request: { method: GET, url: "%s/data" }
                    """.formatted(base, base, base, base));
            ConchDoc bizDoc = ConchParser.parse("""
                    conch: biz_consumer
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.16.0
                    base_url: %s
                    title: 业务系统
                    description: 引用授权器
                    credentials: {}
                    auth:
                      use: secret_corp_sso
                      min_version: 1.0.0
                    actions:
                      run:
                        title: 执行
                        description: 调用接口
                        steps:
                          - request: { method: GET, path: /data, headers: { X-Tok: "{{auth.tok}}" } }
                          - set: { ok: "yes" }
                        output: { ok: { type: string, description: 结果 } }
                        examples: [{ input: {}, output: { ok: yes } }]
                        notes: 测试
                        related: []
                    """.formatted(base));
            for (ConchDoc d : List.of(alphaDoc, betaDoc, authDoc, bizDoc)) {
                assertThat(ConchValidator.validate(d, ConchValidator.Context.of(CrabVersion.CURRENT)).errors())
                        .as(d.conch()).isEmpty();
            }

            EngineSettings settings = new EngineSettings(Duration.ofSeconds(4), Duration.ofMinutes(10), 3);
            AtomicReference<String> traceRef = new AtomicReference<>();
            try (SessionManager sessions = new SessionManager(
                    new NopSessionPersistence(), new NopLoginSnapshotStore(), shared, settings, Clock.systemUTC())) {
                ConchRegistry registry = new ConchRegistry();
                registry.put(alphaDoc, Origin.LOCAL);
                registry.put(betaDoc, Origin.LOCAL);
                registry.put(authDoc, Origin.LOCAL);
                registry.put(bizDoc, Origin.LOCAL);
                RuleEngine engine = new RuleEngine(registry, sessions, settings);
                engine.bindDevTraceSink(capturingSink(traceRef));
                engine.useAuthBindings((key, conch, site) -> bizKey.equals(key)
                        ? new AuthBindings.BoundAuth(ssoKey, authDoc, Map.of("username", "sso_admin"), Map.of(), Set.of())
                        : null);

                // 1) oa_alpha 占用账号锁；期间 activeCalls 可见该在途调用。
                Future<ExecutionResult> first = executor.submit(() -> engine.execute(EngineTestSupport.request(
                        Origin.LOCAL, "oa_alpha", "run", "alice_a", Map.of(),
                        new EngineTestSupport.MapAccount(Map.of(), Map.of()))));
                assertThat(holdEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(sessions.activeCalls())
                        .hasSize(1)
                        .first()
                        .satisfies(active -> {
                            assertThat(active.key()).isEqualTo(oaA);
                            assertThat(active.action()).isEqualTo("run");
                            assertThat(active.phase()).isEqualTo("action");
                            assertThat(active.exclusive()).isTrue();
                        });

                // 将新调用的 deadline 缩短为 350ms（不影响已经在途的 first）。
                engine.setCapabilityTimeout(Duration.ofMillis(350));

                // 2) 同账号等待账号锁超时：给出当前账号阶段 + 耗时 + 上限，DevTrace 记 timeout.reason=account_lock。
                traceRef.set(null);
                ExecutionResult sameAccountWait = engine.execute(EngineTestSupport.request(
                        Origin.LOCAL, "oa_alpha", "run", "alice_a", Map.of(),
                        new EngineTestSupport.MapAccount(Map.of(), Map.of())));
                assertThat(sameAccountWait.success()).isFalse();
                assertThat(sameAccountWait.error().code()).isEqualTo(ErrorCode.TIMEOUT);
                assertThat(sameAccountWait.error().message())
                        .startsWith("执行超时：等待账号锁超时")
                        .contains("当前账号已有调用执行中")
                        .contains("能力步骤")
                        .contains("已等待")
                        .contains("能力超时上限 350ms");
                JsonNode sameTrace = ApiJson.tree(traceRef.get());
                assertThat(sameTrace.path("timeout").path("reason").asText()).isEqualTo("account_lock");
                assertThat(sameTrace.path("steps")).isEmpty();

                // 3) 共享身份的另一个包等待同一把锁超时：不泄露 oa_alpha 或 alice_a。
                ExecutionResult siblingWait = engine.execute(EngineTestSupport.request(
                        Origin.LOCAL, "oa_beta", "run", "alice_b", Map.of(),
                        new EngineTestSupport.MapAccount(Map.of(), Map.of())));
                assertThat(siblingWait.success()).isFalse();
                assertThat(siblingWait.error().code()).isEqualTo(ErrorCode.TIMEOUT);
                assertThat(siblingWait.error().message())
                        .startsWith("执行超时：等待账号锁超时")
                        .contains("同会话上有其他调用执行中")
                        .doesNotContain("oa_alpha")
                        .doesNotContain("alice_a");

                // 释放 first 后，activeCalls 自动清空。
                releaseHold.countDown();
                assertThat(first.get(5, TimeUnit.SECONDS).success()).isTrue();
                assertThat(sessions.activeCalls()).isEmpty();

                // 4) 授权器登录步骤超时：对外只说「登录授权超时」，绝不泄露授权器名、账号名或内部路径/步骤。
                traceRef.set(null);
                ExecutionResult authTimeout = engine.execute(EngineTestSupport.request(
                        Origin.LOCAL, "biz_consumer", "run", "biz_user", Map.of(),
                        new EngineTestSupport.MapAccount(Map.of(), Map.of())));
                assertThat(authTimeout.success()).isFalse();
                assertThat(authTimeout.error().code()).isEqualTo(ErrorCode.TIMEOUT);
                assertThat(authTimeout.error().message())
                        .startsWith("执行超时：登录授权超时")
                        .contains("能力超时上限 350ms")
                        .doesNotContain("secret_corp_sso")
                        .doesNotContain("sso_admin")
                        .doesNotContain("/sso-slow");
                assertThat(authTimeout.stepLogs()).isEmpty();
                String authTrace = traceRef.get();
                assertThat(authTrace)
                        .doesNotContain("secret_corp_sso")
                        .doesNotContain("sso_admin")
                        .doesNotContain("/sso-slow");
                assertThat(ApiJson.tree(authTrace).path("timeout").path("phase").asText()).isEqualTo("authenticator");
            }
        } finally {
            releaseHold.countDown();
            server.stop(0);
            executor.shutdownNow();
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void mixedLockWaitReportsLockWaitMsWaitingCountAndExchangePhaseTimeout() throws Exception {
        CountDownLatch holdEntered = new CountDownLatch(1);
        CountDownLatch releaseHold = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = daemonPool("timeout-mixed");
        server.setExecutor(executor);
        server.createContext("/hold", exchange -> {
            holdEntered.countDown();
            try {
                releaseHold.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            reply(exchange, 200, "{\"ok\":\"done\"}");
        });
        server.createContext("/slow", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                for (int i = 0; i < 40; i++) {
                    out.write('x');
                    out.flush();
                    Thread.sleep(60);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        server.createContext("/sso-ok", exchange -> {
            exchange.getResponseHeaders().add("Set-Cookie", "SSO=ok-1234; Path=/");
            reply(exchange, 200, "{\"ok\":true}");
        });
        server.createContext("/exchange-slow", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                for (int i = 0; i < 40; i++) {
                    out.write('e');
                    out.flush();
                    Thread.sleep(60);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            ConchDoc holdDoc = ConchParser.parse("""
                    conch: mixed_oa
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.17.0
                    base_url: %s
                    title: 混合超时测试
                    description: 验证等锁后步骤超时拆分 lockWaitMs
                    credentials: {}
                    actions:
                      hold:
                        title: 占锁
                        description: 占锁测试
                        steps:
                          - request: { method: GET, path: /hold }
                          - set: { ok: "yes" }
                        output: { ok: { type: string, description: 结果 } }
                        examples: [{ input: {}, output: { ok: yes } }]
                        notes: 测试
                        related: []
                      slow:
                        title: 慢步
                        description: 慢步骤
                        steps:
                          - request: { method: GET, path: /slow }
                          - set: { ok: "yes" }
                        output: { ok: { type: string, description: 结果 } }
                        examples: [{ input: {}, output: { ok: yes } }]
                        notes: 测试
                        related: []
                    """.formatted(base));
            ConchDoc authDoc = ConchParser.parse("""
                    conch: fast_sso
                    version: 1.0.0
                    driver: auth
                    min_crab_version: 1.17.0
                    title: 授权器
                    description: 快速登录授权器
                    credentials: {}
                    auth:
                      origins: ["%s"]
                      allow_hosts: ["%s"]
                      exports:
                        tok: { description: 票据 }
                      steps:
                        - request: { method: GET, url: "%s/sso-ok" }
                        - set: { tok: "sso-tok-1234" }
                      alive_check:
                        request: { method: GET, url: "%s/sso-ok" }
                    """.formatted(base, base, base, base));
            ConchDoc exchangeBizDoc = ConchParser.parse("""
                    conch: exchange_biz
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.17.0
                    base_url: %s
                    title: 慢换票业务包
                    description: 验证 auth.exchange 超时报换票阶段
                    credentials: {}
                    auth:
                      use: fast_sso
                      min_version: 1.0.0
                      exchange:
                        - request: { method: GET, path: /exchange-slow }
                    actions:
                      run:
                        title: 执行
                        description: 执行接口
                        steps:
                          - set: { ok: "yes" }
                        output: { ok: { type: string, description: 结果 } }
                        examples: [{ input: {}, output: { ok: yes } }]
                        notes: 测试
                        related: []
                    """.formatted(base));
            SessionKey ssoKey = new SessionKey(Origin.LOCAL, "fast_sso", "sso_u");
            SessionKey bizKey = new SessionKey(Origin.LOCAL, "exchange_biz", "biz_u");
            Map<SessionKey, String> sharedMap = new ConcurrentHashMap<>();
            sharedMap.put(ssoKey, "auth:fast_sso");
            sharedMap.put(bizKey, "auth:fast_sso");
            SharedSessions shared = new SharedSessions() {
                @Override
                public String identityOf(SessionKey key) {
                    return sharedMap.get(key);
                }

                @Override
                public boolean borrows(SessionKey key) {
                    return bizKey.equals(key);
                }

                @Override
                public List<SessionKey> members(String identity) {
                    return sharedMap.entrySet().stream()
                            .filter(e -> identity.equals(e.getValue()))
                            .map(Map.Entry::getKey)
                            .toList();
                }

                @Override
                public List<StoredCookie> load(String identity) {
                    return List.of();
                }

                @Override
                public void save(String identity, List<StoredCookie> cookies) {
                }

                @Override
                public void delete(String identity) {
                }
            };
            EngineSettings settings = new EngineSettings(Duration.ofSeconds(4), Duration.ofMinutes(10), 3);
            AtomicReference<String> traceRef = new AtomicReference<>();
            try (SessionManager sessions = new SessionManager(
                    new NopSessionPersistence(), new NopLoginSnapshotStore(), shared, settings, Clock.systemUTC())) {
                ConchRegistry registry = new ConchRegistry();
                registry.put(holdDoc, Origin.LOCAL);
                registry.put(authDoc, Origin.LOCAL);
                registry.put(exchangeBizDoc, Origin.LOCAL);
                RuleEngine engine = new RuleEngine(registry, sessions, settings);
                engine.bindDevTraceSink(capturingSink(traceRef));
                engine.useAuthBindings((key, conch, site) -> bizKey.equals(key)
                        ? new AuthBindings.BoundAuth(ssoKey, authDoc, Map.of(), Map.of(), Set.of())
                        : null);

                // 1) first 占锁，second 等锁 600ms 后放行 first，second 拿到锁再进入 /slow 撞 900ms deadline
                Future<ExecutionResult> first = executor.submit(() -> engine.execute(EngineTestSupport.request(
                        Origin.LOCAL, "mixed_oa", "hold", "alice", Map.of(),
                        new EngineTestSupport.MapAccount(Map.of(), Map.of()))));
                assertThat(holdEntered.await(5, TimeUnit.SECONDS)).isTrue();

                engine.setCapabilityTimeout(Duration.ofMillis(900));
                Future<ExecutionResult> second = executor.submit(() -> engine.execute(EngineTestSupport.request(
                        Origin.LOCAL, "mixed_oa", "slow", "alice", Map.of(),
                        new EngineTestSupport.MapAccount(Map.of(), Map.of()))));

                // 轮询等待 second 排队并验证 activeCalls.waitingCount >= 1
                long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                int seenWaiting = 0;
                while (System.nanoTime() < waitDeadline) {
                    List<SessionManager.InFlight> active = sessions.activeCalls();
                    if (!active.isEmpty() && active.get(0).waitingCount() > 0) {
                        seenWaiting = active.get(0).waitingCount();
                        break;
                    }
                    Thread.sleep(20);
                }
                assertThat(seenWaiting).isGreaterThanOrEqualTo(1);
                Thread.sleep(600);
                releaseHold.countDown();
                assertThat(first.get(5, TimeUnit.SECONDS).success()).isTrue();

                ExecutionResult secondRes = second.get(5, TimeUnit.SECONDS);
                assertThat(secondRes.success()).isFalse();
                assertThat(secondRes.error().code()).isEqualTo(ErrorCode.TIMEOUT);
                assertThat(secondRes.error().message())
                        .startsWith("执行超时：停在第 0 步 request")
                        .contains("其中等待账号锁");
                JsonNode mixedTrace = ApiJson.tree(traceRef.get());
                assertThat(mixedTrace.path("lockWaitMs").asLong()).isGreaterThanOrEqualTo(500L);
                assertThat(mixedTrace.path("timeout").path("lockWaitMs").asLong()).isGreaterThanOrEqualTo(500L);
                assertThat(mixedTrace.path("outcome").path("ok").asBoolean()).isFalse();
                assertThat(mixedTrace.path("outcome").path("timedOut").asBoolean()).isTrue();
                assertThat(mixedTrace.path("outcome").path("errorCode").asText()).isEqualTo("TIMEOUT");

                // 2) 授权器快速登录成功、业务包 auth.exchange 慢超时 -> 报「换票第 0 步 request」与 phase=exchange
                engine.setCapabilityTimeout(Duration.ofMillis(350));
                traceRef.set(null);
                ExecutionResult exchangeTimeout = engine.execute(EngineTestSupport.request(
                        Origin.LOCAL, "exchange_biz", "run", "biz_u", Map.of(),
                        new EngineTestSupport.MapAccount(Map.of(), Map.of())));
                assertThat(exchangeTimeout.success()).isFalse();
                assertThat(exchangeTimeout.error().code()).isEqualTo(ErrorCode.TIMEOUT);
                assertThat(exchangeTimeout.error().message())
                        .startsWith("执行超时：停在换票第 0 步 request");
                JsonNode exTrace = ApiJson.tree(traceRef.get());
                assertThat(exTrace.path("timeout").path("phase").asText()).isEqualTo("exchange");
            }
        } finally {
            releaseHold.countDown();
            server.stop(0);
            executor.shutdownNow();
        }
    }

    private static String simpleConch(String name, String base, String path) {
        return """
                conch: %s
                version: 1.0.0
                driver: http
                min_crab_version: 1.16.0
                base_url: %s
                title: 测试系统
                description: 锁等待诊断测试
                credentials: {}
                actions:
                  run:
                    title: 执行
                    description: 执行测试接口
                    steps:
                      - request: { method: GET, path: %s }
                      - set: { ok: "yes" }
                    output: { ok: { type: string, description: 结果 } }
                    examples: [{ input: {}, output: { ok: yes } }]
                    notes: 测试
                    related: []
                """.formatted(name, base, path);
    }

    private static DevTraceSink capturingSink(AtomicReference<String> ref) {
        return new DevTraceSink() {
            @Override
            public DevTraceDraft open(ExecutionRequest request) {
                return new DevTraceDraft(Instant.parse("2026-12-02T00:00:00Z"));
            }

            @Override
            public void save(ExecutionRequest request, Instant expiresAt, String body) {
                ref.set(body);
            }
        };
    }

    private static ExecutorService daemonPool(String prefix) {
        return Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, prefix);
            t.setDaemon(true);
            return t;
        });
    }

    private static void reply(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        } finally {
            exchange.close();
        }
    }
}
