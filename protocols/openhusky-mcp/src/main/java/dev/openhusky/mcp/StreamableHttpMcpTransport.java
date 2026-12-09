package dev.openhusky.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.EnvProxySelector;
import dev.openhusky.ai.transport.SseReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Pure JDK 21 Streamable HTTP {@link McpTransport} built on {@link HttpClient} and {@link SseReader}.
 * Supports both {@code application/json} and {@code text/event-stream} responses, {@code Mcp-Session-Id}
 * tracking, lock-protected HTTP 404 session re-initialization, dynamic {@link McpAuthProvider} auth headers
 * with single-shot 401 refresh retry, and instant {@link AbortSignal} stream close.
 */
public final class StreamableHttpMcpTransport implements McpTransport {

    /** Default maximum JSON response body size accepted from an MCP server (16 MiB). */
    public static final int DEFAULT_MAX_RESPONSE_BODY_BYTES = 16 * 1024 * 1024;

    private static final Logger log = LoggerFactory.getLogger(StreamableHttpMcpTransport.class);
    private static final int MAX_ERROR_BODY_BYTES = 16 * 1024;

    private final URI endpointUri;
    private final Map<String, String> customHeaders;
    private final McpAuthProvider authProvider;
    private final Duration requestTimeout;
    private final int maxResponseBodyBytes;
    private final HttpClient httpClient;
    private final ReentrantLock reinitLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile String sessionId;
    private volatile String protocolVersion = McpProtocol.LATEST_PROTOCOL_VERSION;
    private volatile Consumer<JsonNode> notificationHandler;
    private volatile Runnable sessionExpiredHandler;

    private StreamableHttpMcpTransport(Builder builder) {
        this.endpointUri = URI.create(Objects.requireNonNull(builder.endpointUrl, "endpointUrl"));
        this.customHeaders = Map.copyOf(builder.headers);
        this.authProvider = builder.authProvider;
        this.requestTimeout = builder.requestTimeout;
        this.maxResponseBodyBytes = builder.maxResponseBodyBytes;
        this.httpClient = builder.httpClient != null
                ? builder.httpClient
                : HttpClient.newBuilder()
                        .connectTimeout(builder.connectTimeout)
                        .proxy(builder.proxySelector)
                        .build();
    }

    public static Builder builder(String endpointUrl) {
        return new Builder(endpointUrl);
    }

    @Override
    public void start() {
        if (closed.get()) {
            throw new McpException("Streamable HTTP MCP transport is closed");
        }
    }

    @Override
    public void setProtocolVersion(String protocolVersion) {
        if (protocolVersion != null && !protocolVersion.isBlank()) {
            this.protocolVersion = protocolVersion;
        }
    }

    @Override
    public void setSessionExpiredHandler(Runnable onSessionExpired) {
        this.sessionExpiredHandler = onSessionExpired;
    }

    @Override
    public void setNotificationHandler(Consumer<JsonNode> handler) {
        this.notificationHandler = handler;
    }

    public String sessionId() {
        return sessionId;
    }

    @Override
    public Response sendRequest(long requestId,
                                String method,
                                JsonNode params,
                                Duration timeout,
                                AbortSignal signal,
                                Consumer<JsonNode> onNotification) {
        if (closed.get()) {
            throw new McpException("Streamable HTTP MCP transport is closed");
        }
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();

        final String payload;
        try {
            payload = McpProtocol.mapper().writeValueAsString(McpProtocol.request(requestId, method, params));
        } catch (JsonProcessingException e) {
            throw new McpException("Failed to serialize MCP request '" + method + "'", e);
        }

        return sendRequestInternal(requestId, method, payload, timeout, effectiveSignal, onNotification, true, true);
    }

    @Override
    public void sendNotification(String method, JsonNode params) {
        if (closed.get()) {
            return;
        }
        final String payload;
        try {
            payload = McpProtocol.mapper().writeValueAsString(McpProtocol.notification(method, params));
        } catch (JsonProcessingException e) {
            throw new McpException("Failed to serialize MCP notification '" + method + "'", e);
        }
        sendNotificationInternal(method, payload, true);
    }

