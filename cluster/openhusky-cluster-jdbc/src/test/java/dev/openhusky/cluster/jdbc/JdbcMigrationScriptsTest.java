package dev.openhusky.cluster.jdbc;

import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.model.A2aTaskStatus;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.cluster.jdbc.a2a.JdbcA2aTaskStore;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.artifact.ArtifactMetadata;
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
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JdbcMigrationScriptsTest {

    @Test
    void postgresqlClusterMigrationScriptsExecuteAndPowerAllStoresWithSchemaAutoInitFalse() throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.POSTGRESQL, "mig_cluster_pg");
        executeSqlScript(ds, "META-INF/openhusky/sql/postgresql/V1__openhusky_cluster.sql");
        executeSqlScript(ds, "META-INF/openhusky/sql/postgresql/V2__openhusky_wakeup.sql");
        executeSqlScript(ds, "META-INF/openhusky/sql/postgresql/V3__openhusky_wakeup_counters.sql");
        executeSqlScript(ds, "META-INF/openhusky/sql/postgresql/V4__openhusky_artifacts_and_memory.sql");
        verifyAllClusterStores(ds, JdbcDialect.POSTGRESQL);
    }

    @Test
    void mysqlClusterMigrationScriptsExecuteAndPowerAllStoresWithSchemaAutoInitFalse() throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(JdbcDialect.MYSQL, "mig_cluster_mysql");
        executeSqlScript(ds, "META-INF/openhusky/sql/mysql/V1__openhusky_cluster.sql");
        executeSqlScript(ds, "META-INF/openhusky/sql/mysql/V2__openhusky_wakeup.sql");
        executeSqlScript(ds, "META-INF/openhusky/sql/mysql/V3__openhusky_wakeup_counters.sql");
        executeSqlScript(ds, "META-INF/openhusky/sql/mysql/V4__openhusky_artifacts_and_memory.sql");
        verifyAllClusterStores(ds, JdbcDialect.MYSQL);
    }

    private static void verifyAllClusterStores(DataSource ds, JdbcDialect expectedDialect) {
        Instant now = Instant.parse("2026-04-01T08:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);

        JdbcSessionLeaseManager leaseManager = JdbcSessionLeaseManager.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, leaseManager.dialect());
        try (SessionLease lease = leaseManager.tryAcquire("s1", "pod-1", "prompt", Duration.ofSeconds(30)).orElseThrow()) {
            assertTrue(lease.isValid());
        }

        try (JdbcRunControlPlane controlPlane = JdbcRunControlPlane.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build()) {
            assertEquals(expectedDialect, controlPlane.dialect());
            assertTrue(controlPlane.publishIdempotent(new RunControlPlane.Command.Steer("c1", "s1", "steer", "u1", now)));
            assertEquals(1, controlPlane.drainSteer("s1").size());
            assertTrue(controlPlane.tryClaimApproval("s1", "ap-1", "pod-1"));
            assertFalse(controlPlane.tryClaimApproval("s1", "ap-1", "pod-2"));
        }

        try (JdbcEventStreamLog eventLog = JdbcEventStreamLog.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build()) {
            assertEquals(expectedDialect, eventLog.dialect());
            eventLog.registerRunThread("r1", "t1");
            assertEquals("r1", eventLog.activeRunIdForThread("t1").orElseThrow());
            eventLog.append("r1", new AgUiEvent.RunStarted("t1", "r1", 1L, Map.of()));
            assertEquals(1, eventLog.readAfter("r1", 0L, 10).size());
            eventLog.markTerminal("r1");
            assertTrue(eventLog.isTerminal("r1"));
        }

        JdbcA2aTaskStore a2aStore = JdbcA2aTaskStore.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, a2aStore.dialect());
        a2aStore.save(new A2aTask("t-1", "ctx-1", new A2aTaskStatus(A2aTaskState.SUBMITTED,
                new A2aMessage("m1", A2aMessage.ROLE_USER, List.of(A2aPart.text("hi")),
                        "ctx-1", "t-1", Map.of()), now),
                List.of(), List.of(), Map.of()), Principal.of("u1", "t1"));
        assertTrue(a2aStore.findLatestByContextId("ctx-1").isPresent());

        JdbcBackgroundTaskStore bgStore = JdbcBackgroundTaskStore.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, bgStore.dialect());
        bgStore.create(new BackgroundTaskRecord("bg-1", "s1", "cs1", "sub", "t1", "u1",
                "do work", BackgroundTaskStatus.RUNNING, SubagentDeliveryMode.WAKEUP,
                ParentClosePolicy.CANCEL_ON_PARENT_ABORT, null, null, Map.of(), "pod-1",
                now, now, now, null, 0));
        assertTrue(bgStore.markTerminalIfRunning("bg-1", BackgroundTaskStatus.COMPLETED, "done", null, Map.of(), now));

        JdbcScheduleStore scheduleStore = JdbcScheduleStore.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, scheduleStore.dialect());
        scheduleStore.create(new ScheduleRecord("sch-1", "s1", "t1", "u1", ScheduleKind.ONCE_DELAY,
                null, 10L, "UTC", "wake", ScheduleDeliveryMode.WAKEUP, OverlapPolicy.INJECT_AT_STEP,
                false, false, TimerCondition.TYPE_NONE, null, ScheduleStatus.ACTIVE,
                now.minusSeconds(1), null, 0, 1, now.plusSeconds(60), 0L, 0, 5, null,
                null, null, "d1", Map.of(), now, now), ScheduleQuotas.unlimited());
        List<ScheduleRecord> claimed = scheduleStore.claimDue(now, "pod-1", Duration.ofSeconds(30), 5);
        assertEquals(1, claimed.size());
        assertTrue(scheduleStore.completeFire("sch-1", "pod-1", ScheduleStatus.COMPLETED, now, null, 1, now));
        assertTrue(scheduleStore.tryIncrementAutonomousWakeup("s1", 2, now));
        assertEquals(1, scheduleStore.getAutonomousWakeupCount("s1"));

        JdbcArtifactStore artifactStore = JdbcArtifactStore.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, artifactStore.dialect());
        ArtifactScope artScope = ArtifactScope.forSession(Principal.of("u1", "t1"), "s1");
        ArtifactMetadata art = artifactStore.putText(
                ArtifactPutRequest.builder(artScope, "v4.txt").idempotencyKey("k1").build(), "hello v4");
        assertTrue(artifactStore.getMetadata(artScope, art.id()).isPresent());

        JdbcMemoryStore memoryStore = JdbcMemoryStore.builder(ds)
                .schemaAutoInit(false)
                .clock(fixedClock)
                .build();
        assertEquals(expectedDialect, memoryStore.dialect());
        MemoryScope memScope = MemoryScope.forPrincipal(Principal.of("u1", "t1"));
        memoryStore.upsert(memScope, MemoryPutRequest.builder("k", "v4 memory").tag("v4").build());
        assertEquals(1, memoryStore.list(memScope, 10).size());
    }

    private static void executeSqlScript(DataSource ds, String resourcePath) throws Exception {
        String sql;
        try (InputStream in = JdbcMigrationScriptsTest.class.getClassLoader().getResourceAsStream(resourcePath)) {
            assertNotNull(in, "Missing SQL script resource: " + resourcePath);
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            for (String stmt : sql.split(";")) {
                String trimmed = stmt.trim();
                if (!trimmed.isEmpty()) {
                    st.execute(trimmed);
                }
            }
        }
    }
}
