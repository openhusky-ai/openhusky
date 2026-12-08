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
import java.util.Collections;
import java.util.LinkedHashMap;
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
 *   <li>L2: Micro-pruning (or custom {@link MessagePruner}) trims or offloads older tool outputs
 *       without ever stripping {@code ToolCallBlock}s.</li>
 *   <li>L3: Cut-point-safe compaction trigger (using {@link CompactionCutPoint} or a custom
 *       {@link CutPointSelector}) when estimated tokens exceed the model-derived budget.</li>
 * </ul>
 */
public final class ContextPipeline implements ContextStrategy {

    private static final Logger LOG = LoggerFactory.getLogger(ContextPipeline.class);

    public static final int DEFAULT_KEEP_RECENT_TOKENS = 8_000;
    public static final int DEFAULT_RESERVE_TOKENS = 16_384;
    public static final String META_SENT_REQUEST_TOKENS = "sentRequestTokens";
    public static final String META_SENT_ESTIMATOR_ID = "sentEstimatorId";

    private final double compactionThresholdRatio;
    private final int maxOldToolResultChars;
    private final int protectedTailMessages;
    private final int keepRecentTokens;
    private final int maxRecentTurns;
    private final Compactor compactor;
    private final TokenEstimator tokenEstimator;
    private final int reserveTokens;
    private final int maxContextTokens;
    private final MessagePruner messagePruner;
    private final CutPointSelector cutPointSelector;

    public ContextPipeline(double compactionThresholdRatio,
                           int maxOldToolResultChars,
                           int protectedTailMessages,
                           int keepRecentTokens,
                           Compactor compactor) {
        this(compactionThresholdRatio, maxOldToolResultChars, protectedTailMessages,
                keepRecentTokens, 0, compactor,
                HeuristicTokenEstimator.DEFAULT, DEFAULT_RESERVE_TOKENS, 0,
                null, null);
    }

    public ContextPipeline(double compactionThresholdRatio,
                           int maxOldToolResultChars,
                           int protectedTailMessages,
                           int keepRecentTokens,
                           int maxRecentTurns,
                           Compactor compactor) {
        this(compactionThresholdRatio, maxOldToolResultChars, protectedTailMessages,
                keepRecentTokens, maxRecentTurns, compactor,
                HeuristicTokenEstimator.DEFAULT, DEFAULT_RESERVE_TOKENS, 0,
                null, null);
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
        this(compactionThresholdRatio, maxOldToolResultChars, protectedTailMessages,
                keepRecentTokens, maxRecentTurns, compactor,
                tokenEstimator, reserveTokens, maxContextTokens,
                null, null);
    }

    private ContextPipeline(double compactionThresholdRatio,
                            int maxOldToolResultChars,
                            int protectedTailMessages,
                            int keepRecentTokens,
                            int maxRecentTurns,
                            Compactor compactor,
                            TokenEstimator tokenEstimator,
                            int reserveTokens,
                            int maxContextTokens,
                            MessagePruner messagePruner,
                            CutPointSelector cutPointSelector) {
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
        this.messagePruner = messagePruner;
        this.cutPointSelector = cutPointSelector;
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
                maxContextTokens,
                messagePruner,
                cutPointSelector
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
    public MessagePruner messagePruner() { return messagePruner; }
    public CutPointSelector cutPointSelector() { return cutPointSelector; }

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
        return prepare(new ContextStrategy.Request(
                null,
                null,
                activeBranch,
                null,
                modelSpec,
                activeClient,
                systemPrompt,
                tools,
                mode,
                null,
                signal
        ));
    }

