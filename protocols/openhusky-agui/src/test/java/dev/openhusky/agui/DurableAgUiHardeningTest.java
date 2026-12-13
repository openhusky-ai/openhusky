package dev.openhusky.agui;

import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.durable.DurableException;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class DurableAgUiHardeningTest {
    private static final Principal ALICE = Principal.of("alice", "a");
    private static final Principal BOB = Principal.of("bob", "b");
    private static final String ERROR = "provider failed Authorization: Bearer exampleSecret jdbc:h2:mem:privateDb";
    private final InMemorySessionStore sessions = new InMemorySessionStore();
    private final InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
    private final InMemoryApprovalStore approvals = new InMemoryApprovalStore();
    private final InMemoryTurnStore store = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
    private final InMemoryEventStreamLog log = new InMemoryEventStreamLog();
    private final AgentRuntime runtime = AgentRuntime.builder()
            .provider((request, signal, listener) -> { throw new IllegalStateException(ERROR); })
            .model(ModelSpec.custom("test", 4096, 512))
            .sessionStore(sessions).leaseManager(leases).turnStore(store).approvalStore(approvals)
            .toolExecutionJournal(new InMemoryToolExecutionJournal(store, sessions))
            .sessionAccessPolicy(SessionAccessPolicy.PRINCIPAL_ISOLATED).build();
    private final DurableTurnRuntime durable = DurableTurnRuntime.builder(runtime).autoStart(false)
            .runOptionsResolver(context -> {
                if ("resolver".equals(context.sessionId())) {
                    throw new IllegalStateException(ERROR);
                }
                return RunOptions.empty();
            })
            .inputSanitizer((principal, session, content) -> {
                if ("infrastructure".equals(session)) {
                    throw new dev.openhusky.core.durable.DurableInfrastructureException("internal driver failure " + ERROR);
                }
                if (session.endsWith("_QUOTA_EXCEEDED")) {
                    throw new DurableException(session, ERROR);
                }
                return content;
            }).build();
    private final AgUiRunner runner = AgUiRunner.builder(runtime).durableTurnRuntime(durable).eventStreamLog(log).build();

    @AfterEach
    void close() {
        runner.close();
        durable.close();
        runtime.close();
    }

    @Test
    void infrastructureErrorsAndNestedToolErrorsAreSanitized() {
        var error = AgUiHttpProtocol.mapException(new dev.openhusky.core.durable.DurableInfrastructureException(
                "internal driver failure " + ERROR));
        assertEquals(503, error.statusCode());
        assertEquals("Durable persistence infrastructure error", error.message());
        var mapper = new AgUiEventMapper("a", "t");
        var nested = Map.of("authorization", "hidden", "apiKey", "hidden", "password", "hidden",
                "jdbcUrl", "hidden", "message", ERROR, "count", 3);
        var details = Map.<String, Object>of("nested", new Object[]{nested}, "set", java.util.Set.of(nested));
        var events = mapper.map(new AgentEvent.ToolCallFinished("a", "t", "c", "tool", ERROR, true, 1,
                details, 0, 1, false, Instant.now()));
        assertInstanceOf(AgUiEvent.ToolCallResult.class, events.get(events.size() - 1));
        String json = AgUiSseCodec.encodeJson(events.get(events.size() - 1));
        assertSanitized(json);
        assertFalse(json.contains("hidden"));
        assertTrue(json.contains("count"));
    }

    @Test
    void restrictedControlsCheckDurableOwnershipBeforeHeaderCreation() {
        runner.submitTurn(ALICE, TurnSubmission.builder("a", "hello").turnId("t").build());
        for (int attempt = 0; attempt < 2; attempt++) {
            assertTrue(sessions.getHeader("a").isEmpty());
            for (Principal caller : new Principal[]{BOB, null}) {
                assertThrows(SessionAccessDeniedException.class, () -> runner.steer("a", caller, "stop"));
                assertThrows(SessionAccessDeniedException.class, () -> runner.followUp("a", caller, "again"));
                assertThrows(SessionAccessDeniedException.class, () -> runner.abort("a", "t", caller, "stop"));
                assertThrows(SessionAccessDeniedException.class, () -> runner.getThreadStatus("a", caller));
            }
            assertDoesNotThrow(() -> runner.getThreadStatus("a", ALICE));
            if (attempt == 0) {
                store.claimNextRunnable("worker", Duration.ofMinutes(1), null).orElseThrow();
            }
        }
    }

    @Test
    void reusedTurnIdStreamsOnlyTheNewIncarnation() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        try (var rt = AgentRuntime.builder().sessionStore(sessions).leaseManager(leases).turnStore(store)
                .toolExecutionJournal(runtime.toolExecutionJournal()).approvalStore(approvals)
                .model(ModelSpec.custom("test", 4096, 512)).provider((req, signal, listener) -> {
                    String answer = "answer-" + calls.incrementAndGet();
                    listener.accept(new StreamEvent.TextDelta(answer));
                    return new ChatResponse(Message.AssistantMessage.text(answer), StopReason.END_TURN, TokenUsage.ZERO, "test");
                }).build();
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build();
             var ui = AgUiRunner.builder(rt).durableTurnRuntime(worker).eventStreamLog(log).build()) {
            for (int i = 1; i <= 2; i++) {
                ui.submitTurn(ALICE, TurnSubmission.builder("a", "prompt-" + i).turnId("t").build());
                assertFalse(log.isTerminal("t"));
                assertTrue(log.readAfter("t", 0, 100).isEmpty());
                assertTrue(worker.processNextTurnOnce());
                List<EventStreamLog.SequencedEvent> events = new ArrayList<>();
                ui.streamTurn("t", ALICE, 0, AbortSignal.none(), events::add);
                assertEquals(1, events.get(0).sequenceId());
                assertEquals(List.of("answer-" + i), events.stream().map(EventStreamLog.SequencedEvent::event)
                        .filter(AgUiEvent.TextMessageContent.class::isInstance)
                        .map(e -> ((AgUiEvent.TextMessageContent) e).delta()).toList());
                assertInstanceOf(AgUiEvent.RunFinished.class, events.get(events.size() - 1).event());
                assertEquals(1, store.purgeTerminalBefore(Instant.now().plusSeconds(1), 1));
            }
        }
    }

    @Test
    void attachmentRepairsAReusedIdWhenTheSubmitObserverWasAbsent() {
        log.claimWriterGeneration("t", "a", 1, "old");
        log.appendFenced("t", 1, "old", new AgUiEvent.TextMessageContent("m", "old", 1, Map.of()), null);
        log.markTerminalFenced("t", 1, "old");
        var turn = store.submit(ALICE, TurnSubmission.builder("a", "new").turnId("t").build(), null, null);
        var claim = store.claimNextRunnable("worker", Duration.ofMinutes(1), null).orElseThrow();
        store.markTerminal("t", claim.ownership(), TurnStatus.COMPLETED, turn.checkpoint(),
                RunTerminationReason.COMPLETED, "done", null, null, null);
        List<AgUiEvent> events = new ArrayList<>();
        runner.streamRun("t", null, ALICE, 0, AbortSignal.none(), e -> events.add(e.event()));
        assertEquals(turn.executionIncarnation(), log.streamMetadata("t").orElseThrow().incarnation());
        assertEquals(1, events.size());
        assertInstanceOf(AgUiEvent.RunFinished.class, events.get(0));
    }

    @Test
    void streamOwnershipAndGenerationAreImmutableUntilTakeover() {
        log.registerRunThread("t", "a");
        assertEquals("a", log.streamMetadata("t").orElseThrow().sessionId());
        log.claimWriterGeneration("t", "a", 1);
        assertThrows(SecurityException.class, () -> log.registerRunThread("t", "b"));
        assertThrows(SecurityException.class, () -> log.claimWriterGeneration("t", "b", 2));
        var wrong = new AgUiEvent.RunStarted("b", "t", 1, Map.of());
        assertThrows(SecurityException.class, () -> log.appendFenced("t", 1, wrong));
        assertTrue(log.revokeWriter("t", 1));
        assertFalse(log.revokeWriter("t", 1));
        var frame = new AgUiEvent.RunStarted("a", "t", 1, Map.of());
        assertThrows(StaleStreamWriteException.class, () -> log.appendFenced("t", 1, frame));
        assertThrows(StaleStreamWriteException.class, () -> log.append("t", frame));
        assertThrows(StaleStreamWriteException.class, () -> log.markTerminal("t"));
        assertEquals(0, log.streamMetadata("t").orElseThrow().lastSequenceId());
    }

    @Test
    void restrictedRunnerRejectsSpoofedMissingAndUnknownOwnership() {
        var turn = runner.submitTurn(ALICE, TurnSubmission.builder("a", "hello").build());
        runner.submitTurn(BOB, TurnSubmission.builder("b", "hi").build());
        String id = turn.turnId();
        assertThrows(SessionAccessDeniedException.class, () -> runner.getTurn(BOB, id));
        String incarnation = store.getTurn(id).orElseThrow().executionIncarnation();
        log.claimWriterGeneration(id, "a", 1, incarnation);
        log.markTerminalFenced(id, 1, incarnation);
        log.registerRunThread("unowned", "unknown");
        log.markTerminal("unowned");
        log.markTerminal("unbound");
        for (String run : List.of(id, "unowned", "unbound")) {
            for (String thread : new String[]{null, "b"}) {
                assertThrows(SessionAccessDeniedException.class,
                        () -> runner.streamRun(run, thread, BOB, 0, AbortSignal.none(), e -> fail()));
            }
        }
        assertThrows(SessionAccessDeniedException.class, () -> runner.verifyStreamAccess(id, "b", ALICE));
        assertThrows(SessionAccessDeniedException.class, () -> runner.verifyStreamAccess(id, null, null));
        assertEquals("a", runner.verifyStreamAccess(id, null, ALICE));
    }

    @Test
    void crashBetweenStartAndContentPersistsTheExactFrameAndYieldRevokesTheNextWriter() throws Exception {
        var turn = durable.submit(ALICE, TurnSubmission.builder("a", "hi").turnId("t").build());
        var first = new DurableOwnership("first", 1, 1, turn.executionIncarnation());
        var bridge = runner.durableStreamBridge();
        bridge.onTurnAttemptStarted(turn, first);
        Instant now = Instant.now();
        bridge.onTurnEvent(turn, first, new AgentEvent.StepStarted("a", "t", 1, now));
        try (var registration = log.subscribe("t", frame -> {
            if (frame.event() instanceof AgUiEvent.TextMessageStart) {
                log.revokeWriter("t", 1, turn.executionIncarnation());
            }
        })) {
            bridge.onTurnEvent(turn, first, new AgentEvent.TextDelta("a", "t", "partial", now));
        }
        var start = assertInstanceOf(AgUiEvent.TextMessageStart.class, log.readAfter("t", 1, 1).get(0).event());
        assertEquals(start.messageId(), log.loadOpenSpans("t").openTextMessageId());
        assertEquals(2, log.readAfter("t", 0, 10).size());
        var next = new DurableOwnership("next", 2, 2, turn.executionIncarnation());
        List<EventStreamLog.OpenSpansSnapshot> snapshots = new ArrayList<>();
        try (var registration = log.subscribe("t", frame -> snapshots.add(log.loadOpenSpans("t")))) {
            bridge.onTurnAttemptStarted(turn, next);
        }
        assertEquals(List.of(new EventStreamLog.OpenSpansSnapshot(null, null, List.of(), 1),
                EventStreamLog.OpenSpansSnapshot.EMPTY), snapshots);
        assertEquals(start.messageId(), assertInstanceOf(AgUiEvent.TextMessageEnd.class,
                log.readAfter("t", 2, 1).get(0).event()).messageId());
        bridge.onTurnYielded(turn, next);
        assertThrows(StaleStreamWriteException.class, () -> log.appendFenced("t", 2, start));
    }

    @Test
    void reasoningAndToolFramesRecoverOnlyTheirStillOpenSpans() throws Exception {
        var turn = durable.submit(ALICE, TurnSubmission.builder("a", "hi").turnId("t").build());
        var first = new DurableOwnership("first", 1, 1, turn.executionIncarnation());
        var bridge = runner.durableStreamBridge();
        bridge.onTurnAttemptStarted(turn, first);
        try (var registration = log.subscribe("t", frame -> {
            if (frame.event() instanceof AgUiEvent.ReasoningStart) {
                log.revokeWriter("t", 1, turn.executionIncarnation());
            }
        })) {
            bridge.onTurnEvent(turn, first, new AgentEvent.ThinkingDelta("a", "t", "thinking", Instant.now()));
        }
        assertNotNull(log.loadOpenSpans("t").openReasoningId());
        var next = new DurableOwnership("next", 2, 2, turn.executionIncarnation());
        bridge.onTurnAttemptStarted(turn, next);
        assertEquals(List.of(AgUiEventType.REASONING_START, AgUiEventType.REASONING_END),
                log.readAfter("t", 0, 10).stream().map(e -> e.event().type()).toList());
        try (var registration = log.subscribe("t", frame -> {
            if (frame.event() instanceof AgUiEvent.ToolCallStart) {
                log.revokeWriter("t", 2, turn.executionIncarnation());
            }
        })) {
            bridge.onTurnEvent(turn, next, new AgentEvent.ToolCallStarted("a", "t", "call", "tool", "{}", Instant.now()));
        }
        assertEquals(List.of("call"), log.loadOpenSpans("t").openToolCallIds());
    }

    @Test
    void failedTerminalReplayResumesAfterErrorWithoutDuplicatingIt() {
        durable.submit(ALICE, TurnSubmission.builder("a", "hi").turnId("t").build());
        var claim = store.claimNextRunnable("worker", Duration.ofMinutes(1), null).orElseThrow();
        log.claimWriterGeneration("t", "a", 1, claim.turn().executionIncarnation());
        log.appendFenced("t", 1, claim.turn().executionIncarnation(), new AgUiEvent.RunError("failed", "PROVIDER", 1, Map.of()), null);
        store.markTerminal("t", claim.ownership(), TurnStatus.FAILED, claim.turn().checkpoint(),
                RunTerminationReason.ERROR, null, "PROVIDER", ERROR, null);
        new AgUiRunStreamTailer(runner, 8, Duration.ofMillis(10))
                .streamRun("t", null, ALICE, 0, AbortSignal.none(), e -> {});
        assertEquals(List.of(AgUiEventType.RUN_ERROR, AgUiEventType.RUN_FINISHED),
                log.readAfter("t", 0, 10).stream().map(e -> e.event().type()).toList());
    }

    @ParameterizedTest
    @EnumSource(value = TurnStatus.class, names = {"COMPLETED", "FAILED", "CANCELLED"})
    void attachmentRepairsCommittedTerminalTurnsExactlyOnce(TurnStatus status) {
        durable.submit(ALICE, TurnSubmission.builder("a", "hi").turnId("t").build());
        var claim = store.claimNextRunnable("worker", Duration.ofMinutes(1), null).orElseThrow();
        log.claimWriterGeneration("t", "a", 1, claim.turn().executionIncarnation());
        log.appendFenced("t", 1, claim.turn().executionIncarnation(), new AgUiEvent.TextMessageStart("m", "assistant", 1, Map.of()),
                new EventStreamLog.OpenSpansSnapshot("m", null, List.of(), null));
        boolean failed = status == TurnStatus.FAILED;
        store.markTerminal("t", claim.ownership(), status, claim.turn().checkpoint(),
                failed ? RunTerminationReason.ERROR : status == TurnStatus.CANCELLED
                        ? RunTerminationReason.ABORTED : RunTerminationReason.COMPLETED,
                null, failed ? "PROVIDER" : null, failed ? ERROR : null, null);
        List<AgUiEvent> events = new ArrayList<>();
        new AgUiRunStreamTailer(runner, 8, Duration.ofMillis(10))
                .streamRun("t", null, ALICE, 1, AbortSignal.none(), e -> events.add(e.event()));
        assertTrue(log.isTerminal("t"));
        assertFalse(log.loadOpenSpans("t").hasOpenSpans());
        assertInstanceOf(AgUiEvent.TextMessageEnd.class, events.get(0));
        assertInstanceOf(AgUiEvent.RunFinished.class, events.get(events.size() - 1));
        assertEquals(failed ? 3 : 2, events.size());
        if (failed) {
            assertInstanceOf(AgUiEvent.RunError.class, events.get(1));
            assertSanitized(AgUiSseCodec.encodeJson(events.get(1)));
            assertSanitized(runner.getTurn(ALICE, "t").orElseThrow().errorMessage());
        }
        new AgUiRunStreamTailer(runner, 8, Duration.ofMillis(10))
                .streamRun("t", null, ALICE, 0, AbortSignal.none(), e -> {});
        assertEquals(events.size() + 1, log.readAfter("t", 0, 20).size());
        assertThrows(StaleStreamWriteException.class, () -> log.appendFenced("t", 1, events.get(0)));
    }

    @Test
    void tailerRepairsACommitDuringReplayAndDoesNotRepeatAnUnmarkedFinish() {
        durable.submit(ALICE, TurnSubmission.builder("a", "hi").turnId("t").build());
        var claim = store.claimNextRunnable("worker", Duration.ofMinutes(1), null).orElseThrow();
        log.claimWriterGeneration("t", "a", 1, claim.turn().executionIncarnation());
        log.appendFenced("t", 1, claim.turn().executionIncarnation(), new AgUiEvent.RunStarted("a", "t", 1, Map.of()), null);
        List<AgUiEventType> types = new ArrayList<>();
        new AgUiRunStreamTailer(runner, 8, Duration.ofMillis(10))
                .streamRun("t", null, ALICE, 0, AbortSignal.none(), e -> {
                    types.add(e.event().type());
                    if (e.event() instanceof AgUiEvent.RunStarted) {
                        store.markTerminal("t", claim.ownership(), TurnStatus.COMPLETED, claim.turn().checkpoint(),
                                RunTerminationReason.COMPLETED, "done", null, null, null);
                    }
                });
        assertEquals(List.of(AgUiEventType.RUN_STARTED, AgUiEventType.RUN_FINISHED), types);
        assertTrue(log.isTerminal("t"));

        var other = new InMemoryEventStreamLog();
        other.claimWriterGeneration("t", "a", 1);
        other.appendFenced("t", 1, log.readAfter("t", 1, 1).get(0).event());
        try (var second = AgUiRunner.builder(runtime).eventStreamLog(other).durableTurnRuntime(durable).build()) {
            second.streamTurn("t", ALICE, 1, AbortSignal.none(), e -> fail("duplicate finish"));
            assertTrue(other.isTerminal("t"));
            assertEquals(1, other.streamMetadata("t").orElseThrow().lastSequenceId());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"close", "releaseAll", "reclaim"})
    void forcedLeaseReleaseRevokesTheInMemoryWriter(String operation) {
        durable.submit(ALICE, TurnSubmission.builder("a", "hi").turnId("t").build());
        var claim = store.claimNextRunnable("pod", Duration.ofSeconds(5), null).orElseThrow();
        runner.durableStreamBridge().onTurnAttemptStarted(claim.turn(), claim.ownership());
        switch (operation) {
            case "close" -> claim.close();
            case "releaseAll" -> leases.releaseAllForOwner("pod");
            default -> assertEquals(1, store.reclaimStaleRunning(1, Duration.ZERO, Instant.now().plusSeconds(10)).size());
        }
        var frame = new AgUiEvent.RunStarted("a", "t", 1, Map.of());
        assertThrows(StaleStreamWriteException.class, () -> log.appendFenced("t", 1, frame));
        assertEquals(2, log.writerGeneration("t"));
    }

    @Test
    void abortOfRunningDurableStreamDoesNotPublishSessionWideAbort() {
        var turn = durable.submit(ALICE, TurnSubmission.builder("a", "hello").turnId("t").build());
        var claim = store.claimNextRunnable("pod", Duration.ofSeconds(30), null).orElseThrow();
        assertTrue(runner.steer("a", ALICE, "steer"));
        assertTrue(runtime.controlPlane().claimSteerInFlight("a", "other", "another", 1).isEmpty());
        assertEquals(1, runtime.controlPlane().claimSteerInFlight("a", "t", turn.executionIncarnation(), 1).size());
        assertTrue(runner.abort("a", "t", ALICE, "cancel"));
        assertTrue(runtime.controlPlane().pollAbort("a", "other").isEmpty());
        assertTrue(runtime.controlPlane().pollAbort("a", "t", turn.executionIncarnation()).isPresent());
        claim.close();
    }

    @Test
    void oldAttemptExitCannotRevokeSameGenerationOfReplacement() {
        var first = durable.submit(ALICE, TurnSubmission.builder("a", "first").turnId("t").build());
        var bridge = runner.durableStreamBridge();
        var old = new DurableOwnership("pod", 1, 1, first.executionIncarnation());
        bridge.onTurnAttemptStarted(first, old);
        durable.cancelTurn(ALICE, "t", "cancel");
        assertEquals(1, store.purgeTerminalBefore(Instant.now().plusSeconds(1), 1));
        var second = durable.submit(ALICE, TurnSubmission.builder("a", "second").turnId("t").build());
        var next = new DurableOwnership("pod", 1, 2, second.executionIncarnation());
        bridge.onTurnAttemptStarted(second, next);
        bridge.onTurnAttemptEnded("t", old);
        bridge.onTurnEvent(second, next, new AgentEvent.StepStarted("a", "t", 1, Instant.now()));
        assertEquals(1, log.writerGeneration("t"));
        assertEquals(1, log.readAfter("t", 0, 10).size());
    }

    @Test
    void attemptExitFencesMatchingGenerationOnly() {
        var turn = durable.submit(ALICE, TurnSubmission.builder("a", "hi").turnId("t").build());
        var first = new DurableOwnership("first", 1, 1, turn.executionIncarnation());
        var bridge = runner.durableStreamBridge();
        bridge.onTurnAttemptStarted(turn, first);
        bridge.onTurnAttemptEnded("t", first);
        var frame = new AgUiEvent.RunStarted("a", "t", 1, Map.of());
        assertThrows(StaleStreamWriteException.class, () -> log.appendFenced("t", 1, frame));
        bridge.onTurnAttemptStarted(turn, new DurableOwnership("next", 2, 2, turn.executionIncarnation()));
        bridge.onTurnAttemptEnded("t", first);
        assertEquals(1, log.appendFenced("t", 2, turn.executionIncarnation(), frame, null));
    }

    @Test
    void resolverAndProviderFailuresStayRedactedOnHttpAndSse() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/agui", AgUiJdkHttpHandler.builder(runner).principalResolver(exchange -> ALICE).build());
        server.start();
        HttpClient client = HttpClient.newHttpClient();
        try {
            for (String session : List.of("resolver", "provider")) {
                var submitted = runner.submitTurn(ALICE, TurnSubmission.builder(session, "hello").build());
                assertTrue(durable.processNextTurnOnce());
                String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/agui/turns/" + submitted.turnId();
                for (String suffix : List.of("", "/events", "/stream")) {
                    var response = client.send(HttpRequest.newBuilder(URI.create(url + suffix)).build(),
                            HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, response.statusCode());
                    assertTrue(response.body().contains(suffix.isEmpty() ? "FAILED" : "RUN_ERROR"));
                    assertSanitized(response.body());
                }
            }
        } finally {
            server.stop(0);
        }
        var mapper = new AgUiEventMapper("s", "r");
        var failure = new AgentEvent.RunError("s", "r", ERROR, new IllegalStateException(ERROR), Instant.now());
        assertSanitized(AgUiSseCodec.encodeJson(mapper.map(failure).get(0)));
    }

    @Test
    void publicIngressAllowsExternalMetadataButRejectsInternalSourcesAndConflictingSessionIds() {
        for (String source : List.of("USER_PROMPT", "EXTERNAL", "FOLLOW_UP", "AG_UI")) {
            var request = AgUiHttpProtocol.parseSubmitTurnRequest(AgUiHttpProtocol.parseJsonObject("""
                    {"sessionId":"s","prompt":"hi","source":"%s","metadata":{"customer.ticket":"id"}}
                    """.formatted(source)));
            assertEquals(source, request.submission().source());
            assertEquals("id", request.submission().metadata().get("customer.ticket"));
        }
        for (String field : List.of("\"source\":\" inject \"", "\"source\":\"CONTEXT_INJECT\"",
                "\"source\":42", "\"threadId\":\"other\"", "\"metadata\":{\"OpenHusky.schedule.id\":1}",
                "\"metadata\":{\"openhusky.durable.turnId\":\"x\"}")) {
            var node = AgUiHttpProtocol.parseJsonObject("{\"sessionId\":\"s\",\"prompt\":\"hi\"," + field + "}");
            assertThrows(IllegalArgumentException.class, () -> AgUiHttpProtocol.parseSubmitTurnRequest(node));
        }
    }

    @Test
    void normalCompletionRetainsMapperUsageMetadata() {
        var turn = durable.submit(ALICE, TurnSubmission.builder("a", "hi").turnId("t").build());
        var claim = store.claimNextRunnable("worker", Duration.ofMinutes(1), null).orElseThrow();
        var bridge = runner.durableStreamBridge();
        bridge.onTurnAttemptStarted(turn, claim.ownership());
        bridge.onTurnEvent(turn, claim.ownership(), new AgentEvent.StepStarted("a", "t", 1, Instant.now()));
        bridge.onTurnEvent(turn, claim.ownership(), new AgentEvent.StepFinished("a", "t", 1,
                new TokenUsage(3, 4, 0, 0), 0, 0, 0, Instant.now()));
        var done = store.markTerminal("t", claim.ownership(), TurnStatus.COMPLETED, claim.turn().checkpoint(),
                RunTerminationReason.COMPLETED, "done", null, null, null);
        bridge.onTurnCompleted(done, claim.ownership());
        var events = log.readAfter("t", 0, 10);
        assertEquals(7, events.get(1).event().metadata().get("contextTokens"));
        assertEquals(7, events.get(2).event().metadata().get("contextTokens"));
    }

    @Test
    void jdkRoutesRejectSpoofedOwnershipInternalIngressAndMapQuotas() throws Exception {
        runner.submitTurn(ALICE, TurnSubmission.builder("a", "hello").turnId("t").build());
        runner.submitTurn(BOB, TurnSubmission.builder("b", "hello").build());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/agui", AgUiJdkHttpHandler.builder(runner).principalResolver(exchange ->
                "alice".equals(exchange.getRequestHeaders().getFirst("X-User")) ? ALICE : BOB).build());
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/agui";
        HttpClient client = HttpClient.newHttpClient();
        try {
            assertTrue(sessions.getHeader("a").isEmpty());
            for (String route : List.of("/steer", "/follow-up", "/abort")) {
                var response = client.send(HttpRequest.newBuilder(URI.create(base + route))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"threadId\":\"a\",\"message\":\"stop\"}")).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(403, response.statusCode(), route);
            }
            for (String path : List.of("/threads/a/status", "/turns/t", "/turns/t/events", "/turns/t/stream",
                    "/runs/t/stream", "/runs/t/stream?threadId=b")) {
                var response = client.send(HttpRequest.newBuilder(URI.create(base + path)).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(403, response.statusCode(), path);
            }
            for (String path : List.of("/turns/t/events", "/turns/t/stream", "/runs/t/stream")) {
                var response = client.send(HttpRequest.newBuilder(URI.create(base + path + "?threadId=b"))
                        .header("X-User", "alice").build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(403, response.statusCode(), path);
            }
            for (String field : List.of("\"source\":\"SUBAGENT\"", "\"source\":\"SCHEDULE\"",
                    "\"metadata\":{\"openhusky.subagent.taskId\":\"x\"}")) {
                assertEquals(400, post(client, base, "{\"sessionId\":\"b\",\"prompt\":\"hi\"," + field + "}").statusCode());
            }
            var infra = post(client, base, "{\"sessionId\":\"infrastructure\",\"prompt\":\"hi\"}");
            assertEquals(503, infra.statusCode());
            assertTrue(infra.body().contains("Durable persistence infrastructure error"));
            assertFalse(infra.body().contains("internal driver"));
            assertSanitized(infra.body());
            for (String code : List.of("SESSION_QUEUE_QUOTA_EXCEEDED", "TENANT_QUEUE_QUOTA_EXCEEDED", "TURN_QUOTA_EXCEEDED")) {
                var response = post(client, base, "{\"sessionId\":\"" + code + "\",\"prompt\":\"hi\"}");
                assertEquals(429, response.statusCode(), code);
                assertSanitized(response.body());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void inMemoryClosingStaleSubscriptionHandleTwiceDoesNotRemoveReusedListener() throws Exception {
        var log = new InMemoryEventStreamLog();
        var received = new java.util.ArrayList<Long>();
        java.util.function.Consumer<EventStreamLog.SequencedEvent> listener = se -> received.add(se.sequenceId());
        var terminalCalls = new java.util.concurrent.atomic.AtomicInteger();
        Runnable terminalListener = terminalCalls::incrementAndGet;

        var firstHandle = log.subscribe("run-reuse", listener);
        firstHandle.close();
        var firstTermHandle = log.onTerminal("run-reuse", terminalListener);
        firstTermHandle.close();

        var secondHandle = log.subscribe("run-reuse", listener);
        var secondTermHandle = log.onTerminal("run-reuse", terminalListener);
        try {
            log.append("run-reuse", new AgUiEvent.RunStarted("s", "run-reuse", 1, Map.of()));
            firstHandle.close();
            firstTermHandle.close();
            log.append("run-reuse", new AgUiEvent.TextMessageContent("m", "hello", 2, Map.of()));
            log.markTerminal("run-reuse");

            assertEquals(List.of(1L, 2L), received);
            assertEquals(1, terminalCalls.get());
        } finally {
            secondHandle.close();
            secondTermHandle.close();
        }
    }

    private static HttpResponse<String> post(HttpClient client, String base, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + "/turns"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void assertSanitized(String message) {
        assertFalse(message.contains("exampleSecret"));
        assertFalse(message.contains("privateDb"));
    }
}
