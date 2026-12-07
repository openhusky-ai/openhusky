package dev.openhusky.cluster.jdbc.agui;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiEventType;
import dev.openhusky.ai.transport.ProviderConfig;

/**
 * JSON codec mapping persisted {@link AgUiEventType} names to concrete {@link AgUiEvent}
 * subtypes for {@link JdbcEventStreamLog}.
 */
final class JdbcAgUiEventCodec {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper()
            .copy()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private JdbcAgUiEventCodec() {}

    static AgUiEvent decode(String eventTypeName, String payloadJson) {
        AgUiEventType type = AgUiEventType.valueOf(eventTypeName);
        Class<? extends AgUiEvent> targetClass = switch (type) {
            case RUN_STARTED -> AgUiEvent.RunStarted.class;
            case RUN_FINISHED -> AgUiEvent.RunFinished.class;
            case RUN_ERROR -> AgUiEvent.RunError.class;
            case STEP_STARTED -> AgUiEvent.StepStarted.class;
            case STEP_FINISHED -> AgUiEvent.StepFinished.class;
            case TEXT_MESSAGE_START -> AgUiEvent.TextMessageStart.class;
            case TEXT_MESSAGE_CONTENT -> AgUiEvent.TextMessageContent.class;
            case TEXT_MESSAGE_END -> AgUiEvent.TextMessageEnd.class;
            case REASONING_START -> AgUiEvent.ReasoningStart.class;
            case REASONING_MESSAGE_START -> AgUiEvent.ReasoningMessageStart.class;
            case REASONING_MESSAGE_CONTENT -> AgUiEvent.ReasoningMessageContent.class;
            case REASONING_MESSAGE_END -> AgUiEvent.ReasoningMessageEnd.class;
            case REASONING_END -> AgUiEvent.ReasoningEnd.class;
            case TOOL_CALL_START -> AgUiEvent.ToolCallStart.class;
            case TOOL_CALL_ARGS -> AgUiEvent.ToolCallArgs.class;
            case TOOL_CALL_END -> AgUiEvent.ToolCallEnd.class;
            case TOOL_CALL_RESULT -> AgUiEvent.ToolCallResult.class;
            case STATE_SNAPSHOT -> AgUiEvent.StateSnapshot.class;
            case STATE_DELTA -> AgUiEvent.StateDelta.class;
            case MESSAGES_SNAPSHOT -> AgUiEvent.MessagesSnapshot.class;
            case CUSTOM -> AgUiEvent.Custom.class;
        };
        try {
            return MAPPER.readValue(payloadJson, targetClass);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize AG-UI event of type " + eventTypeName, e);
        }
    }
}
