package dev.openhusky.mcp;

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
     * Invoked when the server responds with HTTP 401 Unauthorized for a request sent with
     * {@code failedAuthHeader} (the exact {@code Authorization} header value sent, or {@code null}
     * if none was sent).
     *
     * <p>Implementations should use {@code failedAuthHeader} together with locking/generation
     * checks so concurrent 401s for the same stale token trigger at most one credential refresh.</p>
     */
    default boolean onUnauthorized(int statusCode, String wwwAuthenticateHeader, String failedAuthHeader) {
        return false;
    }
}
