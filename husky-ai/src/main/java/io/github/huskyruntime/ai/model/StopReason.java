package io.github.huskyruntime.ai.model;

public enum StopReason {
    END_TURN,
    TOOL_USE,
    MAX_TOKENS,
    ABORTED,
    CONTEXT_OVERFLOW,
    ERROR
}
