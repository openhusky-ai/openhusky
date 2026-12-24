package dev.openhusky.core.durable;

/**
 * Shared no-op {@link TurnWakeupChannel} used when no cross-pod wakeup channel is configured.
 */
final class NoopTurnWakeupChannel implements TurnWakeupChannel {

    static final NoopTurnWakeupChannel INSTANCE = new NoopTurnWakeupChannel();
    private static final AutoCloseable NOOP_SUBSCRIPTION = () -> {};

    private NoopTurnWakeupChannel() {
    }

    @Override
    public AutoCloseable subscribeWorkAvailable(Runnable onWorkAvailable) {
        return NOOP_SUBSCRIPTION;
    }

    @Override
    public AutoCloseable subscribeTurnTerminal(String turnId, Runnable onTerminal) {
        return NOOP_SUBSCRIPTION;
    }
}
