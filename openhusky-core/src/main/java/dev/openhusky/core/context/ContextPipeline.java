package dev.openhusky.core.context;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * In-loop context governance pipeline executed before EVERY model step.
 *
 * <p>Stages:</p>
 * <ul>
 *   <li>L1: {@link ToolPairSanitizer} ensures protocol-valid tool_call / tool_result pairing.</li>
 *   <li>L2: Micro-pruning trims oversized older tool outputs without ever stripping {@code ToolCallBlock}s.</li>
 *   <li>L3: Cut-point-safe compaction trigger when estimated tokens exceed the model-derived budget.</li>
 * </ul>
 */
public final class ContextPipeline {

    private static final Logger LOG = LoggerFactory.getLogger(ContextPipeline.class);

    public static final int DEFAULT_KEEP_RECENT_TOKENS = 8_000;

    private final double compactionThresholdRatio;
    private final int maxOldToolResultChars;
    private final int protectedTailMessages;
    private final int keepRecentTokens;
    private final int maxRecentTurns;
    private final Compactor compactor;

    public ContextPipeline(double compactionThresholdRatio,
                           int maxOldToolResultChars,
                           int protectedTailMessages,
                           int keepRecentTokens,
                           Compactor compactor) {
        this(compactionThresholdRatio, maxOldToolResultChars, protectedTailMessages,
                keepRecentTokens, 0, compactor);
    }

    public ContextPipeline(double compactionThresholdRatio,
                           int maxOldToolResultChars,
                           int protectedTailMessages,
                           int keepRecentTokens,
                           int maxRecentTurns,
                           Compactor compactor) {
        if (maxRecentTurns < 0) {
            throw new IllegalArgumentException("maxRecentTurns must be >= 0: " + maxRecentTurns);
        }
        this.compactionThresholdRatio = compactionThresholdRatio;
        this.maxOldToolResultChars = Math.max(256, maxOldToolResultChars);
        this.protectedTailMessages = Math.max(2, protectedTailMessages);
        this.keepRecentTokens = Math.max(0, keepRecentTokens);
        this.maxRecentTurns = maxRecentTurns;
        this.compactor = compactor;
    }

    /**
     * Returns a lightweight copy of this pipeline with {@link #maxRecentTurns()} overridden.
     */
    public ContextPipeline withMaxRecentTurns(int maxRecentTurns) {
        if (this.maxRecentTurns == maxRecentTurns) {
            return this;
        }
        return new ContextPipeline(
                compactionThresholdRatio,
                maxOldToolResultChars,
                protectedTailMessages,
                keepRecentTokens,
                maxRecentTurns,
                compactor
        );
    }

    /**
     * Default production pipeline: L1 sanitize + L2 micro-prune + L3 {@link StructuredCompactor}
     * using whichever {@link LlmClient} and {@link ModelSpec} is active on the session.
     */
    public static ContextPipeline withDefaultCompactor() {
        return builder().compactor(StructuredCompactor.usingActiveClient()).build();
    }

    /**
     * Pipeline with L1 sanitize + L2 micro-prune only (compaction disabled).
     */
    public static ContextPipeline none() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public double compactionThresholdRatio() { return compactionThresholdRatio; }
    public int maxOldToolResultChars() { return maxOldToolResultChars; }
    public int protectedTailMessages() { return protectedTailMessages; }
    public int keepRecentTokens() { return keepRecentTokens; }
    public int maxRecentTurns() { return maxRecentTurns; }
    public Compactor compactor() { return compactor; }

    public enum CompactionMode {
        /** Triggered only when estimated tokens exceed the configured threshold. */
        PROACTIVE,
        /**
         * Triggered explicitly by {@code AgentSession#compactNow()}; respects {@code protectedTailMessages}
         * while under threshold, and may relax down to 1 tail message when already at or over threshold.
         */
        MANUAL,
        /** Triggered after {@code ContextOverflowException}; relaxes down to 1 protected tail message to recover. */
        EMERGENCY
    }

