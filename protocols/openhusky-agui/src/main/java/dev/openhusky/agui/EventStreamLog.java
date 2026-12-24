package dev.openhusky.agui;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Append-only, sequence-numbered AG-UI event stream log SPI enabling cross-pod resumable SSE
 * ({@code GET /runs/{runId}/stream} and durable {@code GET /turns/{turnId}/events} with
 * {@code Last-Event-ID}), writer-generation fencing, persisted open-span recovery snapshots,
 * and stale abandoned-stream reaping (RFC-014 §3.3, RFC-028 §7.2).
 *
 * <p>Default in-memory implementation is {@link InMemoryEventStreamLog}; outer-ring modules may
 * provide JDBC ({@code JdbcEventStreamLog}) or Redis Streams implementations for multi-pod clusters.</p>
 */
public interface EventStreamLog {

    /** Stable across writer handoffs, distinct for each fresh durable admission. */
    record StreamIdentity(String sessionId, String incarnation) {}

    /**
     * An emitted {@link AgUiEvent} paired with its per-run monotonic {@code sequenceId}.
     * {@code sequenceId == 0} is reserved for synthetic snapshot events (e.g. reconstructed
     * {@code STATE_SNAPSHOT} / {@code MESSAGES_SNAPSHOT}) emitted on cursor fallback.
     */
    record SequencedEvent(long sequenceId, AgUiEvent event, StreamIdentity identity) {
        /** For synthetic snapshots and direct, non-log delivery. */
        public SequencedEvent(long sequenceId, AgUiEvent event) {
            this(sequenceId, event, null);
        }

        public SequencedEvent {
            if (sequenceId < 0L) {
                throw new IllegalArgumentException("sequenceId must be >= 0: " + sequenceId);
            }
            event = Objects.requireNonNull(event, "event");
        }
    }

    /**
     * Persisted snapshot of currently open AG-UI bracketing spans ({@code open_spans_json})
     * enabling a recovering worker pod to reconstruct and synthetically close exact abandoned
     * spans on takeover (RFC-028 §7.2).
     */
    record OpenSpansSnapshot(
            String openTextMessageId,
            String openReasoningId,
            List<String> openToolCallIds,
            Integer openStepIndex,
            boolean reasoningEnvelopeOnly,
            boolean streamIncomplete
    ) {
        public static final OpenSpansSnapshot EMPTY = new OpenSpansSnapshot(null, null, List.of(), null, false, false);

        public OpenSpansSnapshot(String text, String reasoning, List<String> calls, Integer step) {
            this(text, reasoning, calls, step, false, false);
        }

        public OpenSpansSnapshot(String text, String reasoning, List<String> calls, Integer step,
                                 boolean reasoningEnvelopeOnly) {
            this(text, reasoning, calls, step, reasoningEnvelopeOnly, false);
        }

        public OpenSpansSnapshot {
            openTextMessageId = (openTextMessageId == null || openTextMessageId.isBlank()) ? null : openTextMessageId;
            openReasoningId = (openReasoningId == null || openReasoningId.isBlank()) ? null : openReasoningId;
            openToolCallIds = (openToolCallIds == null || openToolCallIds.isEmpty())
                    ? List.of()
                    : List.copyOf(openToolCallIds);
        }

        public boolean hasOpenSpans() {
            return openTextMessageId != null
                    || openReasoningId != null
                    || !openToolCallIds.isEmpty()
                    || openStepIndex != null;
        }

        /**
         * Returns an immutable copy marked with {@code streamIncomplete = true} so logical stream
         * corruption survives attempt handoffs, suspensions, and cross-pod reconciliation.
         */
        public OpenSpansSnapshot withStreamIncomplete() {
            return streamIncomplete ? this : new OpenSpansSnapshot(
                    openTextMessageId, openReasoningId, openToolCallIds, openStepIndex, reasoningEnvelopeOnly, true);
        }
    }

    /** Persisted ownership and cursor from one stream row. An unbound sessionId is not authorization. */
    record StreamMetadata(String sessionId, long writerGeneration, boolean isTerminal,
                          long lastSequenceId, Instant updatedAt, String incarnation) {
        public StreamIdentity identity() {
            return new StreamIdentity(sessionId, incarnation);
        }

        public StreamMetadata(String sessionId, long generation, boolean terminal, long lastSeq, Instant updatedAt) {
            this(sessionId, generation, terminal, lastSeq, updatedAt, null);
        }
    }

    default Optional<StreamMetadata> streamMetadata(String runId) {
        return Optional.empty();
    }

    /** Atomically fences this generation without closing spans. A later or terminal writer is untouched. */
    default boolean revokeWriter(String runId, long writerGeneration) {
        return revokeWriter(runId, writerGeneration, null);
    }

