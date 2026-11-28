package io.github.huskyruntime.agui;

/**
 * Standard AG-UI v1.0 event discriminator types.
 */
public enum AgUiEventType {
    // Lifecycle
    RUN_STARTED,
    RUN_FINISHED,
    RUN_ERROR,
    STEP_STARTED,
    STEP_FINISHED,

    // Text Messages
    TEXT_MESSAGE_START,
    TEXT_MESSAGE_CONTENT,
    TEXT_MESSAGE_END,

    // Reasoning (AG-UI v1.0)
    REASONING_START,
    REASONING_MESSAGE_START,
    REASONING_MESSAGE_CONTENT,
    REASONING_MESSAGE_END,
    REASONING_END,

    // Tool Calls
    TOOL_CALL_START,
    TOOL_CALL_ARGS,
    TOOL_CALL_END,
    TOOL_CALL_RESULT,

    // State & Messages Sync
    STATE_SNAPSHOT,
    STATE_DELTA,
    MESSAGES_SNAPSHOT,

    // Extensibility
    CUSTOM
}
