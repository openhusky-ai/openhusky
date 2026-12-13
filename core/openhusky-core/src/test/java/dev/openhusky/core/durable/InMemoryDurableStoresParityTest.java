package dev.openhusky.core.durable;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionBusyException;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.DurableInfrastructure;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.StaleSessionWriteException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class InMemoryDurableStoresParityTest {

    private static final Principal CALLER = Principal.of("user-1", "tenant-1");

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            now.updateAndGet(t -> t.plus(delta));
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    }

    @Test
    void retentionUsesTheBundledClockUnlessOverridden() {
        var clock = new MutableClock(Instant.parse("2020-01-01T00:00:00Z"));
        var infra = DurableInfrastructure.inMemory(clock);
        try (var runtime = AgentRuntime.builder().infrastructure(infra).model(ModelSpec.custom("local", 4096, 512))
                     .provider((request, signal, sink) -> new ChatResponse(Message.AssistantMessage.text("done"),
                             StopReason.END_TURN, TokenUsage.ZERO, "local")).build();
             var worker = DurableTurnRuntime.builder(runtime).autoStart(false).turnRetention(Duration.ofDays(30)).build();
             var earlier = DurableTurnRuntime.builder(runtime).autoStart(false).turnRetention(Duration.ofDays(30))
                     .clock(Clock.fixed(clock.instant(), ZoneOffset.UTC)).build()) {
            var turn = worker.submit(CALLER, TurnSubmission.text("s", "go"));
            assertTrue(worker.processNextTurnOnce());
            assertEquals(TurnStatus.COMPLETED, worker.getTurn(CALLER, turn.turnId()).orElseThrow().status());
            assertEquals(0, worker.purgeExpiredOnce());
            clock.advance(Duration.ofDays(31));
            assertEquals(0, earlier.purgeExpiredOnce());
            assertEquals(1, worker.purgeExpiredOnce());
            assertTrue(worker.getTurn(CALLER, turn.turnId()).isEmpty());
        }
    }

    @Test
    void idempotencyKeyFormatValidationAndSanitizedTurnView() {
        ToolInvocationId step1 = new ToolInvocationId("turn-1", "asst-1", "call_0");
        ToolInvocationId step2 = new ToolInvocationId("turn-1", "asst-2", "call_0");

        String k1 = step1.durableIdempotencyKey("sess-1");
        String k2 = step2.durableIdempotencyKey("sess-1");
        assertTrue(k1.startsWith("ohv1:"));
        assertEquals(69, k1.length());
        assertEquals(69, k2.length());
        assertNotEquals(k1, k2, "Repeated call_0 across steps must produce distinct idempotency keys");

        // Reserved metadata namespace rejected
        assertThrows(IllegalArgumentException.class, () ->
                TurnSubmission.builder("sess-1", "hi")
                        .metadata(Map.of("openhusky.durable.turnId", "spoofed"))
                        .build());

        // turnId > 96 chars rejected
        assertThrows(IllegalArgumentException.class, () ->
                TurnSubmission.builder("sess-1", "hi")
                        .turnId("t".repeat(97))
                        .build());

        // TurnReconciliationPolicy defaults to denyAll
        assertFalse(TurnReconciliationPolicy.denyAll().canReconcile(CALLER, null, null, null));
    }

    @Test
    void inMemoryTurnStoreDualCaseClaimAdoptionGateAndFencingParity() {
        Instant t0 = Instant.parse("2026-12-12T10:00:00Z");
        MutableClock clock = new MutableClock(t0);
        InMemorySessionStore sessionStore = new InMemorySessionStore();
        InMemorySessionLeaseManager leaseManager = new InMemorySessionLeaseManager(clock, sessionStore);
        InMemoryApprovalStore approvalStore = new InMemoryApprovalStore(clock);
        InMemoryTurnStore turnStore = new InMemoryTurnStore(leaseManager, sessionStore, approvalStore, clock);
        InMemoryToolExecutionJournal journal = new InMemoryToolExecutionJournal(turnStore, sessionStore, clock);

        // 1. Adoption gate rejects existing session with active inline PendingApprovalEntry
        String sidPending = "sess-inline-approval";
        sessionStore.create(SessionHeader.builder(sidPending)
                .principalId(CALLER.id()).tenantId(CALLER.tenantId()).build());
        sessionStore.appendToLeaf(sidPending, p -> new SessionEntry.PendingApprovalEntry(
                "pa-1", p, t0, "apr-inline", "run-inline", 1, 1,
                SessionEntry.PendingApprovalEntry.STATUS_PENDING, "asst-inline",
                "tc-1", "refund", "{}", "confirm",
                List.of(), List.of(), Map.of(), Map.of(), "m", "p", "fp", Map.of()));
        assertThrows(DurableSessionConflictException.class, () ->
                turnStore.submit(CALLER, TurnSubmission.text(sidPending, "adopt"), TurnQuotas.unlimited(), t0));
        assertFalse(turnStore.isDurableMode(sidPending));

        // 2. Adoption gate rejects existing session with unclosed inline AssistantMessage(tool_calls)
        String sidDangling = "sess-inline-dangling";
        sessionStore.create(SessionHeader.builder(sidDangling)
                .principalId(CALLER.id()).tenantId(CALLER.tenantId()).build());
        sessionStore.appendToLeaf(sidDangling, p -> new SessionEntry.MessageEntry(
                "asst-dangling", p, t0,
                new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("tc-1", "write_file", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of())));
        assertThrows(DurableSessionConflictException.class, () ->
                turnStore.submit(CALLER, TurnSubmission.text(sidDangling, "adopt"), TurnQuotas.unlimited(), t0));
        assertFalse(turnStore.isDurableMode(sidDangling));

        // 3. Adoption gate rejects active inline lease
        String sidLeased = "sess-inline-leased";
        try (SessionLease inlineLease = leaseManager.tryAcquire(sidLeased, "inline-pod", "prompt", Duration.ofSeconds(30)).orElseThrow()) {
            assertThrows(SessionBusyException.class, () ->
                    turnStore.submit(CALLER, TurnSubmission.text(sidLeased, "adopt"), TurnQuotas.unlimited(), t0));
            assertFalse(turnStore.isDurableMode(sidLeased));
        }

        // 4. Dual-case claimNextRunnable: delayed T1 is NEVER overtaken by due T2
        String sid = "sess-fifo";
        TurnRecord t1 = turnStore.submit(CALLER,
                TurnSubmission.builder(sid, "first").turnId("turn-1").nextAttemptAt(t0.plusSeconds(60)).build(),
                TurnQuotas.unlimited(), t0);
        TurnRecord t2 = turnStore.submit(CALLER,
                TurnSubmission.builder(sid, "second").turnId("turn-2").nextAttemptAt(t0).build(),
                TurnQuotas.unlimited(), t0);
        assertEquals(1L, t1.seqNo());
        assertEquals(2L, t2.seqNo());
        assertTrue(turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), t0).isEmpty(),
                "Immediately due T2 must never overtake delayed T1");

        clock.advance(Duration.ofSeconds(61));
        ClaimedTurn claimed1 = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), clock.instant()).orElseThrow();
        assertEquals("turn-1", claimed1.turn().turnId());
        assertTrue(turnStore.claimNextRunnable("pod-2", Duration.ofSeconds(30), clock.instant()).isEmpty());

        // Yield advances fencing token immediately -> stale writes rejected
        DurableOwnership oldOwn = claimed1.ownership();
        turnStore.yieldForShutdown("turn-1", oldOwn, claimed1.turn().checkpoint(), Duration.ofSeconds(5), clock.instant());
        assertThrows(StaleTurnOwnershipException.class, () ->
                turnStore.updateCheckpoint("turn-1", oldOwn, claimed1.turn().checkpoint(), clock.instant()));
        assertThrows(StaleSessionWriteException.class, () ->
                sessionStore.appendToLeafFenced(sid, oldOwn.leaseFencingToken(), p ->
                        new SessionEntry.MessageEntry("stale-1", p, clock.instant(), Message.UserMessage.of("stale"))));

        // Re-claim reserved head (Case 1)
        ClaimedTurn claimed1b = turnStore.claimNextRunnable("pod-2", Duration.ofSeconds(30), clock.instant()).orElseThrow();
        assertEquals("turn-1", claimed1b.turn().turnId());
        assertEquals(2L, claimed1b.turn().executionGeneration());
        assertEquals(1, claimed1b.turn().yieldCount());

        // Atomic journal + state patch + handoff commit
        ToolInvocationId inv1 = new ToolInvocationId("turn-1", "asst-1", "call_0");
        ToolInvocationId inv2 = new ToolInvocationId("turn-1", "asst-1", "call_1");
        Map<String, Object> delta = new LinkedHashMap<>();
        delta.put("orderId", "O-1");
        delta.put("draft", null);
        JournalResultPayload payload = new JournalResultPayload(
                1, List.of(new ContentBlock.TextBlock("ok")), false, "orders", delta, Map.of(), null, null);
        HandoffCommitSpec handoff = new HandoffCommitSpec(
                "billing", "triage", "refund requested", true,
                List.of(new HandoffCommitSpec.SkippedToolSpec(
                        inv2, 1, "noop", "{}", ToolInvocationId.sha256LowerHex("{}"),
                        inv2.durableIdempotencyKey(sid), ToolRecoveryPolicy.AUTO_RETRY, "handoff")));

        JournalCommitResult commitRes = journal.recordFinishedAtomic(
                sid, claimed1b.ownership(), inv1, 1, "handoff_tool", null, "{}",
                ToolInvocationId.sha256LowerHex("{}"), ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION,
                JournalEntryStatus.COMPLETED, payload, handoff, clock.instant());
        assertNotNull(commitRes.committedStatePatch());
        assertEquals("turn-1", commitRes.committedStatePatch().turnId());
        assertEquals(inv1.canonicalKey(), commitRes.committedStatePatch().invocationId());
        assertTrue(commitRes.committedStatePatch().patch().containsKey("draft"));
        assertNull(commitRes.committedStatePatch().patch().get("draft"));
        assertNotNull(commitRes.committedProfileChange());
        assertEquals("billing", commitRes.committedProfileChange().profileId());
        assertEquals(1, commitRes.skippedEntries().size());
        assertEquals(JournalEntryStatus.SKIPPED, journal.get(inv2).orElseThrow().status());

        // Complete T1 -> T2 becomes claimable
        turnStore.markTerminal("turn-1", claimed1b.ownership(), TurnStatus.COMPLETED,
                claimed1b.turn().checkpoint(), RunTerminationReason.COMPLETED, "done-1", null, null, clock.instant());
        ClaimedTurn claimed2 = turnStore.claimNextRunnable("pod-2", Duration.ofSeconds(30), clock.instant()).orElseThrow();
        assertEquals("turn-2", claimed2.turn().turnId());

        // Suspend T2 for approval -> resume approval -> re-claim
        ContinuationCheckpoint aprCp = claimed2.turn().checkpoint().toBuilder()
                .phase(ContinuationPhase.APPROVAL_PENDING)
                .activeApprovalId("apr-2")
                .build();
        turnStore.suspend("turn-2", claimed2.ownership(), TurnStatus.SUSPENDED_WAITING_APPROVAL, aprCp, clock.instant());
        TurnRecord resumed = turnStore.recordApprovalAndResume(
                "turn-2", "apr-2", ApprovalDecision.approveOnce(), "user-1", "fp-1", clock.instant());
        assertEquals(TurnStatus.QUEUED, resumed.status());
        assertEquals(ContinuationPhase.APPROVAL_DECISION_READY, resumed.continuationPhase());
        assertEquals(ApprovalDecisionKind.APPROVED, approvalStore.getDecision("apr-2").orElseThrow().decisionKind());

        ClaimedTurn claimed2b = turnStore.claimNextRunnable("pod-1", Duration.ofSeconds(30), clock.instant()).orElseThrow();
        assertEquals("turn-2", claimed2b.turn().turnId());
        turnStore.markTerminal("turn-2", claimed2b.ownership(), TurnStatus.COMPLETED,
                claimed2b.turn().checkpoint(), RunTerminationReason.COMPLETED, "done-2", null, null, clock.instant());

        // Safe retention purge
        assertEquals(2, turnStore.purgeTerminalBefore(clock.instant().plusSeconds(1), 10));
        assertTrue(turnStore.getTurn("turn-1").isEmpty());
        assertTrue(journal.listByTurn("turn-1").isEmpty());
        assertTrue(approvalStore.getDecision("apr-2").isEmpty());
    }

    @Test
    void inMemoryRunControlPlaneTwoPhaseLifecycleAndTurnTerminalization() {
        Instant t0 = Instant.parse("2026-12-12T10:00:00Z");
        InMemoryRunControlPlane cp = new InMemoryRunControlPlane();

        cp.publish(new RunControlPlane.Command.Steer("st-turn", "s1", "steer turn-1", "u1", t0, "turn-1"));
        cp.publish(new RunControlPlane.Command.Inject("inj-turn", "s1", "turn-scoped", "EXT", Map.of(), true, "u1", t0, "turn-1"));
        cp.publish(new RunControlPlane.Command.Inject("inj-subagent", "s1", "subagent done", "SUBAGENT", Map.of(), false, "sys", t0, null));

        // Claim in-flight for generation 1
        List<RunControlPlane.Command.Steer> steersGen1 = cp.claimSteerInFlight("s1", "turn-1", 1L);
        List<RunControlPlane.Command.Inject> injectsGen1 = cp.claimInjectInFlight("s1", "turn-1", 1L);
        assertEquals(1, steersGen1.size());
        assertEquals(2, injectsGen1.size());
        assertTrue(cp.claimSteerInFlight("s1", "turn-1", 1L).isEmpty());

        // Crash after committing only st-turn; generation 2 releases uncommitted commands back to PENDING
        int released = cp.releaseInFlightForStaleGeneration("s1", "turn-1", 2L, List.of("st-turn"));
        assertEquals(2, released);
        assertTrue(cp.claimSteerInFlight("s1", "turn-1", 2L).isEmpty(), "Committed st-turn must not redeliver");

        // Turn terminalization cancels turn-scoped inj-turn while preserving session-scoped discardOnAbort=false inj-subagent
        int cancelled = cp.cancelTargetedForTurn("s1", "turn-1");
        assertEquals(1, cancelled);

        List<RunControlPlane.Command.Inject> nextTurnInjects = cp.claimInjectInFlight("s1", "turn-2", 1L);
        assertEquals(1, nextTurnInjects.size());
        assertEquals("inj-subagent", nextTurnInjects.get(0).commandId());
        assertEquals(1, cp.commitInFlightCommands("s1", List.of("inj-subagent"), 1L));
        assertTrue(cp.claimInjectInFlight("s1", "turn-2", 1L).isEmpty());
    }
}
