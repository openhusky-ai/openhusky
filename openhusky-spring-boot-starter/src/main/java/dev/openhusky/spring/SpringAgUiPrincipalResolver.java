package dev.openhusky.spring;

import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.core.tool.Principal;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Servlet-native authentication/authorization SPI for the Spring MVC AG-UI endpoints.
 *
 * <p>Returning {@code null} is treated fail-closed as HTTP {@code 401 Unauthorized}.
 * Throwing {@link AgUiAuthException#unauthorized(String)} or
 * {@link AgUiAuthException#forbidden(String)} maps to HTTP {@code 401} or {@code 403}.</p>
 */
@FunctionalInterface
public interface SpringAgUiPrincipalResolver {

    /**
     * Resolves and authenticates the caller {@link Principal} from the incoming servlet request.
     *
     * @param request the current HTTP servlet request
     * @return the authenticated principal, or {@code null} to reject with {@code 401 Unauthorized}
     * @throws AgUiAuthException when authentication or authorization fails
     */
    Principal resolve(HttpServletRequest request) throws AgUiAuthException;
}
