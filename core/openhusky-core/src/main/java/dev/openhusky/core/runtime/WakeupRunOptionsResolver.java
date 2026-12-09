package dev.openhusky.core.runtime;

import dev.openhusky.core.tool.Principal;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Functional SPI resolving per-wakeup {@link RunOptions} (such as BYOK {@code LlmClient},
 * {@code ModelSpec}, or tenant-specific budgets/policies) whenever an idle session is
 * automatically woken by a background subagent completion or durable scheduled wakeup.
 *
 * <p>Mirrors RFC-014's zero-secret guarantee: neither {@code BackgroundTaskStore} nor
 * {@code ScheduleStore} ever persists API keys or {@code LlmClient} instances.</p>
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
