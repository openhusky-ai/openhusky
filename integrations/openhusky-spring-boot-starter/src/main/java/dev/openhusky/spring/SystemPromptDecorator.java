package dev.openhusky.spring;

import dev.openhusky.core.runtime.AgentRuntime;

import java.util.function.Function;

/**
 * Package-private hook allowing optional auto-configurations (such as Skills) to wrap
 * each agent's effective base system prompt into a dynamic {@link AgentRuntime.SessionContext}
 * supplier without coupling {@code OpenHuskyAutoConfiguration} to optional module types.
 */
@FunctionalInterface
interface SystemPromptDecorator {

    Function<AgentRuntime.SessionContext, String> decorate(String agentName, String baseSystemPrompt);
}
