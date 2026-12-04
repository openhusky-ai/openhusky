package dev.openhusky.core.runtime;

/**
 * Strategy for handling tools whose {@link dev.openhusky.core.policy.PermissionPolicy}
 * evaluates to {@code REQUIRE_APPROVAL}.
 */
public enum ApprovalMode {
    /**
     * Blocks the current virtual thread waiting on {@link dev.openhusky.core.policy.ApprovalDecision.Handler}.
     * Default for single-node CLI, tests, and local apps.
     */
    BLOCKING,
    /**
     * Persists a durable {@link dev.openhusky.session.SessionEntry.PendingApprovalEntry} checkpoint,
     * emits {@link dev.openhusky.core.event.AgentEvent.ApprovalRequested}, exits cleanly with
     * {@link RunTerminationReason#SUSPENDED_WAITING_APPROVAL}, and releases the thread and session lease
     * immediately so any pod can resume via {@link AgentSession#resumeApproval}.
     */
    SUSPEND
}
