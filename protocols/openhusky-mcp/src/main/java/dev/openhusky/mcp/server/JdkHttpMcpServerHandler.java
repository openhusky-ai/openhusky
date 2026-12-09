package dev.openhusky.mcp.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.mcp.McpProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Pure-JDK {@link HttpHandler} implementing the MCP Streamable HTTP (2025-11-25) transport:
 * <ul>
 *   <li>{@code POST /mcp} with fast-path {@code application/json} and lazy {@code text/event-stream}
 *       SSE upgrade when {@code notifications/progress} fires</li>
 *   <li>{@code 202 Accepted} for JSON-RPC notifications</li>
 *   <li>{@code DELETE /mcp} for stateful session termination ({@code 405} in stateless mode)</li>
 *   <li>{@code 405 Method Not Allowed} on {@code GET}</li>
 *   <li>DNS-rebinding {@code Origin} guard, {@code 413} body ceiling, and {@link McpHttpPrincipalResolver}</li>
 * </ul>
 */
public final class JdkHttpMcpServerHandler implements HttpHandler {

    public static final String DEFAULT_ENDPOINT_PATH = "/mcp";
    public static final int DEFAULT_MAX_REQUEST_BODY_BYTES = 4 * 1024 * 1024;
    private static final String DEFAULT_CORS_ALLOW_HEADERS =
            "Content-Type, Authorization, Accept, Mcp-Session-Id, MCP-Protocol-Version";

    private static final Logger log = LoggerFactory.getLogger(JdkHttpMcpServerHandler.class);

    private final McpServer server;
    private final String endpointPath;
    private final McpHttpPrincipalResolver principalResolver;
    private final int maxRequestBodyBytes;
    private final boolean validateOrigin;
    private final Set<String> allowedOrigins;
    private final String corsAllowOrigin;
    private final String corsAllowHeaders;
    private final Duration heartbeatInterval;

    private JdkHttpMcpServerHandler(Builder builder) {
        this.server = Objects.requireNonNull(builder.server, "server");
        this.endpointPath = normalizePath(builder.endpointPath);
        this.principalResolver = builder.principalResolver;
        this.maxRequestBodyBytes = builder.maxRequestBodyBytes;
        this.validateOrigin = builder.validateOrigin;
        this.allowedOrigins = builder.allowedOrigins.isEmpty()
                ? Set.of()
                : Collections.unmodifiableSet(new LinkedHashSet<>(builder.allowedOrigins));
        this.corsAllowOrigin = builder.corsAllowOrigin;
        this.corsAllowHeaders = builder.corsAllowHeaders;
        this.heartbeatInterval = builder.heartbeatInterval;
    }

    public static JdkHttpMcpServerHandler of(McpServer server) {
        return builder(server).build();
    }

    public static Builder builder(McpServer server) {
        return new Builder(server);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String relPath = relativePath(exchange);
        if (!isEndpointRoute(relPath)) {
            exchange.getResponseHeaders().set("Connection", "close");
            sendJsonError(exchange, 404, "Not Found: " + relPath);
            return;
        }

        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        if ("OPTIONS".equals(method)) {
            if (!checkOrigin(exchange)) {
                return;
            }
            applyCorsHeaders(exchange.getResponseHeaders());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }

        if (!checkOrigin(exchange)) {
            return;
        }

        if ("GET".equals(method)) {
            sendMethodNotAllowed(exchange, method, allowHeader());
            return;
        }

        if ("DELETE".equals(method)) {
            handleDelete(exchange);
            return;
        }

        if ("POST".equals(method)) {
            handlePost(exchange);
            return;
        }

        sendMethodNotAllowed(exchange, method, allowHeader());
    }

