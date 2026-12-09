package dev.openhusky.flow;

import dev.openhusky.ai.model.TokenUsage;

import java.time.Instant;

/**
 * Zero-dependency lifecycle observer SPI for deterministic orchestration flows (RFC-025).
 *
 * <p>Host applications may bridge this interface to OpenTelemetry, Micrometer, or structured logging
 * without coupling {@code openhusky-flow} to any observability framework.</p>
 */
public interface FlowObserver {

    FlowObserver NOOP = new FlowObserver() {};

    default void onFlowStarted(FlowEvent.FlowStarted event) {}

    default void onNodeStarted(FlowEvent.NodeStarted event) {}

    default void onNodeFinished(FlowEvent.NodeFinished event) {}

    default void onFlowFinished(FlowEvent.FlowFinished event) {}

    sealed interface FlowEvent permits
            FlowEvent.FlowStarted,
            FlowEvent.NodeStarted,
            FlowEvent.NodeFinished,
            FlowEvent.FlowFinished {

        String flowRunId();

        String sessionId();

        Instant timestamp();

        record FlowStarted(
                String flowRunId,
                String sessionId,
                String rootNodeName,
                Instant timestamp
        ) implements FlowEvent {
            public FlowStarted {
                timestamp = timestamp != null ? timestamp : Instant.now();
            }
        }

        record NodeStarted(
                String flowRunId,
                String sessionId,
                String nodeName,
                String nodeKind,
                int loopIteration,
                Instant timestamp
        ) implements FlowEvent {
            public NodeStarted {
                timestamp = timestamp != null ? timestamp : Instant.now();
            }
        }

        record NodeFinished(
                String flowRunId,
                String sessionId,
                String nodeName,
                String nodeKind,
                FlowStatus status,
                long durationMs,
                TokenUsage usage,
                Instant timestamp
        ) implements FlowEvent {
            public NodeFinished {
                durationMs = Math.max(0L, durationMs);
                usage = usage != null ? usage : TokenUsage.ZERO;
                timestamp = timestamp != null ? timestamp : Instant.now();
            }
        }

        record FlowFinished(
                String flowRunId,
                String sessionId,
                String rootNodeName,
                FlowStatus status,
                long durationMs,
                TokenUsage totalUsage,
                Instant timestamp
        ) implements FlowEvent {
            public FlowFinished {
                durationMs = Math.max(0L, durationMs);
                totalUsage = totalUsage != null ? totalUsage : TokenUsage.ZERO;
                timestamp = timestamp != null ? timestamp : Instant.now();
            }
        }
    }
}
