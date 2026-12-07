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
    public static final String WELL_KNOWN_AGENT_CARD_PATH = A2aRpcProtocol.WELL_KNOWN_AGENT_CARD_PATH;
    public static final String WELL_KNOWN_LEGACY_AGENT_CARD_PATH = A2aRpcProtocol.WELL_KNOWN_LEGACY_AGENT_CARD_PATH;
    public static final String DEFAULT_RPC_PATH = A2aRpcProtocol.DEFAULT_RPC_PATH;

    private static final Logger log = LoggerFactory.getLogger(A2aJdkHttpHandler.class);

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
        this.rpcPath = A2aRpcProtocol.normalizePath(builder.rpcPath);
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
            request = A2aRpcProtocol.parseRequest(body);
        } catch (A2aException ex) {
            sendRpcError(exchange, 200, NullNode.getInstance(), ex.toJsonRpcError());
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
            sendRpcError(exchange, 200, request.id(), A2aJsonRpcError.methodNotFound(rpcMethod));
        }
    }

    private void handleMessageSend(HttpExchange exchange, A2aJsonRpcRequest request, Principal principal) throws IOException {
        try {
            A2aSendParams params = A2aRpcProtocol.parseSendParams(request.params());
            RunOptions runOptions = resolveRunOptions(exchange, params, principal);
            A2aTask task = runner.sendMessage(params, principal, runOptions, AbortSignal.none());
            sendRawJson(exchange, 200, A2aJsonRpcCodec.writeSuccessResponse(request.id(), task));
        } catch (Exception ex) {
            logUnexpectedRpcFailure(A2aJsonRpcCodec.METHOD_MESSAGE_SEND, ex);
            sendMappedRpcError(exchange, request.id(), ex);
        }
    }

    private void handleMessageStream(HttpExchange exchange, A2aJsonRpcRequest request, Principal principal) throws IOException {
        final A2aSendParams params;
        final RunOptions runOptions;
        try {
            A2aRpcProtocol.requireStreamingEnabled(runner.agentCard());
            params = A2aRpcProtocol.parseSendParams(request.params());
            runOptions = resolveRunOptions(exchange, params, principal);
        } catch (Exception ex) {
            logUnexpectedRpcFailure(A2aJsonRpcCodec.METHOD_MESSAGE_STREAM, ex);
            sendMappedRpcError(exchange, request.id(), ex);
            return;
        }

        A2aJdkSseSession sse = new A2aJdkSseSession(exchange, request.id(), heartbeatInterval, this::applyCorsHeaders);
        try (AbortSignal.Controller controller = AbortSignal.create()) {
            sse.startHeartbeat(controller);
            try {
                runner.streamMessage(params, principal, runOptions, controller.signal(), event -> sse.sendEvent(controller, event));
            } catch (Exception ex) {
                logUnexpectedRpcFailure(A2aJsonRpcCodec.METHOD_MESSAGE_STREAM, ex);
                A2aRpcProtocol.RpcErrorResponse mapped = A2aRpcProtocol.mapException(ex);
                if (!sse.headersSent()) {
                    sse.markCompleted();
                    sendRpcError(exchange, mapped.httpStatus(), request.id(), mapped.error());
                    return;
                }
                sse.sendError(controller, mapped.error());
            } finally {
                sse.markCompleted();
            }
        } finally {
            sse.close();
        }
    }

    private void handleTasksGet(HttpExchange exchange, A2aJsonRpcRequest request, Principal principal) throws IOException {
        try {
            A2aRpcProtocol.TasksGetParams params = A2aRpcProtocol.parseTasksGetParams(request.params());
            A2aTask task = runner.getTask(params.taskId(), params.historyLength(), principal);
            sendRawJson(exchange, 200, A2aJsonRpcCodec.writeSuccessResponse(request.id(), task));
        } catch (Exception ex) {
            logUnexpectedRpcFailure(A2aJsonRpcCodec.METHOD_TASKS_GET, ex);
            sendMappedRpcError(exchange, request.id(), ex);
        }
    }

    private void handleTasksCancel(HttpExchange exchange, A2aJsonRpcRequest request, Principal principal) throws IOException {
        try {
            A2aRpcProtocol.TasksCancelParams params = A2aRpcProtocol.parseTasksCancelParams(request.params());
            A2aTask task = runner.cancelTask(params.taskId(), principal, params.reason());
            sendRawJson(exchange, 200, A2aJsonRpcCodec.writeSuccessResponse(request.id(), task));
        } catch (Exception ex) {
            logUnexpectedRpcFailure(A2aJsonRpcCodec.METHOD_TASKS_CANCEL, ex);
            sendMappedRpcError(exchange, request.id(), ex);
        }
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
            sendJson(exchange, ex.statusCode(), Map.of("error", A2aRpcProtocol.messageOrDefault(ex, "Unauthorized")));
            return new AuthOutcome(false, null);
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

    private void sendMethodNotAllowed(HttpExchange exchange, String method, String allow) throws IOException {
        exchange.getResponseHeaders().set("Allow", allow);
        exchange.getResponseHeaders().set("Connection", "close");
        sendJson(exchange, 405, Map.of("error", "Method Not Allowed: " + method));
    }

    private void sendMappedRpcError(HttpExchange exchange, JsonNode id, Throwable ex) throws IOException {
        A2aRpcProtocol.RpcErrorResponse mapped = A2aRpcProtocol.mapException(ex);
        sendRpcError(exchange, mapped.httpStatus(), id, mapped.error());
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

    private static void logUnexpectedRpcFailure(String rpcMethod, Throwable ex) {
        if (!(ex instanceof SessionAccessDeniedException)
                && !(ex instanceof A2aAuthException)
                && !(ex instanceof A2aException)
                && !(ex instanceof IllegalArgumentException)) {
            log.debug("A2A {} failed: {}", rpcMethod, ex.getMessage(), ex);
        }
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
