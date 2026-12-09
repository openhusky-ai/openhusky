package dev.openhusky.mcp.server;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.Principal;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Immutable per-request server context passed to {@link McpServerResource},
 * {@link McpServerResourceTemplate}, and {@link McpServerPrompt} handlers.
 */
public record McpServerContext(
        String sessionId,
        String requestId,
        Principal principal,
        AbortSignal abortSignal,
        Map<String, Object> attributes
) {
    public McpServerContext {
        sessionId = sessionId == null ? "" : sessionId;
        requestId = requestId == null ? "" : requestId;
        principal = principal == null ? Principal.anonymous() : principal;
        abortSignal = abortSignal == null ? AbortSignal.none() : abortSignal;
        attributes = (attributes == null || attributes.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
    }
}
