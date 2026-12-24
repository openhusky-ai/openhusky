package dev.openhusky.core.durable;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.session.InMemorySessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class DurableTurnRuntimeWakeupAndBackoffTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-wakeup-model", 64_000, 2_048);
    private static final Principal ALICE = Principal.of("alice", "t1");

    private static final class InMemoryTestWakeupChannel implements TurnWakeupChannel {
        final AtomicInteger workPublishCount = new AtomicInteger();
        final List<String> terminalPublished = new CopyOnWriteArrayList<>();
        final AtomicBoolean closed = new AtomicBoolean(false);
        final CopyOnWriteArrayList<Runnable> workListeners = new CopyOnWriteArrayList<>();
        final CopyOnWriteArrayList<TermSub> terminalListeners = new CopyOnWriteArrayList<>();

        record TermSub(String turnId, Runnable listener) {}

        @Override
        public void publishWorkAvailable() {
            workPublishCount.incrementAndGet();
            for (Runnable r : workListeners) {
                r.run();
            }
        }

        @Override
        public void publishTurnTerminal(String turnId) {
            terminalPublished.add(turnId);
            for (TermSub sub : terminalListeners) {
                if (turnId.equals(sub.turnId())) {
                    sub.listener().run();
                }
            }
        }

        @Override
        public AutoCloseable subscribeWorkAvailable(Runnable onWorkAvailable) {
            workListeners.add(onWorkAvailable);
            return () -> workListeners.remove(onWorkAvailable);
        }

        @Override
        public AutoCloseable subscribeTurnTerminal(String turnId, Runnable onTerminal) {
            TermSub sub = new TermSub(turnId, onTerminal);
            terminalListeners.add(sub);
            return () -> terminalListeners.remove(sub);
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }

    private static class CountingTurnStore implements TurnStore {
        private final TurnStore delegate;
        final AtomicInteger claimCalls = new AtomicInteger();
        final AtomicInteger getTurnCalls = new AtomicInteger();
        final ConcurrentHashMap<String, AtomicInteger> getTurnCallsById = new ConcurrentHashMap<>();
        private final TurnWakeupChannel channel;

        CountingTurnStore(TurnStore delegate, TurnWakeupChannel channel) {
            this.delegate = delegate;
            this.channel = channel;
        }

        @Override
        public Optional<TurnWakeupChannel> wakeupChannel() {
            return Optional.ofNullable(channel);
        }

        @Override
        public TurnRecord submit(Principal principal, SessionAccessPolicy accessPolicy,
                                 TurnSubmission submission, TurnQuotas quotas, Instant nowOverride) {
            return delegate.submit(principal, accessPolicy, submission, quotas, nowOverride);
        }

        @Override
        public Optional<TurnRecord> getTurn(String turnId) {
            getTurnCalls.incrementAndGet();
            if (turnId != null) {
                getTurnCallsById.computeIfAbsent(turnId, ignored -> new AtomicInteger()).incrementAndGet();
            }
            return delegate.getTurn(turnId);
        }

        @Override
        public List<TurnRecord> listTurnsBySession(String sessionId, int limit) {
            return delegate.listTurnsBySession(sessionId, limit);
        }

        @Override
        public Optional<TurnRecord> findActiveTurn(String sessionId) {
            return delegate.findActiveTurn(sessionId);
        }

        @Override
        public Optional<Principal> getSessionOwner(String sessionId) {
            return delegate.getSessionOwner(sessionId);
        }

        @Override
        public Optional<ClaimedTurn> claimNextRunnable(String ownerInstanceId, Duration leaseTtl, Instant nowOverride) {
            claimCalls.incrementAndGet();
            return delegate.claimNextRunnable(ownerInstanceId, leaseTtl, nowOverride);
        }

        @Override
        public boolean renewHeartbeat(String turnId, DurableOwnership ownership, Duration leaseTtl, Instant nowOverride) {
            return delegate.renewHeartbeat(turnId, ownership, leaseTtl, nowOverride);
        }

        @Override
        public TurnRecord updateCheckpoint(String turnId, DurableOwnership ownership,
                                           ContinuationCheckpoint checkpoint, Instant nowOverride) {
            return delegate.updateCheckpoint(turnId, ownership, checkpoint, nowOverride);
        }

        @Override
        public TurnRecord suspend(String turnId, DurableOwnership ownership, TurnStatus suspendedStatus,
                                  ContinuationCheckpoint checkpoint, Instant nowOverride) {
            return delegate.suspend(turnId, ownership, suspendedStatus, checkpoint, nowOverride);
        }

        @Override
        public TurnRecord yieldForShutdown(String turnId, DurableOwnership ownership,
                                           ContinuationCheckpoint checkpoint, Duration retryDelay, Instant nowOverride) {
            return delegate.yieldForShutdown(turnId, ownership, checkpoint, retryDelay, nowOverride);
        }

        @Override
        public TurnRecord requeueForRetry(String turnId, DurableOwnership ownership, ContinuationCheckpoint checkpoint,
                                          Duration backoffDelay, String errorCode, String errorMessage, Instant nowOverride) {
            return delegate.requeueForRetry(turnId, ownership, checkpoint, backoffDelay, errorCode, errorMessage, nowOverride);
        }

        @Override
        public TurnRecord markTerminal(String turnId, DurableOwnership ownership, TurnStatus terminalStatus,
                                       ContinuationCheckpoint checkpoint, RunTerminationReason terminationReason,
                                       String finalOutputText, String errorCode, String errorMessage, Instant nowOverride) {
            return delegate.markTerminal(turnId, ownership, terminalStatus, checkpoint, terminationReason,
                    finalOutputText, errorCode, errorMessage, nowOverride);
        }

        @Override
        public TurnRecord quarantineSessionAndFailTurn(String turnId, DurableOwnership ownership,
                                                         String quarantineReason, String errorCode,
                                                         String errorMessage, Instant nowOverride) {
            return delegate.quarantineSessionAndFailTurn(turnId, ownership, quarantineReason, errorCode, errorMessage, nowOverride);
        }

        @Override
        public List<TurnRecord> reclaimStaleRunning(int maxBatchSize, Duration retryBackoff, Instant nowOverride) {
            return delegate.reclaimStaleRunning(maxBatchSize, retryBackoff, nowOverride);
        }

        @Override
        public TurnRecord requestCancel(String turnId, String expectedIncarnation, String actorPrincipalId,
                                        String reason, Instant nowOverride) {
            return delegate.requestCancel(turnId, expectedIncarnation, actorPrincipalId, reason, nowOverride);
        }

        @Override
        public TurnRecord recordApprovalAndResume(String turnId, String expectedIncarnation, String approvalId,
                                                  ApprovalDecision decision, String actorPrincipalId,
                                                  String policyFingerprint, Instant nowOverride) {
            return delegate.recordApprovalAndResume(turnId, expectedIncarnation, approvalId, decision,
                    actorPrincipalId, policyFingerprint, nowOverride);
        }

        @Override
        public boolean isDurableMode(String sessionId) {
            return delegate.isDurableMode(sessionId);
        }

        @Override
        public boolean isQuarantined(String sessionId) {
            return delegate.isQuarantined(sessionId);
        }

        @Override
        public Optional<String> getQuarantineReason(String sessionId) {
            return delegate.getQuarantineReason(sessionId);
        }

        @Override
        public List<PurgedTurn> purgeTerminalTurns(Instant cutoff, int maxBatchSize) {
            return delegate.purgeTerminalTurns(cutoff, maxBatchSize);
        }
    }

    private static LlmProvider echoProvider() {
        return (req, sig, listener) -> new ChatResponse(
                Message.AssistantMessage.text("ok"),
                StopReason.END_TURN,
                new TokenUsage(4, 2, 0, 0),
                MODEL.id());
    }

    @Test
    void idleBackoffScalesUpToMaxPollIntervalAndWakeupSignalResetsImmediately() throws Exception {
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore baseStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        InMemoryTestWakeupChannel channel = new InMemoryTestWakeupChannel();
        CountingTurnStore countingStore = new CountingTurnStore(baseStore, channel);

        try (AgentRuntime rt = AgentRuntime.builder()
                .provider(echoProvider())
                .model(MODEL)
                .sessionStore(sessions)
                .leaseManager(leases)
                .turnStore(countingStore)
                .toolExecutionJournal(new InMemoryToolExecutionJournal(baseStore, sessions))
                .approvalStore(approvals)
                .build();
             DurableTurnRuntime worker = DurableTurnRuntime.builder(rt)
                     .pollInterval(Duration.ofMillis(15))
                     .maxPollInterval(Duration.ofMillis(200))
                     .autoStart(true)
                     .build()) {

            assertSame(channel, worker.wakeupChannel());
            assertEquals(Duration.ofMillis(200), worker.maxPollInterval());

            // Let idle backoff climb to maxPollInterval (200ms), then measure poll count over 420ms
            Thread.sleep(250);
            int beforeIdleWindow = countingStore.claimCalls.get();
            Thread.sleep(420);
            int idlePolls = countingStore.claimCalls.get() - beforeIdleWindow;
            assertTrue(idlePolls <= 5, "Backed-off 200ms polling should run <= 5 times in 420ms, got " + idlePolls);

            // Simulate remote pod inserting directly into baseStore and publishing cross-pod work hint
            TurnRecord remoteTurn = baseStore.submit(ALICE, SessionAccessPolicy.PRINCIPAL_ISOLATED,
                    TurnSubmission.text("s-remote", "hello"), TurnQuotas.unlimited(), null);
            long t0 = System.nanoTime();
            channel.publishWorkAvailable();

            TurnRecord done = worker.awaitCompletion(ALICE, remoteTurn.turnId(), Duration.ofSeconds(2));
            long wakeupMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertTrue(wakeupMs < 150, "Cross-pod wakeup should claim and complete quickly (<150ms), took " + wakeupMs + "ms");
            assertFalse(channel.workListeners.isEmpty());
        }

        // Externally owned channel MUST NOT be closed by DurableTurnRuntime.close(), and subscription is removed
        assertFalse(channel.closed.get(), "DurableTurnRuntime.close() must NOT close externally owned TurnWakeupChannel");
        assertTrue(channel.workListeners.isEmpty(), "Subscription must be closed on DurableTurnRuntime.close()");
    }

    @Test
    void shortPollIntervalCompatibilityRuleAndValidation() {
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore baseStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());

        try (AgentRuntime rt = AgentRuntime.builder()
                .provider(echoProvider())
                .model(MODEL)
                .sessionStore(sessions)
                .leaseManager(leases)
                .turnStore(baseStore)
                .toolExecutionJournal(new InMemoryToolExecutionJournal(baseStore, sessions))
                .approvalStore(approvals)
                .build()) {

            // Explicit pollInterval < 100ms without maxPollInterval keeps maxPollInterval == pollInterval
            try (DurableTurnRuntime shortCompat = DurableTurnRuntime.builder(rt)
                    .pollInterval(Duration.ofMillis(10))
                    .autoStart(false)
                    .build()) {
                assertEquals(Duration.ofMillis(10), shortCompat.maxPollInterval());
            }

            // Default pollInterval (100ms) gets DEFAULT_MAX_POLL_INTERVAL (1s)
            try (DurableTurnRuntime defaultRt = DurableTurnRuntime.builder(rt)
                    .autoStart(false)
                    .build()) {
                assertEquals(DurableTurnRuntime.DEFAULT_MAX_POLL_INTERVAL, defaultRt.maxPollInterval());
            }

            // Explicit maxPollInterval < pollInterval throws IllegalArgumentException
            assertThrows(IllegalArgumentException.class, () -> DurableTurnRuntime.builder(rt)
                    .pollInterval(Duration.ofMillis(200))
                    .maxPollInterval(Duration.ofMillis(50))
                    .build());

            // Explicit builder wakeupChannel overrides turnStore.wakeupChannel()
            InMemoryTestWakeupChannel storeCh = new InMemoryTestWakeupChannel();
            InMemoryTestWakeupChannel explicitCh = new InMemoryTestWakeupChannel();
            CountingTurnStore storeWithCh = new CountingTurnStore(baseStore, storeCh);
            try (AgentRuntime rtOverride = AgentRuntime.builder()
                    .provider(echoProvider())
                    .model(MODEL)
                    .sessionStore(sessions)
                    .leaseManager(leases)
                    .turnStore(storeWithCh)
                    .toolExecutionJournal(new InMemoryToolExecutionJournal(baseStore, sessions))
                    .approvalStore(approvals)
                    .build();
                 DurableTurnRuntime overrideRt = DurableTurnRuntime.builder(rtOverride)
                         .wakeupChannel(explicitCh)
                         .autoStart(false)
                         .build()) {
                assertSame(explicitCh, overrideRt.wakeupChannel());
            }
        }
    }

    @Test
    void apiOnlyNodePublishesWorkHintsAndAwaitCompletionWakesOnTerminalHint() throws Exception {
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore baseStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        InMemoryTestWakeupChannel channel = new InMemoryTestWakeupChannel();
        CountingTurnStore countingStore = new CountingTurnStore(baseStore, channel);

        AgentTool approvalTool = new AgentTool() {
            @Override public ToolSpec spec() {
                return new ToolSpec("danger", "needs approval",
                        ProviderConfig.sharedObjectMapper().createObjectNode().put("type", "object"));
            }
            @Override public boolean readOnly() { return false; }
            @Override public ToolRecoveryPolicy recoveryPolicy() { return ToolRecoveryPolicy.FAIL_TO_MODEL; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.ok("executed");
            }
        };

        LlmProvider toolThenAnswer = (req, sig, listener) -> {
            boolean hasTool = req.messages().stream().anyMatch(Message.ToolMessage.class::isInstance);
            if (!hasTool) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new dev.openhusky.ai.model.ContentBlock.ToolCallBlock("c1", "danger", "{}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
            }
            return new ChatResponse(Message.AssistantMessage.text("final"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
        };

        try (AgentRuntime rt = AgentRuntime.builder()
                .provider(toolThenAnswer)
                .model(MODEL)
                .sessionStore(sessions)
                .leaseManager(leases)
                .turnStore(countingStore)
                .toolExecutionJournal(new InMemoryToolExecutionJournal(baseStore, sessions))
                .approvalStore(approvals)
                .approvalMode(ApprovalMode.SUSPEND)
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("danger").build())
                .tool(approvalTool)
                .build();
             DurableTurnRuntime apiNode = DurableTurnRuntime.builder(rt)
                     .workerEnabled(false)
                     .wakeupChannel(channel)
                     .autoStart(true)
                     .build()) {

            // workerEnabled=false node must not subscribe to workAvailable, yet MUST publish hints!
            assertTrue(channel.workListeners.isEmpty());
            TurnRecord turn = apiNode.submit(ALICE, TurnSubmission.text("s-api", "run tool"));
            assertEquals(1, channel.workPublishCount.get());

            // Process on separate worker pass until SUSPENDED_WAITING_APPROVAL
            try (DurableTurnRuntime workerNode = DurableTurnRuntime.builder(rt)
                    .wakeupChannel(channel)
                    .autoStart(false)
                    .build()) {
                assertTrue(workerNode.processNextTurnOnce());
                TurnRecord suspended = apiNode.getTurn(ALICE, turn.turnId()).orElseThrow();
                assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, suspended.status());

                // API-only resumeApproval publishes work hint
                int publishesBeforeResume = channel.workPublishCount.get();
                apiNode.resumeApproval(ALICE, turn.turnId(),
                        suspended.checkpoint().activeApprovalId(), ApprovalDecision.approveOnce());
                assertEquals(publishesBeforeResume + 1, channel.workPublishCount.get());

                // Direct unstarted cancel publishes terminal hint
                TurnRecord unstarted = apiNode.submit(ALICE, TurnSubmission.text("s-cancel", "cancel me"));
                apiNode.cancelTurn(ALICE, unstarted.turnId(), "user abort");
                assertTrue(channel.terminalPublished.contains(unstarted.turnId()));

                // Drain resumed turn so crossPodTurn below is the only queued turn
                assertTrue(workerNode.processNextTurnOnce());
                assertEquals(TurnStatus.COMPLETED, apiNode.getTurn(ALICE, turn.turnId()).orElseThrow().status());
            }
        }

        // Verify awaitCompletion backs off progressively (50->100->200->500ms) and wakes immediately on publishTurnTerminal
        TurnRecord crossPodTurn = baseStore.submit(ALICE, SessionAccessPolicy.PRINCIPAL_ISOLATED,
                TurnSubmission.text("s-wait", "cross-pod"), TurnQuotas.unlimited(), null);
        ClaimedTurn claimed = baseStore.claimNextRunnable("remote-pod", Duration.ofSeconds(10), null).orElseThrow();
        assertEquals(crossPodTurn.turnId(), claimed.turn().turnId());

        try (AgentRuntime rt2 = AgentRuntime.builder()
                .provider(echoProvider())
                .model(MODEL)
                .sessionStore(sessions)
                .leaseManager(leases)
                .turnStore(countingStore)
                .toolExecutionJournal(new InMemoryToolExecutionJournal(baseStore, sessions))
                .approvalStore(approvals)
                .build();
             DurableTurnRuntime waiter = DurableTurnRuntime.builder(rt2)
                     .workerEnabled(false)
                     .wakeupChannel(channel)
                     .autoStart(false)
                     .build()) {

            countingStore.getTurnCalls.set(0);
            CountDownLatch completedLatch = new CountDownLatch(1);
            Thread completer = new Thread(() -> {
                try {
                    Thread.sleep(220);
                    baseStore.markTerminal(crossPodTurn.turnId(), claimed.ownership(), TurnStatus.COMPLETED,
                            claimed.turn().checkpoint(), RunTerminationReason.COMPLETED, "done", null, null, null);
                    channel.publishTurnTerminal(crossPodTurn.turnId());
                    completedLatch.countDown();
                } catch (Exception e) {
                    fail(e);
                }
            });
            completer.start();

            long tStart = System.nanoTime();
            TurnRecord result = waiter.awaitCompletion(ALICE, crossPodTurn.turnId(), Duration.ofSeconds(3));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tStart);
            assertTrue(completedLatch.await(1, TimeUnit.SECONDS));
            assertEquals(TurnStatus.COMPLETED, result.status());
            assertTrue(elapsedMs < 400, "awaitCompletion should wake promptly on terminal hint (<400ms), took " + elapsedMs + "ms");
            assertTrue(channel.terminalListeners.isEmpty(), "awaitCompletion must clean up terminal listener");
            assertTrue(countingStore.getTurnCalls.get() <= 6,
                    "Progressive backoff should minimize getTurn polls, got " + countingStore.getTurnCalls.get());
        }
    }

    @Test
    void terminalSignalWakesOnlyMatchingTurnWaiterWithoutPollingOtherTurns() throws Exception {
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore baseStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        InMemoryTestWakeupChannel channel = new InMemoryTestWakeupChannel();
        CountingTurnStore countingStore = new CountingTurnStore(baseStore, channel);

        int totalWaiters = 20;
        List<TurnRecord> turns = new ArrayList<>();
        List<ClaimedTurn> claims = new ArrayList<>();
        for (int i = 0; i < totalWaiters; i++) {
            TurnRecord t = baseStore.submit(ALICE, SessionAccessPolicy.PRINCIPAL_ISOLATED,
                    TurnSubmission.builder("s-iso-" + i, "work-" + i).turnId("t-iso-" + i).build(),
                    TurnQuotas.unlimited(), null);
            turns.add(t);
            claims.add(baseStore.claimNextRunnable("remote-pod", Duration.ofSeconds(10), null).orElseThrow());
        }

        ExecutorService pool = Executors.newFixedThreadPool(totalWaiters);
        try (AgentRuntime rt = AgentRuntime.builder()
                .provider(echoProvider())
                .model(MODEL)
                .sessionStore(sessions)
                .leaseManager(leases)
                .turnStore(countingStore)
                .toolExecutionJournal(new InMemoryToolExecutionJournal(baseStore, sessions))
                .approvalStore(approvals)
                .build();
             DurableTurnRuntime waiter = DurableTurnRuntime.builder(rt)
                     .workerEnabled(false)
                     .wakeupChannel(channel)
                     .autoStart(false)
                     .build()) {

            List<Future<TurnRecord>> futures = new ArrayList<>();
            for (TurnRecord t : turns) {
                futures.add(pool.submit(() -> waiter.awaitCompletion(ALICE, t.turnId(), Duration.ofSeconds(5))));
            }

            // Wait until every waiter has completed its 50->100->200ms checks and entered the 500ms sleep window
            long waitReadyDeadline = System.currentTimeMillis() + 2_000L;
            while (System.currentTimeMillis() < waitReadyDeadline) {
                boolean allDeepSleeping = true;
                for (TurnRecord t : turns) {
                    if (countingStore.getTurnCallsById.getOrDefault(t.turnId(), new AtomicInteger()).get() < 5) {
                        allDeepSleeping = false;
                        break;
                    }
                }
                if (allDeepSleeping) {
                    break;
                }
                Thread.sleep(15);
            }
            Thread.sleep(20);

            Map<String, Integer> before = new HashMap<>();
            for (int i = 1; i < totalWaiters; i++) {
                String id = turns.get(i).turnId();
                before.put(id, countingStore.getTurnCallsById.get(id).get());
            }

            // Complete ONLY turn 0 and fire terminal notification multiple times
            ClaimedTurn c0 = claims.get(0);
            baseStore.markTerminal(c0.turn().turnId(), c0.ownership(), TurnStatus.COMPLETED,
                    c0.turn().checkpoint(), RunTerminationReason.COMPLETED, "done-0", null, null, null);
            for (int k = 0; k < 5; k++) {
                channel.publishTurnTerminal(c0.turn().turnId());
            }

            TurnRecord done0 = futures.get(0).get(250, TimeUnit.MILLISECONDS);
            assertEquals(TurnStatus.COMPLETED, done0.status());

            // Snapshot the other 19 waiters immediately — none should have been woken by turn 0
            int extraQueries = 0;
            for (int i = 1; i < totalWaiters; i++) {
                String id = turns.get(i).turnId();
                extraQueries += countingStore.getTurnCallsById.get(id).get() - before.get(id);
            }
            assertEquals(0, extraQueries, "Terminal signal for turn 0 must NOT wake or query the other 19 waiters");

            // Now complete remaining turns so futures exit cleanly
            for (int i = 1; i < totalWaiters; i++) {
                ClaimedTurn ci = claims.get(i);
                baseStore.markTerminal(ci.turn().turnId(), ci.ownership(), TurnStatus.COMPLETED,
                        ci.turn().checkpoint(), RunTerminationReason.COMPLETED, "done-" + i, null, null, null);
                channel.publishTurnTerminal(ci.turn().turnId());
            }
            for (int i = 1; i < totalWaiters; i++) {
                assertEquals(TurnStatus.COMPLETED, futures.get(i).get(1, TimeUnit.SECONDS).status());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void unsubscribeFailureDoesNotOverwriteCompletedOrTimeoutOutcome() {
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemorySessionLeaseManager leases = new InMemorySessionLeaseManager();
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        InMemoryTurnStore baseStore = new InMemoryTurnStore(leases, sessions, approvals, Clock.systemUTC());
        AtomicInteger closeCalls = new AtomicInteger();

        TurnWakeupChannel failingUnsubscribeChannel = new TurnWakeupChannel() {
            @Override
            public AutoCloseable subscribeTurnTerminal(String turnId, Runnable onTerminal) {
                return () -> {
                    closeCalls.incrementAndGet();
                    throw new IllegalStateException("unsubscribe failed");
                };
            }
        };

        try (AgentRuntime rt = AgentRuntime.builder()
                .provider(echoProvider())
                .model(MODEL)
                .sessionStore(sessions)
                .leaseManager(leases)
                .turnStore(baseStore)
                .toolExecutionJournal(new InMemoryToolExecutionJournal(baseStore, sessions))
                .approvalStore(approvals)
                .build();
             DurableTurnRuntime waiter = DurableTurnRuntime.builder(rt)
                     .workerEnabled(false)
                     .wakeupChannel(failingUnsubscribeChannel)
                     .autoStart(false)
                     .build()) {

            // 1. Timeout outcome must NOT be overwritten by unsubscribe exception
            TurnRecord queued = baseStore.submit(ALICE, SessionAccessPolicy.PRINCIPAL_ISOLATED,
                    TurnSubmission.builder("s-unsub-to", "hi").turnId("t-unsub-to").build(),
                    TurnQuotas.unlimited(), null);
            DurableException timeoutEx = assertThrows(DurableException.class,
                    () -> waiter.awaitCompletion(ALICE, queued.turnId(), Duration.ofMillis(30)));
            assertEquals("AWAIT_TIMEOUT", timeoutEx.errorCode());
            assertEquals(1, closeCalls.get());

            // 2. Normal COMPLETED return value must NOT be overwritten by unsubscribe exception
            ClaimedTurn claimed = baseStore.claimNextRunnable("remote", Duration.ofSeconds(10), null).orElseThrow();
            Thread completer = new Thread(() -> {
                try {
                    Thread.sleep(30);
                    baseStore.markTerminal(queued.turnId(), claimed.ownership(), TurnStatus.COMPLETED,
                            claimed.turn().checkpoint(), RunTerminationReason.COMPLETED, "ok", null, null, null);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });
            completer.start();

            TurnRecord completed = waiter.awaitCompletion(ALICE, queued.turnId(), Duration.ofSeconds(2));
            assertEquals(TurnStatus.COMPLETED, completed.status());
            assertEquals(2, closeCalls.get());
        }
    }
}
