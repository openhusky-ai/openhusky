package dev.openhusky.core.tool;

import dev.openhusky.ai.model.ToolSpec;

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
     * Whether a clean, successful execution of this tool allows closing the current turn without
     * another LLM round-trip (e.g. UI presentation tools such as {@code present_products} or
     * {@code present_suggestions}).
     *
     * <p>The turn only closes early when <em>every</em> tool call in the step's batch succeeds
     * ({@code !isError}) and declares {@code endsTurnOnSuccess() == true}, with no pending approval,
     * mid-turn steering, or structured-output finalization.</p>
     */
    default boolean endsTurnOnSuccess() {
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
