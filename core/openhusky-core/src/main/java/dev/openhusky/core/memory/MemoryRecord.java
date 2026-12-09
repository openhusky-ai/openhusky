package dev.openhusky.core.memory;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Persisted long-term memory entry owned by a single {@link MemoryScope}.
 */
public record MemoryRecord(
        String id,
        MemoryScope scope,
        String key,
        String content,
        List<String> tags,
        Map<String, Object> metadata,
        Instant createdAt,
        Instant updatedAt,
        Instant expiresAt
) {
    public MemoryRecord {
        id = Objects.requireNonNull(id, "id");
        scope = Objects.requireNonNull(scope, "scope");
        key = Objects.requireNonNull(key, "key");
        content = Objects.requireNonNull(content, "content");
        tags = tags == null || tags.isEmpty() ? List.of() : List.copyOf(tags);
        metadata = (metadata == null || metadata.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
        updatedAt = Objects.requireNonNull(updatedAt, "updatedAt");
    }

    public boolean isExpired(Instant now) {
        return expiresAt != null && now != null && !now.isBefore(expiresAt);
    }
}
