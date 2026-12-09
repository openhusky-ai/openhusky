package dev.openhusky.flow;

/**
 * Policy governing sibling branch behavior when a branch in {@link ParallelFlowNode} fails,
 * aborts, or suspends waiting for HITL approval.
 */
public enum FailurePolicy {
    /** Cancel sibling parallel branches immediately via linked {@code AbortSignal} on first non-COMPLETED branch. */
    FAIL_FAST,
    /** Allow all parallel branches to finish (unless parent {@code AbortSignal} fires) and collect every result. */
    COLLECT_ALL
}
