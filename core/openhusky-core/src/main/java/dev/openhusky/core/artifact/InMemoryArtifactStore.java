package dev.openhusky.core.artifact;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Bounded, virtual-thread-safe in-memory {@link ArtifactStore} with LRU eviction, TTL expiration,
 * and idempotency-key deduplication.
 */
public final class InMemoryArtifactStore implements ArtifactStore {

    public static final long DEFAULT_MAX_OBJECT_BYTES = 4L * 1024L * 1024L;
    public static final long DEFAULT_MAX_TOTAL_BYTES = 64L * 1024L * 1024L;
    public static final int DEFAULT_MAX_ENTRIES = 1024;

    private static final int STREAM_BUFFER_SIZE = 8192;
    private static final Comparator<ArtifactMetadata> LIST_ORDER =
            Comparator.comparing(ArtifactMetadata::createdAt).reversed()
                    .thenComparing(ArtifactMetadata::id);

    private final long maxObjectBytes;
    private final long maxTotalBytes;
    private final int maxEntries;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<String, StoredArtifact> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<IdemKey, String> idempotencyIndex = new HashMap<>();
    private long totalBytes;

    private InMemoryArtifactStore(Builder builder) {
        this.maxObjectBytes = builder.maxObjectBytes;
        this.maxTotalBytes = builder.maxTotalBytes;
        this.maxEntries = builder.maxEntries;
        this.clock = builder.clock;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static InMemoryArtifactStore create() {
        return builder().build();
    }

    @Override
    public ArtifactMetadata put(ArtifactPutRequest request, InputStream content) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(content, "content");

        IdemKey idemKey = request.idempotencyKey() != null
                ? new IdemKey(request.scope(), request.idempotencyKey())
                : null;

        if (idemKey != null) {
            lock.lock();
            try {
                purgeExpiredLocked(clock.instant());
                String existingId = idempotencyIndex.get(idemKey);
                if (existingId != null) {
                    StoredArtifact existing = entries.get(existingId);
                    if (existing != null) {
                        return existing.metadata;
                    }
                    idempotencyIndex.remove(idemKey);
                }
            } finally {
                lock.unlock();
            }
        }

        PayloadRead payload = readBoundedPayload(content, maxObjectBytes);
        if (payload.bytes.length > maxTotalBytes) {
            throw new ArtifactTooLargeException(maxTotalBytes, payload.bytes.length);
        }

        lock.lock();
        try {
            Instant now = clock.instant();
            purgeExpiredLocked(now);

            if (idemKey != null) {
                String existingId = idempotencyIndex.get(idemKey);
                if (existingId != null) {
                    StoredArtifact existing = entries.get(existingId);
                    if (existing != null) {
                        return existing.metadata;
                    }
                    idempotencyIndex.remove(idemKey);
                }
            }

            while (!entries.isEmpty()
                    && (entries.size() >= maxEntries || totalBytes + payload.bytes.length > maxTotalBytes)) {
                Iterator<Map.Entry<String, StoredArtifact>> it = entries.entrySet().iterator();
                Map.Entry<String, StoredArtifact> eldest = it.next();
                it.remove();
                onRemovedLocked(eldest.getValue());
            }

            String id = ArtifactStore.generateArtifactId();
            Instant expiresAt = request.ttl() != null ? now.plus(request.ttl()) : null;
            ArtifactMetadata metadata = new ArtifactMetadata(
                    id,
                    request.scope(),
                    request.name(),
                    request.contentType(),
                    payload.bytes.length,
                    payload.sha256,
                    request.idempotencyKey(),
                    now,
                    expiresAt,
                    request.attributes()
            );
            StoredArtifact stored = new StoredArtifact(metadata, payload.bytes);
            entries.put(id, stored);
            totalBytes += payload.bytes.length;
            if (idemKey != null) {
                idempotencyIndex.put(idemKey, id);
            }
            return metadata;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<ArtifactMetadata> getMetadata(ArtifactScope caller, String artifactId) {
        Objects.requireNonNull(caller, "caller");
        if (!ArtifactStore.isValidArtifactId(artifactId)) {
            return Optional.empty();
        }
        lock.lock();
        try {
            StoredArtifact stored = lookupActiveLocked(artifactId, clock.instant());
            if (stored == null || !caller.canAccess(stored.metadata.scope())) {
                return Optional.empty();
            }
            return Optional.of(stored.metadata);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<InputStream> openStream(ArtifactScope caller, String artifactId) {
        Objects.requireNonNull(caller, "caller");
        if (!ArtifactStore.isValidArtifactId(artifactId)) {
            return Optional.empty();
        }
        lock.lock();
        try {
            StoredArtifact stored = lookupActiveLocked(artifactId, clock.instant());
            if (stored == null || !caller.canAccess(stored.metadata.scope())) {
                return Optional.empty();
            }
            return Optional.of(new ByteArrayInputStream(stored.bytes));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<ArtifactMetadata> list(ArtifactScope scope, ArtifactListQuery query) {
        Objects.requireNonNull(scope, "scope");
        ArtifactListQuery effective = query != null ? query : ArtifactListQuery.defaults();
        lock.lock();
        try {
            Instant now = clock.instant();
            purgeExpiredLocked(now);
            List<ArtifactMetadata> matched = new ArrayList<>();
            for (StoredArtifact stored : entries.values()) {
                ArtifactMetadata meta = stored.metadata;
                if (!meta.scope().equals(scope)) {
                    continue;
                }
                if (effective.namePrefix() != null && !meta.name().startsWith(effective.namePrefix())) {
                    continue;
                }
                matched.add(meta);
            }
            matched.sort(LIST_ORDER);
            if (matched.size() > effective.limit()) {
                return List.copyOf(matched.subList(0, effective.limit()));
            }
            return List.copyOf(matched);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean delete(ArtifactScope caller, String artifactId) {
        Objects.requireNonNull(caller, "caller");
        if (!ArtifactStore.isValidArtifactId(artifactId)) {
            return false;
        }
        lock.lock();
        try {
            StoredArtifact stored = lookupActiveLocked(artifactId, clock.instant());
            if (stored == null || !caller.canAccess(stored.metadata.scope())) {
                return false;
            }
            entries.remove(artifactId);
            onRemovedLocked(stored);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int deleteByScope(ArtifactScope scope) {
        Objects.requireNonNull(scope, "scope");
        lock.lock();
        try {
            int deleted = 0;
            Iterator<Map.Entry<String, StoredArtifact>> it = entries.entrySet().iterator();
            while (it.hasNext()) {
                StoredArtifact stored = it.next().getValue();
                if (stored.metadata.scope().equals(scope)) {
                    it.remove();
                    onRemovedLocked(stored);
                    deleted++;
                }
            }
            return deleted;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int deleteExpired(Instant now) {
        Instant effectiveNow = now != null ? now : clock.instant();
        lock.lock();
        try {
            return purgeExpiredLocked(effectiveNow);
        } finally {
            lock.unlock();
        }
    }

    private StoredArtifact lookupActiveLocked(String artifactId, Instant now) {
        StoredArtifact stored = entries.get(artifactId);
        if (stored == null) {
            return null;
        }
        if (stored.metadata.isExpired(now)) {
            entries.remove(artifactId);
            onRemovedLocked(stored);
            return null;
        }
        return stored;
    }

    private int purgeExpiredLocked(Instant now) {
        int removed = 0;
        Iterator<Map.Entry<String, StoredArtifact>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            StoredArtifact stored = it.next().getValue();
            if (stored.metadata.isExpired(now)) {
                it.remove();
                onRemovedLocked(stored);
                removed++;
            }
        }
        return removed;
    }

    private void onRemovedLocked(StoredArtifact stored) {
        totalBytes = Math.max(0L, totalBytes - stored.bytes.length);
        if (stored.metadata.idempotencyKey() != null) {
            IdemKey key = new IdemKey(stored.metadata.scope(), stored.metadata.idempotencyKey());
            String mapped = idempotencyIndex.get(key);
            if (stored.metadata.id().equals(mapped)) {
                idempotencyIndex.remove(key);
            }
        }
    }

    private static PayloadRead readBoundedPayload(InputStream content, long maxBytes) {
        try (InputStream in = content) {
            MessageDigest digest = sha256Digest();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[STREAM_BUFFER_SIZE];
            long readTotal = 0L;
            int n;
            while ((n = in.read(buf)) != -1) {
                readTotal += n;
                if (readTotal > maxBytes) {
                    throw new ArtifactTooLargeException(maxBytes, -1L);
                }
                digest.update(buf, 0, n);
                baos.write(buf, 0, n);
            }
            return new PayloadRead(baos.toByteArray(), HexFormat.of().formatHex(digest.digest()));
        } catch (IOException e) {
            throw new ArtifactException("Failed to read artifact payload stream", e);
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private record StoredArtifact(ArtifactMetadata metadata, byte[] bytes) {}

    private record PayloadRead(byte[] bytes, String sha256) {}

    private record IdemKey(ArtifactScope scope, String idempotencyKey) {}

    public static final class Builder {
        private long maxObjectBytes = DEFAULT_MAX_OBJECT_BYTES;
        private long maxTotalBytes = DEFAULT_MAX_TOTAL_BYTES;
        private int maxEntries = DEFAULT_MAX_ENTRIES;
        private Clock clock = Clock.systemUTC();

        private Builder() {}

        public Builder maxObjectBytes(long maxObjectBytes) {
            if (maxObjectBytes <= 0) {
                throw new IllegalArgumentException("maxObjectBytes must be > 0: " + maxObjectBytes);
            }
            this.maxObjectBytes = maxObjectBytes;
            return this;
        }

        public Builder maxTotalBytes(long maxTotalBytes) {
            if (maxTotalBytes <= 0) {
                throw new IllegalArgumentException("maxTotalBytes must be > 0: " + maxTotalBytes);
            }
            this.maxTotalBytes = maxTotalBytes;
            return this;
        }

        public Builder maxEntries(int maxEntries) {
            if (maxEntries <= 0) {
                throw new IllegalArgumentException("maxEntries must be > 0: " + maxEntries);
            }
            this.maxEntries = maxEntries;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public InMemoryArtifactStore build() {
            return new InMemoryArtifactStore(this);
        }
    }
}
