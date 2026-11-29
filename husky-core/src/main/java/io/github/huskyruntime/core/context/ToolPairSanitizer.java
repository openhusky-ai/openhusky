package io.github.huskyruntime.core.context;

import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private static final Logger LOG = LoggerFactory.getLogger(ToolPairSanitizer.class);

    public record SanitizeReport(
            List<Message> messages,
            int droppedOrphanToolMessages,
            int droppedOrphanToolResults,
            int synthesizedMissingToolResults
    ) {
        public boolean repaired() {
            return droppedOrphanToolMessages > 0
                    || droppedOrphanToolResults > 0
                    || synthesizedMissingToolResults > 0;
        }
    }

    private ToolPairSanitizer() {}

    public static List<Message> sanitize(List<Message> messages) {
        SanitizeReport report = sanitizeWithReport(messages);
        if (report.repaired()) {
            LOG.warn("ToolPairSanitizer repaired conversation history: droppedOrphanToolMessages={}, "
                            + "droppedOrphanToolResults={}, synthesizedMissingToolResults={}",
                    report.droppedOrphanToolMessages(),
                    report.droppedOrphanToolResults(),
                    report.synthesizedMissingToolResults());
        }
        return report.messages();
    }

    public static SanitizeReport sanitizeWithReport(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return new SanitizeReport(List.of(), 0, 0, 0);
        }

        List<Message> result = new ArrayList<>(messages.size());
        Map<String, String> pendingCalls = new LinkedHashMap<>();
        int droppedOrphanToolMessages = 0;
        int droppedOrphanToolResults = 0;
        int synthesizedMissingToolResults = 0;

        for (Message msg : messages) {
            if (msg instanceof Message.ToolMessage tm) {
                if (pendingCalls.isEmpty()) {
                    // Orphan tool message with no preceding tool calls -> drop safely.
                    droppedOrphanToolMessages++;
                    droppedOrphanToolResults += tm.toolResults().size();
                    continue;
                }
                List<ContentBlock.ToolResultBlock> kept = new ArrayList<>();
                for (ContentBlock.ToolResultBlock tr : tm.toolResults()) {
                    if (pendingCalls.remove(tr.toolCallId()) != null) {
                        kept.add(tr);
                    } else {
                        droppedOrphanToolResults++;
                    }
                }
                if (!kept.isEmpty()) {
                    result.add(Message.ToolMessage.of(kept));
                } else {
                    droppedOrphanToolMessages++;
                }
                continue;
            }

            // Before any non-tool message, synthesize missing tool results for any still-pending tool calls.
            if (!pendingCalls.isEmpty()) {
                synthesizedMissingToolResults += pendingCalls.size();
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
            synthesizedMissingToolResults += pendingCalls.size();
            result.add(synthesizeMissingResults(pendingCalls));
        }

        return new SanitizeReport(
                List.copyOf(result),
                droppedOrphanToolMessages,
                droppedOrphanToolResults,
                synthesizedMissingToolResults
        );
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
