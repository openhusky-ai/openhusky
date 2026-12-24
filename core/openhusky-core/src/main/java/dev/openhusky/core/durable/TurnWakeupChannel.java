package dev.openhusky.core.durable;

/**
 * Best-effort cross-pod wakeup channel for {@link DurableTurnRuntime}.
 *
 * <p>Implementations deliver low-latency advisory notifications across pods (e.g., PostgreSQL
 * {@code LISTEN/NOTIFY}, Redis PubSub, RocketMQ/Kafka). Notifications are strictly hints and
 * NEVER authoritative: {@link TurnStore} remains the sole source of truth, and missed signals
 * always fall back to bounded polling.</p>
 */
public interface TurnWakeupChannel extends AutoCloseable {

    /** Best-effort hint that runnable work may now exist in {@link TurnStore}. */
    default void publishWorkAvailable() {
    }

    /** Best-effort hint that {@code turnId} has committed a terminal {@link TurnStatus}. */
    default void publishTurnTerminal(String turnId) {
    }

    /** Subscribes to cross-pod runnable-work hints. Listener must be non-blocking and fast. */
    default AutoCloseable subscribeWorkAvailable(Runnable onWorkAvailable) {
        return () -> {};
    }

    /** Subscribes to cross-pod terminal hints for {@code turnId}. Listener must be non-blocking. */
    default AutoCloseable subscribeTurnTerminal(String turnId, Runnable onTerminal) {
        return () -> {};
    }

    @Override
    default void close() {
    }

    static TurnWakeupChannel noop() {
        return NoopTurnWakeupChannel.INSTANCE;
    }
}
