package dev.openhusky.agui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.ConcurrentRunPolicy;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Dual-HTTP-Server multi-pod wire tests for RFC-014 Stage 2 ({@code openhusky-agui}).
 *
 * <p>Spins up two independent JDK {@link HttpServer} instances ({@code podA} and {@code podB})
 * with independent {@link AgentRuntime} + {@link AgUiRunner} + {@link AgUiJdkHttpHandler} instances
 * sharing a single {@link InMemorySessionStore}, {@link InMemorySessionLeaseManager},
 * {@link InMemoryRunControlPlane}, and {@link InMemoryEventStreamLog}.</p>
 */
class AgUiDistributedMultiPodTest {

    private static final ModelSpec MODEL = ModelSpec.custom("multi-pod-model", 64_000, 4_096);
    private static final ObjectMapper MAPPER = AgUiSseCodec.objectMapper();

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final List<AutoCloseable> cleanup = new ArrayList<>();

    private record Pod(
            String name,
            AgentRuntime runtime,
            AgUiRunner runner,
            HttpServer server,
            ExecutorService executor,
            URI baseUri
    ) implements AutoCloseable {
        @Override
        public void close() {
            server.stop(0);
            runtime.close();
            HuskyExecutors.close(executor);
        }
    }

    private record SseFrame(String id, JsonNode payload) {}

    @AfterEach
    void tearDown() {
        for (int i = cleanup.size() - 1; i >= 0; i--) {
            try {
                cleanup.get(i).close();
            } catch (Exception ignored) {
                // Best-effort cleanup
            }
        }
        cleanup.clear();
    }

    private Pod startPod(
            String name,
            AgentRuntime runtime,
            EventStreamLog sharedEventLog,
            AgUiHttpPrincipalResolver authResolver,
            AgUiRunOptionsResolver runOptionsResolver
    ) throws Exception {
        AgUiRunner runner = AgUiRunner.builder(runtime)
                .eventStreamLog(sharedEventLog)
                .build();
        AgUiJdkHttpHandler.Builder handlerBuilder = AgUiJdkHttpHandler.builder(runner)
                .heartbeatInterval(Duration.ofMillis(50));
        if (authResolver != null) {
            handlerBuilder.principalResolver(authResolver);
        }
        if (runOptionsResolver != null) {
            handlerBuilder.runOptionsResolver(runOptionsResolver);
        }
        ExecutorService executor = HuskyExecutors.newVirtualOrCachedExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/ag-ui", handlerBuilder.build());
        server.start();
        URI baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/ag-ui");
        Pod pod = new Pod(name, runtime, runner, server, executor, baseUri);
        cleanup.add(pod);
        return pod;
    }

    @Test
    void interTurnHoppingFromPodAToPodBPreservesHistoryStateAndEmitsSequenceIds() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();
        InMemoryEventStreamLog eventLog = new InMemoryEventStreamLog();

        AtomicReference<List<Message>> podBReceivedMessages = new AtomicReference<>();
        AtomicInteger podACalls = new AtomicInteger();

