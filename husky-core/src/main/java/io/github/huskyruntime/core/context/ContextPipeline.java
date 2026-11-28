package io.github.huskyruntime.core.context;

import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;

import java.util.ArrayList;
import java.util.List;

/**
 * In-loop context governance pipeline executed before EVERY model step.
 *
 * <p>Stages:</p>
 * <ul>
 *   <li>L1: {@link ToolPairSanitizer} ensures protocol-valid tool_call / tool_result pairing.</li>
 *   <li>L2: Micro-pruning trims oversized older tool outputs without ever stripping {@code ToolCallBlock}s.</li>
 *   <li>L3: Pluggable compaction trigger when estimated tokens exceed the model-derived budget.</li>
 * </ul>
 */
public final class ContextPipeline {

    private final double compactionThresholdRatio;
    private final int maxOldToolResultChars;
    private final int protectedTailMessages;
    private final Compactor compactor;

    public ContextPipeline(double compactionThresholdRatio,
                           int maxOldToolResultChars,
                           int protectedTailMessages,
                           Compactor compactor) {
        this.compactionThresholdRatio = compactionThresholdRatio;
        this.maxOldToolResultChars = Math.max(256, maxOldToolResultChars);
        this.protectedTailMessages = Math.max(2, protectedTailMessages);
        this.compactor = compactor;
    }

    public static ContextPipeline defaults() {
        return new ContextPipeline(0.80, 4000, 6, null);
    }

    public PreparedContext prepare(List<Message> rawMessages, ModelSpec modelSpec, boolean forceCompact) {
        List<Message> sanitized = ToolPairSanitizer.sanitize(rawMessages);
        List<Message> pruned = microPruneOldToolResults(sanitized);

        int estimatedTokens = estimateTokens(pruned);
        int threshold = (int) (Math.max(1024, modelSpec.contextWindow() - modelSpec.maxOutputTokens()) * compactionThresholdRatio);

        if ((forceCompact || estimatedTokens >= threshold) && compactor != null && pruned.size() > protectedTailMessages) {
            CompactionOutcome outcome = compactor.compact(pruned, modelSpec, estimatedTokens);
            if (outcome != null && outcome.compactedMessages() != null && !outcome.compactedMessages().isEmpty()) {
                List<Message> finalMessages = ToolPairSanitizer.sanitize(outcome.compactedMessages());
                return new PreparedContext(finalMessages, true, outcome.summary(), pruned.size(), finalMessages.size());
            }
        }
        return new PreparedContext(pruned, false, null, sanitized.size(), pruned.size());
    }

    private List<Message> microPruneOldToolResults(List<Message> messages) {
        int cutoff = Math.max(0, messages.size() - protectedTailMessages);
        if (cutoff == 0) {
            return messages;
        }
        List<Message> out = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            Message msg = messages.get(i);
            if (i < cutoff && msg instanceof Message.ToolMessage tm) {
                List<ContentBlock.ToolResultBlock> trimmed = new ArrayList<>();
                for (ContentBlock.ToolResultBlock tr : tm.toolResults()) {
                    String text = tr.plainText();
                    if (text.length() > maxOldToolResultChars) {
                        String preview = text.substring(0, maxOldToolResultChars)
                                + "\n... [pruned older tool output from " + text.length() + " chars]";
                        trimmed.add(ContentBlock.ToolResultBlock.text(tr.toolCallId(), tr.toolName(), preview, tr.isError()));
                    } else {
                        trimmed.add(tr);
                    }
                }
                out.add(Message.ToolMessage.of(trimmed));
            } else {
                out.add(msg);
            }
        }
        return List.copyOf(out);
    }

    /** Fast CJK-friendly heuristic token estimator (pluggable tiktoken/jtokkit can be added later). */
    public static int estimateTokens(List<Message> messages) {
        int chars = 0;
        for (Message m : messages) {
            for (ContentBlock block : m.content()) {
                switch (block) {
                    case ContentBlock.TextBlock tb -> chars += tb.text().length();
                    case ContentBlock.ThinkingBlock th -> chars += th.thinking().length();
                    case ContentBlock.ToolCallBlock tc -> chars += tc.name().length() + tc.argumentsJson().length();
                    case ContentBlock.ToolResultBlock tr -> chars += tr.plainText().length() + tr.toolName().length();
                    case ContentBlock.ImageBlock ignored -> chars += 1000;
                }
            }
        }
        return Math.max(1, chars / 3);
    }

    @FunctionalInterface
    public interface Compactor {
        CompactionOutcome compact(List<Message> messages, ModelSpec modelSpec, int estimatedTokens);
    }

    public record CompactionOutcome(String summary, List<Message> compactedMessages) {}

    public record PreparedContext(
            List<Message> messages,
            boolean compacted,
            String compactionSummary,
            int messagesBefore,
            int messagesAfter
    ) {}
}