    private void sendNotificationInternal(String method, String payload, boolean allowAuthRetry) {
        HttpRequest httpRequest = newPostBuilder(requestTimeout)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        String sentAuthHeader = httpRequest.headers().firstValue("Authorization").orElse(null);
        try {
            HttpResponse<InputStream> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                captureSessionId(response);
                int status = response.statusCode();
                if (status == 401) {
                    String wwwAuth = response.headers().firstValue("WWW-Authenticate").orElse(null);
                    if (allowAuthRetry && authProvider != null
                            && authProvider.onUnauthorized(401, wwwAuth, sentAuthHeader)) {
                        body.close();
                        sendNotificationInternal(method, payload, false);
                        return;
                    }
                    String errBody = readBounded(body);
                    throw new McpException(
                            "MCP HTTP notification error (401): " + errBody, null, 401, wwwAuth, null);
                }
                if (status < 200 || status >= 300) {
                    String errBody = readBounded(body);
                    throw new McpException("MCP HTTP notification error (" + status + "): " + errBody, null, status, null);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpException("Interrupted sending MCP notification '" + method + "'", e);
        } catch (IOException e) {
            throw new McpException("Failed sending MCP notification '" + method + "'", e);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        String sid = this.sessionId;
        if (sid == null) {
            return;
        }
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(endpointUri)
                    .timeout(Duration.ofSeconds(3))
                    .header(McpProtocol.HEADER_SESSION_ID, sid);
            if (protocolVersion != null && !protocolVersion.isBlank()) {
                builder.header(McpProtocol.HEADER_PROTOCOL_VERSION, protocolVersion);
            }
            applyCustomHeaders(builder);
            HttpResponse<Void> resp = httpClient.send(builder.DELETE().build(), HttpResponse.BodyHandlers.discarding());
            log.debug("MCP HTTP DELETE session {} returned {}", sid, resp.statusCode());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("Best-effort MCP session DELETE failed: {}", e.getMessage());
        }
    }

    private Response sendRequestInternal(long requestId,
                                         String method,
                                         String payload,
                                         Duration timeout,
                                         AbortSignal effectiveSignal,
                                         Consumer<JsonNode> onNotification,
                                         boolean allowSessionRetry,
                                         boolean allowAuthRetry) {
        effectiveSignal.throwIfAborted();
        Duration effectiveTimeout = (timeout != null && !timeout.isZero() && !timeout.isNegative())
                ? timeout
                : requestTimeout;
        String usedSessionId = this.sessionId;

        HttpRequest httpRequest = newPostBuilder(effectiveTimeout)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        String sentAuthHeader = httpRequest.headers().firstValue("Authorization").orElse(null);

        CompletableFuture<HttpResponse<InputStream>> responseFuture =
                httpClient.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
        AtomicReference<InputStream> activeStream = new AtomicReference<>();

        AutoCloseable abortReg = effectiveSignal.onAbort(() -> {
            responseFuture.cancel(true);
            InputStream stream = activeStream.get();
            if (stream != null) {
                try {
                    stream.close();
                } catch (IOException closeIgnored) {
                    // Best-effort abort close.
                }
            }
        });
        try {
            HttpResponse<InputStream> response = awaitResponse(responseFuture, effectiveSignal);
            try (InputStream bodyStream = response.body()) {
                activeStream.set(bodyStream);
                if (effectiveSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveSignal.reason());
                }

                captureSessionId(response);
                int status = response.statusCode();

                if (status == 401) {
                    String wwwAuth = response.headers().firstValue("WWW-Authenticate").orElse(null);
                    if (allowAuthRetry && authProvider != null
                            && authProvider.onUnauthorized(401, wwwAuth, sentAuthHeader)) {
                        bodyStream.close();
                        return sendRequestInternal(
                                requestId, method, payload, timeout, effectiveSignal, onNotification,
                                allowSessionRetry, false);
                    }
                    String errorBody = readBounded(bodyStream);
                    throw new McpException("MCP HTTP error (401): " + errorBody, null, 401, wwwAuth, null);
                }

                if (status == 404
                        && allowSessionRetry
                        && usedSessionId != null
                        && !"initialize".equals(method)
                        && sessionExpiredHandler != null) {
                    bodyStream.close();
                    reinitializeIfStale(usedSessionId);
                    return sendRequestInternal(
                            requestId, method, payload, timeout, effectiveSignal, onNotification,
                            false, allowAuthRetry);
                }

                if (status < 200 || status >= 300) {
                    String errorBody = readBounded(bodyStream);
                    throw new McpException("MCP HTTP error (" + status + "): " + errorBody, null, status, null);
                }

                String contentType = response.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
                if (contentType.contains("text/event-stream")) {
                    return readSseResponse(requestId, bodyStream, effectiveSignal, onNotification);
                }
                return readJsonResponse(requestId, bodyStream);
            }
        } catch (AbortSignal.AbortedException aborted) {
            throw aborted;
        } catch (McpException mcpEx) {
            throw mcpEx;
        } catch (IOException e) {
            if (effectiveSignal.isAborted()) {
                throw new AbortSignal.AbortedException(effectiveSignal.reason());
            }
            throw new McpException("MCP Streamable HTTP I/O error during '" + method + "': " + e.getMessage(), e);
        } finally {
            closeQuietly(abortReg);
        }
    }

