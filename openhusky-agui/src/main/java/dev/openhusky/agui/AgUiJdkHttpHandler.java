package dev.openhusky.agui;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.policy.ApprovalDecision;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionCorruptionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Pure JDK 21 {@link HttpHandler} serving the AG-UI v1.0 SSE endpoint and control routes
 * ({@code /run}, {@code /steer}, {@code /abort}, {@code /approve}).
 *
 * <p>When mounting on {@link com.sun.net.httpserver.HttpServer}, configure a virtual-thread
 * executor ({@code server.setExecutor(Executors.newVirtualThreadPerTaskExecutor())}) so
 * concurrent {@code /approve}, {@code /steer}, and {@code /abort} calls do not block behind active SSE runs.</p>
 */
public final class AgUiJdkHttpHandler implements HttpHandler {

    /**
     * Policy controlling how the SSE handler reacts when writing to the client stream fails
     * due to a client disconnect.
     */
    public enum DisconnectPolicy {
        /** Stop writing to the broken SSE stream while letting the durable run finish and persist. */
        DETACH,
        /** Abort the active run when writing to the SSE stream fails due to client disconnect. */
        ABORT
    }

    /** Default maximum HTTP request body size accepted by this handler (4 MiB). */
    public static final int DEFAULT_MAX_REQUEST_BODY_BYTES = 4 * 1024 * 1024;

