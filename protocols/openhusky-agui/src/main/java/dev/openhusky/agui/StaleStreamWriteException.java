package dev.openhusky.agui;

/**
 * Thrown when a fenced write to {@link EventStreamLog} carries a {@code writerGeneration}
 * lower than the stream's authoritative {@code writer_generation} (RFC-028 §7.2).
 *
 * <p>Guarantees that stale or zombie worker pods cannot mutate an event stream after a newer
 * execution generation has claimed ownership.</p>
 */
public final class StaleStreamWriteException extends RuntimeException {

    private final String runId;
    private final long attemptedGeneration;
    private final long currentGeneration;

    public StaleStreamWriteException(String runId, long attemptedGeneration, long currentGeneration) {
        super("Stale AG-UI event stream write rejected for runId='" + runId
                + "' (attemptedGeneration=" + attemptedGeneration
                + ", currentGeneration=" + currentGeneration + ")");
        this.runId = runId;
        this.attemptedGeneration = attemptedGeneration;
        this.currentGeneration = currentGeneration;
    }

    public String runId() {
        return runId;
    }

    public long attemptedGeneration() {
        return attemptedGeneration;
    }

    public long currentGeneration() {
        return currentGeneration;
    }
}
