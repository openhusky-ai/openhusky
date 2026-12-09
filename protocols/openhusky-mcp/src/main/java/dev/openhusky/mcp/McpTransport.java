package dev.openhusky.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import dev.openhusky.ai.provider.AbortSignal;

import java.time.Duration;
import java.util.function.Consumer;

/**
 * Single internal transport SPI for MCP JSON-RPC 2.0 communication (stdio or Streamable HTTP).
 */
public interface McpTransport extends AutoCloseable {

    record Response(JsonNode result, JsonNode error) {
        public boolean isError() {
            return error != null && !error.isNull();
        }
    }

    /**
     * Starts underlying resources (e.g. spawns child process for stdio). Idempotent.
     */
    void start();

    /**
     * Sends a JSON-RPC 2.0 request and awaits its matching response, respecting {@code timeout} and {@code signal}.
     */
    Response sendRequest(long requestId,
                         String method,
                         JsonNode params,
                         Duration timeout,
                         AbortSignal signal,
                         Consumer<JsonNode> onNotification);

    /**
     * Context-aware overload carrying per-request {@link McpRequestContext} (principal and tool attributes).
     */
    default Response sendRequest(long requestId,
                                 String method,
                                 JsonNode params,
                                 Duration timeout,
                                 AbortSignal signal,
                                 Consumer<JsonNode> onNotification,
                                 McpRequestContext requestContext) {
        return sendRequest(requestId, method, params, timeout, signal, onNotification);
    }

    /**
     * Sends a JSON-RPC 2.0 notification (no response expected).
     */
    void sendNotification(String method, JsonNode params);

    /**
     * Context-aware overload for sending a JSON-RPC 2.0 notification.
     */
    default void sendNotification(String method, JsonNode params, McpRequestContext requestContext) {
        sendNotification(method, params);
    }

    /**
     * Registers a handler for unsolicited server-to-client notifications (e.g. notifications/tools/list_changed).
     */
    void setNotificationHandler(Consumer<JsonNode> handler);

    /**
     * Updates the negotiated MCP protocol version (used by Streamable HTTP to populate MCP-Protocol-Version header).
     */
    default void setProtocolVersion(String protocolVersion) {}

    /**
     * Hook invoked when a Streamable HTTP transport receives HTTP 404 for a stale Mcp-Session-Id.
     * Allows McpClient to transparently re-run initialize() and retry once.
     */
    default void setSessionExpiredHandler(Runnable onSessionExpired) {}

    /**
     * Context-aware session expiry/cold-start hook carrying the triggering {@link McpRequestContext}.
     */
    default void setSessionExpiredHandler(Consumer<McpRequestContext> onSessionExpired) {
        if (onSessionExpired == null) {
            setSessionExpiredHandler((Runnable) null);
        } else {
            setSessionExpiredHandler(() -> onSessionExpired.accept(McpRequestContext.SYSTEM));
        }
    }

    @Override
    void close();
}