    private void reinitializeIfStale(String staleSessionId) {
        Runnable handler = this.sessionExpiredHandler;
        if (handler == null) {
            return;
        }
        reinitLock.lock();
        try {
            if (Objects.equals(this.sessionId, staleSessionId)) {
                this.sessionId = null;
                handler.run();
            }
        } finally {
            reinitLock.unlock();
        }
    }

    private Response readSseResponse(long requestId,
                                     InputStream bodyStream,
                                     AbortSignal effectiveSignal,
                                     Consumer<JsonNode> onNotification) throws IOException {
        AtomicReference<Response> matchedResponse = new AtomicReference<>();
        SseReader.read(bodyStream, effectiveSignal, event -> {
            String data = event.data();
            if (data == null || data.isBlank()) {
                return;
            }
            final JsonNode node;
            try {
                node = McpProtocol.mapper().readTree(data);
            } catch (JsonProcessingException e) {
                log.debug("Ignoring non-JSON SSE event data: {}", data);
                return;
            }
            if (node == null || !node.isObject()) {
                return;
            }

            boolean hasMethod = node.hasNonNull("method");
            JsonNode idNode = node.get("id");
            boolean hasId = idNode != null && !idNode.isNull();

            if (hasId && !hasMethod) {
                Long id = parseNumericId(idNode);
                if (id != null && id == requestId) {
                    matchedResponse.compareAndSet(null, new Response(node.get("result"), node.get("error")));
                }
            } else if (hasMethod) {
                dispatchNotification(node, onNotification);
            }
        });

        Response result = matchedResponse.get();
        if (result == null) {
            if (effectiveSignal.isAborted()) {
                throw new AbortSignal.AbortedException(effectiveSignal.reason());
            }
            throw new McpException("MCP SSE stream ended without a JSON-RPC response for id=" + requestId);
        }
        return result;
    }

    private Response readJsonResponse(long requestId, InputStream bodyStream) throws IOException {
        int readLimit = maxResponseBodyBytes == Integer.MAX_VALUE ? Integer.MAX_VALUE : maxResponseBodyBytes + 1;
        byte[] bytes = bodyStream.readNBytes(readLimit);
        if (bytes.length > maxResponseBodyBytes) {
            throw new McpException("MCP HTTP JSON response exceeded maxResponseBodyBytes ("
                    + maxResponseBodyBytes + ") for id=" + requestId);
        }
        if (bytes.length == 0) {
            throw new McpException("Empty MCP HTTP JSON response for id=" + requestId);
        }
        JsonNode node = McpProtocol.mapper().readTree(bytes);
        if (node == null || !node.isObject()) {
            throw new McpException("Invalid MCP HTTP JSON response payload");
        }
        return new Response(node.get("result"), node.get("error"));
    }

    private void dispatchNotification(JsonNode notification, Consumer<JsonNode> perRequestHandler) {
        if (perRequestHandler != null) {
            try {
                perRequestHandler.accept(notification);
            } catch (Exception e) {
                log.debug("Per-request MCP notification listener error: {}", e.getMessage());
            }
        }
        Consumer<JsonNode> globalHandler = this.notificationHandler;
        if (globalHandler != null) {
            try {
                globalHandler.accept(notification);
            } catch (Exception e) {
                log.debug("Global MCP notification handler error: {}", e.getMessage());
            }
        }
    }