    public PreparedContext prepareBranch(List<SessionEntry> activeBranch,
                                         ModelSpec modelSpec,
                                         LlmClient activeClient,
                                         CompactionMode mode,
                                         AbortSignal signal) {
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();
        CompactionMode effectiveMode = mode == null ? CompactionMode.PROACTIVE : mode;

        List<Message> projected = SessionProjector.project(activeBranch).messages();
        List<Message> windowed = windowRecentTurns(projected, maxRecentTurns);
        List<Message> sanitized = ToolPairSanitizer.sanitize(windowed);
        List<Message> pruned = microPruneOldToolResults(sanitized);

        int estimatedTokens = estimateTokens(pruned);
        int threshold = computeThreshold(modelSpec);
        boolean forceCompact = effectiveMode != CompactionMode.PROACTIVE;

        if ((forceCompact || estimatedTokens >= threshold) && compactor != null) {
            Optional<CompactionCutPoint.CutResult> cutOpt =
                    CompactionCutPoint.findCutPoint(activeBranch, keepRecentTokens, protectedTailMessages);
            if (cutOpt.isEmpty() && keepRecentTokens > 0) {
                cutOpt = CompactionCutPoint.findCutPoint(activeBranch, 0, protectedTailMessages);
            }
            boolean allowMinimumTailRelaxation = effectiveMode == CompactionMode.EMERGENCY
                    || estimatedTokens >= threshold;
            if (cutOpt.isEmpty() && allowMinimumTailRelaxation && protectedTailMessages > 1) {
                cutOpt = CompactionCutPoint.findCutPoint(activeBranch, 0, 1);
            }
            if (cutOpt.isPresent()) {
                CompactionCutPoint.CutResult cut = cutOpt.get();
                List<Message> toCompact = ToolPairSanitizer.sanitize(
                        SessionProjector.project(cut.entriesToCompact()).messages());
                List<Message> kept = SessionProjector.project(cut.keptEntries()).messages();
                CompactionOutcome outcome = compactor.compact(new CompactionRequest(
                        toCompact, modelSpec, activeClient, estimatedTokens, cut.previousSummary(), effectiveSignal));
                effectiveSignal.throwIfAborted();
                if (outcome != null) {
                    String summary = outcome.summary() != null ? outcome.summary() : "";
                    List<Message> combined = new ArrayList<>();
                    if (outcome.compactedMessages() != null && !outcome.compactedMessages().isEmpty()) {
                        combined.addAll(outcome.compactedMessages());
                    } else if (!summary.isBlank()) {
                        combined.add(Message.UserMessage.of("<compacted_history>\n" + summary + "\n</compacted_history>"));
                    }
                    combined.addAll(kept);
                    List<Message> finalMessages = ToolPairSanitizer.sanitize(combined);
                    if (!finalMessages.isEmpty()) {
                        return new PreparedContext(
                                finalMessages,
                                true,
                                summary,
                                cut.firstKeptEntryId(),
                                pruned.size(),
                                finalMessages.size()
                        );
                    }
                }
            } else {
                LOG.warn("Skipped compaction: no safe cut point found for active window of {} message entries "
                                + "(mode={}, estimatedTokens={}, threshold={}); keeping current turn intact.",
                        CompactionCutPoint.activeWindowSize(activeBranch), effectiveMode, estimatedTokens, threshold);
            }
        }

        return new PreparedContext(pruned, false, null, null, sanitized.size(), pruned.size());
    }

