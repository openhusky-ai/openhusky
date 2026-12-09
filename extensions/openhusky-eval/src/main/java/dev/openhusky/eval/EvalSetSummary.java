package dev.openhusky.eval;

/**
 * Suite-wide aggregate KPIs for an {@link EvalSetReport}.
 */
public record EvalSetSummary(
        int totalCases,
        int passedAtKCount,
        int passedPowerKCount,
        double overallPassAtKRate,
        double overallPassPowerKRate,
        double averageScore,
        long latencyP50Ms,
        long latencyP95Ms,
        long totalDurationMs,
        int totalAgentInputTokens,
        int totalAgentOutputTokens,
        int totalAgentTokens,
        int totalJudgeTokens
) {}
