package io.github.huskyruntime.ai.model;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Exact USD cost breakdown for one or more LLM invocations.
 */
public record CostBreakdown(
        BigDecimal inputCostUsd,
        BigDecimal outputCostUsd,
        BigDecimal cacheReadCostUsd,
        BigDecimal cacheWriteCostUsd
) {
    private static final BigDecimal ONE_MILLION = BigDecimal.valueOf(1_000_000L);
    public static final CostBreakdown ZERO = new CostBreakdown(
            BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);

    public CostBreakdown {
        inputCostUsd = inputCostUsd == null ? BigDecimal.ZERO : inputCostUsd;
        outputCostUsd = outputCostUsd == null ? BigDecimal.ZERO : outputCostUsd;
        cacheReadCostUsd = cacheReadCostUsd == null ? BigDecimal.ZERO : cacheReadCostUsd;
        cacheWriteCostUsd = cacheWriteCostUsd == null ? BigDecimal.ZERO : cacheWriteCostUsd;
    }

    public BigDecimal totalCostUsd() {
        return inputCostUsd.add(outputCostUsd).add(cacheReadCostUsd).add(cacheWriteCostUsd);
    }

    public CostBreakdown plus(CostBreakdown other) {
        if (other == null) {
            return this;
        }
        return new CostBreakdown(
                inputCostUsd.add(other.inputCostUsd),
                outputCostUsd.add(other.outputCostUsd),
                cacheReadCostUsd.add(other.cacheReadCostUsd),
                cacheWriteCostUsd.add(other.cacheWriteCostUsd)
        );
    }

    public static CostBreakdown calculate(ModelSpec.Pricing pricing, TokenUsage usage) {
        if (pricing == null || usage == null) {
            return ZERO;
        }
        return new CostBreakdown(
                cost(usage.inputTokens(), pricing.inputPerMillionUsd()),
                cost(usage.outputTokens(), pricing.outputPerMillionUsd()),
                cost(usage.cacheReadTokens(), pricing.cacheReadPerMillionUsd()),
                cost(usage.cacheWriteTokens(), pricing.cacheWritePerMillionUsd())
        );
    }

    private static BigDecimal cost(int tokens, double perMillionUsd) {
        if (tokens <= 0 || perMillionUsd <= 0.0) {
            return BigDecimal.ZERO;
        }
        return BigDecimal.valueOf(tokens)
                .multiply(BigDecimal.valueOf(perMillionUsd))
                .divide(ONE_MILLION, 8, RoundingMode.HALF_UP);
    }
}
