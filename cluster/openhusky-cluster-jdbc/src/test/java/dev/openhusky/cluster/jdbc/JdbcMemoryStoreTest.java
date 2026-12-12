package dev.openhusky.cluster.jdbc;

import dev.openhusky.core.memory.InMemoryMemoryStore;
import dev.openhusky.core.memory.MemoryPutRequest;
import dev.openhusky.core.memory.MemoryQuery;
import dev.openhusky.core.memory.MemoryRecord;
import dev.openhusky.core.memory.MemoryScope;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class JdbcMemoryStoreTest {

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        MutableClock(Instant initial) { this.current = new AtomicReference<>(initial); }
        void advance(Duration d) { current.updateAndGet(t -> t.plus(d)); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current.get(); }
    }

    @ParameterizedTest
    @EnumSource(value = JdbcDialect.class, names = {"POSTGRESQL", "MYSQL", "H2"})
    void multiPodUpsertSearchParityExactTagMatchAndGdprDelete(JdbcDialect dialect) {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(
                dialect, "mem_" + dialect.name() + "_" + UUID.randomUUID().toString().replace("-", ""));
        MutableClock clock = new MutableClock(Instant.parse("2026-06-01T10:00:00Z"));

        JdbcMemoryStore podA = JdbcMemoryStore.builder(ds).schemaAutoInit(true).clock(clock).build();
        JdbcMemoryStore podB = JdbcMemoryStore.builder(ds).schemaAutoInit(false).clock(clock).build();
        InMemoryMemoryStore inMem = InMemoryMemoryStore.builder().clock(clock).build();

        MemoryScope s1 = MemoryScope.forPrincipal(Principal.of("u1", "t1"), "agent-1", "default");
        MemoryScope s1Ns2 = MemoryScope.forPrincipal(Principal.of("u1", "t1"), "agent-2", "notes");
        MemoryScope s2 = MemoryScope.forPrincipal(Principal.of("u2", "t1"), "agent-1", "default");

        MemoryPutRequest r1 = MemoryPutRequest.builder("pref.coffee", "用户喜欢美式咖啡")
                .tags(List.of("drink", "ai"))
                .meta("source", "chat")
                .build();
        MemoryPutRequest r2 = MemoryPutRequest.builder("pref.tea", "用户喜欢乌龙茶")
                .tags(List.of("drink", "agentic-ai"))
                .build();
        MemoryPutRequest r3 = MemoryPutRequest.builder("ai", "Likes concise answers")
                .tags(List.of("style"))
                .build();
        MemoryPutRequest r4 = MemoryPutRequest.builder("temp.note", "Ephemeral reminder")
                .expiresAt(clock.instant().plusSeconds(60))
                .build();

        MemoryRecord first = podA.upsert(s1, r1);
        inMem.upsert(s1, r1);
        clock.advance(Duration.ofSeconds(5));
        podA.upsert(s1, r2);
        inMem.upsert(s1, r2);
        clock.advance(Duration.ofSeconds(5));
        podB.upsert(s1, r3);
        inMem.upsert(s1, r3);
        clock.advance(Duration.ofSeconds(5));
        podA.upsert(s1, r4);
        inMem.upsert(s1, r4);
        podA.upsert(s1Ns2, MemoryPutRequest.builder("ns2", "other agent memory").build());
        podA.upsert(s2, MemoryPutRequest.builder("pref.coffee", "other user").build());

        // Key upsert on Pod B preserves id & createdAt
        clock.advance(Duration.ofSeconds(5));
        MemoryPutRequest r1Updated = MemoryPutRequest.builder("pref.coffee", "用户喜欢美式咖啡和拿铁")
                .tags(List.of("drink", "ai"))
                .build();
        MemoryRecord updated = podB.upsert(s1, r1Updated);
        inMem.upsert(s1, r1Updated);
        assertEquals(first.id(), updated.id());
        assertEquals(first.createdAt(), updated.createdAt());

        // Exact |tag| filtering: tag "ai" must NOT match "agentic-ai"
        List<MemoryRecord> aiTagged = podB.search(s1, MemoryQuery.builder().tag("ai").build());
        assertEquals(1, aiTagged.size());
        assertEquals("pref.coffee", aiTagged.get(0).key());

        // Search ranking parity between JdbcMemoryStore and InMemoryMemoryStore
        MemoryQuery cjkQuery = MemoryQuery.builder().query("喜欢 咖啡").now(clock.instant()).build();
        List<String> jdbcKeys = podB.search(s1, cjkQuery).stream().map(MemoryRecord::key).toList();
        List<String> memKeys = inMem.search(s1, cjkQuery).stream().map(MemoryRecord::key).toList();
        assertEquals(memKeys, jdbcKeys);
        assertEquals("pref.coffee", jdbcKeys.get(0));

        // Expiry + purge
        clock.advance(Duration.ofSeconds(120));
        assertTrue(podB.getByKey(s1, "temp.note").isEmpty());
        assertEquals(1, podB.deleteExpired(clock.instant()));

        // Delete single record by key
        assertTrue(podB.delete(s1, "ai"));
        assertTrue(podA.getByKey(s1, "ai").isEmpty());

        // GDPR deleteByPrincipal removes across all agents/namespaces of (t1, u1) without touching u2
        assertEquals(3, podB.deleteByPrincipal("t1", "u1"));
        assertTrue(podB.list(s1, 10).isEmpty());
        assertTrue(podB.list(s1Ns2, 10).isEmpty());
        assertEquals(1, podB.list(s2, 10).size());
    }

    @Test
    void concurrentUpsertRaceOnSameKeyConvergesToSingleStableRecord() throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(
                JdbcDialect.POSTGRESQL, "mem_race_" + UUID.randomUUID().toString().replace("-", ""));
        JdbcMemoryStore store = JdbcMemoryStore.builder(ds).schemaAutoInit(true).build();
        MemoryScope scope = MemoryScope.forPrincipal(Principal.of("u1", "t1"));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<MemoryRecord>> tasks = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                int idx = i;
                tasks.add(() -> store.upsert(scope, MemoryPutRequest.builder("shared.key", "val-" + idx).build()));
            }
            List<Future<MemoryRecord>> futures = pool.invokeAll(tasks);
            String expectedId = futures.get(0).get().id();
            for (Future<MemoryRecord> f : futures) {
                assertEquals(expectedId, f.get().id());
            }
            assertEquals(1, store.list(scope, 10).size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void readSideScopeAndKeyGuardsRejectCrossCaseTenantDataOnCaseInsensitiveDatabase() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:mem_ci_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;IGNORECASE=TRUE;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        JdbcMemoryStore store = JdbcMemoryStore.builder(ds).schemaAutoInit(true).build();
        MemoryScope upperTenant = MemoryScope.forPrincipal(Principal.of("Alice", "Acme"), "agent-1", "default");
        MemoryScope lowerTenant = MemoryScope.forPrincipal(Principal.of("Alice", "acme"), "agent-1", "default");

        MemoryRecord stored = store.upsert(upperTenant,
                MemoryPutRequest.builder("secret.key", "confidential alpha").tag("vip").build());

        // Exact-case owner can read via every path
        assertTrue(store.get(upperTenant, stored.id()).isPresent());
        assertTrue(store.getByKey(upperTenant, "secret.key").isPresent());
        assertEquals(1, store.list(upperTenant, 10).size());
        assertEquals(1, store.search(upperTenant, MemoryQuery.builder().query("confidential").build()).size());

        // Different-case tenant MUST NOT see upperTenant's data on any read path
        assertTrue(store.get(lowerTenant, stored.id()).isEmpty());
        assertTrue(store.getByKey(lowerTenant, "secret.key").isEmpty());
        assertTrue(store.list(lowerTenant, 10).isEmpty());
        assertTrue(store.search(lowerTenant, MemoryQuery.builder().query("confidential").build()).isEmpty());

        // Same-scope wrong-case key/id MUST also be rejected
        assertTrue(store.getByKey(upperTenant, "SECRET.KEY").isEmpty());
        assertTrue(store.get(upperTenant, stored.id().toUpperCase()).isEmpty());
    }
}
