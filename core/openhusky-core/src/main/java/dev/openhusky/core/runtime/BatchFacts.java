package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;

import java.util.List;

record BatchFacts(List<ContentBlock.ToolCallBlock> calls, Message.ToolMessage message, int skippedCount,
                  boolean steered, String handoffTargetProfileId) {}
