package dev.openhusky.core.durable;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.ai.error.AuthException;
import dev.openhusky.ai.error.LlmException;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.guardrail.OutputStreamGuardrail;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.runtime.WakeupOutcome;
import dev.openhusky.core.schedule.InMemoryScheduleStore;
import dev.openhusky.core.schedule.OverlapPolicy;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleQuotas;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.schedule.ScheduleStore;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.core.subagent.BackgroundSubagentManager;
import dev.openhusky.core.subagent.BackgroundTaskRecord;
import dev.openhusky.core.subagent.BackgroundTaskStatus;
import dev.openhusky.core.subagent.InMemoryBackgroundTaskStore;
import dev.openhusky.core.subagent.ParentClosePolicy;
import dev.openhusky.core.subagent.SubagentDeliveryMode;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionSummary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic Stage 1 hardening regression suite covering RFC-028 post-review findings:
 * P0-2, P0-5, P0-6, P0-7, P1-9, P1-10, P1-11, P1-12, P1-15, P1-16, and P1-17.
 */
class DurableTurnHardeningStage1Test {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final ModelSpec MODEL = ModelSpec.custom("gpt-4o-mini", 128_000, 4_096);
    private static final Principal ALICE = Principal.of("alice", "tenant-a");
    private static final Principal CAROL_SAME_TENANT = Principal.of("carol", "tenant-a");
    private static final Principal BOB = Principal.of("bob", "tenant-b");

    // =========================================================================
    // P0-2: Mutating tools MUST NEVER execute after timeout has committed FAILED
    // =========================================================================

    @Test
    void p02_sequentialTimeoutRacingWithDelayedRecordDispatchedNeverCommitsFailedOrExecutesMutatingTool() {
        TestHarness h = new TestHarness();
        AtomicInteger executions = new AtomicInteger();
        CountDownLatch dispatchedPersisted = new CountDownLatch(1);
        CountDownLatch releaseWorkerAfterTimeout = new CountDownLatch(1);

        ToolExecutionJournal delayedJournal = new DelegatingJournal(h.journal) {
            @Override
            public JournalEntry recordDispatched(String s, DurableOwnership o, ToolInvocationId id, int step,
                                                 String tn, String a, String args, String dig,
                                                 ToolRecoveryPolicy p, Instant n) {
                JournalEntry entry = super.recordDispatched(s, o, id, step, tn, a, args, dig, p, n);
                dispatchedPersisted.countDown();
                try {
                    // Hold right after persisting DISPATCHED so the tool timeout fires mid-dispatch!
                    releaseWorkerAfterTimeout.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return entry;
            }
        };

        AgentTool mutatingTool = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("charge_card", "charge", emptySchema()); }
            @Override public boolean readOnly() { return false; }
            @Override public ToolRecoveryPolicy recoveryPolicy() { return ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION; }
            @Override public Duration timeout() { return Duration.ofMillis(80); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                executions.incrementAndGet();
                return ToolResult.ok("charged");
            }
        };

        LlmProvider provider = scriptedProvider(List.of(
                toolCallResponse("tc-p02-seq", "charge_card", "{\"amount\":100}")
        ));

