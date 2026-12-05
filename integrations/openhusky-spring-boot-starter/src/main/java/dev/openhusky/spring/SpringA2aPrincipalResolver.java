package dev.openhusky.spring;

import dev.openhusky.a2a.server.A2aAuthException;
import dev.openhusky.core.tool.Principal;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Servlet-native authentication/authorization SPI for the Spring MVC A2A endpoints.
 *
 * <p>Returning {@code null} is treated fail-closed as HTTP {@code 401 Unauthorized}.
 * Throwing {@link A2aAuthException#unauthorized(String)} or
 * {@link A2aAuthException#forbidden(String)} maps to HTTP {@code 401} or {@code 403}.</p>
 */
@FunctionalInterface
public interface SpringA2aPrincipalResolver {

    /**
     * Resolves and authenticates the caller {@link Principal} from the incoming servlet request.
     *
     * @param request the current HTTP servlet request
     * @return the authenticated principal, or {@code null} to reject with {@code 401 Unauthorized}
     * @throws A2aAuthException when authentication or authorization fails
     */
    Principal resolve(HttpServletRequest request) throws A2aAuthException;
}
