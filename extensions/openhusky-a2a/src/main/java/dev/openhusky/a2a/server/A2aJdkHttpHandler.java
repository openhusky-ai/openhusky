package dev.openhusky.a2a.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dev.openhusky.a2a.codec.A2aException;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.codec.A2aJsonRpcError;
import dev.openhusky.a2a.codec.A2aJsonRpcRequest;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.a2a.model.A2aStreamEvent;
import dev.openhusky.a2a.model.A2aTask;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.tool.Principal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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

/**
 * Pure JDK {@link HttpHandler} serving the A2A JSON-RPC 2.0 + SSE protocol:
 * <ul>
 *   <li>{@code GET /.well-known/agent-card.json} and {@code GET /.well-known/agent.json}</li>
 *   <li>{@code POST /} or {@code POST /a2a} (configurable {@code rpcPath}) dispatching
 *       {@code message/send}, {@code message/stream}, {@code tasks/get}, and {@code tasks/cancel}</li>
 * </ul>
 *
 * <p>Configure {@link com.sun.net.httpserver.HttpServer#setExecutor} with
 * {@link dev.openhusky.ai.util.HuskyExecutors#newVirtualOrCachedExecutor()} so concurrent
 * {@code tasks/cancel} / {@code tasks/get} calls never queue behind active {@code message/stream} runs.</p>
 */
public final class A2aJdkHttpHandler implements HttpHandler {

    /** Default maximum HTTP request body size (4 MiB). */
    public static final int DEFAULT_MAX_REQUEST_BODY_BYTES = 4 * 1024 * 1024;
    public static final String WELL_KNOWN_AGENT_CARD_PATH = "/.well-known/agent-card.json";
    public static final String WELL_KNOWN_LEGACY_AGENT_CARD_PATH = "/.well-known/agent.json";
    public static final String DEFAULT_RPC_PATH = "/a2a";

