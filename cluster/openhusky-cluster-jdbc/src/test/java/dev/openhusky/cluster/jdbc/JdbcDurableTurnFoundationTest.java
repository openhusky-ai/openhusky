package dev.openhusky.cluster.jdbc;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.durable.ApprovalDecisionKind;
import dev.openhusky.core.durable.ClaimedTurn;
import dev.openhusky.core.durable.ContinuationCheckpoint;
import dev.openhusky.core.durable.ContinuationPhase;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.durable.HandoffCommitSpec;
import dev.openhusky.core.durable.JournalCommitResult;
import dev.openhusky.core.durable.JournalEntry;
import dev.openhusky.core.durable.JournalEntryStatus;
import dev.openhusky.core.durable.JournalResultPayload;
import dev.openhusky.core.durable.ReconciliationAuditEntry;
import dev.openhusky.core.durable.ReconciliationOutcome;
import dev.openhusky.core.durable.ReconciliationResolution;
import dev.openhusky.core.durable.ReconciliationResolutionType;
import dev.openhusky.core.durable.SessionQuarantinedException;
import dev.openhusky.core.durable.StaleTurnOwnershipException;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.durable.TurnIdempotencyConflictException;
import dev.openhusky.core.durable.TurnQuotas;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHead;
import dev.openhusky.session.StaleSessionWriteException;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive RFC-028 Step 1 offline H2 verification suite across PostgreSQL and MySQL dialect modes.
 */
class JdbcDurableTurnFoundationTest {

