package io.github.huskyruntime.core.runtime;

import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;

import java.util.Objects;

/**
 * Final outcome of a completed {@link AgentSession#prompt(String)} run.
 */
public record RunResult(
        String sessionId,
        String runId,
        Message.AssistantMessage finalMessage,
        StopReason stopReason,
        TokenUsage totalUsage,
        int turnsExecuted,
        int stepsExecuted
) {
    public RunResult {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        runId = Objects.requireNonNull(runId, "runId");
        stopReason = stopReason == null ? StopReason.END_TURN : stopReason;
        totalUsage = totalUsage == null ? TokenUsage.ZERO : totalUsage;
    }

    public String finalText() {
        return finalMessage != null ? finalMessage.plainText() : "";
    }
}
