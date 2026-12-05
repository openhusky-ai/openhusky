package dev.openhusky.spring;

import dev.openhusky.core.runtime.AgentRuntime;

/**
 * Callback interface for customizing the auto-configured {@link AgentRuntime.Builder}
 * before {@link AgentRuntime.Builder#build()} is invoked.
 */
@FunctionalInterface
public interface AgentRuntimeCustomizer {

    /**
     * Customize the given {@link AgentRuntime.Builder}.
     *
     * @param builder the runtime builder to customize
     */
    void customize(AgentRuntime.Builder builder);
}
