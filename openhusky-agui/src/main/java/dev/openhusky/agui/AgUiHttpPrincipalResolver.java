package dev.openhusky.agui;

import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.core.tool.Principal;

/**
 * Server-side HTTP authentication SPI resolving a verified {@link Principal} from an
 * incoming {@link HttpExchange} before dispatching any AG-UI route.
 */
@FunctionalInterface
public interface AgUiHttpPrincipalResolver {

    /**
     * Authenticates the request and returns the verified {@link Principal}, or throws
     * {@link AgUiAuthException} when credentials are missing or rejected. Returning {@code null}
     * is treated fail-closed as HTTP 401 Unauthorized.
     */
    Principal resolve(HttpExchange exchange);
}
