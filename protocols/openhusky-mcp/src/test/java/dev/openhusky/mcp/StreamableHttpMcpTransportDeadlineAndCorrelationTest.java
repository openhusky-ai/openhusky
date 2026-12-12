package dev.openhusky.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Offline JDK {@link HttpServer} tests for R08 (SSE match-and-stop, shared deadline &amp; watchdog)
 * and R17 (unified JSON-RPC 2.0 response correlation) in {@link StreamableHttpMcpTransport}.
 */
class StreamableHttpMcpTransportDeadlineAndCorrelationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void sseMatchAndStopReturnsImmediatelyWithoutWaitingForServerEof() throws Exception {
        CountDownLatch holdConnectionOpen = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-r08-match-srv-");
        server.setExecutor(exec);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asText("");
            JsonNode idNode = req.get("id");
            if (handleLifecycle(exchange, method, idNode)) {
                return;
            }
            if ("tools/call".equals(method)) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream os = exchange.getResponseBody()) {
                    // Send a frame with a non-matching id first, then the matching id, then hold open.
                    ObjectNode wrongRes = MAPPER.createObjectNode();
                    wrongRes.put("jsonrpc", "2.0");
                    wrongRes.put("id", 99999);
                    wrongRes.putObject("result").put("isError", false).putArray("content");
                    writeSseEvent(os, MAPPER.writeValueAsString(wrongRes));

                    ObjectNode res = MAPPER.createObjectNode();
                    res.putArray("content").addObject().put("type", "text").put("text", "matched-fast");
                    res.put("isError", false);
                    writeSseEvent(os, jsonRpcResultString(idNode, res));

                    // Keep the HTTP stream open long past any reasonable wait.
                    holdConnectionOpen.await(15, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    // Expected when client closes stream immediately after matching response.
                }
            }
        });
        server.start();
        try {
            int baselineWatchdogs = StreamableHttpMcpTransport.pendingStreamWatchdogCount();
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            try (McpClient client = McpClient.streamableHttp("match-fast", url)) {
                client.initialize();
                long startNanos = System.nanoTime();
                McpModels.CallToolResult result = client.callTool(
                        "echo", Map.of(), Duration.ofSeconds(10), AbortSignal.none(), p -> {});
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

                assertEquals("matched-fast", ((McpModels.TextItem) result.content().get(0)).text());
                assertTrue(elapsedMs < 2_000L, "Expected match-and-stop well before timeout, took " + elapsedMs + "ms");
                assertEquals(1, holdConnectionOpen.getCount(), "Client must return without waiting for latch");
                assertEquals(baselineWatchdogs, StreamableHttpMcpTransport.pendingStreamWatchdogCount());
            }
        } finally {
            holdConnectionOpen.countDown();
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void sseHeadersOnlyStallTimesOutWithinBoundedDeadline() throws Exception {
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-r08-stall-srv-");
        server.setExecutor(exec);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asText("");
            JsonNode idNode = req.get("id");
            if (handleLifecycle(exchange, method, idNode)) {
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.flush();
                releaseServer.await(15, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Expected when watchdog closes stream.
            }
        });
        server.start();
        try {
            int baselineWatchdogs = StreamableHttpMcpTransport.pendingStreamWatchdogCount();
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            try (McpClient client = McpClient.streamableHttp("sse-stall", url)) {
                client.initialize();
                long startNanos = System.nanoTime();
                McpException ex = assertThrows(McpException.class, () -> client.callTool(
                        "hang", Map.of(), Duration.ofMillis(250), AbortSignal.none(), p -> {}));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

                assertTrue(ex.getMessage().toLowerCase().contains("timed out"),
                        "Expected timeout message, got: " + ex.getMessage());
                assertTrue(elapsedMs < 3_000L, "Expected bounded timeout, took " + elapsedMs + "ms");
                assertEquals(baselineWatchdogs, StreamableHttpMcpTransport.pendingStreamWatchdogCount());
            }
        } finally {
            releaseServer.countDown();
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void sseContinuousNotificationsWithoutMatchingResultTimesOutWithinBoundedDeadline() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-r08-notif-srv-");
        server.setExecutor(exec);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asText("");
            JsonNode idNode = req.get("id");
            if (handleLifecycle(exchange, method, idNode)) {
                return;
            }
            String token = req.path("params").path("_meta").path("progressToken").asText("tok");
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                for (int i = 0; i < 100; i++) {
                    writeSseEvent(os, progressJson(token, i * 0.01, "tick-" + i));
                    Thread.sleep(30);
                }
            } catch (Exception ignored) {
                // Expected when watchdog closes stream.
            }
        });
        server.start();
        try {
            int baselineWatchdogs = StreamableHttpMcpTransport.pendingStreamWatchdogCount();
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            List<McpModels.ProgressNotification> seen = new CopyOnWriteArrayList<>();
            try (McpClient client = McpClient.streamableHttp("sse-notif", url)) {
                client.initialize();
                long startNanos = System.nanoTime();
                McpException ex = assertThrows(McpException.class, () -> client.callTool(
                        "trickle", Map.of(), Duration.ofMillis(260), AbortSignal.none(), seen::add));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

                assertTrue(ex.getMessage().toLowerCase().contains("timed out"),
                        "Expected timeout message, got: " + ex.getMessage());
                assertFalse(seen.isEmpty(), "Expected at least one progress notification before timeout");
                assertTrue(elapsedMs < 3_000L, "Expected bounded timeout, took " + elapsedMs + "ms");
                assertEquals(baselineWatchdogs, StreamableHttpMcpTransport.pendingStreamWatchdogCount());
            }
        } finally {
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void plainJsonStalledBodyTimesOutWithinBoundedDeadline() throws Exception {
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-r08-json-stall-srv-");
        server.setExecutor(exec);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asText("");
            JsonNode idNode = req.get("id");
            if (handleLifecycle(exchange, method, idNode)) {
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            // Chunked 200 JSON response that writes a partial prefix and stalls forever.
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("{\"jsonrpc\":\"2.0\",\"id\":".getBytes(StandardCharsets.UTF_8));
                os.flush();
                releaseServer.await(15, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Expected when watchdog closes stream.
            }
        });
        server.start();
        try {
            int baselineWatchdogs = StreamableHttpMcpTransport.pendingStreamWatchdogCount();
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            try (McpClient client = McpClient.streamableHttp("json-stall", url)) {
                client.initialize();
                long startNanos = System.nanoTime();
                McpException ex = assertThrows(McpException.class, () -> client.callTool(
                        "slow_json", Map.of(), Duration.ofMillis(240), AbortSignal.none(), p -> {}));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

                assertTrue(ex.getMessage().toLowerCase().contains("timed out"),
                        "Expected timeout message, got: " + ex.getMessage());
                assertTrue(elapsedMs < 3_000L, "Expected bounded timeout, took " + elapsedMs + "ms");
                assertEquals(baselineWatchdogs, StreamableHttpMcpTransport.pendingStreamWatchdogCount());
            }
        } finally {
            releaseServer.countDown();
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void abortSignalDuringPlainJsonBodyReadThrowsAbortedExceptionPromptly() throws Exception {
        CountDownLatch partialWritten = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-r08-abort-json-srv-");
        server.setExecutor(exec);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asText("");
            JsonNode idNode = req.get("id");
            if (handleLifecycle(exchange, method, idNode)) {
                return;
            }
            if ("notifications/cancelled".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("{\"jsonrpc\":\"2.0\",\"id\":".getBytes(StandardCharsets.UTF_8));
                os.flush();
                partialWritten.countDown();
                releaseServer.await(15, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Expected when abort closes stream.
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            try (McpClient client = McpClient.streamableHttp("abort-json", url)) {
                client.initialize();
                AbortSignal.Controller controller = AbortSignal.create();
                HuskyExecutors.startThread("mcp-abort-trigger", () -> {
                    try {
                        if (partialWritten.await(3, TimeUnit.SECONDS)) {
                            Thread.sleep(30);
                            controller.abort("cancelled during json read");
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                });

                long startNanos = System.nanoTime();
                AbortSignal.AbortedException ex = assertThrows(AbortSignal.AbortedException.class, () -> client.callTool(
                        "slow_json", Map.of(), Duration.ofSeconds(10), controller.signal(), p -> {}));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

                assertEquals("cancelled during json read", ex.getMessage());
                assertTrue(elapsedMs < 2_000L, "Expected prompt abort, took " + elapsedMs + "ms");
            }
        } finally {
            releaseServer.countDown();
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void sharedDeadlineAppliesAcross401AuthRetry() throws Exception {
        AtomicInteger calls = new AtomicInteger(0);
        CountDownLatch releaseServer = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-r08-401-srv-");
        server.setExecutor(exec);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asText("");
            JsonNode idNode = req.get("id");
            if (handleLifecycle(exchange, method, idNode)) {
                return;
            }
            int attempt = calls.incrementAndGet();
            if (attempt == 1) {
                try {
                    Thread.sleep(150);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                byte[] err = "unauthorized".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"mcp\"");
                exchange.sendResponseHeaders(401, err.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.flush();
                releaseServer.await(15, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            McpAuthProvider auth = new McpAuthProvider() {
                private volatile String tok = "tok-1";

                @Override
                public Map<String, String> authorizationHeaders() {
                    return Map.of("Authorization", "Bearer " + tok);
                }

                @Override
                public boolean onUnauthorized(int statusCode,
                                              String wwwAuthenticateHeader,
                                              String failedAuthHeader) {
                    tok = "tok-2";
                    return true;
                }
            };
            StreamableHttpMcpTransport transport = StreamableHttpMcpTransport.builder(url)
                    .authProvider(auth)
                    .build();
            try (McpClient client = McpClient.builder("retry-deadline", transport).build()) {
                client.initialize();
                long startNanos = System.nanoTime();
                McpException ex = assertThrows(McpException.class, () -> client.callTool(
                        "auth_retry", Map.of(), Duration.ofMillis(320), AbortSignal.none(), p -> {}));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                assertTrue(ex.getMessage().toLowerCase().contains("timed out"),
                        "Expected timeout across 401 retry, got: " + ex.getMessage());
                assertEquals(2, calls.get());
                assertTrue(elapsedMs < 3_000L, "Expected bounded shared deadline, took " + elapsedMs + "ms");
            }
        } finally {
            releaseServer.countDown();
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void plainJsonCorrelationValidatesIdsAndProtocolErrorFrames() throws Exception {
        AtomicReference<String> mode = new AtomicReference<>("numeric");
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-r17-corr-srv-");
        server.setExecutor(exec);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asText("");
            JsonNode idNode = req.get("id");
            if (handleLifecycle(exchange, method, idNode)) {
                return;
            }

            ObjectNode result = MAPPER.createObjectNode();
            result.putArray("content").addObject().put("type", "text").put("text", "ok-" + mode.get());
            result.put("isError", false);

            ObjectNode resp = MAPPER.createObjectNode();
            resp.put("jsonrpc", "2.0");
            String m = mode.get();
            if ("numeric".equals(m)) {
                resp.set("id", idNode);
                resp.set("result", result);
            } else if ("string-id".equals(m)) {
                resp.put("id", idNode.asText());
                resp.set("result", result);
            } else if ("wrong-id".equals(m)) {
                resp.put("id", idNode.asLong() + 42L);
                resp.set("result", result);
            } else if ("missing-id".equals(m)) {
                resp.set("result", result);
            } else if ("null-id-result".equals(m)) {
                resp.putNull("id");
                resp.set("result", result);
            } else if ("null-id-error".equals(m)) {
                resp.putNull("id");
                resp.putObject("error").put("code", -32600).put("message", "Invalid Request");
            } else if ("method-present".equals(m)) {
                resp.set("id", idNode);
                resp.put("method", "notifications/progress");
                resp.set("result", result);
            } else if ("missing-result-and-error".equals(m)) {
                resp.set("id", idNode);
            }

            byte[] bytes = MAPPER.writeValueAsBytes(resp);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            try (McpClient client = McpClient.streamableHttp("corr-http", url)) {
                client.initialize();

                // 1. Correct numeric ID
                mode.set("numeric");
                McpModels.CallToolResult numRes = client.callTool("ping", Map.of());
                assertEquals("ok-numeric", ((McpModels.TextItem) numRes.content().get(0)).text());

                // 2. Correct string ID
                mode.set("string-id");
                McpModels.CallToolResult strRes = client.callTool("ping", Map.of());
                assertEquals("ok-string-id", ((McpModels.TextItem) strRes.content().get(0)).text());

                // 3. Wrong ID -> throws McpException
                mode.set("wrong-id");
                McpException wrongIdEx = assertThrows(McpException.class, () -> client.callTool("ping", Map.of()));
                assertTrue(wrongIdEx.getMessage().toLowerCase().contains("mismatch"));

                // 4. Missing ID -> throws McpException
                mode.set("missing-id");
                McpException missingIdEx = assertThrows(McpException.class, () -> client.callTool("ping", Map.of()));
                assertTrue(missingIdEx.getMessage().contains("missing 'id'"));

                // 5. id: null with "result" -> throws McpException
                mode.set("null-id-result");
                McpException nullResultEx = assertThrows(McpException.class, () -> client.callTool("ping", Map.of()));
                assertTrue(nullResultEx.getMessage().contains("null 'id'"));

                // 6. id: null with "error" -> surfaces JSON-RPC error code/message as McpException (never success)
                mode.set("null-id-error");
                McpException nullErrorEx = assertThrows(McpException.class, () -> client.callTool("ping", Map.of()));
                assertEquals(-32600, nullErrorEx.jsonRpcCode());
                assertTrue(nullErrorEx.getMessage().contains("Invalid Request"),
                        "Expected JSON-RPC error message, got: " + nullErrorEx.getMessage());

                // 7. "method" present -> throws McpException
                mode.set("method-present");
                assertThrows(McpException.class, () -> client.callTool("ping", Map.of()));

                // 8. Missing both "result" and "error" -> throws McpException
                mode.set("missing-result-and-error");
                assertThrows(McpException.class, () -> client.callTool("ping", Map.of()));
            }
        } finally {
            server.stop(0);
            HuskyExecutors.close(exec);
        }
    }

    private static boolean handleLifecycle(HttpExchange exchange, String method, JsonNode idNode) throws IOException {
        if ("notifications/initialized".equals(method)) {
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
            return true;
        }
        if ("initialize".equals(method)) {
            exchange.getResponseHeaders().set("Mcp-Session-Id", "sess-test");
            ObjectNode res = MAPPER.createObjectNode();
            res.put("protocolVersion", "2025-11-25");
            res.putObject("serverInfo").put("name", "test-mcp").put("version", "1.0");
            res.putObject("capabilities").putObject("tools");
            byte[] bytes = jsonRpcResultString(idNode, res).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
            return true;
        }
        return false;
    }

    private static String jsonRpcResultString(JsonNode idNode, JsonNode result) throws IOException {
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("jsonrpc", "2.0");
        resp.set("id", idNode);
        resp.set("result", result);
        return MAPPER.writeValueAsString(resp);
    }

    private static String progressJson(String token, double progress, String message) throws IOException {
        ObjectNode notif = MAPPER.createObjectNode();
        notif.put("jsonrpc", "2.0");
        notif.put("method", "notifications/progress");
        ObjectNode params = notif.putObject("params");
        params.put("progressToken", token);
        params.put("progress", progress);
        params.put("total", 1.0);
        params.put("message", message);
        return MAPPER.writeValueAsString(notif);
    }

    private static void writeSseEvent(OutputStream os, String json) throws IOException {
        os.write(("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
        os.flush();
    }
}
