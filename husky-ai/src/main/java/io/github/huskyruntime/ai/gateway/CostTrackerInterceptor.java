package io.github.huskyruntime.ai.gateway;

import io.github.huskyruntime.ai.catalog.ModelCatalog;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.CostBreakdown;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.LlmInterceptor;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * Lock-free cumulative USD cost &amp; token accounting interceptor with per-call callback.
 */
public final class CostTrackerInterceptor implements LlmInterceptor {

    public record CostRecord(
            ModelSpec model,
            TokenUsage usage,
            CostBreakdown cost,
            Instant timestamp
    ) {}

    private final ModelCatalog catalog;
    private final Consumer<CostRecord> listener;
    private final AtomicReference<CostBreakdown> totalCost = new AtomicReference<>(CostBreakdown.ZERO);
    private final AtomicReference<TokenUsage> totalUsage = new AtomicReference<>(TokenUsage.ZERO);
    private final LongAdder callCount = new LongAdder();

    public CostTrackerInterceptor() {
        this(ModelCatalog.defaults(), null);
    }

    public CostTrackerInterceptor(Consumer<CostRecord> listener) {
        this(ModelCatalog.defaults(), listener);
    }

    public CostTrackerInterceptor(ModelCatalog catalog, Consumer<CostRecord> listener) {
        this.catalog = catalog == null ? ModelCatalog.defaults() : catalog;
        this.listener = listener;
    }

    @Override
    public ChatResponse intercept(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent, Chain next) {
        ChatResponse response = next.proceed(request, signal, onEvent);
        if (response != null) {
            TokenUsage usage = response.usage() != null ? response.usage() : TokenUsage.ZERO;
            ModelSpec billedModel = resolveBilledModel(request.model(), response.modelId());
            CostBreakdown cost = catalog.calculateCost(billedModel, usage);
            totalCost.accumulateAndGet(cost, CostBreakdown::plus);
            totalUsage.accumulateAndGet(usage, TokenUsage::plus);
            callCount.increment();
            if (listener != null) {
                listener.accept(new CostRecord(billedModel, usage, cost, Instant.now()));
            }
        }
        return response;
    }

    private ModelSpec resolveBilledModel(ModelSpec requestedModel, String responseModelId) {
        if (responseModelId != null && !responseModelId.isBlank()
                && (requestedModel == null || !responseModelId.equals(requestedModel.id()))) {
            return catalog.find(responseModelId).orElse(requestedModel);
        }
        return requestedModel;
    }

    public CostBreakdown totalCost() {
        return totalCost.get();
    }

    public TokenUsage totalUsage() {
        return totalUsage.get();
    }

    public long callCount() {
        return callCount.sum();
    }

    public void reset() {
        totalCost.set(CostBreakdown.ZERO);
        totalUsage.set(TokenUsage.ZERO);
        callCount.reset();
    }
}
