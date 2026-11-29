package dev.openhusky.core.event;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.core.tool.Principal;

import java.util.Objects;

/**
 * Immutable session context delivered alongside every {@link AgentEvent} to runtime-level listeners.
 */
public record EventContext(
        String sessionId,
        Principal principal,
        ModelSpec model
) {
    public EventContext {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        principal = principal == null ? Principal.anonymous() : principal;
        model = Objects.requireNonNull(model, "model");
    }
}
