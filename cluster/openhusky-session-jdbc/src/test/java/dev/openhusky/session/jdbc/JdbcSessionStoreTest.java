package dev.openhusky.session.jdbc;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.session.BranchSnapshot;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionException;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionStoreContractTest;
import dev.openhusky.session.SessionSummary;
import dev.openhusky.session.StaleSessionWriteException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class JdbcSessionStoreTest {

    static DataSource newPostgresModeDataSource(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    static DataSource newMysqlModeDataSource(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    static DataSource newH2DefaultDataSource(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @Nested
    class PostgresqlModeContractTest extends SessionStoreContractTest {
        @Override
        protected SessionStore createStore(Path tempDir) {
            DataSource ds = newPostgresModeDataSource("pg_contract_" + UUID.randomUUID().toString().replace("-", ""));
            JdbcSessionStore store = JdbcSessionStore.builder(ds)
                    .schemaAutoInit(true)
                    .build();
            assertEquals(JdbcDialect.POSTGRESQL, store.dialect());
            return store;
        }
    }

    @Nested
    class MysqlModeContractTest extends SessionStoreContractTest {
        @Override
        protected SessionStore createStore(Path tempDir) {
            DataSource ds = newMysqlModeDataSource("mysql_contract_" + UUID.randomUUID().toString().replace("-", ""));
            JdbcSessionStore store = JdbcSessionStore.builder(ds)
                    .schemaAutoInit(true)
                    .build();
            assertEquals(JdbcDialect.MYSQL, store.dialect());
            return store;
        }
    }

    @Test
    void dialectDetectionHandlesPostgresMysqlAndH2Modes() {
        assertEquals(JdbcDialect.POSTGRESQL,
                JdbcDialect.detect(newPostgresModeDataSource("det_pg_" + UUID.randomUUID().toString().replace("-", ""))));
        assertEquals(JdbcDialect.MYSQL,
                JdbcDialect.detect(newMysqlModeDataSource("det_my_" + UUID.randomUUID().toString().replace("-", ""))));
        assertEquals(JdbcDialect.H2,
                JdbcDialect.detect(newH2DefaultDataSource("det_h2_" + UUID.randomUUID().toString().replace("-", ""))));

        assertEquals(JdbcDialect.POSTGRESQL, JdbcDialect.classify("PostgreSQL", "jdbc:postgresql://localhost/db"));
        assertEquals(JdbcDialect.MYSQL, JdbcDialect.classify("MySQL", "jdbc:mysql://localhost/db"));
        assertEquals(JdbcDialect.MYSQL, JdbcDialect.classify("MariaDB", "jdbc:mariadb://localhost/db"));
        assertEquals(JdbcDialect.H2, JdbcDialect.classify("H2", "jdbc:h2:mem:plain"));
    }

    @Test
    void packagedV1SqlMigrationInitializesSchemaAndWorksWithSchemaAutoInitFalse() throws Exception {
        DataSource ds = newPostgresModeDataSource("v1_mig_" + UUID.randomUUID().toString().replace("-", ""));

        // Default schemaAutoInit is false -> querying before migration fails cleanly
        JdbcSessionStore uninitStore = JdbcSessionStore.builder(ds).build();
        assertThrows(SessionException.class, () -> uninitStore.getHeader("missing"));

        // Execute packaged V1__openhusky_session.sql
        String sql;
        try (InputStream is = getClass().getResourceAsStream("/META-INF/openhusky/sql/V1__openhusky_session.sql")) {
            assertNotNull(is, "V1__openhusky_session.sql resource must exist");
            sql = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            for (String stmt : sql.split(";")) {
                String trimmed = stmt.strip();
                if (!trimmed.isEmpty() && !trimmed.startsWith("--") || trimmed.contains("CREATE ")) {
                    // Remove leading comment lines
                    StringBuilder cleaned = new StringBuilder();
                    for (String line : trimmed.split("\n")) {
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
        }

        // Now store works with schemaAutoInit(false) across two independent instances sharing the DataSource
        JdbcSessionStore podA = JdbcSessionStore.builder(ds).schemaAutoInit(false).build();
        JdbcSessionStore podB = JdbcSessionStore.builder(ds).schemaAutoInit(false).build();

        Instant t0 = Instant.parse("2026-12-04T12:00:00Z");
        podA.create(SessionHeader.builder("mig-s1").createdAt(t0).tenantId("acme").build());
        podA.appendToLeafFenced("mig-s1", 1L, parent ->
                new SessionEntry.MessageEntry("e1", parent, t0.plusSeconds(1), Message.UserMessage.of("from pod A")));

        assertEquals(1, podB.getActiveBranch("mig-s1").size());
        assertEquals("e1", podB.currentLeafId("mig-s1").orElseThrow());

        // Pod B advances epoch to 2; Pod A's stale epoch 1 write is rejected!
        podB.appendToLeafFenced("mig-s1", 2L, parent ->
                new SessionEntry.MessageEntry("e2", parent, t0.plusSeconds(2), Message.AssistantMessage.text("from pod B")));
        assertThrows(StaleSessionWriteException.class, () ->
                podA.appendToLeafFenced("mig-s1", 1L, parent ->
                        new SessionEntry.MessageEntry("e3", parent, t0.plusSeconds(3), Message.UserMessage.of("zombie"))));
    }

    @Test
    void supportsCustomTablePrefixAndIdempotentSchemaAutoInitOnPostgresAndMysql() {
        DataSource pgDs = newPostgresModeDataSource("prefix_pg_" + UUID.randomUUID().toString().replace("-", ""));
        DataSource myDs = newMysqlModeDataSource("prefix_my_" + UUID.randomUUID().toString().replace("-", ""));

        for (DataSource ds : List.of(pgDs, myDs)) {
            JdbcSessionStore first = JdbcSessionStore.builder(ds)
                    .tablePrefix("custom_oh_")
                    .schemaAutoInit(true)
                    .build();
            // Second init on same DataSource must be idempotent (including index creation on MySQL)
            JdbcSessionStore second = JdbcSessionStore.builder(ds)
                    .tablePrefix("custom_oh_")
                    .schemaAutoInit(true)
                    .build();

            first.append("s-pref", new SessionEntry.MessageEntry(
                    "e1", null, Instant.parse("2026-12-04T10:00:00Z"), Message.UserMessage.of("prefixed")));
            assertEquals("e1", second.currentLeafId("s-pref").orElseThrow());
        }

        assertThrows(IllegalArgumentException.class, () ->
                JdbcSessionStore.builder(pgDs).tablePrefix("bad;drop table"));
    }

    @Test
    void roundTripsAllEightSessionEntryTypesAndSubSecondOrdering() {
        DataSource pgDs = newPostgresModeDataSource("all_types_pg_" + UUID.randomUUID().toString().replace("-", ""));
        DataSource myDs = newMysqlModeDataSource("all_types_my_" + UUID.randomUUID().toString().replace("-", ""));

        for (DataSource ds : List.of(pgDs, myDs)) {
            JdbcSessionStore store = JdbcSessionStore.builder(ds).schemaAutoInit(true).build();
            Instant t0 = Instant.parse("2026-12-04T15:00:00Z");

            store.create(SessionHeader.builder("s-all").createdAt(t0).tenantId("t1").build());
            store.create(SessionHeader.builder("s-older").createdAt(t0).tenantId("t1").build());

            Map<String, Object> patchWithNull = new LinkedHashMap<>();
            patchWithNull.put("keep", "yes");
            patchWithNull.put("dropMe", null);

            store.appendToLeaf("s-all", p -> new SessionEntry.SessionInfoEntry("e1", p, t0.plusMillis(10), "All Types", Map.of("v", 1)));
            store.appendToLeaf("s-all", p -> new SessionEntry.MessageEntry("e2", p, t0.plusMillis(20), Message.UserMessage.of("hi")));
            store.appendToLeaf("s-all", p -> new SessionEntry.StatePatchEntry("e3", p, t0.plusMillis(30), "cart", Map.of("dropMe", 1, "a", 2)));
            store.appendToLeaf("s-all", p -> new SessionEntry.StatePatchEntry("e4", p, t0.plusMillis(40), "cart", patchWithNull));
            store.appendToLeaf("s-all", p -> new SessionEntry.ModelChangeEntry("e5", p, t0.plusMillis(50), "openai", "gpt-4o", "high"));
            store.appendToLeaf("s-all", p -> new SessionEntry.ProfileChangeEntry("e5b", p, t0.plusMillis(55), "billing", "triage", "refund", true));
            store.appendToLeaf("s-all", p -> new SessionEntry.CustomEntry("e6", p, t0.plusMillis(60), "audit", Map.of("ok", true), false));
            BranchSnapshot compBase = SessionProjector.computeBaseSnapshot(store.getActiveBranch("s-all"), "e2");
            store.appendToLeaf("s-all", p -> new SessionEntry.CompactionEntry("e7", p, t0.plusMillis(70), "Summary", "e2", 100, Map.of(), compBase));
            store.appendToLeaf("s-all", p -> new SessionEntry.ApprovalGrantEntry("e8", p, t0.plusMillis(80), "refund_order", "fp-abc", false));
            store.appendToLeaf("s-all", p -> new SessionEntry.PendingApprovalEntry(
                    "e9", p, t0.plusMillis(250), "appr-99", "run-99", 1, 2,
                    SessionEntry.PendingApprovalEntry.STATUS_PENDING, "e2",
                    "tc-1", "refund_order", "{\"amount\":42}", "Verify refund",
                    List.of(new ContentBlock.ToolCallBlock("tc-2", "notify", "{}")),
                    List.of(new ContentBlock.ToolResultBlock("tc-0", "read_order", List.of(new ContentBlock.TextBlock("ok")), false)),
                    Map.of("tc-0", Map.of("ms", 12)),
                    Map.of(),
                    "gpt-4o", "openai", "fp-abc", Map.of("k", "v")));

            List<SessionEntry> branch = store.getActiveBranch("s-all");
            assertEquals(10, branch.size());
            SessionProjection projection = SessionProjector.project(branch);
            assertEquals("All Types", projection.title());
            assertEquals("billing", projection.activeProfileId());
            assertEquals("billing", store.loadHead("s-all").orElseThrow().snapshot().activeProfileId());
            assertEquals(Map.of("a", 2, "keep", "yes"), projection.state().get("cart"));
            assertTrue(projection.approvedToolsByPolicy().get("fp-abc").contains("refund_order"));
            SessionEntry.PendingApprovalEntry pa = projection.activePendingApproval().orElseThrow();
            assertEquals("appr-99", pa.approvalId());
            assertEquals(1, pa.remainingToolCalls().size());
            assertEquals(1, pa.completedResults().size());

            // Sub-second timestamp ordering: s-all (+250ms) must appear before s-older (t0)
            List<SessionSummary> listed = store.list(SessionQuery.builder().tenantId("t1").build());
            assertEquals(List.of("s-all", "s-older"), listed.stream().map(SessionSummary::id).toList());
            assertEquals(t0.plusMillis(250), listed.get(0).updatedAt());
        }
    }

    @Test
    void concurrentAutoCreateOnBrandNewSessionMaintainsLinearChain() throws Exception {
        DataSource ds = newPostgresModeDataSource("auto_race_" + UUID.randomUUID().toString().replace("-", ""));
        JdbcSessionStore store = JdbcSessionStore.builder(ds).schemaAutoInit(true).build();

        String sid = "brand-new-concurrent";
        int workers = 12;
        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService exec = HuskyExecutors.newVirtualOrCachedExecutor();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                final int idx = i;
                futures.add(exec.submit(() -> {
                    try {
                        gate.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    store.appendToLeaf(sid, parent -> new SessionEntry.StatePatchEntry(
                            "p-" + idx, parent, Instant.now(), "race", Map.of("k" + idx, idx)));
                }));
            }
            gate.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            HuskyExecutors.close(exec);
        }

        assertEquals(workers, store.getAllEntries(sid).size());
        assertEquals(workers, store.getActiveBranch(sid).size());
    }
}
