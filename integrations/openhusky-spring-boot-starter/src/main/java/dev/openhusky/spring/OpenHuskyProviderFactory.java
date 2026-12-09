package dev.openhusky.spring;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.OpenAiCompat;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.ai.transport.RequestAuth;
import org.springframework.context.ApplicationContext;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Shared factory constructing wire-level {@link LlmProvider} instances from
 * {@link OpenHuskyProperties.Provider} definitions (used by both legacy single-provider mode
 * and {@link OpenHuskyModelRegistry}).
 */
final class OpenHuskyProviderFactory {

    private static final Pattern HTTP_SCHEME_PATTERN =
            Pattern.compile("^https?://", Pattern.CASE_INSENSITIVE);
    private static final Pattern VERTEX_IDENTIFIER_PATTERN =
            Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$");

    private OpenHuskyProviderFactory() {}

    static LlmProvider create(
            String propertyPrefix,
            OpenHuskyProperties.Provider p,
            ApplicationContext applicationContext
    ) {
        Objects.requireNonNull(p, "provider properties");
        if (p.getType() == null || p.getType().isBlank()) {
            throw new IllegalStateException(propertyPrefix + ".type must be configured");
        }
        String type = p.getType().trim().toLowerCase(Locale.ROOT);
        String apiKey = p.getApiKey() != null ? p.getApiKey() : "";
        String baseUrl = p.getBaseUrl();
        boolean hasBaseUrl = baseUrl != null && !baseUrl.isBlank();
        String trimmedBaseUrl = hasBaseUrl ? baseUrl.trim() : null;

        return switch (type) {
            case "openai" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyCommon(ProviderConfig.builder("openai",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_OPENAI_BASE_URL).apiKey(apiKey), p).build());
            case "openai-responses" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_RESPONSES,
                    applyCommon(ProviderConfig.builder("openai",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_OPENAI_BASE_URL).apiKey(apiKey), p).build());
            case "anthropic" -> Providers.forConfig(ModelSpec.Protocol.ANTHROPIC_MESSAGES,
                    applyCommon(ProviderConfig.builder("anthropic",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_ANTHROPIC_BASE_URL).apiKey(apiKey), p).build());
            case "gemini" -> Providers.forConfig(ModelSpec.Protocol.GOOGLE_GEMINI,
                    applyCommon(ProviderConfig.builder("google",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_GEMINI_BASE_URL).apiKey(apiKey), p).build());
            case "deepseek" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyCommon(ProviderConfig.builder("deepseek",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_DEEPSEEK_BASE_URL).apiKey(apiKey), p).build());
            case "qwen" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyCommon(ProviderConfig.builder("qwen",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_QWEN_BASE_URL)
                            .apiKey(apiKey).openAiCompat(OpenAiCompat.qwen()), p).build());
            case "zhipu" -> {
                ProviderConfig.Builder zhipu = ProviderConfig.builder("zhipu",
                                hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_ZHIPU_BASE_URL)
                        .apiKey(apiKey)
                        .openAiCompat(OpenAiCompat.zhipu());
                if (!hasBaseUrl) {
                    zhipu.endpointPath("/chat/completions");
                }
                yield Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                        applyCommon(zhipu, p).build());
            }
            case "mistral" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyCommon(ProviderConfig.builder("mistral",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_MISTRAL_BASE_URL)
                            .apiKey(apiKey).openAiCompat(OpenAiCompat.mistral()), p).build());
            case "openrouter" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyCommon(ProviderConfig.builder("openrouter",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_OPENROUTER_BASE_URL).apiKey(apiKey), p).build());
            case "ollama" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyCommon(ProviderConfig.builder("ollama",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_OLLAMA_BASE_URL).apiKey("ollama"), p).build());
            case "litellm" -> {
                if (!hasBaseUrl) {
                    throw new IllegalStateException(
                            propertyPrefix + ".base-url is required when " + propertyPrefix + ".type=litellm");
                }
                yield Providers.forConfig(ModelSpec.Protocol.LITELLM_PROXY,
                        applyCommon(ProviderConfig.builder("litellm", trimmedBaseUrl).apiKey(apiKey), p).build());
            }
            case "volcengine-ark" -> Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyCommon(ProviderConfig.builder("volcengine-ark",
                            hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_VOLCENGINE_ARK_BASE_URL)
                            .apiKey(apiKey)
                            .openAiCompat(OpenAiCompat.volcengineArk()), p).build());
            case "azure-openai" -> createAzureOpenAi(propertyPrefix, p, applicationContext, false);
            case "azure-openai-responses" -> createAzureOpenAi(propertyPrefix, p, applicationContext, true);
            case "vertex-ai-express" -> {
                if (apiKey.isBlank()) {
                    throw new IllegalStateException(
                            propertyPrefix + ".api-key is required when " + propertyPrefix + ".type=vertex-ai-express");
                }
                yield Providers.forConfig(ModelSpec.Protocol.GOOGLE_GEMINI,
                        applyCommon(ProviderConfig.builder("vertex-ai",
                                hasBaseUrl ? trimmedBaseUrl : Providers.DEFAULT_VERTEX_AI_GLOBAL_BASE_URL)
                                .apiKey(apiKey.trim())
                                .endpointPath("/v1/publishers/google/models/{model}"), p).build());
            }
            case "vertex-ai" -> createVertexAi(propertyPrefix, p, applicationContext);
            default -> throw new IllegalArgumentException(
                    "Unsupported " + propertyPrefix + ".type: " + p.getType());
        };
    }

    static ModelSpec.Protocol protocolForProviderType(String type) {
        if (type == null || type.isBlank()) {
            return ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS;
        }
        return switch (type.trim().toLowerCase(Locale.ROOT)) {
            case "openai-responses", "azure-openai-responses" -> ModelSpec.Protocol.OPENAI_RESPONSES;
            case "anthropic" -> ModelSpec.Protocol.ANTHROPIC_MESSAGES;
            case "gemini", "vertex-ai", "vertex-ai-express" -> ModelSpec.Protocol.GOOGLE_GEMINI;
            case "litellm" -> ModelSpec.Protocol.LITELLM_PROXY;
            default -> ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS;
        };
    }

    private static LlmProvider createAzureOpenAi(
            String propertyPrefix,
            OpenHuskyProperties.Provider p,
            ApplicationContext applicationContext,
            boolean responsesApi
    ) {
        if (p.getBaseUrl() == null || p.getBaseUrl().isBlank()) {
            throw new IllegalStateException(
                    propertyPrefix + ".base-url is required when " + propertyPrefix + ".type=" + p.getType());
        }
        RequestAuth auth = resolveAzureAuth(propertyPrefix, p, applicationContext);
        boolean hasDeployment = p.getDeployment() != null && !p.getDeployment().isBlank();
        boolean hasApiVersion = p.getApiVersion() != null && !p.getApiVersion().isBlank();
        if (responsesApi && (hasDeployment || hasApiVersion)) {
            throw new IllegalStateException(
                    propertyPrefix + ".deployment/api-version are only supported for type=azure-openai");
        }
        if (hasDeployment != hasApiVersion) {
            throw new IllegalStateException(
                    propertyPrefix + ".deployment and " + propertyPrefix + ".api-version must both be set for legacy Azure mode");
        }

        if (hasDeployment) {
            String baseUrl = normalizeAzureLegacyBaseUrl(p.getBaseUrl());
            String safeDeployment = validateAzureSegment(p.getDeployment(), "deployment");
            String safeApiVersion = validateAzureSegment(p.getApiVersion(), "apiVersion");
            String endpointPath = "/openai/deployments/" + encodePathSegment(safeDeployment)
                    + "/chat/completions?api-version=" + encodeQueryValue(safeApiVersion);
            return Providers.forConfig(ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                    applyCommon(ProviderConfig.builder("azure-openai", baseUrl)
                            .endpointPath(endpointPath)
                            .requestAuth(auth)
                            .openAiCompat(OpenAiCompat.openai()), p).build());
        }

        String v1BaseUrl = normalizeAzureV1BaseUrl(p.getBaseUrl());
        ModelSpec.Protocol protocol = responsesApi
                ? ModelSpec.Protocol.OPENAI_RESPONSES
                : ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS;
        return Providers.forConfig(protocol,
                applyCommon(ProviderConfig.builder("azure-openai", v1BaseUrl)
                        .requestAuth(auth)
                        .openAiCompat(OpenAiCompat.openai()), p).build());
    }

    private static LlmProvider createVertexAi(
            String propertyPrefix,
            OpenHuskyProperties.Provider p,
            ApplicationContext applicationContext
    ) {
        String safeProject = validateVertexIdentifier(p.getProject(), propertyPrefix + ".project");
        String normalizedLocation = validateVertexIdentifier(p.getLocation(), propertyPrefix + ".location")
                .toLowerCase(Locale.ROOT);
        RequestAuth auth = resolveRequiredAuthBean(propertyPrefix, p, applicationContext);
        String defaultBaseUrl = "global".equals(normalizedLocation)
                ? Providers.DEFAULT_VERTEX_AI_GLOBAL_BASE_URL
                : "https://" + normalizedLocation + "-aiplatform.googleapis.com";
        String baseUrl = (p.getBaseUrl() != null && !p.getBaseUrl().isBlank())
                ? p.getBaseUrl().trim()
                : defaultBaseUrl;
        String endpointPath = "/v1/projects/" + safeProject
                + "/locations/" + normalizedLocation
                + "/publishers/google/models/{model}";
        return Providers.forConfig(ModelSpec.Protocol.GOOGLE_GEMINI,
                applyCommon(ProviderConfig.builder("vertex-ai", baseUrl)
                        .endpointPath(endpointPath)
                        .requestAuth(auth), p).build());
    }

    private static RequestAuth resolveAzureAuth(
            String propertyPrefix,
            OpenHuskyProperties.Provider p,
            ApplicationContext applicationContext
    ) {
        if (p.getAuthBean() != null && !p.getAuthBean().isBlank()) {
            return lookupAuthBean(propertyPrefix, p.getAuthBean().trim(), applicationContext);
        }
        String key = p.getApiKey() != null ? p.getApiKey().trim() : "";
        if (key.isEmpty()) {
            throw new IllegalStateException(
                    propertyPrefix + ".api-key or " + propertyPrefix + ".auth-bean is required for " + p.getType());
        }
        return RequestAuth.header("api-key", () -> key);
    }

    private static RequestAuth resolveRequiredAuthBean(
            String propertyPrefix,
            OpenHuskyProperties.Provider p,
            ApplicationContext applicationContext
    ) {
        if (p.getAuthBean() != null && !p.getAuthBean().isBlank()) {
            return lookupAuthBean(propertyPrefix, p.getAuthBean().trim(), applicationContext);
        }
        if (applicationContext != null) {
            RequestAuth unique = applicationContext.getBeanProvider(RequestAuth.class).getIfUnique();
            if (unique != null) {
                return unique;
            }
        }
        throw new IllegalStateException(
                propertyPrefix + ".auth-bean (or a unique RequestAuth bean) is required for " + p.getType());
    }

    private static RequestAuth lookupAuthBean(
            String propertyPrefix,
            String beanName,
            ApplicationContext applicationContext
    ) {
        if (applicationContext == null || !applicationContext.containsBean(beanName)) {
            throw new IllegalStateException(
                    propertyPrefix + ".auth-bean references missing Spring bean '" + beanName + "'");
        }
        return applicationContext.getBean(beanName, RequestAuth.class);
    }

    private static ProviderConfig.Builder applyCommon(
            ProviderConfig.Builder builder,
            OpenHuskyProperties.Provider p
    ) {
        if (p.getHeaders() != null && !p.getHeaders().isEmpty()) {
            builder.defaultHeaders(p.getHeaders());
        }
        if (p.getConnectTimeout() != null) {
            builder.connectTimeout(p.getConnectTimeout());
        }
        if (p.getReadTimeout() != null) {
            builder.readTimeout(p.getReadTimeout());
        }
        if (p.getStreamIdleTimeout() != null) {
            builder.streamIdleTimeout(p.getStreamIdleTimeout());
        }
        if (p.getStreamTotalTimeout() != null) {
            builder.streamTotalTimeout(p.getStreamTotalTimeout());
        }
        return builder;
    }

    private static String normalizeAzureV1BaseUrl(String endpoint) {
        String trimmed = validateAndTrimEndpoint(endpoint);
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.endsWith("/openai/v1") || lower.endsWith("/chat/completions") || lower.endsWith("/responses")) {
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
        String trimmed = Objects.requireNonNull(endpoint, "endpoint").trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isEmpty() || !HTTP_SCHEME_PATTERN.matcher(trimmed).find()) {
            throw new IllegalArgumentException("base-url must start with http:// or https://: " + endpoint);
        }
        return trimmed;
    }

    private static String validateAzureSegment(String value, String paramName) {
        String trimmed = value.trim();
        if (trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains("?")
                || trimmed.contains("#") || trimmed.contains("..")) {
            throw new IllegalArgumentException(paramName + " contains illegal path or query characters");
        }
        return trimmed;
    }

    private static String validateVertexIdentifier(String value, String paramName) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(paramName + " must not be null or blank");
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
}
