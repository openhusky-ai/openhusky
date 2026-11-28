package io.github.huskyruntime.core.tool;

import io.github.huskyruntime.ai.model.ToolSpec;

import java.util.Map;

/**
 * Core tool SPI implemented by built-in tools, domain business tools, and MCP tool bridges.
 */
public interface AgentTool {

    ToolSpec spec();

    default ToolExecutionMode executionMode() {
        return ToolExecutionMode.SEQUENTIAL;
    }

    ToolResult execute(ToolContext context, Map<String, Object> arguments);
}
