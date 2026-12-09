package dev.openhusky.agui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.BranchSnapshot;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AgUiDxAndProjectorTest {

    private static final ModelSpec MODEL = ModelSpec.custom("agui-byok-model", 128_000, 4_096);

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

    private URI startServer(AgUiJdkHttpHandler handler) throws Exception {
        serverExecutor = HuskyExecutors.newVirtualOrCachedExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverExecutor);
        server.createContext("/agui", handler);
        server.start();
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/agui");
    }

    @Test
    void jdkHandlerSupportsByokRunOptionsTransformerHeaderConflict409AndModifiedApprove() throws Exception {
        AtomicReference<ToolContext> capturedToolCtx = new AtomicReference<>();
        AtomicReference<Map<String, Object>> capturedToolArgs = new AtomicReference<>();
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);

        AgentTool queryTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("query_db", "Query DB", JsonNodeFactory.instance.objectNode());
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                capturedToolCtx.set(context);
                capturedToolArgs.set(arguments);
                return ToolResult.okWithDetails("ok", Map.of("rows", 3));
            }
        };

        AtomicInteger step = new AtomicInteger();
        LlmProvider byokProvider = (req, sig, onEvent) -> {
            String lastUser = req.messages().stream()
                    .filter(Message.UserMessage.class::isInstance)
                    .map(Message::plainText)
                    .reduce((a, b) -> b)
                    .orElse("");
            if (lastUser.contains("hold-open")) {
                slowStarted.countDown();
                try {
                    releaseSlow.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new ChatResponse(Message.AssistantMessage.text("released"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
            }
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-db-1", "query_db", "{\"limit\":999}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            onEvent.accept(new StreamEvent.TextDelta("All done: " + lastUser));
            return new ChatResponse(
                    Message.AssistantMessage.text("All done: " + lastUser),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgUiApprovalBroker broker = new AgUiApprovalBroker(Duration.ofSeconds(10));
        // Unbound BYOK runtime (no default llmClient or modelSpec!)
        AgentRuntime runtime = AgentRuntime.builder()
                .tool(queryTool)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("query_db").build())
                .approvalHandler(broker)
                .build();
        AgUiRunner runner = AgUiRunner.builder(runtime)
                .approvalBroker(broker)
                .build();

        AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
                .heartbeatInterval(Duration.ZERO)
                .inputTransformer((exchange, input, principal) -> new AgUiRunInput(
                        input.threadId(),
                        input.runId(),
                        input.state(),
                        List.of(new AgUiRunInput.InputMessage("m1", "user", "[transformed] " + input.extractLatestUserMessage().orElseThrow().plainText())),
                        input.tools(),
                        input.context(),
                        input.forwardedProps()))
                .runOptionsResolver((exchange, input, principal) -> RunOptions.builder()
                        .llmClient(LlmClient.of(byokProvider))
                        .model(MODEL)
                        .build())
                .build();

        URI baseUri = startServer(handler);

        // 1. Validation rejections on /approve
        HttpResponse<String> badBoth = postJson(baseUri.resolve("/agui/approve"),
                "{\"approvalId\":\"a1\",\"decision\":\"APPROVE_ONCE\",\"modifiedArguments\":{\"a\":1},\"modifiedArgumentsJson\":\"{\\\"a\\\":1}\"}");
        assertEquals(400, badBoth.statusCode());

        HttpResponse<String> badRejectWithMod = postJson(baseUri.resolve("/agui/approve"),
                "{\"approvalId\":\"a1\",\"decision\":\"REJECT\",\"modifiedArguments\":{\"a\":1}}");
        assertEquals(400, badRejectWithMod.statusCode());

        HttpResponse<String> badSessionWithMod = postJson(baseUri.resolve("/agui/approve"),
                "{\"approvalId\":\"a1\",\"decision\":\"APPROVE_SESSION\",\"modifiedArgumentsJson\":\"{\\\"a\\\":1}\"}");
        assertEquals(400, badSessionWithMod.statusCode());

        HttpResponse<String> badNonObj = postJson(baseUri.resolve("/agui/approve"),
                "{\"approvalId\":\"a1\",\"decision\":\"APPROVE_ONCE\",\"modifiedArguments\":[1,2]}");
        assertEquals(400, badNonObj.statusCode());

        HttpResponse<String> badJsonStr = postJson(baseUri.resolve("/agui/approve"),
                "{\"approvalId\":\"a1\",\"decision\":\"APPROVE_ONCE\",\"modifiedArgumentsJson\":\"{invalid\"}");
        assertEquals(400, badJsonStr.statusCode());

        // 2. Concurrent run conflict -> HTTP 409
        Future<HttpResponse<String>> slowFuture = serverExecutor.submit(() -> postJson(baseUri.resolve("/agui/run"), """
                {
                  "threadId": "thread-conflict",
                  "runId": "run-slow",
                  "messages": [{"id":"1","role":"user","content":"hold-open"}]
                }
                """));
        assertTrue(slowStarted.await(5, TimeUnit.SECONDS));
        HttpResponse<String> conflictResp = postJson(baseUri.resolve("/agui/run"), """
                {
                  "threadId": "thread-conflict",
                  "runId": "run-dup",
                  "messages": [{"id":"2","role":"user","content":"second"}]
                }
                """);
        assertEquals(409, conflictResp.statusCode());
        releaseSlow.countDown();
        assertEquals(200, slowFuture.get(5, TimeUnit.SECONDS).statusCode());

        // 3. Full BYOK run + AgUiContextKeys + modifiedArguments approve + X-Accel-Buffering: no
        String runPayload = """
                {
                  "threadId": "thread-byok",
                  "runId": "run-byok-1",
                  "state": {"cart": {"items": 2}},
                  "context": [{"description": "locale", "value": "en-US"}],
                  "forwardedProps": {"secretSpoof": "must-not-inject"},
                  "messages": [{"id":"u1","role":"user","content":"run query"}]
                }
                """;
        HttpRequest sseReq = HttpRequest.newBuilder(baseUri.resolve("/agui/run"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(runPayload))
                .build();
        HttpResponse<InputStream> sseResp = httpClient.send(sseReq, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, sseResp.statusCode());
        assertEquals("no", sseResp.headers().firstValue("X-Accel-Buffering").orElse(null));

        List<JsonNode> receivedEvents = new CopyOnWriteArrayList<>();
        try (InputStream body = sseResp.body()) {
            AgUiSseCodec.readSseStream(body, AbortSignal.none(), event -> {
                receivedEvents.add(event);
                if ("CUSTOM".equals(event.path("type").asText())
                        && "openhusky:approval_requested".equals(event.path("name").asText())) {
                    String approvalId = event.path("value").path("approvalId").asText();
                    try {
                        HttpResponse<String> approveResp = postJson(baseUri.resolve("/agui/approve"),
                                "{\"approvalId\":\"" + approvalId + "\",\"decision\":\"APPROVE_ONCE\",\"modifiedArguments\":{\"limit\":5}}");
                        assertEquals(200, approveResp.statusCode());
                    } catch (Exception e) {
                        fail(e);
                    }
                }
            });
        }

        // Verify modified arguments executed
        assertEquals(5, ((Number) capturedToolArgs.get().get("limit")).intValue());

        // Verify AgUiContextKeys injected & forwardedProps NEVER injected
        ToolContext tc = capturedToolCtx.get();
        assertEquals("thread-byok", tc.attribute(AgUiContextKeys.THREAD_ID, String.class).orElseThrow());
        assertEquals("run-byok-1", tc.attribute(AgUiContextKeys.RUN_ID, String.class).orElseThrow());
        assertEquals(Map.of("cart", Map.of("items", 2)), tc.attribute(AgUiContextKeys.STATE, Map.class).orElseThrow());
        assertEquals(List.of(Map.of("description", "locale", "value", "en-US")),
                tc.attribute(AgUiContextKeys.CONTEXT, List.class).orElseThrow());
        assertFalse(tc.attributes().containsKey("forwardedProps"));
        assertFalse(tc.attributes().containsKey("secretSpoof"));

        // Verify openhusky:approval_resolved includes modified=true and effectiveArgumentsJson
        JsonNode resolvedEvent = receivedEvents.stream()
                .filter(e -> "CUSTOM".equals(e.path("type").asText())
                        && "openhusky:approval_resolved".equals(e.path("name").asText()))
                .findFirst().orElseThrow();
        assertTrue(resolvedEvent.path("value").path("approved").asBoolean());
        assertTrue(resolvedEvent.path("value").path("modified").asBoolean());
        assertEquals("{\"limit\":5}", resolvedEvent.path("value").path("effectiveArgumentsJson").asText());

        // Verify inputTransformer ran
        String combinedText = receivedEvents.stream()
                .filter(e -> "TEXT_MESSAGE_CONTENT".equals(e.path("type").asText()))
                .map(e -> e.path("delta").asText())
                .reduce("", String::concat);
        assertTrue(combinedText.contains("[transformed] run query"));
    }

    @Test
    void eventMapperIncludesModifiedFlagsOnApprovalResolved() {
        AgUiEventMapper mapper = new AgUiEventMapper("t1", "r1");
        Instant now = Instant.now();

        List<AgUiEvent> unmodified = mapper.map(new AgentEvent.ApprovalResolved(
                "t1", "r1", "a1", "bash", true, null, false, null, now));
        AgUiEvent.Custom c1 = assertInstanceOf(AgUiEvent.Custom.class, unmodified.get(0));
        @SuppressWarnings("unchecked")
        Map<String, Object> v1 = (Map<String, Object>) c1.value();
        assertEquals(false, v1.get("modified"));
        assertFalse(v1.containsKey("effectiveArgumentsJson"));

        List<AgUiEvent> modified = mapper.map(new AgentEvent.ApprovalResolved(
                "t1", "r1", "a2", "bash", true, null, true, "{\"cmd\":\"ls\"}", now));
        AgUiEvent.Custom c2 = assertInstanceOf(AgUiEvent.Custom.class, modified.get(0));
        @SuppressWarnings("unchecked")
        Map<String, Object> v2 = (Map<String, Object>) c2.value();
        assertEquals(true, v2.get("modified"));
        assertEquals("{\"cmd\":\"ls\"}", v2.get("effectiveArgumentsJson"));

        List<AgUiEvent> finished = mapper.map(new AgentEvent.RunFinished(
                "t1", "r1", StopReason.END_TURN, RunTerminationReason.COMPLETED, TokenUsage.ZERO, 42L, null, now));
        AgUiEvent.RunFinished rf = assertInstanceOf(AgUiEvent.RunFinished.class, finished.get(0));
        assertEquals(42L, rf.metadata().get("durationMs"));
    }

    @Test
    void sessionProjectorPreservesFullUncompactedHistoryMultimodalAndToolMetadata() {
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");
        List<SessionEntry> branch = List.of(
                new SessionEntry.MessageEntry("e1", null, t0, Message.UserMessage.of("   First   question   about   OpenHusky   ")),
                new SessionEntry.MessageEntry("e2", "e1", t0, new Message.AssistantMessage(
                        List.of(
                                ContentBlock.ThinkingBlock.of("Thinking carefully"),
                                new ContentBlock.TextBlock("Calling tool"),
                                new ContentBlock.ToolCallBlock("tc-1", "search", "{\"q\":\"docs\"}")
                        ),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of())),
                new SessionEntry.MessageEntry("e3", "e2", t0, new Message.ToolMessage(
                        List.of(ContentBlock.ToolResultBlock.text("tc-1", "search", "found 2", false)),
                        Map.of(
                                "toolDetails", Map.of("tc-1", Map.of("hits", 2)),
                                "approvalModifications", Map.of("tc-1", "{\"q\":\"docs-safe\"}")
                        ))),
                new SessionEntry.CompactionEntry("c1", "e3", t0, "Compacted summary", "e4", 10, Map.of(), BranchSnapshot.EMPTY),
                new SessionEntry.MessageEntry("e4", "c1", t0, new Message.UserMessage(
                        List.of(
                                new ContentBlock.TextBlock("Look at this image"),
                                ContentBlock.ImageBlock.fromBase64("image/png", "AAAA")
                        ),
                        Map.of()))
        );

        // Must preserve ALL 4 MessageEntries even across CompactionEntry c1
        List<Map<String, Object>> projected = AgUiSessionProjector.toMessages(branch);
        assertEquals(4, projected.size());

        // 1. User text
        assertEquals("user", projected.get(0).get("role"));
        assertEquals("   First   question   about   OpenHusky   ", projected.get(0).get("content"));

        // 2. Assistant with reasoning + text + AG-UI toolCalls
        Map<String, Object> assistant = projected.get(1);
        assertEquals("assistant", assistant.get("role"));
        assertEquals("Calling tool", assistant.get("content"));
        assertEquals("Thinking carefully", assistant.get("reasoning"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tcs = (List<Map<String, Object>>) assistant.get("toolCalls");
        assertEquals(1, tcs.size());
        assertEquals("tc-1", tcs.get(0).get("id"));
        assertEquals("function", tcs.get(0).get("type"));
        @SuppressWarnings("unchecked")
        Map<String, Object> fn = (Map<String, Object>) tcs.get(0).get("function");
        assertEquals("search", fn.get("name"));
        assertEquals("{\"q\":\"docs\"}", fn.get("arguments"));

        // 3. Tool result with details & modifiedArguments
        Map<String, Object> toolMsg = projected.get(2);
        assertEquals("tool", toolMsg.get("role"));
        assertEquals("tc-1", toolMsg.get("toolCallId"));
        assertEquals("search", toolMsg.get("toolName"));
        assertEquals("found 2", toolMsg.get("content"));
        assertEquals(false, toolMsg.get("isError"));
        assertEquals(Map.of("hits", 2), toolMsg.get("details"));
        assertEquals("{\"q\":\"docs-safe\"}", toolMsg.get("modifiedArguments"));

        // 4. Multimodal user message
        Map<String, Object> mmUser = projected.get(3);
        assertEquals("user", mmUser.get("role"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> parts = (List<Map<String, Object>>) mmUser.get("content");
        assertEquals(2, parts.size());
        assertEquals("text", parts.get(0).get("type"));
        assertEquals("binary", parts.get(1).get("type"));
        assertEquals("image/png", parts.get(1).get("mimeType"));
        assertEquals("AAAA", parts.get(1).get("data"));

        // MessagesSnapshot serializes cleanly
        AgUiEvent.MessagesSnapshot snapshot = AgUiSessionProjector.toMessagesSnapshot(branch);
        assertEquals(4, snapshot.messages().size());
        assertTrue(AgUiSseCodec.encodeJson(snapshot).contains("MESSAGES_SNAPSHOT"));

        // deriveTitle falls back to collapsed first user prompt, then prefers SessionInfoEntry
        assertEquals(Optional.of("First question about OpenHusky"), AgUiSessionProjector.deriveTitle(branch));
        List<SessionEntry> withExplicitTitle = new java.util.ArrayList<>(branch);
        withExplicitTitle.add(new SessionEntry.SessionInfoEntry("i1", "e4", t0, "Custom Thread Title", Map.of()));
        assertEquals(Optional.of("Custom Thread Title"), AgUiSessionProjector.deriveTitle(withExplicitTitle));
    }

    private HttpResponse<String> postJson(URI uri, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
