package dev.openhusky.eval;

import java.util.List;
import java.util.Objects;

/**
 * Aggregated evaluation metrics across {@code k} trials of one {@link EvalCase}, including
 * {@code pass@k} (capability: at least 1 of {@code k} trials passed) and {@code pass^k}
 * (reliability: all {@code k} trials passed).
 */
public record EvalCaseReport(
        String caseId,
        int trials,
        int passedTrials,
        boolean passAtK,
        boolean passPowerK,
        double passRate,
        double averageScore,
        List<TrialResult> trialResults
) {
    public EvalCaseReport {
        caseId = Objects.requireNonNull(caseId, "caseId");
        trialResults = trialResults == null ? List.of() : List.copyOf(trialResults);
    }
}
