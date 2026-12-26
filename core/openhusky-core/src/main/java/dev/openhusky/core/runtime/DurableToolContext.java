package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.core.durable.DurableOwnership;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.ToolInvocationId;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Package-private durable execution context threaded through {@link ToolBatchExecutor},
 * {@link ToolInvocationRunner}, and {@link ApprovalCheckpointRecovery} so Direct Mode stays
 * zero-overhead ({@code null}) while durable turns execute full write-ahead journaling, atomic
 * commit, and fail-closed unknown-effect handling (RFC-028 §6.1, §6.2).
 */
record DurableToolContext(
        String turnId,
        String sessionId,
        String assistantMessageEntryId,
        int stepIndex,
        DurableOwnership ownership,
        ToolExecutionJournal journal,
        Set<String> retryApprovedCallIds,
        List<ContentBlock.ToolCallBlock> allOriginalCalls,
        String activeApprovalId,
        String executionIncarnation,
        boolean interactionsAllowed,
        String activeProfileId
) {
    DurableToolContext {
        turnId = Objects.requireNonNull(turnId, "turnId");
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        assistantMessageEntryId = Objects.requireNonNull(assistantMessageEntryId, "assistantMessageEntryId");
        ownership = Objects.requireNonNull(ownership, "ownership");
        journal = Objects.requireNonNull(journal, "journal");
        retryApprovedCallIds = retryApprovedCallIds == null ? Set.of() : Set.copyOf(retryApprovedCallIds);
        allOriginalCalls = allOriginalCalls == null ? List.of() : List.copyOf(allOriginalCalls);
    }

    DurableToolContext(
            String turnId,
            String sessionId,
            String assistantMessageEntryId,
            int stepIndex,
            DurableOwnership ownership,
            ToolExecutionJournal journal,
            Set<String> retryApprovedCallIds,
            List<ContentBlock.ToolCallBlock> allOriginalCalls,
            String activeApprovalId,
            String executionIncarnation
    ) {
        this(turnId, sessionId, assistantMessageEntryId, stepIndex, ownership, journal,
                retryApprovedCallIds, allOriginalCalls, activeApprovalId, executionIncarnation, false, null);
    }

    ToolInvocationId invocationIdFor(String toolCallId) {
        return new ToolInvocationId(turnId, assistantMessageEntryId, toolCallId);
    }

    boolean isRetryApproved(String toolCallId) {
        return toolCallId != null && retryApprovedCallIds.contains(toolCallId);
    }

    DurableToolContext withApprovalId(String approvalId) {
        return new DurableToolContext(
                turnId,
                sessionId,
                assistantMessageEntryId,
                stepIndex,
                ownership,
                journal,
                retryApprovedCallIds,
                allOriginalCalls,
                approvalId,
                executionIncarnation,
                interactionsAllowed,
                activeProfileId
        );
    }

    List<ContentBlock.ToolCallBlock> remainingCallsAfter(String toolCallId) {
        if (toolCallId == null || allOriginalCalls.isEmpty()) {
            return List.of();
        }
        for (int i = 0; i < allOriginalCalls.size(); i++) {
            if (toolCallId.equals(allOriginalCalls.get(i).id())) {
                return i + 1 < allOriginalCalls.size()
                        ? List.copyOf(allOriginalCalls.subList(i + 1, allOriginalCalls.size()))
                        : List.of();
            }
        }
        return List.of();
    }
}
