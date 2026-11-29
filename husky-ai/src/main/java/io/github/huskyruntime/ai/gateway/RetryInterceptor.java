package io.github.huskyruntime.ai.gateway;

import io.github.huskyruntime.ai.error.AuthException;
import io.github.huskyruntime.ai.error.InvalidRequestException;
import io.github.huskyruntime.ai.error.RateLimitException;
import io.github.huskyruntime.ai.error.TransientLlmException;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ContentBlock;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.ContextOverflowException;
import io.github.huskyruntime.ai.provider.LlmInterceptor;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Exponential-backoff retry middleware with jitter, {@code Retry-After} honoring,
 * empty-response retry, partial-stream protection, and immediate {@link AbortSignal} wakeup.
 */
public final class RetryInterceptor implements LlmInterceptor {

    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration duration, AbortSignal signal) throws InterruptedException;
    }

    public static final Sleeper DEFAULT_SLEEPER = (duration, signal) -> {
        if (duration == null || duration.isZero() || duration.isNegative()) {
            signal.throwIfAborted();
            return;
        }
        signal.throwIfAborted();
        CountDownLatch latch = new CountDownLatch(1);
        AutoCloseable reg = signal.onAbort(latch::countDown);
        try {
            signal.throwIfAborted();
            latch.await(duration.toMillis(), TimeUnit.MILLISECONDS);
            signal.throwIfAborted();
        } finally {
            try {
                reg.close();
            } catch (Exception ignored) {
                // Best-effort cleanup.
            }
        }
    };

    private final int maxRetries;
    private final Duration initialBackoff;
    private final Duration maxBackoff;
    private final double jitterFactor;
    private final boolean retryOnEmptyResponse;
    private final boolean retryAfterPartialOutput;
    private final Sleeper sleeper;

    private RetryInterceptor(Builder builder) {
        this.maxRetries = builder.maxRetries;
        this.initialBackoff = builder.initialBackoff;
        this.maxBackoff = builder.maxBackoff;
        this.jitterFactor = builder.jitterFactor;
        this.retryOnEmptyResponse = builder.retryOnEmptyResponse;
        this.retryAfterPartialOutput = builder.retryAfterPartialOutput;
        this.sleeper = builder.sleeper;
    }

    public static RetryInterceptor defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public ChatResponse intercept(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent, Chain next) {
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        Consumer<StreamEvent> sink = onEvent == null ? ignored -> {} : onEvent;

        int attempt = 0;
        while (true) {
            effectiveSignal.throwIfAborted();
            AtomicBoolean emittedOutput = new AtomicBoolean(false);
            Consumer<StreamEvent> trackingSink = event -> {
                if (event instanceof StreamEvent.TextDelta
                        || event instanceof StreamEvent.ToolCallStart
                        || event instanceof StreamEvent.ToolCallDelta) {
                    emittedOutput.set(true);
                }
                sink.accept(event);
            };

            try {
                ChatResponse response = next.proceed(request, effectiveSignal, trackingSink);
                if (retryOnEmptyResponse && isEmptyResponse(response) && !emittedOutput.get() && attempt < maxRetries) {
                    Duration delay = computeBackoff(attempt, null);
                    attempt++;
                    sink.accept(new StreamEvent.RetryScheduled(
                            attempt, maxRetries, Math.max(0L, delay.toMillis()), "Empty response from model"));
                    sleepOrAbort(delay, effectiveSignal);
                    continue;
                }
                return response;
            } catch (AbortSignal.AbortedException aborted) {
                throw aborted;
            } catch (AuthException | ContextOverflowException | InvalidRequestException nonRetryable) {
                throw nonRetryable;
            } catch (RuntimeException ex) {
                if (effectiveSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveSignal.reason());
                }
                if (!isRetryable(ex) || attempt >= maxRetries || (emittedOutput.get() && !retryAfterPartialOutput)) {
                    throw ex;
                }
                Duration retryAfter = ex instanceof RateLimitException rle ? rle.retryAfter().orElse(null) : null;
                Duration delay = computeBackoff(attempt, retryAfter);
                attempt++;
                String reason = (ex.getMessage() != null && !ex.getMessage().isBlank())
                        ? ex.getMessage().trim()
                        : ex.getClass().getSimpleName();
                sink.accept(new StreamEvent.RetryScheduled(
                        attempt, maxRetries, Math.max(0L, delay.toMillis()), reason));
                sleepOrAbort(delay, effectiveSignal);
            }
        }
    }

    private void sleepOrAbort(Duration delay, AbortSignal signal) {
        signal.throwIfAborted();
        try {
            sleeper.sleep(delay, signal);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AbortSignal.AbortedException("Retry sleep interrupted");
        }
        signal.throwIfAborted();
    }

    private Duration computeBackoff(int attempt, Duration retryAfter) {
        if (retryAfter != null) {
            if (retryAfter.isNegative()) {
                return Duration.ZERO;
            }
            return retryAfter.compareTo(maxBackoff) > 0 ? maxBackoff : retryAfter;
        }
        long baseMs = initialBackoff.toMillis();
        long maxMs = maxBackoff.toMillis();
        long expMs;
        if (attempt >= 30 || baseMs <= 0) {
            expMs = baseMs <= 0 ? 0L : maxMs;
        } else {
            long factor = 1L << attempt;
            expMs = baseMs > maxMs / factor ? maxMs : baseMs * factor;
        }
        expMs = Math.min(expMs, maxMs);
        if (jitterFactor > 0.0 && expMs > 0) {
            double multiplier = 1.0 - jitterFactor * ThreadLocalRandom.current().nextDouble();
            expMs = Math.max(0L, Math.round(expMs * multiplier));
        }
        return Duration.ofMillis(expMs);
    }

    private static boolean isRetryable(RuntimeException ex) {
        return ex instanceof RateLimitException || ex instanceof TransientLlmException;
    }

    private static boolean isEmptyResponse(ChatResponse response) {
        if (response == null || response.message() == null) {
            return true;
        }
        for (ContentBlock block : response.message().content()) {
            switch (block) {
                case ContentBlock.TextBlock tb -> {
                    if (!tb.text().isBlank()) {
                        return false;
                    }
                }
                case ContentBlock.ThinkingBlock th -> {
                    if (!th.thinking().isBlank()) {
                        return false;
                    }
                }
                case ContentBlock.ToolCallBlock ignored -> {
                    return false;
                }
                case ContentBlock.ImageBlock ignored -> {
                    return false;
                }
                case ContentBlock.ToolResultBlock ignored -> {
                    return false;
                }
            }
        }
        return true;
    }

    public static final class Builder {
        private int maxRetries = 3;
        private Duration initialBackoff = Duration.ofMillis(500);
        private Duration maxBackoff = Duration.ofSeconds(30);
        private double jitterFactor = 0.25;
        private boolean retryOnEmptyResponse = false;
        private boolean retryAfterPartialOutput = false;
        private Sleeper sleeper = DEFAULT_SLEEPER;

        private Builder() {}

        public Builder maxRetries(int maxRetries) {
            if (maxRetries < 0) {
                throw new IllegalArgumentException("maxRetries must be >= 0");
            }
            this.maxRetries = maxRetries;
            return this;
        }

        public Builder initialBackoff(Duration initialBackoff) {
            this.initialBackoff = Objects.requireNonNull(initialBackoff, "initialBackoff");
            return this;
        }

        public Builder maxBackoff(Duration maxBackoff) {
            this.maxBackoff = Objects.requireNonNull(maxBackoff, "maxBackoff");
            return this;
        }

        public Builder jitterFactor(double jitterFactor) {
            if (jitterFactor < 0.0 || jitterFactor > 1.0) {
                throw new IllegalArgumentException("jitterFactor must be in [0.0, 1.0]");
            }
            this.jitterFactor = jitterFactor;
            return this;
        }

        public Builder retryOnEmptyResponse(boolean retryOnEmptyResponse) {
            this.retryOnEmptyResponse = retryOnEmptyResponse;
            return this;
        }

        public Builder retryAfterPartialOutput(boolean retryAfterPartialOutput) {
            this.retryAfterPartialOutput = retryAfterPartialOutput;
            return this;
        }

        public Builder sleeper(Sleeper sleeper) {
            this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
            return this;
        }

        public RetryInterceptor build() {
            return new RetryInterceptor(this);
        }
    }
}
