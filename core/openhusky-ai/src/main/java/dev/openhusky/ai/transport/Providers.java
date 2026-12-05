package dev.openhusky.ai.transport;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.LlmProvider;

import java.util.Map;
import java.util.Objects;

/**
 * Convenience factory facade for constructing wire-level {@link LlmProvider} instances.
 */
public final class Providers {

    public static final String DEFAULT_OPENAI_BASE_URL = "https://api.openai.com";
    public static final String DEFAULT_ANTHROPIC_BASE_URL = "https://api.anthropic.com";
    public static final String DEFAULT_DEEPSEEK_BASE_URL = "https://api.deepseek.com";
    public static final String DEFAULT_QWEN_BASE_URL = "https://dashscope.aliyuncs.com/compatible-mode";
    public static final String DEFAULT_ZHIPU_BASE_URL = "https://open.bigmodel.cn/api/paas/v4";
    public static final String DEFAULT_MISTRAL_BASE_URL = "https://api.mistral.ai";
    public static final String DEFAULT_GEMINI_BASE_URL = GoogleGeminiProvider.DEFAULT_BASE_URL;
    public static final String DEFAULT_OPENROUTER_BASE_URL = "https://openrouter.ai/api";
    public static final String DEFAULT_OLLAMA_BASE_URL = "http://localhost:11434";

    private Providers() {}

    public static OpenAiChatCompletionsProvider openai(String apiKey) {
        return openai(apiKey, DEFAULT_OPENAI_BASE_URL);
    }

    public static OpenAiChatCompletionsProvider openai(String apiKey, String baseUrl) {
        return new OpenAiChatCompletionsProvider(ProviderConfig.builder("openai", baseUrl)
                .apiKey(apiKey)
                .build());
    }

    public static OpenAiResponsesProvider openaiResponses(String apiKey) {
        return openaiResponses(apiKey, DEFAULT_OPENAI_BASE_URL);
    }

    public static OpenAiResponsesProvider openaiResponses(String apiKey, String baseUrl) {
        return new OpenAiResponsesProvider(ProviderConfig.builder("openai", baseUrl)
                .apiKey(apiKey)
                .build());
    }

    public static AnthropicMessagesProvider anthropic(String apiKey) {
        return anthropic(apiKey, DEFAULT_ANTHROPIC_BASE_URL);
    }

    public static AnthropicMessagesProvider anthropic(String apiKey, String baseUrl) {
        return new AnthropicMessagesProvider(ProviderConfig.builder("anthropic", baseUrl)
                .apiKey(apiKey)
                .build());
    }

    public static OpenAiChatCompletionsProvider deepseek(String apiKey) {
        return deepseek(apiKey, DEFAULT_DEEPSEEK_BASE_URL);
    }

    public static OpenAiChatCompletionsProvider deepseek(String apiKey, String baseUrl) {
        return new OpenAiChatCompletionsProvider(ProviderConfig.builder("deepseek", baseUrl)
                .apiKey(apiKey)
                .build());
    }

    public static OpenAiChatCompletionsProvider openRouter(String apiKey) {
        return openRouter(apiKey, DEFAULT_OPENROUTER_BASE_URL);
    }

    public static OpenAiChatCompletionsProvider openRouter(String apiKey, String baseUrl) {
        return new OpenAiChatCompletionsProvider(ProviderConfig.builder("openrouter", baseUrl)
                .apiKey(apiKey)
                .build());
    }

    public static OpenAiChatCompletionsProvider ollama() {
        return ollama(DEFAULT_OLLAMA_BASE_URL);
    }

    public static OpenAiChatCompletionsProvider ollama(String baseUrl) {
        return new OpenAiChatCompletionsProvider(ProviderConfig.builder("ollama", baseUrl)
                .apiKey("ollama")
                .build());
    }

