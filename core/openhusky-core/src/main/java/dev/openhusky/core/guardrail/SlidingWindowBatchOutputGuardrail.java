package dev.openhusky.core.guardrail;

import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.util.HuskyExecutors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JDK {@link OutputStreamGuardrail} skeleton eliminating streaming chunking, sliding-window
 * overlap, sentence-boundary slicing, and {@link AbortSignal} boilerplate when integrating external
 * batch moderation APIs (e.g., Alibaba Cloud Green, OpenAI Moderation, Google Model Armor).
 */
public final class SlidingWindowBatchOutputGuardrail implements OutputStreamGuardrail {

    private static final Logger LOG = LoggerFactory.getLogger(SlidingWindowBatchOutputGuardrail.class);
    private static final int SENTENCE_BOUNDARY_WINDOW = 40;
    private static final ExecutorService DEFAULT_EXECUTOR =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-guardrail-batch-");

    public enum EmitMode {
        /** Holds each window until verified safe by the evaluator (zero-leak default, {@code retractPrevious=false}). */
        HOLD_UNTIL_VERIFIED,
        /** Emits text immediately for minimal TTFT while moderating batches asynchronously ({@code retractPrevious=true} on block). */
        OPTIMISTIC_STREAM
    }

    public record BatchRequest(
            String text,
            Channel channel,
            Context context,
            AbortSignal abortSignal
    ) {
        public BatchRequest {
            text = text != null ? text : "";
            channel = Objects.requireNonNull(channel, "channel");
            context = Objects.requireNonNull(context, "context");
            abortSignal = abortSignal != null ? abortSignal : AbortSignal.none();
        }
    }

    public sealed interface ModerationVerdict permits ModerationVerdict.Allow, ModerationVerdict.Block {
        Allow ALLOW_SINGLETON = new Allow();

        record Allow() implements ModerationVerdict {}

        record Block(
                String code,
                String reason,
                String replacementText
        ) implements ModerationVerdict {
            public Block {
                code = (code == null || code.isBlank()) ? "CONTENT_UNSAFE" : code.trim();
                reason = reason != null ? reason : "";
                replacementText = replacementText != null ? replacementText : "";
            }
        }

        static Allow allow() {
            return ALLOW_SINGLETON;
        }

        static Block block(String code, String reason, String replacementText) {
            return new Block(code, reason, replacementText);
        }
    }

    @FunctionalInterface
    public interface ModerationEvaluator {
        ModerationVerdict evaluate(BatchRequest request);
    }

    private final String name;
    private final ModerationEvaluator evaluator;
    private final int chunkSize;
    private final int overlapChars;
    private final boolean preferSentenceBoundary;
    private final EmitMode emitMode;
    private final boolean failOpen;
    private final boolean scanThinking;
    private final ExecutorService executor;

    private SlidingWindowBatchOutputGuardrail(Builder builder) {
        this.name = builder.name;
        this.evaluator = builder.evaluator;
        this.chunkSize = builder.chunkSize;
        this.overlapChars = builder.overlapChars;
        this.preferSentenceBoundary = builder.preferSentenceBoundary;
        this.emitMode = builder.emitMode;
        this.failOpen = builder.failOpen;
        this.scanThinking = builder.scanThinking;
        this.executor = builder.executor != null ? builder.executor : DEFAULT_EXECUTOR;
    }

