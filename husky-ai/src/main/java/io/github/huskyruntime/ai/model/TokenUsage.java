package io.github.huskyruntime.ai.model;

/**
 * Provider-reported token accounting including prompt cache hit/write breakdown.
 */
public record TokenUsage(
        int inputTokens,
        int outputTokens,
        int cacheReadTokens,
        int cacheWriteTokens
) {
    public static final TokenUsage ZERO = new TokenUsage(0, 0, 0, 0);

    public int totalTokens() {
        return inputTokens + outputTokens;
    }

    public TokenUsage plus(TokenUsage other) {
        if (other == null) {
            return this;
        }
        return new TokenUsage(
                inputTokens + other.inputTokens,
                outputTokens + other.outputTokens,
                cacheReadTokens + other.cacheReadTokens,
                cacheWriteTokens + other.cacheWriteTokens
        );
    }
}
