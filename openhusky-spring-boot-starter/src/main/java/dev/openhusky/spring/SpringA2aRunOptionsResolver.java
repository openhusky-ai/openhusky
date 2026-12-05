package dev.openhusky.spring;

import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.tool.Principal;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Servlet-native SPI for resolving per-request {@link RunOptions} (such as BYOK model/client
 * bindings, per-tenant permission policies, or per-run budgets) in {@link OpenHuskyA2aMvcController}.
 */
@FunctionalInterface
public interface SpringA2aRunOptionsResolver {

    /**
     * Resolves per-run overrides for the incoming A2A servlet request.
     *
     * @param request the current HTTP servlet request
     * @param params the parsed {@link A2aSendParams}
     * @param principal the authenticated caller principal, or {@code null} when anonymous access is enabled
     * @return {@link RunOptions} for this run, or {@code null} / {@link RunOptions#empty()} for defaults
     */
    RunOptions resolve(HttpServletRequest request, A2aSendParams params, Principal principal);
}
