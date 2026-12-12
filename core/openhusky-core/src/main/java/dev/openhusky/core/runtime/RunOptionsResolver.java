package dev.openhusky.core.runtime;

import dev.openhusky.core.tool.Principal;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Unified, protocol-neutral SPI resolving per-execution {@link RunOptions} (such as BYOK
 * {@code LlmClient}, {@code ModelSpec}, dynamic {@code ToolProvider}s, or tenant-specific
 * {@code PermissionPolicy} / budgets) across durable turns, scheduled wakeups, and background
 * subagent wakeups (RFC-028 §1, §3.1, §8).
 *
 * <p>Intentionally contains ZERO HTTP, Servlet, or AG-UI types; protocol-specific adapters live
 * strictly inside {@code openhusky-agui} and {@code openhusky-spring-boot-starter}.</p>
 */
@FunctionalInterface
public interface RunOptionsResolver {

    RunOptions resolve(ResolveContext context);

    record ResolveContext(
            String sessionId,
            Principal principal,
            String source,
            String modelId,
            String providerId,
            String profileId,
            Map<String, Object> metadata
    ) {
        public ResolveContext {
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            principal = principal == null ? Principal.anonymous() : principal;
            source = (source == null || source.isBlank()) ? "EXTERNAL" : source.trim();
            modelId = (modelId == null || modelId.isBlank()) ? null : modelId.trim();
            providerId = (providerId == null || providerId.isBlank()) ? null : providerId.trim();
            profileId = (profileId == null || profileId.isBlank()) ? null : profileId.trim();
            metadata = (metadata == null || metadata.isEmpty())
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        }

        public static ResolveContext forWakeup(
                String sessionId,
                Principal principal,
                String source,
                Map<String, Object> metadata
        ) {
            return new ResolveContext(sessionId, principal, source, null, null, null, metadata);
        }
    }

    /**
     * Bridges a legacy {@link WakeupRunOptionsResolver} onto the unified {@link RunOptionsResolver} SPI.
     */
    static RunOptionsResolver fromWakeupResolver(WakeupRunOptionsResolver wakeupResolver) {
        Objects.requireNonNull(wakeupResolver, "wakeupResolver");
        return ctx -> wakeupResolver.resolve(new WakeupRunOptionsResolver.WakeupContext(
                ctx.sessionId(),
                ctx.principal(),
                ctx.source(),
                ctx.metadata()
        ));
    }
}
