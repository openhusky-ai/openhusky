package dev.openhusky.core.artifact;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.transport.ProviderConfig;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Local-disk {@link ArtifactStore} using opaque generated artifact IDs, atomic temp-file writes,
 * sidecar metadata JSON files, path-traversal verification, and zero host-path leakage.
 */
public final class LocalFileArtifactStore implements ArtifactStore {

    public static final long DEFAULT_MAX_OBJECT_BYTES = 16L * 1024L * 1024L;

    private static final int STREAM_BUFFER_SIZE = 8192;
    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();
    private static final Comparator<ArtifactMetadata> LIST_ORDER =
            Comparator.comparing(ArtifactMetadata::createdAt).reversed()
                    .thenComparing(ArtifactMetadata::id);

    private final Path rootDir;
    private final long maxObjectBytes;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, ArtifactMetadata> index = new HashMap<>();
    private final Map<IdemKey, String> idempotencyIndex = new HashMap<>();
    private boolean indexLoaded;

    private LocalFileArtifactStore(Builder builder) {
        this.rootDir = builder.rootDir.toAbsolutePath().normalize();
        this.maxObjectBytes = builder.maxObjectBytes;
        this.clock = builder.clock;
    }

    public static Builder builder(Path rootDir) {
        return new Builder(rootDir);
    }

