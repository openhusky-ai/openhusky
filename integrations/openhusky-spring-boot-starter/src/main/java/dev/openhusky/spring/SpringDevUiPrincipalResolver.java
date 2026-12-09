package dev.openhusky.spring;

import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.core.tool.Principal;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Optional authentication SPI for {@link OpenHuskyDevUiMvcController}.
 * Returning {@code null} is treated fail-closed as HTTP 401 Unauthorized.
 */
@FunctionalInterface
public interface SpringDevUiPrincipalResolver {
    Principal resolve(HttpServletRequest request) throws AgUiAuthException;
}
