package dev.openhusky.cluster.jdbc;

import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.schedule.OverlapPolicy;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleKind;
import dev.openhusky.core.schedule.ScheduleQuotas;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class JdbcScheduleStoreTest {

    private static ScheduleRecord newOnceRecord(String scheduleId,
                                                String sessionId,
                                                String tenantId,
                                                Instant nextRunAt,
                                                String dedupKey,
                                                boolean discardOnAbort,
                                                String cancelConditionType,
                                                String cancelConditionTarget,
                                                Instant createdAt) {
        return new ScheduleRecord(
                scheduleId,
                sessionId,
                tenantId,
                "user-1",
                ScheduleKind.ONCE_DELAY,
                null,
                60L,
                "UTC",
                "Check CI status for " + scheduleId,
                ScheduleDeliveryMode.WAKEUP,
                OverlapPolicy.INJECT_AT_STEP,
                false,
                discardOnAbort,
                cancelConditionType,
                cancelConditionTarget,
                ScheduleStatus.ACTIVE,
                nextRunAt,
                null,
                0,
                1,
                nextRunAt.plus(Duration.ofDays(1)),
                0L,
                0,
                5,
                null,
                null,
                null,
                dedupKey,
                Map.of("tag", "ci", "attempt", 1),
                createdAt,
                createdAt
        );
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void atomicQuotasActiveDedupIdempotencyAndReuseAfterTerminalState(JdbcDialect mode) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "sched_quotas");
        Instant t0 = Instant.parse("2026-12-09T10:00:00.654321999Z");

        JdbcScheduleStore store = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(true)
                .clock(Clock.fixed(t0, ZoneOffset.UTC))
                .build();
        assertEquals(mode, store.dialect());

        ScheduleQuotas quotas = new ScheduleQuotas(2, 3);

        ScheduleRecord s1 = store.create(
                newOnceRecord("sc-1", "sess-1", "tenant-1", t0.plusSeconds(60), "dedup-A",
                        true, TimerCondition.TYPE_NONE, null, t0),
                quotas);
        assertEquals(t0.truncatedTo(ChronoUnit.MICROS), s1.createdAt());
        assertEquals("ci", s1.metadata().get("tag"));

        // Active dedupKey returns existing record idempotently
        ScheduleRecord dupReturn = store.create(
                newOnceRecord("sc-1-dup", "sess-1", "tenant-1", t0.plusSeconds(120), "dedup-A",
                        true, TimerCondition.TYPE_NONE, null, t0.plusSeconds(1)),
                quotas);
        assertEquals("sc-1", dupReturn.scheduleId());
        assertEquals(1, store.countActiveBySession("sess-1"));

        // Different session with same dedupKey succeeds
        store.create(
                newOnceRecord("sc-other-sess", "sess-2", "tenant-1", t0.plusSeconds(60), "dedup-A",
                        false, TimerCondition.TYPE_NONE, null, t0.plusSeconds(1)),
                quotas);
        assertEquals(2, store.countActiveByTenant("tenant-1"));

        // Second schedule in sess-1 fills both session quota (2) and tenant quota (3)
        store.create(
                newOnceRecord("sc-2", "sess-1", "tenant-1", t0.plusSeconds(90), "dedup-B",
                        false, TimerCondition.TYPE_NONE, null, t0.plusSeconds(2)),
                quotas);
        assertEquals(2, store.countActiveBySession("sess-1"));
        assertEquals(3, store.countActiveByTenant("tenant-1"));

        // Session quota exceeded
        assertThrows(IllegalStateException.class, () -> store.create(
                newOnceRecord("sc-3", "sess-1", "tenant-1", t0.plusSeconds(100), null,
                        false, TimerCondition.TYPE_NONE, null, t0.plusSeconds(3)),
                quotas));

        // Tenant quota exceeded (even on a brand-new session)
        assertThrows(IllegalStateException.class, () -> store.create(
                newOnceRecord("sc-4", "sess-3", "tenant-1", t0.plusSeconds(100), null,
                        false, TimerCondition.TYPE_NONE, null, t0.plusSeconds(3)),
                quotas));

        // Idempotent dedupKey still returns existing even when quota is full
        ScheduleRecord dupWhenFull = store.create(
                newOnceRecord("sc-1-dup2", "sess-1", "tenant-1", t0.plusSeconds(100), "dedup-A",
                        true, TimerCondition.TYPE_NONE, null, t0.plusSeconds(3)),
                quotas);
        assertEquals("sc-1", dupWhenFull.scheduleId());

        // Cancel sc-1 -> clears active_dedup_key so dedup-A can be reused cleanly!
        assertFalse(store.cancel("sc-1", "wrong-session", t0.plusSeconds(5)));
        assertTrue(store.cancel("sc-1", "sess-1", t0.plusSeconds(5)));
        assertFalse(store.cancel("sc-1", "sess-1", t0.plusSeconds(6)), "Second cancel must return false");

        // Historical terminal record preserves original dedupKey for audit
        ScheduleRecord cancelledSc1 = store.get("sc-1").orElseThrow();
        assertEquals(ScheduleStatus.CANCELLED, cancelledSc1.status());
        assertEquals("dedup-A", cancelledSc1.dedupKey());
        assertNull(cancelledSc1.nextRunAt());

        // Reuse dedup-A in sess-1 with a brand new scheduleId
        ScheduleRecord reused = store.create(
                newOnceRecord("sc-1-reused", "sess-1", "tenant-1", t0.plusSeconds(180), "dedup-A",
                        true, TimerCondition.TYPE_NONE, null, t0.plusSeconds(10)),
                quotas);
        assertEquals("sc-1-reused", reused.scheduleId());
        assertEquals(2, store.listBySession("sess-1", true).size());
        assertEquals(3, store.listBySession("sess-1", false).size());

        // Concurrent duplicate dedupKey creation race across threads returns single winning scheduleId
        int threads = 8;
        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            List<Future<ScheduleRecord>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(exec.submit(() -> {
                    gate.await();
                    return store.create(
                            newOnceRecord("sc-race-" + idx, "sess-race", "tenant-race",
                                    t0.plusSeconds(60), "race-dedup", false,
                                    TimerCondition.TYPE_NONE, null, t0.plusSeconds(20)),
                            ScheduleQuotas.defaults());
                }));
            }
            gate.countDown();
            String winnerId = null;
            for (Future<ScheduleRecord> f : futures) {
                ScheduleRecord res = f.get();
                if (winnerId == null) {
                    winnerId = res.scheduleId();
                } else {
                    assertEquals(winnerId, res.scheduleId(), "All racing dedup creates must converge on one record");
                }
            }
            assertEquals(1, store.countActiveBySession("sess-race"));
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void claimDueSkipLockedFencingExpiryTakeoverCompleteFireRecordFailureUnclaimAndNextDueAt(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "sched_claim");
        Instant t0 = Instant.parse("2026-12-09T12:00:00Z");

        JdbcScheduleStore podA = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(true)
                .clock(Clock.fixed(t0, ZoneOffset.UTC))
                .build();
        JdbcScheduleStore podB = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(true)
                .clock(Clock.fixed(t0, ZoneOffset.UTC))
                .build();

        assertTrue(podA.nextDueAt().isEmpty());

        // Create 3 schedules: due-1 (t0+10s), due-2 (t0+20s), future (t0+300s)
        podA.create(newOnceRecord("due-2", "s1", "t1", t0.plusSeconds(20), "k-due-2",
                false, TimerCondition.TYPE_NONE, null, t0));
        podA.create(newOnceRecord("due-1", "s1", "t1", t0.plusSeconds(10), "k-due-1",
                false, TimerCondition.TYPE_NONE, null, t0));
        podA.create(newOnceRecord("future-1", "s1", "t1", t0.plusSeconds(300), null,
                false, TimerCondition.TYPE_NONE, null, t0));

        assertEquals(Optional.of(t0.plusSeconds(10)), podA.nextDueAt());

        // Claim 1 at t0+25s -> Pod A gets due-1 (earliest next_run_at)
        Instant tClaim = t0.plusSeconds(25);
        List<ScheduleRecord> claimedA = podA.claimDue(tClaim, "pod-a", Duration.ofSeconds(30), 1);
        assertEquals(1, claimedA.size());
        assertEquals("due-1", claimedA.get(0).scheduleId());
        assertEquals("pod-a", claimedA.get(0).claimedBy());
        assertEquals(tClaim.plusSeconds(30), claimedA.get(0).claimExpiresAt());

        // Pod B claims at same instant -> skips due-1 (active claim lease) and gets due-2
        List<ScheduleRecord> claimedB = podB.claimDue(tClaim, "pod-b", Duration.ofSeconds(30), 5);
        assertEquals(1, claimedB.size());
        assertEquals("due-2", claimedB.get(0).scheduleId());
        assertEquals("pod-b", claimedB.get(0).claimedBy());

        // Nothing else due at tClaim
        assertTrue(podB.claimDue(tClaim, "pod-b", Duration.ofSeconds(30), 5).isEmpty());

        // Unclaim due-2 -> immediately claimable by Pod A
        assertFalse(podA.unclaim("due-2", "pod-a", tClaim.plusSeconds(1)), "Wrong owner cannot unclaim");
        assertTrue(podB.unclaim("due-2", "pod-b", tClaim.plusSeconds(1)));
        List<ScheduleRecord> reclaimed = podA.claimDue(tClaim.plusSeconds(2), "pod-a", Duration.ofSeconds(10), 5);
        assertEquals(List.of("due-2"), reclaimed.stream().map(ScheduleRecord::scheduleId).toList());

        // Advance past Pod A's claim expiry on due-1 (tClaim + 31s) -> Pod B takes over due-1
        Instant tAfterExpiry = tClaim.plusSeconds(31);
        List<ScheduleRecord> takeover = podB.claimDue(tAfterExpiry, "pod-b", Duration.ofSeconds(30), 1);
        assertEquals(1, takeover.size());
        assertEquals("due-1", takeover.get(0).scheduleId());
        assertEquals("pod-b", takeover.get(0).claimedBy());

        // Claim fencing: stale Pod A cannot completeFire or recordFailure on due-1!
        assertFalse(podA.completeFire("due-1", "pod-a", ScheduleStatus.COMPLETED,
                tAfterExpiry, null, 1, tAfterExpiry));
        assertFalse(podA.recordFailure("due-1", "pod-a", ScheduleStatus.DEAD_LETTER,
                5, null, "boom", tAfterExpiry));

        // Pod B completes due-1 as COMPLETED -> active_dedup_key cleared so k-due-1 can be reused!
        assertTrue(podB.completeFire("due-1", "pod-b", ScheduleStatus.COMPLETED,
                tAfterExpiry, null, 1, tAfterExpiry));
        ScheduleRecord doneDue1 = podB.get("due-1").orElseThrow();
        assertEquals(ScheduleStatus.COMPLETED, doneDue1.status());
        assertEquals(1, doneDue1.fireCount());
        assertNull(doneDue1.claimedBy());
        assertNull(doneDue1.nextRunAt());
        assertEquals("k-due-1", doneDue1.dedupKey());
        ScheduleRecord reusedAfterComplete = podB.create(newOnceRecord("due-1-v2", "s1", "t1",
                t0.plusSeconds(400), "k-due-1", false, TimerCondition.TYPE_NONE, null, tAfterExpiry));
        assertEquals("due-1-v2", reusedAfterComplete.scheduleId());

        // Re-claim due-2 (whose 10s lease also expired by tAfterExpiry), record transient failure then DEAD_LETTER
        List<ScheduleRecord> due2Claim = podB.claimDue(tAfterExpiry, "pod-b", Duration.ofSeconds(30), 1);
        assertEquals(List.of("due-2"), due2Claim.stream().map(ScheduleRecord::scheduleId).toList());

        Instant retryAt = tAfterExpiry.plusSeconds(5);
        assertTrue(podB.recordFailure("due-2", "pod-b", ScheduleStatus.ACTIVE,
                1, retryAt, "HTTP 503", tAfterExpiry));
        ScheduleRecord failedOnce = podB.get("due-2").orElseThrow();
        assertEquals(ScheduleStatus.ACTIVE, failedOnce.status());
        assertEquals(1, failedOnce.consecutiveFailures());
        assertEquals("HTTP 503", failedOnce.lastError());
        assertEquals(retryAt, failedOnce.nextRunAt());
        assertNull(failedOnce.claimedBy());

        // Claim retry and transition to DEAD_LETTER -> releases active_dedup_key
        assertEquals(1, podB.claimDue(retryAt, "pod-b", Duration.ofSeconds(30), 1).size());
        assertTrue(podB.recordFailure("due-2", "pod-b", ScheduleStatus.DEAD_LETTER,
                5, null, "Max retries exceeded", retryAt));
        ScheduleRecord dlq = podB.get("due-2").orElseThrow();
        assertEquals(ScheduleStatus.DEAD_LETTER, dlq.status());
        assertEquals(5, dlq.consecutiveFailures());
        assertNull(dlq.nextRunAt());

        ScheduleRecord reusedAfterDlq = podB.create(newOnceRecord("due-2-v2", "s1", "t1",
                t0.plusSeconds(500), "k-due-2", false, TimerCondition.TYPE_NONE, null, retryAt));
        assertEquals("due-2-v2", reusedAfterDlq.scheduleId());

        // Recurring completeFire staying ACTIVE clears lastError/consecutiveFailures and advances nextRunAt
        assertEquals(1, podB.claimDue(t0.plusSeconds(300), "pod-b", Duration.ofSeconds(30), 1).size());
        assertTrue(podB.completeFire("future-1", "pod-b", ScheduleStatus.ACTIVE,
                t0.plusSeconds(300), t0.plusSeconds(360), 1, t0.plusSeconds(300)));
        assertEquals(Optional.of(t0.plusSeconds(360)), podB.nextDueAt());
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void cancelMatchingConditionCancelAbortableAndCancelAllBySession(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "sched_cancel");
        Instant t0 = Instant.parse("2026-12-09T13:00:00Z");

        JdbcScheduleStore store = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(true)
                .clock(Clock.fixed(t0, ZoneOffset.UTC))
                .build();

        store.create(newOnceRecord("c-any", "s1", "t1", t0.plusSeconds(60), "d-any",
                true, TimerCondition.TYPE_ON_ANY_INJECT, null, t0));
        store.create(newOnceRecord("c-task-1", "s1", "t1", t0.plusSeconds(60), "d-t1",
                true, TimerCondition.TYPE_ON_TASK_COMPLETED, "bg-task-1", t0));
        store.create(newOnceRecord("c-task-2", "s1", "t1", t0.plusSeconds(60), "d-t2",
                true, TimerCondition.TYPE_ON_TASK_COMPLETED, "bg-task-2", t0));
        store.create(newOnceRecord("c-durable", "s1", "t1", t0.plusSeconds(60), "d-dur",
                false, TimerCondition.TYPE_NONE, null, t0));
        store.create(newOnceRecord("c-other-sess", "s2", "t1", t0.plusSeconds(60), "d-other",
                true, TimerCondition.TYPE_ON_ANY_INJECT, null, t0));

        // cancelMatchingCondition for bg-task-1 cancels c-any AND c-task-1, leaves c-task-2, c-durable, c-other-sess
        assertEquals(2, store.cancelMatchingCondition("s1", "bg-task-1", t0.plusSeconds(5)));
        assertEquals(ScheduleStatus.CANCELLED, store.get("c-any").orElseThrow().status());
        assertEquals(ScheduleStatus.CANCELLED, store.get("c-task-1").orElseThrow().status());
        assertEquals(ScheduleStatus.ACTIVE, store.get("c-task-2").orElseThrow().status());
        assertEquals(ScheduleStatus.ACTIVE, store.get("c-durable").orElseThrow().status());
        assertEquals(ScheduleStatus.ACTIVE, store.get("c-other-sess").orElseThrow().status());

        // dedupKey d-any can be reused right away
        assertEquals("c-any-2", store.create(newOnceRecord("c-any-2", "s1", "t1", t0.plusSeconds(120), "d-any",
                true, TimerCondition.TYPE_NONE, null, t0.plusSeconds(6))).scheduleId());

        // cancelAbortableBySession cancels c-task-2 and c-any-2 (discardOnAbort=true), preserves c-durable!
        assertEquals(2, store.cancelAbortableBySession("s1", t0.plusSeconds(10)));
        assertEquals(ScheduleStatus.CANCELLED, store.get("c-task-2").orElseThrow().status());
        assertEquals(ScheduleStatus.CANCELLED, store.get("c-any-2").orElseThrow().status());
        assertEquals(ScheduleStatus.ACTIVE, store.get("c-durable").orElseThrow().status());

        // cancelAllBySession cancels remaining c-durable
        assertEquals(1, store.cancelAllBySession("s1", t0.plusSeconds(15)));
        assertEquals(ScheduleStatus.CANCELLED, store.get("c-durable").orElseThrow().status());
        assertEquals(0, store.countActiveBySession("s1"));
        assertEquals(1, store.countActiveBySession("s2"));
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void productionDbCurrentTimestampModeClaimsDueSchedulesWithoutInjectedClock(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "sched_db_now");
        // clock == null (production default) -> uses DB server CURRENT_TIMESTAMP
        JdbcScheduleStore store = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(true)
                .build();

        Instant wallNow = Instant.now().truncatedTo(ChronoUnit.MICROS);
        store.create(newOnceRecord("past-due", "s1", "t1", wallNow.minusSeconds(30), null,
                false, TimerCondition.TYPE_NONE, null, wallNow.minusSeconds(60)));
        store.create(newOnceRecord("far-future", "s1", "t1", wallNow.plusSeconds(3600), null,
                false, TimerCondition.TYPE_NONE, null, wallNow));

        List<ScheduleRecord> claimed = store.claimDue(null, "pod-prod", Duration.ofSeconds(30), 10);
        assertEquals(1, claimed.size());
        assertEquals("past-due", claimed.get(0).scheduleId());
        long skewSeconds = Math.abs(Duration.between(Instant.now(), claimed.get(0).updatedAt()).getSeconds());
        assertTrue(skewSeconds < 10, "DB CURRENT_TIMESTAMP updatedAt should be within 10s of wall clock, got skew=" + skewSeconds);
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void mysqlTimestampUpperBoundValidation(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "sched_y2038");
        Instant t0 = Instant.parse("2026-12-09T10:00:00Z");
        Instant beyondY2038 = Instant.parse("2038-02-01T00:00:00Z");

        JdbcScheduleStore store = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(true)
                .clock(Clock.fixed(t0, ZoneOffset.UTC))
                .build();

        ScheduleRecord farRecord = newOnceRecord("sc-far", "s1", "t1", beyondY2038, null,
                false, TimerCondition.TYPE_NONE, null, t0);
        if (mode == JdbcDialect.MYSQL) {
            assertThrows(IllegalArgumentException.class, () -> store.create(farRecord));
        } else {
            ScheduleRecord created = store.create(farRecord);
            assertEquals(beyondY2038, created.nextRunAt());
        }
    }

    @Test
    void packagedV3SchedulingMigrationScriptAppliesCleanlyAndInitAllIsIdempotent() throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.POSTGRESQL, "v3_sched_migration");
        String v3Sql;
        try (InputStream is = JdbcScheduleStore.class.getClassLoader()
                .getResourceAsStream("META-INF/openhusky/sql/generic/V3__openhusky_scheduling.sql")) {
            assertNotNull(is, "generic/V3__openhusky_scheduling.sql must be packaged on classpath");
            v3Sql = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }

        String stripped = v3Sql.replaceAll("(?m)^--.*$", "");
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            for (String stmt : stripped.split(";")) {
                String trimmed = stmt.trim();
                if (!trimmed.isEmpty()) {
                    st.execute(trimmed);
                }
            }
        }

        // Calling initAll on top of V3 must be 100% idempotent
        JdbcClusterSchema.initAll(ds);
        JdbcClusterSchema.initAll(ds);

        JdbcScheduleStore scheduleStore = JdbcScheduleStore.builder(ds).schemaAutoInit(false).build();
        JdbcBackgroundTaskStore taskStore = JdbcBackgroundTaskStore.builder(ds).schemaAutoInit(false).build();
        assertEquals(0, scheduleStore.countActiveBySession("s1"));
        assertEquals(0, taskStore.countRunningGlobal());
        assertEquals(0, scheduleStore.getAutonomousWakeupCount("s1"));
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void packagedV3SchedulingMigrationSupportsWakeupCountersWithSchemaAutoInitFalse(JdbcDialect mode)
            throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "v3_migration");
        String resource = "META-INF/openhusky/sql/generic/V3__openhusky_scheduling.sql";
        String sql;
        try (InputStream is = JdbcScheduleStore.class.getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(is, resource + " must be packaged on classpath");
            sql = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        String stripped = sql.replaceAll("(?m)^--.*$", "");
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            for (String stmt : stripped.split(";")) {
                String trimmed = stmt.trim();
                if (!trimmed.isEmpty()) {
                    st.execute(trimmed);
                }
            }
        }

        // Calling initAll on top of V3 must be 100% idempotent
        JdbcClusterSchema.initAll(ds);
        JdbcClusterSchema.initAll(ds);

        Instant t0 = Instant.parse("2026-12-09T14:00:00Z");
        JdbcScheduleStore store = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(false)
                .clock(Clock.fixed(t0, ZoneOffset.UTC))
                .build();

        assertEquals(0, store.getAutonomousWakeupCount("s-v3"));
        assertTrue(store.tryIncrementAutonomousWakeup("s-v3", 1, t0));
        assertEquals(1, store.getAutonomousWakeupCount("s-v3"));
        assertFalse(store.tryIncrementAutonomousWakeup("s-v3", 1, t0));
        store.decrementAutonomousWakeup("s-v3", t0);
        assertEquals(0, store.getAutonomousWakeupCount("s-v3"));
        store.decrementAutonomousWakeup("s-v3", t0);
        assertEquals(0, store.getAutonomousWakeupCount("s-v3"), "Decrement must floor at 0");
        assertTrue(store.tryIncrementAutonomousWakeup("s-v3", 2, t0));
        assertTrue(store.tryIncrementAutonomousWakeup("s-v3", 2, t0));
        assertEquals(2, store.getAutonomousWakeupCount("s-v3"));
        store.resetAutonomousWakeupCount("s-v3", t0);
        assertEquals(0, store.getAutonomousWakeupCount("s-v3"));
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void autonomousWakeupCountersAreAtomicAcrossConcurrentPodsAndDialects(JdbcDialect mode) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "sched_counters");
        Instant t0 = Instant.parse("2026-12-09T15:00:00Z");

        JdbcScheduleStore podA = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(true)
                .clock(Clock.fixed(t0, ZoneOffset.UTC))
                .build();
        JdbcScheduleStore podB = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(true)
                .clock(Clock.fixed(t0, ZoneOffset.UTC))
                .build();

        // Reset on absent row is a clean no-op
        podA.resetAutonomousWakeupCount("s-absent", t0);
        assertEquals(0, podB.getAutonomousWakeupCount("s-absent"));

        // 8 concurrent threads racing on a brand-new session with maxAllowed=1 -> strictly 1 succeeds!
        int threads = 8;
        CountDownLatch gate1 = new CountDownLatch(1);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            List<Future<Boolean>> futures1 = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                JdbcScheduleStore store = (i % 2 == 0) ? podA : podB;
                futures1.add(exec.submit(() -> {
                    gate1.await();
                    return store.tryIncrementAutonomousWakeup("s-race-1", 1, t0);
                }));
            }
            gate1.countDown();
            int winners1 = 0;
            for (Future<Boolean> f : futures1) {
                if (Boolean.TRUE.equals(f.get())) {
                    winners1++;
                }
            }
            assertEquals(1, winners1, "Exactly 1 pod/thread must win the single autonomous wakeup slot");
            assertEquals(1, podA.getAutonomousWakeupCount("s-race-1"));
            assertEquals(1, podB.getAutonomousWakeupCount("s-race-1"));

            // 8 concurrent threads racing on a fresh session with maxAllowed=3 -> strictly 3 succeed!
            CountDownLatch gate3 = new CountDownLatch(1);
            List<Future<Boolean>> futures3 = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                JdbcScheduleStore store = (i % 2 == 0) ? podA : podB;
                futures3.add(exec.submit(() -> {
                    gate3.await();
                    return store.tryIncrementAutonomousWakeup("s-race-3", 3, t0);
                }));
            }
            gate3.countDown();
            int winners3 = 0;
            for (Future<Boolean> f : futures3) {
                if (Boolean.TRUE.equals(f.get())) {
                    winners3++;
                }
            }
            assertEquals(3, winners3, "Exactly 3 threads must win when maxAllowed=3");
            assertEquals(3, podB.getAutonomousWakeupCount("s-race-3"));

            // Cross-pod decrement & reset visibility
            podA.decrementAutonomousWakeup("s-race-3", t0.plusSeconds(1));
            assertEquals(2, podB.getAutonomousWakeupCount("s-race-3"));
            podB.resetAutonomousWakeupCount("s-race-3", t0.plusSeconds(2));
            assertEquals(0, podA.getAutonomousWakeupCount("s-race-3"));
            assertTrue(podA.tryIncrementAutonomousWakeup("s-race-3", 1, t0.plusSeconds(3)));
            assertFalse(podB.tryIncrementAutonomousWakeup("s-race-3", 1, t0.plusSeconds(3)));
        } finally {
            HuskyExecutors.close(exec);
        }
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void concurrentCreateEnforcesTenantAndSessionQuotasStrictlyUnderContention(JdbcDialect mode) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "sched_quota_race");
        Instant t0 = Instant.parse("2026-12-10T10:00:00Z");
        JdbcScheduleStore store = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(true)
                .clock(Clock.fixed(t0, ZoneOffset.UTC))
                .build();

        int threads = 12;
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            // 1. 12 threads same tenant, different sessions with ScheduleQuotas(1, 1) -> active count == 1
            CountDownLatch tenantGate = new CountDownLatch(1);
            List<Future<Boolean>> tenantFutures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                tenantFutures.add(exec.submit(() -> {
                    tenantGate.await();
                    try {
                        store.create(
                                newOnceRecord("sc-t-" + idx, "sess-t-" + idx, "tenant-race-1",
                                        t0.plusSeconds(60), null, false,
                                        TimerCondition.TYPE_NONE, null, t0),
                                new ScheduleQuotas(1, 1));
                        return true;
                    } catch (IllegalStateException quotaEx) {
                        return false;
                    }
                }));
            }
            tenantGate.countDown();
            int tenantWinners = 0;
            for (Future<Boolean> f : tenantFutures) {
                if (Boolean.TRUE.equals(f.get())) {
                    tenantWinners++;
                }
            }
            assertEquals(1, tenantWinners, "Exactly 1 thread must win tenant quota=1");
            assertEquals(1, store.countActiveByTenant("tenant-race-1"));

            // 2. 12 threads same session with ScheduleQuotas(1, 10) -> active count == 1
            CountDownLatch sessionGate = new CountDownLatch(1);
            List<Future<Boolean>> sessionFutures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                sessionFutures.add(exec.submit(() -> {
                    sessionGate.await();
                    try {
                        store.create(
                                newOnceRecord("sc-s-" + idx, "sess-race-same", "tenant-race-2",
                                        t0.plusSeconds(60), null, false,
                                        TimerCondition.TYPE_NONE, null, t0),
                                new ScheduleQuotas(1, 10));
                        return true;
                    } catch (IllegalStateException quotaEx) {
                        return false;
                    }
                }));
            }
            sessionGate.countDown();
            int sessionWinners = 0;
            for (Future<Boolean> f : sessionFutures) {
                if (Boolean.TRUE.equals(f.get())) {
                    sessionWinners++;
                }
            }
            assertEquals(1, sessionWinners, "Exactly 1 thread must win session quota=1");
            assertEquals(1, store.countActiveBySession("sess-race-same"));

            // 3. Duplicate dedupKey at quota boundary (1, 1): all converge on 1 winner without quota error
            CountDownLatch dedupGate = new CountDownLatch(1);
            List<Future<ScheduleRecord>> dedupFutures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                dedupFutures.add(exec.submit(() -> {
                    dedupGate.await();
                    return store.create(
                            newOnceRecord("sc-d-" + idx, "sess-dedup-boundary", "tenant-dedup-boundary",
                                    t0.plusSeconds(60), "same-dedup", false,
                                    TimerCondition.TYPE_NONE, null, t0),
                            new ScheduleQuotas(1, 1));
                }));
            }
            dedupGate.countDown();
            String winnerId = null;
            for (Future<ScheduleRecord> f : dedupFutures) {
                ScheduleRecord rec = f.get();
                if (winnerId == null) {
                    winnerId = rec.scheduleId();
                } else {
                    assertEquals(winnerId, rec.scheduleId());
                }
            }
            assertEquals(1, store.countActiveBySession("sess-dedup-boundary"));

            // 4. Cancel then recreate succeeds cleanly
            assertTrue(store.cancel(winnerId, "sess-dedup-boundary", t0.plusSeconds(5)));
            assertEquals(0, store.countActiveBySession("sess-dedup-boundary"));
            ScheduleRecord recreated = store.create(
                    newOnceRecord("sc-d-recreated", "sess-dedup-boundary", "tenant-dedup-boundary",
                            t0.plusSeconds(120), "same-dedup", false,
                            TimerCondition.TYPE_NONE, null, t0.plusSeconds(6)),
                    new ScheduleQuotas(1, 1));
            assertEquals("sc-d-recreated", recreated.scheduleId());
            assertEquals(1, store.countActiveBySession("sess-dedup-boundary"));
        } finally {
            HuskyExecutors.close(exec);
        }
    }
}
