package dev.openhusky.agui;

import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.DurableTurnObserver;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.TurnQuotas;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.DurableInfrastructure;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class DurableAgUiDeltaCoalescingTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-coalesce", 32_000, 1_024);
    private static final Principal ALICE = Principal.of("alice", "t1");

    private static final class CountingEventStreamLog implements EventStreamLog {
        private final EventStreamLog delegate;
        final AtomicInteger appendFencedCalls = new AtomicInteger();
        final AtomicInteger revokeWriterCalls = new AtomicInteger();
        final AtomicInteger updateOpenSpansCalls = new AtomicInteger();
        final AtomicInteger markTerminalFencedCalls = new AtomicInteger();
        final AtomicReference<RuntimeException> failNextAppendFenced = new AtomicReference<>();
        final AtomicInteger failUpdateOpenSpansRemaining = new AtomicInteger();
        final AtomicInteger failMarkTerminalFencedRemaining = new AtomicInteger();
        final AtomicReference<java.util.function.Function<String, RuntimeException>> failRevokeForRun = new AtomicReference<>();
        final AtomicReference<java.util.function.Function<AgUiEvent, RuntimeException>> failAfterAppendFenced = new AtomicReference<>();
        final AtomicReference<java.util.function.Function<AgUiEvent, RuntimeException>> failBeforeAppendEvent = new AtomicReference<>();
        final AtomicReference<Runnable> onRevokeWriter = new AtomicReference<>();

        CountingEventStreamLog(EventStreamLog delegate) {
            this.delegate = delegate;
        }

        @Override public WriterClaimResult claimWriterGeneration(String runId, String threadId, long writerGeneration, String incarnation) {
            return delegate.claimWriterGeneration(runId, threadId, writerGeneration, incarnation);
        }
        @Override public boolean revokeWriter(String runId, long writerGeneration, String incarnation) {
            revokeWriterCalls.incrementAndGet();
            Runnable hook = onRevokeWriter.get();
            if (hook != null) {
                hook.run();
            }
            var fn = failRevokeForRun.get();
            if (fn != null) {
                RuntimeException ex = fn.apply(runId);
                if (ex != null) {
                    throw ex;
                }
            }
            return delegate.revokeWriter(runId, writerGeneration, incarnation);
        }
        @Override public long appendFenced(String runId, long writerGeneration, String incarnation, AgUiEvent event, OpenSpansSnapshot openSpans) {
            appendFencedCalls.incrementAndGet();
            var beforeFn = failBeforeAppendEvent.get();
            if (beforeFn != null) {
                RuntimeException ex = beforeFn.apply(event);
                if (ex != null) {
                    throw ex;
                }
            }
            RuntimeException ex = failNextAppendFenced.getAndSet(null);
            if (ex != null) {
                throw ex;
            }
            long seq = delegate.appendFenced(runId, writerGeneration, incarnation, event, openSpans);
            var afterFn = failAfterAppendFenced.get();
            if (afterFn != null) {
                RuntimeException afterEx = afterFn.apply(event);
                if (afterEx != null) {
                    throw afterEx;
                }
            }
            return seq;
        }
        @Override public void updateOpenSpans(String runId, long writerGeneration, OpenSpansSnapshot openSpans) {
            updateOpenSpans(runId, writerGeneration, null, openSpans);
        }
        @Override public void updateOpenSpans(String runId, long writerGeneration, String incarnation, OpenSpansSnapshot openSpans) {
            updateOpenSpansCalls.incrementAndGet();
            int remaining = failUpdateOpenSpansRemaining.get();
            if (remaining > 0 && failUpdateOpenSpansRemaining.compareAndSet(remaining, remaining - 1)) {
                throw new IllegalStateException("simulated updateOpenSpans outage");
            }
            delegate.updateOpenSpans(runId, writerGeneration, incarnation, openSpans);
        }
        @Override public OpenSpansSnapshot loadOpenSpans(String runId) { return delegate.loadOpenSpans(runId); }
        @Override public long writerGeneration(String runId) { return delegate.writerGeneration(runId); }
        @Override public void markTerminalFenced(String runId, long writerGeneration, String incarnation) {
            markTerminalFencedCalls.incrementAndGet();
            int remaining = failMarkTerminalFencedRemaining.get();
            if (remaining > 0 && failMarkTerminalFencedRemaining.compareAndSet(remaining, remaining - 1)) {
                throw new IllegalStateException("simulated markTerminalFenced outage");
            }
            delegate.markTerminalFenced(runId, writerGeneration, incarnation);
        }
        @Override public Optional<StreamMetadata> streamMetadata(String runId) { return delegate.streamMetadata(runId); }
        @Override public long append(String runId, AgUiEvent event) { return delegate.append(runId, event); }
        @Override public List<SequencedEvent> readAfter(String runId, long afterSequenceId, int limit) {
            return delegate.readAfter(runId, afterSequenceId, limit);
        }
        @Override public boolean hasCursor(String runId, long afterSequenceId) { return delegate.hasCursor(runId, afterSequenceId); }
        @Override public boolean isTerminal(String runId) { return delegate.isTerminal(runId); }
        @Override public void markTerminal(String runId) { delegate.markTerminal(runId); }
        @Override public AutoCloseable subscribe(String runId, Consumer<SequencedEvent> listener) {
            return delegate.subscribe(runId, listener);
        }
        @Override public AutoCloseable onTerminal(String runId, Runnable listener) {
            return delegate.onTerminal(runId, listener);
        }
        @Override public void registerRunThread(String runId, String threadId) {
            delegate.registerRunThread(runId, threadId);
        }
        @Override public void registerRunThread(String runId, String threadId, String incarnation) {
            delegate.registerRunThread(runId, threadId, incarnation);
        }
        @Override public Optional<String> threadIdForRun(String runId) { return delegate.threadIdForRun(runId); }
        @Override public Optional<String> activeRunIdForThread(String threadId) {
            return delegate.activeRunIdForThread(threadId);
        }
        @Override public int purgeStaleUnterminated(Instant updatedBefore) {
            return delegate.purgeStaleUnterminated(updatedBefore);
        }
        @Override public void purgeIfIncarnationMatches(String runId, String incarnation) {
            delegate.purgeIfIncarnationMatches(runId, incarnation);
        }
    }

    @Test
    void coalescesTextAndReasoningDeltasAndFlushesImmediatelyOnBoundaries() throws Exception {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());

        Instant now = Instant.now();
        TurnRecord turn = turnStore.submit(ALICE, TurnSubmission.builder("s1", "hi").turnId("t-coalesce").build(),
                TurnQuotas.unlimited(), now);
        DurableOwnership ownership = new DurableOwnership("pod-1", 1L, 1L, turn.executionIncarnation());

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofMillis(80))) {
            assertEquals(Duration.ofMillis(80), bridge.deltaCoalesceWindow());
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(turn, ownership);

            // 1. Consecutive ThinkingDeltas -> flushed synchronously when switching to TextDelta!
            bridge.onTurnEvent(turn, ownership, new AgentEvent.ThinkingDelta("s1", "t-coalesce", "step-", now));
            bridge.onTurnEvent(turn, ownership, new AgentEvent.ThinkingDelta("s1", "t-coalesce", "1 ", now));
            bridge.onTurnEvent(turn, ownership, new AgentEvent.ThinkingDelta("s1", "t-coalesce", "done", now));
            // Only ReasoningStart + ReasoningMessageStart have been appended so far (2 calls)
            assertEquals(2, countingLog.appendFencedCalls.get());

            // Switching to TextDelta closes reasoning -> flushes ReasoningMessageContent("step-1 done"),
            // ReasoningMessageEnd, ReasoningEnd, TextMessageStart, and buffers "hello "
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s1", "t-coalesce", "hello ", now));
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s1", "t-coalesce", "world", now));
            assertEquals(6, countingLog.appendFencedCalls.get());

            // 2. Non-delta TOOL_CALL_START flushes buffered TextMessageContent("hello world") first
            bridge.onTurnEvent(turn, ownership,
                    new AgentEvent.ToolCallStarted("s1", "t-coalesce", "c1", "lookup", "{}", now));
            List<AgUiEvent> events = baseLog.readAfter("t-coalesce", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertEquals(List.of(
                            AgUiEventType.REASONING_START,
                            AgUiEventType.REASONING_MESSAGE_START,
                            AgUiEventType.REASONING_MESSAGE_CONTENT,
                            AgUiEventType.REASONING_MESSAGE_END,
                            AgUiEventType.REASONING_END,
                            AgUiEventType.TEXT_MESSAGE_START,
                            AgUiEventType.TEXT_MESSAGE_CONTENT,
                            AgUiEventType.TEXT_MESSAGE_END,
                            AgUiEventType.TOOL_CALL_START,
                            AgUiEventType.TOOL_CALL_ARGS,
                            AgUiEventType.TOOL_CALL_END),
                    events.stream().map(AgUiEvent::type).toList());
            assertEquals("step-1 done", ((AgUiEvent.ReasoningMessageContent) events.get(2)).delta());
            assertEquals("hello world", ((AgUiEvent.TextMessageContent) events.get(6)).delta());

            // 3. Max chars ceiling (2048) flushes immediately without waiting for timer
            int beforeChars = countingLog.appendFencedCalls.get();
            String chunk1500 = "a".repeat(1500);
            String chunk600 = "b".repeat(600);
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s1", "t-coalesce", chunk1500, now));
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s1", "t-coalesce", chunk600, now));
            // TextMessageStart + flushed TextMessageContent(2100 chars)
            assertEquals(beforeChars + 2, countingLog.appendFencedCalls.get());

            // 4. Timer flush delivers buffered tail after window expires
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s1", "t-coalesce", "tail", now));
            int beforeTimer = countingLog.appendFencedCalls.get();
            Thread.sleep(160);
            assertEquals(beforeTimer + 1, countingLog.appendFencedCalls.get());
        }
    }

    @Test
    void zeroWindowWritesEveryDeltaImmediatelyAndTerminalFlushesPending() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());

        Instant now = Instant.now();
        TurnRecord turn = turnStore.submit(ALICE, TurnSubmission.builder("s2", "hi").turnId("t-zero").build(),
                TurnQuotas.unlimited(), now);
        DurableOwnership ownership = new DurableOwnership("pod-1", 1L, 1L, turn.executionIncarnation());

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ZERO)) {
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(turn, ownership);
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s2", "t-zero", "a", now));
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s2", "t-zero", "b", now));
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s2", "t-zero", "c", now));
            // TextMessageStart + 3 individual TextMessageContent writes
            assertEquals(4, countingLog.appendFencedCalls.get());
        }

        // Now verify onTurnCompleted flushes pending buffered delta synchronously before RUN_FINISHED
        TurnRecord turn2 = turnStore.submit(ALICE, TurnSubmission.builder("s3", "hi").turnId("t-term").build(),
                TurnQuotas.unlimited(), now);
        var claim = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), now).orElseThrow();
        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofSeconds(5))) {
            bridge.onTurnSubmitted(turn2);
            bridge.onTurnAttemptStarted(turn2, claim.ownership());
            bridge.onTurnEvent(turn2, claim.ownership(), new AgentEvent.TextDelta("s3", "t-term", "final-", now));
            bridge.onTurnEvent(turn2, claim.ownership(), new AgentEvent.TextDelta("s3", "t-term", "ok", now));
            TurnRecord done = turnStore.markTerminal("t-term", claim.ownership(), TurnStatus.COMPLETED,
                    claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "final-ok", null, null, now);
            bridge.onTurnCompleted(done, claim.ownership());

            List<AgUiEvent> events = baseLog.readAfter("t-term", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertTrue(events.stream().anyMatch(e -> e instanceof AgUiEvent.TextMessageContent c && "final-ok".equals(c.delta())));
            assertTrue(baseLog.isTerminal("t-term"));
        }
    }

    @Test
    void staleWriteOnFlushSetsFencedOutAndNotifiesObserver() throws Exception {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());

        try (AgentRuntime rt = AgentRuntime.builder()
                .provider((req, sig, listener) -> new ChatResponse(
                        Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()))
                .model(MODEL)
                .sessionStore(sessions)
                .leaseManager(leases)
                .turnStore(turnStore)
                .toolExecutionJournal(new InMemoryToolExecutionJournal(turnStore, sessions))
                .approvalStore(approvals)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt).autoStart(false).build();
             DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.attach(dtr, baseLog, false, Duration.ofMillis(30))) {

            CountDownLatch staleNotified = new CountDownLatch(1);
            dtr.addObserver(new DurableTurnObserver() {
                @Override
                public void onStaleWriterRejected(String turnId) {
                    if ("t-stale".equals(turnId)) {
                        staleNotified.countDown();
                    }
                }
            });

            Instant now = Instant.now();
            TurnRecord turn = dtr.submit(ALICE, TurnSubmission.builder("s-stale", "hi").turnId("t-stale").build());
            DurableOwnership gen1 = new DurableOwnership("pod-1", 1L, 1L, turn.executionIncarnation());
            bridge.onTurnAttemptStarted(turn, gen1);
            bridge.onTurnEvent(turn, gen1, new AgentEvent.TextDelta("s-stale", "t-stale", "buffered-", now));

            // Take over stream on generation 2 BEFORE the 30ms coalesce timer flushes
            baseLog.claimWriterGeneration("t-stale", "s-stale", 2L, turn.executionIncarnation());

            assertTrue(staleNotified.await(2, TimeUnit.SECONDS),
                    "Timer flush hitting StaleStreamWriteException must notify DurableTurnRuntime.notifyStaleWriterRejected");
            assertEquals(1, baseLog.readAfter("t-stale", 0L, 10).size(),
                    "Only TextMessageStart (gen1 before takeover) should be in stream; buffered delta must be rejected");
        }
    }

    @Test
    void purgedTurnRejectsBufferedTextAndNotifiesObserverOnce() {
        var log = new InMemoryEventStreamLog();
        var infra = DurableInfrastructure.inMemory();
        var store = infra.turnStore();
        var rejections = new AtomicInteger();
        try (var runtime = AgentRuntime.builder().infrastructure(infra).model(MODEL)
                .provider((req, sig, listener) -> { throw new AssertionError("Unexpected model call"); })
                .build();
             var worker = DurableTurnRuntime.builder(runtime).autoStart(false).observer(new DurableTurnObserver() {
                 @Override
                 public void onStaleWriterRejected(String turnId) {
                     if ("t-purged".equals(turnId)) rejections.incrementAndGet();
                 }
             }).build();
             var bridge = DurableAgUiStreamBridge.attach(worker, log, false, Duration.ofSeconds(30))) {
            Instant now = Instant.now();
            var turn = worker.submit(ALICE, TurnSubmission.builder("s-purged", "hi").turnId("t-purged").build());
            var claim = store.claimNextRunnable("worker", Duration.ofSeconds(30), null).orElseThrow();
            bridge.onTurnAttemptStarted(claim.turn(), claim.ownership());
            bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta(turn.sessionId(), turn.turnId(), "pending", now));

            var done = store.markTerminal(turn.turnId(), claim.ownership(), TurnStatus.COMPLETED,
                    claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "pending", null, null, null);
            assertEquals(1, store.purgeTerminalTurns(done.completedAt().plusSeconds(1), 1).size());
            bridge.onBeforeTurnOutcomeCommit(turn, claim.ownership());
            bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta(turn.sessionId(), turn.turnId(), "late", now));
            bridge.onTurnAttemptEnded(turn.turnId(), claim.ownership());

            assertEquals(1, rejections.get());
            var events = log.readAfter(turn.turnId(), 0, 10);
            assertEquals(1, events.size());
            assertInstanceOf(AgUiEvent.TextMessageStart.class, events.get(0).event());
            assertFalse(log.loadOpenSpans(turn.turnId()).streamIncomplete());
        }
    }

    @Test
    void staleBufferedDeltaDoesNotBlockAuthoritativeTerminalization() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());

        Instant now = Instant.now();
        TurnRecord turn = turnStore.submit(ALICE, TurnSubmission.builder("s-stale-term", "hi")
                .turnId("t-stale-term").build(), TurnQuotas.unlimited(), now);
        var claim = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), now).orElseThrow();

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                baseLog, turnStore, false, Duration.ofSeconds(5))) {
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(turn, claim.ownership());
            bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta("s-stale-term", "t-stale-term", "stale-chunk", now));

            // Simulate writer generation advance before local terminalization
            baseLog.claimWriterGeneration("t-stale-term", "s-stale-term",
                    claim.ownership().executionGeneration() + 1L, claim.ownership().executionIncarnation());

            TurnRecord done = turnStore.markTerminal("t-stale-term", claim.ownership(), TurnStatus.COMPLETED,
                    claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "done", null, null, now);
            bridge.onTurnCompleted(done, claim.ownership());

            assertTrue(baseLog.isTerminal("t-stale-term"),
                    "Stale local delta flush must not abort authoritative terminalization");
        }
    }

    private static final class CountingTurnStore implements dev.openhusky.core.durable.TurnStore {
        private final dev.openhusky.core.durable.TurnStore delegate;
        final AtomicInteger getTurnCalls = new AtomicInteger();
        final AtomicInteger failGetTurnRemaining = new AtomicInteger();
        final AtomicInteger failOnGetTurnCall = new AtomicInteger(-1);
        final AtomicReference<Boolean> failOnlyFromBridge = new AtomicReference<>(Boolean.FALSE);
        final AtomicReference<Consumer<TurnRecord>> onMarkTerminalCommitted = new AtomicReference<>();

        CountingTurnStore(dev.openhusky.core.durable.TurnStore delegate) {
            this.delegate = delegate;
        }

        @Override public Optional<TurnRecord> getTurn(String turnId) {
            int callNo = getTurnCalls.incrementAndGet();
            if (failOnGetTurnCall.compareAndSet(callNo, -1)) {
                throw new IllegalStateException("targeted transient turnStore failure");
            }
            boolean matchCaller = !Boolean.TRUE.equals(failOnlyFromBridge.get())
                    || java.util.Arrays.stream(Thread.currentThread().getStackTrace())
                            .anyMatch(f -> f.getClassName().endsWith("DurableAgUiStreamBridge"));
            if (matchCaller) {
                int remaining = failGetTurnRemaining.get();
                if (remaining > 0 && failGetTurnRemaining.compareAndSet(remaining, remaining - 1)) {
                    throw new IllegalStateException("transient turnStore failure");
                }
            }
            return delegate.getTurn(turnId);
        }
        @Override public TurnRecord submit(Principal principal, dev.openhusky.core.runtime.SessionAccessPolicy accessPolicy,
                                           TurnSubmission submission, TurnQuotas quotas, Instant nowOverride) {
            return delegate.submit(principal, accessPolicy, submission, quotas, nowOverride);
        }
        @Override public List<TurnRecord> listTurnsBySession(String sessionId, int limit) {
            return delegate.listTurnsBySession(sessionId, limit);
        }
        @Override public Optional<TurnRecord> findActiveTurn(String sessionId) { return delegate.findActiveTurn(sessionId); }
        @Override public Optional<Principal> getSessionOwner(String sessionId) { return delegate.getSessionOwner(sessionId); }
        @Override public Optional<dev.openhusky.core.durable.ClaimedTurn> claimNextRunnable(String ownerInstanceId, Duration leaseTtl, Instant nowOverride) {
            return delegate.claimNextRunnable(ownerInstanceId, leaseTtl, nowOverride);
        }
        @Override public boolean renewHeartbeat(String turnId, DurableOwnership ownership, Duration leaseTtl, Instant nowOverride) {
            return delegate.renewHeartbeat(turnId, ownership, leaseTtl, nowOverride);
        }
        @Override public TurnRecord updateCheckpoint(String turnId, DurableOwnership ownership,
                                                     dev.openhusky.core.durable.ContinuationCheckpoint checkpoint, Instant nowOverride) {
            return delegate.updateCheckpoint(turnId, ownership, checkpoint, nowOverride);
        }
        @Override public TurnRecord suspend(String turnId, DurableOwnership ownership, TurnStatus suspendedStatus,
                                            dev.openhusky.core.durable.ContinuationCheckpoint checkpoint, Instant nowOverride) {
            return delegate.suspend(turnId, ownership, suspendedStatus, checkpoint, nowOverride);
        }
        @Override public TurnRecord yieldForShutdown(String turnId, DurableOwnership ownership,
                                                     dev.openhusky.core.durable.ContinuationCheckpoint checkpoint, Duration retryDelay, Instant nowOverride) {
            return delegate.yieldForShutdown(turnId, ownership, checkpoint, retryDelay, nowOverride);
        }
        @Override public TurnRecord requeueForRetry(String turnId, DurableOwnership ownership,
                                                    dev.openhusky.core.durable.ContinuationCheckpoint checkpoint, Duration backoffDelay,
                                                    String errorCode, String errorMessage, Instant nowOverride) {
            return delegate.requeueForRetry(turnId, ownership, checkpoint, backoffDelay, errorCode, errorMessage, nowOverride);
        }
        @Override public TurnRecord markTerminal(String turnId, DurableOwnership ownership, TurnStatus terminalStatus,
                                                 dev.openhusky.core.durable.ContinuationCheckpoint checkpoint,
                                                 RunTerminationReason terminationReason, String finalOutputText,
                                                 String errorCode, String errorMessage, Instant nowOverride) {
            TurnRecord committed = delegate.markTerminal(turnId, ownership, terminalStatus, checkpoint,
                    terminationReason, finalOutputText, errorCode, errorMessage, nowOverride);
            Consumer<TurnRecord> hook = onMarkTerminalCommitted.get();
            if (hook != null) {
                hook.accept(committed);
            }
            return committed;
        }
        @Override public TurnRecord quarantineSessionAndFailTurn(String turnId, DurableOwnership ownership,
                                                                   String quarantineReason, String errorCode,
                                                                   String errorMessage, Instant nowOverride) {
            return delegate.quarantineSessionAndFailTurn(turnId, ownership, quarantineReason, errorCode, errorMessage, nowOverride);
        }
        @Override public List<TurnRecord> reclaimStaleRunning(int maxBatchSize, Duration retryBackoff, Instant nowOverride) {
            return delegate.reclaimStaleRunning(maxBatchSize, retryBackoff, nowOverride);
        }
        @Override public TurnRecord requestCancel(String turnId, String expectedIncarnation, String actorPrincipalId,
                                                  String reason, Instant nowOverride) {
            return delegate.requestCancel(turnId, expectedIncarnation, actorPrincipalId, reason, nowOverride);
        }
        @Override public TurnRecord recordApprovalAndResume(String turnId, String expectedIncarnation, String approvalId,
                                                            dev.openhusky.core.policy.ApprovalDecision decision,
                                                            String actorPrincipalId, String policyFingerprint, Instant nowOverride) {
            return delegate.recordApprovalAndResume(turnId, expectedIncarnation, approvalId, decision,
                    actorPrincipalId, policyFingerprint, nowOverride);
        }
        @Override public boolean isDurableMode(String sessionId) { return delegate.isDurableMode(sessionId); }
        @Override public boolean isQuarantined(String sessionId) { return delegate.isQuarantined(sessionId); }
        @Override public Optional<String> getQuarantineReason(String sessionId) { return delegate.getQuarantineReason(sessionId); }
        @Override public List<dev.openhusky.core.durable.TurnStore.PurgedTurn> purgeTerminalTurns(Instant cutoff, int maxBatchSize) {
            return delegate.purgeTerminalTurns(cutoff, maxBatchSize);
        }
    }

    @Test
    void transientIsCurrentTurnFailurePreservesPendingDeltaAndRetriesCleanly() throws Exception {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore rawStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        CountingTurnStore turnStore = new CountingTurnStore(rawStore);

        Instant now = Instant.now();
        TurnRecord turn = rawStore.submit(ALICE, TurnSubmission.builder("s-retry", "hi")
                .turnId("t-retry").build(), TurnQuotas.unlimited(), now);
        DurableOwnership ownership = new DurableOwnership("pod-1", 1L, 1L, turn.executionIncarnation());

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofMillis(40))) {
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(turn, ownership);

            // First TextDelta emits TextMessageStart immediately and buffers "x"
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s-retry", "t-retry", "x", now));
            // Inject transient pre-write failure on next getTurn() during frame-limit flush
            turnStore.failGetTurnRemaining.set(1);

            for (int i = 1; i < 16; i++) {
                if (i == 15) {
                    assertThrows(IllegalStateException.class, () ->
                            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s-retry", "t-retry", "x", now)));
                } else {
                    bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s-retry", "t-retry", "x", now));
                }
            }

            // Nothing beyond TextMessageStart should have been written yet
            assertEquals(1, countingLog.appendFencedCalls.get());

            // Subsequent delta queues behind active pre-write backoff; timer retry flushes full preserved buffer + "tail"
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s-retry", "t-retry", "tail", now));
            long deadline = System.currentTimeMillis() + 2_000L;
            List<AgUiEvent.TextMessageContent> contents = List.of();
            while (System.currentTimeMillis() < deadline) {
                contents = baseLog.readAfter("t-retry", 0L, 50).stream()
                        .map(EventStreamLog.SequencedEvent::event)
                        .filter(AgUiEvent.TextMessageContent.class::isInstance)
                        .map(AgUiEvent.TextMessageContent.class::cast)
                        .toList();
                if (!contents.isEmpty()) {
                    break;
                }
                Thread.sleep(15);
            }
            assertEquals(1, contents.size());
            assertEquals("xxxxxxxxxxxxxxxxtail", contents.get(0).delta());
        }
    }

    @Test
    void timerFlushReschedulesAfterTransientIsCurrentTurnFailure() throws Exception {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore rawStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        CountingTurnStore turnStore = new CountingTurnStore(rawStore);

        Instant now = Instant.now();
        TurnRecord turn = rawStore.submit(ALICE, TurnSubmission.builder("s-timer-retry", "hi")
                .turnId("t-timer-retry").build(), TurnQuotas.unlimited(), now);
        DurableOwnership ownership = new DurableOwnership("pod-1", 1L, 1L, turn.executionIncarnation());

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofMillis(40))) {
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(turn, ownership);
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s-timer-retry", "t-timer-retry", "buffered-ok", now));

            turnStore.failGetTurnRemaining.set(1);

            long deadline = System.currentTimeMillis() + 2_000L;
            List<AgUiEvent.TextMessageContent> contents = List.of();
            while (System.currentTimeMillis() < deadline) {
                contents = baseLog.readAfter("t-timer-retry", 0L, 20).stream()
                        .map(EventStreamLog.SequencedEvent::event)
                        .filter(AgUiEvent.TextMessageContent.class::isInstance)
                        .map(AgUiEvent.TextMessageContent.class::cast)
                        .toList();
                if (!contents.isEmpty()) {
                    break;
                }
                Thread.sleep(20);
            }
            assertEquals(1, contents.size(), "Timer retry must deliver preserved delta after transient getTurn failure");
            assertEquals("buffered-ok", contents.get(0).delta());
        }
    }

    @Test
    void ambiguousAppendFencedFailureFencesOutWithoutRetryingDuplicateText() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());

        Instant now = Instant.now();
        TurnRecord turn = turnStore.submit(ALICE, TurnSubmission.builder("s-ambig", "hi")
                .turnId("t-ambig").build(), TurnQuotas.unlimited(), now);
        DurableOwnership ownership = new DurableOwnership("pod-1", 1L, 1L, turn.executionIncarnation());

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofSeconds(5))) {
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(turn, ownership);
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s-ambig", "t-ambig", "part-1", now));

            int beforeAmbig = countingLog.appendFencedCalls.get();
            countingLog.failNextAppendFenced.set(new IllegalStateException("ambiguous commit outcome"));
            assertThrows(IllegalStateException.class, () -> bridge.onTurnEvent(turn, ownership,
                    new AgentEvent.ToolCallStarted("s-ambig", "t-ambig", "c1", "lookup", "{}", now)));
            assertEquals(beforeAmbig + 1, countingLog.appendFencedCalls.get());

            // Subsequent deltas and boundary events must be dropped (fencedOut), never retrying part-1
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s-ambig", "t-ambig", "part-2", now));
            bridge.onTurnEvent(turn, ownership,
                    new AgentEvent.ToolCallStarted("s-ambig", "t-ambig", "c2", "other", "{}", now));
            assertEquals(beforeAmbig + 1, countingLog.appendFencedCalls.get());
        }
    }

    @Test
    void onTurnAttemptEndedRevokesWriterEvenWhenFlushThrowsNonStaleRuntimeException() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());

        Instant now = Instant.now();
        TurnRecord turn = turnStore.submit(ALICE, TurnSubmission.builder("s-end-revoke", "hi")
                .turnId("t-end-revoke").build(), TurnQuotas.unlimited(), now);
        DurableOwnership ownership = new DurableOwnership("pod-1", 1L, 1L, turn.executionIncarnation());

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofSeconds(5))) {
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(turn, ownership);
            bridge.onTurnEvent(turn, ownership, new AgentEvent.TextDelta("s-end-revoke", "t-end-revoke", "flush-boom", now));

            countingLog.failNextAppendFenced.set(new IllegalStateException("db write boom"));
            assertThrows(IllegalStateException.class, () -> bridge.onTurnAttemptEnded("t-end-revoke", ownership));

            assertEquals(1, countingLog.revokeWriterCalls.get(),
                    "onTurnAttemptEnded must revoke writer even when flushPendingLocked throws");
            assertThrows(StaleStreamWriteException.class, () -> baseLog.appendFenced(
                    "t-end-revoke", 1L, turn.executionIncarnation(),
                    new AgUiEvent.TextMessageContent("m", "late", 0L, Map.of()),
                    EventStreamLog.OpenSpansSnapshot.EMPTY));
        }
    }

    @Test
    void closeMarksUnflushedTextIncompleteBeforeRemoteReconciliation() {
        var log = new InMemoryEventStreamLog();
        var workerLog = new CountingEventStreamLog(log);
        var store = new InMemoryTurnStore();
        var workerStore = new CountingTurnStore(store);
        var turn = store.submit(ALICE, TurnSubmission.text("s-close", "hi"), TurnQuotas.unlimited(), null);
        var claim = store.claimNextRunnable("worker", Duration.ofSeconds(30), null).orElseThrow();
        var markerAtRevoke = new AtomicReference<Boolean>();
        workerLog.onRevokeWriter.set(() -> markerAtRevoke.set(log.loadOpenSpans(turn.turnId()).streamIncomplete()));

        try (var bridge = DurableAgUiStreamBridge.create(workerLog, workerStore, false, Duration.ofSeconds(30))) {
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(claim.turn(), claim.ownership());
            bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta(turn.sessionId(), turn.turnId(), "tail", Instant.now()));
            workerStore.failGetTurnRemaining.set(1);
        }

        assertEquals(1, workerLog.revokeWriterCalls.get());
        assertEquals(Boolean.TRUE, markerAtRevoke.get());
        var done = store.markTerminal(turn.turnId(), claim.ownership(), TurnStatus.COMPLETED,
                claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "tail", null, null, null);
        try (var api = DurableAgUiStreamBridge.create(log, store, false)) {
            api.reconcileTerminal(done);
        }
        assertTrue(log.isTerminal(turn.turnId()));
        var events = log.readAfter(turn.turnId(), 0, 10).stream().map(EventStreamLog.SequencedEvent::event).toList();
        assertFalse(events.stream().anyMatch(AgUiEvent.RunFinished.class::isInstance));
        assertEquals("STREAM_INCOMPLETE", assertInstanceOf(AgUiEvent.RunError.class, events.get(events.size() - 1)).code());
    }

    @Test
    void closeCleansUpRemainingAttemptsAndShutsDownExecutorsWhenRevokeWriterThrows() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());

        Instant now = Instant.now();
        TurnRecord t1 = turnStore.submit(ALICE, TurnSubmission.builder("s-c1", "hi").turnId("t-close-1").build(),
                TurnQuotas.unlimited(), now);
        TurnRecord t2 = turnStore.submit(ALICE, TurnSubmission.builder("s-c2", "hi").turnId("t-close-2").build(),
                TurnQuotas.unlimited(), now);
        DurableOwnership o1 = new DurableOwnership("pod-1", 1L, 1L, t1.executionIncarnation());
        DurableOwnership o2 = new DurableOwnership("pod-1", 1L, 1L, t2.executionIncarnation());

        DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofSeconds(5));
        bridge.onTurnSubmitted(t1);
        bridge.onTurnAttemptStarted(t1, o1);
        bridge.onTurnSubmitted(t2);
        bridge.onTurnAttemptStarted(t2, o2);

        countingLog.failRevokeForRun.set(runId -> "t-close-1".equals(runId)
                ? new IllegalStateException("revoke boom")
                : null);

        assertDoesNotThrow(bridge::close);
        assertEquals(2, countingLog.revokeWriterCalls.get(),
                "close() must attempt revokeWriter for every active attempt even if one fails");
        assertFalse(bridge.ownsRunId("t-close-1"));
        assertFalse(bridge.ownsRunId("t-close-2"));
        assertThrows(StaleStreamWriteException.class, () -> baseLog.appendFenced(
                "t-close-2", 1L, t2.executionIncarnation(),
                new AgUiEvent.TextMessageContent("m", "late", 0L, Map.of()),
                EventStreamLog.OpenSpansSnapshot.EMPTY));
    }

    @Test
    void getTurnQueryCountsZeroWhileBufferingOneOnFlushAndOnePerFrameWhenZeroWindow() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore rawStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        CountingTurnStore turnStore = new CountingTurnStore(rawStore);

        Instant now = Instant.now();
        TurnRecord tBuf = rawStore.submit(ALICE, TurnSubmission.builder("s-q1", "hi").turnId("t-q1").build(),
                TurnQuotas.unlimited(), now);
        DurableOwnership oBuf = new DurableOwnership("pod-1", 1L, 1L, tBuf.executionIncarnation());

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofSeconds(5))) {
            bridge.onTurnSubmitted(tBuf);
            bridge.onTurnAttemptStarted(tBuf, oBuf);

            // First delta emits TextMessageStart (1 getTurn) + buffers "d0" (0 getTurn)
            turnStore.getTurnCalls.set(0);
            bridge.onTurnEvent(tBuf, oBuf, new AgentEvent.TextDelta("s-q1", "t-q1", "d0", now));
            assertEquals(1, turnStore.getTurnCalls.get());

            // Next 10 deltas are purely buffered -> ZERO getTurn() queries!
            turnStore.getTurnCalls.set(0);
            for (int i = 1; i <= 10; i++) {
                bridge.onTurnEvent(tBuf, oBuf, new AgentEvent.TextDelta("s-q1", "t-q1", "d" + i, now));
            }
            assertEquals(0, turnStore.getTurnCalls.get(), "Buffering deltas must perform 0 getTurn() queries");

            // Flushing pending deltas via attempt end performs exactly 1 getTurn() query
            turnStore.getTurnCalls.set(0);
            bridge.onTurnAttemptEnded("t-q1", oBuf);
            assertEquals(1, turnStore.getTurnCalls.get(), "Flushing coalesced delta must perform exactly 1 getTurn() query");
        }

        TurnRecord tZero = rawStore.submit(ALICE, TurnSubmission.builder("s-q2", "hi").turnId("t-q2").build(),
                TurnQuotas.unlimited(), now);
        DurableOwnership oZero = new DurableOwnership("pod-1", 1L, 1L, tZero.executionIncarnation());

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ZERO)) {
            bridge.onTurnSubmitted(tZero);
            bridge.onTurnAttemptStarted(tZero, oZero);

            turnStore.getTurnCalls.set(0);
            // Emits TextMessageStart + TextMessageContent = 2 frames -> at most 1 getTurn() per frame (2 total)
            bridge.onTurnEvent(tZero, oZero, new AgentEvent.TextDelta("s-q2", "t-q2", "a", now));
            assertEquals(2, turnStore.getTurnCalls.get());

            turnStore.getTurnCalls.set(0);
            bridge.onTurnEvent(tZero, oZero, new AgentEvent.TextDelta("s-q2", "t-q2", "b", now));
            bridge.onTurnEvent(tZero, oZero, new AgentEvent.TextDelta("s-q2", "t-q2", "c", now));
            assertEquals(2, turnStore.getTurnCalls.get(), "Duration.ZERO must perform at most 1 getTurn() per frame");
        }
    }

    @Test
    void thinkingToTextSwitchPreWriteFailurePreservesMappedEventsAndSpans() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore rawStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        CountingTurnStore turnStore = new CountingTurnStore(rawStore);

        Instant now = Instant.now();
        TurnRecord turn = rawStore.submit(ALICE, TurnSubmission.builder("s-think-text", "hi")
                .turnId("t-think-text").build(), TurnQuotas.unlimited(), now);
        var claim = rawStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), now).orElseThrow();

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofSeconds(5))) {
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(turn, claim.ownership());

            bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.ThinkingDelta("s-think-text", "t-think-text", "think", now));
            assertEquals(2, countingLog.appendFencedCalls.get());

            // Fail getTurn() right when Thinking -> Text switch tries to flush ReasoningMessageContent("think")
            turnStore.failGetTurnRemaining.set(1);
            assertThrows(IllegalStateException.class, () -> bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta("s-think-text", "t-think-text", "hello ", now)));

            // Recovery: next TextDelta merges with "hello " and drains all preserved reasoning + text start frames
            bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta("s-think-text", "t-think-text", "world", now));

            TurnRecord done = rawStore.markTerminal("t-think-text", claim.ownership(), TurnStatus.COMPLETED,
                    claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "hello world", null, null, now);
            bridge.onTurnCompleted(done, claim.ownership());

            List<AgUiEvent> events = baseLog.readAfter("t-think-text", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertEquals(List.of(
                            AgUiEventType.REASONING_START,
                            AgUiEventType.REASONING_MESSAGE_START,
                            AgUiEventType.REASONING_MESSAGE_CONTENT,
                            AgUiEventType.REASONING_MESSAGE_END,
                            AgUiEventType.REASONING_END,
                            AgUiEventType.TEXT_MESSAGE_START,
                            AgUiEventType.TEXT_MESSAGE_CONTENT,
                            AgUiEventType.TEXT_MESSAGE_END,
                            AgUiEventType.RUN_FINISHED),
                    events.stream().map(AgUiEvent::type).toList());
            assertEquals("think", ((AgUiEvent.ReasoningMessageContent) events.get(2)).delta());
            assertEquals("hello world", ((AgUiEvent.TextMessageContent) events.get(6)).delta());
            assertTrue(baseLog.isTerminal("t-think-text"));
        }
    }

    @Test
    void textToToolCallSwitchPreWriteFailurePreservesFullTextAndOrder() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore rawStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        CountingTurnStore turnStore = new CountingTurnStore(rawStore);

        Instant now = Instant.now();
        TurnRecord turn = rawStore.submit(ALICE, TurnSubmission.builder("s-text-tool", "hi")
                .turnId("t-text-tool").build(), TurnQuotas.unlimited(), now);
        var claim = rawStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), now).orElseThrow();

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofSeconds(5))) {
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(turn, claim.ownership());

            bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta("s-text-tool", "t-text-tool", "calling...", now));
            assertEquals(1, countingLog.appendFencedCalls.get());

            // Fail getTurn() during Text -> ToolCall switch
            turnStore.failGetTurnRemaining.set(1);
            assertThrows(IllegalStateException.class, () -> bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.ToolCallStarted("s-text-tool", "t-text-tool", "c1", "lookup", "{}", now)));

            // Recovery: ToolCallFinished drains all preserved frames in exact FIFO order
            bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.ToolCallFinished("s-text-tool", "t-text-tool", "c1", "lookup", "ok", false, 5L,
                            Map.of(), 0L, 5L, false, now));

            TurnRecord done = rawStore.markTerminal("t-text-tool", claim.ownership(), TurnStatus.COMPLETED,
                    claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "done", null, null, now);
            bridge.onTurnCompleted(done, claim.ownership());

            List<AgUiEvent> events = baseLog.readAfter("t-text-tool", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertEquals(List.of(
                            AgUiEventType.TEXT_MESSAGE_START,
                            AgUiEventType.TEXT_MESSAGE_CONTENT,
                            AgUiEventType.TEXT_MESSAGE_END,
                            AgUiEventType.TOOL_CALL_START,
                            AgUiEventType.TOOL_CALL_ARGS,
                            AgUiEventType.TOOL_CALL_END,
                            AgUiEventType.TOOL_CALL_RESULT,
                            AgUiEventType.RUN_FINISHED),
                    events.stream().map(AgUiEvent::type).toList());
            assertEquals("calling...", ((AgUiEvent.TextMessageContent) events.get(1)).delta());
            assertTrue(baseLog.isTerminal("t-text-tool"));
        }
    }

    @Test
    void ambiguousAppendFencedFailureMarksStreamIncompleteWithoutRunFinished() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());

        Instant now = Instant.now();
        TurnRecord turn = turnStore.submit(ALICE, TurnSubmission.builder("s-incomplete", "hi")
                .turnId("t-incomplete").build(), TurnQuotas.unlimited(), now);
        var claim = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), now).orElseThrow();

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofSeconds(5))) {
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(turn, claim.ownership());
            bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta("s-incomplete", "t-incomplete", "part-1", now));

            countingLog.failNextAppendFenced.set(new IllegalStateException("ambiguous commit outcome"));
            assertThrows(IllegalStateException.class, () -> bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.ToolCallStarted("s-incomplete", "t-incomplete", "c1", "lookup", "{}", now)));

            TurnRecord done = turnStore.markTerminal("t-incomplete", claim.ownership(), TurnStatus.COMPLETED,
                    claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "authoritative output", null, null, now);
            bridge.onTurnCompleted(done, claim.ownership());

            assertTrue(baseLog.isTerminal("t-incomplete"), "Corrupted stream must still be marked terminal");
            assertEquals(TurnStatus.COMPLETED, turnStore.getTurn("t-incomplete").orElseThrow().status(),
                    "Authoritative TurnRecord must remain COMPLETED");

            List<AgUiEvent> events = baseLog.readAfter("t-incomplete", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertFalse(events.stream().anyMatch(AgUiEvent.RunFinished.class::isInstance),
                    "Corrupted stream must not emit RUN_FINISHED(success)");

            AgUiEvent.Custom custom = events.stream()
                    .filter(AgUiEvent.Custom.class::isInstance)
                    .map(AgUiEvent.Custom.class::cast)
                    .filter(c -> "openhusky:stream_incomplete".equals(c.name()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Missing openhusky:stream_incomplete custom event"));
            @SuppressWarnings("unchecked")
            Map<String, Object> customValue = (Map<String, Object>) custom.value();
            assertEquals("STREAM_WRITE_FAILED", customValue.get("reason"));
            assertEquals(Boolean.TRUE, customValue.get("resyncFromSession"));
            assertEquals("COMPLETED", customValue.get("turnStatus"));

            AgUiEvent.RunError error = events.stream()
                    .filter(AgUiEvent.RunError.class::isInstance)
                    .map(AgUiEvent.RunError.class::cast)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Missing STREAM_INCOMPLETE RunError"));
            assertEquals("STREAM_INCOMPLETE", error.code());
            assertEquals(Boolean.TRUE, error.metadata().get("resyncFromSession"));
            assertEquals("COMPLETED", error.metadata().get("turnStatus"));
        }
    }

    @Test
    void terminalCallbackPreWriteTransientFailurePreservesPendingDeltaForRetry() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore rawStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        CountingTurnStore turnStore = new CountingTurnStore(rawStore);

        Instant now = Instant.now();
        TurnRecord turn = rawStore.submit(ALICE, TurnSubmission.builder("s-term-retry", "hi")
                .turnId("t-term-retry").build(), TurnQuotas.unlimited(), now);
        var claim = rawStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), now).orElseThrow();

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofSeconds(5))) {
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(turn, claim.ownership());
            bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta("s-term-retry", "t-term-retry", "final-", now));
            bridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta("s-term-retry", "t-term-retry", "preserved", now));

            TurnRecord done = rawStore.markTerminal("t-term-retry", claim.ownership(), TurnStatus.COMPLETED,
                    claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "final-preserved", null, null, now);

            // Fail the 2nd getTurn() call inside onTurnCompleted -> finishTerminalStream -> flushAllPendingLocked
            turnStore.failOnGetTurnCall.set(turnStore.getTurnCalls.get() + 2);
            assertThrows(IllegalStateException.class, () -> bridge.onTurnCompleted(done, claim.ownership()));

            assertFalse(baseLog.isTerminal("t-term-retry"));
            assertTrue(baseLog.readAfter("t-term-retry", 0L, 50).stream()
                    .noneMatch(se -> se.event() instanceof AgUiEvent.TextMessageContent));

            // Subsequent reconcileTerminal flushes the preserved pending delta cleanly
            bridge.reconcileTerminal(done);

            List<AgUiEvent> events = baseLog.readAfter("t-term-retry", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertEquals(List.of(
                            AgUiEventType.TEXT_MESSAGE_START,
                            AgUiEventType.TEXT_MESSAGE_CONTENT,
                            AgUiEventType.TEXT_MESSAGE_END,
                            AgUiEventType.RUN_FINISHED),
                    events.stream().map(AgUiEvent::type).toList());
            assertEquals("final-preserved", ((AgUiEvent.TextMessageContent) events.get(1)).delta());
            assertTrue(baseLog.isTerminal("t-term-retry"));
        }
    }

    @Test
    void scenarioACrossPodApiPodSeesPersistedStreamIncompleteMarkerAndNeverEmitsRunFinished() throws Exception {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog workerLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());

        Instant now = Instant.now();
        TurnRecord turn = turnStore.submit(ALICE, TurnSubmission.builder("s-scen-a", "hi")
                .turnId("t-scen-a").build(), TurnQuotas.unlimited(), now);
        var claim = turnStore.claimNextRunnable("worker-1", Duration.ofSeconds(30), now).orElseThrow();

        try (DurableAgUiStreamBridge workerBridge = DurableAgUiStreamBridge.create(
                workerLog, turnStore, false, Duration.ofSeconds(5));
             DurableAgUiStreamBridge apiPodBridge = DurableAgUiStreamBridge.create(
                     baseLog, turnStore, false, Duration.ofSeconds(5))) {

            workerBridge.onTurnSubmitted(turn);
            workerBridge.onTurnAttemptStarted(turn, claim.ownership());
            workerBridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta("s-scen-a", "t-scen-a", "part-1", now));

            // Fail appendFenced and transiently fail the immediate updateOpenSpans persistence
            workerLog.failNextAppendFenced.set(new IllegalStateException("ambiguous write failure"));
            workerLog.failUpdateOpenSpansRemaining.set(1);
            assertThrows(IllegalStateException.class, () -> workerBridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.ToolCallStarted("s-scen-a", "t-scen-a", "c1", "lookup", "{}", now)));
            assertFalse(baseLog.loadOpenSpans("t-scen-a").streamIncomplete(),
                    "First updateOpenSpans failed transiently");

            // Wait past the 100ms incomplete-marker retry throttle; subsequent onTurnEvent retries persisting marker
            Thread.sleep(120);
            workerBridge.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta("s-scen-a", "t-scen-a", "part-2", now));
            assertTrue(baseLog.loadOpenSpans("t-scen-a").streamIncomplete(),
                    "streamIncomplete marker must be persisted once DB recovers while turn is active");

            // Remote API pod (separate bridge with zero local state) wins reconcileTerminal race BEFORE worker
            TurnRecord done = turnStore.markTerminal("t-scen-a", claim.ownership(), TurnStatus.COMPLETED,
                    claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "ok", null, null, now);
            apiPodBridge.reconcileTerminal(done);

            assertTrue(baseLog.isTerminal("t-scen-a"));
            List<AgUiEvent> events = baseLog.readAfter("t-scen-a", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertFalse(events.stream().anyMatch(AgUiEvent.RunFinished.class::isInstance),
                    "API pod must never emit RUN_FINISHED(success) when streamIncomplete is persisted");
            assertTrue(events.stream().anyMatch(e -> e instanceof AgUiEvent.Custom c
                    && "openhusky:stream_incomplete".equals(c.name())));
            assertTrue(events.stream().anyMatch(e -> e instanceof AgUiEvent.RunError err
                    && "STREAM_INCOMPLETE".equals(err.code())));
        }
    }

    @Test
    void scenarioBApprovalSuspendResumeInheritsStreamIncompleteOnAttempt2AndNeverEmitsRunFinished() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog workerLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());

        Instant now = Instant.now();
        TurnRecord turn = turnStore.submit(ALICE, TurnSubmission.builder("s-scen-b", "hi")
                .turnId("t-scen-b").build(), TurnQuotas.unlimited(), now);
        var claim1 = turnStore.claimNextRunnable("worker-1", Duration.ofSeconds(30), now).orElseThrow();

        try (DurableAgUiStreamBridge bridge1 = DurableAgUiStreamBridge.create(
                workerLog, turnStore, false, Duration.ofSeconds(5));
             DurableAgUiStreamBridge bridge2 = DurableAgUiStreamBridge.create(
                     baseLog, turnStore, false, Duration.ofSeconds(5))) {

            bridge1.onTurnSubmitted(turn);
            bridge1.onTurnAttemptStarted(turn, claim1.ownership());
            bridge1.onTurnEvent(turn, claim1.ownership(),
                    new AgentEvent.TextDelta("s-scen-b", "t-scen-b", "before-approval", now));

            // Attempt 1 hits ambiguous write failure AND immediate persist fails transiently
            workerLog.failNextAppendFenced.set(new IllegalStateException("ambiguous write failure"));
            workerLog.failUpdateOpenSpansRemaining.set(1);
            assertThrows(IllegalStateException.class, () -> bridge1.onTurnEvent(turn, claim1.ownership(),
                    new AgentEvent.ToolCallStarted("s-scen-b", "t-scen-b", "c1", "danger", "{}", now)));

            // Suspend waiting for approval: pauseAttemptWithoutTerminal persists streamIncomplete BEFORE revokeWriter
            var approvalCheckpoint = claim1.turn().checkpoint().toBuilder()
                    .activeApprovalId("apr-1")
                    .build();
            TurnRecord suspended = turnStore.suspend("t-scen-b", claim1.ownership(),
                    TurnStatus.SUSPENDED_WAITING_APPROVAL, approvalCheckpoint, now);
            bridge1.onTurnSuspendedWaitingApproval(suspended, claim1.ownership());
            assertTrue(baseLog.loadOpenSpans("t-scen-b").streamIncomplete(),
                    "pauseAttemptWithoutTerminal must persist streamIncomplete before revoking writer");

            // Simulate approval resume on Attempt 2 (new generation on a separate bridge)
            TurnRecord resumed = turnStore.recordApprovalAndResume("t-scen-b", turn.executionIncarnation(),
                    "apr-1", dev.openhusky.core.policy.ApprovalDecision.approveOnce(), "alice", "fp-1", now);
            var claim2 = turnStore.claimNextRunnable("worker-2", Duration.ofSeconds(30), now).orElseThrow();
            assertTrue(claim2.ownership().executionGeneration() > claim1.ownership().executionGeneration());

            bridge2.onTurnAttemptStarted(resumed, claim2.ownership());
            // Attempt 2 emits tool result & text delta -> MUST keep streamIncomplete=true in open_spans_json
            bridge2.onTurnEvent(claim2.turn(), claim2.ownership(),
                    new AgentEvent.TextDelta("s-scen-b", "t-scen-b", "after-approval", now));
            assertTrue(baseLog.loadOpenSpans("t-scen-b").streamIncomplete(),
                    "Attempt 2 must preserve streamIncomplete=true across subsequent writes");

            TurnRecord done = turnStore.markTerminal("t-scen-b", claim2.ownership(), TurnStatus.COMPLETED,
                    claim2.turn().checkpoint(), RunTerminationReason.COMPLETED, "completed", null, null, now);
            bridge2.onTurnCompleted(done, claim2.ownership());

            assertTrue(baseLog.isTerminal("t-scen-b"));
            List<AgUiEvent> events = baseLog.readAfter("t-scen-b", 0L, 100).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertFalse(events.stream().anyMatch(AgUiEvent.RunFinished.class::isInstance),
                    "Attempt 2 completion must emit STREAM_INCOMPLETE, never RUN_FINISHED(success)");
            assertTrue(events.stream().anyMatch(e -> e instanceof AgUiEvent.Custom c
                    && "openhusky:stream_incomplete".equals(c.name())));
            assertTrue(events.stream().anyMatch(e -> e instanceof AgUiEvent.RunError err
                    && "STREAM_INCOMPLETE".equals(err.code())));
        }
    }

    @Test
    void scenarioCAlreadyPersistedStreamIncompleteTerminalizationSkipsContradictoryRunFinished() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog flakyLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());

        Instant now = Instant.now();
        TurnRecord turn = turnStore.submit(ALICE, TurnSubmission.builder("s-scen-c", "hi")
                .turnId("t-scen-c").build(), TurnQuotas.unlimited(), now);
        var claim = turnStore.claimNextRunnable("worker-1", Duration.ofSeconds(30), now).orElseThrow();

        try (DurableAgUiStreamBridge bridge1 = DurableAgUiStreamBridge.create(
                flakyLog, turnStore, false, Duration.ofSeconds(5));
             DurableAgUiStreamBridge bridge2 = DurableAgUiStreamBridge.create(
                     baseLog, turnStore, false, Duration.ofSeconds(5))) {

            bridge1.onTurnSubmitted(turn);
            bridge1.onTurnAttemptStarted(turn, claim.ownership());
            bridge1.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta("s-scen-c", "t-scen-c", "partial", now));

            flakyLog.failNextAppendFenced.set(new IllegalStateException("ambiguous write"));
            assertThrows(IllegalStateException.class, () -> bridge1.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.ToolCallStarted("s-scen-c", "t-scen-c", "c1", "tool", "{}", now)));

            TurnRecord done = turnStore.markTerminal("t-scen-c", claim.ownership(), TurnStatus.COMPLETED,
                    claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "done", null, null, now);

            // STREAM_INCOMPLETE writes successfully, then markTerminalFenced fails
            flakyLog.failMarkTerminalFencedRemaining.set(1);
            assertThrows(IllegalStateException.class, () -> bridge1.onTurnCompleted(done, claim.ownership()));
            assertFalse(baseLog.isTerminal("t-scen-c"));

            // Second reconciler must observe last event == RunError("STREAM_INCOMPLETE") and finalize WITHOUT RunFinished
            bridge2.reconcileTerminal(done);
            assertTrue(baseLog.isTerminal("t-scen-c"));

            List<AgUiEvent> events = baseLog.readAfter("t-scen-c", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertFalse(events.stream().anyMatch(AgUiEvent.RunFinished.class::isInstance),
                    "Reconciler must never append RUN_FINISHED after STREAM_INCOMPLETE");
            long incompleteErrors = events.stream()
                    .filter(e -> e instanceof AgUiEvent.RunError err && "STREAM_INCOMPLETE".equals(err.code()))
                    .count();
            assertEquals(1L, incompleteErrors, "STREAM_INCOMPLETE must be emitted exactly once");
        }
    }

    @Test
    void sustainedPreWriteOutageEnforcesBackoffAndBoundsBufferToStreamIncomplete() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore rawStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        CountingTurnStore turnStore = new CountingTurnStore(rawStore);

        Instant now = Instant.now();
        TurnRecord turn = rawStore.submit(ALICE, TurnSubmission.builder("s-outage", "hi")
                .turnId("t-outage").build(), TurnQuotas.unlimited(), now);
        var claim = rawStore.claimNextRunnable("worker-1", Duration.ofSeconds(30), now).orElseThrow();

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofMillis(40))) {
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(turn, claim.ownership());

            turnStore.getTurnCalls.set(0);
            // Continuous DB outage on getTurn()
            turnStore.failGetTurnRemaining.set(1000);

            String chunk = "x".repeat(400); // 100 deltas = 40,000 chars > 32 KiB limit
            int threw = 0;
            for (int i = 0; i < 100; i++) {
                try {
                    bridge.onTurnEvent(turn, claim.ownership(),
                            new AgentEvent.TextDelta("s-outage", "t-outage", chunk, now));
                } catch (IllegalStateException expected) {
                    threw++;
                }
            }
            assertEquals(1, threw, "Only the initial pre-write failure should hit getTurn() before backoff engages");
            assertEquals(1, turnStore.getTurnCalls.get(),
                    "Pre-write backoff must prevent calling getTurn() on every incoming delta during outage");
            assertTrue(baseLog.loadOpenSpans("t-outage").streamIncomplete(),
                    "Buffer overflow during sustained outage must persist streamIncomplete");

            // Recover DB and complete turn -> must emit STREAM_INCOMPLETE, never RUN_FINISHED(success)
            turnStore.failGetTurnRemaining.set(0);
            TurnRecord done = rawStore.markTerminal("t-outage", claim.ownership(), TurnStatus.COMPLETED,
                    claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "done", null, null, now);
            bridge.onTurnCompleted(done, claim.ownership());

            assertTrue(baseLog.isTerminal("t-outage"));
            List<AgUiEvent> events = baseLog.readAfter("t-outage", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertFalse(events.stream().anyMatch(AgUiEvent.RunFinished.class::isInstance));
            assertTrue(events.stream().anyMatch(e -> e instanceof AgUiEvent.RunError err
                    && "STREAM_INCOMPLETE".equals(err.code())));
        }
    }

    @Test
    void p1PreCommitFlushBarrierRecoversTransientErrorBeforeApiPodRacesReconcileTerminal() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog workerLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore rawStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        CountingTurnStore turnStore = new CountingTurnStore(rawStore);

        try (AgentRuntime rt = AgentRuntime.builder()
                .provider((req, sig, listener) -> {
                    listener.accept(new dev.openhusky.ai.model.StreamEvent.TextDelta("tail"));
                    // Inject a single transient getTurn() failure targeting DurableAgUiStreamBridge flush
                    turnStore.failOnlyFromBridge.set(Boolean.TRUE);
                    turnStore.failGetTurnRemaining.set(1);
                    return new ChatResponse(
                            Message.AssistantMessage.text("tail"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
                })
                .model(MODEL)
                .sessionStore(sessions)
                .leaseManager(leases)
                .turnStore(turnStore)
                .toolExecutionJournal(new InMemoryToolExecutionJournal(rawStore, sessions))
                .approvalStore(approvals)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt).autoStart(false).build();
             DurableAgUiStreamBridge workerBridge = DurableAgUiStreamBridge.attach(dtr, workerLog, false, Duration.ofSeconds(5));
             DurableAgUiStreamBridge apiPodBridge = DurableAgUiStreamBridge.create(baseLog, rawStore, false, Duration.ofSeconds(5))) {

            // Race: the instant markTerminal(COMPLETED) commits, the remote API pod reconciles BEFORE worker onTurnCompleted!
            turnStore.onMarkTerminalCommitted.set(apiPodBridge::reconcileTerminal);

            TurnRecord submitted = dtr.submit(ALICE, TurnSubmission.builder("s-p1-recover", "hi")
                    .turnId("t-p1-recover").build());
            assertTrue(dtr.processNextTurnOnce());

            TurnRecord done = rawStore.getTurn(submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertTrue(baseLog.isTerminal("t-p1-recover"));

            List<AgUiEvent> events = baseLog.readAfter("t-p1-recover", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertTrue(events.stream().anyMatch(e -> e instanceof AgUiEvent.TextMessageContent c && "tail".equals(c.delta())),
                    "onBeforeTurnOutcomeCommit must flush 'tail' BEFORE markTerminal commits so API pod sees complete text");
            assertEquals(1L, events.stream().filter(AgUiEvent.RunFinished.class::isInstance).count());
            assertFalse(events.stream().anyMatch(e -> e instanceof AgUiEvent.RunError err
                    && "STREAM_INCOMPLETE".equals(err.code())));
        }
    }

    @Test
    void p1PreCommitFlushBarrierPersistsStreamIncompleteWhenDbStaysBrokenDuringOutcomeCommit() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog workerLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore rawStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        CountingTurnStore turnStore = new CountingTurnStore(rawStore);

        try (AgentRuntime rt = AgentRuntime.builder()
                .provider((req, sig, listener) -> {
                    listener.accept(new dev.openhusky.ai.model.StreamEvent.TextDelta("lost-tail"));
                    // Keep turnStore.getTurn() failing across BOTH in-turn flush AND onBeforeTurnOutcomeCommit!
                    turnStore.failOnlyFromBridge.set(Boolean.TRUE);
                    turnStore.failGetTurnRemaining.set(2);
                    return new ChatResponse(
                            Message.AssistantMessage.text("lost-tail"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
                })
                .model(MODEL)
                .sessionStore(sessions)
                .leaseManager(leases)
                .turnStore(turnStore)
                .toolExecutionJournal(new InMemoryToolExecutionJournal(rawStore, sessions))
                .approvalStore(approvals)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt).autoStart(false).build();
             DurableAgUiStreamBridge workerBridge = DurableAgUiStreamBridge.attach(dtr, workerLog, false, Duration.ofSeconds(5));
             DurableAgUiStreamBridge apiPodBridge = DurableAgUiStreamBridge.create(baseLog, rawStore, false, Duration.ofSeconds(5))) {

            AtomicReference<Boolean> markerVisibleAtCommit = new AtomicReference<>(Boolean.FALSE);
            turnStore.onMarkTerminalCommitted.set(committed -> {
                markerVisibleAtCommit.set(baseLog.loadOpenSpans(committed.turnId()).streamIncomplete());
                apiPodBridge.reconcileTerminal(committed);
            });

            dtr.submit(ALICE, TurnSubmission.builder("s-p1-broken", "hi").turnId("t-p1-broken").build());
            assertTrue(dtr.processNextTurnOnce());

            assertEquals(Boolean.TRUE, markerVisibleAtCommit.get(),
                    "streamIncomplete=true must be persisted into open_spans_json BEFORE markTerminal commits");
            assertTrue(baseLog.isTerminal("t-p1-broken"));

            List<AgUiEvent> events = baseLog.readAfter("t-p1-broken", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertFalse(events.stream().anyMatch(AgUiEvent.RunFinished.class::isInstance),
                    "API pod must never emit missing-text RUN_FINISHED(success)");
            assertTrue(events.stream().anyMatch(e -> e instanceof AgUiEvent.Custom c
                    && "openhusky:stream_incomplete".equals(c.name())));
            assertTrue(events.stream().anyMatch(e -> e instanceof AgUiEvent.RunError err
                    && "STREAM_INCOMPLETE".equals(err.code())));
        }
    }

    @Test
    void p1OnTurnAttemptEndedPersistsStreamIncompleteBeforeRevokingWriterOnPreWriteFailure() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore rawStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        CountingTurnStore turnStore = new CountingTurnStore(rawStore);

        Instant now = Instant.now();
        TurnRecord turn = rawStore.submit(ALICE, TurnSubmission.builder("s-p1-end", "hi")
                .turnId("t-p1-end").build(), TurnQuotas.unlimited(), now);
        DurableOwnership ownership = new DurableOwnership("pod-1", 1L, 1L, turn.executionIncarnation());

        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofSeconds(5))) {
            bridge.onTurnSubmitted(turn);
            bridge.onTurnAttemptStarted(turn, ownership);
            bridge.onTurnEvent(turn, ownership,
                    new AgentEvent.TextDelta("s-p1-end", "t-p1-end", "unflushed-tail", now));

            AtomicReference<Boolean> markerAtRevoke = new AtomicReference<>(Boolean.FALSE);
            countingLog.onRevokeWriter.set(() ->
                    markerAtRevoke.set(baseLog.loadOpenSpans("t-p1-end").streamIncomplete()));

            // Pre-write failure on getTurn() during onTurnAttemptEnded flush
            turnStore.failGetTurnRemaining.set(1);
            assertThrows(IllegalStateException.class, () -> bridge.onTurnAttemptEnded("t-p1-end", ownership));

            assertEquals(1, countingLog.revokeWriterCalls.get());
            assertEquals(Boolean.TRUE, markerAtRevoke.get(),
                    "onTurnAttemptEnded must persist streamIncomplete=true BEFORE revokeWriter runs");
        }
    }

    @Test
    void p1HealthyLargeFramesNeverTripOverflow() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        Instant now = Instant.now();

        String bigText = "T".repeat(33_000);
        String bigThinking = "R".repeat(33_000);
        String bigArgs = "{\"blob\":\"" + "A".repeat(33_000) + "\"}";

        // 1. Default 30ms window: 33k TextDelta, 33k ThinkingDelta, 33,010-char ToolCallStarted args
        TurnRecord tDefault = turnStore.submit(ALICE, TurnSubmission.builder("s-big-def", "hi")
                .turnId("t-big-def").build(), TurnQuotas.unlimited(), now);
        var claimDef = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), now).orElseThrow();
        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                baseLog, turnStore, false, DurableAgUiStreamBridge.DEFAULT_DELTA_COALESCE_WINDOW)) {
            bridge.onTurnSubmitted(tDefault);
            bridge.onTurnAttemptStarted(tDefault, claimDef.ownership());
            bridge.onTurnEvent(tDefault, claimDef.ownership(),
                    new AgentEvent.ThinkingDelta("s-big-def", "t-big-def", bigThinking, now));
            bridge.onTurnEvent(tDefault, claimDef.ownership(),
                    new AgentEvent.TextDelta("s-big-def", "t-big-def", bigText, now));
            bridge.onTurnEvent(tDefault, claimDef.ownership(),
                    new AgentEvent.ToolCallStarted("s-big-def", "t-big-def", "c-big", "upload", bigArgs, now));
            TurnRecord done = turnStore.markTerminal("t-big-def", claimDef.ownership(), TurnStatus.COMPLETED,
                    claimDef.turn().checkpoint(), RunTerminationReason.COMPLETED, "ok", null, null, now);
            bridge.onTurnCompleted(done, claimDef.ownership());
        }
        List<AgUiEvent> defEvents = baseLog.readAfter("t-big-def", 0L, 50).stream()
                .map(EventStreamLog.SequencedEvent::event).toList();
        assertTrue(defEvents.stream().anyMatch(e -> e instanceof AgUiEvent.ReasoningMessageContent r && bigThinking.equals(r.delta())));
        assertTrue(defEvents.stream().anyMatch(e -> e instanceof AgUiEvent.TextMessageContent c && bigText.equals(c.delta())));
        assertTrue(defEvents.stream().anyMatch(e -> e instanceof AgUiEvent.ToolCallArgs a && bigArgs.equals(a.delta())));
        assertTrue(defEvents.stream().anyMatch(AgUiEvent.RunFinished.class::isInstance));
        assertFalse(defEvents.stream().anyMatch(e -> e instanceof AgUiEvent.RunError err && "STREAM_INCOMPLETE".equals(err.code())));

        // 2. Duration.ZERO: 33k TextDelta
        TurnRecord tZero = turnStore.submit(ALICE, TurnSubmission.builder("s-big-zero", "hi")
                .turnId("t-big-zero").build(), TurnQuotas.unlimited(), now);
        var claimZero = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), now).orElseThrow();
        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                baseLog, turnStore, false, Duration.ZERO)) {
            bridge.onTurnSubmitted(tZero);
            bridge.onTurnAttemptStarted(tZero, claimZero.ownership());
            bridge.onTurnEvent(tZero, claimZero.ownership(),
                    new AgentEvent.TextDelta("s-big-zero", "t-big-zero", bigText, now));
            TurnRecord done = turnStore.markTerminal("t-big-zero", claimZero.ownership(), TurnStatus.COMPLETED,
                    claimZero.turn().checkpoint(), RunTerminationReason.COMPLETED, "ok", null, null, now);
            bridge.onTurnCompleted(done, claimZero.ownership());
        }
        List<AgUiEvent> zeroEvents = baseLog.readAfter("t-big-zero", 0L, 50).stream()
                .map(EventStreamLog.SequencedEvent::event).toList();
        assertTrue(zeroEvents.stream().anyMatch(e -> e instanceof AgUiEvent.TextMessageContent c && bigText.equals(c.delta())));
        assertTrue(zeroEvents.stream().anyMatch(AgUiEvent.RunFinished.class::isInstance));
        assertFalse(zeroEvents.stream().anyMatch(e -> e instanceof AgUiEvent.RunError err && "STREAM_INCOMPLETE".equals(err.code())));
    }

    @Test
    void p2AmbiguousPostCommitExceptionPreservesCommittedOpenSpans() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog countingLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        Instant now = Instant.now();

        // Case A: TEXT_MESSAGE_START commits, then throws ambiguous post-commit exception -> TEXT_MESSAGE_END MUST be emitted
        TurnRecord tStart = turnStore.submit(ALICE, TurnSubmission.builder("s-p2-start", "hi")
                .turnId("t-p2-start").build(), TurnQuotas.unlimited(), now);
        var claimStart = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), now).orElseThrow();
        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofSeconds(5))) {
            bridge.onTurnSubmitted(tStart);
            bridge.onTurnAttemptStarted(tStart, claimStart.ownership());
            countingLog.failAfterAppendFenced.set(e -> e instanceof AgUiEvent.TextMessageStart
                    ? new IllegalStateException("ambiguous post-commit on TEXT_MESSAGE_START") : null);
            assertThrows(IllegalStateException.class, () -> bridge.onTurnEvent(tStart, claimStart.ownership(),
                    new AgentEvent.TextDelta("s-p2-start", "t-p2-start", "hi", now)));
            countingLog.failAfterAppendFenced.set(null);

            EventStreamLog.OpenSpansSnapshot spansAfter = baseLog.loadOpenSpans("t-p2-start");
            assertNotNull(spansAfter.openTextMessageId(), "Committed openTextMessageId must be preserved");
            assertTrue(spansAfter.streamIncomplete());

            TurnRecord done = turnStore.markTerminal("t-p2-start", claimStart.ownership(), TurnStatus.COMPLETED,
                    claimStart.turn().checkpoint(), RunTerminationReason.COMPLETED, "ok", null, null, now);
            bridge.onTurnCompleted(done, claimStart.ownership());
        }
        List<AgUiEvent> startEvents = baseLog.readAfter("t-p2-start", 0L, 50).stream()
                .map(EventStreamLog.SequencedEvent::event).toList();
        assertEquals(1L, startEvents.stream().filter(AgUiEvent.TextMessageStart.class::isInstance).count());
        assertEquals(1L, startEvents.stream().filter(AgUiEvent.TextMessageEnd.class::isInstance).count(),
                "Terminalization must close the committed open TextMessageStart");
        assertTrue(startEvents.stream().anyMatch(e -> e instanceof AgUiEvent.RunError err && "STREAM_INCOMPLETE".equals(err.code())));

        // Case B: TEXT_MESSAGE_END commits, then throws ambiguous post-commit exception -> NO duplicate TEXT_MESSAGE_END
        TurnRecord tEnd = turnStore.submit(ALICE, TurnSubmission.builder("s-p2-end", "hi")
                .turnId("t-p2-end").build(), TurnQuotas.unlimited(), now);
        var claimEnd = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), now).orElseThrow();
        try (DurableAgUiStreamBridge bridge = DurableAgUiStreamBridge.create(
                countingLog, turnStore, false, Duration.ofSeconds(5))) {
            bridge.onTurnSubmitted(tEnd);
            bridge.onTurnAttemptStarted(tEnd, claimEnd.ownership());
            bridge.onTurnEvent(tEnd, claimEnd.ownership(),
                    new AgentEvent.TextDelta("s-p2-end", "t-p2-end", "hello", now));
            countingLog.failAfterAppendFenced.set(e -> e instanceof AgUiEvent.TextMessageEnd
                    ? new IllegalStateException("ambiguous post-commit on TEXT_MESSAGE_END") : null);
            assertThrows(IllegalStateException.class, () -> bridge.onTurnEvent(tEnd, claimEnd.ownership(),
                    new AgentEvent.ToolCallStarted("s-p2-end", "t-p2-end", "c1", "lookup", "{}", now)));
            countingLog.failAfterAppendFenced.set(null);

            EventStreamLog.OpenSpansSnapshot spansAfter = baseLog.loadOpenSpans("t-p2-end");
            assertNull(spansAfter.openTextMessageId(), "Committed closed spans must NOT re-open openTextMessageId");
            assertTrue(spansAfter.streamIncomplete());

            TurnRecord done = turnStore.markTerminal("t-p2-end", claimEnd.ownership(), TurnStatus.COMPLETED,
                    claimEnd.turn().checkpoint(), RunTerminationReason.COMPLETED, "ok", null, null, now);
            bridge.onTurnCompleted(done, claimEnd.ownership());
        }
        List<AgUiEvent> endEvents = baseLog.readAfter("t-p2-end", 0L, 50).stream()
                .map(EventStreamLog.SequencedEvent::event).toList();
        assertEquals(1L, endEvents.stream().filter(AgUiEvent.TextMessageStart.class::isInstance).count());
        assertEquals(1L, endEvents.stream().filter(AgUiEvent.TextMessageEnd.class::isInstance).count(),
                "Terminalization must NOT emit a duplicate TEXT_MESSAGE_END");
        assertTrue(endEvents.stream().anyMatch(e -> e instanceof AgUiEvent.RunError err && "STREAM_INCOMPLETE".equals(err.code())));
    }

    @Test
    void p2ReconcileAfterCrashBetweenIncompleteCustomAndRunErrorEmitsNoDuplicateCustom() {
        InMemoryEventStreamLog baseLog = new InMemoryEventStreamLog();
        CountingEventStreamLog flakyLog = new CountingEventStreamLog(baseLog);
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());

        Instant now = Instant.now();
        TurnRecord turn = turnStore.submit(ALICE, TurnSubmission.builder("s-p2-idem", "hi")
                .turnId("t-p2-idem").build(), TurnQuotas.unlimited(), now);
        var claim = turnStore.claimNextRunnable("worker-1", Duration.ofSeconds(30), now).orElseThrow();

        try (DurableAgUiStreamBridge bridge1 = DurableAgUiStreamBridge.create(
                flakyLog, turnStore, false, Duration.ofSeconds(5));
             DurableAgUiStreamBridge bridge2 = DurableAgUiStreamBridge.create(
                     baseLog, turnStore, false, Duration.ofSeconds(5))) {

            bridge1.onTurnSubmitted(turn);
            bridge1.onTurnAttemptStarted(turn, claim.ownership());
            bridge1.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.TextDelta("s-p2-idem", "t-p2-idem", "partial", now));

            flakyLog.failNextAppendFenced.set(new IllegalStateException("ambiguous write"));
            assertThrows(IllegalStateException.class, () -> bridge1.onTurnEvent(turn, claim.ownership(),
                    new AgentEvent.ToolCallStarted("s-p2-idem", "t-p2-idem", "c1", "tool", "{}", now)));

            TurnRecord done = turnStore.markTerminal("t-p2-idem", claim.ownership(), TurnStatus.COMPLETED,
                    claim.turn().checkpoint(), RunTerminationReason.COMPLETED, "done", null, null, now);

            // Simulate crash right after CUSTOM(openhusky:stream_incomplete) commits and BEFORE RUN_ERROR writes
            flakyLog.failBeforeAppendEvent.set(e -> e instanceof AgUiEvent.RunError
                    ? new IllegalStateException("crash between custom and run_error") : null);
            assertThrows(IllegalStateException.class, () -> bridge1.onTurnCompleted(done, claim.ownership()));
            assertFalse(baseLog.isTerminal("t-p2-idem"));

            // Reconcile on second bridge must append ONLY RUN_ERROR(STREAM_INCOMPLETE) and mark terminal
            bridge2.reconcileTerminal(done);
            assertTrue(baseLog.isTerminal("t-p2-idem"));

            List<AgUiEvent> events = baseLog.readAfter("t-p2-idem", 0L, 50).stream()
                    .map(EventStreamLog.SequencedEvent::event).toList();
            assertEquals(1L, events.stream()
                    .filter(e -> e instanceof AgUiEvent.Custom c && "openhusky:stream_incomplete".equals(c.name()))
                    .count(), "Must emit exactly 1 openhusky:stream_incomplete Custom event");
            assertEquals(1L, events.stream()
                    .filter(e -> e instanceof AgUiEvent.RunError err && "STREAM_INCOMPLETE".equals(err.code()))
                    .count(), "Must emit exactly 1 STREAM_INCOMPLETE RunError");
            assertFalse(events.stream().anyMatch(AgUiEvent.RunFinished.class::isInstance));
        }
    }
}