    public static Builder builder(String name, ModerationEvaluator evaluator) {
        return new Builder(name, evaluator);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Session openSession(Context context) {
        Objects.requireNonNull(context, "context");
        return emitMode == EmitMode.OPTIMISTIC_STREAM
                ? new OptimisticBatchSession(context)
                : new HoldUntilVerifiedSession(context);
    }

    private int chooseSliceEnd(StringBuilder pending) {
        int target = Math.min(pending.length(), chunkSize);
        if (!preferSentenceBoundary) {
            return target;
        }
        int minSearch = Math.max(1, target - SENTENCE_BOUNDARY_WINDOW);
        for (int i = target - 1; i >= minSearch; i--) {
            if (isSentenceBoundary(pending.charAt(i))) {
                return i + 1;
            }
        }
        return target;
    }

    private static boolean isSentenceBoundary(char c) {
        return c == '.' || c == '。' || c == '!' || c == '！' || c == '?' || c == '？' || c == '\n';
    }

    private static String tailOf(String text, int maxChars) {
        if (maxChars <= 0 || text == null || text.isEmpty()) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(text.length() - maxChars);
    }

    private ModerationVerdict invokeEvaluator(String text,
                                              Channel channel,
                                              Context context,
                                              AbortSignal signal) {
        signal.throwIfAborted();
        try {
            ModerationVerdict verdict = evaluator.evaluate(new BatchRequest(text, channel, context, signal));
            if (verdict == null) {
                throw new IllegalStateException("ModerationEvaluator '" + name + "' returned null verdict");
            }
            return verdict;
        } catch (AbortSignal.AbortedException aborted) {
            throw aborted;
        } catch (RuntimeException ex) {
            if (failOpen) {
                LOG.warn("SlidingWindowBatchOutputGuardrail '{}' evaluator threw exception (failOpen=true, allowing): {}",
                        name, ex.getMessage(), ex);
                return ModerationVerdict.allow();
            }
            throw ex;
        }
    }

    private final class HoldUntilVerifiedSession implements Session {
        private final Context context;
        private final StringBuilder textPending = new StringBuilder();
        private final StringBuilder thinkingPending = new StringBuilder();
        private String textOverlap = "";
        private String thinkingOverlap = "";

        HoldUntilVerifiedSession(Context context) {
            this.context = context;
        }

        @Override
        public ChunkAction onChunk(Channel channel, String delta) {
            if (delta == null || delta.isEmpty()) {
                return ChunkAction.hold();
            }
            if (channel == Channel.THINKING && !scanThinking) {
                return ChunkAction.emit(delta);
            }
            StringBuilder pending = pendingFor(channel);
            pending.append(delta);
            StringBuilder readyToEmit = new StringBuilder();

            while (pending.length() >= chunkSize) {
                int sliceEnd = chooseSliceEnd(pending);
                String slice = pending.substring(0, sliceEnd);
                String evalText = overlapFor(channel) + slice;
                ModerationVerdict verdict = invokeEvaluator(evalText, channel, context, context.abortSignal());
                if (verdict instanceof ModerationVerdict.Block block) {
                    pending.setLength(0);
                    return ChunkAction.block(block.code(), block.reason(), block.replacementText(), false);
                }
                readyToEmit.append(slice);
                setOverlap(channel, tailOf(evalText, overlapChars));
                pending.delete(0, sliceEnd);
            }

            return readyToEmit.length() > 0
                    ? ChunkAction.emit(readyToEmit.toString())
                    : ChunkAction.hold();
        }

        @Override
        public FinalAction onComplete(Channel channel) {
            if (channel == Channel.THINKING && !scanThinking) {
                return FinalAction.pass();
            }
            StringBuilder pending = pendingFor(channel);
            if (pending.length() == 0) {
                return FinalAction.pass();
            }
            String slice = pending.toString();
            pending.setLength(0);
            String evalText = overlapFor(channel) + slice;
            ModerationVerdict verdict = invokeEvaluator(evalText, channel, context, context.abortSignal());
            if (verdict instanceof ModerationVerdict.Block block) {
                return FinalAction.block(block.code(), block.reason(), block.replacementText(), false);
            }
            setOverlap(channel, tailOf(evalText, overlapChars));
            return FinalAction.pass(slice);
        }

        private StringBuilder pendingFor(Channel ch) {
            return ch == Channel.THINKING ? thinkingPending : textPending;
        }

        private String overlapFor(Channel ch) {
            return ch == Channel.THINKING ? thinkingOverlap : textOverlap;
        }

        private void setOverlap(Channel ch, String value) {
            if (ch == Channel.THINKING) {
                thinkingOverlap = value;
            } else {
                textOverlap = value;
            }
        }
    }

    private final class OptimisticBatchSession implements Session {
        private final Context context;
        private final AbortSignal.Controller sessionAbort;
        private final StringBuilder textPending = new StringBuilder();
        private final StringBuilder thinkingPending = new StringBuilder();
        private String textOverlap = "";
        private String thinkingOverlap = "";
        private final List<CompletableFuture<Void>> inFlight = new ArrayList<>();
        private final AtomicReference<ModerationVerdict.Block> asyncBlock = new AtomicReference<>();
        private final AtomicReference<Throwable> asyncFailure = new AtomicReference<>();

        OptimisticBatchSession(Context context) {
            this.context = context;
            this.sessionAbort = AbortSignal.createLinked(context.abortSignal());
        }

        @Override
        public ChunkAction onChunk(Channel channel, String delta) {
            if (delta == null || delta.isEmpty()) {
                return ChunkAction.hold();
            }
            if (channel == Channel.THINKING && !scanThinking) {
                return ChunkAction.emit(delta);
            }
            ChunkAction earlyFailure = checkAsyncStatusForChunk();
            if (earlyFailure != null) {
                return earlyFailure;
            }

            StringBuilder pending = channel == Channel.THINKING ? thinkingPending : textPending;
            pending.append(delta);
            while (pending.length() >= chunkSize) {
                int sliceEnd = chooseSliceEnd(pending);
                String slice = pending.substring(0, sliceEnd);
                String evalText = (channel == Channel.THINKING ? thinkingOverlap : textOverlap) + slice;
                if (channel == Channel.THINKING) {
                    thinkingOverlap = tailOf(evalText, overlapChars);
                } else {
                    textOverlap = tailOf(evalText, overlapChars);
                }
                pending.delete(0, sliceEnd);
                dispatchAsync(evalText, channel);
            }

            ChunkAction postDispatch = checkAsyncStatusForChunk();
            if (postDispatch != null) {
                return postDispatch;
            }
            return ChunkAction.emit(delta);
        }

        @Override
        public FinalAction onComplete(Channel channel) {
            if (channel == Channel.THINKING && !scanThinking) {
                return FinalAction.pass();
            }
            StringBuilder pending = channel == Channel.THINKING ? thinkingPending : textPending;
            if (pending.length() > 0 && asyncBlock.get() == null && asyncFailure.get() == null) {
                String slice = pending.toString();
                pending.setLength(0);
                String evalText = (channel == Channel.THINKING ? thinkingOverlap : textOverlap) + slice;
                if (channel == Channel.THINKING) {
                    thinkingOverlap = tailOf(evalText, overlapChars);
                } else {
                    textOverlap = tailOf(evalText, overlapChars);
                }
                dispatchAsync(evalText, channel);
            }

            awaitAllInFlight();

            ModerationVerdict.Block blocked = asyncBlock.get();
            if (blocked != null) {
                return FinalAction.block(blocked.code(), blocked.reason(), blocked.replacementText(), true);
            }
            Throwable failure = asyncFailure.get();
            if (failure != null) {
                rethrowUnchecked(failure);
            }
            return FinalAction.pass();
        }

        @Override
        public void close() {
            sessionAbort.abort("SlidingWindowBatchOutputGuardrail session closed");
            sessionAbort.close();
        }

        private void dispatchAsync(String evalText, Channel channel) {
            CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                if (sessionAbort.signal().isAborted() || asyncBlock.get() != null) {
                    return;
                }
                try {
                    ModerationVerdict verdict = invokeEvaluator(evalText, channel, context, sessionAbort.signal());
                    if (verdict instanceof ModerationVerdict.Block block) {
                        if (asyncBlock.compareAndSet(null, block)) {
                            sessionAbort.abort("Batch moderation blocked: " + block.code());
                        }
                    }
                } catch (AbortSignal.AbortedException aborted) {
                    if (!sessionAbort.signal().isAborted()) {
                        asyncFailure.compareAndSet(null, aborted);
                    }
                } catch (Throwable t) {
                    if (asyncFailure.compareAndSet(null, t)) {
                        sessionAbort.abort("Batch moderation failed");
                    }
                }
            }, executor);
            inFlight.add(future);
        }

