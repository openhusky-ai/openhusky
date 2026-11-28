package io.github.huskyruntime.ai.model;

import java.util.Objects;

/**
 * Aggregated result of a completed or streamed model invocation.
 */
public record ChatResponse(
        Message.AssistantMessage message,
        StopReason stopReason,
        TokenUsage usage,
        String modelId
) {
    public ChatResponse {
        message = Objects.requireNonNull(message, "message");
        stopReason = stopReason == null ? StopReason.END_TURN : stopReason;
        usage = usage == null ? TokenUsage.ZERO : usage;
        modelId = modelId == null ? "" : modelId;
    }
}
