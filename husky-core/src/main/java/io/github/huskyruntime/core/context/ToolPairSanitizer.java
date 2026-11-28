package io.github.huskyruntime.core.context;

import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L1 protocol invariant sanitizer: guarantees every {@code ToolCallBlock} in an {@code AssistantMessage}
 * has a matching {@code ToolResultBlock} by exact {@code toolCallId}, and drops orphan {@code ToolResultBlock}s.
 *
 * <p>Unlike boolean-flag sanitizers, this handles parallel multi-tool calls, partial steering skips,
 * and interrupted turns without ever leaving broken wire history that causes provider 400 errors.</p>
 */
public final class ToolPairSanitizer {

    private ToolPairSanitizer() {}

    public static List<Message> sanitize(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }

        List<Message> result = new ArrayList<>(messages.size());
        Map<String, String> pendingCalls = new LinkedHashMap<>();

        for (Message msg : messages) {
            if (msg instanceof Message.ToolMessage tm) {
                if (pendingCalls.isEmpty()) {
                    // Orphan tool message with no preceding tool calls -> drop safely.
                    continue;
                }
                List<ContentBlock.ToolResultBlock> kept = new ArrayList<>();
                for (ContentBlock.ToolResultBlock tr : tm.toolResults()) {
                    if (pendingCalls.remove(tr.toolCallId()) != null) {
                        kept.add(tr);
                    }
                }
                if (!kept.isEmpty()) {
                    result.add(Message.ToolMessage.of(kept));
                }
                continue;
            }

            // Before any non-tool message, synthesize missing tool results for any still-pending tool calls.
            if (!pendingCalls.isEmpty()) {
                result.add(synthesizeMissingResults(pendingCalls));
                pendingCalls.clear();
            }

            result.add(msg);

            if (msg instanceof Message.AssistantMessage am && am.hasToolCalls()) {
                for (ContentBlock.ToolCallBlock tc : am.toolCalls()) {
                    pendingCalls.put(tc.id(), tc.name());
                }
            }
        }

        // If the conversation ends with dangling tool calls (e.g., crash mid-turn), close them cleanly.
        if (!pendingCalls.isEmpty()) {
            result.add(synthesizeMissingResults(pendingCalls));
        }

        return List.copyOf(result);
    }

    private static Message.ToolMessage synthesizeMissingResults(Map<String, String> missingCalls) {
        List<ContentBlock.ToolResultBlock> synthesized = new ArrayList<>(missingCalls.size());
        for (Map.Entry<String, String> entry : missingCalls.entrySet()) {
            synthesized.add(ContentBlock.ToolResultBlock.text(
                    entry.getKey(),
                    entry.getValue(),
                    "{\"error\":true,\"message\":\"Tool execution was interrupted or skipped before producing a result.\"}",
                    true
            ));
        }
        return Message.ToolMessage.of(synthesized);
    }
}
