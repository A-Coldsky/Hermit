package dev.hermit.crab.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** 回归验证 McpStdio 读超时不误杀桥接进程、不误报 CRAB_NOT_RUNNING，且连接失败仍报 CRAB_NOT_RUNNING。 */
class McpStdioTest {

    @Test
    void readTimeoutEmitsJsonRpcErrorAndKeepsBridgeAlive() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(pool);
        server.createContext("/mcp", (HttpExchange exchange) -> {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }
            int seq = calls.incrementAndGet();
            if (seq == 1) {
                try {
                    Thread.sleep(350);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = ("{\"jsonrpc\":\"2.0\",\"id\":" + seq + ",\"result\":{\"ok\":true}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            try {
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } catch (IOException ignored) {
                // 客户端超时断开时忽略写回异常。
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\"}\n"
                    + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}\n";
            ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
            ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
            McpStdio bridge = new McpStdio(Duration.ofMillis(120));
            int code = bridge.run(
                    new String[]{"mcp-stdio", "--url", url},
                    Map.of("HERMIT_API_KEY", "test-key")::get,
                    new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                    new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                    new PrintStream(errBytes, true, StandardCharsets.UTF_8));

            String stdout = outBytes.toString(StandardCharsets.UTF_8);
            String stderr = errBytes.toString(StandardCharsets.UTF_8);
            assertThat(code).as("stdout=%s stderr=%s", stdout, stderr).isEqualTo(0);
            assertThat(stderr).doesNotContain(McpStdio.CRAB_NOT_RUNNING);
            String[] lines = stdout.strip().split("\\R");
            assertThat(lines).hasSize(2);
            assertThat(lines[0]).contains("\"id\":1").contains("\"error\"").contains("超时");
            assertThat(lines[1]).contains("\"id\":2").contains("\"ok\":true");
        } finally {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    @Test
    void connectionRefusedStillReportsCrabNotRunningAndExits2() throws Exception {
        // 找一个未监听的本机端口模拟 Crab 未运行。
        int unusedPort;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            unusedPort = probe.getLocalPort();
        }
        String url = "http://127.0.0.1:" + unusedPort + "/mcp";
        String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}\n";
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        int code = new McpStdio(Duration.ofMillis(500)).run(
                new String[]{"mcp-stdio", "--url", url},
                Map.of("HERMIT_API_KEY", "test-key")::get,
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        assertThat(code).isEqualTo(2);
        assertThat(errBytes.toString(StandardCharsets.UTF_8)).contains(McpStdio.CRAB_NOT_RUNNING);
    }
}
