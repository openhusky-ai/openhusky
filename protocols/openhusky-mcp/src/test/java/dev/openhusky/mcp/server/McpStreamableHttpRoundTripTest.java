package dev.openhusky.mcp.server;

import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.mcp.McpClient;
import dev.openhusky.mcp.McpException;
import dev.openhusky.mcp.McpModels;
import dev.openhusky.mcp.McpProtocol;
import dev.openhusky.mcp.McpRequestContext;
import dev.openhusky.mcp.StreamableHttpMcpTransport;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class McpStreamableHttpRoundTripTest {

    @Test
    void fastPathJsonLazySseUpgradeAndDeterministicCancellation() throws Exception {
        AgentTool fastTool = simpleTool("fast_ping", (ctx, args) -> ToolResult.ok("pong"));
        AgentTool progressTool = simpleTool("progress_work", (ctx, args) -> {
            ctx.emitProgress("phase-1");
            ctx.emitProgress("phase-2");
            return ToolResult.ok("done");
        });
        AgentTool slowTool = simpleTool("slow_sse", (ctx, args) -> {
            CountDownLatch abortedLatch = new CountDownLatch(1);
            AutoCloseable reg = ctx.abortSignal().onAbort(abortedLatch::countDown);
            try {
                ctx.emitProgress("started");
                try {
                    abortedLatch.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                ctx.abortSignal().throwIfAborted();
                return ToolResult.ok("completed");
            } finally {
                try {
                    reg.close();
                } catch (Exception ignored) {
                }
            }
        });

        McpServer server = McpServer.builder()
                .serverInfo("http-stateless", "1.0.0")
                .permissionPolicy(PermissionPolicy.allowAll())
                .tool(fastTool)
                .tool(progressTool)
                .tool(slowTool)
                .build();

        try (McpHttpServer http = McpHttpServer.start(server, 0);
             McpClient client = McpClient.builder("http-stateless",
                             StreamableHttpMcpTransport.builder(http.endpointUrl())
                                     .sessionMode(StreamableHttpMcpTransport.SessionMode.STATELESS)
                                     .build())
                     .build()) {

            client.initialize();

            // 1. Fast-path JSON response (verify raw HTTP Content-Type is application/json)
            HttpClient rawHttp = HttpClient.newHttpClient();
            HttpResponse<String> rawFast = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(http.endpointUrl()))
                            .header("Content-Type", "application/json")
                            .header("Accept", McpProtocol.ACCEPT_STREAMABLE_HTTP)
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    McpProtocol.mapper().writeValueAsString(
                                            McpProtocol.request(10, "tools/call",
                                                    McpProtocol.objectNode().put("name", "fast_ping")))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, rawFast.statusCode());
            assertTrue(rawFast.headers().firstValue("Content-Type").orElse("").contains("application/json"));
            JsonNode rawBody = McpProtocol.mapper().readTree(rawFast.body());
            assertEquals("pong", rawBody.path("result").path("content").get(0).path("text").asText());

            // 2. Lazy SSE upgrade when progress fires
            List<String> progressMessages = new CopyOnWriteArrayList<>();
            McpModels.CallToolResult progressRes = client.callTool(
                    "progress_work",
                    Map.of(),
                    Duration.ofSeconds(10),
                    AbortSignal.none(),
                    p -> progressMessages.add(p.message())
            );
            assertEquals("done", assertInstanceOf(McpModels.TextItem.class, progressRes.content().get(0)).text());
            assertEquals(List.of("phase-1", "phase-2"), progressMessages);

            // 3. Deterministic cancellation via initial notifications/progress over SSE
            AbortSignal.Controller abortCtrl = AbortSignal.create();
            CountDownLatch startedLatch = new CountDownLatch(1);
            ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
            try {
                Future<McpModels.CallToolResult> slowFuture = exec.submit(() -> client.callTool(
                        "slow_sse",
                        Map.of(),
                        Duration.ofSeconds(10),
                        abortCtrl.signal(),
                        p -> {
                            if ("started".equals(p.message())) {
                                startedLatch.countDown();
                            }
                        }
                ));
                assertTrue(startedLatch.await(5, TimeUnit.SECONDS), "SSE progress did not arrive");
                abortCtrl.abort("client-cancel");
                var ex = assertThrows(Exception.class, () -> slowFuture.get(5, TimeUnit.SECONDS));
                assertInstanceOf(AbortSignal.AbortedException.class, ex.getCause());
            } finally {
                HuskyExecutors.close(exec);
            }

            // 4. GET -> 405, stateless DELETE -> 405, notification -> 202
            HttpResponse<String> getResp = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(http.endpointUrl())).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(405, getResp.statusCode());

            HttpResponse<String> deleteResp = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(http.endpointUrl())).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(405, deleteResp.statusCode());

            HttpResponse<String> notifResp = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(http.endpointUrl()))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    McpProtocol.mapper().writeValueAsString(
                                            McpProtocol.notification("notifications/initialized", null))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(202, notifResp.statusCode());
        }
    }

    @Test
    void statefulSessionsTenantIsolationExpiryAutoReinitLruEvictionAndDelete() throws Exception {
        McpServer server = McpServer.builder()
                .serverInfo("http-stateful", "1.0.0")
                .stateless(false)
                .maxSessions(2)
                .sessionIdleTtl(Duration.ofMinutes(5))
                .permissionPolicy(PermissionPolicy.allowAll())
                .tool(simpleTool("whoami", (ctx, args) ->
                        ToolResult.ok(ctx.principal().tenantId() + ":" + ctx.principal().id() + ":" + ctx.sessionId())))
                .build();

        try (McpHttpServer http = McpHttpServer.builder(server)
                .port(0)
                .principalResolver(exchange -> {
                    String tenant = exchange.getRequestHeaders().getFirst("X-Tenant");
                    String user = exchange.getRequestHeaders().getFirst("X-User");
                    if (tenant == null || user == null) {
                        throw new McpHttpAuthException(401, "Missing tenant headers", "Bearer realm=\"mcp\"");
                    }
                    return Principal.of(user, tenant);
                })
                .start()) {

            HttpClient rawHttp = HttpClient.newHttpClient();
            McpRequestContext aliceCtx = new McpRequestContext("s", Principal.of("alice", "t1"), Map.of());
            McpRequestContext bobCtx = new McpRequestContext("s", Principal.of("bob", "t2"), Map.of());
            McpRequestContext carolCtx = new McpRequestContext("s", Principal.of("carol", "t3"), Map.of());

            try (McpClient client = McpClient.builder("s",
                            StreamableHttpMcpTransport.builder(http.endpointUrl())
                                    .sessionMode(StreamableHttpMcpTransport.SessionMode.TENANT_SCOPED_STATEFUL)
                                    .authProvider(new dev.openhusky.mcp.McpAuthProvider() {
                                        @Override
                                        public Map<String, String> authorizationHeaders() {
                                            return Map.of("X-Tenant", "default", "X-User", "system");
                                        }

                                        @Override
                                        public Map<String, String> authorizationHeaders(McpRequestContext ctx) {
                                            return Map.of(
                                                    "X-Tenant", ctx.principal().tenantId(),
                                                    "X-User", ctx.principal().id());
                                        }
                                    })
                                    .build())
                    .build()) {

                client.initialize();

                // Alice gets session 1
                McpModels.CallToolResult a1 = client.callTool(
                        "whoami", Map.of(), Duration.ofSeconds(5), AbortSignal.none(), null, aliceCtx);
                String aliceSess1 = extractSessionId(assertInstanceOf(McpModels.TextItem.class, a1.content().get(0)).text());

                // Cross-tenant session hijacking with Alice's sessionId as Bob -> HTTP 403
                HttpResponse<String> hijackResp = rawHttp.send(
                        HttpRequest.newBuilder(URI.create(http.endpointUrl()))
                                .header("Content-Type", "application/json")
                                .header("Accept", McpProtocol.ACCEPT_STREAMABLE_HTTP)
                                .header("X-Tenant", "t2")
                                .header("X-User", "bob")
                                .header(McpProtocol.HEADER_SESSION_ID, aliceSess1)
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        McpProtocol.mapper().writeValueAsString(
                                                McpProtocol.request(1, "ping", null))))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(403, hijackResp.statusCode());

                // Bob gets session 2, then Carol gets session 3 -> maxSessions=2 evicts Alice's session!
                client.callTool("whoami", Map.of(), Duration.ofSeconds(5), AbortSignal.none(), null, bobCtx);
                client.callTool("whoami", Map.of(), Duration.ofSeconds(5), AbortSignal.none(), null, carolCtx);

                // Alice's next call receives HTTP 404 from server and StreamableHttpMcpTransport auto-reinits & retries!
                McpModels.CallToolResult a2 = client.callTool(
                        "whoami", Map.of(), Duration.ofSeconds(5), AbortSignal.none(), null, aliceCtx);
                String aliceSess2 = extractSessionId(assertInstanceOf(McpModels.TextItem.class, a2.content().get(0)).text());
                assertNotEquals(aliceSess1, aliceSess2);

                // Stateful DELETE terminates Alice's current session (204), while Bob's DELETE of Alice's fails (403)
                HttpResponse<String> wrongDelete = rawHttp.send(
                        HttpRequest.newBuilder(URI.create(http.endpointUrl()))
                                .header("X-Tenant", "t2")
                                .header("X-User", "bob")
                                .header(McpProtocol.HEADER_SESSION_ID, aliceSess2)
                                .DELETE()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(403, wrongDelete.statusCode());

                HttpResponse<String> okDelete = rawHttp.send(
                        HttpRequest.newBuilder(URI.create(http.endpointUrl()))
                                .header("X-Tenant", "t1")
                                .header("X-User", "alice")
                                .header(McpProtocol.HEADER_SESSION_ID, aliceSess2)
                                .DELETE()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(204, okDelete.statusCode());
            }
        }
    }

    @Test
    void securityGuardsAuth401Body413Origin403AndNonLoopbackRefusal() throws Exception {
        McpServer server = McpServer.builder()
                .serverInfo("sec", "1.0.0")
                .permissionPolicy(PermissionPolicy.allowAll())
                .tool(simpleTool("ok", (ctx, args) -> ToolResult.ok("ok")))
                .build();

        // Fail-Closed non-loopback refusal without principalResolver
        assertThrows(IllegalStateException.class, () ->
                McpHttpServer.builder(server).host("0.0.0.0").port(0).start());

        try (McpHttpServer http = McpHttpServer.builder(server)
                .port(0)
                .maxRequestBodyBytes(128)
                .principalResolver(exchange -> {
                    String auth = exchange.getRequestHeaders().getFirst("Authorization");
                    if (!"Bearer secret".equals(auth)) {
                        throw new McpHttpAuthException(401, "Invalid token", "Bearer realm=\"test\"");
                    }
                    return Principal.of("valid-user");
                })
                .start()) {

            HttpClient rawHttp = HttpClient.newHttpClient();

            // 401 + WWW-Authenticate
            HttpResponse<String> unauth = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(http.endpointUrl()))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauth.statusCode());
            assertEquals("Bearer realm=\"test\"", unauth.headers().firstValue("WWW-Authenticate").orElse(null));

            // 403 DNS-rebinding Origin guard
            HttpResponse<String> badOrigin = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(http.endpointUrl()))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer secret")
                            .header("Origin", "https://evil.attacker.example")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(403, badOrigin.statusCode());

            // 413 Payload Too Large
            String bigPayload = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"params\":{\"pad\":\""
                    + "x".repeat(256) + "\"}}";
            HttpResponse<String> tooBig = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(http.endpointUrl()))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer secret")
                            .POST(HttpRequest.BodyPublishers.ofString(bigPayload))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(413, tooBig.statusCode());

            // Valid request succeeds
            HttpResponse<String> ok = rawHttp.send(
                    HttpRequest.newBuilder(URI.create(http.endpointUrl()))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer secret")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ok.statusCode());
        }
    }

    private static AgentTool simpleTool(
            String name,
            java.util.function.BiFunction<ToolContext, Map<String, Object>, ToolResult> fn
    ) {
        ToolSpec spec = new ToolSpec(name, name, McpProtocol.objectNode().put("type", "object"));
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return spec;
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }

    private static String extractSessionId(String text) {
        int idx = text.lastIndexOf(':');
        return idx >= 0 ? text.substring(idx + 1) : text;
    }
}