    /**
     * Creates a LiteLLM Proxy provider.
     *
     * <p><strong>Parameter order warning:</strong> this legacy convenience factory takes
     * {@code (baseUrl, apiKey)}, which is the <em>reverse</em> of {@link #openai(String, String)}
     * and other provider factories ({@code (apiKey, baseUrl)}). For BYOK / multi-tenant integrations,
     * prefer {@link ProviderConfig#builder(String, String)} to avoid swapping arguments.</p>
     */
    public static OpenAiChatCompletionsProvider litellm(String baseUrl, String apiKey) {
        return litellm(baseUrl, apiKey, Map.of());
    }

    /**
     * Creates a LiteLLM Proxy provider with custom default headers.
     *
     * <p><strong>Parameter order warning:</strong> takes {@code (baseUrl, apiKey, defaultHeaders)},
     * the reverse of {@code (apiKey, baseUrl)} used by other factories. Prefer
     * {@link ProviderConfig#builder(String, String)} for BYOK / multi-tenant integrations.</p>
     */
    public static OpenAiChatCompletionsProvider litellm(String baseUrl, String apiKey, Map<String, String> defaultHeaders) {
        return new OpenAiChatCompletionsProvider(ProviderConfig.builder("litellm", baseUrl)
                .apiKey(apiKey)
                .defaultHeaders(defaultHeaders)
                .build());
    }

    public static OpenAiChatCompletionsProvider qwen(String apiKey) {
        return qwen(apiKey, DEFAULT_QWEN_BASE_URL);
    }

    public static OpenAiChatCompletionsProvider qwen(String apiKey, String baseUrl) {
        return new OpenAiChatCompletionsProvider(ProviderConfig.builder("qwen", baseUrl)
                .apiKey(apiKey)
                .openAiCompat(OpenAiCompat.qwen())
                .build());
    }

    public static OpenAiChatCompletionsProvider zhipu(String apiKey) {
        return new OpenAiChatCompletionsProvider(ProviderConfig.builder("zhipu", DEFAULT_ZHIPU_BASE_URL)
                .apiKey(apiKey)
                .endpointPath("/chat/completions")
                .openAiCompat(OpenAiCompat.zhipu())
                .build());
    }

    public static OpenAiChatCompletionsProvider zhipu(String apiKey, String baseUrl) {
        return new OpenAiChatCompletionsProvider(ProviderConfig.builder("zhipu", baseUrl)
                .apiKey(apiKey)
                .openAiCompat(OpenAiCompat.zhipu())
                .build());
    }

    public static OpenAiChatCompletionsProvider mistral(String apiKey) {
        return mistral(apiKey, DEFAULT_MISTRAL_BASE_URL);
    }

    public static OpenAiChatCompletionsProvider mistral(String apiKey, String baseUrl) {
        return new OpenAiChatCompletionsProvider(ProviderConfig.builder("mistral", baseUrl)
                .apiKey(apiKey)
                .openAiCompat(OpenAiCompat.mistral())
                .build());
    }

    public static GoogleGeminiProvider gemini(String apiKey) {
        return gemini(apiKey, DEFAULT_GEMINI_BASE_URL);
    }

    public static GoogleGeminiProvider gemini(String apiKey, String baseUrl) {
        return new GoogleGeminiProvider(ProviderConfig.builder("google", baseUrl)
                .apiKey(apiKey)
                .build());
    }

    public static LlmProvider forConfig(ModelSpec.Protocol protocol, ProviderConfig config) {
        Objects.requireNonNull(protocol, "protocol");
        Objects.requireNonNull(config, "config");
        return switch (protocol) {
            case OPENAI_CHAT_COMPLETIONS, LITELLM_PROXY -> new OpenAiChatCompletionsProvider(config);
            case OPENAI_RESPONSES -> new OpenAiResponsesProvider(config);
            case ANTHROPIC_MESSAGES -> new AnthropicMessagesProvider(config);
            case GOOGLE_GEMINI -> new GoogleGeminiProvider(config);
            case CUSTOM -> throw new IllegalArgumentException(
                    "No built-in wire transport for protocol: " + protocol);
        };
    }
}
