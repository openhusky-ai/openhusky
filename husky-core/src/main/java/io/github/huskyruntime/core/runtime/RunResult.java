package io.github.huskyruntime.core.runtime;

import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;

import java.util.Objects;
import java.util.Optional;

/**
 * Final outcome of a completed or aborted {@link AgentSession#prompt(String)} run.
 *
 * <p>{@code finalMessage} may be {@code null} when the run terminated before any assistant message
 * was produced (for example, aborted immediately or budget exhausted on step 1). Callers should
 * prefer {@link #finalMessageOptional()} or {@link #finalText()}.</p>
 */
public record RunResult(
        String sessionId,
        String runId,
        Message.AssistantMessage finalMessage,
        StopReason stopReason,
        RunTerminationReason terminationReason,
        TokenUsage totalUsage,
        int turnsExecuted,
        int stepsExecuted
) {
    public RunResult {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        runId = Objects.requireNonNull(runId, "runId");
        stopReason = stopReason == null ? StopReason.END_TURN : stopReason;
        terminationReason = terminationReason == null ? RunTerminationReason.COMPLETED : terminationReason;
        totalUsage = totalUsage == null ? TokenUsage.ZERO : totalUsage;
    }

    /**
     * Returns the final assistant message if at least one assistant step completed.
     */
    public Optional<Message.AssistantMessage> finalMessageOptional() {
        return Optional.ofNullable(finalMessage);
    }

    public String finalText() {
        return finalMessage != null ? finalMessage.plainText() : "";
    }
}
