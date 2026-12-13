package dev.openhusky.cluster.jdbc;

import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiRunInput;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.DurableAgUiStreamBridge;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.InMemoryEventStreamLog;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.durable.ContinuationPhase;
import dev.openhusky.core.durable.DurableException;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.ReconciliationResolution;
import dev.openhusky.core.durable.StaleTurnOwnershipException;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.durable.TurnReconciliationPolicy;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.h2.api.Trigger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DurableIncarnationIsolationTest {
    private static final Principal ALICE = Principal.of("alice", "tenant");
    private static final Principal BOB = Principal.of("bob", "tenant");
    private static final TurnSubmission FIRST = TurnSubmission.builder("s", "original").turnId("t").build();
    private static final TurnSubmission REPLACEMENT = TurnSubmission.builder("bob-session", "private").turnId("t").build();
    private static final Duration TTL = Duration.ofMinutes(1);

    private final JdbcCluster cluster = JdbcCluster.builder(
            JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "isolation")).schemaAutoInit(true).build();
    private final JdbcEventStreamLog jdbcLog = JdbcEventStreamLog.builder(cluster.dataSource()).schemaAutoInit(true).build();
    private final AtomicInteger calls = new AtomicInteger();

    @AfterEach
    void close() {
        jdbcLog.close();
        cluster.close();
    }

    private AgentRuntime.Builder builder() {
        return AgentRuntime.builder().model(ModelSpec.custom("test", 4096, 512))
                .sessionAccessPolicy(SessionAccessPolicy.PRINCIPAL_ISOLATED)
                .provider((req, signal, sink) -> {
                    String text = "response-" + calls.incrementAndGet();
                    sink.accept(new StreamEvent.TextDelta(text));
                    return new ChatResponse(Message.AssistantMessage.text(text), StopReason.END_TURN, TokenUsage.ZERO, "test");
                });
    }

    private AgentRuntime runtime(boolean jdbc) {
        if (jdbc) {
            return builder().sessionStore(cluster.sessionStore()).leaseManager(cluster.leaseManager())
                    .turnStore(cluster.turnStore()).toolExecutionJournal(cluster.toolExecutionJournal())
                    .approvalStore(cluster.approvalStore()).controlPlane(cluster.controlPlane()).build();
        }
        var sessions = new InMemorySessionStore();
        var leases = new InMemorySessionLeaseManager();
        var approvals = new InMemoryApprovalStore();
        var store = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        return builder().sessionStore(sessions).leaseManager(leases).approvalStore(approvals)
                .turnStore(store).toolExecutionJournal(new InMemoryToolExecutionJournal(store, sessions)).build();
    }

    private static <T> T intercept(Class<T> type, T delegate, String name, int occurrence, Runnable before) {
        var count = new AtomicInteger();
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getName().equals(name) && count.incrementAndGet() == occurrence) before.run();
            try {
                return method.invoke(delegate, args);
            } catch (InvocationTargetException ex) {
                throw ex.getCause();
            }
        }));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void approvalCannotResumeReplacementWithSameApprovalId(boolean jdbc) {
        try (var rt = runtime(jdbc)) {
            var store = rt.turnStore();
            store.submit(ALICE, FIRST, null, null);
            var intercepted = intercept(TurnStore.class, store, "recordApprovalAndResume", 1, () -> {
                store.requestCancel("t", "alice", "done", null);
                assertEquals(1, store.purgeTerminalBefore(Instant.now().plusSeconds(60), 1));
                store.submit(BOB, REPLACEMENT, null, null);
                var bob = store.claimNextRunnable("worker", TTL, null).orElseThrow();
                store.suspend("t", bob.ownership(), TurnStatus.SUSPENDED_WAITING_APPROVAL,
                        bob.turn().checkpoint().toBuilder().phase(ContinuationPhase.APPROVAL_PENDING)
                                .activeApprovalId("approval").build(), null);
            });
            try (var interceptedRuntime = rt.toBuilder().turnStore(intercepted).build();
                 var worker = DurableTurnRuntime.builder(interceptedRuntime).autoStart(false).build()) {
                var error = assertThrows(DurableException.class,
                        () -> worker.resumeApproval(ALICE, "t", "approval", ApprovalDecision.approveOnce()));
                assertEquals("TURN_NOT_FOUND", error.errorCode());
                assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, store.getTurn("t").orElseThrow().status());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,listByTurn", "true,listByTurn", "false,get", "true,get", "false,reconcile", "true,reconcile"})
    void journalReadAndOperatorDecisionCannotFollowReusedInvocation(boolean jdbc, String operation) {
        try (var rt = runtime(jdbc)) {
            var store = rt.turnStore();
            var journal = rt.toolExecutionJournal();
            var id = new ToolInvocationId("t", "a", "call");
            store.submit(ALICE, FIRST, null, null);
            var alice = store.claimNextRunnable("worker", TTL, null).orElseThrow();
            journal.recordDispatched("s", alice.ownership(), id, 1, "tool", null, "{}", "digest",
                    ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, null);
            Runnable replace = () -> {
                store.markTerminal("t", alice.ownership(), TurnStatus.COMPLETED, alice.turn().checkpoint(),
                        RunTerminationReason.COMPLETED, "done", null, null, null);
                assertEquals(1, store.purgeTerminalBefore(Instant.now().plusSeconds(60), 1));
                store.submit(BOB, REPLACEMENT, null, null);
                var bob = store.claimNextRunnable("worker", TTL, null).orElseThrow();
                journal.recordDispatched("bob-session", bob.ownership(), id, 1, "private", null, "{}", "digest",
                        ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, null);
                store.suspend("t", bob.ownership(), TurnStatus.SUSPENDED_UNKNOWN_EFFECT,
                        bob.turn().checkpoint().toBuilder().phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                                .activeAssistantEntryId("a").unknownToolCallId("call").build(), null);
            };
            var intercepted = intercept(ToolExecutionJournal.class, journal, operation, 1, replace);
            try (var interceptedRuntime = rt.toBuilder().toolExecutionJournal(intercepted).build();
                 var worker = DurableTurnRuntime.builder(interceptedRuntime).autoStart(false)
                         .reconciliationPolicy(TurnReconciliationPolicy.allowAll()).build()) {
                var error = assertThrows(DurableException.class, () -> {
                    if (operation.equals("listByTurn")) {
                        worker.listUnknownEffects(ALICE, "t");
                    } else {
                        worker.reconcileUnknownEffect(ALICE, "t", id, ReconciliationResolution.allowRetry("retry"));
                    }
                });
                assertEquals("TURN_NOT_FOUND", error.errorCode());
                assertEquals(TurnStatus.SUSPENDED_UNKNOWN_EFFECT, store.getTurn("t").orElseThrow().status());
                assertTrue(journal.listAuditByTurn("t").isEmpty());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void staleClaimCannotWriteOrEndSameGenerationInAnotherSession(boolean jdbc) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).turnRetention(Duration.ZERO).build();
             var bridge = DurableAgUiStreamBridge.attach(worker, log)) {
            var store = rt.turnStore();
            worker.submit(ALICE, FIRST);
            var alice = store.claimNextRunnable("worker", TTL, null).orElseThrow();
            var stale = alice.ownership();
            var cp = alice.turn().checkpoint();
            store.markTerminal("t", stale, TurnStatus.COMPLETED, cp, RunTerminationReason.COMPLETED,
                    "alice", null, null, Instant.now().minusSeconds(5));
            assertEquals(1, worker.purgeExpiredOnce());
            worker.submit(BOB, REPLACEMENT);
            var bob = store.claimNextRunnable("worker", TTL, null).orElseThrow();
            var live = bob.ownership();
            assertEquals(stale.ownerInstanceId(), live.ownerInstanceId());
            assertEquals(1, stale.executionGeneration());
            assertEquals(stale.executionGeneration(), live.executionGeneration());
            assertEquals(stale.leaseFencingToken(), live.leaseFencingToken());
            assertNotEquals(alice.turn().executionIncarnation(), bob.turn().executionIncarnation());
            assertEquals(live, bob.turn().ownership().orElseThrow());
            assertEquals(bob.turn().executionIncarnation(), live.executionIncarnation());
            var unbound = new DurableOwnership(live.ownerInstanceId(), live.executionGeneration(), live.leaseFencingToken());
            assertThrows(StaleTurnOwnershipException.class, () -> store.updateCheckpoint("t", unbound, cp, null));
            bridge.onTurnAttemptStarted(bob.turn(), live);
            bridge.onTurnAttemptEnded("t", stale);
            bridge.onTurnAttemptEnded("t", unbound);
            bridge.onTurnAttemptEnded("t", null);
            bridge.onTurnEvent(bob.turn(), live, new AgentEvent.StepStarted("bob-session", "t", 1, Instant.now()));
            assertAll(
                    () -> assertEquals(1, log.writerGeneration("t")),
                    () -> assertEquals(1, log.readAfter("t", 0, 10).size()),
                    () -> assertThrows(StaleTurnOwnershipException.class, () -> store.renewHeartbeat("t", stale, TTL, null)),
                    () -> assertThrows(StaleTurnOwnershipException.class, () -> store.updateCheckpoint("t", stale, cp, null)),
                    () -> assertThrows(StaleTurnOwnershipException.class, () -> rt.toolExecutionJournal().recordDispatched(
                            "bob-session", stale, new ToolInvocationId("t", "a", "call"), 1, "tool", null,
                            "{}", "digest", ToolRecoveryPolicy.AUTO_RETRY, null)),
                    () -> assertThrows(StaleTurnOwnershipException.class, () -> store.markTerminal("t", stale,
                            TurnStatus.COMPLETED, cp, RunTerminationReason.COMPLETED, "alice", null, null, null)));
            assertThrows(StaleTurnOwnershipException.class, () -> store.suspend("t", stale,
                    TurnStatus.SUSPENDED_WAITING_APPROVAL, cp, null));
            assertThrows(StaleTurnOwnershipException.class, () -> store.requeueForRetry("t", stale, cp,
                    Duration.ZERO, null, null, null));
            assertThrows(StaleTurnOwnershipException.class, () -> store.yieldForShutdown("t", stale, cp, Duration.ZERO, null));
            assertThrows(StaleTurnOwnershipException.class, () -> store.quarantineSessionAndFailTurn(
                    "t", stale, "stale", "error", "stale", null));
            assertTrue(rt.toolExecutionJournal().listByTurn("t").isEmpty());
            assertTrue(store.renewHeartbeat("t", live, TTL, null));
            var done = store.markTerminal("t", live, TurnStatus.COMPLETED, bob.turn().checkpoint(),
                    RunTerminationReason.COMPLETED, "bob", null, null, null);
            bridge.onTurnCompleted(done, live);
            assertEquals("bob", done.finalOutputText());
            assertTrue(log.isTerminal("t"));
        }
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false", "true,false"})
    void awaitingAuthorizedTurnCannotReturnReplacementOutput(boolean jdbc, boolean crossSession) {
        try (var rt = runtime(jdbc);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build()) {
            worker.submit(ALICE, FIRST);
            var store = intercept(TurnStore.class, rt.turnStore(), "getTurn", 2, () -> {
                assertTrue(worker.processNextTurnOnce());
                assertEquals(1, rt.turnStore().purgeTerminalBefore(Instant.now().plusSeconds(60), 1));
                worker.submit(crossSession ? BOB : ALICE, crossSession ? REPLACEMENT : FIRST);
                assertTrue(worker.processNextTurnOnce());
            });
            try (var waitingRuntime = rt.toBuilder().turnStore(store).build();
                 var waiter = DurableTurnRuntime.builder(waitingRuntime).autoStart(false).build()) {
                var error = assertThrows(DurableException.class, () -> waiter.awaitCompletion(ALICE, "t", TTL));
                assertEquals("TURN_NOT_FOUND", error.errorCode());
                assertEquals("response-2", worker.getTurn(crossSession ? BOB : ALICE, "t").orElseThrow().finalOutputText());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMissedPurgeOnAnotherBridgeCannotBlockTerminalRepair(boolean jdbc) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build();
             var bridge = DurableAgUiStreamBridge.create(log, rt.turnStore(), false)) {
            var store = rt.turnStore();
            var old = worker.submit(ALICE, FIRST);
            var alice = store.claimNextRunnable("worker", TTL, null).orElseThrow();
            bridge.onTurnAttemptStarted(alice.turn(), alice.ownership());
            store.markTerminal("t", alice.ownership(), TurnStatus.COMPLETED, alice.turn().checkpoint(),
                    RunTerminationReason.COMPLETED, "done", null, null, null);
            assertEquals(1, store.purgeTerminalBefore(Instant.now().plusSeconds(60), 1));
            log.purgeIncarnation("t", old.executionIncarnation());
            var bob = worker.submit(BOB, REPLACEMENT);
            assertTrue(worker.processNextTurnOnce());
            bridge.onTurnCompleted(worker.getTurn(BOB, "t").orElseThrow(), null);
            assertTrue(log.isTerminal("t"));
            assertEquals(bob.executionIncarnation(), log.streamMetadata("t").orElseThrow().incarnation());
            assertInstanceOf(AgUiEvent.RunFinished.class, log.readAfter("t", 0, 1).get(0).event());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacementFinishesBeforeOldRegistrationReturns(boolean jdbc) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build()) {
            worker.submit(ALICE, FIRST);
            assertTrue(worker.processNextTurnOnce());
            var old = worker.getTurn(ALICE, "t").orElseThrow();
            var intercepted = intercept(EventStreamLog.class, log, "registerRunThread", 1, () -> {
                assertEquals(1, rt.turnStore().purgeTerminalBefore(Instant.now().plusSeconds(60), 1));
                worker.submit(BOB, REPLACEMENT);
                assertTrue(worker.processNextTurnOnce());
            });
            try (var bridge = DurableAgUiStreamBridge.attach(worker, intercepted)) {
                bridge.onTurnCompleted(old, null);
                var bob = worker.getTurn(BOB, "t").orElseThrow();
                assertTrue(log.isTerminal("t"));
                assertEquals(bob.executionIncarnation(), log.streamMetadata("t").orElseThrow().incarnation());
                assertTrue(log.readAfter("t", 0, 100).stream().anyMatch(frame ->
                        frame.event() instanceof AgUiEvent.TextMessageContent text && text.delta().equals("response-2")));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,registerRunThread", "true,registerRunThread", "false,claimWriterGeneration",
            "true,claimWriterGeneration", "false,appendFenced", "true,appendFenced",
            "false,markTerminalFenced", "true,markTerminalFenced"})
    void purgeDuringTerminalRepairDoesNotResurrectStream(boolean jdbc, String operation) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build()) {
            worker.submit(ALICE, FIRST);
            assertTrue(worker.processNextTurnOnce());
            var old = worker.getTurn(ALICE, "t").orElseThrow();
            var intercepted = intercept(EventStreamLog.class, log, operation, 1, () -> {
                assertEquals(1, rt.turnStore().purgeTerminalBefore(Instant.now().plusSeconds(60), 1));
                log.purgeIncarnation("t", old.executionIncarnation());
            });
            try (var bridge = DurableAgUiStreamBridge.attach(worker, intercepted)) {
                bridge.onTurnCompleted(old, null);
                assertTrue(rt.turnStore().getTurn("t").isEmpty());
                assertTrue(log.streamMetadata("t").isEmpty());
                assertTrue(log.readAfter("t", 0, 100).isEmpty());
                var bob = worker.submit(BOB, REPLACEMENT);
                assertTrue(worker.processNextTurnOnce());
                assertEquals(bob.executionIncarnation(), log.streamMetadata("t").orElseThrow().incarnation());
                assertTrue(log.isTerminal("t"));
                var frames = log.readAfter("t", 0, 100);
                assertEquals(1, frames.get(0).sequenceId());
                assertInstanceOf(AgUiEvent.RunStarted.class, frames.get(0).event());
                assertInstanceOf(AgUiEvent.RunFinished.class, frames.get(frames.size() - 1).event());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false", "true,false"})
    void cleanupBetweenConflictAndMetadataReadPreservesLiveFrames(boolean jdbc, boolean submit) throws Exception {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        log.registerRunThread("t", "s", "alice");
        var intercepted = intercept(EventStreamLog.class, log, "streamMetadata", 1,
                () -> log.purgeIfIncarnationMatches("t", "alice"));
        try (var rt = runtime(jdbc);
             var bridge = DurableAgUiStreamBridge.create(intercepted, rt.turnStore(), false)) {
            var store = rt.turnStore();
            var bob = store.submit(BOB, REPLACEMENT, null, null);
            if (submit) {
                bridge.onTurnSubmitted(bob);
                assertEquals(bob.executionIncarnation(), log.streamMetadata("t").orElseThrow().incarnation());
            }
            var claim = store.claimNextRunnable("worker", TTL, null).orElseThrow();
            var turn = claim.turn();
            var owner = claim.ownership();
            bridge.onTurnAttemptStarted(turn, owner);
            var live = new CopyOnWriteArrayList<EventStreamLog.SequencedEvent>();
            try (var subscription = log.subscribe("t", live::add)) {
                bridge.onTurnEvent(turn, owner, new AgentEvent.RunStarted("bob-session", "t", Instant.now(), Map.of()));
                bridge.onTurnEvent(turn, owner, new AgentEvent.TextDelta("bob-session", "t", "bob", Instant.now()));
                var done = store.markTerminal("t", owner, TurnStatus.COMPLETED, turn.checkpoint(),
                        RunTerminationReason.COMPLETED, "bob", null, null, null);
                bridge.onTurnCompleted(done, owner);
                assertEquals(List.of("RUN_STARTED", "TEXT_MESSAGE_START", "TEXT_MESSAGE_CONTENT",
                                "TEXT_MESSAGE_END", "RUN_FINISHED"),
                        live.stream().map(frame -> frame.event().type().name()).toList());
                assertTrue(live.stream().allMatch(frame -> turn.executionIncarnation().equals(frame.identity().incarnation())));
                assertEquals("bob", assertInstanceOf(AgUiEvent.TextMessageContent.class, live.get(2).event()).delta());
                assertEquals(List.of(1L, 2L, 3L, 4L, 5L), live.stream().map(EventStreamLog.SequencedEvent::sequenceId).toList());
                assertEquals(live.stream().map(frame -> frame.event().type()).toList(),
                        log.readAfter("t", 0, 10).stream().map(frame -> frame.event().type()).toList());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false", "true,false"})
    void concurrentRegistrationOfCurrentIncarnationBetweenConflictAndMetadataReadPreservesLiveFrames(
            boolean jdbc, boolean submit) throws Exception {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        log.registerRunThread("t", "s", "alice");
        try (var rt = runtime(jdbc)) {
            var store = rt.turnStore();
            var bob = store.submit(BOB, REPLACEMENT, null, null);
            var intercepted = intercept(EventStreamLog.class, log, "streamMetadata", 1, () -> {
                log.purgeIfIncarnationMatches("t", "alice");
                log.registerRunThread("t", "bob-session", bob.executionIncarnation());
            });
            try (var bridge = DurableAgUiStreamBridge.create(intercepted, store, false)) {
                if (submit) {
                    bridge.onTurnSubmitted(bob);
                    assertEquals(bob.executionIncarnation(), log.streamMetadata("t").orElseThrow().incarnation());
                }
                var claim = store.claimNextRunnable("worker", TTL, null).orElseThrow();
                var turn = claim.turn();
                var owner = claim.ownership();
                bridge.onTurnAttemptStarted(turn, owner);
                var live = new CopyOnWriteArrayList<EventStreamLog.SequencedEvent>();
                try (var subscription = log.subscribe("t", live::add)) {
                    bridge.onTurnEvent(turn, owner, new AgentEvent.RunStarted("bob-session", "t", Instant.now(), Map.of()));
                    bridge.onTurnEvent(turn, owner, new AgentEvent.TextDelta("bob-session", "t", "bob", Instant.now()));
                    var done = store.markTerminal("t", owner, TurnStatus.COMPLETED, turn.checkpoint(),
                            RunTerminationReason.COMPLETED, "bob", null, null, null);
                    bridge.onTurnCompleted(done, owner);
                    assertEquals(List.of("RUN_STARTED", "TEXT_MESSAGE_START", "TEXT_MESSAGE_CONTENT",
                                    "TEXT_MESSAGE_END", "RUN_FINISHED"),
                            live.stream().map(frame -> frame.event().type().name()).toList());
                    assertTrue(live.stream().allMatch(frame -> turn.executionIncarnation().equals(frame.identity().incarnation())));
                    assertEquals("bob", assertInstanceOf(AgUiEvent.TextMessageContent.class, live.get(2).event()).delta());
                    assertEquals(live.stream().map(frame -> frame.event().type()).toList(),
                            log.readAfter("t", 0, 10).stream().map(frame -> frame.event().type()).toList());
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void delayedPurgeCallbackNeverDeletesNewerInlineStream(boolean jdbc) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc);
             var bridge = DurableAgUiStreamBridge.create(log, rt.turnStore(), false)) {
            var store = rt.turnStore();
            var alice = store.submit(ALICE, FIRST, null, null);
            var claim = store.claimNextRunnable("worker", TTL, null).orElseThrow();
            bridge.onTurnAttemptStarted(claim.turn(), claim.ownership());
            var done = store.markTerminal("t", claim.ownership(), TurnStatus.COMPLETED, claim.turn().checkpoint(),
                    RunTerminationReason.COMPLETED, "alice", null, null, null);
            bridge.onTurnCompleted(done, claim.ownership());
            assertEquals(1, store.purgeTerminalTurns(done.completedAt().plusSeconds(1), 10).size());
            if (!jdbc) {
                log.purgeIncarnation("t", alice.executionIncarnation());
            }

            // Between retention commit and the delayed observer callback, a new inline run uses the same runId.
            log.registerRunThread("t", "inline-other-session");
            log.append("t", new AgUiEvent.RunStarted("inline-other-session", "t", 1, Map.of()));
            log.append("t", new AgUiEvent.TextMessageStart("m1", "assistant", 2, Map.of()));
            log.append("t", new AgUiEvent.TextMessageContent("m1", "inline-ok", 3, Map.of()));
            log.append("t", new AgUiEvent.TextMessageEnd("m1", 4, Map.of()));
            log.append("t", new AgUiEvent.RunFinished("inline-other-session", "t", "success", "inline-ok", Map.of(), 5, Map.of()));
            log.markTerminal("t");

            // Delayed bridge callback for Alice's purged incarnation must NOT delete the newer inline stream!
            bridge.onTurnPurged("t", alice.executionIncarnation());

            var meta = log.streamMetadata("t").orElseThrow();
            assertEquals("inline-other-session", meta.sessionId());
            assertNull(meta.incarnation());
            assertTrue(meta.isTerminal());
            assertEquals(5, log.readAfter("t", 0, 10).size());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void staleAttemptTakeoverCannotOverwriteNewerGenerationActiveStream(boolean jdbc) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc)) {
            var store = rt.turnStore();
            store.submit(ALICE, FIRST, null, null);
            var gen1Claim = store.claimNextRunnable("worker-1", TTL, null).orElseThrow();
            var gen1Turn = gen1Claim.turn();
            var gen1Owner = gen1Claim.ownership();
            assertEquals(1L, gen1Owner.executionGeneration());

            var bridgeHolder = new DurableAgUiStreamBridge[1];
            var gen2Ref = new dev.openhusky.core.durable.ClaimedTurn[1];
            // Intercept the 2nd getTurn() call inside gen1's onTurnAttemptStarted (retainIfCurrent after claimWriter).
            var interceptedStore = intercept(TurnStore.class, store, "getTurn", 2, () -> {
                Instant afterExpiry = Instant.now().plus(TTL).plusSeconds(5);
                assertEquals(1, store.reclaimStaleRunning(10, Duration.ZERO, afterExpiry).size());
                var gen2Claim = store.claimNextRunnable("worker-2", TTL, afterExpiry).orElseThrow();
                assertEquals(2L, gen2Claim.ownership().executionGeneration());
                gen2Ref[0] = gen2Claim;
                bridgeHolder[0].onTurnAttemptStarted(gen2Claim.turn(), gen2Claim.ownership());
                bridgeHolder[0].onTurnEvent(gen2Claim.turn(), gen2Claim.ownership(),
                        new AgentEvent.RunStarted("s", "t", Instant.now(), Map.of()));
            });
            try (var bridge = DurableAgUiStreamBridge.create(log, interceptedStore, false)) {
                bridgeHolder[0] = bridge;
                // Gen 1 runs onTurnAttemptStarted; midway through, gen 2 takes over and emits RUN_STARTED.
                bridge.onTurnAttemptStarted(gen1Turn, gen1Owner);
                bridge.onTurnAttemptEnded("t", gen1Owner);

                var gen2Claim = gen2Ref[0];
                assertNotNull(gen2Claim);
                bridge.onTurnEvent(gen2Claim.turn(), gen2Claim.ownership(),
                        new AgentEvent.TextDelta("s", "t", "from-gen-2", Instant.now()));
                assertEquals(2L, log.streamMetadata("t").orElseThrow().writerGeneration());
                var done = store.markTerminal("t", gen2Claim.ownership(), TurnStatus.COMPLETED,
                        gen2Claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "from-gen-2", null, null, null);
                bridge.onTurnCompleted(done, gen2Claim.ownership());

                var frames = log.readAfter("t", 0, 20);
                assertEquals(List.of("RUN_STARTED", "TEXT_MESSAGE_START", "TEXT_MESSAGE_CONTENT",
                                "TEXT_MESSAGE_END", "RUN_FINISHED"),
                        frames.stream().map(frame -> frame.event().type().name()).toList());
                assertEquals("from-gen-2",
                        assertInstanceOf(AgUiEvent.TextMessageContent.class, frames.get(2).event()).delta());
                assertTrue(log.streamMetadata("t").orElseThrow().isTerminal());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void delayedAttemptCannotEvictReplacementIncarnationActiveStream(boolean jdbc) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc)) {
            var store = rt.turnStore();
            var alice = store.submit(ALICE, FIRST, null, null);
            var aliceClaim = store.claimNextRunnable("worker-1", TTL, null).orElseThrow();
            var aliceTurn = aliceClaim.turn();
            var aliceOwner = aliceClaim.ownership();

            var bridgeHolder = new DurableAgUiStreamBridge[1];
            var bobRef = new dev.openhusky.core.durable.ClaimedTurn[1];
            // Intercept streamMetadata() called right after Alice's pre-check (isSupersededInStream before compute).
            var interceptedLog = intercept(EventStreamLog.class, log, "streamMetadata", 1, () -> {
                var aliceDone = store.markTerminal("t", aliceOwner, TurnStatus.COMPLETED,
                        aliceTurn.checkpoint(), RunTerminationReason.COMPLETED, "alice", null, null, null);
                bridgeHolder[0].onTurnCompleted(aliceDone, aliceOwner);
                assertEquals(1, store.purgeTerminalTurns(aliceDone.completedAt().plusSeconds(1), 10).size());
                bridgeHolder[0].onTurnPurged("t", alice.executionIncarnation());

                var bob = store.submit(BOB, REPLACEMENT, null, null);
                var bobClaim = store.claimNextRunnable("worker-2", TTL, null).orElseThrow();
                bobRef[0] = bobClaim;
                bridgeHolder[0].onTurnAttemptStarted(bobClaim.turn(), bobClaim.ownership());
                bridgeHolder[0].onTurnEvent(bobClaim.turn(), bobClaim.ownership(),
                        new AgentEvent.RunStarted("bob-session", "t", Instant.now(), Map.of()));
            });
            try (var bridge = DurableAgUiStreamBridge.create(interceptedLog, store, false)) {
                bridgeHolder[0] = bridge;
                // Alice runs onTurnAttemptStarted; right before activeStreams.compute, Alice completes+purges and Bob starts.
                bridge.onTurnAttemptStarted(aliceTurn, aliceOwner);
                bridge.onTurnAttemptEnded("t", aliceOwner);

                var bobClaim = bobRef[0];
                assertNotNull(bobClaim);
                bridge.onTurnEvent(bobClaim.turn(), bobClaim.ownership(),
                        new AgentEvent.TextDelta("bob-session", "t", "bob-live", Instant.now()));
                var bobDone = store.markTerminal("t", bobClaim.ownership(), TurnStatus.COMPLETED,
                        bobClaim.turn().checkpoint(), RunTerminationReason.COMPLETED, "bob-live", null, null, null);
                bridge.onTurnCompleted(bobDone, bobClaim.ownership());

                var frames = log.readAfter("t", 0, 20);
                assertEquals(List.of("RUN_STARTED", "TEXT_MESSAGE_START", "TEXT_MESSAGE_CONTENT",
                                "TEXT_MESSAGE_END", "RUN_FINISHED"),
                        frames.stream().map(frame -> frame.event().type().name()).toList());
                assertEquals("bob-live",
                        assertInstanceOf(AgUiEvent.TextMessageContent.class, frames.get(2).event()).delta());
                assertTrue(frames.stream().allMatch(
                        frame -> bobClaim.turn().executionIncarnation().equals(frame.identity().incarnation())));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(15)
    void delayedTerminalNotificationFromOldIncarnationCannotCloseReplacementSubscriber(boolean jdbc) throws Exception {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build();
             var bridge = DurableAgUiStreamBridge.create(log, rt.turnStore(), false)) {
            var store = rt.turnStore();
            var alice = worker.submit(ALICE, FIRST);
            var aliceClaim = store.claimNextRunnable("worker-1", TTL, null).orElseThrow();
            bridge.onTurnAttemptStarted(aliceClaim.turn(), aliceClaim.ownership());
            var aliceDone = store.markTerminal("t", aliceClaim.ownership(), TurnStatus.COMPLETED,
                    aliceClaim.turn().checkpoint(), RunTerminationReason.COMPLETED, "alice", null, null, null);
            bridge.onTurnCompleted(aliceDone, aliceClaim.ownership());
            assertEquals(1, store.purgeTerminalTurns(aliceDone.completedAt().plusSeconds(1), 10).size());
            bridge.onTurnPurged("t", alice.executionIncarnation());

            var bob = worker.submit(BOB, REPLACEMENT);
            var bobClaim = store.claimNextRunnable("worker-2", TTL, null).orElseThrow();
            bridge.onTurnAttemptStarted(bobClaim.turn(), bobClaim.ownership());
            bridge.onTurnEvent(bobClaim.turn(), bobClaim.ownership(),
                    new AgentEvent.RunStarted("bob-session", "t", Instant.now(), Map.of()));

            // Capture the tailer's onTerminal callback and also trigger a delayed stale notification while Bob is RUNNING.
            var capturedTerminal = new AtomicReference<Runnable>();
            var wrappedLog = (EventStreamLog) Proxy.newProxyInstance(
                    EventStreamLog.class.getClassLoader(),
                    new Class<?>[]{EventStreamLog.class},
                    (proxy, method, args) -> {
                        Object res = method.invoke(log, args);
                        if ("onTerminal".equals(method.getName())) {
                            capturedTerminal.set((Runnable) args[args.length - 1]);
                        }
                        return res;
                    });
            try (var runner = AgUiRunner.builder(rt)
                    .durableTurnRuntime(worker)
                    .eventStreamLog(wrappedLog)
                    .build()) {
                var received = new CopyOnWriteArrayList<AgUiEvent>();
                var sawFirst = new CountDownLatch(1);
                var tailFuture = new FutureTask<>(() -> {
                    runner.streamTurn("t", BOB, 0L, AbortSignal.none(), se -> {
                        AgUiEvent ev = se.event();
                        received.add(ev);
                        if (ev instanceof AgUiEvent.RunStarted) {
                            sawFirst.countDown();
                        }
                    });
                    return null;
                });
                HuskyExecutors.startThread("bob-tailer-r10", tailFuture);
                assertTrue(sawFirst.await(5, TimeUnit.SECONDS));

                // Simulate a delayed terminal notification from Alice arriving while Bob is RUNNING.
                Runnable cb = capturedTerminal.get();
                assertNotNull(cb);
                cb.run();

                // Now emit Bob's remaining frames and complete Bob; subscriber must still be alive and receive all of them!
                bridge.onTurnEvent(bobClaim.turn(), bobClaim.ownership(),
                        new AgentEvent.TextDelta("bob-session", "t", "bob-full", Instant.now()));
                var bobDone = store.markTerminal("t", bobClaim.ownership(), TurnStatus.COMPLETED,
                        bobClaim.turn().checkpoint(), RunTerminationReason.COMPLETED, "bob-full", null, null, null);
                bridge.onTurnCompleted(bobDone, bobClaim.ownership());

                tailFuture.get(5, TimeUnit.SECONDS);
                assertEquals(List.of("RUN_STARTED", "TEXT_MESSAGE_START", "TEXT_MESSAGE_CONTENT",
                                "TEXT_MESSAGE_END", "RUN_FINISHED"),
                        received.stream().map(ev -> ev.type().name()).toList());
                assertEquals("bob-full",
                        assertInstanceOf(AgUiEvent.TextMessageContent.class, received.get(2)).delta());
            }
        }
    }

    @Test
    @Timeout(15)
    void inMemoryClaimAndRegisterNeverMutateDetachedExpiredBuffer() throws Exception {
        var now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        var log = new InMemoryEventStreamLog(100, Duration.ofSeconds(10), mutableClock);
        for (int iter = 0; iter < 50; iter++) {
            String runId = "detached-" + iter;
            now.set(Instant.parse("2026-01-01T00:00:00Z"));
            log.claimWriterGeneration(runId, "alice", 1, "inc-a");
            log.appendFenced(runId, 1, "inc-a", new AgUiEvent.RunStarted("alice", runId, 1, Map.of()), null);
            log.markTerminalFenced(runId, 1, "inc-a");

            // Advance past TTL so streamMetadata removes the expired buffer while another thread claims it.
            now.set(Instant.parse("2026-01-01T00:01:00Z"));
            var gate = new CountDownLatch(1);
            var metaFuture = new FutureTask<>(() -> {
                gate.await();
                return log.streamMetadata(runId);
            });
            var claimFuture = new FutureTask<>(() -> {
                gate.await();
                log.claimWriterGeneration(runId, "bob", 1, "inc-b");
                log.appendFenced(runId, 1, "inc-b", new AgUiEvent.RunStarted("bob", runId, 2, Map.of()), null);
                return null;
            });
            HuskyExecutors.startThread("meta-" + iter, metaFuture);
            HuskyExecutors.startThread("claim-" + iter, claimFuture);
            gate.countDown();
            metaFuture.get(5, TimeUnit.SECONDS);
            claimFuture.get(5, TimeUnit.SECONDS);

            var meta = log.streamMetadata(runId).orElseThrow();
            assertEquals("bob", meta.sessionId());
            assertEquals("inc-b", meta.incarnation());
            assertEquals(1L, meta.writerGeneration());
            assertEquals(1, log.readAfter(runId, 0, 10).size());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void supersededOwnershipOnlyEntriesAreCleanedUpOnReplacement(boolean jdbc) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build();
             var bridge = DurableAgUiStreamBridge.create(log, rt.turnStore(), false)) {
            var store = rt.turnStore();
            var alice = worker.submit(ALICE, FIRST);
            // Bridge observes ONLY submission (ownership-only entry in ownedTurnIds, never activeStreams).
            bridge.onTurnSubmitted(alice);
            assertTrue(bridge.ownsRunId("t"));

            // Alice completes and is purged remotely (bridge misses both completion and purge).
            var aliceClaim = store.claimNextRunnable("worker-1", TTL, null).orElseThrow();
            var aliceDone = store.markTerminal("t", aliceClaim.ownership(), TurnStatus.COMPLETED,
                    aliceClaim.turn().checkpoint(), RunTerminationReason.COMPLETED, "alice", null, null, null);
            assertEquals(1, store.purgeTerminalTurns(aliceDone.completedAt().plusSeconds(1), 10).size());
            log.purgeIncarnation("t", alice.executionIncarnation());

            // Bob replaces and completes; terminal repair on this bridge must evict Alice's ownership-only entry.
            worker.submit(BOB, REPLACEMENT);
            var bobClaim = store.claimNextRunnable("worker-2", TTL, null).orElseThrow();
            var bobDone = store.markTerminal("t", bobClaim.ownership(), TurnStatus.COMPLETED,
                    bobClaim.turn().checkpoint(), RunTerminationReason.COMPLETED, "bob", null, null, null);
            bridge.onTurnCompleted(bobDone, bobClaim.ownership());
            assertEquals(1, store.purgeTerminalTurns(bobDone.completedAt().plusSeconds(1), 10).size());
            bridge.onTurnPurged("t", bobDone.executionIncarnation());

            assertFalse(bridge.ownsRunId("t"));
        }
    }

    @Test
    @Timeout(15)
    void delayedJdbcFrameFromOldIncarnationNeverSuppressesReplacementSequence() throws Exception {
        // Bob starts at seq 1 with expected identity (bob-session, inc-b).
        jdbcLog.claimWriterGeneration("t", "bob-session", 1, "inc-b");
        jdbcLog.appendFenced("t", 1, "inc-b", new AgUiEvent.RunStarted("bob-session", "t", 1, Map.of()), null);

        var bobIdentity = new EventStreamLog.StreamIdentity("bob-session", "inc-b");
        var deliveredSeqs = new CopyOnWriteArrayList<Long>();
        var gotAll = new CountDownLatch(3);
        try (var sub = jdbcLog.subscribe("t", bobIdentity, se -> {
            deliveredSeqs.add(se.sequenceId());
            gotAll.countDown();
        })) {
            // Simulate a delayed local delivery of seq 2 from stale incarnation A hitting the poller directly.
            var pollerField = JdbcEventStreamLog.class.getDeclaredField("poller");
            pollerField.setAccessible(true);
            Object poller = pollerField.get(jdbcLog);
            var deliverMethod = poller.getClass().getDeclaredMethod(
                    "deliverToLocalSubscribers", String.class, EventStreamLog.SequencedEvent.class);
            deliverMethod.setAccessible(true);
            var staleAliceFrame = new EventStreamLog.SequencedEvent(
                    2L,
                    new AgUiEvent.TextMessageContent("m-a", "alice-stale", 2, Map.of()),
                    new EventStreamLog.StreamIdentity("s", "inc-a"));
            deliverMethod.invoke(poller, "t", staleAliceFrame);

            // Now Bob writes seq 2, 3, 4 — none of them may be suppressed by Alice's stale seq 2!
            jdbcLog.appendFenced("t", 1, "inc-b", new AgUiEvent.TextMessageStart("m-b", "assistant", 2, Map.of()), null);
            jdbcLog.appendFenced("t", 1, "inc-b", new AgUiEvent.TextMessageContent("m-b", "bob-2", 3, Map.of()), null);
            jdbcLog.appendFenced("t", 1, "inc-b", new AgUiEvent.TextMessageEnd("m-b", 4, Map.of()), null);

            assertTrue(gotAll.await(5, TimeUnit.SECONDS));
            assertEquals(List.of(2L, 3L, 4L), List.copyOf(deliveredSeqs));
        }
    }

    @Test
    void delayedInMemoryTerminalCleanupDoesNotRemoveSameSessionReplacementActiveRun() throws Exception {
        var log = new InMemoryEventStreamLog();
        log.claimWriterGeneration("t", "s", 1, "inc-a");
        log.appendFenced("t", 1, "inc-a", new AgUiEvent.RunStarted("s", "t", 1, Map.of()), null);
        log.markTerminalFenced("t", 1, "inc-a");
        log.purgeIncarnation("t", "inc-a");

        // Same-session replacement B starts and is active.
        log.claimWriterGeneration("t", "s", 1, "inc-b");
        log.appendFenced("t", 1, "inc-b", new AgUiEvent.RunStarted("s", "t", 2, Map.of()), null);
        assertEquals(Optional.of("t"), log.activeRunIdForThread("s"));

        // Delayed terminal cleanup callback for A runs while B is active.
        var cleanup = InMemoryEventStreamLog.class.getDeclaredMethod(
                "notifyTerminalCleanupAndListeners", String.class, EventStreamLog.StreamIdentity.class);
        cleanup.setAccessible(true);
        cleanup.invoke(log, "t", new EventStreamLog.StreamIdentity("s", "inc-a"));

        // B's active-run mapping for session "s" must remain intact!
        assertEquals(Optional.of("t"), log.activeRunIdForThread("s"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void delayedSubmissionResumingAfterPurgeCannotRestoreObsoleteOwnership(boolean jdbc) throws Exception {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build()) {
            var store = rt.turnStore();
            var alice = worker.submit(ALICE, FIRST);
            var bridgeHolder = new DurableAgUiStreamBridge[1];
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            // Capture the 2nd getTurn() return value (retainIfCurrent sees Alice still present), THEN purge Alice & Bob
            // BEFORE returning true so onTurnSubmitted actually executes ownedTurnIds.add(key) and must self-clean!
            var interceptedStore = (TurnStore) Proxy.newProxyInstance(
                    TurnStore.class.getClassLoader(),
                    new Class<?>[]{TurnStore.class},
                    (proxy, method, args) -> {
                        Object result = method.invoke(store, args);
                        if ("getTurn".equals(method.getName()) && calls.incrementAndGet() == 2) {
                            var aClaim = store.claimNextRunnable("w1", TTL, null).orElseThrow();
                            var aDone = store.markTerminal("t", aClaim.ownership(), TurnStatus.COMPLETED,
                                    aClaim.turn().checkpoint(), RunTerminationReason.COMPLETED, "a", null, null, null);
                            assertEquals(1, store.purgeTerminalTurns(aDone.completedAt().plusSeconds(1), 10).size());
                            bridgeHolder[0].onTurnPurged("t", alice.executionIncarnation());

                            var bob = worker.submit(BOB, REPLACEMENT);
                            var bClaim = store.claimNextRunnable("w2", TTL, null).orElseThrow();
                            var bDone = store.markTerminal("t", bClaim.ownership(), TurnStatus.COMPLETED,
                                    bClaim.turn().checkpoint(), RunTerminationReason.COMPLETED, "b", null, null, null);
                            assertEquals(1, store.purgeTerminalTurns(bDone.completedAt().plusSeconds(1), 10).size());
                            bridgeHolder[0].onTurnPurged("t", bob.executionIncarnation());
                        }
                        return result;
                    });
            try (var bridge = DurableAgUiStreamBridge.create(log, interceptedStore, false)) {
                bridgeHolder[0] = bridge;
                bridge.onTurnSubmitted(alice);
                // Verify post-add revalidation already removed the stale key BEFORE lazy pruning in ownsRunId().
                var ownedField = DurableAgUiStreamBridge.class.getDeclaredField("ownedTurnIds");
                ownedField.setAccessible(true);
                assertTrue(((java.util.Set<?>) ownedField.get(bridge)).isEmpty());
                assertFalse(bridge.ownsRunId("t"));
                assertTrue(log.streamMetadata("t").isEmpty());
            }
        }
    }

    @Test
    @Timeout(20)
    void jdbcPollerRestartsCursorOnCrossPageIncarnationReplacement() throws Exception {
        try (var readerLog = JdbcEventStreamLog.builder(cluster.dataSource())
                .dialect(JdbcDialect.POSTGRESQL)
                .pollInterval(Duration.ofMillis(10))
                .schemaAutoInit(false)
                .build();
             var writerLog = JdbcEventStreamLog.builder(cluster.dataSource())
                .dialect(JdbcDialect.POSTGRESQL)
                .pollInterval(Duration.ofSeconds(10))
                .schemaAutoInit(false)
                .build()) {
            var aliceId = new EventStreamLog.StreamIdentity("s", "inc-a");
            var bobId = new EventStreamLog.StreamIdentity("bob-session", "inc-b");

            // Write 500 frames for incarnation A on writerLog before subscribing on readerLog.
            writerLog.claimWriterGeneration("t", "s", 1, "inc-a");
            writerLog.appendFenced("t", 1, "inc-a", new AgUiEvent.RunStarted("s", "t", 1, Map.of()), null);
            for (int i = 2; i <= 500; i++) {
                writerLog.appendFenced("t", 1, "inc-a",
                        new AgUiEvent.TextMessageContent("ma", "a-" + i, i, Map.of()), null);
            }

            var aliceReceived = new CopyOnWriteArrayList<EventStreamLog.SequencedEvent>();
            var aliceTerminalCalled = new java.util.concurrent.atomic.AtomicBoolean(false);
            var bobReceived = new CopyOnWriteArrayList<Long>();
            var bobAllDelivered = new CountDownLatch(501);
            var bobTerminalCalled = new CountDownLatch(1);
            var bobSubRef = new AtomicReference<AutoCloseable>();
            var bobTermSubRef = new AtomicReference<AutoCloseable>();
            var swapped = new java.util.concurrent.atomic.AtomicBoolean(false);

            // Start readerLog's Alice subscription at seq 0 (before A's 500 frames) by subscribing via poller.
            var pollerField = JdbcEventStreamLog.class.getDeclaredField("poller");
            pollerField.setAccessible(true);
            Object poller = pollerField.get(readerLog);
            var subscribeMethod = poller.getClass().getDeclaredMethod(
                    "subscribe", String.class, EventStreamLog.StreamIdentity.class, long.class, java.util.function.Consumer.class);
            subscribeMethod.setAccessible(true);
            var aliceTermSub = readerLog.onTerminal("t", aliceId, () -> aliceTerminalCalled.set(true));
            var aliceSub = (AutoCloseable) subscribeMethod.invoke(poller, "t", aliceId, 0L,
                    (java.util.function.Consumer<EventStreamLog.SequencedEvent>) se -> {
                        aliceReceived.add(se);
                        if (se.sequenceId() == 500L && swapped.compareAndSet(false, true)) {
                            // Mid-pagination on frame 500 of A: terminate & purge A, then create B with 501 frames and subscribe B!
                            writerLog.markTerminalFenced("t", 1, "inc-a");
                            writerLog.purgeIncarnation("t", "inc-a");
                            writerLog.claimWriterGeneration("t", "bob-session", 1, "inc-b");
                            // Subscribe B at seq 0 BEFORE writing B's 501 frames on writerLog.
                            bobTermSubRef.set(readerLog.onTerminal("t", bobId, bobTerminalCalled::countDown));
                            bobSubRef.set(readerLog.subscribe("t", bobId, bobFrame -> {
                                bobReceived.add(bobFrame.sequenceId());
                                bobAllDelivered.countDown();
                            }));
                            writerLog.appendFenced("t", 1, "inc-b",
                                    new AgUiEvent.RunStarted("bob-session", "t", 1, Map.of()), null);
                            for (int i = 2; i <= 501; i++) {
                                writerLog.appendFenced("t", 1, "inc-b",
                                        new AgUiEvent.TextMessageContent("mb", "b-" + i, i, Map.of()), null);
                            }
                            writerLog.markTerminalFenced("t", 1, "inc-b");
                        }
                    });
            try {
                assertTrue(bobAllDelivered.await(15, TimeUnit.SECONDS),
                        "Expected all 501 Bob frames, got " + bobReceived.size()
                                + " (first=" + (bobReceived.isEmpty() ? "none" : bobReceived.get(0)) + ")");
                assertTrue(bobTerminalCalled.await(15, TimeUnit.SECONDS),
                        "Expected Bob terminal notification after all 501 frames");
                assertEquals(501, bobReceived.size());
                for (int i = 0; i < 501; i++) {
                    assertEquals(i + 1L, bobReceived.get(i), "Bob frame mismatch at index " + i);
                }
                assertEquals(500, aliceReceived.size());
                for (int i = 0; i < 500; i++) {
                    assertEquals(aliceId, aliceReceived.get(i).identity());
                    assertEquals(i + 1L, aliceReceived.get(i).sequenceId());
                }
                assertFalse(aliceTerminalCalled.get(),
                        "Alice terminal listener must not fire for Bob's replacement incarnation");
            } finally {
                aliceSub.close();
                aliceTermSub.close();
                AutoCloseable bs = bobSubRef.get();
                if (bs != null) {
                    bs.close();
                }
                AutoCloseable bts = bobTermSubRef.get();
                if (bts != null) {
                    bts.close();
                }
            }
        }
    }

    @Test
    @Timeout(20)
    void jdbcPollerDelayedSubscriberOnTrimmedStreamDoesNotSkipAvailableFrames() throws Exception {
        try (var readerLog = JdbcEventStreamLog.builder(cluster.dataSource())
                .dialect(JdbcDialect.POSTGRESQL)
                .pollInterval(Duration.ofMillis(10))
                .schemaAutoInit(false)
                .build();
             var writerLog = JdbcEventStreamLog.builder(cluster.dataSource())
                .dialect(JdbcDialect.POSTGRESQL)
                .maxEventsPerRun(501)
                .pollInterval(Duration.ofSeconds(10))
                .schemaAutoInit(false)
                .build()) {
            var id = new EventStreamLog.StreamIdentity("s", "inc-trim");
            writerLog.claimWriterGeneration("t", "s", 1, "inc-trim");
            writerLog.appendFenced("t", 1, "inc-trim", new AgUiEvent.RunStarted("s", "t", 1, Map.of()), null);
            for (int i = 2; i <= 502; i++) {
                writerLog.appendFenced("t", 1, "inc-trim",
                        new AgUiEvent.TextMessageContent("m", "v-" + i, i, Map.of()), null);
            }
            writerLog.markTerminalFenced("t", 1, "inc-trim");

            var pollerField = JdbcEventStreamLog.class.getDeclaredField("poller");
            pollerField.setAccessible(true);
            Object poller = pollerField.get(readerLog);
            var subscribeMethod = poller.getClass().getDeclaredMethod(
                    "subscribe", String.class, EventStreamLog.StreamIdentity.class, long.class, java.util.function.Consumer.class);
            subscribeMethod.setAccessible(true);

            var lateReceived = new CopyOnWriteArrayList<Long>();
            var lateAllDelivered = new CountDownLatch(501);
            var lateTimeline = new CopyOnWriteArrayList<String>();
            var lateTerminal = new CountDownLatch(1);
            var lateSubRef = new AtomicReference<AutoCloseable>();
            var lateTermRef = new AtomicReference<AutoCloseable>();
            var joined = new java.util.concurrent.atomic.AtomicBoolean(false);

            var firstSub = (AutoCloseable) subscribeMethod.invoke(poller, "t", id, 0L,
                    (java.util.function.Consumer<EventStreamLog.SequencedEvent>) se -> {
                        if (se.sequenceId() == 501L && joined.compareAndSet(false, true)) {
                            try {
                                lateTermRef.set(readerLog.onTerminal("t", id, () -> {
                                    lateTimeline.add("terminal");
                                    lateTerminal.countDown();
                                }));
                                lateSubRef.set((AutoCloseable) subscribeMethod.invoke(poller, "t", id, 0L,
                                        (java.util.function.Consumer<EventStreamLog.SequencedEvent>) lateSe -> {
                                            lateReceived.add(lateSe.sequenceId());
                                            if (lateSe.sequenceId() == 502L) {
                                                lateTimeline.add("event:502");
                                            }
                                            lateAllDelivered.countDown();
                                        }));
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                        }
                    });
            try {
                assertTrue(lateAllDelivered.await(15, TimeUnit.SECONDS),
                        "Expected all 501 untrimmed frames (2..502), got " + lateReceived.size());
                assertTrue(lateTerminal.await(15, TimeUnit.SECONDS),
                        "Expected terminal notification after untrimmed frames");
                assertEquals(501, lateReceived.size());
                for (int i = 0; i < 501; i++) {
                    assertEquals(i + 2L, lateReceived.get(i), "Unexpected seq at index " + i);
                }
                assertEquals(List.of("event:502", "terminal"), lateTimeline);
            } finally {
                firstSub.close();
                if (lateSubRef.get() != null) {
                    lateSubRef.get().close();
                }
                if (lateTermRef.get() != null) {
                    lateTermRef.get().close();
                }
            }
        }
    }

    @Test
    @Timeout(20)
    void jdbcPollerDoesNotDeliverTerminalBeforeInFlightEventListenerFinishes() throws Exception {
        try (var readerLog = JdbcEventStreamLog.builder(cluster.dataSource())
                .dialect(JdbcDialect.POSTGRESQL)
                .pollInterval(Duration.ofMillis(10))
                .schemaAutoInit(false)
                .build();
             var writerLog = JdbcEventStreamLog.builder(cluster.dataSource())
                .dialect(JdbcDialect.POSTGRESQL)
                .pollInterval(Duration.ofSeconds(10))
                .schemaAutoInit(false)
                .build()) {
            var id = new EventStreamLog.StreamIdentity("s", "inc-order");
            writerLog.claimWriterGeneration("t", "s", 1, "inc-order");

            var order = new CopyOnWriteArrayList<String>();
            var listenerEntered = new CountDownLatch(1);
            var releaseListener = new CountDownLatch(1);
            var terminalFired = new CountDownLatch(1);

            try (var sub = readerLog.subscribe("t", id, se -> {
                     listenerEntered.countDown();
                     try {
                         assertTrue(releaseListener.await(5, TimeUnit.SECONDS));
                     } catch (InterruptedException e) {
                         Thread.currentThread().interrupt();
                     }
                     order.add("event:" + se.sequenceId());
                 });
                 var term = readerLog.onTerminal("t", id, () -> {
                     order.add("terminal");
                     terminalFired.countDown();
                 })) {
                writerLog.appendFenced("t", 1, "inc-order",
                        new AgUiEvent.RunStarted("s", "t", 1, Map.of()), null);
                assertTrue(listenerEntered.await(5, TimeUnit.SECONDS),
                        "Poller must enter event listener for frame 1");

                // Concurrent local terminal notification on readerLog while poller listener is still in-flight.
                readerLog.markTerminalFenced("t", 1, "inc-order");
                assertFalse(terminalFired.await(120, TimeUnit.MILLISECONDS),
                        "Terminal listener must wait until in-flight event listener completes");

                releaseListener.countDown();
                assertTrue(terminalFired.await(5, TimeUnit.SECONDS),
                        "Terminal listener must fire once in-flight event listener finishes");
                assertEquals(List.of("event:1", "terminal"), order);
            }
        }
    }

    @Test
    @Timeout(20)
    void jdbcPollerSkipsReplacementStreamEventScansForObsoleteSubscriber() throws Exception {
        var streamQueries = new AtomicInteger();
        var eventQueries = new AtomicInteger();
        var polledTwice = new CountDownLatch(2);
        var rawDs = cluster.dataSource();
        var countingDs = (javax.sql.DataSource) Proxy.newProxyInstance(
                javax.sql.DataSource.class.getClassLoader(),
                new Class<?>[]{javax.sql.DataSource.class},
                (proxy, method, args) -> {
                    Object res = method.invoke(rawDs, args);
                    if ("getConnection".equals(method.getName()) && res instanceof Connection conn) {
                        return Proxy.newProxyInstance(
                                Connection.class.getClassLoader(),
                                new Class<?>[]{Connection.class},
                                (cProxy, cMethod, cArgs) -> {
                                    if ("prepareStatement".equals(cMethod.getName())
                                            && cArgs != null && cArgs.length > 0 && cArgs[0] instanceof String sql) {
                                        if (sql.contains("openhusky_run_events")) {
                                            eventQueries.incrementAndGet();
                                        } else if (sql.contains("openhusky_run_streams")) {
                                            streamQueries.incrementAndGet();
                                            polledTwice.countDown();
                                        }
                                    }
                                    try {
                                        return cMethod.invoke(conn, cArgs);
                                    } catch (InvocationTargetException ite) {
                                        throw ite.getTargetException();
                                    }
                                });
                    }
                    return res;
                });

        try (var writerLog = JdbcEventStreamLog.builder(rawDs)
                .dialect(JdbcDialect.POSTGRESQL)
                .pollInterval(Duration.ofSeconds(10))
                .schemaAutoInit(false)
                .build();
             var readerLog = JdbcEventStreamLog.builder(countingDs)
                .dialect(JdbcDialect.POSTGRESQL)
                .pollInterval(Duration.ofMillis(15))
                .schemaAutoInit(false)
                .build()) {
            var aliceId = new EventStreamLog.StreamIdentity("s", "inc-a");
            writerLog.claimWriterGeneration("t", "bob-session", 1, "inc-b");
            writerLog.appendFenced("t", 1, "inc-b",
                    new AgUiEvent.RunStarted("bob-session", "t", 1, Map.of()), null);
            for (int i = 2; i <= 1501; i++) {
                writerLog.appendFenced("t", 1, "inc-b",
                        new AgUiEvent.TextMessageContent("mb", "b-" + i, i, Map.of()), null);
            }
            writerLog.markTerminalFenced("t", 1, "inc-b");

            var aliceEvents = new CopyOnWriteArrayList<Long>();
            var pollerField = JdbcEventStreamLog.class.getDeclaredField("poller");
            pollerField.setAccessible(true);
            Object poller = pollerField.get(readerLog);
            var subscribeMethod = poller.getClass().getDeclaredMethod(
                    "subscribe", String.class, EventStreamLog.StreamIdentity.class, long.class, java.util.function.Consumer.class);
            subscribeMethod.setAccessible(true);
            var aliceSub = (AutoCloseable) subscribeMethod.invoke(poller, "t", aliceId, 0L,
                    (java.util.function.Consumer<EventStreamLog.SequencedEvent>) se -> aliceEvents.add(se.sequenceId()));
            try {
                assertTrue(polledTwice.await(5, TimeUnit.SECONDS),
                        "Expected at least two poll cycles on openhusky_run_streams");
                assertTrue(streamQueries.get() >= 2);
                assertEquals(0, eventQueries.get(),
                        "Obsolete subscriber must not scan openhusky_run_events for a replacement incarnation");
                assertTrue(aliceEvents.isEmpty());
            } finally {
                aliceSub.close();
            }
        }
    }

    @Test
    @Timeout(20)
    void jdbcPollerConcurrentUnsubscribeAndSubscribeDoesNotLoseNewSubscribers() throws Exception {
        try (var readerLog = JdbcEventStreamLog.builder(cluster.dataSource())
                .dialect(JdbcDialect.POSTGRESQL)
                .pollInterval(Duration.ofHours(1))
                .schemaAutoInit(false)
                .build()) {
            var id = new EventStreamLog.StreamIdentity("s", "inc-race");
            var pollerField = JdbcEventStreamLog.class.getDeclaredField("poller");
            pollerField.setAccessible(true);
            Object poller = pollerField.get(readerLog);
            var eventMapField = poller.getClass().getDeclaredField("eventSubscriptions");
            eventMapField.setAccessible(true);
            var termMapField = poller.getClass().getDeclaredField("terminalSubscriptions");
            termMapField.setAccessible(true);
            @SuppressWarnings("unchecked")
            var eventMap = (java.util.concurrent.ConcurrentHashMap<String, List<?>>) eventMapField.get(poller);
            @SuppressWarnings("unchecked")
            var termMap = (java.util.concurrent.ConcurrentHashMap<String, List<?>>) termMapField.get(poller);

            for (int i = 0; i < 150; i++) {
                String runId = "race-" + i;
                var oldEvent = readerLog.subscribe(runId, id, se -> {});
                var oldTerm = readerLog.onTerminal(runId, id, () -> {});
                var ready = new CountDownLatch(2);
                var go = new CountDownLatch(1);
                var newEventRef = new AtomicReference<AutoCloseable>();
                var newTermRef = new AtomicReference<AutoCloseable>();

                var unsubTask = new FutureTask<Void>(() -> {
                    ready.countDown();
                    go.await();
                    oldEvent.close();
                    oldTerm.close();
                    return null;
                });
                var subTask = new FutureTask<Void>(() -> {
                    ready.countDown();
                    go.await();
                    newEventRef.set(readerLog.subscribe(runId, id, se -> {}));
                    newTermRef.set(readerLog.onTerminal(runId, id, () -> {}));
                    return null;
                });
                HuskyExecutors.startThread("unsub-" + i, unsubTask);
                HuskyExecutors.startThread("sub-" + i, subTask);
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                go.countDown();
                unsubTask.get(5, TimeUnit.SECONDS);
                subTask.get(5, TimeUnit.SECONDS);

                try {
                    List<?> eventSubs = eventMap.get(runId);
                    List<?> termSubs = termMap.get(runId);
                    assertNotNull(eventSubs, "Lost eventSubscriptions mapping at iteration " + i);
                    assertEquals(1, eventSubs.size(), "Expected retained event subscriber at iteration " + i);
                    assertNotNull(termSubs, "Lost terminalSubscriptions mapping at iteration " + i);
                    assertEquals(1, termSubs.size(), "Expected retained terminal subscriber at iteration " + i);
                } finally {
                    if (newEventRef.get() != null) {
                        newEventRef.get().close();
                    }
                    if (newTermRef.get() != null) {
                        newTermRef.get().close();
                    }
                }
            }
        }
    }

    @Test
    @Timeout(20)
    void jdbcPollerStopsPaginatingWhenLastMatchingSubscriberUnsubscribesMidPage() throws Exception {
        var eventQueries = new AtomicInteger();
        var postUnsubStreamPolls = new CountDownLatch(2);
        var bobUnsubscribed = new java.util.concurrent.atomic.AtomicBoolean(false);
        var rawDs = cluster.dataSource();
        var countingDs = (javax.sql.DataSource) Proxy.newProxyInstance(
                javax.sql.DataSource.class.getClassLoader(),
                new Class<?>[]{javax.sql.DataSource.class},
                (proxy, method, args) -> {
                    Object res = method.invoke(rawDs, args);
                    if ("getConnection".equals(method.getName()) && res instanceof Connection conn) {
                        return Proxy.newProxyInstance(
                                Connection.class.getClassLoader(),
                                new Class<?>[]{Connection.class},
                                (cProxy, cMethod, cArgs) -> {
                                    if ("prepareStatement".equals(cMethod.getName())
                                            && cArgs != null && cArgs.length > 0 && cArgs[0] instanceof String sql) {
                                        if (sql.contains("openhusky_run_events")) {
                                            eventQueries.incrementAndGet();
                                        } else if (sql.contains("openhusky_run_streams") && bobUnsubscribed.get()) {
                                            postUnsubStreamPolls.countDown();
                                        }
                                    }
                                    try {
                                        return cMethod.invoke(conn, cArgs);
                                    } catch (InvocationTargetException ite) {
                                        throw ite.getTargetException();
                                    }
                                });
                    }
                    return res;
                });

        try (var writerLog = JdbcEventStreamLog.builder(rawDs)
                .dialect(JdbcDialect.POSTGRESQL)
                .pollInterval(Duration.ofSeconds(10))
                .schemaAutoInit(false)
                .build();
             var readerLog = JdbcEventStreamLog.builder(countingDs)
                .dialect(JdbcDialect.POSTGRESQL)
                .pollInterval(Duration.ofMillis(15))
                .schemaAutoInit(false)
                .build()) {
            var aliceId = new EventStreamLog.StreamIdentity("s", "inc-a");
            var bobId = new EventStreamLog.StreamIdentity("bob-session", "inc-b");
            writerLog.claimWriterGeneration("t", "bob-session", 1, "inc-b");
            writerLog.appendFenced("t", 1, "inc-b",
                    new AgUiEvent.RunStarted("bob-session", "t", 1, Map.of()), null);
            for (int i = 2; i <= 1501; i++) {
                writerLog.appendFenced("t", 1, "inc-b",
                        new AgUiEvent.TextMessageContent("mb", "b-" + i, i, Map.of()), null);
            }
            writerLog.markTerminalFenced("t", 1, "inc-b");

            var aliceEvents = new CopyOnWriteArrayList<Long>();
            var bobEvents = new CopyOnWriteArrayList<Long>();
            var bobSubReady = new CountDownLatch(1);
            var bobExited = new CountDownLatch(1);
            var bobSubRef = new AtomicReference<AutoCloseable>();

            var pollerField = JdbcEventStreamLog.class.getDeclaredField("poller");
            pollerField.setAccessible(true);
            Object poller = pollerField.get(readerLog);
            var subscribeMethod = poller.getClass().getDeclaredMethod(
                    "subscribe", String.class, EventStreamLog.StreamIdentity.class, long.class, java.util.function.Consumer.class);
            subscribeMethod.setAccessible(true);

            var aliceSub = (AutoCloseable) subscribeMethod.invoke(poller, "t", aliceId, 0L,
                    (java.util.function.Consumer<EventStreamLog.SequencedEvent>) se -> aliceEvents.add(se.sequenceId()));
            var bobSub = (AutoCloseable) subscribeMethod.invoke(poller, "t", bobId, 0L,
                    (java.util.function.Consumer<EventStreamLog.SequencedEvent>) se -> {
                        bobEvents.add(se.sequenceId());
                        if (se.sequenceId() == 500L && bobUnsubscribed.compareAndSet(false, true)) {
                            try {
                                assertTrue(bobSubReady.await(5, TimeUnit.SECONDS));
                                bobSubRef.get().close();
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            } finally {
                                bobExited.countDown();
                            }
                        }
                    });
            bobSubRef.set(bobSub);
            bobSubReady.countDown();
            try {
                assertTrue(bobExited.await(10, TimeUnit.SECONDS),
                        "Expected Bob to receive frame 500 and unsubscribe");
                assertTrue(postUnsubStreamPolls.await(10, TimeUnit.SECONDS),
                        "Expected follow-up metadata polls after Bob exited");
                assertEquals(500, bobEvents.size());
                assertTrue(aliceEvents.isEmpty());
                assertEquals(1, eventQueries.get(),
                        "Poller must not run additional openhusky_run_events queries after last matching subscriber exits");
            } finally {
                aliceSub.close();
                bobSub.close();
            }
        }
    }

    public static final class RepairDuringPurge implements Trigger {
        static final ThreadLocal<FutureTask<Void>> pending = new ThreadLocal<>();

        @Override
        public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
            var repair = pending.get();
            if (repair == null) return;
            pending.remove();
            HuskyExecutors.startThread("terminal-repair", repair);
            // 等待修复提交，或确认它被当前清理事务的行锁阻塞后才允许清理继续。
            try (var query = conn.prepareStatement(
                    "SELECT 1 FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID = SESSION_ID()")) {
                while (!repair.isDone()) {
                    try (var rs = query.executeQuery()) {
                        if (rs.next()) return;
                    } catch (SQLException e) {
                        // H2 2.3.232 has an unsynchronized read of SessionLocal.transaction when
                        // polling INFORMATION_SCHEMA.SESSIONS concurrently with another session
                        // opening/committing a transaction (SQL error 50000 wrapping NPE).
                        if (e.getErrorCode() != 50000
                                || (e.getMessage() == null || !e.getMessage().contains("NullPointerException"))) {
                            throw e;
                        }
                    }
                    try {
                        Thread.sleep(2);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"PostgreSQL,true", "MySQL,true", "PostgreSQL,false", "MySQL,false"})
    @Timeout(15)
    void retentionRacingTerminalRepairCannotLeakOrBlockReplacement(String mode, boolean started) throws Exception {
        try (var rt = runtime(true);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build();
             var bridge = DurableAgUiStreamBridge.create(jdbcLog, rt.turnStore(), false);
             var conn = cluster.dataSource().getConnection();
             var sql = conn.createStatement()) {
            sql.execute("SET MODE " + mode);
            var store = rt.turnStore();
            var alice = worker.submit(ALICE, FIRST);
            var claim = store.claimNextRunnable("worker", TTL, null).orElseThrow();
            if (started) {
                jdbcLog.claimWriterGeneration("t", "s", 1, alice.executionIncarnation());
                jdbcLog.appendFenced("t", 1, alice.executionIncarnation(),
                        new AgUiEvent.RunStarted("s", "t", 1, Map.of()), null);
            }
            var done = store.markTerminal("t", claim.ownership(), TurnStatus.COMPLETED, claim.turn().checkpoint(),
                    RunTerminationReason.COMPLETED, "alice", null, null, null);
            String trigger = " CALL '" + RepairDuringPurge.class.getName() + "'";
            sql.execute("CREATE TRIGGER after_events AFTER DELETE ON openhusky_run_events" + trigger);
            // 流缺失时无需删除事件，在删除回合之前让延迟的修复创建流。
            sql.execute("CREATE TRIGGER before_turns BEFORE DELETE ON openhusky_turns" + trigger);
            var repair = new FutureTask<Void>(() -> bridge.onTurnCompleted(done, claim.ownership()), null);
            RepairDuringPurge.pending.set(repair);
            try {
                assertEquals(1, store.purgeTerminalBefore(Instant.now().plusSeconds(60), 1));
                assertNull(RepairDuringPurge.pending.get());
            } finally {
                RepairDuringPurge.pending.remove();
            }
            repair.get(5, TimeUnit.SECONDS);
            bridge.onTurnPurged("t", alice.executionIncarnation());
            try (var rows = sql.executeQuery("SELECT 1 FROM openhusky_run_events WHERE run_id = 't'")) {
                assertFalse(rows.next(), "Retention left an event behind before Bob registered");
            }
            try (var runner = AgUiRunner.builder(rt).durableTurnRuntime(worker).eventStreamLog(jdbcLog).build()) {
                var bob = worker.submit(BOB, REPLACEMENT);
                store.claimNextRunnable("worker", TTL, null).orElseThrow();
                jdbcLog.claimWriterGeneration("t", "bob-session", 1, bob.executionIncarnation());
                var start = new AgUiEvent.RunStarted("bob-session", "t", 2, Map.of());
                assertEquals(1, jdbcLog.appendFenced("t", 1, bob.executionIncarnation(), start, null));
                var received = new ArrayList<AgUiEvent>();
                runner.streamTurn("t", BOB, 0, AbortSignal.none(), frame -> {
                    received.add(frame.event());
                    if (frame.sequenceId() != 1) return;
                    jdbcLog.markTerminalFenced("t", 1, bob.executionIncarnation());
                });
                assertEquals(List.of(start), received);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,registerRunThread", "true,registerRunThread", "false,claimWriterGeneration", "true,claimWriterGeneration"})
    void replacementRetiresOrphanCreatedAfterMetadataRead(boolean jdbc, String operation) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        var intercepted = intercept(EventStreamLog.class, log, operation, 1, () -> log.registerRunThread("t", "s", "old"));
        try (var rt = runtime(jdbc);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build()) {
            var bob = worker.submit(BOB, REPLACEMENT);
            try (var bridge = DurableAgUiStreamBridge.attach(worker, intercepted)) {
                if (operation.equals("registerRunThread")) bridge.onTurnSubmitted(bob);
                assertTrue(worker.processNextTurnOnce());
                assertEquals(bob.executionIncarnation(), log.streamMetadata("t").orElseThrow().incarnation());
                assertTrue(log.isTerminal("t"));
                assertInstanceOf(AgUiEvent.RunStarted.class, log.readAfter("t", 0, 1).get(0).event());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacementCanRetireAnOrphanFromAnotherSession(boolean jdbc) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build();
             var bridge = DurableAgUiStreamBridge.attach(worker, log)) {
            log.claimWriterGeneration("t", "s", 1, "old");
            var bob = worker.submit(BOB, REPLACEMENT);
            assertEquals(bob.executionIncarnation(), log.streamMetadata("t").orElseThrow().incarnation());
            bridge.onTurnPurged("t", "old");
            assertTrue(worker.processNextTurnOnce());
            assertTrue(log.isTerminal("t"));
            assertEquals("bob-session", log.threadIdForRun("t").orElseThrow());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(10)
    void existingSubscriberCannotFollowReusedTurnAcrossPrincipals(boolean jdbc) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).turnRetention(Duration.ZERO).build();
             var runner = AgUiRunner.builder(rt).durableTurnRuntime(worker).eventStreamLog(log).build()) {
            var alice = worker.submit(ALICE, FIRST);
            var claim = rt.turnStore().claimNextRunnable("worker", Duration.ofMinutes(1), null).orElseThrow();
            log.claimWriterGeneration("t", "s", 1, alice.executionIncarnation());
            var start = new AgUiEvent.RunStarted("s", "t", 1, Map.of());
            log.appendFenced("t", 1, alice.executionIncarnation(), start, null);
            var received = new ArrayList<AgUiEvent>();
            runner.streamTurn("t", ALICE, 0, AbortSignal.none(), frame -> {
                received.add(frame.event());
                if (received.size() != 1) return;
                var done = rt.turnStore().markTerminal("t", claim.ownership(), TurnStatus.COMPLETED, claim.turn().checkpoint(),
                        RunTerminationReason.COMPLETED, "done", null, null, Instant.now().minusSeconds(5));
                runner.durableStreamBridge().onTurnCompleted(done, claim.ownership());
                assertEquals(1, worker.purgeExpiredOnce());
                assertTrue(log.streamMetadata("t").isEmpty());
                worker.submit(BOB, TurnSubmission.builder("bob-session", "private").turnId("t").build());
                assertTrue(worker.processNextTurnOnce());
            });
            var bob = new ArrayList<AgUiEvent>();
            runner.streamTurn("t", BOB, 0, AbortSignal.none(), frame -> bob.add(frame.event()));
            assertTrue(bob.stream().anyMatch(e -> e instanceof AgUiEvent.TextMessageContent text
                    && "response-1".equals(text.delta())));
            assertEquals(List.of(start), received);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void inlineRegistrationRejectsSameSessionBeforeAgentRuns(boolean jdbc) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        log.registerRunThread("t", "s", "durable");
        log.claimWriterGeneration("generation-only", "s", 1);
        var sessions = new InMemorySessionStore();
        try (var rt = builder().sessionStore(sessions).build();
             var runner = AgUiRunner.builder(rt).eventStreamLog(log).build()) {
            for (String id : List.of("t", "generation-only")) {
                var input = new AgUiRunInput("s", id, Map.of(),
                        List.of(new AgUiRunInput.InputMessage("u", "user", "hi")), List.of(), List.of(), Map.of());
                assertThrows(SecurityException.class, () -> runner.run(input, ALICE, AbortSignal.none(), e -> {}));
                assertEquals(0, calls.get());
                assertTrue(sessions.getAllEntries("s").isEmpty());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void delayedTerminalCallbackCannotReplaceCompletedStream(boolean jdbc) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).build();
             var bridge = DurableAgUiStreamBridge.attach(worker, log)) {
            worker.submit(ALICE, FIRST);
            assertTrue(worker.processNextTurnOnce());
            var old = worker.getTurn(ALICE, "t").orElseThrow();
            assertEquals(1, rt.turnStore().purgeTerminalBefore(Instant.now().plusSeconds(60), 1));
            var next = worker.submit(ALICE, FIRST);
            assertTrue(worker.processNextTurnOnce());
            var frames = log.readAfter("t", 0, 100);
            assertTrue(log.isTerminal("t"));
            assertEquals(next.executionIncarnation(), log.streamMetadata("t").orElseThrow().incarnation());
            bridge.onTurnCompleted(old, null);
            bridge.onTurnPurged("t", old.executionIncarnation());
            assertEquals(next.executionIncarnation(), log.streamMetadata("t").orElseThrow().incarnation());
            assertEquals(frames, log.readAfter("t", 0, 100));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void purgeRemovesOpenStreamEvenWhenTerminalCallbackWasMissed(boolean jdbc) {
        EventStreamLog log = jdbc ? jdbcLog : new InMemoryEventStreamLog();
        try (var rt = runtime(jdbc);
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).turnRetention(Duration.ZERO).build();
             var bridge = DurableAgUiStreamBridge.attach(worker, log)) {
            var old = worker.submit(ALICE, FIRST);
            log.claimWriterGeneration("t", "s", 1, old.executionIncarnation());
            log.appendFenced("t", 1, old.executionIncarnation(), new AgUiEvent.RunStarted("s", "t", 1, Map.of()), null);
            var cancelled = rt.turnStore().requestCancel("t", ALICE.id(), "stop", Instant.now().minusSeconds(5));
            assertFalse(log.isTerminal("t"));
            int deleted = jdbc ? rt.turnStore().purgeTerminalBefore(Instant.now(), 1) : worker.purgeExpiredOnce();
            assertEquals(1, deleted);
            bridge.onTurnCancelled(cancelled, null);
            assertTrue(log.streamMetadata("t").isEmpty());
            assertTrue(log.readAfter("t", 0, 100).isEmpty());
            var next = worker.submit(ALICE, FIRST);
            assertTrue(worker.processNextTurnOnce());
            assertEquals(next.executionIncarnation(), log.streamMetadata("t").orElseThrow().incarnation());
            assertEquals(1, log.readAfter("t", 0, 1).get(0).sequenceId());
            assertTrue(log.isTerminal("t"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellationIsBoundToAuthorizedIncarnation(boolean jdbc) {
        try (var rt = runtime(jdbc)) {
            var store = rt.turnStore();
            var clock = new Clock() {
                boolean replace;
                public ZoneId getZone() { return ZoneOffset.UTC; }
                public Clock withZone(ZoneId zone) { return Clock.system(zone); }
                public Instant instant() {
                    Instant now = Instant.now();
                    if (replace) {
                        replace = false;
                        store.requestCancel("t", ALICE.id(), "done", now);
                        assertEquals(1, store.purgeTerminalBefore(now.plusSeconds(1), 1));
                        store.submit(BOB, SessionAccessPolicy.PRINCIPAL_ISOLATED,
                                TurnSubmission.builder("bob-session", "new").turnId("t").build(), null, now);
                    }
                    return now;
                }
            };
            try (var worker = DurableTurnRuntime.builder(rt).autoStart(false).clock(clock).build()) {
                worker.submit(ALICE, FIRST);
                clock.replace = true;
                var error = assertThrows(DurableException.class, () -> worker.cancelTurn(ALICE, "t", "late"));
                assertEquals("TURN_NOT_FOUND", error.errorCode());
                var bob = worker.getTurn(BOB, "t").orElseThrow();
                assertEquals(TurnStatus.QUEUED, bob.status());
                assertFalse(bob.cancelRequested());
            }
        }
    }
}
