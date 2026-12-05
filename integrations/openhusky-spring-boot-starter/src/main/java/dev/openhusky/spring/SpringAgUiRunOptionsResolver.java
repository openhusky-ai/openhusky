package dev.openhusky.spring;

import dev.openhusky.agui.AgUiRunInput;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.tool.Principal;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Servlet-native SPI for resolving per-request {@link RunOptions} (such as BYOK model/client
 * bindings, per-tenant permission policies, or per-run budgets) in {@link OpenHuskyAgUiMvcController}.
 */
@FunctionalInterface
public interface SpringAgUiRunOptionsResolver {

    /**
     * Resolves per-run overrides for the incoming AG-UI servlet request.
     *
     * @param request the current HTTP servlet request
     * @param input the parsed {@link AgUiRunInput}
     * @param principal the authenticated caller principal, or {@code null} when anonymous access is enabled
     * @return {@link RunOptions} for this run, or {@code null} / {@link RunOptions#empty()} for defaults
     */
    RunOptions resolve(HttpServletRequest request, AgUiRunInput input, Principal principal);
}
