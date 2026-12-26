package dev.openhusky.core.durable;

import dev.openhusky.core.event.AgentEvent;

/**
 * Zero-dependency lifecycle and telemetry observer SPI for {@link DurableTurnRuntime}
 * (RFC-028 §7.2).
 *
 * <p>Implementations bridge durable turn execution to observability stacks (such as
 * {@code openhusky-otel} low-cardinality metrics &amp; spans), logical AG-UI single-stream
 * bridges ({@code DurableAgUiStreamBridge}), and ecosystem coordinators
 * ({@code BackgroundSubagentManager}).</p>
 *
 * <p>All methods have no-op defaults; exceptions thrown by observers are caught and logged
 * by {@link DurableTurnRuntime} so telemetry failures never disrupt turn correctness.</p>
 */
public interface DurableTurnObserver {

    DurableTurnObserver NOOP = new DurableTurnObserver() {};

    /** Called after a new turn is accepted by {@link TurnStore#submit}. */
    default void onTurnSubmitted(TurnRecord turn) {}

    /**
     * Called immediately after a worker claims a runnable turn from {@link TurnStore#claimNextRunnable}.
     *
     * @param turn       the claimed turn record
     * @param queueAgeMs elapsed milliseconds since the turn was created/scheduled
     * @param recovered  {@code true} if this claim is a recovery/continuation attempt ({@code generation > 1})
     */
    default void onTurnClaimed(TurnRecord turn, long queueAgeMs, boolean recovered) {}

    /** Called when claiming or committing a turn hits optimistic/lock contention. */
    default void onClaimContention() {}

    /** Called immediately before executing a claimed turn attempt under {@code ownership}. */
    default void onTurnAttemptStarted(TurnRecord turn, DurableOwnership ownership) {}

    /**
     * Invoked after a worker attempt finishes executing and immediately before the store commits
     * a terminal or suspending outcome, allowing buffered observers (such as AG-UI delta coalescing)
     * to flush pending frames or persist an incomplete-stream marker while this attempt still holds
     * authoritative ownership.
     */
    default void onBeforeTurnOutcomeCommit(TurnRecord turn, DurableOwnership ownership) {
    }

    /** Retire this exact attempt on exit, lease loss or forced shutdown. May repeat for the same ownership. */
    default void onTurnAttemptEnded(String turnId, DurableOwnership ownership) {}

    /** Called for every {@link AgentEvent} emitted during a claimed durable turn attempt. */
    default void onTurnEvent(TurnRecord turn, DurableOwnership ownership, AgentEvent event) {}

    /** Called after a turn commits terminal {@link TurnStatus#COMPLETED}. */
    default void onTurnCompleted(TurnRecord turn, DurableOwnership ownership) {}

    /** Called after a turn commits terminal {@link TurnStatus#FAILED}. */
    default void onTurnFailed(TurnRecord turn, DurableOwnership ownership, String errorCode) {}

    /**
     * Called after a turn commits terminal {@link TurnStatus#CANCELLED}.
     * {@code ownership} is {@code null} for direct unstarted cancellation.
     */
    default void onTurnCancelled(TurnRecord turn, DurableOwnership ownership) {}

    /** Called when a stale running turn is reclaimed for crash recovery. */
    default void onTurnRecovered(TurnRecord turn) {}

    /** Called after a running turn cooperatively yields during graceful shutdown. */
    default void onTurnYielded(TurnRecord turn, DurableOwnership ownership) {}

    /** Called after a running turn suspends waiting for HITL approval. */
    default void onTurnSuspendedWaitingApproval(TurnRecord turn, DurableOwnership ownership) {}

    /** Called after a running turn suspends waiting for a resumable interaction (RFC-033 §6.2). */
    default void onTurnSuspendedWaitingInteraction(TurnRecord turn,
                                                    DurableOwnership ownership,
                                                    InteractionRecord interaction) {}

    /** Called after a worker resumes and resolves a waiting interaction in W3 (RFC-033 §6.2). */
    default void onInteractionResolved(TurnRecord turn,
                                       DurableOwnership ownership,
                                       String interactionId,
                                       String kind,
                                       String outcomeCode) {}

    /** Called when an open interaction expires or turns uncertain (RFC-033 §6.4). */
    default void onInteractionExpired(TurnRecord turn,
                                      String interactionId,
                                      String kind,
                                      boolean uncertain) {}

    /** Called after an external job dispatch attempt finishes (RFC-033 §6.4). */
    default void onInteractionDispatchAttempt(String interactionId,
                                              String adapterId,
                                              String outcomeCode) {}

    /** Called when an answer or external callback hits an idempotent receipt replay (RFC-033 §6.4). */
    default void onInteractionIdempotentHit(String interactionId, String kind) {}

    /** Called after a running turn suspends due to an uncertain external tool effect. */
    default void onTurnSuspendedUnknownEffect(TurnRecord turn, DurableOwnership ownership) {}

    /** Called after a running turn is requeued for transient error retry. */
    default void onTurnRequeuedForRetry(TurnRecord turn, DurableOwnership ownership, String errorCode) {}

    /** Called after an operator reconciles an unknown effect on a turn. */
    default void onTurnReconciled(TurnRecord turn,
                                  ReconciliationResolutionType resolutionType,
                                  boolean turnResumed) {}

    /** Called when a stale writer (turn ownership, session fencing, or stream generation) is rejected. */
    default void onStaleWriterRejected(String turnId) {}

    /** Called after retention commits, even if the terminal notification was missed. */
    default void onTurnPurged(String turnId, String executionIncarnation) {}

    /** Called when terminal-turn retention cleanup deletes one or more expired turns. */
    default void onCleanupDeleted(int deletedCount) {}
}
