package dev.openhusky.core.cluster;

import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Durable control-plane SPI with optional low-latency nudges for cross-pod
 * {@code /abort}, {@code /steer}, {@code /follow-up}, non-destructive {@code inject},
 * generation-bound two-phase consumption (RFC-028 §6.3), and exactly-once approval claims.
 */
public interface RunControlPlane {

    /**
     * Two-phase command consumption state for {@link Command.Steer} and {@link Command.Inject} (RFC-028 §6.3).
     */
    enum ClaimState {
        PENDING,
        IN_FLIGHT,
        COMMITTED
    }

    sealed interface Command permits Command.Abort, Command.Steer, Command.FollowUp, Command.Inject {
        String commandId();

        String sessionId();

        String actorId();

        Instant createdAt();

        /** Paired with the durable target ID. Session-scoped and inline commands use null. */
        default String targetIncarnation() { return null; }

        record Abort(
                String commandId,
                String sessionId,
                String runId,
                String reason,
                String actorId,
                Instant createdAt,
                String targetIncarnation
        ) implements Command {
            public Abort(String commandId, String sessionId, String runId, String reason, String actorId, Instant createdAt) {
                this(commandId, sessionId, runId, reason, actorId, createdAt, null);
            }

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
                Instant createdAt,
                String targetTurnId,
                String targetIncarnation
        ) implements Command {
            public Steer(String commandId, String sessionId, String text, String actorId, Instant createdAt,
                         String targetTurnId) {
                this(commandId, sessionId, text, actorId, createdAt, targetTurnId, null);
            }

            public Steer {
                commandId = (commandId == null || commandId.isBlank()) ? UUID.randomUUID().toString() : commandId;
                sessionId = Objects.requireNonNull(sessionId, "sessionId");
                text = Objects.requireNonNull(text, "text");
                createdAt = createdAt == null ? Instant.now() : createdAt;
                targetTurnId = (targetTurnId == null || targetTurnId.isBlank()) ? null : targetTurnId.trim();
            }

            public Steer(
                    String commandId,
                    String sessionId,
                    String text,
                    String actorId,
                    Instant createdAt
            ) {
                this(commandId, sessionId, text, actorId, createdAt, null);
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

        /**
         * Non-destructive step-boundary context injection (RFC-018 / RFC-028): delivered after the active
         * tool batch commits without interrupting or skipping any in-flight or queued tools,
         * or used to wake an idle session.
         */
        record Inject(
                String commandId,
                String sessionId,
                String text,
                String source,
                Map<String, Object> metadata,
                boolean discardOnAbort,
                String actorId,
                Instant createdAt,
                String targetTurnId,
                String targetIncarnation
        ) implements Command {
            public Inject(String commandId, String sessionId, String text, String source, Map<String, Object> metadata,
                          boolean discardOnAbort, String actorId, Instant createdAt, String targetTurnId) {
                this(commandId, sessionId, text, source, metadata, discardOnAbort, actorId, createdAt, targetTurnId, null);
            }

            public Inject {
                commandId = (commandId == null || commandId.isBlank()) ? UUID.randomUUID().toString() : commandId;
                sessionId = Objects.requireNonNull(sessionId, "sessionId");
                text = Objects.requireNonNull(text, "text");
                source = (source == null || source.isBlank()) ? "EXTERNAL" : source.trim();
                metadata = (metadata == null || metadata.isEmpty())
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
                createdAt = createdAt == null ? Instant.now() : createdAt;
                targetTurnId = (targetTurnId == null || targetTurnId.isBlank()) ? null : targetTurnId.trim();
            }

            public Inject(
                    String commandId,
                    String sessionId,
                    String text,
                    String source,
                    Map<String, Object> metadata,
                    boolean discardOnAbort,
                    String actorId,
                    Instant createdAt
            ) {
                this(commandId, sessionId, text, source, metadata, discardOnAbort, actorId, createdAt, null);
            }
        }
    }

    /**
     * Durably records a control command and emits a best-effort fast nudge to any listening pod.
     * Implementations MUST be idempotent on {@link Command#commandId()}: re-publishing an already
     * recorded {@code commandId} MUST be a silent no-op without duplicating delivery or nudges.
     */
    void publish(Command command);

    /**
     * Durably records a control command idempotently on {@link Command#commandId()} (RFC-019 §4.4).
     *
     * @return {@code true} if the command was newly recorded, {@code false} if a command with the
     *         same {@code commandId} was already published.
     */
    default boolean publishIdempotent(Command command) {
        publish(command);
        return true;
    }

    /**
     * Atomically claims and removes pending session-scoped {@link Command.Steer} commands for {@code sessionId}.
     */
    List<Command.Steer> drainSteer(String sessionId);

    /**
     * Atomically claims and removes pending session-scoped {@link Command.Inject} commands for {@code sessionId}
     * in FIFO order.
     */
    default List<Command.Inject> drainInject(String sessionId) {
        return List.of();
    }

    /**
     * Atomically claims and discards only pending session-scoped {@link Command.Inject} commands for {@code sessionId}
     * where {@link Command.Inject#discardOnAbort()} is {@code true}, preserving durable notifications
     * (such as completed background subagent reports).
     */
    default void discardAbortableInjects(String sessionId) {
        // Default no-op for custom implementations that do not support Command.Inject
    }

    /**
     * Releases a previously consumed {@code commandId} from idempotency deduplication tracking
     * so a caller can retry with the same {@code commandId} after a pre-step-1 transient failure.
     */
    default void releaseConsumedInject(String sessionId, String commandId) {}

    /**
     * Re-queues previously drained {@link Command.Inject} commands back into {@code sessionId}'s
     * pending inject queue (preserving FIFO order) when an idle wakeup fails before step 1.
     */
    default void unclaimInjects(String sessionId, List<Command.Inject> injects) {}

    /**
     * Two-phase claim (RFC-028 §6.3): atomically marks matching {@code PENDING} {@link Command.Steer}
     * commands (targeting {@code targetTurnId} or session-scoped {@code targetTurnId == null}) as
     * {@link ClaimState#IN_FLIGHT} bound to {@code generation}.
     */
    default List<Command.Steer> claimSteerInFlight(String sessionId, String targetTurnId, long generation) {
        return drainSteer(sessionId);
    }

    /**
     * Two-phase claim (RFC-028 §6.3): atomically marks matching {@code PENDING} {@link Command.Inject}
     * commands (targeting {@code targetTurnId} or session-scoped {@code targetTurnId == null}) as
     * {@link ClaimState#IN_FLIGHT} bound to {@code generation}.
     */
    default List<Command.Inject> claimInjectInFlight(String sessionId, String targetTurnId, long generation) {
        return drainInject(sessionId);
    }

    /**
     * Two-phase commit (RFC-028 §6.3): marks {@link ClaimState#IN_FLIGHT} commands owned by
     * {@code generation} as {@link ClaimState#COMMITTED} after the resulting {@code MessageEntry}
     * commits to {@code SessionStore}.
     */
    default int commitInFlightCommands(String sessionId, Collection<String> commandIds, long generation) {
        return 0;
    }

    /**
     * Crash-recovery release (RFC-028 §6.3): inspects {@link ClaimState#IN_FLIGHT} commands from
     * older generations ({@code claimed_generation < currentGeneration}) for {@code sessionId}
     * (and optional {@code targetTurnId}):
     * <ul>
     *   <li>Any command whose {@code commandId} appears in {@code alreadyCommittedCommandIds} is
     *       finalized to {@link ClaimState#COMMITTED}.</li>
     *   <li>All other stale {@code IN_FLIGHT} commands are released back to {@link ClaimState#PENDING}
     *       preserving original FIFO order.</li>
     * </ul>
     *
     * @return number of stale commands released back to {@link ClaimState#PENDING}
     */
    default int releaseInFlightForStaleGeneration(
            String sessionId,
            String targetTurnId,
            long currentGeneration,
            Collection<String> alreadyCommittedCommandIds
    ) {
        return 0;
    }

    /**
     * Turn terminalization cleanup (RFC-028 §6.3): closes unconsumed commands specifically targeting
     * {@code targetTurnId} while strictly preserving session-scoped ({@code targetTurnId == null})
     * notifications with {@code discardOnAbort == false} for the next turn.
     *
     * @return number of targeted commands and in-flight abortable session injections closed
     */
    default int cancelTargetedForTurn(String sessionId, String targetTurnId) {
        return 0;
    }

    default List<Command.Steer> claimSteerInFlight(String sessionId, String targetTurnId, String incarnation, long generation) {
        throw new UnsupportedOperationException("Durable control commands require incarnation scoping");
    }

    default List<Command.Inject> claimInjectInFlight(String sessionId, String targetTurnId, String incarnation, long generation) {
        throw new UnsupportedOperationException("Durable control commands require incarnation scoping");
    }

    default int cancelTargetedForTurn(String sessionId, String targetTurnId, String incarnation) {
        throw new UnsupportedOperationException("Durable control commands require incarnation scoping");
    }

    default Optional<Command.Abort> pollAbort(String sessionId, String runId, String incarnation) {
        throw new UnsupportedOperationException("Durable control commands require incarnation scoping");
    }

    default int releaseInFlightForStaleGeneration(String sessionId, String targetTurnId, String incarnation,
                                                  long generation, Collection<String> committed) {
        throw new UnsupportedOperationException("Durable control commands require incarnation scoping");
    }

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
     * Durably marks {@code approvalId} as cancelled, atomically racing with
     * {@link #tryClaimApproval(String, String, String)} so an already-claimed approval is not
     * overwritten and subsequent {@code tryClaimApproval} calls fail.
     *
     * @return {@code true} if newly marked cancelled or already marked cancelled;
     *         {@code false} if already claimed for execution by another runner.
     */
    default boolean markApprovalCancelled(String sessionId, String approvalId, String actorId) {
        return false;
    }

    /**
     * Returns {@code true} if {@code approvalId} was durably marked cancelled via
     * {@link #markApprovalCancelled(String, String, String)}.
     */
    default boolean isApprovalCancelled(String sessionId, String approvalId) {
        return false;
    }

    /**
     * Subscribes to best-effort low-latency wakeups for {@code sessionId}.
     * Active pods invoke {@code onNudge} to immediately check {@link #pollAbort} / {@link #drainSteer}.
     * Correctness NEVER depends on nudges arriving — step/tool boundaries always poll durably.
     */
    AutoCloseable subscribeNudge(String sessionId, Runnable onNudge);
}