    private void handleDelete(HttpExchange exchange) throws IOException {
        if (server.isStateless()) {
            sendMethodNotAllowed(exchange, "DELETE", allowHeader());
            return;
        }
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }
        String sessionId = exchange.getRequestHeaders().getFirst(McpProtocol.HEADER_SESSION_ID);
        if (sessionId == null || sessionId.isBlank()) {
            sendJsonError(exchange, 400, "Missing Mcp-Session-Id header");
            return;
        }
        McpServerSessionRegistry registry = server.sessionRegistry();
        McpServerSessionRegistry.TerminateStatus status =
                registry.terminate(sessionId.trim(), McpServer.tenantScopeKey(auth.principal()));
        if (status == McpServerSessionRegistry.TerminateStatus.FORBIDDEN) {
            sendJsonError(exchange, 403, "Forbidden: Mcp-Session-Id belongs to another principal");
            return;
        }
        if (status == McpServerSessionRegistry.TerminateStatus.NOT_FOUND) {
            sendJsonError(exchange, 404, "Unknown or expired Mcp-Session-Id");
            return;
        }
        server.cancelScopeRequests(sessionId.trim());
        applyCorsHeaders(exchange.getResponseHeaders());
        exchange.sendResponseHeaders(204, -1);
        exchange.close();
    }

    private void handlePost(HttpExchange exchange) throws IOException {
        AuthOutcome auth = authenticate(exchange);
        if (!auth.authenticated()) {
            return;
        }

        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).contains("application/json")) {
            sendJsonError(exchange, 415, "Unsupported Media Type: Content-Type must be application/json");
            return;
        }

        String acceptHeader = exchange.getRequestHeaders().getFirst("Accept");
        if (!isAcceptHeaderValid(acceptHeader)) {
            sendJsonError(exchange, 406, "Not Acceptable: Accept must allow application/json or text/event-stream");
            return;
        }
        boolean clientAcceptsSse = acceptsEventStream(acceptHeader);

        String body = readRequestBodyUtf8(exchange);
        if (body == null) {
            return;
        }

        final JsonNode msgNode;
        try {
            msgNode = McpProtocol.mapper().readTree(body);
        } catch (JsonProcessingException ex) {
            sendRawJson(exchange, 400,
                    McpProtocol.responseError(NullNode.getInstance(), McpProtocol.JSONRPC_PARSE_ERROR, "Parse error"),
                    null, null);
            return;
        }

        if (msgNode == null || !msgNode.isObject()) {
            sendRawJson(exchange, 400,
                    McpProtocol.responseError(NullNode.getInstance(), McpProtocol.JSONRPC_INVALID_REQUEST,
                            "JSON-RPC payload must be a single JSON object"),
                    null, null);
            return;
        }

        String rpcMethod = msgNode.path("method").asText("");
        String incomingSessionId = trimToNull(exchange.getRequestHeaders().getFirst(McpProtocol.HEADER_SESSION_ID));
        String sessionProtocolVersion = trimToNull(exchange.getRequestHeaders().getFirst(McpProtocol.HEADER_PROTOCOL_VERSION));

        if (!server.isStateless() && !"initialize".equals(rpcMethod)) {
            if (incomingSessionId == null) {
                sendJsonError(exchange, 400, "Missing Mcp-Session-Id header");
                return;
            }
            McpServerSessionRegistry.LookupResult lookup = server.sessionRegistry().lookupAndTouch(
                    incomingSessionId, McpServer.tenantScopeKey(auth.principal()));
            if (lookup.status() == McpServerSessionRegistry.LookupStatus.NOT_FOUND) {
                sendJsonError(exchange, 404, "Unknown or expired Mcp-Session-Id");
                return;
            }
            if (lookup.status() == McpServerSessionRegistry.LookupStatus.FORBIDDEN) {
                sendJsonError(exchange, 403, "Forbidden: Mcp-Session-Id belongs to another principal");
                return;
            }
            if (lookup.record().protocolVersion() != null) {
                sessionProtocolVersion = lookup.record().protocolVersion();
            }
        }

        JsonNode idNode = msgNode.get("id");
        boolean isNotification = idNode == null || idNode.isNull() || idNode.isMissingNode();
        String cancellationScope = (!server.isStateless() && incomingSessionId != null)
                ? incomingSessionId
                : McpServer.tenantScopeKey(auth.principal());

        if (isNotification) {
            McpServer.DispatchContext ctx = new McpServer.DispatchContext(
                    incomingSessionId != null ? incomingSessionId : "",
                    cancellationScope,
                    auth.principal(),
                    AbortSignal.none(),
                    null,
                    Map.of()
            );
            server.dispatch(msgNode, ctx);
            applyCorsHeaders(exchange.getResponseHeaders());
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
            return;
        }

        String effectiveHeaderProtocol = sessionProtocolVersion != null
                ? sessionProtocolVersion
                : McpProtocol.LATEST_PROTOCOL_VERSION;
        McpJdkSseSession sse = new McpJdkSseSession(
                exchange,
                heartbeatInterval,
                this::applyCorsHeaders,
                effectiveHeaderProtocol,
                server.isStateless() ? null : incomingSessionId
        );

        try (AbortSignal.Controller transportController = AbortSignal.create()) {
            sse.startHeartbeat(transportController);
            Consumer<ObjectNode> notificationSink = clientAcceptsSse
                    ? notif -> sse.sendMessage(transportController, notif)
                    : null;

            McpServer.DispatchContext ctx = new McpServer.DispatchContext(
                    incomingSessionId != null ? incomingSessionId : "",
                    cancellationScope,
                    auth.principal(),
                    transportController.signal(),
                    notificationSink,
                    Map.of()
            );

            McpServer.DispatchResult dispatchResult = server.dispatch(msgNode, ctx);
            ObjectNode responseNode = dispatchResult.response();
            String responseSessionId = (!server.isStateless())
                    ? (dispatchResult.createdSessionId() != null ? dispatchResult.createdSessionId() : incomingSessionId)
                    : null;
            String responseProtocolVersion = dispatchResult.negotiatedProtocolVersion() != null
                    ? dispatchResult.negotiatedProtocolVersion()
                    : effectiveHeaderProtocol;

            if (sse.headersSent()) {
                if (responseNode != null) {
                    sse.sendMessage(transportController, responseNode);
                }
                sse.markCompleted();
                sse.close();
            } else {
                sse.markCompleted();
                sendRawJson(exchange, 200, responseNode, responseProtocolVersion, responseSessionId);
            }
        } catch (Exception ex) {
            log.debug("Unhandled MCP HTTP dispatch error: {}", ex.getMessage(), ex);
            sse.markCompleted();
            if (sse.headersSent()) {
                sse.close();
            } else {
                sendRawJson(exchange, 500,
                        McpProtocol.responseError(idNode, McpProtocol.JSONRPC_INTERNAL_ERROR, "Internal server error"),
                        effectiveHeaderProtocol,
                        server.isStateless() ? null : incomingSessionId);
            }
        }
    }

    private record AuthOutcome(boolean authenticated, Principal principal) {}

    private AuthOutcome authenticate(HttpExchange exchange) throws IOException {
        if (principalResolver == null) {
            return new AuthOutcome(true, Principal.anonymous());
        }
        try {
            Principal resolved = principalResolver.resolve(exchange);
            if (resolved == null) {
                exchange.getResponseHeaders().set("Connection", "close");
                sendJsonError(exchange, 401, "Unauthorized");
                return new AuthOutcome(false, null);
            }
            return new AuthOutcome(true, resolved);
        } catch (McpHttpAuthException ex) {
            if (ex.wwwAuthenticate() != null && !ex.wwwAuthenticate().isBlank()) {
                exchange.getResponseHeaders().set("WWW-Authenticate", ex.wwwAuthenticate());
            }
            exchange.getResponseHeaders().set("Connection", "close");
            sendJsonError(exchange, ex.statusCode(),
                    (ex.getMessage() != null && !ex.getMessage().isBlank()) ? ex.getMessage() : "Unauthorized");
            return new AuthOutcome(false, null);
        }
    }

    private boolean checkOrigin(HttpExchange exchange) throws IOException {
        if (!validateOrigin) {
            return true;
        }
        String origin = trimToNull(exchange.getRequestHeaders().getFirst("Origin"));
        if (origin == null) {
            return true;
        }
        if (!allowedOrigins.isEmpty()) {
            if (allowedOrigins.contains(origin)) {
                return true;
            }
            exchange.getResponseHeaders().set("Connection", "close");
            sendJsonError(exchange, 403, "Forbidden: Origin not allowed");
            return false;
        }

        String originHost = extractUriHost(origin);
        if (originHost == null) {
            exchange.getResponseHeaders().set("Connection", "close");
            sendJsonError(exchange, 403, "Forbidden: Invalid Origin header");
            return false;
        }
        if (isLoopbackHostName(originHost)) {
            return true;
        }
        String hostHeader = trimToNull(exchange.getRequestHeaders().getFirst("Host"));
        String requestHost = extractHostHeaderHost(hostHeader);
        if (requestHost != null && requestHost.equalsIgnoreCase(originHost)) {
            return true;
        }
        exchange.getResponseHeaders().set("Connection", "close");
        sendJsonError(exchange, 403, "Forbidden: Cross-origin DNS rebinding rejected");
        return false;
    }

    private String readRequestBodyUtf8(HttpExchange exchange) throws IOException {
        String contentLengthHeader = exchange.getRequestHeaders().getFirst("Content-Length");
        if (contentLengthHeader != null) {
            try {
                long declared = Long.parseLong(contentLengthHeader.trim());
                if (declared > maxRequestBodyBytes) {
                    exchange.getResponseHeaders().set("Connection", "close");
                    sendJsonError(exchange, 413,
                            "Request body exceeds maximum size of " + maxRequestBodyBytes + " bytes");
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
            sendJsonError(exchange, 413,
                    "Request body exceeds maximum size of " + maxRequestBodyBytes + " bytes");
            return null;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private void sendMethodNotAllowed(HttpExchange exchange, String method, String allow) throws IOException {
        exchange.getResponseHeaders().set("Allow", allow);
        exchange.getResponseHeaders().set("Connection", "close");
        sendJsonError(exchange, 405, "Method Not Allowed: " + method);
    }

    private void sendJsonError(HttpExchange exchange, int status, String message) throws IOException {
        applyCorsHeaders(exchange.getResponseHeaders());
        ObjectNode body = McpProtocol.objectNode().put("error", message == null ? "Error" : message);
        byte[] bytes = McpProtocol.mapper().writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }

    private void sendRawJson(HttpExchange exchange,
                             int status,
                             ObjectNode jsonNode,
                             String protocolVersion,
                             String sessionId) throws IOException {
        Headers headers = exchange.getResponseHeaders();
        applyCorsHeaders(headers);
        headers.set("Content-Type", "application/json; charset=utf-8");
        if (protocolVersion != null && !protocolVersion.isBlank()) {
            headers.set(McpProtocol.HEADER_PROTOCOL_VERSION, protocolVersion);
        }
        if (sessionId != null && !sessionId.isBlank()) {
            headers.set(McpProtocol.HEADER_SESSION_ID, sessionId);
        }
        byte[] bytes = McpProtocol.mapper().writeValueAsBytes(jsonNode);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }

    private void applyCorsHeaders(Headers headers) {
        if (corsAllowOrigin != null && !corsAllowOrigin.isBlank()) {
            headers.set("Access-Control-Allow-Origin", corsAllowOrigin);
            headers.set("Access-Control-Allow-Methods", allowHeader());
            headers.set("Access-Control-Allow-Headers", corsAllowHeaders);
        }
    }

    private String allowHeader() {
        return server.isStateless() ? "POST, OPTIONS" : "POST, DELETE, OPTIONS";
    }

    private boolean isEndpointRoute(String relPath) {
        if ("".equals(relPath) || "/".equals(relPath)) {
            return true;
        }
        return endpointPath.equals(relPath) || (endpointPath + "/").equals(relPath);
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

    static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return DEFAULT_ENDPOINT_PATH;
        }
        String trimmed = path.trim();
        if (!trimmed.startsWith("/")) {
            trimmed = "/" + trimmed;
        }
        if (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static boolean isAcceptHeaderValid(String accept) {
        if (accept == null || accept.isBlank()) {
            return true;
        }
        String lower = accept.toLowerCase(Locale.ROOT);
        return lower.contains("application/json")
                || lower.contains("text/event-stream")
                || lower.contains("*/*")
                || lower.contains("application/*");
    }

    private static boolean acceptsEventStream(String accept) {
        if (accept == null || accept.isBlank()) {
            return false;
        }
        String lower = accept.toLowerCase(Locale.ROOT);
        return lower.contains("text/event-stream") || lower.contains("*/*");
    }

    private static String extractUriHost(String origin) {
        try {
            URI uri = URI.create(origin);
            return uri.getHost();
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String extractHostHeaderHost(String hostHeader) {
        if (hostHeader == null) {
            return null;
        }
        if (hostHeader.startsWith("[")) {
            int close = hostHeader.indexOf(']');
            return close > 0 ? hostHeader.substring(0, close + 1) : hostHeader;
        }
        int colon = hostHeader.indexOf(':');
        return colon >= 0 ? hostHeader.substring(0, colon) : hostHeader;
    }

    private static boolean isLoopbackHostName(String host) {
        return "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host)
                || "::1".equals(host)
                || "[::1]".equals(host);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public static final class Builder {
        private final McpServer server;
        private String endpointPath = DEFAULT_ENDPOINT_PATH;
        private McpHttpPrincipalResolver principalResolver;
        private int maxRequestBodyBytes = DEFAULT_MAX_REQUEST_BODY_BYTES;
        private boolean validateOrigin = true;
        private final Set<String> allowedOrigins = new LinkedHashSet<>();
        private String corsAllowOrigin;
        private String corsAllowHeaders = DEFAULT_CORS_ALLOW_HEADERS;
        private Duration heartbeatInterval = Duration.ofSeconds(15);

        private Builder(McpServer server) {
            this.server = Objects.requireNonNull(server, "server");
        }

        public Builder endpointPath(String endpointPath) {
            this.endpointPath = endpointPath;
            return this;
        }

        public Builder principalResolver(McpHttpPrincipalResolver resolver) {
            this.principalResolver = resolver;
            return this;
        }

        public Builder maxRequestBodyBytes(int maxBytes) {
            if (maxBytes <= 0) {
                throw new IllegalArgumentException("maxRequestBodyBytes must be positive: " + maxBytes);
            }
            this.maxRequestBodyBytes = maxBytes;
            return this;
        }

        public Builder validateOrigin(boolean validateOrigin) {
            this.validateOrigin = validateOrigin;
            return this;
        }

        public Builder allowedOrigins(Collection<String> origins) {
            this.allowedOrigins.clear();
            if (origins != null) {
                for (String origin : origins) {
                    if (origin != null && !origin.isBlank()) {
                        this.allowedOrigins.add(origin.trim());
                    }
                }
            }
            return this;
        }

        public Builder corsAllowOrigin(String corsAllowOrigin) {
            this.corsAllowOrigin = corsAllowOrigin;
            return this;
        }

        public Builder corsAllowHeaders(String corsAllowHeaders) {
            this.corsAllowHeaders = (corsAllowHeaders == null || corsAllowHeaders.isBlank())
                    ? DEFAULT_CORS_ALLOW_HEADERS
                    : corsAllowHeaders;
            return this;
        }

        public Builder heartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
            return this;
        }

        public JdkHttpMcpServerHandler build() {
            return new JdkHttpMcpServerHandler(this);
        }
    }
}
