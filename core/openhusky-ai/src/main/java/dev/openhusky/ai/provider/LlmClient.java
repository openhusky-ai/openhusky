package dev.openhusky.ai.provider;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StreamEvent;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Composes an {@link LlmProvider} with an ordered waterfall chain of {@link LlmInterceptor}s.
 */
public final class LlmClient {

    public static final Duration DEFAULT_PING_TIMEOUT = Duration.ofSeconds(15);

    private static final int MAX_PING_REPLY_PREVIEW_CHARS = 120;
    private static final Pattern BEARER_SECRET_PATTERN =
            Pattern.compile("(?i)\\b(Bearer\\s+)[^\\s,;\"']+");
    private static final Pattern SK_SECRET_PATTERN =
            Pattern.compile("\\bsk-[A-Za-z0-9_\\-]{3,}");
    private static final Pattern GOOGLE_KEY_PATTERN =
            Pattern.compile("\\bAIza[A-Za-z0-9_\\-]{10,}");

    private static final class PingTimeoutSchedulerHolder {
        static final ScheduledExecutorService INSTANCE = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "openhusky-llm-ping-timeout");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Result of a non-throwing {@link #ping(ModelSpec)} connectivity &amp; credential check.
     */
    public record PingResult(
            boolean ok,
            long latencyMs,
            String modelId,
            String replyPreview,
            String error
    ) {
        public PingResult {
            latencyMs = Math.max(0L, latencyMs);
            modelId = modelId == null ? "" : modelId;
            replyPreview = replyPreview == null ? "" : replyPreview;
        }
    }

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

    /**
     * Performs a lightweight connectivity and credential check against {@code model} with the
     * default 15-second hard timeout. Never throws on provider, network, or timeout failures.
     */
    public PingResult ping(ModelSpec model) {
        return ping(model, DEFAULT_PING_TIMEOUT);
    }

    /**
     * Performs a lightweight connectivity and credential check against {@code model} with a hard
     * {@code timeout}. Never throws on provider, network, or timeout failures; any credentials
     * matching {@code Bearer ...} or {@code sk-...} in error details are defensively redacted.
     */
    public PingResult ping(ModelSpec model, Duration timeout) {
        Objects.requireNonNull(model, "model");
        Duration effectiveTimeout = timeout != null ? timeout : DEFAULT_PING_TIMEOUT;
        if (effectiveTimeout.isZero() || effectiveTimeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive: " + effectiveTimeout);
        }

        ChatRequest request = ChatRequest.builder(model)
                .messages(List.of(Message.UserMessage.of("Reply OK")))
                .maxOutputTokens(16)
                .reasoningEffort(ReasoningEffort.NONE)
                .build();

        long startNanos = System.nanoTime();
        AtomicBoolean timedOut = new AtomicBoolean(false);
        try (AbortSignal.Controller controller = AbortSignal.create()) {
            ScheduledFuture<?> timeoutFuture = PingTimeoutSchedulerHolder.INSTANCE.schedule(() -> {
                timedOut.set(true);
                controller.abort("Ping timed out after " + effectiveTimeout);
            }, effectiveTimeout.toNanos(), TimeUnit.NANOSECONDS);
            try {
                ChatResponse response = complete(request, controller.signal());
                long latencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                String modelId = (response != null && response.modelId() != null && !response.modelId().isBlank())
                        ? response.modelId()
                        : model.id();
                String preview = (response != null && response.message() != null)
                        ? truncate(response.message().plainText(), MAX_PING_REPLY_PREVIEW_CHARS)
                        : "";
                return new PingResult(true, latencyMs, modelId, preview, null);
            } catch (Exception ex) {
                long latencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                String rawMsg = timedOut.get()
                        ? "Ping timed out after " + effectiveTimeout
                        : (ex.getMessage() != null && !ex.getMessage().isBlank()
                                ? ex.getMessage()
                                : ex.getClass().getSimpleName());
                return new PingResult(false, latencyMs, model.id(), "", redactSecrets(rawMsg));
            } finally {
                timeoutFuture.cancel(false);
            }
        }
    }

    static String redactSecrets(String message) {
        if (message == null || message.isEmpty()) {
            return "";
        }
        String redacted = BEARER_SECRET_PATTERN.matcher(message).replaceAll("$1[REDACTED]");
        redacted = SK_SECRET_PATTERN.matcher(redacted).replaceAll("sk-[REDACTED]");
        redacted = GOOGLE_KEY_PATTERN.matcher(redacted).replaceAll("AIza[REDACTED]");
        return redacted;
    }

    private static String truncate(String text, int maxChars) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String trimmed = text.trim();
        if (trimmed.length() <= maxChars) {
            return trimmed;
        }
        return trimmed.substring(0, maxChars) + "...";
    }
}
