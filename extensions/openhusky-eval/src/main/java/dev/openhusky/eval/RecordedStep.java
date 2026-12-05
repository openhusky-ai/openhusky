package dev.openhusky.eval;

import dev.openhusky.ai.model.ChatResponse;

import java.time.Instant;

/**
 * Immutable record of one LLM reasoning step inside a {@link TrajectoryCassette}.
 */
public record RecordedStep(
        int stepIndex,
        Instant startedAt,
        long durationMs,
        long ttftMs,
        long generationMs,
        RecordedRequest request,
        ChatResponse response,
        String errorType,
        String errorMessage
) {
    public RecordedStep {
        startedAt = startedAt == null ? Instant.now() : startedAt;
        durationMs = Math.max(0L, durationMs);
        ttftMs = Math.max(0L, ttftMs);
        generationMs = Math.max(0L, generationMs);
    }

    public boolean hasError() {
        return errorType != null || errorMessage != null;
    }

    public RecordedStep withTimings(long updatedDurationMs, long updatedTtftMs, long updatedGenerationMs) {
        return new RecordedStep(
                stepIndex,
                startedAt,
                Math.max(0L, updatedDurationMs),
                Math.max(0L, updatedTtftMs),
                Math.max(0L, updatedGenerationMs),
                request,
                response,
                errorType,
                errorMessage
        );
    }
}
