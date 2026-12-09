package dev.openhusky.spring;

import dev.openhusky.core.runtime.AgentRuntime;

import java.util.function.Function;

/**
 * Package-private hook allowing optional auto-configurations (such as Skills and MCP) to wrap
 * each agent's effective base system prompt into a dynamic {@link AgentRuntime.SessionContext}
 * supplier without coupling {@code OpenHuskyAutoConfiguration} to optional module types.
 */
@FunctionalInterface
interface SystemPromptDecorator {

    Function<AgentRuntime.SessionContext, String> decorate(String agentName, String baseSystemPrompt);

    default Function<AgentRuntime.SessionContext, String> compose(
            String agentName,
            Function<AgentRuntime.SessionContext, String> previous
    ) {
        if (previous == null) {
            return decorate(agentName, "");
        }
        return ctx -> {
            String upstream = previous.apply(ctx);
            Function<AgentRuntime.SessionContext, String> decorated = decorate(agentName, upstream);
            return decorated != null ? decorated.apply(ctx) : upstream;
        };
    }
}
