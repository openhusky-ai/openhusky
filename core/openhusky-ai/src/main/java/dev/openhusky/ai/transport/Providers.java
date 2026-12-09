package dev.openhusky.ai.transport;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.LlmProvider;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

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
    public static final String DEFAULT_VERTEX_AI_GLOBAL_BASE_URL = "https://aiplatform.googleapis.com";
    public static final String DEFAULT_VOLCENGINE_ARK_BASE_URL = "https://ark.cn-beijing.volces.com/api/v3";

    private static final Pattern HTTP_SCHEME_PATTERN =
            Pattern.compile("^https?://", Pattern.CASE_INSENSITIVE);
    private static final Pattern VERTEX_IDENTIFIER_PATTERN =
            Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$");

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

    // --- Enterprise Cloud & Domestic Gateways (RFC-021) ---

    public static OpenAiChatCompletionsProvider azureOpenAi(String endpoint, String apiKey) {
        String key = requireNonBlankSecret(apiKey, "apiKey");
        return azureOpenAi(endpoint, RequestAuth.header("api-key", () -> key));
    }

    public static OpenAiChatCompletionsProvider azureOpenAi(String endpoint, RequestAuth auth) {
        Objects.requireNonNull(auth, "auth");
        String baseUrl = normalizeAzureV1BaseUrl(endpoint);
        return new OpenAiChatCompletionsProvider(ProviderConfig.builder("azure-openai", baseUrl)
                .requestAuth(auth)
                .openAiCompat(OpenAiCompat.openai())
                .build());
    }

    public static OpenAiResponsesProvider azureOpenAiResponses(String endpoint, String apiKey) {
        String key = requireNonBlankSecret(apiKey, "apiKey");
        return azureOpenAiResponses(endpoint, RequestAuth.header("api-key", () -> key));
    }

    public static OpenAiResponsesProvider azureOpenAiResponses(String endpoint, RequestAuth auth) {
        Objects.requireNonNull(auth, "auth");
        String baseUrl = normalizeAzureV1BaseUrl(endpoint);
        return new OpenAiResponsesProvider(ProviderConfig.builder("azure-openai", baseUrl)
                .requestAuth(auth)
                .openAiCompat(OpenAiCompat.openai())
                .build());
    }

    public static OpenAiChatCompletionsProvider azureOpenAiLegacy(
            String endpoint, String deployment, String apiVersion, String apiKey) {
        String key = requireNonBlankSecret(apiKey, "apiKey");
        return azureOpenAiLegacy(endpoint, deployment, apiVersion, RequestAuth.header("api-key", () -> key));
    }

    public static OpenAiChatCompletionsProvider azureOpenAiLegacy(
            String endpoint, String deployment, String apiVersion, RequestAuth auth) {
        Objects.requireNonNull(auth, "auth");
        String baseUrl = normalizeAzureLegacyBaseUrl(endpoint);
        String safeDeployment = validateAzureSegment(deployment, "deployment");
        String safeApiVersion = validateAzureSegment(apiVersion, "apiVersion");
        String endpointPath = "/openai/deployments/" + encodePathSegment(safeDeployment)
                + "/chat/completions?api-version=" + encodeQueryValue(safeApiVersion);
        return new OpenAiChatCompletionsProvider(ProviderConfig.builder("azure-openai", baseUrl)
                .endpointPath(endpointPath)
                .requestAuth(auth)
                .openAiCompat(OpenAiCompat.openai())
                .build());
    }

    public static GoogleGeminiProvider vertexAiGemini(String project, String location, RequestAuth auth) {
        String safeProject = validateVertexIdentifier(project, "project");
        String normalizedLocation = validateVertexIdentifier(location, "location").toLowerCase(Locale.ROOT);
        String defaultBaseUrl = "global".equals(normalizedLocation)
                ? DEFAULT_VERTEX_AI_GLOBAL_BASE_URL
                : "https://" + normalizedLocation + "-aiplatform.googleapis.com";
        return vertexAiGemini(safeProject, normalizedLocation, auth, defaultBaseUrl);
    }

    public static GoogleGeminiProvider vertexAiGemini(
            String project, String location, RequestAuth auth, String baseUrl) {
        String safeProject = validateVertexIdentifier(project, "project");
        String normalizedLocation = validateVertexIdentifier(location, "location").toLowerCase(Locale.ROOT);
        Objects.requireNonNull(auth, "auth");
        String endpointPath = "/v1/projects/" + safeProject
                + "/locations/" + normalizedLocation
                + "/publishers/google/models/{model}";
        return new GoogleGeminiProvider(ProviderConfig.builder("vertex-ai", baseUrl)
                .endpointPath(endpointPath)
                .requestAuth(auth)
                .build());
    }

    public static GoogleGeminiProvider vertexAiGeminiExpress(String apiKey) {
        return vertexAiGeminiExpress(apiKey, DEFAULT_VERTEX_AI_GLOBAL_BASE_URL);
    }

    public static GoogleGeminiProvider vertexAiGeminiExpress(String apiKey, String baseUrl) {
        String key = requireNonBlankSecret(apiKey, "apiKey");
        return new GoogleGeminiProvider(ProviderConfig.builder("vertex-ai", baseUrl)
                .apiKey(key)
                .endpointPath("/v1/publishers/google/models/{model}")
                .build());
    }

    public static OpenAiChatCompletionsProvider volcengineArk(String apiKey) {
        return volcengineArk(apiKey, DEFAULT_VOLCENGINE_ARK_BASE_URL);
    }

    public static OpenAiChatCompletionsProvider volcengineArk(String apiKey, String baseUrl) {
        return new OpenAiChatCompletionsProvider(ProviderConfig.builder("volcengine-ark", baseUrl)
                .apiKey(apiKey)
                .openAiCompat(OpenAiCompat.volcengineArk())
                .build());
    }

    private static String normalizeAzureV1BaseUrl(String endpoint) {
        String trimmed = validateAndTrimEndpoint(endpoint);
        if (TransportSupport.hasTerminalEndpoint(trimmed)) {
            return trimmed;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.endsWith("/openai/v1")) {
            return trimmed;
        }
        if (lower.endsWith("/openai")) {
            return trimmed + "/v1";
        }
        return trimmed + "/openai/v1";
    }

    private static String normalizeAzureLegacyBaseUrl(String endpoint) {
        String trimmed = validateAndTrimEndpoint(endpoint);
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.endsWith("/openai/v1")) {
            trimmed = trimmed.substring(0, trimmed.length() - "/openai/v1".length());
        } else if (lower.endsWith("/openai")) {
            trimmed = trimmed.substring(0, trimmed.length() - "/openai".length());
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String validateAndTrimEndpoint(String endpoint) {
        Objects.requireNonNull(endpoint, "endpoint");
        String trimmed = endpoint.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isEmpty() || !HTTP_SCHEME_PATTERN.matcher(trimmed).find()) {
            throw new IllegalArgumentException(
                    "endpoint must start with http:// or https:// (did you swap endpoint and apiKey?)");
        }
        return trimmed;
    }

    private static String requireNonBlankSecret(String secret, String name) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException(name + " must not be null or blank");
        }
        return secret.trim();
    }

    private static String validateAzureSegment(String value, String paramName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(paramName + " must not be null or blank");
        }
        String trimmed = value.trim();
        if (trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains("?")
                || trimmed.contains("#") || trimmed.contains("..")) {
            throw new IllegalArgumentException(paramName + " contains illegal path or query characters");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (trimmed.charAt(i) <= 0x20 || trimmed.charAt(i) == 0x7F) {
                throw new IllegalArgumentException(paramName + " contains illegal control or whitespace characters");
            }
        }
        return trimmed;
    }

    private static String validateVertexIdentifier(String value, String paramName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(paramName + " must not be null or blank");
        }
        String trimmed = value.trim();
        if (!VERTEX_IDENTIFIER_PATTERN.matcher(trimmed).matches() || trimmed.contains("..")) {
            throw new IllegalArgumentException(
                    paramName + " must match safe GCP identifier characters [a-zA-Z0-9._-]: " + trimmed);
        }
        return trimmed;
    }

    private static String encodePathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String encodeQueryValue(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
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
