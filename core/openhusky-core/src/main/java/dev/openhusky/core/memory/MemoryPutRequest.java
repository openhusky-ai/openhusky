package dev.openhusky.core.memory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable write request for upserting a key-idempotent long-term memory in {@link MemoryStore}.
 */
public record MemoryPutRequest(
        String key,
        String content,
        List<String> tags,
        Map<String, Object> metadata,
        Instant expiresAt
) {
    public static final int MAX_KEY_LENGTH = 128;
    public static final int MAX_TAGS = 16;
    public static final int MAX_TAG_LENGTH = 48;

    public MemoryPutRequest {
        key = validateKey(key);
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("content must not be blank");
        }
        tags = normalizeTags(tags);
        metadata = (metadata == null || metadata.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    public static Builder builder(String key, String content) {
        return new Builder(key, content);
    }

    private static String validateKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("key must not be blank");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("key length must be <= " + MAX_KEY_LENGTH + ": " + trimmed.length());
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                throw new IllegalArgumentException("key must not contain control characters");
            }
        }
        return trimmed;
    }

    static List<String> normalizeTags(List<String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) {
            return List.of();
        }
        Set<String> dedup = new LinkedHashSet<>();
        for (String tag : rawTags) {
            if (tag == null || tag.isBlank()) {
                continue;
            }
            String normalized = tag.trim().toLowerCase(Locale.ROOT);
            if (normalized.indexOf('|') >= 0) {
                throw new IllegalArgumentException("tag must not contain '|' delimiter: " + normalized);
            }
            if (normalized.length() > MAX_TAG_LENGTH) {
                throw new IllegalArgumentException("tag length must be <= " + MAX_TAG_LENGTH + ": " + normalized);
            }
            for (int i = 0; i < normalized.length(); i++) {
                if (Character.isISOControl(normalized.charAt(i))) {
                    throw new IllegalArgumentException("tag must not contain control characters");
                }
            }
            dedup.add(normalized);
            if (dedup.size() > MAX_TAGS) {
                throw new IllegalArgumentException("tags count must be <= " + MAX_TAGS);
            }
        }
        return dedup.isEmpty() ? List.of() : List.copyOf(dedup);
    }

    public static final class Builder {
        private final String key;
        private final String content;
        private final List<String> tags = new ArrayList<>();
        private final Map<String, Object> metadata = new LinkedHashMap<>();
        private Instant expiresAt;

        private Builder(String key, String content) {
            this.key = Objects.requireNonNull(key, "key");
            this.content = Objects.requireNonNull(content, "content");
        }

        public Builder tag(String tag) {
            if (tag != null) {
                this.tags.add(tag);
            }
            return this;
        }

        public Builder tags(List<String> tags) {
            if (tags != null) {
                this.tags.addAll(tags);
            }
            return this;
        }

        public Builder metadata(Map<String, Object> metadata) {
            if (metadata != null) {
                this.metadata.putAll(metadata);
            }
            return this;
        }

        public Builder meta(String key, Object value) {
            Objects.requireNonNull(key, "key");
            this.metadata.put(key, value);
            return this;
        }

        public Builder expiresAt(Instant expiresAt) {
            this.expiresAt = expiresAt;
            return this;
        }

        public MemoryPutRequest build() {
            return new MemoryPutRequest(key, content, tags, metadata, expiresAt);
        }
    }
}