    private static final Logger log = LoggerFactory.getLogger(A2aJdkHttpHandler.class);
    private static final byte[] HEARTBEAT_FRAME = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);
    private static final ScheduledExecutorService HEARTBEAT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "openhusky-a2a-sse-heartbeat");
                thread.setDaemon(true);
                return thread;
            });

    private final A2aTaskRunner runner;
    private final String rpcPath;
    private final boolean publicAgentCard;
    private final A2aHttpPrincipalResolver httpPrincipalResolver;
    private final A2aRunOptionsResolver runOptionsResolver;
    private final String corsAllowOrigin;
    private final String corsAllowHeaders;
    private final Duration heartbeatInterval;
    private final int maxRequestBodyBytes;

    private A2aJdkHttpHandler(Builder builder) {
        this.runner = Objects.requireNonNull(builder.runner, "runner");
        this.rpcPath = normalizePath(builder.rpcPath);
        this.publicAgentCard = builder.publicAgentCard;
        this.httpPrincipalResolver = builder.httpPrincipalResolver;
        this.runOptionsResolver = builder.runOptionsResolver;
        this.corsAllowOrigin = builder.corsAllowOrigin;
        this.corsAllowHeaders = builder.corsAllowHeaders;
        this.heartbeatInterval = builder.heartbeatInterval;
        this.maxRequestBodyBytes = builder.maxRequestBodyBytes;
    }

    public static A2aJdkHttpHandler of(A2aTaskRunner runner) {
        return builder(runner).build();
    }

    public static Builder builder(A2aTaskRunner runner) {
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

        if (WELL_KNOWN_AGENT_CARD_PATH.equals(relPath) || WELL_KNOWN_LEGACY_AGENT_CARD_PATH.equals(relPath)) {
            if (!"GET".equals(method)) {
                sendMethodNotAllowed(exchange, method, "GET, OPTIONS");
                return;
            }
            handleAgentCard(exchange);
            return;
        }

        if (isRpcRoute(relPath)) {
            if (!"POST".equals(method)) {
                sendMethodNotAllowed(exchange, method, "POST, OPTIONS");
                return;
            }
            handleRpc(exchange);
            return;
        }

        exchange.getResponseHeaders().set("Connection", "close");
        sendJson(exchange, 404, Map.of("error", "Not Found: " + relPath));
    }

    private void handleAgentCard(HttpExchange exchange) throws IOException {
        if (!publicAgentCard) {
            AuthOutcome auth = authenticate(exchange);
            if (!auth.authenticated()) {
                return;
            }
        }
        sendJsonObject(exchange, 200, runner.agentCard());
    }

    private void handleRpc(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        String body = readRequestBodyUtf8(exchange);
        if (body == null) {
            return;
        }

        final A2aJsonRpcRequest request;
        try {
            request = A2aJsonRpcCodec.parseRequest(body);
        } catch (A2aException ex) {
            sendRawJson(exchange, 200, A2aJsonRpcCodec.writeErrorResponse(NullNode.getInstance(), ex.toJsonRpcError()));
            return;
        }

        String rpcMethod = request.method();
        if (A2aJsonRpcCodec.METHOD_MESSAGE_SEND.equals(rpcMethod)) {
            handleMessageSend(exchange, request, auth.principal());
        } else if (A2aJsonRpcCodec.METHOD_MESSAGE_STREAM.equals(rpcMethod)) {
            handleMessageStream(exchange, request, auth.principal());
        } else if (A2aJsonRpcCodec.METHOD_TASKS_GET.equals(rpcMethod)) {
            handleTasksGet(exchange, request, auth.principal());
        } else if (A2aJsonRpcCodec.METHOD_TASKS_CANCEL.equals(rpcMethod)) {
            handleTasksCancel(exchange, request, auth.principal());
        } else {
            sendRawJson(exchange, 200, A2aJsonRpcCodec.writeErrorResponse(
                    request.id(), A2aJsonRpcError.methodNotFound(rpcMethod)));
        }
    }

    private void handleMessageSend(HttpExchange exchange, A2aJsonRpcRequest request, Principal principal) throws IOException {
        final A2aSendParams params;
        final RunOptions runOptions;
        try {
            params = parseSendParams(request.params());
            runOptions = resolveRunOptions(exchange, params, principal);
        } catch (SessionAccessDeniedException ex) {
            sendRpcError(exchange, 403, request.id(), A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Forbidden")));
            return;
        } catch (A2aAuthException ex) {
            sendRpcError(exchange, ex.statusCode(), request.id(),
                    A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Unauthorized")));
            return;
        } catch (A2aException ex) {
            sendRpcError(exchange, 200, request.id(), ex.toJsonRpcError());
            return;
        }

        try {
            A2aTask task = runner.sendMessage(params, principal, runOptions, AbortSignal.none());
            sendRawJson(exchange, 200, A2aJsonRpcCodec.writeSuccessResponse(request.id(), task));
        } catch (SessionAccessDeniedException ex) {
            sendRpcError(exchange, 403, request.id(), A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Forbidden")));
        } catch (A2aException ex) {
            sendRpcError(exchange, 200, request.id(), ex.toJsonRpcError());
        } catch (Exception ex) {
            log.debug("A2A message/send failed: {}", ex.getMessage(), ex);
            sendRpcError(exchange, 200, request.id(), A2aJsonRpcError.internalError(messageOrDefault(ex, "Internal error")));
        }
    }

    private void handleMessageStream(HttpExchange exchange, A2aJsonRpcRequest request, Principal principal) throws IOException {
        if (runner.agentCard().capabilities() != null && !runner.agentCard().capabilities().streaming()) {
            sendRpcError(exchange, 200, request.id(),
                    A2aJsonRpcError.unsupportedOperation("Streaming is disabled on agent '" + runner.agentCard().name() + "'"));
            return;
        }
        final A2aSendParams params;
        final RunOptions runOptions;
        try {
            params = parseSendParams(request.params());
            runOptions = resolveRunOptions(exchange, params, principal);
        } catch (SessionAccessDeniedException ex) {
            sendRpcError(exchange, 403, request.id(), A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Forbidden")));
            return;
        } catch (A2aAuthException ex) {
            sendRpcError(exchange, ex.statusCode(), request.id(),
                    A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Unauthorized")));
            return;
        } catch (A2aException ex) {
            sendRpcError(exchange, 200, request.id(), ex.toJsonRpcError());
            return;
        }

        SseSession sse = new SseSession(exchange, request.id());
        try (AbortSignal.Controller controller = AbortSignal.create()) {
            sse.startHeartbeat(controller);
            try {
                runner.streamMessage(params, principal, runOptions, controller.signal(), event -> sse.sendEvent(controller, event));
            } catch (SessionAccessDeniedException ex) {
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendRpcError(exchange, 403, request.id(),
                            A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Forbidden")));
                    return;
                }
                sse.sendError(controller, A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Forbidden")));
            } catch (A2aException ex) {
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendRpcError(exchange, 200, request.id(), ex.toJsonRpcError());
                    return;
                }
                sse.sendError(controller, ex.toJsonRpcError());
            } catch (Exception ex) {
                log.debug("A2A message/stream failed: {}", ex.getMessage(), ex);
                A2aJsonRpcError rpcErr = A2aJsonRpcError.internalError(messageOrDefault(ex, "Internal error"));
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendRpcError(exchange, 200, request.id(), rpcErr);
                    return;
                }
                sse.sendError(controller, rpcErr);
            } finally {
                sse.markCompleted();
            }
        } finally {
            sse.close();
        }
    }

    private void handleTasksGet(HttpExchange exchange, A2aJsonRpcRequest request, Principal principal) throws IOException {
        JsonNode paramsNode = request.params();
        if (paramsNode == null || !paramsNode.isObject()) {
            sendRpcError(exchange, 200, request.id(), A2aJsonRpcError.invalidParams("Field 'params' is required"));
            return;
        }
        String taskId = textOrNull(paramsNode, "id");
        if (taskId == null || taskId.isBlank()) {
            sendRpcError(exchange, 200, request.id(), A2aJsonRpcError.invalidParams("Field 'id' is required"));
            return;
        }
        Integer historyLength = null;
        if (paramsNode.has("historyLength") && !paramsNode.get("historyLength").isNull()) {
            if (!paramsNode.get("historyLength").isIntegralNumber()) {
                sendRpcError(exchange, 200, request.id(),
                        A2aJsonRpcError.invalidParams("Field 'historyLength' must be an integer"));
                return;
            }
            historyLength = paramsNode.get("historyLength").asInt();
        }

        try {
            A2aTask task = runner.getTask(taskId, historyLength, principal);
            sendRawJson(exchange, 200, A2aJsonRpcCodec.writeSuccessResponse(request.id(), task));
        } catch (SessionAccessDeniedException ex) {
            sendRpcError(exchange, 403, request.id(), A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Forbidden")));
        } catch (A2aException ex) {
            sendRpcError(exchange, 200, request.id(), ex.toJsonRpcError());
        }
    }

    private void handleTasksCancel(HttpExchange exchange, A2aJsonRpcRequest request, Principal principal) throws IOException {
        JsonNode paramsNode = request.params();
        if (paramsNode == null || !paramsNode.isObject()) {
            sendRpcError(exchange, 200, request.id(), A2aJsonRpcError.invalidParams("Field 'params' is required"));
            return;
        }
        String taskId = textOrNull(paramsNode, "id");
        if (taskId == null || taskId.isBlank()) {
            sendRpcError(exchange, 200, request.id(), A2aJsonRpcError.invalidParams("Field 'id' is required"));
            return;
        }
        String reason = textOrNull(paramsNode, "reason");
        if ((reason == null || reason.isBlank()) && paramsNode.has("metadata") && paramsNode.get("metadata").isObject()) {
            reason = textOrNull(paramsNode.get("metadata"), "reason");
        }

        try {
            A2aTask task = runner.cancelTask(taskId, principal, reason);
            sendRawJson(exchange, 200, A2aJsonRpcCodec.writeSuccessResponse(request.id(), task));
        } catch (SessionAccessDeniedException ex) {
            sendRpcError(exchange, 403, request.id(), A2aJsonRpcError.of(-32000, messageOrDefault(ex, "Forbidden")));
        } catch (A2aException ex) {
            sendRpcError(exchange, 200, request.id(), ex.toJsonRpcError());
        }
    }

    private A2aSendParams parseSendParams(JsonNode paramsNode) {
        if (paramsNode == null || !paramsNode.isObject()) {
            throw A2aException.invalidParams("Field 'params' must be a JSON object");
        }
        if (!paramsNode.has("message") || !paramsNode.get("message").isObject()) {
            throw A2aException.invalidParams("Field 'params.message' is required");
        }
        return A2aJsonRpcCodec.treeToValue(paramsNode, A2aSendParams.class);
    }

    private RunOptions resolveRunOptions(HttpExchange exchange, A2aSendParams params, Principal principal) {
        if (runOptionsResolver == null) {
            return RunOptions.empty();
        }
        RunOptions resolved = runOptionsResolver.resolve(exchange, params, principal);
        return resolved != null ? resolved : RunOptions.empty();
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
        } catch (A2aAuthException ex) {
            exchange.getResponseHeaders().set("Connection", "close");
            sendJson(exchange, ex.statusCode(), Map.of("error", messageOrDefault(ex, "Unauthorized")));
            return new AuthOutcome(false, null);
        }
    }

    private final class SseSession {
        private final HttpExchange exchange;
        private final JsonNode requestId;
        private final ReentrantLock writeLock = new ReentrantLock();
        private final AtomicBoolean headersSent = new AtomicBoolean(false);
        private final AtomicBoolean streamBroken = new AtomicBoolean(false);
        private final AtomicBoolean completed = new AtomicBoolean(false);
        private final AtomicReference<ScheduledFuture<?>> heartbeatFutureRef = new AtomicReference<>();
        private final AtomicReference<OutputStream> outRef = new AtomicReference<>();

        SseSession(HttpExchange exchange, JsonNode requestId) {
            this.exchange = exchange;
            this.requestId = requestId;
        }

        boolean headersSent() {
            return headersSent.get();
        }

        void sendEvent(AbortSignal.Controller controller, A2aStreamEvent event) {
            if (streamBroken.get()) {
                return;
            }
            byte[] bytes = A2aJsonRpcCodec.encodeSseFrame(requestId, event).getBytes(StandardCharsets.UTF_8);
            writeFrame(controller, bytes);
        }

        void sendError(AbortSignal.Controller controller, A2aJsonRpcError error) {
            if (streamBroken.get()) {
                return;
            }
            byte[] bytes = A2aJsonRpcCodec.encodeSseErrorFrame(requestId, error).getBytes(StandardCharsets.UTF_8);
            writeFrame(controller, bytes);
        }

        private void writeFrame(AbortSignal.Controller controller, byte[] bytes) {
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
                handleWriteFailure(controller, ioe);
            } finally {
                writeLock.unlock();
            }
        }

        void startHeartbeat(AbortSignal.Controller controller) {
            if (heartbeatInterval == null || heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
                return;
            }
            long intervalNanos = heartbeatInterval.toNanos();
            ScheduledFuture<?> future = HEARTBEAT_SCHEDULER.scheduleAtFixedRate(() -> {
                if (streamBroken.get() || completed.get()) {
                    cancelHeartbeat();
                    return;
                }
                if (!writeLock.tryLock()) {
                    return;
                }
                try {
                    if (streamBroken.get() || completed.get()) {
                        cancelHeartbeat();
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
                    handleWriteFailure(controller, ioe);
                } finally {
                    writeLock.unlock();
                }
            }, intervalNanos, intervalNanos, TimeUnit.NANOSECONDS);
            heartbeatFutureRef.set(future);
            if (streamBroken.get() || completed.get()) {
                cancelHeartbeat();
            }
        }

        void cancelHeartbeat() {
            ScheduledFuture<?> future = heartbeatFutureRef.getAndSet(null);
            if (future != null) {
                future.cancel(false);
            }
        }

        void handleWriteFailure(AbortSignal.Controller controller, IOException ioe) {
            streamBroken.set(true);
            cancelHeartbeat();
            controller.abort("A2A SSE client disconnected: " + ioe.getMessage());
        }

        void markCompleted() {
            writeLock.lock();
            try {
                completed.set(true);
                cancelHeartbeat();
            } finally {
                writeLock.unlock();
            }
        }

        void close() {
            OutputStream out = outRef.get();
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                    // Client may have already closed the socket.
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

    private void sendMethodNotAllowed(HttpExchange exchange, String method, String allow) throws IOException {
        exchange.getResponseHeaders().set("Allow", allow);
        exchange.getResponseHeaders().set("Connection", "close");
        sendJson(exchange, 405, Map.of("error", "Method Not Allowed: " + method));
    }

    private void sendRpcError(HttpExchange exchange, int httpStatus, JsonNode id, A2aJsonRpcError error) throws IOException {
        sendRawJson(exchange, httpStatus, A2aJsonRpcCodec.writeErrorResponse(id, error));
    }

    private void sendJson(HttpExchange exchange, int status, Map<String, Object> payload) throws IOException {
        sendJsonObject(exchange, status, payload);
    }

    private void sendJsonObject(HttpExchange exchange, int status, Object payload) throws IOException {
        sendRawJson(exchange, status, A2aJsonRpcCodec.toJson(payload));
    }

    private void sendRawJson(HttpExchange exchange, int status, String json) throws IOException {
        applyCorsHeaders(exchange.getResponseHeaders());
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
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
        headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        headers.set("Access-Control-Allow-Headers", corsAllowHeaders);
    }

    private boolean isRpcRoute(String relPath) {
        if ("".equals(relPath) || "/".equals(relPath)) {
            return true;
        }
        return rpcPath.equals(relPath) || (rpcPath + "/").equals(relPath);
    }

    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return DEFAULT_RPC_PATH;
        }
        String trimmed = path.trim();
        if (!trimmed.startsWith("/")) {
            trimmed = "/" + trimmed;
        }
        while (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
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

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }

    private static String messageOrDefault(Throwable ex, String fallback) {
        String msg = ex.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : fallback;
    }

    public static final class Builder {
        private final A2aTaskRunner runner;
        private String rpcPath = DEFAULT_RPC_PATH;
        private boolean publicAgentCard = true;
        private A2aHttpPrincipalResolver httpPrincipalResolver;
        private A2aRunOptionsResolver runOptionsResolver;
        private String corsAllowOrigin = "*";
        private String corsAllowHeaders = "Content-Type, Authorization, Accept, traceparent, tracestate";
        private Duration heartbeatInterval = Duration.ofSeconds(15);
        private int maxRequestBodyBytes = DEFAULT_MAX_REQUEST_BODY_BYTES;

        private Builder(A2aTaskRunner runner) {
            this.runner = Objects.requireNonNull(runner, "runner");
        }

        public Builder rpcPath(String rpcPath) {
            this.rpcPath = rpcPath;
            return this;
        }

        public Builder publicAgentCard(boolean publicAgentCard) {
            this.publicAgentCard = publicAgentCard;
            return this;
        }

        public Builder principalResolver(A2aHttpPrincipalResolver httpPrincipalResolver) {
            this.httpPrincipalResolver = httpPrincipalResolver;
            return this;
        }

        public Builder runOptionsResolver(A2aRunOptionsResolver runOptionsResolver) {
            this.runOptionsResolver = runOptionsResolver;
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

        public Builder heartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
            return this;
        }

        public Builder maxRequestBodyBytes(int maxRequestBodyBytes) {
            if (maxRequestBodyBytes <= 0) {
                throw new IllegalArgumentException("maxRequestBodyBytes must be positive: " + maxRequestBodyBytes);
            }
            this.maxRequestBodyBytes = maxRequestBodyBytes;
            return this;
        }

        public A2aJdkHttpHandler build() {
            return new A2aJdkHttpHandler(this);
        }
    }
}
