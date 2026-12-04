package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Pattern;

/**
 * Immutable HTTP endpoint configuration shared by all wire-level {@code LlmProvider} implementations.
 *
 * <p>Reuses a process-wide static {@link ObjectMapper} and a lazy shared {@link HttpClient} pool
 * so hot-path LLM calls never allocate new clients or mappers per request.</p>
 */
public record ProviderConfig(
        String providerId,
        String baseUrl,
        String apiKey,
        String endpointPath,
        Duration connectTimeout,
        Duration readTimeout,
        Map<String, String> defaultHeaders,
        boolean includeStreamUsage,
        HttpClient httpClient,
        OpenAiCompat openAiCompat
) {
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofMinutes(5);

    private static final Pattern HTTP_SCHEME_PATTERN =
            Pattern.compile("^https?://", Pattern.CASE_INSENSITIVE);

    private static final ObjectMapper SHARED_OBJECT_MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private static final class DefaultHttpClientHolder {
        static final HttpClient INSTANCE = HttpClient.newBuilder()
                .connectTimeout(DEFAULT_CONNECT_TIMEOUT)
                .proxy(EnvProxySelector.systemDefault())
                .build();
    }

    private static final ConcurrentMap<Duration, HttpClient> CUSTOM_TIMEOUT_CLIENTS = new ConcurrentHashMap<>();

    public ProviderConfig {
        providerId = Objects.requireNonNull(providerId, "providerId");
        baseUrl = trimTrailingSlash(Objects.requireNonNull(baseUrl, "baseUrl"));
        if (baseUrl.isBlank() || !HTTP_SCHEME_PATTERN.matcher(baseUrl).find()) {
            throw new IllegalArgumentException(
                    "baseUrl must start with http:// or https:// (did you swap baseUrl and apiKey?)");
        }
        apiKey = apiKey == null ? "" : apiKey;
        endpointPath = endpointPath == null ? "" : endpointPath.trim();
        connectTimeout = connectTimeout == null ? DEFAULT_CONNECT_TIMEOUT : connectTimeout;
        readTimeout = readTimeout == null ? DEFAULT_READ_TIMEOUT : readTimeout;
        defaultHeaders = defaultHeaders == null ? Map.of() : Map.copyOf(defaultHeaders);
    }

    public ProviderConfig(
            String providerId,
            String baseUrl,
            String apiKey,
            String endpointPath,
            Duration connectTimeout,
            Duration readTimeout,
            Map<String, String> defaultHeaders,
            boolean includeStreamUsage,
            HttpClient httpClient
    ) {
        this(providerId, baseUrl, apiKey, endpointPath, connectTimeout, readTimeout,
                defaultHeaders, includeStreamUsage, httpClient, null);
    }

    public static ObjectMapper sharedObjectMapper() {
        return SHARED_OBJECT_MAPPER;
    }

    public HttpClient effectiveHttpClient() {
        if (httpClient != null) {
            return httpClient;
        }
        if (DEFAULT_CONNECT_TIMEOUT.equals(connectTimeout)) {
            return DefaultHttpClientHolder.INSTANCE;
        }
        return CUSTOM_TIMEOUT_CLIENTS.computeIfAbsent(connectTimeout,
                timeout -> HttpClient.newBuilder()
                        .connectTimeout(timeout)
                        .proxy(EnvProxySelector.systemDefault())
                        .build());
    }

    public OpenAiCompat effectiveOpenAiCompat() {
        return openAiCompat != null ? openAiCompat : OpenAiCompat.autoDetect(providerId, baseUrl);
    }

    public static Builder builder(String providerId, String baseUrl) {
        return new Builder(providerId, baseUrl);
    }

    private static String trimTrailingSlash(String url) {
        String s = url.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    public static final class Builder {
        private final String providerId;
        private final String baseUrl;
        private String apiKey = "";
        private String endpointPath = "";
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration readTimeout = DEFAULT_READ_TIMEOUT;
        private Map<String, String> defaultHeaders = Map.of();
        private boolean includeStreamUsage = true;
        private HttpClient httpClient;
        private OpenAiCompat openAiCompat;

        private Builder(String providerId, String baseUrl) {
            this.providerId = providerId;
            this.baseUrl = baseUrl;
        }

        public Builder apiKey(String apiKey) { this.apiKey = apiKey; return this; }
        public Builder endpointPath(String endpointPath) { this.endpointPath = endpointPath; return this; }
        public Builder connectTimeout(Duration connectTimeout) { this.connectTimeout = connectTimeout; return this; }
        public Builder readTimeout(Duration readTimeout) { this.readTimeout = readTimeout; return this; }
        public Builder defaultHeaders(Map<String, String> defaultHeaders) { this.defaultHeaders = defaultHeaders; return this; }
        public Builder includeStreamUsage(boolean includeStreamUsage) { this.includeStreamUsage = includeStreamUsage; return this; }
        public Builder httpClient(HttpClient httpClient) { this.httpClient = httpClient; return this; }
        public Builder openAiCompat(OpenAiCompat openAiCompat) { this.openAiCompat = openAiCompat; return this; }

        public ProviderConfig build() {
            return new ProviderConfig(providerId, baseUrl, apiKey, endpointPath,
                    connectTimeout, readTimeout, defaultHeaders, includeStreamUsage, httpClient, openAiCompat);
        }
    }
}
