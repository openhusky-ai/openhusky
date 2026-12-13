package dev.openhusky.core.runtime;

import dev.openhusky.core.tool.Principal;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Legacy wakeup SPI. For new integrations, configure a {@link RunOptionsResolver} through
 * {@link AgentRuntime.Builder#runOptionsResolver(RunOptionsResolver)}.
 *
 * <p>Restores model bindings and tenant policies in {@link RunOptions} for idle sessions woken
 * by background tasks or schedules. Neither store persists credentials or client instances.</p>
 */
@FunctionalInterface
public interface WakeupRunOptionsResolver {

    RunOptions resolve(WakeupContext context);

    record WakeupContext(
            String sessionId,
            Principal principal,
            String source,
            Map<String, Object> metadata
    ) {
        public WakeupContext {
            sessionId = Objects.requireNonNull(sessionId, "sessionId");
            principal = principal == null ? Principal.anonymous() : principal;
            source = (source == null || source.isBlank()) ? "EXTERNAL" : source.trim();
            metadata = (metadata == null || metadata.isEmpty())
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
        }
    }
}
