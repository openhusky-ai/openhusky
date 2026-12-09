package dev.openhusky.session.jdbc;

import dev.openhusky.ai.model.Message;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionSummary;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SqlDialectSpiTest {

    @Test
    void serviceLoaderDiscoversCustomDialectByPriorityAndExecutesSql2008Pagination() {
        JdbcDataSource ds = new JdbcDataSource();
        String dbName = "spi_session_" + UUID.randomUUID().toString().replace("-", "");
        ds.setURL("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        // 1. Default H2 detection (no marker) resolves built-in H2 dialect
        assertEquals(JdbcDialect.H2, SqlDialect.detect(ds));
        assertEquals(JdbcDialect.POSTGRESQL, SqlDialect.findByName("postgresql").orElseThrow());
        assertEquals("custom-sql2008", SqlDialect.findByName("custom-sql2008").orElseThrow().name());

        TestSpiSqlDialect spiDialect = new TestSpiSqlDialect();
        assertEquals("custom-sql2008", spiDialect.name());
        assertTrue(spiDialect.isDuplicateKeyException(new SQLException("custom dup", "99999", 99999)));

        // Verify ServiceLoader discovery via JDBC URL parameter match
        JdbcDataSource urlMatchedDs = new JdbcDataSource();
        urlMatchedDs.setURL("jdbc:h2:mem:openhusky_spi_test=1_" + dbName + ";DB_CLOSE_DELAY=-1");
        urlMatchedDs.setUser("sa");
        urlMatchedDs.setPassword("");

        SqlDialect detected = SqlDialect.detect(urlMatchedDs);
        assertInstanceOf(TestSpiSqlDialect.class, detected);

        JdbcSessionStore store = JdbcSessionStore.builder(urlMatchedDs)
                .schemaAutoInit(true)
                .build();
        assertNull(store.dialect(), "Custom SPI dialect returns null from legacy dialect()");
        assertInstanceOf(TestSpiSqlDialect.class, store.sqlDialect());

        // Create 3 sessions and verify SQL:2008 OFFSET ? ROWS FETCH NEXT ? ROWS ONLY ordering (offset=1, limit=1)
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");
        for (int i = 1; i <= 3; i++) {
            final int idx = i;
            String sid = "s-" + idx;
            store.create(new SessionHeader(
                    SessionHeader.CURRENT_FORMAT_VERSION, sid, t0.plusSeconds(idx),
                    "t1", "u1", null, null, null, null, Map.of()));
            store.appendToLeaf(sid, p -> new SessionEntry.MessageEntry(
                    "m-" + idx, p, t0.plusSeconds(idx * 10L), Message.UserMessage.of("msg " + idx)));
        }
        // Append pending approval to test FETCH FIRST 1 ROWS ONLY lookup
        store.appendToLeaf("s-2", p -> new SessionEntry.PendingApprovalEntry(
                "pa-1", p, t0.plusSeconds(100), "appr-spi-1", "run-1", 1, 1,
                SessionEntry.PendingApprovalEntry.STATUS_PENDING, p,
                "tc-1", "write", "{}", "confirm", List.of(), List.of(), Map.of(), Map.of(),
                "m", "p", "fp", Map.of()));

        List<SessionSummary> page = store.list(SessionQuery.builder().tenantId("t1").offset(1).limit(1).build());
        assertEquals(1, page.size());
        // s-3 (30s), s-2 (100s because updated at 100s), s-1 (10s) -> desc order: s-2, s-3, s-1 -> offset 1 is s-3
        assertEquals("s-3", page.get(0).id());
        assertEquals("s-2", store.findSessionIdByApprovalId("appr-spi-1").orElseThrow());

        // Legacy JdbcDialect API remains 100% source & binary compatible
        JdbcSessionStore legacyStore = JdbcSessionStore.builder(ds)
                .dialect(JdbcDialect.H2)
                .schemaAutoInit(true)
                .build();
        assertEquals(JdbcDialect.H2, legacyStore.dialect());
        assertEquals(JdbcDialect.H2, legacyStore.sqlDialect());
    }
}
