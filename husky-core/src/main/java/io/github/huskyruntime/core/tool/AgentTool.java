package io.github.huskyruntime.core.tool;

import io.github.huskyruntime.ai.model.ToolSpec;

import java.time.Duration;
import java.util.Map;

/**
 * Core tool SPI implemented by built-in tools, domain business tools, and MCP tool bridges.
 */
public interface AgentTool {

    ToolSpec spec();

    default ToolExecutionMode executionMode() {
        return ToolExecutionMode.SEQUENTIAL;
    }

    /**
     * Whether this tool is strictly read-only (performs no state mutation or external side effects).
     * Defaults to {@code false} (fail-closed) unless explicitly declared.
     */
    default boolean readOnly() {
        return false;
    }

    /**
     * Optional per-tool execution timeout; {@code null} inherits {@code AgentRuntime.toolTimeout()}.
     */
    default Duration timeout() {
        return null;
    }

    ToolResult execute(ToolContext context, Map<String, Object> arguments);
}