    public static LocalFileArtifactStore create(Path rootDir) {
        return builder(rootDir).build();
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
                ensureIndexLoadedLocked();
                purgeExpiredLocked(clock.instant());
                String existingId = idempotencyIndex.get(idemKey);
                if (existingId != null) {
                    ArtifactMetadata existing = index.get(existingId);
                    if (existing != null) {
                        return existing;
                    }
                    idempotencyIndex.remove(idemKey);
                }
            } finally {
                lock.unlock();
            }
        }

        String id = ArtifactStore.generateArtifactId();
        Path shardDir = resolveShardDir(id);
        Path binPath = resolveArtifactFile(shardDir, id + ".bin");
        Path metaPath = resolveArtifactFile(shardDir, id + ".meta.json");
        Path tempBin = null;
        Path tempMeta = null;

        try {
            Files.createDirectories(shardDir);
            tempBin = Files.createTempFile(shardDir, ".tmp-" + id + "-", ".bin");
            verifyWithinRoot(tempBin);

            StreamStats stats = writeBoundedStream(content, tempBin, maxObjectBytes);
            Instant now = clock.instant();
            Instant expiresAt = request.ttl() != null ? now.plus(request.ttl()) : null;
            ArtifactMetadata metadata = new ArtifactMetadata(
                    id,
                    request.scope(),
                    request.name(),
                    request.contentType(),
                    stats.byteSize,
                    stats.sha256,
                    request.idempotencyKey(),
                    now,
                    expiresAt,
                    request.attributes()
            );

            tempMeta = Files.createTempFile(shardDir, ".tmp-" + id + "-", ".meta.json");
            verifyWithinRoot(tempMeta);
            byte[] metaJson = MAPPER.writeValueAsBytes(metadata);
            Files.write(tempMeta, metaJson);

            lock.lock();
            try {
                ensureIndexLoadedLocked();
                purgeExpiredLocked(clock.instant());

                if (idemKey != null) {
                    String existingId = idempotencyIndex.get(idemKey);
                    if (existingId != null) {
                        ArtifactMetadata existing = index.get(existingId);
                        if (existing != null) {
                            return existing;
                        }
                        idempotencyIndex.remove(idemKey);
                    }
                }

                moveAtomicOrReplace(tempBin, binPath);
                tempBin = null;
                moveAtomicOrReplace(tempMeta, metaPath);
                tempMeta = null;

                index.put(id, metadata);
                if (idemKey != null) {
                    idempotencyIndex.put(idemKey, id);
                }
                return metadata;
            } finally {
                lock.unlock();
            }
        } catch (ArtifactTooLargeException e) {
            throw e;
        } catch (IOException e) {
            throw new ArtifactException("Failed to store artifact '" + id + "'", e);
        } finally {
            deleteQuietly(tempBin);
            deleteQuietly(tempMeta);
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
            ensureIndexLoadedLocked();
            ArtifactMetadata meta = lookupActiveLocked(artifactId, clock.instant());
            if (meta == null || !caller.canAccess(meta.scope())) {
                return Optional.empty();
            }
            return Optional.of(meta);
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
        Path binPath;
        lock.lock();
        try {
            ensureIndexLoadedLocked();
            ArtifactMetadata meta = lookupActiveLocked(artifactId, clock.instant());
            if (meta == null || !caller.canAccess(meta.scope())) {
                return Optional.empty();
            }
            binPath = resolveArtifactFile(resolveShardDir(artifactId), artifactId + ".bin");
            if (!Files.isRegularFile(binPath)) {
                index.remove(artifactId);
                removeIdemMappingLocked(meta);
                return Optional.empty();
            }
        } finally {
            lock.unlock();
        }

        try {
            return Optional.of(Files.newInputStream(binPath));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    @Override
    public List<ArtifactMetadata> list(ArtifactScope scope, ArtifactListQuery query) {
        Objects.requireNonNull(scope, "scope");
        ArtifactListQuery effective = query != null ? query : ArtifactListQuery.defaults();
        lock.lock();
        try {
            ensureIndexLoadedLocked();
            purgeExpiredLocked(clock.instant());
            List<ArtifactMetadata> matched = new ArrayList<>();
            for (ArtifactMetadata meta : index.values()) {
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
            ensureIndexLoadedLocked();
            ArtifactMetadata meta = lookupActiveLocked(artifactId, clock.instant());
            if (meta == null || !caller.canAccess(meta.scope())) {
                return false;
            }
            index.remove(artifactId);
            removeIdemMappingLocked(meta);
            deleteStoredFiles(artifactId);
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
            ensureIndexLoadedLocked();
            int deleted = 0;
            Iterator<Map.Entry<String, ArtifactMetadata>> it = index.entrySet().iterator();
            while (it.hasNext()) {
                ArtifactMetadata meta = it.next().getValue();
                if (meta.scope().equals(scope)) {
                    it.remove();
                    removeIdemMappingLocked(meta);
                    deleteStoredFiles(meta.id());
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
            ensureIndexLoadedLocked();
            return purgeExpiredLocked(effectiveNow);
        } finally {
            lock.unlock();
        }
    }

    private void ensureIndexLoadedLocked() {
        if (indexLoaded) {
            return;
        }
        indexLoaded = true;
        if (!Files.exists(rootDir)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(rootDir, 3)) {
            paths.filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return !name.startsWith(".tmp-") && name.endsWith(".meta.json");
                    })
                    .forEach(this::loadMetadataFileLocked);
        } catch (IOException e) {
            throw new ArtifactException("Failed to scan artifact store directory", e);
        }
    }

    private void loadMetadataFileLocked(Path metaFile) {
        try {
            verifyWithinRoot(metaFile);
            ArtifactMetadata meta = MAPPER.readValue(metaFile.toFile(), ArtifactMetadata.class);
            if (meta == null || !ArtifactStore.isValidArtifactId(meta.id())) {
                return;
            }
            Path expectedBin = resolveArtifactFile(resolveShardDir(meta.id()), meta.id() + ".bin");
            if (!Files.isRegularFile(expectedBin)) {
                return;
            }
            index.put(meta.id(), meta);
            if (meta.idempotencyKey() != null) {
                idempotencyIndex.put(new IdemKey(meta.scope(), meta.idempotencyKey()), meta.id());
            }
        } catch (IOException ignored) {
            // Skip corrupted or partial sidecar files
        }
    }

    private ArtifactMetadata lookupActiveLocked(String artifactId, Instant now) {
        ArtifactMetadata meta = index.get(artifactId);
        if (meta == null) {
            return null;
        }
        if (meta.isExpired(now)) {
            index.remove(artifactId);
            removeIdemMappingLocked(meta);
            deleteStoredFiles(artifactId);
            return null;
        }
        return meta;
    }

    private int purgeExpiredLocked(Instant now) {
        int removed = 0;
        Iterator<Map.Entry<String, ArtifactMetadata>> it = index.entrySet().iterator();
        while (it.hasNext()) {
            ArtifactMetadata meta = it.next().getValue();
            if (meta.isExpired(now)) {
                it.remove();
                removeIdemMappingLocked(meta);
                deleteStoredFiles(meta.id());
                removed++;
            }
        }
        return removed;
    }

    private void removeIdemMappingLocked(ArtifactMetadata meta) {
        if (meta.idempotencyKey() != null) {
            IdemKey key = new IdemKey(meta.scope(), meta.idempotencyKey());
            String mapped = idempotencyIndex.get(key);
            if (meta.id().equals(mapped)) {
                idempotencyIndex.remove(key);
            }
        }
    }

    private void deleteStoredFiles(String artifactId) {
        try {
            Path shardDir = resolveShardDir(artifactId);
            deleteQuietly(resolveArtifactFile(shardDir, artifactId + ".meta.json"));
            deleteQuietly(resolveArtifactFile(shardDir, artifactId + ".bin"));
        } catch (IllegalArgumentException ignored) {
            // Invalid ID already checked before calling
        }
    }

    private Path resolveShardDir(String artifactId) {
        String shard = extractShard(artifactId);
        Path shardDir = rootDir.resolve(shard).normalize();
        verifyWithinRoot(shardDir);
        return shardDir;
    }

    private Path resolveArtifactFile(Path shardDir, String filename) {
        Path file = shardDir.resolve(filename).normalize();
        verifyWithinRoot(file);
        if (!shardDir.equals(file.getParent())) {
            throw new IllegalArgumentException("Invalid artifact file layout");
        }
        return file;
    }

    private void verifyWithinRoot(Path candidate) {
        Path normalized = candidate.toAbsolutePath().normalize();
        if (!normalized.startsWith(rootDir)) {
            throw new IllegalArgumentException("Artifact path escapes store root");
        }
    }

    private static String extractShard(String artifactId) {
        String base = artifactId.startsWith("art_") && artifactId.length() >= 6
                ? artifactId.substring(4, 6)
                : (artifactId.length() >= 2 ? artifactId.substring(0, 2) : "00");
        StringBuilder sb = new StringBuilder(2);
        for (int i = 0; i < base.length() && sb.length() < 2; i++) {
            char c = Character.toLowerCase(base.charAt(i));
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
            } else {
                sb.append('0');
            }
        }
        while (sb.length() < 2) {
            sb.append('0');
        }
        return sb.toString();
    }

    private static StreamStats writeBoundedStream(InputStream content, Path tempFile, long maxBytes) throws IOException {
        MessageDigest digest = sha256Digest();
        long total = 0L;
        byte[] buf = new byte[STREAM_BUFFER_SIZE];
        try (InputStream in = content; OutputStream out = Files.newOutputStream(tempFile)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new ArtifactTooLargeException(maxBytes, -1L);
                }
                digest.update(buf, 0, n);
                out.write(buf, 0, n);
            }
        }
        return new StreamStats(total, HexFormat.of().formatHex(digest.digest()));
    }

    private static void moveAtomicOrReplace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteQuietly(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
                // Best-effort cleanup
            }
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private record StreamStats(long byteSize, String sha256) {}

    private record IdemKey(ArtifactScope scope, String idempotencyKey) {}

    public static final class Builder {
        private final Path rootDir;
        private long maxObjectBytes = DEFAULT_MAX_OBJECT_BYTES;
        private Clock clock = Clock.systemUTC();

        private Builder(Path rootDir) {
            this.rootDir = Objects.requireNonNull(rootDir, "rootDir");
        }

        public Builder maxObjectBytes(long maxObjectBytes) {
            if (maxObjectBytes <= 0) {
                throw new IllegalArgumentException("maxObjectBytes must be > 0: " + maxObjectBytes);
            }
            this.maxObjectBytes = maxObjectBytes;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public LocalFileArtifactStore build() {
            return new LocalFileArtifactStore(this);
        }
    }
}
