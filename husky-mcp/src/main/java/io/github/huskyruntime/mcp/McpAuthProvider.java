package io.github.huskyruntime.mcp;

import java.util.Map;

/**
 * Dynamic authorization header provider for HTTP-based MCP transports (e.g., OAuth 2.1 Bearer tokens).
 */
public interface McpAuthProvider {

    /**
     * Returns current authorization headers to merge onto outgoing HTTP requests.
     */
    Map<String, String> authorizationHeaders();

    /**
     * Invoked when the server responds with HTTP 401 Unauthorized.
     * Implementations may refresh credentials and return {@code true} to retry the request once.
     */
    default boolean onUnauthorized(int statusCode, String wwwAuthenticateHeader) {
        return false;
    }
}