    /** Reject a different incarnation even if its generation matches. */
    default boolean revokeWriter(String runId, long writerGeneration, String incarnation) {
        throw new UnsupportedOperationException("Durable logs must implement incarnation fencing");
    }

    /**
     * Result of atomically claiming a writer generation on a logical run/turn stream.
     */
    record WriterClaimResult(
            long writerGeneration,
            long lastSequenceId,
            OpenSpansSnapshot openSpans,
            boolean terminal
    ) {
        public WriterClaimResult {
            openSpans = openSpans != null ? openSpans : OpenSpansSnapshot.EMPTY;
        }
    }

    /**
     * Appends an event for {@code runId} and returns its strictly monotonic sequence ID ({@code >= 1}).
     */
    long append(String runId, AgUiEvent event);

    /** Mutable logs must check the registered inline session and append under the same lock. */
    default long append(String runId, String expectedThreadId, AgUiEvent event) {
        verifyInlineOwner(runId, expectedThreadId);
        return append(runId, event);
    }

    /** Mutable logs must check the registered inline session and terminalize under the same lock. */
    default void markTerminal(String runId, String expectedThreadId) {
        verifyInlineOwner(runId, expectedThreadId);
        markTerminal(runId);
    }

    private void verifyInlineOwner(String runId, String expectedThreadId) {
        if (threadIdForRun(runId).filter(expectedThreadId::equals).isEmpty()) {
            throw new SecurityException("Missing or mismatched run stream binding");
        }
    }

    /**
     * Atomically claims writer ownership of {@code runId} for {@code writerGeneration} ({@code >= 1}).
     * Rejects stale generations ({@code writerGeneration < currentWriterGeneration}) with
     * {@link StaleStreamWriteException} without mutating the stream.
     */
    default WriterClaimResult claimWriterGeneration(String runId, String threadId, long writerGeneration) {
        if (threadId != null && !threadId.isBlank()) {
            registerRunThread(runId, threadId);
        }
        return new WriterClaimResult(writerGeneration, 0L, loadOpenSpans(runId), isTerminal(runId));
    }

    /** Durable logs atomically prepare the incarnation and claim its writer. */
    default WriterClaimResult claimWriterGeneration(String runId, String threadId, long generation, String incarnation) {
        return claimWriterGeneration(runId, threadId, generation);
    }

    /**
     * Appends an event strictly fenced by {@code writerGeneration} and optionally updates the
     * persisted {@link OpenSpansSnapshot} in the same transaction. Supply the snapshot immediately
     * after this exact frame, including each individual synthetic closing frame ({@code null} leaves existing open spans unchanged;
     * {@link OpenSpansSnapshot#EMPTY} clears them).
     *
     * @throws StaleStreamWriteException if {@code writerGeneration} is stale
     */
    default long appendFenced(String runId,
                              long writerGeneration,
                              AgUiEvent event,
                              OpenSpansSnapshot openSpans) {
        return appendFenced(runId, writerGeneration, null, event, openSpans);
    }

    /** Only the exact claimed incarnation and generation may append. An append cannot claim a writer. */
    default long appendFenced(String runId, long generation, String incarnation, AgUiEvent event,
                              OpenSpansSnapshot openSpans) {
        throw new UnsupportedOperationException("Durable logs must implement incarnation fencing");
    }

    /**
     * Convenience overload of {@link #appendFenced(String, long, AgUiEvent, OpenSpansSnapshot)}
     * leaving persisted open spans unchanged.
     */
    default long appendFenced(String runId, long writerGeneration, AgUiEvent event) {
        return appendFenced(runId, writerGeneration, event, null);
    }

    /**
     * Persists an updated {@link OpenSpansSnapshot} fenced by {@code writerGeneration}.
     *
     * @throws StaleStreamWriteException if {@code writerGeneration} is stale
     */
    default void updateOpenSpans(String runId, long writerGeneration, OpenSpansSnapshot openSpans) {
        // Default no-op for legacy custom implementations
    }

    /**
     * Persists an updated {@link OpenSpansSnapshot} fenced by {@code writerGeneration} and
     * {@code incarnation}.
     *
     * @throws StaleStreamWriteException if {@code writerGeneration} or {@code incarnation} is stale
     */
    default void updateOpenSpans(String runId, long writerGeneration, String incarnation, OpenSpansSnapshot openSpans) {
        updateOpenSpans(runId, writerGeneration, openSpans);
    }

    /**
     * Loads the persisted {@link OpenSpansSnapshot} for {@code runId} (or {@link OpenSpansSnapshot#EMPTY}).
     */
    default OpenSpansSnapshot loadOpenSpans(String runId) {
        return OpenSpansSnapshot.EMPTY;
    }

    /**
     * Returns the current authoritative {@code writer_generation} for {@code runId} (or {@code 0} if absent).
     */
    default long writerGeneration(String runId) {
        return 0L;
    }

