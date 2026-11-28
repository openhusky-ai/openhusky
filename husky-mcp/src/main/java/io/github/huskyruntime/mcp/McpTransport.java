package io.github.huskyruntime.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.huskyruntime.ai.provider.AbortSignal;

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
     * Sends a JSON-RPC 2.0 notification (no response expected).
     */
    void sendNotification(String method, JsonNode params);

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

    @Override
    void close();
}
