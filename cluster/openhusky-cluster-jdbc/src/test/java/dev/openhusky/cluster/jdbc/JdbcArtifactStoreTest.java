package dev.openhusky.cluster.jdbc;

import dev.openhusky.core.artifact.ArtifactException;
import dev.openhusky.core.artifact.ArtifactListQuery;
import dev.openhusky.core.artifact.ArtifactMetadata;
import dev.openhusky.core.artifact.ArtifactPutRequest;
import dev.openhusky.core.artifact.ArtifactScope;
import dev.openhusky.core.artifact.ArtifactSlice;
import dev.openhusky.core.artifact.ArtifactTooLargeException;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.jdbc.JdbcDialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class JdbcArtifactStoreTest {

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
    void multiPodCrudIdempotencyStreamingSliceLikeEscapeAndGuardrail(JdbcDialect dialect) throws Exception {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(
                dialect, "art_" + dialect.name() + "_" + UUID.randomUUID().toString().replace("-", ""));
        MutableClock clock = new MutableClock(Instant.parse("2026-06-01T10:00:00Z"));

        JdbcArtifactStore podA = JdbcArtifactStore.builder(ds)
                .schemaAutoInit(true)
                .maxObjectBytes(512)
                .clock(clock)
                .build();
        JdbcArtifactStore podB = JdbcArtifactStore.builder(ds)
                .schemaAutoInit(false)
                .maxObjectBytes(512)
                .clock(clock)
                .build();
        assertEquals(dialect, podA.dialect());

        Principal u1 = Principal.of("user-1", "tenant-a");
        Principal u2 = Principal.of("user-2", "tenant-a");
        ArtifactScope u1Sess = ArtifactScope.forSession(u1, "sess-1");
        ArtifactScope u2Sess = ArtifactScope.forSession(u2, "sess-1");
        ArtifactScope userScope = ArtifactScope.forUser(u1);
        ArtifactScope tenantScope = ArtifactScope.forTenant(u1);

        // Put on Pod A, read + slice on Pod B
        String text = "Header_100%_off_😀中文_" + "x".repeat(120);
        ArtifactPutRequest req = ArtifactPutRequest.builder(u1Sess, "100%_report!_v1.txt")
                .contentType(ArtifactPutRequest.TEXT_PLAIN_UTF8)
                .idempotencyKey("idem-pod-1")
                .ttl(Duration.ofMinutes(10))
                .attribute("toolName", "dump")
                .build();
        ArtifactMetadata created = podA.putText(req, text);
        assertEquals(created.id(), podB.putText(req, "different").id());

        ArtifactMetadata fetched = podB.getMetadata(u1Sess, created.id()).orElseThrow();
        assertEquals(created.sha256(), fetched.sha256());
        assertEquals("dump", fetched.attributes().get("toolName"));

        // Fail-closed cross-principal isolation
        assertTrue(podB.getMetadata(u2Sess, created.id()).isEmpty());
        assertTrue(podB.openStream(u2Sess, created.id()).isEmpty());
        assertFalse(podB.delete(u2Sess, created.id()));

        // Stream full content
        try (InputStream in = podB.openStream(u1Sess, created.id()).orElseThrow()) {
            assertEquals(text, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }

        // UTF-8 slice pagination across Pod B
        ArtifactSlice s1 = podB.readUtf8Slice(u1Sess, created.id(), 0, 20).orElseThrow();
        assertTrue(s1.hasMore());
        ArtifactSlice s2 = podB.readUtf8Slice(u1Sess, created.id(), s1.nextCharOffset(), 500).orElseThrow();
        assertFalse(s2.hasMore());
        assertEquals(text, s1.text() + s2.text());

        // ANSI LIKE escaping with '%', '_', '!'
        podA.putText(ArtifactPutRequest.builder(u1Sess, "other_file.txt").build(), "other");
        List<ArtifactMetadata> prefixHits = podB.list(u1Sess, new ArtifactListQuery("100%_report!_", 10));
        assertEquals(1, prefixHits.size());
        assertEquals(created.id(), prefixHits.get(0).id());

        // USER & TENANT canonicalization + idempotency
        ArtifactMetadata userArt = podA.putText(
                ArtifactPutRequest.builder(userScope, "u.txt").idempotencyKey("u-idem").build(), "user-content");
        assertEquals(userArt.id(), podB.putText(
                ArtifactPutRequest.builder(userScope, "u.txt").idempotencyKey("u-idem").build(), "dup").id());
        assertTrue(podB.getMetadata(ArtifactScope.forSession(u1, "other-session"), userArt.id()).isPresent());

        ArtifactMetadata tenantArt = podA.putText(
                ArtifactPutRequest.builder(tenantScope, "t.txt").idempotencyKey("t-idem").build(), "tenant-content");
        assertTrue(podB.getMetadata(u2Sess, tenantArt.id()).isPresent());

        // maxObjectBytes guardrail
        assertThrows(ArtifactTooLargeException.class, () ->
                podA.putBytes(ArtifactPutRequest.builder(u1Sess, "huge.bin").build(), new byte[513]));

        // Expiry & purge
        clock.advance(Duration.ofMinutes(15));
        assertTrue(podB.getMetadata(u1Sess, created.id()).isEmpty());
        // Expired idempotency key allows fresh insert
        ArtifactMetadata replaced = podA.putText(req, "fresh");
        assertNotEquals(created.id(), replaced.id());
        assertEquals(0, podB.deleteExpired(clock.instant())); // already replaced
    }

    @Test
    void mysqlRejectsExpiresAtBeyond2038Ceiling() {
        DataSource ds = JdbcSessionLeaseManagerTest.createDataSource(
                JdbcDialect.MYSQL, "art_ceil_" + UUID.randomUUID().toString().replace("-", ""));
        JdbcArtifactStore store = JdbcArtifactStore.builder(ds).schemaAutoInit(true).build();
        ArtifactScope scope = ArtifactScope.forSession(Principal.anonymous(), "s1");

        assertThrows(IllegalArgumentException.class, () -> store.putText(
                ArtifactPutRequest.builder(scope, "far.txt").ttl(Duration.ofDays(365L * 30)).build(),
                "hello"));
    }

    @Test
    void readSideScopeGuardsRejectCrossCaseTenantDataOnCaseInsensitiveDatabase() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:art_ci_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;IGNORECASE=TRUE;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        JdbcArtifactStore store = JdbcArtifactStore.builder(ds).schemaAutoInit(true).build();
        ArtifactScope upperTenant = ArtifactScope.forSession(Principal.of("Alice", "Acme"), "sess-1");
        ArtifactScope lowerTenant = ArtifactScope.forSession(Principal.of("Alice", "acme"), "sess-1");

        ArtifactMetadata created = store.putText(
                ArtifactPutRequest.builder(upperTenant, "report.txt").idempotencyKey("idem-1").build(),
                "top secret");

        assertEquals(1, store.list(upperTenant, ArtifactListQuery.defaults()).size());
        assertTrue(store.list(lowerTenant, ArtifactListQuery.defaults()).isEmpty(),
                "list() must reject cross-case tenant rows");
        assertTrue(store.getMetadata(lowerTenant, created.id()).isEmpty());
        assertTrue(store.openStream(lowerTenant, created.id()).isEmpty());

        // Cross-case tenant using the same idempotencyKey must NEVER receive upperTenant's metadata
        assertThrows(ArtifactException.class, () -> store.putText(
                ArtifactPutRequest.builder(lowerTenant, "other.txt").idempotencyKey("idem-1").build(),
                "other"));
    }
}