        try (AgentRuntime rt = h.runtimeBuilder("pod-p02-seq", provider, List.of(mutatingTool))
                .toolExecutionJournal(delayedJournal)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .toolExecutionJournal(delayedJournal)
                     .build()) {

            TurnRecord submitted = dtr.submit(ALICE, TurnSubmission.text("s-p02-seq", "charge me"));
            boolean processed = dtr.processNextTurnOnce();
            assertTrue(processed);
            assertTrue(dispatchedPersisted.await(2, TimeUnit.SECONDS));

            // Release the delayed worker AFTER processNextTurnOnce has already timed out & suspended the turn
            releaseWorkerAfterTimeout.countDown();
            Thread.sleep(60);

            TurnRecord after = dtr.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_UNKNOWN_EFFECT, after.status(),
                    "Timeout during DISPATCHING MUST suspend as UNKNOWN, NEVER commit FAILED");
            List<JournalEntry> rows = h.journal.listByTurn(submitted.turnId());
            assertEquals(1, rows.size());
            assertEquals(JournalEntryStatus.UNKNOWN, rows.get(0).status(),
                    "Journal row MUST be UNKNOWN, NEVER FAILED");
            assertEquals(0, executions.get(),
                    "Delayed worker MUST abort before invoking mutating tool after timeout");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            fail(ie);
        }
    }

    @Test
    void p02_parallelTimeoutRacingWithDelayedRecordDispatchedNeverCommitsFailedOrExecutesMutatingTool() throws Exception {
        TestHarness h = new TestHarness();
        AtomicInteger executions = new AtomicInteger();
        CountDownLatch dispatchedPersisted = new CountDownLatch(1);
        CountDownLatch releaseWorkerAfterTimeout = new CountDownLatch(1);

        ToolExecutionJournal delayedJournal = new DelegatingJournal(h.journal) {
            @Override
            public JournalEntry recordDispatched(String s, DurableOwnership o, ToolInvocationId id, int step,
                                                 String tn, String a, String args, String dig,
                                                 ToolRecoveryPolicy p, Instant n) {
                JournalEntry entry = super.recordDispatched(s, o, id, step, tn, a, args, dig, p, n);
                dispatchedPersisted.countDown();
                try {
                    releaseWorkerAfterTimeout.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return entry;
            }
        };

        AgentTool parallelMutating = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("emit_webhook", "webhook", emptySchema()); }
            @Override public boolean readOnly() { return false; }
            @Override public ToolExecutionMode executionMode() { return ToolExecutionMode.PARALLEL_SAFE; }
            @Override public ToolRecoveryPolicy recoveryPolicy() { return ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION; }
            @Override public Duration timeout() { return Duration.ofMillis(80); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                executions.incrementAndGet();
                return ToolResult.ok("emitted");
            }
        };

        LlmProvider provider = scriptedProvider(List.of(
                toolCallResponse("tc-p02-par", "emit_webhook", "{\"id\":1}")
        ));

        try (AgentRuntime rt = h.runtimeBuilder("pod-p02-par", provider, List.of(parallelMutating))
                .toolExecutionJournal(delayedJournal)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .toolExecutionJournal(delayedJournal)
                     .build()) {

            TurnRecord submitted = dtr.submit(ALICE, TurnSubmission.text("s-p02-par", "emit"));
            assertTrue(dtr.processNextTurnOnce());
            assertTrue(dispatchedPersisted.await(2, TimeUnit.SECONDS));

            releaseWorkerAfterTimeout.countDown();
            Thread.sleep(60);

            TurnRecord after = dtr.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_UNKNOWN_EFFECT, after.status());
            List<JournalEntry> rows = h.journal.listByTurn(submitted.turnId());
            assertEquals(1, rows.size());
            assertEquals(JournalEntryStatus.UNKNOWN, rows.get(0).status());
            assertEquals(0, executions.get());
        }
    }

    @Test
    void p02_timeoutBeforeWriteAheadStartsPreventsDispatchAndToolExecution() throws Exception {
        TestHarness h = new TestHarness();
        AtomicInteger dispatchedCalls = new AtomicInteger();
        AtomicInteger executions = new AtomicInteger();
        CountDownLatch interceptorEntered = new CountDownLatch(1);
        CountDownLatch releaseInterceptor = new CountDownLatch(1);

        ToolExecutionJournal countingJournal = new DelegatingJournal(h.journal) {
            @Override
            public JournalEntry recordDispatched(String s, DurableOwnership o, ToolInvocationId id, int step,
                                                 String tn, String a, String args, String dig,
                                                 ToolRecoveryPolicy p, Instant n) {
                dispatchedCalls.incrementAndGet();
                return super.recordDispatched(s, o, id, step, tn, a, args, dig, p, n);
            }
        };

        ToolInterceptor slowingInterceptor = (inv, next) -> {
            interceptorEntered.countDown();
            try {
                releaseInterceptor.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return next.proceed(inv);
        };

        AgentTool mutatingTool = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("transfer", "transfer", emptySchema()); }
            @Override public boolean readOnly() { return false; }
            @Override public ToolRecoveryPolicy recoveryPolicy() { return ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION; }
            @Override public Duration timeout() { return Duration.ofMillis(80); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                executions.incrementAndGet();
                return ToolResult.ok("transferred");
            }
        };

        LlmProvider provider = scriptedProvider(List.of(
                toolCallResponse("tc-pre", "transfer", "{}"),
                textResponse("timed out before dispatch")
        ));

        try (AgentRuntime rt = h.runtimeBuilder("pod-p02-pre", provider, List.of(mutatingTool))
                .toolExecutionJournal(countingJournal)
                .toolInterceptor(slowingInterceptor)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .toolExecutionJournal(countingJournal)
                     .build()) {

            TurnRecord submitted = dtr.submit(ALICE, TurnSubmission.text("s-p02-pre", "send"));
            assertTrue(dtr.processNextTurnOnce());
            assertTrue(interceptorEntered.await(2, TimeUnit.SECONDS));

            // Timeout already committed FAILED before write-ahead; now release interceptor
            releaseInterceptor.countDown();
            Thread.sleep(60);

            TurnRecord done = dtr.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals(0, dispatchedCalls.get(), "Worker MUST NOT call recordDispatched after INIT -> TIMED_OUT_BEFORE_DISPATCH");
            assertEquals(0, executions.get(), "Worker MUST NOT execute tool after pre-dispatch timeout");
        }
    }

    // =========================================================================
    // P0-5: Cleanup failure NEVER releases inconsistent session to next turn
    // =========================================================================

    @Test
    void p05_cleanupFailureOnClosingToolMessagePreservesHeadUntilFaultClearsThenRunsNextTurn() {
        AtomicBoolean failCleanupToolMessageAppend = new AtomicBoolean(true);
        InMemorySessionStore baseSessionStore = new InMemorySessionStore();
        SessionStore faultingSessionStore = new DelegatingSessionStore(baseSessionStore) {
            @Override
            public SessionEntry appendToLeafFenced(String sessionId, long expectedFencingToken,
                                                   Function<String, SessionEntry> entryFactory) {
                return super.appendToLeafFenced(sessionId, expectedFencingToken, parentId -> {
                    SessionEntry built = entryFactory.apply(parentId);
                    if (built instanceof SessionEntry.MessageEntry me
                            && me.message() instanceof Message.ToolMessage tm
                            && "CLEANUP_TOOL_BATCH".equals(tm.metadata().get("openhusky.durable.kind"))
                            && failCleanupToolMessageAppend.get()) {
                        throw new DurableInfrastructureException("Injected cleanup ToolMessage write failure");
                    }
                    return built;
                });
            }
        };

        TestHarness h = new TestHarness(faultingSessionStore);
        AtomicInteger turn2LlmCalls = new AtomicInteger();

        AtomicInteger providerCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            if (providerCalls.incrementAndGet() == 1) {
                return toolCallResponse("tc-c1", "boom_tool", "{}");
            }
            turn2LlmCalls.incrementAndGet();
            return textResponse("turn-2-ok");
        };

        // Tool that triggers permanent failure on step 2 via AuthException during next LLM step or journal error:
        // Use a journal that throws IllegalStateException (permanent!) on recordFinishedAtomic for turn1's tool!
        AtomicBoolean failTurn1ToolPermanently = new AtomicBoolean(true);
        ToolExecutionJournal failingJournal = new DelegatingJournal(h.journal) {
            @Override
            public JournalCommitResult recordFinishedAtomic(String s, DurableOwnership o, ToolInvocationId id, int step,
                                                            String tn, String a, String args, String dig,
                                                            ToolRecoveryPolicy p, JournalEntryStatus st,
                                                            JournalResultPayload pay, HandoffCommitSpec ho, Instant n) {
                if (failTurn1ToolPermanently.compareAndSet(true, false)) {
                    throw new DurableSessionConflictException(s, "Permanent failure leaving unclosed AssistantMessage");
                }
                return super.recordFinishedAtomic(s, o, id, step, tn, a, args, dig, p, st, pay, ho, n);
            }
        };

        AgentTool simpleTool = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("boom_tool", "boom", emptySchema()); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.ok("ran");
            }
        };

        try (AgentRuntime rt = h.runtimeBuilder("pod-p05", provider, List.of(simpleTool))
                .toolExecutionJournal(failingJournal)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .toolExecutionJournal(failingJournal)
                     .baseRetryBackoff(Duration.ofSeconds(1))
                     .maxCleanupAttempts(3)
                     .build()) {

            TurnRecord t1 = dtr.submit(ALICE, TurnSubmission.builder("s-p05", "turn 1").turnId("t1").build());
            TurnRecord t2 = dtr.submit(ALICE, TurnSubmission.builder("s-p05", "turn 2").turnId("t2").build());

            // Attempt 1: permanent failure enters FAILURE_CLEANUP_PENDING, cleanup throws -> MUST NOT fail/release head!
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord t1After1 = dtr.getTurn(ALICE, t1.turnId()).orElseThrow();
            assertEquals(TurnStatus.QUEUED, t1After1.status(),
                    "Turn 1 MUST stay QUEUED in FAILURE_CLEANUP_PENDING, NEVER terminal FAILED");
            assertEquals(ContinuationPhase.FAILURE_CLEANUP_PENDING, t1After1.continuationPhase());
            assertEquals(1, t1After1.checkpoint().cleanupAttempts());
            assertEquals(TurnStatus.QUEUED, dtr.getTurn(ALICE, t2.turnId()).orElseThrow().status());

            // While Turn 1 is backed off in FAILURE_CLEANUP_PENDING, Turn 2 MUST NEVER be claimed!
            assertFalse(dtr.processNextTurnOnce(), "Successor turn MUST NEVER run while reserved head cleanup is pending");
            assertEquals(0, turn2LlmCalls.get());

            // Advance clock past backoff, clear transient fault -> Turn 1 cleanup succeeds and closes ToolMessage
            h.clock.advance(Duration.ofSeconds(5));
            failCleanupToolMessageAppend.set(false);
            assertTrue(dtr.processNextTurnOnce());

            TurnRecord t1Done = dtr.getTurn(ALICE, t1.turnId()).orElseThrow();
            assertEquals(TurnStatus.FAILED, t1Done.status());
            assertEquals(ContinuationPhase.TERMINAL, t1Done.continuationPhase());
            assertFalse(h.turnStore.isQuarantined("s-p05"));

            // Verify closing CLEANUP_TOOL_BATCH was appended before releasing head
            List<SessionEntry> branchAfterT1 = baseSessionStore.getActiveBranch("s-p05");
            SessionEntry lastBeforeT2 = branchAfterT1.get(branchAfterT1.size() - 1);
            assertInstanceOf(SessionEntry.MessageEntry.class, lastBeforeT2);
            assertInstanceOf(Message.ToolMessage.class, ((SessionEntry.MessageEntry) lastBeforeT2).message());

            // NOW Turn 2 runs cleanly on the consistent session!
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord t2Done = dtr.getTurn(ALICE, t2.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, t2Done.status());
            assertEquals("turn-2-ok", t2Done.finalOutputText());
            assertEquals(1, turn2LlmCalls.get());
        }
    }

    @Test
    void p05_cleanupExhaustingRetryBudgetQuarantinesSessionAndBlocksSuccessorTurn() {
        TestHarness h = new TestHarness();
        AtomicBoolean failFlush = new AtomicBoolean(true);

        // Fail flushPendingReconciledStatePatches & approval cancel permanently during cleanup
        ApprovalStore failingApprovalStore = new DelegatingApprovalStore(h.approvalStore) {
            @Override
            public boolean markCancelledIfNotDecided(String sid, String aid, String tid, String actor, Instant now) {
                if (failFlush.get()) {
                    throw new DurableInfrastructureException("Injected approvalStore outage during cleanup");
                }
                return super.markCancelledIfNotDecided(sid, aid, tid, actor, now);
            }
        };

        AgentTool gatedTool = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("danger", "danger", emptySchema()); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.ok("done");
            }
        };

        LlmProvider provider = scriptedProvider(List.of(
                toolCallResponse("tc-q1", "danger", "{}"),
                textResponse("should-never-run")
        ));

        try (AgentRuntime rt = h.runtimeBuilder("pod-p05-q", provider, List.of(gatedTool))
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("*").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .approvalStore(failingApprovalStore)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .approvalStore(failingApprovalStore)
                     .baseRetryBackoff(Duration.ZERO)
                     .maxCleanupAttempts(2)
                     .build()) {

            TurnRecord t1 = dtr.submit(ALICE, TurnSubmission.builder("s-p05-q", "run danger").turnId("tq1").build());
            TurnRecord t2 = dtr.submit(ALICE, TurnSubmission.builder("s-p05-q", "successor").turnId("tq2").build());

            // Step 1: Turn 1 suspends waiting for approval
            assertTrue(dtr.processNextTurnOnce());
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, dtr.getTurn(ALICE, t1.turnId()).orElseThrow().status());

            // Cancel Turn 1 (note: in-memory requestCancel uses h.approvalStore; turn enters CANCEL_CLEANUP_PENDING)
            dtr.cancelTurn(ALICE, t1.turnId(), "user cancel");

            // Cleanup attempt 1 fails -> stays QUEUED in CANCEL_CLEANUP_PENDING
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord after1 = dtr.getTurn(ALICE, t1.turnId()).orElseThrow();
            assertEquals(TurnStatus.QUEUED, after1.status());
            assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, after1.continuationPhase());
            assertEquals(1, after1.checkpoint().cleanupAttempts());

            // Cleanup attempt 2 fails -> maxCleanupAttempts (2) exhausted -> session QUARANTINED!
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord after2 = dtr.getTurn(ALICE, t1.turnId()).orElseThrow();
            assertEquals(TurnStatus.FAILED, after2.status());
            assertEquals("CLEANUP_FAILED_QUARANTINED", after2.errorCode());
            assertTrue(h.turnStore.isQuarantined("s-p05-q"), "Session MUST be quarantined after cleanup budget exhaustion");

            // Successor Turn 2 MUST NEVER run on quarantined session!
            assertFalse(dtr.processNextTurnOnce());
            assertEquals(TurnStatus.QUEUED, dtr.getTurn(ALICE, t2.turnId()).orElseThrow().status());
            assertThrows(SessionQuarantinedException.class, () ->
                    dtr.submit(ALICE, TurnSubmission.text("s-p05-q", "new turn")));
        }
    }

    @Test
    void p05_cleanupFailureDuringReconciledStatePatchFlushBlocksSuccessorUntilTransientFaultClears() {
        TestHarness h = new TestHarness();
        AtomicBoolean failPatchFlushOnce = new AtomicBoolean(true);

        ToolExecutionJournal faultingFlushJournal = new DelegatingJournal(h.journal) {
            @Override
            public List<SessionEntry.StatePatchEntry> flushPendingReconciledStatePatches(
                    String s, DurableOwnership o, String tid, String aid, Instant n) {
                if (failPatchFlushOnce.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Transient DB outage during reconciled patch flush");
                }
                return super.flushPendingReconciledStatePatches(s, o, tid, aid, n);
            }
        };

        AgentTool mutTool = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("pay_bill", "pay", emptySchema()); }
            @Override public boolean readOnly() { return false; }
            @Override public ToolRecoveryPolicy recoveryPolicy() { return ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION; }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.ok("paid");
            }
        };

        LlmProvider provider = scriptedProvider(List.of(textResponse("successor-ok")));
        try (AgentRuntime rt = h.runtimeBuilder("pod-p05-flush", provider, List.of(mutTool))
                .toolExecutionJournal(faultingFlushJournal)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .toolExecutionJournal(faultingFlushJournal)
                     .reconciliationPolicy(TurnReconciliationPolicy.allowAll())
                     .baseRetryBackoff(Duration.ofSeconds(1))
                     .maxCleanupAttempts(3)
                     .build()) {

            TurnRecord t1 = dtr.submit(ALICE, TurnSubmission.builder("s-p05-flush", "pay").turnId("tf1").build());
            TurnRecord t2 = dtr.submit(ALICE, TurnSubmission.builder("s-p05-flush", "next").turnId("tf2").build());

            // Pre-seed suspended unknown effect with a reconciled state patch pending flush
            ClaimedTurn claimed = h.turnStore.claimNextRunnable("pod-crashed", Duration.ofSeconds(30), h.clock.instant()).orElseThrow();
            String asstId = "asst-flush-1";
            h.sessionStore.create(SessionHeader.builder("s-p05-flush")
                    .tenantId(ALICE.tenantId()).principalId(ALICE.id()).build());
            h.sessionStore.appendToLeafFenced("s-p05-flush", claimed.ownership().leaseFencingToken(),
                    p -> new SessionEntry.MessageEntry(asstId, p, h.clock.instant(),
                            new Message.AssistantMessage(
                                    List.of(new ContentBlock.ToolCallBlock("pf1", "pay_bill", "{}")),
                                    StopReason.TOOL_USE, TokenUsage.ZERO,
                                    Map.of("openhusky.durable.turnId", t1.turnId(),
                                            "openhusky.durable.executionIncarnation", t1.executionIncarnation(),
                                            "openhusky.durable.kind", "ASSISTANT", "openhusky.durable.step", 1))));
            ToolInvocationId inv = new ToolInvocationId(t1.turnId(), asstId, "pf1");
            h.journal.recordDispatched("s-p05-flush", claimed.ownership(), inv, 1, "pay_bill", null, "{}",
                    ToolInvocationId.sha256LowerHex("{}"), ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, h.clock.instant());
            ContinuationCheckpoint suspCp = claimed.turn().checkpoint().toBuilder()
                    .phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                    .stepInTurn(1).totalSteps(1).activeStepInProgress(true)
                    .lastCommittedEntryId(asstId).activeAssistantEntryId(asstId).unknownToolCallId("pf1").build();
            h.turnStore.suspend(t1.turnId(), claimed.ownership(), TurnStatus.SUSPENDED_UNKNOWN_EFFECT, suspCp, h.clock.instant());

            JournalResultPayload supplied = new JournalResultPayload(
                    1, List.of(new ContentBlock.TextBlock("paid-reconciled")), false,
                    "billing", Map.of("paid", true), Map.of(), null, null);
            dtr.reconcileUnknownEffect(ALICE, t1.turnId(), inv,
                    ReconciliationResolution.supplyResult(supplied, "confirmed"));
            dtr.cancelTurn(ALICE, t1.turnId(), "cancel with pending reconciled patch");

            // Attempt 1: patch flush throws -> Turn 1 stays QUEUED in CANCEL_CLEANUP_PENDING; Turn 2 blocked!
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord t1After1 = dtr.getTurn(ALICE, t1.turnId()).orElseThrow();
            assertEquals(TurnStatus.QUEUED, t1After1.status());
            assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, t1After1.continuationPhase());
            assertFalse(dtr.processNextTurnOnce(), "Turn 2 MUST NOT run before reconciled patch flush succeeds");

            // Advance past backoff; transient fault has cleared -> cleanup flushes patch and releases head!
            h.clock.advance(Duration.ofSeconds(5));
            assertTrue(dtr.processNextTurnOnce());
            assertEquals(TurnStatus.CANCELLED, dtr.getTurn(ALICE, t1.turnId()).orElseThrow().status());
            assertEquals(Boolean.TRUE, h.sessionStore.loadHead("s-p05-flush").orElseThrow()
                    .snapshot().state().get("billing").get("paid"));

            // NOW Turn 2 runs cleanly!
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord t2Done = dtr.getTurn(ALICE, t2.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, t2Done.status());
            assertEquals("successor-ok", t2Done.finalOutputText());
        }
    }

    // =========================================================================
    // P0-6: Subagent observer rejects spoofed metadata without valid binding
    // =========================================================================

    @Test
    void remoteObserverAcceptsOnlyPersistedChildTurnIncludingAfterResume() {
        TestHarness h = new TestHarness();
        var tasks = new InMemoryBackgroundTaskStore();
        var provider = scriptedProvider(List.of(textResponse("first"), textResponse("second")));
        try (var a = h.runtimeBuilder("a", provider, List.of()).build();
             var b = h.runtimeBuilder("b", provider, List.of()).build();
             var submitter = DurableTurnRuntime.builder(a).clock(h.clock).autoStart(false).build();
             var worker = DurableTurnRuntime.builder(b).clock(h.clock).autoStart(false).build();
             var origin = BackgroundSubagentManager.builder(a).taskStore(tasks).clock(h.clock)
                     .durableTurnRuntime(submitter).build();
             var remote = BackgroundSubagentManager.builder(b).taskStore(tasks).clock(h.clock)
                     .durableTurnRuntime(worker).build()) {
            var signal = dev.openhusky.ai.provider.AbortSignal.none();
            var ctx = new ToolContext("parent", "run", "call", ALICE, signal, msg -> {}, Map.of(), Map.of());
            var launched = origin.launchOrWait(ctx, "worker", a, "one", null, false, 2, 0,
                    SubagentDeliveryMode.QUIET, ParentClosePolicy.DETACH);
            String task = (String) launched.details().get("taskId");
            var record = tasks.get(task).orElseThrow();
            var real = h.turnStore.findActiveTurn(record.childSessionId()).orElseThrow();
            var forged = worker.submit(ALICE, TurnSubmission.builder(real.sessionId(), "fake")
                    .source(real.source()).metadata(real.metadata()).build());
            worker.cancelTurn(ALICE, forged.turnId(), "fake");
            assertEquals(BackgroundTaskStatus.RUNNING, tasks.get(task).orElseThrow().status());
            assertEquals(real.turnId(), record.details().get("durableTurnId"));
            assertTrue(worker.processNextTurnOnce());
            assertEquals("first", tasks.get(task).orElseThrow().resultText());

            remote.registerSubagent("worker", b, worker);
            assertFalse(remote.sendToTask("parent", ALICE, task, "two", 0, signal).isError());
            var resumed = h.turnStore.findActiveTurn(record.childSessionId()).orElseThrow();
            assertNotEquals(real.turnId(), resumed.turnId());
            assertEquals(resumed.turnId(), tasks.get(task).orElseThrow().details().get("durableTurnId"));
            assertTrue(submitter.processNextTurnOnce());
            assertEquals("second", tasks.get(task).orElseThrow().resultText());
            assertFalse(remote.sendToTask("parent", ALICE, task, "cancel me", 0, signal).isError());
            assertTrue(remote.stopTask("parent", ALICE, task, "stop"));
            assertTrue(h.controlPlane.pollAbort(real.sessionId(), "replacement").isEmpty());
        }
    }

    @Test
    void p06_subagentObserverRejectsSpoofedTurnWithMatchingTaskIdMetadata() {
        TestHarness h2 = new TestHarness();
        InMemoryBackgroundTaskStore taskStore2 = new InMemoryBackgroundTaskStore();
        LlmProvider provider2 = (req, sig, onEvent) -> {
            String lastUser = "";
            for (Message m : req.messages()) {
                if (m instanceof Message.UserMessage um) {
                    lastUser = um.plainText();
                }
            }
            return textResponse("reply:" + lastUser);
        };

        try (AgentRuntime parentRt = h2.runtimeBuilder("pod-parent-2", provider2, List.of())
                .sessionAccessPolicy(SessionAccessPolicy.UNRESTRICTED)
                .build();
             DurableTurnRuntime childDtr = DurableTurnRuntime.builder(parentRt)
                     .autoStart(false).clock(h2.clock)
                     .build();
             BackgroundSubagentManager mgr = BackgroundSubagentManager.builder(parentRt)
                     .durableTurnRuntime(childDtr)
                     .taskStore(taskStore2)
                     .clock(h2.clock)
                     .build()) {

            mgr.registerSubagent("worker", parentRt, childDtr);
            parentRt.sessionStore().create(SessionHeader.builder("parent-s2")
                    .tenantId(ALICE.tenantId()).principalId(ALICE.id()).build());

            ToolContext toolCtx = new ToolContext(
                    "parent-s2", "parent-run-2", "call-2", ALICE,
                    dev.openhusky.ai.provider.AbortSignal.none(), msg -> {}, Map.of(), Map.of());
            ToolResult launched = mgr.launchOrWait(
                    toolCtx, "worker", parentRt, "authentic-work", null, false, 2, 0,
                    SubagentDeliveryMode.QUIET, ParentClosePolicy.DETACH);
            assertFalse(launched.isError(), "Expected launch to succeed, got: " + launched.plainText());
            String realTaskId = (String) launched.details().get("taskId");
            String realChildSessionId = (String) launched.details().get("childSessionId");
            assertNotNull(realTaskId);
            assertNotNull(realChildSessionId);

            // Submit 3 forged turns with earlier nextAttemptAt so they execute BEFORE the real child turn!
            // (a) wrong session
            childDtr.submit(ALICE, TurnSubmission.builder("spoof-wrong-session", "spoof-1")
                    .source(BackgroundSubagentManager.SOURCE_SUBAGENT)
                    .metadata(Map.of("openhusky.subagent.taskId", realTaskId))
                    .nextAttemptAt(h2.clock.instant().minusSeconds(30))
                    .build());
            // (b) wrong tenant/principal
            childDtr.submit(BOB, TurnSubmission.builder("spoof-wrong-tenant", "spoof-2")
                    .source(BackgroundSubagentManager.SOURCE_SUBAGENT)
                    .metadata(Map.of("openhusky.subagent.taskId", realTaskId))
                    .nextAttemptAt(h2.clock.instant().minusSeconds(20))
                    .build());
            // (c) same childSessionId & same tenant/principal, but WRONG turnId (forged turn queued behind real turn)
            // Execute spoof 1 & 2 first:
            assertTrue(childDtr.processNextTurnOnce());
            assertEquals(BackgroundTaskStatus.RUNNING, taskStore2.get(realTaskId).orElseThrow().status(),
                    "Spoofed turn from wrong session MUST NOT complete or corrupt real task");

            assertTrue(childDtr.processNextTurnOnce());
            assertEquals(BackgroundTaskStatus.RUNNING, taskStore2.get(realTaskId).orElseThrow().status(),
                    "Spoofed turn from wrong tenant MUST NOT complete or corrupt real task");

            // Execute authentic child turn -> NOW the real task transitions to COMPLETED with authentic output!
            assertTrue(childDtr.processNextTurnOnce());
            BackgroundTaskRecord completed = taskStore2.get(realTaskId).orElseThrow();
            assertEquals(BackgroundTaskStatus.COMPLETED, completed.status());
            assertEquals("reply:authentic-work", completed.resultText());
        }
    }

    // =========================================================================
    // P0-7: Purged turn ID reused in same session MUST NOT replay old answer
    // =========================================================================

    @Test
    void p07_purgedTurnIdReusedInSameSessionInvokesLlmInsteadOfReplayingOldAnswer() {
        TestHarness h = new TestHarness();
        AtomicInteger llmCalls = new AtomicInteger();
        LlmProvider provider = (req, sig, onEvent) -> {
            int n = llmCalls.incrementAndGet();
            return textResponse("answer-" + n);
        };

        try (AgentRuntime rt = h.runtimeBuilder("pod-p07", provider, List.of()).build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .turnRetention(Duration.ofSeconds(10))
                     .build()) {

            // 1. Submit and complete turn T1
            TurnRecord first = dtr.submit(ALICE, TurnSubmission.builder("s-p07", "first prompt")
                    .turnId("T1").build());
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord firstDone = dtr.getTurn(ALICE, "T1").orElseThrow();
            assertEquals(TurnStatus.COMPLETED, firstDone.status());
            assertEquals("answer-1", firstDone.finalOutputText());
            assertEquals(1, llmCalls.get());

            // 2. Purge terminal turn T1
            h.clock.advance(Duration.ofSeconds(60));
            assertEquals(1, dtr.purgeExpiredOnce());
            assertTrue(dtr.getTurn(ALICE, "T1").isEmpty());

            // 3. Re-submit a brand new prompt with the SAME turnId = "T1" in the SAME session!
            TurnRecord second = dtr.submit(ALICE, TurnSubmission.builder("s-p07", "second prompt")
                    .turnId("T1").build());
            assertNotEquals(first.executionIncarnation(), second.executionIncarnation(),
                    "Fresh admission MUST allocate a distinct executionIncarnation");

            assertTrue(dtr.processNextTurnOnce());
            TurnRecord secondDone = dtr.getTurn(ALICE, "T1").orElseThrow();
            assertEquals(TurnStatus.COMPLETED, secondDone.status());
            assertEquals(2, llmCalls.get(), "LLM MUST be invoked for the new incarnation instead of replaying old history");
            assertEquals("answer-2", secondDone.finalOutputText());
        }
    }

    // =========================================================================
    // P1-9: Resolver failure respects maxAttempts & outer catch preserves checkpoint
    // =========================================================================

    @Test
    void p19_permanentlyFailingResolverRespectsMaxAttemptsAndCleanupSkipsResolver() {
        TestHarness h = new TestHarness();
        AtomicInteger resolverCalls = new AtomicInteger();

        // Notice: AgentRuntime has NO default LlmClient or ModelSpec — purely relying on RunOptionsResolver!
        try (AgentRuntime rt = AgentRuntime.builder()
                .instanceId("pod-p19")
                .sessionStore(h.sessionStore)
                .leaseManager(h.leaseManager)
                .controlPlane(h.controlPlane)
                .turnStore(h.turnStore)
                .toolExecutionJournal(h.journal)
                .approvalStore(h.approvalStore)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .defaultMaxAttempts(1)
                     .runOptionsResolver(ctx -> {
                         resolverCalls.incrementAndGet();
                         throw new IllegalStateException("Vault down Authorization: Bearer sk-secret-token-999999");
                     })
                     .build()) {

            TurnRecord submitted = dtr.submit(ALICE, TurnSubmission.text("s-p19", "hello"));
            assertEquals(1, submitted.maxAttempts());

            // Single claim MUST fail permanently and finish cleanup WITHOUT re-invoking the broken resolver!
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord done = dtr.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.FAILED, done.status());
            assertEquals(ContinuationPhase.TERMINAL, done.continuationPhase());
            assertEquals(1, resolverCalls.get(), "Broken resolver MUST NOT be retried infinitely or invoked during cleanup");
            assertFalse(dtr.processNextTurnOnce(), "No further retries should be queued");

            // Also verify P1-15: secret from resolver exception NEVER persisted or exposed
            assertNotNull(done.errorMessage());
            assertFalse(done.errorMessage().contains("sk-secret-token-999999"));
            assertFalse(done.errorMessage().contains("Bearer"));
            TurnView view = done.toView();
            assertFalse(view.errorMessage().contains("sk-secret-token-999999"));
        }
    }

    @Test
    void p19_outerWorkerCatchPreservesLatestPersistedCheckpointInsteadOfStaleClaimCheckpoint() {
        TestHarness h = new TestHarness();
        AtomicBoolean injectMarkTerminalError = new AtomicBoolean(true);

        TurnStore faultingStore = new DelegatingTurnStore(h.turnStore) {
            @Override
            public TurnRecord markTerminal(String turnId, DurableOwnership o, TurnStatus s,
                                           ContinuationCheckpoint cp, RunTerminationReason r,
                                           String fo, String ec, String em, Instant n) {
                if (injectMarkTerminalError.compareAndSet(true, false)) {
                    throw new RuntimeException("Transient DB glitch right at markTerminal");
                }
                return super.markTerminal(turnId, o, s, cp, r, fo, ec, em, n);
            }
        };

        LlmProvider provider = scriptedProvider(List.of(textResponse("final-answer")));
        try (AgentRuntime rt = h.runtimeBuilder("pod-p19-cp", provider, List.of())
                .turnStore(faultingStore)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .turnStore(faultingStore)
                     .baseRetryBackoff(Duration.ZERO)
                     .build()) {

            TurnRecord submitted = dtr.submit(ALICE, TurnSubmission.text("s-p19-cp", "hi"));
            assertTrue(dtr.processNextTurnOnce());

            // Outer catch ran requeueForRetry — checkpoint MUST have advanced to FINALIZATION_PENDING, NOT regressed to PROCESS_INPUT_PENDING!
            TurnRecord requeued = dtr.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.QUEUED, requeued.status());
            assertEquals(ContinuationPhase.FINALIZATION_PENDING, requeued.continuationPhase(),
                    "Outer catch MUST preserve latest persisted checkpoint instead of stale claim-time checkpoint");
            assertNotNull(requeued.checkpoint().lastCommittedEntryId());

            // Retry finishes directly from FINALIZATION_PENDING without re-invoking LLM!
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord done = dtr.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals("final-answer", done.finalOutputText());
        }
    }

    // =========================================================================
    // P1-10: Approved decisions preserved across RESOLVED-to-dispatch crash window
    // =========================================================================

    @Test
    void p110_crashAfterApprovalResolvedBeforeDispatchPreservesModifiedArgsWithoutDuplicateApproval() {
        TestHarness h = new TestHarness();
        AtomicBoolean crashBeforeDispatch = new AtomicBoolean(true);
        AtomicReference<Map<String, Object>> observedArgs = new AtomicReference<>();
        AtomicInteger approvalEntriesAppended = new AtomicInteger();

        ToolExecutionJournal crashJournal = new DelegatingJournal(h.journal) {
            @Override
            public JournalEntry recordDispatched(String s, DurableOwnership o, ToolInvocationId id, int step,
                                                 String tn, String a, String args, String dig,
                                                 ToolRecoveryPolicy p, Instant n) {
                if (crashBeforeDispatch.compareAndSet(true, false)) {
                    // Crash right AFTER PendingApprovalEntry(STATUS_RESOLVED) was appended, BEFORE recordDispatched!
                    throw new DurableInfrastructureException("Crash in RESOLVED-to-dispatch window");
                }
                return super.recordDispatched(s, o, id, step, tn, a, args, dig, p, n);
            }
        };

        AgentTool deployTool = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("deploy", "deploy", emptySchema()); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                observedArgs.set(args);
                return ToolResult.ok("deployed:" + args.get("env"));
            }
        };

        LlmProvider provider = scriptedProvider(List.of(
                toolCallResponse("tc-dep", "deploy", "{\"env\":\"prod\"}"),
                textResponse("deploy finished")
        ));

        try (AgentRuntime rt = h.runtimeBuilder("pod-p110-mod", provider, List.of(deployTool))
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("*").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .toolExecutionJournal(crashJournal)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .toolExecutionJournal(crashJournal)
                     .baseRetryBackoff(Duration.ZERO)
                     .build()) {

            TurnRecord submitted = dtr.submit(ALICE, TurnSubmission.text("s-p110-mod", "deploy it"));
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord suspended = dtr.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.SUSPENDED_WAITING_APPROVAL, suspended.status());
            String approvalId = suspended.checkpoint().activeApprovalId();
            assertNotNull(approvalId);

            // Approve with MODIFIED args: change prod -> staging
            dtr.resumeApproval(ALICE, submitted.turnId(), approvalId,
                    ApprovalDecision.approveOnceWithModifiedArgs("{\"env\":\"staging\"}"));

            // Attempt 2 crashes AFTER STATUS_RESOLVED is appended, BEFORE recordDispatched!
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord afterCrash = dtr.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.QUEUED, afterCrash.status());
            assertEquals(ContinuationPhase.APPROVAL_DECISION_READY, afterCrash.continuationPhase());
            assertEquals(approvalId, afterCrash.checkpoint().activeApprovalId());
            assertNull(observedArgs.get());

            // Attempt 3 recovers cleanly, honors modified args WITHOUT requesting a second approval!
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord done = dtr.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals("deploy finished", done.finalOutputText());
            assertNotNull(observedArgs.get());
            assertEquals("staging", observedArgs.get().get("env"),
                    "Recovery MUST honor user's modified args from RESOLVED approval");

            // Ensure only 1 unique approvalId ever existed on the branch
            for (SessionEntry e : h.sessionStore.getActiveBranch("s-p110-mod")) {
                if (e instanceof SessionEntry.PendingApprovalEntry pae
                        && SessionEntry.PendingApprovalEntry.STATUS_PENDING.equals(pae.status())) {
                    approvalEntriesAppended.incrementAndGet();
                }
            }
            assertEquals(1, approvalEntriesAppended.get(), "MUST NOT generate a duplicate approval request");
        }
    }

    @Test
    void p110_crashAfterApprovalResolvedBeforeRejectionJournalCommitPreservesRejection() {
        TestHarness h = new TestHarness();
        AtomicBoolean crashBeforeRejectCommit = new AtomicBoolean(true);
        AtomicInteger toolExecutions = new AtomicInteger();

        ToolExecutionJournal crashJournal = new DelegatingJournal(h.journal) {
            @Override
            public JournalCommitResult recordFinishedAtomic(String s, DurableOwnership o, ToolInvocationId id, int step,
                                                            String tn, String a, String args, String dig,
                                                            ToolRecoveryPolicy p, JournalEntryStatus st,
                                                            JournalResultPayload pay, HandoffCommitSpec ho, Instant n) {
                if (crashBeforeRejectCommit.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Crash right after STATUS_RESOLVED before reject journal");
                }
                return super.recordFinishedAtomic(s, o, id, step, tn, a, args, dig, p, st, pay, ho, n);
            }
        };

        AgentTool deleteTool = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("delete_all", "del", emptySchema()); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                toolExecutions.incrementAndGet();
                return ToolResult.ok("deleted");
            }
        };

        LlmProvider provider = scriptedProvider(List.of(
                toolCallResponse("tc-del", "delete_all", "{}"),
                textResponse("acknowledged rejection")
        ));

        try (AgentRuntime rt = h.runtimeBuilder("pod-p110-rej", provider, List.of(deleteTool))
                .permissionPolicy(PermissionPolicy.failClosed().requireApproval("*").build())
                .approvalMode(ApprovalMode.SUSPEND)
                .toolExecutionJournal(crashJournal)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .toolExecutionJournal(crashJournal)
                     .baseRetryBackoff(Duration.ZERO)
                     .build()) {

            TurnRecord submitted = dtr.submit(ALICE, TurnSubmission.text("s-p110-rej", "delete everything"));
            assertTrue(dtr.processNextTurnOnce());
            String approvalId = dtr.getTurn(ALICE, submitted.turnId()).orElseThrow().checkpoint().activeApprovalId();

            dtr.resumeApproval(ALICE, submitted.turnId(), approvalId, ApprovalDecision.reject("too risky"));

            // Attempt 2 crashes after STATUS_RESOLVED before recording FAILED journal entry
            assertTrue(dtr.processNextTurnOnce());
            assertEquals(TurnStatus.QUEUED, dtr.getTurn(ALICE, submitted.turnId()).orElseThrow().status());

            // Attempt 3 recovers and honors REJECT without re-asking approval or executing tool
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord done = dtr.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals("acknowledged rejection", done.finalOutputText());
            assertEquals(0, toolExecutions.get());
        }
    }

    // =========================================================================
    // P1-11: Late steering crash recovery, durable InputGuardrail on STEER/INJECT,
    //        and two-phase clustered inline wakeup commands
    // =========================================================================

    @Test
    void p111_crashAfterLateSteeringCommitBeforeContinuationCheckpointResumesModelLoop() {
        TestHarness h = new TestHarness();
        AtomicBoolean crashOnContinueCheckpoint = new AtomicBoolean(true);
        AtomicInteger llmCalls = new AtomicInteger();

        TurnStore crashStore = new DelegatingTurnStore(h.turnStore) {
            @Override
            public TurnRecord updateCheckpoint(String turnId, DurableOwnership o,
                                               ContinuationCheckpoint cp, Instant n) {
                // Crash when trying to persist continuation checkpoint right AFTER late steering was committed!
                if (cp.phase() == ContinuationPhase.CALL_MODEL_PENDING
                        && cp.stepInTurn() == 1
                        && crashOnContinueCheckpoint.compareAndSet(true, false)) {
                    throw new DurableInfrastructureException("Crash after late STEER commit, before continuation checkpoint");
                }
                return super.updateCheckpoint(turnId, o, cp, n);
            }
        };

        LlmProvider provider = (req, sig, onEvent) -> {
            int n = llmCalls.incrementAndGet();
            if (n == 1) {
                // Publish late steering right before step 1 finishes
                h.controlPlane.publish(new RunControlPlane.Command.Steer(
                        "steer-late-1", "s-p111-steer", "Actually answer in French", ALICE.id(), h.clock.instant(), null));
                return textResponse("initial-english-answer");
            }
            boolean sawSteering = req.messages().stream()
                    .anyMatch(m -> m instanceof Message.UserMessage um && um.plainText().contains("French"));
            return textResponse(sawSteering ? "bonjour-steered-answer" : "missed-steering");
        };

        try (AgentRuntime rt = h.runtimeBuilder("pod-p111-steer", provider, List.of())
                .turnStore(crashStore)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .turnStore(crashStore)
                     .baseRetryBackoff(Duration.ZERO)
                     .build()) {

            TurnRecord submitted = dtr.submit(ALICE, TurnSubmission.text("s-p111-steer", "greet me"));

            // Attempt 1 crashes right after committing late STEER message & control command, before checkpoint!
            assertTrue(dtr.processNextTurnOnce());
            assertEquals(TurnStatus.QUEUED, dtr.getTurn(ALICE, submitted.turnId()).orElseThrow().status());
            assertEquals(1, llmCalls.get());

            // Attempt 2 recovers: MUST see committed STEER after existingAssistant and invoke LLM step 2!
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord done = dtr.getTurn(ALICE, submitted.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, done.status());
            assertEquals(2, llmCalls.get(), "Recovery MUST invoke model a 2nd time for committed late steering");
            assertEquals("bonjour-steered-answer", done.finalOutputText());
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "STEER,PERSIST_REDACTED", "STEER,PERSIST_REFUSAL_ONLY", "STEER,OMIT",
            "INJECT,PERSIST_REDACTED", "INJECT,PERSIST_REFUSAL_ONLY", "INJECT,OMIT"})
    void crashBeforeBlockedFinalizationAfterBatch(String type, InputGuardrail.HistoryPolicy policy) {
        var h = new TestHarness();
        var crash = new AtomicBoolean(true);
        var calls = new AtomicInteger();
        var store = new DelegatingTurnStore(h.turnStore) {
            @Override public TurnRecord updateCheckpoint(String id, DurableOwnership owner,
                                                         ContinuationCheckpoint cp, Instant now) {
                if (cp.phase() == ContinuationPhase.FINALIZATION_PENDING
                        && cp.pendingTerminationReason() == RunTerminationReason.GUARDRAIL_BLOCKED
                        && crash.getAndSet(false)) {
                    throw new DurableInfrastructureException("before finalization");
                }
                return super.updateCheckpoint(id, owner, cp, now);
            }
        };
        var guard = new InputGuardrail() {
            public String name() { return "block"; }
            public Result evaluate(Context ctx) {
                return ctx.message().plainText().contains("forbidden")
                        ? Result.block("BLOCKED", "reason", "refused", policy) : Result.allow();
            }
        };
        var tool = new AgentTool() {
            public ToolSpec spec() { return new ToolSpec("read", "read", emptySchema()); }
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) { return ToolResult.ok("ok"); }
        };
        LlmProvider provider = (req, sig, sink) -> {
            if (calls.incrementAndGet() > 1) return textResponse("unexpected");
            if ("STEER".equals(type)) {
                h.controlPlane.publish(new RunControlPlane.Command.Steer("cmd", "s", "forbidden", ALICE.id(), h.clock.instant()));
            } else {
                h.controlPlane.publish(new RunControlPlane.Command.Inject("cmd", "s", "forbidden", "external",
                        Map.of(), true, ALICE.id(), h.clock.instant()));
            }
            return toolCallResponse("call", "read", "{}");
        };
        try (var rt = h.runtimeBuilder("pod", provider, List.of(tool)).turnStore(store).inputGuardrail(guard).build();
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).clock(h.clock).turnStore(store)
                     .baseRetryBackoff(Duration.ZERO).build()) {
            var t = worker.submit(ALICE, TurnSubmission.text("s", "start"));
            assertTrue(worker.processNextTurnOnce());
            assertFalse(crash.get());
            assertEquals(TurnStatus.QUEUED, store.getTurn(t.turnId()).orElseThrow().status());
            assertTrue(worker.processNextTurnOnce());
            var done = store.getTurn(t.turnId()).orElseThrow();
            assertEquals(RunTerminationReason.GUARDRAIL_BLOCKED, done.terminationReason());
            assertEquals("refused", done.finalOutputText());
            assertEquals(1, calls.get());
            assertFalse(h.sessionStore.getAllEntries("s").toString().contains("forbidden"));
        }
    }

    @Test
    void p111_durableSteeringAndInjectionEnforceInputGuardrails() {
        TestHarness h = new TestHarness();
        AtomicInteger llmCalls = new AtomicInteger();

        InputGuardrail blockForbidden = new InputGuardrail() {
            @Override public String name() { return "block-forbidden"; }
            @Override public Result evaluate(Context ctx) {
                if (ctx.message().plainText().contains("FORBIDDEN")) {
                    return new Result.Block("BLOCKED_INPUT", "Forbidden mid-turn content",
                            "Blocked by guardrail", HistoryPolicy.PERSIST_REFUSAL_ONLY);
                }
                return InputGuardrail.Result.allow();
            }
        };

        LlmProvider provider = (req, sig, onEvent) -> {
            int n = llmCalls.incrementAndGet();
            if (n == 1) {
                h.controlPlane.publish(new RunControlPlane.Command.Steer(
                        "steer-bad", "s-p111-gr-steer", "FORBIDDEN steer", ALICE.id(), h.clock.instant(), null));
                return textResponse("step1-ok");
            }
            if (n == 2) {
                h.controlPlane.publish(new RunControlPlane.Command.Inject(
                        "inject-bad", "s-p111-gr-inject", "FORBIDDEN inject", "EXTERNAL",
                        Map.of(), true, ALICE.id(), h.clock.instant(), null));
                return textResponse("step1-ok-inject");
            }
            return textResponse("should-never-be-called");
        };

        try (AgentRuntime rt = h.runtimeBuilder("pod-p111-gr", provider, List.of())
                .inputGuardrail(blockForbidden)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .build()) {

            // 1. Guardrail blocks durable STEER
            TurnRecord tSteer = dtr.submit(ALICE, TurnSubmission.text("s-p111-gr-steer", "safe start"));
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord doneSteer = dtr.getTurn(ALICE, tSteer.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, doneSteer.status());
            assertEquals(RunTerminationReason.GUARDRAIL_BLOCKED, doneSteer.terminationReason());
            assertEquals("Blocked by guardrail", doneSteer.finalOutputText());
            assertEquals(1, llmCalls.get(), "Blocked STEER MUST NOT invoke LLM a second time");

            // 2. Guardrail blocks durable INJECT
            TurnRecord tInject = dtr.submit(ALICE, TurnSubmission.text("s-p111-gr-inject", "safe start 2"));
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord doneInject = dtr.getTurn(ALICE, tInject.turnId()).orElseThrow();
            assertEquals(TurnStatus.COMPLETED, doneInject.status());
            assertEquals(RunTerminationReason.GUARDRAIL_BLOCKED, doneInject.terminationReason());
            assertEquals("Blocked by guardrail", doneInject.finalOutputText());
            assertEquals(2, llmCalls.get(), "Blocked INJECT MUST NOT invoke LLM a second time");
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = InputGuardrail.HistoryPolicy.class,
            names = {"PERSIST_REDACTED", "OMIT"})
    void steeringBlockSurvivesPartialHistoryOrLostCheckpointAck(InputGuardrail.HistoryPolicy policy) {
        var crash = new AtomicBoolean(true);
        var h = new TestHarness(new DelegatingSessionStore(new InMemorySessionStore()) {
            @Override public SessionEntry appendToLeafFenced(String id, long token, Function<String, SessionEntry> factory) {
                var entry = super.appendToLeafFenced(id, token, factory);
                if (entry instanceof SessionEntry.MessageEntry me
                        && Boolean.TRUE.equals(me.message().metadata().get("guardrailRedacted"))
                        && crash.getAndSet(false)) {
                    throw new DurableInfrastructureException("after redaction");
                }
                return entry;
            }
        });
        var store = new DelegatingTurnStore(h.turnStore) {
            @Override public TurnRecord updateCheckpoint(String id, DurableOwnership owner,
                                                         ContinuationCheckpoint cp, Instant now) {
                var saved = super.updateCheckpoint(id, owner, cp, now);
                if (policy == InputGuardrail.HistoryPolicy.OMIT && cp.phase() == ContinuationPhase.FINALIZATION_PENDING
                        && cp.pendingTerminationReason() == RunTerminationReason.GUARDRAIL_BLOCKED && crash.getAndSet(false)) {
                    throw new DurableInfrastructureException("lost checkpoint acknowledgement");
                }
                return saved;
            }
        };
        var calls = new AtomicInteger();
        LlmProvider provider = (req, sig, sink) -> {
            if (calls.incrementAndGet() == 1) {
                h.controlPlane.publish(new RunControlPlane.Command.Steer("cmd", "s", "forbidden", ALICE.id(), h.clock.instant()));
            }
            return textResponse("model answer");
        };
        var guard = new InputGuardrail() {
            public String name() { return "block"; }
            public Result evaluate(Context ctx) {
                return ctx.message().plainText().contains("forbidden")
                        ? Result.block("BLOCKED", "reason", "configured refusal", policy) : Result.allow();
            }
        };
        try (var rt = h.runtimeBuilder("pod", provider, List.of()).turnStore(store).inputGuardrail(guard).build();
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).clock(h.clock).baseRetryBackoff(Duration.ZERO).build()) {
            var turn = worker.submit(ALICE, TurnSubmission.text("s", "start"));
            assertTrue(worker.processNextTurnOnce());
            assertFalse(crash.get());
            var saved = worker.getTurn(ALICE, turn.turnId()).orElseThrow();
            assertEquals(ContinuationPhase.FINALIZATION_PENDING, saved.checkpoint().phase());
            assertEquals("configured refusal", saved.checkpoint().pendingFinalOutputText());
            assertTrue(worker.processNextTurnOnce());
            var done = worker.getTurn(ALICE, turn.turnId()).orElseThrow();
            assertEquals(RunTerminationReason.GUARDRAIL_BLOCKED, done.terminationReason());
            assertEquals("configured refusal", done.finalOutputText());
            assertEquals(1, calls.get());
            var messages = h.sessionStore.getAllEntries("s").stream().filter(SessionEntry.MessageEntry.class::isInstance)
                    .map(entry -> ((SessionEntry.MessageEntry) entry).message()).toList();
            int expected = policy == InputGuardrail.HistoryPolicy.OMIT ? 0 : 1;
            assertEquals(expected, messages.stream().filter(msg -> Boolean.TRUE.equals(msg.metadata().get("guardrailRedacted"))).count());
            assertEquals(expected, messages.stream().filter(msg -> msg instanceof Message.AssistantMessage answer
                    && "configured refusal".equals(answer.plainText())).count());
            assertFalse(messages.toString().contains("forbidden"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"checkpoint", "refusal", "legacy-model-step"})
    void outputRefusalSurvivesCrashWithoutAnotherModelCall(String boundary) {
        String refusal = "  configured refusal  ";
        var crash = new AtomicBoolean(true);
        var h = new TestHarness(new DelegatingSessionStore(new InMemorySessionStore()) {
            @Override public SessionEntry appendToLeafFenced(String id, long token, Function<String, SessionEntry> factory) {
                var entry = super.appendToLeafFenced(id, token, factory);
                if (!boundary.equals("checkpoint") && entry instanceof SessionEntry.MessageEntry me
                        && Boolean.TRUE.equals(me.message().metadata().get("guardrailBlocked")) && crash.getAndSet(false)) {
                    throw new DurableInfrastructureException("after refusal");
                }
                return entry;
            }
        });
        var store = new DelegatingTurnStore(h.turnStore) {
            private ContinuationCheckpoint modelStep;
            @Override public TurnRecord updateCheckpoint(String id, DurableOwnership owner,
                                                         ContinuationCheckpoint cp, Instant now) {
                if (cp.phase() == ContinuationPhase.CALL_MODEL_PENDING) modelStep = cp;
                var saved = super.updateCheckpoint(id, owner, cp, now);
                if (boundary.equals("checkpoint") && cp.phase() == ContinuationPhase.FINALIZATION_PENDING
                        && cp.pendingTerminationReason() == RunTerminationReason.GUARDRAIL_BLOCKED && crash.getAndSet(false)) {
                    throw new DurableInfrastructureException("after checkpoint");
                }
                return saved;
            }

            @Override public TurnRecord requeueForRetry(String id, DurableOwnership owner, ContinuationCheckpoint cp,
                                                         Duration delay, String code, String message, Instant now) {
                // 模拟旧版本已写入拒绝消息但仍停在模型步骤的存量回合。
                return super.requeueForRetry(id, owner, boundary.equals("legacy-model-step") ? modelStep : cp,
                        delay, code, message, now);
            }
        };
        var calls = new AtomicInteger();
        LlmProvider provider = (req, signal, sink) -> {
            if (calls.incrementAndGet() == 1) sink.accept(new StreamEvent.TextDelta("blocked"));
            return textResponse("unblocked");
        };
        OutputStreamGuardrail guard = ctx -> new OutputStreamGuardrail.Session() {
            public OutputStreamGuardrail.ChunkAction onChunk(OutputStreamGuardrail.Channel channel, String delta) {
                return OutputStreamGuardrail.ChunkAction.block("BLOCK", "reason", refusal, false);
            }
            public OutputStreamGuardrail.FinalAction onComplete(OutputStreamGuardrail.Channel channel) {
                return OutputStreamGuardrail.FinalAction.pass();
            }
        };
        try (var rt = h.runtimeBuilder("pod", provider, List.of()).turnStore(store).outputStreamGuardrail(guard).build();
             var worker = DurableTurnRuntime.builder(rt).autoStart(false).clock(h.clock).baseRetryBackoff(Duration.ZERO).build()) {
            var turn = worker.submit(ALICE, TurnSubmission.text("s", "start"));
            assertTrue(worker.processNextTurnOnce());
            assertFalse(crash.get());
            var saved = store.getTurn(turn.turnId()).orElseThrow().checkpoint();
            if (!boundary.equals("legacy-model-step")) {
                assertEquals(ContinuationPhase.FINALIZATION_PENDING, saved.phase());
                assertEquals(refusal, saved.pendingFinalOutputText());
            } else {
                assertEquals(ContinuationPhase.CALL_MODEL_PENDING, saved.phase());
            }
            assertEquals(boundary.equals("checkpoint") ? 0 : 1, h.sessionStore.getAllEntries("s").stream()
                    .filter(e -> e instanceof SessionEntry.MessageEntry me && me.message() instanceof Message.AssistantMessage).count());
            assertTrue(worker.processNextTurnOnce());
            var done = worker.getTurn(ALICE, turn.turnId()).orElseThrow();
            assertEquals(1, calls.get());
            assertEquals(RunTerminationReason.GUARDRAIL_BLOCKED, done.terminationReason());
            assertEquals(refusal, done.finalOutputText());
            assertEquals(List.of(refusal), h.sessionStore.getAllEntries("s").stream()
                    .filter(SessionEntry.MessageEntry.class::isInstance).map(e -> ((SessionEntry.MessageEntry) e).message())
                    .filter(Message.AssistantMessage.class::isInstance).map(m -> ((Message.AssistantMessage) m).plainText()).toList());
        }
    }

    @Test
    void releaseFailureLogsOnlySanitizedContext() throws Exception {
        var h = new TestHarness();
        var cp = new DelegatingControlPlane(h.controlPlane) {
            int releases;
            @Override public int releaseInFlightForStaleGeneration(String sid, String tid, long generation,
                                                                    Collection<String> committed) {
                if (++releases == 2) throw new IllegalStateException("release failed Bearer testSecret");
                return super.releaseInFlightForStaleGeneration(sid, tid, generation, committed);
            }
        };
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AgentRuntime.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try (var rt = h.runtimeBuilder("pod", scriptedProvider(List.of()), List.of()).controlPlane(cp)
                .runOptionsResolver(ctx -> { throw new IllegalStateException("resolver unavailable"); }).build()) {
            h.sessionStore.create(SessionHeader.builder("s").tenantId(ALICE.tenantId()).principalId(ALICE.id()).build());
            cp.publish(new RunControlPlane.Command.Inject("other", "s", "existing", "external", Map.of(), false,
                    ALICE.id(), h.clock.instant()));
            var trigger = new RunControlPlane.Command.Inject("trigger", "s", "new", "external", Map.of(), false,
                    ALICE.id(), h.clock.instant());
            rt.deliverInjectAsync("s", ALICE, trigger, true).get(5, TimeUnit.SECONDS);
            var event = appender.list.stream().filter(ev -> ev.getFormattedMessage().contains("IN_FLIGHT")).findFirst().orElseThrow();
            assertEquals(ch.qos.logback.classic.Level.ERROR, event.getLevel());
            assertTrue(event.getFormattedMessage().contains("[REDACTED]"));
            assertFalse(event.getFormattedMessage().contains("testSecret"));
            assertNull(event.getThrowableProxy());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void p111_inlineIdleWakeupUsesTwoPhaseClaimAndCommitBoundToLeaseEpoch() throws Exception {
        TestHarness h = new TestHarness();
        AtomicInteger claimInFlightCalls = new AtomicInteger();
        AtomicInteger commitInFlightCalls = new AtomicInteger();
        AtomicInteger legacyDrainInjectCalls = new AtomicInteger();

        RunControlPlane trackingCp = new DelegatingControlPlane(h.controlPlane) {
            @Override
            public List<Command.Inject> drainInject(String sessionId) {
                legacyDrainInjectCalls.incrementAndGet();
                return super.drainInject(sessionId);
            }
            @Override
            public List<Command.Inject> claimInjectInFlight(String sessionId, String targetTurnId, long generation) {
                claimInFlightCalls.incrementAndGet();
                return super.claimInjectInFlight(sessionId, targetTurnId, generation);
            }
            @Override
            public int commitInFlightCommands(String sessionId, Collection<String> commandIds, long generation) {
                commitInFlightCalls.incrementAndGet();
                return super.commitInFlightCommands(sessionId, commandIds, generation);
            }
        };

        LlmProvider provider = scriptedProvider(List.of(textResponse("woke up")));
        try (AgentRuntime rt = AgentRuntime.builder()
                .instanceId("pod-inline-2pc")
                .provider(provider)
                .model(MODEL)
                .sessionStore(h.sessionStore)
                .leaseManager(h.leaseManager)
                .controlPlane(trackingCp)
                .build()) {

            h.sessionStore.create(SessionHeader.builder("s-inline-2pc")
                    .tenantId(ALICE.tenantId()).principalId(ALICE.id()).build());

            RunControlPlane.Command.Inject cmd = new RunControlPlane.Command.Inject(
                    "inj-2pc-1", "s-inline-2pc", "wake up now", "EXTERNAL",
                    Map.of(), false, ALICE.id(), h.clock.instant());
            WakeupOutcome outcome = rt.deliverInjectAsync("s-inline-2pc", ALICE, cmd, true)
                    .get(5, TimeUnit.SECONDS);
            assertEquals(WakeupOutcome.Status.WOKEN_AND_COMPLETED, outcome.status());
            assertEquals(0, legacyDrainInjectCalls.get(), "Clustered inline wakeup MUST NOT use legacy drainInject()");
            assertTrue(claimInFlightCalls.get() >= 1, "Clustered inline wakeup MUST use two-phase claimInjectInFlight()");
            assertTrue(commitInFlightCalls.get() >= 1, "Clustered inline wakeup MUST commit via commitInFlightCommands()");
        }
    }

    // =========================================================================
    // P1-12: Admission authorization before session creation
    // =========================================================================

    @Test
    void p112_admissionAuthorizationBlocksCrossTenantAndCrossPrincipalBeforeSessionCreation() {
        TestHarness h = new TestHarness();
        LlmProvider provider = scriptedProvider(List.of(textResponse("ok")));

        try (AgentRuntime rt = h.runtimeBuilder("pod-p112", provider, List.of())
                .sessionAccessPolicy(SessionAccessPolicy.PRINCIPAL_ISOLATED)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .build()) {

            // Alice submits first turn into an UNCREATED session (no worker has run yet -> no SessionHeader!)
            TurnRecord aliceTurn = dtr.submit(ALICE, TurnSubmission.builder("s-uncreated", "alice secret prompt")
                    .idempotencyKey("idem-1").build());
            assertTrue(h.sessionStore.getHeader("s-uncreated").isEmpty(),
                    "SessionHeader must not exist yet before first worker runs");

            // 1. Bob (different tenant) hitting the SAME idempotencyKey MUST get SessionAccessDeniedException (never Alice's TurnRecord!)
            assertThrows(SessionAccessDeniedException.class, () ->
                    dtr.submit(BOB, TurnSubmission.builder("s-uncreated", "alice secret prompt")
                            .idempotencyKey("idem-1").build()));

            // 2. Bob attempting to enqueue a new turn into Alice's uncreated session MUST be denied!
            assertThrows(SessionAccessDeniedException.class, () ->
                    dtr.submit(BOB, TurnSubmission.text("s-uncreated", "bob hijack")));

            // 3. Carol (same tenant, different principal) under PRINCIPAL_ISOLATED MUST also be denied!
            assertThrows(SessionAccessDeniedException.class, () ->
                    dtr.submit(CAROL_SAME_TENANT, TurnSubmission.text("s-uncreated", "carol hijack")));

            // 4. Alice herself CAN deduplicate cleanly and enqueue a second turn!
            TurnRecord dedup = dtr.submit(ALICE, TurnSubmission.builder("s-uncreated", "alice secret prompt")
                    .idempotencyKey("idem-1").build());
            assertEquals(aliceTurn.turnId(), dedup.turnId());
            TurnRecord second = dtr.submit(ALICE, TurnSubmission.text("s-uncreated", "alice follow-up"));
            assertEquals(2L, second.seqNo());
        }
    }

    // =========================================================================
    // P1-15: Sensitive exception content never reaches durable storage or TurnView
    // =========================================================================

    @Test
    void toolErrorsKeepBenignTextAndRedactQuotedCredentials() {
        assertEquals("Tool failed", DurableErrorSanitizer.sanitizeOrFallback("   ", "Tool failed"));
        assertEquals("Tool failed", DurableErrorSanitizer.sanitizeOrFallback(null, "Tool failed"));
        assertEquals("service unavailable", DurableErrorSanitizer.sanitizeMessage("service unavailable"));
        String clean = DurableErrorSanitizer.sanitizeMessage("""
                {"api_key":"sampleKey","Authorization":"Basic c2FtcGxl"}
                jdbc:h2:mem:privateDb;PASSWORD=samplePwd https://user:sampleUrl@host/path
                """);
        for (String secret : List.of("sampleKey", "c2FtcGxl", "privateDb", "samplePwd", "sampleUrl")) {
            assertFalse(clean.contains(secret));
        }
    }

    @Test
    void customTurnStoreMigrationPreservesOwnershipIncarnationAndMetrics() {
        var h = new TestHarness();
        var store = new DelegatingTurnStore(h.turnStore);
        Instant now = h.clock.instant();
        var sub = TurnSubmission.builder("s", "input").idempotencyKey("same").build();
        var turn = store.submit(ALICE, sub, null, now);
        assertThrows(SessionAccessDeniedException.class, () -> store.submit(CAROL_SAME_TENANT, sub, null, now));
        assertEquals(ALICE, store.getSessionOwner("s").orElseThrow());
        assertTrue(store.hasActiveTurn("s"));
        assertEquals(turn.executionIncarnation(), store.findActiveTurn("s").orElseThrow().executionIncarnation());
        var claim = store.claimNextRunnable("pod", Duration.ofMinutes(1), now).orElseThrow();
        store.suspend(turn.turnId(), claim.ownership(), TurnStatus.SUSPENDED_WAITING_APPROVAL, turn.checkpoint(), now);
        assertEquals(1, store.queryMetrics(null).suspendedApprovalCount());
        assertEquals(turn.executionIncarnation(), store.submit(ALICE, sub, null, now).executionIncarnation());
    }

    @Test
    void sanitizeNestedContainersAndBoundRecursiveArrays() {
        Object[] cycle = new Object[1];
        cycle[0] = cycle;
        var secrets = Map.of("password", "privateValue", "apiKey", "privateValue", "message", "Bearer privateValue");
        var clean = DurableErrorSanitizer.sanitizeDetails(Map.of("array", new Object[]{secrets},
                "set", java.util.Set.of(secrets), "ints", new int[]{1, 2}, "cycle", cycle));
        assertEquals(List.of(1, 2), clean.get("ints"));
        assertFalse(clean.toString().contains("privateValue"));
        assertTrue(clean.toString().contains("[REDACTED]"));
    }

    @Test
    void inlineToolErrorDetailsAreRedactedBeforeSessionAppend() {
        var h = new TestHarness();
        var provider = scriptedProvider(List.of(toolCallResponse("call", "write", "{}"), textResponse("done")));
        var tool = new AgentTool() {
            public ToolSpec spec() { return new ToolSpec("write", "write", emptySchema()); }
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                return ToolResult.error("failed", Map.of("nested", List.of(Map.of("secret", "hiddenValue"))));
            }
        };
        try (var rt = h.runtimeBuilder("pod", provider, List.of(tool)).build()) {
            rt.openSession("inline", ALICE).prompt("write");
            String entries = h.sessionStore.getAllEntries("inline").toString();
            assertFalse(entries.contains("hiddenValue"));
            assertTrue(entries.contains("[REDACTED]"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void toolExceptionIsRedactedInJournalHistoryAndView(boolean adapterCaughtException) {
        TestHarness h = new TestHarness();
        var provider = scriptedProvider(List.of(toolCallResponse("call", "write", "{}"), textResponse("done")));
        var tool = new AgentTool() {
            public ToolSpec spec() { return new ToolSpec("write", "write", emptySchema()); }
            public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                var failure = new IllegalStateException("write rejected Bearer sampleBearer api_key=sampleKey "
                        + "jdbc:mysql://host/privateDb?password=samplePwd");
                if (adapterCaughtException) {
                    var nested = Map.of("message", "Bearer nestedValue", "password", "bareValue",
                            "apiKey", "bareValue", "status", 401);
                    return ToolResult.error(failure.getMessage(), Map.of("nested", new Object[]{nested},
                            "set", java.util.Set.of(nested)));
                }
                throw failure;
            }
        };
        try (var rt = h.runtimeBuilder("pod", provider, List.of(tool)).build();
             var dtr = DurableTurnRuntime.builder(rt).clock(h.clock).autoStart(false).build()) {
            var turn = dtr.submit(ALICE, TurnSubmission.text("s", "write"));
            assertTrue(dtr.processNextTurnOnce());
            String journal = h.journal.listByTurn(turn.turnId()).toString();
            String history = h.sessionStore.getAllEntries("s").toString();
            if (adapterCaughtException) {
                for (String surface : List.of(journal, history)) {
                    assertTrue(surface.contains("nested"));
                    assertTrue(surface.contains("401"));
                    assertTrue(surface.contains("nested=[{"));
                    assertTrue(surface.contains("[REDACTED]"));
                }
            }
            assertTrue(journal.contains("write rejected"));
            assertTrue(history.contains("write rejected"));
            for (String surface : List.of(journal, history, dtr.getTurnView(ALICE, turn.turnId()).orElseThrow().toString())) {
                for (String secret : List.of("sampleBearer", "sampleKey", "privateDb", "samplePwd", "nestedValue", "bareValue")) {
                    assertFalse(surface.contains(secret));
                }
            }
        }
    }

    @Test
    void p115_sensitiveExceptionContentNeverReachesDurableStorageOrTurnView() {
        // 1. Direct sanitizer unit verification across all credential patterns
        String leaked = "Failed calling https://admin:superpass123@db.internal:5432 with "
                + "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.sig123456789 "
                + "api_key=sk-proj-abc1234567890xyz token=ghp_1234567890abcdef1234 "
                + "jdbc:postgresql://pguser:pgpass@10.0.0.5:5432/prod?sslmode=require";
        String sanitized = DurableErrorSanitizer.sanitizeMessage(leaked);
        assertNotNull(sanitized);
        assertFalse(sanitized.contains("superpass123"));
        assertFalse(sanitized.contains("eyJhbGciOiJIUzI1NiJ9"));
        assertFalse(sanitized.contains("sk-proj-abc1234567890xyz"));
        assertFalse(sanitized.contains("ghp_1234567890abcdef1234"));
        assertFalse(sanitized.contains("pguser"));
        assertFalse(sanitized.contains("pgpass"));
        assertFalse(sanitized.contains("10.0.0.5"));

        // 2. End-to-end provider AuthException & unclassified RuntimeException carrying secrets
        TestHarness h = new TestHarness();
        AtomicInteger secretCalls = new AtomicInteger();
        LlmProvider secretLeakingProvider = (req, sig, onEvent) -> {
            if (secretCalls.incrementAndGet() == 1) {
                throw new AuthException("openai",
                        "Invalid Authorization: Bearer sk-live-secret9876543210 for api_key=MY_SECRET_KEY",
                        401, "", null);
            }
            throw new RuntimeException(
                    "Failed connecting jdbc:postgresql://root:hunter2@prod-db:5432/app with Bearer tok_secret_abcdef");
        };

        try (AgentRuntime rt = h.runtimeBuilder("pod-p115", secretLeakingProvider, List.of()).build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .build()) {

            TurnRecord t1 = dtr.submit(ALICE, TurnSubmission.text("s-p115-1", "test auth error"));
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord done1 = dtr.getTurn(ALICE, t1.turnId()).orElseThrow();
            assertEquals(TurnStatus.FAILED, done1.status());
            assertEquals("AUTH_ERROR", done1.errorCode());
            assertFalse(done1.errorMessage().contains("sk-live-secret9876543210"));
            assertFalse(done1.errorMessage().contains("MY_SECRET_KEY"));
            assertFalse(done1.toView().errorMessage().contains("sk-live-secret9876543210"));

            TurnRecord t2 = dtr.submit(ALICE, TurnSubmission.text("s-p115-2", "test runtime error"));
            assertTrue(dtr.processNextTurnOnce());
            TurnRecord done2 = dtr.getTurn(ALICE, t2.turnId()).orElseThrow();
            assertEquals(TurnStatus.FAILED, done2.status());
            assertEquals("EXECUTION_ERROR", done2.errorCode());
            assertFalse(done2.errorMessage().contains("hunter2"));
            assertFalse(done2.errorMessage().contains("jdbc:postgresql"));
            assertFalse(done2.errorMessage().contains("tok_secret_abcdef"));
            assertFalse(done2.toView().errorMessage().contains("hunter2"));
        }
    }

    // =========================================================================
    // P1-16: Scheduler retry deduplication & busy check beyond 5 completed turns
    // =========================================================================

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,true", "false,true", "true,false", "false,false"})
    void schedulerRecoversReservedOccurrenceBeforeBusyCheck(boolean ambiguousSubmit, boolean recurring) {
        TestHarness h = new TestHarness();
        InMemoryScheduleStore baseScheduleStore = new InMemoryScheduleStore(h.clock);
        AtomicBoolean failCompleteFireOnce = new AtomicBoolean(!ambiguousSubmit);
        var store = new DelegatingTurnStore(h.turnStore) {
            boolean failOnce = ambiguousSubmit;
            @Override public TurnRecord submit(Principal p, SessionAccessPolicy policy, TurnSubmission sub, TurnQuotas q, Instant now) {
                var admitted = super.submit(p, policy, sub, q, now);
                if (failOnce) {
                    failOnce = false;
                    throw new DurableInfrastructureException("lost acknowledgement");
                }
                return admitted;
            }
        };

        ScheduleStore crashingScheduleStore = new DelegatingScheduleStore(baseScheduleStore) {
            @Override
            public boolean completeFire(String scheduleId, String ownerInstanceId, ScheduleStatus nextStatus,
                                        Instant lastRunAt, Instant nextRunAt, int newFireCount, Instant now) {
                if (failCompleteFireOnce.compareAndSet(true, false)) {
                    throw new RuntimeException("Simulated pod crash before completeFire");
                }
                return super.completeFire(scheduleId, ownerInstanceId, nextStatus, lastRunAt, nextRunAt, newFireCount, now);
            }
        };

        LlmProvider provider = scriptedProvider(List.of(
                textResponse("done-1"), textResponse("done-2"), textResponse("done-3"),
                textResponse("done-4"), textResponse("done-5"), textResponse("done-6"),
                textResponse("done-7")
        ));

        try (AgentRuntime rt = h.runtimeBuilder("pod-p116", provider, List.of()).turnStore(store).build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .build();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(rt)
                     .scheduleStore(crashingScheduleStore)
                     .durableTurnRuntime(dtr)
                     .clock(h.clock)
                     .claimLease(Duration.ofSeconds(10))
                     .pollInterval(Duration.ofHours(1))
                     .build()) {

            h.sessionStore.create(SessionHeader.builder("s-p116-retry")
                    .tenantId(ALICE.tenantId()).principalId(ALICE.id()).build());

            // 1. Retry deduplication across claim-expiry crash at a later wall-clock time
            ScheduleRecord sched = recurring ? dispatcher.scheduleInterval(
                    "s-p116-retry", ALICE, Duration.ofSeconds(10), "check status",
                    2, null, 0L, ScheduleDeliveryMode.WAKEUP, OverlapPolicy.SKIP_IF_BUSY, false, false, null, Map.of())
                    : dispatcher.scheduleOnceDelay(
                    "s-p116-retry", ALICE, Duration.ofSeconds(10), "check status",
                    TimerCondition.none(), ScheduleDeliveryMode.WAKEUP,
                    OverlapPolicy.INJECT_AT_STEP, false, null, Map.of());
            h.clock.advance(Duration.ofSeconds(10));

            // Fire attempt 1: submits durable turn, then crashes before completeFire!
            try {
                dispatcher.pollOnceAndAwait();
            } catch (RuntimeException expectedCrash) {
                // Expected simulated crash in completeFire
            }
            List<TurnRecord> afterAttempt1 = dtr.listTurns(ALICE, "s-p116-retry", 10);
            assertEquals(1, afterAttempt1.size(), "First fire submitted 1 durable turn");

            // Advance clock 35s past claim lease so schedule is reclaimed at a DIFFERENT wall-clock Instant!
            h.clock.advance(Duration.ofSeconds(35));
            assertEquals(1, dispatcher.pollOnceAndAwait(), "Reclaimed schedule MUST deduplicate cleanly without 409 conflict");

            List<TurnRecord> afterAttempt2 = dtr.listTurns(ALICE, "s-p116-retry", 10);
            assertEquals(1, afterAttempt2.size(), "Retry MUST deduplicate into the exact same single durable turn");
            assertEquals(1, baseScheduleStore.getAutonomousWakeupCount("s-p116-retry"));
            var recovered = baseScheduleStore.get(sched.scheduleId()).orElseThrow();
            assertEquals(1, recovered.fireCount());
            if (recurring) {
                assertTrue(dtr.processNextTurnOnce());
                h.clock.advance(Duration.between(h.clock.instant(), recovered.nextRunAt()));
                assertEquals(1, dispatcher.pollOnceAndAwait());
                assertEquals(2, dtr.listTurns(ALICE, "s-p116-retry", 10).size());
                assertEquals(2, baseScheduleStore.getAutonomousWakeupCount("s-p116-retry"));
                assertEquals(2, baseScheduleStore.get(sched.scheduleId()).orElseThrow().fireCount());
            }
            assertEquals(ScheduleStatus.COMPLETED, baseScheduleStore.get(sched.scheduleId()).orElseThrow().status());

            // 2. Busy check works even after >5 completed turns in the session!
            h.sessionStore.create(SessionHeader.builder("s-p116-busy")
                    .tenantId(ALICE.tenantId()).principalId(ALICE.id()).build());
            for (int i = 1; i <= 7; i++) {
                dtr.submit(ALICE, TurnSubmission.text("s-p116-busy", "completed-" + i));
                assertTrue(dtr.processNextTurnOnce());
            }
            // Queue an 8th turn that stays QUEUED (active!)
            dtr.submit(ALICE, TurnSubmission.text("s-p116-busy", "active-turn-8"));
            assertTrue(h.turnStore.hasActiveTurn("s-p116-busy"),
                    "hasActiveTurn MUST detect active 8th turn despite 7 older completed turns");

            ScheduleRecord busySched = dispatcher.scheduleInterval(
                    "s-p116-busy", ALICE, Duration.ofSeconds(60), "periodic check",
                    10, null, 0L, ScheduleDeliveryMode.WAKEUP, OverlapPolicy.SKIP_IF_BUSY,
                    false, false, null, Map.of());
            h.clock.advance(Duration.ofSeconds(65));

            assertEquals(1, dispatcher.pollOnceAndAwait());
            // Because session is busy (8th turn active), SKIP_IF_BUSY MUST skip without submitting a 9th turn!
            List<TurnRecord> allTurns = dtr.listTurns(ALICE, "s-p116-busy", 20);
            assertEquals(8, allTurns.size(), "SKIP_IF_BUSY MUST detect busy session beyond 5 completed turns");
            assertEquals(0, baseScheduleStore.get(busySched.scheduleId()).orElseThrow().fireCount());
        }
    }

    // =========================================================================
    // P1-17: Runtime defaultMaxAttempts / defaultMaxYields honored when unset
    // =========================================================================

    @Test
    void p117_runtimeDefaultMaxAttemptsAndMaxYieldsAppliedWhenSubmissionLeavesThemUnset() {
        TestHarness h = new TestHarness();
        LlmProvider provider = scriptedProvider(List.of(textResponse("ok")));

        try (AgentRuntime rt = h.runtimeBuilder("pod-p117", provider, List.of()).build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false).clock(h.clock)
                     .defaultMaxAttempts(8)
                     .defaultMaxYields(12)
                     .build()) {

            TurnSubmission unsetSubmission = TurnSubmission.text("s-p117", "use runtime defaults");
            assertNull(unsetSubmission.maxAttempts());
            assertNull(unsetSubmission.maxYields());

            TurnRecord withDefaults = dtr.submit(ALICE, unsetSubmission);
            assertEquals(8, withDefaults.maxAttempts(), "Runtime defaultMaxAttempts=8 MUST be persisted");
            assertEquals(12, withDefaults.maxYields(), "Runtime defaultMaxYields=12 MUST be persisted");

            TurnRecord withOverrides = dtr.submit(ALICE, TurnSubmission.builder("s-p117", "explicit overrides")
                    .maxAttempts(2)
                    .maxYields(0)
                    .build());
            assertEquals(2, withOverrides.maxAttempts(), "Explicit submission maxAttempts override MUST win");
            assertEquals(0, withOverrides.maxYields(), "Explicit submission maxYields=0 override MUST win");
        }
    }

    // =========================================================================
    // Test Harness & Delegating Wrappers
    // =========================================================================

    private static final class TestHarness {
        final MutableClock clock = new MutableClock(Instant.parse("2026-12-12T10:00:00Z"));
        final SessionStore sessionStore;
        final InMemorySessionLeaseManager leaseManager;
        final InMemoryRunControlPlane controlPlane = new InMemoryRunControlPlane();
        final InMemoryApprovalStore approvalStore;
        final InMemoryTurnStore turnStore;
        final InMemoryToolExecutionJournal journal;

        TestHarness() {
            this(new InMemorySessionStore());
        }

        TestHarness(SessionStore sessionStore) {
            this.sessionStore = sessionStore;
            this.leaseManager = new InMemorySessionLeaseManager(clock, sessionStore);
            this.approvalStore = new InMemoryApprovalStore(clock);
            this.turnStore = new InMemoryTurnStore(leaseManager, sessionStore, approvalStore, clock);
            this.journal = new InMemoryToolExecutionJournal(turnStore, sessionStore, clock);
        }

        AgentRuntime.Builder runtimeBuilder(String instanceId, LlmProvider provider, List<AgentTool> tools) {
            AgentRuntime.Builder b = AgentRuntime.builder()
                    .instanceId(instanceId)
                    .provider(provider)
                    .model(MODEL)
                    .sessionStore(sessionStore)
                    .leaseManager(leaseManager)
                    .controlPlane(controlPlane)
                    .turnStore(turnStore)
                    .toolExecutionJournal(journal)
                    .approvalStore(approvalStore)
                    .permissionPolicy(PermissionPolicy.allowAll());
            for (AgentTool tool : tools) {
                b.tool(tool);
            }
            return b;
        }
    }

    private static final class MutableClock extends Clock {
        private Instant current;
        MutableClock(Instant start) { this.current = start; }
        void advance(Duration d) { this.current = this.current.plus(d); }
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return current; }
    }

    private static LlmProvider scriptedProvider(List<ChatResponse> responses) {
        AtomicInteger idx = new AtomicInteger();
        return (req, sig, onEvent) -> {
            int i = idx.getAndIncrement();
            if (i >= responses.size()) {
                return textResponse("fallback-" + i);
            }
            return responses.get(i);
        };
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.TextBlock(text)),
                        StopReason.END_TURN, TokenUsage.ZERO, Map.of()),
                StopReason.END_TURN, TokenUsage.ZERO, MODEL.id());
    }

    private static ChatResponse toolCallResponse(String callId, String toolName, String argsJson) {
        return new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.ToolCallBlock(callId, toolName, argsJson)),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                StopReason.TOOL_USE, TokenUsage.ZERO, MODEL.id());
    }

    @Test
    void cancellationCleanupExceedingLeaseTtlKeepsRenewingHeartbeatAndCompletesCancelled() throws Exception {
        CountDownLatch inTool = new CountDownLatch(1);
        CountDownLatch inCleanupAppend = new CountDownLatch(1);
        AtomicInteger heartbeatsDuringCancelCleanup = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean(false);

        AgentTool slowTool = new AgentTool() {
            @Override public ToolSpec spec() { return new ToolSpec("slow_op", "slow op", emptySchema()); }
            @Override public ToolResult execute(ToolContext ctx, Map<String, Object> args) {
                inTool.countDown();
                try {
                    Thread.sleep(5_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return ToolResult.ok("done");
            }
        };

        LlmProvider provider = scriptedProvider(List.of(
                toolCallResponse("tc-slow", "slow_op", "{}"),
                textResponse("unreachable")
        ));

        var baseSessions = new InMemorySessionStore();
        var slowCleanupSessions = new DelegatingSessionStore(baseSessions) {
            @Override
            public SessionEntry appendToLeafFenced(String sid, long token, Function<String, SessionEntry> f) {
                if (cancelled.get()) {
                    inCleanupAppend.countDown();
                    // Hold inside CANCEL_CLEANUP_PENDING for > 1.5x leaseTtl (400ms > 250ms)
                    try {
                        Thread.sleep(400L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.appendToLeafFenced(sid, token, f);
            }
        };
        var realLeases = new InMemorySessionLeaseManager(Clock.systemUTC(), baseSessions);
        var realStore = new InMemoryTurnStore(realLeases, baseSessions, new InMemoryApprovalStore(Clock.systemUTC()), Clock.systemUTC());
        var realControl = new InMemoryRunControlPlane();
        var realJournal = new InMemoryToolExecutionJournal(realStore, baseSessions, Clock.systemUTC());
        var wrappedStore = new DelegatingTurnStore(realStore) {
            @Override
            public boolean renewHeartbeat(String turnId, DurableOwnership o, Duration ttl, Instant n) {
                if (cancelled.get()) {
                    heartbeatsDuringCancelCleanup.incrementAndGet();
                }
                return super.renewHeartbeat(turnId, o, ttl, n);
            }
        };

        try (AgentRuntime rt = AgentRuntime.builder()
                .instanceId("pod-cancel-hb")
                .llmClient(LlmClient.of(provider))
                .model(MODEL)
                .sessionStore(slowCleanupSessions)
                .leaseManager(realLeases)
                .controlPlane(realControl)
                .turnStore(wrappedStore)
                .toolExecutionJournal(realJournal)
                .approvalStore(new InMemoryApprovalStore(Clock.systemUTC()))
                .permissionPolicy(PermissionPolicy.allowAll())
                .tool(slowTool)
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .instanceId("pod-cancel-hb")
                     .turnStore(wrappedStore)
                     .toolExecutionJournal(realJournal)
                     .leaseTtl(Duration.ofMillis(250))
                     .heartbeatInterval(Duration.ofMillis(60))
                     .pollInterval(Duration.ofMillis(25))
                     .autoStart(true)
                     .build()) {
            TurnRecord sub = dtr.submit(ALICE, TurnSubmission.text("s-cancel-hb", "run slow op"));
            assertTrue(inTool.await(5, TimeUnit.SECONDS));
            cancelled.set(true);
            dtr.cancelTurn(ALICE, sub.turnId(), "user requested cancel");
            assertTrue(inCleanupAppend.await(5, TimeUnit.SECONDS), "Worker must enter cleanup append");
            TurnRecord done = dtr.awaitCompletion(ALICE, sub.turnId(), Duration.ofSeconds(5));
            assertEquals(TurnStatus.CANCELLED, done.status());
            assertTrue(heartbeatsDuringCancelCleanup.get() >= 2,
                    "Heartbeat must keep renewing during USER_CANCEL cleanup, got " + heartbeatsDuringCancelCleanup.get());
        }
    }

    @Test
    void reclaimStaleOnceNotifiesOnTurnFailedWhenCleanupExhaustsAndQuarantines() {
        TestHarness h = new TestHarness();
        AtomicReference<String> failedErrorCode = new AtomicReference<>();
        AtomicReference<DurableOwnership> failedOwnership = new AtomicReference<>(
                new DurableOwnership("sentinel", 1, 1, "inc"));
        DurableTurnObserver obs = new DurableTurnObserver() {
            @Override
            public void onTurnFailed(TurnRecord turn, DurableOwnership ownership, String errorCode) {
                failedErrorCode.set(errorCode);
                failedOwnership.set(ownership);
            }
        };

        try (AgentRuntime rt = h.runtimeBuilder("pod-reclaim-obs", scriptedProvider(List.of()), List.of()).build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .autoStart(false)
                     .clock(h.clock)
                     .maxCleanupAttempts(1)
                     .observer(obs)
                     .build()) {
            TurnRecord sub = dtr.submit(ALICE, TurnSubmission.text("s-reclaim-obs", "fail me"));
            ClaimedTurn claimed = h.turnStore.claimNextRunnable("crashed-pod", Duration.ofSeconds(30), h.clock.instant()).orElseThrow();
            h.turnStore.updateCheckpoint(sub.turnId(), claimed.ownership(),
                    claimed.turn().checkpoint().toBuilder()
                            .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                            .pendingErrorCode("BOOM")
                            .pendingErrorMessage("boom")
                            .build(),
                    h.clock.instant());

            h.clock.advance(Duration.ofSeconds(35));
            List<TurnRecord> reclaimed = dtr.reclaimStaleOnce();
            assertEquals(1, reclaimed.size());
            assertEquals(TurnStatus.FAILED, reclaimed.get(0).status());
            assertEquals("CLEANUP_FAILED_QUARANTINED", failedErrorCode.get());
            assertNull(failedOwnership.get(), "Reclaimed terminal quarantine has no live owner");
            assertTrue(h.turnStore.isQuarantined("s-reclaim-obs"));
        }
    }

    @Test
    void stuckResolverStopsHeartbeatAfterUserCancelSoReaperCanTakeOverAndCancel() throws Exception {
        CountDownLatch inResolver = new CountDownLatch(1);
        CountDownLatch releaseResolver = new CountDownLatch(1);

        var baseSessions = new InMemorySessionStore();
        var realLeases = new InMemorySessionLeaseManager(Clock.systemUTC(), baseSessions);
        var realStore = new InMemoryTurnStore(realLeases, baseSessions, new InMemoryApprovalStore(Clock.systemUTC()), Clock.systemUTC());
        var realControl = new InMemoryRunControlPlane();
        var realJournal = new InMemoryToolExecutionJournal(realStore, baseSessions, Clock.systemUTC());

        try (AgentRuntime rt = AgentRuntime.builder()
                .instanceId("pod-stuck-resolver")
                .llmClient(LlmClient.of(scriptedProvider(List.of(textResponse("never")))))
                .model(MODEL)
                .sessionStore(baseSessions)
                .leaseManager(realLeases)
                .controlPlane(realControl)
                .turnStore(realStore)
                .toolExecutionJournal(realJournal)
                .approvalStore(new InMemoryApprovalStore(Clock.systemUTC()))
                .permissionPolicy(PermissionPolicy.allowAll())
                .build();
             DurableTurnRuntime dtr = DurableTurnRuntime.builder(rt)
                     .instanceId("pod-stuck-resolver")
                     .maxConcurrentTurns(2)
                     .leaseTtl(Duration.ofMillis(200))
                     .heartbeatInterval(Duration.ofMillis(40))
                     .pollInterval(Duration.ofMillis(25))
                     .reaperInterval(Duration.ofMillis(50))
                     .runOptionsResolver(ctx -> {
                         inResolver.countDown();
                         try {
                             releaseResolver.await(10, TimeUnit.SECONDS);
                         } catch (InterruptedException e) {
                             Thread.currentThread().interrupt();
                         }
                         return RunOptions.empty();
                     })
                     .autoStart(true)
                     .build()) {
            TurnRecord sub = dtr.submit(ALICE, TurnSubmission.text("s-stuck-resolver", "hello"));
            assertTrue(inResolver.await(5, TimeUnit.SECONDS), "Worker must enter RunOptionsResolver");
            // Cancel while stuck inside RunOptionsResolver (pre-cleanup phase):
            // heartbeat MUST stop so lease expires and reaper takes over without waiting for resolver!
            dtr.cancelTurn(ALICE, sub.turnId(), "cancel wedged resolver");
            TurnRecord done = dtr.awaitCompletion(ALICE, sub.turnId(), Duration.ofSeconds(5));
            assertEquals(TurnStatus.CANCELLED, done.status());
            assertTrue(done.executionGeneration() >= 2L,
                    "Reaper must reclaim stuck worker and hand off to a new generation, got gen=" + done.executionGeneration());
        } finally {
            releaseResolver.countDown();
        }
    }

    private static ObjectNode emptySchema() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", "object");
        node.putObject("properties");
        return node;
    }

    private static class DelegatingJournal implements ToolExecutionJournal {
        private final ToolExecutionJournal d;
        DelegatingJournal(ToolExecutionJournal d) { this.d = d; }
        @Override public JournalEntry recordDispatched(String s, DurableOwnership o, ToolInvocationId id, int step, String tn, String a, String args, String dig, ToolRecoveryPolicy p, Instant n) { return d.recordDispatched(s, o, id, step, tn, a, args, dig, p, n); }
        @Override public JournalCommitResult recordFinishedAtomic(String s, DurableOwnership o, ToolInvocationId id, int step, String tn, String a, String args, String dig, ToolRecoveryPolicy p, JournalEntryStatus st, JournalResultPayload pay, HandoffCommitSpec ho, Instant n) { return d.recordFinishedAtomic(s, o, id, step, tn, a, args, dig, p, st, pay, ho, n); }
        @Override public boolean casRetryApprovedToDispatched(String s, DurableOwnership o, ToolInvocationId id, String tn, String dig, Instant n) { return d.casRetryApprovedToDispatched(s, o, id, tn, dig, n); }
        @Override public boolean recordOrMarkUnknown(DurableOwnership o, UnknownEffectInfo info, Instant n) {
            return d.recordOrMarkUnknown(o, info, n);
        }
        @Override public boolean markUnknown(String s, DurableOwnership o, ToolInvocationId id, Instant n) { return d.markUnknown(s, o, id, n); }
        @Override public List<SessionEntry.StatePatchEntry> flushPendingReconciledStatePatches(String s, DurableOwnership o, String tid, String aid, Instant n) { return d.flushPendingReconciledStatePatches(s, o, tid, aid, n); }
        @Override public ReconciliationOutcome reconcile(String tid, ToolInvocationId id, ReconciliationResolution res, String op, Instant n) { return d.reconcile(tid, id, res, op, n); }
        @Override public ReconciliationOutcome reconcile(String tid, String incarnation, ToolInvocationId id, ReconciliationResolution res, String op, Instant n) { return d.reconcile(tid, incarnation, id, res, op, n); }
        @Override public Optional<JournalEntry> get(ToolInvocationId id) { return d.get(id); }
        @Override public List<JournalEntry> listByAssistantEntry(String tid, String aid) { return d.listByAssistantEntry(tid, aid); }
        @Override public List<JournalEntry> listByTurn(String tid) { return d.listByTurn(tid); }
        @Override public List<ReconciliationAuditEntry> listAuditByTurn(String tid) { return d.listAuditByTurn(tid); }
        @Override public int deleteByTurnIds(Collection<String> turnIds) { return d.deleteByTurnIds(turnIds); }
    }

    private static class DelegatingTurnStore implements TurnStore {
        private final TurnStore d;
        DelegatingTurnStore(TurnStore d) { this.d = d; }
        @Override public TurnRecord submit(Principal p, SessionAccessPolicy ap, TurnSubmission s, TurnQuotas q, Instant n) { return d.submit(p, ap, s, q, n); }
        @Override public TurnStoreMetrics queryMetrics(Instant now) { return d.queryMetrics(now); }
        @Override public Optional<TurnRecord> getTurn(String turnId) { return d.getTurn(turnId); }
        @Override public List<TurnRecord> listTurnsBySession(String sessionId, int limit) { return d.listTurnsBySession(sessionId, limit); }
        @Override public Optional<TurnRecord> findActiveTurn(String sessionId) { return d.findActiveTurn(sessionId); }
        @Override public Optional<Principal> getSessionOwner(String sessionId) { return d.getSessionOwner(sessionId); }
        @Override public Optional<ClaimedTurn> claimNextRunnable(String owner, Duration ttl, Instant n) { return d.claimNextRunnable(owner, ttl, n); }
        @Override public boolean renewHeartbeat(String turnId, DurableOwnership o, Duration ttl, Instant n) { return d.renewHeartbeat(turnId, o, ttl, n); }
        @Override public TurnRecord updateCheckpoint(String turnId, DurableOwnership o, ContinuationCheckpoint cp, Instant n) { return d.updateCheckpoint(turnId, o, cp, n); }
        @Override public TurnRecord suspend(String turnId, DurableOwnership o, TurnStatus s, ContinuationCheckpoint cp, Instant n) { return d.suspend(turnId, o, s, cp, n); }
        @Override public TurnRecord yieldForShutdown(String turnId, DurableOwnership o, ContinuationCheckpoint cp, Duration delay, Instant n) { return d.yieldForShutdown(turnId, o, cp, delay, n); }
        @Override public TurnRecord requeueForRetry(String turnId, DurableOwnership o, ContinuationCheckpoint cp, Duration delay, String ec, String em, Instant n) { return d.requeueForRetry(turnId, o, cp, delay, ec, em, n); }
        @Override public TurnRecord markTerminal(String turnId, DurableOwnership o, TurnStatus s, ContinuationCheckpoint cp, RunTerminationReason r, String fo, String ec, String em, Instant n) { return d.markTerminal(turnId, o, s, cp, r, fo, ec, em, n); }
        @Override public TurnRecord quarantineSessionAndFailTurn(String turnId, DurableOwnership o, String qr, String ec, String em, Instant n) { return d.quarantineSessionAndFailTurn(turnId, o, qr, ec, em, n); }
        @Override public TurnRecord quarantineSessionAndFailTurn(String turnId, DurableOwnership o, ContinuationCheckpoint cp, String qr, String ec, String em, Instant n) { return d.quarantineSessionAndFailTurn(turnId, o, cp, qr, ec, em, n); }
        @Override public List<TurnRecord> reclaimStaleRunning(int maxBatch, Duration backoff, Instant n) { return d.reclaimStaleRunning(maxBatch, backoff, n); }
        @Override public List<TurnRecord> reclaimStaleRunning(int maxBatch, Duration backoff, int maxCleanup, Instant n) { return d.reclaimStaleRunning(maxBatch, backoff, maxCleanup, n); }
        @Override public TurnRecord requestCancel(String turnId, String incarnation, String actor, String reason, Instant n) { return d.requestCancel(turnId, incarnation, actor, reason, n); }
        @Override public TurnRecord recordApprovalAndResume(String turnId, String incarnation, String apprId, ApprovalDecision dec, String actor, String fp, Instant n) { return d.recordApprovalAndResume(turnId, incarnation, apprId, dec, actor, fp, n); }
        @Override public boolean isDurableMode(String sessionId) { return d.isDurableMode(sessionId); }
        @Override public boolean isQuarantined(String sessionId) { return d.isQuarantined(sessionId); }
        @Override public Optional<String> getQuarantineReason(String sessionId) { return d.getQuarantineReason(sessionId); }
        @Override public List<PurgedTurn> purgeTerminalTurns(Instant cutoff, int maxBatchSize) { return d.purgeTerminalTurns(cutoff, maxBatchSize); }
    }

    private static class DelegatingApprovalStore implements ApprovalStore {
        private final ApprovalStore d;
        DelegatingApprovalStore(ApprovalStore d) { this.d = d; }
        @Override public DurableApprovalRecord recordDecision(DurableApprovalRecord dec) { return d.recordDecision(dec); }
        @Override public boolean tryRecordIfAbsent(DurableApprovalRecord dec) { return d.tryRecordIfAbsent(dec); }
        @Override public boolean markCancelledIfNotDecided(String sid, String aid, String tid, String actor, Instant now) { return d.markCancelledIfNotDecided(sid, aid, tid, actor, now); }
        @Override public Optional<DurableApprovalRecord> getDecision(String aid) { return d.getDecision(aid); }
        @Override public Optional<DurableApprovalRecord> getDecision(String sid, String aid) { return d.getDecision(sid, aid); }
        @Override public List<DurableApprovalRecord> listByTurn(String tid) { return d.listByTurn(tid); }
        @Override public boolean markApplied(String aid, String entryId) { return d.markApplied(aid, entryId); }
        @Override public int deleteByTurnIds(Collection<String> tids) { return d.deleteByTurnIds(tids); }
    }

    private static class DelegatingSessionStore implements SessionStore {
        private final SessionStore d;
        DelegatingSessionStore(SessionStore d) { this.d = d; }
        @Override public SessionHeader create(SessionHeader h) { return d.create(h); }
        @Override public Optional<SessionHeader> getHeader(String sid) { return d.getHeader(sid); }
        @Override public SessionEntry append(String sid, SessionEntry e) { return d.append(sid, e); }
        @Override public SessionEntry appendToLeaf(String sid, Function<String, SessionEntry> f) { return d.appendToLeaf(sid, f); }
        @Override public SessionEntry appendToLeafFenced(String sid, long token, Function<String, SessionEntry> f) { return d.appendToLeafFenced(sid, token, f); }
        @Override public long advanceFencingEpoch(String sid, long newEpoch) { return d.advanceFencingEpoch(sid, newEpoch); }
        @Override public Optional<String> currentLeafId(String sid) { return d.currentLeafId(sid); }
        @Override public void setLeaf(String sid, String leafId) { d.setLeaf(sid, leafId); }
        @Override public List<SessionEntry> getBranch(String sid, String leafId) { return d.getBranch(sid, leafId); }
        @Override public List<SessionEntry> getActiveBranch(String sid) { return d.getActiveBranch(sid); }
        @Override public List<SessionEntry> getAllEntries(String sid) { return d.getAllEntries(sid); }
        @Override public Optional<SessionHead> loadHead(String sid) { return d.loadHead(sid); }
        @Override public Optional<ActiveSessionWindow> loadActiveWindow(String sid) { return d.loadActiveWindow(sid); }
        @Override public List<SessionSummary> list(SessionQuery q) { return d.list(q); }
        @Override public Optional<String> findSessionIdByApprovalId(String aid) { return d.findSessionIdByApprovalId(aid); }
        @Override public String fork(String src, String atId, String newId) { return d.fork(src, atId, newId); }
        @Override public String fork(String src, String atId, SessionHeader header) { return d.fork(src, atId, header); }
        @Override public boolean delete(String sid) { return d.delete(sid); }
    }

    private static class DelegatingControlPlane implements RunControlPlane {
        private final RunControlPlane d;
        DelegatingControlPlane(RunControlPlane d) { this.d = d; }
        @Override public void publish(Command command) { d.publish(command); }
        @Override public boolean publishIdempotent(Command command) { return d.publishIdempotent(command); }
        @Override public List<Command.Steer> drainSteer(String sessionId) { return d.drainSteer(sessionId); }
        @Override public List<Command.Inject> drainInject(String sessionId) { return d.drainInject(sessionId); }
        @Override public void discardAbortableInjects(String sessionId) { d.discardAbortableInjects(sessionId); }
        @Override public void releaseConsumedInject(String sessionId, String commandId) { d.releaseConsumedInject(sessionId, commandId); }
        @Override public void unclaimInjects(String sessionId, List<Command.Inject> injects) { d.unclaimInjects(sessionId, injects); }
        @Override public List<Command.Steer> claimSteerInFlight(String sid, String tid, long gen) { return d.claimSteerInFlight(sid, tid, gen); }
        @Override public List<Command.Inject> claimInjectInFlight(String sid, String tid, long gen) { return d.claimInjectInFlight(sid, tid, gen); }
        @Override public int commitInFlightCommands(String sid, Collection<String> ids, long gen) { return d.commitInFlightCommands(sid, ids, gen); }
        @Override public int releaseInFlightForStaleGeneration(String sid, String tid, long gen, Collection<String> committed) { return d.releaseInFlightForStaleGeneration(sid, tid, gen, committed); }
        @Override public int cancelTargetedForTurn(String sid, String tid) { return d.cancelTargetedForTurn(sid, tid); }
        @Override public Optional<Command.FollowUp> pollFollowUp(String sessionId) { return d.pollFollowUp(sessionId); }
        @Override public Optional<Command.Abort> pollAbort(String sessionId, String runId) { return d.pollAbort(sessionId, runId); }
        @Override public boolean tryClaimApproval(String sid, String aid, String ownerId) { return d.tryClaimApproval(sid, aid, ownerId); }
        @Override public boolean markApprovalCancelled(String sid, String aid, String actorId) { return d.markApprovalCancelled(sid, aid, actorId); }
        @Override public boolean isApprovalCancelled(String sid, String aid) { return d.isApprovalCancelled(sid, aid); }
        @Override public AutoCloseable subscribeNudge(String sid, Runnable onNudge) { return d.subscribeNudge(sid, onNudge); }
    }

    private static class DelegatingScheduleStore implements ScheduleStore {
        private final ScheduleStore d;
        DelegatingScheduleStore(ScheduleStore d) { this.d = d; }
        @Override public ScheduleRecord create(ScheduleRecord r, ScheduleQuotas quotas) { return d.create(r, quotas); }
        @Override public Optional<ScheduleRecord> get(String id) { return d.get(id); }
        @Override public List<ScheduleRecord> listBySession(String sid, boolean activeOnly) { return d.listBySession(sid, activeOnly); }
        @Override public int countActiveBySession(String sid) { return d.countActiveBySession(sid); }
        @Override public int countActiveByTenant(String tid) { return d.countActiveByTenant(tid); }
        @Override public boolean cancel(String id, String sid, Instant now) { return d.cancel(id, sid, now); }
        @Override public int cancelAllBySession(String sid, Instant now) { return d.cancelAllBySession(sid, now); }
        @Override public int cancelAbortableBySession(String sid, Instant now) { return d.cancelAbortableBySession(sid, now); }
        @Override public int cancelMatchingCondition(String sid, String tid, Instant now) { return d.cancelMatchingCondition(sid, tid, now); }
        @Override public List<ScheduleRecord> claimDue(Instant nowOverride, String owner, Duration lease, int limit) { return d.claimDue(nowOverride, owner, lease, limit); }
        @Override public boolean unclaim(String id, String owner, Instant now) { return d.unclaim(id, owner, now); }
        @Override public boolean completeFire(String id, String owner, ScheduleStatus nextStatus, Instant lastRunAt, Instant nextRunAt, int newFireCount, Instant now) { return d.completeFire(id, owner, nextStatus, lastRunAt, nextRunAt, newFireCount, now); }
        @Override public boolean recordFailure(String id, String owner, ScheduleStatus nextStatus, int consecutiveFailures, Instant nextRunAt, String error, Instant now) { return d.recordFailure(id, owner, nextStatus, consecutiveFailures, nextRunAt, error, now); }
        @Override public Optional<Instant> nextDueAt() { return d.nextDueAt(); }
        @Override public int getAutonomousWakeupCount(String sid) { return d.getAutonomousWakeupCount(sid); }
        @Override public Optional<Instant> reservedDurableWakeup(ScheduleRecord r) {
            return d.reservedDurableWakeup(r);
        }
        @Override public Optional<Instant> reserveDurableWakeup(ScheduleRecord r, int max, Instant now) {
            return d.reserveDurableWakeup(r, max, now);
        }
        @Override public boolean tryIncrementAutonomousWakeup(String sid, int max, Instant now) { return d.tryIncrementAutonomousWakeup(sid, max, now); }
        @Override public void decrementAutonomousWakeup(String sid, Instant now) { d.decrementAutonomousWakeup(sid, now); }
        @Override public void resetAutonomousWakeupCount(String sid, Instant now) { d.resetAutonomousWakeupCount(sid, now); }
    }
}
