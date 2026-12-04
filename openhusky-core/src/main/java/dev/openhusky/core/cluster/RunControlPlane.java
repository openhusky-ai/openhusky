package dev.openhusky.core.cluster;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Durable control-plane SPI with optional low-latency nudges for cross-pod
 * {@code /abort}, {@code /steer}, {@code /follow-up}, and exactly-once approval claims.
 */
public interface RunControlPlane {

    sealed interface Command permits Command.Abort, Command.Steer, Command.FollowUp {
        String commandId();

        String sessionId();

        String actorId();

        Instant createdAt();

        record Abort(
                String commandId,
                String sessionId,
                String runId,
                String reason,
                String actorId,
                Instant createdAt
        ) implements Command {
            public Abort {
                commandId = (commandId == null || commandId.isBlank()) ? UUID.randomUUID().toString() : commandId;
                sessionId = Objects.requireNonNull(sessionId, "sessionId");
                createdAt = createdAt == null ? Instant.now() : createdAt;
            }
        }

        record Steer(
                String commandId,
                String sessionId,
                String text,
                String actorId,
                Instant createdAt
        ) implements Command {
            public Steer {
                commandId = (commandId == null || commandId.isBlank()) ? UUID.randomUUID().toString() : commandId;
                sessionId = Objects.requireNonNull(sessionId, "sessionId");
                text = Objects.requireNonNull(text, "text");
                createdAt = createdAt == null ? Instant.now() : createdAt;
            }
        }

        record FollowUp(
                String commandId,
                String sessionId,
                String text,
                String actorId,
                Instant createdAt
        ) implements Command {
            public FollowUp {
                commandId = (commandId == null || commandId.isBlank()) ? UUID.randomUUID().toString() : commandId;
                sessionId = Objects.requireNonNull(sessionId, "sessionId");
                text = Objects.requireNonNull(text, "text");
                createdAt = createdAt == null ? Instant.now() : createdAt;
            }
        }
    }

    /**
     * Durably records a control command and emits a best-effort fast nudge to any listening pod.
     */
    void publish(Command command);

    /**
     * Atomically claims and removes all pending {@link Command.Steer} commands for {@code sessionId}.
     */
    List<Command.Steer> drainSteer(String sessionId);

    /**
     * Atomically claims and removes the oldest pending {@link Command.FollowUp} command for {@code sessionId}.
     */
    Optional<Command.FollowUp> pollFollowUp(String sessionId);

    /**
     * Atomically claims and returns a pending {@link Command.Abort} targeting {@code sessionId}
     * (whose {@code runId} is either {@code null} or equals {@code runId}).
     */
    Optional<Command.Abort> pollAbort(String sessionId, String runId);

    /**
     * Atomically claims an {@code approvalId} for single-execution processing (Compare-And-Consume).
     * Returns {@code true} ONLY for the first caller across the entire cluster.
     */
    boolean tryClaimApproval(String sessionId, String approvalId, String ownerId);

    /**
     * Subscribes to best-effort low-latency wakeups for {@code sessionId}.
     * Active pods invoke {@code onNudge} to immediately check {@link #pollAbort} / {@link #drainSteer}.
     * Correctness NEVER depends on nudges arriving — step/tool boundaries always poll durably.
     */
    AutoCloseable subscribeNudge(String sessionId, Runnable onNudge);
}
