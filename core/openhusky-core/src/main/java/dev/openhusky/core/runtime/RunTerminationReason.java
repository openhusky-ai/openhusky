package dev.openhusky.core.runtime;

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
    /** The run was cooperatively cancelled via {@link dev.openhusky.ai.provider.AbortSignal}. */
    ABORTED,
    /** The run suspended cleanly at a HITL tool approval boundary (see {@link RunResult#pendingApproval()}). */
    SUSPENDED_WAITING_APPROVAL,
    /** The incoming prompt was queued onto an already-active run via {@link ConcurrentRunPolicy}. */
    QUEUED,
    /** The run was halted by loop/progress protection (e.g. {@code DoomLoopGuardInterceptor}) due to lack of progress. */
    NO_PROGRESS,
    /** The run was halted because an {@link dev.openhusky.core.guardrail.InputGuardrail} or {@link dev.openhusky.core.guardrail.OutputStreamGuardrail} returned {@code Block}. */
    GUARDRAIL_BLOCKED,
    /** The run was halted mid-run because {@link dev.openhusky.core.quota.QuotaPolicy#checkBeforeStep} returned {@code Deny}. */
    QUOTA_EXCEEDED,
    /** The run terminated with an unhandled error. */
    ERROR
}
