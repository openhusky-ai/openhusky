package dev.openhusky.cluster.jdbc.a2a;

import dev.openhusky.a2a.model.A2aArtifact;
import dev.openhusky.a2a.model.A2aMessage;
import dev.openhusky.a2a.model.A2aPart;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.model.A2aTaskStatus;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.h2.jdbcx.JdbcDataSource;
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
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class JdbcA2aTaskStoreTest {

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

    static DataSource createDataSource(JdbcDialect mode, String prefix) {
        String dbName = prefix + "_" + mode.name().toLowerCase() + "_" + UUID.randomUUID().toString().replace("-", "");
        JdbcDataSource ds = new JdbcDataSource();
        if (mode == JdbcDialect.POSTGRESQL) {
            ds.setURL("jdbc:h2:mem:" + dbName
                    + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
        } else {
            ds.setURL("jdbc:h2:mem:" + dbName + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        }
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void fullCrudLosslessRoundTripAndPrincipalPreservation(JdbcDialect mode) {
        DataSource ds = createDataSource(mode, "a2a_crud");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T10:00:00Z"));
        JdbcA2aTaskStore store = JdbcA2aTaskStore.builder(ds)
                .schemaAutoInit(true)
                .tablePrefix("custom_a2a_")
                .clock(clock)
                .build();

        assertEquals(mode, store.dialect());
        assertEquals("custom_a2a_", store.tablePrefix());

        // Blank / missing lookups
        assertTrue(store.get(null).isEmpty());
        assertTrue(store.get("  ").isEmpty());
        assertTrue(store.get("missing").isEmpty());
        assertTrue(store.getOwner(null).isEmpty());
        assertTrue(store.getOwner("missing").isEmpty());
        assertTrue(store.findLatestByContextId(null).isEmpty());
        assertTrue(store.findLatestByContextId("missing-ctx").isEmpty());

        Principal alice = new Principal("alice", "tenant-alpha", Map.of("role", "admin", "region", "us-east"));
        A2aMessage richUserMsg = new A2aMessage(
                "msg-1",
                A2aMessage.ROLE_USER,
                List.of(
                        A2aPart.text("Analyze invoice"),
                        A2aPart.data(Map.of("invoiceId", "INV-42", "amount", 250)),
                        A2aPart.file(A2aPart.FileContent.fromUri("inv.pdf", "application/pdf", "https://example.com/inv.pdf"))
                ),
                "ctx-1",
                "task-1",
                Map.of("source", "web")
        );
        A2aTask initial = new A2aTask(
                "task-1",
                "ctx-1",
                new A2aTaskStatus(A2aTaskState.SUBMITTED, null, Instant.parse("2026-12-05T10:00:00Z")),
                List.of(),
                List.of(richUserMsg),
                Map.of("priority", "high")
        );

        store.save(initial, alice);

        A2aTask loaded = store.get("task-1").orElseThrow();
        assertEquals("task-1", loaded.id());
        assertEquals("ctx-1", loaded.contextId());
        assertEquals(A2aTaskState.SUBMITTED, loaded.status().state());
        assertEquals(Instant.parse("2026-12-05T10:00:00Z"), loaded.status().timestamp());
        assertEquals(1, loaded.history().size());
        assertEquals(3, loaded.history().get(0).parts().size());
        assertEquals("Analyze invoice", loaded.history().get(0).plainText());
        assertEquals("INV-42", loaded.history().get(0).dataParts().get(0).data().get("invoiceId"));
        assertEquals("https://example.com/inv.pdf", loaded.history().get(0).fileParts().get(0).file().uri());
        assertEquals("high", loaded.metadata().get("priority"));

        Principal loadedOwner = store.getOwner("task-1").orElseThrow();
        assertEquals(alice, loadedOwner);
        assertEquals("tenant-alpha", loadedOwner.tenantId());
        assertEquals(Map.of("role", "admin", "region", "us-east"), loadedOwner.attributes());

        // Overwriting the same taskId preserves original owner principal
        clock.advance(Duration.ofSeconds(5));
        Principal intruder = Principal.of("mallory", "tenant-evil");
        A2aTask overwritten = new A2aTask(
                "task-1",
                "ctx-1",
                A2aTaskStatus.of(A2aTaskState.WORKING),
                List.of(),
                List.of(richUserMsg),
                Map.of("priority", "urgent")
        );
        store.save(overwritten, intruder);
        assertEquals(A2aTaskState.WORKING, store.get("task-1").orElseThrow().status().state());
        assertEquals("urgent", store.get("task-1").orElseThrow().metadata().get("priority"));
        assertEquals(alice, store.getOwner("task-1").orElseThrow(),
                "Subsequent save() on an existing task must preserve original owner");

        // Explicit Principal.anonymous() owner
        A2aTask anonTask = new A2aTask("task-anon", "ctx-anon", A2aTaskStatus.of(A2aTaskState.SUBMITTED),
                List.of(), List.of(), Map.of());
        store.save(anonTask, Principal.anonymous());
        assertEquals(Principal.anonymous(), store.getOwner("task-anon").orElseThrow());
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void findLatestByContextIdTracksMostRecentlyUpdatedTask(JdbcDialect mode) {
        DataSource ds = createDataSource(mode, "a2a_latest");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T11:00:00Z"));
        JdbcA2aTaskStore store = JdbcA2aTaskStore.builder(ds)
                .schemaAutoInit(true)
                .clock(clock)
                .build();

        A2aTask t1 = new A2aTask("task-1", "ctx-shared", A2aTaskStatus.of(A2aTaskState.SUBMITTED),
                List.of(), List.of(), Map.of());
        store.save(t1, Principal.of("u1"));

        clock.advance(Duration.ofSeconds(10));
        A2aTask t2 = new A2aTask("task-2", "ctx-shared", A2aTaskStatus.of(A2aTaskState.INPUT_REQUIRED),
                List.of(), List.of(), Map.of());
        store.save(t2, Principal.of("u1"));

        clock.advance(Duration.ofSeconds(10));
        A2aTask otherCtx = new A2aTask("task-other", "ctx-other", A2aTaskStatus.of(A2aTaskState.WORKING),
                List.of(), List.of(), Map.of());
        store.save(otherCtx, Principal.of("u2"));

        assertEquals("task-2", store.findLatestByContextId("ctx-shared").orElseThrow().id());
        assertEquals("task-other", store.findLatestByContextId("ctx-other").orElseThrow().id());

        // Updating task-1 bumps its updated_at so it becomes latest for ctx-shared
        clock.advance(Duration.ofSeconds(10));
        store.updateStatus("task-1", A2aTaskStatus.of(A2aTaskState.WORKING));
        assertEquals("task-1", store.findLatestByContextId("ctx-shared").orElseThrow().id());
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void atomicStatusArtifactHistoryMetadataUpdatesAndTerminalStateImmutability(JdbcDialect mode) {
        DataSource ds = createDataSource(mode, "a2a_atomic");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-05T12:00:00Z"));
        JdbcA2aTaskStore store = JdbcA2aTaskStore.builder(ds)
                .schemaAutoInit(true)
                .clock(clock)
                .build();

        // Missing task returns empty
        assertTrue(store.updateStatus("nope", A2aTaskStatus.of(A2aTaskState.WORKING)).isEmpty());
        assertTrue(store.appendArtifact("nope", A2aArtifact.text("a1", "out", "hi"), true).isEmpty());
        assertTrue(store.appendHistory("nope", A2aMessage.userText("hi")).isEmpty());
        assertTrue(store.mergeMetadata("nope", Map.of("k", "v")).isEmpty());

        A2aMessage m1 = new A2aMessage("m-1", A2aMessage.ROLE_USER, List.of(A2aPart.text("start")), "ctx-a", "t-a", Map.of());
        A2aTask initial = new A2aTask("t-a", "ctx-a", A2aTaskStatus.of(A2aTaskState.SUBMITTED),
                List.of(), List.of(m1), Map.of("k1", "v1"));
        store.save(initial, Principal.of("alice", "acme"));

        // appendHistory deduplicates consecutive identical messageId
        assertEquals(1, store.appendHistory("t-a", m1).orElseThrow().history().size());
        A2aMessage m2 = new A2aMessage("m-2", A2aMessage.ROLE_USER, List.of(A2aPart.text("details")), "ctx-a", "t-a", Map.of());
        assertEquals(2, store.appendHistory("t-a", m2).orElseThrow().history().size());

        // appendArtifact: create -> append=true merges adjacent text -> append=false replaces
        store.appendArtifact("t-a", A2aArtifact.text("art-1", "response", "Hello "), true);
        A2aTask merged = store.appendArtifact("t-a", A2aArtifact.text("art-1", "response", "world!"), true).orElseThrow();
        assertEquals(1, merged.artifacts().size());
        assertEquals("Hello world!", merged.artifacts().get(0).plainText());

        A2aTask replaced = store.appendArtifact("t-a", A2aArtifact.text("art-1", "response", "Final text"), false).orElseThrow();
        assertEquals("Final text", replaced.artifacts().get(0).plainText());

        // Add second distinct artifact
        A2aTask twoArtifacts = store.appendArtifact(
                "t-a",
                new A2aArtifact("art-2", "metrics", null, List.of(A2aPart.data(Map.of("tokens", 42))), Map.of()),
                false
        ).orElseThrow();
        assertEquals(2, twoArtifacts.artifacts().size());

        // mergeMetadata preserves existing keys and adds new keys
        A2aTask withMeta = store.mergeMetadata("t-a", Map.of("pendingApprovalId", "ap-9")).orElseThrow();
        assertEquals("v1", withMeta.metadata().get("k1"));
        assertEquals("ap-9", withMeta.metadata().get("pendingApprovalId"));

        // updateStatus appends status.message() to history
        A2aMessage statusMsg = new A2aMessage("m-status", A2aMessage.ROLE_AGENT,
                List.of(A2aPart.text("Completed cleanly")), "ctx-a", "t-a", Map.of());
        A2aTask completed = store.updateStatus("t-a", A2aTaskStatus.of(A2aTaskState.COMPLETED, statusMsg)).orElseThrow();
        assertEquals(A2aTaskState.COMPLETED, completed.status().state());
        assertEquals(3, completed.history().size());
        assertEquals("m-status", completed.history().get(2).messageId());

        // Terminal state must NOT be overwritten by a racing update
        A2aTask afterLateCancel = store.updateStatus("t-a", A2aTaskStatus.of(
                A2aTaskState.CANCELED, A2aMessage.agentText("late cancel", "ctx-a", "t-a"))).orElseThrow();
        assertEquals(A2aTaskState.COMPLETED, afterLateCancel.status().state());
        assertEquals(A2aTaskState.COMPLETED, store.get("t-a").orElseThrow().status().state());
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL"})
    void concurrentArtifactUpdatesAcrossIndependentPodStoresNeverLoseArtifacts(JdbcDialect mode) throws Exception {
        DataSource sharedDs = createDataSource(mode, "a2a_concurrent");
        JdbcA2aTaskStore podAStore = JdbcA2aTaskStore.builder(sharedDs).schemaAutoInit(true).build();
        JdbcA2aTaskStore podBStore = JdbcA2aTaskStore.builder(sharedDs).schemaAutoInit(true).build();

        A2aTask task = new A2aTask("t-conc", "ctx-conc", A2aTaskStatus.of(A2aTaskState.WORKING),
                List.of(), List.of(), Map.of());
        podAStore.save(task, Principal.of("alice", "acme"));

        int totalArtifacts = 12;
        CountDownLatch barrier = new CountDownLatch(1);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            List<Future<Optional<A2aTask>>> futures = new ArrayList<>();
            for (int i = 0; i < totalArtifacts; i++) {
                final int idx = i;
                final JdbcA2aTaskStore targetStore = (i % 2 == 0) ? podAStore : podBStore;
                futures.add(exec.submit(() -> {
                    barrier.await();
                    return targetStore.appendArtifact(
                            "t-conc",
                            A2aArtifact.text("art-" + idx, "chunk-" + idx, "payload-" + idx),
                            false
                    );
                }));
            }
            barrier.countDown();
            for (Future<Optional<A2aTask>> f : futures) {
                assertTrue(f.get(10, TimeUnit.SECONDS).isPresent());
            }
        } finally {
            HuskyExecutors.close(exec);
        }

        A2aTask finalTask = podBStore.get("t-conc").orElseThrow();
        assertEquals(totalArtifacts, finalTask.artifacts().size(),
                "SELECT ... FOR UPDATE must prevent lost updates across concurrent pods");
        Set<String> ids = finalTask.artifacts().stream()
                .map(A2aArtifact::artifactId)
                .collect(Collectors.toSet());
        for (int i = 0; i < totalArtifacts; i++) {
            assertTrue(ids.contains("art-" + i), "Missing artifact art-" + i);
        }
    }

    @Test
    void packagedV2ClusterMigrationSupportsJdbcA2aTaskStoreWithSchemaAutoInitFalse() throws Exception {
        DataSource ds = createDataSource(JdbcDialect.POSTGRESQL, "a2a_v2_mig");
        String sql;
        try (InputStream is = getClass().getResourceAsStream("/META-INF/openhusky/sql/generic/V2__openhusky_cluster.sql")) {
            assertNotNull(is, "generic/V2__openhusky_cluster.sql must exist");
            sql = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            for (String stmt : sql.split(";")) {
                StringBuilder cleaned = new StringBuilder();
                for (String line : stmt.split("\n")) {
                    if (!line.strip().startsWith("--")) {
                        cleaned.append(line).append('\n');
                    }
                }
                String exec = cleaned.toString().strip();
                if (!exec.isEmpty()) {
                    st.execute(exec);
                }
            }
        }

        JdbcA2aTaskStore store = JdbcA2aTaskStore.builder(ds)
                .schemaAutoInit(false)
                .build();
        Principal owner = Principal.of("bob", "tenant-beta");
        A2aTask task = new A2aTask("t-mig-1", "ctx-mig-1", A2aTaskStatus.of(A2aTaskState.WORKING),
                List.of(), List.of(A2aMessage.userText("hello", "ctx-mig-1", "t-mig-1")), Map.of());
        store.save(task, owner);

        assertEquals("t-mig-1", store.get("t-mig-1").orElseThrow().id());
        assertEquals(owner, store.getOwner("t-mig-1").orElseThrow());
        assertEquals("t-mig-1", store.findLatestByContextId("ctx-mig-1").orElseThrow().id());
    }
}
