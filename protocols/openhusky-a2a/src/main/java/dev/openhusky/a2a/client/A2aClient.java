package dev.openhusky.a2a.client;

import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.codec.A2aJsonRpcResponse;
import dev.openhusky.a2a.model.A2aArtifact;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.a2a.model.A2aStreamEvent;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.a2a.model.A2aTaskState;
import dev.openhusky.a2a.model.A2aTaskStatus;
import dev.openhusky.a2a.model.AgentCard;
import dev.openhusky.a2a.server.A2aJdkHttpHandler;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.EnvProxySelector;
import dev.openhusky.ai.transport.SseReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Pure JDK {@link HttpClient} client for the Agent2Agent (A2A) JSON-RPC 2.0 + SSE protocol.
 *
 * <p>Supports AgentCard discovery ({@code /.well-known/agent-card.json} with legacy
 * {@code /.well-known/agent.json} fallback), unary {@code message/send}, streaming
 * {@code message/stream}, {@code tasks/get}, {@code tasks/cancel}, and cooperative
 * {@link AbortSignal} cancellation with best-effort remote {@code tasks/cancel}.</p>
 */
public final class A2aClient {

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofMinutes(2);
    public static final int DEFAULT_MAX_RESPONSE_BODY_BYTES = 16 * 1024 * 1024;

    private static final Logger log = LoggerFactory.getLogger(A2aClient.class);
    private static final Duration CANCEL_TIMEOUT = Duration.ofSeconds(3);
    private static final int MAX_ERROR_BODY_BYTES = 16 * 1024;

    private static final class SharedHttpClientHolder {
        static final HttpClient INSTANCE = HttpClient.newBuilder()
                .connectTimeout(DEFAULT_CONNECT_TIMEOUT)
                .proxy(EnvProxySelector.systemDefault())
                .build();
    }

    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final Map<String, String> defaultHeaders;
    private final URI defaultRpcUri;
    private final int maxResponseBodyBytes;
    private final AtomicLong requestIdSeq = new AtomicLong(1L);

