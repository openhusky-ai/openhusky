package dev.openhusky.core.context;

import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ToolSpec;

import java.util.List;

/**
 * Pluggable SPI for estimating LLM token counts across plain text, structured messages,
 * and wire-level tool schemas.
 *
 * <p>The default implementation is {@link HeuristicTokenEstimator#DEFAULT}, a zero-dependency,
 * script-aware heuristic estimator. Applications that require exact model-specific BPE counting
 * (e.g., via {@code jtokkit} or provider token-count endpoints) can supply a custom implementation
 * through {@link ContextPipeline.Builder#tokenEstimator(TokenEstimator)}.</p>
 */
public interface TokenEstimator {

    /**
     * Estimates token count for a plain text string (e.g. system prompt or text block).
     * Returns {@code 0} for {@code null} or empty strings.
     */
    int estimateText(String text);

    /**
     * Estimates token count for a single message, including message framing overhead
     * and all contained content blocks (including nested tool-result images).
     * Returns {@code 0} for {@code null}.
     */
    int estimateMessage(Message message);

    /**
     * Estimates total token count for an ordered sequence of messages.
     * Returns {@code 0} for {@code null} or empty lists.
     */
    default int estimateMessages(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        long total = 0L;
        for (Message m : messages) {
            if (m != null) {
                total += Math.max(0, estimateMessage(m));
            }
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    /**
     * Estimates total token count for tool definitions sent alongside a model request.
     * Returns {@code 0} for {@code null} or empty lists.
     */
    int estimateTools(List<ToolSpec> tools);
}
