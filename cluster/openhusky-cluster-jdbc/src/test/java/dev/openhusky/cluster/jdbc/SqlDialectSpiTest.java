package dev.openhusky.cluster.jdbc;

import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.model.A2aTaskStatus;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.cluster.jdbc.a2a.JdbcA2aTaskStore;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.artifact.ArtifactPutRequest;
import dev.openhusky.core.artifact.ArtifactScope;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.memory.MemoryPutRequest;
import dev.openhusky.core.memory.MemoryScope;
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
import dev.openhusky.session.jdbc.JdbcDialect;
import dev.openhusky.session.jdbc.SqlDialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SqlDialectSpiTest {

    @Test
    void customSpiDialectWorksAcrossAllClusterStoresAndPreservesLegacyJdbcDialectApis() {
        String dbName = "openhusky_cluster_spi=1_" + UUID.randomUUID().toString().replace("-", "");
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        SqlDialect detected = SqlDialect.detect(ds);
        assertInstanceOf(TestClusterSpiSqlDialect.class, detected);

        JdbcClusterSchema.initAll(ds, detected, JdbcDialect.DEFAULT_TABLE_PREFIX);

        Instant now = Instant.parse("2026-03-01T12:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);

        JdbcSessionLeaseManager leases = JdbcSessionLeaseManager.builder(ds)
                .clock(fixedClock)
                .build();
        assertNull(leases.dialect());
        assertInstanceOf(TestClusterSpiSqlDialect.class, leases.sqlDialect());
        try (SessionLease lease = leases.tryAcquire("s1", "pod-a", "prompt", Duration.ofSeconds(30)).orElseThrow()) {
            assertEquals(1L, lease.fencingToken());
        }

        try (JdbcRunControlPlane control = JdbcRunControlPlane.builder(ds)
                .clock(fixedClock)
                .build()) {
            assertNull(control.dialect());
            assertInstanceOf(TestClusterSpiSqlDialect.class, control.sqlDialect());
            assertTrue(control.publishIdempotent(new RunControlPlane.Command.FollowUp("c1", "s1", "hi", "u1", now)));
            assertTrue(control.pollFollowUp("s1").isPresent());
        }

        try (JdbcEventStreamLog streamLog = JdbcEventStreamLog.builder(ds)
                .clock(fixedClock)
                .build()) {
            assertNull(streamLog.dialect());
            assertInstanceOf(TestClusterSpiSqlDialect.class, streamLog.sqlDialect());
            streamLog.registerRunThread("r1", "t1");
            assertEquals("r1", streamLog.activeRunIdForThread("t1").orElseThrow());
            streamLog.append("r1", new AgUiEvent.RunStarted("t1", "r1", 1L, Map.of()));
            assertEquals(1, streamLog.readAfter("r1", 0L, 10).size());
            streamLog.markTerminal("r1");
            assertTrue(streamLog.isTerminal("r1"));
        }

        JdbcA2aTaskStore a2a = JdbcA2aTaskStore.builder(ds)
                .clock(fixedClock)
                .build();
        assertNull(a2a.dialect());
        assertInstanceOf(TestClusterSpiSqlDialect.class, a2a.sqlDialect());
        a2a.save(new A2aTask("task-1", "ctx-1", new A2aTaskStatus(A2aTaskState.SUBMITTED,
                new A2aMessage("msg-1", A2aMessage.ROLE_USER, List.of(A2aPart.text("hello")),
                        "ctx-1", "task-1", Map.of()), now),
                List.of(), List.of(), Map.of()), Principal.of("u1", "t1"));
        assertTrue(a2a.findLatestByContextId("ctx-1").isPresent());

        JdbcBackgroundTaskStore bg = JdbcBackgroundTaskStore.builder(ds)
                .clock(fixedClock)
                .build();
        assertNull(bg.dialect());
        assertInstanceOf(TestClusterSpiSqlDialect.class, bg.sqlDialect());
        bg.create(new BackgroundTaskRecord("bg-1", "s1", "child-1", "worker", "t1", "u1",
                "work", BackgroundTaskStatus.RUNNING, SubagentDeliveryMode.WAKEUP,
                ParentClosePolicy.CANCEL_ON_PARENT_ABORT, null, null, Map.of(), "pod-a",
                now.minusSeconds(10), now.minusSeconds(10), now.minusSeconds(10), null, 0));
        assertEquals(1, bg.findStaleRunning(now, 5).size());

        // clock=null exercises currentTimestampQuerySql() ("SELECT CURRENT_TIMESTAMP FROM DUAL")
        JdbcScheduleStore sched = JdbcScheduleStore.builder(ds)
                .build();
        assertNull(sched.dialect());
        assertInstanceOf(TestClusterSpiSqlDialect.class, sched.sqlDialect());
        sched.create(new ScheduleRecord("sch-1", "s1", "t1", "u1", ScheduleKind.ONCE_DELAY,
                null, 10L, "UTC", "ping", ScheduleDeliveryMode.WAKEUP, OverlapPolicy.INJECT_AT_STEP,
                false, true, TimerCondition.TYPE_NONE, null, ScheduleStatus.ACTIVE,
                now.minusSeconds(5), null, 0, 1, now.plusSeconds(60), 0L, 0, 5, null,
                null, null, "dedup-1", Map.of(), now, now), ScheduleQuotas.unlimited());
        assertEquals(1, sched.claimDue(null, "pod-a", Duration.ofSeconds(30), 5).size());
        assertEquals(1, sched.cancelAbortableBySession("s1", null));
        assertTrue(sched.tryIncrementAutonomousWakeup("s1", 3, null));

        // Verify legacy JdbcDialect overloads on JdbcClusterSchema and builders remain 100% compatible
        JdbcDataSource h2Ds = new JdbcDataSource();
        h2Ds.setURL("jdbc:h2:mem:legacy_cluster_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        h2Ds.setUser("sa");
        h2Ds.setPassword("");
        JdbcClusterSchema.initAll(h2Ds, JdbcDialect.H2, JdbcDialect.DEFAULT_TABLE_PREFIX);
        JdbcSessionLeaseManager legacyLeases = JdbcSessionLeaseManager.builder(h2Ds)
                .dialect(JdbcDialect.H2)
                .build();
        assertEquals(JdbcDialect.H2, legacyLeases.dialect());
        assertEquals(JdbcDialect.H2, legacyLeases.sqlDialect());

        // Verify SqlDialect.binaryTypeSql() default and JdbcDialect overrides
        assertEquals("BLOB", detected.binaryTypeSql());
        assertEquals("BYTEA", JdbcDialect.POSTGRESQL.binaryTypeSql());
        assertEquals("LONGBLOB", JdbcDialect.MYSQL.binaryTypeSql());
        assertEquals("BLOB", JdbcDialect.H2.binaryTypeSql());

        JdbcArtifactStore customArt = JdbcArtifactStore.builder(ds).clock(fixedClock).build();
        assertNull(customArt.dialect());
        assertInstanceOf(TestClusterSpiSqlDialect.class, customArt.sqlDialect());
        ArtifactScope artScope = ArtifactScope.forSession(Principal.of("u1", "t1"), "s1");
        assertTrue(customArt.getMetadata(artScope, customArt.putText(
                ArtifactPutRequest.builder(artScope, "spi.txt").build(), "ok").id()).isPresent());

        JdbcMemoryStore customMem = JdbcMemoryStore.builder(ds).clock(fixedClock).build();
        assertNull(customMem.dialect());
        assertInstanceOf(TestClusterSpiSqlDialect.class, customMem.sqlDialect());
        MemoryScope memScope = MemoryScope.forPrincipal(Principal.of("u1", "t1"));
        customMem.upsert(memScope, MemoryPutRequest.builder("k", "spi").build());
        assertEquals(1, customMem.list(memScope, 5).size());
    }
}
