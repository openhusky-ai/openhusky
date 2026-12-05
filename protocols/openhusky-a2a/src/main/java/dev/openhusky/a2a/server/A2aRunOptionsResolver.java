package dev.openhusky.a2a.server;

import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.a2a.model.A2aSendParams;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.tool.Principal;

/**
 * SPI for resolving per-request {@link RunOptions} (such as BYOK model/client bindings,
 * per-tenant permission policies, or system prompts) in {@link A2aJdkHttpHandler}.
 */
@FunctionalInterface
public interface A2aRunOptionsResolver {

    /**
     * Resolves per-run overrides for the incoming A2A request.
     *
     * @param exchange the current JDK HTTP exchange
     * @param params the parsed {@link A2aSendParams}
     * @param principal the authenticated caller principal, or {@code null} when unauthenticated
     * @return {@link RunOptions} for this run, or {@code null} / {@link RunOptions#empty()} for defaults
     */
    RunOptions resolve(HttpExchange exchange, A2aSendParams params, Principal principal);
}
