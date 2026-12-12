package dev.openhusky.core.durable;

/**
 * Exhaustive 11-phase deterministic continuation state machine for durable turns (RFC-028 §5.2).
 */
public enum ContinuationPhase {
    INITIAL_INPUT_PENDING,
    MODEL_STEP_PENDING,
    TOOL_BATCH_PENDING,
    APPROVAL_PENDING,
    APPROVAL_DECISION_READY,
    UNKNOWN_EFFECT_PENDING,
    POST_BATCH_PENDING,
    FINALIZATION_PENDING,
    CANCEL_CLEANUP_PENDING,
    FAILURE_CLEANUP_PENDING,
    TERMINAL
}
