package dev.openhusky.mcp.server;

import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.core.tool.Principal;

/**
 * Pluggable authentication SPI for {@link JdkHttpMcpServerHandler} and {@link McpHttpServer}.
 *
 * <p>Returning {@code null} is treated Fail-Closed as HTTP {@code 401 Unauthorized}.
 * Implementations may throw {@link McpHttpAuthException} to customize the HTTP status code
 * ({@code 401}/{@code 403}) and optional {@code WWW-Authenticate} challenge header.</p>
 */
@FunctionalInterface
public interface McpHttpPrincipalResolver {

    Principal resolve(HttpExchange exchange);
}
