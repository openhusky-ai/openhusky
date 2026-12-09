package dev.openhusky.agui;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Append-only, sequence-numbered AG-UI event stream log SPI enabling cross-pod resumable SSE
 * ({@code GET /runs/{runId}/stream} with {@code Last-Event-ID}).
 *
 * <p>Default in-memory implementation is {@link InMemoryEventStreamLog}; outer-ring modules may
 * provide JDBC or Redis Streams implementations for multi-pod clusters.</p>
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
     * Appends an event for {@code runId} and returns its strictly monotonic sequence ID ({@code >= 1}).
     */
    long append(String runId, AgUiEvent event);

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
