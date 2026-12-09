package dev.openhusky.ai.transport;

import java.util.Locale;

/**
 * Immutable wire-dialect descriptor for OpenAI Chat Completions compatible endpoints.
 *
 * <p>Eliminates hardcoded provider checks inside {@link OpenAiChatCompletionsProvider} so
 * OpenAI, DeepSeek, Qwen (DashScope), Zhipu GLM, Mistral, Ollama, vLLM, and LiteLLM
 * are driven uniformly by configuration.</p>
 */
public record OpenAiCompat(
        MaxTokensField maxTokensField,
        ThinkingFormat thinkingFormat,
        boolean supportsDeveloperRole,
        boolean supportsStreamUsage,
        boolean supportsPromptCacheKey,
        boolean requiresToolResultName,
        boolean requiresThinkingReplayOnToolTurn,
        StructuredOutputMode structuredOutputMode
) {
    public enum MaxTokensField {
        MAX_COMPLETION_TOKENS,
        MAX_TOKENS
    }

    public enum ThinkingFormat {
        OPENAI_REASONING_EFFORT,
        QWEN_ENABLE_THINKING,
        ZHIPU_THINKING,
        DEEPSEEK_REASONING,
        VOLCENGINE_THINKING,
        NONE
    }

    public enum StructuredOutputMode {
        JSON_SCHEMA,
        JSON_OBJECT_ONLY,
        PROMPT_ONLY
    }

    public OpenAiCompat {
        maxTokensField = maxTokensField == null ? MaxTokensField.MAX_COMPLETION_TOKENS : maxTokensField;
        thinkingFormat = thinkingFormat == null ? ThinkingFormat.OPENAI_REASONING_EFFORT : thinkingFormat;
        structuredOutputMode = structuredOutputMode == null ? StructuredOutputMode.JSON_SCHEMA : structuredOutputMode;
    }

    public static OpenAiCompat openai() {
        return new OpenAiCompat(
                MaxTokensField.MAX_COMPLETION_TOKENS,
                ThinkingFormat.OPENAI_REASONING_EFFORT,
                true,
                true,
                true,
                false,
                false,
                StructuredOutputMode.JSON_SCHEMA
        );
    }

    public static OpenAiCompat deepseek() {
        return new OpenAiCompat(
                MaxTokensField.MAX_TOKENS,
                ThinkingFormat.DEEPSEEK_REASONING,
                false,
                true,
                true,
                false,
                true,
                StructuredOutputMode.JSON_OBJECT_ONLY
        );
    }

    public static OpenAiCompat qwen() {
        return new OpenAiCompat(
                MaxTokensField.MAX_TOKENS,
                ThinkingFormat.QWEN_ENABLE_THINKING,
                false,
                true,
                false,
                false,
                false,
                StructuredOutputMode.JSON_SCHEMA
        );
    }

    public static OpenAiCompat zhipu() {
        return new OpenAiCompat(
                MaxTokensField.MAX_TOKENS,
                ThinkingFormat.ZHIPU_THINKING,
                false,
                true,
                false,
                false,
                false,
                StructuredOutputMode.JSON_OBJECT_ONLY
        );
    }

    public static OpenAiCompat mistral() {
        return new OpenAiCompat(
                MaxTokensField.MAX_TOKENS,
                ThinkingFormat.NONE,
                false,
                true,
                false,
                true,
                false,
                StructuredOutputMode.JSON_SCHEMA
        );
    }

    public static OpenAiCompat ollama() {
        return new OpenAiCompat(
                MaxTokensField.MAX_TOKENS,
                ThinkingFormat.OPENAI_REASONING_EFFORT,
                false,
                true,
                false,
                false,
                false,
                StructuredOutputMode.JSON_SCHEMA
        );
    }

    public static OpenAiCompat vllm() {
        return new OpenAiCompat(
                MaxTokensField.MAX_TOKENS,
                ThinkingFormat.OPENAI_REASONING_EFFORT,
                false,
                true,
                false,
                false,
                false,
                StructuredOutputMode.JSON_SCHEMA
        );
    }

    public static OpenAiCompat volcengineArk() {
        return new OpenAiCompat(
                MaxTokensField.MAX_TOKENS,
                ThinkingFormat.VOLCENGINE_THINKING,
                false,
                true,
                false,
                false,
                false,
                StructuredOutputMode.JSON_SCHEMA
        );
    }

    public static OpenAiCompat litellm() {
        return new OpenAiCompat(
                MaxTokensField.MAX_COMPLETION_TOKENS,
                ThinkingFormat.OPENAI_REASONING_EFFORT,
                false,
                true,
                true,
                false,
                false,
                StructuredOutputMode.JSON_SCHEMA
        );
    }

    /**
     * Auto-detects the dialect from {@code providerId} and {@code baseUrl}.
     */
    public static OpenAiCompat autoDetect(String providerId, String baseUrl) {
        String provider = providerId == null ? "" : providerId.trim().toLowerCase(Locale.ROOT);
        String url = baseUrl == null ? "" : baseUrl.trim().toLowerCase(Locale.ROOT);

        if ("deepseek".equals(provider) || url.contains("deepseek.com")) {
            return deepseek();
        }
        if ("qwen".equals(provider) || "dashscope".equals(provider) || url.contains("dashscope.aliyuncs.com")) {
            return qwen();
        }
        if ("zhipu".equals(provider) || "zai".equals(provider) || "zai-coding-cn".equals(provider)
                || "glm".equals(provider) || url.contains("open.bigmodel.cn") || url.contains("api.z.ai")) {
            return zhipu();
        }
        if ("volcengine".equals(provider) || "volcengine-ark".equals(provider)
                || "ark".equals(provider) || "doubao".equals(provider)
                || url.contains("volces.com") || url.contains("bytepluses.com")) {
            return volcengineArk();
        }
        if ("mistral".equals(provider) || url.contains("mistral.ai")) {
            return mistral();
        }
        if ("ollama".equals(provider) || url.contains(":11434")) {
            return ollama();
        }
        if ("vllm".equals(provider) || url.contains("vllm")) {
            return vllm();
        }
        if ("litellm".equals(provider) || url.contains("litellm")) {
            return litellm();
        }
        if ("azure-openai".equals(provider) || "azure".equals(provider)
                || url.contains(".openai.azure.com") || url.contains(".services.ai.azure.com")) {
            return openai();
        }
        if ("openai".equals(provider) || url.contains("api.openai.com")) {
            return openai();
        }
        return litellm();
    }
}
