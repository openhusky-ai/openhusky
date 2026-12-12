package dev.openhusky.core.durable;

/**
 * Thrown when an operator attempts {@link DurableTurnRuntime#reconcileUnknownEffect} without
 * authorization under {@link TurnReconciliationPolicy} (which defaults to fail-closed deny-all,
 * RFC-028 §6.2, §8).
 */
public final class ReconciliationDeniedException extends DurableException {

    private final String turnId;
    private final ToolInvocationId invocationId;

    public ReconciliationDeniedException(String turnId, ToolInvocationId invocationId) {
        super("RECONCILIATION_DENIED",
                "Operator is not authorized to reconcile unknown tool effect '" + invocationId
                        + "' on turn '" + turnId + "'");
        this.turnId = turnId;
        this.invocationId = invocationId;
    }

    public String turnId() {
        return turnId;
    }

    public ToolInvocationId invocationId() {
        return invocationId;
    }
}
