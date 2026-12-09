package dev.openhusky.core.artifact;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable metadata descriptor for a stored artifact (never carries host filesystem paths).
 */
public record ArtifactMetadata(
        String id,
        ArtifactScope scope,
        String name,
        String contentType,
        long byteSize,
        String sha256,
        String idempotencyKey,
        Instant createdAt,
        Instant expiresAt,
        Map<String, Object> attributes
) {
    public ArtifactMetadata {
        id = Objects.requireNonNull(id, "id");
        scope = Objects.requireNonNull(scope, "scope");
        name = Objects.requireNonNull(name, "name");
        contentType = (contentType == null || contentType.isBlank())
                ? ArtifactPutRequest.DEFAULT_CONTENT_TYPE
                : contentType;
        if (byteSize < 0) {
            throw new IllegalArgumentException("byteSize must be >= 0: " + byteSize);
        }
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
        attributes = (attributes == null || attributes.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
    }

    public boolean isExpired(Instant now) {
        return expiresAt != null && now != null && !now.isBefore(expiresAt);
    }
}
