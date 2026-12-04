package dev.openhusky.agui;

import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.tool.Principal;

/**
 * SPI for resolving per-request {@link RunOptions} (such as BYOK model/client bindings,
 * per-tenant permission policies, or system prompts) in {@link AgUiJdkHttpHandler}.
 */
@FunctionalInterface
public interface AgUiRunOptionsResolver {

    /**
     * Resolves per-run overrides for the incoming AG-UI request.
     *
     * @param exchange the current JDK HTTP exchange
     * @param input the parsed (and optionally transformed) {@link AgUiRunInput}
     * @param principal the authenticated caller principal, or {@code null} when unauthenticated
     * @return {@link RunOptions} for this run, or {@code null} / {@link RunOptions#empty()} for defaults
     */
    RunOptions resolve(HttpExchange exchange, AgUiRunInput input, Principal principal);
}
