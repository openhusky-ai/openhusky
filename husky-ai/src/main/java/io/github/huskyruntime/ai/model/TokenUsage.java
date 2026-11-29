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

    /**
     * Total prompt tokens processed by the model, including cache read and cache write tokens.
     */
    public int totalInputTokens() {
        return inputTokens + cacheReadTokens + cacheWriteTokens;
    }

    /**
     * Total tokens processed in this step/run, including uncached input, cache read, cache write, and output tokens.
     */
    public int totalTokens() {
        return totalInputTokens() + outputTokens;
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
