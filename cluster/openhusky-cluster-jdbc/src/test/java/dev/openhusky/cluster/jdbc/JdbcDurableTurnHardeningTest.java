package dev.openhusky.cluster.jdbc;

import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.DurableAgUiStreamBridge;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.StaleStreamWriteException;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.durable.ClaimedTurn;
import dev.openhusky.core.durable.ContinuationPhase;
import dev.openhusky.core.durable.DurableException;
import dev.openhusky.core.durable.DurableInfrastructureException;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.UnknownEffectInfo;
import dev.openhusky.core.durable.JournalEntryStatus;
import dev.openhusky.core.durable.JournalResultPayload;
import dev.openhusky.core.durable.StaleTurnOwnershipException;
import dev.openhusky.core.durable.ToolInvocationId;
import dev.openhusky.core.durable.ToolRecoveryPolicy;
import dev.openhusky.core.durable.TurnQuotas;
import dev.openhusky.core.durable.TurnStatus;
import dev.openhusky.core.durable.TurnStoreMetrics;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.runtime.SessionAccessPolicy;
import dev.openhusky.core.schedule.OverlapPolicy;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleKind;
import dev.openhusky.core.schedule.ScheduleQuotas;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.StaleSessionWriteException;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import dev.openhusky.session.jdbc.JdbcSupport;
import dev.openhusky.session.jdbc.SqlDialect;
import org.h2.jdbcx.JdbcConnectionPool;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class JdbcDurableTurnHardeningTest {
    private static final Instant NOW = Instant.parse("2026-12-12T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Duration TTL = Duration.ofSeconds(30);
    private static final Principal USER = Principal.of("alice", "a");
    private static final TurnSubmission FIRST = TurnSubmission.builder("s", "one").turnId("t1").build();
    private static final TurnSubmission SECOND = TurnSubmission.builder("s", "two").turnId("t2").build();
    private final DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "hardening");

    private JdbcCluster cluster() {
        return JdbcCluster.builder(ds).schemaAutoInit(true).clock(CLOCK).build();
    }

    private ClaimedTurn start(JdbcTurnStore store) {
        store.submit(USER, FIRST, null, NOW);
        store.submit(USER, SECOND, null, NOW);
        return store.claimNextRunnable("pod", TTL, NOW).orElseThrow();
    }

    @Test
    void inlineRecoveryAndCancellationRespectCommandScope() {
        try (var cluster = cluster()) {
            for (RunControlPlane cp : List.of(cluster.controlPlane(), new dev.openhusky.core.cluster.InMemoryRunControlPlane())) {
                var targeted = new RunControlPlane.Command.Steer("st", "s", "only t", "alice", NOW, "t");
                cp.publish(targeted);
                assertEquals(List.of(targeted), cp.claimSteerInFlight("s", "t", 1));
                assertEquals(0, cp.releaseInFlightForStaleGeneration("s", null, 2, List.of()));
                assertEquals(1, cp.releaseInFlightForStaleGeneration("s", "t", 2, List.of()));
                assertTrue(cp.drainSteer("s").isEmpty());
                for (boolean discard : List.of(true, false)) {
                    cp.publish(new RunControlPlane.Command.Inject("i" + discard, "s", "message", "external",
                            Map.of(), discard, "alice", NOW));
                }
                assertEquals(2, cp.claimInjectInFlight("s", "t", 2).size());
                assertEquals(2, cp.cancelTargetedForTurn("s", "t"));
                assertEquals(List.of("ifalse"), cp.claimInjectInFlight("s", "next", 1).stream()
                        .map(RunControlPlane.Command::commandId).toList());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"close", "releaseAll", "expired"})
    void reclaimWithoutOptionalStreams(String path) throws Exception {
        try (var cluster = cluster(); var conn = ds.getConnection(); var statement = conn.createStatement()) {
            var store = cluster.turnStore();
            var c = start(store);
            statement.execute("DROP TABLE openhusky_run_events");
            statement.execute("DROP TABLE openhusky_run_streams");
            if ("close".equals(path)) c.close();
            if ("releaseAll".equals(path)) cluster.leaseManager().releaseAllForOwner("pod");
            Instant now = "expired".equals(path) ? NOW.plus(TTL) : NOW;
            assertEquals(1, store.reclaimStaleRunning(1, Duration.ZERO, now).size());
            var retry = store.claimNextRunnable("replacement", TTL, now).orElseThrow();
            assertEquals("t1", retry.turn().turnId());
            assertEquals(2, retry.turn().executionGeneration());
            assertThrows(StaleTurnOwnershipException.class,
                    () -> store.updateCheckpoint("t1", c.ownership(), c.turn().checkpoint(), now));
        }
    }

    @Test
    void incompatibleLeaseManagersRejectedAtConstruction() {
        var other = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "other");
        for (var manager : List.of(JdbcSessionLeaseManager.builder(other).build(),
                JdbcSessionLeaseManager.builder(ds).dialect(JdbcDialect.MYSQL).build(),
                JdbcSessionLeaseManager.builder(ds).tablePrefix("other_").build())) {
            assertThrows(IllegalArgumentException.class, () -> JdbcTurnStore.builder(ds).leaseManager(manager).build());
        }
    }

    @Test
    void defaultSubmitProtectsDedupAndNewAdmission() {
        try (var cluster = cluster()) {
            for (var store : List.of(cluster.turnStore(), new dev.openhusky.core.durable.InMemoryTurnStore())) {
                var sub = TurnSubmission.builder("s", "one").idempotencyKey("key").build();
                var other = Principal.of("bob", "b");
                store.submit(USER, SessionAccessPolicy.PRINCIPAL_ISOLATED, sub, null, NOW);
                assertThrows(SessionAccessDeniedException.class, () -> store.submit(other, sub, null, NOW));
                assertThrows(SessionAccessDeniedException.class, () -> store.submit(other, SECOND, null, NOW));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void forcedShutdownReclaimsReleasedHead(boolean releaseAll) {
        try (var cluster = cluster()) {
            var store = cluster.turnStore();
            var old = start(store);
            if (releaseAll) cluster.leaseManager().releaseAllForOwner("pod");
            else old.lease().close();
            assertThrows(StaleTurnOwnershipException.class,
                    () -> store.updateCheckpoint("t1", old.ownership(), old.turn().checkpoint(), NOW));
            assertEquals(1, store.reclaimStaleRunning(1, Duration.ZERO, NOW).size());
            var next = store.claimNextRunnable("new", TTL, NOW).orElseThrow();
            assertEquals("t1", next.turn().turnId());
            assertEquals(2, next.turn().executionGeneration());
            assertTrue(next.lease().fencingToken() >= old.lease().fencingToken() + 3);
            store.markTerminal("t1", next.ownership(), TurnStatus.COMPLETED, next.turn().checkpoint(),
                    RunTerminationReason.COMPLETED, "ok", null, null, NOW);
            assertEquals("t2", store.claimNextRunnable("new", TTL, NOW).orElseThrow().turn().turnId());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"close", "releaseAll", "reclaim"})
    void forcedReleaseRevokesStreamBeforeReclaimOrTakeover(String operation) {
        try (var cluster = cluster(); var log = JdbcEventStreamLog.builder(ds).schemaAutoInit(true).clock(CLOCK).build()) {
            var store = cluster.turnStore();
            var c = start(store);
            log.claimWriterGeneration("t1", "s", c.turn().executionGeneration());
            switch (operation) {
                case "close" -> c.close();
                case "releaseAll" -> cluster.leaseManager().releaseAllForOwner("pod");
                default -> assertEquals(1, store.reclaimStaleRunning(1, Duration.ZERO, NOW.plus(TTL)).size());
            }
            assertThrows(StaleStreamWriteException.class, () -> log.appendFenced("t1", 1,
                    new AgUiEvent.TextMessageContent("m", "late", 1L, Map.of())));
            store.reclaimStaleRunning(1, Duration.ZERO, NOW.plus(TTL));
            assertEquals(2, log.writerGeneration("t1"));
            assertEquals(2, log.claimWriterGeneration("t1", "s", 2).writerGeneration());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"yield", "retry", "complete", "reclaim"})
    void cancellationWinsOtherTransitions(String operation) {
        try (var cluster = cluster()) {
            var store = cluster.turnStore();
            var c = start(store);
            var cp = c.turn().checkpoint();
            store.requestCancel("t1", "alice", "cancel", NOW);
            var result = switch (operation) {
                case "yield" -> store.yieldForShutdown("t1", c.ownership(), cp, TTL, NOW);
                case "retry" -> store.requeueForRetry("t1", c.ownership(), cp, TTL, "err", null, NOW);
                case "complete" -> store.markTerminal("t1", c.ownership(), TurnStatus.COMPLETED, cp,
                        RunTerminationReason.COMPLETED, "ok", null, null, NOW);
                default -> {
                    c.close();
                    yield store.reclaimStaleRunning(1, TTL, NOW).get(0);
                }
            };
            assertEquals(TurnStatus.QUEUED, result.status());
            assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, result.continuationPhase());
            assertEquals("t1", store.claimNextRunnable("new", TTL, NOW).orElseThrow().turn().turnId());
        }
    }

    @Test
    void guardrailDecisionAndCommandIdsRoundTripThroughCheckpointJson() {
        try (var cluster = cluster()) {
            var store = cluster.turnStore();
            var claimed = start(store);
            var checkpoint = claimed.turn().checkpoint().toBuilder().phase(ContinuationPhase.FINALIZATION_PENDING)
                    .guardrailDecision(dev.openhusky.core.durable.GuardrailDecision.BLOCK_REDACTED)
                    .pendingTerminationReason(RunTerminationReason.GUARDRAIL_BLOCKED)
                    .blockedCommandIds(List.of("steer-1", "steer-2")).pendingFinalOutputText("refused").build();
            store.updateCheckpoint("t1", claimed.ownership(), checkpoint, NOW);
            assertEquals(checkpoint, store.getTurn("t1").orElseThrow().checkpoint());
        }
    }

    @Test
    void derivedStoreDoesNotBypassInlineApprovalAndMismatchedSchemasFailFast() {
        var sessions = JdbcSessionStore.builder(ds).schemaAutoInit(true).build();
        sessions.create(SessionHeader.builder("s").principalId(USER.id()).tenantId(USER.tenantId()).build());
        sessions.appendToLeaf("s", p -> new SessionEntry.PendingApprovalEntry("pa", p, NOW, "approval", "inline",
                1, 1, SessionEntry.PendingApprovalEntry.STATUS_PENDING, "asst", "call", "tool", "{}", "approval",
                List.of(), List.of(), Map.of(), Map.of(), "m", "p", "fp", Map.of()));
        var store = JdbcTurnStore.builder(ds).schemaAutoInit(true).build();
        assertThrows(DurableSessionConflictException.class, () -> store.submit(USER, FIRST, null, NOW));
        assertFalse(store.isDurableMode("s"));
        var foreign = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "foreign");
        var foreignSessions = JdbcSessionStore.builder(foreign).build();
        assertThrows(IllegalArgumentException.class, () -> JdbcTurnStore.builder(ds).sessionStore(foreignSessions).build());
        assertThrows(IllegalArgumentException.class, () -> JdbcToolExecutionJournal.builder(foreign, store).build());
        var other = JdbcSessionStore.builder(ds).tablePrefix("other_").build();
        assertThrows(IllegalArgumentException.class, () -> JdbcTurnStore.builder(ds).sessionStore(other).build());
        assertThrows(IllegalArgumentException.class,
                () -> JdbcToolExecutionJournal.builder(ds, store).sessionStore(other).build());
    }

    @Test
    void adoptionFencesExpiredInlineWriterBeforeFirstClaim() {
        try (var cluster = cluster()) {
            var lease = cluster.leaseManager().tryAcquire("s", "inline", "prompt", TTL).orElseThrow();
            var sessions = cluster.sessionStore();
            sessions.create(SessionHeader.builder("s").tenantId("a").principalId("alice").build());
            cluster.turnStore().submit(USER, FIRST, null, NOW.plus(TTL));
            assertTrue(sessions.loadHead("s").orElseThrow().fencingEpoch() > lease.fencingToken());
            assertThrows(StaleSessionWriteException.class, () -> sessions.appendToLeafFenced("s",
                    lease.fencingToken(), p -> new SessionEntry.MessageEntry("late", p, NOW, Message.UserMessage.of("late"))));
        }
    }

    @ParameterizedTest
    @EnumSource(value = TurnStatus.class, names = {"SUSPENDED_UNKNOWN_EFFECT", "SUSPENDED_WAITING_APPROVAL"})
    void cancellationWinsSuspension(TurnStatus status) {
        try (var cluster = cluster()) {
            var store = cluster.turnStore();
            var c = start(store);
            store.requestCancel("t1", "alice", "stop", NOW);
            var cp = c.turn().checkpoint().toBuilder().phase(status == TurnStatus.SUSPENDED_UNKNOWN_EFFECT
                    ? ContinuationPhase.UNKNOWN_EFFECT_PENDING : ContinuationPhase.APPROVAL_PENDING).build();
            var queued = store.suspend("t1", c.ownership(), status, cp, NOW);
            assertEquals(TurnStatus.QUEUED, queued.status());
            assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, queued.continuationPhase());
            assertNull(queued.ownerInstanceId());
            assertEquals("t1", store.claimNextRunnable("b", TTL, NOW).orElseThrow().turn().turnId());
        }
    }

    @ParameterizedTest
    @EnumSource(value = ContinuationPhase.class, names = {"CANCEL_CLEANUP_PENDING", "FAILURE_CLEANUP_PENDING"})
    void cleanupAndQuarantineBlockSuccessors(ContinuationPhase phase) throws Exception {
        try (var cluster = cluster()) {
            var store = cluster.turnStore();
            var c = start(store);
            var cp = c.turn().checkpoint().toBuilder().phase(phase).cleanupAttempts(1).build();
            store.requeueForRetry("t1", c.ownership(), cp, TTL, "CLEANUP", "failed", NOW);
            assertTrue(store.claimNextRunnable("b", TTL, NOW).isEmpty());
            var retry = store.claimNextRunnable("b", TTL, NOW.plus(TTL)).orElseThrow();
            assertEquals("t1", retry.turn().turnId());
            assertEquals(1, retry.turn().checkpoint().cleanupAttempts());
            store.quarantineSessionAndFailTurn("t1", retry.ownership(), "cleanup", null, null, NOW.plus(TTL));
            assertTrue(store.isQuarantined("s"));
            try (var conn = ds.getConnection()) {
                assertEquals("t1", store.lockQueueRow(conn, "s").activeTurnId());
            }
            assertTrue(store.claimNextRunnable("b", TTL, NOW.plus(TTL)).isEmpty());
            assertEquals(0, store.purgeTerminalBefore(NOW.plusSeconds(90), 1));
        }
    }

    @Test
    void terminalRetentionAlsoWorksWithoutAgUiTables() throws Exception {
        try (var cluster = cluster(); var conn = ds.getConnection(); var statement = conn.createStatement()) {
            var store = cluster.turnStore();
            var claim = start(store);
            store.markTerminal("t1", claim.ownership(), TurnStatus.COMPLETED, claim.turn().checkpoint(),
                    RunTerminationReason.COMPLETED, "done", null, null, NOW);
            statement.execute("DROP TABLE openhusky_run_events");
            statement.execute("DROP TABLE openhusky_run_streams");
            assertEquals(1, store.purgeTerminalBefore(NOW.plusSeconds(1), 1));
            assertTrue(store.getTurn("t1").isEmpty());
        }
    }

    @Test
    void ownerPrecedesDedupAndQuotaBeforeHeaderExists() {
        try (var cluster = cluster()) {
            var store = cluster.turnStore();
            var policy = SessionAccessPolicy.PRINCIPAL_ISOLATED;
            var sub = TurnSubmission.builder("s", "one").idempotencyKey("key").build();
            var quota = new TurnQuotas(1, 1);
            store.submit(USER, policy, sub, quota, NOW);
            assertTrue(cluster.sessionStore().getHeader("s").isEmpty());
            for (var caller : List.of(Principal.of("alice", "b"), Principal.of("bob", "a"))) {
                assertThrows(SessionAccessDeniedException.class, () -> store.submit(caller, policy, sub, quota, NOW));
                assertThrows(SessionAccessDeniedException.class, () -> store.submit(caller, policy, SECOND, quota, NOW));
            }
            assertEquals(USER, store.getSessionOwner("s").orElseThrow());
            cluster.sessionStore().create(SessionHeader.builder("owned").principalId("owner").tenantId("a").build());
            store.submit(USER, SessionAccessPolicy.TENANT_ISOLATED, TurnSubmission.text("owned", "ok"), null, NOW);
            assertEquals(Principal.of("owner", "a"), store.getSessionOwner("owned").orElseThrow());
        }
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void concurrentTenantQuotaAcrossSessions(JdbcDialect mode) throws Exception {
        var data = JdbcSessionLeaseManagerTest.createDataSource(mode, "quota");
        var exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try (var cluster = JdbcCluster.builder(data).dialect(mode).schemaAutoInit(true).build()) {
            var store = cluster.turnStore();
            var ready = new CountDownLatch(8);
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                var sub = TurnSubmission.text("s" + i, "test");
                results.add(exec.submit(() -> {
                    ready.countDown();
                    assertTrue(ready.await(5, TimeUnit.SECONDS));
                    try {
                        store.submit(USER, sub, new TurnQuotas(0, 2), NOW);
                        return 1;
                    } catch (DurableException e) {
                        assertEquals("TENANT_QUEUE_QUOTA_EXCEEDED", e.errorCode());
                        return 0;
                    }
                }));
            }
            int count = 0;
            for (var f : results) count += f.get(10, TimeUnit.SECONDS);
            assertEquals(2, count);
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    @Test
    void singleConnectionAdoptionAndDerivedJournalCommit() {
        var pool = JdbcConnectionPool.create((JdbcDataSource) ds);
        pool.setMaxConnections(1);
        pool.setLoginTimeout(1);
        try {
            var sessions = JdbcSessionStore.builder(pool).schemaAutoInit(true).build();
            sessions.create(SessionHeader.builder("s").tenantId("a").principalId("alice").build());
            var store = JdbcTurnStore.builder(pool).sessionStore(sessions).schemaAutoInit(true).build();
            var journal = JdbcToolExecutionJournal.builder(pool, store).build();
            var c = start(store);
            var id = new ToolInvocationId("t1", "assistant", "call");
            var payload = new JournalResultPayload(1, List.of(), false, "state", Map.of("k", "v"), null, null, null);
            var result = journal.recordFinishedAtomic("s", c.ownership(), id, 1, "tool", null, "{}",
                    ToolInvocationId.sha256LowerHex("{}"), ToolRecoveryPolicy.AUTO_RETRY, JournalEntryStatus.COMPLETED,
                    payload, null, NOW);
            var patch = (SessionEntry.StatePatchEntry) sessions.getAllEntries("s").get(0);
            assertEquals(c.turn().executionIncarnation(), patch.executionIncarnation());
            assertEquals(patch.id(), result.journalEntry().statePatchEntryId());
            assertTrue(result.journalEntry().statePatchApplied());
        } finally {
            pool.dispose();
        }
    }

    @Test
    void journalFailureRollsBackAlreadyAppendedPatch() throws Exception {
        try (var cluster = cluster()) {
            var c = start(cluster.turnStore());
            var journal = cluster.toolExecutionJournal();
            var id = new ToolInvocationId("t1", "assistant", "call");
            var digest = ToolInvocationId.sha256LowerHex("{}");
            journal.recordDispatched("s", c.ownership(), id, 1, "tool", null, "{}",
                    digest, ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, NOW);
            try (var conn = ds.getConnection(); var statement = conn.createStatement()) {
                statement.execute("ALTER TABLE openhusky_turn_tool_executions "
                        + "ADD CONSTRAINT reject_commit CHECK (status <> 'COMPLETED')");
            }
            var payload = new JournalResultPayload(1, List.of(), false, "state", Map.of("k", "v"), null, null, null);
            assertThrows(DurableInfrastructureException.class, () -> journal.recordFinishedAtomic(
                    "s", c.ownership(), id, 1, "tool", null, "{}", digest,
                    ToolRecoveryPolicy.SUSPEND_FOR_RECONCILIATION, JournalEntryStatus.COMPLETED, payload, null, NOW));
            assertTrue(cluster.sessionStore().getAllEntries("s").isEmpty());
            var row = journal.get(id).orElseThrow();
            assertEquals(JournalEntryStatus.DISPATCHED, row.status());
            assertFalse(row.statePatchApplied());
            assertNull(row.statePatchEntryId());
        }
    }

    @Test
    void inlineCrashReleasesOnlySessionCommandsAndFencesStaleCommit() {
        try (var cluster = cluster()) {
            var cp = cluster.controlPlane();
            SessionLease first = cluster.leaseManager().tryAcquire("s", "a", "inline", TTL).orElseThrow();
            cp.publish(new RunControlPlane.Command.Steer("st", "s", "steer", "alice", NOW, null));
            cp.publish(new RunControlPlane.Command.Inject("inj", "s", "report", "SUBAGENT",
                    Map.of(), false, "alice", NOW, null));
            cp.publish(new RunControlPlane.Command.Steer("target", "s", "steer", "alice", NOW, "t1"));
            assertEquals(1, cp.claimSteerInFlight("s", null, first.fencingToken()).size());
            assertEquals(1, cp.claimSteerInFlight("s", "t1", first.fencingToken()).size());
            assertEquals(1, cp.claimInjectInFlight("s", null, first.fencingToken()).size());
            first.close();
            try (var second = cluster.leaseManager().tryAcquire("s", "b", "inline", TTL).orElseThrow()) {
                long epoch = second.fencingToken();
                assertEquals(1, cp.releaseInFlightForStaleGeneration("s", null, epoch, List.of("st")));
                assertTrue(cp.claimSteerInFlight("s", null, epoch).isEmpty());
                assertEquals(1, cp.claimInjectInFlight("s", null, epoch).size());
                assertEquals(0, cp.commitInFlightCommands("s", List.of("inj"), first.fencingToken()));
                assertEquals(1, cp.commitInFlightCommands("s", List.of("inj"), epoch));
                assertTrue(cp.claimInjectInFlight("s", null, epoch).isEmpty());
            }
        }
    }

    @Test
    void aggregateSuspensionsAndCleanupAcrossSessions() {
        try (var cluster = cluster()) {
            var store = cluster.turnStore();
            assertEquals(TurnStoreMetrics.EMPTY, store.queryMetrics(NOW));
            assertEquals(TurnStoreMetrics.EMPTY, JdbcTurnStore.builder(ds).build().queryMetrics(null));
            var a = start(store);
            store.suspend("t1", a.ownership(), TurnStatus.SUSPENDED_WAITING_APPROVAL, a.turn().checkpoint(), NOW);
            var b = store.submit(USER, TurnSubmission.text("other", "test"), null, NOW);
            var c = store.claimNextRunnable("pod", TTL, NOW).orElseThrow();
            store.suspend(b.turnId(), c.ownership(), TurnStatus.SUSPENDED_UNKNOWN_EFFECT, b.checkpoint(), NOW.plusSeconds(1));
            assertEquals(new TurnStoreMetrics(1, 1, 0, 3000), store.queryMetrics(NOW.plusSeconds(3)));
            store.requestCancel("t1", "alice", "stop", NOW.plusSeconds(3));
            assertEquals(new TurnStoreMetrics(1, 0, 1, 2000), store.queryMetrics(NOW.plusSeconds(3)));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectedAdmissionDoesNotReserveOwner(boolean jdbc) {
        try (var cluster = jdbc ? cluster() : null) {
            TurnStore turns = jdbc ? cluster.turnStore() : new InMemoryTurnStore();
            var quotas = new TurnQuotas(0, 1);
            var policy = SessionAccessPolicy.PRINCIPAL_ISOLATED;
            turns.submit(USER, policy, FIRST, quotas, NOW);
            var other = TurnSubmission.text("other", "other");
            assertThrows(DurableException.class, () -> turns.submit(USER, policy, other, quotas, NOW));
            assertTrue(turns.getSessionOwner("other").isEmpty());
            var bob = Principal.of("bob", "b");
            turns.submit(bob, policy, other, quotas, NOW);
            assertEquals(bob, turns.getSessionOwner("other").orElseThrow());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unknownAndFinalizedRowsCannotBeOverwritten(boolean jdbc) {
        try (var cluster = jdbc ? cluster() : null) {
            var memory = new InMemoryTurnStore();
            TurnStore turns = jdbc ? cluster.turnStore() : memory;
            ToolExecutionJournal journal = jdbc ? cluster.toolExecutionJournal() : new InMemoryToolExecutionJournal(memory, null);
            turns.submit(USER, FIRST, null, NOW);
            var owner = turns.claimNextRunnable("pod", TTL, NOW).orElseThrow().ownership();
            var id = new ToolInvocationId("t1", "assistant", "c");
            var policy = ToolRecoveryPolicy.FAIL_TO_MODEL;
            String digest = ToolInvocationId.sha256LowerHex("{}");
            var effect = new UnknownEffectInfo(id, "s", 1, "write", id.durableIdempotencyKey("s"),
                    "{}", digest, "approved", policy, JournalEntryStatus.UNKNOWN, NOW, NOW);
            assertThrows(DurableSessionConflictException.class, () ->
                    journal.flushPendingReconciledStatePatches("wrong", owner, "t1", "assistant", NOW));
            assertTrue(journal.recordOrMarkUnknown(owner, effect, NOW));
            assertTrue(journal.recordOrMarkUnknown(owner, effect, NOW));
            assertThrows(DurableSessionConflictException.class, () ->
                    journal.recordDispatched("s", owner, id, 1, "write", null, "{}", digest, policy, NOW));
            assertFalse(journal.casRetryApprovedToDispatched("s", owner, id, "write", digest, NOW));
            assertThrows(DurableSessionConflictException.class, () ->
                    journal.recordFinishedAtomic("s", owner, id, 1, "write", null, "{}", digest, policy,
                            JournalEntryStatus.FAILED, JournalResultPayload.errorText("late"), null, NOW));
            assertEquals(effect, UnknownEffectInfo.fromJournalEntry("s", journal.get(id).orElseThrow()));
            var done = new ToolInvocationId("t1", "assistant", "done");
            journal.recordFinishedAtomic("s", owner, done, 1, "write", null, "{}", digest, policy,
                    JournalEntryStatus.COMPLETED, JournalResultPayload.okText("ok"), null, NOW);
            var finished = journal.get(done).orElseThrow();
            assertFalse(journal.recordOrMarkUnknown(owner, UnknownEffectInfo.fromJournalEntry("s", finished), NOW));
            assertEquals(finished, journal.get(done).orElseThrow());
        }
    }

    @Test
    void streamIncarnationAndWriterFencesMatchAcrossStores() {
        try (var jdbc = JdbcEventStreamLog.builder(ds).schemaAutoInit(true).clock(CLOCK).build()) {
            for (EventStreamLog log : List.of(jdbc, new dev.openhusky.agui.InMemoryEventStreamLog())) {
                log.registerRunThread("inline", "s");
                var content = new AgUiEvent.TextMessageContent("m", "foreign", 1, Map.of());
                assertThrows(SecurityException.class, () -> log.append("inline", "other", content));
                assertThrows(SecurityException.class, () -> log.markTerminal("inline", "other"));
                assertTrue(log.readAfter("inline", 0, 10).isEmpty());
                assertFalse(log.isTerminal("inline"));
                log.registerRunThread("t1", "s", "first");
                log.claimWriterGeneration("t1", "s", 8, "first");
                var frame = new AgUiEvent.RunStarted("s", "t1", 1, Map.of());
                log.appendFenced("t1", 8, "first", frame, null);
                assertThrows(IllegalStateException.class, () -> log.registerRunThread("t1", "s", "second"));
                log.markTerminalFenced("t1", 8, "first");
                log.registerRunThread("t1", "s", "first");
                assertTrue(log.isTerminal("t1"));
                assertThrows(SecurityException.class, () -> log.registerRunThread("t1", "other", "second"));
                assertThrows(SecurityException.class, () -> log.claimWriterGeneration("t1", "other", 1, "second"));
                assertEquals(1, log.readAfter("t1", 0, 10).size());
                assertThrows(IllegalStateException.class, () -> log.claimWriterGeneration("t1", "s", 1, "second"));
                assertThrows(IllegalStateException.class, () -> log.registerRunThread("t1", "s", "second"));
                log.purgeIncarnation("t1", "first");
                var claim = log.claimWriterGeneration("t1", "s", 1, "second");
                log.purgeIncarnation("t1", "first");
                assertFalse(claim.terminal());
                assertEquals(0, claim.lastSequenceId());
                assertEquals("second", log.streamMetadata("t1").orElseThrow().incarnation());
                assertTrue(log.readAfter("t1", 0, 10).isEmpty());
                for (long stale : List.of(1L, 8L, 9L)) {
                    assertThrows(StaleStreamWriteException.class,
                            () -> log.appendFenced("t1", stale, "first", frame, null));
                    assertThrows(StaleStreamWriteException.class,
                            () -> log.markTerminalFenced("t1", stale, "first"));
                    assertThrows(StaleStreamWriteException.class, () -> log.revokeWriter("t1", stale, "first"));
                }
                assertThrows(StaleStreamWriteException.class, () -> log.appendFenced("t1", 9, "second", frame, null));
                assertFalse(log.isTerminal("t1"));
                assertEquals(1, log.appendFenced("t1", 1, "second", frame, null));
                assertTrue(log.revokeWriter("t1", 1, "second"));
                assertThrows(StaleStreamWriteException.class, () -> log.appendFenced("t1", 1, frame));
            }
        }
    }

    @Test
    void revokeFencesWriterBeforeTakeoverAndPreservesLastSnapshot() {
        try (var log = JdbcEventStreamLog.builder(ds).schemaAutoInit(true).clock(CLOCK).build()) {
            log.claimWriterGeneration("t1", "s", 1);
            var snapshot = new EventStreamLog.OpenSpansSnapshot("msg", null, List.of(), null);
            var frame = new AgUiEvent.TextMessageStart("msg", "assistant", 1L, Map.of());
            log.appendFenced("t1", 1, frame, snapshot);
            assertTrue(log.revokeWriter("t1", 1));
            assertFalse(log.revokeWriter("t1", 1));
            assertThrows(StaleStreamWriteException.class, () -> log.appendFenced("t1", 1, frame));
            assertThrows(StaleStreamWriteException.class, () -> log.append("t1", frame));
            assertThrows(StaleStreamWriteException.class, () -> log.markTerminalFenced("t1", 1));
            assertThrows(StaleStreamWriteException.class, () -> log.updateOpenSpans("t1", 1, EventStreamLog.OpenSpansSnapshot.EMPTY));
            var meta = log.streamMetadata("t1").orElseThrow();
            assertEquals("s", meta.sessionId());
            assertEquals(2, meta.writerGeneration());
            assertEquals(1, meta.lastSequenceId());
            assertEquals(NOW, meta.updatedAt());
            assertFalse(meta.isTerminal());
            assertEquals(snapshot, log.claimWriterGeneration("t1", "s", 2).openSpans());
            log.appendFenced("t1", 2, new AgUiEvent.TextMessageEnd("msg", 2L, Map.of()), EventStreamLog.OpenSpansSnapshot.EMPTY);
            assertEquals(EventStreamLog.OpenSpansSnapshot.EMPTY, log.loadOpenSpans("t1"));
        }
    }

    @ParameterizedTest
    @EnumSource(value = TurnStatus.class, names = {"SUSPENDED_UNKNOWN_EFFECT", "SUSPENDED_WAITING_APPROVAL"})
    void streamBindingAndSuspendedFramesSurvivePurge(TurnStatus status) {
        try (var cluster = cluster(); var log = JdbcEventStreamLog.builder(ds).schemaAutoInit(true).clock(CLOCK).build()) {
            var store = cluster.turnStore();
            var c = start(store);
            log.claimWriterGeneration("t1", "s", 1);
            var snapshot = new EventStreamLog.OpenSpansSnapshot("msg", null, List.of(), null);
            log.appendFenced("t1", 1, new AgUiEvent.TextMessageStart("msg", "assistant", 1L, Map.of()), snapshot);
            assertThrows(SecurityException.class, () -> log.registerRunThread("t1", "other"));
            assertThrows(SecurityException.class, () -> log.claimWriterGeneration("t1", "other", 2));
            var phase = status == TurnStatus.SUSPENDED_WAITING_APPROVAL
                    ? ContinuationPhase.APPROVAL_PENDING : ContinuationPhase.UNKNOWN_EFFECT_PENDING;
            store.suspend("t1", c.ownership(), status, c.turn().checkpoint().toBuilder().phase(phase).build(), NOW);
            log.registerRunThread("orphan", "other");
            assertEquals(1, log.purgeStaleUnterminated(NOW.plusSeconds(1)));
            assertEquals(snapshot, log.loadOpenSpans("t1"));
            assertEquals(1, log.readAfter("t1", 0, 10).size());
        }
    }

    @Test
    void mysqlDialectUsesMicrosecondCurrentTimestampSql() {
        assertEquals("CURRENT_TIMESTAMP(6)", JdbcDialect.MYSQL.currentTimestampSql());
        assertEquals("SELECT CURRENT_TIMESTAMP(6)", JdbcDialect.MYSQL.currentTimestampQuerySql());
        assertEquals("CURRENT_TIMESTAMP", JdbcDialect.POSTGRESQL.currentTimestampSql());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void jdbcReclaimStaleRunningBoundsCleanupCrashesQuarantinesAndClosesAgUiStream(int maxCleanup) throws Exception {
        try (var cluster = cluster();
             var log = JdbcEventStreamLog.builder(ds).schemaAutoInit(true).clock(CLOCK).build();
             var bridge = DurableAgUiStreamBridge.create(log, cluster.turnStore(), false)) {
            var store = cluster.turnStore();
            var c = start(store);
            bridge.onTurnSubmitted(c.turn());
            bridge.onTurnAttemptStarted(c.turn(), c.ownership());
            var failCp = c.turn().checkpoint().toBuilder()
                    .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                    .pendingErrorCode("BOOM")
                    .pendingErrorMessage("boom")
                    .build();
            store.updateCheckpoint("t1", c.ownership(), failCp, NOW);

            Instant t = NOW;
            for (int attempt = 1; attempt <= maxCleanup; attempt++) {
                t = t.plusSeconds(61);
                var reclaimed = store.reclaimStaleRunning(10, Duration.ZERO, maxCleanup, t);
                assertEquals(1, reclaimed.size());
                var rec = reclaimed.get(0);
                assertEquals(attempt, rec.checkpoint().cleanupAttempts());
                if (attempt < maxCleanup) {
                    assertEquals(TurnStatus.QUEUED, rec.status());
                    if (attempt == 1) {
                        store.requestCancel("t1", rec.executionIncarnation(), "alice", "stop", t);
                    }
                    c = store.claimNextRunnable("w-" + attempt, Duration.ofSeconds(60), t).orElseThrow();
                    if (attempt == 1) {
                        assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, c.turn().continuationPhase());
                        assertEquals(1, c.turn().checkpoint().cleanupAttempts());
                    }
                } else {
                    assertEquals(TurnStatus.FAILED, rec.status());
                    assertEquals(ContinuationPhase.TERMINAL, rec.continuationPhase());
                    assertEquals("CLEANUP_FAILED_QUARANTINED", rec.errorCode());
                    assertTrue(store.isQuarantined("s"));
                    // Reserved head active_turn_id preserved for inspection; successor blocked
                    assertTrue(store.claimNextRunnable("w-after", Duration.ofSeconds(60), t).isEmpty());
                    // Terminal observer notification closes already-revoked AG-UI stream cleanly
                    bridge.onTurnFailed(rec, null, rec.errorCode());
                    assertTrue(log.isTerminal("t1"));
                    // Stale writer rejected
                    final var staleOwner = c.ownership();
                    final var staleTime = t;
                    assertThrows(StaleTurnOwnershipException.class, () -> store.markTerminal(
                            "t1", staleOwner, TurnStatus.COMPLETED, failCp,
                            RunTerminationReason.COMPLETED, "late", null, null, staleTime));
                }
            }
        }
    }

    @Test
    void jdbcReclaimFailureCleanupWithCancelRequestedSchedulesImmediateCancelCleanupAndPreservesBudget() {
        try (var cluster = cluster()) {
            var store = cluster.turnStore();
            var c = start(store);
            var failCp = c.turn().checkpoint().toBuilder()
                    .phase(ContinuationPhase.FAILURE_CLEANUP_PENDING)
                    .pendingErrorCode("BOOM")
                    .pendingErrorMessage("boom")
                    .build();
            store.updateCheckpoint("t1", c.ownership(), failCp, NOW);
            store.requestCancel("t1", c.turn().executionIncarnation(), "alice", "cancel now", NOW.plusSeconds(1));

            Duration backoff = Duration.ofMinutes(5);
            Instant t1 = NOW.plusSeconds(65);
            var r1 = store.reclaimStaleRunning(10, backoff, 3, t1);
            assertEquals(1, r1.size());
            var rec1 = r1.get(0);
            assertEquals(TurnStatus.QUEUED, rec1.status());
            assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, rec1.continuationPhase());
            assertEquals(1, rec1.checkpoint().cleanupAttempts());
            assertEquals(t1, rec1.nextAttemptAt(),
                    "First switch from FAILURE_CLEANUP_PENDING to CANCEL_CLEANUP_PENDING must be immediately claimable");

            var c2 = store.claimNextRunnable("w-cancel", Duration.ofSeconds(60), t1).orElseThrow();
            assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, c2.turn().continuationPhase());

            Instant t2 = t1.plusSeconds(65);
            var r2 = store.reclaimStaleRunning(10, backoff, 3, t2);
            assertEquals(1, r2.size());
            var rec2 = r2.get(0);
            assertEquals(TurnStatus.QUEUED, rec2.status());
            assertEquals(ContinuationPhase.CANCEL_CLEANUP_PENDING, rec2.continuationPhase());
            assertEquals(2, rec2.checkpoint().cleanupAttempts());
            assertEquals(t2.plus(backoff), rec2.nextAttemptAt(),
                    "Repeated crash already in CANCEL_CLEANUP_PENDING must apply retry backoff");
            assertTrue(store.claimNextRunnable("w-early", Duration.ofSeconds(60), t2).isEmpty());
        }
    }

    @Test
    void mysqlUsesUtcTimestampWithoutMutatingSessionTimezoneOnSharedConnections() throws Exception {
        List<String> executedSessionStatements = new ArrayList<>();
        List<String> preparedSql = new ArrayList<>();
        Instant expectedUtc = Instant.parse("2026-12-13T03:30:00.123456Z");

        for (String product : List.of("MySQL", "MariaDB")) {
            executedSessionStatements.clear();
            preparedSql.clear();
            DatabaseMetaData mysqlMeta = (DatabaseMetaData) Proxy.newProxyInstance(
                    DatabaseMetaData.class.getClassLoader(),
                    new Class<?>[]{DatabaseMetaData.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "getDatabaseProductName" -> product;
                        case "getURL" -> "jdbc:mysql://127.0.0.1:3306/openhusky";
                        default -> null;
                    });
            Statement fakeStmt = (Statement) Proxy.newProxyInstance(
                    Statement.class.getClassLoader(),
                    new Class<?>[]{Statement.class},
                    (p, m, a) -> {
                        if ("execute".equals(m.getName())) {
                            executedSessionStatements.add((String) a[0]);
                            return false;
                        }
                        return null;
                    });
            ResultSet fakeRs = (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "next" -> true;
                        case "getTimestamp" -> {
                            assertEquals(1, a[0]);
                            assertInstanceOf(Calendar.class, a[1]);
                            assertEquals(0, ((Calendar) a[1]).getTimeZone().getRawOffset());
                            yield Timestamp.from(expectedUtc);
                        }
                        default -> null;
                    });
            PreparedStatement fakePs = (PreparedStatement) Proxy.newProxyInstance(
                    PreparedStatement.class.getClassLoader(),
                    new Class<?>[]{PreparedStatement.class},
                    (p, m, a) -> "executeQuery".equals(m.getName()) ? fakeRs : null);
            Connection fakeMysqlConn = (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "getMetaData" -> mysqlMeta;
                        case "createStatement" -> fakeStmt;
                        case "prepareStatement" -> {
                            preparedSql.add((String) a[0]);
                            yield fakePs;
                        }
                        default -> null;
                    });

            assertTrue(JdbcSupport.isMysqlOrMariaDbServer(fakeMysqlConn));
            assertEquals("UTC_TIMESTAMP(6)", JdbcDurableSupport.currentTimestampExprSql(fakeMysqlConn, JdbcDialect.MYSQL));
            assertEquals("SELECT UTC_TIMESTAMP(6)", JdbcDurableSupport.currentTimestampQuerySql(fakeMysqlConn, JdbcDialect.MYSQL));
            assertEquals(expectedUtc, JdbcDurableSupport.queryDbCurrentTimestamp(fakeMysqlConn, JdbcDialect.MYSQL));
            assertEquals(List.of("SELECT UTC_TIMESTAMP(6)"), preparedSql);
            assertTrue(executedSessionStatements.isEmpty(),
                    "Must never mutate @@session.time_zone on shared pool connections");
        }

        // H2 in MODE=MySQL is NOT a real MySQL server -> preserves CURRENT_TIMESTAMP(6)
        try (Connection h2Conn = ds.getConnection()) {
            assertFalse(JdbcSupport.isMysqlOrMariaDbServer(h2Conn));
            assertEquals("CURRENT_TIMESTAMP(6)", JdbcDurableSupport.currentTimestampExprSql(h2Conn, JdbcDialect.MYSQL));
            assertEquals("SELECT CURRENT_TIMESTAMP(6)", JdbcDurableSupport.currentTimestampQuerySql(h2Conn, JdbcDialect.MYSQL));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PostgreSQL", "MySQL"})
    void dbCurrentTimestampMatchesRealInstantAndFutureWorkIsNotClaimedEarly(String h2Mode) throws Exception {
        JdbcDataSource modeDs = new JdbcDataSource();
        modeDs.setURL("jdbc:h2:mem:dbclock_" + h2Mode + "_" + System.nanoTime()
                + ";MODE=" + h2Mode + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        modeDs.setUser("sa");
        modeDs.setPassword("");

        // Build cluster WITHOUT test clock (production DB-server clock path)
        try (var liveClockCluster = JdbcCluster.builder(modeDs).schemaAutoInit(true).build()) {
            try (Connection c = modeDs.getConnection()) {
                Instant before = Instant.now();
                Instant dbNow = JdbcDurableSupport.queryDbCurrentTimestamp(c, liveClockCluster.dialect());
                Instant after = Instant.now();
                assertFalse(dbNow.isBefore(before.minusSeconds(5)),
                        "DB current timestamp too far behind real UTC: dbNow=" + dbNow + ", before=" + before);
                assertFalse(dbNow.isAfter(after.plusSeconds(5)),
                        "DB current timestamp too far ahead of real UTC: dbNow=" + dbNow + ", after=" + after);
            }

            // Caller-managed external transaction lease acquisition + normal lease inspection
            var leaseMgr = liveClockCluster.leaseManager();
            try (Connection extConn = modeDs.getConnection()) {
                extConn.setAutoCommit(false);
                var acquired = leaseMgr.tryAcquireInTransaction(
                        extConn, "s-ext-lease", "pod-ext", "test", Duration.ofSeconds(30), null);
                extConn.commit();
                assertTrue(acquired.isPresent());
                assertTrue(leaseMgr.isLeased("s-ext-lease"));
            }

            // Future scheduled task (+60s) must NOT be claimed early; due task (-2s) MUST be claimed
            var scheduleStore = liveClockCluster.scheduleStore();
            Instant now = Instant.now();
            ScheduleRecord futureSched = new ScheduleRecord(
                    "sched-future", "s-sched", "default", "alice", ScheduleKind.ONCE_AT,
                    null, null, "UTC", "future prompt",
                    ScheduleDeliveryMode.WAKEUP, OverlapPolicy.INJECT_AT_STEP,
                    false, true, null, null, ScheduleStatus.ACTIVE,
                    now.plusSeconds(60), null, 0, 1, null, 0L, 0, 3,
                    null, null, null, null, Map.of(), now, now);
            scheduleStore.create(futureSched, ScheduleQuotas.unlimited());
            assertTrue(scheduleStore.claimDue(null, "pod-a", Duration.ofSeconds(30), 10).isEmpty(),
                    "Future schedule must not be claimed prematurely under DB clock");

            ScheduleRecord dueSched = new ScheduleRecord(
                    "sched-due", "s-sched", "default", "alice", ScheduleKind.ONCE_AT,
                    null, null, "UTC", "due prompt",
                    ScheduleDeliveryMode.WAKEUP, OverlapPolicy.INJECT_AT_STEP,
                    false, true, null, null, ScheduleStatus.ACTIVE,
                    now.minusSeconds(2), null, 0, 1, null, 0L, 0, 3,
                    null, null, null, null, Map.of(), now.minusSeconds(5), now.minusSeconds(5));
            scheduleStore.create(dueSched, ScheduleQuotas.unlimited());
            List<ScheduleRecord> claimedSchedules = scheduleStore.claimDue(null, "pod-a", Duration.ofSeconds(30), 10);
            assertEquals(1, claimedSchedules.size());
            assertEquals("sched-due", claimedSchedules.get(0).scheduleId());

            // Future-backed-off durable turn (+60s) must NOT be claimed early under DB clock
            var turnStore = liveClockCluster.turnStore();
            turnStore.submit(Principal.of("alice", "default"),
                    TurnSubmission.builder("s-future-turn", "later").turnId("t-future").build(), null, null);
            var claimedTurn = turnStore.claimNextRunnable("pod-a", Duration.ofSeconds(30), null).orElseThrow();
            turnStore.requeueForRetry("t-future", claimedTurn.ownership(), claimedTurn.turn().checkpoint(),
                    Duration.ofSeconds(60), "TRANSIENT", "wait 60s", null);
            assertTrue(turnStore.claimNextRunnable("pod-b", Duration.ofSeconds(30), null).isEmpty(),
                    "Backed-off future turn must not be claimed prematurely under DB clock");
        }
    }

    @Test
    void customSqlDialectLocalTimestampPreservesDefaultDecodingForClockAndMetrics() throws Exception {
        JdbcDataSource customDs = new JdbcDataSource();
        customDs.setURL("jdbc:h2:mem:custom_localts_" + System.nanoTime() + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        customDs.setUser("sa");
        customDs.setPassword("");

        SqlDialect baseDialect = new TestClusterSpiSqlDialect();
        SqlDialect customDialect = (SqlDialect) Proxy.newProxyInstance(
                SqlDialect.class.getClassLoader(),
                new Class<?>[]{SqlDialect.class},
                (p, m, a) -> switch (m.getName()) {
                    case "currentTimestampSql" -> "LOCALTIMESTAMP";
                    case "currentTimestampQuerySql" -> "SELECT LOCALTIMESTAMP";
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    default -> m.invoke(baseDialect, a);
                });

        try (var customCluster = JdbcCluster.builder(customDs).dialect(customDialect).schemaAutoInit(true).build()) {
            try (Connection c = customDs.getConnection()) {
                Instant before = Instant.now();
                Instant dbNow = JdbcDurableSupport.queryDbCurrentTimestamp(c, customDialect);
                Instant after = Instant.now();
                assertFalse(dbNow.isBefore(before.minusSeconds(5)),
                        "Custom SPI LOCALTIMESTAMP skewed behind real Instant: dbNow=" + dbNow + ", before=" + before);
                assertFalse(dbNow.isAfter(after.plusSeconds(5)),
                        "Custom SPI LOCALTIMESTAMP skewed ahead of real Instant: dbNow=" + dbNow + ", after=" + after);
            }

            var turnStore = customCluster.turnStore();
            turnStore.submit(Principal.of("alice", "default"),
                    TurnSubmission.builder("s-custom-metrics", "approve").turnId("t-custom-susp").build(), null, null);
            var claimed = turnStore.claimNextRunnable("pod-a", Duration.ofSeconds(30), null).orElseThrow();
            turnStore.suspend("t-custom-susp", claimed.ownership(), TurnStatus.SUSPENDED_WAITING_APPROVAL,
                    claimed.turn().checkpoint().toBuilder().phase(ContinuationPhase.APPROVAL_PENDING).build(), null);
            TurnStoreMetrics metrics = turnStore.queryMetrics(null);
            assertEquals(1, metrics.suspendedApprovalCount());
            assertTrue(metrics.oldestSuspensionAgeMillis() < 15_000L,
                    "Custom SPI LOCALTIMESTAMP metrics age skewed: " + metrics);
        }
    }
}
