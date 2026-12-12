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

    /**
     * An emitted {@link AgUiEvent} paired with its per-run monotonic {@code sequenceId}.
     * {@code sequenceId == 0} is reserved for synthetic snapshot events (e.g. reconstructed
     * {@code STATE_SNAPSHOT} / {@code MESSAGES_SNAPSHOT}) emitted on cursor fallback.
     */
    record SequencedEvent(long sequenceId, AgUiEvent event) {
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
            Integer openStepIndex
    ) {
        public static final OpenSpansSnapshot EMPTY = new OpenSpansSnapshot(null, null, List.of(), null);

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

    /**
     * Appends an event strictly fenced by {@code writerGeneration} and optionally updates the
     * persisted {@link OpenSpansSnapshot} ({@code null} leaves existing open spans unchanged;
     * {@link OpenSpansSnapshot#EMPTY} clears them).
     *
     * @throws StaleStreamWriteException if {@code writerGeneration} is stale
     */
    default long appendFenced(String runId,
                              long writerGeneration,
                              AgUiEvent event,
                              OpenSpansSnapshot openSpans) {
        return append(runId, event);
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
        markTerminal(runId);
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
     * Subscribes to terminal-state notification for {@code runId}.
     * Implementations must invoke {@code listener} when {@link #markTerminal(String)} is called
     * (or immediately if already terminal).
     */
    AutoCloseable onTerminal(String runId, Runnable listener);

    /**
     * Records the {@code threadId} owning {@code runId} for cross-pod status and
     * snapshot-fallback lookups.
     */
    void registerRunThread(String runId, String threadId);

    /**
     * Returns the {@code threadId} associated with {@code runId}, if known.
     */
    Optional<String> threadIdForRun(String runId);

    /**
     * Returns the latest non-terminal {@code runId} registered for {@code threadId}, if known.
     */
    Optional<String> activeRunIdForThread(String threadId);
}
