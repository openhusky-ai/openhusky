package dev.openhusky.eval;

import java.util.List;
import java.util.Map;

/**
 * Lean, JSON-serializable summary of a single trial execution inside {@link EvalSetCaseReport}.
 */
public record EvalSetTrialSummary(
        int trialIndex,
        boolean passed,
        double score,
        String reason,
        Map<String, Object> gradeDetails,
        long durationMs,
        int stepsCount,
        int agentTotalTokens,
        int judgeTotalTokens,
        String terminationReason,
        String finalAssistantText,
        List<String> toolCallSignatures,
        List<RecordedToolCallSummary> toolCalls,
        String error
) {
    public EvalSetTrialSummary {
        reason = reason == null ? "" : reason;
        gradeDetails = TrajectoryCassette.unmodifiableMap(gradeDetails);
        durationMs = Math.max(0L, durationMs);
        stepsCount = Math.max(0, stepsCount);
        agentTotalTokens = Math.max(0, agentTotalTokens);
        judgeTotalTokens = Math.max(0, judgeTotalTokens);
        finalAssistantText = finalAssistantText == null ? "" : finalAssistantText;
        toolCallSignatures = toolCallSignatures == null ? List.of() : List.copyOf(toolCallSignatures);
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }
}
