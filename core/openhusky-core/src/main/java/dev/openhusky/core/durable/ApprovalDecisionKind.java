package dev.openhusky.core.durable;

/**
 * Unified persisted decision kind in {@link ApprovalStore} ({@code openhusky_approvals}, RFC-028 §6.3).
 */
public enum ApprovalDecisionKind {
    APPROVED,
    REJECTED,
    CANCELLED
}