    private A2aClient(Builder builder) {
        this.httpClient = builder.httpClient != null ? builder.httpClient : SharedHttpClientHolder.INSTANCE;
        this.requestTimeout = builder.requestTimeout != null ? builder.requestTimeout : DEFAULT_REQUEST_TIMEOUT;
        this.defaultHeaders = builder.defaultHeaders.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(builder.defaultHeaders));
        this.defaultRpcUri = builder.defaultRpcUri;
        this.maxResponseBodyBytes = builder.maxResponseBodyBytes;
    }

    public static A2aClient create() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public AgentCard fetchAgentCard(URI baseUri) {
        return fetchAgentCard(baseUri, Map.of());
    }

    /**
     * Fetches the remote {@link AgentCard}, trying {@code /.well-known/agent-card.json} first
     * and falling back to legacy {@code /.well-known/agent.json} on HTTP 404.
     */
    public AgentCard fetchAgentCard(URI baseUri, Map<String, String> extraHeaders) {
        Objects.requireNonNull(baseUri, "baseUri");
        URI primaryUri = resolveWellKnownUri(baseUri, A2aJdkHttpHandler.WELL_KNOWN_AGENT_CARD_PATH);
        HttpResponse<byte[]> primary = sendGet(primaryUri, extraHeaders);
        if (primary.statusCode() == 404) {
            URI legacyUri = resolveWellKnownUri(baseUri, A2aJdkHttpHandler.WELL_KNOWN_LEGACY_AGENT_CARD_PATH);
            HttpResponse<byte[]> legacy = sendGet(legacyUri, extraHeaders);
            if (legacy.statusCode() >= 200 && legacy.statusCode() < 300) {
                return A2aJsonRpcCodec.fromJson(new String(legacy.body(), StandardCharsets.UTF_8), AgentCard.class);
            }
            throw A2aException.http(
                    legacy.statusCode(),
                    "Failed to fetch AgentCard from " + legacyUri + " (HTTP " + legacy.statusCode() + ")");
        }
        if (primary.statusCode() >= 200 && primary.statusCode() < 300) {
            return A2aJsonRpcCodec.fromJson(new String(primary.body(), StandardCharsets.UTF_8), AgentCard.class);
        }
        throw A2aException.http(
                primary.statusCode(),
                "Failed to fetch AgentCard from " + primaryUri + " (HTTP " + primary.statusCode() + ")");
    }

    public A2aTask sendMessage(A2aSendParams params, AbortSignal signal) {
        return sendMessage(requireDefaultRpcUri(), params, Map.of(), signal);
    }

    public A2aTask sendMessage(URI rpcUri, A2aSendParams params, AbortSignal signal) {
        return sendMessage(rpcUri, params, Map.of(), signal);
    }

    public A2aTask sendMessage(
            URI rpcUri,
            A2aSendParams params,
            Map<String, String> extraHeaders,
            AbortSignal signal
    ) {
        Objects.requireNonNull(rpcUri, "rpcUri");
        Objects.requireNonNull(params, "params");
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();

        String payload = A2aJsonRpcCodec.writeRequest(nextRequestId(), A2aJsonRpcCodec.METHOD_MESSAGE_SEND, params);
        String knownTaskId = params.message().taskId();
        AtomicBoolean cancelAttempted = new AtomicBoolean(false);
        AtomicReference<CompletableFuture<HttpResponse<Void>>> cancelFutureRef = new AtomicReference<>();
        AutoCloseable abortReg = (knownTaskId != null && !knownTaskId.isBlank())
                ? effectiveSignal.onAbort(() ->
                        startBestEffortCancel(rpcUri, knownTaskId, extraHeaders, cancelAttempted, cancelFutureRef))
                : null;
        try {
            A2aJsonRpcResponse response = postJsonRpc(rpcUri, payload, extraHeaders, effectiveSignal, requestTimeout);
            return extractTaskResult(response);
        } catch (AbortSignal.AbortedException aborted) {
            awaitBestEffortCancel(rpcUri, knownTaskId, extraHeaders, cancelAttempted, cancelFutureRef);
            throw aborted;
        } finally {
            closeQuietly(abortReg);
        }
    }

    public A2aTask streamMessage(
            A2aSendParams params,
            AbortSignal signal,
            Consumer<A2aStreamEvent> listener
    ) {
        return streamMessage(requireDefaultRpcUri(), params, Map.of(), signal, listener);
    }

    public A2aTask streamMessage(
            URI rpcUri,
            A2aSendParams params,
            AbortSignal signal,
            Consumer<A2aStreamEvent> listener
    ) {
        return streamMessage(rpcUri, params, Map.of(), signal, listener);
    }

    /**
     * Streams an A2A task via JSON-RPC {@code message/stream} (SSE), invoking {@code listener}
     * for each {@link A2aStreamEvent} and reconstructing the final {@link A2aTask}.
     *
     * <p>When {@code signal} aborts mid-stream, immediately closes the HTTP stream and issues
     * a best-effort remote {@code tasks/cancel} if a {@code taskId} has been observed.</p>
     */
    public A2aTask streamMessage(
            URI rpcUri,
            A2aSendParams params,
            Map<String, String> extraHeaders,
            AbortSignal signal,
            Consumer<A2aStreamEvent> listener
    ) {
        Objects.requireNonNull(rpcUri, "rpcUri");
        Objects.requireNonNull(params, "params");
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();

        String payload = A2aJsonRpcCodec.writeRequest(nextRequestId(), A2aJsonRpcCodec.METHOD_MESSAGE_STREAM, params);
        HttpRequest request = newPostBuilder(rpcUri, requestTimeout, extraHeaders, "text/event-stream, application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();

        AtomicReference<String> observedTaskId = new AtomicReference<>(params.message().taskId());
        AtomicReference<String> observedContextId = new AtomicReference<>(params.message().contextId());
        AtomicReference<InputStream> activeStream = new AtomicReference<>();
        AtomicBoolean cancelAttempted = new AtomicBoolean(false);
        AtomicReference<CompletableFuture<HttpResponse<Void>>> cancelFutureRef = new AtomicReference<>();

        CompletableFuture<HttpResponse<InputStream>> responseFuture =
                httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());

        AutoCloseable abortReg = effectiveSignal.onAbort(() -> {
            startBestEffortCancel(rpcUri, observedTaskId.get(), extraHeaders, cancelAttempted, cancelFutureRef);
            responseFuture.cancel(true);
            InputStream stream = activeStream.get();
            if (stream != null) {
                try {
                    stream.close();
                } catch (IOException ignored) {
                    // Best-effort close on abort.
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

                int status = response.statusCode();
                if (status < 200 || status >= 300) {
                    String errBody = readBoundedString(bodyStream, MAX_ERROR_BODY_BYTES);
                    throw buildHttpError(status, errBody);
                }

                String contentType = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
                if (!contentType.contains("text/event-stream")) {
                    String jsonBody = readBoundedString(bodyStream, maxResponseBodyBytes);
                    A2aJsonRpcResponse rpcResp = A2aJsonRpcCodec.parseResponse(jsonBody);
                    return extractTaskResult(rpcResp);
                }

                StreamAccumulator accumulator = new StreamAccumulator(observedTaskId, observedContextId);
                SseReader.read(bodyStream, effectiveSignal, sseEvent -> {
                    String data = sseEvent.data();
                    if (data == null || data.isBlank()) {
                        return;
                    }
                    A2aStreamEvent event = A2aJsonRpcCodec.parseSseData(data);
                    accumulator.accept(event);
                    if (listener != null) {
                        listener.accept(event);
                    }
                });
                return accumulator.buildTask();
            }
        } catch (AbortSignal.AbortedException aborted) {
            awaitBestEffortCancel(rpcUri, observedTaskId.get(), extraHeaders, cancelAttempted, cancelFutureRef);
            throw aborted;
        } catch (IOException ioe) {
            if (effectiveSignal.isAborted()) {
                awaitBestEffortCancel(rpcUri, observedTaskId.get(), extraHeaders, cancelAttempted, cancelFutureRef);
                throw new AbortSignal.AbortedException(effectiveSignal.reason());
            }
            throw new A2aException("A2A stream I/O failure: " + ioe.getMessage(), ioe);
        } finally {
            closeQuietly(abortReg);
        }
    }

    public A2aTask getTask(String taskId, Integer historyLength, AbortSignal signal) {
        return getTask(requireDefaultRpcUri(), taskId, historyLength, Map.of(), signal);
    }

    public A2aTask getTask(
            URI rpcUri,
            String taskId,
            Integer historyLength,
            Map<String, String> extraHeaders,
            AbortSignal signal
    ) {
        Objects.requireNonNull(rpcUri, "rpcUri");
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("id", taskId);
        if (historyLength != null) {
            params.put("historyLength", historyLength);
        }
        String payload = A2aJsonRpcCodec.writeRequest(nextRequestId(), A2aJsonRpcCodec.METHOD_TASKS_GET, params);
        A2aJsonRpcResponse response = postJsonRpc(rpcUri, payload, extraHeaders, signal, requestTimeout);
        return extractTaskResult(response);
    }

    public A2aTask cancelTask(String taskId) {
        return cancelTask(requireDefaultRpcUri(), taskId, Map.of());
    }

    public A2aTask cancelTask(URI rpcUri, String taskId, Map<String, String> extraHeaders) {
        Objects.requireNonNull(rpcUri, "rpcUri");
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        Map<String, Object> params = Map.of("id", taskId);
        String payload = A2aJsonRpcCodec.writeRequest(nextRequestId(), A2aJsonRpcCodec.METHOD_TASKS_CANCEL, params);
        A2aJsonRpcResponse response = postJsonRpc(rpcUri, payload, extraHeaders, AbortSignal.none(), requestTimeout);
        return extractTaskResult(response);
    }

    private A2aJsonRpcResponse postJsonRpc(
            URI rpcUri,
            String payload,
            Map<String, String> extraHeaders,
            AbortSignal signal,
            Duration timeout
    ) {
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();

        HttpRequest request = newPostBuilder(rpcUri, timeout, extraHeaders, "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();

        AtomicReference<InputStream> activeStream = new AtomicReference<>();
        CompletableFuture<HttpResponse<InputStream>> responseFuture =
                httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());

        AutoCloseable abortReg = effectiveSignal.onAbort(() -> {
            responseFuture.cancel(true);
            InputStream stream = activeStream.get();
            if (stream != null) {
                try {
                    stream.close();
                } catch (IOException ignored) {
                    // Best-effort close.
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
                int status = response.statusCode();
                if (status < 200 || status >= 300) {
                    String errBody = readBoundedString(bodyStream, MAX_ERROR_BODY_BYTES);
                    throw buildHttpError(status, errBody);
                }
                String body = readBoundedString(bodyStream, maxResponseBodyBytes);
                return A2aJsonRpcCodec.parseResponse(body);
            }
        } catch (AbortSignal.AbortedException aborted) {
            throw aborted;
        } catch (IOException ioe) {
            if (effectiveSignal.isAborted()) {
                throw new AbortSignal.AbortedException(effectiveSignal.reason());
            }
            throw new A2aException("A2A HTTP request failed: " + ioe.getMessage(), ioe);
        } finally {
            closeQuietly(abortReg);
        }
    }

    private void startBestEffortCancel(
            URI rpcUri,
            String taskId,
            Map<String, String> extraHeaders,
            AtomicBoolean cancelAttempted,
            AtomicReference<CompletableFuture<HttpResponse<Void>>> cancelFutureRef
    ) {
        if (taskId == null || taskId.isBlank() || !cancelAttempted.compareAndSet(false, true)) {
            return;
        }
        try {
            Map<String, Object> params = Map.of("id", taskId);
            String payload = A2aJsonRpcCodec.writeRequest(nextRequestId(), A2aJsonRpcCodec.METHOD_TASKS_CANCEL, params);
            HttpRequest request = newPostBuilder(rpcUri, CANCEL_TIMEOUT, extraHeaders, "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();
            cancelFutureRef.set(httpClient.sendAsync(request, HttpResponse.BodyHandlers.discarding()));
        } catch (Exception ex) {
            log.debug("Failed to initiate best-effort A2A tasks/cancel for taskId={}: {}", taskId, ex.getMessage());
        }
    }

    private void awaitBestEffortCancel(
            URI rpcUri,
            String taskId,
            Map<String, String> extraHeaders,
            AtomicBoolean cancelAttempted,
            AtomicReference<CompletableFuture<HttpResponse<Void>>> cancelFutureRef
    ) {
        startBestEffortCancel(rpcUri, taskId, extraHeaders, cancelAttempted, cancelFutureRef);
        CompletableFuture<HttpResponse<Void>> future = cancelFutureRef.get();
        if (future == null) {
            return;
        }
        // Clear any pending thread interrupt (e.g. from ToolInvocationRunner future.cancel(true))
        // so the outbound tasks/cancel RPC completes cleanly, then restore the interrupt flag.
        boolean wasInterrupted = Thread.interrupted();
        try {
            future.get(CANCEL_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            wasInterrupted = true;
            log.debug("Interrupted awaiting best-effort A2A tasks/cancel for taskId={}", taskId);
        } catch (Exception ex) {
            log.debug("Best-effort A2A tasks/cancel failed for taskId={}: {}", taskId, ex.getMessage());
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private HttpResponse<byte[]> sendGet(URI uri, Map<String, String> extraHeaders) {
        HttpRequest.Builder rb = HttpRequest.newBuilder(uri)
                .timeout(requestTimeout)
                .header("Accept", "application/json")
                .GET();
        applyHeaders(rb, extraHeaders);
        try {
            return httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new A2aException("Interrupted fetching " + uri, ie);
        } catch (IOException ioe) {
            throw new A2aException("Failed to fetch " + uri + ": " + ioe.getMessage(), ioe);
        }
    }

    private HttpRequest.Builder newPostBuilder(
            URI rpcUri,
            Duration timeout,
            Map<String, String> extraHeaders,
            String acceptHeader
    ) {
        HttpRequest.Builder rb = HttpRequest.newBuilder(rpcUri)
                .timeout(timeout != null ? timeout : requestTimeout)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Accept", acceptHeader);
        applyHeaders(rb, extraHeaders);
        return rb;
    }

    private void applyHeaders(HttpRequest.Builder rb, Map<String, String> extraHeaders) {
        Map<String, String> merged = new LinkedHashMap<>(defaultHeaders);
        if (extraHeaders != null && !extraHeaders.isEmpty()) {
            merged.putAll(extraHeaders);
        }
        for (Map.Entry<String, String> entry : merged.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null) {
                rb.header(entry.getKey(), entry.getValue());
            }
        }
    }

    private HttpResponse<InputStream> awaitResponse(
            CompletableFuture<HttpResponse<InputStream>> future,
            AbortSignal signal
    ) throws IOException {
        try {
            return future.get();
        } catch (CancellationException ce) {
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            throw new A2aException("A2A HTTP request cancelled", ce);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            throw new AbortSignal.AbortedException("Interrupted waiting for A2A response");
        } catch (ExecutionException ee) {
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            Throwable cause = ee.getCause();
            if (cause instanceof IOException ioe) {
                throw ioe;
            }
            throw new A2aException("A2A HTTP request failed: " + (cause != null ? cause.getMessage() : ee.getMessage()), cause);
        }
    }

    private static A2aTask extractTaskResult(A2aJsonRpcResponse response) {
        if (response.isError()) {
            throw A2aException.rpc(response.error());
        }
        JsonNode result = response.result();
        if (result == null || result.isNull() || !result.isObject()) {
            throw new A2aException("JSON-RPC response missing object 'result'");
        }
        return A2aJsonRpcCodec.treeToValue(result, A2aTask.class);
    }

    private static A2aException buildHttpError(int status, String body) {
        if (body != null && !body.isBlank()) {
            try {
                A2aJsonRpcResponse parsed = A2aJsonRpcCodec.parseResponse(body);
                if (parsed.isError()) {
                    return A2aException.http(status, parsed.error().message(), parsed.error().code());
                }
            } catch (Exception ignored) {
                // Fall back to raw HTTP error.
            }
        }
        String detail = (body != null && !body.isBlank()) ? ": " + body : "";
        return A2aException.http(status, "A2A HTTP error (" + status + ")" + detail);
    }

    private static String readBoundedString(InputStream stream, int maxBytes) throws IOException {
        byte[] bytes = stream.readNBytes(maxBytes + 1);
        if (bytes.length > maxBytes) {
            throw new A2aException("A2A HTTP response exceeds maximum size of " + maxBytes + " bytes");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static URI resolveWellKnownUri(URI baseUri, String wellKnownPath) {
        String raw = baseUri.toString().trim();
        while (raw.endsWith("/")) {
            raw = raw.substring(0, raw.length() - 1);
        }
        return URI.create(raw + wellKnownPath);
    }

    private URI requireDefaultRpcUri() {
        if (defaultRpcUri == null) {
            throw new IllegalStateException("No defaultRpcUri configured on A2aClient; pass rpcUri explicitly");
        }
        return defaultRpcUri;
    }

    private long nextRequestId() {
        return requestIdSeq.getAndIncrement();
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // Ignore cleanup failure.
            }
        }
    }

    private static final class StreamAccumulator {
        private final AtomicReference<String> observedTaskId;
        private final AtomicReference<String> observedContextId;
        private A2aTask latestSnapshot;
        private A2aTaskStatus latestStatus;
        private final Map<String, A2aArtifact> artifactsById = new LinkedHashMap<>();

        StreamAccumulator(AtomicReference<String> observedTaskId, AtomicReference<String> observedContextId) {
            this.observedTaskId = observedTaskId;
            this.observedContextId = observedContextId;
        }

        void accept(A2aStreamEvent event) {
            if (event.taskId() != null && !event.taskId().isBlank()) {
                observedTaskId.set(event.taskId());
            }
            if (event.contextId() != null && !event.contextId().isBlank()) {
                observedContextId.set(event.contextId());
            }
            if (event instanceof A2aStreamEvent.TaskStatusUpdateEvent statusEvent) {
                latestStatus = statusEvent.status();
            } else if (event instanceof A2aStreamEvent.TaskArtifactUpdateEvent artifactEvent) {
                A2aArtifact incoming = artifactEvent.artifact();
                A2aArtifact existing = artifactsById.get(incoming.artifactId());
                if (existing != null && artifactEvent.append()) {
                    artifactsById.put(incoming.artifactId(), existing.mergeAppend(incoming));
                } else {
                    artifactsById.put(incoming.artifactId(), incoming);
                }
            } else if (event instanceof A2aStreamEvent.TaskSnapshotEvent snapshotEvent) {
                latestSnapshot = snapshotEvent.task();
                latestStatus = latestSnapshot.status();
                for (A2aArtifact artifact : latestSnapshot.artifacts()) {
                    artifactsById.put(artifact.artifactId(), artifact);
                }
            }
        }

        A2aTask buildTask() {
            String taskId = observedTaskId.get();
            String contextId = observedContextId.get();
            if (latestSnapshot != null && latestStatus == latestSnapshot.status() && artifactsById.isEmpty()) {
                return latestSnapshot;
            }
            String effectiveTaskId = (taskId != null && !taskId.isBlank()) ? taskId : UUID.randomUUID().toString();
            String effectiveContextId = (contextId != null && !contextId.isBlank()) ? contextId : effectiveTaskId;
            A2aTaskStatus effectiveStatus = latestStatus != null
                    ? latestStatus
                    : A2aTaskStatus.of(A2aTaskState.COMPLETED);
            List<A2aArtifact> artifacts = new ArrayList<>(artifactsById.values());
            List<dev.openhusky.a2a.model.A2aMessage> history = latestSnapshot != null ? latestSnapshot.history() : List.of();
            Map<String, Object> metadata = latestSnapshot != null ? latestSnapshot.metadata() : Map.of();
            return new A2aTask(effectiveTaskId, effectiveContextId, effectiveStatus, artifacts, history, metadata);
        }
    }

    public static final class Builder {
        private HttpClient httpClient;
        private Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;
        private final Map<String, String> defaultHeaders = new LinkedHashMap<>();
        private URI defaultRpcUri;
        private int maxResponseBodyBytes = DEFAULT_MAX_RESPONSE_BODY_BYTES;

        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = httpClient;
            return this;
        }

        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
            return this;
        }

        public Builder header(String name, String value) {
            this.defaultHeaders.put(Objects.requireNonNull(name, "name"), Objects.requireNonNull(value, "value"));
            return this;
        }

        public Builder headers(Map<String, String> headers) {
            if (headers != null) {
                this.defaultHeaders.putAll(headers);
            }
            return this;
        }

        public Builder bearerToken(String bearerToken) {
            if (bearerToken != null && !bearerToken.isBlank()) {
                this.defaultHeaders.put("Authorization", "Bearer " + bearerToken.trim());
            }
            return this;
        }

        public Builder defaultRpcUri(URI defaultRpcUri) {
            this.defaultRpcUri = defaultRpcUri;
            return this;
        }

        public Builder maxResponseBodyBytes(int maxResponseBodyBytes) {
            if (maxResponseBodyBytes <= 0) {
                throw new IllegalArgumentException("maxResponseBodyBytes must be positive: " + maxResponseBodyBytes);
            }
            this.maxResponseBodyBytes = maxResponseBodyBytes;
            return this;
        }

        public A2aClient build() {
            return new A2aClient(this);
        }
    }
}
