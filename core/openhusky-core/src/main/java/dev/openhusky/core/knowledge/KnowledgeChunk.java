package dev.openhusky.core.knowledge;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Single retrieved knowledge passage returned by {@link KnowledgeRetriever}.
 */
public record KnowledgeChunk(
        String id,
        String content,
        String sourceUri,
        String title,
        Double score,
        Map<String, Object> metadata
) {
    public KnowledgeChunk {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("id must not be blank");
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("content must not be blank");
        }
        id = id.trim();
        metadata = (metadata == null || metadata.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
}
