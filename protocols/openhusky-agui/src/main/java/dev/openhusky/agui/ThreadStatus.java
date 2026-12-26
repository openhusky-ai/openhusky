package dev.openhusky.agui;

import java.util.Objects;

/**
 * Snapshot of a thread's execution status returned by {@link AgUiRunner#getThreadStatus}
 * and {@code GET /threads/{threadId}/status}.
 */
public record ThreadStatus(
        String threadId,
        State state,
        String activeRunId,
        PendingApprovalSummary pendingApproval
) {

    public enum State {
        IDLE,
        RUNNING,
        SUSPENDED_WAITING_APPROVAL,
        SUSPENDED_WAITING_INTERACTION
    }

    public record PendingApprovalSummary(
            String approvalId,
            String runId,
            String toolCallId,
            String toolName,
            String argumentsJson,
            String reason
    ) {
        public PendingApprovalSummary {
            approvalId = Objects.requireNonNull(approvalId, "approvalId");
            toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
            toolName = Objects.requireNonNull(toolName, "toolName");
        }
    }

    public ThreadStatus {
        threadId = Objects.requireNonNull(threadId, "threadId");
        state = Objects.requireNonNull(state, "state");
    }
}
