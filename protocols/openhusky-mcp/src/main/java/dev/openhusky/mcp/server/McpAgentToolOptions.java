package dev.openhusky.mcp.server;

import java.time.Duration;

/**
 * Options controlling how an {@link dev.openhusky.core.runtime.AgentRuntime} is exposed as
 * a first-class MCP tool via {@link McpServer.Builder#agentTool}.
 */
public record McpAgentToolOptions(
        boolean allowSessionResume,
        boolean readOnly,
        Duration timeout,
        boolean forwardProgressEvents,
        boolean includeSessionIdInOutput
) {
    public static McpAgentToolOptions defaults() {
        return new McpAgentToolOptions(true, false, null, true, true);
    }
}
