package io.github.huskyruntime.ai.model;

/**
 * Normalized streaming events emitted by {@link io.github.huskyruntime.ai.provider.LlmProvider}.
 */
public sealed interface StreamEvent permits
        StreamEvent.TextDelta,
        StreamEvent.ThinkingDelta,
        StreamEvent.ToolCallStart,
        StreamEvent.ToolCallDelta,
        StreamEvent.ToolCallEnd,
        StreamEvent.UsageDelta,
        StreamEvent.RetryScheduled,
        StreamEvent.Done,
        StreamEvent.Error {

    record TextDelta(String delta) implements StreamEvent {}

    record ThinkingDelta(String delta) implements StreamEvent {}

    record ToolCallStart(int index, String id, String name) implements StreamEvent {}

    record ToolCallDelta(int index, String id, String argumentsDelta) implements StreamEvent {}

    record ToolCallEnd(int index, ContentBlock.ToolCallBlock toolCall) implements StreamEvent {}

    record UsageDelta(TokenUsage usage) implements StreamEvent {}

    record RetryScheduled(int attempt, int maxRetries, long delayMs, String reason) implements StreamEvent {}

    record Done(ChatResponse response) implements StreamEvent {}

    record Error(String message, Throwable cause) implements StreamEvent {}
}
