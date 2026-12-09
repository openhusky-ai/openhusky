package dev.openhusky.eval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic A/B comparison between a baseline {@link EvalSetReport} and a candidate {@link EvalSetReport},
 * classifying Regressions, Improvements, Unchanged Pass/Fail, Added, and Removed cases.
 */
public record EvalSetDiff(
        String baselineLabel,
        String candidateLabel,
        double passAtKRateDelta,
        double passPowerKRateDelta,
        double averageScoreDelta,
        long latencyP50DeltaMs,
        long latencyP95DeltaMs,
        int totalAgentTokensDelta,
        int totalJudgeTokensDelta,
        List<CaseDiff> regressions,
        List<CaseDiff> improvements,
        List<CaseDiff> unchangedPass,
        List<CaseDiff> unchangedFail,
        List<CaseDiff> added,
        List<CaseDiff> removed
) {
    public enum GateMode {
        PASS_POWER_K,
        PASS_AT_K
    }

    public enum Status {
        REGRESSION,
        IMPROVEMENT,
        UNCHANGED_PASS,
        UNCHANGED_FAIL,
        ADDED,
        REMOVED
    }

    public record CaseDiff(
            String caseId,
            Status status,
            EvalSetCaseReport baseline,
            EvalSetCaseReport candidate,
            double scoreDelta,
            long latencyDeltaMs,
            int tokensDelta
    ) {}

    public EvalSetDiff {
        baselineLabel = baselineLabel == null ? "" : baselineLabel;
        candidateLabel = candidateLabel == null ? "" : candidateLabel;
        regressions = regressions == null ? List.of() : List.copyOf(regressions);
        improvements = improvements == null ? List.of() : List.copyOf(improvements);
        unchangedPass = unchangedPass == null ? List.of() : List.copyOf(unchangedPass);
        unchangedFail = unchangedFail == null ? List.of() : List.copyOf(unchangedFail);
        added = added == null ? List.of() : List.copyOf(added);
        removed = removed == null ? List.of() : List.copyOf(removed);
    }

    public static EvalSetDiff compute(EvalSetReport baseline, EvalSetReport candidate) {
        return compute(baseline, candidate, GateMode.PASS_POWER_K);
    }

    public static EvalSetDiff compute(EvalSetReport baseline, EvalSetReport candidate, GateMode gateMode) {
        Objects.requireNonNull(baseline, "baseline");
        Objects.requireNonNull(candidate, "candidate");
        GateMode effectiveMode = gateMode != null ? gateMode : GateMode.PASS_POWER_K;

        Map<String, EvalSetCaseReport> baseById = new LinkedHashMap<>();
        for (EvalSetCaseReport c : baseline.cases()) {
            baseById.put(c.caseId(), c);
        }
        Map<String, EvalSetCaseReport> candById = new LinkedHashMap<>();
        for (EvalSetCaseReport c : candidate.cases()) {
            candById.put(c.caseId(), c);
        }

        List<CaseDiff> regressions = new ArrayList<>();
        List<CaseDiff> improvements = new ArrayList<>();
        List<CaseDiff> unchangedPass = new ArrayList<>();
        List<CaseDiff> unchangedFail = new ArrayList<>();
        List<CaseDiff> added = new ArrayList<>();
        List<CaseDiff> removed = new ArrayList<>();

        for (EvalSetCaseReport candCase : candidate.cases()) {
            EvalSetCaseReport baseCase = baseById.get(candCase.caseId());
            if (baseCase == null) {
                added.add(new CaseDiff(
                        candCase.caseId(),
                        Status.ADDED,
                        null,
                        candCase,
                        candCase.averageScore(),
                        candCase.medianDurationMs(),
                        candCase.totalAgentTokens()
                ));
                continue;
            }
            boolean basePass = effectiveMode == GateMode.PASS_AT_K ? baseCase.passAtK() : baseCase.passPowerK();
            boolean candPass = effectiveMode == GateMode.PASS_AT_K ? candCase.passAtK() : candCase.passPowerK();

            double scoreDelta = candCase.averageScore() - baseCase.averageScore();
            long latencyDelta = candCase.medianDurationMs() - baseCase.medianDurationMs();
            int tokensDelta = candCase.totalAgentTokens() - baseCase.totalAgentTokens();

            Status status;
            if (basePass && !candPass) {
                status = Status.REGRESSION;
                regressions.add(new CaseDiff(candCase.caseId(), status, baseCase, candCase, scoreDelta, latencyDelta, tokensDelta));
            } else if (!basePass && candPass) {
                status = Status.IMPROVEMENT;
                improvements.add(new CaseDiff(candCase.caseId(), status, baseCase, candCase, scoreDelta, latencyDelta, tokensDelta));
            } else if (basePass) {
                status = Status.UNCHANGED_PASS;
                unchangedPass.add(new CaseDiff(candCase.caseId(), status, baseCase, candCase, scoreDelta, latencyDelta, tokensDelta));
            } else {
                status = Status.UNCHANGED_FAIL;
                unchangedFail.add(new CaseDiff(candCase.caseId(), status, baseCase, candCase, scoreDelta, latencyDelta, tokensDelta));
            }
        }

        for (EvalSetCaseReport baseCase : baseline.cases()) {
            if (!candById.containsKey(baseCase.caseId())) {
                removed.add(new CaseDiff(
                        baseCase.caseId(),
                        Status.REMOVED,
                        baseCase,
                        null,
                        -baseCase.averageScore(),
                        -baseCase.medianDurationMs(),
                        -baseCase.totalAgentTokens()
                ));
            }
        }

        EvalSetSummary baseSum = baseline.summary();
        EvalSetSummary candSum = candidate.summary();
        String baseLabel = !baseline.candidateLabel().isBlank() ? baseline.candidateLabel() : "baseline";
        String candLabel = !candidate.candidateLabel().isBlank() ? candidate.candidateLabel() : "candidate";

        return new EvalSetDiff(
                baseLabel,
                candLabel,
                candSum.overallPassAtKRate() - baseSum.overallPassAtKRate(),
                candSum.overallPassPowerKRate() - baseSum.overallPassPowerKRate(),
                candSum.averageScore() - baseSum.averageScore(),
                candSum.latencyP50Ms() - baseSum.latencyP50Ms(),
                candSum.latencyP95Ms() - baseSum.latencyP95Ms(),
                candSum.totalAgentTokens() - baseSum.totalAgentTokens(),
                candSum.totalJudgeTokens() - baseSum.totalJudgeTokens(),
                regressions,
                improvements,
                unchangedPass,
                unchangedFail,
                added,
                removed
        );
    }

    public boolean hasRegressions() {
        return !regressions.isEmpty();
    }
}
