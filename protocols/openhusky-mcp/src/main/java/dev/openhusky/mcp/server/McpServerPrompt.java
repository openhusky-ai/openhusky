package dev.openhusky.mcp.server;

import dev.openhusky.mcp.McpModels;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

/**
 * Prompt template definition registered on an {@link McpServer}.
 */
public final class McpServerPrompt {

    private final McpModels.PromptInfo info;
    private final BiFunction<Map<String, String>, McpServerContext, McpModels.PromptResult> handler;

    private McpServerPrompt(McpModels.PromptInfo info,
                            BiFunction<Map<String, String>, McpServerContext, McpModels.PromptResult> handler) {
        this.info = info;
        this.handler = handler;
    }

    public McpModels.PromptInfo info() {
        return info;
    }

    public McpModels.PromptResult render(Map<String, String> arguments, McpServerContext context) {
        McpModels.PromptResult result = handler.apply(arguments == null ? Map.of() : arguments, context);
        return result == null ? new McpModels.PromptResult(info.description(), List.of()) : result;
    }

    public static McpServerPrompt of(
            String name,
            String description,
            List<McpModels.PromptArgument> arguments,
            BiFunction<Map<String, String>, McpServerContext, McpModels.PromptResult> handler
    ) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Prompt name must not be blank");
        }
        Objects.requireNonNull(handler, "handler");
        McpModels.PromptInfo info = new McpModels.PromptInfo(
                name.trim(),
                description,
                arguments == null ? List.of() : List.copyOf(arguments)
        );
        return new McpServerPrompt(info, handler);
    }
}
