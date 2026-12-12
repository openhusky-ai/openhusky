package dev.openhusky.cluster.jdbc;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.artifact.ArtifactMetadata;
import dev.openhusky.core.artifact.ArtifactPutRequest;
import dev.openhusky.core.artifact.ArtifactScope;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.memory.MemoryPutRequest;
import dev.openhusky.core.memory.MemoryRecord;
import dev.openhusky.core.memory.MemoryScope;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.schedule.OverlapPolicy;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleKind;
import dev.openhusky.core.schedule.ScheduleQuotas;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.core.subagent.BackgroundTaskRecord;
import dev.openhusky.core.subagent.BackgroundTaskStatus;
import dev.openhusky.core.subagent.ParentClosePolicy;
import dev.openhusky.core.subagent.SubagentDeliveryMode;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.StaleSessionWriteException;
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class JdbcClusterTest {

    private static final ModelSpec MODEL = ModelSpec.custom("jdbc-cluster-facade-model", 64_000, 4_096);

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    // -------------------------------------------------------------------------
    // 1. R02 fencing enforced automatically before first session row creation
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void fencingEnforcedAutomaticallyBeforeFirstSessionRowCreation(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "cluster_r02");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-12T10:00:00Z"));
        String sid = "sess-r02-before-first-row";

        try (JdbcCluster clusterA = JdbcCluster.builder(ds)
                .schemaAutoInit(true)
                .clock(clock)
                .build();
             JdbcCluster clusterB = JdbcCluster.builder(ds)
                     .schemaAutoInit(true)
                     .clock(clock)
                     .build()) {

            // Pod A acquires lease -> fencingToken == 1, does NOT write to session store yet
            SessionLease leaseA = clusterA.leaseManager()
                    .tryAcquire(sid, "pod-a", "prompt", Duration.ofSeconds(30))
                    .orElseThrow();
            assertEquals(1L, leaseA.fencingToken());
            assertTrue(clusterA.sessionStore().getHeader(sid).isEmpty());

            // Lease expires; Pod B acquires lease -> fencingToken == 2, still no session row created
            clock.advance(Duration.ofSeconds(31));
            SessionLease leaseB = clusterB.leaseManager()
                    .tryAcquire(sid, "pod-b", "prompt", Duration.ofSeconds(30))
                    .orElseThrow();
            assertEquals(2L, leaseB.fencingToken());
            assertTrue(clusterB.sessionStore().getHeader(sid).isEmpty());

            // Stale Pod A attempts fenced write with token 1 -> MUST fail and create NO session row
            assertThrows(StaleSessionWriteException.class, () ->
                    clusterA.sessionStore().appendToLeafFenced(sid, leaseA.fencingToken(), parent ->
                            new SessionEntry.MessageEntry(
                                    "e-stale-pod-a",
                                    parent,
                                    clock.instant(),
                                    Message.UserMessage.of("stale zombie write"))));

            assertTrue(clusterA.sessionStore().getHeader(sid).isEmpty(),
                    "Rejected stale fenced write must not create a session header row");
            assertTrue(clusterB.sessionStore().loadHead(sid).isEmpty(),
                    "Rejected stale fenced write must not leave a session head row");

            // Active Pod B writes with token 2 -> succeeds cleanly
            clusterB.sessionStore().appendToLeafFenced(sid, leaseB.fencingToken(), parent ->
                    new SessionEntry.MessageEntry(
                            "e-valid-pod-b",
                            parent,
                            clock.instant(),
                            Message.UserMessage.of("valid pod-b write")));

            assertEquals("e-valid-pod-b", clusterB.sessionStore().currentLeafId(sid).orElseThrow());
            assertEquals(2L, clusterB.sessionStore().loadHead(sid).orElseThrow().fencingEpoch());

            leaseA.close();
            leaseB.close();
        }
    }

    // -------------------------------------------------------------------------
    // 2. Custom tablePrefix & sessionTablePrefix alignment across all 7 stores
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void customTablePrefixAndSessionTablePrefixAlignedAcrossAllSevenStores(JdbcDialect mode) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "cluster_prefix");
        Instant t0 = Instant.parse("2026-12-12T12:00:00Z");
        MutableClock clock = new MutableClock(t0);

        try (JdbcCluster cluster = JdbcCluster.builder(ds)
                .tablePrefix("custom_c_")
                .sessionTablePrefix("custom_s_")
                .schemaAutoInit(true)
                .clock(clock)
                .controlPollInterval(Duration.ofMillis(25))
                .build()) {

            // Core metadata accessors
            assertSame(ds, cluster.dataSource());
            assertEquals(mode, cluster.dialect());
            assertEquals("custom_c_", cluster.tablePrefix());
            assertEquals("custom_s_", cluster.sessionTablePrefix());
            assertTrue(cluster.schemaAutoInit());
            assertSame(clock, cluster.clock());

            // 1. leaseManager
            JdbcSessionLeaseManager leaseManager = cluster.leaseManager();
            assertSame(leaseManager, cluster.leaseManager());
            assertEquals(mode, leaseManager.sqlDialect());
            assertEquals("custom_c_", leaseManager.tablePrefix());
            assertEquals("custom_s_", leaseManager.sessionTablePrefix());

            // 2. sessionStore
            JdbcSessionStore sessionStore = cluster.sessionStore();
            assertSame(sessionStore, cluster.sessionStore());
            assertEquals(mode, sessionStore.sqlDialect());
            assertEquals("custom_s_", sessionStore.tablePrefix());

            try (SessionLease lease = leaseManager
                    .tryAcquire("s-prefixed", "pod-1", "prompt", Duration.ofSeconds(30))
                    .orElseThrow()) {
                assertEquals(1L, lease.fencingToken());
                sessionStore.appendToLeafFenced("s-prefixed", lease.fencingToken(), parent ->
                        new SessionEntry.MessageEntry("e-1", parent, t0, Message.UserMessage.of("hello")));
                assertEquals("e-1", sessionStore.currentLeafId("s-prefixed").orElseThrow());
                assertEquals(1L, sessionStore.loadHead("s-prefixed").orElseThrow().fencingEpoch());
            }

            // 3. controlPlane
            JdbcRunControlPlane controlPlane = cluster.controlPlane();
            assertSame(controlPlane, cluster.controlPlane());
            assertEquals(mode, controlPlane.sqlDialect());
            controlPlane.publish(new RunControlPlane.Command.Steer("cmd-1", "s-prefixed", "steer text", "u1", t0));
            List<RunControlPlane.Command.Steer> steers = controlPlane.drainSteer("s-prefixed");
            assertEquals(1, steers.size());
            assertEquals("steer text", steers.get(0).text());

            // 4. scheduleStore
            JdbcScheduleStore scheduleStore = cluster.scheduleStore();
            assertSame(scheduleStore, cluster.scheduleStore());
            assertEquals(mode, scheduleStore.sqlDialect());
            ScheduleRecord schedule = new ScheduleRecord(
                    "sched-1",
                    "s-prefixed",
                    "tenant-1",
                    "user-1",
                    ScheduleKind.ONCE_DELAY,
                    null,
                    60L,
                    "UTC",
                    "Check status",
                    ScheduleDeliveryMode.WAKEUP,
                    OverlapPolicy.INJECT_AT_STEP,
                    false,
                    false,
                    TimerCondition.TYPE_NONE,
                    null,
                    ScheduleStatus.ACTIVE,
                    t0.plusSeconds(60),
                    null,
                    0,
                    1,
                    t0.plus(Duration.ofDays(1)),
                    0L,
                    0,
                    3,
                    null,
                    null,
                    null,
                    "dedup-1",
                    Map.of("env", "test"),
                    t0,
                    t0
            );
            scheduleStore.create(schedule, ScheduleQuotas.unlimited());
            assertTrue(scheduleStore.get("sched-1").isPresent());
            assertEquals(1, scheduleStore.countActiveBySession("s-prefixed"));

            // 5. backgroundTaskStore
            JdbcBackgroundTaskStore backgroundTaskStore = cluster.backgroundTaskStore();
            assertSame(backgroundTaskStore, cluster.backgroundTaskStore());
            assertEquals(mode, backgroundTaskStore.sqlDialect());
            BackgroundTaskRecord task = new BackgroundTaskRecord(
                    "task-1",
                    "s-prefixed",
                    "child-1",
                    "researcher",
                    "tenant-1",
                    "user-1",
                    "Analyze logs",
                    BackgroundTaskStatus.RUNNING,
                    SubagentDeliveryMode.WAKEUP,
                    ParentClosePolicy.CANCEL_ON_PARENT_ABORT,
                    null,
                    null,
                    Map.of("origin", "cluster-test"),
                    "pod-1",
                    t0,
                    t0,
                    t0,
                    null,
                    1
            );
            backgroundTaskStore.create(task);
            assertTrue(backgroundTaskStore.get("task-1").isPresent());
            assertEquals(1, backgroundTaskStore.countRunningByParentSession("s-prefixed"));

            // 6. artifactStore
            JdbcArtifactStore artifactStore = cluster.artifactStore();
            assertSame(artifactStore, cluster.artifactStore());
            assertEquals(mode, artifactStore.sqlDialect());
            Principal principal = Principal.of("user-1", "tenant-1");
            ArtifactScope artifactScope = ArtifactScope.forSession(principal, "s-prefixed");
            ArtifactMetadata artifact = artifactStore.putText(
                    ArtifactPutRequest.builder(artifactScope, "report.txt").build(),
                    "cluster artifact payload");
            assertTrue(artifactStore.getMetadata(artifactScope, artifact.id()).isPresent());

            // 7. memoryStore
            JdbcMemoryStore memoryStore = cluster.memoryStore();
            assertSame(memoryStore, cluster.memoryStore());
            assertEquals(mode, memoryStore.sqlDialect());
            MemoryScope memoryScope = MemoryScope.forPrincipal(principal, "agent-1", "default");
            MemoryRecord memory = memoryStore.upsert(
                    memoryScope,
                    MemoryPutRequest.builder("pref.region", "eu-central-1").tags(List.of("ops")).build());
            assertEquals(memory.id(), memoryStore.getByKey(memoryScope, "pref.region").orElseThrow().id());

            // Verify physical tables exist with the configured distinct prefixes
            assertEquals(1, countRows(ds, "custom_s_sessions"));
            assertEquals(1, countRows(ds, "custom_s_session_entries"));
            assertEquals(1, countRows(ds, "custom_c_session_leases"));
            assertEquals(1, countRows(ds, "custom_c_control_commands"));
            assertEquals(1, countRows(ds, "custom_c_schedules"));
            assertEquals(1, countRows(ds, "custom_c_background_tasks"));
            assertEquals(1, countRows(ds, "custom_c_artifacts"));
            assertEquals(1, countRows(ds, "custom_c_memories"));
        }
    }

    // -------------------------------------------------------------------------
    // 3. Lazy control plane & idempotent close() lifecycle
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void lazyControlPlaneAndIdempotentCloseLifecycle(JdbcDialect mode) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "cluster_close");

        // Case A: Close without ever accessing controlPlane()
        JdbcCluster uninitializedControlCluster = JdbcCluster.builder(ds)
                .schemaAutoInit(true)
                .build();
        assertNotNull(uninitializedControlCluster.leaseManager());
        assertNotNull(uninitializedControlCluster.sessionStore());

        uninitializedControlCluster.close();
        uninitializedControlCluster.close(); // idempotent

        // All store accessors throw IllegalStateException after close
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                uninitializedControlCluster::controlPlane);
        assertEquals("JdbcCluster is closed", ex.getMessage());
        assertThrows(IllegalStateException.class, uninitializedControlCluster::leaseManager);
        assertThrows(IllegalStateException.class, uninitializedControlCluster::sessionStore);
        assertThrows(IllegalStateException.class, uninitializedControlCluster::scheduleStore);
        assertThrows(IllegalStateException.class, uninitializedControlCluster::backgroundTaskStore);
        assertThrows(IllegalStateException.class, uninitializedControlCluster::artifactStore);
        assertThrows(IllegalStateException.class, uninitializedControlCluster::memoryStore);
        assertThrows(IllegalStateException.class, uninitializedControlCluster::approvalStore);
        assertThrows(IllegalStateException.class, uninitializedControlCluster::turnStore);
        assertThrows(IllegalStateException.class, uninitializedControlCluster::toolExecutionJournal);

        // Production default leaves JdbcSessionLeaseManager on DB clock (null explicit clock)
        try (JdbcCluster dbClockCluster = JdbcCluster.builder(ds).schemaAutoInit(true).build()) {
            assertNull(dbClockCluster.leaseManager().clock(),
                    "Production JdbcCluster must not inject JVM Clock.systemUTC() into JdbcSessionLeaseManager");
            assertNotNull(dbClockCluster.approvalStore());
            assertNotNull(dbClockCluster.turnStore());
            assertNotNull(dbClockCluster.toolExecutionJournal());
        }

        // Immutable config accessors remain safe to read after close
        assertSame(ds, uninitializedControlCluster.dataSource());
        assertEquals(mode, uninitializedControlCluster.dialect());
        assertEquals(JdbcDialect.DEFAULT_TABLE_PREFIX, uninitializedControlCluster.tablePrefix());
        assertEquals(JdbcDialect.DEFAULT_TABLE_PREFIX, uninitializedControlCluster.sessionTablePrefix());

        // Case B: Access controlPlane(), start nudge listener, then close() twice idempotently
        JdbcCluster activeCluster = JdbcCluster.builder(ds)
                .schemaAutoInit(true)
                .controlPollInterval(Duration.ofMillis(20))
                .build();
        JdbcRunControlPlane cp = activeCluster.controlPlane();
        CountDownLatch nudged = new CountDownLatch(1);
        try (AutoCloseable sub = cp.subscribeNudge("s-lifecycle", nudged::countDown)) {
            cp.publish(new RunControlPlane.Command.Abort(
                    "ab-life", "s-lifecycle", null, "test nudge", "u1", Instant.now()));
            assertTrue(nudged.await(3, TimeUnit.SECONDS));
        }

        activeCluster.close();
        activeCluster.close(); // second close must be a safe no-op
        assertThrows(IllegalStateException.class, activeCluster::controlPlane);
    }

    @Test
    void builderValidatesPositiveControlPollInterval() {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.H2, "cluster_validation");
        assertThrows(NullPointerException.class, () -> JdbcCluster.builder(null));
        assertThrows(NullPointerException.class, () -> JdbcCluster.builder(ds).clock(null));
        assertThrows(NullPointerException.class, () -> JdbcCluster.builder(ds).controlPollInterval(null));
        assertThrows(IllegalArgumentException.class, () -> JdbcCluster.builder(ds).controlPollInterval(Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCluster.builder(ds).controlPollInterval(Duration.ofMillis(-5)));
    }

    // -------------------------------------------------------------------------
    // 4. End-to-end AgentRuntime integration inside try-with-resources
    // -------------------------------------------------------------------------
    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void endToEndAgentRuntimeIntegrationWithTryWithResources(JdbcDialect mode) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(mode, "cluster_runtime");
        AtomicReference<List<Message>> podBReceivedMessages = new AtomicReference<>();

        LlmProvider podAProvider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            onEvent.accept(new StreamEvent.TextDelta("Hello from Pod A"));
            return new ChatResponse(
                    Message.AssistantMessage.text("Hello from Pod A"),
                    StopReason.END_TURN,
                    TokenUsage.ZERO,
                    MODEL.id());
        };

        LlmProvider podBProvider = (ChatRequest req, AbortSignal sig, Consumer<StreamEvent> onEvent) -> {
            podBReceivedMessages.set(List.copyOf(req.messages()));
            onEvent.accept(new StreamEvent.TextDelta("Continued on Pod B"));
            return new ChatResponse(
                    Message.AssistantMessage.text("Continued on Pod B"),
                    StopReason.END_TURN,
                    TokenUsage.ZERO,
                    MODEL.id());
        };

        Principal caller = Principal.of("alice", "acme-corp");
        String sid = "sess-cluster-e2e";

        // Pod A executes Turn 1 inside try-with-resources
        try (JdbcCluster clusterA = JdbcCluster.builder(ds)
                .schemaAutoInit(true)
                .controlPollInterval(Duration.ofMillis(25))
                .build();
             AgentRuntime runtimeA = AgentRuntime.builder()
                     .instanceId("pod-a")
                     .provider(podAProvider)
                     .model(MODEL)
                     .sessionStore(clusterA.sessionStore())
                     .leaseManager(clusterA.leaseManager())
                     .controlPlane(clusterA.controlPlane())
                     .build()) {

            RunResult turn1 = runtimeA.openSession(sid, caller).prompt("Start on Pod A");
            assertEquals(RunTerminationReason.COMPLETED, turn1.terminationReason());
            assertEquals("Hello from Pod A", turn1.finalText());
            assertFalse(clusterA.leaseManager().isLeased(sid), "Lease must be released after prompt completes");
            assertTrue(clusterA.sessionStore().getHeader(sid).isPresent());
        }

        // Pod B boots independently on the same DataSource and seamlessly continues Turn 2
        try (JdbcCluster clusterB = JdbcCluster.builder(ds)
                .schemaAutoInit(false)
                .controlPollInterval(Duration.ofMillis(25))
                .build();
             AgentRuntime runtimeB = AgentRuntime.builder()
                     .instanceId("pod-b")
                     .provider(podBProvider)
                     .model(MODEL)
                     .sessionStore(clusterB.sessionStore())
                     .leaseManager(clusterB.leaseManager())
                     .controlPlane(clusterB.controlPlane())
                     .build()) {

            RunResult turn2 = runtimeB.openSession(sid, caller).prompt("Follow up on Pod B");
            assertEquals(RunTerminationReason.COMPLETED, turn2.terminationReason());
            assertEquals("Continued on Pod B", turn2.finalText());
            assertFalse(clusterB.leaseManager().isLeased(sid));

            List<Message> seenByPodB = podBReceivedMessages.get();
            assertNotNull(seenByPodB);
            assertTrue(seenByPodB.stream().anyMatch(m -> m.plainText().contains("Start on Pod A")));
            assertTrue(seenByPodB.stream().anyMatch(m -> m.plainText().contains("Hello from Pod A")));
            assertTrue(seenByPodB.stream().anyMatch(m -> m.plainText().contains("Follow up on Pod B")));
        }
    }

    private static int countRows(DataSource ds, String tableName) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }
}
