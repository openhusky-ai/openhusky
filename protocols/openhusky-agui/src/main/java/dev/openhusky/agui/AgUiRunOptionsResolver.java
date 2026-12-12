package dev.openhusky.agui;

import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.RunOptionsResolver;
import dev.openhusky.core.tool.Principal;

import java.util.Map;
import java.util.Objects;

/**
 * SPI for resolving per-request {@link RunOptions} (such as BYOK model/client bindings,
 * per-tenant permission policies, or system prompts) in {@link AgUiJdkHttpHandler}.
 *
 * <p>Keeps JDK HTTP ({@link HttpExchange}) and AG-UI ({@link AgUiRunInput}) types strictly
 * inside {@code openhusky-agui}; use {@link #fromCore(RunOptionsResolver)} to bridge to core's
 * protocol-neutral {@link RunOptionsResolver} (RFC-028 §1, §3.1).</p>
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

    /**
     * Adapts core's protocol-neutral {@link RunOptionsResolver} into an {@link AgUiRunOptionsResolver}.
     */
    static AgUiRunOptionsResolver fromCore(RunOptionsResolver coreResolver) {
        Objects.requireNonNull(coreResolver, "coreResolver");
        return (exchange, input, principal) -> coreResolver.resolve(new RunOptionsResolver.ResolveContext(
                input != null ? input.effectiveThreadId() : null,
                principal != null ? principal : Principal.anonymous(),
                "AG_UI",
                null,
                null,
                null,
                input != null && input.forwardedProps() != null ? input.forwardedProps() : Map.of()
        ));
    }
}
