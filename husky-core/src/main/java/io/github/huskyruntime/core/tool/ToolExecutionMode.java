package io.github.huskyruntime.core.tool;

/**
 * Controls how the AgentLoop schedules a tool when multiple tool calls appear in one assistant turn.
 */
public enum ToolExecutionMode {
    /** Read-only / side-effect-free tool that may execute concurrently on virtual threads. */
    PARALLEL_SAFE,
    /** Mutating or interactive tool that executes sequentially in call order. */
    SEQUENTIAL
}
