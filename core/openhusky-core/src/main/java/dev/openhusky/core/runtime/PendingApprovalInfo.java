package dev.openhusky.core.runtime;

import java.util.Objects;

/**
 * Public summary of a suspended HITL approval returned on {@link RunResult#pendingApproval()}
 * when a run terminates with {@link RunTerminationReason#SUSPENDED_WAITING_APPROVAL}.
 */
public record PendingApprovalInfo(
        String approvalId,
        String runId,
        String toolCallId,
        String toolName,
        String argumentsJson,
        String reason
) {
    public PendingApprovalInfo {
        approvalId = Objects.requireNonNull(approvalId, "approvalId");
        toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
        toolName = Objects.requireNonNull(toolName, "toolName");
    }
}
