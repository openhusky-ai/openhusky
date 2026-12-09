package dev.openhusky.eval;

import java.util.List;
import java.util.Objects;

/**
 * Aggregated per-case evaluation metrics inside {@link EvalSetReport}.
 */
public record EvalSetCaseReport(
        String caseId,
        String description,
        List<String> tags,
        int trials,
        int passedTrials,
        boolean passAtK,
        boolean passPowerK,
        double passRate,
        double averageScore,
        long medianDurationMs,
        int totalAgentTokens,
        int totalJudgeTokens,
        List<EvalSetTrialSummary> trialSummaries
) {
    public EvalSetCaseReport {
        caseId = Objects.requireNonNull(caseId, "caseId");
        description = description == null ? "" : description;
        tags = tags == null ? List.of() : List.copyOf(tags);
        medianDurationMs = Math.max(0L, medianDurationMs);
        totalAgentTokens = Math.max(0, totalAgentTokens);
        totalJudgeTokens = Math.max(0, totalJudgeTokens);
        trialSummaries = trialSummaries == null ? List.of() : List.copyOf(trialSummaries);
    }
}
