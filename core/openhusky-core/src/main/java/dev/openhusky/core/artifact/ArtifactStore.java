package dev.openhusky.core.artifact;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Tenant-scoped, multi-Pod storage SPI for oversized tool outputs and generated files.
 */
public interface ArtifactStore {

    Pattern SAFE_ARTIFACT_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$");

    /**
     * Generates a collision-resistant opaque artifact identifier.
     */
    static String generateArtifactId() {
        return "art_" + UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * Validates that an artifact ID conforms to the opaque safe identifier grammar and contains no traversal segments.
     */
    static boolean isValidArtifactId(String artifactId) {
        return artifactId != null
                && SAFE_ARTIFACT_ID_PATTERN.matcher(artifactId).matches()
                && !artifactId.contains("..");
    }

    /**
     * Stores an artifact stream under {@code request.scope()}.
     *
     * <p>Idempotency contract: if {@code request.idempotencyKey()} is non-null and a non-expired
     * artifact already exists with the same {@code (scope, idempotencyKey)}, implementations
     * MUST return the existing {@link ArtifactMetadata} without creating a duplicate.</p>
     *
     * @throws ArtifactTooLargeException if the payload exceeds the store's configured byte limit
     */
    ArtifactMetadata put(ArtifactPutRequest request, InputStream content);

    default ArtifactMetadata putBytes(ArtifactPutRequest request, byte[] bytes) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(bytes, "bytes");
        return put(request, new ByteArrayInputStream(bytes));
    }

    default ArtifactMetadata putText(ArtifactPutRequest request, String text) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(text, "text");
        ArtifactPutRequest effective = ArtifactPutRequest.DEFAULT_CONTENT_TYPE.equals(request.contentType())
                ? new ArtifactPutRequest(request.scope(), request.name(), ArtifactPutRequest.TEXT_PLAIN_UTF8,
                request.idempotencyKey(), request.ttl(), request.attributes())
                : request;
        return putBytes(effective, text.getBytes(StandardCharsets.UTF_8));
    }

    /** Returns metadata if the artifact exists, is not expired, and is accessible by {@code caller}. */
    Optional<ArtifactMetadata> getMetadata(ArtifactScope caller, String artifactId);

    /** Opens a content stream if the artifact exists, is not expired, and is accessible by {@code caller}. Caller MUST close the stream. */
    Optional<InputStream> openStream(ArtifactScope caller, String artifactId);

    /**
     * Streaming, UTF-8-safe paginated slice read-back ({@code O(charOffset + maxChars)} time, {@code O(maxChars)} heap).
     * Never splits multi-byte UTF-8 sequences or UTF-16 surrogate pairs across page boundaries.
     */
    default Optional<ArtifactSlice> readUtf8Slice(
            ArtifactScope caller,
            String artifactId,
            int charOffset,
            int maxChars
    ) {
        if (charOffset < 0) {
            throw new IllegalArgumentException("charOffset must be >= 0: " + charOffset);
        }
        if (maxChars <= 0) {
            throw new IllegalArgumentException("maxChars must be > 0: " + maxChars);
        }
        Optional<ArtifactMetadata> metaOpt = getMetadata(caller, artifactId);
        if (metaOpt.isEmpty()) {
            return Optional.empty();
        }
        ArtifactMetadata meta = metaOpt.get();
        Optional<InputStream> streamOpt = openStream(caller, artifactId);
        if (streamOpt.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(ArtifactSliceReader.read(meta, streamOpt.get(), charOffset, maxChars));
    }

    /**
     * Lists non-expired artifacts strictly matching {@code scope} (exact visibility bucket of {@code scope},
     * ordered by {@code createdAt DESC, id ASC}).
     */
    List<ArtifactMetadata> list(ArtifactScope scope, ArtifactListQuery query);

    /** Deletes a single artifact if accessible by {@code caller}. Returns true if deleted. */
    boolean delete(ArtifactScope caller, String artifactId);

    /** Deletes all artifacts strictly owned by {@code scope}. Returns deleted count. */
    int deleteByScope(ArtifactScope scope);

    /** Purges expired artifacts with {@code expiresAt <= now}. Returns deleted count. */
    int deleteExpired(Instant now);
}
