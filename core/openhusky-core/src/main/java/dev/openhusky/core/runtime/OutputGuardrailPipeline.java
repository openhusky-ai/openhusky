package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.core.guardrail.OutputStreamGuardrail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Package-private per-attempt streaming filter pipeline composing {@code G_1 -> G_2 -> ... -> G_N}
 * {@link OutputStreamGuardrail.Session}s across {@link OutputStreamGuardrail.Channel#TEXT} and
 * {@link OutputStreamGuardrail.Channel#THINKING}, handling real-time {@code Block}, non-streaming
 * provider fallback inspection, and consistent {@link ChatResponse} reconstruction (preserving
 * unmodified {@link ContentBlock.ThinkingBlock} signatures and provider metadata).
 */
final class OutputGuardrailPipeline implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(OutputGuardrailPipeline.class);

    record BlockDecision(
            String guardrailName,
            String code,
            String reason,
            String replacementText,
            boolean retractPreviousRequested,
            OutputStreamGuardrail.Channel channel
    ) {}

    record StageEntry(
            OutputStreamGuardrail guardrail,
            OutputStreamGuardrail.Session session,
            StringBuilder textIn,
            StringBuilder textOut,
            StringBuilder thinkingIn,
            StringBuilder thinkingOut
    ) {
        StringBuilder inBuf(OutputStreamGuardrail.Channel ch) {
            return ch == OutputStreamGuardrail.Channel.TEXT ? textIn : thinkingIn;
        }

        StringBuilder outBuf(OutputStreamGuardrail.Channel ch) {
            return ch == OutputStreamGuardrail.Channel.TEXT ? textOut : thinkingOut;
        }
    }

    private final List<StageEntry> stages;
    private final Consumer<String> textSink;
    private final Consumer<String> thinkingSink;
    private final Consumer<BlockDecision> onBlockCallback;

    private final AtomicReference<BlockDecision> blockDecision = new AtomicReference<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final StringBuilder rawText = new StringBuilder();
    private final StringBuilder rawThinking = new StringBuilder();
    private final StringBuilder emittedText = new StringBuilder();
    private final StringBuilder emittedThinking = new StringBuilder();
    private boolean sawStreamedText;
    private boolean sawStreamedThinking;
    private boolean inspectedText;
    private boolean inspectedThinking;
    private String textFinalFullOverride;
    private String thinkingFinalFullOverride;
    private final Map<String, Object> rewriteMetadata = new LinkedHashMap<>();
    private final Set<String> modifyingGuardrailNames = new LinkedHashSet<>();

    private OutputGuardrailPipeline(
            List<StageEntry> stages,
            Consumer<String> textSink,
            Consumer<String> thinkingSink,
            Consumer<BlockDecision> onBlockCallback
    ) {
        this.stages = stages;
        this.textSink = textSink;
        this.thinkingSink = thinkingSink;
        this.onBlockCallback = onBlockCallback;
    }

    static OutputGuardrailPipeline open(
            List<OutputStreamGuardrail> guardrails,
            OutputStreamGuardrail.Context context,
            Consumer<String> textSink,
            Consumer<String> thinkingSink,
            Consumer<BlockDecision> onBlockCallback
    ) {
        List<StageEntry> opened = new ArrayList<>(guardrails.size());
        try {
            for (OutputStreamGuardrail guardrail : guardrails) {
                OutputStreamGuardrail.Session session = guardrail.openSession(context);
                if (session == null) {
                    throw new IllegalStateException(
                            "OutputStreamGuardrail '" + guardrail.name() + "' returned null Session");
                }
                opened.add(new StageEntry(
                        guardrail, session,
                        new StringBuilder(), new StringBuilder(),
                        new StringBuilder(), new StringBuilder()));
            }
            return new OutputGuardrailPipeline(opened, textSink, thinkingSink, onBlockCallback);
        } catch (Throwable t) {
            for (StageEntry stage : opened) {
                closeQuietly(stage);
            }
            throw t;
        }
    }

    boolean isBlocked() {
        return blockDecision.get() != null;
    }

    BlockDecision blockDecision() {
        return blockDecision.get();
    }

    String rawGeneratedText() {
        return rawText.toString();
    }

    String rawGeneratedThinking() {
        return rawThinking.toString();
    }

    Set<String> modifyingGuardrailNames() {
        return Set.copyOf(modifyingGuardrailNames);
    }

    void onStreamChunk(OutputStreamGuardrail.Channel channel, String delta) {
        if (delta == null || delta.isEmpty() || isBlocked()) {
            return;
        }
        if (channel == OutputStreamGuardrail.Channel.TEXT) {
            sawStreamedText = true;
            inspectedText = true;
            rawText.append(delta);
        } else {
            sawStreamedThinking = true;
            inspectedThinking = true;
            rawThinking.append(delta);
        }
        feedFromStage(0, channel, delta, true);
    }

    /**
     * Completes all streaming sessions (including non-streaming provider fallback inspection) and
     * reconstructs a consistent {@link ChatResponse}, or returns {@code null} if blocked.
     */
    ChatResponse finishAndReconstruct(ChatResponse originalResponse) {
        if (isBlocked() || originalResponse == null || originalResponse.message() == null) {
            return isBlocked() ? null : originalResponse;
        }

        Message.AssistantMessage origMsg = originalResponse.message();
        String origThinking = concatThinking(origMsg);
        String origText = origMsg.plainText();

        // Non-streaming / mock provider safeguard: inspect full blocks if no StreamEvent deltas arrived.
        if (!sawStreamedThinking && !origThinking.isEmpty()) {
            inspectedThinking = true;
            rawThinking.append(origThinking);
            feedFromStage(0, OutputStreamGuardrail.Channel.THINKING, origThinking, false);
            if (isBlocked()) {
                return null;
            }
        }
        if (!sawStreamedText && !origText.isEmpty()) {
            inspectedText = true;
            rawText.append(origText);
            feedFromStage(0, OutputStreamGuardrail.Channel.TEXT, origText, false);
            if (isBlocked()) {
                return null;
            }
        }

        // Flush THINKING (if inspected) and TEXT through G_1 -> G_2 -> ... -> G_N.
        if (inspectedThinking) {
            completeChannel(OutputStreamGuardrail.Channel.THINKING, sawStreamedThinking);
            if (isBlocked()) {
                return null;
            }
        }
        completeChannel(OutputStreamGuardrail.Channel.TEXT, sawStreamedText);
        if (isBlocked()) {
            return null;
        }

        // Detect which guardrails actually modified content (not merely held/buffered it).
        for (StageEntry stage : stages) {
            if (inspectedText && !stage.textIn.toString().equals(stage.textOut.toString())) {
                modifyingGuardrailNames.add(stage.guardrail.name());
            }
            if (inspectedThinking && !stage.thinkingIn.toString().equals(stage.thinkingOut.toString())) {
                modifyingGuardrailNames.add(stage.guardrail.name());
            }
        }

        String effectiveText = textFinalFullOverride != null ? textFinalFullOverride : emittedText.toString();
        String effectiveThinking = thinkingFinalFullOverride != null ? thinkingFinalFullOverride : emittedThinking.toString();

        boolean textChanged = (inspectedText || textFinalFullOverride != null)
                && !Objects.equals(effectiveText, origText);
        boolean thinkingChanged = (inspectedThinking || thinkingFinalFullOverride != null)
                && !Objects.equals(effectiveThinking, origThinking);

        if (!textChanged && !thinkingChanged && rewriteMetadata.isEmpty()) {
            return originalResponse;
        }

        List<ContentBlock> origBlocks = origMsg.content();
        boolean hasNonTextBlocks = false;
        for (ContentBlock block : origBlocks) {
            if (!(block instanceof ContentBlock.TextBlock)) {
                hasNonTextBlocks = true;
                break;
            }
        }

        List<ContentBlock> rebuilt = new ArrayList<>(origBlocks.size() + 2);
        boolean insertedThinking = false;
        boolean insertedText = false;
        for (ContentBlock block : origBlocks) {
            if (block instanceof ContentBlock.ThinkingBlock) {
                if (!thinkingChanged) {
                    rebuilt.add(block);
                } else if (!insertedThinking) {
                    insertedThinking = true;
                    if (!effectiveThinking.isEmpty()) {
                        // Signature cleared intentionally when thinking text was rewritten (RFC-022 §5.4).
                        rebuilt.add(ContentBlock.ThinkingBlock.of(effectiveThinking));
                    }
                }
            } else if (block instanceof ContentBlock.TextBlock) {
                if (!textChanged) {
                    rebuilt.add(block);
                } else if (!insertedText) {
                    insertedText = true;
                    if (!effectiveText.isEmpty() || !hasNonTextBlocks) {
                        rebuilt.add(new ContentBlock.TextBlock(effectiveText));
                    }
                }
            } else {
                rebuilt.add(block);
            }
        }
        if (thinkingChanged && !insertedThinking && !effectiveThinking.isEmpty()) {
            rebuilt.add(0, ContentBlock.ThinkingBlock.of(effectiveThinking));
        }
        if (textChanged && !insertedText && (!effectiveText.isEmpty() || rebuilt.isEmpty())) {
            rebuilt.add(new ContentBlock.TextBlock(effectiveText));
        }

        Map<String, Object> mergedMeta = origMsg.metadata();
        if (!rewriteMetadata.isEmpty()) {
            Map<String, Object> copy = new LinkedHashMap<>(origMsg.metadata());
            copy.putAll(rewriteMetadata);
            mergedMeta = copy;
        }
        Message.AssistantMessage rebuiltMsg = new Message.AssistantMessage(
                rebuilt, origMsg.stopReason(), origMsg.usage(), mergedMeta);
        return new ChatResponse(rebuiltMsg, originalResponse.stopReason(), originalResponse.usage(), originalResponse.modelId());
    }

    private void completeChannel(OutputStreamGuardrail.Channel channel, boolean emitToSink) {
        for (int i = 0; i < stages.size(); i++) {
            if (isBlocked()) {
                return;
            }
            StageEntry stage = stages.get(i);
            OutputStreamGuardrail.FinalAction fa = stage.session.onComplete(channel);
            if (fa == null) {
                throw new IllegalStateException(
                        "OutputStreamGuardrail '" + stage.guardrail.name() + "' returned null FinalAction");
            }
            if (fa instanceof OutputStreamGuardrail.FinalAction.Block b) {
                triggerBlock(stage.guardrail.name(), b.code(), b.reason(), b.replacementText(), b.retractPrevious(), channel);
                return;
            }
            final String trailing;
            if (fa instanceof OutputStreamGuardrail.FinalAction.Pass p) {
                trailing = p.trailingText();
            } else if (fa instanceof OutputStreamGuardrail.FinalAction.Rewrite r) {
                trailing = r.trailingText();
                if (r.finalFullText() != null) {
                    if (channel == OutputStreamGuardrail.Channel.TEXT) {
                        textFinalFullOverride = r.finalFullText();
                    } else {
                        thinkingFinalFullOverride = r.finalFullText();
                    }
                }
                if (!r.metadata().isEmpty()) {
                    rewriteMetadata.putAll(r.metadata());
                }
                modifyingGuardrailNames.add(stage.guardrail.name());
            } else {
                throw new IllegalStateException("Unhandled OutputStreamGuardrail.FinalAction: " + fa);
            }

            if (!trailing.isEmpty()) {
                stage.outBuf(channel).append(trailing);
                if (i + 1 < stages.size()) {
                    feedFromStage(i + 1, channel, trailing, emitToSink);
                } else {
                    emitFinalizedChunk(channel, trailing, emitToSink);
                }
            }
        }
    }

    private void feedFromStage(int startIndex,
                               OutputStreamGuardrail.Channel channel,
                               String input,
                               boolean emitToSink) {
        String current = input;
        for (int i = startIndex; i < stages.size(); i++) {
            if (isBlocked() || current == null || current.isEmpty()) {
                return;
            }
            StageEntry stage = stages.get(i);
            stage.inBuf(channel).append(current);
            OutputStreamGuardrail.ChunkAction action = stage.session.onChunk(channel, current);
            if (action == null) {
                throw new IllegalStateException(
                        "OutputStreamGuardrail '" + stage.guardrail.name() + "' returned null ChunkAction");
            }
            if (action instanceof OutputStreamGuardrail.ChunkAction.Hold) {
                return;
            }
            if (action instanceof OutputStreamGuardrail.ChunkAction.Block b) {
                triggerBlock(stage.guardrail.name(), b.code(), b.reason(), b.replacementText(), b.retractPrevious(), channel);
                return;
            }
            if (action instanceof OutputStreamGuardrail.ChunkAction.Emit e) {
                current = e.text();
                if (!current.isEmpty()) {
                    stage.outBuf(channel).append(current);
                } else {
                    return;
                }
            } else {
                throw new IllegalStateException("Unhandled OutputStreamGuardrail.ChunkAction: " + action);
            }
        }
        if (current != null && !current.isEmpty() && !isBlocked()) {
            emitFinalizedChunk(channel, current, emitToSink);
        }
    }

    private void emitFinalizedChunk(OutputStreamGuardrail.Channel channel, String chunk, boolean emitToSink) {
        if (channel == OutputStreamGuardrail.Channel.TEXT) {
            emittedText.append(chunk);
            if (emitToSink && textSink != null) {
                textSink.accept(chunk);
            }
        } else {
            emittedThinking.append(chunk);
            if (emitToSink && thinkingSink != null) {
                thinkingSink.accept(chunk);
            }
        }
    }

    private void triggerBlock(String guardrailName,
                              String code,
                              String reason,
                              String replacementText,
                              boolean retractPrevious,
                              OutputStreamGuardrail.Channel channel) {
        BlockDecision decision = new BlockDecision(
                guardrailName, code, reason, replacementText, retractPrevious, channel);
        if (blockDecision.compareAndSet(null, decision) && onBlockCallback != null) {
            onBlockCallback.accept(decision);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (StageEntry stage : stages) {
            closeQuietly(stage);
        }
    }

    private static void closeQuietly(StageEntry stage) {
        try {
            stage.session.close();
        } catch (Throwable t) {
            LOG.warn("OutputStreamGuardrail '{}' session.close() threw exception: {}",
                    stage.guardrail.name(), t.getMessage(), t);
        }
    }

    private static String concatThinking(Message.AssistantMessage msg) {
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : msg.content()) {
            if (block instanceof ContentBlock.ThinkingBlock tb && !tb.thinking().isEmpty()) {
                sb.append(tb.thinking());
            }
        }
        return sb.toString();
    }
}
