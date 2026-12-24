package dev.openhusky.cluster.jdbc;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.schedule.OverlapPolicy;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleKind;
import dev.openhusky.core.schedule.ScheduleQuotas;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.schedule.ScheduleStore;
import dev.openhusky.core.schedule.ScheduleWakeupChannel;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class JdbcScheduleWakeupTest {

    private static final ModelSpec MODEL = ModelSpec.custom("test-jdbc-sched-wakeup", 32_000, 1_024);

    private static final class RecordingScheduleChannel implements ScheduleWakeupChannel {
        final AtomicInteger publishCount = new AtomicInteger();
        final AtomicBoolean failPublish = new AtomicBoolean(false);
        final AtomicBoolean healthy = new AtomicBoolean(true);
        final CopyOnWriteArrayList<Runnable> changeListeners = new CopyOnWriteArrayList<>();
        final CopyOnWriteArrayList<Runnable> healthListeners = new CopyOnWriteArrayList<>();

        @Override
        public void publishScheduleChanged() {
            if (failPublish.get()) {
                throw new IllegalStateException("notify broker down");
            }
            publishCount.incrementAndGet();
            for (Runnable r : changeListeners) {
                r.run();
            }
        }

        @Override
        public AutoCloseable subscribeScheduleChanged(Runnable onChanged) {
            changeListeners.add(onChanged);
            return () -> changeListeners.remove(onChanged);
        }

        @Override
        public boolean isHealthy() {
            return healthy.get();
        }

        @Override
        public AutoCloseable onHealthChange(Runnable onHealthChange) {
            healthListeners.add(onHealthChange);
            return () -> healthListeners.remove(onHealthChange);
        }
    }

    private static ScheduleRecord newRecord(String id, String sessionId, Instant nextRunAt, String dedupKey) {
        return new ScheduleRecord(
                id, sessionId, "t1", "alice",
                ScheduleKind.INTERVAL, null, 60L, "UTC", "check",
                ScheduleDeliveryMode.QUIET, OverlapPolicy.INJECT_AT_STEP,
                false, false, TimerCondition.TYPE_NONE, null,
                ScheduleStatus.ACTIVE, nextRunAt, null, 0, 5,
                nextRunAt.plus(Duration.ofDays(1)), 0L, 0, 5,
                null, null, null, dedupKey, Map.of(), nextRunAt.minusSeconds(10), nextRunAt.minusSeconds(10));
    }

    @ParameterizedTest
    @EnumSource(JdbcDialect.class)
    void nextClaimableWindowHandlesEmptyFarFutureLiveClaimAndExpiredClaim(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "sched_win");
        Instant t0 = Instant.parse("2026-12-24T10:00:00Z");
        Clock fixed = Clock.fixed(t0, ZoneOffset.UTC);

        JdbcScheduleStore store = JdbcScheduleStore.builder(ds)
                .dialect(mode)
                .schemaAutoInit(true)
                .clock(fixed)
                .build();

        Optional<ScheduleStore.ClaimWindow> empty = store.nextClaimableWindow();
        assertTrue(empty.isPresent());
        assertEquals(t0, empty.get().now());
        assertNull(empty.get().nextClaimableAt());

        store.create(newRecord("far-1", "s1", t0.plusSeconds(300), null), ScheduleQuotas.defaults());
        ScheduleStore.ClaimWindow far = store.nextClaimableWindow().orElseThrow();
        assertEquals(t0, far.now());
        assertEquals(t0.plusSeconds(300), far.nextClaimableAt());

        // Past-due schedule gets claimed with 30s lease -> claimable instant becomes claim_expires_at (t0+30s)
        store.create(newRecord("due-1", "s1", t0.minusSeconds(10), null), ScheduleQuotas.defaults());
        List<ScheduleRecord> claimed = store.claimDue(t0, "pod-a", Duration.ofSeconds(30), 10);
        assertEquals(1, claimed.size());
        ScheduleStore.ClaimWindow leased = store.nextClaimableWindow().orElseThrow();
        assertEquals(t0.plusSeconds(30), leased.nextClaimableAt());

        store.create(newRecord("between", "s1", t0.plusSeconds(8), null));
        assertEquals(t0.plusSeconds(8), store.nextClaimableWindow().orElseThrow().nextClaimableAt());

        // Unclaim releases lease -> immediately claimable at next_run_at (t0-10s)
        assertTrue(store.unclaim("due-1", "pod-a", t0));
        ScheduleStore.ClaimWindow released = store.nextClaimableWindow().orElseThrow();
        assertEquals(t0.minusSeconds(10), released.nextClaimableAt());

        // Production DB clock mode (clock == null) returns non-null DB timestamp
        JdbcScheduleStore dbClockStore = JdbcScheduleStore.builder(ds)
                .dialect(mode)
                .schemaAutoInit(false)
                .build();
        ScheduleStore.ClaimWindow dbWin = dbClockStore.nextClaimableWindow().orElseThrow();
        assertNotNull(dbWin.now());
        assertEquals(t0.minusSeconds(10), dbWin.nextClaimableAt());
    }

    @Test
    void publishOnlyAfterUpdateConnectionHasBeenReturned() {
        var pool = org.h2.jdbcx.JdbcConnectionPool.create(
                "jdbc:h2:mem:sched_release;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        try {
            RecordingScheduleChannel channel = new RecordingScheduleChannel();
            JdbcScheduleStore store = JdbcScheduleStore.builder(pool).schemaAutoInit(true)
                    .wakeupChannel(channel).build();
            Instant now = Instant.now();
            store.create(newRecord("s", "session", now.minusSeconds(1), null));
            channel.subscribeScheduleChanged(() -> assertEquals(0, pool.getActiveConnections()));
            for (int i = 0; i < 3; i++) {
                assertEquals(1, store.claimDue(now, "owner", Duration.ofSeconds(30), 1).size());
                switch (i) {
                    case 0 -> assertTrue(store.unclaim("s", "owner", now));
                    case 1 -> assertTrue(store.recordFailure("s", "owner", ScheduleStatus.ACTIVE, 1, now, "retry", now));
                    case 2 -> assertTrue(store.completeFire("s", "owner", ScheduleStatus.ACTIVE, now, now, 1, now));
                }
            }
            assertEquals(4, channel.publishCount.get());
        } finally {
            pool.dispose();
        }
    }

    @Test
    void storeNotifiesAfterCommitOnlyOnPotentialEarlierClaimAndSwallowsPublishFailures() {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.POSTGRESQL, "sched_notify");
        Instant t0 = Instant.parse("2026-12-24T10:00:00Z").truncatedTo(ChronoUnit.MICROS);
        RecordingScheduleChannel ch = new RecordingScheduleChannel();

        JdbcScheduleStore store = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(true)
                .clock(Clock.fixed(t0, ZoneOffset.UTC))
                .wakeupChannel(ch)
                .build();

        assertEquals(Optional.of(ch), store.wakeupChannel());

        // Create ACTIVE -> notifies (1)
        store.create(newRecord("s-1", "sess-1", t0.plusSeconds(60), "k1"), new ScheduleQuotas(1, 10));
        assertEquals(1, ch.publishCount.get());

        // Duplicate dedup create -> no notify
        store.create(newRecord("s-1-dup", "sess-1", t0.plusSeconds(60), "k1"), new ScheduleQuotas(1, 10));
        assertEquals(1, ch.publishCount.get());

        // Failed quota transaction -> no notify
        assertThrows(IllegalStateException.class, () ->
                store.create(newRecord("s-2", "sess-1", t0.plusSeconds(10), "k2"), new ScheduleQuotas(1, 10)));
        assertEquals(1, ch.publishCount.get());

        // Claim -> recordFailure(ACTIVE) -> notifies (2)
        store.claimDue(t0.plusSeconds(60), "pod-a", Duration.ofSeconds(30), 10);
        assertTrue(store.recordFailure("s-1", "pod-a", ScheduleStatus.ACTIVE, 1, t0.plusSeconds(65), "err", t0));
        assertEquals(2, ch.publishCount.get());

        // Claim -> completeFire(ACTIVE) -> notifies (3)
        store.claimDue(t0.plusSeconds(65), "pod-a", Duration.ofSeconds(30), 10);
        assertTrue(store.completeFire("s-1", "pod-a", ScheduleStatus.ACTIVE, t0.plusSeconds(65), t0.plusSeconds(125), 1, t0));
        assertEquals(3, ch.publishCount.get());

        // Claim -> unclaim -> notifies (4)
        store.claimDue(t0.plusSeconds(125), "pod-a", Duration.ofSeconds(30), 10);
        assertTrue(store.unclaim("s-1", "pod-a", t0.plusSeconds(126)));
        assertEquals(4, ch.publishCount.get());

        // Claim -> completeFire(COMPLETED) -> terminal, no notify
        store.claimDue(t0.plusSeconds(125), "pod-a", Duration.ofSeconds(30), 10);
        assertTrue(store.completeFire("s-1", "pod-a", ScheduleStatus.COMPLETED, t0.plusSeconds(125), null, 2, t0));
        assertEquals(4, ch.publishCount.get());

        // Publish failure must not roll back or fail committed write
        ch.failPublish.set(true);
        store.create(newRecord("s-3", "sess-1", t0.plusSeconds(200), "k3"), new ScheduleQuotas(5, 10));
        assertTrue(store.get("s-3").isPresent());
        ch.failPublish.set(false);

        // Cancel -> no notify
        int beforeCancel = ch.publishCount.get();
        assertTrue(store.cancel("s-3", "sess-1", t0.plusSeconds(201)));
        assertEquals(beforeCancel, ch.publishCount.get());
    }

    @Test
    void jdbcNudgeDispatcherMultiplexesSchedulePayloadWithoutCrossWakeup() throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.POSTGRESQL, "sched_mux");
        JdbcClusterSchema.initControlPlaneTables(ds, JdbcDialect.POSTGRESQL, JdbcDialect.DEFAULT_TABLE_PREFIX);

        try (JdbcNudgeDispatcher dispatcher = new JdbcNudgeDispatcher(
                ds, JdbcDialect.POSTGRESQL, "openhusky_control_commands",
                Duration.ofMillis(50), Duration.ofSeconds(3), "oh_sched_ch", null)) {
            AtomicInteger schedHits = new AtomicInteger();
            AtomicInteger workHits = new AtomicInteger();
            AtomicInteger termHits = new AtomicInteger();
            AtomicInteger sessHits = new AtomicInteger();
            AtomicInteger healthHits = new AtomicInteger();

            try (AutoCloseable s = dispatcher.subscribeScheduleChanged(schedHits::incrementAndGet);
                 AutoCloseable h = dispatcher.onPgHealthChange(healthHits::incrementAndGet);
                 AutoCloseable w = dispatcher.subscribeWorkAvailable(workHits::incrementAndGet);
                 AutoCloseable t = dispatcher.subscribeTurnTerminal("turn-1", termHits::incrementAndGet);
                 AutoCloseable c = dispatcher.subscribe("sess-1", sessHits::incrementAndGet)) {

                dispatcher.handlePgNotification(JdbcNudgeDispatcher.SCHEDULE_CHANGED_PAYLOAD);
                assertEquals(1, schedHits.get());
                assertEquals(0, workHits.get());
                assertEquals(0, termHits.get());
                assertEquals(0, sessHits.get());

                dispatcher.handlePgNotification(JdbcNudgeDispatcher.TURN_WORK_PAYLOAD);
                dispatcher.handlePgNotification(JdbcNudgeDispatcher.TURN_TERM_PREFIX + "turn-1");
                dispatcher.handlePgNotification("sess-1");
                assertEquals(1, schedHits.get());
                assertEquals(1, workHits.get());
                assertEquals(1, termHits.get());
                assertEquals(1, sessHits.get());

                dispatcher.setPgListenHealthyForTest(true);
                dispatcher.setPgListenHealthyForTest(false);
                assertEquals(2, healthHits.get());
            }
        }
    }

    @Test
    void jdbcClusterExposesScheduleWakeupChannelAndWakesDispatcherFromWriterOnlyStore() throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.POSTGRESQL, "sched_cluster");
        RecordingScheduleChannel shared = new RecordingScheduleChannel();

        JdbcScheduleStore writerStore = JdbcScheduleStore.builder(ds)
                .dialect(JdbcDialect.POSTGRESQL)
                .schemaAutoInit(true)
                .wakeupChannel(shared)
                .build();
        JdbcScheduleStore schedulerStore = JdbcScheduleStore.builder(ds)
                .dialect(JdbcDialect.POSTGRESQL)
                .schemaAutoInit(false)
                .wakeupChannel(shared)
                .build();

        CountDownLatch fired = new CountDownLatch(1);
        try (JdbcCluster cluster = JdbcCluster.builder(ds)
                .dialect(JdbcDialect.POSTGRESQL)
                .pgNotifyChannel("oh_cluster_sched")
                .schemaAutoInit(true)
                .build();
             AgentRuntime rt = AgentRuntime.builder()
                     .provider((req, sig, listener) -> new ChatResponse(
                             Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL.id()))
                     .model(MODEL)
                     .build();
             ScheduleDispatcher dispatcher = ScheduleDispatcher.builder(rt)
                     .scheduleStore(schedulerStore)
                     .pollInterval(Duration.ofMillis(20))
                     .maxPollInterval(Duration.ofSeconds(5))
                     .notifiedMaxPollInterval(Duration.ofSeconds(60))
                     .outcomeListener((r, o) -> fired.countDown())
                     .autoStart(true)
                     .build()) {
            assertTrue(cluster.scheduleWakeupChannel().isPresent());
            assertTrue(cluster.scheduleStore().wakeupChannel().isPresent());

            Principal p = Principal.of("alice", "t1");
            rt.sessionStore().create(SessionHeader.builder("sess-w").tenantId(p.tenantId()).principalId(p.id()).build());

            // Put scheduler to sleep on a far-future task first
            Instant now = Instant.now();
            writerStore.create(newRecord("far", "sess-w", now.plusSeconds(3600), null), ScheduleQuotas.defaults());
            Thread.sleep(80);
            assertEquals(Duration.ofSeconds(60), dispatcher.effectiveMaxPollInterval());

            // Writer-only store (no ScheduleDispatcher on writer side) inserts a near-due task
            long startNanos = System.nanoTime();
            writerStore.create(newRecord("near", "sess-w", Instant.now().plusMillis(50), null), ScheduleQuotas.defaults());
            assertTrue(fired.await(1500, TimeUnit.MILLISECONDS),
                    "Writer-only store notification must wake sleeping scheduler before 5s/60s");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(elapsedMs < 1500, "Expected wakeup << 5s, took " + elapsedMs + "ms");
        }
    }
}
