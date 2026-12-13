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
}
