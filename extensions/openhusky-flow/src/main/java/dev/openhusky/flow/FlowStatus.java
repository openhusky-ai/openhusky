package dev.openhusky.flow;

/**
 * Terminal execution status of a {@link FlowNode} or root flow run.
 */
public enum FlowStatus {
    COMPLETED,
    SUSPENDED_WAITING_APPROVAL,
    ABORTED,
    FAILED
}
