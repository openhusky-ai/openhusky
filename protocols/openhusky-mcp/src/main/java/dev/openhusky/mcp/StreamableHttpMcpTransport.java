package dev.openhusky.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.transport.EnvProxySelector;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.ai.transport.SseReader;
import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.tool.Principal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Pure JDK 17+ / Virtual-Thread Streamable HTTP {@link McpTransport} built on {@link HttpClient}
 * and {@link SseReader}.
 *
 * <p>Supports {@code application/json} and {@code text/event-stream} responses, multi-tenant
 * {@link SessionMode} isolation ({@link SessionMode#SHARED_STATEFUL}, {@link SessionMode#STATELESS},
 * {@link SessionMode#TENANT_SCOPED_STATEFUL} with bounded LRU + idle-TTL + 64-way striped init locks),
 * per-request {@link McpAuthProvider} headers with single-shot 401 refresh retry, shared
 * {@link ProviderConfig#sharedHttpClient()} reuse, and instant {@link AbortSignal} stream close.</p>
 */
public final class StreamableHttpMcpTransport implements McpTransport {

    /**
     * Multi-tenant session handling policy for {@code Mcp-Session-Id}.
     */
    public enum SessionMode {
        /** Default (100% backward compatible): single transport-wide {@code Mcp-Session-Id}. */
        SHARED_STATEFUL,
        /** Never caches or sends {@code Mcp-Session-Id}; eliminates cross-tenant session bleed on stateless MCP gateways. */
        STATELESS,
        /** Per-{@code (tenantId, principalId)} bounded LRU + idle-TTL session cache with per-scope initialization &amp; 404 recovery. */
        TENANT_SCOPED_STATEFUL
    }

    /** Default maximum JSON response body size accepted from an MCP server (16 MiB). */
    public static final int DEFAULT_MAX_RESPONSE_BODY_BYTES = 16 * 1024 * 1024;

    /** Default maximum number of tenant-scoped sessions retained in {@link SessionMode#TENANT_SCOPED_STATEFUL}. */
    public static final int DEFAULT_MAX_SCOPED_SESSIONS = 1024;

    /** Default idle expiration TTL for tenant-scoped sessions. */
    public static final Duration DEFAULT_SESSION_IDLE_TTL = Duration.ofMinutes(30);

    private static final Logger log = LoggerFactory.getLogger(StreamableHttpMcpTransport.class);
    private static final int MAX_ERROR_BODY_BYTES = 16 * 1024;
    private static final int SCOPE_LOCK_STRIPES = 64;
    private static final int MAX_CLOSE_DELETES = 16;

    private static final ScheduledThreadPoolExecutor STREAM_WATCHDOG_SCHEDULER = createWatchdogScheduler();
    private static final ExecutorService STREAM_CLOSE_EXECUTOR =
            HuskyExecutors.newVirtualOrCachedExecutor("openhusky-mcp-stream-close-");

    private static ScheduledThreadPoolExecutor createWatchdogScheduler() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "openhusky-mcp-stream-watchdog");
            t.setDaemon(true);
            return t;
        });
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    static int pendingStreamWatchdogCount() {
        return STREAM_WATCHDOG_SCHEDULER.getQueue().size();
    }

    /** Stackless internal signal used to stop SSE reading immediately once the matching response arrives. */
    private static final class SseMatchedSignal extends RuntimeException {
        private SseMatchedSignal() {
            super(null, null, false, false);
        }
    }

    /** Stores ONLY sessionId and lastAccessNanos — NEVER user JWTs or toolAttributes. */
    private record ScopedSessionEntry(String sessionId, long lastAccessNanos) {}

    private final URI endpointUri;
    private final Map<String, String> customHeaders;
    private final McpAuthProvider authProvider;
    private final Duration requestTimeout;
    private final int maxResponseBodyBytes;
    private final HttpClient httpClient;
    private final SessionMode sessionMode;
    private final int maxScopedSessions;
    private final long sessionIdleTtlNanos;
    private final ReentrantLock reinitLock = new ReentrantLock();
    private final ReentrantLock cacheLock = new ReentrantLock();
    private final LinkedHashMap<String, ScopedSessionEntry> scopedSessions;
    private final ReentrantLock[] scopeInitLocks;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile String sessionId;
    private volatile String protocolVersion = McpProtocol.LATEST_PROTOCOL_VERSION;
    private volatile Consumer<JsonNode> notificationHandler;
    private volatile Consumer<McpRequestContext> sessionExpiredHandler;

    private StreamableHttpMcpTransport(Builder builder) {
        this.endpointUri = URI.create(Objects.requireNonNull(builder.endpointUrl, "endpointUrl"));
        this.customHeaders = Map.copyOf(builder.headers);
        this.authProvider = builder.authProvider;
        this.requestTimeout = builder.requestTimeout;
        this.maxResponseBodyBytes = builder.maxResponseBodyBytes;
        this.sessionMode = builder.sessionMode;
        this.maxScopedSessions = builder.maxScopedSessions;
        this.sessionIdleTtlNanos = builder.sessionIdleTtl.toNanos();
        if (builder.httpClient != null) {
            this.httpClient = builder.httpClient;
        } else if (!builder.connectTimeoutExplicit && !builder.proxySelectorExplicit) {
            this.httpClient = ProviderConfig.sharedHttpClient();
        } else {
            this.httpClient = HttpClient.newBuilder()
                    .connectTimeout(builder.connectTimeout)
                    .proxy(builder.proxySelector)
                    .executor(HuskyExecutors.newVirtualOrCachedExecutor("openhusky-mcp-http-"))
                    .build();
        }
        if (this.sessionMode == SessionMode.TENANT_SCOPED_STATEFUL) {
            final int capacity = this.maxScopedSessions;
            this.scopedSessions = new LinkedHashMap<>(Math.min(64, capacity + 1), 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ScopedSessionEntry> eldest) {
                    return size() > capacity;
                }
            };
            this.scopeInitLocks = new ReentrantLock[SCOPE_LOCK_STRIPES];
            for (int i = 0; i < SCOPE_LOCK_STRIPES; i++) {
                this.scopeInitLocks[i] = new ReentrantLock();
            }
        } else {
            this.scopedSessions = null;
            this.scopeInitLocks = null;
        }
    }

    public static Builder builder(String endpointUrl) {
        return new Builder(endpointUrl);
    }

    HttpClient httpClient() {
        return httpClient;
    }

    public SessionMode sessionMode() {
        return sessionMode;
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
        this.sessionExpiredHandler = onSessionExpired == null ? null : ignored -> onSessionExpired.run();
    }

    @Override
    public void setSessionExpiredHandler(Consumer<McpRequestContext> onSessionExpired) {
        this.sessionExpiredHandler = onSessionExpired;
    }

    @Override
    public void setNotificationHandler(Consumer<JsonNode> handler) {
        this.notificationHandler = handler;
    }

    public String sessionId() {
        return sessionMode == SessionMode.SHARED_STATEFUL ? sessionId : null;
    }

    /**
     * Returns the active cached {@code Mcp-Session-Id} for {@code principal} when in
     * {@link SessionMode#TENANT_SCOPED_STATEFUL} mode (or {@code null} if absent or idle-expired).
     */
    public String sessionIdFor(Principal principal) {
        if (sessionMode == SessionMode.SHARED_STATEFUL) {
            return sessionId;
        }
        if (sessionMode != SessionMode.TENANT_SCOPED_STATEFUL) {
            return null;
        }
        Principal effective = principal != null ? principal : Principal.anonymous();
        String scopeKey = effective.tenantId() + "\0" + effective.id();
        return peekActiveScopedSession(scopeKey);
    }

    /**
     * Returns the number of currently active (non-expired) tenant-scoped sessions in
     * {@link SessionMode#TENANT_SCOPED_STATEFUL} mode, or {@code 0} in other modes.
     */
    public int activeScopedSessionCount() {
        if (sessionMode != SessionMode.TENANT_SCOPED_STATEFUL) {
            return 0;
        }
        long now = System.nanoTime();
        cacheLock.lock();
        try {
            pruneExpiredLocked(now);
            return scopedSessions.size();
        } finally {
            cacheLock.unlock();
        }
    }

    @Override
    public Response sendRequest(long requestId,
                                String method,
                                JsonNode params,
                                Duration timeout,
                                AbortSignal signal,
                                Consumer<JsonNode> onNotification) {
        return sendRequest(requestId, method, params, timeout, signal, onNotification, McpRequestContext.SYSTEM);
    }

    @Override
    public Response sendRequest(long requestId,
                                String method,
                                JsonNode params,
                                Duration timeout,
                                AbortSignal signal,
                                Consumer<JsonNode> onNotification,
                                McpRequestContext requestContext) {
        if (closed.get()) {
            throw new McpException("Streamable HTTP MCP transport is closed");
        }
        AbortSignal effectiveSignal = signal == null ? AbortSignal.none() : signal;
        effectiveSignal.throwIfAborted();
        McpRequestContext effectiveCtx = requestContext != null ? requestContext : McpRequestContext.SYSTEM;

        final String payload;
        try {
            payload = McpProtocol.mapper().writeValueAsString(McpProtocol.request(requestId, method, params));
        } catch (JsonProcessingException e) {
            throw new McpException("Failed to serialize MCP request '" + method + "'", e);
        }

        // Cold-start per-scope session initialization in TENANT_SCOPED_STATEFUL mode.
        if (sessionMode == SessionMode.TENANT_SCOPED_STATEFUL && !"initialize".equals(method)) {
            ensureScopedSessionInitialized(effectiveCtx);
        }

        Duration effectiveTimeout = (timeout != null && !timeout.isZero() && !timeout.isNegative())
                ? timeout
                : requestTimeout;
        boolean hasDeadline = effectiveTimeout != null && !effectiveTimeout.isZero() && !effectiveTimeout.isNegative();
        long deadlineNanos = hasDeadline ? System.nanoTime() + effectiveTimeout.toNanos() : 0L;

        return sendRequestInternal(
                requestId, method, payload, hasDeadline, deadlineNanos, effectiveSignal, onNotification, effectiveCtx, true, true);
    }

    @Override
    public void sendNotification(String method, JsonNode params) {
        sendNotification(method, params, McpRequestContext.SYSTEM);
    }

    @Override
    public void sendNotification(String method, JsonNode params, McpRequestContext requestContext) {
        if (closed.get()) {
            return;
        }
        McpRequestContext effectiveCtx = requestContext != null ? requestContext : McpRequestContext.SYSTEM;
        final String payload;
        try {
            payload = McpProtocol.mapper().writeValueAsString(McpProtocol.notification(method, params));
        } catch (JsonProcessingException e) {
            throw new McpException("Failed to serialize MCP notification '" + method + "'", e);
        }
        sendNotificationInternal(method, payload, effectiveCtx, true);
    }

    private void sendNotificationInternal(String method,
                                          String payload,
                                          McpRequestContext requestContext,
                                          boolean allowAuthRetry) {
        String outgoingSessionId = resolveOutgoingSessionId(method, requestContext);
        HttpRequest httpRequest = newPostBuilder(requestTimeout, requestContext, outgoingSessionId)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        String sentAuthHeader = httpRequest.headers().firstValue("Authorization").orElse(null);
        try {
            HttpResponse<InputStream> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                captureSessionId(response, requestContext);
                int status = response.statusCode();
                if (status == 401) {
                    String wwwAuth = response.headers().firstValue("WWW-Authenticate").orElse(null);
                    if (allowAuthRetry && authProvider != null
                            && authProvider.onUnauthorized(requestContext, 401, wwwAuth, sentAuthHeader)) {
                        body.close();
                        sendNotificationInternal(method, payload, requestContext, false);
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
        if (sessionMode == SessionMode.STATELESS) {
            return;
        }
        if (sessionMode == SessionMode.SHARED_STATEFUL) {
            String sid = this.sessionId;
            if (sid != null) {
                sendBestEffortDelete(sid);
            }
            return;
        }
        // TENANT_SCOPED_STATEFUL: snapshot & clear under cacheLock, then send bounded DELETEs outside lock.
        List<String> toDelete = new ArrayList<>();
        long now = System.nanoTime();
        cacheLock.lock();
        try {
            pruneExpiredLocked(now);
            for (ScopedSessionEntry entry : scopedSessions.values()) {
                if (toDelete.size() >= MAX_CLOSE_DELETES) {
                    break;
                }
                if (entry.sessionId() != null && !entry.sessionId().isBlank()) {
                    toDelete.add(entry.sessionId());
                }
            }
            scopedSessions.clear();
        } finally {
            cacheLock.unlock();
        }
        for (String sid : toDelete) {
            sendBestEffortDelete(sid);
        }
    }

    private void sendBestEffortDelete(String sid) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(endpointUri)
                    .timeout(Duration.ofSeconds(3))
                    .header(McpProtocol.HEADER_SESSION_ID, sid);
            if (protocolVersion != null && !protocolVersion.isBlank()) {
                builder.header(McpProtocol.HEADER_PROTOCOL_VERSION, protocolVersion);
            }
            applyCustomHeaders(builder, McpRequestContext.SYSTEM);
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
                                         boolean hasDeadline,
                                         long deadlineNanos,
                                         AbortSignal effectiveSignal,
                                         Consumer<JsonNode> onNotification,
                                         McpRequestContext requestContext,
                                         boolean allowSessionRetry,
                                         boolean allowAuthRetry) {
        effectiveSignal.throwIfAborted();
        Duration attemptTimeout = null;
        if (hasDeadline) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                throw new McpException("MCP Streamable HTTP request '" + method + "' timed out");
            }
            attemptTimeout = Duration.ofNanos(remainingNanos);
        }
        String usedSessionId = resolveOutgoingSessionId(method, requestContext);

        HttpRequest httpRequest = newPostBuilder(attemptTimeout, requestContext, usedSessionId)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        String sentAuthHeader = httpRequest.headers().firstValue("Authorization").orElse(null);

        CompletableFuture<HttpResponse<InputStream>> responseFuture =
                httpClient.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
        AtomicReference<InputStream> activeStream = new AtomicReference<>();
        AtomicBoolean timedOut = new AtomicBoolean(false);
        AtomicBoolean attemptFinished = new AtomicBoolean(false);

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

        ScheduledFuture<?> watchdogFuture = null;
        if (hasDeadline) {
            long watchdogDelayNanos = Math.max(1L, deadlineNanos - System.nanoTime());
            watchdogFuture = STREAM_WATCHDOG_SCHEDULER.schedule(() -> {
                if (attemptFinished.get() || effectiveSignal.isAborted()) {
                    return;
                }
                timedOut.set(true);
                responseFuture.cancel(true);
                InputStream stream = activeStream.get();
                if (stream != null) {
                    STREAM_CLOSE_EXECUTOR.execute(() -> closeQuietly(stream));
                }
            }, watchdogDelayNanos, TimeUnit.NANOSECONDS);
        }

        boolean retryAuth = false;
        boolean retrySession = false;
        try {
            HttpResponse<InputStream> response = awaitResponse(responseFuture, effectiveSignal, timedOut, method);
            try (InputStream bodyStream = response.body()) {
                activeStream.set(bodyStream);
                if (effectiveSignal.isAborted()) {
                    throw new AbortSignal.AbortedException(effectiveSignal.reason());
                }
                if (timedOut.get()) {
                    throw new McpException("MCP Streamable HTTP request '" + method + "' timed out");
                }

                captureSessionId(response, requestContext);
                int status = response.statusCode();

                if (status == 401) {
                    String wwwAuth = response.headers().firstValue("WWW-Authenticate").orElse(null);
                    if (allowAuthRetry && authProvider != null
                            && authProvider.onUnauthorized(requestContext, 401, wwwAuth, sentAuthHeader)) {
                        retryAuth = true;
                    } else {
                        String errorBody = readBounded(bodyStream);
                        throw new McpException("MCP HTTP error (401): " + errorBody, null, 401, wwwAuth, null);
                    }
                } else if (status == 404
                        && sessionMode != SessionMode.STATELESS
                        && allowSessionRetry
                        && usedSessionId != null
                        && !"initialize".equals(method)
                        && sessionExpiredHandler != null) {
                    retrySession = true;
                } else if (status < 200 || status >= 300) {
                    String errorBody = readBounded(bodyStream);
                    throw new McpException("MCP HTTP error (" + status + "): " + errorBody, null, status, null);
                } else {
                    String contentType = response.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
                    Response parsed = contentType.contains("text/event-stream")
                            ? readSseResponse(requestId, bodyStream, effectiveSignal, onNotification)
                            : readJsonResponse(requestId, bodyStream);
                    if (effectiveSignal.isAborted()) {
                        throw new AbortSignal.AbortedException(effectiveSignal.reason());
                    }
                    return parsed;
                }
            }
        } catch (AbortSignal.AbortedException aborted) {
            throw aborted;
        } catch (McpException mcpEx) {
            if (effectiveSignal.isAborted()) {
                throw new AbortSignal.AbortedException(effectiveSignal.reason());
            }
            if (timedOut.get()) {
                throw new McpException("MCP Streamable HTTP request '" + method + "' timed out", mcpEx);
            }
            throw mcpEx;
        } catch (IOException e) {
            if (effectiveSignal.isAborted()) {
                throw new AbortSignal.AbortedException(effectiveSignal.reason());
            }
            if (timedOut.get()) {
                throw new McpException("MCP Streamable HTTP request '" + method + "' timed out", e);
            }
            throw new McpException("MCP Streamable HTTP I/O error during '" + method + "': " + e.getMessage(), e);
        } finally {
            attemptFinished.set(true);
            if (watchdogFuture != null) {
                watchdogFuture.cancel(false);
            }
            closeQuietly(abortReg);
        }

        if (retryAuth) {
            return sendRequestInternal(
                    requestId, method, payload, hasDeadline, deadlineNanos, effectiveSignal, onNotification,
                    requestContext, allowSessionRetry, false);
        }
        if (retrySession) {
            reinitializeIfStale(usedSessionId, requestContext);
            return sendRequestInternal(
                    requestId, method, payload, hasDeadline, deadlineNanos, effectiveSignal, onNotification,
                    requestContext, false, allowAuthRetry);
        }
        throw new IllegalStateException("Unreachable MCP HTTP retry state");
    }

    private void ensureScopedSessionInitialized(McpRequestContext requestContext) {
        Consumer<McpRequestContext> handler = this.sessionExpiredHandler;
        if (handler == null) {
            return;
        }
        String scopeKey = requestContext.tenantScopeKey();
        if (lookupAndTouchScopedSession(scopeKey) != null) {
            return;
        }
        ReentrantLock scopeLock = scopeLockFor(scopeKey);
        scopeLock.lock();
        try {
            if (lookupAndTouchScopedSession(scopeKey) == null) {
                handler.accept(requestContext);
            }
        } finally {
            scopeLock.unlock();
        }
    }

    private void reinitializeIfStale(String staleSessionId, McpRequestContext requestContext) {
        Consumer<McpRequestContext> handler = this.sessionExpiredHandler;
        if (handler == null) {
            return;
        }
        if (sessionMode == SessionMode.SHARED_STATEFUL) {
            reinitLock.lock();
            try {
                if (Objects.equals(this.sessionId, staleSessionId)) {
                    this.sessionId = null;
                    handler.accept(requestContext);
                }
            } finally {
                reinitLock.unlock();
            }
            return;
        }
        if (sessionMode == SessionMode.TENANT_SCOPED_STATEFUL) {
            String scopeKey = requestContext.tenantScopeKey();
            ReentrantLock scopeLock = scopeLockFor(scopeKey);
            scopeLock.lock();
            try {
                boolean needsReinit;
                cacheLock.lock();
                try {
                    ScopedSessionEntry current = scopedSessions.get(scopeKey);
                    if (current == null || Objects.equals(current.sessionId(), staleSessionId)) {
                        scopedSessions.remove(scopeKey);
                        needsReinit = true;
                    } else {
                        needsReinit = false;
                    }
                } finally {
                    cacheLock.unlock();
                }
                if (needsReinit) {
                    handler.accept(requestContext);
                }
            } finally {
                scopeLock.unlock();
            }
        }
    }

    private String resolveOutgoingSessionId(String method, McpRequestContext requestContext) {
        if (sessionMode == SessionMode.STATELESS) {
            return null;
        }
        if (sessionMode == SessionMode.SHARED_STATEFUL) {
            return this.sessionId;
        }
        if ("initialize".equals(method)) {
            return null;
        }
        return lookupAndTouchScopedSession(requestContext.tenantScopeKey());
    }

    private String lookupAndTouchScopedSession(String scopeKey) {
        long now = System.nanoTime();
        cacheLock.lock();
        try {
            ScopedSessionEntry entry = scopedSessions.get(scopeKey);
            if (entry == null) {
                return null;
            }
            if (isExpired(entry, now)) {
                scopedSessions.remove(scopeKey);
                return null;
            }
            scopedSessions.put(scopeKey, new ScopedSessionEntry(entry.sessionId(), now));
            return entry.sessionId();
        } finally {
            cacheLock.unlock();
        }
    }

    private String peekActiveScopedSession(String scopeKey) {
        long now = System.nanoTime();
        cacheLock.lock();
        try {
            ScopedSessionEntry entry = scopedSessions.get(scopeKey);
            if (entry == null) {
                return null;
            }
            if (isExpired(entry, now)) {
                scopedSessions.remove(scopeKey);
                return null;
            }
            return entry.sessionId();
        } finally {
            cacheLock.unlock();
        }
    }

    private boolean isExpired(ScopedSessionEntry entry, long nowNanos) {
        return nowNanos - entry.lastAccessNanos() >= sessionIdleTtlNanos;
    }

    private void pruneExpiredLocked(long nowNanos) {
        Iterator<Map.Entry<String, ScopedSessionEntry>> it = scopedSessions.entrySet().iterator();
        while (it.hasNext()) {
            if (isExpired(it.next().getValue(), nowNanos)) {
                it.remove();
            }
        }
    }

    private ReentrantLock scopeLockFor(String scopeKey) {
        return scopeInitLocks[Math.floorMod(scopeKey.hashCode(), SCOPE_LOCK_STRIPES)];
    }

    private Response readSseResponse(long requestId,
                                     InputStream bodyStream,
                                     AbortSignal effectiveSignal,
                                     Consumer<JsonNode> onNotification) throws IOException {
        AtomicReference<Response> matchedResponse = new AtomicReference<>();
        try {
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

                if (node.hasNonNull("method")) {
                    dispatchNotification(node, onNotification);
                    return;
                }

                Response matched = matchJsonRpcResponse(requestId, node, false);
                if (matched != null) {
                    matchedResponse.compareAndSet(null, matched);
                    throw new SseMatchedSignal();
                }
            });
        } catch (SseMatchedSignal matched) {
            return matchedResponse.get();
        }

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
        return matchJsonRpcResponse(requestId, node, true);
    }

    static Response matchJsonRpcResponse(long requestId, JsonNode node, boolean singleJsonPayload) {
        if (node.has("method")) {
            if (singleJsonPayload) {
                throw new McpException("MCP JSON-RPC response must not contain 'method' for id=" + requestId);
            }
            return null;
        }

        boolean hasResult = node.has("result");
        JsonNode errorNode = node.get("error");
        boolean hasNonNullError = errorNode != null && !errorNode.isNull();
        boolean hasObjectError = errorNode != null && errorNode.isObject();

        if (!node.has("id")) {
            if (singleJsonPayload) {
                throw new McpException("MCP JSON-RPC response missing 'id' for request id=" + requestId);
            }
            return null;
        }

        JsonNode idNode = node.get("id");
        if (idNode == null || idNode.isNull()) {
            if (hasObjectError && !hasResult) {
                return new Response(null, errorNode);
            }
            if (singleJsonPayload) {
                throw new McpException("MCP JSON-RPC response has null 'id' without error object for request id=" + requestId);
            }
            return null;
        }

        Long id = parseNumericId(idNode);
        if (id == null || id != requestId) {
            if (singleJsonPayload) {
                throw new McpException("MCP JSON-RPC response id mismatch: expected " + requestId + ", got " + idNode);
            }
            return null;
        }

        if (!hasResult && !hasNonNullError) {
            if (singleJsonPayload) {
                throw new McpException("MCP JSON-RPC response missing both 'result' and 'error' for id=" + requestId);
            }
            return null;
        }

        return new Response(hasResult ? node.get("result") : null, hasNonNullError ? errorNode : null);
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

    private HttpRequest.Builder newPostBuilder(Duration timeout,
                                               McpRequestContext requestContext,
                                               String outgoingSessionId) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpointUri);
        if (timeout != null && !timeout.isZero() && !timeout.isNegative()) {
            builder.timeout(timeout);
        }
        applyCustomHeaders(builder, requestContext);
        builder.setHeader("Content-Type", "application/json")
                .setHeader("Accept", McpProtocol.ACCEPT_STREAMABLE_HTTP);
        String pv = this.protocolVersion;
        if (pv != null && !pv.isBlank()) {
            builder.setHeader(McpProtocol.HEADER_PROTOCOL_VERSION, pv);
        }
        if (outgoingSessionId != null && !outgoingSessionId.isBlank()) {
            builder.setHeader(McpProtocol.HEADER_SESSION_ID, outgoingSessionId);
        }
        return builder;
    }

    private void applyCustomHeaders(HttpRequest.Builder builder, McpRequestContext requestContext) {
        for (Map.Entry<String, String> entry : customHeaders.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                builder.setHeader(entry.getKey(), entry.getValue());
            }
        }
        if (authProvider != null) {
            Map<String, String> dynamicHeaders = authProvider.authorizationHeaders(requestContext);
            if (dynamicHeaders != null) {
                for (Map.Entry<String, String> entry : dynamicHeaders.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        builder.setHeader(entry.getKey(), entry.getValue());
                    }
                }
            }
        }
    }

    private void captureSessionId(HttpResponse<?> response, McpRequestContext requestContext) {
        if (sessionMode == SessionMode.STATELESS) {
            return;
        }
        String headerSid = response.headers().firstValue(McpProtocol.HEADER_SESSION_ID)
                .map(String::trim)
                .filter(v -> !v.isBlank())
                .orElse(null);
        if (headerSid != null) {
            if (sessionMode == SessionMode.SHARED_STATEFUL) {
                this.sessionId = headerSid;
            } else {
                String scopeKey = requestContext.tenantScopeKey();
                long now = System.nanoTime();
                cacheLock.lock();
                try {
                    scopedSessions.put(scopeKey, new ScopedSessionEntry(headerSid, now));
                } finally {
                    cacheLock.unlock();
                }
            }
        } else if (sessionMode == SessionMode.TENANT_SCOPED_STATEFUL
                && response.statusCode() >= 200 && response.statusCode() < 300) {
            String scopeKey = requestContext.tenantScopeKey();
            long now = System.nanoTime();
            cacheLock.lock();
            try {
                ScopedSessionEntry existing = scopedSessions.get(scopeKey);
                if (existing != null) {
                    scopedSessions.put(scopeKey, new ScopedSessionEntry(existing.sessionId(), now));
                }
            } finally {
                cacheLock.unlock();
            }
        }
    }

    private static HttpResponse<InputStream> awaitResponse(
            CompletableFuture<HttpResponse<InputStream>> future,
            AbortSignal signal,
            AtomicBoolean timedOut,
            String method) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            if (timedOut.get()) {
                throw new McpException("MCP Streamable HTTP request '" + method + "' timed out", e);
            }
            throw new McpException("Interrupted waiting for MCP HTTP response", e);
        } catch (CancellationException e) {
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            if (timedOut.get()) {
                throw new McpException("MCP Streamable HTTP request '" + method + "' timed out", e);
            }
            throw new McpException("MCP Streamable HTTP request '" + method + "' cancelled", e);
        } catch (ExecutionException e) {
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            Throwable cause = e.getCause();
            if (timedOut.get() || cause instanceof HttpTimeoutException) {
                throw new McpException("MCP Streamable HTTP request '" + method + "' timed out", cause);
            }
            if (cause instanceof McpException mcpEx) {
                throw mcpEx;
            }
            throw new McpException("MCP HTTP request failed: " + (cause != null ? cause.getMessage() : e.getMessage()),
                    cause != null ? cause : e);
        } catch (RuntimeException e) {
            if (signal.isAborted()) {
                throw new AbortSignal.AbortedException(signal.reason());
            }
            if (timedOut.get()) {
                throw new McpException("MCP Streamable HTTP request '" + method + "' timed out", e);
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
        private boolean connectTimeoutExplicit = false;
        private Duration requestTimeout = Duration.ofSeconds(60);
        private int maxResponseBodyBytes = DEFAULT_MAX_RESPONSE_BODY_BYTES;
        private ProxySelector proxySelector = EnvProxySelector.systemDefault();
        private boolean proxySelectorExplicit = false;
        private HttpClient httpClient;
        private SessionMode sessionMode = SessionMode.SHARED_STATEFUL;
        private int maxScopedSessions = DEFAULT_MAX_SCOPED_SESSIONS;
        private Duration sessionIdleTtl = DEFAULT_SESSION_IDLE_TTL;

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
            this.connectTimeoutExplicit = connectTimeout != null;
            return this;
        }

        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout == null ? Duration.ofSeconds(60) : requestTimeout;
            return this;
        }

        public Builder proxySelector(ProxySelector proxySelector) {
            this.proxySelector = proxySelector == null ? EnvProxySelector.systemDefault() : proxySelector;
            this.proxySelectorExplicit = proxySelector != null;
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

        public Builder sessionMode(SessionMode sessionMode) {
            this.sessionMode = sessionMode == null ? SessionMode.SHARED_STATEFUL : sessionMode;
            return this;
        }

        public Builder maxScopedSessions(int maxScopedSessions) {
            if (maxScopedSessions <= 0) {
                throw new IllegalArgumentException("maxScopedSessions must be positive: " + maxScopedSessions);
            }
            this.maxScopedSessions = maxScopedSessions;
            return this;
        }

        public Builder sessionIdleTtl(Duration sessionIdleTtl) {
            if (sessionIdleTtl == null || sessionIdleTtl.isZero() || sessionIdleTtl.isNegative()) {
                throw new IllegalArgumentException("sessionIdleTtl must be positive: " + sessionIdleTtl);
            }
            this.sessionIdleTtl = sessionIdleTtl;
            return this;
        }

        public StreamableHttpMcpTransport build() {
            return new StreamableHttpMcpTransport(this);
        }
    }
}
