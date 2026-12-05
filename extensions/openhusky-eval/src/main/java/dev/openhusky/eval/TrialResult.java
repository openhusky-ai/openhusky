package dev.openhusky.eval;

/**
 * Result of a single trial executed inside {@link EvalRunner}.
 */
public record TrialResult(
        int trialIndex,
        TrajectoryCassette cassette,
        GradeResult grade,
        long durationMs,
        String error
) {
    public TrialResult {
        grade = grade != null ? grade : GradeResult.fail(error != null ? error : "Trial failed");
        durationMs = Math.max(0L, durationMs);
    }

    public boolean passed() {
        return error == null && grade.passed();
    }
}
