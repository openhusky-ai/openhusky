package dev.openhusky.core;

import dev.openhusky.core.artifact.ArtifactListQuery;
import dev.openhusky.core.artifact.ArtifactMetadata;
import dev.openhusky.core.artifact.ArtifactPutRequest;
import dev.openhusky.core.artifact.ArtifactScope;
import dev.openhusky.core.artifact.ArtifactSlice;
import dev.openhusky.core.artifact.ArtifactStore;
import dev.openhusky.core.artifact.ArtifactTooLargeException;
import dev.openhusky.core.artifact.InMemoryArtifactStore;
import dev.openhusky.core.artifact.LocalFileArtifactStore;
import dev.openhusky.core.tool.Principal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ArtifactStoreTest {

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration d) {
            current.updateAndGet(t -> t.plus(d));
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current.get(); }
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test
    void inMemoryCrudSha256IdempotencyTtlAndLruEviction() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-01T10:00:00Z"));
        InMemoryArtifactStore store = InMemoryArtifactStore.builder()
                .maxObjectBytes(64)
                .maxTotalBytes(100)
                .maxEntries(2)
                .clock(clock)
                .build();

        ArtifactScope scope = ArtifactScope.forSession(Principal.of("u1", "t1"), "s1");
        byte[] data1 = "hello-world".getBytes(StandardCharsets.UTF_8);
        ArtifactPutRequest req1 = ArtifactPutRequest.builder(scope, "report.txt")
                .contentType(ArtifactPutRequest.TEXT_PLAIN_UTF8)
                .idempotencyKey("idem-1")
                .ttl(Duration.ofMinutes(5))
                .attribute("source", "unit-test")
                .build();

        ArtifactMetadata m1 = store.putBytes(req1, data1);
        assertTrue(m1.id().startsWith("art_"));
        assertEquals(data1.length, m1.byteSize());
        assertEquals(sha256(data1), m1.sha256());

        // Idempotent retry returns exact same metadata
        ArtifactMetadata m1Retry = store.putBytes(req1, "different-ignored".getBytes(StandardCharsets.UTF_8));
        assertEquals(m1.id(), m1Retry.id());

        // Too large rejected with ArtifactTooLargeException
        assertThrows(ArtifactTooLargeException.class, () ->
                store.putBytes(ArtifactPutRequest.builder(scope, "big.bin").build(), new byte[65]));

        // Add second entry; touching m1 makes m2 the LRU entry when a third entry arrives
        ArtifactMetadata m2 = store.putText(ArtifactPutRequest.builder(scope, "b.txt").build(), "second");
        assertTrue(store.getMetadata(scope, m1.id()).isPresent());
        ArtifactMetadata m3 = store.putText(ArtifactPutRequest.builder(scope, "c.txt").build(), "third");
        assertTrue(store.getMetadata(scope, m2.id()).isEmpty());
        assertTrue(store.getMetadata(scope, m1.id()).isPresent());
        assertTrue(store.getMetadata(scope, m3.id()).isPresent());

        // Advance clock past m1 TTL -> expired on read and purged via deleteExpired
        clock.advance(Duration.ofMinutes(6));
        assertTrue(store.getMetadata(scope, m1.id()).isEmpty());
        assertEquals(0, store.deleteExpired(clock.instant())); // m1 already lazy-purged; m3 has no TTL
        assertEquals(1, store.list(scope, ArtifactListQuery.defaults()).size());
    }

    @Test
    void localFileStorePersistsAcrossReloadIgnoresOrphanTempsAndRejectsTraversal(@TempDir Path tempDir) throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-01T10:00:00Z"));
        LocalFileArtifactStore store = LocalFileArtifactStore.builder(tempDir)
                .maxObjectBytes(1024)
                .clock(clock)
                .build();

        // Create an orphan temp file to ensure reload skips it cleanly
        Files.writeString(tempDir.resolve(".tmp-orphan.meta.json"), "{corrupt");

        ArtifactScope scope = ArtifactScope.forSession(Principal.of("u1", "t1"), "../evil/sess");
        ArtifactPutRequest req = ArtifactPutRequest.builder(scope, "../../etc/passwd")
                .contentType(ArtifactPutRequest.TEXT_PLAIN_UTF8)
                .idempotencyKey("idem-local-1")
                .ttl(Duration.ofMinutes(10))
                .build();
        ArtifactMetadata saved = store.putText(req, "safe payload");
        assertTrue(saved.id().startsWith("art_"));
        assertFalse(saved.toString().contains(tempDir.toString()));

        // Reload fresh store from same directory
        LocalFileArtifactStore reloaded = LocalFileArtifactStore.builder(tempDir)
                .maxObjectBytes(1024)
                .clock(clock)
                .build();
        Optional<ArtifactMetadata> loadedMeta = reloaded.getMetadata(scope, saved.id());
        assertTrue(loadedMeta.isPresent());
        assertEquals("../../etc/passwd", loadedMeta.get().name());
        // Idempotency still deduplicates across restart
        assertEquals(saved.id(), reloaded.putText(req, "ignored").id());

        try (InputStream in = reloaded.openStream(scope, saved.id()).orElseThrow()) {
            assertEquals("safe payload", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }

        // Invalid / traversal artifact IDs fail closed without touching disk
        assertTrue(reloaded.getMetadata(scope, "../etc/passwd").isEmpty());
        assertTrue(reloaded.getMetadata(scope, "art_..foo").isEmpty());
        assertFalse(reloaded.delete(scope, "../etc/passwd"));

        // Control chars in name rejected
        assertThrows(IllegalArgumentException.class, () ->
                ArtifactPutRequest.builder(scope, "bad\u0000name").build());

        // TTL expiry & deleteExpired
        clock.advance(Duration.ofMinutes(11));
        assertEquals(1, reloaded.deleteExpired(clock.instant()));
        assertTrue(reloaded.getMetadata(scope, saved.id()).isEmpty());
    }

    @Test
    void failClosedMultiTenantAndVisibilityIsolationWithZeroOracleLeak() {
        InMemoryArtifactStore store = InMemoryArtifactStore.create();
        Principal tenantAUser1 = Principal.of("user-1", "tenant-a");
        Principal tenantAUser2 = Principal.of("user-2", "tenant-a");
        Principal tenantBUser1 = Principal.of("user-1", "tenant-b");

        ArtifactScope aUser1Sess1 = ArtifactScope.forSession(tenantAUser1, "sess-1");
        ArtifactScope aUser1Sess2 = ArtifactScope.forSession(tenantAUser1, "sess-2");
        ArtifactScope aUser2Sess1 = ArtifactScope.forSession(tenantAUser2, "sess-1");
        ArtifactScope bUser1Sess1 = ArtifactScope.forSession(tenantBUser1, "sess-1");

        ArtifactMetadata sessArt = store.putText(
                ArtifactPutRequest.builder(aUser1Sess1, "sess.txt").build(), "session-secret");
        ArtifactMetadata userArt = store.putText(
                ArtifactPutRequest.builder(ArtifactScope.forUser(tenantAUser1), "user.txt").build(), "user-secret");
        ArtifactMetadata tenantArt = store.putText(
                ArtifactPutRequest.builder(ArtifactScope.forTenant(tenantAUser1), "tenant.txt").build(), "tenant-secret");

        // SESSION artifact: only same tenant + principal + session
        assertTrue(store.getMetadata(aUser1Sess1, sessArt.id()).isPresent());
        assertTrue(store.getMetadata(aUser1Sess2, sessArt.id()).isEmpty());
        assertTrue(store.getMetadata(aUser2Sess1, sessArt.id()).isEmpty());
        assertTrue(store.getMetadata(bUser1Sess1, sessArt.id()).isEmpty());
        assertFalse(store.delete(aUser1Sess2, sessArt.id()));

        // USER artifact: accessible across sessions of same principal & tenant, never other principals or tenants
        assertTrue(store.getMetadata(aUser1Sess1, userArt.id()).isPresent());
        assertTrue(store.getMetadata(aUser1Sess2, userArt.id()).isPresent());
        assertTrue(store.getMetadata(aUser2Sess1, userArt.id()).isEmpty());
        assertTrue(store.getMetadata(bUser1Sess1, userArt.id()).isEmpty());

        // TENANT artifact: accessible across principals in same tenant, never tenant-b
        assertTrue(store.getMetadata(aUser1Sess1, tenantArt.id()).isPresent());
        assertTrue(store.getMetadata(aUser2Sess1, tenantArt.id()).isPresent());
        assertTrue(store.getMetadata(bUser1Sess1, tenantArt.id()).isEmpty());
        assertFalse(store.delete(bUser1Sess1, tenantArt.id()));

        // deleteByScope only deletes matching bucket
        assertEquals(1, store.deleteByScope(aUser1Sess1));
        assertTrue(store.getMetadata(aUser1Sess1, sessArt.id()).isEmpty());
        assertTrue(store.getMetadata(aUser1Sess1, userArt.id()).isPresent());
    }

    @Test
    void readUtf8SlicePreservesCjkAndSurrogatePairsAcrossPagesAndHandlesEofGracefully() {
        InMemoryArtifactStore store = InMemoryArtifactStore.create();
        ArtifactScope scope = ArtifactScope.forSession(Principal.anonymous(), "s1");

        // Contains ASCII + CJK + 4-byte surrogate-pair emoji
        String content = "A😀中B🚀文";
        ArtifactMetadata meta = store.putText(
                ArtifactPutRequest.builder(scope, "emoji.txt").build(), content);

        // Page size 2 would split 'A' + high surrogate of '😀' unless backed off!
        StringBuilder reconstructed = new StringBuilder();
        int offset = 0;
        while (true) {
            ArtifactSlice slice = store.readUtf8Slice(scope, meta.id(), offset, 2).orElseThrow();
            assertFalse(slice.text().isEmpty() && slice.hasMore());
            // Ensure no unpaired surrogate in any slice
            for (int i = 0; i < slice.text().length(); i++) {
                char c = slice.text().charAt(i);
                if (Character.isHighSurrogate(c)) {
                    assertTrue(i + 1 < slice.text().length() && Character.isLowSurrogate(slice.text().charAt(i + 1)),
                            "Split high surrogate at offset " + offset);
                }
            }
            reconstructed.append(slice.text());
            if (!slice.hasMore()) {
                break;
            }
            offset = slice.nextCharOffset();
        }
        assertEquals(content, reconstructed.toString());

        // EOF before charOffset returns empty text without throwing
        ArtifactSlice pastEof = store.readUtf8Slice(scope, meta.id(), 999, 10).orElseThrow();
        assertEquals("", pastEof.text());
        assertEquals(0, pastEof.charCount());
        assertFalse(pastEof.hasMore());
        assertEquals(999, pastEof.nextCharOffset());

        // Invalid UTF-8 byte sequence replaced cleanly without throwing
        ArtifactMetadata malformed = store.put(
                ArtifactPutRequest.builder(scope, "bad-utf8.txt").contentType(ArtifactPutRequest.TEXT_PLAIN_UTF8).build(),
                new ByteArrayInputStream(new byte[]{'h', 'i', (byte) 0xFF, (byte) 0xFE, '!'}));
        ArtifactSlice badSlice = store.readUtf8Slice(scope, malformed.id(), 0, 100).orElseThrow();
        assertTrue(badSlice.text().startsWith("hi"));
        assertTrue(badSlice.text().endsWith("!"));
        assertTrue(badSlice.text().contains("\uFFFD"));
    }
}