    /**
     * Marks the stream terminal strictly fenced by {@code writerGeneration}, clearing any persisted
     * {@link OpenSpansSnapshot} and waking active tailers.
     *
     * @throws StaleStreamWriteException if {@code writerGeneration} is stale
     */
    default void markTerminalFenced(String runId, long writerGeneration) {
        markTerminalFenced(runId, writerGeneration, null);
    }

    default void markTerminalFenced(String runId, long generation, String incarnation) {
        throw new UnsupportedOperationException("Durable logs must implement incarnation fencing");
    }

    /**
     * Reaps abandoned non-terminal streams whose {@code updated_at} is strictly before
     * {@code updatedBefore} (RFC-028 §7.2).
     *
     * @return number of reaped streams
     */
    default int purgeStaleUnterminated(Instant updatedBefore) {
        return 0;
    }

    /**
     * Returns retained events for {@code runId} with {@code sequenceId > afterSequenceId} in ascending order,
     * capped at {@code limit}.
     */
    List<SequencedEvent> readAfter(String runId, long afterSequenceId, int limit);

    /** Replayed and subscribed frames must carry the identity captured atomically with the payload. */
    default List<SequencedEvent> readAfter(String runId, StreamIdentity expected, long afterSequenceId, int limit) {
        var batch = readAfter(runId, afterSequenceId, limit);
        for (var frame : batch) {
            if (!expected.equals(frame.identity())) return List.of();
        }
        return batch;
    }

    /**
     * Marks the run stream terminal (retains events for replay TTL and wakes active tailers).
     */
    void markTerminal(String runId);

    /**
     * Checks whether all events strictly after {@code afterSequenceId} are still retained for {@code runId}.
     * Returns {@code false} when the run is unknown, expired, or events after {@code afterSequenceId} were trimmed.
     */
    boolean hasCursor(String runId, long afterSequenceId);

    /**
     * Returns {@code true} if {@code runId} has been marked terminal and is still retained.
     */
    boolean isTerminal(String runId);

    /**
     * Subscribes to live events appended for {@code runId} (subscribe-before-replay avoids gap races).
     */
    AutoCloseable subscribe(String runId, Consumer<SequencedEvent> listener);

    /**
     * Subscribes to live events scoped to a specific {@link StreamIdentity}.
     * Implementations must ignore delayed frames from a different session or incarnation without advancing
     * the subscriber's sequence cursor.
     */
    default AutoCloseable subscribe(String runId, StreamIdentity expected, Consumer<SequencedEvent> listener) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(listener, "listener");
        return subscribe(runId, frame -> {
            if (expected.equals(frame.identity())) {
                listener.accept(frame);
            }
        });
    }

    /**
     * Subscribes to terminal-state notification for {@code runId}.
     * Implementations must invoke {@code listener} when {@link #markTerminal(String)} is called
     * (or immediately if already terminal).
     */
    AutoCloseable onTerminal(String runId, Runnable listener);

    /**
     * Subscribes to terminal-state notification scoped to a specific {@link StreamIdentity}.
     * Implementations must ignore delayed terminal signals belonging to a different session or incarnation.
     */
    default AutoCloseable onTerminal(String runId, StreamIdentity expected, Runnable listener) {
        return onTerminal(runId, listener);
    }

    /**
     * Records the {@code threadId} owning {@code runId} for cross-pod status and
     * snapshot-fallback lookups.
     */
    void registerRunThread(String runId, String threadId);

    /** Compare and delete the stream, frames and spans atomically under the stream lock. */
    default void purgeIfIncarnationMatches(String runId, String incarnation) {
        purgeIncarnation(runId, incarnation);
    }

    /** Delete only the specified durable incarnation, including its frames and open spans. */
    default void purgeIncarnation(String runId, String incarnation) {
        throw new UnsupportedOperationException("Durable logs must implement incarnation retention");
    }

    /** Bind a stream without taking over an existing durable incarnation. */
    default void registerRunThread(String runId, String threadId, String incarnation) {
        registerRunThread(runId, threadId);
    }

    /**
     * Returns the {@code threadId} associated with {@code runId}, if known.
     */
    Optional<String> threadIdForRun(String runId);

    /**
     * Returns the optional {@link DurableStreamAccess} capability implemented by backends (such as
     * Redis Streams) that enforce existence-preserving takeover, flush-proof verification, and
     * atomic replay inspection. Defaults to empty so existing in-memory and JDBC logs keep their
     * established binding and repair semantics.
     */
    default Optional<DurableStreamAccess> durableStreamAccess() {
        return Optional.empty();
    }

    /**
     * Returns the latest non-terminal {@code runId} registered for {@code threadId}, if known.
     */
    Optional<String> activeRunIdForThread(String threadId);
}
