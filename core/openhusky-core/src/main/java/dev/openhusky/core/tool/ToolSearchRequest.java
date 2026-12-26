package dev.openhusky.core.tool;

import dev.openhusky.ai.provider.AbortSignal;

import java.util.List;

/**
 * Immutable request snapshot passed to {@link ToolSearchStrategy#search(ToolSearchRequest)} (RFC-032 §3.1).
 */
public record ToolSearchRequest(
        String query,
        int limit,
        List<ToolSearchCandidate> candidates,
        Principal principal,
        String sessionId,
        AbortSignal signal
) {
    public ToolSearchRequest {
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        principal = principal == null ? Principal.anonymous() : principal;
        signal = signal == null ? AbortSignal.none() : signal;
    }
}
