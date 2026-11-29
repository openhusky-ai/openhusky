package dev.openhusky.examples.common;

import com.sun.net.httpserver.Headers;
import dev.openhusky.ai.catalog.ModelCatalog;
import dev.openhusky.ai.error.LlmException;
import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.transport.Providers;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Auto-detects live LLM credentials from environment variables or per-request BYOK HTTP headers
 * and falls back cleanly to deterministic offline scripted providers when no API key is configured.
 */
public final class DemoProviderFactory {

    public static final String HEADER_PROVIDER = "X-OpenHusky-Provider";
    public static final String HEADER_BASE_URL = "X-OpenHusky-Base-Url";
    public static final String HEADER_MODEL = "X-OpenHusky-Model";
    public static final String HEADER_API_KEY = "X-OpenHusky-Api-Key";
    public static final String HEADER_LANG = "X-OpenHusky-Lang";

    private static final Pattern BEARER_TOKEN_PATTERN = Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._\\-]{6,}");
    private static final ThreadLocal<RequestContext> REQUEST_CONTEXT = new ThreadLocal<>();

    public record RequestContext(ProviderSelection providerOverride, String language) {}

    public record ProviderSelection(
            LlmProvider provider,
            ModelSpec model,
            boolean live,
            String mode,
            String providerId,
            String modelId,
            String displayLabel
    ) {}

    private DemoProviderFactory() {}

    public static Optional<ProviderSelection> fromHttpHeaders(Headers headers) {
        if (headers == null) {
            return Optional.empty();
        }
        return fromValues(
                headers.getFirst(HEADER_PROVIDER),
                headers.getFirst(HEADER_BASE_URL),
                headers.getFirst(HEADER_MODEL),
                headers.getFirst(HEADER_API_KEY)
        );
    }

    public static Optional<ProviderSelection> fromValues(
            String provider,
            String baseUrl,
            String model,
            String apiKey
    ) {
        String key = nonBlank(apiKey);
        if (key == null) {
            return Optional.empty();
        }

        String providerId = nonBlankOrDefault(provider, "openai").toLowerCase(Locale.ROOT);
        String rawBaseUrl = nonBlank(baseUrl);
        String normalizedBaseUrl;
        String effectiveModelId;
        ModelSpec.Protocol protocol;
        String modelProviderId;
        LlmProvider wireProvider;

        switch (providerId) {
            case "openai" -> {
                normalizedBaseUrl = stripTrailingV1(validateHttpBaseUrl(
                        rawBaseUrl != null ? rawBaseUrl : Providers.DEFAULT_OPENAI_BASE_URL));
                effectiveModelId = nonBlankOrDefault(model, "gpt-4o-mini");
                protocol = ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS;
                modelProviderId = "openai";
                wireProvider = Providers.openai(key, normalizedBaseUrl);
            }
            case "openai-responses" -> {
                normalizedBaseUrl = stripTrailingV1(validateHttpBaseUrl(
                        rawBaseUrl != null ? rawBaseUrl : Providers.DEFAULT_OPENAI_BASE_URL));
                effectiveModelId = nonBlankOrDefault(model, "gpt-4.1-mini");
                protocol = ModelSpec.Protocol.OPENAI_RESPONSES;
                modelProviderId = "openai";
                wireProvider = Providers.openaiResponses(key, normalizedBaseUrl);
            }
            case "anthropic" -> {
                normalizedBaseUrl = stripTrailingV1(validateHttpBaseUrl(
                        rawBaseUrl != null ? rawBaseUrl : Providers.DEFAULT_ANTHROPIC_BASE_URL));
                effectiveModelId = nonBlankOrDefault(model, "claude-sonnet-4-20250514");
                protocol = ModelSpec.Protocol.ANTHROPIC_MESSAGES;
                modelProviderId = "anthropic";
                wireProvider = Providers.anthropic(key, normalizedBaseUrl);
            }
            case "gemini", "google" -> {
                normalizedBaseUrl = validateHttpBaseUrl(
                        rawBaseUrl != null ? rawBaseUrl : Providers.DEFAULT_GEMINI_BASE_URL);
                effectiveModelId = nonBlankOrDefault(model, "gemini-2.5-flash");
                protocol = ModelSpec.Protocol.GOOGLE_GEMINI;
                modelProviderId = "google";
                wireProvider = Providers.gemini(key, normalizedBaseUrl);
            }
            case "deepseek" -> {
                normalizedBaseUrl = stripTrailingV1(validateHttpBaseUrl(
                        rawBaseUrl != null ? rawBaseUrl : Providers.DEFAULT_DEEPSEEK_BASE_URL));
                effectiveModelId = nonBlankOrDefault(model, "deepseek-chat");
                protocol = ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS;
                modelProviderId = "deepseek";
                wireProvider = Providers.deepseek(key, normalizedBaseUrl);
            }
            case "openai-compat" -> {
                if (rawBaseUrl == null) {
                    throw new IllegalArgumentException("Base URL is required for openai-compat provider");
                }
                normalizedBaseUrl = stripTrailingV1(validateHttpBaseUrl(rawBaseUrl));
                effectiveModelId = nonBlankOrDefault(model, "gpt-4o-mini");
                protocol = ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS;
                modelProviderId = "openai-compat";
                wireProvider = Providers.openai(key, normalizedBaseUrl);
            }
            default -> throw new IllegalArgumentException("Unsupported BYOK provider: " + providerId);
        }

        ModelSpec spec = resolveModel(effectiveModelId, modelProviderId, protocol);
        LlmProvider safeProvider = new SecretRedactingLlmProvider(wireProvider, key);
        return Optional.of(new ProviderSelection(
                safeProvider,
                spec,
                true,
                "live",
                providerId,
                spec.id(),
                "Live · " + providerId + "/" + spec.id()
        ));
    }

    public static String validateHttpBaseUrl(String baseUrl) {
        String trimmed = nonBlank(baseUrl);
        if (trimmed == null) {
            throw new IllegalArgumentException("Base URL must not be blank");
        }
        final URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid Base URL: " + trimmed);
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("Base URL must use http or https scheme");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Base URL must include a valid host");
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String stripTrailingV1(String baseUrl) {
        if (baseUrl.length() > 3 && baseUrl.regionMatches(true, baseUrl.length() - 3, "/v1", 0, 3)) {
            return baseUrl.substring(0, baseUrl.length() - 3);
        }
        return baseUrl;
    }

    public static String redactSecret(String text, String apiKey) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String sanitized = text;
        String key = nonBlank(apiKey);
        if (key != null) {
            sanitized = sanitized.replace(key, "[REDACTED]");
        }
        sanitized = BEARER_TOKEN_PATTERN.matcher(sanitized).replaceAll("$1[REDACTED]");
        return sanitized;
    }

    public static String langFromHeaders(Headers headers) {
        if (headers == null) {
            return "en";
        }
        String raw = nonBlank(headers.getFirst(HEADER_LANG));
        if (raw != null && raw.toLowerCase(Locale.ROOT).startsWith("zh")) {
            return "zh";
        }
        return "en";
    }

    public static AutoCloseable bindRequestContext(ProviderSelection providerOverride, String language) {
        RequestContext previous = REQUEST_CONTEXT.get();
        String normalizedLang = (language != null && language.toLowerCase(Locale.ROOT).startsWith("zh")) ? "zh" : "en";
        REQUEST_CONTEXT.set(new RequestContext(providerOverride, normalizedLang));
        return () -> {
            if (previous == null) {
                REQUEST_CONTEXT.remove();
            } else {
                REQUEST_CONTEXT.set(previous);
            }
        };
    }

    public static ProviderSelection currentProviderOverride() {
        RequestContext ctx = REQUEST_CONTEXT.get();
        return ctx != null ? ctx.providerOverride() : null;
    }

    public static String currentLanguage() {
        RequestContext ctx = REQUEST_CONTEXT.get();
        return ctx != null ? ctx.language() : "en";
    }

    public static String appendLanguageHint(String basePrompt, String language) {
        if (language != null && language.toLowerCase(Locale.ROOT).startsWith("zh")) {
            return basePrompt + "\n\nLanguage preference: Respond naturally in Simplified Chinese (简体中文) "
                    + "while keeping SKU codes, policy/skill identifiers, and tool names exact.";
        }
        return basePrompt;
    }

    private static final class SecretRedactingLlmProvider implements LlmProvider {
        private final LlmProvider delegate;
        private final String apiKey;

        private SecretRedactingLlmProvider(LlmProvider delegate, String apiKey) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
            this.apiKey = apiKey;
        }

        @Override
        public String id() {
            return delegate.id();
        }

        @Override
        public ChatResponse stream(ChatRequest request, AbortSignal signal, Consumer<StreamEvent> onEvent) {
            try {
                return delegate.stream(request, signal, onEvent);
            } catch (RuntimeException ex) {
                throw sanitizeException(ex);
            }
        }

        @Override
        public ChatResponse complete(ChatRequest request, AbortSignal signal) {
            try {
                return delegate.complete(request, signal);
            } catch (RuntimeException ex) {
                throw sanitizeException(ex);
            }
        }

        private RuntimeException sanitizeException(RuntimeException ex) {
            if (ex instanceof LlmException le) {
                return new LlmException(
                        redactSecret(le.getMessage(), apiKey),
                        le.providerId(),
                        le.statusCode(),
                        le.isRetryable(),
                        redactSecret(le.responseBody(), apiKey),
                        null
                );
            }
            return new IllegalStateException(redactSecret(ex.getMessage(), apiKey));
        }
    }

    public static ProviderSelection select(
            boolean forceMock,
            Supplier<LlmProvider> scriptedSupplier,
            ModelSpec scriptedModel
    ) {
        return select(forceMock, scriptedSupplier, scriptedModel, System.getenv());
    }

    static ProviderSelection select(
            boolean forceMock,
            Supplier<LlmProvider> scriptedSupplier,
            ModelSpec scriptedModel,
            Map<String, String> env
    ) {
        Objects.requireNonNull(scriptedSupplier, "scriptedSupplier");
        Objects.requireNonNull(scriptedModel, "scriptedModel");
        if (forceMock || env == null) {
            return offline(scriptedSupplier.get(), scriptedModel);
        }

        String openHuskyKey = nonBlank(env.get("OPENHUSKY_API_KEY"));
        if (openHuskyKey != null) {
            return buildCustomOrOpenAi(openHuskyKey, env);
        }

        String openAiKey = nonBlank(env.get("OPENAI_API_KEY"));
        if (openAiKey != null) {
            String baseUrl = nonBlankOrDefault(env.get("OPENAI_BASE_URL"), Providers.DEFAULT_OPENAI_BASE_URL);
            String modelId = nonBlankOrDefault(env.get("OPENAI_MODEL"), "gpt-4o-mini");
            ModelSpec model = resolveModel(modelId, "openai", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS);
            return live(Providers.openai(openAiKey, baseUrl), model);
        }

        String anthropicKey = nonBlank(env.get("ANTHROPIC_API_KEY"));
        if (anthropicKey != null) {
            String baseUrl = nonBlankOrDefault(env.get("ANTHROPIC_BASE_URL"), Providers.DEFAULT_ANTHROPIC_BASE_URL);
            String modelId = nonBlankOrDefault(env.get("ANTHROPIC_MODEL"), "claude-sonnet-4-20250514");
            ModelSpec model = resolveModel(modelId, "anthropic", ModelSpec.Protocol.ANTHROPIC_MESSAGES);
            return live(Providers.anthropic(anthropicKey, baseUrl), model);
        }

        String deepseekKey = nonBlank(env.get("DEEPSEEK_API_KEY"));
        if (deepseekKey != null) {
            String baseUrl = nonBlankOrDefault(env.get("DEEPSEEK_BASE_URL"), Providers.DEFAULT_DEEPSEEK_BASE_URL);
            String modelId = nonBlankOrDefault(env.get("DEEPSEEK_MODEL"), "deepseek-chat");
            ModelSpec model = resolveModel(modelId, "deepseek", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS);
            return live(Providers.deepseek(deepseekKey, baseUrl), model);
        }

        String geminiKey = nonBlank(env.get("GEMINI_API_KEY"));
        if (geminiKey != null) {
            String baseUrl = nonBlankOrDefault(env.get("GEMINI_BASE_URL"), Providers.DEFAULT_GEMINI_BASE_URL);
            String modelId = nonBlankOrDefault(env.get("GEMINI_MODEL"), "gemini-2.5-flash");
            ModelSpec model = resolveModel(modelId, "google", ModelSpec.Protocol.GOOGLE_GEMINI);
            return live(Providers.gemini(geminiKey, baseUrl), model);
        }

        return offline(scriptedSupplier.get(), scriptedModel);
    }

    private static ProviderSelection buildCustomOrOpenAi(String apiKey, Map<String, String> env) {
        String providerId = nonBlankOrDefault(env.get("OPENHUSKY_PROVIDER"), "openai").toLowerCase(Locale.ROOT);
        String modelId = nonBlankOrDefault(env.get("OPENHUSKY_MODEL"), switch (providerId) {
            case "anthropic" -> "claude-sonnet-4-20250514";
            case "deepseek" -> "deepseek-chat";
            case "google", "gemini" -> "gemini-2.5-flash";
            default -> "gpt-4o-mini";
        });
        LlmProvider provider = switch (providerId) {
            case "anthropic" -> Providers.anthropic(apiKey,
                    nonBlankOrDefault(env.get("OPENHUSKY_BASE_URL"), Providers.DEFAULT_ANTHROPIC_BASE_URL));
            case "deepseek" -> Providers.deepseek(apiKey,
                    nonBlankOrDefault(env.get("OPENHUSKY_BASE_URL"), Providers.DEFAULT_DEEPSEEK_BASE_URL));
            case "google", "gemini" -> Providers.gemini(apiKey,
                    nonBlankOrDefault(env.get("OPENHUSKY_BASE_URL"), Providers.DEFAULT_GEMINI_BASE_URL));
            default -> {
                String baseUrl = nonBlankOrDefault(env.get("OPENHUSKY_BASE_URL"), Providers.DEFAULT_OPENAI_BASE_URL);
                yield new dev.openhusky.ai.transport.OpenAiChatCompletionsProvider(
                        ProviderConfig.builder(providerId, baseUrl).apiKey(apiKey).build());
            }
        };
        ModelSpec.Protocol protocol = switch (providerId) {
            case "anthropic" -> ModelSpec.Protocol.ANTHROPIC_MESSAGES;
            case "google", "gemini" -> ModelSpec.Protocol.GOOGLE_GEMINI;
            default -> ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS;
        };
        ModelSpec model = resolveModel(modelId, providerId, protocol);
        return live(provider, model);
    }

    private static ModelSpec resolveModel(String modelId, String providerId, ModelSpec.Protocol protocol) {
        return ModelCatalog.defaults().find(modelId)
                .orElseGet(() -> new ModelSpec(
                        modelId,
                        providerId,
                        protocol,
                        128_000,
                        8_192,
                        ModelSpec.Capabilities.full(),
                        ModelSpec.Pricing.ZERO
                ));
    }

    private static ProviderSelection offline(LlmProvider provider, ModelSpec model) {
        return new ProviderSelection(
                provider,
                model,
                false,
                "mock",
                "scripted",
                model.id(),
                "Offline Demo"
        );
    }

    private static ProviderSelection live(LlmProvider provider, ModelSpec model) {
        return new ProviderSelection(
                provider,
                model,
                true,
                "live",
                model.provider(),
                model.id(),
                "Live · " + model.provider() + "/" + model.id()
        );
    }

    private static String nonBlank(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String nonBlankOrDefault(String value, String fallback) {
        String trimmed = nonBlank(value);
        return trimmed != null ? trimmed : fallback;
    }
}
