package io.github.huskyruntime.ai.provider;

import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.StreamEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Composes an {@link LlmProvider} with an ordered waterfall chain of {@link LlmInterceptor}s.
 */
public final class LlmClient {

    private final LlmProvider provider;
    private final List<LlmInterceptor> interceptors;

    public LlmClient(LlmProvider provider, List<LlmInterceptor> interceptors) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.interceptors = interceptors == null ? List.of() : List.copyOf(interceptors);
    }

    public static LlmClient of(LlmProvider provider) {
        return new LlmClient(provider, List.of());
    }

    public LlmClient withInterceptor(LlmInterceptor interceptor) {
        List<LlmInterceptor> updated = new ArrayList<>(interceptors);
        updated.add(Objects.requireNonNull(interceptor, "interceptor"));
        return new LlmClient(provider, updated);
    }

    public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        Consumer<StreamEvent> sink = onEvent == null ? ignored -> {} : onEvent;
        LlmInterceptor.Chain terminal = provider::stream;
        LlmInterceptor.Chain chain = terminal;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            LlmInterceptor interceptor = interceptors.get(i);
            LlmInterceptor.Chain next = chain;
            chain = (req, sig, ev) -> interceptor.intercept(req, sig, ev, next);
        }
        return chain.proceed(request, effectiveSignal, sink);
    }

    public ChatResponse complete(ChatRequest request, AbortSignal signal) {
        return stream(request, signal, ignored -> {});
    }
}
