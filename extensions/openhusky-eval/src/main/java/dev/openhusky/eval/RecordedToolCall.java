package dev.openhusky.eval;

import dev.openhusky.core.tool.ToolResult;

import java.util.Objects;

/**
 * Immutable record of a single tool invocation captured during an agent run,
 * including raw/canonical/effective arguments, approval metadata, fine-grained RFC-016 timings,
 * eager-dispatch indicator, and full lossless {@link ToolResult} (preserving {@code null} deletions in {@code stateDelta}).
 */
public record RecordedToolCall(
        int stepIndex,
        String toolCallId,
        String toolName,
        String rawArgumentsJson,
        String canonicalArgumentsJson,
        String effectiveArgumentsJson,
        ApprovalOutcome approvalDecision,
        long approvalWaitMs,
        long executionMs,
        boolean eager,
        ToolResult result,
        String exceptionType,
        String exceptionMessage
) {
    public RecordedToolCall {
        toolCallId = toolCallId == null ? "" : toolCallId;
        toolName = Objects.requireNonNull(toolName, "toolName");
        rawArgumentsJson = (rawArgumentsJson == null || rawArgumentsJson.isBlank()) ? "{}" : rawArgumentsJson;
        canonicalArgumentsJson = (canonicalArgumentsJson == null || canonicalArgumentsJson.isBlank())
                ? CanonicalJson.canonicalize(rawArgumentsJson)
                : canonicalArgumentsJson;
        approvalDecision = approvalDecision == null ? ApprovalOutcome.AUTO_ALLOWED : approvalDecision;
        approvalWaitMs = Math.max(0L, approvalWaitMs);
        executionMs = Math.max(0L, executionMs);
    }

    public boolean hasException() {
        return exceptionType != null || exceptionMessage != null;
    }

    public boolean isError() {
        return hasException() || (result != null && result.isError());
    }
}