    private static final Logger log = LoggerFactory.getLogger(AgUiJdkHttpHandler.class);
    private static final byte[] HEARTBEAT_FRAME = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);
    private static final ScheduledExecutorService HEARTBEAT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "openhusky-agui-sse-heartbeat");
                thread.setDaemon(true);
                return thread;
            });

    private final AgUiRunner runner;
    private final String corsAllowOrigin;
    private final String corsAllowHeaders;
    private final Duration heartbeatInterval;
    private final DisconnectPolicy disconnectPolicy;
    private final AgUiHttpPrincipalResolver httpPrincipalResolver;
    private final AgUiRunOptionsResolver runOptionsResolver;
    private final AgUiInputTransformer inputTransformer;
    private final int maxRequestBodyBytes;

    private AgUiJdkHttpHandler(Builder builder) {
        this.runner = Objects.requireNonNull(builder.runner, "runner");
        this.corsAllowOrigin = builder.corsAllowOrigin;
        this.corsAllowHeaders = builder.corsAllowHeaders;
        this.heartbeatInterval = builder.heartbeatInterval;
        this.disconnectPolicy = builder.disconnectPolicy;
        this.httpPrincipalResolver = builder.httpPrincipalResolver;
        this.runOptionsResolver = builder.runOptionsResolver;
        this.inputTransformer = builder.inputTransformer;
        this.maxRequestBodyBytes = builder.maxRequestBodyBytes;
    }

    public static AgUiJdkHttpHandler of(AgUiRunner runner) {
        return builder(runner).build();
    }

    public static Builder builder(AgUiRunner runner) {
        return new Builder(runner);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        String relPath = relativePath(exchange);

        if ("OPTIONS".equals(method)) {
            applyCorsHeaders(exchange.getResponseHeaders());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }

        if (!isKnownRoute(relPath)) {
            exchange.getResponseHeaders().set("Connection", "close");
            sendJson(exchange, 404, Map.of("error", "Not Found: " + relPath));
            return;
        }

        if (!"POST".equals(method)) {
            exchange.getResponseHeaders().set("Allow", "POST, OPTIONS");
            exchange.getResponseHeaders().set("Connection", "close");
            sendJson(exchange, 405, Map.of("error", "Method Not Allowed: " + method));
            return;
        }

        switch (relPath) {
            case "", "/", "/run" -> handleRun(exchange);
            case "/steer" -> handleSteer(exchange);
            case "/abort" -> handleAbort(exchange);
            case "/approve" -> handleApprove(exchange);
            default -> sendJson(exchange, 404, Map.of("error", "Not Found: " + relPath));
        }
    }

    private record AuthOutcome(boolean authenticated, Principal principal) {}

    private AuthOutcome authenticate(HttpExchange exchange) throws IOException {
        if (httpPrincipalResolver == null) {
            return new AuthOutcome(true, null);
        }
        try {
            Principal resolved = httpPrincipalResolver.resolve(exchange);
            if (resolved == null) {
                exchange.getResponseHeaders().set("Connection", "close");
                sendJson(exchange, 401, Map.of("error", "Unauthorized"));
                return new AuthOutcome(false, null);
            }
            return new AuthOutcome(true, resolved);
        } catch (AgUiAuthException ex) {
            exchange.getResponseHeaders().set("Connection", "close");
            sendJson(exchange, ex.statusCode(), Map.of("error", messageOrDefault(ex, "Unauthorized")));
            return new AuthOutcome(false, null);
        }
    }

    private void handleRun(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        String body = readRequestBodyUtf8(exchange);
        if (body == null) {
            return;
        }
        final AgUiRunInput input;
        final RunOptions runOptions;
        try {
            AgUiRunInput parsed = AgUiRunInput.fromJson(body);
            if (inputTransformer != null) {
                parsed = inputTransformer.transform(exchange, parsed, auth.principal());
                if (parsed == null) {
                    sendJson(exchange, 400, Map.of("error", "Input transformer returned null AgUiRunInput"));
                    return;
                }
            }
            if (parsed.extractLatestUserMessage().isEmpty()) {
                sendJson(exchange, 400, Map.of("error", "Request must contain at least one user message"));
                return;
            }
            input = parsed;
            RunOptions resolvedOptions = runOptionsResolver != null
                    ? runOptionsResolver.resolve(exchange, input, auth.principal())
                    : RunOptions.empty();
            runOptions = resolvedOptions != null ? resolvedOptions : RunOptions.empty();
        } catch (SessionAccessDeniedException ex) {
            sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
            return;
        } catch (AgUiAuthException ex) {
            sendJson(exchange, ex.statusCode(), Map.of("error", messageOrDefault(ex, "Unauthorized")));
            return;
        } catch (IllegalArgumentException ex) {
            sendJson(exchange, 400, Map.of("error", messageOrDefault(ex, "Bad Request")));
            return;
        }

        ReentrantLock writeLock = new ReentrantLock();
        AtomicBoolean headersSent = new AtomicBoolean(false);
        AtomicBoolean runErrorEmitted = new AtomicBoolean(false);
        AtomicBoolean streamBroken = new AtomicBoolean(false);
        AtomicBoolean runCompleted = new AtomicBoolean(false);
        AtomicReference<ScheduledFuture<?>> heartbeatFutureRef = new AtomicReference<>();
        AtomicReference<OutputStream> outRef = new AtomicReference<>();

        try (AbortSignal.Controller controller = AbortSignal.create()) {
            Runnable cancelHeartbeat = () -> {
                ScheduledFuture<?> future = heartbeatFutureRef.getAndSet(null);
                if (future != null) {
                    future.cancel(false);
                }
            };

            Consumer<IOException> handleWriteFailure = ioe -> {
                streamBroken.set(true);
                cancelHeartbeat.run();
                if (disconnectPolicy == DisconnectPolicy.ABORT) {
                    controller.abort("Client disconnected: " + ioe.getMessage());
                } else {
                    log.debug("Client disconnected for threadId={} ({}: {}); detaching SSE stream while run continues",
                            input.threadId(), ioe.getClass().getSimpleName(), ioe.getMessage());
                }
            };

            Consumer<AgUiEvent> sink = event -> {
                if (streamBroken.get()) {
                    return;
                }
                if (event instanceof AgUiEvent.RunError) {
                    runErrorEmitted.set(true);
                }
                byte[] bytes = AgUiSseCodec.encodeSseFrame(event).getBytes(StandardCharsets.UTF_8);
                writeLock.lock();
                try {
                    if (streamBroken.get()) {
                        return;
                    }
                    if (headersSent.compareAndSet(false, true)) {
                        commitSseHeaders(exchange, outRef);
                    }
                    OutputStream out = outRef.get();
                    out.write(bytes);
                    out.flush();
                } catch (IOException ioe) {
                    handleWriteFailure.accept(ioe);
                } finally {
                    writeLock.unlock();
                }
            };

            boolean hasHeartbeat = heartbeatInterval != null
                    && !heartbeatInterval.isZero()
                    && !heartbeatInterval.isNegative();
            if (hasHeartbeat) {
                long intervalNanos = heartbeatInterval.toNanos();
                ScheduledFuture<?> future = HEARTBEAT_SCHEDULER.scheduleAtFixedRate(() -> {
                    if (streamBroken.get() || runCompleted.get()) {
                        cancelHeartbeat.run();
                        return;
                    }
                    if (!writeLock.tryLock()) {
                        // Stream is actively writing an event right now, so connection is already alive.
                        return;
                    }
                    try {
                        if (streamBroken.get() || runCompleted.get()) {
                            cancelHeartbeat.run();
                            return;
                        }
                        if (!headersSent.get()) {
                            return;
                        }
                        OutputStream out = outRef.get();
                        if (out != null) {
                            out.write(HEARTBEAT_FRAME);
                            out.flush();
                        }
                    } catch (IOException ioe) {
                        handleWriteFailure.accept(ioe);
                    } finally {
                        writeLock.unlock();
                    }
                }, intervalNanos, intervalNanos, TimeUnit.NANOSECONDS);
                heartbeatFutureRef.set(future);
                if (streamBroken.get() || runCompleted.get()) {
                    cancelHeartbeat.run();
                }
            }

            try {
                runner.run(input, auth.principal(), runOptions, controller.signal(), sink);
            } catch (ConcurrentRunException ex) {
                log.debug("AG-UI concurrent run conflict for threadId={}", input.threadId(), ex);
                if (!headersSent.get()) {
                    sendJson(exchange, 409, Map.of("error", messageOrDefault(ex, "Conflict")));
                    return;
                }
                emitRunErrorIfNeeded(sink, streamBroken, runErrorEmitted, ex);
            } catch (SessionAccessDeniedException ex) {
                log.debug("AG-UI access denied for threadId={}", input.threadId(), ex);
                if (!headersSent.get()) {
                    sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
                    return;
                }
                emitRunErrorIfNeeded(sink, streamBroken, runErrorEmitted, ex);
            } catch (AgUiAuthException ex) {
                log.debug("AG-UI auth failed for threadId={}", input.threadId(), ex);
                if (!headersSent.get()) {
                    sendJson(exchange, ex.statusCode(), Map.of("error", messageOrDefault(ex, "Unauthorized")));
                    return;
                }
                emitRunErrorIfNeeded(sink, streamBroken, runErrorEmitted, ex);
            } catch (SessionCorruptionException | IllegalArgumentException ex) {
                log.debug("AG-UI invalid request for threadId={}", input.threadId(), ex);
                if (!headersSent.get()) {
                    sendJson(exchange, 400, Map.of("error", messageOrDefault(ex, "Bad Request")));
                    return;
                }
                emitRunErrorIfNeeded(sink, streamBroken, runErrorEmitted, ex);
            } catch (Exception ex) {
                log.debug("AG-UI run failed for threadId={}", input.threadId(), ex);
                emitRunErrorIfNeeded(sink, streamBroken, runErrorEmitted, ex);
            } finally {
                writeLock.lock();
                try {
                    runCompleted.set(true);
                    cancelHeartbeat.run();
                } finally {
                    writeLock.unlock();
                }
            }
        } finally {
            OutputStream out = outRef.get();
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                    // Client may have already disconnected.
                }
            }
            exchange.close();
        }
    }

    private void commitSseHeaders(HttpExchange exchange, AtomicReference<OutputStream> outRef) throws IOException {
        Headers headers = exchange.getResponseHeaders();
        applyCorsHeaders(headers);
        headers.set("Content-Type", "text/event-stream; charset=utf-8");
        headers.set("Cache-Control", "no-cache");
        headers.set("Connection", "keep-alive");
        headers.set("X-Accel-Buffering", "no");
        exchange.sendResponseHeaders(200, 0);
        outRef.set(exchange.getResponseBody());
    }

    private static void emitRunErrorIfNeeded(
            Consumer<AgUiEvent> sink,
            AtomicBoolean streamBroken,
            AtomicBoolean runErrorEmitted,
            Exception ex
    ) {
        if (!streamBroken.get() && !runErrorEmitted.get()) {
            sink.accept(new AgUiEvent.RunError(
                    messageOrDefault(ex, "Run failed"),
                    ex.getClass().getName(),
                    System.currentTimeMillis(),
                    Map.of()
            ));
        }
    }

    private static String messageOrDefault(Throwable ex, String fallback) {
        String msg = ex.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : fallback;
    }

    private void handleSteer(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        JsonNode node = parseJsonObject(exchange);
        if (node == null) {
            return;
        }
        String threadId = textOrNull(node, "threadId");
        String instruction = textOrNull(node, "instruction");
        if (threadId == null || threadId.isBlank() || instruction == null || instruction.isBlank()) {
            sendJson(exchange, 400, Map.of("error", "Fields 'threadId' and 'instruction' are required"));
            return;
        }
        try {
            boolean accepted = auth.principal() != null
                    ? runner.steer(threadId, instruction, auth.principal())
                    : runner.steer(threadId, instruction);
            sendJson(exchange, 200, Map.of("accepted", accepted));
        } catch (SessionAccessDeniedException ex) {
            sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
        }
    }

    private void handleAbort(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        JsonNode node = parseJsonObject(exchange);
        if (node == null) {
            return;
        }
        String threadId = textOrNull(node, "threadId");
        if (threadId == null || threadId.isBlank()) {
            sendJson(exchange, 400, Map.of("error", "Field 'threadId' is required"));
            return;
        }
        String reason = textOrNull(node, "reason");
        String effectiveReason = (reason == null || reason.isBlank()) ? "Aborted by client" : reason;
        try {
            boolean aborted = auth.principal() != null
                    ? runner.abort(threadId, effectiveReason, auth.principal())
                    : runner.abort(threadId, effectiveReason);
            sendJson(exchange, 200, Map.of("aborted", aborted));
        } catch (SessionAccessDeniedException ex) {
            sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
        }
    }

    private void handleApprove(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        JsonNode node = parseJsonObject(exchange);
        if (node == null) {
            return;
        }
        String approvalId = textOrNull(node, "approvalId");
        String decisionRaw = textOrNull(node, "decision");
        if (approvalId == null || approvalId.isBlank() || decisionRaw == null || decisionRaw.isBlank()) {
            sendJson(exchange, 400, Map.of("error", "Fields 'approvalId' and 'decision' are required"));
            return;
        }
        String reason = textOrNull(node, "reason");
        String modifiedJson;
        try {
            modifiedJson = extractModifiedArgumentsJson(node);
        } catch (IllegalArgumentException ex) {
            sendJson(exchange, 400, Map.of("error", ex.getMessage()));
            return;
        }
        final ApprovalDecision decision;
        switch (decisionRaw.trim().toUpperCase(Locale.ROOT)) {
            case "APPROVE_ONCE" -> decision = modifiedJson != null
                    ? ApprovalDecision.approveOnceWithModifiedArgs(modifiedJson)
                    : ApprovalDecision.approveOnce();
            case "APPROVE_SESSION" -> {
                if (modifiedJson != null) {
                    sendJson(exchange, 400, Map.of("error", "Modified arguments are only supported with APPROVE_ONCE"));
                    return;
                }
                decision = ApprovalDecision.approveForSession();
            }
            case "REJECT" -> {
                if (modifiedJson != null) {
                    sendJson(exchange, 400, Map.of("error", "Modified arguments are only supported with APPROVE_ONCE"));
                    return;
                }
                decision = ApprovalDecision.reject(reason);
            }
            default -> {
                sendJson(exchange, 400, Map.of("error", "Invalid decision: " + decisionRaw));
                return;
            }
        }
        try {
            boolean resolved = auth.principal() != null
                    ? runner.approve(approvalId, decision, auth.principal())
                    : runner.approve(approvalId, decision);
            sendJson(exchange, 200, Map.of("resolved", resolved));
        } catch (SessionAccessDeniedException ex) {
            sendJson(exchange, 403, Map.of("error", messageOrDefault(ex, "Forbidden")));
        }
    }

    private String readRequestBodyUtf8(HttpExchange exchange) throws IOException {
        String contentLengthHeader = exchange.getRequestHeaders().getFirst("Content-Length");
        if (contentLengthHeader != null) {
            try {
                long declaredLength = Long.parseLong(contentLengthHeader.trim());
                if (declaredLength > maxRequestBodyBytes) {
                    exchange.getResponseHeaders().set("Connection", "close");
                    sendJson(exchange, 413, Map.of(
                            "error", "Request body exceeds maximum size of " + maxRequestBodyBytes + " bytes"));
                    return null;
                }
            } catch (NumberFormatException ignored) {
                // Fall through to bounded stream read.
            }
        }
        int readLimit = maxRequestBodyBytes == Integer.MAX_VALUE ? Integer.MAX_VALUE : maxRequestBodyBytes + 1;
        byte[] bytes = exchange.getRequestBody().readNBytes(readLimit);
        if (bytes.length > maxRequestBodyBytes) {
            exchange.getResponseHeaders().set("Connection", "close");
            sendJson(exchange, 413, Map.of(
                    "error", "Request body exceeds maximum size of " + maxRequestBodyBytes + " bytes"));
            return null;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private JsonNode parseJsonObject(HttpExchange exchange) throws IOException {
        String body = readRequestBodyUtf8(exchange);
        if (body == null) {
            return null;
        }
        if (body.isBlank()) {
            sendJson(exchange, 400, Map.of("error", "Request body must not be empty"));
            return null;
        }
        try {
            JsonNode node = AgUiSseCodec.objectMapper().readTree(body);
            if (node == null || !node.isObject()) {
                sendJson(exchange, 400, Map.of("error", "Request body must be a JSON object"));
                return null;
            }
            return node;
        } catch (IOException e) {
            sendJson(exchange, 400, Map.of("error", "Invalid JSON body: " + e.getMessage()));
            return null;
        }
    }

    private void sendJson(HttpExchange exchange, int status, Map<String, Object> payload) throws IOException {
        applyCorsHeaders(exchange.getResponseHeaders());
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        byte[] bytes = AgUiSseCodec.objectMapper().writeValueAsBytes(new LinkedHashMap<>(payload));
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }

    private void applyCorsHeaders(Headers headers) {
        if (corsAllowOrigin != null && !corsAllowOrigin.isBlank()) {
            headers.set("Access-Control-Allow-Origin", corsAllowOrigin);
        }
        headers.set("Access-Control-Allow-Methods", "POST, OPTIONS");
        headers.set("Access-Control-Allow-Headers", corsAllowHeaders);
    }

    private static String relativePath(HttpExchange exchange) {
        String contextPath = exchange.getHttpContext().getPath();
        String fullPath = exchange.getRequestURI().getPath();
        if (fullPath == null) {
            return "";
        }
        if (contextPath == null || contextPath.isEmpty() || "/".equals(contextPath)) {
            return fullPath;
        }
        String normalizedContext = contextPath.endsWith("/")
                ? contextPath.substring(0, contextPath.length() - 1)
                : contextPath;
        if (fullPath.startsWith(normalizedContext)) {
            return fullPath.substring(normalizedContext.length());
        }
        return fullPath;
    }

    private static boolean isKnownRoute(String relPath) {
        return switch (relPath) {
            case "", "/", "/run", "/steer", "/abort", "/approve" -> true;
            default -> false;
        };
    }

    private static String extractModifiedArgumentsJson(JsonNode node) {
        boolean hasModObj = node.has("modifiedArguments") && !node.get("modifiedArguments").isNull();
        boolean hasModStr = node.has("modifiedArgumentsJson") && !node.get("modifiedArgumentsJson").isNull();
        if (hasModObj && hasModStr) {
            throw new IllegalArgumentException("Specify either 'modifiedArguments' or 'modifiedArgumentsJson', not both");
        }
        if (hasModObj) {
            JsonNode modNode = node.get("modifiedArguments");
            if (!modNode.isObject()) {
                throw new IllegalArgumentException("Field 'modifiedArguments' must be a JSON object");
            }
            try {
                return AgUiSseCodec.objectMapper().writeValueAsString(modNode);
            } catch (IOException e) {
                throw new IllegalArgumentException("Invalid 'modifiedArguments': " + e.getMessage(), e);
            }
        }
        if (hasModStr) {
            JsonNode strNode = node.get("modifiedArgumentsJson");
            if (!strNode.isTextual()) {
                throw new IllegalArgumentException("Field 'modifiedArgumentsJson' must be a JSON string");
            }
            String raw = strNode.asText();
            if (raw.isBlank()) {
                throw new IllegalArgumentException("Field 'modifiedArgumentsJson' must not be blank");
            }
            try {
                JsonNode parsed = AgUiSseCodec.objectMapper().readTree(raw);
                if (parsed == null || !parsed.isObject()) {
                    throw new IllegalArgumentException("Field 'modifiedArgumentsJson' must encode a JSON object");
                }
                return AgUiSseCodec.objectMapper().writeValueAsString(parsed);
            } catch (IOException e) {
                throw new IllegalArgumentException("Invalid 'modifiedArgumentsJson': " + e.getMessage(), e);
            }
        }
        return null;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }

    public static final class Builder {
        private final AgUiRunner runner;
        private String corsAllowOrigin = "*";
        private String corsAllowHeaders = "Content-Type, Authorization, Accept";
        private Duration heartbeatInterval = Duration.ofSeconds(15);
        private DisconnectPolicy disconnectPolicy = DisconnectPolicy.DETACH;
        private AgUiHttpPrincipalResolver httpPrincipalResolver;
        private AgUiRunOptionsResolver runOptionsResolver;
        private AgUiInputTransformer inputTransformer;
        private int maxRequestBodyBytes = DEFAULT_MAX_REQUEST_BODY_BYTES;

        private Builder(AgUiRunner runner) {
            this.runner = Objects.requireNonNull(runner, "runner");
        }

        public Builder principalResolver(AgUiHttpPrincipalResolver httpPrincipalResolver) {
            this.httpPrincipalResolver = httpPrincipalResolver;
            return this;
        }

        /**
         * Configures a per-request {@link AgUiRunOptionsResolver} for BYOK model/client binding,
         * per-tenant permission policies, or per-request runtime overrides.
         */
        public Builder runOptionsResolver(AgUiRunOptionsResolver runOptionsResolver) {
            this.runOptionsResolver = runOptionsResolver;
            return this;
        }

        /**
         * Configures an {@link AgUiInputTransformer} invoked after JSON parsing and before
         * {@link AgUiRunOptionsResolver} and {@link AgUiRunner#run}.
         */
        public Builder inputTransformer(AgUiInputTransformer inputTransformer) {
            this.inputTransformer = inputTransformer;
            return this;
        }

        public Builder corsAllowOrigin(String corsAllowOrigin) {
            this.corsAllowOrigin = corsAllowOrigin;
            return this;
        }

        public Builder corsAllowHeaders(String corsAllowHeaders) {
            if (corsAllowHeaders != null && !corsAllowHeaders.isBlank()) {
                this.corsAllowHeaders = corsAllowHeaders;
            }
            return this;
        }

        /**
         * Sets the periodic SSE keepalive comment interval. Defaults to 15 seconds; passing
         * {@code null}, {@link Duration#ZERO}, or a negative duration disables heartbeats.
         */
        public Builder heartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
            return this;
        }

        /**
         * Configures how the handler reacts when writing to the SSE stream fails due to a
         * client disconnect. Defaults to {@link DisconnectPolicy#DETACH}.
         */
        public Builder disconnectPolicy(DisconnectPolicy disconnectPolicy) {
            this.disconnectPolicy = Objects.requireNonNull(disconnectPolicy, "disconnectPolicy");
            return this;
        }

        /**
         * Sets the maximum allowed HTTP request body size in bytes. Defaults to
         * {@link #DEFAULT_MAX_REQUEST_BODY_BYTES} (4 MiB). Requests exceeding this limit
         * are rejected with HTTP {@code 413 Payload Too Large}.
         */
        public Builder maxRequestBodyBytes(int maxRequestBodyBytes) {
            if (maxRequestBodyBytes <= 0) {
                throw new IllegalArgumentException("maxRequestBodyBytes must be positive: " + maxRequestBodyBytes);
            }
            this.maxRequestBodyBytes = maxRequestBodyBytes;
            return this;
        }

        public AgUiJdkHttpHandler build() {
            return new AgUiJdkHttpHandler(this);
        }
    }
}
