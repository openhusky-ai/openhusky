package dev.openhusky.core.durable;

/**
 * Dispatch progress state for an {@code EXTERNAL} interaction row (RFC-033 §4.2, §5.1).
 */
public enum InteractionDispatchState {
    NONE,
    READY,
    SENDING,
    ACCEPTED;

    public boolean allowsCallback() {
        return this == SENDING || this == ACCEPTED;
    }
}