        LlmProvider podAProvider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            if (podACalls.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-1", "save_note", "{\"note\":\"hello-pod-a\"}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            onEvent.accept(new StreamEvent.TextDelta("Saved on Pod A"));
            return new ChatResponse(Message.AssistantMessage.text("Saved on Pod A"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        LlmProvider podBProvider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            podBReceivedMessages.set(List.copyOf(req.messages()));
            onEvent.accept(new StreamEvent.TextDelta("Continued on Pod B"));
            return new ChatResponse(Message.AssistantMessage.text("Continued on Pod B"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool saveNoteTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("save_note", "Save a note", JsonNodeFactory.instance.objectNode());
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.okWithState("ok", "notes", Map.of("latest", String.valueOf(args.get("note"))));
            }
        };

        AgentRuntime runtimeA = AgentRuntime.builder()
                .instanceId("pod-a")
                .provider(podAProvider)
                .model(MODEL)
                .tool(saveNoteTool)
                .permissionPolicy(PermissionPolicy.failClosed().allow("save_note").build())
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(controlPlane)
                .build();
        AgentRuntime runtimeB = AgentRuntime.builder()
                .instanceId("pod-b")
                .provider(podBProvider)
                .model(MODEL)
                .tool(saveNoteTool)
                .permissionPolicy(PermissionPolicy.failClosed().allow("save_note").build())
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(controlPlane)
                .build();

        Pod podA = startPod("pod-a", runtimeA, eventLog, null, null);
        Pod podB = startPod("pod-b", runtimeB, eventLog, null, null);

        // Turn 1 -> Pod A
        List<SseFrame> turn1 = postSseWithIds(podA.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"hop-thread\",\"runId\":\"run-hop-1\",\"messages\":[{\"role\":\"user\",\"content\":\"remember alpha\"}]}",
                null);
        assertFalse(turn1.isEmpty());
        assertEquals("RUN_STARTED", turn1.get(0).payload().get("type").asText());
        assertEquals("1", turn1.get(0).id());
        assertEquals("RUN_FINISHED", turn1.get(turn1.size() - 1).payload().get("type").asText());
        assertMonotonicIds(turn1);

        // Turn 2 -> Pod B
        List<SseFrame> turn2 = postSseWithIds(podB.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"hop-thread\",\"runId\":\"run-hop-2\",\"messages\":[{\"role\":\"user\",\"content\":\"what did I save?\"}]}",
                null);
        assertEquals("RUN_STARTED", turn2.get(0).payload().get("type").asText());
        assertEquals("STATE_SNAPSHOT", turn2.get(1).payload().get("type").asText());
        assertEquals("hello-pod-a", turn2.get(1).payload().get("snapshot").get("notes").get("latest").asText());
        assertEquals("RUN_FINISHED", turn2.get(turn2.size() - 1).payload().get("type").asText());
        assertMonotonicIds(turn2);

        List<Message> seenByPodB = podBReceivedMessages.get();
        assertNotNull(seenByPodB);
        assertTrue(seenByPodB.stream().anyMatch(m -> m.plainText().contains("remember alpha")));
        assertTrue(seenByPodB.stream().anyMatch(m -> m.plainText().contains("Saved on Pod A")));
        assertTrue(seenByPodB.stream().anyMatch(m -> m.plainText().contains("what did I save?")));
    }

    @Test
    void suspendedHitlOnPodAResumesOnPodBWithModifiedArgsByokAndRejectsDuplicateApproveWith409() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();
        InMemoryEventStreamLog eventLog = new InMemoryEventStreamLog();

        AtomicInteger refundExecutions = new AtomicInteger();
        AtomicReference<Map<String, Object>> refundArgsSeen = new AtomicReference<>();
        AtomicInteger notifyExecutions = new AtomicInteger();
        AtomicInteger llmStep = new AtomicInteger();

        LlmProvider byokProvider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            if (llmStep.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("tc-read", "read_order", "{\"id\":\"ord-1\"}"),
                                        new ContentBlock.ToolCallBlock("tc-refund", "refund_order", "{\"id\":\"ord-1\",\"amount\":999}"),
                                        new ContentBlock.ToolCallBlock("tc-notify", "notify_customer", "{\"id\":\"ord-1\"}")
                                ),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            onEvent.accept(new StreamEvent.TextDelta("Refund complete for modified amount."));
            return new ChatResponse(
                    Message.AssistantMessage.text("Refund complete for modified amount."),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool readOrder = simpleTool("read_order", (ctx, args) -> ToolResult.ok("order-total=100"));
        AgentTool refundOrder = simpleTool("refund_order", (ctx, args) -> {
            refundExecutions.incrementAndGet();
            refundArgsSeen.set(args);
            return ToolResult.ok("refunded=" + args.get("amount"));
        });
        AgentTool notifyCustomer = simpleTool("notify_customer", (ctx, args) -> {
            notifyExecutions.incrementAndGet();
            return ToolResult.ok("notified=true");
        });

        PermissionPolicy policy = PermissionPolicy.failClosed()
                .allow("read_order")
                .requireApproval("refund_order")
                .allow("notify_customer")
                .build();

        // Both pods are UNBOUND BYOK runtimes (no default llmClient or modelSpec!)
        AgentRuntime runtimeA = AgentRuntime.builder()
                .instanceId("pod-a")
                .tools(readOrder, refundOrder, notifyCustomer)
                .permissionPolicy(policy)
                .approvalMode(ApprovalMode.SUSPEND)
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(controlPlane)
                .build();
        AgentRuntime runtimeB = AgentRuntime.builder()
                .instanceId("pod-b")
                .tools(readOrder, refundOrder, notifyCustomer)
                .permissionPolicy(policy)
                .approvalMode(ApprovalMode.SUSPEND)
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(controlPlane)
                .build();

        AgUiRunOptionsResolver byokResolver = (exchange, input, principal) -> RunOptions.builder()
                .llmClient(LlmClient.of(byokProvider))
                .model(MODEL)
                .build();

        Pod podA = startPod("pod-a", runtimeA, eventLog, null, byokResolver);
        Pod podB = startPod("pod-b", runtimeB, eventLog, null, byokResolver);

        // 1. Turn 1 hits Pod A -> executes read_order, suspends on refund_order, closes SSE cleanly
        List<SseFrame> turn1 = postSseWithIds(podA.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"hitl-thread\",\"runId\":\"run-hitl-1\",\"messages\":[{\"role\":\"user\",\"content\":\"refund order\"}]}",
                null);
        assertEquals(0, refundExecutions.get());
        assertEquals(0, notifyExecutions.get());

        JsonNode runFinished = turn1.get(turn1.size() - 1).payload();
        assertEquals("RUN_FINISHED", runFinished.get("type").asText());
        assertEquals("SUSPENDED_WAITING_APPROVAL", runFinished.path("metadata").path("terminationReason").asText());
        String approvalId = runFinished.path("metadata").path("approvalId").asText();
        assertFalse(approvalId.isBlank());
        assertEquals("tc-refund", runFinished.path("metadata").path("toolCallId").asText());
        assertEquals("refund_order", runFinished.path("metadata").path("toolName").asText());

        // 2. GET /threads/{id}/status on Pod B reports SUSPENDED_WAITING_APPROVAL + approvalId
        HttpResponse<String> statusResp = getJson(podB.baseUri().resolve("/ag-ui/threads/hitl-thread/status"), null);
        assertEquals(200, statusResp.statusCode());
        JsonNode statusJson = MAPPER.readTree(statusResp.body());
        assertEquals("hitl-thread", statusJson.get("threadId").asText());
        assertEquals("SUSPENDED_WAITING_APPROVAL", statusJson.get("state").asText());
        assertEquals(approvalId, statusJson.path("pendingApproval").path("approvalId").asText());
        assertEquals("refund_order", statusJson.path("pendingApproval").path("toolName").asText());

        // 3. POST /approve (with modifiedArguments!) hits Pod B -> Pod B streams resumed SSE to completion
        String approvePayload = "{\"threadId\":\"hitl-thread\",\"approvalId\":\"" + approvalId
                + "\",\"decision\":\"APPROVE_ONCE\",\"modifiedArguments\":{\"id\":\"ord-1\",\"amount\":25}}";
        List<SseFrame> resumed = postSseWithIds(podB.baseUri().resolve("/ag-ui/approve"), approvePayload, null);
        assertMonotonicIds(resumed);
        assertEquals(1, refundExecutions.get());
        assertEquals(25, ((Number) refundArgsSeen.get().get("amount")).intValue());
        assertEquals(1, notifyExecutions.get());

        assertTrue(resumed.stream().anyMatch(f ->
                "CUSTOM".equals(f.payload().path("type").asText())
                        && "openhusky:approval_resolved".equals(f.payload().path("name").asText())
                        && f.payload().path("value").path("modified").asBoolean()));
        assertTrue(resumed.stream().anyMatch(f ->
                "TOOL_CALL_RESULT".equals(f.payload().path("type").asText())
                        && f.payload().path("content").asText().contains("refunded=25")
                        && f.payload().path("content").asText().contains("Approved with user-modified arguments")));
        assertTrue(resumed.stream().anyMatch(f ->
                "TOOL_CALL_RESULT".equals(f.payload().path("type").asText())
                        && "notified=true".equals(f.payload().path("content").asText())));
        JsonNode resumedFinish = resumed.get(resumed.size() - 1).payload();
        assertEquals("RUN_FINISHED", resumedFinish.get("type").asText());
        assertEquals("COMPLETED", resumedFinish.path("metadata").path("terminationReason").asText());

        // 4. Duplicate POST /approve hitting Pod B returns 409 Conflict (tool still executed only once)
        HttpResponse<String> dupResp = postJson(podB.baseUri().resolve("/ag-ui/approve"), approvePayload, null);
        assertEquals(409, dupResp.statusCode());
        assertEquals(1, refundExecutions.get());

        // 5. Unknown approvalId returns 404 Not Found
        HttpResponse<String> missingResp = postJson(podB.baseUri().resolve("/ag-ui/approve"),
                "{\"threadId\":\"hitl-thread\",\"approvalId\":\"ap-does-not-exist\",\"decision\":\"APPROVE_ONCE\"}", null);
        assertEquals(404, missingResp.statusCode());

        // 6. GET /threads/{id}/status on Pod A now reports IDLE
        HttpResponse<String> idleStatus = getJson(podA.baseUri().resolve("/ag-ui/threads/hitl-thread/status"), null);
        assertEquals(200, idleStatus.statusCode());
        assertEquals("IDLE", MAPPER.readTree(idleStatus.body()).get("state").asText());

        // 7. Verify Accept: application/json on suspend /approve returns 200 JSON summary
        llmStep.set(0);
        List<SseFrame> turn2Suspend = postSseWithIds(podA.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"hitl-json-thread\",\"messages\":[{\"role\":\"user\",\"content\":\"refund again\"}]}",
                null);
        String approvalId2 = turn2Suspend.get(turn2Suspend.size() - 1).payload()
                .path("metadata").path("approvalId").asText();
        HttpRequest jsonApproveReq = HttpRequest.newBuilder(podB.baseUri().resolve("/ag-ui/approve"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"threadId\":\"hitl-json-thread\",\"approvalId\":\"" + approvalId2 + "\",\"decision\":\"APPROVE_ONCE\"}"))
                .build();
        HttpResponse<String> jsonApproveResp = httpClient.send(jsonApproveReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, jsonApproveResp.statusCode());
        assertTrue(jsonApproveResp.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
        JsonNode jsonSummary = MAPPER.readTree(jsonApproveResp.body());
        assertTrue(jsonSummary.get("resolved").asBoolean());
        assertEquals("COMPLETED", jsonSummary.get("terminationReason").asText());
        assertEquals("Refund complete for modified amount.", jsonSummary.get("finalText").asText());
    }

    @Test
    void crossPodSteerFollowUpAndAbortControlPodAFromPodB() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();
        InMemoryEventStreamLog eventLog = new InMemoryEventStreamLog();

        // --- Part A: Cross-pod /steer and /follow-up ---
        CountDownLatch tool1Started = new CountDownLatch(1);
        CountDownLatch controlCallsDone = new CountDownLatch(1);
        AtomicInteger llmTurn = new AtomicInteger();
        List<String> userTurnsSeen = new CopyOnWriteArrayList<>();

        LlmProvider provider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            int step = llmTurn.incrementAndGet();
            String lastUser = req.messages().stream()
                    .filter(Message.UserMessage.class::isInstance)
                    .map(Message::plainText)
                    .reduce((a, b) -> b).orElse("");
            userTurnsSeen.add(lastUser);
            if (step == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("c1", "slow_tool", "{}"),
                                        new ContentBlock.ToolCallBlock("c2", "slow_tool", "{}")
                                ),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            String reply = "reply-step-" + step + ":" + lastUser;
            onEvent.accept(new StreamEvent.TextDelta(reply));
            return new ChatResponse(Message.AssistantMessage.text(reply), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool slowTool = simpleTool("slow_tool", (ctx, args) -> {
            tool1Started.countDown();
            try {
                assertTrue(controlCallsDone.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ToolResult.ok("tool-done");
        });

        AgentRuntime runtimeA = AgentRuntime.builder()
                .instanceId("pod-a")
                .provider(provider)
                .model(MODEL)
                .tool(slowTool)
                .permissionPolicy(PermissionPolicy.failClosed().allow("slow_tool").build())
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(controlPlane)
                .build();
        AgentRuntime runtimeB = AgentRuntime.builder()
                .instanceId("pod-b")
                .provider(provider)
                .model(MODEL)
                .tool(slowTool)
                .permissionPolicy(PermissionPolicy.failClosed().allow("slow_tool").build())
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(controlPlane)
                .build();

        Pod podA = startPod("pod-a", runtimeA, eventLog, null, null);
        Pod podB = startPod("pod-b", runtimeB, eventLog, null, null);

        List<SseFrame> podAEvents = new CopyOnWriteArrayList<>();
        Thread clientA = HuskyExecutors.startThread(() -> {
            try {
                podAEvents.addAll(postSseWithIds(podA.baseUri().resolve("/ag-ui/run"),
                        "{\"threadId\":\"ctrl-thread\",\"runId\":\"run-ctrl-1\",\"messages\":[{\"role\":\"user\",\"content\":\"start task\"}]}",
                        null));
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(tool1Started.await(5, TimeUnit.SECONDS));

        // Status on Pod B shows RUNNING with activeRunId == "run-ctrl-1"
        HttpResponse<String> runningStatus = getJson(podB.baseUri().resolve("/ag-ui/threads/ctrl-thread/status"), null);
        assertEquals(200, runningStatus.statusCode());
        JsonNode statusJson = MAPPER.readTree(runningStatus.body());
        assertEquals("RUNNING", statusJson.get("state").asText());
        assertEquals("run-ctrl-1", statusJson.get("activeRunId").asText());

        // Cross-pod POST /steer hits Pod B
        HttpResponse<String> steerResp = postJson(podB.baseUri().resolve("/ag-ui/steer"),
                "{\"threadId\":\"ctrl-thread\",\"instruction\":\"pivot to plan B\"}", null);
        assertEquals(200, steerResp.statusCode());
        assertTrue(steerResp.body().contains("\"accepted\":true"));

        // Cross-pod POST /follow-up hits Pod B -> 202 Accepted
        HttpResponse<String> followUpResp = postJson(podB.baseUri().resolve("/ag-ui/follow-up"),
                "{\"threadId\":\"ctrl-thread\",\"message\":\"summarize everything\"}", null);
        assertEquals(202, followUpResp.statusCode());
        assertTrue(followUpResp.body().contains("\"status\":\"queued\""));

        controlCallsDone.countDown();
        clientA.join(5000);
        assertFalse(clientA.isAlive());

        // Pod A applied steer (skipping 2nd tool) AND executed the follow-up turn before finishing!
        assertTrue(podAEvents.stream().anyMatch(f ->
                "CUSTOM".equals(f.payload().path("type").asText())
                        && "openhusky:steering_applied".equals(f.payload().path("name").asText())
                        && f.payload().path("value").path("skippedToolsCount").asInt() == 1));
        assertTrue(userTurnsSeen.stream().anyMatch(s -> s.contains("pivot to plan B")),
                "Steer text should be seen by Pod A LLM: " + userTurnsSeen);
        assertTrue(userTurnsSeen.stream().anyMatch(s -> s.contains("summarize everything")),
                "Follow-up text should be executed by Pod A before lease release: " + userTurnsSeen);

        // --- Part B: Cross-pod /abort ---
        CountDownLatch abortEntered = new CountDownLatch(1);
        LlmProvider blockingProvider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            abortEntered.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!sig.isAborted() && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(15);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            sig.throwIfAborted();
            return new ChatResponse(Message.AssistantMessage.text("unreachable"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        InMemorySessionStore abortStore = new InMemorySessionStore();
        InMemorySessionLeaseManager abortLeases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane abortControl = new InMemoryRunControlPlane();
        InMemoryEventStreamLog abortLog = new InMemoryEventStreamLog();

        Pod abortPodA = startPod("abort-a",
                AgentRuntime.builder().instanceId("abort-a").provider(blockingProvider).model(MODEL)
                        .sessionStore(abortStore).leaseManager(abortLeases).controlPlane(abortControl).build(),
                abortLog, null, null);
        Pod abortPodB = startPod("abort-b",
                AgentRuntime.builder().instanceId("abort-b").provider(blockingProvider).model(MODEL)
                        .sessionStore(abortStore).leaseManager(abortLeases).controlPlane(abortControl).build(),
                abortLog, null, null);

        List<SseFrame> abortEvents = new CopyOnWriteArrayList<>();
        Thread abortClient = HuskyExecutors.startThread(() -> {
            try {
                abortEvents.addAll(postSseWithIds(abortPodA.baseUri().resolve("/ag-ui/run"),
                        "{\"threadId\":\"abort-thread\",\"runId\":\"run-abort-1\",\"messages\":[{\"role\":\"user\",\"content\":\"wait forever\"}]}",
                        null));
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(abortEntered.await(5, TimeUnit.SECONDS));
        HttpResponse<String> abortResp = postJson(abortPodB.baseUri().resolve("/ag-ui/abort"),
                "{\"threadId\":\"abort-thread\",\"runId\":\"run-abort-1\",\"reason\":\"cancelled from pod B\"}", null);
        assertEquals(200, abortResp.statusCode());
        assertTrue(abortResp.body().contains("\"aborted\":true"));

        abortClient.join(5000);
        assertFalse(abortClient.isAlive());
        JsonNode lastAbort = abortEvents.get(abortEvents.size() - 1).payload();
        assertEquals("RUN_FINISHED", lastAbort.get("type").asText());
        assertEquals("aborted", lastAbort.get("outcome").asText());
    }

    @Test
    void concurrentRunPolicySteerFollowUpAndRejectAcrossPodsReturnExpectedHttpStatuses() throws Exception {
        // 1. ConcurrentRunPolicy.STEER -> 202 Accepted {"status":"queued","mode":"steer"}
        verifyConcurrentRunPolicy(ConcurrentRunPolicy.STEER, "steer");

        // 2. ConcurrentRunPolicy.FOLLOW_UP -> 202 Accepted {"status":"queued","mode":"follow_up"}
        verifyConcurrentRunPolicy(ConcurrentRunPolicy.FOLLOW_UP, "follow_up");

        // 3. ConcurrentRunPolicy.REJECT -> 409 Conflict across pods
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane cp = new InMemoryRunControlPlane();
        InMemoryEventStreamLog log = new InMemoryEventStreamLog();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        LlmProvider provider = (req, sig, onEvent) -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        Pod podA = startPod("rej-a",
                AgentRuntime.builder().instanceId("rej-a").provider(provider).model(MODEL)
                        .concurrentRunPolicy(ConcurrentRunPolicy.REJECT)
                        .sessionStore(store).leaseManager(leases).controlPlane(cp).build(),
                log, null, null);
        Pod podB = startPod("rej-b",
                AgentRuntime.builder().instanceId("rej-b").provider(provider).model(MODEL)
                        .concurrentRunPolicy(ConcurrentRunPolicy.REJECT)
                        .sessionStore(store).leaseManager(leases).controlPlane(cp).build(),
                log, null, null);

        Future<HttpResponse<String>> firstRun = podA.executor().submit(() -> postJson(
                podA.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"rej-thread\",\"messages\":[{\"role\":\"user\",\"content\":\"first\"}]}", null));
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        HttpResponse<String> conflictResp = postJson(podB.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"rej-thread\",\"messages\":[{\"role\":\"user\",\"content\":\"second\"}]}", null);
        assertEquals(409, conflictResp.statusCode());

        release.countDown();
        assertEquals(200, firstRun.get(5, TimeUnit.SECONDS).statusCode());
    }

    private void verifyConcurrentRunPolicy(ConcurrentRunPolicy policy, String expectedMode) throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane cp = new InMemoryRunControlPlane();
        InMemoryEventStreamLog log = new InMemoryEventStreamLog();

        CountDownLatch toolStarted = new CountDownLatch(1);
        CountDownLatch queuedReturned = new CountDownLatch(1);
        AtomicInteger llmStep = new AtomicInteger();
        List<String> promptsSeen = new CopyOnWriteArrayList<>();

        LlmProvider provider = (req, sig, onEvent) -> {
            int step = llmStep.incrementAndGet();
            String lastUser = req.messages().stream()
                    .filter(Message.UserMessage.class::isInstance)
                    .map(Message::plainText)
                    .reduce((a, b) -> b).orElse("");
            promptsSeen.add(lastUser);
            if (step == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(
                                        new ContentBlock.ToolCallBlock("c1", "gate_tool", "{}"),
                                        new ContentBlock.ToolCallBlock("c2", "gate_tool", "{}")
                                ),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            onEvent.accept(new StreamEvent.TextDelta("handled:" + lastUser));
            return new ChatResponse(Message.AssistantMessage.text("handled:" + lastUser), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool gateTool = simpleTool("gate_tool", (ctx, args) -> {
            toolStarted.countDown();
            try {
                assertTrue(queuedReturned.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ToolResult.ok("gate-ok");
        });

        AgentRuntime runtimeA = AgentRuntime.builder()
                .instanceId("conc-a-" + expectedMode)
                .provider(provider)
                .model(MODEL)
                .tool(gateTool)
                .permissionPolicy(PermissionPolicy.failClosed().allow("gate_tool").build())
                .concurrentRunPolicy(policy)
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(cp)
                .build();
        AgentRuntime runtimeB = AgentRuntime.builder()
                .instanceId("conc-b-" + expectedMode)
                .provider(provider)
                .model(MODEL)
                .tool(gateTool)
                .permissionPolicy(PermissionPolicy.failClosed().allow("gate_tool").build())
                .concurrentRunPolicy(policy)
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(cp)
                .build();

        Pod podA = startPod("conc-a", runtimeA, log, null, null);
        Pod podB = startPod("conc-b", runtimeB, log, null, null);

        List<SseFrame> podAFrames = new CopyOnWriteArrayList<>();
        Thread clientA = HuskyExecutors.startThread(() -> {
            try {
                podAFrames.addAll(postSseWithIds(podA.baseUri().resolve("/ag-ui/run"),
                        "{\"threadId\":\"conc-thread-" + expectedMode + "\",\"messages\":[{\"role\":\"user\",\"content\":\"initial\"}]}",
                        null));
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(toolStarted.await(5, TimeUnit.SECONDS));

        // Second POST /run hits Pod B while Pod A holds lease -> 202 Accepted
        HttpResponse<String> queuedResp = postJson(podB.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"conc-thread-" + expectedMode + "\",\"messages\":[{\"role\":\"user\",\"content\":\"injected-from-pod-b\"}]}",
                null);
        assertEquals(202, queuedResp.statusCode());
        JsonNode queuedJson = MAPPER.readTree(queuedResp.body());
        assertEquals("queued", queuedJson.get("status").asText());
        assertEquals(expectedMode, queuedJson.get("mode").asText());
        assertEquals("conc-thread-" + expectedMode, queuedJson.get("threadId").asText());

        queuedReturned.countDown();
        clientA.join(5000);
        assertFalse(clientA.isAlive());

        assertTrue(promptsSeen.stream().anyMatch(p -> p.contains("injected-from-pod-b")),
                "Pod A must receive " + expectedMode + " prompt from Pod B; saw: " + promptsSeen);
        assertEquals("RUN_FINISHED", podAFrames.get(podAFrames.size() - 1).payload().get("type").asText());
    }

    @Test
    void resumableSseReconnectOnPodBHasZeroDuplicatesZeroGapsAndSupportsSnapshotFallback() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane cp = new InMemoryRunControlPlane();
        InMemoryEventStreamLog eventLog = new InMemoryEventStreamLog();

        CountDownLatch firstChunksEmitted = new CountDownLatch(1);
        CountDownLatch podBSubscribed = new CountDownLatch(1);

        LlmProvider streamingProvider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            onEvent.accept(new StreamEvent.TextDelta("chunk-1 "));
            onEvent.accept(new StreamEvent.TextDelta("chunk-2 "));
            firstChunksEmitted.countDown();
            try {
                assertTrue(podBSubscribed.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            onEvent.accept(new StreamEvent.TextDelta("chunk-3 "));
            onEvent.accept(new StreamEvent.TextDelta("chunk-4"));
            return new ChatResponse(
                    Message.AssistantMessage.text("chunk-1 chunk-2 chunk-3 chunk-4"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        Pod podA = startPod("sse-a",
                AgentRuntime.builder().instanceId("sse-a").provider(streamingProvider).model(MODEL)
                        .sessionStore(store).leaseManager(leases).controlPlane(cp).build(),
                eventLog, null, null);
        Pod podB = startPod("sse-b",
                AgentRuntime.builder().instanceId("sse-b").provider(streamingProvider).model(MODEL)
                        .sessionStore(store).leaseManager(leases).controlPlane(cp).build(),
                eventLog, null, null);

        String runId = "run-resume-sse-1";
        List<SseFrame> fullPodAStream = new CopyOnWriteArrayList<>();
        Thread podAClient = HuskyExecutors.startThread(() -> {
            try {
                fullPodAStream.addAll(postSseWithIds(podA.baseUri().resolve("/ag-ui/run"),
                        "{\"threadId\":\"resume-thread\",\"runId\":\"" + runId + "\",\"messages\":[{\"role\":\"user\",\"content\":\"stream me\"}]}",
                        null));
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(firstChunksEmitted.await(5, TimeUnit.SECONDS));
        // Wait until at least 3 events are in the log (RUN_STARTED, STEP_STARTED, TEXT_MESSAGE_START, ...)
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (eventLog.readAfter(runId, 0, 10).size() < 4 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        List<EventStreamLog.SequencedEvent> initialSnapshot = eventLog.readAfter(runId, 0, 10);
        assertTrue(initialSnapshot.size() >= 4);
        long reconnectAfterSeq = initialSnapshot.get(2).sequenceId(); // e.g. seq 3

        // Reconnect on Pod B with Last-Event-ID while Pod A is still running!
        List<SseFrame> podBResumed = new CopyOnWriteArrayList<>();
        CountDownLatch podBConnected = new CountDownLatch(1);
        Thread podBClient = HuskyExecutors.startThread(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(podB.baseUri().resolve("/ag-ui/runs/" + runId + "/stream"))
                        .header("Last-Event-ID", String.valueOf(reconnectAfterSeq))
                        .GET()
                        .build();
                HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(200, resp.statusCode());
                assertEquals("no", resp.headers().firstValue("X-Accel-Buffering").orElse(null));
                podBConnected.countDown();
                try (InputStream is = resp.body()) {
                    AgUiSseCodec.readSseStreamWithIds(is, AbortSignal.none(), (id, node) -> podBResumed.add(new SseFrame(id, node)));
                }
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(podBConnected.await(5, TimeUnit.SECONDS));
        podBSubscribed.countDown();

        podAClient.join(5000);
        podBClient.join(5000);
        assertFalse(podAClient.isAlive());
        assertFalse(podBClient.isAlive());

        // Verify exact gap-free, duplicate-free suffix match between Pod A's full stream and Pod B's resumed stream!
        List<SseFrame> expectedSuffix = fullPodAStream.stream()
                .filter(f -> Long.parseLong(f.id()) > reconnectAfterSeq)
                .toList();
        assertFalse(expectedSuffix.isEmpty());
        assertEquals(expectedSuffix.size(), podBResumed.size(),
                "Pod B resumed frame count must exactly match remaining Pod A frames");
        for (int i = 0; i < expectedSuffix.size(); i++) {
            assertEquals(expectedSuffix.get(i).id(), podBResumed.get(i).id());
            assertEquals(expectedSuffix.get(i).payload().get("type"), podBResumed.get(i).payload().get("type"));
        }
        assertMonotonicIds(podBResumed);

        // Also test ?afterSeq= query param on a completed run
        List<SseFrame> replayQuery = getSseWithIds(
                podB.baseUri().resolve("/ag-ui/runs/" + runId + "/stream?afterSeq=" + reconnectAfterSeq),
                null, null);
        assertEquals(expectedSuffix.size(), replayQuery.size());

        // --- Snapshot fallback when cursor was trimmed from bounded ring buffer ---
        InMemoryEventStreamLog tinyLog = new InMemoryEventStreamLog(2, Duration.ofMinutes(5));
        InMemorySessionStore snapStore = new InMemorySessionStore();
        InMemorySessionLeaseManager snapLeases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane snapCp = new InMemoryRunControlPlane();
        LlmProvider fastProvider = (req, sig, onEvent) -> {
            onEvent.accept(new StreamEvent.TextDelta("a"));
            onEvent.accept(new StreamEvent.TextDelta("b"));
            onEvent.accept(new StreamEvent.TextDelta("c"));
            return new ChatResponse(Message.AssistantMessage.text("abc"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };
        Pod snapPodA = startPod("snap-a",
                AgentRuntime.builder().instanceId("snap-a").provider(fastProvider).model(MODEL)
                        .sessionStore(snapStore).leaseManager(snapLeases).controlPlane(snapCp).build(),
                tinyLog, null, null);
        Pod snapPodB = startPod("snap-b",
                AgentRuntime.builder().instanceId("snap-b").provider(fastProvider).model(MODEL)
                        .sessionStore(snapStore).leaseManager(snapLeases).controlPlane(snapCp).build(),
                tinyLog, null, null);

        postSseWithIds(snapPodA.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"snap-thread\",\"runId\":\"run-trimmed\",\"messages\":[{\"role\":\"user\",\"content\":\"hello snapshot\"}]}",
                null);
        assertFalse(tinyLog.hasCursor("run-trimmed", 1L), "Cursor 1 must have been trimmed by maxEventsPerRun=2");

        // Reconnect on Pod B with trimmed Last-Event-ID: 1 -> must receive STATE_SNAPSHOT + MESSAGES_SNAPSHOT
        List<SseFrame> fallbackFrames = getSseWithIds(
                snapPodB.baseUri().resolve("/ag-ui/runs/run-trimmed/stream?threadId=snap-thread"),
                "1", null);
        assertEquals(2, fallbackFrames.size());
        assertEquals("STATE_SNAPSHOT", fallbackFrames.get(0).payload().get("type").asText());
        assertNull(fallbackFrames.get(0).id());
        assertEquals("MESSAGES_SNAPSHOT", fallbackFrames.get(1).payload().get("type").asText());
        assertNull(fallbackFrames.get(1).id());
        assertEquals(2, fallbackFrames.get(1).payload().get("messages").size());
    }

    @Test
    void gracefulShutdownReturns503AndMultiTenantAuthEnforcedAcrossNewEndpoints() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryRunControlPlane cp = new InMemoryRunControlPlane();
        InMemoryEventStreamLog eventLog = new InMemoryEventStreamLog();

        LlmProvider provider = (req, sig, onEvent) -> {
            onEvent.accept(new StreamEvent.TextDelta("ok"));
            return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgUiHttpPrincipalResolver auth = exchange -> {
            String header = exchange.getRequestHeaders().getFirst("Authorization");
            if (header == null || header.isBlank()) {
                throw AgUiAuthException.unauthorized("Missing token");
            }
            return switch (header) {
                case "Bearer alice" -> Principal.of("alice", "acme");
                case "Bearer bob" -> Principal.of("bob", "globex");
                default -> throw AgUiAuthException.unauthorized("Bad token");
            };
        };

        AgentRuntime runtimeA = AgentRuntime.builder()
                .instanceId("sd-a")
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(cp)
                .build();
        AgentRuntime runtimeB = AgentRuntime.builder()
                .instanceId("sd-b")
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .leaseManager(leases)
                .controlPlane(cp)
                .build();

        Pod podA = startPod("sd-a", runtimeA, eventLog, auth, null);
        Pod podB = startPod("sd-b", runtimeB, eventLog, auth, null);

        // Alice runs Turn 1 on Pod A
        List<SseFrame> aliceRun = postSseWithIds(podA.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"tenant-thread\",\"runId\":\"run-tenant-1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                "Bearer alice");
        assertEquals("RUN_FINISHED", aliceRun.get(aliceRun.size() - 1).payload().get("type").asText());

        // Unauthenticated requests to new endpoints -> 401
        assertEquals(401, getJson(podB.baseUri().resolve("/ag-ui/threads/tenant-thread/status"), null).statusCode());
        assertEquals(401, getJson(podB.baseUri().resolve("/ag-ui/runs/run-tenant-1/stream"), null).statusCode());
        assertEquals(401, postJson(podB.baseUri().resolve("/ag-ui/follow-up"),
                "{\"threadId\":\"tenant-thread\",\"message\":\"hi\"}", null).statusCode());

        // Cross-tenant (Bob/globex) requests to Alice's thread on Pod B -> 403
        assertEquals(403, getJson(podB.baseUri().resolve("/ag-ui/threads/tenant-thread/status"), "Bearer bob").statusCode());
        assertEquals(403, getJson(podB.baseUri().resolve("/ag-ui/runs/run-tenant-1/stream"), "Bearer bob").statusCode());
        assertEquals(403, postJson(podB.baseUri().resolve("/ag-ui/follow-up"),
                "{\"threadId\":\"tenant-thread\",\"message\":\"hijack\"}", "Bearer bob").statusCode());

        // Same-tenant (Alice/acme) on Pod B -> 200
        assertEquals(200, getJson(podB.baseUri().resolve("/ag-ui/threads/tenant-thread/status"), "Bearer alice").statusCode());
        List<SseFrame> aliceReplay = getSseWithIds(
                podB.baseUri().resolve("/ag-ui/runs/run-tenant-1/stream"), "0", "Bearer alice");
        assertEquals(aliceRun.size(), aliceReplay.size());

        // Graceful shutdown on Pod A -> POST /run and POST /follow-up return 503 Service Unavailable!
        assertTrue(runtimeA.shutdownGracefully(Duration.ofSeconds(2)));
        HttpResponse<String> sdRun = postJson(podA.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"tenant-thread\",\"messages\":[{\"role\":\"user\",\"content\":\"after shutdown\"}]}",
                "Bearer alice");
        assertEquals(503, sdRun.statusCode());

        HttpResponse<String> sdFollowUp = postJson(podA.baseUri().resolve("/ag-ui/follow-up"),
                "{\"threadId\":\"tenant-thread\",\"message\":\"after shutdown\"}",
                "Bearer alice");
        assertEquals(503, sdFollowUp.statusCode());

        // Meanwhile Pod B continues serving Alice's thread normally!
        List<SseFrame> podBTurn2 = postSseWithIds(podB.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"tenant-thread\",\"messages\":[{\"role\":\"user\",\"content\":\"still alive on pod B\"}]}",
                "Bearer alice");
        assertEquals("RUN_FINISHED", podBTurn2.get(podBTurn2.size() - 1).payload().get("type").asText());
    }

    private static void assertMonotonicIds(List<SseFrame> frames) {
        long prev = 0L;
        Set<Long> seen = new HashSet<>();
        for (SseFrame f : frames) {
            assertNotNull(f.id(), "Expected numeric SSE id on frame " + f.payload());
            long seq = Long.parseLong(f.id());
            assertTrue(seq > prev, "Expected strictly increasing SSE id: prev=" + prev + ", curr=" + seq);
            assertTrue(seen.add(seq), "Duplicate SSE id: " + seq);
            prev = seq;
        }
    }

    private static AgentTool simpleTool(
            String name,
            java.util.function.BiFunction<ToolContext, Map<String, Object>, ToolResult> fn
    ) {
        return new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec(name, name, JsonNodeFactory.instance.objectNode());
            }

            @Override
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                return fn.apply(context, arguments);
            }
        };
    }

    private List<SseFrame> postSseWithIds(URI uri, String body, String authHeader) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (authHeader != null) {
            b.header("Authorization", authHeader);
        }
        HttpResponse<InputStream> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, resp.statusCode());
        assertTrue(resp.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
        List<SseFrame> frames = new ArrayList<>();
        try (InputStream is = resp.body()) {
            AgUiSseCodec.readSseStreamWithIds(is, AbortSignal.none(), (id, node) -> frames.add(new SseFrame(id, node)));
        }
        return frames;
    }

    private List<SseFrame> getSseWithIds(URI uri, String lastEventId, String authHeader) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).GET();
        if (lastEventId != null) {
            b.header("Last-Event-ID", lastEventId);
        }
        if (authHeader != null) {
            b.header("Authorization", authHeader);
        }
        HttpResponse<InputStream> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, resp.statusCode());
        assertTrue(resp.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
        List<SseFrame> frames = new ArrayList<>();
        try (InputStream is = resp.body()) {
            AgUiSseCodec.readSseStreamWithIds(is, AbortSignal.none(), (id, node) -> frames.add(new SseFrame(id, node)));
        }
        return frames;
    }

    private HttpResponse<String> postJson(URI uri, String body, String authHeader) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (authHeader != null) {
            b.header("Authorization", authHeader);
        }
        return httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> getJson(URI uri, String authHeader) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).GET();
        if (authHeader != null) {
            b.header("Authorization", authHeader);
        }
        return httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