    @Override
    public PreparedContext prepare(ContextStrategy.Request request) {
        Objects.requireNonNull(request, "request");
        AbortSignal effectiveSignal = request.signal() == null ? AbortSignal.none() : request.signal();
        effectiveSignal.throwIfAborted();
        CompactionMode effectiveMode = request.mode() == null ? CompactionMode.PROACTIVE : request.mode();
        int effectiveMaxRecentTurns = request.maxRecentTurnsOverride() != null
                ? request.maxRecentTurnsOverride()
                : this.maxRecentTurns;
        if (effectiveMaxRecentTurns < 0) {
            throw new IllegalArgumentException("maxRecentTurns must be >= 0: " + effectiveMaxRecentTurns);
        }

        List<SessionEntry> activeBranch = request.activeBranch();
        List<Message> projected = request.projection() != null
                ? request.projection().messages()
                : SessionProjector.project(activeBranch).messages();
        List<Message> windowed = windowRecentTurns(projected, effectiveMaxRecentTurns);
        boolean anchorEligible = windowed.size() == projected.size();
        List<Message> sanitized = ToolPairSanitizer.sanitize(windowed);
        int threshold = computeThreshold(request.modelSpec());

        List<Message> pruned;
        int estimatedTokens;
        if (messagePruner == null) {
            pruned = microPruneOldToolResults(sanitized, protectedTailMessages, maxOldToolResultChars);
            estimatedTokens = estimateContextTokensInternal(
                    activeBranch, pruned, request.systemPrompt(), request.tools(), tokenEstimator, anchorEligible);
        } else {
            int prePruneTokens = estimateContextTokensInternal(
                    activeBranch, sanitized, request.systemPrompt(), request.tools(), tokenEstimator, anchorEligible);
            List<Message> prunedResult = messagePruner.prune(
                    sanitized,
                    new PruneContext(request, protectedTailMessages, maxOldToolResultChars, prePruneTokens, threshold));
            effectiveSignal.throwIfAborted();
            if (prunedResult == null || prunedResult == sanitized) {
                pruned = sanitized;
                estimatedTokens = prePruneTokens;
            } else {
                pruned = List.copyOf(prunedResult);
                estimatedTokens = pruned.equals(sanitized)
                        ? prePruneTokens
                        : estimateContextTokensInternal(
                                activeBranch, pruned, request.systemPrompt(), request.tools(), tokenEstimator, anchorEligible);
            }
        }

        boolean forceCompact = effectiveMode != CompactionMode.PROACTIVE;

        if ((forceCompact || estimatedTokens >= threshold) && compactor != null) {
            Optional<CompactionCutPoint.CutResult> cutOpt;
            if (cutPointSelector == null) {
                cutOpt = CompactionCutPoint.findCutPoint(activeBranch, keepRecentTokens, protectedTailMessages, tokenEstimator);
                if (cutOpt.isEmpty() && keepRecentTokens > 0) {
                    cutOpt = CompactionCutPoint.findCutPoint(activeBranch, 0, protectedTailMessages, tokenEstimator);
                }
                boolean allowMinimumTailRelaxation = effectiveMode == CompactionMode.EMERGENCY
                        || estimatedTokens >= threshold;
                if (cutOpt.isEmpty() && allowMinimumTailRelaxation && protectedTailMessages > 1) {
                    cutOpt = CompactionCutPoint.findCutPoint(activeBranch, 0, 1, tokenEstimator);
                }
            } else {
                Optional<CompactionCutPoint.CutResult> selected = cutPointSelector.select(new CutPointContext(
                        request, keepRecentTokens, protectedTailMessages, tokenEstimator, estimatedTokens, threshold));
                cutOpt = selected == null ? Optional.empty() : selected;
            }
            effectiveSignal.throwIfAborted();
            if (cutOpt.isPresent()) {
                CompactionCutPoint.CutResult cut = cutOpt.get();
                List<Message> toCompact = ToolPairSanitizer.sanitize(
                        SessionProjector.project(cut.entriesToCompact()).messages());
                List<Message> kept = SessionProjector.project(cut.keptEntries()).messages();
                CompactionOutcome outcome = compactor.compact(new CompactionRequest(
                        toCompact, request.modelSpec(), request.activeClient(), estimatedTokens, cut.previousSummary(), effectiveSignal));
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
                                estimatedTokens,
                                Map.of()
                        );
                    }
                }
            } else {
                LOG.warn("Skipped compaction: no safe cut point found for active window of {} message entries "
                                + "(mode={}, estimatedTokens={}, threshold={}); keeping current turn intact.",
                        CompactionCutPoint.activeWindowSize(activeBranch), effectiveMode, estimatedTokens, threshold);
            }
        }

        return new PreparedContext(pruned, false, null, null, sanitized.size(), pruned.size(), estimatedTokens, Map.of());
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

    /**
     * Returns a stable fingerprint identifying the {@link TokenEstimator} configuration used to
     * compute a persisted {@link #META_SENT_REQUEST_TOKENS} baseline.
     */
    public static String estimatorFingerprint(TokenEstimator estimator) {
        TokenEstimator eff = estimator == null ? HeuristicTokenEstimator.DEFAULT : estimator;
        if (eff instanceof HeuristicTokenEstimator hte) {
            return "heuristic:" + hte.tokensPerImage();
        }
        return eff.getClass().getName();
    }

    /**
     * Estimates total request tokens for the given system prompt, tool definitions, and messages
     * using the supplied {@link TokenEstimator} (defaulting to {@link HeuristicTokenEstimator#DEFAULT}).
     */
    public static int estimateRequestTokens(String systemPrompt,
                                            List<ToolSpec> tools,
                                            List<Message> messages,
                                            TokenEstimator estimator) {
        TokenEstimator eff = estimator == null ? HeuristicTokenEstimator.DEFAULT : estimator;
        long total = 0L;
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            total += Math.max(0, eff.estimateText(systemPrompt));
        }
        if (tools != null && !tools.isEmpty()) {
            total += Math.max(0, eff.estimateTools(tools));
        }
        if (messages != null && !messages.isEmpty()) {
            total += Math.max(0, eff.estimateMessages(messages));
        }
        if (total == 0L) {
            return 0;
        }
        total += HeuristicTokenEstimator.REQUEST_PRIMING_TOKENS;
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    private static int estimateContextTokensInternal(List<SessionEntry> activeBranch,
                                                     List<Message> prunedProjected,
                                                     String systemPrompt,
                                                     List<ToolSpec> tools,
                                                     TokenEstimator estimator,
                                                     boolean anchorEligible) {
        TokenEstimator effectiveEstimator = estimator == null ? HeuristicTokenEstimator.DEFAULT : estimator;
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
                long lastInputTokens = usage.totalInputTokens();
                if (prunedProjected != null) {
                    Map<String, Object> meta = lastReportedMsg.metadata();
                    Object rawSent = meta != null ? meta.get(META_SENT_REQUEST_TOKENS) : null;
                    Integer sentRequestTokens = null;
                    if (rawSent instanceof Number n) {
                        long val = n.longValue();
                        if (val >= 0L && val <= Integer.MAX_VALUE) {
                            sentRequestTokens = (int) val;
                        }
                    }
                    Object storedEstId = meta != null ? meta.get(META_SENT_ESTIMATOR_ID) : null;
                    boolean estimatorMatches = storedEstId == null
                            || estimatorFingerprint(effectiveEstimator).equals(storedEstId);

                    if (sentRequestTokens != null && estimatorMatches) {
                        // Anchor against the exact heuristic baseline sent on the previous model step so
                        // append-only L2 pruning/offloading reflects delta savings immediately on Turn k
                        // without double-subtracting on Turn k+1 (when provider usage already reflects it).
                        long currentHeuristic = estimateRequestTokens(
                                systemPrompt, tools, prunedProjected, effectiveEstimator);
                        if (currentHeuristic == 0L) {
                            return 0;
                        }
                        long baseline = sentRequestTokens;
                        long delta = currentHeuristic - baseline;
                        long estimated;
                        // When shrinking a request that the heuristic previously overestimated (U < H),
                        // scale proportionally (U * H' / H) so the estimate stays positive instead of underflowing.
                        if (delta < 0L && lastInputTokens < baseline && baseline > 0L) {
                            estimated = (lastInputTokens * currentHeuristic) / baseline;
                        } else {
                            estimated = lastInputTokens + delta;
                        }
                        return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, estimated));
                    }

                    // Legacy fallback without sentRequestTokens or on estimator mismatch:
                    // anchor on lastReportedMsg inside prunedProjected and estimate only trailing messages.
                    int anchorPos = -1;
                    for (int i = prunedProjected.size() - 1; i >= 0; i--) {
                        if (prunedProjected.get(i) == lastReportedMsg) {
                            anchorPos = i;
                            break;
                        }
                    }
                    if (anchorPos < 0) {
                        for (int i = prunedProjected.size() - 1; i >= 0; i--) {
                            if (lastReportedMsg.equals(prunedProjected.get(i))) {
                                anchorPos = i;
                                break;
                            }
                        }
                    }
                    if (anchorPos >= 0) {
                        int estimatedAssistant = Math.max(0, effectiveEstimator.estimateMessage(lastReportedMsg));
                        int assistantContribution = usage.outputTokens() > 0
                                ? Math.min(usage.outputTokens(), estimatedAssistant)
                                : estimatedAssistant;
                        long total = lastInputTokens + assistantContribution;
                        if (anchorPos + 1 < prunedProjected.size()) {
                            total += Math.max(0, effectiveEstimator.estimateMessages(
                                    prunedProjected.subList(anchorPos + 1, prunedProjected.size())));
                        }
                        return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, total));
                    }
                } else {
                    int estimatedAssistant = Math.max(0, effectiveEstimator.estimateMessage(lastReportedMsg));
                    int assistantContribution = usage.outputTokens() > 0
                            ? Math.min(usage.outputTokens(), estimatedAssistant)
                            : estimatedAssistant;
                    long total = lastInputTokens + assistantContribution;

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
                        total += Math.max(0, effectiveEstimator.estimateMessages(trailing));
                    }
                    return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, total));
                }
            }
        }

        List<Message> effectiveMessages = prunedProjected;
        if (effectiveMessages == null) {
            effectiveMessages = (activeBranch == null || activeBranch.isEmpty())
                    ? List.of()
                    : SessionProjector.project(activeBranch).messages();
        }
        return estimateRequestTokens(systemPrompt, tools, effectiveMessages, effectiveEstimator);
    }

    /**
     * Retains only the most recent {@code maxRecentTurns} real user turns (and all subsequent
     * assistant/tool messages) in memory without mutating persisted session history.
     */
    public static List<Message> windowRecentTurns(List<Message> messages, int maxRecentTurns) {
        if (messages == null) {
            return List.of();
        }
        if (maxRecentTurns <= 0 || messages.isEmpty()) {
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

    /**
     * Trims oversized {@link ContentBlock.ToolResultBlock} payloads outside the protected tail while
     * preserving all {@code toolCallId} bindings and assistant tool calls.
     */
    public static List<Message> microPruneOldToolResults(List<Message> messages,
                                                         int protectedTailMessages,
                                                         int maxOldToolResultChars) {
        if (messages == null) {
            return List.of();
        }
        if (messages.isEmpty()) {
            return messages;
        }
        int effectiveProtected = Math.max(0, protectedTailMessages);
        int effectiveMaxChars = Math.max(0, maxOldToolResultChars);
        int cutoff = Math.max(0, messages.size() - effectiveProtected);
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
                    if (text.length() > effectiveMaxChars) {
                        String preview = text.substring(0, effectiveMaxChars)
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

    public record PruneContext(
            ContextStrategy.Request request,
            int protectedTailMessages,
            int maxOldToolResultChars,
            int estimatedTokens,
            int threshold
    ) {}

    @FunctionalInterface
    public interface MessagePruner {
        List<Message> prune(List<Message> messages, PruneContext context);
    }

    public record CutPointContext(
            ContextStrategy.Request request,
            int keepRecentTokens,
            int protectedTailMessages,
            TokenEstimator tokenEstimator,
            int estimatedTokens,
            int threshold
    ) {}

    @FunctionalInterface
    public interface CutPointSelector {
        Optional<CompactionCutPoint.CutResult> select(CutPointContext context);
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
            int tokensBefore,
            Map<String, Object> compactionMetadata
    ) {
        public PreparedContext {
            messages = messages == null ? List.of() : List.copyOf(messages);
            compactionMetadata = (compactionMetadata == null || compactionMetadata.isEmpty())
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(compactionMetadata));
        }

        public PreparedContext(List<Message> messages,
                               boolean compacted,
                               String compactionSummary,
                               String firstKeptEntryId,
                               int messagesBefore,
                               int messagesAfter) {
            this(messages, compacted, compactionSummary, firstKeptEntryId, messagesBefore, messagesAfter, 0, Map.of());
        }

        public PreparedContext(List<Message> messages,
                               boolean compacted,
                               String compactionSummary,
                               String firstKeptEntryId,
                               int messagesBefore,
                               int messagesAfter,
                               int tokensBefore) {
            this(messages, compacted, compactionSummary, firstKeptEntryId, messagesBefore, messagesAfter, tokensBefore, Map.of());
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
        private MessagePruner messagePruner;
        private CutPointSelector cutPointSelector;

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

        /**
         * Installs a custom stage-2 {@link MessagePruner}, or resets to the built-in micro-pruner
         * when {@code null}.
         */
        public Builder messagePruner(MessagePruner messagePruner) {
            this.messagePruner = messagePruner;
            return this;
        }

        /**
         * Installs a custom stage-3 {@link CutPointSelector}, or resets to the built-in
         * {@link CompactionCutPoint} selector when {@code null}.
         */
        public Builder cutPointSelector(CutPointSelector cutPointSelector) {
            this.cutPointSelector = cutPointSelector;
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
                    maxContextTokens,
                    messagePruner,
                    cutPointSelector
            );
        }
    }
}
