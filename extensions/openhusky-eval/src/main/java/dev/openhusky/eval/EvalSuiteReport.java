package dev.openhusky.eval;

import java.util.List;

/**
 * Aggregated evaluation report across a suite of {@link EvalCase}s.
 */
public record EvalSuiteReport(
        List<EvalCaseReport> cases
) {
    public EvalSuiteReport {
        cases = cases == null ? List.of() : List.copyOf(cases);
    }

    public double overallPassAtKRate() {
        if (cases.isEmpty()) {
            return 0.0;
        }
        long passed = cases.stream().filter(EvalCaseReport::passAtK).count();
        return (double) passed / cases.size();
    }

    public double overallPassPowerKRate() {
        if (cases.isEmpty()) {
            return 0.0;
        }
        long passed = cases.stream().filter(EvalCaseReport::passPowerK).count();
        return (double) passed / cases.size();
    }

    public boolean allPassedPowerK() {
        return !cases.isEmpty() && cases.stream().allMatch(EvalCaseReport::passPowerK);
    }
}
