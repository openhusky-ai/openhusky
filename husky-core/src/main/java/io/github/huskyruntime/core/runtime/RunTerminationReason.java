package io.github.huskyruntime.core.runtime;

/**
 * Explicit reason why an {@link AgentSession} run terminated.
 */
public enum RunTerminationReason {
    /** The model finished normally with no remaining tool calls or follow-ups. */
    COMPLETED,
    /** The run hit {@link AgentRuntime#maxStepsPerTurn()}. */
    MAX_STEPS,
    /** The run reached {@link AgentRuntime#maxTotalTokensPerRun()}. */
    TOKEN_BUDGET_EXHAUSTED,
    /** The run exceeded {@link AgentRuntime#maxRunDuration()}. */
    DURATION_BUDGET_EXHAUSTED,
    /** The model itself stopped because its per-response output token limit was reached. */
    MODEL_MAX_TOKENS,
    /** The run was cooperatively cancelled via {@link io.github.huskyruntime.ai.provider.AbortSignal}. */
    ABORTED,
    /** The run terminated with an unhandled error. */
    ERROR
}
