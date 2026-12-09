package dev.openhusky.core.knowledge;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.Principal;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Fail-Closed retrieval request carrying mandatory caller {@link Principal} and {@link AbortSignal}.
 */
public record KnowledgeRequest(
        String query,
        Principal principal,
        String sessionId,
        int topK,
        Map<String, Object> filters,
        AbortSignal abortSignal
) {
    public static final int DEFAULT_TOP_K = 5;

    public KnowledgeRequest {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("query must not be blank");
        }
        query = query.trim();
        principal = principal == null ? Principal.anonymous() : principal;
        topK = topK <= 0 ? DEFAULT_TOP_K : topK;
        filters = (filters == null || filters.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(filters));
        abortSignal = abortSignal == null ? AbortSignal.none() : abortSignal;
    }
}
