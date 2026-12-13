package dev.openhusky.agui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.JournalEntryStatus;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.durable.TurnReconciliationPolicy;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunOptionsResolver;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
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

/**
 * Offline verification of RFC-028 Step 3 AG-UI native logical single-stream behavior,
 * writer-generation fencing, persisted open-spans crash closure, step-scoped {@code call_0}
 * deduplication, suppressed suspension {@code RUN_FINISHED}, {@code /turns} HTTP/SSE endpoints,
 * {@code POST /approve} durable routing, and {@code 403}/{@code 409} status code mapping.
 */
class DurableAgUiLogicalStreamAndHttpTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("test-agui-durable", 128_000, 4096);

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration d) {
            current.updateAndGet(t -> t.plus(d));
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

    @Test
    void agUiEventMapperScopesClosedToolCallsByStepPreventingCall0Collision() {
        AgUiEventMapper mapper = new AgUiEventMapper("thread-1", "run-1");
        Instant now = Instant.now();

        // Step 1 uses call_0
        mapper.map(new AgentEvent.RunStarted("thread-1", "run-1", now, Map.of()));
        mapper.map(new AgentEvent.StepStarted("thread-1", "run-1", 1, now));
        List<AgUiEvent> s1Delta = mapper.map(new AgentEvent.ToolCallDelta("thread-1", "run-1", "call_0", "search", "{\"q\":\"a\"}", now));
        List<AgUiEvent> s1Start = mapper.map(new AgentEvent.ToolCallStarted("thread-1", "run-1", "call_0", "search", "{\"q\":\"a\"}", now));
        List<AgUiEvent> s1Fin = mapper.map(new AgentEvent.ToolCallFinished("thread-1", "run-1", "call_0", "search", "res-a", false, 5L, Map.of(), 0L, 5L, false, now));

        assertTrue(s1Delta.stream().anyMatch(AgUiEvent.ToolCallStart.class::isInstance));
        assertTrue(s1Start.stream().anyMatch(AgUiEvent.ToolCallEnd.class::isInstance));
        assertTrue(s1Fin.stream().anyMatch(AgUiEvent.ToolCallResult.class::isInstance));

        // Step 2 ALSO uses call_0 (common in Gemini / OpenAI multi-step tool loops)
        mapper.map(new AgentEvent.StepStarted("thread-1", "run-1", 2, now));
        List<AgUiEvent> s2Delta = mapper.map(new AgentEvent.ToolCallDelta("thread-1", "run-1", "call_0", "search", "{\"q\":\"b\"}", now));
        List<AgUiEvent> s2Start = mapper.map(new AgentEvent.ToolCallStarted("thread-1", "run-1", "call_0", "search", "{\"q\":\"b\"}", now));
        List<AgUiEvent> s2Fin = mapper.map(new AgentEvent.ToolCallFinished("thread-1", "run-1", "call_0", "search", "res-b", false, 6L, Map.of(), 0L, 6L, false, now));

        assertTrue(s2Delta.stream().anyMatch(AgUiEvent.ToolCallStart.class::isInstance),
                "Step 2 call_0 MUST emit TOOL_CALL_START without colliding with Step 1 closedToolCalls");
        assertTrue(s2Start.stream().anyMatch(AgUiEvent.ToolCallEnd.class::isInstance),
                "Step 2 call_0 MUST emit TOOL_CALL_END without colliding with Step 1 closedToolCalls");
        assertTrue(s2Fin.stream().anyMatch(AgUiEvent.ToolCallResult.class::isInstance));
    }

    @Test
    void inMemoryEventStreamLogEnforcesWriterGenerationFencingOpenSpansAndStalePurge() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-01T10:00:00Z"));
        InMemoryEventStreamLog log = new InMemoryEventStreamLog(100, Duration.ofMinutes(5), clock);

        EventStreamLog.WriterClaimResult claim1 = log.claimWriterGeneration("turn-1", "sess-1", 1L);
        assertEquals(1L, claim1.writerGeneration());
        assertEquals(0L, claim1.lastSequenceId());
        assertFalse(claim1.openSpans().hasOpenSpans());

        EventStreamLog.OpenSpansSnapshot openSpans = new EventStreamLog.OpenSpansSnapshot(
                "msg-1", null, List.of("call_0"), 1);
        long seq1 = log.appendFenced("turn-1", 1L, new AgUiEvent.RunStarted("sess-1", "turn-1", 1L, Map.of()), openSpans);
        assertEquals(1L, seq1);
        assertEquals(openSpans, log.loadOpenSpans("turn-1"));

        // Generation 2 takes over and receives persisted openSpans
        EventStreamLog.WriterClaimResult claim2 = log.claimWriterGeneration("turn-1", "sess-1", 2L);
        assertEquals(2L, claim2.writerGeneration());
        assertEquals(1L, claim2.lastSequenceId());
        assertEquals(openSpans, claim2.openSpans());

        // Stale generation 1 write MUST fail without mutating the stream
        assertThrows(StaleStreamWriteException.class, () ->
                log.appendFenced("turn-1", 1L, new AgUiEvent.TextMessageContent("msg-1", "stale", 2L, Map.of()), openSpans));
        assertThrows(StaleStreamWriteException.class, () -> log.markTerminalFenced("turn-1", 1L));
        assertEquals(1, log.readAfter("turn-1", 0L, 50).size());
        assertFalse(log.isTerminal("turn-1"));

        // Stale unterminated reaping purges old non-terminal streams without touching fresh or terminal streams
        log.claimWriterGeneration("turn-fresh", "sess-2", 1L);
        log.appendFenced("turn-fresh", 1L, new AgUiEvent.RunStarted("sess-2", "turn-fresh", 1L, Map.of()), EventStreamLog.OpenSpansSnapshot.EMPTY);
        log.claimWriterGeneration("turn-done", "sess-3", 1L);
        log.appendFenced("turn-done", 1L, new AgUiEvent.RunStarted("sess-3", "turn-done", 1L, Map.of()), EventStreamLog.OpenSpansSnapshot.EMPTY);
        log.markTerminalFenced("turn-done", 1L);

        clock.advance(Duration.ofMinutes(2));
        log.appendFenced("turn-fresh", 1L, new AgUiEvent.StepStarted("step-1", 2L, Map.of()), null);

        int purged = log.purgeStaleUnterminated(clock.instant().minus(Duration.ofMinutes(1)));
        assertEquals(1, purged, "Only abandoned unterminated turn-1 should be purged");
        assertTrue(log.readAfter("turn-1", 0L, 10).isEmpty());
        assertEquals(2, log.readAfter("turn-fresh", 0L, 10).size());
        assertTrue(log.isTerminal("turn-done"));
    }

    @Test
    void durableStreamBridgeEmitsSingleRunStartedClosesAbandonedSpansOnTakeoverAndSuppressesAttemptRunFinished() {
        InMemoryEventStreamLog streamLog = new InMemoryEventStreamLog();
        DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(streamLog, true);

        Instant now = Instant.now();
        TurnSubmission submission = TurnSubmission.builder("sess-crash", "hello").turnId("turn-crash-1").build();
        InMemorySessionStore sessionStore = new InMemorySessionStore();
        InMemorySessionLeaseManager leaseManager = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvalStore = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leaseManager, sessionStore, approvalStore, Clock.systemUTC());
        TurnRecord submitted = turnStore.submit(Principal.anonymous(), submission, dev.openhusky.core.durable.TurnQuotas.unlimited(), now);

        bridge.onTurnSubmitted(submitted);

        // Attempt 1 starts, opens step-1 + text message + tool call, then crashes without finishing!
        DurableOwnership gen1 = new DurableOwnership("pod-1", 1L, 1L, submitted.executionIncarnation());
        bridge.onTurnAttemptStarted(submitted, gen1);
        bridge.onTurnEvent(submitted, gen1, new AgentEvent.RunStarted("sess-crash", "turn-crash-1", now, Map.of()));
        bridge.onTurnEvent(submitted, gen1, new AgentEvent.StepStarted("sess-crash", "turn-crash-1", 1, now));
        bridge.onTurnEvent(submitted, gen1, new AgentEvent.TextDelta("sess-crash", "turn-crash-1", "partial-", now));
        // Attempt-level RunFinished during non-terminal state is suppressed!
        bridge.onTurnEvent(submitted, gen1, new AgentEvent.RunFinished(
                "sess-crash", "turn-crash-1", StopReason.END_TURN, RunTerminationReason.SUSPENDED_WAITING_APPROVAL,
                TokenUsage.ZERO, 10L, null, now));
        assertFalse(streamLog.isTerminal("turn-crash-1"));

        // Re-open text message & tool call to simulate mid-stream crash
        bridge.onTurnEvent(submitted, gen1, new AgentEvent.StepStarted("sess-crash", "turn-crash-1", 1, now));
        bridge.onTurnEvent(submitted, gen1, new AgentEvent.TextDelta("sess-crash", "turn-crash-1", "cut-off", now));
        EventStreamLog.OpenSpansSnapshot persisted = streamLog.loadOpenSpans("turn-crash-1");
        assertNotNull(persisted.openTextMessageId());
        assertEquals(1, persisted.openStepIndex());

        // Attempt 2 takes over on a fresh bridge instance (simulating another pod!)
        DurableAgUiStreamBridge pod2Bridge = DurableAgUiStreamBridge.create(streamLog, true);
        DurableOwnership gen2 = new DurableOwnership("pod-2", 2L, 2L, submitted.executionIncarnation());
        pod2Bridge.onTurnAttemptStarted(submitted, gen2);
        // Attempt 2's RunStarted must be suppressed!
        pod2Bridge.onTurnEvent(submitted, gen2, new AgentEvent.RunStarted("sess-crash", "turn-crash-1", now, Map.of()));
        pod2Bridge.onTurnEvent(submitted, gen2, new AgentEvent.TurnRecovered("sess-crash", "turn-crash-1", 2L, 1, "MODEL_STEP_PENDING", now));
        pod2Bridge.onTurnEvent(submitted, gen2, new AgentEvent.StepStarted("sess-crash", "turn-crash-1", 1, now));
        pod2Bridge.onTurnEvent(submitted, gen2, new AgentEvent.TextDelta("sess-crash", "turn-crash-1", "final answer", now));

        // Stale Attempt 1 tries to write after takeover -> silently rejected, never corrupts stream!
        bridge.onTurnEvent(submitted, gen1, new AgentEvent.TextDelta("sess-crash", "turn-crash-1", "ZOMBIE", now));

        // Commit terminal completion on Attempt 2
        TurnRecord terminal = new TurnRecord(
                submitted.turnId(), submitted.sessionId(), submitted.seqNo(),
                submitted.tenantId(), submitted.principalId(), submitted.idempotencyKey(),
                submitted.payloadDigest(), TurnStatus.COMPLETED, submitted.checkpoint(),
                submitted.inputJson(), submitted.source(), submitted.modelId(),
                submitted.providerId(), submitted.profileId(), submitted.metadata(),
                2L, 1, 3, 0, 5, "pod-2", 2L, now, now, false, null,
                RunTerminationReason.COMPLETED, "final answer", null, null,
                now, now, now, now, submitted.executionIncarnation());
        pod2Bridge.onTurnCompleted(terminal, gen2);

        assertTrue(streamLog.isTerminal("turn-crash-1"));
        List<AgUiEvent> events = streamLog.readAfter("turn-crash-1", 0L, 100).stream()
                .map(EventStreamLog.SequencedEvent::event)
                .toList();

        long runStartedCount = events.stream().filter(AgUiEvent.RunStarted.class::isInstance).count();
        long runFinishedCount = events.stream().filter(AgUiEvent.RunFinished.class::isInstance).count();
        long textStarts = events.stream().filter(AgUiEvent.TextMessageStart.class::isInstance).count();
        long textEnds = events.stream().filter(AgUiEvent.TextMessageEnd.class::isInstance).count();
        long stepStarts = events.stream().filter(AgUiEvent.StepStarted.class::isInstance).count();
        long stepEnds = events.stream().filter(AgUiEvent.StepFinished.class::isInstance).count();

        assertEquals(1, runStartedCount, "Must emit exactly one logical RUN_STARTED");
        assertEquals(1, runFinishedCount, "Must emit exactly one logical RUN_FINISHED");
        assertEquals(textStarts, textEnds, "Abandoned TextMessage span must be synthetically closed on takeover");
        assertEquals(stepStarts, stepEnds, "Abandoned Step span must be synthetically closed on takeover");
        assertTrue(events.stream().anyMatch(e -> e instanceof AgUiEvent.Custom c && "openhusky:turn_recovered".equals(c.name())));
        assertFalse(events.stream().anyMatch(e -> e instanceof AgUiEvent.TextMessageContent t && "ZOMBIE".equals(t.delta())),
                "Zombie pod write from stale generation must be rejected");
    }

    @Test
    void httpTurnsEndpointsSupportSubmitTailApprovalResumeCancelReconcileAndStatusCodes() throws Exception {
        InMemorySessionStore sessionStore = new InMemorySessionStore();
        InMemorySessionLeaseManager leaseManager = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvalStore = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leaseManager, sessionStore, approvalStore, Clock.systemUTC());
        InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(turnStore, sessionStore);
        InMemoryEventStreamLog eventStreamLog = new InMemoryEventStreamLog();

        AgentTool writeTool = new AgentTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("deploy_release", "Deploys a release", MAPPER.valueToTree(Map.of(
                        "type", "object",
                        "properties", Map.of("version", Map.of("type", "string")),
                        "required", List.of("version")
                )));
            }

            @Override
            public boolean readOnly() {
                return false;
            }

            @Override
            public ToolRecoveryPolicy recoveryPolicy() {
                return ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION;
            }

            @Override
            public ToolResult execute(ToolContext ctx, Map<String, Object> arguments) {
                return ToolResult.ok("deployed-" + arguments.get("version"));
            }
        };

        AtomicInteger modelCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            String lastUser = req.messages().stream()
                    .filter(Message.UserMessage.class::isInstance)
                    .map(Message.UserMessage.class::cast)
                    .map(Message.UserMessage::plainText)
                    .reduce((a, b) -> b)
                    .orElse("");
            boolean hasToolResult = req.messages().stream().anyMatch(Message.ToolMessage.class::isInstance);
            if (lastUser.contains("deploy") && !hasToolResult) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("call_0", "deploy_release", "{\"version\":\"1.0\"}")),
                                StopReason.TOOL_USE,
                                new TokenUsage(10, 8, 0, 0),
                                Map.of()),
                        StopReason.TOOL_USE,
                        new TokenUsage(10, 8, 0, 0),
                        MODEL.id());
            }
            modelCalls.incrementAndGet();
            String reply = "ok:" + lastUser;
            onEvent.accept(new StreamEvent.TextDelta(reply));
            return new ChatResponse(
                    Message.AssistantMessage.text(reply),
                    StopReason.END_TURN,
                    new TokenUsage(10, 5, 0, 0),
                    MODEL.id());
        };

        AgentRuntime runtime = AgentRuntime.builder()
                .instanceId("http-pod-1")
                .llmClient(new LlmClient(provider, List.of()))
                .model(MODEL)
                .sessionStore(sessionStore)
                .leaseManager(leaseManager)
                .turnStore(turnStore)
                .toolExecutionJournal(journal)
                .approvalStore(approvalStore)
                .approvalMode(ApprovalMode.SUSPEND)
                .permissionPolicy(PermissionPolicy.failClosed().allowReadOnlyTools().requireApproval("deploy_release").build())
                .sessionAccessPolicy(SessionAccessPolicy.PRINCIPAL_ISOLATED)
                .tool(writeTool)
                .build();

        AtomicBoolean allowReconcile = new AtomicBoolean(false);
        TurnReconciliationPolicy reconPolicy = (operator, turn, info, resolution) ->
                allowReconcile.get() && "ops-admin".equals(operator.id());

        DurableTurnRuntime durableRuntime = DurableTurnRuntime.builder(runtime)
                .instanceId("http-pod-1")
                .autoStart(true)
                .pollInterval(Duration.ofMillis(25))
                .reconciliationPolicy(reconPolicy)
                .build();

        AgUiRunner runner = AgUiRunner.builder(runtime)
                .eventStreamLog(eventStreamLog)
                .durableTurnRuntime(durableRuntime)
                .build();

        AgUiRunOptionsResolver bridgedResolver = AgUiRunOptionsResolver.fromCore(ctx -> RunOptions.empty());
        AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.builder(runner)
                .runOptionsResolver(bridgedResolver)
                .principalResolver(exchange -> {
                    String user = exchange.getRequestHeaders().getFirst("X-User");
                    if (user == null || user.isBlank()) {
                        return null;
                    }
                    return Principal.of(user, "tenant-a");
                })
                .heartbeatInterval(Duration.ZERO)
                .build();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService httpExec = HuskyExecutors.newVirtualOrCachedExecutor("test-agui-turns-http-");
        server.setExecutor(httpExec);
        server.createContext("/agui", handler);
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/agui";
        HttpClient http = HttpClient.newHttpClient();

        try {
            // 1. POST /turns -> 202 Accepted with sanitized TurnView
            HttpResponse<String> submitResp = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "alice")
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {"sessionId":"sess-http-1","prompt":"hello durable","idempotencyKey":"idem-1"}
                            """))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, submitResp.statusCode(), submitResp.body());
            JsonNode viewJson = MAPPER.readTree(submitResp.body());
            String turnId = viewJson.get("turnId").asText();
            assertEquals("sess-http-1", viewJson.get("sessionId").asText());
            assertNull(viewJson.get("leaseFencingToken"), "TurnView must NOT expose internal fencing tokens");
            assertNull(viewJson.get("inputJson"), "TurnView must NOT expose raw inputJson");

            // 2. Duplicate idempotencyKey with different prompt -> 409 Conflict
            HttpResponse<String> conflictResp = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "alice")
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {"sessionId":"sess-http-1","prompt":"DIFFERENT PROMPT","idempotencyKey":"idem-1"}
                            """))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(409, conflictResp.statusCode(), conflictResp.body());

            // 3. Unauthorized principal GET /turns/{turnId} -> 403 Forbidden
            HttpResponse<String> forbiddenResp = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns/" + turnId))
                    .header("X-User", "bob")
                    .GET()
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, forbiddenResp.statusCode(), forbiddenResp.body());

            // 4. GET /turns/{turnId}/events -> SSE stream completes cleanly and supports Last-Event-ID replay
            HttpResponse<String> sseResp = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns/" + turnId + "/events"))
                    .header("X-User", "alice")
                    .header("Accept", "text/event-stream")
                    .GET()
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, sseResp.statusCode());
            assertTrue(sseResp.body().contains("RUN_STARTED"));
            assertTrue(sseResp.body().contains("RUN_FINISHED"));

            // Replay from Last-Event-ID: 1 omits event id: 1
            HttpResponse<String> replayResp = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns/" + turnId + "/events"))
                    .header("X-User", "alice")
                    .header("Last-Event-ID", "1")
                    .GET()
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, replayResp.statusCode());
            assertFalse(replayResp.body().contains("RUN_STARTED"), "Event 1 should be skipped when Last-Event-ID=1");
            assertTrue(replayResp.body().contains("RUN_FINISHED"));

            // 5. POST /turns with Accept: text/event-stream -> submits + tails immediately!
            HttpResponse<String> submitAndTail = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .header("X-User", "alice")
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {"sessionId":"sess-http-1","prompt":"stream directly"}
                            """))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, submitAndTail.statusCode());
            assertTrue(submitAndTail.body().contains("RUN_STARTED"));
            assertTrue(submitAndTail.body().contains("stream directly"));
            assertTrue(submitAndTail.body().contains("RUN_FINISHED"));

            // 6. Durable HITL approval: tailer stays open across suspension gap until POST /approve resumes it!
            HttpResponse<String> hitlSubmit = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "alice")
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {"sessionId":"sess-hitl-1","prompt":"please deploy"}
                            """))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, hitlSubmit.statusCode());
            String hitlTurnId = MAPPER.readTree(hitlSubmit.body()).get("turnId").asText();

            // Start a background SSE tailer BEFORE approval is resolved
            List<AgUiEvent> tailedEvents = new CopyOnWriteArrayList<>();
            CountDownLatch tailDone = new CountDownLatch(1);
            Thread tailThread = HuskyExecutors.startThread("test-hitl-tailer", () -> {
                try {
                    runner.streamTurn(hitlTurnId, Principal.of("alice", "tenant-a"), 0L, AbortSignal.none(),
                            se -> tailedEvents.add(se.event()));
                } finally {
                    tailDone.countDown();
                }
            });

            // Wait until turn reaches SUSPENDED_WAITING_APPROVAL
            String approvalId = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                HttpResponse<String> getHitl = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns/" + hitlTurnId))
                        .header("X-User", "alice")
                        .GET()
                        .build(), HttpResponse.BodyHandlers.ofString());
                JsonNode node = MAPPER.readTree(getHitl.body());
                if ("SUSPENDED_WAITING_APPROVAL".equals(node.get("status").asText())) {
                    approvalId = node.get("activeApprovalId").asText();
                    break;
                }
                Thread.sleep(20);
            }
            assertNotNull(approvalId, "Turn should suspend waiting for approval");
            assertEquals(1, tailDone.getCount(), "Tailer MUST remain alive across SUSPENDED_WAITING_APPROVAL gap!");

            // Approve via POST /approve (routes automatically to durableTurnRuntime.resumeApproval!)
            HttpResponse<String> approveResp = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/approve"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "alice")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"approvalId\":\"" + approvalId
                            + "\",\"threadId\":\"sess-hitl-1\",\"decision\":\"APPROVE_ONCE\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, approveResp.statusCode(), approveResp.body());
            assertTrue(MAPPER.readTree(approveResp.body()).get("resolved").asBoolean());

            assertTrue(tailDone.await(5, TimeUnit.SECONDS), "Tailer should finish cleanly after approval resume");
            tailThread.join(1000);
            assertEquals(1, tailedEvents.stream().filter(AgUiEvent.RunStarted.class::isInstance).count());
            assertEquals(1, tailedEvents.stream().filter(AgUiEvent.RunFinished.class::isInstance).count());
            assertTrue(tailedEvents.stream().anyMatch(e -> e instanceof AgUiEvent.Custom c && "openhusky:approval_requested".equals(c.name())));
            assertTrue(tailedEvents.stream().anyMatch(e -> e instanceof AgUiEvent.Custom c && "openhusky:approval_resolved".equals(c.name())));

            // 7. POST /turns/{turnId}/cancel
            DurableTurnRuntime pausedRuntime = DurableTurnRuntime.builder(runtime)
                    .instanceId("paused-pod")
                    .autoStart(false)
                    .build();
            TurnRecord queued = pausedRuntime.submit(Principal.of("alice", "tenant-a"),
                    TurnSubmission.builder("sess-cancel-1", "will cancel")
                            .nextAttemptAt(Instant.now().plus(Duration.ofHours(1)))
                            .build());
            HttpResponse<String> cancelResp = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns/" + queued.turnId() + "/cancel"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "alice")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"reason\":\"user aborted\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, cancelResp.statusCode(), cancelResp.body());
            assertEquals("CANCELLED", MAPPER.readTree(cancelResp.body()).get("status").asText());
            pausedRuntime.close();

            // 8. POST /turns/{turnId}/reconcile -> 403 when denied, 200 when authorized
            Principal ops = Principal.of("ops-admin", "tenant-a");
            TurnRecord unkTurn = turnStore.submit(ops,
                    TurnSubmission.builder("sess-recon-1", "reconcile me")
                            .nextAttemptAt(Instant.now().plus(Duration.ofHours(1)))
                            .build(),
                    dev.openhusky.core.durable.TurnQuotas.unlimited(),
                    Instant.now());
            var claimedUnk = turnStore.claimNextRunnable("manual-worker", Duration.ofSeconds(30), Instant.now().plus(Duration.ofHours(2))).orElseThrow();
            ToolInvocationId invId = new ToolInvocationId(unkTurn.turnId(), "asst-entry-1", "call_0");
            journal.recordDispatched("sess-recon-1", claimedUnk.ownership(), invId, 1, "deploy_release",
                    null, "{\"version\":\"2.0\"}", "digest-1", ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, Instant.now());
            journal.markUnknown("sess-recon-1", claimedUnk.ownership(), invId, Instant.now());
            turnStore.suspend(unkTurn.turnId(), claimedUnk.ownership(), TurnStatus.SUSPENDED_UNKNOWN_EFFECT,
                    claimedUnk.turn().checkpoint().toBuilder()
                            .phase(dev.openhusky.core.durable.ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                            .activeAssistantEntryId("asst-entry-1")
                            .unknownToolCallId("call_0")
                            .build(),
                    Instant.now());

            String reconcileBody = """
                    {
                      "assistantMessageEntryId": "asst-entry-1",
                      "toolCallId": "call_0",
                      "resolutionType": "SUPPLY_RESULT",
                      "resultText": "confirmed deployed",
                      "auditReason": "verified in production dashboard"
                    }
                    """;
            // Denied by policy -> 403 Forbidden
            HttpResponse<String> deniedRecon = http.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/turns/" + unkTurn.turnId() + "/reconcile"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "ops-admin")
                    .POST(HttpRequest.BodyPublishers.ofString(reconcileBody))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, deniedRecon.statusCode(), deniedRecon.body());

            // Allowed by policy -> 200 OK with sanitized TurnView
            allowReconcile.set(true);
            HttpResponse<String> okRecon = http.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/turns/" + unkTurn.turnId() + "/reconcile"))
                    .header("Content-Type", "application/json")
                    .header("X-User", "ops-admin")
                    .POST(HttpRequest.BodyPublishers.ofString(reconcileBody))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, okRecon.statusCode(), okRecon.body());
            JsonNode reconJson = MAPPER.readTree(okRecon.body());
            assertTrue(reconJson.get("turnResumed").asBoolean());
            assertEquals("RECONCILED", reconJson.get("journalStatus").asText());
            assertEquals(JournalEntryStatus.RECONCILED, journal.get(invId).orElseThrow().status());
        } finally {
            server.stop(0);
            HuskyExecutors.close(httpExec);
            runner.close();
            durableRuntime.close();
            runtime.close();
        }
    }

    @Test
    void turnsRoutesReturn404WhenDurableTurnRuntimeIsNotWired() throws Exception {
        AgentRuntime runtime = AgentRuntime.builder()
                .llmClient(new LlmClient((req, sig, onEvent) -> new ChatResponse(
                        Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()), List.of()))
                .model(MODEL)
                .build();
        AgUiRunner runner = AgUiRunner.builder(runtime).build();
        AgUiJdkHttpHandler handler = AgUiJdkHttpHandler.of(runner);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor("test-agui-nodurable-");
        server.setExecutor(exec);
        server.createContext("/agui", handler);
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/agui";
        HttpClient http = HttpClient.newHttpClient();
        try {
            HttpResponse<String> resp = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/turns"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"sessionId\":\"s1\",\"prompt\":\"hi\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, resp.statusCode());
        } finally {
            server.stop(0);
            HuskyExecutors.close(exec);
            runner.close();
            runtime.close();
        }
    }
}
