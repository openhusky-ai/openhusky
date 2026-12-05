package dev.openhusky.core.interceptor;

import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;

import java.util.Map;

/**
 * Strongly-typed waterfall interceptor around every tool execution (inspired by dsh's tools/* pipeline).
 * Used for permissions, approval gates, rate limits, output offloading, redaction, and audit logging.
 */
@FunctionalInterface
public interface ToolInterceptor {

    ToolResult intercept(Invocation invocation, Chain next);

    record Invocation(
            AgentTool tool,
            ToolContext context,
            Map<String, Object> arguments
    ) {
        public Invocation withArguments(Map<String, Object> updatedArgs) {
            return new Invocation(tool, context, updatedArgs);
        }
    }

    @FunctionalInterface
    interface Chain {
        ToolResult proceed(Invocation invocation);
    }
}
