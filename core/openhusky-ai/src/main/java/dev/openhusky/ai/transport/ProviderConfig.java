package dev.openhusky.ai.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.openhusky.ai.util.HuskyExecutors;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * Immutable HTTP endpoint configuration shared by all wire-level {@code LlmProvider} implementations.
 *
 * <p>Reuses a process-wide static {@link ObjectMapper} and a lazy shared {@link HttpClient} pool
 * so hot-path LLM calls never allocate new clients or mappers per request.</p>
 *
 * <p>Three-tier timeout model:</p>
 * <ul>
 *   <li>{@code readTimeout} — time to first response headers (TTFB), default 5 minutes.</li>
 *   <li>{@code streamIdleTimeout} — maximum gap between incoming response chunks after HTTP 200,
 *       default 120 seconds ({@link Duration#ZERO} disables).</li>
 *   <li>{@code streamTotalTimeout} — maximum total wall-clock duration for reading a response stream,
 *       default 30 minutes ({@link Duration#ZERO} disables).</li>
 * </ul>
 */
public record ProviderConfig(
        String providerId,
        String baseUrl,
        String apiKey,
        String endpointPath,
        Duration connectTimeout,
        Duration readTimeout,
        Duration streamIdleTimeout,
        Duration streamTotalTimeout,
        Map<String, String> defaultHeaders,
        boolean includeStreamUsage,
        HttpClient httpClient,
        OpenAiCompat openAiCompat,
        RequestAuth requestAuth
) {
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofMinutes(5);
    public static final Duration DEFAULT_STREAM_IDLE_TIMEOUT = Duration.ofSeconds(120);
    public static final Duration DEFAULT_STREAM_TOTAL_TIMEOUT = Duration.ofMinutes(30);

    static final int MAX_CUSTOM_TIMEOUT_CLIENTS = 16;

    private static final Pattern HTTP_SCHEME_PATTERN =
            Pattern.compile("^https?://", Pattern.CASE_INSENSITIVE);

    private static final ObjectMapper SHARED_OBJECT_MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private static final class DefaultHttpClientHolder {
        static final ExecutorService EXECUTOR =
                HuskyExecutors.newVirtualOrCachedExecutor("openhusky-llm-http-");
        static final HttpClient INSTANCE = HttpClient.newBuilder()
                .connectTimeout(DEFAULT_CONNECT_TIMEOUT)
                .proxy(EnvProxySelector.systemDefault())
                .executor(EXECUTOR)
                .build();
    }

    private static final ReentrantLock CUSTOM_CLIENTS_LOCK = new ReentrantLock();
    private static final Map<Duration, HttpClient> CUSTOM_TIMEOUT_CLIENTS =
            new LinkedHashMap<>(MAX_CUSTOM_TIMEOUT_CLIENTS + 1, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Duration, HttpClient> eldest) {
                    return size() > MAX_CUSTOM_TIMEOUT_CLIENTS;
                }
            };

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
        streamIdleTimeout = streamIdleTimeout == null ? DEFAULT_STREAM_IDLE_TIMEOUT : streamIdleTimeout;
        streamTotalTimeout = streamTotalTimeout == null ? DEFAULT_STREAM_TOTAL_TIMEOUT : streamTotalTimeout;
        if (connectTimeout.isNegative() || connectTimeout.isZero()) {
            throw new IllegalArgumentException("connectTimeout must be positive: " + connectTimeout);
        }
        if (readTimeout.isNegative() || readTimeout.isZero()) {
            throw new IllegalArgumentException("readTimeout must be positive: " + readTimeout);
        }
        if (streamIdleTimeout.isNegative()) {
            throw new IllegalArgumentException("streamIdleTimeout must be non-negative: " + streamIdleTimeout);
        }
        if (streamTotalTimeout.isNegative()) {
            throw new IllegalArgumentException("streamTotalTimeout must be non-negative: " + streamTotalTimeout);
        }
        defaultHeaders = defaultHeaders == null ? Map.of() : Map.copyOf(defaultHeaders);
    }

    /** Backward-compatible 12-argument constructor delegating with {@code requestAuth = null}. */
    public ProviderConfig(
            String providerId,
            String baseUrl,
            String apiKey,
            String endpointPath,
            Duration connectTimeout,
            Duration readTimeout,
            Duration streamIdleTimeout,
            Duration streamTotalTimeout,
            Map<String, String> defaultHeaders,
            boolean includeStreamUsage,
            HttpClient httpClient,
            OpenAiCompat openAiCompat
    ) {
        this(providerId, baseUrl, apiKey, endpointPath,
                connectTimeout, readTimeout, streamIdleTimeout, streamTotalTimeout,
                defaultHeaders, includeStreamUsage, httpClient, openAiCompat, null);
    }

    public static ObjectMapper sharedObjectMapper() {
        return SHARED_OBJECT_MAPPER;
    }

    /**
     * Returns the process-wide shared virtual-thread-backed {@link HttpClient} configured with
     * {@link EnvProxySelector#systemDefault()} and {@link #DEFAULT_CONNECT_TIMEOUT}.
     */
    public static HttpClient sharedHttpClient() {
        return DefaultHttpClientHolder.INSTANCE;
    }

    static int customTimeoutClientCacheSize() {
        CUSTOM_CLIENTS_LOCK.lock();
        try {
            return CUSTOM_TIMEOUT_CLIENTS.size();
        } finally {
            CUSTOM_CLIENTS_LOCK.unlock();
        }
    }

    public HttpClient effectiveHttpClient() {
        if (httpClient != null) {
            return httpClient;
        }
        if (DEFAULT_CONNECT_TIMEOUT.equals(connectTimeout)) {
            return DefaultHttpClientHolder.INSTANCE;
        }
        CUSTOM_CLIENTS_LOCK.lock();
        try {
            HttpClient cached = CUSTOM_TIMEOUT_CLIENTS.get(connectTimeout);
            if (cached != null) {
                return cached;
            }
            HttpClient created = HttpClient.newBuilder()
                    .connectTimeout(connectTimeout)
                    .proxy(EnvProxySelector.systemDefault())
                    .executor(DefaultHttpClientHolder.EXECUTOR)
                    .build();
            CUSTOM_TIMEOUT_CLIENTS.put(connectTimeout, created);
            return created;
        } finally {
            CUSTOM_CLIENTS_LOCK.unlock();
        }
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
        private Duration streamIdleTimeout = DEFAULT_STREAM_IDLE_TIMEOUT;
        private Duration streamTotalTimeout = DEFAULT_STREAM_TOTAL_TIMEOUT;
        private Map<String, String> defaultHeaders = Map.of();
        private boolean includeStreamUsage = true;
        private HttpClient httpClient;
        private OpenAiCompat openAiCompat;
        private RequestAuth requestAuth;

        private Builder(String providerId, String baseUrl) {
            this.providerId = providerId;
            this.baseUrl = baseUrl;
        }

        public Builder apiKey(String apiKey) { this.apiKey = apiKey; return this; }
        public Builder endpointPath(String endpointPath) { this.endpointPath = endpointPath; return this; }
        public Builder connectTimeout(Duration connectTimeout) { this.connectTimeout = connectTimeout; return this; }
        public Builder readTimeout(Duration readTimeout) { this.readTimeout = readTimeout; return this; }
        public Builder streamIdleTimeout(Duration streamIdleTimeout) { this.streamIdleTimeout = streamIdleTimeout; return this; }
        public Builder streamTotalTimeout(Duration streamTotalTimeout) { this.streamTotalTimeout = streamTotalTimeout; return this; }
        public Builder defaultHeaders(Map<String, String> defaultHeaders) { this.defaultHeaders = defaultHeaders; return this; }
        public Builder includeStreamUsage(boolean includeStreamUsage) { this.includeStreamUsage = includeStreamUsage; return this; }
        public Builder httpClient(HttpClient httpClient) { this.httpClient = httpClient; return this; }
        public Builder openAiCompat(OpenAiCompat openAiCompat) { this.openAiCompat = openAiCompat; return this; }
        public Builder requestAuth(RequestAuth requestAuth) { this.requestAuth = requestAuth; return this; }

        public ProviderConfig build() {
            return new ProviderConfig(providerId, baseUrl, apiKey, endpointPath,
                    connectTimeout, readTimeout, streamIdleTimeout, streamTotalTimeout,
                    defaultHeaders, includeStreamUsage, httpClient, openAiCompat, requestAuth);
        }
    }
}
