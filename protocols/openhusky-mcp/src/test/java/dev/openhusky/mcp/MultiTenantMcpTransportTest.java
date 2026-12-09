package dev.openhusky.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContextKey;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MultiTenantMcpTransportTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-model", 32_000, 4_096);
    private static final ToolContextKey<String> USER_JWT = ToolContextKey.of("auth.user_jwt", String.class);

    @Test
    void sharedHttpClientReusedByDefaultAndExplicitHttpClientOrTimeoutOverrides() {
        StreamableHttpMcpTransport defaultTransport = StreamableHttpMcpTransport.builder("http://127.0.0.1:9/mcp").build();
        assertSame(ProviderConfig.sharedHttpClient(), defaultTransport.httpClient());

        HttpClient customClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        StreamableHttpMcpTransport explicitClientTransport = StreamableHttpMcpTransport.builder("http://127.0.0.1:9/mcp")
                .httpClient(customClient)
                .build();
        assertSame(customClient, explicitClientTransport.httpClient());

        StreamableHttpMcpTransport explicitTimeoutTransport = StreamableHttpMcpTransport.builder("http://127.0.0.1:9/mcp")
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        assertNotSame(ProviderConfig.sharedHttpClient(), explicitTimeoutTransport.httpClient());
    }

    @Test
    void propagatesPrincipalAndToolContextKeyConcurrentlyAcrossMultiTenantVirtualThreads() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService serverExec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-test-srv-");
        server.setExecutor(serverExec);
        server.createContext("/mcp", exchange -> {
            JsonNode req = readJson(exchange);
            String method = req.path("method").asText();
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            String tenantHdr = exchange.getRequestHeaders().getFirst("X-Tenant-Id");
            String sid = exchange.getRequestHeaders().getFirst(McpProtocol.HEADER_SESSION_ID);

            if ("initialize".equals(method)) {
                ObjectNode res = initResult();
                exchange.getResponseHeaders().set(McpProtocol.HEADER_SESSION_ID, "stateless-ignored");
                sendJson(exchange, 200, jsonRpcResult(req.get("id"), res));
                return;
            }
            if (method.startsWith("notifications/")) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if ("tools/list".equals(method)) {
                sendJson(exchange, 200, jsonRpcResult(req.get("id"), singleToolList("whoami")));
                return;
            }
            if ("tools/call".equals(method)) {
                assertNull(sid, "STATELESS mode must NEVER send Mcp-Session-Id even if server returned one");
                ObjectNode callRes = McpProtocol.objectNode();
                callRes.putArray("content").addObject()
                        .put("type", "text")
                        .put("text", "tenant=" + tenantHdr + "|auth=" + auth);
                sendJson(exchange, 200, jsonRpcResult(req.get("id"), callRes));
                return;
            }
            sendJson(exchange, 404, McpProtocol.objectNode().put("error", "unknown"));
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        McpAuthProvider perTenantAuth = McpAuthProvider.perRequest(ctx -> {
            String jwt = ctx.get(USER_JWT).orElse("system-token");
            return Map.of(
                    "Authorization", "Bearer " + jwt,
                    "X-Tenant-Id", ctx.principal().tenantId()
            );
        });

        try (McpToolkit toolkit = McpToolkit.builder()
                .httpServer("crm", url, Map.of())
                .authProviderFactory(ignored -> perTenantAuth)
                .sessionMode(StreamableHttpMcpTransport.SessionMode.STATELESS)
                .build()) {

            int tenants = 12;
            ExecutorService pool = HuskyExecutors.newVirtualOrCachedExecutor("tenant-caller-");
            try {
                LlmProvider scripted = (req, sig, onEvent) -> {
                    boolean hasToolResult = req.messages().stream().anyMatch(Message.ToolMessage.class::isInstance);
                    if (!hasToolResult) {
                        var am = new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("c1", "mcp__crm__whoami", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of());
                        return new ChatResponse(am, StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
                    }
                    String text = req.messages().stream()
                            .filter(Message.ToolMessage.class::isInstance)
                            .map(Message.ToolMessage.class::cast)
                            .flatMap(tm -> tm.toolResults().stream())
                            .map(ContentBlock.ToolResultBlock::plainText)
                            .findFirst()
                            .orElse("");
                    return new ChatResponse(Message.AssistantMessage.text(text), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
                };

                AgentRuntime runtime = AgentRuntime.builder()
                        .provider(scripted)
                        .model(MODEL)
                        .toolProvider(toolkit.asToolProvider())
                        .permissionPolicy(PermissionPolicy.allowAll())
                        .build();

                List<Future<String>> futures = new ArrayList<>();
                for (int i = 0; i < tenants; i++) {
                    final int idx = i;
                    futures.add(pool.submit(() -> {
                        String tenantId = "tenant-" + idx;
                        String token = "jwt-secret-" + idx;
                        Principal principal = new Principal("user-" + idx, tenantId, Map.of());
                        RunOptions opts = RunOptions.builder().toolAttribute(USER_JWT, token).build();
                        RunResult res = runtime.openSession("sess-" + idx, principal).prompt("who am i?", opts, null);
                        assertEquals("tenant=" + tenantId + "|auth=Bearer " + token, res.finalText());
                        return res.finalText();
                    }));
                }
                for (Future<String> f : futures) {
                    f.get(10, TimeUnit.SECONDS);
                }
            } finally {
                HuskyExecutors.close(pool);
            }
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExec);
        }
    }

    @Test
    void statelessModeDoesNotRetryHttp404AsSessionExpiry() throws Exception {
        AtomicInteger callCount = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            JsonNode req = readJson(exchange);
            String method = req.path("method").asText();
            if ("initialize".equals(method)) {
                exchange.getResponseHeaders().set(McpProtocol.HEADER_SESSION_ID, "ignored-sid");
                sendJson(exchange, 200, jsonRpcResult(req.get("id"), initResult()));
                return;
            }
            if (method.startsWith("notifications/")) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            callCount.incrementAndGet();
            sendJson(exchange, 404, McpProtocol.objectNode().put("error", "not found"));
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";

        try (StreamableHttpMcpTransport transport = StreamableHttpMcpTransport.builder(url)
                .sessionMode(StreamableHttpMcpTransport.SessionMode.STATELESS)
                .build();
             McpClient client = McpClient.builder("s", transport).build()) {
            client.initialize();
            assertNull(transport.sessionId());
            McpException ex = assertThrows(McpException.class, () -> client.callTool("missing", Map.of()));
            assertEquals(404, ex.httpStatus());
            assertEquals(1, callCount.get(), "STATELESS mode must not retry 404");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void tenantScopedStatefulIsolatesSessionsHandlesDelimitersEvictsLruExpiresTtlAndRecovers404WithoutStallingOtherTenants() throws Exception {
        AtomicInteger sessionSeq = new AtomicInteger();
        Set<String> expiredSessions = ConcurrentHashMap.newKeySet();
        AtomicBoolean blockReinitForAlpha = new AtomicBoolean(false);
        CountDownLatch alphaEnteredReinit = new CountDownLatch(1);
        CountDownLatch releaseAlphaReinit = new CountDownLatch(1);
        List<String> seenSessionHeaders = new CopyOnWriteArrayList<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService serverExec = HuskyExecutors.newVirtualOrCachedExecutor("mcp-scoped-srv-");
        server.setExecutor(serverExec);
        server.createContext("/mcp", exchange -> {
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            JsonNode req = readJson(exchange);
            String method = req.path("method").asText();
            String scopeHdr = exchange.getRequestHeaders().getFirst("X-Scope");
            String sid = exchange.getRequestHeaders().getFirst(McpProtocol.HEADER_SESSION_ID);

            if ("initialize".equals(method)) {
                if (blockReinitForAlpha.get() && "alpha:u1".equals(scopeHdr)) {
                    alphaEnteredReinit.countDown();
                    try {
                        releaseAlphaReinit.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
                String newSid = "sid-" + scopeHdr + "-" + sessionSeq.incrementAndGet();
                exchange.getResponseHeaders().set(McpProtocol.HEADER_SESSION_ID, newSid);
                sendJson(exchange, 200, jsonRpcResult(req.get("id"), initResult()));
                return;
            }
            if (method.startsWith("notifications/")) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if ("tools/call".equals(method)) {
                if (sid != null && expiredSessions.contains(sid)) {
                    sendJson(exchange, 404, McpProtocol.objectNode().put("error", "session expired"));
                    return;
                }
                seenSessionHeaders.add(scopeHdr + "=" + sid);
                ObjectNode callRes = McpProtocol.objectNode();
                callRes.putArray("content").addObject()
                        .put("type", "text")
                        .put("text", "sid=" + sid);
                sendJson(exchange, 200, jsonRpcResult(req.get("id"), callRes));
                return;
            }
            sendJson(exchange, 200, jsonRpcResult(req.get("id"), McpProtocol.objectNode()));
        });
        server.start();

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        McpAuthProvider scopeAuth = McpAuthProvider.perRequest(ctx ->
                Map.of("X-Scope", ctx.principal().tenantId() + ":" + ctx.principal().id()));

        // 1. Isolation, delimiter collision safety (("a:b", "c") vs ("a", "b:c")), LRU maxScopedSessions=3, and non-blocking 404 recovery
        try (StreamableHttpMcpTransport transport = StreamableHttpMcpTransport.builder(url)
                .authProvider(scopeAuth)
                .sessionMode(StreamableHttpMcpTransport.SessionMode.TENANT_SCOPED_STATEFUL)
                .maxScopedSessions(3)
                .sessionIdleTtl(Duration.ofMinutes(5))
                .build();
             McpClient client = McpClient.builder("scoped", transport).build()) {

            client.initialize();
            assertNull(transport.sessionId(), "TENANT_SCOPED_STATEFUL returns null for global sessionId()");

            Principal pColon1 = new Principal("c", "a:b", Map.of());
            Principal pColon2 = new Principal("b:c", "a", Map.of());
            McpRequestContext ctx1 = new McpRequestContext("scoped", pColon1, Map.of());
            McpRequestContext ctx2 = new McpRequestContext("scoped", pColon2, Map.of());
            assertNotEquals(ctx1.tenantScopeKey(), ctx2.tenantScopeKey(),
                    "NUL delimiter must prevent ('a:b','c') vs ('a','b:c') collision");

            client.callTool("echo", Map.of(), null, AbortSignal.none(), null, ctx1);
            client.callTool("echo", Map.of(), null, AbortSignal.none(), null, ctx2);
            String sid1 = transport.sessionIdFor(pColon1);
            String sid2 = transport.sessionIdFor(pColon2);
            assertNotNull(sid1);
            assertNotNull(sid2);
            assertNotEquals(sid1, sid2);

            // LRU eviction with maxScopedSessions=3: adding alpha and beta evicts oldest entries (anonymous & pColon1)
            Principal alpha = new Principal("u1", "alpha", Map.of());
            Principal beta = new Principal("u2", "beta", Map.of());
            McpRequestContext alphaCtx = new McpRequestContext("scoped", alpha, Map.of());
            McpRequestContext betaCtx = new McpRequestContext("scoped", beta, Map.of());

            client.callTool("echo", Map.of(), null, AbortSignal.none(), null, alphaCtx);
            client.callTool("echo", Map.of(), null, AbortSignal.none(), null, betaCtx);
            assertTrue(transport.activeScopedSessionCount() <= 3, "LRU cache must stay bounded by maxScopedSessions=3");
            assertNull(transport.sessionIdFor(pColon1), "Oldest tenant scope must be evicted by LRU");

            String alphaOldSid = transport.sessionIdFor(alpha);
            String betaSid = transport.sessionIdFor(beta);
            assertNotNull(alphaOldSid);
            assertNotNull(betaSid);

            // Expire alpha's session and stall alpha's re-initialize; verify beta is NOT blocked!
            expiredSessions.add(alphaOldSid);
            blockReinitForAlpha.set(true);

            ExecutorService pool = HuskyExecutors.newVirtualOrCachedExecutor("scoped-404-");
            try {
                Future<McpModels.CallToolResult> alphaFuture = pool.submit(() ->
                        client.callTool("echo", Map.of(), null, AbortSignal.none(), null, alphaCtx));
                assertTrue(alphaEnteredReinit.await(5, TimeUnit.SECONDS),
                        "Alpha must enter per-scope 404 re-initialization");

                // While alpha is blocked mid-reinit, beta MUST complete immediately without stalling!
                McpModels.CallToolResult betaResult = client.callTool(
                        "echo", Map.of(), null, AbortSignal.none(), null, betaCtx);
                assertEquals("sid=" + betaSid, ((McpModels.TextItem) betaResult.content().get(0)).text());

                // Release alpha re-init and verify alpha recovers with a brand new session ID
                releaseAlphaReinit.countDown();
                McpModels.CallToolResult alphaResult = alphaFuture.get(5, TimeUnit.SECONDS);
                String alphaNewSid = transport.sessionIdFor(alpha);
                assertNotNull(alphaNewSid);
                assertNotEquals(alphaOldSid, alphaNewSid);
                assertEquals("sid=" + alphaNewSid, ((McpModels.TextItem) alphaResult.content().get(0)).text());
            } finally {
                releaseAlphaReinit.countDown();
                HuskyExecutors.close(pool);
            }
        }

        // 2. Idle TTL expiration test with short TTL (200ms)
        try (StreamableHttpMcpTransport ttlTransport = StreamableHttpMcpTransport.builder(url)
                .authProvider(scopeAuth)
                .sessionMode(StreamableHttpMcpTransport.SessionMode.TENANT_SCOPED_STATEFUL)
                .sessionIdleTtl(Duration.ofMillis(200))
                .build();
             McpClient ttlClient = McpClient.builder("ttl", ttlTransport).build()) {

            ttlClient.initialize();
            Principal gamma = new Principal("u3", "gamma", Map.of());
            McpRequestContext gammaCtx = new McpRequestContext("ttl", gamma, Map.of());
            ttlClient.callTool("echo", Map.of(), null, AbortSignal.none(), null, gammaCtx);
            String firstSid = ttlTransport.sessionIdFor(gamma);
            assertNotNull(firstSid);

            Thread.sleep(260);
            assertNull(ttlTransport.sessionIdFor(gamma), "Idle-expired session must return null");
            assertEquals(0, ttlTransport.activeScopedSessionCount());

            ttlClient.callTool("echo", Map.of(), null, AbortSignal.none(), null, gammaCtx);
            String secondSid = ttlTransport.sessionIdFor(gamma);
            assertNotNull(secondSid);
            assertNotEquals(firstSid, secondSid, "Next call after idle TTL must cold-start a fresh session");
        } finally {
            server.stop(0);
            HuskyExecutors.close(serverExec);
        }
    }

    private static JsonNode readJson(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readAllBytes();
        return McpProtocol.mapper().readTree(bytes);
    }

    private static void sendJson(HttpExchange exchange, int status, JsonNode body) throws IOException {
        byte[] bytes = McpProtocol.mapper().writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static ObjectNode jsonRpcResult(JsonNode id, JsonNode result) {
        ObjectNode node = McpProtocol.objectNode();
        node.put("jsonrpc", "2.0");
        node.set("id", id);
        node.set("result", result);
        return node;
    }

    private static ObjectNode initResult() {
        ObjectNode res = McpProtocol.objectNode();
        res.put("protocolVersion", McpProtocol.LATEST_PROTOCOL_VERSION);
        res.putObject("capabilities").putObject("tools");
        res.putObject("serverInfo").put("name", "test-mcp").put("version", "1.0");
        return res;
    }

    private static ObjectNode singleToolList(String name) {
        ObjectNode res = McpProtocol.objectNode();
        ObjectNode tool = res.putArray("tools").addObject();
        tool.put("name", name);
        tool.put("description", "Tool " + name);
        tool.putObject("inputSchema").put("type", "object");
        return res;
    }
}