    private static List<Message> windowRecentTurns(List<Message> messages, int maxRecentTurns) {
        if (maxRecentTurns <= 0 || messages == null || messages.isEmpty()) {
            return messages;
        }
        List<Integer> turnStartIndices = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            if (isRealUserTurn(messages.get(i))) {
                turnStartIndices.add(i);
            }
        }
        if (turnStartIndices.size() <= maxRecentTurns) {
            return messages;
        }
        int sliceStart = turnStartIndices.get(turnStartIndices.size() - maxRecentTurns);
        return List.copyOf(messages.subList(sliceStart, messages.size()));
    }

    private static boolean isRealUserTurn(Message msg) {
        if (!(msg instanceof Message.UserMessage um)) {
            return false;
        }
        Map<String, Object> meta = um.metadata();
        if (meta == null || meta.isEmpty()) {
            return true;
        }
        return !Boolean.TRUE.equals(meta.get("steering"))
                && !Boolean.TRUE.equals(meta.get("structuredOutputRetry"))
                && meta.get("compactionEntryId") == null;
    }

    private int computeThreshold(ModelSpec modelSpec) {
        return (int) (Math.max(1024, modelSpec.contextWindow() - modelSpec.maxOutputTokens()) * compactionThresholdRatio);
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
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int chars = 0;
        for (Message m : messages) {
            for (ContentBlock block : m.content()) {
                if (block instanceof ContentBlock.TextBlock tb) {
                    chars += tb.text().length();
                } else if (block instanceof ContentBlock.ThinkingBlock th) {
                    chars += th.thinking().length();
                } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                    chars += tc.name().length() + tc.argumentsJson().length();
                } else if (block instanceof ContentBlock.ToolResultBlock tr) {
                    chars += tr.plainText().length() + tr.toolName().length();
                } else if (block instanceof ContentBlock.ImageBlock) {
                    chars += 1000;
                } else {
                    throw new IllegalStateException("Unhandled ContentBlock: " + block);
                }
            }
        }
        return Math.max(1, chars / 3);
    }

    public record CompactionRequest(
            List<Message> messages,
            ModelSpec modelSpec,
            LlmClient activeClient,
            int estimatedTokens,
            String previousSummary,
            AbortSignal signal
    ) {
        public CompactionRequest {
            messages = messages == null ? List.of() : List.copyOf(messages);
            signal = signal == null ? AbortSignal.none() : signal;
        }
    }

    @FunctionalInterface
    public interface Compactor {
        CompactionOutcome compact(CompactionRequest request);
    }

    public record CompactionOutcome(String summary, List<Message> compactedMessages) {}

    public record PreparedContext(
            List<Message> messages,
            boolean compacted,
            String compactionSummary,
            String firstKeptEntryId,
            int messagesBefore,
            int messagesAfter
    ) {}

    public static final class Builder {
        private double compactionThresholdRatio = 0.80;
        private int maxOldToolResultChars = 4000;
        private int protectedTailMessages = 6;
        private int keepRecentTokens = DEFAULT_KEEP_RECENT_TOKENS;
        private int maxRecentTurns = 0;
        private Compactor compactor;

        private Builder() {}

        public Builder compactionThresholdRatio(double compactionThresholdRatio) {
            this.compactionThresholdRatio = compactionThresholdRatio;
            return this;
        }

        public Builder maxOldToolResultChars(int maxOldToolResultChars) {
            this.maxOldToolResultChars = maxOldToolResultChars;
            return this;
        }

        public Builder protectedTailMessages(int protectedTailMessages) {
            this.protectedTailMessages = protectedTailMessages;
            return this;
        }

        public Builder keepRecentTokens(int keepRecentTokens) {
            this.keepRecentTokens = keepRecentTokens;
            return this;
        }

        public Builder maxRecentTurns(int maxRecentTurns) {
            if (maxRecentTurns < 0) {
                throw new IllegalArgumentException("maxRecentTurns must be >= 0: " + maxRecentTurns);
            }
            this.maxRecentTurns = maxRecentTurns;
            return this;
        }

        public Builder compactor(Compactor compactor) {
            this.compactor = compactor;
            return this;
        }

        public ContextPipeline build() {
            return new ContextPipeline(
                    compactionThresholdRatio,
                    maxOldToolResultChars,
                    protectedTailMessages,
                    keepRecentTokens,
                    maxRecentTurns,
                    compactor
            );
        }
    }
}
