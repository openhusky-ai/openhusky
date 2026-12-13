package dev.openhusky.core.runtime;

final class TurnMessageMetadata {
    private TurnMessageMetadata() {}

    static final String META_TURN_ID = "openhusky.durable.turnId";
    static final String META_EXECUTION_INCARNATION = "openhusky.durable.executionIncarnation";
    static final String META_STEP = "openhusky.durable.step";
    static final String META_KIND = "openhusky.durable.kind";
    static final String META_CONSUMED_COMMAND_IDS = "openhusky.durable.consumedCommandIds";
    static final String META_DOOM_LOOP_BROKEN = "openhusky.durable.doomLoopBroken";

    static final String KIND_INITIAL_USER = "INITIAL_USER";
    static final String KIND_GUARDRAIL_REDACTED_USER = "GUARDRAIL_REDACTED_USER";
    static final String KIND_GUARDRAIL_REFUSAL = "GUARDRAIL_REFUSAL";
    static final String KIND_ASSISTANT = "ASSISTANT";
    static final String KIND_TOOL_BATCH = "TOOL_BATCH";
    static final String KIND_CLEANUP_TOOL_BATCH = "CLEANUP_TOOL_BATCH";
    static final String KIND_STEER = "STEER";
    static final String KIND_INJECT = "INJECT";
}
