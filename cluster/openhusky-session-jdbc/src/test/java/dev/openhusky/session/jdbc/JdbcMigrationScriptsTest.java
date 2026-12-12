package dev.openhusky.session.jdbc;

import dev.openhusky.ai.model.Message;
import dev.openhusky.session.ActiveSessionWindow;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionSummary;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class JdbcMigrationScriptsTest {

    @Test
    void genericMigrationScriptExecutesOnH2PostgresModeWithSchemaAutoInitFalse() throws Exception {
        assertNull(
                JdbcMigrationScriptsTest.class.getClassLoader()
                        .getResource("META-INF/openhusky/sql/V1__openhusky_session.sql"),
                "Root META-INF/openhusky/sql/V1__openhusky_session.sql must not exist; use generic/ sibling directory");
        DataSource ds = JdbcSessionStoreTest.newPostgresModeDataSource(
                "mig_generic_" + UUID.randomUUID().toString().replace("-", ""));
        executeSqlScript(ds, "META-INF/openhusky/sql/generic/V1__openhusky_session.sql");
        verifySessionStoreCrud(ds, JdbcDialect.POSTGRESQL);
    }

    @Test
    void postgresqlMigrationScriptExecutesOnH2PostgresModeWithSchemaAutoInitFalse() throws Exception {
        DataSource ds = JdbcSessionStoreTest.newPostgresModeDataSource(
                "mig_pg_" + UUID.randomUUID().toString().replace("-", ""));
        executeSqlScript(ds, "META-INF/openhusky/sql/postgresql/V1__openhusky_session.sql");
        verifySessionStoreCrud(ds, JdbcDialect.POSTGRESQL);
    }

    @Test
    void mysqlMigrationScriptExecutesOnH2MysqlModeWithSchemaAutoInitFalse() throws Exception {
        String resourcePath = "META-INF/openhusky/sql/mysql/V1__openhusky_session.sql";
        try (InputStream in = JdbcMigrationScriptsTest.class.getClassLoader().getResourceAsStream(resourcePath)) {
            assertNotNull(in, "Missing SQL script resource: " + resourcePath);
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(sql.contains("COLLATE=utf8mb4_bin"), "MySQL session DDL must use COLLATE=utf8mb4_bin");
            assertFalse(sql.contains("utf8mb4_unicode_ci"), "MySQL session DDL must not use utf8mb4_unicode_ci");
        }
        DataSource ds = JdbcSessionStoreTest.newMysqlModeDataSource(
                "mig_mysql_" + UUID.randomUUID().toString().replace("-", ""));
        executeSqlScript(ds, resourcePath);
        verifySessionStoreCrud(ds, JdbcDialect.MYSQL);
    }

    private static void verifySessionStoreCrud(DataSource ds, JdbcDialect expectedDialect) {
        JdbcSessionStore store = JdbcSessionStore.builder(ds)
                .schemaAutoInit(false)
                .build();
        assertEquals(expectedDialect, store.dialect());

        Instant t0 = Instant.parse("2026-02-01T00:00:00Z");
        store.create(new SessionHeader(
                SessionHeader.CURRENT_FORMAT_VERSION, "mig-s1", t0,
                "t1", "u1", "agent-a", "key-1", null, null, Map.of("env", "prod")));

        SessionEntry e1 = store.appendToLeafIfMatch("mig-s1", null,
                parent -> new SessionEntry.MessageEntry("e1", parent, t0.plusMillis(10), Message.UserMessage.of("hello")));
        SessionEntry e2 = store.appendToLeafFenced("mig-s1", 1L,
                parent -> new SessionEntry.PendingApprovalEntry(
                        "e2", parent, t0.plusMillis(20), "appr-mig-1", "run-1", 1, 1,
                        SessionEntry.PendingApprovalEntry.STATUS_PENDING, "e1",
                        "tc-1", "write", "{}", "reason", List.of(), List.of(), Map.of(), Map.of(),
                        "m", "p", "fp", Map.of()));
        assertEquals("e1", e2.parentId());
        assertEquals("e2", store.currentLeafId("mig-s1").orElseThrow());

        ActiveSessionWindow window = store.loadActiveWindow("mig-s1").orElseThrow();
        assertEquals(2, window.entries().size());
        assertEquals("mig-s1", store.findSessionIdByApprovalId("appr-mig-1").orElseThrow());

        String forkedId = store.fork("mig-s1", e1.id(), "mig-s1-fork");
        assertEquals(1, store.getActiveBranch(forkedId).size());

        List<SessionSummary> list = store.list(SessionQuery.builder()
                .tenantId("t1")
                .includeForkedChildren(false)
                .build());
        assertEquals(1, list.size());
        assertEquals(2, store.list(SessionQuery.builder()
                .tenantId("t1")
                .includeForkedChildren(true)
                .build()).size());
        assertTrue(store.delete("mig-s1"));
        assertTrue(store.delete(forkedId));
    }

    static void executeSqlScript(DataSource ds, String resourcePath) throws Exception {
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
