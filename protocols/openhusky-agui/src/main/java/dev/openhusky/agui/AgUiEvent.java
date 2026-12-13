package dev.openhusky.agui;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.openhusky.core.durable.DurableErrorSanitizer;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Sealed AG-UI v1.0 protocol event hierarchy.
 */
public sealed interface AgUiEvent permits
        AgUiEvent.RunStarted,
        AgUiEvent.RunFinished,
        AgUiEvent.RunError,
        AgUiEvent.StepStarted,
        AgUiEvent.StepFinished,
        AgUiEvent.TextMessageStart,
        AgUiEvent.TextMessageContent,
        AgUiEvent.TextMessageEnd,
        AgUiEvent.ReasoningStart,
        AgUiEvent.ReasoningMessageStart,
        AgUiEvent.ReasoningMessageContent,
        AgUiEvent.ReasoningMessageEnd,
        AgUiEvent.ReasoningEnd,
        AgUiEvent.ToolCallStart,
        AgUiEvent.ToolCallArgs,
        AgUiEvent.ToolCallEnd,
        AgUiEvent.ToolCallResult,
        AgUiEvent.StateSnapshot,
        AgUiEvent.StateDelta,
        AgUiEvent.MessagesSnapshot,
        AgUiEvent.Custom {

    @JsonProperty("type")
    AgUiEventType type();

    long timestamp();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    Map<String, Object> metadata();

    private static Map<String, Object> normalizeMap(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(map));
    }

    record RunStarted(
            String threadId,
            String runId,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public RunStarted {
            threadId = Objects.requireNonNull(threadId, "threadId");
            runId = Objects.requireNonNull(runId, "runId");
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.RUN_STARTED;
        }
    }

    record RunFinished(
            String threadId,
            String runId,
            String outcome,
            Object result,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> usage,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public RunFinished {
            threadId = Objects.requireNonNull(threadId, "threadId");
            runId = Objects.requireNonNull(runId, "runId");
            outcome = (outcome == null || outcome.isBlank()) ? "success" : outcome;
            usage = normalizeMap(usage);
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.RUN_FINISHED;
        }
    }

    record RunError(
            String message,
            String code,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public RunError {
            message = Objects.requireNonNullElse(DurableErrorSanitizer.sanitizeMessage(message), "Unknown error");
            code = DurableErrorSanitizer.sanitizeMessage(code);
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.RUN_ERROR;
        }
    }

    record StepStarted(
            String stepName,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public StepStarted {
            stepName = Objects.requireNonNull(stepName, "stepName");
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.STEP_STARTED;
        }
    }

    record StepFinished(
            String stepName,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public StepFinished {
            stepName = Objects.requireNonNull(stepName, "stepName");
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.STEP_FINISHED;
        }
    }

    record TextMessageStart(
            String messageId,
            String role,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public TextMessageStart {
            messageId = Objects.requireNonNull(messageId, "messageId");
            role = (role == null || role.isBlank()) ? "assistant" : role;
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.TEXT_MESSAGE_START;
        }
    }

    record TextMessageContent(
            String messageId,
            String delta,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public TextMessageContent {
            messageId = Objects.requireNonNull(messageId, "messageId");
            delta = delta == null ? "" : delta;
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.TEXT_MESSAGE_CONTENT;
        }
    }

    record TextMessageEnd(
            String messageId,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public TextMessageEnd {
            messageId = Objects.requireNonNull(messageId, "messageId");
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.TEXT_MESSAGE_END;
        }
    }

    record ReasoningStart(
            String messageId,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public ReasoningStart {
            messageId = Objects.requireNonNull(messageId, "messageId");
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.REASONING_START;
        }
    }

    record ReasoningMessageStart(
            String messageId,
            String role,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public ReasoningMessageStart {
            messageId = Objects.requireNonNull(messageId, "messageId");
            role = "reasoning";
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.REASONING_MESSAGE_START;
        }
    }

    record ReasoningMessageContent(
            String messageId,
            String delta,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public ReasoningMessageContent {
            messageId = Objects.requireNonNull(messageId, "messageId");
            delta = delta == null ? "" : delta;
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.REASONING_MESSAGE_CONTENT;
        }
    }

    record ReasoningMessageEnd(
            String messageId,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public ReasoningMessageEnd {
            messageId = Objects.requireNonNull(messageId, "messageId");
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.REASONING_MESSAGE_END;
        }
    }

    record ReasoningEnd(
            String messageId,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public ReasoningEnd {
            messageId = Objects.requireNonNull(messageId, "messageId");
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.REASONING_END;
        }
    }

    record ToolCallStart(
            String toolCallId,
            String toolCallName,
            String parentMessageId,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public ToolCallStart {
            toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
            toolCallName = Objects.requireNonNull(toolCallName, "toolCallName");
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.TOOL_CALL_START;
        }
    }

    record ToolCallArgs(
            String toolCallId,
            String delta,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public ToolCallArgs {
            toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
            delta = delta == null ? "" : delta;
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.TOOL_CALL_ARGS;
        }
    }

    record ToolCallEnd(
            String toolCallId,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public ToolCallEnd {
            toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.TOOL_CALL_END;
        }
    }

    record ToolCallResult(
            String messageId,
            String toolCallId,
            String content,
            String role,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public ToolCallResult {
            messageId = Objects.requireNonNull(messageId, "messageId");
            toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
            content = content == null ? "" : content;
            role = (role == null || role.isBlank()) ? "tool" : role;
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.TOOL_CALL_RESULT;
        }
    }

    record StateSnapshot(
            Map<String, Object> snapshot,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public StateSnapshot {
            snapshot = normalizeMap(snapshot);
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.STATE_SNAPSHOT;
        }
    }

    record StateDelta(
            List<JsonPatchOp> delta,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public StateDelta {
            delta = delta == null ? List.of() : List.copyOf(delta);
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.STATE_DELTA;
        }
    }

    record MessagesSnapshot(
            List<Map<String, Object>> messages,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public MessagesSnapshot {
            messages = messages == null ? List.of() : List.copyOf(messages);
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.MESSAGES_SNAPSHOT;
        }
    }

    record Custom(
            String name,
            Object value,
            long timestamp,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> metadata
    ) implements AgUiEvent {
        public Custom {
            name = Objects.requireNonNull(name, "name");
            metadata = normalizeMap(metadata);
        }

        @Override
        public AgUiEventType type() {
            return AgUiEventType.CUSTOM;
        }
    }
}
