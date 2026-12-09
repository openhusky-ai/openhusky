package dev.openhusky.session.sqlite;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionFormatException;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionStoreContractTest;
import dev.openhusky.session.SessionSummary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class SqliteSessionStoreTest extends SessionStoreContractTest {

    @Override
    protected SessionStore createStore(Path tempDir) {
        return SqliteSessionStore.open(tempDir.resolve("sessions.db"));
    }

    @Test
    void persistsAcrossReopenAndConfiguresWalMode(@TempDir Path tempDir) throws Exception {
        Path dbPath = tempDir.resolve("wal-sessions.db");
        Instant t0 = Instant.parse("2026-11-28T11:00:00Z");

        try (SqliteSessionStore store1 = SqliteSessionStore.open(dbPath)) {
            store1.create(SessionHeader.builder("s-wal").createdAt(t0).tenantId("t1").build());
            store1.append("s-wal", new SessionEntry.MessageEntry("e1", null, t0.plusSeconds(1), Message.UserMessage.of("hello")));
            store1.append("s-wal", new SessionEntry.StatePatchEntry("e2", "e1", t0.plusSeconds(2), "cart", Map.of("qty", 4)));
            store1.append("s-wal", new SessionEntry.MessageEntry("e3", "e2", t0.plusSeconds(3), Message.AssistantMessage.text("discarded")));
            store1.setLeaf("s-wal", "e2");
        }

        // Verify WAL journal mode and user_version=1 directly on SQLite
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("PRAGMA journal_mode")) {
                assertTrue(rs.next());
                assertEquals("wal", rs.getString(1).toLowerCase());
            }
            try (ResultSet rs = st.executeQuery("PRAGMA user_version")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
        }

        try (SqliteSessionStore store2 = SqliteSessionStore.open(dbPath)) {
            assertEquals("e2", store2.currentLeafId("s-wal").orElseThrow());
            assertEquals(3, store2.getAllEntries("s-wal").size());
            SessionProjection projection = SessionProjector.project(store2.getActiveBranch("s-wal"));
            assertEquals(1, projection.messages().size());
            assertEquals(Map.of("qty", 4), projection.state().get("cart"));
        }
    }

    @Test
    void fts5SupportsChineseAndEnglishFullTextSearch(@TempDir Path tempDir) {
        Path dbPath = tempDir.resolve("fts-sessions.db");
        Instant t0 = Instant.parse("2026-11-28T11:10:00Z");

        try (SqliteSessionStore store = SqliteSessionStore.open(dbPath)) {
            store.create(SessionHeader.builder("s-zh").createdAt(t0).tenantId("shop").build());
            store.append("s-zh", new SessionEntry.MessageEntry(
                    "e1", null, t0.plusSeconds(1),
                    Message.UserMessage.of("帮我推荐一双500元以内的轻量慢跑鞋")));

            store.create(SessionHeader.builder("s-en").createdAt(t0.plusSeconds(2)).tenantId("shop").build());
            store.append("s-en", new SessionEntry.MessageEntry(
                    "e2", null, t0.plusSeconds(3),
                    Message.UserMessage.of("Need telemetry diagnostics for GPU cluster")));

            List<SessionSummary> zhHits = store.list(SessionQuery.builder().tenantId("shop").textQuery("慢跑鞋").build());
            assertEquals(List.of("s-zh"), zhHits.stream().map(SessionSummary::id).toList());

            List<SessionSummary> enHits = store.list(SessionQuery.builder().tenantId("shop").textQuery("telemetry").build());
            assertEquals(List.of("s-en"), enHits.stream().map(SessionSummary::id).toList());

            // Punctuation-only queries must not trigger FTS5 syntax errors
            assertTrue(store.list(SessionQuery.builder().tenantId("shop").textQuery("---").build()).isEmpty());
            assertTrue(store.list(SessionQuery.builder().tenantId("shop").textQuery("\"\"").build()).isEmpty());
        }
    }

    @Test
    void ordersWholeSecondAndSubSecondTimestampsChronologically(@TempDir Path tempDir) {
        Path dbPath = tempDir.resolve("timestamps.db");
        Instant wholeSecond = Instant.parse("2026-11-28T11:00:00Z");
        Instant subSecondLater = wholeSecond.plusMillis(250);

        try (SqliteSessionStore store = SqliteSessionStore.open(dbPath)) {
            store.create(SessionHeader.builder("s-whole").createdAt(wholeSecond).tenantId("t1").build());
            store.create(SessionHeader.builder("s-sub").createdAt(wholeSecond).tenantId("t1").build());
            // Appending at +250ms MUST advance updated_at beyond wholeSecond and sort s-sub before s-whole
            store.append("s-sub", new SessionEntry.MessageEntry(
                    "e1", null, subSecondLater, Message.UserMessage.of("sub-second update")));

            List<SessionSummary> listed = store.list(SessionQuery.builder().tenantId("t1").build());
            assertEquals(List.of("s-sub", "s-whole"), listed.stream().map(SessionSummary::id).toList());
            assertEquals(subSecondLater, listed.get(0).updatedAt());
        }
    }

    @Test
    void rejectsUnsupportedFutureUserVersion(@TempDir Path tempDir) throws Exception {
        Path dbPath = tempDir.resolve("future.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement st = conn.createStatement()) {
            st.execute("PRAGMA user_version = 99");
        }

        assertThrows(SessionFormatException.class, () -> SqliteSessionStore.open(dbPath));
    }

    @Test
    void integratesWithExternalDataSourceAndVirtualThreads(@TempDir Path tempDir) throws Exception {
        Path dbPath = tempDir.resolve("external-ds.db");
        SQLiteDataSource externalDs = new SQLiteDataSource();
        externalDs.setUrl("jdbc:sqlite:" + dbPath);

        try (SqliteSessionStore store = SqliteSessionStore.fromDataSource(externalDs)) {
            ExecutorService executor = HuskyExecutors.newVirtualOrCachedExecutor();
            try {
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < 10; i++) {
                    final String sid = "ds-session-" + i;
                    futures.add(executor.submit(() -> {
                        store.append(sid, new SessionEntry.MessageEntry(
                                "e1", null, Instant.now(), Message.UserMessage.of("hello " + sid)));
                        store.append(sid, new SessionEntry.MessageEntry(
                                "e2", "e1", Instant.now(), Message.AssistantMessage.text("world " + sid)));
                    }));
                }
                for (Future<?> f : futures) {
                    f.get();
                }
            } finally {
                HuskyExecutors.close(executor);
            }

            assertEquals(10, store.list(SessionQuery.all()).size());
            assertTrue(store.delete("ds-session-0"));
            assertEquals(9, store.list(SessionQuery.all()).size());
        }
    }

    @Test
    void persistsAndReloadsProfileChangeAndActiveWindowWithZeroDdlChanges(@TempDir Path tempDir) {
        Path dbPath = tempDir.resolve("profile-sessions.db");
        Instant t0 = Instant.parse("2026-12-09T11:00:00Z");

        try (SqliteSessionStore store = SqliteSessionStore.open(dbPath)) {
            store.create(SessionHeader.builder("s-prof").createdAt(t0).tenantId("t1").build());
            store.appendToLeaf("s-prof", p -> new SessionEntry.MessageEntry("m1", p, t0.plusSeconds(1), Message.UserMessage.of("hi")));
            store.appendToLeaf("s-prof", p -> new SessionEntry.ProfileChangeEntry("pc1", p, t0.plusSeconds(2), "billing", "triage", "refund", true));
            store.appendToLeaf("s-prof", p -> new SessionEntry.MessageEntry("m2", p, t0.plusSeconds(3), Message.UserMessage.of("invoice")));
            var base = SessionProjector.computeBaseSnapshot(store.getActiveBranch("s-prof"), "m2");
            store.appendToLeaf("s-prof", p -> new SessionEntry.CompactionEntry("c1", p, t0.plusSeconds(4), "sum", "m2", 100, Map.of(), base));

            var head = store.loadHead("s-prof").orElseThrow();
            assertEquals("billing", head.snapshot().activeProfileId());
            var window = store.loadActiveWindow("s-prof").orElseThrow();
            assertEquals("billing", SessionProjector.project(window.entries()).activeProfileId());
            assertEquals(List.of("s-prof"), store.list(SessionQuery.builder().tenantId("t1").textQuery("billing").build())
                    .stream().map(SessionSummary::id).toList());
        }
    }
}
