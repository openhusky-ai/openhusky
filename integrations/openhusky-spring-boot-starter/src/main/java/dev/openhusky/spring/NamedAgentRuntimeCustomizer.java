package dev.openhusky.spring;

import dev.openhusky.core.runtime.AgentRuntime;

/**
 * Callback interface for customizing a named {@link AgentRuntime.Builder} (and the single
 * {@code "default"} builder in single-agent mode) during auto-configuration.
 */
@FunctionalInterface
public interface NamedAgentRuntimeCustomizer {

    /**
     * Customizes the {@link AgentRuntime.Builder} for the given agent name.
     *
     * @param agentName agent registry name (or {@code "default"} in single-agent mode)
     * @param builder   runtime builder to customize
     */
    void customize(String agentName, AgentRuntime.Builder builder);
}
