package io.github.huskyruntime.ai.transport;

import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.provider.LlmProvider;

import java.util.Map;
import java.util.Objects;

/**
 * Convenience factory facade for constructing wire-level {@link LlmProvider} instances.
 */
public final class Providers {

    public static final String DEFAULT_OPENAI_BASE_URL = "https://api.openai.com";
    public static final String DEFAULT_ANTHROPIC_BASE_URL = "https://api.anthropic.com";
    public static final String DEFAULT_DEEPSEEK_BASE_URL = "https://api.deepseek.com";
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

    public static OpenAiChatCompletionsProvider litellm(String baseUrl, String apiKey) {
        return litellm(baseUrl, apiKey, Map.of());
    }

    public static OpenAiChatCompletionsProvider litellm(String baseUrl, String apiKey, Map<String, String> defaultHeaders) {
        return new OpenAiChatCompletionsProvider(ProviderConfig.builder("litellm", baseUrl)
                .apiKey(apiKey)
                .defaultHeaders(defaultHeaders)
                .build());
    }

    public static LlmProvider forConfig(ModelSpec.Protocol protocol, ProviderConfig config) {
        Objects.requireNonNull(protocol, "protocol");
        Objects.requireNonNull(config, "config");
        return switch (protocol) {
            case OPENAI_CHAT_COMPLETIONS, LITELLM_PROXY -> new OpenAiChatCompletionsProvider(config);
            case OPENAI_RESPONSES -> new OpenAiResponsesProvider(config);
            case ANTHROPIC_MESSAGES -> new AnthropicMessagesProvider(config);
            case GOOGLE_GEMINI, CUSTOM -> throw new IllegalArgumentException(
                    "No built-in wire transport for protocol: " + protocol);
        };
    }
}
