package dev.hermit.crab.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.crab.http.HttpMessageLimits;
import dev.hermit.crab.store.Origin;

/** 连不上、等不到连接、正文超限这几种上游故障的错误码、文案和资源占用。 */
class UpstreamFailureEngineTest {

    private static final int HUGE_BODY = 64 * 1024 * 1024;

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void connectTimeoutIsAnUpstreamErrorEvenWithoutTimeoutMs() throws Exception {
        try (Hanging hanging = new Hanging()) {
            ExecutionResult result = run(hanging.base(), """
                    - request: { method: GET, path: /t }
                    """, Duration.ofMillis(400));
            assertThat(result.success()).isFalse();
            assertThat(result.error().code()).as(result.error().message()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(result.error().message()).isEqualTo(HttpCalls.CONNECT_TIMEOUT);
            assertThat(result.durationMillis()).isLessThan(5_000L);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void connectRetriesStillEndAsUpstreamError() throws Exception {
        try (Hanging hanging = new Hanging()) {
            ExecutionResult result = run(hanging.base(), """
                    - request: { method: GET, path: /t, retry: { times: 2, delay_ms: 50, on: [connect] } }
                    """, Duration.ofMillis(400));
            assertThat(result.success()).isFalse();
            assertThat(result.error().code()).as(result.error().message()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(result.error().message()).isEqualTo(HttpCalls.CONNECT_TIMEOUT);
            // 三次建连各等 400 ms。
            assertThat(result.durationMillis()).isBetween(1_000L, 8_000L);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shortTimeoutMsDoesNotTurnAConnectTimeoutIntoAStepTimeout() throws Exception {
        try (Hanging hanging = new Hanging()) {
            ExecutionResult result = run(hanging.base(), """
                    - request: { method: GET, path: /t, timeout_ms: 300 }
                    """, Duration.ofMillis(800));
            assertThat(result.error().code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(result.error().message()).isEqualTo(HttpCalls.CONNECT_TIMEOUT);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void waitingForAPooledConnectionHasItsOwnMessage() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = Executors.newCachedThreadPool();
        CountDownLatch held = new CountDownLatch(1);
        server.setExecutor(executor);
        server.createContext("/hold", exchange -> {
            held.countDown();
            sleep(2_000);
            reply(exchange, "ok");
        });
        server.start();
        ExecutorService callers = Executors.newSingleThreadExecutor();
        try (CloseableHttpClient client = HttpClients.custom()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                        .setMaxConnPerRoute(1)
                        .setMaxConnTotal(1)
                        .build())
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .build()) {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/hold";
            URI base = URI.create(url);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            Future<HttpResult> first = callers.submit(
                    () -> HttpCalls.execute(Map.of("url", url), client, () -> { }, base, null, deadline));
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            RuleProblem problem = null;
            try {
                HttpCalls.execute(Map.of("url", url, "timeout_ms", 300), client, () -> { }, base, null, deadline);
            } catch (RuleProblem ex) {
                problem = ex;
            }
            assertThat(problem).isNotNull();
            assertThat(problem.code).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(problem.summary).isEqualTo(HttpCalls.POOL_WAIT_TIMEOUT);
            assertThat(first.get(10, TimeUnit.SECONDS).status()).isEqualTo(200);
        } finally {
            callers.shutdownNow();
            server.stop(0);
            executor.shutdownNow();
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void oversizedBodyStopsTheTransferInsteadOfDrainingIt() throws Exception {
        assertStopsEarly(true);
        assertStopsEarly(false);
    }

    private static void assertStopsEarly(boolean chunked) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = Executors.newCachedThreadPool();
        AtomicLong written = new AtomicLong();
        CountDownLatch done = new CountDownLatch(1);
        server.setExecutor(executor);
        server.createContext("/big", exchange -> {
            byte[] chunk = new byte[64 * 1024];
            try {
                exchange.sendResponseHeaders(200, chunked ? 0 : HUGE_BODY);
                OutputStream out = exchange.getResponseBody();
                while (written.get() < HUGE_BODY) {
                    out.write(chunk);
                    written.addAndGet(chunk.length);
                }
                out.close();
            } catch (IOException ignored) {
                // Crab 中止了连接。
            } finally {
                done.countDown();
                exchange.close();
            }
        });
        server.start();
        try (SessionManager sessions = new SessionManager(
                new NopSessionPersistence(), EngineSettings.defaults(), Clock.systemUTC())) {
            SessionKey key = new SessionKey(Origin.OFFICIAL, "big", "a");
            assertThat(sessions.tryLock(key, System.nanoTime() + TimeUnit.SECONDS.toNanos(5))).isTrue();
            try {
                String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/big";
                RuleProblem problem = null;
                try {
                    HttpCalls.execute(Map.of("url", url), sessions.client(key), () -> { }, URI.create(url), null,
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(30));
                } catch (RuleProblem ex) {
                    problem = ex;
                }
                assertThat(problem).isNotNull();
                assertThat(problem.summary).isEqualTo("响应体超过 5MB");
                assertThat(done.await(10, TimeUnit.SECONDS)).as("服务端还在写").isTrue();
                assertThat(written.get()).as("chunked=%s 服务端写出的字节", chunked).isLessThan(HUGE_BODY / 2);
            } finally {
                sessions.unlock(key);
            }
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    private static ExecutionResult run(String base, String steps, Duration connect) {
        String yaml = EngineTestSupport.actionConch("hang_conch", "hang", steps, true)
                .replace("min_crab_version: 1.0.0", "min_crab_version: 1.9.0");
        EngineSettings settings = new EngineSettings(
                Duration.ofSeconds(30), Duration.ofMinutes(10), 3, connect, Duration.ofSeconds(5),
                HttpMessageLimits.defaults());
        try (SessionManager sessions = new SessionManager(new NopSessionPersistence(), settings, Clock.systemUTC())) {
            ConchRegistry registry = new ConchRegistry();
            registry.put(ConchParser.parse(yaml));
            RuleEngine engine = new RuleEngine(registry, sessions, settings);
            return engine.execute(EngineTestSupport.request(
                    Origin.OFFICIAL, "hang_conch", "hang", "alice", Map.of(),
                    EngineTestSupport.account("alice", EngineTestSupport.PASSWORD, base)));
        }
    }

    private static void reply(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        try {
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } finally {
            exchange.close();
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** accept 队列塞满后内核不再完成新的握手，连接一直挂着。 */
    private static final class Hanging implements AutoCloseable {
        private final ServerSocket server = new ServerSocket();
        private final List<Socket> fillers = new ArrayList<>();

        Hanging() throws IOException {
            server.bind(new InetSocketAddress("127.0.0.1", 0), 1);
            for (int i = 0; i < 128; i++) {
                Socket filler = new Socket();
                try {
                    filler.connect(server.getLocalSocketAddress(), 200);
                    fillers.add(filler);
                } catch (SocketTimeoutException ex) {
                    filler.close();
                    break;
                }
            }
            assertThat(fillers).isNotEmpty();
        }

        String base() {
            return "http://127.0.0.1:" + server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            for (Socket filler : fillers) {
                filler.close();
            }
            server.close();
        }
    }
}
