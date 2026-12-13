package dev.openhusky.cluster.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.sun.net.httpserver.HttpServer;
import dev.openhusky.agui.AgUiJdkHttpHandler;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.AgUiSseCodec;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.ai.error.TransientLlmException;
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
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.StaleSessionWriteException;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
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
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full dual-pod HTTP integration test suite for RFC-014 Stage 3 ({@code openhusky-session-jdbc} +
 * {@code openhusky-cluster-jdbc}).
 *
 * <p>Spins up TWO completely independent pods ({@code podA} and {@code podB}) — each with its own
 * {@link JdbcSessionStore}, {@link JdbcSessionLeaseManager}, {@link JdbcRunControlPlane},
 * {@link JdbcEventStreamLog}, {@link AgentRuntime}, {@link AgUiRunner}, and JDK {@link HttpServer} —
 * sharing ONLY ONE H2 {@link DataSource} (zero shared in-memory runtime/store objects) in both
 * PostgreSQL and MySQL compatibility modes.</p>
 */
class JdbcMultiPodClusterIntegrationTest {

    private static final ModelSpec MODEL = ModelSpec.custom("jdbc-cluster-model", 64_000, 4_096);
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final List<AutoCloseable> cleanup = new ArrayList<>();

    private record SseFrame(String id, JsonNode payload) {}

