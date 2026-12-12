package dev.openhusky.core.durable;

/**
 * Operator reconciliation action for a tool invocation with uncertain external side effects (RFC-028 §6.2).
 */
public enum ReconciliationResolutionType {
    SUPPLY_RESULT,
    ALLOW_RETRY,
    FAIL_TO_MODEL,
    CANCEL_TURN
}
