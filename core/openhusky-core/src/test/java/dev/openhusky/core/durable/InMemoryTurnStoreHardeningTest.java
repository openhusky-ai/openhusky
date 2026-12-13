package dev.openhusky.core.durable;

import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.core.tool.Principal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class InMemoryTurnStoreHardeningTest {
    private final InMemoryTurnStore store = new InMemoryTurnStore();
    private final Instant now = Instant.parse("2026-12-12T12:00:00Z");

    private ClaimedTurn start(String id) {
        store.submit(Principal.anonymous(), TurnSubmission.builder(id, "hello").turnId(id).build(), null, now);
        return store.claimNextRunnable("pod", Duration.ofMinutes(1), now).orElseThrow();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void releasedRunningHeadCanBeRecovered(boolean all) {
        var c = start("t");
        if (all) store.leaseManager().releaseAllForOwner("pod");
        else c.close();
        assertEquals(1, store.reclaimStaleRunning(1, Duration.ZERO, now).size());
        assertEquals(2, store.claimNextRunnable("next", Duration.ofMinutes(1), now)
                .orElseThrow().turn().executionGeneration());
    }

    @ParameterizedTest
    @ValueSource(strings = {"approval", "unknown", "yield", "retry", "complete", "reclaim"})
    void cancellationWinsCompetingTransition(String transition) {
        var c = start("t");
        var cp = c.turn().checkpoint();
        store.requestCancel("t", "user", "cancel", now);
        var result = switch (transition) {
            case "approval" -> store.suspend("t", c.ownership(), TurnStatus.SUSPENDED_WAITING_APPROVAL, cp, now);
            case "unknown" -> store.suspend("t", c.ownership(), TurnStatus.SUSPENDED_UNKNOWN_EFFECT, cp, now);
            case "yield" -> store.yieldForShutdown("t", c.ownership(), cp, Duration.ZERO, now);
            case "retry" -> store.requeueForRetry("t", c.ownership(), cp, Duration.ofHours(1), "err", null, now);
            case "complete" -> store.markTerminal("t", c.ownership(), TurnStatus.COMPLETED, cp,
                    RunTerminationReason.COMPLETED, "ok", null, null, now);
            default -> {
                c.close();
                yield store.reclaimStaleRunning(1, Duration.ofHours(1), now).get(0);
            }
        };
        assertEquals(TurnStatus.QUEUED, result.status());
        assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, result.continuationPhase());
        assertTrue(store.claimNextRunnable("next", Duration.ofMinutes(1), now).isPresent());
    }

    @Test
    void adoptionFencesExpiredInlineWriterAtTheSuppliedTime() {
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        var sessions = new InMemorySessionStore();
        var leases = new InMemorySessionLeaseManager(clock, sessions);
        var turns = new InMemoryTurnStore(leases, sessions, new InMemoryApprovalStore(clock), clock);
        var ttl = Duration.ofSeconds(30);
        var lease = leases.tryAcquire("s", "inline", "prompt", ttl).orElseThrow();
        sessions.create(SessionHeader.builder("s").tenantId("a").principalId("alice").build());
        turns.submit(Principal.of("alice", "a"), TurnSubmission.text("s", "one"), null, now.plus(ttl));
        assertTrue(sessions.loadHead("s").orElseThrow().fencingEpoch() > lease.fencingToken());
        assertFalse(lease.isValid());
    }

    @Test
    void aggregateMetricsExcludeTerminalTurns() {
        assertEquals(TurnStoreMetrics.EMPTY, store.queryMetrics(now));
        var a = start("a");
        store.suspend("a", a.ownership(), TurnStatus.SUSPENDED_WAITING_APPROVAL, a.turn().checkpoint(), now);
        var b = start("b");
        store.suspend("b", b.ownership(), TurnStatus.SUSPENDED_UNKNOWN_EFFECT, b.turn().checkpoint(), now.plusSeconds(1));
        assertEquals(new TurnStoreMetrics(1, 1, 0, 3000), store.queryMetrics(now.plusSeconds(3)));
        store.requestCancel("a", "user", "cancel", now.plusSeconds(3));
        assertEquals(new TurnStoreMetrics(1, 0, 1, 2000), store.queryMetrics(now.plusSeconds(3)));
        var c = store.claimNextRunnable("next", Duration.ofMinutes(1), now.plusSeconds(3)).orElseThrow();
        store.markTerminal("a", c.ownership(), TurnStatus.CANCELLED, c.turn().checkpoint(),
                RunTerminationReason.ABORTED, null, null, null, now.plusSeconds(3));
        assertEquals(new TurnStoreMetrics(1, 0, 0, 0), store.queryMetrics(now));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void reclaimStaleRunningBoundsCleanupPhaseCrashesAndPreservesHead(int maxCleanup) {
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        var sessions = new InMemorySessionStore();
        var leases = new InMemorySessionLeaseManager(clock, sessions);
        var turns = new InMemoryTurnStore(leases, sessions, new InMemoryApprovalStore(clock), clock);
        turns.submit(Principal.anonymous(), TurnSubmission.builder("s", "hello").turnId("s").build(), null, now);
        turns.submit(Principal.anonymous(), TurnSubmission.builder("s", "successor").turnId("t2").build(), null, now);
        var c = turns.claimNextRunnable("pod", Duration.ofSeconds(60), now).orElseThrow();
        // Enter FAILURE_CLEANUP_PENDING
        var failCp = c.turn().checkpoint().toBuilder()
                .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                .pendingErrorCode("BOOM")
                .pendingErrorMessage("boom")
                .build();
        turns.updateCheckpoint("s", c.ownership(), failCp, now);

        Instant t = now;
        for (int attempt = 1; attempt <= maxCleanup; attempt++) {
            t = t.plusSeconds(61);
            var reclaimed = turns.reclaimStaleRunning(10, Duration.ZERO, maxCleanup, t);
            assertEquals(1, reclaimed.size());
            var rec = reclaimed.get(0);
            assertEquals(attempt, rec.checkpoint().cleanupAttempts());
            if (attempt < maxCleanup) {
                assertEquals(TurnStatus.QUEUED, rec.status());
                assertEquals(attempt == 1 ? ContinuationPhase.FAILURE_CLEANUP_PENDING : ContinuationPhase.CANCEL_CLEANUP_PENDING,
                        rec.continuationPhase());
                // Cancel arriving mid-failure-cleanup must preserve consumed cleanup budget
                if (attempt == 1) {
                    turns.requestCancel("s", "alice", "stop", t);
                }
                c = turns.claimNextRunnable("w-" + attempt, Duration.ofSeconds(60), t).orElseThrow();
                if (attempt == 1) {
                    assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, c.turn().continuationPhase());
                    assertEquals(1, c.turn().checkpoint().cleanupAttempts());
                }
            } else {
                assertEquals(TurnStatus.FAILED, rec.status());
                assertEquals(ContinuationPhase.TERMINAL, rec.continuationPhase());
                assertEquals("CLEANUP_FAILED_QUARANTINED", rec.errorCode());
                assertTrue(turns.isQuarantined("s"));
                // Successor turn must remain blocked under quarantined session
                assertTrue(turns.claimNextRunnable("w-after", Duration.ofSeconds(60), t).isEmpty());
                // Stale owner must be rejected
                final var staleOwner = c.ownership();
                final var staleTime = t;
                assertThrows(StaleTurnOwnershipException.class, () -> turns.markTerminal(
                        "s", staleOwner, TurnStatus.COMPLETED, failCp,
                        RunTerminationReason.COMPLETED, "late", null, null, staleTime));
            }
        }
    }

    @Test
    void synchronousQuarantinePersistsUpdatedCleanupAttemptsCheckpoint() {
        var c = start("s");
        var exhaustedCp = c.turn().checkpoint().toBuilder()
                .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                .cleanupAttempts(3)
                .build();
        var failed = store.quarantineSessionAndFailTurn(
                "s", c.ownership(), exhaustedCp, "cleanup failed", "CLEANUP_FAILED_QUARANTINED", "err", now);
        assertEquals(TurnStatus.FAILED, failed.status());
        assertEquals(ContinuationPhase.TERMINAL, failed.continuationPhase());
        assertEquals(3, failed.checkpoint().cleanupAttempts());
        assertTrue(store.isQuarantined("s"));
    }

    @Test
    void reclaimFailureCleanupWithCancelRequestedSwitchesImmediatelyAndBackoffsSubsequentCancelCrash() {
        var sessions = new InMemorySessionStore();
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        var leases = new InMemorySessionLeaseManager(clock, sessions);
        var turns = new InMemoryTurnStore(leases, sessions, new InMemoryApprovalStore(clock), clock);

        turns.submit(Principal.anonymous(), TurnSubmission.builder("s", "hello").turnId("s").build(), null, now);
        var c = turns.claimNextRunnable("pod", Duration.ofSeconds(60), now).orElseThrow();
        var failCp = c.turn().checkpoint().toBuilder()
                .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                .pendingErrorCode("BOOM")
                .pendingErrorMessage("boom")
                .build();
        turns.updateCheckpoint("s", c.ownership(), failCp, now);
        // Cancel arrives while worker is in FAILURE_CLEANUP_PENDING (still RUNNING)
        turns.requestCancel("s", "alice", "cancel now", now.plusSeconds(1));

        Duration backoff = Duration.ofMinutes(5);
        Instant t1 = now.plusSeconds(65);
        var r1 = turns.reclaimStaleRunning(10, backoff, 3, t1);
        assertEquals(1, r1.size());
        var rec1 = r1.get(0);
        assertEquals(TurnStatus.QUEUED, rec1.status());
        assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, rec1.continuationPhase());
        assertEquals(1, rec1.checkpoint().cleanupAttempts());
        assertEquals(t1, rec1.nextAttemptAt(),
                "First transition from FAILURE_CLEANUP_PENDING to CANCEL_CLEANUP_PENDING must be immediately claimable");

        // Immediately claimable at t1 (not delayed by 5-minute backoff)
        var c2 = turns.claimNextRunnable("w-cancel", Duration.ofSeconds(60), t1).orElseThrow();
        assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, c2.turn().continuationPhase());

        // Subsequent crash already IN CANCEL_CLEANUP_PENDING must apply backoff
        Instant t2 = t1.plusSeconds(65);
        var r2 = turns.reclaimStaleRunning(10, backoff, 3, t2);
        assertEquals(1, r2.size());
        var rec2 = r2.get(0);
        assertEquals(TurnStatus.QUEUED, rec2.status());
        assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, rec2.continuationPhase());
        assertEquals(2, rec2.checkpoint().cleanupAttempts());
        assertEquals(t2.plus(backoff), rec2.nextAttemptAt(),
                "Repeated crash already in CANCEL_CLEANUP_PENDING must apply retry backoff");
        assertTrue(turns.claimNextRunnable("w-early", Duration.ofSeconds(60), t2).isEmpty());
    }
}