        private ChunkAction checkAsyncStatusForChunk() {
            ModerationVerdict.Block blocked = asyncBlock.get();
            if (blocked != null) {
                return ChunkAction.block(blocked.code(), blocked.reason(), blocked.replacementText(), true);
            }
            Throwable failure = asyncFailure.get();
            if (failure != null) {
                rethrowUnchecked(failure);
            }
            return null;
        }

        private void awaitAllInFlight() {
            if (inFlight.isEmpty()) {
                return;
            }
            CompletableFuture<Void> all = CompletableFuture.allOf(inFlight.toArray(new CompletableFuture[0]));
            AutoCloseable abortHook = context.abortSignal().onAbort(() -> all.cancel(true));
            try {
                context.abortSignal().throwIfAborted();
                all.get();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new AbortSignal.AbortedException("Interrupted while awaiting batch moderation");
            } catch (ExecutionException ee) {
                if (ee.getCause() != null) {
                    asyncFailure.compareAndSet(null, ee.getCause());
                }
            } catch (java.util.concurrent.CancellationException ce) {
                context.abortSignal().throwIfAborted();
            } finally {
                try {
                    abortHook.close();
                } catch (Exception ignored) {
                    // Best-effort cleanup
                }
                inFlight.clear();
            }
        }

        private void rethrowUnchecked(Throwable t) {
            if (t instanceof RuntimeException re) {
                throw re;
            }
            if (t instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException("Batch moderation evaluator failed: " + t.getMessage(), t);
        }
    }

