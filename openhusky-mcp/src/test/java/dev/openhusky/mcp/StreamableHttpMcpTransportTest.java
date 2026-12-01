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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class StreamableHttpMcpTransportTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void directJsonAndSseStreamingWithProgressAndDeleteOnClose() throws Exception {
        AtomicInteger sessionSeq = new AtomicInteger(0);
        AtomicReference<String> lastProtocolHeader = new AtomicReference<>();
        AtomicReference<String> lastAuthHeader = new AtomicReference<>();
        AtomicReference<String> deletedSessionId = new AtomicReference<>();
        CountDownLatch deleteLatch = new CountDownLatch(1);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
        server.setExecutor(serverExecutor);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                deletedSessionId.set(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
                deleteLatch.countDown();
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }

            lastProtocolHeader.set(exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"));
            lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asText("");
            JsonNode idNode = req.get("id");

            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }

            if ("initialize".equals(method)) {
                String sid = "sess-" + sessionSeq.incrementAndGet();
                exchange.getResponseHeaders().set("Mcp-Session-Id", sid);
                ObjectNode res = MAPPER.createObjectNode();
                res.put("protocolVersion", "2025-11-25");
                res.putObject("serverInfo").put("name", "mock-http").put("version", "2.0.0");
                res.putObject("capabilities").putObject("tools");
                sendJsonRpcResult(exchange, idNode, res);
                return;
            }

            if ("tools/list".equals(method)) {
                ObjectNode res = MAPPER.createObjectNode();
                ObjectNode tool = res.putArray("tools").addObject();
                tool.put("name", "stream_report");
                tool.put("description", "Streams progress over SSE");
                tool.putObject("inputSchema").put("type", "object");
                sendJsonRpcResult(exchange, idNode, res);
                return;
            }

            if ("tools/call".equals(method)) {
                String token = req.path("params").path("_meta").path("progressToken").asText("tok");
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream os = exchange.getResponseBody()) {
                    writeSseEvent(os, progressJson(token, 0.25, "step-1"));
                    Thread.sleep(20);
                    writeSseEvent(os, progressJson(token, 1.0, "step-2"));
                    ObjectNode res = MAPPER.createObjectNode();
                    ObjectNode item = res.putArray("content").addObject();
                    item.put("type", "text");
                    item.put("text", "sse-complete");
                    res.put("isError", false);
                    writeSseEvent(os, jsonRpcResultString(idNode, res));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return;
            }

            sendJsonRpcResult(exchange, idNode, MAPPER.createObjectNode());
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        try (McpClient client = McpClient.streamableHttp("mock-http", url, Map.of("Authorization", "Bearer test-token"))) {
            McpModels.ServerInfo info = client.initialize();
            assertEquals("mock-http", info.name());
            assertEquals("2025-11-25", lastProtocolHeader.get());
            assertEquals("Bearer test-token", lastAuthHeader.get());

            List<McpModels.ToolDefinition> tools = client.listTools();
            assertEquals(1, tools.size());
            assertEquals("stream_report", tools.get(0).name());

            List<McpModels.ProgressNotification> progress = new CopyOnWriteArrayList<>();
            McpModels.CallToolResult callRes = client.callTool(
                    "stream_report",
                    Map.of("q", "sales"),
                    Duration.ofSeconds(5),
                    AbortSignal.none(),
                    progress::add
            );
            assertEquals("sse-complete", ((McpModels.TextItem) callRes.content().get(0)).text());
            assertEquals(2, progress.size());
            assertEquals("step-1", progress.get(0).message());
            assertEquals("step-2", progress.get(1).message());
        } finally {
            assertTrue(deleteLatch.await(3, TimeUnit.SECONDS), "Expected DELETE session on close");
            assertEquals("sess-1", deletedSessionId.get());
            server.stop(0);
            HuskyExecutors.close(serverExecutor);
        }
    }

    @Test
    void staleSession404TriggersSingleReinitializeAndRetry() throws Exception {
        AtomicInteger initCount = new AtomicInteger(0);
        AtomicReference<String> activeSession = new AtomicReference<>();
        AtomicBoolean expiredOnce = new AtomicBoolean(false);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
        server.setExecutor(serverExecutor);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                // Verify 405 Method Not Allowed on close is tolerated cleanly.
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asText("");
            JsonNode idNode = req.get("id");

            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if ("initialize".equals(method)) {
                String sid = "session-" + initCount.incrementAndGet();
                activeSession.set(sid);
                exchange.getResponseHeaders().set("Mcp-Session-Id", sid);
                ObjectNode res = MAPPER.createObjectNode();
                res.put("protocolVersion", "2025-11-25");
                res.putObject("serverInfo").put("name", "reinit-server").put("version", "1.0");
                res.putObject("capabilities").putObject("tools");
                sendJsonRpcResult(exchange, idNode, res);
                return;
            }

            String clientSid = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
            if ("session-1".equals(clientSid) && expiredOnce.compareAndSet(false, true)) {
                byte[] err = "Session expired".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(404, err.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(err);
                }
                return;
            }

            assertEquals(activeSession.get(), clientSid);
            ObjectNode res = MAPPER.createObjectNode();
            ObjectNode tool = res.putArray("tools").addObject();
            tool.put("name", "recovered_tool");
            tool.putObject("inputSchema").put("type", "object");
            sendJsonRpcResult(exchange, idNode, res);
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        try (McpClient client = McpClient.streamableHttp("reinit-server", url)) {
            client.initialize();
            List<McpModels.ToolDefinition> tools = client.listTools();
            assertEquals(2, initCount.get());
            assertEquals(1, tools.size());
            assertEquals("recovered_tool", tools.get(0).name());
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExecutor);
        }
    }

    @Test
    void abortSignalCancelsMidSseStreamImmediately() throws Exception {
        CountDownLatch sseStarted = new CountDownLatch(1);
        CountDownLatch cancelledNotifReceived = new CountDownLatch(1);

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ExecutorService serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
        server.setExecutor(serverExecutor);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            JsonNode req = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String method = req.path("method").asText("");
            JsonNode idNode = req.get("id");

            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if ("notifications/cancelled".equals(method)) {
                cancelledNotifReceived.countDown();
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if ("initialize".equals(method)) {
                exchange.getResponseHeaders().set("Mcp-Session-Id", "abort-sess");
                ObjectNode res = MAPPER.createObjectNode();
                res.put("protocolVersion", "2025-11-25");
                res.putObject("serverInfo").put("name", "abort-http").put("version", "1.0");
                res.putObject("capabilities").putObject("tools");
                sendJsonRpcResult(exchange, idNode, res);
                return;
            }
            if ("tools/call".equals(method)) {
                String token = req.path("params").path("_meta").path("progressToken").asText("tok");
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream os = exchange.getResponseBody()) {
                    writeSseEvent(os, progressJson(token, 0.1, "started"));
                    sseStarted.countDown();
                    Thread.sleep(5000);
                } catch (IOException | InterruptedException ignored) {
                    // Client closed stream on abort.
                }
            }
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        try (McpClient client = McpClient.streamableHttp("abort-http", url)) {
            client.initialize();

            AbortSignal.Controller controller = AbortSignal.create();
            HuskyExecutors.startThread(() -> {
                try {
                    if (sseStarted.await(3, TimeUnit.SECONDS)) {
                        Thread.sleep(40);
                        controller.abort("stop sse");
                    }
                } catch (InterruptedException ignored) {
                }
            });

            long t0 = System.nanoTime();
            assertThrows(AbortSignal.AbortedException.class, () ->
                    client.callTool("long_sse", Map.of(), Duration.ofSeconds(10), controller.signal(), p -> {}));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(elapsedMs < 2000, "Expected immediate SSE abort, took " + elapsedMs + "ms");
            assertTrue(cancelledNotifReceived.await(3, TimeUnit.SECONDS), "Expected notifications/cancelled");
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExecutor);
        }
    }

    @Test
    void rejectsOversizedJsonResponseBody() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> StreamableHttpMcpTransport.builder("http://127.0.0.1:1/mcp").maxResponseBodyBytes(0));
        assertThrows(IllegalArgumentException.class,
                () -> StreamableHttpMcpTransport.builder("http://127.0.0.1:1/mcp").maxResponseBodyBytes(-1));

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            JsonNode req = MAPPER.readTree(exchange.getRequestBody());
            String method = req.path("method").asText("");
            JsonNode idNode = req.get("id");

            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if ("initialize".equals(method)) {
                ObjectNode res = MAPPER.createObjectNode();
                res.put("protocolVersion", "2025-11-25");
                res.putObject("serverInfo").put("name", "limit-http").put("version", "1.0");
                res.putObject("capabilities").putObject("tools");
                sendJsonRpcResult(exchange, idNode, res);
                return;
            }
            if ("tools/call".equals(method)) {
                ObjectNode res = MAPPER.createObjectNode();
                res.putArray("content").addObject()
                        .put("type", "text")
                        .put("text", "z".repeat(2048));
                res.put("isError", false);
                sendJsonRpcResult(exchange, idNode, res);
            }
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        StreamableHttpMcpTransport transport = StreamableHttpMcpTransport.builder(url)
                .maxResponseBodyBytes(512)
                .build();
        try (McpClient client = McpClient.builder("limit-http", transport).build()) {
            client.initialize();
            McpException ex = assertThrows(McpException.class, () -> client.callTool("huge", Map.of()));
            assertTrue(ex.getMessage().contains("maxResponseBodyBytes"),
                    "Unexpected exception message: " + ex.getMessage());
        } finally {
            server.stop(0);
        }
    }

    private static void sendJsonRpcResult(HttpExchange exchange, JsonNode idNode, JsonNode result) throws IOException {
        byte[] bytes = jsonRpcResultString(idNode, result).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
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
