package dev.openhusky.core.memory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Search criteria for querying {@link MemoryStore} within a single {@link MemoryScope}.
 */
public record MemoryQuery(
        String query,
        List<String> tags,
        int limit,
        Instant now
) {
    public static final int DEFAULT_LIMIT = 10;
    public static final int MAX_LIMIT = 100;

    public MemoryQuery {
        query = (query == null || query.isBlank()) ? null : query.trim();
        tags = normalizeQueryTags(tags);
        limit = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        now = now != null ? now : Instant.now();
    }

    public static MemoryQuery of(String query) {
        return new MemoryQuery(query, List.of(), DEFAULT_LIMIT, null);
    }

    public static Builder builder() {
        return new Builder();
    }

    private static List<String> normalizeQueryTags(List<String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) {
            return List.of();
        }
        Set<String> dedup = new LinkedHashSet<>();
        for (String tag : rawTags) {
            if (tag != null && !tag.isBlank()) {
                dedup.add(tag.trim().toLowerCase(Locale.ROOT));
            }
        }
        return dedup.isEmpty() ? List.of() : List.copyOf(dedup);
    }

    public static final class Builder {
        private String query;
        private final List<String> tags = new ArrayList<>();
        private int limit = DEFAULT_LIMIT;
        private Instant now;

        private Builder() {}

        public Builder query(String query) {
            this.query = query;
            return this;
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

        public Builder limit(int limit) {
            this.limit = limit;
            return this;
        }

        public Builder now(Instant now) {
            this.now = now;
            return this;
        }

        public MemoryQuery build() {
            return new MemoryQuery(query, tags, limit, now);
        }
    }
}