    private static final Principal CALLER = Principal.of("user-1", "tenant-1");

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current.get(); }
    }

    // -------------------------------------------------------------------------
    // 1. Concurrent submit FIFO serialization & strictly 1 RUNNING turn per session
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void concurrentSubmitAndClaimEnforceStrictFifoAndSingleActiveTurn(JdbcDialect mode) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "dur_fifo");
        Instant t0 = Instant.parse("2026-12-12T10:00:00Z");
        MutableClock clock = new MutableClock(t0);

        try (JdbcCluster cluster = JdbcCluster.builder(ds).schemaAutoInit(true).clock(clock).build()) {
            JdbcTurnStore turnStore = cluster.turnStore();
            String sid = "sess-concurrent-fifo";
            int total = 16;

            CountDownLatch gate = new CountDownLatch(1);
            ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
            try {
                List<Future<TurnRecord>> futures = new ArrayList<>();
                for (int i = 0; i < total; i++) {
                    final int idx = i;
                    futures.add(exec.submit(() -> {
                        gate.await();
                        return turnStore.submit(
                                CALLER,
                                TurnSubmission.builder(sid, "prompt-" + idx)
                                        .turnId("turn-" + idx)
                                        .build(),
                                TurnQuotas.unlimited(),
                                t0);
                    }));
                }
                gate.countDown();
                List<Long> seqNos = new ArrayList<>();
                for (Future<TurnRecord> f : futures) {
                    seqNos.add(f.get(10, TimeUnit.SECONDS).seqNo());
                }
                Collections.sort(seqNos);
                for (int i = 0; i < total; i++) {
                    assertEquals(i + 1L, seqNos.get(i), "Sequence numbers must be strictly contiguous 1..N");
                }

                // Multi-worker claim loop: at every step strictly 1 worker wins and in exact FIFO seq_no order
                List<Long> claimedOrder = new ArrayList<>();
                for (int round = 0; round < total; round++) {
                    CountDownLatch claimGate = new CountDownLatch(1);
                    List<Future<Optional<ClaimedTurn>>> claimFutures = new ArrayList<>();
                    for (int w = 0; w < 6; w++) {
                        final String worker = "pod-" + w;
                        claimFutures.add(exec.submit(() -> {
                            claimGate.await();
                            return turnStore.claimNextRunnable(worker, Duration.ofSeconds(30), t0);
                        }));
                    }
                    claimGate.countDown();
                    List<ClaimedTurn> winners = new ArrayList<>();
                    for (Future<Optional<ClaimedTurn>> cf : claimFutures) {
                        cf.get(10, TimeUnit.SECONDS).ifPresent(winners::add);
                    }
                    assertEquals(1, winners.size(), "Strictly ONE worker may claim a turn per session");
                    ClaimedTurn winner = winners.get(0);
                    claimedOrder.add(winner.turn().seqNo());

                    // Complete turn to unlock next FIFO head
                    turnStore.markTerminal(
                            winner.turn().turnId(),
                            winner.ownership(),
                            TurnStatus.COMPLETED,
                            winner.turn().checkpoint(),
                            RunTerminationReason.COMPLETED,
                            "ok-" + winner.turn().seqNo(),
                            null,
                            null,
                            t0);
                }

                for (int i = 0; i < total; i++) {
                    assertEquals(i + 1L, claimedOrder.get(i), "Claim order must strictly follow seq_no FIFO");
                }
                assertTrue(turnStore.claimNextRunnable("pod-after", Duration.ofSeconds(30), t0).isEmpty());
            } finally {
                HuskyExecutors.close(exec);
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. Dual-case claimNextRunnable: reserved head requeues + delayed T1 never overtaken by T2
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void dualCaseClaimReclaimsReservedHeadAndPreventsDelayedHeadOvertaking(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "dur_dual");
        Instant t0 = Instant.parse("2026-12-12T10:00:00Z");
        MutableClock clock = new MutableClock(t0);

        try (JdbcCluster cluster = JdbcCluster.builder(ds).schemaAutoInit(true).clock(clock).build()) {
            JdbcTurnStore turnStore = cluster.turnStore();
            String sid = "sess-dual-case";

            // Case 2: T1 delayed (+60s), T2 immediately due (t0) -> T2 MUST NEVER overtake T1
            turnStore.submit(CALLER,
                    TurnSubmission.builder(sid, "t1").turnId("t1").nextAttemptAt(t0.plusSeconds(60)).build(),
                    TurnQuotas.unlimited(), t0);
            turnStore.submit(CALLER,
                    TurnSubmission.builder(sid, "t2").turnId("t2").nextAttemptAt(t0).build(),
                    TurnQuotas.unlimited(), t0);

            assertTrue(turnStore.claimNextRunnable("pod-a", Duration.ofSeconds(30), t0).isEmpty(),
                    "Due successor T2 must never overtake delayed head T1");

            // Advance past T1 delay -> T1 claimed
            clock.advance(Duration.ofSeconds(61));
            ClaimedTurn c1 = turnStore.claimNextRunnable("pod-a", Duration.ofSeconds(30), clock.instant()).orElseThrow();
            assertEquals("t1", c1.turn().turnId());

            // Case 1a: yieldForShutdown retains active_turn_id -> T1 re-claimed (not T2!)
            turnStore.yieldForShutdown("t1", c1.ownership(), c1.turn().checkpoint(), Duration.ofSeconds(5), clock.instant());
            ClaimedTurn c1Yield = turnStore.claimNextRunnable("pod-b", Duration.ofSeconds(30), clock.instant()).orElseThrow();
            assertEquals("t1", c1Yield.turn().turnId());
            assertEquals(1, c1Yield.turn().yieldCount());

            // Case 1b: suspend for approval -> resumeApproval (APPROVAL_DECISION_READY) -> T1 re-claimed
            ContinuationCheckpoint aprCp = c1Yield.turn().checkpoint().toBuilder()
                    .phase(ContinuationPhase.APPROVAL_PENDING)
                    .activeApprovalId("apr-dual-1")
                    .build();
            turnStore.suspend("t1", c1Yield.ownership(), TurnStatus.SUSPENDED_WAITING_APPROVAL, aprCp, clock.instant());
            assertTrue(turnStore.claimNextRunnable("pod-c", Duration.ofSeconds(30), clock.instant()).isEmpty(),
                    "While T1 is suspended, T2 must remain blocked behind reserved head T1");

            turnStore.recordApprovalAndResume("t1", "apr-dual-1", ApprovalDecision.approveOnce(), "u1", "fp", clock.instant());
            ClaimedTurn c1Apr = turnStore.claimNextRunnable("pod-c", Duration.ofSeconds(30), clock.instant()).orElseThrow();
            assertEquals("t1", c1Apr.turn().turnId());
            assertEquals(ContinuationPhase.APPROVAL_DECISION_READY, c1Apr.turn().continuationPhase());

            // Case 1c: lease expires -> reclaimStaleRunning -> T1 re-claimed (still not T2!)
            clock.advance(Duration.ofSeconds(31));
            List<TurnRecord> reclaimed = turnStore.reclaimStaleRunning(10, Duration.ZERO, clock.instant());
            assertEquals(1, reclaimed.size());
            assertEquals("t1", reclaimed.get(0).turnId());
            assertEquals(1, reclaimed.get(0).recoveryAttempts());

            ClaimedTurn c1Reclaimed = turnStore.claimNextRunnable("pod-d", Duration.ofSeconds(30), clock.instant()).orElseThrow();
            assertEquals("t1", c1Reclaimed.turn().turnId());

            // Case 1d: cancel while suspended -> CANCEL_CLEANUP_PENDING -> T1 re-claimed for cleanup
            ContinuationCheckpoint unkCp = c1Reclaimed.turn().checkpoint().toBuilder()
                    .phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                    .unknownToolCallId("tc-1")
                    .build();
            turnStore.suspend("t1", c1Reclaimed.ownership(), TurnStatus.SUSPENDED_UNKNOWN_EFFECT, unkCp, clock.instant());
            TurnRecord cancelQueued = turnStore.requestCancel("t1", "user-1", "abort", clock.instant());
            assertEquals(TurnStatus.QUEUED, cancelQueued.status());
            assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, cancelQueued.continuationPhase());

            ClaimedTurn c1Cancel = turnStore.claimNextRunnable("pod-e", Duration.ofSeconds(30), clock.instant()).orElseThrow();
            assertEquals("t1", c1Cancel.turn().turnId());
            assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, c1Cancel.turn().continuationPhase());

            // Finalize T1 -> NOW T2 is claimed!
            turnStore.markTerminal("t1", c1Cancel.ownership(), TurnStatus.CANCELLED,
                    c1Cancel.turn().checkpoint(), RunTerminationReason.ABORTED, null, null, null, clock.instant());
            ClaimedTurn c2 = turnStore.claimNextRunnable("pod-f", Duration.ofSeconds(30), clock.instant()).orElseThrow();
            assertEquals("t2", c2.turn().turnId());
        }
    }

    // -------------------------------------------------------------------------
    // 3. Immediate fencing epoch advancement across release / releaseAll / yield / reclaim
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void releaseYieldAndReclaimImmediatelyAdvanceFencingEpochAndRejectLateWrites(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "dur_fence");
        Instant t0 = Instant.parse("2026-12-12T10:00:00Z");
        MutableClock clock = new MutableClock(t0);

        try (JdbcCluster cluster = JdbcCluster.builder(ds).schemaAutoInit(true).clock(clock).build()) {
            JdbcTurnStore turnStore = cluster.turnStore();
            JdbcToolExecutionJournal journal = cluster.toolExecutionJournal();

            // A. Direct lease release() immediately fences SessionStore writes with old token
            String sLease = "sess-lease-release-fence";
            SessionLease l1 = cluster.leaseManager().tryAcquire(sLease, "pod-a", "prompt", Duration.ofSeconds(30)).orElseThrow();
            long token1 = l1.fencingToken();
            cluster.sessionStore().appendToLeafFenced(sLease, token1, p ->
                    new SessionEntry.MessageEntry("m1", p, t0, Message.UserMessage.of("ok")));
            l1.close(); // Advances fencing_token immediately!
            assertThrows(StaleSessionWriteException.class, () ->
                    cluster.sessionStore().appendToLeafFenced(sLease, token1, p ->
                            new SessionEntry.MessageEntry("m-late", p, t0, Message.UserMessage.of("late"))));

            // B. releaseAllForOwner() immediately fences SessionStore writes with old token
            String sOwner = "sess-owner-release-fence";
            SessionLease l2 = cluster.leaseManager().tryAcquire(sOwner, "pod-dying", "prompt", Duration.ofSeconds(30)).orElseThrow();
            long token2 = l2.fencingToken();
            cluster.leaseManager().releaseAllForOwner("pod-dying");
            assertThrows(StaleSessionWriteException.class, () ->
                    cluster.sessionStore().appendToLeafFenced(sOwner, token2, p ->
                            new SessionEntry.MessageEntry("m-late-owner", p, t0, Message.UserMessage.of("late"))));

            // C. yieldForShutdown() immediately fences SessionStore, TurnStore, and ToolExecutionJournal
            String sTurn = "sess-turn-fence";
            turnStore.submit(CALLER, TurnSubmission.builder(sTurn, "hi").turnId("turn-fence").build(),
                    TurnQuotas.unlimited(), t0);
            ClaimedTurn claimed = turnStore.claimNextRunnable("pod-a", Duration.ofSeconds(30), t0).orElseThrow();
            DurableOwnership yieldOldOwn = claimed.ownership();
            turnStore.yieldForShutdown("turn-fence", yieldOldOwn, claimed.turn().checkpoint(), Duration.ofSeconds(5), t0);

            assertThrows(StaleSessionWriteException.class, () ->
                    cluster.sessionStore().appendToLeafFenced(sTurn, yieldOldOwn.leaseFencingToken(), p ->
                            new SessionEntry.MessageEntry("stale-sess", p, t0, Message.UserMessage.of("stale"))));
            assertThrows(StaleTurnOwnershipException.class, () ->
                    turnStore.updateCheckpoint("turn-fence", yieldOldOwn, claimed.turn().checkpoint(), t0));
            assertThrows(StaleTurnOwnershipException.class, () ->
                    journal.recordDispatched(sTurn, yieldOldOwn, new ToolInvocationId("turn-fence", "a1", "tc1"),
                            1, "write", null, "{}", ToolInvocationId.sha256LowerHex("{}"),
                            ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, t0));

            // D. reclaimStaleRunning() immediately fences zombie pod across all 3 stores
            ClaimedTurn claimed2 = turnStore.claimNextRunnable("pod-zombie", Duration.ofSeconds(10), t0).orElseThrow();
            DurableOwnership zombieOwn = claimed2.ownership();
            clock.advance(Duration.ofSeconds(15));
            List<TurnRecord> reclaimed = turnStore.reclaimStaleRunning(10, Duration.ZERO, clock.instant());
            assertEquals(1, reclaimed.size());

            assertThrows(StaleSessionWriteException.class, () ->
                    cluster.sessionStore().appendToLeafFenced(sTurn, zombieOwn.leaseFencingToken(), p ->
                            new SessionEntry.MessageEntry("zombie-sess", p, clock.instant(), Message.UserMessage.of("z"))));
            assertThrows(StaleTurnOwnershipException.class, () ->
                    turnStore.updateCheckpoint("turn-fence", zombieOwn, claimed2.turn().checkpoint(), clock.instant()));
            assertThrows(StaleTurnOwnershipException.class, () ->
                    journal.recordDispatched(sTurn, zombieOwn, new ToolInvocationId("turn-fence", "a2", "tc2"),
                            1, "write", null, "{}", ToolInvocationId.sha256LowerHex("{}"),
                            ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, clock.instant()));
        }

        // E. Production DB-clock default (clock == null) works cleanly end-to-end
        DataSource dbClockDs = JdbcSessionLeaseManagerTest.createDataSource(mode, "dur_dbclock");
        try (JdbcCluster dbClockCluster = JdbcCluster.builder(dbClockDs).schemaAutoInit(true).build()) {
            assertNull(dbClockCluster.leaseManager().clock());
            TurnRecord sub = dbClockCluster.turnStore().submit(
                    CALLER, TurnSubmission.builder("s-dbclock", "hello").turnId("t-dbclock").build(),
                    TurnQuotas.unlimited(), null);
            assertEquals(TurnStatus.QUEUED, sub.status());
            ClaimedTurn claimed = dbClockCluster.turnStore()
                    .claimNextRunnable("pod-db", Duration.ofSeconds(30), null).orElseThrow();
            assertEquals("t-dbclock", claimed.turn().turnId());
            assertTrue(dbClockCluster.turnStore().renewHeartbeat(
                    "t-dbclock", claimed.ownership(), Duration.ofSeconds(30), null));
        }
    }

    // -------------------------------------------------------------------------
    // 4. Durable Adoption Gate
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void durableAdoptionGateRejectsInlinePendingApprovalUnclosedToolBatchAndActiveLease(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "dur_adopt");
        Instant t0 = Instant.parse("2026-12-12T10:00:00Z");
        MutableClock clock = new MutableClock(t0);

        try (JdbcCluster cluster = JdbcCluster.builder(ds).schemaAutoInit(true).clock(clock).build()) {
            JdbcTurnStore turnStore = cluster.turnStore();

            // 1. Active inline PendingApprovalEntry -> DurableSessionConflictException
            String sidApproval = "s-inline-apr";
            cluster.sessionStore().create(SessionHeader.builder(sidApproval)
                    .principalId(CALLER.id()).tenantId(CALLER.tenantId()).build());
            cluster.sessionStore().appendToLeaf(sidApproval, p -> new SessionEntry.PendingApprovalEntry(
                    "pa-inline-1", p, t0, "apr-1", "run-1", 1, 1,
                    SessionEntry.PendingApprovalEntry.STATUS_PENDING, "asst-1",
                    "tc-1", "delete_db", "{}", "dangerous",
                    List.of(), List.of(), Map.of(), Map.of(), "m", "p", "fp", Map.of()));
            assertThrows(DurableSessionConflictException.class, () ->
                    turnStore.submit(CALLER, TurnSubmission.text(sidApproval, "hi"), TurnQuotas.unlimited(), t0));
            assertFalse(turnStore.isDurableMode(sidApproval), "Rejected adoption must not flip durable_mode");

            // Resolve inline pending approval -> adoption now succeeds!
            cluster.sessionStore().appendToLeaf(sidApproval, p -> new SessionEntry.PendingApprovalEntry(
                    "pa-inline-2", p, t0.plusSeconds(1), "apr-1", "run-1", 1, 1,
                    SessionEntry.PendingApprovalEntry.STATUS_CANCELLED, "asst-1",
                    "tc-1", "delete_db", "{}", "cancelled",
                    List.of(), List.of(), Map.of(), Map.of(), "m", "p", "fp", Map.of()));
            TurnRecord adopted1 = turnStore.submit(CALLER, TurnSubmission.text(sidApproval, "hi"),
                    TurnQuotas.unlimited(), t0.plusSeconds(2));
            assertEquals(1L, adopted1.seqNo());
            assertTrue(turnStore.isDurableMode(sidApproval));

            // 2. Unclosed inline AssistantMessage(tool_calls) -> DurableSessionConflictException
            String sidDangling = "s-inline-dangling";
            cluster.sessionStore().create(SessionHeader.builder(sidDangling)
                    .principalId(CALLER.id()).tenantId(CALLER.tenantId()).build());
            cluster.sessionStore().appendToLeaf(sidDangling, p -> new SessionEntry.MessageEntry(
                    "asst-dangling", p, t0,
                    new Message.AssistantMessage(
                            List.of(new ContentBlock.ToolCallBlock("tc-1", "transfer_funds", "{\"amt\":50}")),
                            StopReason.TOOL_USE, TokenUsage.ZERO, Map.of())));
            assertThrows(DurableSessionConflictException.class, () ->
                    turnStore.submit(CALLER, TurnSubmission.text(sidDangling, "hi"), TurnQuotas.unlimited(), t0));
            assertFalse(turnStore.isDurableMode(sidDangling));

            // Close tool batch with ToolMessage -> adoption now succeeds!
            cluster.sessionStore().appendToLeaf(sidDangling, p -> new SessionEntry.MessageEntry(
                    "tool-close", p, t0.plusSeconds(1),
                    Message.ToolMessage.of(ContentBlock.ToolResultBlock.text("tc-1", "transfer_funds", "done", false))));
            assertNotNull(turnStore.submit(CALLER, TurnSubmission.text(sidDangling, "hi"),
                    TurnQuotas.unlimited(), t0.plusSeconds(2)));
            assertTrue(turnStore.isDurableMode(sidDangling));

            // 3. Active inline lease -> SessionBusyException
            String sidLeased = "s-inline-lease";
            try (SessionLease lease = cluster.leaseManager()
                    .tryAcquire(sidLeased, "inline-pod", "prompt", Duration.ofSeconds(30)).orElseThrow()) {
                assertThrows(SessionBusyException.class, () ->
                        turnStore.submit(CALLER, TurnSubmission.text(sidLeased, "hi"), TurnQuotas.unlimited(), t0));
                assertFalse(turnStore.isDurableMode(sidLeased));
            }
        }
    }

    // -------------------------------------------------------------------------
    // 5. Atomic ToolExecutionJournal: recordFinishedAtomic + rollback + CAS + Multi-Unknown Reconciliation + Audit + Flush
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void toolJournalAtomicCommitRollbackCasMultiUnknownReconciliationAuditAndPatchFlush(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "dur_journal");
        Instant t0 = Instant.parse("2026-12-12T10:00:00Z");
        MutableClock clock = new MutableClock(t0);

        try (JdbcCluster cluster = JdbcCluster.builder(ds).schemaAutoInit(true).clock(clock).build()) {
            JdbcTurnStore turnStore = cluster.turnStore();
            JdbcToolExecutionJournal journal = cluster.toolExecutionJournal();
            String sid = "sess-journal";

            // Seed initial state so we can verify null-valued deletion key in StatePatchEntry
            cluster.sessionStore().create(SessionHeader.builder(sid)
                    .principalId(CALLER.id()).tenantId(CALLER.tenantId()).build());
            cluster.sessionStore().appendToLeaf(sid, p -> new SessionEntry.StatePatchEntry(
                    "sp-seed", p, t0, "cart", Map.of("coupon", "SAVE10", "qty", 1)));

            turnStore.submit(CALLER, TurnSubmission.builder(sid, "run tools").turnId("turn-j1").build(),
                    TurnQuotas.unlimited(), t0);
            ClaimedTurn claimed = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), t0).orElseThrow();

            // A. recordFinishedAtomic commits journal + StatePatchEntry (null deletion + provenance) + ProfileChangeEntry + SKIPPED rows in ONE TX
            ToolInvocationId handoffInv = new ToolInvocationId("turn-j1", "asst-1", "call_handoff");
            ToolInvocationId skippedInv = new ToolInvocationId("turn-j1", "asst-1", "call_skipped");
            String argsDigest = ToolInvocationId.sha256LowerHex("{\"target\":\"billing\"}");
            journal.recordDispatched(sid, claimed.ownership(), handoffInv, 1, "handoff_to_billing",
                    null, "{\"target\":\"billing\"}", argsDigest, ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, t0);

            Map<String, Object> delta = new LinkedHashMap<>();
            delta.put("coupon", null); // delete coupon
            delta.put("qty", 5);
            JournalResultPayload resultPayload = new JournalResultPayload(
                    1,
                    List.of(new ContentBlock.TextBlock("Handed off"),
                            ContentBlock.ImageBlock.fromBase64("image/png", "iVBORw0KGgo=")),
                    false,
                    "cart",
                    delta,
                    Map.of("latencyMs", 15),
                    "{\"target\":\"billing\"}",
                    null);
            HandoffCommitSpec handoff = new HandoffCommitSpec(
                    "billing", "triage", "billing issue", true,
                    List.of(new HandoffCommitSpec.SkippedToolSpec(
                            skippedInv, 1, "other_tool", "{}", ToolInvocationId.sha256LowerHex("{}"),
                            skippedInv.durableIdempotencyKey(sid), ToolRecoveryPolicy.AUTO_RETRY, "handoff skipped")));

            JournalCommitResult commitResult = journal.recordFinishedAtomic(
                    sid, claimed.ownership(), handoffInv, 1, "handoff_to_billing", null,
                    "{\"target\":\"billing\"}", argsDigest, ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                    JournalEntryStatus.COMPLETED, resultPayload, handoff, t0.plusSeconds(1));

            assertEquals(JournalEntryStatus.COMPLETED, commitResult.journalEntry().status());
            assertTrue(commitResult.journalEntry().statePatchApplied());
            assertNotNull(commitResult.committedStatePatch());
            assertEquals("turn-j1", commitResult.committedStatePatch().turnId());
            assertEquals(claimed.turn().executionIncarnation(), commitResult.committedStatePatch().executionIncarnation());
            assertEquals(handoffInv.canonicalKey(), commitResult.committedStatePatch().invocationId());
            assertNotNull(commitResult.committedProfileChange());
            assertEquals("billing", commitResult.committedProfileChange().profileId());
            assertEquals(1, commitResult.skippedEntries().size());

            // Verify SessionStore head snapshot reflects deleted coupon, updated qty, and active profile
            SessionHead head = cluster.sessionStore().loadHead(sid).orElseThrow();
            assertFalse(head.snapshot().state().get("cart").containsKey("coupon"),
                    "Null-valued stateDelta key must delete coupon from folded state");
            assertEquals(5, ((Number) head.snapshot().state().get("cart").get("qty")).intValue());
            assertEquals("billing", head.snapshot().activeProfileId());

            // Verify multimodal payload & null-preserving stateDelta round-trip from DB
            JournalEntry reloaded = journal.get(handoffInv).orElseThrow();
            assertEquals(2, reloaded.resultPayload().content().size());
            assertTrue(reloaded.resultPayload().stateDelta().containsKey("coupon"));
            assertNull(reloaded.resultPayload().stateDelta().get("coupon"));
            assertEquals(JournalEntryStatus.SKIPPED, journal.get(skippedInv).orElseThrow().status());

            // B. Rollback atomicity when fencing token is stale: ZERO journal or session mutations!
            ToolInvocationId staleInv = new ToolInvocationId("turn-j1", "asst-2", "call_stale");
            int entriesBefore = cluster.sessionStore().getAllEntries(sid).size();
            DurableOwnership wrongTokenOwn = new DurableOwnership(
                    claimed.ownership().ownerInstanceId(),
                    claimed.ownership().executionGeneration(),
                    claimed.ownership().leaseFencingToken() + 99L, claimed.turn().executionIncarnation());
            assertThrows(StaleTurnOwnershipException.class, () ->
                    journal.recordFinishedAtomic(
                            sid, wrongTokenOwn, staleInv, 2, "mutate", null, "{}",
                            ToolInvocationId.sha256LowerHex("{}"), ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                            JournalEntryStatus.COMPLETED, resultPayload, null, t0.plusSeconds(2)));
            assertTrue(journal.get(staleInv).isEmpty(), "Failed atomic commit must leave zero journal rows");
            assertEquals(entriesBefore, cluster.sessionStore().getAllEntries(sid).size(),
                    "Failed atomic commit must leave zero session entries");

            // C. Multi-unknown parallel reconciliation + repeated audit trail + flushPendingReconciledStatePatches + CAS
            ToolInvocationId unk1 = new ToolInvocationId("turn-j1", "asst-3", "tc-1");
            ToolInvocationId unk2 = new ToolInvocationId("turn-j1", "asst-3", "tc-2");
            String digest1 = ToolInvocationId.sha256LowerHex("{\"a\":1}");
            String digest2 = ToolInvocationId.sha256LowerHex("{\"b\":2}");
            journal.recordDispatched(sid, claimed.ownership(), unk1, 3, "charge_card", null, "{\"a\":1}",
                    digest1, ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, t0.plusSeconds(3));
            journal.recordDispatched(sid, claimed.ownership(), unk2, 3, "send_invoice", null, "{\"b\":2}",
                    digest2, ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, t0.plusSeconds(3));
            assertTrue(journal.markUnknown(sid, claimed.ownership(), unk1, t0.plusSeconds(4)));
            assertTrue(journal.markUnknown(sid, claimed.ownership(), unk2, t0.plusSeconds(4)));

            ContinuationCheckpoint unkCp = claimed.turn().checkpoint().toBuilder()
                    .phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                    .activeAssistantEntryId("asst-3")
                    .unknownToolCallId("tc-1")
                    .build();
            turnStore.suspend("turn-j1", claimed.ownership(), TurnStatus.SUSPENDED_UNKNOWN_EFFECT, unkCp, t0.plusSeconds(5));

            // Reconcile unk1 with SUPPLY_RESULT carrying a stateDelta -> state_patch_applied=FALSE (never touches SessionStore unleased!)
            int sessionEntriesWhileSuspended = cluster.sessionStore().getAllEntries(sid).size();
            Map<String, Object> reconDelta = new LinkedHashMap<>();
            reconDelta.put("charged", true);
            reconDelta.put("qty", null);
            JournalResultPayload reconPayload = new JournalResultPayload(
                    1, List.of(new ContentBlock.TextBlock("settled externally")), false, "cart",
                    reconDelta, Map.of(), null, null);
            ReconciliationOutcome out1 = journal.reconcile(
                    "turn-j1", unk1,
                    ReconciliationResolution.supplyResult(reconPayload, "Verified charge in Stripe dashboard"),
                    "ops-admin-1", t0.plusSeconds(6));
            assertFalse(out1.turnResumed(), "Turn must stay suspended while tc-2 is still UNKNOWN");
            assertEquals(TurnStatus.SUSPENDED_UNKNOWN_EFFECT, out1.turn().status());
            assertEquals(2000, turnStore.queryMetrics(t0.plusSeconds(7)).oldestSuspensionAgeMillis());
            assertEquals("tc-2", out1.turn().checkpoint().unknownToolCallId());
            assertEquals(JournalEntryStatus.RECONCILED, out1.journalEntry().status());
            assertFalse(out1.journalEntry().statePatchApplied(), "State patch must wait for worker lease");
            assertEquals(sessionEntriesWhileSuspended, cluster.sessionStore().getAllEntries(sid).size(),
                    "Reconciliation must never write to SessionStore while unleased");

            // Reconcile unk2 with ALLOW_RETRY -> all blocking unknowns resolved -> turn resumes to QUEUED!
            ReconciliationOutcome out2 = journal.reconcile(
                    "turn-j1", unk2,
                    ReconciliationResolution.allowRetry("Invoice API showed zero records; safe to retry"),
                    "ops-admin-1", t0.plusSeconds(7));
            assertTrue(out2.turnResumed());
            assertEquals(TurnStatus.QUEUED, out2.turn().status());
            assertEquals(ContinuationPhase.EXECUTE_TOOLS_PENDING, out2.turn().continuationPhase());
            assertNull(out2.turn().checkpoint().unknownToolCallId());
            assertEquals(JournalEntryStatus.RETRY_APPROVED, out2.journalEntry().status());

            // Worker re-claims turn -> flushes pending reconciled state patches atomically under lease (idempotent!)
            ClaimedTurn resumed = turnStore.claimNextRunnable("pod-2", Duration.ofSeconds(30), t0.plusSeconds(8)).orElseThrow();
            List<SessionEntry.StatePatchEntry> flushed = journal.flushPendingReconciledStatePatches(
                    sid, resumed.ownership(), "turn-j1", "asst-3", t0.plusSeconds(9));
            assertEquals(1, flushed.size());
            assertEquals("turn-j1", flushed.get(0).turnId());
            assertEquals(claimed.turn().executionIncarnation(), flushed.get(0).executionIncarnation());
            assertEquals(unk1.canonicalKey(), flushed.get(0).invocationId());
            assertTrue(journal.get(unk1).orElseThrow().statePatchApplied());
            assertEquals(flushed.get(0).id(), journal.get(unk1).orElseThrow().statePatchEntryId());
            // Second flush is an idempotent no-op
            assertTrue(journal.flushPendingReconciledStatePatches(
                    sid, resumed.ownership(), "turn-j1", "asst-3", t0.plusSeconds(10)).isEmpty());

            // Verify CAS RETRY_APPROVED -> DISPATCHED checks toolName & effectiveArgsDigest
            assertFalse(journal.casRetryApprovedToDispatched(
                    sid, resumed.ownership(), unk2, "wrong_tool", digest2, t0.plusSeconds(11)));
            assertFalse(journal.casRetryApprovedToDispatched(
                    sid, resumed.ownership(), unk2, "send_invoice", "wrong-digest", t0.plusSeconds(11)));
            assertTrue(journal.casRetryApprovedToDispatched(
                    sid, resumed.ownership(), unk2, "send_invoice", digest2, t0.plusSeconds(11)));
            assertFalse(journal.casRetryApprovedToDispatched(
                    sid, resumed.ownership(), unk2, "send_invoice", digest2, t0.plusSeconds(11)),
                    "Second CAS must fail once DISPATCHED");

            // Suppose retried unk2 times out AGAIN -> UNKNOWN -> suspend -> operator reconciles AGAIN with FAIL_TO_MODEL
            assertTrue(journal.markUnknown(sid, resumed.ownership(), unk2, t0.plusSeconds(12)));
            turnStore.suspend("turn-j1", resumed.ownership(), TurnStatus.SUSPENDED_UNKNOWN_EFFECT,
                    resumed.turn().checkpoint().toBuilder()
                            .phase(ContinuationPhase.UNKNOWN_EFFECT_PENDING)
                            .activeAssistantEntryId("asst-3")
                            .unknownToolCallId("tc-2")
                            .build(),
                    t0.plusSeconds(13));
            ReconciliationOutcome out3 = journal.reconcile(
                    "turn-j1", unk2,
                    ReconciliationResolution.failToModel("Invoice provider down", "Second attempt timed out"),
                    "ops-admin-2", t0.plusSeconds(14));
            assertTrue(out3.turnResumed());
            assertEquals(JournalEntryStatus.FAILED, out3.journalEntry().status());

            // Verify repeated immutable audit trail has all 3 entries in order
            List<ReconciliationAuditEntry> audits = journal.listAuditByTurn("turn-j1");
            assertEquals(3, audits.size());
            assertEquals(ReconciliationResolutionType.SUPPLY_RESULT, audits.get(0).resolutionType());
            assertEquals("ops-admin-1", audits.get(0).operatorPrincipalId());
            assertEquals(ReconciliationResolutionType.ALLOW_RETRY, audits.get(1).resolutionType());
            assertEquals(ReconciliationResolutionType.FAIL_TO_MODEL, audits.get(2).resolutionType());
            assertEquals("ops-admin-2", audits.get(2).operatorPrincipalId());
        }
    }

    // -------------------------------------------------------------------------
    // 6. Two-Phase JdbcRunControlPlane: IN_FLIGHT release + discardOnAbort=false preservation
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void twoPhaseControlPlaneReleasesDeadGenerationInFlightAndPreservesSessionNotifications(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "dur_ctrl2p");
        Instant t0 = Instant.parse("2026-12-12T10:00:00Z");
        MutableClock clock = new MutableClock(t0);

        try (JdbcCluster cluster = JdbcCluster.builder(ds).schemaAutoInit(true).clock(clock).build()) {
            JdbcRunControlPlane cp = cluster.controlPlane();
            String sid = "sess-2p";

            cp.publish(new RunControlPlane.Command.Steer("st-1", sid, "steer 1", "u1", t0, "turn-1"));
            cp.publish(new RunControlPlane.Command.Steer("st-2", sid, "steer 2", "u1", t0.plusSeconds(1), "turn-1"));
            cp.publish(new RunControlPlane.Command.Inject("inj-targeted", sid, "only for turn 1", "EXT",
                    Map.of(), true, "u1", t0.plusSeconds(2), "turn-1"));
            cp.publish(new RunControlPlane.Command.Inject("inj-subagent", sid, "subagent finished", "SUBAGENT",
                    Map.of("taskId", "bg-1"), false, "sys", t0.plusSeconds(3), null));
            cp.publish(new RunControlPlane.Command.Steer("st-other-turn", sid, "steer turn 2", "u1",
                    t0.plusSeconds(4), "turn-2"));

            // Pod 1 (generation 1) claims turn-1 commands in-flight (must NOT claim st-other-turn!)
            List<RunControlPlane.Command.Steer> steersG1 = cp.claimSteerInFlight(sid, "turn-1", 1L);
            List<RunControlPlane.Command.Inject> injectsG1 = cp.claimInjectInFlight(sid, "turn-1", 1L);
            assertEquals(List.of("st-1", "st-2"),
                    steersG1.stream().map(RunControlPlane.Command.Steer::commandId).toList());
            assertEquals(List.of("inj-targeted", "inj-subagent"),
                    injectsG1.stream().map(RunControlPlane.Command.Inject::commandId).toList());

            // Suppose Pod 1 persisted st-1 into history then CRASHED before committing st-2 / injects
            // Pod 2 takes over at generation 2 and releases stale IN_FLIGHT commands
            int released = cp.releaseInFlightForStaleGeneration(sid, "turn-1", 2L, Set.of("st-1"));
            assertEquals(3, released, "st-2, inj-targeted, and inj-subagent must return to PENDING");

            // Pod 2 re-claims st-2 only (st-1 is already COMMITTED)
            List<RunControlPlane.Command.Steer> steersG2 = cp.claimSteerInFlight(sid, "turn-1", 2L);
            assertEquals(List.of("st-2"),
                    steersG2.stream().map(RunControlPlane.Command.Steer::commandId).toList());
            assertEquals(1, cp.commitInFlightCommands(sid, List.of("st-2"), 2L));

            // Now turn-1 terminalizes while inj-targeted is PENDING and inj-subagent is IN_FLIGHT unconsumed
            List<RunControlPlane.Command.Inject> injectsG2 = cp.claimInjectInFlight(sid, "turn-1", 2L);
            assertEquals(2, injectsG2.size());
            int cancelled = cp.cancelTargetedForTurn(sid, "turn-1");
            assertEquals(1, cancelled, "Only turn-1 targeted inj-targeted must be closed");

            // Turn 2 now claims its own steer + the preserved session-scoped discardOnAbort=false subagent inject!
            List<RunControlPlane.Command.Steer> turn2Steers = cp.claimSteerInFlight(sid, "turn-2", 1L);
            List<RunControlPlane.Command.Inject> turn2Injects = cp.claimInjectInFlight(sid, "turn-2", 1L);
            assertEquals(List.of("st-other-turn"),
                    turn2Steers.stream().map(RunControlPlane.Command.Steer::commandId).toList());
            assertEquals(List.of("inj-subagent"),
                    turn2Injects.stream().map(RunControlPlane.Command.Inject::commandId).toList());
        }
    }

    // -------------------------------------------------------------------------
    // 7. Idempotency, Approval-vs-Cancel Race, Quarantine, and Safe Retention Purge
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void idempotencyApprovalCancelRaceQuarantineAndSafePurge(JdbcDialect mode) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "dur_lifecycle");
        Instant t0 = Instant.parse("2026-12-12T10:00:00Z");
        MutableClock clock = new MutableClock(t0);

        try (JdbcCluster cluster = JdbcCluster.builder(ds).schemaAutoInit(true).clock(clock).build()) {
            JdbcTurnStore turnStore = cluster.turnStore();
            String sid = "sess-life";

            // 1. Idempotency deduplication BEFORE quota enforcement & conflict on digest mismatch
            TurnRecord first = turnStore.submit(CALLER,
                    TurnSubmission.builder(sid, "hello").turnId("t-idem-1").idempotencyKey("k-1").build(),
                    new TurnQuotas(1, 1), t0);
            TurnRecord replay = turnStore.submit(CALLER,
                    TurnSubmission.builder(sid, "hello").turnId("t-idem-ignored").idempotencyKey("k-1").build(),
                    new TurnQuotas(1, 1), t0);
            assertEquals(first.turnId(), replay.turnId(), "Same idempotency key + digest must return existing turn even when quota is full");
            assertThrows(TurnIdempotencyConflictException.class, () ->
                    turnStore.submit(CALLER,
                            TurnSubmission.builder(sid, "different payload").idempotencyKey("k-1").build(),
                            TurnQuotas.unlimited(), t0));

            // 2. Concurrent approval vs cancel race -> strictly one serialized winner
            ClaimedTurn claimed = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), t0).orElseThrow();
            turnStore.suspend("t-idem-1", claimed.ownership(), TurnStatus.SUSPENDED_WAITING_APPROVAL,
                    claimed.turn().checkpoint().toBuilder()
                            .phase(ContinuationPhase.APPROVAL_PENDING)
                            .activeApprovalId("apr-race")
                            .build(),
                    t0);

            CountDownLatch raceGate = new CountDownLatch(1);
            ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
            AtomicInteger approvalWins = new AtomicInteger();
            AtomicInteger cancelWins = new AtomicInteger();
            try {
                Future<?> fApprove = exec.submit(() -> {
                    raceGate.await();
                    try {
                        TurnRecord res = turnStore.recordApprovalAndResume(
                                "t-idem-1", "apr-race", ApprovalDecision.approveOnce(), "u1", "fp", t0);
                        if (res.continuationPhase() == ContinuationPhase.APPROVAL_DECISION_READY) {
                            approvalWins.incrementAndGet();
                        }
                    } catch (DurableSessionConflictException expectedIfCancelWon) {
                        // Cancel won the race
                    }
                    return null;
                });
                Future<?> fCancel = exec.submit(() -> {
                    raceGate.await();
                    TurnRecord res = turnStore.requestCancel("t-idem-1", "u1", "cancel race", t0);
                    if (res.continuationPhase() == ContinuationPhase.CANCEL_CLEANUP_PENDING
                            && cluster.approvalStore().getDecision("apr-race")
                                    .map(a -> a.decisionKind() == ApprovalDecisionKind.CANCELLED).orElse(false)) {
                        cancelWins.incrementAndGet();
                    }
                    return null;
                });
                raceGate.countDown();
                fApprove.get(10, TimeUnit.SECONDS);
                fCancel.get(10, TimeUnit.SECONDS);
            } finally {
                HuskyExecutors.close(exec);
            }
            assertEquals(1, approvalWins.get() + cancelWins.get(),
                    "Strictly one winner between approval and cancel");

            // 无论审批与取消的提交顺序如何，已接受的取消都需要先清理。
            ClaimedTurn finishClaim = turnStore.claimNextRunnable("pod-2", Duration.ofSeconds(30), t0).orElseThrow();
            assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, finishClaim.turn().continuationPhase());
            TurnRecord cancelled = turnStore.markTerminal("t-idem-1", finishClaim.ownership(), TurnStatus.CANCELLED,
                    finishClaim.turn().checkpoint(), RunTerminationReason.ABORTED, null, null, null, t0);
            assertEquals(TurnStatus.CANCELLED, cancelled.status());

            // 3. Quarantine session -> rejects new submits & exempt from retention purge
            String qSid = "sess-quarantined";
            turnStore.submit(CALLER, TurnSubmission.builder(qSid, "q").turnId("t-q1").build(),
                    TurnQuotas.unlimited(), t0);
            ClaimedTurn qClaim = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), t0).orElseThrow();
            turnStore.quarantineSessionAndFailTurn("t-q1", qClaim.ownership(), "Branch diverged",
                    "SESSION_BRANCH_DIVERGED", "Missing entry", t0);
            assertTrue(turnStore.isQuarantined(qSid));
            assertEquals("Branch diverged", turnStore.getQuarantineReason(qSid).orElseThrow());
            assertThrows(SessionQuarantinedException.class, () ->
                    turnStore.submit(CALLER, TurnSubmission.text(qSid, "blocked"), TurnQuotas.unlimited(), t0));

            // 4. Safe retention purge deletes t-idem-1 + its approval, preserves quarantined t-q1
            assertEquals(1, turnStore.purgeTerminalBefore(t0.plusSeconds(1), 100));
            assertTrue(turnStore.getTurn("t-idem-1").isEmpty());
            assertTrue(cluster.approvalStore().getDecision("apr-race").isEmpty());
            assertTrue(turnStore.getTurn("t-q1").isPresent(), "Quarantined session turns must never be purged");
        }
    }
}
