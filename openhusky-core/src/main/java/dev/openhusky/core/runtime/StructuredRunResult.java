package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.TokenUsage;

import java.util.Objects;

/**
 * Typed structured output outcome pairing the deserialized Java value with its underlying {@link RunResult}.
 */
public record StructuredRunResult<T>(
        T value,
        RunResult runResult
) {
    public StructuredRunResult {
        runResult = Objects.requireNonNull(runResult, "runResult");
    }

    public String sessionId() {
        return runResult.sessionId();
    }

    public String runId() {
        return runResult.runId();
    }

    public TokenUsage totalUsage() {
        return runResult.totalUsage();
    }

    public int stepsExecuted() {
        return runResult.stepsExecuted();
    }

    public int turnsExecuted() {
        return runResult.turnsExecuted();
    }

    public long durationMs() {
        return runResult.durationMs();
    }

    public String rawText() {
        return runResult.finalText();
    }
}
