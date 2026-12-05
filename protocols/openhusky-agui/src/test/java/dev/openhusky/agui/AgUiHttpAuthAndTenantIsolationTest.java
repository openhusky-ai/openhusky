package dev.openhusky.agui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionHeader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.InetSocketAddress;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class AgUiHttpAuthAndTenantIsolationTest {

    private static final ModelSpec MODEL = ModelSpec.custom("auth-test-model", 32_000, 2048);

    private HttpServer server;
    private ExecutorService serverExecutor;
    private final HttpClient httpClient = HttpClient.newHttpClient();

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (serverExecutor != null) {
            HuskyExecutors.close(serverExecutor);
        }
    }

    private URI startServer(AgUiRunner runner, AgUiHttpPrincipalResolver authResolver) throws Exception {
        serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverExecutor);
        AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
                .principalResolver(authResolver)
                .heartbeatInterval(Duration.ofMillis(25))
                .build();
        server.createContext("/ag-ui", handler);
        server.start();
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/ag-ui");
    }

    private static AgUiHttpPrincipalResolver bearerTokenResolver() {
        return exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth == null || auth.isBlank()) {
                throw AgUiAuthException.unauthorized("Missing Authorization header");
            }
            return switch (auth) {
                case "Bearer token-acme-alice" -> Principal.of("alice", "acme");
                case "Bearer token-globex-bob" -> Principal.of("bob", "globex");
                case "Bearer token-forbidden" -> throw AgUiAuthException.forbidden("Suspended account");
                case "Bearer token-null" -> null;
                default -> throw AgUiAuthException.unauthorized("Invalid bearer token");
            };
        };
    }

    @Test
    void authResolverEnforces401And403AndNullFailClosedAcrossAllPostRoutes() throws Exception {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        try (AgentRuntime runtime = AgentRuntime.builder().provider(provider).model(MODEL).build()) {
            AgUiRunner runner = AgUiRunner.builder(runtime).build();
            URI baseUri = startServer(runner, bearerTokenResolver());

            Map<String, String> routePayloads = Map.of(
                    "/ag-ui/run", "{\"threadId\":\"t1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                    "/ag-ui/steer", "{\"threadId\":\"t1\",\"instruction\":\"go\"}",
                    "/ag-ui/abort", "{\"threadId\":\"t1\",\"reason\":\"stop\"}",
                    "/ag-ui/approve", "{\"approvalId\":\"ap-1\",\"decision\":\"APPROVE_ONCE\"}"
            );

            for (var entry : routePayloads.entrySet()) {
                String path = entry.getKey();
                String body = entry.getValue();

                // Missing header -> 401 JSON with Connection: close (body unread)
                HttpResponse<String> missing = post(baseUri.resolve(path), body, null);
                assertEquals(401, missing.statusCode(), "Expected 401 for missing auth on " + path);
                assertTrue(missing.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
                assertEquals("close", missing.headers().firstValue("Connection").orElse(""));
                assertTrue(missing.body().contains("Missing Authorization header"));

                // Forbidden -> 403 JSON with Connection: close (body unread)
                HttpResponse<String> forbidden = post(baseUri.resolve(path), body, "Bearer token-forbidden");
                assertEquals(403, forbidden.statusCode(), "Expected 403 for forbidden auth on " + path);
                assertEquals("close", forbidden.headers().firstValue("Connection").orElse(""));
                assertTrue(forbidden.body().contains("Suspended account"));

                // Resolver returning null -> fail-closed 401 JSON with Connection: close
                HttpResponse<String> nullPrincipal = post(baseUri.resolve(path), body, "Bearer token-null");
                assertEquals(401, nullPrincipal.statusCode(), "Expected fail-closed 401 for null principal on " + path);
                assertEquals("close", nullPrincipal.headers().firstValue("Connection").orElse(""));
                assertTrue(nullPrincipal.body().contains("Unauthorized"));
            }
        }
    }

    @Test
    void defaultRunnerAndHttpResolverIgnoreSpoofedForwardedProps() {
        AtomicReference<Principal> seenPrincipal = new AtomicReference<>();
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        AgentTool captureTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("probe", "probe", JsonNodeFactory.instance.objectNode());
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                seenPrincipal.set(context.principal());
                return ToolResult.ok("done");
            }
        };

        AtomicInteger step = new AtomicInteger();
        LlmProvider toolCallingProvider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "probe", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(toolCallingProvider)
                .model(MODEL)
                .tool(captureTool)
                .permissionPolicy(PermissionPolicy.allowAll())
                .build()) {

            AgUiRunner runner = AgUiRunner.builder(runtime).build();
            AgUiRunInput spoofedInput = AgUiRunInput.fromJson("""
                    {
                      "threadId": "spoof-default-runner",
                      "messages": [{"role": "user", "content": "hi"}],
                      "forwardedProps": {"principalId": "admin", "tenantId": "victim-tenant"}
                    }
                    """);

            // Default runner must ignore forwardedProps and resolve Principal.anonymous()
            runner.run(spoofedInput, AbortSignal.none(), ignored -> {});
            assertEquals(Principal.anonymous(), seenPrincipal.get());

            // Explicit authenticatedPrincipal overrides forwardedProps too
            step.set(0);
            AgUiRunInput spoofed2 = AgUiRunInput.fromJson("""
                    {
                      "threadId": "spoof-trusted-principal",
                      "messages": [{"role": "user", "content": "hi"}],
                      "forwardedProps": {"principalId": "admin", "tenantId": "victim-tenant"}
                    }
                    """);
            runner.run(spoofed2, Principal.of("real-user", "real-tenant"), AbortSignal.none(), ignored -> {});
            assertEquals(Principal.of("real-user", "real-tenant"), seenPrincipal.get());
        }
    }

    @Test
    void crossTenantRunSteerAbortApproveReturn403AndSameTenantSucceedsWith200Sse() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        AgUiApprovalBroker broker = new AgUiApprovalBroker(Duration.ofSeconds(10));

        CountDownLatch slowRunEntered = new CountDownLatch(1);
        CountDownLatch releaseSlowRun = new CountDownLatch(1);
        AtomicInteger approvalStep = new AtomicInteger();

        LlmProvider provider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            String prompt = req.messages().get(req.messages().size() - 1).plainText();
            if (prompt.contains("need-approval")) {
                if (approvalStep.incrementAndGet() == 1) {
                    return new ChatResponse(new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("tc-1", "sensitive_op", "{}")),
                            StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
                }
                onEvent.accept(new StreamEvent.TextDelta("Approved and completed"));
                return new ChatResponse(Message.AssistantMessage.text("Approved and completed"),
                        StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            slowRunEntered.countDown();
            try {
                releaseSlowRun.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (signal.isAborted()) {
                signal.throwIfAborted();
            }
            onEvent.accept(new StreamEvent.TextDelta("Slow done"));
            return new ChatResponse(Message.AssistantMessage.text("Slow done"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool sensitiveTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("sensitive_op", "Sensitive operation", JsonNodeFactory.instance.objectNode());
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("executed-for-" + context.principal().tenantId());
            }
        };

        try (AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .tool(sensitiveTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("sensitive_op").build())
                .approvalHandler(broker)
                .build()) {

            AgUiRunner runner = AgUiRunner.builder(runtime).approvalBroker(broker).build();
            URI baseUri = startServer(runner, bearerTokenResolver());

            // 1. Seed acme-owned session and verify cross-tenant /run returns HTTP 403 JSON (NOT 200 SSE!)
            store.create(SessionHeader.builder("thread-1")
                    .tenantId("acme")
                    .principalId("alice")
                    .build());

            HttpResponse<String> crossTenantRun = post(
                    baseUri.resolve("/ag-ui/run"),
                    """
                    {
                      "threadId": "thread-1",
                      "messages": [{"role": "user", "content": "steal session"}],
                      "forwardedProps": {"tenantId": "acme", "principalId": "alice"}
                    }
                    """,
                    "Bearer token-globex-bob"
            );
            assertEquals(403, crossTenantRun.statusCode(),
                    "Cross-tenant /run must return 403 JSON, got: " + crossTenantRun.body());
            assertTrue(crossTenantRun.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
            assertFalse(crossTenantRun.body().contains("acme"), "403 payload must not leak owning tenantId");

            // 2. Start active acme slow run, verify cross-tenant /steer & /abort return 403, while same-tenant /steer & /abort succeed
            Thread slowClient = HuskyExecutors.startThread(() -> {
                try {
                    post(baseUri.resolve("/ag-ui/run"),
                            "{\"threadId\":\"acme-slow-thread\",\"messages\":[{\"role\":\"user\",\"content\":\"wait\"}]}",
                            "Bearer token-acme-alice");
                } catch (Exception e) {
                    fail(e);
                }
            });
            assertTrue(slowRunEntered.await(5, TimeUnit.SECONDS));

            HttpResponse<String> crossSteer = post(
                    baseUri.resolve("/ag-ui/steer"),
                    "{\"threadId\":\"acme-slow-thread\",\"instruction\":\"hijack\"}",
                    "Bearer token-globex-bob"
            );
            assertEquals(403, crossSteer.statusCode());

            HttpResponse<String> crossAbort = post(
                    baseUri.resolve("/ag-ui/abort"),
                    "{\"threadId\":\"acme-slow-thread\",\"reason\":\"dos\"}",
                    "Bearer token-globex-bob"
            );
            assertEquals(403, crossAbort.statusCode());

            HttpResponse<String> ownerSteer = post(
                    baseUri.resolve("/ag-ui/steer"),
                    "{\"threadId\":\"acme-slow-thread\",\"instruction\":\"keep going\"}",
                    "Bearer token-acme-alice"
            );
            assertEquals(200, ownerSteer.statusCode());
            assertTrue(ownerSteer.body().contains("\"accepted\":true"));

            releaseSlowRun.countDown();
            slowClient.join(5000);

            // 3. Same-tenant HITL approval flow: cross-tenant /approve -> 403, same-tenant /approve -> 200, SSE -> 200
            List<JsonNode> hitlEvents = new CopyOnWriteArrayList<>();
            CountDownLatch approvalSeen = new CountDownLatch(1);
            StringBuilder approvalId = new StringBuilder();

            Thread hitlClient = HuskyExecutors.startThread(() -> {
                try {
                    HttpRequest req = HttpRequest.newBuilder(baseUri.resolve("/ag-ui/run"))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer token-acme-alice")
                            .POST(HttpRequest.BodyPublishers.ofString("""
                                    {
                                      "threadId": "acme-hitl-thread",
                                      "messages": [{"role": "user", "content": "need-approval"}],
                                      "forwardedProps": {"tenantId": "globex", "principalId": "bob"}
                                    }
                                    """))
                            .build();
                    HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                    assertEquals(200, resp.statusCode());
                    assertTrue(resp.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
                    try (InputStream is = resp.body()) {
                        AgUiSseCodec.readSseStream(is, AbortSignal.none(), node -> {
                            hitlEvents.add(node);
                            if ("CUSTOM".equals(node.get("type").asText())
                                    && "openhusky:approval_requested".equals(node.get("name").asText())) {
                                approvalId.append(node.get("value").get("approvalId").asText());
                                approvalSeen.countDown();
                            }
                        });
                    }
                } catch (Exception e) {
                    fail(e);
                }
            });

            assertTrue(approvalSeen.await(5, TimeUnit.SECONDS));

            // Cross-tenant /approve must return 403 and MUST NOT resolve the pending approval
            HttpResponse<String> crossApprove = post(
                    baseUri.resolve("/ag-ui/approve"),
                    "{\"approvalId\":\"" + approvalId + "\",\"decision\":\"APPROVE_ONCE\"}",
                    "Bearer token-globex-bob"
            );
            assertEquals(403, crossApprove.statusCode());
            assertTrue(broker.hasPending(approvalId.toString()));

            // Same-tenant /approve succeeds with 200 and unblocks the SSE run
            HttpResponse<String> ownerApprove = post(
                    baseUri.resolve("/ag-ui/approve"),
                    "{\"approvalId\":\"" + approvalId + "\",\"decision\":\"APPROVE_ONCE\"}",
                    "Bearer token-acme-alice"
            );
            assertEquals(200, ownerApprove.statusCode());
            assertTrue(ownerApprove.body().contains("\"resolved\":true"));

            hitlClient.join(5000);
            assertFalse(hitlClient.isAlive());
            assertTrue(hitlEvents.stream().anyMatch(n ->
                    "TOOL_CALL_RESULT".equals(n.get("type").asText())
                            && "executed-for-acme".equals(n.get("content").asText())));
            assertEquals("RUN_FINISHED", hitlEvents.get(hitlEvents.size() - 1).get("type").asText());
        }
    }

    private HttpResponse<String> post(URI uri, String body, String authHeader) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (authHeader != null) {
            builder.header("Authorization", authHeader);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
