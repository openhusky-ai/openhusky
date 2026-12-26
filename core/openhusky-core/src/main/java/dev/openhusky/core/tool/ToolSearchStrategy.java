package dev.openhusky.core.tool;

import java.util.List;

/**
 * Pluggable keyword/semantic retrieval strategy for progressive tool discovery (RFC-032 §3.1).
 *
 * <p>Implementations must be thread-safe, retry-safe, and free of business side effects.
 * External calls must enforce their own timeouts and honor {@link ToolSearchRequest#signal()}.
 * Returning {@code null} or throwing fails the search without falling back to BM25.</p>
 */
@FunctionalInterface
public interface ToolSearchStrategy {

    /**
     * Returns candidate tool names ordered by descending relevance.
     * The runtime filters unknown/duplicate/unauthorized names and truncates to {@link ToolSearchRequest#limit()}.
     */
    List<String> search(ToolSearchRequest request);
}
