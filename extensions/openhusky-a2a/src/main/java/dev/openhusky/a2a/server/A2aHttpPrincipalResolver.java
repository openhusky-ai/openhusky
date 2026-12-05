package dev.openhusky.a2a.server;

import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.core.tool.Principal;

/**
 * Server-side HTTP authentication SPI resolving a verified {@link Principal} from an
 * incoming {@link HttpExchange} before dispatching an A2A route.
 */
@FunctionalInterface
public interface A2aHttpPrincipalResolver {

    /**
     * Authenticates the request and returns the verified {@link Principal}, or throws
     * {@link A2aAuthException} when credentials are missing or rejected. Returning {@code null}
     * is treated fail-closed as HTTP 401 Unauthorized.
     */
    Principal resolve(HttpExchange exchange);
}
