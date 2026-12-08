package dev.openhusky.core.context;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionProjector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
    public static final int DEFAULT_RESERVE_TOKENS = 16_384;

    private final double compactionThresholdRatio;
    private final int maxOldToolResultChars;
    private final int protectedTailMessages;
    private final int keepRecentTokens;
    private final int maxRecentTurns;
    private final Compactor compactor;
    private final TokenEstimator tokenEstimator;
    private final int reserveTokens;
    private final int maxContextTokens;

    public ContextPipeline(double compactionThresholdRatio,
                           int maxOldToolResultChars,
                           int protectedTailMessages,
                           int keepRecentTokens,
                           Compactor compactor) {
        this(compactionThresholdRatio, maxOldToolResultChars, protectedTailMessages,
                keepRecentTokens, 0, compactor,
                HeuristicTokenEstimator.DEFAULT, DEFAULT_RESERVE_TOKENS, 0);
    }

    public ContextPipeline(double compactionThresholdRatio,
                           int maxOldToolResultChars,
                           int protectedTailMessages,
                           int keepRecentTokens,
                           int maxRecentTurns,
                           Compactor compactor) {
        this(compactionThresholdRatio, maxOldToolResultChars, protectedTailMessages,
                keepRecentTokens, maxRecentTurns, compactor,
                HeuristicTokenEstimator.DEFAULT, DEFAULT_RESERVE_TOKENS, 0);
    }

    public ContextPipeline(double compactionThresholdRatio,
                           int maxOldToolResultChars,
                           int protectedTailMessages,
                           int keepRecentTokens,
                           int maxRecentTurns,
                           Compactor compactor,
                           TokenEstimator tokenEstimator,
                           int reserveTokens,
                           int maxContextTokens) {
        if (maxRecentTurns < 0) {
            throw new IllegalArgumentException("maxRecentTurns must be >= 0: " + maxRecentTurns);
        }
        if (reserveTokens < 0) {
            throw new IllegalArgumentException("reserveTokens must be >= 0: " + reserveTokens);
        }
        if (maxContextTokens < 0) {
            throw new IllegalArgumentException("maxContextTokens must be >= 0: " + maxContextTokens);
        }
        this.compactionThresholdRatio = compactionThresholdRatio;
        this.maxOldToolResultChars = Math.max(256, maxOldToolResultChars);
        this.protectedTailMessages = Math.max(2, protectedTailMessages);
        this.keepRecentTokens = Math.max(0, keepRecentTokens);
        this.maxRecentTurns = maxRecentTurns;
        this.compactor = compactor;
        this.tokenEstimator = tokenEstimator == null ? HeuristicTokenEstimator.DEFAULT : tokenEstimator;
        this.reserveTokens = reserveTokens;
        this.maxContextTokens = maxContextTokens;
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
                compactor,
                tokenEstimator,
                reserveTokens,
                maxContextTokens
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
    public TokenEstimator tokenEstimator() { return tokenEstimator; }
    public int reserveTokens() { return reserveTokens; }
    public int maxContextTokens() { return maxContextTokens; }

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
        return prepareBranch(activeBranch, modelSpec, activeClient, null, List.of(), mode, signal);
    }

    public PreparedContext prepareBranch(List<SessionEntry> activeBranch,
                                         ModelSpec modelSpec,
                                         LlmClient activeClient,
                                         String systemPrompt,
                                         List<ToolSpec> tools,
                                         CompactionMode mode,
                                         AbortSignal signal) {
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();
        CompactionMode effectiveMode = mode == null ? CompactionMode.PROACTIVE : mode;

        List<Message> projected = SessionProjector.project(activeBranch).messages();
        List<Message> windowed = windowRecentTurns(projected, maxRecentTurns);
        boolean anchorEligible = windowed.size() == projected.size();
        List<Message> sanitized = ToolPairSanitizer.sanitize(windowed);
        List<Message> pruned = microPruneOldToolResults(sanitized);

        int estimatedTokens = estimateContextTokensInternal(
                activeBranch, pruned, systemPrompt, tools, tokenEstimator, anchorEligible);
        int threshold = computeThreshold(modelSpec);
        boolean forceCompact = effectiveMode != CompactionMode.PROACTIVE;

        if ((forceCompact || estimatedTokens >= threshold) && compactor != null) {
            Optional<CompactionCutPoint.CutResult> cutOpt =
                    CompactionCutPoint.findCutPoint(activeBranch, keepRecentTokens, protectedTailMessages, tokenEstimator);
            if (cutOpt.isEmpty() && keepRecentTokens > 0) {
                cutOpt = CompactionCutPoint.findCutPoint(activeBranch, 0, protectedTailMessages, tokenEstimator);
            }
            boolean allowMinimumTailRelaxation = effectiveMode == CompactionMode.EMERGENCY
                    || estimatedTokens >= threshold;
            if (cutOpt.isEmpty() && allowMinimumTailRelaxation && protectedTailMessages > 1) {
                cutOpt = CompactionCutPoint.findCutPoint(activeBranch, 0, 1, tokenEstimator);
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
                                finalMessages.size(),
                                estimatedTokens
                        );
                    }
                }
            } else {
                LOG.warn("Skipped compaction: no safe cut point found for active window of {} message entries "
                                + "(mode={}, estimatedTokens={}, threshold={}); keeping current turn intact.",
                        CompactionCutPoint.activeWindowSize(activeBranch), effectiveMode, estimatedTokens, threshold);
            }
        }

        return new PreparedContext(pruned, false, null, null, sanitized.size(), pruned.size(), estimatedTokens);
    }

    /**
     * Estimates current context occupancy for an active session branch using provider-reported
     * {@link TokenUsage} anchoring when available, falling back to full estimation via this
     * pipeline's configured {@link TokenEstimator}.
     */
    public int estimateContextTokens(List<SessionEntry> activeBranch,
                                     List<Message> prunedProjected,
                                     String systemPrompt,
                                     List<ToolSpec> tools) {
        boolean anchorEligible = true;
        if (maxRecentTurns > 0 && activeBranch != null && !activeBranch.isEmpty()) {
            List<Message> projected = SessionProjector.project(activeBranch).messages();
            anchorEligible = windowRecentTurns(projected, maxRecentTurns).size() == projected.size();
        }
        return estimateContextTokensInternal(
                activeBranch, prunedProjected, systemPrompt, tools, tokenEstimator, anchorEligible);
    }

    /**
     * Single source of truth for usage-anchored branch context token estimation (shared by core and UI).
     */
    public static int estimateBranchContextTokens(List<SessionEntry> activeBranch) {
        return estimateBranchContextTokens(activeBranch, null, List.of(), HeuristicTokenEstimator.DEFAULT);
    }

    /**
     * Single source of truth for usage-anchored branch context token estimation with optional
     * system prompt, tool schemas, and custom {@link TokenEstimator}.
     */
    public static int estimateBranchContextTokens(List<SessionEntry> activeBranch,
                                                  String systemPrompt,
                                                  List<ToolSpec> tools,
                                                  TokenEstimator estimator) {
        TokenEstimator effectiveEstimator = estimator == null ? HeuristicTokenEstimator.DEFAULT : estimator;
        return estimateContextTokensInternal(activeBranch, null, systemPrompt, tools, effectiveEstimator, true);
    }

    private static int estimateContextTokensInternal(List<SessionEntry> activeBranch,
                                                     List<Message> prunedProjected,
                                                     String systemPrompt,
                                                     List<ToolSpec> tools,
                                                     TokenEstimator estimator,
                                                     boolean anchorEligible) {
        if (anchorEligible && activeBranch != null && !activeBranch.isEmpty()) {
            int lastCompactionIdx = -1;
            for (int i = 0; i < activeBranch.size(); i++) {
                if (activeBranch.get(i) instanceof SessionEntry.CompactionEntry) {
                    lastCompactionIdx = i;
                }
            }

            int lastReportedIdx = -1;
            Message.AssistantMessage lastReportedMsg = null;
            for (int i = lastCompactionIdx + 1; i < activeBranch.size(); i++) {
                if (activeBranch.get(i) instanceof SessionEntry.MessageEntry me
                        && me.message() instanceof Message.AssistantMessage am
                        && am.usage() != null
                        && am.usage().totalInputTokens() > 0) {
                    lastReportedIdx = i;
                    lastReportedMsg = am;
                }
            }

            if (lastReportedIdx >= 0 && lastReportedMsg != null) {
                TokenUsage usage = lastReportedMsg.usage();
                int estimatedAssistant = Math.max(0, estimator.estimateMessage(lastReportedMsg));
                int assistantContribution = usage.outputTokens() > 0
                        ? Math.min(usage.outputTokens(), estimatedAssistant)
                        : estimatedAssistant;
                long total = (long) usage.totalInputTokens() + assistantContribution;

                List<Message> trailing = new ArrayList<>();
                for (int i = lastReportedIdx + 1; i < activeBranch.size(); i++) {
                    SessionEntry entry = activeBranch.get(i);
                    if (entry instanceof SessionEntry.MessageEntry me) {
                        trailing.add(me.message());
                    } else if (entry instanceof SessionEntry.CustomEntry ce && ce.modelVisible()) {
                        trailing.addAll(SessionProjector.project(List.of(ce)).messages());
                    }
                }
                if (!trailing.isEmpty()) {
                    total += Math.max(0, estimator.estimateMessages(trailing));
                }
                return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, total));
            }
        }

        List<Message> effectiveMessages = prunedProjected;
        if (effectiveMessages == null) {
            effectiveMessages = (activeBranch == null || activeBranch.isEmpty())
                    ? List.of()
                    : SessionProjector.project(activeBranch).messages();
        }
        long total = 0L;
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            total += Math.max(0, estimator.estimateText(systemPrompt));
        }
        if (tools != null && !tools.isEmpty()) {
            total += Math.max(0, estimator.estimateTools(tools));
        }
        if (!effectiveMessages.isEmpty()) {
            total += Math.max(0, estimator.estimateMessages(effectiveMessages));
        }
        if (total == 0L) {
            return 0;
        }
        total += HeuristicTokenEstimator.REQUEST_PRIMING_TOKENS;
        return (int) Math.min(Integer.MAX_VALUE, total);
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

    /**
     * Computes the proactive compaction trigger threshold for the given {@link ModelSpec}.
     * Reserves at least {@code max(modelSpec.maxOutputTokens(), min(reserveTokens, contextWindow / 4))}
     * for generation/summarization headroom (preventing small-window local models from being starved
     * by the default reserve) and applies the optional {@link #maxContextTokens()} soft cap when configured.
     */
    public int computeThreshold(ModelSpec modelSpec) {
        int boundedReserve = Math.min(reserveTokens, modelSpec.contextWindow() / 4);
        int effectiveReserve = Math.max(modelSpec.maxOutputTokens(), boundedReserve);
        int available = Math.max(1024, modelSpec.contextWindow() - effectiveReserve);
        int ratioThreshold = (int) (available * compactionThresholdRatio);
        return maxContextTokens > 0 ? Math.min(ratioThreshold, maxContextTokens) : ratioThreshold;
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

    /**
     * Estimates tokens for a message list using the default script-aware {@link HeuristicTokenEstimator}.
     */
    public static int estimateTokens(List<Message> messages) {
        return HeuristicTokenEstimator.DEFAULT.estimateMessages(messages);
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
            int messagesAfter,
            int tokensBefore
    ) {
        public PreparedContext(List<Message> messages,
                               boolean compacted,
                               String compactionSummary,
                               String firstKeptEntryId,
                               int messagesBefore,
                               int messagesAfter) {
            this(messages, compacted, compactionSummary, firstKeptEntryId, messagesBefore, messagesAfter, 0);
        }
    }

    public static final class Builder {
        private double compactionThresholdRatio = 0.80;
        private int maxOldToolResultChars = 4000;
        private int protectedTailMessages = 6;
        private int keepRecentTokens = DEFAULT_KEEP_RECENT_TOKENS;
        private int maxRecentTurns = 0;
        private Compactor compactor;
        private TokenEstimator tokenEstimator = HeuristicTokenEstimator.DEFAULT;
        private int reserveTokens = DEFAULT_RESERVE_TOKENS;
        private int maxContextTokens = 0;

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

        public Builder tokenEstimator(TokenEstimator tokenEstimator) {
            this.tokenEstimator = Objects.requireNonNull(tokenEstimator, "tokenEstimator");
            return this;
        }

        public Builder reserveTokens(int reserveTokens) {
            if (reserveTokens < 0) {
                throw new IllegalArgumentException("reserveTokens must be >= 0: " + reserveTokens);
            }
            this.reserveTokens = reserveTokens;
            return this;
        }

        public Builder maxContextTokens(int maxContextTokens) {
            if (maxContextTokens < 0) {
                throw new IllegalArgumentException("maxContextTokens must be >= 0: " + maxContextTokens);
            }
            this.maxContextTokens = maxContextTokens;
            return this;
        }

        public ContextPipeline build() {
            return new ContextPipeline(
                    compactionThresholdRatio,
                    maxOldToolResultChars,
                    protectedTailMessages,
                    keepRecentTokens,
                    maxRecentTurns,
                    compactor,
                    tokenEstimator,
                    reserveTokens,
                    maxContextTokens
            );
        }
    }
}
