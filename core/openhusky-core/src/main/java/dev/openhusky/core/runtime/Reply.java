package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;

record Reply(String entryId, Message.AssistantMessage message, StopReason stop, boolean doomLoopBroken) {}
