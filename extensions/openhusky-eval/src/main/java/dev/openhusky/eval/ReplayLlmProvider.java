package dev.openhusky.eval;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Zero-network deterministic {@link LlmProvider} that replays recorded {@link ChatResponse}s
 * from a {@link TrajectoryCassette} in step order, emitting synthetic {@link StreamEvent}s
 * ({@code ThinkingDelta}, {@code TextDelta}, {@code ToolCallStart}/{@code Delta}/{@code End},
 * {@code UsageDelta}, {@code Done}) so streaming cancellation and RFC-016 Eager Tool Execution
 * can be verified 100% offline.
 */
public final class ReplayLlmProvider implements LlmProvider {

    private record ReplayedStepOutcome(ChatResponse response, String errorType, String errorMessage) {}

    private final List<ReplayedStepOutcome> steps;
    private final long eventDelayMs;
    private final int textChunkSize;
    private final AtomicInteger cursor = new AtomicInteger(0);

    private ReplayLlmProvider(List<ReplayedStepOutcome> steps, long eventDelayMs, int textChunkSize) {
        this.steps = List.copyOf(steps);
        this.eventDelayMs = Math.max(0L, eventDelayMs);
        this.textChunkSize = Math.max(0, textChunkSize);
    }

    public static ReplayLlmProvider fromCassette(TrajectoryCassette cassette) {
        return builder().fromCassette(cassette).build();
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public String id() {
        return "replay-llm";
    }

    public int consumedSteps() {
        return cursor.get();
    }

    public int totalSteps() {
        return steps.size();
    }

    public void reset() {
        cursor.set(0);
    }

    @Override
    public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
        AbortSignal sig = signal != null ? signal : AbortSignal.none();
        sig.throwIfAborted();
        int idx = cursor.getAndIncrement();
        if (idx >= steps.size()) {
            throw new IllegalStateException(
                    "ReplayLlmProvider exhausted after " + steps.size() + " recorded step(s)");
        }
        ReplayedStepOutcome step = steps.get(idx);
        if (step.response() == null) {
            throw new IllegalStateException("Replayed LLM step error ("
                    + (step.errorType() != null ? step.errorType() : "RuntimeException")
                    + "): " + (step.errorMessage() != null ? step.errorMessage() : ""));
        }

        ChatResponse response = step.response();
        Consumer<StreamEvent> sink = onEvent != null ? onEvent : ignored -> {};
        int toolCallIndex = 0;

        for (ContentBlock block : response.message().content()) {
            sig.throwIfAborted();
            if (block instanceof ContentBlock.ThinkingBlock th) {
                emitChunked(th.thinking(), sig, chunk -> sink.accept(new StreamEvent.ThinkingDelta(chunk)));
            } else if (block instanceof ContentBlock.TextBlock tb) {
                emitChunked(tb.text(), sig, chunk -> sink.accept(new StreamEvent.TextDelta(chunk)));
            } else if (block instanceof ContentBlock.ToolCallBlock tc) {
                int currentToolIdx = toolCallIndex++;
                delayIfConfigured(sig);
                sink.accept(new StreamEvent.ToolCallStart(currentToolIdx, tc.id(), tc.name()));
                delayIfConfigured(sig);
                sink.accept(new StreamEvent.ToolCallDelta(currentToolIdx, tc.id(), tc.argumentsJson()));
                delayIfConfigured(sig);
                sink.accept(new StreamEvent.ToolCallEnd(currentToolIdx, tc));
            }
        }
        sig.throwIfAborted();
        if (response.usage() != null) {
            sink.accept(new StreamEvent.UsageDelta(response.usage()));
        }
        sink.accept(new StreamEvent.Done(response));
        return response;
    }

    private void emitChunked(String text, AbortSignal signal, Consumer<String> emitter) {
        if (text == null || text.isEmpty()) {
            return;
        }
        if (textChunkSize <= 0 || text.length() <= textChunkSize) {
            delayIfConfigured(signal);
            emitter.accept(text);
            return;
        }
        for (int i = 0; i < text.length(); i += textChunkSize) {
            delayIfConfigured(signal);
            emitter.accept(text.substring(i, Math.min(text.length(), i + textChunkSize)));
        }
    }

    private void delayIfConfigured(AbortSignal signal) {
        if (eventDelayMs > 0L) {
            FaultRule.awaitCooperatively(eventDelayMs, signal);
        } else if (signal != null) {
            signal.throwIfAborted();
        }
    }

    public static final class Builder {
        private final List<ReplayedStepOutcome> steps = new ArrayList<>();
        private long eventDelayMs;
        private int textChunkSize;

        private Builder() {}

        public Builder fromCassette(TrajectoryCassette cassette) {
            Objects.requireNonNull(cassette, "cassette");
            for (RecordedStep step : cassette.steps()) {
                steps.add(new ReplayedStepOutcome(step.response(), step.errorType(), step.errorMessage()));
            }
            return this;
        }

        public Builder addResponse(ChatResponse response) {
            steps.add(new ReplayedStepOutcome(Objects.requireNonNull(response, "response"), null, null));
            return this;
        }

        public Builder addError(String errorType, String errorMessage) {
            steps.add(new ReplayedStepOutcome(null, errorType, errorMessage));
            return this;
        }

        public Builder eventDelay(Duration delay) {
            this.eventDelayMs = delay != null ? Math.max(0L, delay.toMillis()) : 0L;
            return this;
        }

        public Builder textChunkSize(int chunkSize) {
            this.textChunkSize = Math.max(0, chunkSize);
            return this;
        }

        public ReplayLlmProvider build() {
            return new ReplayLlmProvider(steps, eventDelayMs, textChunkSize);
        }
    }
}
