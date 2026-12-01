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
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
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
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class AgUiHttpEndToEndTest {

    private static final ModelSpec MODEL = ModelSpec.custom("mock-agui-model", 32_000, 2048);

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

    private URI startServer(AgUiRunner runner) throws Exception {
        serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverExecutor);
        server.createContext("/ag-ui", AgUiJdkHttpHandler.of(runner));
        server.start();
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/ag-ui");
    }

    @Test
    void streamsFullLifecycleAndInitialStateSnapshotOnSubsequentTurn() throws Exception {
        AtomicInteger callCount = new AtomicInteger();
        LlmProvider provider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            int turn = callCount.incrementAndGet();
            if (turn == 1) {
                onEvent.accept(new StreamEvent.ThinkingDelta("Need cart tool"));
                onEvent.accept(new StreamEvent.ToolCallStart(0, "tc-1", "add_item"));
                onEvent.accept(new StreamEvent.ToolCallDelta(0, "tc-1", "{\"item\":\"coffee\"}"));
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        ContentBlock.ThinkingBlock.of("Need cart tool"),
                                        new ContentBlock.ToolCallBlock("tc-1", "add_item", "{\"item\":\"coffee\"}")
                                ),
                                StopReason.TOOL_USE,
                                new TokenUsage(10, 5, 0, 0),
                                Map.of()
                        ),
                        StopReason.TOOL_USE,
                        new TokenUsage(10, 5, 0, 0),
                        MODEL.id()
                );
            }
            String reply = turn == 2 ? "Added coffee." : "Cart still has coffee.";
            onEvent.accept(new StreamEvent.TextDelta(reply));
            return new ChatResponse(
                    Message.AssistantMessage.text(reply),
                    StopReason.END_TURN,
                    new TokenUsage(12, 6, 0, 0),
                    MODEL.id()
            );
        };

        AgentTool addItemTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("add_item", "Add item to cart", JsonNodeFactory.instance.objectNode());
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.okWithState(
                        "Added " + arguments.get("item"),
                        "cart",
                        Map.of("lastItem", String.valueOf(arguments.get("item")), "count", 1)
                );
            }
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(addItemTool)
                .permissionPolicy(PermissionPolicy.failClosed().allow("add_item").build())
                .build();

        URI baseUri = startServer(AgUiRunner.builder(runtime).build());

        // Turn 1: full reasoning -> tool call -> state delta -> text sequence
        List<JsonNode> turn1Events = postSse(baseUri.resolve("/ag-ui/run"), """
                {"threadId":"thread-e2e-1","runId":"run-1","messages":[{"role":"user","content":"Add coffee"}]}
                """);
        List<String> turn1Types = turn1Events.stream().map(n -> n.get("type").asText()).toList();
        assertEquals(List.of(
                "RUN_STARTED",
                "STEP_STARTED",
                "REASONING_START",
                "REASONING_MESSAGE_START",
                "REASONING_MESSAGE_CONTENT",
                "REASONING_MESSAGE_END",
                "REASONING_END",
                "TOOL_CALL_START",
                "TOOL_CALL_ARGS",
                "TOOL_CALL_END",
                "STATE_DELTA",
                "TOOL_CALL_RESULT",
                "STEP_FINISHED",
                "STEP_STARTED",
                "TEXT_MESSAGE_START",
                "TEXT_MESSAGE_CONTENT",
                "TEXT_MESSAGE_END",
                "STEP_FINISHED",
                "RUN_FINISHED"
        ), turn1Types);

        // Turn 2 on same threadId: must emit STATE_SNAPSHOT right after RUN_STARTED
        List<JsonNode> turn2Events = postSse(baseUri, """
                {"threadId":"thread-e2e-1","runId":"run-2","messages":[{"role":"user","content":"Check cart"}]}
                """);
        assertEquals("RUN_STARTED", turn2Events.get(0).get("type").asText());
        assertEquals("STATE_SNAPSHOT", turn2Events.get(1).get("type").asText());
        assertEquals("coffee", turn2Events.get(1).get("snapshot").get("cart").get("lastItem").asText());
        assertEquals("RUN_FINISHED", turn2Events.get(turn2Events.size() - 1).get("type").asText());
    }

    @Test
    void concurrentHitlApprovalUnblocksSensitiveTool() throws Exception {
        AgUiApprovalBroker broker = new AgUiApprovalBroker(Duration.ofSeconds(10));
        AtomicInteger step = new AtomicInteger();
        LlmProvider provider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-del", "delete_file", "{\"path\":\"/tmp/x\"}")),
                                StopReason.TOOL_USE,
                                TokenUsage.ZERO,
                                Map.of()
                        ),
                        StopReason.TOOL_USE,
                        TokenUsage.ZERO,
                        MODEL.id()
                );
            }
            onEvent.accept(new StreamEvent.TextDelta("Deleted."));
            return new ChatResponse(Message.AssistantMessage.text("Deleted."), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool deleteTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("delete_file", "Delete file", JsonNodeFactory.instance.objectNode());
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return ToolResult.ok("File removed");
            }
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(provider)
                .model(MODEL)
                .tool(deleteTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("delete_file").build())
                .approvalHandler(broker)
                .build();

        URI baseUri = startServer(AgUiRunner.builder(runtime).approvalBroker(broker).build());

        List<JsonNode> events = new CopyOnWriteArrayList<>();
        CountDownLatch approvalSeen = new CountDownLatch(1);
        StringBuilder approvalIdHolder = new StringBuilder();

        Thread clientThread = HuskyExecutors.startThread(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(baseUri.resolve("/ag-ui/run"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"threadId\":\"thread-hitl\",\"messages\":[{\"role\":\"user\",\"content\":\"delete it\"}]}"))
                        .build();
                HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(200, resp.statusCode());
                try (InputStream is = resp.body()) {
                    AgUiSseCodec.readSseStream(is, AbortSignal.none(), node -> {
                        events.add(node);
                        if ("CUSTOM".equals(node.get("type").asText())
                                && "openhusky:approval_requested".equals(node.get("name").asText())) {
                            approvalIdHolder.append(node.get("value").get("approvalId").asText());
                            approvalSeen.countDown();
                        }
                    });
                }
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(approvalSeen.await(5, TimeUnit.SECONDS), "Timed out waiting for approval request event");
        String approveBody = "{\"approvalId\":\"" + approvalIdHolder + "\",\"decision\":\"APPROVE_ONCE\"}";
        HttpResponse<String> approveResp = postJson(baseUri.resolve("/ag-ui/approve"), approveBody);
        assertEquals(200, approveResp.statusCode());
        assertTrue(approveResp.body().contains("\"resolved\":true"));

        clientThread.join(5000);
        assertFalse(clientThread.isAlive());

        assertTrue(events.stream().anyMatch(n ->
                "CUSTOM".equals(n.get("type").asText())
                        && "openhusky:approval_resolved".equals(n.get("name").asText())
                        && n.get("value").get("approved").asBoolean()));
        assertTrue(events.stream().anyMatch(n ->
                "TOOL_CALL_RESULT".equals(n.get("type").asText())
                        && "File removed".equals(n.get("content").asText())));
        assertEquals("RUN_FINISHED", events.get(events.size() - 1).get("type").asText());
    }

    @Test
    void midRunSteerAndAbortAndErrorStatusCodes() throws Exception {
        CountDownLatch tool1Started = new CountDownLatch(1);
        CountDownLatch steerSent = new CountDownLatch(1);
        AtomicInteger turn = new AtomicInteger();

        LlmProvider steerProvider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            if (turn.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("c1", "slow_tool", "{}"),
                                        new ContentBlock.ToolCallBlock("c2", "slow_tool", "{}")
                                ),
                                StopReason.TOOL_USE,
                                TokenUsage.ZERO,
                                Map.of()
                        ),
                        StopReason.TOOL_USE,
                        TokenUsage.ZERO,
                        MODEL.id()
                );
            }
            onEvent.accept(new StreamEvent.TextDelta("Steered!"));
            return new ChatResponse(Message.AssistantMessage.text("Steered!"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool slowTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("slow_tool", "Slow tool", JsonNodeFactory.instance.objectNode());
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                tool1Started.countDown();
                try {
                    assertTrue(steerSent.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return ToolResult.ok("done");
            }
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .provider(steerProvider)
                .model(MODEL)
                .tool(slowTool)
                .permissionPolicy(PermissionPolicy.failClosed().allow("slow_tool").build())
                .build();

        URI baseUri = startServer(AgUiRunner.builder(runtime).build());

        List<JsonNode> steerEvents = new CopyOnWriteArrayList<>();
        Thread steerClient = HuskyExecutors.startThread(() -> {
            try {
                steerEvents.addAll(postSse(baseUri.resolve("/ag-ui/run"),
                        "{\"threadId\":\"thread-steer\",\"messages\":[{\"role\":\"user\",\"content\":\"go\"}]}"));
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(tool1Started.await(5, TimeUnit.SECONDS));
        HttpResponse<String> steerResp = postJson(baseUri.resolve("/ag-ui/steer"),
                "{\"threadId\":\"thread-steer\",\"instruction\":\"skip second tool\"}");
        assertEquals(200, steerResp.statusCode());
        assertTrue(steerResp.body().contains("\"accepted\":true"));
        steerSent.countDown();

        steerClient.join(5000);
        assertTrue(steerEvents.stream().anyMatch(n ->
                "CUSTOM".equals(n.get("type").asText())
                        && "openhusky:steering_applied".equals(n.get("name").asText())
                        && n.get("value").get("skippedToolsCount").asInt() == 1));

        // Now test mid-run /abort
        server.stop(0);
        HuskyExecutors.close(serverExecutor);

        CountDownLatch abortRunEntered = new CountDownLatch(1);
        LlmProvider blockingProvider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            abortRunEntered.countDown();
            while (!signal.isAborted()) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            signal.throwIfAborted();
            return new ChatResponse(Message.AssistantMessage.text("unreachable"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        AgentRuntime abortRuntime = AgentRuntime.builder().provider(blockingProvider).model(MODEL).build();
        URI abortUri = startServer(AgUiRunner.builder(abortRuntime).build());

        List<JsonNode> abortEvents = new CopyOnWriteArrayList<>();
        Thread abortClient = HuskyExecutors.startThread(() -> {
            try {
                abortEvents.addAll(postSse(abortUri.resolve("/ag-ui/run"),
                        "{\"threadId\":\"thread-abort\",\"messages\":[{\"role\":\"user\",\"content\":\"wait\"}]}"));
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(abortRunEntered.await(5, TimeUnit.SECONDS));
        HttpResponse<String> abortResp = postJson(abortUri.resolve("/ag-ui/abort"),
                "{\"threadId\":\"thread-abort\",\"reason\":\"user stopped\"}");
        assertEquals(200, abortResp.statusCode());
        assertTrue(abortResp.body().contains("\"aborted\":true"));

        abortClient.join(5000);
        JsonNode last = abortEvents.get(abortEvents.size() - 1);
        assertEquals("RUN_FINISHED", last.get("type").asText());
        assertEquals("aborted", last.get("outcome").asText());

        // CORS OPTIONS, 400, 404, 405 checks
        HttpResponse<String> optResp = httpClient.send(
                HttpRequest.newBuilder(abortUri.resolve("/ag-ui/run")).method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(204, optResp.statusCode());
        assertEquals("*", optResp.headers().firstValue("Access-Control-Allow-Origin").orElse(""));

        HttpResponse<String> badJsonResp = postJson(abortUri.resolve("/ag-ui/run"), "{bad");
        assertEquals(400, badJsonResp.statusCode());

        HttpResponse<String> notFoundResp = postJson(abortUri.resolve("/ag-ui/unknown"), "{}");
        assertEquals(404, notFoundResp.statusCode());

        HttpResponse<String> methodNotAllowed = httpClient.send(
                HttpRequest.newBuilder(abortUri.resolve("/ag-ui/run")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(405, methodNotAllowed.statusCode());
    }

    @Test
    void customSessionResolverAndIsRunningTrackActiveThread() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        LlmProvider provider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            entered.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            onEvent.accept(new StreamEvent.TextDelta("Resolved!"));
            return new ChatResponse(Message.AssistantMessage.text("Resolved!"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentRuntime defaultRuntime = AgentRuntime.builder().provider(provider).model(MODEL).build();
        AgentRuntime customRuntime = AgentRuntime.builder().provider(provider).model(MODEL).build();
        var customSession = customRuntime.openSession("custom-thread-1", dev.openhusky.core.tool.Principal.anonymous());

        AgUiRunner runner = AgUiRunner.builder(defaultRuntime)
                .sessionResolver((input, principal) -> customSession)
                .build();

        assertFalse(runner.isRunning("custom-thread-1"));
        assertFalse(runner.isRunning(null));
        assertFalse(runner.isRunning(" "));

        URI baseUri = startServer(runner);
        List<JsonNode> events = new CopyOnWriteArrayList<>();
        Thread client = HuskyExecutors.startThread(() -> {
            try {
                events.addAll(postSse(baseUri.resolve("/ag-ui/run"),
                        "{\"threadId\":\"custom-thread-1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"));
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(entered.await(5, TimeUnit.SECONDS));
        assertTrue(runner.isRunning("custom-thread-1"));
        release.countDown();
        client.join(5000);
        assertFalse(runner.isRunning("custom-thread-1"));
        assertEquals("RUN_FINISHED", events.get(events.size() - 1).get("type").asText());
        assertFalse(customSession.history().isEmpty());
    }

    @Test
    void rejectsOversizedRequestBodiesWith413() throws Exception {
        AtomicInteger providerCalls = new AtomicInteger();
        LlmProvider provider = (ChatRequest req, AbortSignal signal, Consumer<StreamEvent> onEvent) -> {
            providerCalls.incrementAndGet();
            onEvent.accept(new StreamEvent.TextDelta("ok"));
            return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        AgentRuntime runtime = AgentRuntime.builder().provider(provider).model(MODEL).build();
        AgUiRunner runner = AgUiRunner.builder(runtime).build();

        assertThrows(IllegalArgumentException.class,
                () -> AgUiJdkHttpHandler.builder(runner).maxRequestBodyBytes(0));
        assertThrows(IllegalArgumentException.class,
                () -> AgUiJdkHttpHandler.builder(runner).maxRequestBodyBytes(-1));

        serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverExecutor);
        server.createContext("/ag-ui", AgUiJdkHttpHandler.builder(runner).maxRequestBodyBytes(128).build());
        server.start();
        URI baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());

        String oversizedRun = "{\"threadId\":\"t1\",\"messages\":[{\"role\":\"user\",\"content\":\""
                + "x".repeat(200) + "\"}]}";
        HttpResponse<String> fixedLengthResp = postJson(baseUri.resolve("/ag-ui/run"), oversizedRun);
        assertEquals(413, fixedLengthResp.statusCode());
        assertTrue(fixedLengthResp.body().contains("128"));

        // Chunked transfer encoding (no Content-Length header) must also be rejected with 413
        byte[] oversizedBytes = oversizedRun.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        HttpRequest chunkedReq = HttpRequest.newBuilder(baseUri.resolve("/ag-ui/run"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(oversizedBytes)))
                .build();
        HttpResponse<String> chunkedResp = httpClient.send(chunkedReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(413, chunkedResp.statusCode());

        // Control routes (/steer) also enforce the same limit
        String oversizedSteer = "{\"threadId\":\"t1\",\"instruction\":\"" + "y".repeat(200) + "\"}";
        HttpResponse<String> steerResp = postJson(baseUri.resolve("/ag-ui/steer"), oversizedSteer);
        assertEquals(413, steerResp.statusCode());
        assertEquals(0, providerCalls.get());

        // Valid payload within the 128-byte limit succeeds
        List<JsonNode> events = postSse(baseUri.resolve("/ag-ui/run"),
                "{\"threadId\":\"t1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        assertEquals("RUN_FINISHED", events.get(events.size() - 1).get("type").asText());
        assertEquals(1, providerCalls.get());
    }

    private List<JsonNode> postSse(URI uri, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, resp.statusCode());
        assertTrue(resp.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
        List<JsonNode> out = new CopyOnWriteArrayList<>();
        try (InputStream is = resp.body()) {
            AgUiSseCodec.readSseStream(is, AbortSignal.none(), out::add);
        }
        return out;
    }

    private HttpResponse<String> postJson(URI uri, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
