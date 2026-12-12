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
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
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
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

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
        try (InputStream is = getClass().getResourceAsStream("/META-INF/openhusky/sql/generic/V1__openhusky_session.sql")) {
            assertNotNull(is, "generic/V1__openhusky_session.sql resource must exist");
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

    @Test
    void advanceFencingEpochSurvivesStoreRecreationWithoutPhantomRowsAndRejectsStaleTokens() {
        DataSource ds = newPostgresModeDataSource("restart_fencing_" + UUID.randomUUID().toString().replace("-", ""));
        String sid = "restart-session";
        Instant t0 = Instant.parse("2026-12-10T10:00:00Z");

        // First process / store instance
        JdbcSessionStore store1 = JdbcSessionStore.builder(ds).schemaAutoInit(true).build();

        // Advance before row exists -> strictly monotonic without inserting phantom row
        long ep1 = store1.advanceFencingEpoch(sid, 0L);
        assertEquals(1L, ep1);
        assertTrue(store1.getHeader(sid).isEmpty(), "advanceFencingEpoch must never insert a phantom session row");

        long ep2 = store1.advanceFencingEpoch(sid, 0L);
        assertEquals(2L, ep2);
        assertTrue(store1.getHeader(sid).isEmpty());

        // Stale epoch 1 rejected even though no row exists yet!
        assertThrows(StaleSessionWriteException.class, () ->
                store1.appendToLeafFenced(sid, 1L, parent ->
                        new SessionEntry.MessageEntry("e-stale-0", parent, t0, Message.UserMessage.of("stale"))));
        assertTrue(store1.getHeader(sid).isEmpty());

        // Epoch 2 succeeds and persists fencing_epoch=2
        store1.appendToLeafFenced(sid, ep2, parent ->
                new SessionEntry.MessageEntry("e1", parent, t0.plusSeconds(1), Message.UserMessage.of("turn-1")));
        assertEquals(2L, store1.loadHead(sid).orElseThrow().fencingEpoch());

        // Simulate JVM restart: brand-new JdbcSessionStore instance against same DataSource
        JdbcSessionStore store2 = JdbcSessionStore.builder(ds).schemaAutoInit(false).build();
        long epAfterRestart = store2.advanceFencingEpoch(sid, 0L);
        assertEquals(3L, epAfterRestart, "Recreated store must advance past persisted epoch 2");

        // First write after restart succeeds
        store2.appendToLeafFenced(sid, epAfterRestart, parent ->
                new SessionEntry.MessageEntry("e2", parent, t0.plusSeconds(2), Message.AssistantMessage.text("turn-2")));
        assertEquals("e2", store2.currentLeafId(sid).orElseThrow());

        // Stale token from before restart fails
        assertThrows(StaleSessionWriteException.class, () ->
                store1.appendToLeafFenced(sid, ep2, parent ->
                        new SessionEntry.MessageEntry("e-zombie", parent, t0.plusSeconds(3), Message.UserMessage.of("zombie"))));

        // Delete clears pending state and allows fresh restart
        assertTrue(store2.delete(sid));
        assertEquals(1L, store2.advanceFencingEpoch(sid, 0L));
    }

    @Test
    void fencingGuardRejectsStaleWritesEvenWhenSessionRowDoesNotExist() {
        DataSource ds = newPostgresModeDataSource("guard_fencing_" + UUID.randomUUID().toString().replace("-", ""));
        AtomicLong authoritativeLeaseEpoch = new AtomicLong(2L);
        JdbcSessionStore store = JdbcSessionStore.builder(ds)
                .schemaAutoInit(true)
                .fencingGuard((conn, sessionId) -> authoritativeLeaseEpoch.get())
                .build();

        String sid = "guarded-new-session";
        Instant t0 = Instant.parse("2026-12-10T11:00:00Z");

        // Stale epoch 1 rejected before row creation -> zero phantom rows
        assertThrows(StaleSessionWriteException.class, () ->
                store.appendToLeafFenced(sid, 1L, parent ->
                        new SessionEntry.MessageEntry("e-stale", parent, t0, Message.UserMessage.of("stale"))));
        assertTrue(store.getHeader(sid).isEmpty());

        // Authoritative epoch 2 succeeds
        store.appendToLeafFenced(sid, 2L, parent ->
                new SessionEntry.MessageEntry("e1", parent, t0.plusSeconds(1), Message.UserMessage.of("ok")));
        assertEquals(2L, store.loadHead(sid).orElseThrow().fencingEpoch());

        // create() seeds fencing_epoch from fencingGuard
        authoritativeLeaseEpoch.set(7L);
        store.create(SessionHeader.defaults("guarded-created"));
        assertEquals(7L, store.loadHead("guarded-created").orElseThrow().fencingEpoch());
    }

    @Test
    void appendToLeafFencedInTransactionHonorsCallerRollbackAndFencingGuard() throws Exception {
        DataSource ds = newPostgresModeDataSource("tx_fenced_" + UUID.randomUUID().toString().replace("-", ""));
        AtomicLong authoritativeEpoch = new AtomicLong(3L);
        JdbcSessionStore store = JdbcSessionStore.builder(ds)
                .schemaAutoInit(true)
                .fencingGuard((conn, sessionId) -> authoritativeEpoch.get())
                .build();

        String sid = "tx-atomic-session";
        Instant t0 = Instant.parse("2026-12-12T10:00:00Z");

        // 1. Caller-managed rollback leaves zero entries and zero session rows
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            SessionEntry appended = store.appendToLeafFencedInTransaction(conn, sid, 3L, parent ->
                    new SessionEntry.StatePatchEntry("sp-rolled-back", parent, t0, "cart",
                            Map.of("items", 1), "turn-1", "turn-1:asst-1:call_0"));
            assertEquals("sp-rolled-back", appended.id());
            conn.rollback();
            conn.setAutoCommit(true);
        }
        assertTrue(store.getHeader(sid).isEmpty(), "Rolled-back transaction must leave no session row");
        assertTrue(store.getAllEntries(sid).isEmpty(), "Rolled-back transaction must leave no entries");

        // 2. Caller-managed commit persists multiple chained entries atomically
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            SessionEntry first = store.appendToLeafFencedInTransaction(conn, sid, 3L, parent ->
                    new SessionEntry.StatePatchEntry("sp-1", parent, t0.plusSeconds(1), "cart",
                            Map.of("items", 2), "turn-1", "turn-1:asst-1:call_0"));
            SessionEntry second = store.appendToLeafFencedInTransaction(conn, sid, 3L, parent -> {
                assertEquals("sp-1", parent);
                return new SessionEntry.ProfileChangeEntry("pc-1", parent, t0.plusSeconds(2),
                        "billing", null, "handoff", true);
            });
            assertEquals("pc-1", second.id());
            conn.commit();
            conn.setAutoCommit(true);
        }
        assertEquals("pc-1", store.currentLeafId(sid).orElseThrow());
        assertEquals(2, store.getActiveBranch(sid).size());
        SessionEntry.StatePatchEntry persistedPatch = (SessionEntry.StatePatchEntry) store.getActiveBranch(sid).get(0);
        assertEquals("turn-1", persistedPatch.turnId());
        assertEquals("turn-1:asst-1:call_0", persistedPatch.invocationId());
        assertEquals("billing", store.loadHead(sid).orElseThrow().snapshot().activeProfileId());

        // 3. Stale fencing epoch rejected inside caller-managed TX without mutating session
        authoritativeEpoch.set(4L);
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            assertThrows(StaleSessionWriteException.class, () ->
                    store.appendToLeafFencedInTransaction(conn, sid, 3L, parent ->
                            new SessionEntry.StatePatchEntry("sp-stale", parent, t0.plusSeconds(3), "cart",
                                    Map.of("items", 99), "turn-1", "turn-1:asst-1:call_1")));
            conn.rollback();
            conn.setAutoCommit(true);
        }
        assertEquals("pc-1", store.currentLeafId(sid).orElseThrow());
        assertEquals(2, store.getActiveBranch(sid).size());
    }

    @Test
    void schemaAutoInitEmitsUtf8mb4BinCollationForMysqlDialect() {
        DataSource rawDs = newMysqlModeDataSource("mysql_collation_" + UUID.randomUUID().toString().replace("-", ""));
        List<String> executedDdl = new ArrayList<>();
        DataSource capturingDs = captureStatementsDataSource(rawDs, executedDdl);

        JdbcSessionStore store = JdbcSessionStore.builder(capturingDs)
                .dialect(JdbcDialect.MYSQL)
                .schemaAutoInit(true)
                .build();
        assertEquals(JdbcDialect.MYSQL, store.dialect());

        List<String> createTables = executedDdl.stream()
                .filter(sql -> sql.toUpperCase().startsWith("CREATE TABLE"))
                .toList();
        assertEquals(2, createTables.size());
        for (String ddl : createTables) {
            assertTrue(ddl.contains("COLLATE=utf8mb4_bin"), "Expected COLLATE=utf8mb4_bin in DDL: " + ddl);
            assertFalse(ddl.contains("utf8mb4_unicode_ci"), "Must not emit utf8mb4_unicode_ci: " + ddl);
        }
    }

    private static DataSource captureStatementsDataSource(DataSource delegate, List<String> executedSql) {
        return new DataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                return wrapConnection(delegate.getConnection(), executedSql);
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                return wrapConnection(delegate.getConnection(username, password), executedSql);
            }

            @Override public PrintWriter getLogWriter() throws SQLException { return delegate.getLogWriter(); }
            @Override public void setLogWriter(PrintWriter out) throws SQLException { delegate.setLogWriter(out); }
            @Override public void setLoginTimeout(int seconds) throws SQLException { delegate.setLoginTimeout(seconds); }
            @Override public int getLoginTimeout() throws SQLException { return delegate.getLoginTimeout(); }
            @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { return delegate.getParentLogger(); }
            @Override public <T> T unwrap(Class<T> iface) throws SQLException { return delegate.unwrap(iface); }
            @Override public boolean isWrapperFor(Class<?> iface) throws SQLException { return delegate.isWrapperFor(iface); }
        };
    }

    private static Connection wrapConnection(Connection delegate, List<String> executedSql) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    try {
                        Object res = method.invoke(delegate, args);
                        if ("createStatement".equals(method.getName()) && res instanceof Statement st) {
                            return wrapStatement(st, executedSql);
                        }
                        return res;
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                });
    }

    private static Statement wrapStatement(Statement delegate, List<String> executedSql) {
        return (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[]{Statement.class},
                (proxy, method, args) -> {
                    if ("execute".equals(method.getName()) && args != null && args.length > 0 && args[0] instanceof String sql) {
                        executedSql.add(sql);
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                });
    }
}
