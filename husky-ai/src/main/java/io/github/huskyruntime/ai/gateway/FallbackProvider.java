package io.github.huskyruntime.ai.gateway;

import io.github.huskyruntime.ai.error.AuthException;
import io.github.huskyruntime.ai.error.InvalidRequestException;
import io.github.huskyruntime.ai.error.RateLimitException;
import io.github.huskyruntime.ai.error.TransientLlmException;
import io.github.huskyruntime.ai.model.ChatRequest;
import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StreamEvent;
import io.github.huskyruntime.ai.provider.AbortSignal;
import io.github.huskyruntime.ai.provider.ContextOverflowException;
import io.github.huskyruntime.ai.provider.LlmProvider;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;

/**
 * LiteLLM-style ordered failover router with per-route cooldown windows and automatic
 * {@link ModelSpec} substitution.
 *
 * <p>Fails over on {@link RateLimitException}, {@link TransientLlmException}, and {@link AuthException}.
 * Never fails over on {@link ContextOverflowException} or {@link AbortSignal.AbortedException}.
 * If all routes are in cooldown, degrades gracefully by trying the earliest-expiring route.</p>
 */
public final class FallbackProvider implements LlmProvider {

    public record Route(ModelSpec model, LlmProvider provider) {
        public Route {
            model = Objects.requireNonNull(model, "model");
            provider = Objects.requireNonNull(provider, "provider");
        }
    }

    public static final Duration DEFAULT_COOLDOWN = Duration.ofSeconds(60);

    private final List<Route> routes;
    private final Duration cooldownDuration;
    private final Clock clock;
    private final ConcurrentMap<Integer, Instant> cooldownUntil = new ConcurrentHashMap<>();

    public FallbackProvider(List<Route> routes, Duration cooldownDuration, Clock clock) {
        Objects.requireNonNull(routes, "routes");
        if (routes.isEmpty()) {
            throw new IllegalArgumentException("FallbackProvider requires at least one route");
        }
        this.routes = List.copyOf(routes);
        this.cooldownDuration = cooldownDuration == null ? DEFAULT_COOLDOWN : cooldownDuration;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public static FallbackProvider of(List<Route> routes) {
        return new FallbackProvider(routes, DEFAULT_COOLDOWN, Clock.systemUTC());
    }

    public static FallbackProvider of(Route... routes) {
        return of(List.of(routes));
    }

    @Override
    public String id() {
        return "fallback(" + routes.size() + ")";
    }

    @Override
    public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
        Objects.requireNonNull(request, "request");
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        Consumer<StreamEvent> sink = onEvent == null ? ignored -> {} : onEvent;

        effectiveSignal.throwIfAborted();
        List<Integer> candidates = selectCandidateIndices();
        RuntimeException lastError = null;

        for (int idx : candidates) {
            effectiveSignal.throwIfAborted();
            Route route = routes.get(idx);
            ChatRequest routedRequest = request.withModel(route.model());
            java.util.concurrent.atomic.AtomicBoolean emittedOutput = new java.util.concurrent.atomic.AtomicBoolean(false);
            Consumer<StreamEvent> trackingSink = event -> {
                if (event instanceof StreamEvent.TextDelta
                        || event instanceof StreamEvent.ToolCallStart
                        || event instanceof StreamEvent.ToolCallDelta) {
                    emittedOutput.set(true);
                }
                sink.accept(event);
            };
            try {
                ChatResponse response = route.provider().stream(routedRequest, effectiveSignal, trackingSink);
                cooldownUntil.remove(idx);
                return response;
            } catch (AbortSignal.AbortedException | ContextOverflowException | InvalidRequestException terminal) {
                throw terminal;
            } catch (RuntimeException ex) {
                if (effectiveSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveSignal.reason());
                }
                if (isFailoverError(ex) && !emittedOutput.get()) {
                    cooldownUntil.put(idx, clock.instant().plus(cooldownDuration));
                    lastError = ex;
                    continue;
                }
                throw ex;
            }
        }

        throw lastError != null ? lastError : new TransientLlmException("All fallback routes failed", id(), 503, null, null);
    }

    public boolean isInCooldown(int routeIndex) {
        Instant until = cooldownUntil.get(routeIndex);
        return until != null && clock.instant().isBefore(until);
    }

    private List<Integer> selectCandidateIndices() {
        Instant now = clock.instant();
        List<Integer> healthy = new ArrayList<>(routes.size());
        for (int i = 0; i < routes.size(); i++) {
            Instant until = cooldownUntil.get(i);
            if (until == null || !now.isBefore(until)) {
                healthy.add(i);
            }
        }
        if (!healthy.isEmpty()) {
            return healthy;
        }
        // All routes cooled down: try earliest-expiring routes first.
        List<Integer> all = new ArrayList<>(routes.size());
        for (int i = 0; i < routes.size(); i++) {
            all.add(i);
        }
        all.sort(Comparator.comparing(i -> cooldownUntil.getOrDefault(i, Instant.EPOCH)));
        return all;
    }

    private static boolean isFailoverError(RuntimeException ex) {
        return ex instanceof RateLimitException || ex instanceof TransientLlmException || ex instanceof AuthException;
    }
}
