package dev.openhusky.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.util.HuskyExecutors;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pure-Java in-repo mock stdio MCP server spawned as a child process by {@link StdioMcpTransportTest}.
 */
public final class MockStdioMcpServer {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ReentrantLock WRITE_LOCK = new ReentrantLock();
    private static final BufferedWriter OUT =
            new BufferedWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8));
    private static final Set<Long> CANCELLED_IDS = ConcurrentHashMap.newKeySet();
    private static final AtomicReference<CompletableFuture<Boolean>> PENDING_PING = new AtomicReference<>();

    public static void main(String[] args) throws Exception {
        for (String arg : args) {
            if ("--crash".equals(arg)) {
                System.err.println("fatal boot failure");
                System.err.flush();
                System.exit(42);
                return;
            }
        }

        // Intentional non-JSON startup banner to test stdout resilience.
        writeRawLine("Mock MCP server booting on stdio...");

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode msg = MAPPER.readTree(line);
                if (msg.has("id") && !msg.has("method")) {
                    CompletableFuture<Boolean> ping = PENDING_PING.getAndSet(null);
                    if (ping != null) {
                        ping.complete(!msg.hasNonNull("error"));
                    }
                    continue;
                }
                String method = msg.path("method").asText("");
                JsonNode idNode = msg.get("id");
                if (idNode == null || idNode.isNull()) {
                    handleNotification(method, msg.path("params"));
                } else {
                    HuskyExecutors.startThread(() -> handleRequest(idNode, method, msg.path("params")));
                }
            }
        }
    }

    private static void handleNotification(String method, JsonNode params) {
        if ("notifications/cancelled".equals(method)) {
            long reqId = params.path("requestId").asLong(-1);
            if (reqId > 0) {
                CANCELLED_IDS.add(reqId);
            }
        }
    }

    private static void handleRequest(JsonNode idNode, String method, JsonNode params) {
        try {
            switch (method) {
                case "initialize" -> sendResult(idNode, buildInitializeResult());
                case "ping" -> sendResult(idNode, MAPPER.createObjectNode());
                case "tools/list" -> sendResult(idNode, buildToolsList(params.path("cursor").asText(null)));
                case "tools/call" -> handleToolCall(idNode, params);
                case "resources/list" -> sendResult(idNode, buildResourcesList());
                case "resources/templates/list" -> sendResult(idNode, buildTemplatesList());
                case "resources/read" -> sendResult(idNode, buildReadResource(params.path("uri").asText("")));
                case "prompts/list" -> sendResult(idNode, buildPromptsList());
                case "prompts/get" -> sendResult(idNode, buildGetPrompt(params.path("name").asText(""), params.path("arguments")));
                default -> sendError(idNode, -32601, "Method not found: " + method);
            }
        } catch (Exception e) {
            sendError(idNode, -32603, "Internal error: " + e.getMessage());
        }
    }

    private static ObjectNode buildInitializeResult() {
        ObjectNode res = MAPPER.createObjectNode();
        res.put("protocolVersion", "2025-11-25");
        res.put("instructions", "Mock stdio MCP server");
        ObjectNode serverInfo = res.putObject("serverInfo");
        serverInfo.put("name", "mock-stdio");
        serverInfo.put("version", "1.0.0");
        ObjectNode caps = res.putObject("capabilities");
        caps.putObject("tools").put("listChanged", true);
        caps.putObject("resources").put("listChanged", false);
        caps.putObject("prompts").put("listChanged", false);
        return res;
    }

    private static ObjectNode buildToolsList(String cursor) {
        ObjectNode res = MAPPER.createObjectNode();
        ArrayNode tools = res.putArray("tools");
        if (cursor == null || cursor.isEmpty()) {
            ObjectNode t1 = tools.addObject();
            t1.put("name", "echo");
            t1.put("description", "Echoes input text");
            ObjectNode s1 = t1.putObject("inputSchema").put("type", "object");
            s1.putObject("properties").putObject("text").put("type", "string").put("description", "Text to echo");
            s1.putArray("required").add("text");
            t1.putObject("annotations").put("readOnlyHint", true);
            res.put("nextCursor", "page2");
        } else if ("page2".equals(cursor)) {
            ObjectNode t2 = tools.addObject();
            t2.put("name", "slow_op");
            t2.put("description", "Slow operation with progress notifications");
            ObjectNode s2 = t2.putObject("inputSchema").put("type", "object");
            s2.putObject("properties").putObject("delayMs").put("type", "integer").put("description", "Delay in milliseconds");

            ObjectNode t3 = tools.addObject();
            t3.put("name", "fast");
            t3.put("description", "Fast operation");
            t3.putObject("inputSchema").put("type", "object");
        }
        return res;
    }

    private static void handleToolCall(JsonNode idNode, JsonNode params) throws Exception {
        String name = params.path("name").asText("");
        JsonNode args = params.path("arguments");
        long reqId = idNode.asLong(-1);

        switch (name) {
            case "echo" -> {
                String text = args.path("text").asText("");
                ObjectNode res = textResult("echo:" + text);
                res.putObject("structuredContent").put("echoed", text);
                sendResult(idNode, res);
            }
            case "fast" -> sendResult(idNode, textResult("fast-ok"));
            case "slow_op" -> {
                String token = params.path("_meta").path("progressToken").asText(null);
                long delayMs = args.path("delayMs").asLong(200);
                boolean pingClient = args.path("pingClient").asBoolean(false);

                if (token != null) {
                    sendProgress(token, 0.5, 1.0, "halfway");
                }
                if (pingClient) {
                    CompletableFuture<Boolean> pingFuture = new CompletableFuture<>();
                    PENDING_PING.set(pingFuture);
                    ObjectNode pingReq = MAPPER.createObjectNode();
                    pingReq.put("jsonrpc", "2.0");
                    pingReq.put("id", "srv-ping-1");
                    pingReq.put("method", "ping");
                    sendJson(pingReq);
                    boolean ok = pingFuture.get(3, TimeUnit.SECONDS);
                    if (!ok) {
                        sendError(idNode, -32000, "Client ping failed");
                        return;
                    }
                }

                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs);
                while (System.nanoTime() < deadline) {
                    if (CANCELLED_IDS.contains(reqId)) {
                        return;
                    }
                    Thread.sleep(15);
                }
                if (token != null) {
                    sendProgress(token, 1.0, 1.0, "done");
                }
                sendResult(idNode, textResult("slow-done"));
            }
            case "emit_tools_changed" -> {
                ObjectNode notif = MAPPER.createObjectNode();
                notif.put("jsonrpc", "2.0");
                notif.put("method", "notifications/tools/list_changed");
                sendJson(notif);
                sendResult(idNode, textResult("notified"));
            }
            case "check_cancelled" -> {
                sendResult(idNode, textResult(CANCELLED_IDS.isEmpty() ? "none" : "cancelled:" + CANCELLED_IDS.size()));
            }
            default -> sendError(idNode, -32602, "Unknown tool: " + name);
        }
    }

    private static ObjectNode buildResourcesList() {
        ObjectNode res = MAPPER.createObjectNode();
        ObjectNode item = res.putArray("resources").addObject();
        item.put("uri", "mem://doc/1");
        item.put("name", "doc1");
        item.put("description", "Sample document");
        item.put("mimeType", "text/plain");
        return res;
    }

    private static ObjectNode buildTemplatesList() {
        ObjectNode res = MAPPER.createObjectNode();
        ObjectNode item = res.putArray("resourceTemplates").addObject();
        item.put("uriTemplate", "mem://doc/{id}");
        item.put("name", "doc-template");
        item.put("description", "Doc template");
        item.put("mimeType", "text/plain");
        return res;
    }

    private static ObjectNode buildReadResource(String uri) {
        ObjectNode res = MAPPER.createObjectNode();
        ObjectNode content = res.putArray("contents").addObject();
        content.put("uri", uri);
        content.put("mimeType", "text/plain");
        content.put("text", "contents-of-" + uri);
        return res;
    }

    private static ObjectNode buildPromptsList() {
        ObjectNode res = MAPPER.createObjectNode();
        ObjectNode prompt = res.putArray("prompts").addObject();
        prompt.put("name", "greet");
        prompt.put("description", "Greeting prompt");
        ObjectNode arg = prompt.putArray("arguments").addObject();
        arg.put("name", "user");
        arg.put("description", "User name");
        arg.put("required", true);
        return res;
    }

    private static ObjectNode buildGetPrompt(String name, JsonNode args) {
        ObjectNode res = MAPPER.createObjectNode();
        res.put("description", "Prompt " + name);
        ObjectNode msg = res.putArray("messages").addObject();
        msg.put("role", "user");
        ObjectNode content = msg.putObject("content");
        content.put("type", "text");
        content.put("text", "Hello " + args.path("user").asText("world"));
        return res;
    }

    private static ObjectNode textResult(String text) {
        ObjectNode res = MAPPER.createObjectNode();
        ObjectNode item = res.putArray("content").addObject();
        item.put("type", "text");
        item.put("text", text);
        res.put("isError", false);
        return res;
    }

    private static void sendProgress(String token, double progress, double total, String message) {
        ObjectNode notif = MAPPER.createObjectNode();
        notif.put("jsonrpc", "2.0");
        notif.put("method", "notifications/progress");
        ObjectNode params = notif.putObject("params");
        params.put("progressToken", token);
        params.put("progress", progress);
        params.put("total", total);
        params.put("message", message);
        sendJson(notif);
    }

    private static void sendResult(JsonNode idNode, JsonNode result) {
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("jsonrpc", "2.0");
        resp.set("id", idNode);
        resp.set("result", result);
        sendJson(resp);
    }

    private static void sendError(JsonNode idNode, int code, String message) {
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("jsonrpc", "2.0");
        resp.set("id", idNode);
        ObjectNode err = resp.putObject("error");
        err.put("code", code);
        err.put("message", message);
        sendJson(resp);
    }

    private static void sendJson(JsonNode node) {
        try {
            writeRawLine(MAPPER.writeValueAsString(node));
        } catch (Exception ignored) {
        }
    }

    private static void writeRawLine(String line) {
        WRITE_LOCK.lock();
        try {
            OUT.write(line);
            OUT.write('\n');
            OUT.flush();
        } catch (Exception ignored) {
        } finally {
            WRITE_LOCK.unlock();
        }
    }
}