    public static final class Builder {
        private final String name;
        private final ModerationEvaluator evaluator;
        private int chunkSize = 200;
        private int overlapChars = 40;
        private boolean preferSentenceBoundary = true;
        private EmitMode emitMode = EmitMode.HOLD_UNTIL_VERIFIED;
        private boolean failOpen = false;
        private boolean scanThinking = false;
        private ExecutorService executor;

        private Builder(String name, ModerationEvaluator evaluator) {
            this.name = (name == null || name.isBlank()) ? "SlidingWindowBatchOutputGuardrail" : name.trim();
            this.evaluator = Objects.requireNonNull(evaluator, "evaluator");
        }

        public Builder chunkSize(int chunkSize) {
            if (chunkSize <= 0) {
                throw new IllegalArgumentException("chunkSize must be positive: " + chunkSize);
            }
            this.chunkSize = chunkSize;
            return this;
        }

        public Builder overlapChars(int overlapChars) {
            if (overlapChars < 0) {
                throw new IllegalArgumentException("overlapChars must be >= 0: " + overlapChars);
            }
            this.overlapChars = overlapChars;
            return this;
        }

        public Builder preferSentenceBoundary(boolean preferSentenceBoundary) {
            this.preferSentenceBoundary = preferSentenceBoundary;
            return this;
        }

        public Builder emitMode(EmitMode emitMode) {
            this.emitMode = Objects.requireNonNull(emitMode, "emitMode");
            return this;
        }

        public Builder failOpen(boolean failOpen) {
            this.failOpen = failOpen;
            return this;
        }

        public Builder scanThinking(boolean scanThinking) {
            this.scanThinking = scanThinking;
            return this;
        }

        public Builder executor(ExecutorService executor) {
            this.executor = executor;
            return this;
        }

        public SlidingWindowBatchOutputGuardrail build() {
            if (overlapChars >= chunkSize) {
                throw new IllegalArgumentException(
                        "overlapChars (" + overlapChars + ") must be strictly less than chunkSize (" + chunkSize + ")");
            }
            return new SlidingWindowBatchOutputGuardrail(this);
        }
    }
}
