package io.github.huskyruntime.ai.gateway;

import io.github.huskyruntime.ai.catalog.ModelCatalog;
import io.github.huskyruntime.ai.error.AuthException;
import io.github.huskyruntime.ai.error.RateLimitException;
import io.github.huskyruntime.ai.error.TransientLlmException;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.CostBreakdown;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.ContextOverflowException;
import io.github.huskyruntime.ai.provider.LlmClient;
import io.github.huskyruntime.ai.provider.LlmProvider;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class GatewayMiddlewareTest {

    private static final ModelSpec MODEL_A = new ModelSpec(
            "primary-model", "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
            128_000, 16_384, ModelSpec.Capabilities.standard(),
            new ModelSpec.Pricing(2.0, 10.0, 1.0, 0.0));

    private static final ModelSpec MODEL_B = new ModelSpec(
            "backup-model", "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES,
            200_000, 32_000, ModelSpec.Capabilities.full(),
            new ModelSpec.Pricing(3.0, 15.0, 0.3, 3.75));

    @Test
    void retryInterceptorHonorsRetryAfterExponentialBackoffAndNeverRetriesFatalErrors() {
        List<Duration> recordedSleeps = new ArrayList<>();
        AtomicInteger attempts = new AtomicInteger();

        LlmProvider flaky = (req, sig, onEvent) -> {
            int n = attempts.incrementAndGet();
            if (n == 1) {
                throw new RateLimitException("rate limit", "openai", "", Duration.ofSeconds(3), null);
            }
            if (n == 2) {
                throw new TransientLlmException("503", "openai", 503, "", null);
            }
            onEvent.accept(new StreamEvent.TextDelta("ok"));
            return new ChatResponse(Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, MODEL_A.id());
        };

        RetryInterceptor retry = RetryInterceptor.builder()
                .maxRetries(3)
                .initialBackoff(Duration.ofMillis(200))
                .maxBackoff(Duration.ofSeconds(10))
                .jitterFactor(0.0)
                .sleeper((d, s) -> recordedSleeps.add(d))
                .build();

        List<StreamEvent> capturedEvents = new ArrayList<>();
        ChatResponse resp = LlmClient.of(flaky).withInterceptor(retry)
                .stream(ChatRequest.builder(MODEL_A).messages(List.of(Message.UserMessage.of("hi"))).build(),
                        AbortSignal.none(), capturedEvents::add);
        assertEquals("ok", resp.message().plainText());
        assertEquals(3, attempts.get());
        assertEquals(List.of(Duration.ofSeconds(3), Duration.ofMillis(400)), recordedSleeps);
        List<StreamEvent.RetryScheduled> retryEvents = capturedEvents.stream()
                .filter(StreamEvent.RetryScheduled.class::isInstance)
                .map(StreamEvent.RetryScheduled.class::cast)
                .toList();
        assertEquals(2, retryEvents.size());
        assertEquals(1, retryEvents.get(0).attempt());
        assertEquals(3, retryEvents.get(0).maxRetries());
        assertEquals(3000L, retryEvents.get(0).delayMs());
        assertEquals("rate limit", retryEvents.get(0).reason());
        assertEquals(2, retryEvents.get(1).attempt());
        assertEquals(400L, retryEvents.get(1).delayMs());
        assertEquals("503", retryEvents.get(1).reason());

        // Zero retries on AuthException and ContextOverflowException
        AtomicInteger authCalls = new AtomicInteger();
        LlmClient authClient = LlmClient.of((LlmProvider) (req, sig, ev) -> {
            authCalls.incrementAndGet();
            throw new AuthException("bad key", "openai", 401, "", null);
        }).withInterceptor(retry);
        assertThrows(AuthException.class, () -> authClient.complete(
                ChatRequest.builder(MODEL_A).build(), AbortSignal.none()));
        assertEquals(1, authCalls.get());

        AtomicInteger overflowCalls = new AtomicInteger();
        LlmClient overflowClient = LlmClient.of((LlmProvider) (req, sig, ev) -> {
            overflowCalls.incrementAndGet();
            throw new ContextOverflowException("too long");
        }).withInterceptor(retry);
        assertThrows(ContextOverflowException.class, () -> overflowClient.complete(
                ChatRequest.builder(MODEL_A).build(), AbortSignal.none()));
        assertEquals(1, overflowCalls.get());

        // Abort during backoff sleep stops immediately
        AbortSignal.Controller ctrl = AbortSignal.create();
        LlmClient abortClient = LlmClient.of((LlmProvider) (req, sig, ev) -> {
            throw new TransientLlmException("503", "openai", 503, "", null);
        }).withInterceptor(RetryInterceptor.builder()
                .maxRetries(3)
                .initialBackoff(Duration.ofSeconds(30))
                .sleeper((d, s) -> {
                    ctrl.abort("cancelled in sleep");
                    RetryInterceptor.DEFAULT_SLEEPER.sleep(d, s);
                })
                .build());
        assertThrows(AbortSignal.AbortedException.class, () -> abortClient.complete(
                ChatRequest.builder(MODEL_A).build(), ctrl.signal()));
    }

    @Test
    void fallbackProviderRotatesOnFailuresRespectsCooldownAndDoesNotFailoverOnOverflow() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-01T00:00:00Z"));
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger backupCalls = new AtomicInteger();
        AtomicReference<ModelSpec> seenBackupModel = new AtomicReference<>();

        LlmProvider primary = (req, sig, ev) -> {
            int n = primaryCalls.incrementAndGet();
            if (n == 1) {
                throw new RateLimitException("429", "openai", "", null, null);
            }
            return new ChatResponse(Message.AssistantMessage.text("from primary"),
                    StopReason.END_TURN, TokenUsage.ZERO, req.model().id());
        };
        LlmProvider backup = (req, sig, ev) -> {
            backupCalls.incrementAndGet();
            seenBackupModel.set(req.model());
            return new ChatResponse(Message.AssistantMessage.text("from backup"),
                    StopReason.END_TURN, TokenUsage.ZERO, req.model().id());
        };

        FallbackProvider router = new FallbackProvider(
                List.of(new FallbackProvider.Route(MODEL_A, primary), new FallbackProvider.Route(MODEL_B, backup)),
                Duration.ofSeconds(30),
                clock);

        ChatRequest req = ChatRequest.builder(MODEL_A).messages(List.of(Message.UserMessage.of("hi"))).build();

        // Call 1: primary fails -> backup succeeds with MODEL_B substituted; primary enters cooldown
        ChatResponse r1 = router.complete(req, AbortSignal.none());
        assertEquals("from backup", r1.message().plainText());
        assertEquals(MODEL_B, seenBackupModel.get());
        assertTrue(router.isInCooldown(0));

        // Call 2 (within cooldown): primary skipped -> directly hits backup
        ChatResponse r2 = router.complete(req, AbortSignal.none());
        assertEquals("from backup", r2.message().plainText());
        assertEquals(1, primaryCalls.get());
        assertEquals(2, backupCalls.get());

        // Advance clock past cooldown -> primary recovers!
        clock.advance(Duration.ofSeconds(31));
        assertFalse(router.isInCooldown(0));
        ChatResponse r3 = router.complete(req, AbortSignal.none());
        assertEquals("from primary", r3.message().plainText());
        assertEquals(2, primaryCalls.get());

        // ContextOverflowException must NOT trigger failover
        FallbackProvider overflowRouter = FallbackProvider.of(
                new FallbackProvider.Route(MODEL_A, (q, s, e) -> {
                    throw new ContextOverflowException("too long");
                }),
                new FallbackProvider.Route(MODEL_B, backup)
        );
        assertThrows(ContextOverflowException.class, () -> overflowRouter.complete(req, AbortSignal.none()));
        assertEquals(2, backupCalls.get(), "Backup must not be called on ContextOverflowException");
    }

    @Test
    void costTrackerAccumulatesExactUsdAcrossMultipleCalls() {
        ModelCatalog catalog = ModelCatalog.empty();
        catalog.register(MODEL_A);
        catalog.register(MODEL_B);

        List<CostTrackerInterceptor.CostRecord> records = new ArrayList<>();
        CostTrackerInterceptor tracker = new CostTrackerInterceptor(catalog, records::add);

        AtomicInteger call = new AtomicInteger();
        LlmProvider stub = (req, sig, ev) -> {
            if (call.incrementAndGet() == 1) {
                // MODEL_A: 500k input * 2.0 + 100k output * 10.0 = 1.00 + 1.00 = 2.00
                return new ChatResponse(Message.AssistantMessage.text("a"),
                        StopReason.END_TURN, new TokenUsage(500_000, 100_000, 0, 0), MODEL_A.id());
            }
            // MODEL_B: 100k input * 3.0 + 20k output * 15.0 + 100k cacheRead * 0.30 = 0.30 + 0.30 + 0.03 = 0.63
            return new ChatResponse(Message.AssistantMessage.text("b"),
                    StopReason.END_TURN, new TokenUsage(100_000, 20_000, 100_000, 0), MODEL_B.id());
        };

        LlmClient client = LlmClient.of(stub).withInterceptor(tracker);
        client.complete(ChatRequest.builder(MODEL_A).build(), AbortSignal.none());
        client.complete(ChatRequest.builder(MODEL_B).build(), AbortSignal.none());

        assertEquals(2, tracker.callCount());
        assertEquals(2, records.size());
        CostBreakdown total = tracker.totalCost();
        assertEquals(0, new BigDecimal("2.63").compareTo(total.totalCostUsd()));
        assertEquals(600_000, tracker.totalUsage().inputTokens());
        assertEquals(120_000, tracker.totalUsage().outputTokens());
    }

    @Test
    void fallbackDoesNotFailOverAfterPartialOutputAndCostTrackerBillsExecutedModel() {
        ModelCatalog catalog = ModelCatalog.empty();
        catalog.register(MODEL_A);
        catalog.register(MODEL_B);

        // 1. Mid-stream failure after partial output must NOT silently fail over to backup
        AtomicInteger backupCalls = new AtomicInteger();
        FallbackProvider partialRouter = FallbackProvider.of(
                new FallbackProvider.Route(MODEL_A, (req, sig, ev) -> {
                    ev.accept(new StreamEvent.TextDelta("halfway..."));
                    throw new TransientLlmException("connection reset", "openai", 503, "", null);
                }),
                new FallbackProvider.Route(MODEL_B, (req, sig, ev) -> {
                    backupCalls.incrementAndGet();
                    return new ChatResponse(Message.AssistantMessage.text("backup"),
                            StopReason.END_TURN, TokenUsage.ZERO, MODEL_B.id());
                })
        );
        assertThrows(TransientLlmException.class, () -> partialRouter.stream(
                ChatRequest.builder(MODEL_A).build(), AbortSignal.none(), e -> {}));
        assertEquals(0, backupCalls.get(), "Must not fail over after partial output was emitted");

        // 2. When FallbackProvider switches from MODEL_A to MODEL_B, CostTrackerInterceptor bills MODEL_B
        List<CostTrackerInterceptor.CostRecord> records = new ArrayList<>();
        CostTrackerInterceptor tracker = new CostTrackerInterceptor(catalog, records::add);
        FallbackProvider failoverRouter = FallbackProvider.of(
                new FallbackProvider.Route(MODEL_A, (req, sig, ev) -> {
                    throw new RateLimitException("429", "openai", "", null, null);
                }),
                new FallbackProvider.Route(MODEL_B, (req, sig, ev) -> new ChatResponse(
                        Message.AssistantMessage.text("from backup"),
                        StopReason.END_TURN,
                        new TokenUsage(1_000_000, 0, 0, 0),
                        MODEL_B.id()))
        );
        LlmClient.of(failoverRouter).withInterceptor(tracker)
                .complete(ChatRequest.builder(MODEL_A).build(), AbortSignal.none());

        assertEquals(1, records.size());
        assertEquals(MODEL_B.id(), records.get(0).model().id());
        assertEquals(0, new BigDecimal("3.00").compareTo(tracker.totalCost().totalCostUsd()));
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        MutableClock(Instant initial) {
            this.instant = initial;
        }

        void advance(Duration delta) {
            this.instant = this.instant.plus(delta);
        }

        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
