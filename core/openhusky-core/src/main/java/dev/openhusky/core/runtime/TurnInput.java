package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.Message;
import dev.openhusky.core.guardrail.InputGuardrail;

import java.util.List;

record TurnInput(Message.UserMessage message, InputGuardrail.Source source, List<String> commandIds, int skippedCount) {
    TurnInput(Message.UserMessage message, InputGuardrail.Source source) {
        this(message, source, message.metadata().containsKey(ControlPlaneBridge.META_CONSUMED_COMMAND_IDS)
                ? ControlPlaneBridge.extractConsumedCommandIds(message) : List.of(), 0);
    }
}