    private HttpRequest.Builder newPostBuilder(Duration timeout) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpointUri)
                .timeout(timeout);
        applyCustomHeaders(builder);
        builder.setHeader("Content-Type", "application/json")
                .setHeader("Accept", McpProtocol.ACCEPT_STREAMABLE_HTTP);
        String pv = this.protocolVersion;
        if (pv != null && !pv.isBlank()) {
            builder.setHeader(McpProtocol.HEADER_PROTOCOL_VERSION, pv);
        }
        String sid = this.sessionId;
        if (sid != null && !sid.isBlank()) {
            builder.setHeader(McpProtocol.HEADER_SESSION_ID, sid);
        }
        return builder;
    }

    private void applyCustomHeaders(HttpRequest.Builder builder) {
        for (Map.Entry<String, String> entry : customHeaders.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                builder.setHeader(entry.getKey(), entry.getValue());
            }
        }
        if (authProvider != null) {
            Map<String, String> dynamicHeaders = authProvider.authorizationHeaders();
            if (dynamicHeaders != null) {
                for (Map.Entry<String, String> entry : dynamicHeaders.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        builder.setHeader(entry.getKey(), entry.getValue());
                    }
                }
            }
        }
    }

    private void captureSessionId(HttpResponse<?> response) {
        response.headers().firstValue(McpProtocol.HEADER_SESSION_ID)
                .filter(v -> !v.isBlank())
                .ifPresent(v -> this.sessionId = v.trim());
    }

    private static HttpResponse<InputStream> awaitResponse(
            CompletableFuture<HttpResponse<InputStream>> future,
            AbortSignal signal) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            throw new McpException("Interrupted waiting for MCP HTTP response", e);
        } catch (ExecutionException e) {
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            Throwable cause = e.getCause();
            if (cause instanceof McpException mcpEx) {
                throw mcpEx;
            }
            throw new McpException("MCP HTTP request failed: " + cause.getMessage(), cause);
        } catch (RuntimeException e) {
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            throw e;
        }
    }

    private static String readBounded(InputStream body) throws IOException {
        byte[] buf = body.readNBytes(MAX_ERROR_BODY_BYTES);
        return new String(buf, StandardCharsets.UTF_8);
    }

    private static Long parseNumericId(JsonNode idNode) {
        if (idNode.isIntegralNumber()) {
            return idNode.asLong();
        }
        if (idNode.isTextual()) {
            try {
                return Long.parseLong(idNode.asText());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // Best-effort cleanup.
            }
        }
    }

    public static final class Builder {
        private final String endpointUrl;
        private Map<String, String> headers = new LinkedHashMap<>();
        private McpAuthProvider authProvider;
        private Duration connectTimeout = Duration.ofSeconds(15);
        private Duration requestTimeout = Duration.ofSeconds(60);
        private int maxResponseBodyBytes = DEFAULT_MAX_RESPONSE_BODY_BYTES;
        private ProxySelector proxySelector = EnvProxySelector.systemDefault();
        private HttpClient httpClient;

        private Builder(String endpointUrl) {
            this.endpointUrl = Objects.requireNonNull(endpointUrl, "endpointUrl");
        }

        public Builder headers(Map<String, String> headers) {
            this.headers = headers == null ? Map.of() : new LinkedHashMap<>(headers);
            return this;
        }

        public Builder authProvider(McpAuthProvider authProvider) {
            this.authProvider = authProvider;
            return this;
        }

        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout == null ? Duration.ofSeconds(15) : connectTimeout;
            return this;
        }

        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout == null ? Duration.ofSeconds(60) : requestTimeout;
            return this;
        }

        public Builder proxySelector(ProxySelector proxySelector) {
            this.proxySelector = proxySelector == null ? EnvProxySelector.systemDefault() : proxySelector;
            return this;
        }

        public Builder maxResponseBodyBytes(int maxResponseBodyBytes) {
            if (maxResponseBodyBytes <= 0) {
                throw new IllegalArgumentException("maxResponseBodyBytes must be positive: " + maxResponseBodyBytes);
            }
            this.maxResponseBodyBytes = maxResponseBodyBytes;
            return this;
        }

        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = httpClient;
            return this;
        }

        public StreamableHttpMcpTransport build() {
            return new StreamableHttpMcpTransport(this);
        }
    }
}
