package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.core.tool.Principal;

import java.util.Optional;

/**
 * Optional resolver invoked by {@link AgentRuntime#openSession(String, Principal)} to automatically
 * rehydrate a persisted {@link dev.openhusky.session.SessionEntry.ModelChangeEntry} into an active
 * {@link AgentSession.ModelBinding} when a session hops across pods or restarts.
 */
@FunctionalInterface
public interface ModelBindingResolver {

    Optional<AgentSession.ModelBinding> resolve(
            String providerId,
            String modelId,
            ReasoningEffort reasoningEffort,
            Principal principal
    );
}
