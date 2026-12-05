package dev.openhusky.eval;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable snapshot of an {@link dev.openhusky.core.event.AgentEvent} lifecycle marker recorded
 * inside a {@link TrajectoryCassette}.
 */
public record RecordedLifecycleEvent(
        String type,
        Instant timestamp,
        Map<String, Object> attributes
) {
    public RecordedLifecycleEvent {
        type = Objects.requireNonNull(type, "type");
        timestamp = timestamp == null ? Instant.now() : timestamp;
        attributes = (attributes == null || attributes.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
    }
}