    private record Pod(
            String name,
            JdbcSessionStore sessionStore,
            JdbcSessionLeaseManager leaseManager,
            JdbcRunControlPlane controlPlane,
            JdbcEventStreamLog eventStreamLog,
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
            controlPlane.close();
            eventStreamLog.close();
            HuskyExecutors.close(executor);
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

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

    private Pod startIndependentPod(
            String podId,
            DataSource sharedDataSource,
            LlmProvider provider,
            PermissionPolicy policy,
            ApprovalMode approvalMode,
            AgentTool... tools
    ) throws Exception {
        JdbcSessionLeaseManager leaseManager = JdbcSessionLeaseManager.builder(sharedDataSource)
                .schemaAutoInit(true)
                .build();
        JdbcSessionStore store = JdbcSessionStore.builder(sharedDataSource)
                .schemaAutoInit(true)
                .fencingGuard(leaseManager.fencingGuard())
                .build();
        JdbcRunControlPlane controlPlane = JdbcRunControlPlane.builder(sharedDataSource)
                .schemaAutoInit(true)
                .pollInterval(Duration.ofMillis(25))
                .build();
        JdbcEventStreamLog eventLog = JdbcEventStreamLog.builder(sharedDataSource)
                .schemaAutoInit(true)
                .pollInterval(Duration.ofMillis(20))
                .build();

        AgentRuntime.Builder rtBuilder = AgentRuntime.builder()
                .instanceId(podId)
                .provider(provider)
                .model(MODEL)
                .sessionStore(store)
                .leaseManager(leaseManager)
                .controlPlane(controlPlane);
        if (policy != null) {
            rtBuilder.permissionPolicy(policy);
        }
        if (approvalMode != null) {
            rtBuilder.approvalMode(approvalMode);
        }
        if (tools != null && tools.length > 0) {
            rtBuilder.tools(tools);
        }
        AgentRuntime runtime = rtBuilder.build();

        AgUiRunner runner = AgUiRunner.builder(runtime)
                .eventStreamLog(eventLog)
                .build();
        AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
                .heartbeatInterval(Duration.ofMillis(50))
                .build();

        ExecutorService executor = HuskyExecutors.newVirtualOrCachedExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/ag-ui", handler);
        server.start();

        URI baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/ag-ui");
        Pod pod = new Pod(podId, store, leaseManager, controlPlane, eventLog, runtime, runner, server, executor, baseUri);
        cleanup.add(pod);
        return pod;
    }

    // -------------------------------------------------------------------------
    // Scenario 1: Inter-turn hopping (Pod A -> Pod B) with history, state, and APPROVE_SESSION grant in SQL
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void scenario1InterTurnHoppingPersistsHistoryStateAndApproveSessionAcrossSql(JdbcDialect mode) throws Exception {
        DataSource sharedDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "mp_s1");

        AtomicInteger podACalls = new AtomicInteger();
        AtomicInteger podBCalls = new AtomicInteger();
        AtomicInteger deployExecutions = new AtomicInteger();
        AtomicReference<List<Message>> podBReceivedMessages = new AtomicReference<>();

        LlmProvider podAProvider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            if (podACalls.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-1", "save_note", "{\"note\":\"from-pod-a\"}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            onEvent.accept(new StreamEvent.TextDelta("Saved on Pod A"));
            return new ChatResponse(Message.AssistantMessage.text("Saved on Pod A"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        LlmProvider podBProvider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            if (podBCalls.incrementAndGet() == 1) {
                podBReceivedMessages.set(List.copyOf(req.messages()));
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-2", "save_note", "{\"note\":\"from-pod-b\"}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            onEvent.accept(new StreamEvent.TextDelta("Continued on Pod B without re-prompting"));
            return new ChatResponse(
                    Message.AssistantMessage.text("Continued on Pod B without re-prompting"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool saveNoteTool = simpleTool("save_note", (ctx, args) -> {
            deployExecutions.incrementAndGet();
            return ToolResult.okWithState("saved:" + args.get("note"), "notes", Map.of("latest", String.valueOf(args.get("note"))));
        });

        PermissionPolicy policy = PermissionPolicy.failClosed().requireApproval("save_note").build();

        Pod podA = startIndependentPod("pod-a", sharedDs, podAProvider, policy, ApprovalMode.SUSPEND, saveNoteTool);
        Pod podB = startIndependentPod("pod-b", sharedDs, podBProvider, policy, ApprovalMode.SUSPEND, saveNoteTool);

        // Turn 1 hits Pod A -> suspends on save_note
        List<SseFrame> turn1Suspend = postSseWithIds(podA.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"hop-sql\",\"runId\":\"run-1\",\"messages\":[{\"role\":\"user\",\"content\":\"save alpha\"}]}");
        JsonNode suspendFinish = turn1Suspend.get(turn1Suspend.size() - 1).payload();
        assertEquals("SUSPENDED_WAITING_APPROVAL", suspendFinish.path("metadata").path("terminationReason").asText());
        String approvalId = suspendFinish.path("metadata").path("approvalId").asText();

        // Approve with APPROVE_SESSION on Pod A -> persists ApprovalGrantEntry + state patch into SQL
        List<SseFrame> turn1Resumed = postSseWithIds(podA.baseUri().resolve("/ag-ui/approve"),
                "{\"threadId\":\"hop-sql\",\"approvalId\":\"" + approvalId + "\",\"decision\":\"APPROVE_SESSION\"}");
        assertEquals("COMPLETED",
                turn1Resumed.get(turn1Resumed.size() - 1).payload().path("metadata").path("terminationReason").asText());
        assertEquals(1, deployExecutions.get());

        // Turn 2 hits Pod B -> inherits history + state snapshot + APPROVE_SESSION grant from SQL (no suspension!)
        List<SseFrame> turn2 = postSseWithIds(podB.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"hop-sql\",\"runId\":\"run-2\",\"messages\":[{\"role\":\"user\",\"content\":\"save beta\"}]}");
        assertEquals("RUN_STARTED", turn2.get(0).payload().get("type").asText());
        assertEquals("STATE_SNAPSHOT", turn2.get(1).payload().get("type").asText());
        assertEquals("from-pod-a", turn2.get(1).payload().get("snapshot").get("notes").get("latest").asText());
        assertEquals("COMPLETED",
                turn2.get(turn2.size() - 1).payload().path("metadata").path("terminationReason").asText());
        assertEquals(2, deployExecutions.get(), "Pod B must reuse persisted APPROVE_SESSION grant without suspending");

        List<Message> seenByPodB = podBReceivedMessages.get();
        assertNotNull(seenByPodB);
        assertTrue(seenByPodB.stream().anyMatch(m -> m.plainText().contains("save alpha")));
        assertTrue(seenByPodB.stream().anyMatch(m -> m.plainText().contains("Saved on Pod A")));
        assertTrue(seenByPodB.stream().anyMatch(m -> m.plainText().contains("save beta")));
    }

    // -------------------------------------------------------------------------
    // Scenario 2: Mixed tool batch suspends on Pod A -> status + modified-arg resume on Pod B
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void scenario2MixedToolBatchSuspendsOnPodAAndResumesWithModifiedArgsOnPodB(JdbcDialect mode) throws Exception {
        DataSource sharedDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "mp_s2");

        AtomicInteger refundExecutions = new AtomicInteger();
        AtomicReference<Map<String, Object>> refundArgsSeen = new AtomicReference<>();
        AtomicInteger notifyExecutions = new AtomicInteger();
        AtomicInteger llmStep = new AtomicInteger();

        LlmProvider provider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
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
            onEvent.accept(new StreamEvent.TextDelta("Refund completed on Pod B."));
            return new ChatResponse(
                    Message.AssistantMessage.text("Refund completed on Pod B."),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool readOrder = simpleTool("read_order", (ctx, args) -> ToolResult.ok("total=100"));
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

        Pod podA = startIndependentPod("pod-a", sharedDs, provider, policy, ApprovalMode.SUSPEND, readOrder, refundOrder, notifyCustomer);
        Pod podB = startIndependentPod("pod-b", sharedDs, provider, policy, ApprovalMode.SUSPEND, readOrder, refundOrder, notifyCustomer);

        // 1. Pod A executes read_order, suspends on refund_order
        List<SseFrame> turn1 = postSseWithIds(podA.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"hitl-sql\",\"runId\":\"run-hitl-1\",\"messages\":[{\"role\":\"user\",\"content\":\"refund\"}]}");
        assertEquals(0, refundExecutions.get());
        assertEquals(0, notifyExecutions.get());
        JsonNode fin = turn1.get(turn1.size() - 1).payload();
        assertEquals("SUSPENDED_WAITING_APPROVAL", fin.path("metadata").path("terminationReason").asText());
        String approvalId = fin.path("metadata").path("approvalId").asText();

        // 2. GET /threads/{id}/status on Pod B reports SUSPENDED_WAITING_APPROVAL
        HttpResponse<String> statusResp = getJson(podB.baseUri().resolve("/ag-ui/threads/hitl-sql/status"));
        assertEquals(200, statusResp.statusCode());
        JsonNode statusJson = MAPPER.readTree(statusResp.body());
        assertEquals("SUSPENDED_WAITING_APPROVAL", statusJson.get("state").asText());
        assertEquals(approvalId, statusJson.path("pendingApproval").path("approvalId").asText());
        assertEquals("refund_order", statusJson.path("pendingApproval").path("toolName").asText());

        // 3. POST /approve with modified args hits Pod B -> executes refund(25) + notify -> streams SSE to COMPLETED
        List<SseFrame> resumed = postSseWithIds(podB.baseUri().resolve("/ag-ui/approve"),
                "{\"threadId\":\"hitl-sql\",\"approvalId\":\"" + approvalId
                        + "\",\"decision\":\"APPROVE_ONCE\",\"modifiedArguments\":{\"id\":\"ord-1\",\"amount\":25}}");
        assertMonotonicIds(resumed);
        assertEquals(1, refundExecutions.get());
        assertEquals(25, ((Number) refundArgsSeen.get().get("amount")).intValue());
        assertEquals(1, notifyExecutions.get());
        assertEquals("COMPLETED", resumed.get(resumed.size() - 1).payload().path("metadata").path("terminationReason").asText());

        // 4. Status on Pod A is now IDLE
        HttpResponse<String> afterStatus = getJson(podA.baseUri().resolve("/ag-ui/threads/hitl-sql/status"));
        assertEquals("IDLE", MAPPER.readTree(afterStatus.body()).get("state").asText());
    }

    // -------------------------------------------------------------------------
    // Scenario 3: Concurrent duplicate POST /approve hits Pod A & Pod B simultaneously
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void scenario3ConcurrentDuplicateApproveAcrossPodAAndPodBExecutesToolStrictlyOnce(JdbcDialect mode) throws Exception {
        DataSource sharedDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "mp_s3");

        AtomicInteger refundExecutions = new AtomicInteger();
        AtomicInteger llmStep = new AtomicInteger();

        LlmProvider provider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            if (llmStep.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-dup", "refund_order", "{\"amount\":50}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            onEvent.accept(new StreamEvent.TextDelta("Done"));
            return new ChatResponse(Message.AssistantMessage.text("Done"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        AgentTool refundTool = simpleTool("refund_order", (ctx, args) -> {
            refundExecutions.incrementAndGet();
            try {
                Thread.sleep(60);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ToolResult.ok("refunded=50");
        });

        PermissionPolicy policy = PermissionPolicy.failClosed().requireApproval("refund_order").build();
        Pod podA = startIndependentPod("pod-a", sharedDs, provider, policy, ApprovalMode.SUSPEND, refundTool);
        Pod podB = startIndependentPod("pod-b", sharedDs, provider, policy, ApprovalMode.SUSPEND, refundTool);

        List<SseFrame> suspended = postSseWithIds(podA.baseUri().resolve("/ag-ui/run"),
                "{\"threadId\":\"dup-sql\",\"messages\":[{\"role\":\"user\",\"content\":\"refund 50\"}]}");
        String approvalId = suspended.get(suspended.size() - 1).payload().path("metadata").path("approvalId").asText();

        String approveBody = "{\"threadId\":\"dup-sql\",\"approvalId\":\"" + approvalId + "\",\"decision\":\"APPROVE_ONCE\"}";
        CountDownLatch barrier = new CountDownLatch(1);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            Future<Integer> respA = exec.submit(() -> {
                barrier.await();
                HttpRequest req = HttpRequest.newBuilder(podA.baseUri().resolve("/ag-ui/approve"))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(approveBody))
                        .build();
                return httpClient.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
            });
            Future<Integer> respB = exec.submit(() -> {
                barrier.await();
                HttpRequest req = HttpRequest.newBuilder(podB.baseUri().resolve("/ag-ui/approve"))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(approveBody))
                        .build();
                return httpClient.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
            });

            barrier.countDown();
            int codeA = respA.get(10, TimeUnit.SECONDS);
            int codeB = respB.get(10, TimeUnit.SECONDS);

            assertEquals(Set.of(200, 409), Set.of(codeA, codeB),
                    "Exactly one pod must return 200 and the other 409; got A=" + codeA + ", B=" + codeB);
            assertEquals(1, refundExecutions.get(), "Tool must execute strictly once across concurrent approves");
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    // -------------------------------------------------------------------------
    // Scenario 4: Cross-pod /steer, /follow-up, and /abort hit Pod B and control Pod A via JdbcRunControlPlane
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void scenario4CrossPodSteerFollowUpAndAbortTakeEffectOnPodAViaJdbcControlPlane(JdbcDialect mode) throws Exception {
        DataSource sharedDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "mp_s4");

        // --- Part A: Cross-pod /steer and /follow-up ---
        CountDownLatch tool1Started = new CountDownLatch(1);
        CountDownLatch controlCallsDone = new CountDownLatch(1);
        AtomicInteger llmStep = new AtomicInteger();
        List<String> userTurnsSeen = new CopyOnWriteArrayList<>();

        LlmProvider provider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            int step = llmStep.incrementAndGet();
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
            String reply = "reply-" + step + ":" + lastUser;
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

        PermissionPolicy policy = PermissionPolicy.failClosed().allow("slow_tool").build();
        Pod podA = startIndependentPod("pod-a", sharedDs, provider, policy, ApprovalMode.BLOCKING, slowTool);
        Pod podB = startIndependentPod("pod-b", sharedDs, provider, policy, ApprovalMode.BLOCKING, slowTool);

        List<SseFrame> podAEvents = new CopyOnWriteArrayList<>();
        Thread clientA = HuskyExecutors.startThread(() -> {
            try {
                podAEvents.addAll(postSseWithIds(podA.baseUri().resolve("/ag-ui/run"),
                        "{\"threadId\":\"ctrl-sql\",\"runId\":\"run-ctrl-sql\",\"messages\":[{\"role\":\"user\",\"content\":\"start\"}]}"));
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(tool1Started.await(5, TimeUnit.SECONDS));

        // Status on Pod B shows RUNNING with activeRunId == "run-ctrl-sql"
        HttpResponse<String> statusResp = getJson(podB.baseUri().resolve("/ag-ui/threads/ctrl-sql/status"));
        assertEquals(200, statusResp.statusCode());
        JsonNode statusJson = MAPPER.readTree(statusResp.body());
        assertEquals("RUNNING", statusJson.get("state").asText());
        assertEquals("run-ctrl-sql", statusJson.get("activeRunId").asText());

        // Cross-pod /steer and /follow-up hit Pod B
        assertEquals(200, postJson(podB.baseUri().resolve("/ag-ui/steer"),
                "{\"threadId\":\"ctrl-sql\",\"instruction\":\"pivot via jdbc\"}").statusCode());
        assertEquals(202, postJson(podB.baseUri().resolve("/ag-ui/follow-up"),
                "{\"threadId\":\"ctrl-sql\",\"message\":\"followup via jdbc\"}").statusCode());

        controlCallsDone.countDown();
        clientA.join(5000);
        assertFalse(clientA.isAlive());

        assertTrue(podAEvents.stream().anyMatch(f ->
                "CUSTOM".equals(f.payload().path("type").asText())
                        && "openhusky:steering_applied".equals(f.payload().path("name").asText())
                        && f.payload().path("value").path("skippedToolsCount").asInt() == 1));
        assertTrue(userTurnsSeen.stream().anyMatch(s -> s.contains("pivot via jdbc")));
        assertTrue(userTurnsSeen.stream().anyMatch(s -> s.contains("followup via jdbc")));

        // --- Part B: Cross-pod /abort via JdbcRunControlPlane nudge ---
        DataSource abortDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "mp_s4_abort");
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

        Pod abortPodA = startIndependentPod("abort-a", abortDs, blockingProvider, null, null);
        Pod abortPodB = startIndependentPod("abort-b", abortDs, blockingProvider, null, null);

        List<SseFrame> abortEvents = new CopyOnWriteArrayList<>();
        Thread abortClient = HuskyExecutors.startThread(() -> {
            try {
                abortEvents.addAll(postSseWithIds(abortPodA.baseUri().resolve("/ag-ui/run"),
                        "{\"threadId\":\"abort-sql\",\"runId\":\"run-abort-sql\",\"messages\":[{\"role\":\"user\",\"content\":\"wait\"}]}"));
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(abortEntered.await(5, TimeUnit.SECONDS));
        HttpResponse<String> abortResp = postJson(abortPodB.baseUri().resolve("/ag-ui/abort"),
                "{\"threadId\":\"abort-sql\",\"runId\":\"run-abort-sql\",\"reason\":\"cancelled from pod B\"}");
        assertEquals(200, abortResp.statusCode());

        abortClient.join(5000);
        assertFalse(abortClient.isAlive());
        JsonNode lastAbort = abortEvents.get(abortEvents.size() - 1).payload();
        assertEquals("RUN_FINISHED", lastAbort.get("type").asText());
        assertEquals("aborted", lastAbort.get("outcome").asText());
    }

    // -------------------------------------------------------------------------
    // Scenario 5: Stale lease expiry + Pod B takeover -> Pod A stale write fails with StaleSessionWriteException
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void scenario5StaleLeaseTakeoverRejectsZombiePodWriteWithStaleSessionWriteException(JdbcDialect mode) {
        DataSource sharedDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "mp_s5");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-04T14:00:00Z"));

        JdbcSessionLeaseManager leasesA = JdbcSessionLeaseManager.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
        JdbcSessionLeaseManager leasesB = JdbcSessionLeaseManager.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
        JdbcSessionStore storeA = JdbcSessionStore.builder(sharedDs).schemaAutoInit(true).fencingGuard(leasesA.fencingGuard()).build();
        JdbcSessionStore storeB = JdbcSessionStore.builder(sharedDs).schemaAutoInit(true).fencingGuard(leasesB.fencingGuard()).build();

        String sid = "fenced-takeover-session";
        storeA.create(SessionHeader.defaults(sid));

        // Pod A acquires lease (token=1) and writes with epoch=1
        SessionLease leaseA = leasesA.tryAcquire(sid, "pod-a", "prompt", Duration.ofSeconds(10)).orElseThrow();
        assertEquals(1L, leaseA.fencingToken());
        storeA.appendToLeafFenced(sid, leaseA.fencingToken(), parent ->
                new SessionEntry.MessageEntry("e1", parent, clock.instant(), Message.UserMessage.of("pod A step 1")));

        // Pod A suffers a GC pause past TTL -> Pod B takes over lease (token=2) and writes with epoch=2
        clock.advance(Duration.ofSeconds(15));
        SessionLease leaseB = leasesB.tryAcquire(sid, "pod-b", "prompt", Duration.ofSeconds(30)).orElseThrow();
        assertEquals(2L, leaseB.fencingToken());
        storeB.appendToLeafFenced(sid, leaseB.fencingToken(), parent ->
                new SessionEntry.MessageEntry("e2", parent, clock.instant(), Message.AssistantMessage.text("pod B takeover")));

        // Zombie Pod A wakes up: renew fails, fenced write fails with StaleSessionWriteException, close leaves Pod B intact
        assertFalse(leaseA.renew(Duration.ofSeconds(10)));
        StaleSessionWriteException ex = assertThrows(StaleSessionWriteException.class, () ->
                storeA.appendToLeafFenced(sid, leaseA.fencingToken(), parent ->
                        new SessionEntry.MessageEntry("e-zombie", parent, clock.instant(), Message.AssistantMessage.text("zombie"))));
        assertEquals(1L, ex.expectedEpoch());

        leaseA.close();
        assertTrue(leaseB.isValid(), "Zombie pod close() must not invalidate Pod B's lease");
        assertEquals("e2", storeB.currentLeafId(sid).orElseThrow());
        leaseB.close();
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void scenario5bTakeoverWithoutWriteImmediatelyFencesZombiePod(JdbcDialect mode) {
        DataSource sharedDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "mp_s5b");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T14:00:00Z"));

        JdbcSessionLeaseManager leasesA = JdbcSessionLeaseManager.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
        JdbcSessionLeaseManager leasesB = JdbcSessionLeaseManager.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
        JdbcSessionStore storeA = JdbcSessionStore.builder(sharedDs).schemaAutoInit(true).fencingGuard(leasesA.fencingGuard()).build();
        JdbcSessionStore storeB = JdbcSessionStore.builder(sharedDs).schemaAutoInit(true).fencingGuard(leasesB.fencingGuard()).build();

        String sid = "fenced-takeover-no-write";
        storeA.create(SessionHeader.defaults(sid));

        // Pod A acquires (token 1) and writes e1
        SessionLease leaseA = leasesA.tryAcquire(sid, "pod-a", "prompt", Duration.ofSeconds(10)).orElseThrow();
        assertEquals(1L, leaseA.fencingToken());
        storeA.appendToLeafFenced(sid, leaseA.fencingToken(), parent ->
                new SessionEntry.MessageEntry("e1", parent, clock.instant(), Message.UserMessage.of("from-a")));

        // Lease expires; Pod B acquires (token 2) WITHOUT writing anything yet
        clock.advance(Duration.ofSeconds(15));
        SessionLease leaseB = leasesB.tryAcquire(sid, "pod-b", "prompt", Duration.ofSeconds(30)).orElseThrow();
        assertEquals(2L, leaseB.fencingToken());

        // Zombie Pod A attempts write with token 1 -> MUST be rejected immediately!
        StaleSessionWriteException ex = assertThrows(StaleSessionWriteException.class, () ->
                storeA.appendToLeafFenced(sid, leaseA.fencingToken(), parent ->
                        new SessionEntry.MessageEntry("e-zombie", parent, clock.instant(), Message.AssistantMessage.text("zombie"))));
        assertEquals(1L, ex.expectedEpoch());

        // Branch, entries, and head snapshot remain untouched
        assertEquals("e1", storeB.currentLeafId(sid).orElseThrow());
        assertEquals(1, storeB.getAllEntries(sid).size());
        assertEquals(2L, storeB.loadHead(sid).orElseThrow().fencingEpoch());

        // Pod B writes with token 2 -> succeeds
        storeB.appendToLeafFenced(sid, leaseB.fencingToken(), parent ->
                new SessionEntry.MessageEntry("e2", parent, clock.instant(), Message.AssistantMessage.text("from-b")));
        assertEquals("e2", storeB.currentLeafId(sid).orElseThrow());
        assertEquals(2, storeB.getAllEntries(sid).size());

        leaseA.close();
        leaseB.close();
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void scenario5cTakeoverBeforeSessionRowExistsFencesZombiePodWithoutCreatingRow(JdbcDialect mode) {
        DataSource sharedDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "mp_s5c");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T15:00:00Z"));

        JdbcSessionLeaseManager leasesA = JdbcSessionLeaseManager.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
        JdbcSessionLeaseManager leasesB = JdbcSessionLeaseManager.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
        JdbcSessionStore storeA = JdbcSessionStore.builder(sharedDs).schemaAutoInit(true).fencingGuard(leasesA.fencingGuard()).build();
        JdbcSessionStore storeB = JdbcSessionStore.builder(sharedDs).schemaAutoInit(true).fencingGuard(leasesB.fencingGuard()).build();

        String sid = "fenced-no-row-yet";

        // Pod A acquires (token 1, no write), expires, Pod B acquires (token 2, no write)
        SessionLease leaseA = leasesA.tryAcquire(sid, "pod-a", "prompt", Duration.ofSeconds(10)).orElseThrow();
        assertEquals(1L, leaseA.fencingToken());
        clock.advance(Duration.ofSeconds(15));
        SessionLease leaseB = leasesB.tryAcquire(sid, "pod-b", "prompt", Duration.ofSeconds(30)).orElseThrow();
        assertEquals(2L, leaseB.fencingToken());

        // Zombie Pod A attempts fenced append with token 1 -> rejected, NO session row created
        StaleSessionWriteException ex = assertThrows(StaleSessionWriteException.class, () ->
                storeA.appendToLeafFenced(sid, leaseA.fencingToken(), parent ->
                        new SessionEntry.MessageEntry("e-zombie", parent, clock.instant(), Message.UserMessage.of("zombie"))));
        assertEquals(1L, ex.expectedEpoch());
        assertTrue(storeB.getHeader(sid).isEmpty(), "Rejected zombie write must not create a session row");

        // Pod B writes with token 2 -> succeeds and creates row with epoch 2
        storeB.appendToLeafFenced(sid, leaseB.fencingToken(), parent ->
                new SessionEntry.MessageEntry("e1", parent, clock.instant(), Message.UserMessage.of("valid-b")));
        assertEquals("e1", storeB.currentLeafId(sid).orElseThrow());
        assertEquals(2L, storeB.loadHead(sid).orElseThrow().fencingEpoch());

        leaseA.close();
        leaseB.close();
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void scenario5dStandaloneToClusterUpgradeContinuesFencingEpochMonotonically(JdbcDialect mode) {
        DataSource sharedDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "mp_s5d");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T16:00:00Z"));

        // Standalone phase: JdbcSessionStore without lease manager advances epoch to 5
        JdbcSessionStore standaloneStore = JdbcSessionStore.builder(sharedDs).schemaAutoInit(true).build();
        String sid = "standalone-upgrade-session";
        standaloneStore.create(SessionHeader.defaults(sid));
        standaloneStore.appendToLeafFenced(sid, 5L, parent ->
                new SessionEntry.MessageEntry("e-standalone", parent, clock.instant(), Message.UserMessage.of("standalone")));
        assertEquals(5L, standaloneStore.loadHead(sid).orElseThrow().fencingEpoch());

        // Cluster upgrade: brand-new JdbcSessionLeaseManager with no existing lease row
        JdbcSessionLeaseManager clusterLeases = JdbcSessionLeaseManager.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
        JdbcSessionStore clusterStore = JdbcSessionStore.builder(sharedDs)
                .schemaAutoInit(false)
                .fencingGuard(clusterLeases.fencingGuard())
                .build();

        try (SessionLease lease = clusterLeases.tryAcquire(sid, "pod-cluster-1", "prompt", Duration.ofSeconds(30)).orElseThrow()) {
            assertEquals(6L, lease.fencingToken(), "First cluster lease must advance past existing session fencing_epoch=5");

            // Stale standalone token 5 is rejected
            assertThrows(StaleSessionWriteException.class, () ->
                    standaloneStore.appendToLeafFenced(sid, 5L, parent ->
                            new SessionEntry.MessageEntry("e-stale-5", parent, clock.instant(), Message.UserMessage.of("stale"))));

            // Cluster write with token 6 succeeds
            clusterStore.appendToLeafFenced(sid, lease.fencingToken(), parent ->
                    new SessionEntry.MessageEntry("e-cluster-6", parent, clock.instant(), Message.AssistantMessage.text("upgraded")));
            assertEquals("e-cluster-6", clusterStore.currentLeafId(sid).orElseThrow());
            assertEquals(6L, clusterStore.loadHead(sid).orElseThrow().fencingEpoch());
        }
    }

    // -------------------------------------------------------------------------
    // Scenario 6: Cross-pod Resumable SSE (Pod A streams -> Pod B resumes with Last-Event-ID, zero gaps/dups)
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void scenario6CrossPodResumableSseViaJdbcEventStreamLogHasZeroGapsAndZeroDuplicates(JdbcDialect mode) throws Exception {
        DataSource sharedDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "mp_s6");

        CountDownLatch firstChunksEmitted = new CountDownLatch(1);
        CountDownLatch podBConnected = new CountDownLatch(1);

        LlmProvider streamingProvider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            onEvent.accept(new StreamEvent.TextDelta("alpha "));
            onEvent.accept(new StreamEvent.TextDelta("beta "));
            firstChunksEmitted.countDown();
            try {
                assertTrue(podBConnected.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            onEvent.accept(new StreamEvent.TextDelta("gamma "));
            onEvent.accept(new StreamEvent.TextDelta("delta"));
            return new ChatResponse(
                    Message.AssistantMessage.text("alpha beta gamma delta"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        Pod podA = startIndependentPod("sse-a", sharedDs, streamingProvider, null, null);
        Pod podB = startIndependentPod("sse-b", sharedDs, streamingProvider, null, null);

        String runId = "run-jdbc-sse-1";
        List<SseFrame> fullPodAStream = new CopyOnWriteArrayList<>();
        Thread podAClient = HuskyExecutors.startThread(() -> {
            try {
                fullPodAStream.addAll(postSseWithIds(podA.baseUri().resolve("/ag-ui/run"),
                        "{\"threadId\":\"sse-sql-thread\",\"runId\":\"" + runId
                                + "\",\"messages\":[{\"role\":\"user\",\"content\":\"stream across pods\"}]}"));
            } catch (Exception e) {
                fail(e);
            }
        });

        assertTrue(firstChunksEmitted.await(5, TimeUnit.SECONDS));

        // Wait until Pod B's independent JdbcEventStreamLog sees at least 4 rows in SQL
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (podB.eventStreamLog().readAfter(runId, 0L, 10).size() < 4 && System.nanoTime() < deadline) {
            Thread.sleep(15);
        }
        List<EventStreamLog.SequencedEvent> earlyEvents = podB.eventStreamLog().readAfter(runId, 0L, 10);
        assertTrue(earlyEvents.size() >= 4);
        long reconnectAfterSeq = earlyEvents.get(2).sequenceId();

        // Client connects GET /runs/{runId}/stream on Pod B with Last-Event-ID while Pod A is still streaming!
        List<SseFrame> podBResumed = new CopyOnWriteArrayList<>();
        Thread podBClient = HuskyExecutors.startThread(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(podB.baseUri().resolve("/ag-ui/runs/" + runId + "/stream"))
                        .header("Last-Event-ID", String.valueOf(reconnectAfterSeq))
                        .GET()
                        .build();
                HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(200, resp.statusCode());
                podBConnected.countDown();
                try (InputStream is = resp.body()) {
                    AgUiSseCodec.readSseStreamWithIds(is, AbortSignal.none(), (id, node) -> podBResumed.add(new SseFrame(id, node)));
                }
            } catch (Exception e) {
                fail(e);
            }
        });

        podAClient.join(5000);
        podBClient.join(5000);
        assertFalse(podAClient.isAlive());
        assertFalse(podBClient.isAlive());

        List<SseFrame> expectedSuffix = fullPodAStream.stream()
                .filter(f -> Long.parseLong(f.id()) > reconnectAfterSeq)
                .toList();
        assertFalse(expectedSuffix.isEmpty());
        assertEquals(expectedSuffix.size(), podBResumed.size(),
                "Pod B resumed SSE frames must exactly match remaining Pod A frames");
        for (int i = 0; i < expectedSuffix.size(); i++) {
            assertEquals(expectedSuffix.get(i).id(), podBResumed.get(i).id());
            assertEquals(expectedSuffix.get(i).payload().get("type"), podBResumed.get(i).payload().get("type"));
        }
        assertMonotonicIds(podBResumed);

        // Also verify post-completion replay via ?afterSeq= on Pod B
        List<SseFrame> replayAfterComplete = getSseWithIds(
                podB.baseUri().resolve("/ag-ui/runs/" + runId + "/stream?afterSeq=" + reconnectAfterSeq), null);
        assertEquals(expectedSuffix.size(), replayAfterComplete.size());
    }

    @Test
    void packagedClusterMigrationsSupportSchemaAutoInitFalse() throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.POSTGRESQL, "v2_cluster_mig");
        for (String resource : List.of(
                "/META-INF/openhusky/sql/generic/V2__openhusky_cluster.sql",
                "/META-INF/openhusky/sql/generic/V3__openhusky_scheduling.sql",
                "/META-INF/openhusky/sql/generic/V5__openhusky_durable_turns.sql")) {
            String sql;
            try (InputStream is = getClass().getResourceAsStream(resource)) {
                assertNotNull(is, resource + " resource must exist");
                sql = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
            try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
                for (String stmt : sql.split(";")) {
                    StringBuilder cleaned = new StringBuilder();
                    for (String line : stmt.split("\n")) {
                        if (!line.strip().startsWith("--")) {
                            cleaned.append(line).append('\n');
                        }
                    }
                    String exec = cleaned.toString().strip();
                    if (!exec.isEmpty()) {
                        st.execute(exec);
                    }
                }
            }
        }

        // All cluster components work cleanly with schemaAutoInit(false)
        JdbcSessionLeaseManager leases = JdbcSessionLeaseManager.builder(ds).schemaAutoInit(false).build();
        try (JdbcRunControlPlane cp = JdbcRunControlPlane.builder(ds).schemaAutoInit(false).build();
             JdbcEventStreamLog log = JdbcEventStreamLog.builder(ds).schemaAutoInit(false).build();
             SessionLease lease = leases.tryAcquire("mig-s", "pod-1", "test", Duration.ofSeconds(10)).orElseThrow()) {
            assertEquals(1L, lease.fencingToken());
            assertTrue(cp.tryClaimApproval("mig-s", "ap-mig-1", "pod-1"));
            assertFalse(cp.tryClaimApproval("mig-s", "ap-mig-1", "pod-2"));
            log.registerRunThread("run-mig-1", "mig-s");
            assertEquals("mig-s", log.threadIdForRun("run-mig-1").orElseThrow());
        }
    }

    // -------------------------------------------------------------------------
    // Scenario 7: Multi-pod H2 JDBC 503 retry across 2 independent Pods
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void scenario7MultiPodTransient503RetryAcrossTwoPodsActuallyRetriesAndCompletes(JdbcDialect mode) {
        DataSource sharedDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "mp_s7_503");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-09T16:00:00Z"));
        AtomicInteger totalLlmCalls = new AtomicInteger();
        AtomicInteger podACalls = new AtomicInteger();
        AtomicInteger podBCalls = new AtomicInteger();

        LlmProvider failingPodAProvider = (req, sig, onEvent) -> {
            totalLlmCalls.incrementAndGet();
            podACalls.incrementAndGet();
            throw new TransientLlmException("Upstream 503 on Pod A", "openai", 503, "busy", null);
        };
        LlmProvider healthyPodBProvider = (req, sig, onEvent) -> {
            totalLlmCalls.incrementAndGet();
            podBCalls.incrementAndGet();
            return new ChatResponse(Message.AssistantMessage.text("Recovered on Pod B"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        JdbcSessionLeaseManager leaseA = JdbcSessionLeaseManager.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
        JdbcSessionLeaseManager leaseB = JdbcSessionLeaseManager.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
        JdbcSessionStore sessionStoreA = JdbcSessionStore.builder(sharedDs)
                .schemaAutoInit(true)
                .fencingGuard(leaseA.fencingGuard())
                .build();
        JdbcSessionStore sessionStoreB = JdbcSessionStore.builder(sharedDs)
                .schemaAutoInit(true)
                .fencingGuard(leaseB.fencingGuard())
                .build();
        JdbcScheduleStore scheduleStoreA = JdbcScheduleStore.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
        JdbcScheduleStore scheduleStoreB = JdbcScheduleStore.builder(sharedDs).schemaAutoInit(true).clock(clock).build();

        try (JdbcRunControlPlane cpA = JdbcRunControlPlane.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
             JdbcRunControlPlane cpB = JdbcRunControlPlane.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
             AgentRuntime runtimeA = AgentRuntime.builder()
                     .instanceId("pod-a")
                     .provider(failingPodAProvider)
                     .model(MODEL)
                     .sessionStore(sessionStoreA)
                     .leaseManager(leaseA)
                     .controlPlane(cpA)
                     .build();
             AgentRuntime runtimeB = AgentRuntime.builder()
                     .instanceId("pod-b")
                     .provider(healthyPodBProvider)
                     .model(MODEL)
                     .sessionStore(sessionStoreB)
                     .leaseManager(leaseB)
                     .controlPlane(cpB)
                     .build();
             ScheduleDispatcher dispatcherA = ScheduleDispatcher.builder(runtimeA)
                     .scheduleStore(scheduleStoreA)
                     .clock(clock)
                     .maxFailures(3)
                     .maxAutonomousWakeupsWithoutHumanInput(1)
                     .autoStart(false)
                     .build();
             ScheduleDispatcher dispatcherB = ScheduleDispatcher.builder(runtimeB)
                     .scheduleStore(scheduleStoreB)
                     .clock(clock)
                     .maxFailures(3)
                     .maxAutonomousWakeupsWithoutHumanInput(1)
                     .autoStart(false)
                     .build()) {

            Principal p = Principal.of("u-mp-503");
            sessionStoreA.create(SessionHeader.builder("s-mp-503")
                    .tenantId(p.tenantId())
                    .principalId(p.id())
                    .build());

            ScheduleRecord rec = dispatcherA.scheduleOnceDelay(
                    "s-mp-503", p, Duration.ofSeconds(15), "Check upstream health",
                    TimerCondition.none(), ScheduleDeliveryMode.WAKEUP, null, Map.of());

            // Attempt 0 hits Pod A -> 503 transient failure -> backs off and refunds autonomous counter
            clock.advance(Duration.ofSeconds(15));
            assertEquals(1, dispatcherA.pollOnceAndAwait());

            ScheduleRecord afterPodAFail = scheduleStoreB.get(rec.scheduleId()).orElseThrow();
            assertEquals(ScheduleStatus.ACTIVE, afterPodAFail.status());
            assertEquals(1, afterPodAFail.consecutiveFailures());
            assertEquals(0, afterPodAFail.fireCount());
            assertEquals(1, podACalls.get());
            assertEquals(0, podBCalls.get());
            assertEquals(0, dispatcherB.autonomousWakeupCount("s-mp-503"),
                    "Pod A's 503 failure must refund the shared JDBC autonomous wakeup slot");

            // Advance past exponential backoff (5s) -> Pod B picks up retry and ACTUALLY invokes LLM!
            clock.advance(Duration.ofSeconds(10));
            assertEquals(1, dispatcherB.pollOnceAndAwait());

            ScheduleRecord afterPodBRetry = scheduleStoreA.get(rec.scheduleId()).orElseThrow();
            assertEquals(ScheduleStatus.COMPLETED, afterPodBRetry.status());
            assertEquals(1, afterPodBRetry.fireCount());
            assertEquals(0, afterPodBRetry.consecutiveFailures());
            assertEquals(2, totalLlmCalls.get(),
                    "Pod B retry must invoke LLM a second time rather than misreporting DUPLICATE_IGNORED");
            assertEquals(1, podBCalls.get());
            assertEquals(1, dispatcherA.autonomousWakeupCount("s-mp-503"));
            assertEquals(1, dispatcherB.autonomousWakeupCount("s-mp-503"));
        }
    }

    // -------------------------------------------------------------------------
    // Scenario 8: Cross-pod autonomous wakeup limit (=1) shared in JDBC + restart + human-turn reset
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void scenario8CrossPodAutonomousWakeupLimitEnforcedAcrossPodsRestartsAndResetOnHumanTurn(JdbcDialect mode)
            throws Exception {
        DataSource sharedDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "mp_s8_cap");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-09T17:00:00Z"));
        AtomicInteger wakeupLlmCalls = new AtomicInteger();

        LlmProvider provider = (req, sig, onEvent) -> {
            Message last = req.messages().get(req.messages().size() - 1);
            if (last.plainText().contains("<scheduled-wakeup")) {
                wakeupLlmCalls.incrementAndGet();
            }
            return new ChatResponse(Message.AssistantMessage.text("ok"),
                    StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        JdbcSessionLeaseManager leaseA = JdbcSessionLeaseManager.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
        JdbcSessionLeaseManager leaseB = JdbcSessionLeaseManager.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
        JdbcSessionStore sessionStoreA = JdbcSessionStore.builder(sharedDs)
                .schemaAutoInit(true)
                .fencingGuard(leaseA.fencingGuard())
                .build();
        JdbcSessionStore sessionStoreB = JdbcSessionStore.builder(sharedDs)
                .schemaAutoInit(true)
                .fencingGuard(leaseB.fencingGuard())
                .build();
        JdbcScheduleStore scheduleStoreA = JdbcScheduleStore.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
        JdbcScheduleStore scheduleStoreB = JdbcScheduleStore.builder(sharedDs).schemaAutoInit(true).clock(clock).build();

        Principal p = Principal.of("u-mp-cap");
        String sid = "s-mp-cap";

        try (JdbcRunControlPlane cpA = JdbcRunControlPlane.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
             JdbcRunControlPlane cpB = JdbcRunControlPlane.builder(sharedDs).schemaAutoInit(true).clock(clock).build();
             AgentRuntime runtimeA = AgentRuntime.builder()
                     .instanceId("pod-a")
                     .provider(provider)
                     .model(MODEL)
                     .sessionStore(sessionStoreA)
                     .leaseManager(leaseA)
                     .controlPlane(cpA)
                     .build();
             AgentRuntime runtimeB = AgentRuntime.builder()
                     .instanceId("pod-b")
                     .provider(provider)
                     .model(MODEL)
                     .sessionStore(sessionStoreB)
                     .leaseManager(leaseB)
                     .controlPlane(cpB)
                     .build();
             ScheduleDispatcher dispatcherA = ScheduleDispatcher.builder(runtimeA)
                     .scheduleStore(scheduleStoreA)
                     .clock(clock)
                     .maxAutonomousWakeupsWithoutHumanInput(1)
                     .autoStart(false)
                     .build();
             ScheduleDispatcher dispatcherB = ScheduleDispatcher.builder(runtimeB)
                     .scheduleStore(scheduleStoreB)
                     .clock(clock)
                     .maxAutonomousWakeupsWithoutHumanInput(1)
                     .autoStart(false)
                     .build()) {

            sessionStoreA.create(SessionHeader.builder(sid)
                    .tenantId(p.tenantId())
                    .principalId(p.id())
                    .build());

            // Schedule 2 wakeups for the same session with NO human input in between (cap = 1)
            ScheduleRecord sched1 = dispatcherA.scheduleOnceDelay(
                    sid, p, Duration.ofSeconds(10), "Wakeup #1",
                    TimerCondition.none(), ScheduleDeliveryMode.WAKEUP, null, Map.of());
            ScheduleRecord sched2 = dispatcherB.scheduleOnceDelay(
                    sid, p, Duration.ofSeconds(20), "Wakeup #2",
                    TimerCondition.none(), ScheduleDeliveryMode.WAKEUP, null, Map.of());

            // Pod A fires Wakeup #1 -> succeeds, increments shared JDBC counter to 1
            clock.advance(Duration.ofSeconds(10));
            assertEquals(1, dispatcherA.pollOnceAndAwait());
            assertEquals(ScheduleStatus.COMPLETED, scheduleStoreB.get(sched1.scheduleId()).orElseThrow().status());
            assertEquals(1, wakeupLlmCalls.get());
            assertEquals(1, dispatcherA.autonomousWakeupCount(sid));
            assertEquals(1, dispatcherB.autonomousWakeupCount(sid));

            // Pod B claims Wakeup #2 -> MUST be blocked/cancelled by shared JDBC counter!
            clock.advance(Duration.ofSeconds(10));
            assertEquals(1, dispatcherB.pollOnceAndAwait());
            ScheduleRecord sched2After = scheduleStoreA.get(sched2.scheduleId()).orElseThrow();
            assertEquals(ScheduleStatus.CANCELLED, sched2After.status(),
                    "Second wakeup on Pod B must be cancelled when cross-pod limit=1 is exhausted");
            assertEquals(1, wakeupLlmCalls.get(), "Total successful wakeups across Pod A + Pod B must be strictly 1");

            // Simulated pod restart (brand new ScheduleDispatcher instance Pod C) STILL enforces persisted count=1!
            try (ScheduleDispatcher restartedPodC = ScheduleDispatcher.builder(runtimeB)
                    .scheduleStore(JdbcScheduleStore.builder(sharedDs).schemaAutoInit(false).clock(clock).build())
                    .clock(clock)
                    .maxAutonomousWakeupsWithoutHumanInput(1)
                    .autoStart(false)
                    .build()) {
                assertEquals(1, restartedPodC.autonomousWakeupCount(sid));
                assertThrows(IllegalStateException.class, () -> restartedPodC.scheduleOnceDelay(
                        sid, p, Duration.ofSeconds(10), "Blocked after restart",
                        TimerCondition.none(), ScheduleDeliveryMode.WAKEUP, null, Map.of()));
            }

            // Genuine human turn on Pod A resets shared JDBC counter -> Pod B sees 0 and can wake up 1 more time!
            runtimeA.openSession(sid, p).prompt("Human check-in on Pod A");
            assertEquals(0, dispatcherA.autonomousWakeupCount(sid));
            assertEquals(0, dispatcherB.autonomousWakeupCount(sid),
                    "Human turn on Pod A must reset shared JDBC counter visible to Pod B");

            // Schedule 2 concurrent due wakeups -> race Pod A and Pod B simultaneously -> strictly 1 wakes up!
            ScheduleRecord sched3 = dispatcherB.scheduleOnceDelay(
                    sid, p, Duration.ofSeconds(10), "Post-human wakeup A",
                    TimerCondition.none(), ScheduleDeliveryMode.WAKEUP, null, Map.of());
            ScheduleRecord sched4 = dispatcherA.scheduleOnceDelay(
                    sid, p, Duration.ofSeconds(10), "Post-human wakeup B",
                    TimerCondition.none(), ScheduleDeliveryMode.WAKEUP, null, Map.of());

            clock.advance(Duration.ofSeconds(10));
            CountDownLatch gate = new CountDownLatch(1);
            ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
            try {
                Future<Integer> fA = exec.submit(() -> {
                    gate.await();
                    return dispatcherA.pollOnceAndAwait();
                });
                Future<Integer> fB = exec.submit(() -> {
                    gate.await();
                    return dispatcherB.pollOnceAndAwait();
                });
                gate.countDown();
                fA.get(10, TimeUnit.SECONDS);
                fB.get(10, TimeUnit.SECONDS);
            } finally {
                HuskyExecutors.close(exec);
            }

            // Total wakeups across entire test: 1 (before human turn) + 1 (after human turn) = 2!
            assertEquals(2, wakeupLlmCalls.get(),
                    "Concurrent cross-pod wakeups with cap=1 must allow strictly 1 wakeup after human turn");
            Set<ScheduleStatus> postHumanStatuses = Set.of(
                    scheduleStoreA.get(sched3.scheduleId()).orElseThrow().status(),
                    scheduleStoreB.get(sched4.scheduleId()).orElseThrow().status()
            );
            assertEquals(Set.of(ScheduleStatus.COMPLETED, ScheduleStatus.CANCELLED), postHumanStatuses,
                    "One schedule must complete and the other must be cancelled by the atomic JDBC counter");
            assertEquals(1, dispatcherA.autonomousWakeupCount(sid));
            assertEquals(1, dispatcherB.autonomousWakeupCount(sid));
        }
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

    private static AgentTool simpleTool(String name, BiFunction<ToolContext, Map<String, Object>, ToolResult> fn) {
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

    private List<SseFrame> postSseWithIds(URI uri, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, resp.statusCode());
        assertTrue(resp.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
        List<SseFrame> frames = new ArrayList<>();
        try (InputStream is = resp.body()) {
            AgUiSseCodec.readSseStreamWithIds(is, AbortSignal.none(), (id, node) -> frames.add(new SseFrame(id, node)));
        }
        return frames;
    }

    private List<SseFrame> getSseWithIds(URI uri, String lastEventId) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).GET();
        if (lastEventId != null) {
            b.header("Last-Event-ID", lastEventId);
        }
        HttpResponse<InputStream> resp = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, resp.statusCode());
        List<SseFrame> frames = new ArrayList<>();
        try (InputStream is = resp.body()) {
            AgUiSseCodec.readSseStreamWithIds(is, AbortSignal.none(), (id, node) -> frames.add(new SseFrame(id, node)));
        }
        return frames;
    }

    private HttpResponse<String> postJson(URI uri, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> getJson(URI uri) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri).GET().build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
