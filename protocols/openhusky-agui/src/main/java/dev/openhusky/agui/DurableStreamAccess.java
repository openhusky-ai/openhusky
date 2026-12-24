package dev.openhusky.agui;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Optional durable-stream lifecycle and atomic replay inspection SPI exposed by
 * {@link EventStreamLog#durableStreamAccess()}.
 *
 * <p>Outer-ring logs (such as Redis Streams) implement this interface so
 * {@link DurableAgUiStreamBridge}, {@link AgUiRunner}, and {@link AgUiRunStreamTailer}
 * distinguish genuinely missing/evicted histories from first-time queued turns,
 * prevent implicit recreation on takeover or read reconciliation, and verify
 * attempt execution / pre-commit flush proofs before treating a stream as complete.</p>
 *
 * <p>Implementations stay completely backend-agnostic; no Redis or JDBC types belong here.</p>
 */
public interface DurableStreamAccess {

    enum ClaimOutcome {
        CLAIMED,
        MISSING,
        TERMINAL,
        CONFLICT
    }

    enum AttachOutcome {
        ATTACHED,
        MISSING,
        TERMINAL,
        CONFLICT
    }

    enum ReplayStatus {
        MISSING,
        EMPTY,
        REPLAYABLE,
        TRIMMED,
        CORRUPTED,
        CONFLICT,
        UNAVAILABLE
    }

    record DurableClaimResult(ClaimOutcome outcome, EventStreamLog.WriterClaimResult claim) {
        public DurableClaimResult {
            outcome = Objects.requireNonNull(outcome, "outcome");
        }

        public static DurableClaimResult claimed(EventStreamLog.WriterClaimResult claim) {
            return new DurableClaimResult(ClaimOutcome.CLAIMED, Objects.requireNonNull(claim, "claim"));
        }

        public static DurableClaimResult missing() {
            return new DurableClaimResult(ClaimOutcome.MISSING, null);
        }

        public static DurableClaimResult terminal(EventStreamLog.WriterClaimResult claim) {
            return new DurableClaimResult(ClaimOutcome.TERMINAL, claim);
        }

        public static DurableClaimResult conflict() {
            return new DurableClaimResult(ClaimOutcome.CONFLICT, null);
        }
    }

    record ReplayInspection(
            ReplayStatus status,
            EventStreamLog.StreamMetadata metadata,
            long trimmedThroughSeq,
            boolean streamIncomplete,
            long attemptGeneration,
            long flushedGeneration,
            List<EventStreamLog.SequencedEvent> events,
            String detail
    ) {
        public ReplayInspection {
            status = Objects.requireNonNull(status, "status");
            events = (events == null || events.isEmpty()) ? List.of() : List.copyOf(events);
            detail = detail != null ? detail : "";
        }

        public boolean hasFlushProofFor(long expectedGeneration) {
            return expectedGeneration <= 0L
                    || (!streamIncomplete
                    && attemptGeneration == expectedGeneration
                    && flushedGeneration == expectedGeneration);
        }
    }

    /**
     * Attaches to an existing durable stream matching {@code (runId, sessionId, incarnation)}.
     * MUST NOT create a new stream if missing.
     */
    AttachOutcome attachExisting(String runId, String sessionId, String incarnation);

    /**
     * Idempotently initializes a new durable stream iff absent (used only for genuinely unstarted
     * queue submission or first execution of generation 1). Never overwrites an existing stream.
     *
     * <p>When {@code attemptGeneration > 0}, atomically records {@code attempt_gen} in the same
     * operation.</p>
     */
    DurableClaimResult initializeIfAbsent(
            String runId,
            String sessionId,
            String incarnation,
            long writerGeneration,
            long attemptGeneration
    );

    /**
     * Claims writer generation on an EXISTING durable stream matching {@code (runId, sessionId, incarnation)}.
     * MUST return {@link ClaimOutcome#MISSING} if absent and never implicitly create a stream.
     *
     * <p>When {@code attemptGenerationToRecord != null}, atomically records the new execution attempt
     * generation in the same operation; if the previous attempt was not flush-confirmed or a generation
     * was skipped, marks {@code streamIncomplete = true}. Reconciliation / terminal takeover callers
     * pass {@code null}.</p>
     */
    DurableClaimResult claimExistingWriter(
            String runId,
            String sessionId,
            String incarnation,
            long writerGeneration,
            Long attemptGenerationToRecord
    );

    /**
     * Records that all frames produced by {@code attemptGeneration} were flushed cleanly prior to
     * committing the turn outcome. Only updates an existing non-terminal stream matching identity and
     * writer generation.
     */
    boolean confirmFlushed(
            String runId,
            String sessionId,
            String incarnation,
            long writerGeneration,
            long attemptGeneration
    );

    /**
     * Atomically inspects stream identity, metadata, trimming bounds, integrity/flush-proof fields,
     * and reads up to {@code limit} events strictly after {@code afterSequenceId}.
     */
    ReplayInspection inspectReplay(
            String runId,
            EventStreamLog.StreamIdentity expected,
            long afterSequenceId,
            int limit
    );

    /**
     * Returns the stream backend's healthy metadata check interval (used to bound waiting for a
     * first frame on a newly queued durable turn).
     */
    default Duration healthyCheckInterval() {
        return Duration.ofSeconds(5);
    }

    /**
     * Returns {@code true} when an existing durable stream has an unverified/incomplete flush proof
     * for {@code expectedAttemptGeneration} (used during terminal reconciliation).
     */
    default boolean hasCompleteFlushProof(
            String runId,
            EventStreamLog.StreamIdentity expected,
            long expectedAttemptGeneration
    ) {
        if (expectedAttemptGeneration <= 0L) {
            return true;
        }
        ReplayInspection inspection = inspectReplay(runId, expected, 0L, 0);
        return inspection.status() != ReplayStatus.CORRUPTED
                && inspection.status() != ReplayStatus.MISSING
                && inspection.hasFlushProofFor(expectedAttemptGeneration);
    }
}
