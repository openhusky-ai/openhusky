package dev.openhusky.mcp;

import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Dynamic authorization header provider for HTTP-based MCP transports (e.g., OAuth 2.1 Bearer tokens
 * or multi-tenant per-request user credential forwarding).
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

    /**
     * Context-aware overload invoked by {@link StreamableHttpMcpTransport} with per-call
     * {@link dev.openhusky.core.tool.Principal} and {@code toolAttributes}.
     */
    default Map<String, String> authorizationHeaders(McpRequestContext context) {
        return authorizationHeaders();
    }

    /**
     * Context-aware HTTP 401 refresh hook.
     */
    default boolean onUnauthorized(McpRequestContext context,
                                   int statusCode,
                                   String wwwAuthenticateHeader,
                                   String failedAuthHeader) {
        return onUnauthorized(statusCode, wwwAuthenticateHeader, failedAuthHeader);
    }

    /**
     * Ergonomic factory for per-request multi-tenant header resolvers (e.g., forwarding user OAuth JWTs
     * extracted via {@link McpRequestContext#get(dev.openhusky.core.tool.ToolContextKey)}).
     */
    static McpAuthProvider perRequest(Function<McpRequestContext, Map<String, String>> headerResolver) {
        Objects.requireNonNull(headerResolver, "headerResolver");
        return new McpAuthProvider() {
            @Override
            public Map<String, String> authorizationHeaders() {
                Map<String, String> resolved = headerResolver.apply(McpRequestContext.SYSTEM);
                return resolved != null ? resolved : Map.of();
            }

            @Override
            public Map<String, String> authorizationHeaders(McpRequestContext context) {
                Map<String, String> resolved = headerResolver.apply(
                        context != null ? context : McpRequestContext.SYSTEM);
                return resolved != null ? resolved : Map.of();
            }
        };
    }
}
