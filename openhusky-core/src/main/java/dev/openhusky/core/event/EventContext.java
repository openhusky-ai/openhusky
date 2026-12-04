package dev.openhusky.core.event;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.core.tool.Principal;

import java.util.Objects;

/**
 * Immutable session context delivered alongside every {@link AgentEvent} to runtime-level listeners.
 *
 * <p>{@code model} may be {@code null} only for out-of-run control events on an unbound BYOK
 * {@link dev.openhusky.core.runtime.AgentSession}; every in-run event ({@code RunStarted} through
 * {@code RunFinished}/{@code RunError}) is guaranteed to carry the resolved non-null {@link ModelSpec}.</p>
 */
public record EventContext(
        String sessionId,
        Principal principal,
        ModelSpec model
) {
    public EventContext {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        principal = principal == null ? Principal.anonymous() : principal;
    }
}
