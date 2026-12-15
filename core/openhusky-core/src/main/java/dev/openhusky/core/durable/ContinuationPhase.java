package dev.openhusky.core.durable;

/**
 * Exhaustive 11-phase deterministic continuation state machine for durable turns (RFC-028 §5.2).
 */
public enum ContinuationPhase {
    PROCESS_INPUT_PENDING,
    CALL_MODEL_PENDING,
    EXECUTE_TOOLS_PENDING,
    APPROVAL_PENDING,
    APPROVAL_DECISION_READY,
    UNKNOWN_EFFECT_PENDING,
    ROUTE_AFTER_TOOLS_PENDING,
    FINALIZATION_PENDING,
    CANCEL_CLEANUP_PENDING,
    FAILURE_CLEANUP_PENDING,
    TERMINAL
}
